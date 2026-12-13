package io.github.kadirmalak.cagey.transport;

public record DockerExecConfig(
        String dockerExecutable,
        int timeoutSeconds
) {
}
