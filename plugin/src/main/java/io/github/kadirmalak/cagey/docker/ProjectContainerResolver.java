package io.github.kadirmalak.cagey.docker;

import io.github.kadirmalak.cagey.settings.SettingsState;

public final class ProjectContainerResolver {

    public static final String CONTAINER_PREFIX = "cagey_";

    private ProjectContainerResolver() {
    }

    /**
     * Expands a leading `~/` (or `~\`) to the current user's home directory because
     * Java's ProcessBuilder does not perform shell tilde expansion.
     */
    public static String expandUserHome(String rawPath) {
        return expandUserHome(rawPath, System.getProperty("user.home", ""));
    }

    public static String expandUserHome(String rawPath, String userHome) {
        if (rawPath == null) {
            return "";
        }
        String trimmed = rawPath.trim();
        if (userHome == null || userHome.isBlank()) {
            return trimmed;
        }
        if (trimmed.equals("~")) {
            return userHome;
        }
        if (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) {
            String base = userHome.endsWith("/") || userHome.endsWith("\\")
                    ? userHome.substring(0, userHome.length() - 1)
                    : userHome;
            return base + trimmed.substring(1);
        }
        return trimmed;
    }

    public static String normalizeProjectPath(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        String unified = rawPath.trim().replace('\\', '/');
        if (unified.isEmpty()) {
            return "";
        }
        int end = unified.length();
        while (end > 0 && unified.charAt(end - 1) == '/') {
            end--;
        }
        if (end == 0) {
            return "/";
        }
        return unified.substring(0, end);
    }

    /**
     * Derives the project's container from its directory name, e.g. `/Users/me/dev/myproject` -> `cagey_myproject`.
     * Returns null when the project has no base path.
     */
    public static ResolvedContainer resolveContainer(String projectBasePath, String defaultWorkspacePath) {
        String name = containerNameFor(projectBasePath);
        if (name == null) {
            return null;
        }
        String workspace = defaultWorkspacePath != null && !defaultWorkspacePath.isBlank()
                ? defaultWorkspacePath.trim()
                : SettingsState.DEFAULT_CONTAINER_WORKSPACE;
        return new ResolvedContainer(name, workspace);
    }

    public static String containerNameFor(String projectBasePath) {
        String path = normalizeProjectPath(projectBasePath);
        String dirName = path.substring(path.lastIndexOf('/') + 1);
        // Docker names allow only [a-zA-Z0-9_.-]; the prefix supplies the required leading alphanumeric.
        String safe = dirName.replaceAll("[^a-zA-Z0-9_.-]", "-");
        if (safe.isEmpty()) {
            return null;
        }
        return CONTAINER_PREFIX + safe;
    }
}
