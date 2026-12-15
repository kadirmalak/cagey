package io.github.kadirmalak.cagey.protocol;

public enum AgentBackend {
    AGY("agy", "Antigravity"),
    CODEX("codex", "Codex"),
    CLAUDE("claude", "Claude");

    private final String adapter;
    private final String label;

    AgentBackend(String adapter, String label) {
        this.adapter = adapter;
        this.label = label;
    }

    public String adapter() {
        return adapter;
    }

    @Override
    public String toString() {
        return label;
    }
}
