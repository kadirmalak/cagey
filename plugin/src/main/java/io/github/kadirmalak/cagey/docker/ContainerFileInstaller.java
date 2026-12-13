package io.github.kadirmalak.cagey.docker;

public interface ContainerFileInstaller {

    record InstallResult(boolean success, String message) {

        public static InstallResult ok() {
            return new InstallResult(true, "");
        }

        public static InstallResult failure(String message) {
            return new InstallResult(false, message != null ? message : "Failed to install the file.");
        }
    }

    /**
     * Writes the content to the path in a running container, unless a file is already there.
     * Callers put a content hash in the path, so an existing file is the same content.
     */
    InstallResult installIfMissing(String containerName, String path, byte[] content);
}
