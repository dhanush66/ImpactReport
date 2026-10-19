package io.spmp.impact.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;

/**
 * Server-side store for the git credentials used by "Zoho git repository" ingests,
 * saved from the Git configuration page.
 *
 * <p>Persisted as JSON at {@code impact.git.config-file} (default
 * {@code ${user.home}/.impact-cli/git-config.json}) so it survives restarts. The token is
 * stored as-is: keep the file in the server user's profile (owner-only on POSIX; on Windows
 * the profile directory's ACL limits it to that user). It is never returned by the API.
 */
@Component
public class GitConfigStore {

    /** Saved git configuration. {@code toString()} masks the token. */
    public record GitConfig(String url, String username, String token, String savedAt) {
        @Override public String toString() {
            return "GitConfig[url=" + url + ", username=" + username + ", token=****, savedAt=" + savedAt + "]";
        }
    }

    private final Path file;
    private final ObjectMapper mapper;
    private volatile GitConfig cached;
    private volatile boolean loaded;

    public GitConfigStore(@Value("${impact.git.config-file:}") String configFile, ObjectMapper mapper) {
        this.file = (configFile == null || configFile.isBlank())
            ? Path.of(System.getProperty("user.home", "."), ".impact-cli", "git-config.json")
            : Path.of(configFile);
        this.mapper = mapper;
    }

    public synchronized Optional<GitConfig> get() {
        if (!loaded) {
            cached = read();
            loaded = true;
        }
        return Optional.ofNullable(cached);
    }

    public synchronized void save(GitConfig cfg) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(cfg));
        restrictToOwner(tmp);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        cached = cfg;
        loaded = true;
    }

    public synchronized void clear() throws IOException {
        Files.deleteIfExists(file);
        cached = null;
        loaded = true;
    }

    private GitConfig read() {
        if (!Files.isRegularFile(file)) return null;
        try {
            GitConfig cfg = mapper.readValue(file.toFile(), GitConfig.class);
            return (cfg.url() == null || cfg.username() == null || cfg.token() == null) ? null : cfg;
        } catch (IOException e) {
            System.err.println("[git-config] ignoring unreadable " + file + ": " + e.getMessage());
            return null;
        }
    }

    private static void restrictToOwner(Path p) {
        try {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows: no POSIX permissions; the user-profile ACL applies.
        }
    }
}
