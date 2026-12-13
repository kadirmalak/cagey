package io.github.kadirmalak.cagey.docker;

import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.transport.DockerExecAgentClient;
import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.CapturingProcessHandler;
import com.intellij.execution.process.ProcessOutput;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

public class CommandContainerStarter implements ContainerStarter {

    private static final int DEFAULT_TIMEOUT_MS = 120_000;

    private final Function<AgentBackend, String> commandTemplateProvider;
    private final Supplier<String> dockerExecutableProvider;
    private final int timeoutMs;

    public CommandContainerStarter(
            Function<AgentBackend, String> commandTemplateProvider,
            Supplier<String> dockerExecutableProvider
    ) {
        this(commandTemplateProvider, dockerExecutableProvider, DEFAULT_TIMEOUT_MS);
    }

    public CommandContainerStarter(
            Function<AgentBackend, String> commandTemplateProvider,
            Supplier<String> dockerExecutableProvider,
            int timeoutMs
    ) {
        this.commandTemplateProvider = commandTemplateProvider;
        this.dockerExecutableProvider = dockerExecutableProvider;
        this.timeoutMs = timeoutMs;
    }

    public static List<String> buildStartCommand(
            String template,
            ResolvedContainer target,
            String projectBasePath,
            String userHome
    ) {
        if (template == null || template.isBlank()) {
            return List.of();
        }
        String safeProjectPath = projectBasePath != null ? projectBasePath : "";
        String safeWorkspace = target.workspacePath() != null ? target.workspacePath() : "/workspace";
        String expanded = joinLines(template)
                .replace("{containerName}", target.containerName().trim())
                .replace("{projectPath}", safeProjectPath)
                .replace("{containerWorkspace}", safeWorkspace);

        List<String> rawArgs = DockerExecAgentClient.splitCommandArgs(expanded);
        List<String> resolved = new ArrayList<>(rawArgs.size());
        for (String arg : rawArgs) {
            resolved.add(expandArgTilde(arg, userHome));
        }
        return List.copyOf(resolved);
    }

    /** Shows a command the way a shell user would type it, quoting arguments that contain spaces or quotes. */
    public static String formatCommand(List<String> args) {
        List<String> shown = new ArrayList<>(args.size());
        for (String arg : args) {
            boolean needsQuotes = arg.isEmpty() || arg.chars().anyMatch(ch -> Character.isWhitespace(ch) || ch == '"' || ch == '\'');
            shown.add(needsQuotes ? "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" : arg);
        }
        return String.join(" ", shown);
    }

    /**
     * Turns a multi-line command into one line: a trailing `\` continues the line, as in a shell, and any other
     * line break separates arguments. Spaces after the `\` are allowed, since pasted text often has them. Without
     * this, `\` + line break would become an argument of its own.
     */
    public static String joinLines(String command) {
        if (command == null) {
            return "";
        }
        return command.replaceAll("\\\\[ \\t]*\\r?\\n", " ").replaceAll("\\r?\\n", " ");
    }

    public static String augmentPathWithDockerDir(String currentPath, String dockerExecutable) {
        if (dockerExecutable == null || dockerExecutable.isBlank()) {
            return currentPath != null ? currentPath : "";
        }
        String expandedBin = ProjectContainerResolver.expandUserHome(dockerExecutable);
        Path parent = Paths.get(expandedBin).getParent();
        if (parent == null) {
            return currentPath != null ? currentPath : "";
        }
        String dockerDir = parent.toString();
        String existing = currentPath != null ? currentPath : "";
        String sep = File.pathSeparator;
        for (String entry : existing.split(java.util.regex.Pattern.quote(sep))) {
            if (entry.equals(dockerDir)) {
                return existing;
            }
        }
        return existing.isEmpty() ? dockerDir : dockerDir + sep + existing;
    }

    @Override
    public StartResult startContainer(ResolvedContainer target, String projectBasePath, AgentBackend backend) {
        String template = commandTemplateProvider.apply(backend);
        List<String> cmdArgs = buildStartCommand(
                template,
                target,
                projectBasePath,
                System.getProperty("user.home", "")
        );
        if (cmdArgs.isEmpty()) {
            return StartResult.failure("Container start command is not configured in Settings -> Tools -> Cagey.");
        }

        // Never fall back to the IDE process's cwd (often `/` on macOS); relative paths in the command must
        // always resolve against the IntelliJ project root.
        if (projectBasePath == null || projectBasePath.isBlank()) {
            return StartResult.failure("Cannot run container start command: IntelliJ project root is unknown.");
        }
        File workDir = new File(projectBasePath);
        if (!workDir.isDirectory()) {
            return StartResult.failure(
                    "Cannot run container start command: project root '" + projectBasePath + "' is not a directory."
            );
        }

        GeneralCommandLine cmd = new GeneralCommandLine(cmdArgs).withWorkDirectory(workDir);

        // Ensure scripts/Makefiles can locate `docker` even when IntelliJ is launched without login PATH.
        String augmentedPath = augmentPathWithDockerDir(System.getenv("PATH"), DockerExecutable.resolve(dockerExecutableProvider.get()));
        if (!augmentedPath.isEmpty()) {
            cmd.withEnvironment("PATH", augmentedPath);
        }

        try {
            ProcessOutput output = new CapturingProcessHandler(cmd).runProcess(timeoutMs);
            if (output.isTimeout()) {
                return StartResult.failure("Timed out starting container '" + target.containerName() + "'.");
            }
            if (output.getExitCode() != 0) {
                String stderr = output.getStderr().trim();
                String stdout = output.getStdout().trim();
                String detail = !stderr.isEmpty()
                        ? stderr
                        : (!stdout.isEmpty() ? stdout : "Start command exited with code " + output.getExitCode());
                return StartResult.failure(detail);
            }
            return StartResult.ok();
        } catch (Exception ex) {
            return StartResult.failure("Failed to run start command '" + cmdArgs.get(0) + "': " + ex.getMessage());
        }
    }

    private static String expandArgTilde(String arg, String userHome) {
        if (arg.startsWith("~")) {
            return ProjectContainerResolver.expandUserHome(arg, userHome);
        }
        int eqIdx = arg.indexOf("=~/");
        if (eqIdx > 0) {
            String keyPrefix = arg.substring(0, eqIdx + 1);
            String value = arg.substring(eqIdx + 1);
            return keyPrefix + ProjectContainerResolver.expandUserHome(value, userHome);
        }
        return arg;
    }
}
