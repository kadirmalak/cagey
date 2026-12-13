package io.github.kadirmalak.cagey.ui;

import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.settings.SettingsState;
import io.github.kadirmalak.cagey.settings.ProjectAgentState;
import io.github.kadirmalak.cagey.transport.BridgeScript;
import io.github.kadirmalak.cagey.transport.DockerExecAgentClient;
import io.github.kadirmalak.cagey.transport.DockerExecConfig;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import io.github.kadirmalak.cagey.conversation.FileConversationStore;
import io.github.kadirmalak.cagey.docker.CommandContainerStarter;
import io.github.kadirmalak.cagey.docker.DockerCliContainerFileInstaller;
import io.github.kadirmalak.cagey.docker.DockerCliContainerLister;
import io.github.kadirmalak.cagey.docker.DockerCliContainerStopper;
import io.github.kadirmalak.cagey.docker.ProjectContainerResolver;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.prompt.ExplainSelectionPrompt;
import io.github.kadirmalak.cagey.protocol.CodeContext;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;

public class SessionService implements Disposable {

    private static final Logger LOG = Logger.getInstance(SessionService.class);

    private final Project project;
    private final SessionController controller;
    private final DockerCliContainerStopper containerStopper;

    public SessionService(Project project) {
        this.project = project;
        Executor pooledExecutor = runnable -> ApplicationManager.getApplication().executeOnPooledThread(runnable);
        DockerCliContainerLister containerLister = new DockerCliContainerLister(
                () -> SettingsState.getInstance().getState().dockerExecutable
        );
        CommandContainerStarter containerStarter = new CommandContainerStarter(
                backend -> SettingsState.getInstance().getState().containerStartCommandFor(backend),
                () -> SettingsState.getInstance().getState().dockerExecutable
        );
        this.containerStopper = new DockerCliContainerStopper(
                () -> SettingsState.getInstance().getState().dockerExecutable,
                containerLister
        );
        DockerCliContainerFileInstaller fileInstaller = new DockerCliContainerFileInstaller(
                () -> SettingsState.getInstance().getState().dockerExecutable
        );
        DockerExecAgentClient agentClient = new DockerExecAgentClient(
                () -> {
                    SettingsState.State s = SettingsState.getInstance().getState();
                    return new DockerExecConfig(s.dockerExecutable, s.timeoutSeconds);
                },
                pooledExecutor,
                fileInstaller,
                BridgeScript.bundled()
        );

        this.controller = new SessionController(
                this::resolveCurrentContainer,
                () -> SettingsState.getInstance().getState().toAgentConfig(selectedAgent()),
                () -> SettingsState.getInstance().getState().effectivePromptTemplate(),
                preset -> SettingsState.getInstance().getState().userPromptFor(preset),
                containerLister,
                containerStarter,
                containerStopper,
                backend -> {
                    SettingsState.State s = SettingsState.getInstance().getState();
                    String command = s.containerStartCommandFor(backend);
                    return s.autoStartContainer && command != null && !command.isBlank();
                },
                project::getBasePath,
                agentClient,
                pooledExecutor,
                block -> {
                    Application app = ApplicationManager.getApplication();
                    if (app.isDispatchThread()) {
                        block.run();
                    } else {
                        app.invokeLater(() -> {
                            if (!project.isDisposed()) {
                                block.run();
                            }
                        });
                    }
                },
                this::refreshModifiedFiles,
                () -> UUID.randomUUID().toString(),
                new FileConversationStore(project::getBasePath, Clock.systemUTC()),
                10
        );
    }

    public AgentBackend selectedAgent() {
        return ProjectAgentState.effectiveAgent(
                ProjectAgentState.getInstance(project).getState().agent,
                SettingsState.getInstance().getState().backend
        );
    }

    /** Picks this project's agent and switches its container. Other projects keep theirs. */
    public void selectAgent(AgentBackend backend) {
        if (backend == null || backend == selectedAgent()) {
            return;
        }
        // The global default stays: a project still on it may have a container running that agent.
        ProjectAgentState.getInstance(project).getState().agent = backend;
        controller.switchAgent();
    }

    public static SessionService getInstance(Project project) {
        return project.getService(SessionService.class);
    }

    public SessionController getController() {
        return controller;
    }

    public ResolvedContainer resolveCurrentContainer() {
        SettingsState.State state = SettingsState.getInstance().getState();
        return ProjectContainerResolver.resolveContainer(project.getBasePath(), state.defaultContainerWorkspacePath);
    }

    public String resolveWorkspacePath() {
        ResolvedContainer resolved = resolveCurrentContainer();
        return resolved != null ? resolved.workspacePath() : null;
    }

    public void explainSelection(CodeContext context, ExplainSelectionPrompt preset) {
        controller.explainSelection(context, preset);
    }

    public void prepareQuestionForSelection(CodeContext context) {
        controller.prepareQuestionForSelection(context);
    }

    /** Runs when the project closes, including when the IDE exits. */
    @Override
    public void dispose() {
        controller.dispose();
        stopContainer();
    }

    private void stopContainer() {
        String name = ProjectContainerResolver.containerNameFor(project.getBasePath());
        if (name == null) {
            return;
        }
        try {
            containerStopper.stopDetached(name);
        } catch (IOException ex) {
            LOG.warn("Could not stop container '" + name + "'", ex);
        }
    }

    private void refreshModifiedFiles(List<String> relativePaths) {
        String basePath = project.getBasePath();
        if (basePath == null) {
            return;
        }
        LocalFileSystem fs = LocalFileSystem.getInstance();
        List<VirtualFile> files = new ArrayList<>();
        for (String rel : relativePaths) {
            Path resolved = MarkdownLinkRenderer.resolveSafeProjectFile(basePath, rel);
            if (resolved == null) {
                continue;
            }
            VirtualFile vf = fs.refreshAndFindFileByNioFile(resolved);
            if (vf != null) {
                files.add(vf);
            }
        }
        if (!files.isEmpty()) {
            VfsUtil.markDirtyAndRefresh(true, false, false, files.toArray(VirtualFile[]::new));
        }
    }
}
