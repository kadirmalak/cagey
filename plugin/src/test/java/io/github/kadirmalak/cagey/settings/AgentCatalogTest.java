package io.github.kadirmalak.cagey.settings;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.Test;

public class AgentCatalogTest {

    @Test
    public void Loads_Bundled_Agy_Models_Json_Resource() {
        AgentCatalog catalog = AgentCatalog.load("/agy.json");
        SettingsState.AgentDefaults defaults = SettingsState.DEFAULT_AGY_CONFIG;

        assertThat(catalog.models()).isNotEmpty();
        assertThat(catalog.modelIdsWithDefault())
                .startsWith("")
                .contains(
                        defaults.model(),
                        "gemini-4-carbon",
                        "claude-sonnet-5-5"
                );
        assertThat(catalog.displayNameFor("gemini-4-neon")).isEqualTo("Gemini 4 Neon");
        assertThat(catalog.effortsForModel(defaults.model())).contains(defaults.effort());
    }

    @Test
    public void Loads_Bundled_Claude_Models_Json_Resource() {
        AgentCatalog catalog = AgentCatalog.load("/claude.json");
        SettingsState.AgentDefaults defaults = SettingsState.DEFAULT_CLAUDE_CONFIG;

        assertThat(catalog.modelIdsWithDefault()).startsWith("").contains(defaults.model(), "claude-haiku-5-5");
        assertThat(catalog.displayNameFor(defaults.model())).isEqualTo("Claude Opus 5.5");
        assertThat(catalog.effortsForModel(defaults.model())).contains(defaults.effort());
    }

    @Test
    public void Loads_Codex_Descriptions_And_Model_Specific_Efforts() {
        AgentCatalog catalog = AgentCatalog.load("/codex.json");

        assertThat(catalog.modelIdsWithDefault()).startsWith("").contains("gpt-6.2-sol", "gpt-6-luna");
        assertThat(catalog.find("gpt-6-luna")).isEqualTo(new AgentCatalog.ModelOption(
                "gpt-6-luna",
                "GPT-6-Luna",
                "Focused, repeatable tasks",
                List.of("low", "medium", "high", "xhigh", "max")
        ));
        assertThat(catalog.effortsForModel("gpt-6-luna")).containsExactly("", "low", "medium", "high", "xhigh", "max");
        assertThat(catalog.effortsForModel("gpt-6.2-sol")).containsExactly(
                "", "low", "medium", "high", "xhigh", "max", "ultra"
        );
        assertThat(catalog.effortsForModel("custom-codex-model"))
                .containsExactly("", "low", "medium", "high", "xhigh", "max", "ultra");
    }

    @Test
    public void Returns_Model_Specific_Efforts_And_Fallback_For_Custom_Model() {
        AgentCatalog catalog = AgentCatalog.parseJson(
                """
                {
                  "models": [
                    { "id": "gemini-4-neon", "name": "Gemini 4 Neon", "efforts": ["low", "medium", "high", "xhigh"] },
                    { "id": "gemini-4-carbon", "name": "Gemini 4 Carbon", "efforts": ["low", "medium", "high"] },
                    { "id": "no-effort-model", "name": "Fixed Model", "efforts": [] }
                  ],
                  "defaultEfforts": ["low", "medium", "high", "xhigh"]
                }
                """
        );

        assertThat(catalog.effortsForModel("gemini-4-neon"))
                .containsExactly("", "low", "medium", "high", "xhigh");
        assertThat(catalog.effortsForModel("gemini-4-carbon"))
                .containsExactly("", "low", "medium", "high");
        assertThat(catalog.effortsForModel("no-effort-model"))
                .containsExactly("");
        assertThat(catalog.effortsForModel(""))
                .containsExactly("", "low", "medium", "high", "xhigh");
        assertThat(catalog.effortsForModel("some-future-model"))
                .containsExactly("", "low", "medium", "high", "xhigh");
    }
}
