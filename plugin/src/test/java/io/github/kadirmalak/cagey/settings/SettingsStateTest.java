package io.github.kadirmalak.cagey.settings;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kadirmalak.cagey.prompt.ExplainSelectionPrompt;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.AgentConfig;
import java.util.LinkedHashMap;
import org.junit.Test;

public class SettingsStateTest {

    @Test
    public void Keeps_Backend_Options_Independent() {
        SettingsState settings = new SettingsState();
        SettingsState.State persisted = new SettingsState.State();
        AgentConfig agy = persisted.toAgentConfig(AgentBackend.AGY);
        assertThat(agy.backend()).isEqualTo(AgentBackend.AGY);

        persisted.codexModel = " codex-model ";
        persisted.codexEffort = " high ";
        settings.loadState(persisted);

        assertThat(settings.getState().toAgentConfig(AgentBackend.CODEX))
                .isEqualTo(new AgentConfig(
                        "codex-model",
                        "high",
                        AgentBackend.CODEX
                ));
        assertThat(settings.getState().toAgentConfig(AgentBackend.AGY)).isEqualTo(agy);
    }

    @Test
    public void Builds_Claude_Config_From_Its_Own_Fields() {
        SettingsState.State state = new SettingsState.State();
        state.claudeModel = " opus ";
        state.claudeEffort = " max ";
        state.claudeContainerStartCommand = "start-claude {containerName}";

        assertThat(state.toAgentConfig(AgentBackend.CLAUDE))
                .isEqualTo(new AgentConfig("opus", "max", AgentBackend.CLAUDE));
        assertThat(state.containerStartCommandFor(AgentBackend.CLAUDE)).isEqualTo("start-claude {containerName}");
        assertThat(state.containerStartCommandFor(AgentBackend.AGY))
                .isEqualTo(SettingsState.DEFAULT_AGY_CONFIG.containerCmd());
    }

    @Test
    public void Fills_Missing_Prompt_Settings_With_Defaults() {
        SettingsState settings = new SettingsState();
        SettingsState.State persisted = new SettingsState.State();
        persisted.promptTemplate = null;
        persisted.promptTemplates = null;

        settings.loadState(persisted);

        assertThat(settings.getState().effectivePromptTemplate())
                .isEqualTo(SettingsState.DEFAULT_PROMPT_TEMPLATE);
        assertThat(settings.getState().userPromptFor(ExplainSelectionPrompt.BASIC)).isEqualTo("Explain selected code.");
        assertThat(settings.getState().userPromptFor(ExplainSelectionPrompt.DETAILED))
                .isEqualTo(ExplainSelectionPrompt.DETAILED.defaultPrompt());
        assertThat(settings.getState().userPromptFor(ExplainSelectionPrompt.HELP))
                .isEqualTo("Help me understand the selected code.");
    }

    @Test
    public void Loads_Legacy_Explain_Prompt_As_Detailed() {
        SettingsState settings = new SettingsState();
        SettingsState.State persisted = new SettingsState.State();
        persisted.promptTemplate = "{user_prompt}\n\nAt `{location}`";
        persisted.promptTemplates = new LinkedHashMap<>();
        persisted.promptTemplates.put("explain_selection", "Summarize briefly.");

        settings.loadState(persisted);

        assertThat(settings.getState().effectivePromptTemplate()).isEqualTo("{user_prompt}\n\nAt `{location}`");
        assertThat(settings.getState().userPromptFor(ExplainSelectionPrompt.DETAILED))
                .isEqualTo("Summarize briefly.");
        assertThat(settings.getState().userPromptFor(ExplainSelectionPrompt.BASIC)).isEqualTo("Explain selected code.");
        assertThat(settings.getState().userPromptFor(ExplainSelectionPrompt.HELP))
                .isEqualTo("Help me understand the selected code.");
    }

    @Test
    public void Reads_Each_Configured_Prompt_Independently() {
        SettingsState.State state = new SettingsState.State();
        state.promptTemplates.put(ExplainSelectionPrompt.BASIC.settingsKey(), "  Summarize.  ");
        state.promptTemplates.put(ExplainSelectionPrompt.DETAILED.settingsKey(), "Trace the callers.");
        state.promptTemplates.put(ExplainSelectionPrompt.HELP.settingsKey(), "Explain this to a beginner.");

        assertThat(state.userPromptFor(ExplainSelectionPrompt.BASIC)).isEqualTo("Summarize.");
        assertThat(state.userPromptFor(ExplainSelectionPrompt.DETAILED)).isEqualTo("Trace the callers.");
        assertThat(state.userPromptFor(ExplainSelectionPrompt.HELP)).isEqualTo("Explain this to a beginner.");
    }
}
