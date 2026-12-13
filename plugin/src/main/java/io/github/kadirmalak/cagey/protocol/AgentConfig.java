package io.github.kadirmalak.cagey.protocol;

public record AgentConfig(
        String model,
        String effort,
        AgentBackend backend
) {
    public AgentConfig(String model, String effort) {
        this(model, effort, AgentBackend.AGY);
    }

    public static AgentConfig empty() {
        return new AgentConfig("", "");
    }
}
