package io.github.kadirmalak.cagey.prompt;

import io.github.kadirmalak.cagey.protocol.ProtocolConstants;

public enum ExplainSelectionPrompt {

    BASIC("explain_selection_basic", "Basic", "Explain selected code."),
    // Keep the original settings key so saved custom prompts become the Detailed prompt.
    DETAILED(ProtocolConstants.TOOL_EXPLAIN_SELECTION, "Detailed", """
            Explain how the selected code fits into the codebase structure.
            Be concise and focus on:
            1. Role: what this code is responsible for.
            2. Upstream / callers: what invokes or triggers it.
            3. Downstream / dependencies: key collaborators, data, or side effects.
            4. Control / data flow: notable invariants or edge cases."""),
    HELP("explain_selection_help", "Help", "Help me understand the selected code.");

    private final String settingsKey;
    private final String label;
    private final String defaultPrompt;

    ExplainSelectionPrompt(String settingsKey, String label, String defaultPrompt) {
        this.settingsKey = settingsKey;
        this.label = label;
        this.defaultPrompt = defaultPrompt;
    }

    public String settingsKey() {
        return settingsKey;
    }

    public String label() {
        return label;
    }

    public String defaultPrompt() {
        return defaultPrompt;
    }
}
