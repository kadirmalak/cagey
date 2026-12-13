package io.github.kadirmalak.cagey.docker;

import io.github.kadirmalak.cagey.protocol.AgentBackend;

public interface ContainerStarter {

    record StartResult(
            boolean success,
            String message
    ) {
        public static StartResult ok() {
            return new StartResult(true, "");
        }

        public static StartResult failure(String message) {
            return new StartResult(false, message != null ? message : "Failed to start container.");
        }
    }

    StartResult startContainer(ResolvedContainer target, String projectBasePath, AgentBackend backend);
}
