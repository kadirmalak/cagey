package io.github.kadirmalak.cagey.docker;

import com.intellij.openapi.util.SystemInfo;
import com.intellij.util.EnvironmentUtil;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Finds the `docker` CLI: the configured path, else `PATH`, else where Docker installs it on each OS. */
public final class DockerExecutable {

    // Checked after PATH, because an IDE started from the macOS Dock or a desktop launcher may not see the login
    // shell's PATH.
    private static final List<String> UNIX_LOCATIONS = List.of(
            "~/.docker/bin/docker",
            "/usr/local/bin/docker",
            "/opt/homebrew/bin/docker",
            "/Applications/Docker.app/Contents/Resources/bin/docker",
            "/usr/bin/docker",
            "/snap/bin/docker"
    );
    private static final List<String> WINDOWS_LOCATIONS = List.of(
            "C:\\Program Files\\Docker\\Docker\\resources\\bin\\docker.exe"
    );

    private DockerExecutable() {
    }

    public static String resolve(String configured) {
        return resolve(
                configured,
                EnvironmentUtil.getValue("PATH"),
                System.getProperty("user.home", ""),
                SystemInfo.isWindows,
                path -> Files.isRegularFile(path) && Files.isExecutable(path)
        );
    }

    public static String resolve(
            String configured,
            String searchPath,
            String userHome,
            boolean windows,
            Predicate<Path> isExecutable
    ) {
        if (configured != null && !configured.isBlank()) {
            return ProjectContainerResolver.expandUserHome(configured, userHome);
        }
        String name = windows ? "docker.exe" : "docker";
        if (searchPath != null) {
            for (String dir : searchPath.split(Pattern.quote(windows ? ";" : File.pathSeparator))) {
                if (dir.isBlank()) {
                    continue;
                }
                Path candidate = Path.of(dir, name);
                if (isExecutable.test(candidate)) {
                    return candidate.toString();
                }
            }
        }
        for (String location : windows ? WINDOWS_LOCATIONS : UNIX_LOCATIONS) {
            String expanded = ProjectContainerResolver.expandUserHome(location, userHome);
            if (isExecutable.test(Path.of(expanded))) {
                return expanded;
            }
        }
        // Not found: let the process launch fail with an error that names `docker`.
        return name;
    }
}
