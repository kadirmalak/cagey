package io.github.kadirmalak.cagey.docker;

import java.util.List;

public interface ContainerLister {

    record ListResult(
            List<String> containers,
            String errorMessage
    ) {
        public static ListResult success(List<String> containers) {
            return new ListResult(List.copyOf(containers), /* errorMessage = */ null);
        }

        public static ListResult failure(String errorMessage) {
            return new ListResult(List.of(), errorMessage);
        }

        public boolean isSuccess() {
            return errorMessage == null;
        }
    }

    ListResult listRunningContainers();
}
