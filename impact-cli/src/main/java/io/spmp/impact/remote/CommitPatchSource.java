package io.spmp.impact.remote;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathFilter;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a single commit — given as a repository web URL such as
 * {@code https://repository.zohocorpcloud.in/zohocorp/wsm/adsm#/commit/2fa0856…} or a bare
 * SHA — into a unified diff against its (first) parent, plus access to the commit's file
 * contents, so analyze can treat it exactly like an uploaded patch.
 *
 * <p>Finding the commit, cheapest first:
 * <ol>
 *   <li>Any already-present repo that has it (the analyze repo path, the git ingest
 *       checkouts) — no network.</li>
 *   <li>Fetch into a tool-owned bare cache repo using the saved git credentials: first just
 *       that commit + its parent ({@code depth 2}), and if the server refuses fetch-by-SHA,
 *       all branch heads.</li>
 * </ol>
 * Only fetch is issued against the remote; the cache repo's push URL is blocked.
 */
public final class CommitPatchSource implements AutoCloseable {

    /** Parsed commit reference. {@code repoPath} is e.g. {@code zohocorp/wsm/adsm}, null for a bare SHA. */
    public record CommitRef(String repoPath, String sha) {}

    private static final Pattern BARE_SHA = Pattern.compile("[0-9a-fA-F]{7,40}");
    /** {@code …/commit/<sha>}, {@code …#/commit/<sha>}, {@code …/-/commit/<sha>}, {@code …/commits/<sha>}. */
    private static final Pattern COMMIT_IN_URL = Pattern.compile("[/#]commits?/([0-9a-fA-F]{7,40})(?=[/?#]|$)");
    private static final Map<Path, Object> FETCH_LOCKS = new ConcurrentHashMap<>();

    /**
     * @throws IllegalArgumentException if {@code input} is neither a commit URL nor a SHA
     */
    public static CommitRef parse(String input) {
        String s = input == null ? "" : input.trim();
        if (BARE_SHA.matcher(s).matches()) return new CommitRef(null, s.toLowerCase(Locale.ROOT));
        URI uri;
        try {
            uri = URI.create(s);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Not a commit URL or SHA: " + input);
        }
        if (uri.getScheme() == null || uri.getHost() == null) {
            throw new IllegalArgumentException("Not a commit URL or SHA: " + input);
        }
        String sha = null;
        Matcher m = COMMIT_IN_URL.matcher(s);
        while (m.find()) sha = m.group(1);
        if (sha == null) {
            throw new IllegalArgumentException("No commit SHA in the URL (expected …#/commit/<sha>): " + input);
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        path = path.replaceFirst("(/-)?/commits?/[0-9a-fA-F]{7,40}.*$", "");
        return new CommitRef(normalizeRepoPath(path), sha.toLowerCase(Locale.ROOT));
    }

    /** Repository path of a clone/web URL, normalised for comparison ({@code zohocorp/wsm/adsm}). */
    public static String repoPathOfUrl(String url) {
        try {
            return normalizeRepoPath(URI.create(url).getRawPath());
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static String normalizeRepoPath(String path) {
        if (path == null) return "";
        return path.replaceAll("/+$", "").replaceFirst("\\.git$", "").replaceFirst("^/+", "")
            .toLowerCase(Locale.ROOT);
    }

    /**
     * Opens the commit from the first candidate repo that has it, else fetches it into
     * {@code cacheRepo}.
     *
     * @param candidates dirs to look in (work trees, sub-dirs of work trees, or bare repos); missing ones are skipped
     * @param cacheRepo  bare repo to fetch into when no candidate has the commit
     * @param url        clone URL to fetch from; {@code null} = no fetching possible
     * @param creds      credentials for {@code url}
     */
    public static CommitPatchSource open(String sha, List<Path> candidates, Path cacheRepo,
                                         String url, CredentialsProvider creds) throws Exception {
        for (Path c : candidates) {
            CommitPatchSource found = tryOpen(c, sha);
            if (found != null) {
                System.out.println("[commit] found " + sha + " in " + found.repo.getDirectory());
                return found;
            }
        }
        CommitPatchSource cached = tryOpen(cacheRepo, sha);
        if (cached != null) {
            System.out.println("[commit] found " + sha + " in cache " + cacheRepo);
            return cached;
        }
        if (url == null) {
            throw new IllegalStateException("Commit " + sha + " is not in any local repository, and git credentials"
                + " are not configured so it can't be fetched. Save them on the Git config page.");
        }
        if (sha.length() != 40) {
            throw new IllegalStateException("Commit " + sha + " is not in any local repository. Use the full"
                + " 40-character SHA so it can be fetched from " + url);
        }
        synchronized (FETCH_LOCKS.computeIfAbsent(cacheRepo.toAbsolutePath().normalize(), k -> new Object())) {
            fetchInto(cacheRepo, url, creds, sha);
        }
        CommitPatchSource fetched = tryOpen(cacheRepo, sha);
        if (fetched == null) {
            throw new IllegalStateException("Commit " + sha + " was not found on any branch of " + url);
        }
        return fetched;
    }

    private static CommitPatchSource tryOpen(Path dir, String sha) {
        if (dir == null || !Files.isDirectory(dir)) return null;
        Repository repo = null;
        try {
            FileRepositoryBuilder b = new FileRepositoryBuilder().setMustExist(true);
            boolean bare = Files.isDirectory(dir.resolve("objects")) && Files.isRegularFile(dir.resolve("HEAD"));
            repo = (bare ? b.setGitDir(dir.toFile()) : b.findGitDir(dir.toFile())).build();
            ObjectId id = repo.resolve(sha + "^{commit}");
            if (id == null) { repo.close(); return null; }
            try (RevWalk rw = new RevWalk(repo)) {
                RevCommit c = rw.parseCommit(id);
                if (c.getParentCount() > 0) rw.parseCommit(c.getParent(0)); // diff needs the parent too
                return new CommitPatchSource(repo, c);
            }
        } catch (Exception e) {
            if (repo != null) repo.close();
            return null;   // not a repo / commit or parent missing (shallow) / ambiguous short SHA
        }
    }

    private static void fetchInto(Path cacheRepo, String url, CredentialsProvider creds, String sha) throws Exception {
        if (!Files.isDirectory(cacheRepo.resolve("objects"))) {
            Files.createDirectories(cacheRepo);
            try (Git git = Git.init().setBare(true).setDirectory(cacheRepo.toFile()).call()) {
                StoredConfig cfg = git.getRepository().getConfig();
                cfg.setString("remote", "origin", "url", url);
                cfg.setString("remote", "origin", "pushurl", "impact-cli-read-only://no-push-from-cache");
                cfg.save();
            }
        }
        try (Git git = Git.open(cacheRepo.toFile())) {
            StoredConfig cfg = git.getRepository().getConfig();
            if (!url.equals(cfg.getString("remote", "origin", "url"))) {
                cfg.setString("remote", "origin", "url", url);
                cfg.save();
            }
            System.out.println("[commit] fetching " + sha + " (and its parent) from " + url);
            try {
                git.fetch().setRemote("origin")
                    .setRefSpecs(new RefSpec(sha + ":refs/impact/commits/" + sha))
                    .setDepth(2)
                    .setCredentialsProvider(creds)
                    .call();
                if (tryHas(git.getRepository(), sha)) return;
            } catch (Exception e) {
                System.out.println("[commit] fetch by SHA not possible (" + e.getMessage() + ")");
            }
            System.out.println("[commit] fetching all branches of " + url
                + " to find the commit — can take a while the first time");
            git.fetch().setRemote("origin")
                .setRefSpecs(new RefSpec("+refs/heads/*:refs/remotes/origin/*"))
                .setCredentialsProvider(creds)
                .call();
        }
    }

    private static boolean tryHas(Repository repo, String sha) {
        try {
            ObjectId id = repo.resolve(sha + "^{commit}");
            if (id == null) return false;
            try (RevWalk rw = new RevWalk(repo)) {
                RevCommit c = rw.parseCommit(id);
                if (c.getParentCount() > 0) rw.parseCommit(c.getParent(0));
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ── instance: one opened commit ──────────────────────────────────────────

    private final Repository repo;
    private final RevCommit commit;

    private CommitPatchSource(Repository repo, RevCommit commit) {
        this.repo = repo;
        this.commit = commit;
    }

    public String sha() { return commit.getName(); }

    /** {@code <sha12> <author>: <subject>} for log lines. */
    public String summary() {
        String who = commit.getAuthorIdent() != null ? commit.getAuthorIdent().getName() : "?";
        return commit.getName().substring(0, 12) + " " + who + ": " + commit.getShortMessage()
            + (commit.getParentCount() > 1 ? "  (merge — diffed against first parent)" : "");
    }

    /** Writes the commit's diff against its first parent (empty tree for a root commit) as a git-style patch. */
    public void writePatch(Path out) throws IOException {
        Files.createDirectories(out.toAbsolutePath().getParent());
        try (ObjectReader reader = repo.newObjectReader();
             RevWalk rw = new RevWalk(repo);
             OutputStream os = new BufferedOutputStream(Files.newOutputStream(out));
             DiffFormatter fmt = new DiffFormatter(os)) {
            fmt.setRepository(repo);
            fmt.setDetectRenames(true);
            AbstractTreeIterator newTree = new CanonicalTreeParser(null, reader, commit.getTree());
            AbstractTreeIterator oldTree = commit.getParentCount() == 0
                ? new EmptyTreeIterator()
                : new CanonicalTreeParser(null, reader, rw.parseCommit(commit.getParent(0)).getTree());
            fmt.format(oldTree, newTree);
            fmt.flush();
        }
    }

    /** A file's content as of this commit; {@code null} if it doesn't exist there. */
    public byte[] readFile(String path) {
        try (TreeWalk tw = new TreeWalk(repo)) {
            tw.addTree(commit.getTree());
            tw.setRecursive(true);
            tw.setFilter(PathFilter.create(path));
            while (tw.next()) {
                if (!tw.getPathString().equals(path)) continue;
                try (ObjectReader reader = repo.newObjectReader()) {
                    return reader.open(tw.getObjectId(0)).getBytes();
                }
            }
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public void close() {
        repo.close();
    }
}
