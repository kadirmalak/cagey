package io.github.kadirmalak.cagey.docker;

import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.CapturingProcessHandler;

/** Removes a container with `docker rm -f`, stopping it first if it runs. */
public final class DockerCliContainerRemover {

    private static final int TIMEOUT_MS = 30_000;

    private DockerCliContainerRemover() {
    }

    /** Best effort: a container that doesn't exist is already gone, and other failures leave nothing to undo. */
    public static void forceRemove(String dockerExecutable, String containerName) {
        GeneralCommandLine cmd = new GeneralCommandLine(
                DockerExecutable.resolve(dockerExecutable), "rm", "-f", containerName
        );
        try {
            new CapturingProcessHandler(cmd).runProcess(TIMEOUT_MS);
        } catch (Exception ignored) {
            // Nothing to report: the caller only needs the container gone if it can be.
        }
    }
}
