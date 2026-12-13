package io.github.kadirmalak.cagey.conversation;

import io.github.kadirmalak.cagey.protocol.AgentBackend;

import java.io.IOException;

/** Remembers each agent's current conversation so it can be resumed after the container restarts. */
public interface ConversationStore {

    /** Returns the agent's stored session ID, or null when it has none. */
    String load(AgentBackend agent) throws IOException;

    void save(AgentBackend agent, String sessionId) throws IOException;

    void clear(AgentBackend agent) throws IOException;
}
