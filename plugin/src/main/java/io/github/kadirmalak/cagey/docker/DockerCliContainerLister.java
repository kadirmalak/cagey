package io.github.kadirmalak.cagey.docker;

import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.CapturingProcessHandler;
import com.intellij.execution.process.ProcessOutput;

import java.util.List;
import java.util.function.Supplier;

public class DockerCliContainerLister implements ContainerLister {

    private static final int DEFAULT_TIMEOUT_MS = 10_000;

    private final Supplier<String> dockerExecutableProvider;
    private final int timeoutMs;

    public DockerCliContainerLister(Supplier<String> dockerExecutableProvider) {
        this(dockerExecutableProvider, DEFAULT_TIMEOUT_MS);
    }

    public DockerCliContainerLister(
            Supplier<String> dockerExecutableProvider,
            int timeoutMs
    ) {
        this.dockerExecutableProvider = dockerExecutableProvider;
        this.timeoutMs = timeoutMs;
    }

    @Override
    public ListResult listRunningContainers() {
        String dockerBin = DockerExecutable.resolve(dockerExecutableProvider.get());
        GeneralCommandLine cmd = new GeneralCommandLine(dockerBin, "ps", "--format", "{{.Names}}");
        try {
            ProcessOutput output = new CapturingProcessHandler(cmd).runProcess(timeoutMs);
            if (output.isTimeout()) {
                return ListResult.failure("Timed out listing running Docker containers.");
            }
            if (output.getExitCode() != 0) {
                String stderr = output.getStderr().trim();
                String err = stderr.isEmpty() ? "docker ps exited with code " + output.getExitCode() : stderr;
                return ListResult.failure(err);
            }
            List<String> names = output.getStdoutLines()
                    .stream()
                    .map(String::trim)
                    .filter(line -> !line.isEmpty())
                    .sorted()
                    .toList();
            return ListResult.success(names);
        } catch (Exception ex) {
            return ListResult.failure("Failed to run '" + dockerBin + " ps': " + ex.getMessage());
        }
    }
}
