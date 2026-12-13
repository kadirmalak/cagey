package io.github.kadirmalak.cagey.protocol;

public record AgentRequest(
        int version,
        String requestId,
        String tool,
        String prompt,
        String question,
        CodeContext context,
        AgentConfig config,
        // The stored conversation of the selected agent; the bridge resumes it when it has none of its own.
        String sessionId,
        // Starts a fresh conversation instead of continuing or resuming one.
        boolean newConversation
) {
    public static AgentRequest create(
            String requestId,
            String tool,
            String prompt,
            String question,
            CodeContext context
    ) {
        return create(requestId, tool, prompt, question, context, AgentConfig.empty());
    }

    public static AgentRequest create(
            String requestId,
            String tool,
            String prompt,
            String question,
            CodeContext context,
            AgentConfig config
    ) {
        return create(requestId, tool, prompt, question, context, config, "", false);
    }

    public static AgentRequest create(
            String requestId,
            String tool,
            String prompt,
            String question,
            CodeContext context,
            AgentConfig config,
            String sessionId,
            boolean newConversation
    ) {
        return new AgentRequest(
                ProtocolConstants.PROTOCOL_VERSION,
                requestId,
                tool,
                prompt != null ? prompt : "",
                question != null ? question : "",
                context,
                config != null ? config : AgentConfig.empty(),
                sessionId != null ? sessionId : "",
                newConversation
        );
    }
}
