package io.github.kadirmalak.cagey.settings;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import io.github.kadirmalak.cagey.prompt.ExplainSelectionPrompt;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.AgentConfig;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jetbrains.annotations.NotNull;

@State(
        name = "CageySettings",
        storages = @Storage("cagey.xml")
)
public class SettingsState implements PersistentStateComponent<SettingsState.State> {

    // Blank: find `docker` on PATH or where Docker installs it (see DockerExecutable).
    public static final String DEFAULT_DOCKER_EXECUTABLE = "";
    // Start commands are blank: how containers start is each user's own setup, so they configure it.
    public static final AgentDefaults DEFAULT_AGY_CONFIG = new AgentDefaults(
            "",
            "gemini-4-neon",
            "medium"
    );
    public static final AgentDefaults DEFAULT_CODEX_CONFIG = new AgentDefaults(
            "",
            "gpt-6.2-sol",
            "medium"
    );
    public static final AgentDefaults DEFAULT_CLAUDE_CONFIG = new AgentDefaults(
            "",
            "claude-opus-5-5",
            "medium"
    );
    public static final String DEFAULT_CONTAINER_WORKSPACE = "/workspace";
    public static final int DEFAULT_TIMEOUT_SECONDS = 180;
    public static final int DEFAULT_BODY_FONT_SIZE = 13;
    public static final int DEFAULT_MONO_FONT_SIZE = 14;
    public static final String DEFAULT_PROMPT_TEMPLATE = """
            {user_prompt}

            Cite concrete locations using project-relative `path:line` references.

            Location: `{location}`
            {unsavedNote}

            Selected code:
            ```
            {selection}
            ```""";

    private State state = new State();

    public record AgentDefaults(
            String containerCmd,
            String model,
            String effort
    ) {
    }

    public static class State {

        public String dockerExecutable = DEFAULT_DOCKER_EXECUTABLE;
        // Keep the persisted key for the original agy start command.
        public String containerStartCommand = DEFAULT_AGY_CONFIG.containerCmd();
        public String codexContainerStartCommand = DEFAULT_CODEX_CONFIG.containerCmd();
        public String claudeContainerStartCommand = DEFAULT_CLAUDE_CONFIG.containerCmd();
        public boolean autoStartContainer = true;
        public String defaultContainerWorkspacePath = DEFAULT_CONTAINER_WORKSPACE;
        public int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        public int bodyFontSize = DEFAULT_BODY_FONT_SIZE;
        public int monoFontSize = DEFAULT_MONO_FONT_SIZE;
        // The agent for projects that have not picked one in their side pane. Earlier versions set it in Settings.
        public AgentBackend backend = AgentBackend.AGY;
        public String agyModel = DEFAULT_AGY_CONFIG.model();
        public String agyEffort = DEFAULT_AGY_CONFIG.effort();
        public String codexModel = DEFAULT_CODEX_CONFIG.model();
        public String codexEffort = DEFAULT_CODEX_CONFIG.effort();
        public String claudeModel = DEFAULT_CLAUDE_CONFIG.model();
        public String claudeEffort = DEFAULT_CLAUDE_CONFIG.effort();
        public String promptTemplate = DEFAULT_PROMPT_TEMPLATE;
        // Per-preset text substituted into {user_prompt}. Keep the field name for saved settings.
        public Map<String, String> promptTemplates = defaultUserPrompts();

        public String containerStartCommandFor(AgentBackend backend) {
            return switch (backend) {
                case CODEX -> codexContainerStartCommand;
                case CLAUDE -> claudeContainerStartCommand;
                case AGY -> containerStartCommand;
            };
        }

        public AgentConfig toAgentConfig(AgentBackend backend) {
            if (backend == AgentBackend.CODEX) {
                return new AgentConfig(
                        codexModel != null ? codexModel.trim() : "",
                        codexEffort != null ? codexEffort.trim() : "",
                        AgentBackend.CODEX
                );
            }
            if (backend == AgentBackend.CLAUDE) {
                return new AgentConfig(
                        trimmed(claudeModel),
                        trimmed(claudeEffort),
                        AgentBackend.CLAUDE
                );
            }
            return new AgentConfig(
                    agyModel != null ? agyModel.trim() : "",
                    agyEffort != null ? agyEffort.trim() : ""
            );
        }

        private static String trimmed(String value) {
            return value != null ? value.trim() : "";
        }

        public String effectivePromptTemplate() {
            return promptTemplate != null && !promptTemplate.isBlank()
                    ? promptTemplate.trim()
                    : DEFAULT_PROMPT_TEMPLATE;
        }

        public String userPromptFor(ExplainSelectionPrompt preset) {
            if (promptTemplates != null) {
                String configured = promptTemplates.get(preset.settingsKey());
                if (configured != null && !configured.isBlank()) {
                    return configured.trim();
                }
            }
            return preset.defaultPrompt();
        }
    }

    public static SettingsState getInstance() {
        return ApplicationManager.getApplication().getService(SettingsState.class);
    }

    public static Map<String, String> defaultUserPrompts() {
        Map<String, String> defaults = new LinkedHashMap<>();
        for (ExplainSelectionPrompt preset : ExplainSelectionPrompt.values()) {
            defaults.put(preset.settingsKey(), preset.defaultPrompt());
        }
        return defaults;
    }

    @Override
    public @NotNull State getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull State state) {
        this.state = state;
        if (this.state.promptTemplate == null || this.state.promptTemplate.isBlank()) {
            this.state.promptTemplate = DEFAULT_PROMPT_TEMPLATE;
        }
        if (this.state.promptTemplates == null) {
            this.state.promptTemplates = defaultUserPrompts();
        }
    }
}
