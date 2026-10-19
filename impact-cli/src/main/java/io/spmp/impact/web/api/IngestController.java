package io.spmp.impact.web.api;

import io.spmp.impact.cmd.IngestCmd;
import io.spmp.impact.cmd.IngestCmd.IngestParams;
import io.spmp.impact.remote.GitSourceCheckout;
import io.spmp.impact.web.GitConfigStore;
import io.spmp.impact.web.jobs.JobRegistry;
import io.spmp.impact.web.jobs.JobState;
import io.spmp.impact.web.jobs.TeePrintStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * P9.8 — Async ingest endpoint + job listing.
 *
 * <ul>
 *   <li>{@code POST /api/v1/ingest} — start an ingest; returns {@code {jobId}}
 *       immediately. Body mirrors the core CLI flags (src, commit, repoId).
 *       With {@code sourceType = "git"} the source is instead checked out (branch,
 *       optional SHA) from the repository saved on the Git configuration page
 *       ({@link GitConfigStore}) into {@code impact.git.workdir/<repoId>} by the job
 *       worker before ingesting.
 *       Polyglot-root overrides, dependent-repo, incremental, and
 *       unified-symbol-solver flags are CLI-only (see {@code impact ingest --help});
 *       the web pipeline always runs with {@link IngestParams}'s defaults
 *       (auto-detected roots, single repo, full re-parse, per-repo solver).</li>
 *   <li>{@code GET  /api/v1/jobs}      — list recent jobs.</li>
 *   <li>{@code GET  /api/v1/jobs/{id}} — detail + last N log lines + status.</li>
 * </ul>
 *
 * <p>The actual extraction runs on a small fixed thread pool so concurrent
 * ingest requests serialize gracefully. {@link TeePrintStream} routes the
 * pipeline's {@code System.out.println} calls into the job's log buffer for
 * live tailing via WebSocket.
 */
@RestController
@RequestMapping("/api/v1")
public class IngestController {

    private final JobRegistry jobs;
    private final ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "impact-ingest-worker");
        t.setDaemon(true);
        return t;
    });

    @Value("${impact.neo4j.uri}") String neo4jUri;
    @Value("${impact.neo4j.user}") String neo4jUser;
    @Value("${impact.neo4j.pass}") String neo4jPass;
    @Value("${impact.git.workdir:git-sources}") String gitWorkdir;

    private final GitConfigStore gitConfig;

    /** One lock per git checkout dir: a second ingest must not re-checkout under a running one. */
    private final Map<Path, Object> checkoutLocks = new ConcurrentHashMap<>();

    public IngestController(JobRegistry jobs, GitConfigStore gitConfig) {
        this.jobs = jobs;
        this.gitConfig = gitConfig;
    }

    /**
     * Request body for {@code POST /api/v1/ingest}. {@code sourceType} is {@code "local"}
     * (default — uses {@code srcRoot}) or {@code "git"} (uses branch + optional sha against
     * the saved git configuration).
     */
    public record IngestRequest(
        String srcRoot,
        String commit,
        String repoId,
        String sourceType,
        String branch,
        String sha
    ) {
        boolean isGit() { return "git".equalsIgnoreCase(sourceType); }
    }

    @PostMapping("/ingest")
    public ResponseEntity<?> ingest(@RequestBody IngestRequest req) {
        // ── Validate request ──
        if (req == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "request body is required"));
        }
        if (req.repoId() == null || req.repoId().isBlank()) {
            // The pipeline used to default repoId from the source dir name, but that
            // gave surprising results (e.g. "java_source") and tripped a downstream NPE
            // when the path didn't end in a clean segment. Force the caller to choose.
            return ResponseEntity.badRequest()
                .body(Map.of("error", "repoId is required — pick a short stable identifier (e.g. 'adsm', 'spmp')"));
        }
        if (req.isGit()) return ingestFromGit(req);
        if (req.srcRoot() == null || req.srcRoot().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "srcRoot is required"));
        }
        Path src = Path.of(req.srcRoot());
        if (!Files.isDirectory(src)) {
            return ResponseEntity.badRequest()
                .body(Map.of("error", "srcRoot not a directory: " + src));
        }

        // ── Build params bag ──
        // Polyglot-root overrides, dependent repos, incremental, and unified-symbol-solver
        // are CLI-only; IngestParams' defaults (null/false) trigger the pipeline's own
        // auto-detection / single-repo / full-reparse / per-repo-solver behavior.
        IngestParams p = new IngestParams();
        p.src       = src;
        p.commit    = req.commit();
        p.repoId    = req.repoId();
        p.neo4jUri  = neo4jUri;
        p.neo4jUser = neo4jUser;
        p.neo4jPass = neo4jPass;

        // ── Register the job + spawn the worker ──
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("srcRoot", req.srcRoot());
        snapshot.put("repoId",  req.repoId());
        snapshot.put("commit",  req.commit());
        JobState job = jobs.create(JobState.Kind.INGEST, snapshot);

        pool.submit(() -> runJob(job, p, null));
        return accepted(job);
    }

    /**
     * Git source mode: validate, then let the worker check out branch/SHA from the saved
     * repository and ingest the checkout. The token lives only in the {@link GitSourceCheckout}
     * handed to the worker — it is not put in the job params snapshot, so {@code GET /jobs}
     * never returns it.
     */
    private ResponseEntity<?> ingestFromGit(IngestRequest req) {
        GitConfigStore.GitConfig cfg = gitConfig.get().orElse(null);
        if (cfg == null) {
            return ResponseEntity.badRequest()
                .body(Map.of("error", "Git credentials are not configured — save them on the Git configuration page first"));
        }
        if (req.branch() == null || req.branch().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "branch is required"));
        }
        String sha = req.sha() == null ? "" : req.sha().trim();
        if (!sha.isEmpty() && !sha.matches("[0-9a-fA-F]{7,40}")) {
            return ResponseEntity.badRequest()
                .body(Map.of("error", "sha must be 7-40 hex characters (leave empty for the branch tip)"));
        }
        String repoId = req.repoId().trim();
        if (!repoId.matches("[A-Za-z0-9_.-]+") || repoId.startsWith(".")) {
            return ResponseEntity.badRequest()
                .body(Map.of("error", "repoId may only contain letters, digits, '_', '-', '.' (it names the checkout dir)"));
        }
        Path workTree = Path.of(gitWorkdir, repoId).toAbsolutePath().normalize();

        IngestParams p = new IngestParams();
        p.commit    = req.commit();
        p.repoId    = repoId;
        p.neo4jUri  = neo4jUri;
        p.neo4jUser = neo4jUser;
        p.neo4jPass = neo4jPass;
        // p.src is filled in by the worker once the checkout is done.

        GitCheckoutTask git = new GitCheckoutTask(
            new GitSourceCheckout(cfg.url(), cfg.username(), cfg.token()),
            workTree, req.branch().trim(), sha.isEmpty() ? null : sha);

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("sourceType",  "git");
        snapshot.put("gitUrl",      cfg.url());
        snapshot.put("gitUsername", cfg.username());
        snapshot.put("branch",      git.branch());
        snapshot.put("sha",         git.sha() == null ? "(latest)" : git.sha());
        snapshot.put("srcRoot",     workTree.toString());
        snapshot.put("repoId",      repoId);
        snapshot.put("commit",      req.commit());
        JobState job = jobs.create(JobState.Kind.INGEST, snapshot);

        pool.submit(() -> runJob(job, p, git));
        return accepted(job);
    }

    /** What the worker needs to check out a git source before ingesting it. */
    private record GitCheckoutTask(GitSourceCheckout checkout, Path workTree, String branch, String sha) {}

    private static ResponseEntity<?> accepted(JobState job) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jobId", job.id);
        body.put("status", job.status().name());
        body.put("createdAt", job.createdAt.toString());
        return ResponseEntity.accepted().body(body);
    }

    @GetMapping("/jobs")
    public List<Map<String, Object>> list(@RequestParam(value = "max", defaultValue = "50") int max) {
        return jobs.listRecent(max).stream().map(IngestController::summary).toList();
    }

    @GetMapping("/jobs/{id}")
    public ResponseEntity<?> detail(@PathVariable("id") String id,
                                    @RequestParam(value = "tail", defaultValue = "200") int tail) {
        JobState job = jobs.get(id);
        if (job == null) return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(Map.of("error", "no such job", "id", id));
        Map<String, Object> m = summary(job);
        List<JobState.LogLine> all = job.snapshotBuffer();
        int from = Math.max(0, all.size() - Math.max(1, tail));
        m.put("log", all.subList(from, all.size()).stream().map(IngestController::logToMap).toList());
        return ResponseEntity.ok(m);
    }

    // ──────────────────────────────────────────────────────────────────────
    // Worker logic
    // ──────────────────────────────────────────────────────────────────────

    private void runJob(JobState job, IngestParams params, GitCheckoutTask git) {
        TeePrintStream.bind(job);    // route this thread's System.out into the job log
        job.markRunning();
        try {
            if (git == null) {
                finish(job, IngestCmd.runProgrammatically(params), Map.of("exitCode", 0));
                return;
            }
            // Hold the checkout dir for checkout + ingest, so a concurrent job for the
            // same repoId can't swap the tree out from under the extractor.
            synchronized (checkoutLocks.computeIfAbsent(git.workTree(), k -> new Object())) {
                GitSourceCheckout.Result co = git.checkout().checkout(git.workTree(), git.branch(), git.sha());
                params.src = co.workTree();
                System.out.println("[ingest] git source " + co.branch() + " @ " + co.sha() + " -> " + co.workTree());
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("exitCode", 0);
                result.put("branch",   co.branch());
                result.put("sha",      co.sha());
                result.put("srcRoot",  co.workTree().toString());
                finish(job, IngestCmd.runProgrammatically(params), result);
            }
        } catch (Throwable t) {
            String msg = t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "" : t.getMessage());
            // Print the full trace into the job log too, so the WS client sees it.
            t.printStackTrace(System.err);
            job.markFailed(msg);
        } finally {
            TeePrintStream.unbind();
        }
    }

    private static void finish(JobState job, int exit, Map<String, Object> result) {
        if (exit == 0) {
            job.markSucceeded(result);
        } else {
            job.markFailed("ingest exited with code " + exit);
        }
    }

    private static Map<String, Object> summary(JobState job) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", job.id);
        m.put("kind", job.kind.name());
        m.put("status", job.status().name());
        m.put("createdAt", job.createdAt.toString());
        if (job.startedAt() != null)  m.put("startedAt",  job.startedAt().toString());
        if (job.finishedAt() != null) m.put("finishedAt", job.finishedAt().toString());
        if (job.error() != null)      m.put("error", job.error());
        if (job.result() != null && !job.result().isEmpty()) m.put("result", job.result());
        if (job.params != null && !job.params.isEmpty()) m.put("params", job.params);
        return m;
    }

    private static Map<String, Object> logToMap(JobState.LogLine line) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", line.seq());
        m.put("at",  line.at().toString());
        m.put("stream", line.stream());
        m.put("text", line.text());
        return m;
    }
}
