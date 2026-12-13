package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * Explicit identity of the EVO SELF-DEV source repository.
 *
 * <p>The source repository is configured explicitly, never discovered. The
 * default is the EVO self-development repository {@code /home/petr/git/evo};
 * the operator may override it with {@code -Devo.selfdev.repository=<path>}.
 * The value is validated as an absolute, existing Git repository and is
 * rejected when it resolves to (or inside) a protected production Evolution
 * checkout. No directory-name matching or fallback is performed: an invalid
 * configured path is a hard failure, never a reason to pick another
 * repository.</p>
 */
public final class RepositoryIdentity {

    /** Explicit configuration property for the SELF-DEV source repository. */
    public static final String SOURCE_REPOSITORY_PROPERTY = "evo.selfdev.repository";

    /** The EVO self-development repository (source, never the execution workspace). */
    public static final String DEFAULT_SOURCE_REPOSITORY = "/home/petr/git/evo";

    /**
     * Production Evolution repositories that must never be used as the SELF-DEV
     * source or workspace. Paths are compared canonically; sub-paths are rejected
     * as well.
     */
    private static final List<String> PROTECTED_REPOSITORIES = List.of(
            "/home/petr/git/evolution",
            "/home/petr/git/evolution-221126",
            "/home/petr/git/evo-code-221126");

    private RepositoryIdentity() {
    }

    /** Immutable validation outcome. */
    public static final class Validation {
        private final boolean valid;
        private final File source;
        private final String reason;
        private final boolean protectedRepository;

        private Validation(boolean valid, File source, String reason, boolean protectedRepository) {
            this.valid = valid;
            this.source = source;
            this.reason = reason;
            this.protectedRepository = protectedRepository;
        }

        public boolean isValid() {
            return valid;
        }

        /** Canonical source repository when resolvable, otherwise the configured file. */
        public File getSource() {
            return source;
        }

        public String getReason() {
            return reason;
        }

        public boolean isProtectedRepository() {
            return protectedRepository;
        }

        @Override
        public String toString() {
            return "Validation{valid=" + valid + ", source=" + source + ", reason='" + reason + "'}";
        }
    }

    /**
     * Resolves the explicitly configured source repository. Never discovers, never
     * substitutes.
     */
    public static File configuredSourceRepository() {
        String configured = System.getProperty(SOURCE_REPOSITORY_PROPERTY);
        String value = (configured == null || configured.trim().isEmpty())
                ? DEFAULT_SOURCE_REPOSITORY
                : configured.trim();
        return new File(value);
    }

    /**
     * Validates a candidate source repository without performing any mutation.
     */
    public static Validation validate(File candidate) {
        if (candidate == null) {
            return invalid(null, "No SELF-DEV source repository is configured.", false);
        }
        if (!candidate.isAbsolute()) {
            return invalid(candidate,
                    "SELF-DEV source repository must be an absolute path: " + candidate, false);
        }

        File canonical;
        try {
            canonical = candidate.getCanonicalFile();
        } catch (IOException e) {
            return invalid(candidate,
                    "Cannot canonicalize SELF-DEV source repository '" + candidate + "': " + e.getMessage(),
                    false);
        }

        if (isProtected(canonical)) {
            return invalid(canonical,
                    "Repository '" + canonical.getAbsolutePath()
                            + "' is a protected production Evolution checkout and must never be used"
                            + " as the SELF-DEV source or execution workspace.", true);
        }
        if (!canonical.exists()) {
            return invalid(canonical,
                    "SELF-DEV source repository does not exist: " + canonical.getAbsolutePath(), false);
        }
        if (!canonical.isDirectory()) {
            return invalid(canonical,
                    "SELF-DEV source repository is not a directory: " + canonical.getAbsolutePath(), false);
        }
        File gitDir = new File(canonical, ".git");
        if (!gitDir.exists()) {
            return invalid(canonical,
                    "SELF-DEV source repository is not a Git repository (missing .git): "
                            + canonical.getAbsolutePath(), false);
        }
        return new Validation(true, canonical, "OK", false);
    }

    /**
     * True when the canonical path is one of the protected production repositories
     * or lies inside one of them.
     */
    public static boolean isProtected(File path) {
        if (path == null) {
            return false;
        }
        File canonical;
        try {
            canonical = path.getCanonicalFile();
        } catch (IOException e) {
            canonical = path.getAbsoluteFile();
        }
        for (String protectedPath : PROTECTED_REPOSITORIES) {
            File protectedRepo = new File(protectedPath);
            if (canonical.equals(protectedRepo)) {
                return true;
            }
            if (canonical.toPath().startsWith(protectedRepo.toPath())) {
                return true;
            }
        }
        return false;
    }

    /** True when the path is the explicitly configured source repository. */
    public static boolean isConfiguredSource(File path) {
        if (path == null) {
            return false;
        }
        try {
            return path.getCanonicalFile().equals(configuredSourceRepository().getCanonicalFile());
        } catch (IOException e) {
            return false;
        }
    }

    public static List<String> protectedRepositories() {
        return PROTECTED_REPOSITORIES;
    }

    /**
     * True when a push destination refers to a protected production repository
     * (local path or the known Evolution remote). Push destinations are never
     * inferred; this guard only rejects unsafe explicit destinations.
     */
    public static boolean isProtectedRemote(String remoteUrl) {
        if (remoteUrl == null || remoteUrl.isBlank()) {
            return false;
        }
        String normalized = remoteUrl.trim().toLowerCase(java.util.Locale.ROOT);
        if (normalized.contains("github.com/kalafatic/evolution")
                || normalized.contains("github.com:kalafatic/evolution")) {
            return true;
        }
        if (normalized.startsWith("file://")) {
            try {
                return isProtected(new File(java.net.URI.create(remoteUrl.trim())));
            } catch (Exception e) {
                return false;
            }
        }
        if (!normalized.contains("://") && !normalized.startsWith("git@")) {
            return isProtected(new File(remoteUrl.trim()));
        }
        return false;
    }

    private static Validation invalid(File source, String reason, boolean protectedRepository) {
        return new Validation(false, source, reason, protectedRepository);
    }
}
