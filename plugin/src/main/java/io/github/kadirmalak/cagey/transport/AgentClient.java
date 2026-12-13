package io.github.kadirmalak.cagey.transport;

import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.protocol.AgentEvent;
import io.github.kadirmalak.cagey.protocol.AgentRequest;
import java.util.function.Consumer;

public interface AgentClient {

    AgentRequestHandle send(
            ResolvedContainer target,
            AgentRequest req,
            Consumer<AgentEvent> onEvent,
            Runnable onComplete
    );
}
