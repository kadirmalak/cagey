package io.github.kadirmalak.cagey.settings;

import io.github.kadirmalak.cagey.docker.ContainerStarter;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.protocol.AgentConfig;
import io.github.kadirmalak.cagey.protocol.AgentEvent;
import io.github.kadirmalak.cagey.protocol.AgentRequest;
import io.github.kadirmalak.cagey.protocol.CodeContext;
import io.github.kadirmalak.cagey.protocol.ProtocolConstants;
import io.github.kadirmalak.cagey.transport.AgentClient;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Tests a start command end to end, the way a real question travels: starts a throwaway container with it, sends
 * the agent a short question through the bridge, and removes the container again.
 *
 * The container gets its own name, so the project's real container and its conversation are never touched.
 */
final class ConnectionCheck {

    static final String CONTAINER_PREFIX = "test_";
    static final String QUESTION = "Reply with just the word OK.";

    record Result(boolean success, String detail) {
    }

    private final ContainerStarter starter;
    private final AgentClient client;
    private final Consumer<String> remover;

    ConnectionCheck(ContainerStarter starter, AgentClient client, Consumer<String> remover) {
        this.starter = starter;
        this.client = client;
        this.remover = remover;
    }

    /** The throwaway container used in place of the project's own. */
    static ResolvedContainer testContainer(ResolvedContainer real) {
        return new ResolvedContainer(CONTAINER_PREFIX + real.containerName(), real.workspacePath());
    }

    /** Blocks until the agent answers or fails; run it off the UI thread. */
    Result run(ResolvedContainer target, String projectPath, AgentConfig config) throws InterruptedException {
        // A failed earlier test may have left its container behind, and `docker run --name` would then conflict.
        remover.accept(target.containerName());
        try {
            ContainerStarter.StartResult started = starter.startContainer(target, projectPath, config.backend());
            if (!started.success()) {
                return new Result(false, "The start command failed:\n\n" + started.message());
            }
            return ask(target, config);
        } finally {
            remover.accept(target.containerName());
        }
    }

    private Result ask(ResolvedContainer target, AgentConfig config) throws InterruptedException {
        CodeContext context = new CodeContext(
                "README.md", target.workspacePath(), 1, 1, "Text", "connection test", false
        );
        AgentRequest req = AgentRequest.create(
                UUID.randomUUID().toString(),
                ProtocolConstants.TOOL_EXPLAIN_SELECTION,
                QUESTION,
                QUESTION,
                context,
                config
        );
        StringBuilder reply = new StringBuilder();
        AtomicReference<AgentEvent.Error> error = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        client.send(target, req, event -> {
            if (event instanceof AgentEvent.Delta delta) {
                reply.append(delta.markdown());
            } else if (event instanceof AgentEvent.Error failure) {
                error.compareAndSet(null, failure);
            }
        }, done::countDown);
        // The client enforces the request timeout and always completes.
        done.await();

        AgentEvent.Error failure = error.get();
        if (failure != null) {
            return new Result(false, "The container started, but the agent failed (" + failure.code() + "):\n\n"
                    + failure.message());
        }
        return new Result(true, reply.toString().trim());
    }
}
