package io.github.kadirmalak.cagey.docker;

public record ResolvedContainer(
        String containerName,
        String workspacePath
) {
}
