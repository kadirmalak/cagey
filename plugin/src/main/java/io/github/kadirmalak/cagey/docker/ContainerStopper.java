package io.github.kadirmalak.cagey.docker;

public interface ContainerStopper {

    record StopResult(
            boolean success,
            boolean wasRunning,
            String message
    ) {
        public static StopResult stopped() {
            return new StopResult(true, true, "");
        }

        public static StopResult alreadyStopped() {
            return new StopResult(true, false, "");
        }

        public static StopResult failure(String message) {
            return new StopResult(false, false, message != null ? message : "Failed to stop container.");
        }
    }

    StopResult stopContainer(String containerName);
}
