package io.github.kadirmalak.cagey.settings;

import io.github.kadirmalak.cagey.protocol.AgentBackend;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.components.StoragePathMacros;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

/**
 * The agent a project uses, picked in its side pane. Each project has its own container, so each picks
 * its own agent. Kept in the workspace file: it is a personal choice, not shared through version control.
 */
@State(
        name = "CageyProjectSettings",
        storages = @Storage(StoragePathMacros.WORKSPACE_FILE)
)
public class ProjectAgentState implements PersistentStateComponent<ProjectAgentState.State> {

    public static class State {

        // Null until the project picks an agent; until then it uses the global default.
        public AgentBackend agent;
    }

    private State state = new State();

    public static ProjectAgentState getInstance(Project project) {
        return project.getService(ProjectAgentState.class);
    }

    /** The project's agent, or the default for a project that has not picked one. */
    public static AgentBackend effectiveAgent(AgentBackend projectAgent, AgentBackend defaultAgent) {
        if (projectAgent != null) {
            return projectAgent;
        }
        return defaultAgent != null ? defaultAgent : AgentBackend.AGY;
    }

    @Override
    public @NotNull State getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull State loaded) {
        state = loaded;
    }
}
