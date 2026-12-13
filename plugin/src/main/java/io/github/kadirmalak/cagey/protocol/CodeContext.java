package io.github.kadirmalak.cagey.protocol;

public record CodeContext(
        String relativePath,
        String containerWorkspacePath,
        int startLine,
        int endLine,
        String language,
        String selection,
        boolean hasUnsavedChanges
) {
    public CodeContext withContainerWorkspacePath(String workspacePath) {
        return new CodeContext(
                relativePath,
                workspacePath,
                startLine,
                endLine,
                language,
                selection,
                hasUnsavedChanges
        );
    }
}
