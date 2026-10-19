package io.spmp.impact.remote;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/**
 * Checks out a branch (optionally pinned to a commit SHA) from a plain git-over-HTTPS
 * URL authenticated with username + personal access token, so the web ingest can run
 * on it like any local {@code srcRoot}.
 *
 * <p>Unlike {@link RemoteRepoMaterializer} this does not go through the Zoho Repository
 * REST API — it talks git directly to the clone URL the user supplies.
 *
 * <p><b>Working copy reuse</b>: one checkout per repoId under {@code workRoot}. The first
 * run does a single-branch clone; later runs fetch the branch into the same directory
 * and hard-reset to the target commit, so a large repo is not re-cloned per ingest.
 * The working tree is always left detached at the exact commit that was ingested.
 *
 * <p><b>Read-only / credentials</b>: only clone and fetch are issued. The token is handed
 * to jgit as a {@link CredentialsProvider} per call and never written to {@code .git/config}
 * or logged; {@code remote.origin.pushurl} is set to a placeholder that fails any push.
 */
public final class GitSourceCheckout {

    /** Result of a checkout: where the tree is, and the commit it is at. */
    public record Result(Path workTree, String branch, String sha) {}

    private final String url;
    private final CredentialsProvider creds;

    public GitSourceCheckout(String url, String username, String token) {
        this.url = url;
        this.creds = new UsernamePasswordCredentialsProvider(username, token);
    }

    /**
     * @param workTree target directory (created/reused)
     * @param branch   branch name, e.g. {@code master} — required
     * @param sha      optional commit SHA (full or abbreviated); {@code null}/blank = branch tip
     */
    public Result checkout(Path workTree, String branch, String sha) throws Exception {
        String remoteRef = "refs/remotes/origin/" + branch;
        boolean reuse = isReusableClone(workTree);

        if (reuse) {
            System.out.println("[git] fetching " + branch + " into existing checkout " + workTree);
            try (Git git = Git.open(workTree.toFile())) {
                git.fetch()
                    .setRemote("origin")
                    .setRefSpecs(new RefSpec("+refs/heads/" + branch + ":" + remoteRef))
                    .setCredentialsProvider(creds)
                    .call();
            }
        } else {
            deleteRecursive(workTree);
            Files.createDirectories(workTree.getParent());
            System.out.println("[git] cloning " + url + " (branch " + branch + ") into " + workTree
                + " — first run for this repo, may take a while");
            try (Git ignored = Git.cloneRepository()
                    .setURI(url)
                    .setDirectory(workTree.toFile())
                    .setBranch(branch)
                    .setBranchesToClone(java.util.List.of("refs/heads/" + branch))
                    .setCloneAllBranches(false)
                    .setNoCheckout(true)
                    .setCredentialsProvider(creds)
                    .call()) {
                // checkout happens below via reset, same as the reuse path
            }
            blockPush(workTree);
        }

        try (Git git = Git.open(workTree.toFile())) {
            var repo = git.getRepository();
            ObjectId tip = repo.resolve(remoteRef);
            if (tip == null) {
                throw new IllegalArgumentException("Branch not found on remote: " + branch);
            }
            ObjectId target = tip;
            if (sha != null && !sha.isBlank()) {
                target = repo.resolve(sha.trim() + "^{commit}");
                if (target == null) {
                    throw new IllegalArgumentException("Commit " + sha + " not found in branch " + branch
                        + " (only that branch's history is fetched)");
                }
                try (RevWalk rw = new RevWalk(repo)) {
                    RevCommit t = rw.parseCommit(target);
                    if (!rw.isMergedInto(t, rw.parseCommit(tip))) {
                        System.out.println("[git] warning: " + t.getName() + " is not an ancestor of origin/"
                            + branch + " — checking it out anyway");
                    }
                }
            }
            // Detach HEAD at the target and force the tree + index to match it. Any local
            // edits in the cached checkout are discarded — it is a tool-owned directory.
            git.checkout().setName(target.getName()).setForced(true).call();
            git.reset().setMode(ResetCommand.ResetType.HARD).setRef(target.getName()).call();
            git.clean().setCleanDirectories(true).setForce(true).call();
            System.out.println("[git] checked out " + branch + " @ " + target.getName());
            return new Result(workTree.toAbsolutePath(), branch, target.getName());
        }
    }

    /** A remote branch head. */
    public record Branch(String name, String sha) {}

    /**
     * Lists the remote's branches ({@code git ls-remote --heads}), sorted by name. Nothing
     * is cloned. Also serves as the credential check: bad credentials throw here.
     */
    public java.util.List<Branch> listBranches() throws Exception {
        java.util.Collection<org.eclipse.jgit.lib.Ref> refs = Git.lsRemoteRepository()
            .setRemote(url)
            .setHeads(true)
            .setCredentialsProvider(creds)
            .call();
        String prefix = "refs/heads/";
        return refs.stream()
            .filter(r -> r.getName().startsWith(prefix) && r.getObjectId() != null)
            .map(r -> new Branch(r.getName().substring(prefix.length()), r.getObjectId().getName()))
            .sorted(Comparator.comparing(Branch::name, String.CASE_INSENSITIVE_ORDER))
            .toList();
    }

    /** An existing clone of the same URL can be fetched into; anything else is re-cloned. */
    private boolean isReusableClone(Path workTree) {
        if (!Files.isDirectory(workTree.resolve(".git"))) return false;
        try (Git git = Git.open(workTree.toFile())) {
            String existing = git.getRepository().getConfig().getString("remote", "origin", "url");
            return url.equals(existing);
        } catch (Exception e) {
            return false;
        }
    }

    private static void blockPush(Path workTree) {
        try (Git git = Git.open(workTree.toFile())) {
            StoredConfig cfg = git.getRepository().getConfig();
            cfg.setString("remote", "origin", "pushurl", "impact-cli-read-only://no-push-from-cache");
            cfg.save();
        } catch (Exception e) {
            System.err.println("[git] note: could not set read-only pushurl guard: " + e.getMessage());
        }
    }

    private static void deleteRecursive(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (var stream = Files.walk(p)) {
            stream.sorted(Comparator.reverseOrder()).forEach(f -> {
                try { f.toFile().setWritable(true); Files.deleteIfExists(f); } catch (IOException ignored) {}
            });
        }
    }
}
