package io.github.kadirmalak.cagey.settings;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kadirmalak.cagey.protocol.AgentBackend;
import org.junit.Test;

public class ProjectAgentStateTest {

    @Test
    public void Project_Choice_Wins_Over_Default() {
        assertThat(ProjectAgentState.effectiveAgent(AgentBackend.CODEX, AgentBackend.CLAUDE))
                .isEqualTo(AgentBackend.CODEX);
    }

    @Test
    public void Falls_Back_To_Default_Then_Agy() {
        // A project that never picked follows the default; settings older than the default use agy.
        assertThat(ProjectAgentState.effectiveAgent(null, AgentBackend.CLAUDE)).isEqualTo(AgentBackend.CLAUDE);
        assertThat(ProjectAgentState.effectiveAgent(null, null)).isEqualTo(AgentBackend.AGY);
    }
}
