package io.spmp.impact.web.api;

import io.spmp.impact.remote.GitSourceCheckout;
import io.spmp.impact.web.GitConfigStore;
import io.spmp.impact.web.GitConfigStore.GitConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Git configuration for "Zoho git repository" ingests.
 *
 * <ul>
 *   <li>{@code GET    /api/v1/git/config}   — {@code {configured, url, username, savedAt, defaultUrl}}.
 *       The token is never returned.</li>
 *   <li>{@code PUT    /api/v1/git/config}   — save {@code {url, username, token}}. Credentials are
 *       verified with an ls-remote first; nothing is saved if that fails. A blank token keeps
 *       the saved one (lets the user change URL/username without re-typing it).</li>
 *   <li>{@code DELETE /api/v1/git/config}   — forget the saved credentials.</li>
 *   <li>{@code GET    /api/v1/git/branches} — branches of the configured repo, cached briefly;
 *       {@code ?refresh=true} forces a new ls-remote.</li>
 * </ul>
 *
 * <p>Git auth failures come back as 400/502, never 401 — the UI treats 401 as "app session
 * expired" and signs the user out.
 */
@RestController
@RequestMapping("/api/v1/git")
public class GitConfigController {

    private static final long BRANCH_CACHE_MS = 2 * 60 * 1000;

    private final GitConfigStore store;

    @Value("${impact.git.default-url:https://zrepository.zohocorpcloud.in/zohocorp/wsm/adsm.git}")
    String defaultUrl;

    /** Branch list cache, valid only for the config it was fetched with. */
    private record BranchCache(GitConfig forConfig, List<GitSourceCheckout.Branch> branches, long at) {}
    private volatile BranchCache branchCache;

    public GitConfigController(GitConfigStore store) { this.store = store; }

    public record SaveRequest(String url, String username, String token) {
        @Override public String toString() {
            return "SaveRequest[url=" + url + ", username=" + username + ", token=****]";
        }
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        return describe(store.get());
    }

    @PutMapping("/config")
    public ResponseEntity<?> save(@RequestBody SaveRequest req) {
        if (req == null) return bad("request body is required");
        String url = (req.url() == null || req.url().isBlank()) ? defaultUrl : req.url().trim();
        if (!url.startsWith("https://")) return bad("Repository URL must start with https://");
        if (req.username() == null || req.username().isBlank()) return bad("Username is required");

        String token = req.token();
        if (token == null || token.isBlank()) {
            Optional<GitConfig> existing = store.get();
            if (existing.isEmpty()) return bad("Personal access token is required");
            token = existing.get().token();
        }

        GitConfig cfg = new GitConfig(url, req.username().trim(), token, Instant.now().toString());
        List<GitSourceCheckout.Branch> branches;
        try {
            branches = checkoutFor(cfg).listBranches();
        } catch (Exception e) {
            return bad("Could not connect to " + url + " with these credentials: " + gitMessage(e));
        }
        try {
            store.save(cfg);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "Credentials work but could not be saved: " + e.getMessage()));
        }
        branchCache = new BranchCache(cfg, branches, System.currentTimeMillis());
        Map<String, Object> body = describe(Optional.of(cfg));
        body.put("branchCount", branches.size());
        return ResponseEntity.ok(body);
    }

    @DeleteMapping("/config")
    public ResponseEntity<?> clear() {
        try {
            store.clear();
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "Could not delete saved credentials: " + e.getMessage()));
        }
        branchCache = null;
        return ResponseEntity.ok(describe(Optional.empty()));
    }

    @GetMapping("/branches")
    public ResponseEntity<?> branches(@RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        Optional<GitConfig> cfg = store.get();
        if (cfg.isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", "Git credentials are not configured", "configured", false));
        }
        BranchCache c = branchCache;
        if (refresh || c == null || !c.forConfig().equals(cfg.get())
            || System.currentTimeMillis() - c.at() > BRANCH_CACHE_MS) {
            try {
                c = new BranchCache(cfg.get(), checkoutFor(cfg.get()).listBranches(), System.currentTimeMillis());
            } catch (Exception e) {
                return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", "Could not list branches of " + cfg.get().url() + ": " + gitMessage(e)));
            }
            branchCache = c;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", cfg.get().url());
        body.put("fetchedAt", Instant.ofEpochMilli(c.at()).toString());
        body.put("branches", c.branches());
        return ResponseEntity.ok(body);
    }

    private static GitSourceCheckout checkoutFor(GitConfig cfg) {
        return new GitSourceCheckout(cfg.url(), cfg.username(), cfg.token());
    }

    private Map<String, Object> describe(Optional<GitConfig> cfg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("configured", cfg.isPresent());
        m.put("defaultUrl", defaultUrl);
        cfg.ifPresent(c -> {
            m.put("url", c.url());
            m.put("username", c.username());
            m.put("savedAt", c.savedAt());
        });
        return m;
    }

    private static ResponseEntity<?> bad(String msg) {
        return ResponseEntity.badRequest().body(Map.of("error", msg));
    }

    /** jgit messages read well as-is ("https://…: not authorized"); fall back to the cause. */
    private static String gitMessage(Throwable t) {
        if (t.getMessage() != null && !t.getMessage().isBlank()) return t.getMessage();
        Throwable c = t.getCause();
        return (c != null && c.getMessage() != null) ? c.getClass().getSimpleName() + ": " + c.getMessage()
                                                     : t.getClass().getSimpleName();
    }
}
