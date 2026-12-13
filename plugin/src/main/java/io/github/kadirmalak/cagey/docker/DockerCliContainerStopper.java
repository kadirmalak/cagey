package io.github.kadirmalak.cagey.docker;

import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.CapturingProcessHandler;
import com.intellij.execution.process.ProcessOutput;

import java.io.IOException;
import java.util.Locale;
import java.util.function.Supplier;

public class DockerCliContainerStopper implements ContainerStopper {

    private static final int DEFAULT_TIMEOUT_MS = 30_000;

    private final Supplier<String> dockerExecutableProvider;
    private final ContainerLister containerLister;
    private final int timeoutMs;

    public DockerCliContainerStopper(
            Supplier<String> dockerExecutableProvider,
            ContainerLister containerLister
    ) {
        this(dockerExecutableProvider, containerLister, DEFAULT_TIMEOUT_MS);
    }

    public DockerCliContainerStopper(
            Supplier<String> dockerExecutableProvider,
            ContainerLister containerLister,
            int timeoutMs
    ) {
        this.dockerExecutableProvider = dockerExecutableProvider;
        this.containerLister = containerLister;
        this.timeoutMs = timeoutMs;
    }

    public static StopResult interpretStopOutput(int exitCode, String stderr, boolean timedOut) {
        if (timedOut) {
            return StopResult.failure("Timed out stopping container.");
        }
        if (exitCode == 0) {
            return StopResult.stopped();
        }
        String trimmed = stderr != null ? stderr.trim() : "";
        String lower = trimmed.toLowerCase(Locale.ROOT);
        // Treat missing or already-stopped containers as a benign no-op.
        if (lower.contains("no such container") || lower.contains("is not running")) {
            return StopResult.alreadyStopped();
        }
        String detail = trimmed.isEmpty() ? "docker stop exited with code " + exitCode : trimmed;
        return StopResult.failure(detail);
    }

    @Override
    public StopResult stopContainer(String containerName) {
        if (containerName == null || containerName.isBlank()) {
            return StopResult.alreadyStopped();
        }
        String name = containerName.trim();

        ContainerLister.ListResult running = containerLister.listRunningContainers();
        if (running.isSuccess() && !running.containers().contains(name)) {
            return StopResult.alreadyStopped();
        }

        String dockerBin = dockerBin();
        GeneralCommandLine cmd = new GeneralCommandLine(dockerBin, "stop", name);
        try {
            ProcessOutput output = new CapturingProcessHandler(cmd).runProcess(timeoutMs);
            return interpretStopOutput(output.getExitCode(), output.getStderr(), output.isTimeout());
        } catch (Exception ex) {
            return StopResult.failure("Failed to run '" + dockerBin + " stop': " + ex.getMessage());
        }
    }

    /**
     * Launches `docker stop` without waiting for it. Used while the IDE closes a project or exits:
     * the stop takes seconds, and the docker process keeps running after the IDE's JVM is gone.
     * A container that is not running makes docker fail harmlessly.
     */
    public void stopDetached(String containerName) throws IOException {
        if (containerName == null || containerName.isBlank()) {
            return;
        }
        new ProcessBuilder(dockerBin(), "stop", containerName.trim())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    private String dockerBin() {
        return DockerExecutable.resolve(dockerExecutableProvider.get());
    }
}
