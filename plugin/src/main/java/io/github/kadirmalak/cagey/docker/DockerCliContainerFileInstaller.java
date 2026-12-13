package io.github.kadirmalak.cagey.docker;

import io.github.kadirmalak.cagey.transport.DockerExecAgentClient;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Installs through `docker exec -i … sh`, so the file belongs to the container's default user. */
public class DockerCliContainerFileInstaller implements ContainerFileInstaller {

    private static final int DEFAULT_TIMEOUT_MS = 30_000;

    // $1 is the path, $2 the expected size. The size check keeps a truncated stream from being installed:
    // cat succeeds on an early end of input. Writing to a temporary file and renaming it means concurrent
    // installs and readers never see a partial file.
    static final String INSTALL_SCRIPT = """
            test -f "$1" && exit 0
            tmp="$1.$$"
            if cat > "$tmp" && [ "$(($(wc -c < "$tmp")))" -eq "$2" ] && mv "$tmp" "$1"; then exit 0; fi
            rm -f "$tmp"
            echo "could not write $1" >&2
            exit 1""";

    private final Supplier<String> dockerExecutableProvider;
    private final DockerExecAgentClient.ProcessStarter processStarter;
    private final int timeoutMs;

    public DockerCliContainerFileInstaller(Supplier<String> dockerExecutableProvider) {
        this(dockerExecutableProvider, cmd -> new ProcessBuilder(cmd).start(), DEFAULT_TIMEOUT_MS);
    }

    public DockerCliContainerFileInstaller(
            Supplier<String> dockerExecutableProvider,
            DockerExecAgentClient.ProcessStarter processStarter,
            int timeoutMs
    ) {
        this.dockerExecutableProvider = dockerExecutableProvider;
        this.processStarter = processStarter;
        this.timeoutMs = timeoutMs;
    }

    @Override
    public InstallResult installIfMissing(String containerName, String path, byte[] content) {
        String dockerBin = dockerBin();
        List<String> cmd = List.of(
                dockerBin, "exec", "-i", containerName.trim(),
                "sh", "-c", INSTALL_SCRIPT, "sh", path, String.valueOf(content.length)
        );
        Process proc;
        try {
            proc = processStarter.start(cmd);
        } catch (IOException ex) {
            return InstallResult.failure("Failed to run '" + dockerBin + " exec': " + ex.getMessage());
        }
        try {
            try (OutputStream stdin = proc.getOutputStream()) {
                stdin.write(content);
            } catch (IOException ignored) {
                // The script exits without reading when the file exists; the exit code decides.
            }
            if (!proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                return InstallResult.failure("Timed out copying " + path + " into '" + containerName + "'.");
            }
            if (proc.exitValue() == 0) {
                return InstallResult.ok();
            }
            String stderr = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return InstallResult.failure(stderr.isEmpty()
                    ? "Copying " + path + " into '" + containerName + "' exited with code " + proc.exitValue()
                    : stderr);
        } catch (IOException ex) {
            return InstallResult.failure("Failed to copy " + path + " into '" + containerName + "': " + ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return InstallResult.failure("Interrupted while copying " + path + " into '" + containerName + "'.");
        } finally {
            if (proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    private String dockerBin() {
        return DockerExecutable.resolve(dockerExecutableProvider.get());
    }
}
