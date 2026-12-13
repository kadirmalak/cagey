package io.github.kadirmalak.cagey.ui;

import io.github.kadirmalak.cagey.docker.ContainerStopper;
import io.github.kadirmalak.cagey.conversation.ConversationStore;
import io.github.kadirmalak.cagey.prompt.PromptTemplateRenderer;
import io.github.kadirmalak.cagey.settings.SettingsState;
import io.github.kadirmalak.cagey.transport.AgentClient;
import io.github.kadirmalak.cagey.transport.AgentRequestHandle;
import io.github.kadirmalak.cagey.docker.ContainerLister;
import io.github.kadirmalak.cagey.docker.ContainerStarter;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.prompt.ExplainSelectionPrompt;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.AgentConfig;
import io.github.kadirmalak.cagey.protocol.AgentEvent;
import io.github.kadirmalak.cagey.protocol.AgentRequest;
import io.github.kadirmalak.cagey.protocol.CodeContext;
import io.github.kadirmalak.cagey.protocol.ProtocolConstants;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Pure state machine for the Cagey side pane.
 * External dependencies (Docker CLI, agent transport, settings persistence, VFS refresh, UI dispatch)
 * are injected so the entire session lifecycle is testable with fakes.
 */
public class SessionController {

    private static final int DEFAULT_MAX_HISTORY = 10;

    /** Keeps nothing, for callers that do not resume conversations across restarts. */
    private static final ConversationStore NO_CONVERSATION_STORE = new ConversationStore() {
        @Override
        public String load(AgentBackend agent) {
            return null;
        }

        @Override
        public void save(AgentBackend agent, String sessionId) {
        }

        @Override
        public void clear(AgentBackend agent) {
        }
    };

    public record SessionEntry(
            String id,
            ExplainSelectionPrompt preset,
            CodeContext context,
            String initialQuestion,
            String sentPrompt,
            ResolvedContainer target,
            String markdown,
            String status,
            String errorMessage,
            Long durationMs,
            boolean isRunning,
            List<String> modifiedFiles
    ) {
        public SessionEntry {
            modifiedFiles = modifiedFiles == null ? List.of() : List.copyOf(modifiedFiles);
        }

        public SessionEntry withStatus(String newStatus) {
            return new SessionEntry(
                    id,
                    preset,
                    context,
                    initialQuestion,
                    sentPrompt,
                    target,
                    markdown,
                    newStatus,
                    errorMessage,
                    durationMs,
                    isRunning,
                    modifiedFiles
            );
        }

        public SessionEntry withMarkdown(String newMarkdown) {
            return new SessionEntry(
                    id,
                    preset,
                    context,
                    initialQuestion,
                    sentPrompt,
                    target,
                    newMarkdown,
                    status,
                    errorMessage,
                    durationMs,
                    isRunning,
                    modifiedFiles
            );
        }

        public SessionEntry withRunning(boolean running, String newStatus) {
            return new SessionEntry(
                    id,
                    preset,
                    context,
                    initialQuestion,
                    sentPrompt,
                    target,
                    markdown,
                    newStatus,
                    errorMessage,
                    durationMs,
                    running,
                    modifiedFiles
            );
        }

        public SessionEntry withDone(
                long newDurationMs,
                List<String> newModifiedFiles,
                String newStatus
        ) {
            return new SessionEntry(
                    id,
                    preset,
                    context,
                    initialQuestion,
                    sentPrompt,
                    target,
                    markdown,
                    newStatus,
                    errorMessage,
                    newDurationMs,
                    false,
                    newModifiedFiles
            );
        }

        public SessionEntry withError(String newErrorMessage) {
            return new SessionEntry(
                    id,
                    preset,
                    context,
                    initialQuestion,
                    sentPrompt,
                    target,
                    markdown,
                    "Failed",
                    newErrorMessage,
                    durationMs,
                    false,
                    modifiedFiles
            );
        }
    }

    public record SessionViewState(
            ResolvedContainer resolvedContainer,
            List<SessionEntry> history,
            int currentIndex,
            CodeContext attachedContext,
            int focusQuestionInputCounter,
            String containerStatusMessage,
            // Which conversation the next question goes to; `updateState` keeps it current.
            String conversationStatus
    ) {
        public SessionViewState(
                ResolvedContainer resolvedContainer,
                List<SessionEntry> history,
                int currentIndex,
                CodeContext attachedContext,
                int focusQuestionInputCounter
        ) {
            this(
                    resolvedContainer,
                    history,
                    currentIndex,
                    attachedContext,
                    focusQuestionInputCounter,
                    /* containerStatusMessage = */ null
            );
        }

        public SessionViewState(
                ResolvedContainer resolvedContainer,
                List<SessionEntry> history,
                int currentIndex,
                CodeContext attachedContext,
                int focusQuestionInputCounter,
                String containerStatusMessage
        ) {
            this(
                    resolvedContainer,
                    history,
                    currentIndex,
                    attachedContext,
                    focusQuestionInputCounter,
                    containerStatusMessage,
                    /* conversationStatus = */ null
            );
        }

        SessionViewState withConversationStatus(String status) {
            return new SessionViewState(
                    resolvedContainer,
                    history,
                    currentIndex,
                    attachedContext,
                    focusQuestionInputCounter,
                    containerStatusMessage,
                    status
            );
        }

        public SessionViewState {
            history = history == null ? List.of() : List.copyOf(history);
        }

        public SessionEntry currentEntry() {
            if (currentIndex < 0 || currentIndex >= history.size()) {
                return null;
            }
            return history.get(currentIndex);
        }

        public CodeContext activeContext() {
            if (attachedContext != null) {
                return attachedContext;
            }
            SessionEntry entry = currentEntry();
            return entry != null ? entry.context() : null;
        }

        public boolean isRunning() {
            SessionEntry entry = currentEntry();
            return entry != null && entry.isRunning();
        }
    }

    private final Supplier<ResolvedContainer> resolveContainerFn;
    private final Supplier<AgentConfig> agentConfigFn;
    private final Supplier<String> promptTemplateFn;
    private final Function<ExplainSelectionPrompt, String> userPromptFn;
    private final ContainerLister containerLister;
    private final ContainerStarter containerStarter;
    private final ContainerStopper containerStopper;
    private final Predicate<AgentBackend> autoStartEnabledFn;
    private final Supplier<String> projectBasePathFn;
    private final AgentClient agentClient;
    private final Executor backgroundExecutor;
    private final Consumer<Runnable> runOnUiThread;
    private final Consumer<List<String>> onModifiedFiles;
    private final Supplier<String> idGenerator;
    private final ConversationStore conversationStore;
    private final int maxHistory;

    private final List<Consumer<SessionViewState>> listeners = new CopyOnWriteArrayList<>();
    private SessionViewState state;
    private AgentRequestHandle activeHandle;
    private String activeStreamToken;
    // Set by "New Conversation" and kept until the bridge reports the fresh conversation.
    private boolean newConversationPending;
    // The conversation the bridge last reported, so the header can say whether it is new or resumed.
    private AgentBackend liveBackend;
    private AgentEvent.Session liveSession;
    private AgentBackend activeBackend;
    // The request that asked the bridge to resume a stored conversation, until the bridge confirms it.
    private String resumingEntryId;
    private String storeError;
    private String conversationStatus;
    // Docker stop/start/check tasks run one after another: a question asked right after an agent switch
    // must not see the old container still running while its stop is in flight, and send to it.
    private CompletableFuture<Void> containerOps = CompletableFuture.completedFuture(null);
    // Read by queued Docker tasks on background threads.
    private volatile boolean disposed;

    public SessionController(
            Supplier<ResolvedContainer> resolveContainerFn,
            ContainerLister containerLister,
            AgentClient agentClient,
            Executor backgroundExecutor,
            Consumer<Runnable> runOnUiThread,
            Consumer<List<String>> onModifiedFiles
    ) {
        this(
                resolveContainerFn,
                AgentConfig::empty,
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                containerLister,
                (target, basePath, backend) -> ContainerStarter.StartResult.ok(),
                name -> ContainerStopper.StopResult.alreadyStopped(),
                backend -> false,
                () -> "",
                agentClient,
                backgroundExecutor,
                runOnUiThread,
                onModifiedFiles,
                () -> UUID.randomUUID().toString(),
                NO_CONVERSATION_STORE,
                DEFAULT_MAX_HISTORY
        );
    }

    public SessionController(
            Supplier<ResolvedContainer> resolveContainerFn,
            Supplier<AgentConfig> agentConfigFn,
            Supplier<String> promptTemplateFn,
            Function<ExplainSelectionPrompt, String> userPromptFn,
            ContainerLister containerLister,
            AgentClient agentClient,
            Executor backgroundExecutor,
            Consumer<Runnable> runOnUiThread,
            Consumer<List<String>> onModifiedFiles,
            Supplier<String> idGenerator,
            int maxHistory
    ) {
        this(
                resolveContainerFn,
                agentConfigFn,
                promptTemplateFn,
                userPromptFn,
                containerLister,
                (target, basePath, backend) -> ContainerStarter.StartResult.ok(),
                name -> ContainerStopper.StopResult.alreadyStopped(),
                backend -> false,
                () -> "",
                agentClient,
                backgroundExecutor,
                runOnUiThread,
                onModifiedFiles,
                idGenerator,
                NO_CONVERSATION_STORE,
                maxHistory
        );
    }

    public SessionController(
            Supplier<ResolvedContainer> resolveContainerFn,
            Supplier<AgentConfig> agentConfigFn,
            Supplier<String> promptTemplateFn,
            Function<ExplainSelectionPrompt, String> userPromptFn,
            ContainerLister containerLister,
            ContainerStarter containerStarter,
            Predicate<AgentBackend> autoStartEnabledFn,
            Supplier<String> projectBasePathFn,
            AgentClient agentClient,
            Executor backgroundExecutor,
            Consumer<Runnable> runOnUiThread,
            Consumer<List<String>> onModifiedFiles,
            Supplier<String> idGenerator,
            int maxHistory
    ) {
        this(
                resolveContainerFn,
                agentConfigFn,
                promptTemplateFn,
                userPromptFn,
                containerLister,
                containerStarter,
                name -> ContainerStopper.StopResult.alreadyStopped(),
                autoStartEnabledFn,
                projectBasePathFn,
                agentClient,
                backgroundExecutor,
                runOnUiThread,
                onModifiedFiles,
                idGenerator,
                NO_CONVERSATION_STORE,
                maxHistory
        );
    }

    public SessionController(
            Supplier<ResolvedContainer> resolveContainerFn,
            Supplier<AgentConfig> agentConfigFn,
            Supplier<String> promptTemplateFn,
            Function<ExplainSelectionPrompt, String> userPromptFn,
            ContainerLister containerLister,
            ContainerStarter containerStarter,
            ContainerStopper containerStopper,
            Predicate<AgentBackend> autoStartEnabledFn,
            Supplier<String> projectBasePathFn,
            AgentClient agentClient,
            Executor backgroundExecutor,
            Consumer<Runnable> runOnUiThread,
            Consumer<List<String>> onModifiedFiles,
            Supplier<String> idGenerator,
            ConversationStore conversationStore,
            int maxHistory
    ) {
        this.resolveContainerFn = resolveContainerFn;
        this.agentConfigFn = agentConfigFn;
        this.promptTemplateFn = promptTemplateFn;
        this.userPromptFn = userPromptFn;
        this.containerLister = containerLister;
        this.containerStarter = containerStarter;
        this.containerStopper = containerStopper;
        this.autoStartEnabledFn = autoStartEnabledFn;
        this.projectBasePathFn = projectBasePathFn;
        this.agentClient = agentClient;
        this.backgroundExecutor = backgroundExecutor;
        this.runOnUiThread = runOnUiThread;
        this.onModifiedFiles = onModifiedFiles;
        this.idGenerator = idGenerator;
        this.conversationStore = conversationStore;
        this.maxHistory = maxHistory;
        this.conversationStatus = describeConversation();
        this.state = new SessionViewState(
                resolveContainerFn.get(),
                List.of(),
                -1,
                /* attachedContext = */ null,
                0
        ).withConversationStatus(conversationStatus);
    }

    private static String formatSentPrompt(
            ExplainSelectionPrompt preset,
            String question,
            String userPrompt,
            String promptTemplate,
            CodeContext context
    ) {
        String effectiveUserPrompt = resolveUserPrompt(preset, question, userPrompt);
        // Without a selection there is nothing for the template's location/code sections to describe.
        if (context == null) {
            return effectiveUserPrompt;
        }

        String effectiveTemplate = promptTemplate != null && !promptTemplate.isBlank()
                ? promptTemplate
                : SettingsState.DEFAULT_PROMPT_TEMPLATE;
        return PromptTemplateRenderer.render(effectiveTemplate, effectiveUserPrompt, context);
    }

    public SessionViewState currentState() {
        return state;
    }

    public void addListener(Consumer<SessionViewState> listener) {
        listeners.add(listener);
        listener.accept(state);
    }

    public void removeListener(Consumer<SessionViewState> listener) {
        listeners.remove(listener);
    }

    public void refreshResolvedContainer() {
        // Settings may have switched the agent, whose saved conversation the header describes.
        conversationStatus = describeConversation();
        ResolvedContainer resolved = resolveContainerFn.get();
        updateState(s -> new SessionViewState(
                resolved,
                s.history(),
                s.currentIndex(),
                s.attachedContext(),
                s.focusQuestionInputCounter()
        ));
    }

    public void startProjectContainer() {
        ResolvedContainer target = resolveContainerFn.get();
        if (target == null) {
            target = state.resolvedContainer();
        }
        if (target == null) {
            return;
        }
        ResolvedContainer resolvedTarget = target;
        AgentBackend backend = agentConfigFn.get().backend();
        setContainerStatusMessage("Starting container '" + resolvedTarget.containerName() + "'...");
        runContainerOp(() -> {
            ContainerStarter.StartResult result =
                    containerStarter.startContainer(resolvedTarget, projectBasePathFn.get(), backend);
            runOnUiThread.accept(() -> reportStartResult(resolvedTarget, result));
        });
    }

    /**
     * Starts the container ahead of the first question, so that question does not wait for it.
     * Does nothing when auto-start is off, and leaves a running container alone.
     */
    public void prestartContainer() {
        AgentBackend backend = agentConfigFn.get().backend();
        if (!autoStartEnabledFn.test(backend)) {
            return;
        }
        ResolvedContainer resolved = resolveContainerFn.get();
        ResolvedContainer target = resolved != null ? resolved : state.resolvedContainer();
        if (target == null) {
            return;
        }
        runContainerOp(() -> {
            ContainerLister.ListResult listResult = containerLister.listRunningContainers();
            // Running already, or Docker is unreachable: the first question reports problems in its entry.
            if (!listResult.isSuccess() || listResult.containers().contains(target.containerName())) {
                return;
            }
            runOnUiThread.accept(() ->
                    setContainerStatusMessage("Starting container '" + target.containerName() + "'..."));
            ContainerStarter.StartResult result =
                    containerStarter.startContainer(target, projectBasePathFn.get(), backend);
            runOnUiThread.accept(() -> reportStartResult(target, result));
        });
    }

    private void reportStartResult(ResolvedContainer target, ContainerStarter.StartResult result) {
        if (result.success()) {
            setContainerStatusMessage("Container '" + target.containerName() + "' is running.");
        } else {
            setContainerStatusMessage("Failed to start '" + target.containerName() + "': " + result.message());
        }
    }

    public void stopProjectContainer() {
        ResolvedContainer target = resolveContainerFn.get();
        if (target == null) {
            target = state.resolvedContainer();
        }
        if (target == null) {
            setContainerStatusMessage("Cannot pick a container: the project has no base directory.");
            return;
        }
        cancelActive();
        String containerName = target.containerName();
        setContainerStatusMessage("Stopping container '" + containerName + "'...");
        runContainerOp(() -> {
            ContainerStopper.StopResult result = containerStopper.stopContainer(containerName);
            runOnUiThread.accept(() -> {
                if (!result.success()) {
                    setContainerStatusMessage("Failed to stop '" + containerName + "': " + result.message());
                } else if (result.wasRunning()) {
                    setContainerStatusMessage("Stopped container '" + containerName + "'.");
                } else {
                    setContainerStatusMessage("Container '" + containerName + "' is not running.");
                }
            });
        });
    }

    public void explainSelection(CodeContext context, ExplainSelectionPrompt preset) {
        startRequest(preset, context, "");
    }

    public void prepareQuestionForSelection(CodeContext context) {
        ResolvedContainer resolved = resolveContainerFn.get();
        updateState(s -> new SessionViewState(
                resolved,
                s.history(),
                s.currentIndex(),
                context,
                s.focusQuestionInputCounter() + 1
        ));
    }

    public void submitQuestion(String rawQuestion) {
        if (rawQuestion == null) {
            return;
        }
        String question = rawQuestion.trim();
        if (question.isEmpty()) {
            return;
        }

        CodeContext attached = state.attachedContext();
        if (attached != null) {
            updateState(s -> new SessionViewState(
                    s.resolvedContainer(),
                    s.history(),
                    s.currentIndex(),
                    /* attachedContext = */ null,
                    s.focusQuestionInputCounter()
            ));
            startRequest(ExplainSelectionPrompt.BASIC, attached, question);
            return;
        }

        // The container owns the agent's conversation, so each request can have its own pane entry and retry.
        startRequest(ExplainSelectionPrompt.BASIC, /* context = */ null, question);
    }

    /**
     * Reacts to another agent being picked. The container was started for one agent, so stop it,
     * then start it with the new agent's command; the next question resumes that agent's conversation.
     */
    public void switchAgent() {
        // A pending "New Conversation" belonged to the previous agent.
        newConversationPending = false;
        // Stopping the container ends the live conversation, even when switching back to its agent:
        // the next question resumes it from the store.
        liveBackend = null;
        liveSession = null;
        conversationStatus = describeConversation();
        stopProjectContainer();
        // Queued behind the stop.
        prestartContainer();
    }

    /** Forgets the selected agent's conversation; the next question starts a fresh one. */
    public void startNewConversation() {
        cancelActive();
        AgentBackend backend = agentConfigFn.get().backend();
        storeError = null;
        try {
            conversationStore.clear(backend);
        } catch (IOException ex) {
            storeError = "could not clear the saved conversation: " + ex.getMessage();
        }
        newConversationPending = true;
        liveBackend = null;
        liveSession = null;
        conversationStatus = describeConversation();
        updateState(s -> new SessionViewState(
                s.resolvedContainer(),
                List.of(),
                -1,
                /* attachedContext = */ null,
                s.focusQuestionInputCounter()
        ));
    }

    public void cancelActive() {
        AgentRequestHandle handle = activeHandle;
        activeHandle = null;
        activeStreamToken = null;
        if (handle != null) {
            handle.cancel();
        }

        int idx = state.currentIndex();
        SessionEntry entry = state.currentEntry();
        if (entry == null || !entry.isRunning()) {
            return;
        }
        replaceEntryAt(idx, e -> e.withRunning(false, "Cancelled"));
    }

    public void retryCurrent() {
        SessionEntry entry = state.currentEntry();
        if (entry == null) {
            return;
        }
        ResolvedContainer resolved = resolveContainerFn.get();
        ResolvedContainer target = resolved != null ? resolved : entry.target();
        executeNewEntry(target, entry.preset(), entry.context(), entry.initialQuestion());
    }

    public void selectPrevious() {
        if (state.currentIndex() > 0) {
            updateState(s -> new SessionViewState(
                    s.resolvedContainer(),
                    s.history(),
                    s.currentIndex() - 1,
                    s.attachedContext(),
                    s.focusQuestionInputCounter()
            ));
        }
    }

    public void selectNext() {
        if (state.currentIndex() >= 0 && state.currentIndex() < state.history().size() - 1) {
            updateState(s -> new SessionViewState(
                    s.resolvedContainer(),
                    s.history(),
                    s.currentIndex() + 1,
                    s.attachedContext(),
                    s.focusQuestionInputCounter()
            ));
        }
    }

    public void clearHistory() {
        cancelActive();
        updateState(s -> new SessionViewState(
                s.resolvedContainer(),
                List.of(),
                -1,
                /* attachedContext = */ null,
                s.focusQuestionInputCounter()
        ));
    }

    public void dispose() {
        disposed = true;
        if (activeHandle != null) {
            activeHandle.cancel();
        }
        activeHandle = null;
        activeStreamToken = null;
        listeners.clear();
    }

    private void startRequest(ExplainSelectionPrompt preset, CodeContext context, String question) {
        ResolvedContainer resolved = resolveContainerFn.get();
        ResolvedContainer target = resolved != null ? resolved : state.resolvedContainer();
        // The container name comes from the project directory, so there is nothing to run without one.
        if (target == null) {
            setContainerStatusMessage("Cannot pick a container: the project has no base directory.");
            return;
        }

        CodeContext adjusted = context != null ? context.withContainerWorkspacePath(target.workspacePath()) : null;
        executeNewEntry(target, preset, adjusted, question);
    }

    private void executeNewEntry(
            ResolvedContainer target,
            ExplainSelectionPrompt preset,
            CodeContext context,
            String question
    ) {
        cancelActive();

        String entryId = idGenerator.get();
        String safeQuestion = question != null ? question : "";
        String sentPrompt = formatSentPrompt(
                preset,
                safeQuestion,
                userPromptFn.apply(preset),
                promptTemplateFn.get(),
                context
        );

        SessionEntry entry = new SessionEntry(
                entryId,
                preset,
                context,
                safeQuestion,
                sentPrompt,
                target,
                "",
                "Connecting to " + target.containerName() + "...",
                /* errorMessage = */ null,
                /* durationMs = */ null,
                true,
                List.of()
        );

        List<SessionEntry> combined = new ArrayList<>(state.history());
        combined.add(entry);
        List<SessionEntry> updatedHistory = combined.size() > maxHistory
                ? List.copyOf(combined.subList(combined.size() - maxHistory, combined.size()))
                : List.copyOf(combined);

        updateState(s -> new SessionViewState(
                target,
                updatedHistory,
                updatedHistory.size() - 1,
                s.attachedContext(),
                s.focusQuestionInputCounter()
        ));

        AgentConfig config = agentConfigFn.get();
        activeBackend = config.backend();
        // A pending new conversation must not resume the old one, even if clearing the file failed.
        String storedId = newConversationPending ? null : loadStoredConversation(activeBackend);
        boolean knowsLiveConversation = liveSession != null && liveBackend == activeBackend;
        resumingEntryId = storedId != null && !knowsLiveConversation ? entryId : null;
        AgentRequest req = AgentRequest.create(
                entryId,
                ProtocolConstants.TOOL_EXPLAIN_SELECTION,
                sentPrompt,
                safeQuestion,
                context,
                config,
                storedId,
                newConversationPending
        );
        streamIntoEntry(entryId, target, req);
    }

    private void streamIntoEntry(String entryId, ResolvedContainer target, AgentRequest req) {
        String streamToken = idGenerator.get();
        activeStreamToken = streamToken;

        AgentBackend backend = req.config().backend();
        if (!autoStartEnabledFn.test(backend)) {
            // Still queued, so the request waits for a stop or manual start that is under way.
            runContainerOp(() -> runOnUiThread.accept(() -> {
                if (!streamToken.equals(activeStreamToken)) {
                    return;
                }
                sendToAgentClient(entryId, streamToken, target, req);
            }));
            return;
        }

        runContainerOp(() -> {
            ContainerLister.ListResult listResult = containerLister.listRunningContainers();
            if (!listResult.isSuccess()) {
                runOnUiThread.accept(() -> {
                    if (!streamToken.equals(activeStreamToken)) {
                        return;
                    }
                    activeStreamToken = null;
                    activeHandle = null;
                    String msg = listResult.errorMessage() != null
                            ? listResult.errorMessage()
                            : "Failed to check running Docker containers.";
                    handleAgentEvent(entryId, new AgentEvent.Error("DOCKER_UNAVAILABLE", msg));
                });
                return;
            }

            if (!listResult.containers().contains(target.containerName())) {
                runOnUiThread.accept(() -> {
                    if (!streamToken.equals(activeStreamToken)) {
                        return;
                    }
                    updateEntryById(
                            entryId,
                            e -> e.withStatus("Starting container '" + target.containerName() + "'...")
                    );
                });

                ContainerStarter.StartResult startResult =
                        containerStarter.startContainer(target, projectBasePathFn.get(), backend);
                if (!startResult.success()) {
                    runOnUiThread.accept(() -> {
                        if (!streamToken.equals(activeStreamToken)) {
                            return;
                        }
                        activeStreamToken = null;
                        activeHandle = null;
                        handleAgentEvent(
                                entryId,
                                new AgentEvent.Error("CONTAINER_START_FAILED", startResult.message())
                        );
                    });
                    return;
                }

                runOnUiThread.accept(() -> {
                    if (!streamToken.equals(activeStreamToken)) {
                        return;
                    }
                    updateEntryById(
                            entryId,
                            e -> e.withStatus("Container started. Connecting to " + target.containerName() + "...")
                    );
                });
            }

            runOnUiThread.accept(() -> {
                if (!streamToken.equals(activeStreamToken)) {
                    return;
                }
                sendToAgentClient(entryId, streamToken, target, req);
            });
        });
    }

    /** Queues a Docker task behind the previous one. Called on the UI thread, which owns the queue. */
    private void runContainerOp(Runnable task) {
        // A failed task must not block the ones queued after it.
        containerOps = containerOps
                .exceptionally(ex -> null)
                .thenRunAsync(() -> {
                    // The project is closing and stops its container; a queued start would bring it back.
                    if (!disposed) {
                        task.run();
                    }
                }, backgroundExecutor);
    }

    private void sendToAgentClient(
            String entryId,
            String streamToken,
            ResolvedContainer target,
            AgentRequest req
    ) {
        activeHandle = agentClient.send(
                target,
                req,
                event -> runOnUiThread.accept(() -> {
                    if (!streamToken.equals(activeStreamToken)) {
                        return;
                    }
                    handleAgentEvent(entryId, event);
                }),
                () -> runOnUiThread.accept(() -> {
                    if (!streamToken.equals(activeStreamToken)) {
                        return;
                    }
                    activeStreamToken = null;
                    activeHandle = null;
                    updateEntryById(entryId, entry -> entry.isRunning()
                            ? entry.withRunning(false, entry.status())
                            : entry);
                })
        );
    }

    private void setContainerStatusMessage(String message) {
        updateState(s -> new SessionViewState(
                s.resolvedContainer(),
                s.history(),
                s.currentIndex(),
                s.attachedContext(),
                s.focusQuestionInputCounter(),
                message
        ));
    }

    private void handleAgentEvent(String entryId, AgentEvent event) {
        if (event instanceof AgentEvent.Status status) {
            updateEntryById(entryId, e -> e.withStatus(status.message()));
        } else if (event instanceof AgentEvent.Delta delta) {
            updateEntryById(entryId, e -> e.withMarkdown(e.markdown() + delta.markdown()));
        } else if (event instanceof AgentEvent.Session session) {
            rememberConversation(session);
        } else if (event instanceof AgentEvent.Done done) {
            String doneStatus = done.durationMs() > 0
                    ? String.format(Locale.US, "Done in %.1fs", done.durationMs() / 1000.0)
                    : "Done";
            updateEntryById(
                    entryId,
                    e -> e.withDone(done.durationMs(), done.modifiedFiles(), doneStatus)
            );
            if (!done.modifiedFiles().isEmpty()) {
                onModifiedFiles.accept(done.modifiedFiles());
            }
        } else if (event instanceof AgentEvent.Error error) {
            String hint = entryId.equals(resumingEntryId)
                    ? " If the saved conversation can no longer be resumed, click New Conversation."
                    : "";
            updateEntryById(entryId, e -> e.withError(error.code() + ": " + error.message() + hint));
        }
    }

    private void updateEntryById(String entryId, UnaryOperator<SessionEntry> transform) {
        List<SessionEntry> history = state.history();
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i).id().equals(entryId)) {
                replaceEntryAt(i, transform);
                return;
            }
        }
    }

    private void replaceEntryAt(int index, UnaryOperator<SessionEntry> transform) {
        List<SessionEntry> history = state.history();
        if (index < 0 || index >= history.size()) {
            return;
        }
        List<SessionEntry> copy = new ArrayList<>(history);
        copy.set(index, transform.apply(copy.get(index)));
        List<SessionEntry> immutableCopy = List.copyOf(copy);
        updateState(s -> new SessionViewState(
                s.resolvedContainer(),
                immutableCopy,
                s.currentIndex(),
                s.attachedContext(),
                s.focusQuestionInputCounter()
        ));
    }

    private void rememberConversation(AgentEvent.Session session) {
        newConversationPending = false;
        resumingEntryId = null;
        liveBackend = activeBackend;
        liveSession = session;
        storeError = null;
        if (!session.sessionId().isBlank()) {
            try {
                conversationStore.save(activeBackend, session.sessionId());
            } catch (IOException ex) {
                storeError = "could not save the conversation: " + ex.getMessage();
            }
        }
        conversationStatus = describeConversation();
        updateState(UnaryOperator.identity());
    }

    private String loadStoredConversation(AgentBackend backend) {
        try {
            String stored = conversationStore.load(backend);
            storeError = null;
            return stored;
        } catch (IOException ex) {
            storeError = "could not read the saved conversation: " + ex.getMessage();
            return null;
        }
    }

    private String describeConversation() {
        AgentBackend backend = agentConfigFn.get().backend();
        String text;
        if (newConversationPending) {
            text = "New conversation starts with the next question";
        } else if (liveSession != null && liveBackend == backend) {
            String kind = switch (liveSession.origin()) {
                case "new" -> "New conversation";
                case "resumed" -> "Resumed conversation";
                default -> "Conversation";
            };
            text = kind + " " + liveSession.sessionId();
        } else {
            String stored = loadStoredConversation(backend);
            text = stored != null
                    ? "Next question resumes conversation " + stored
                    : "New conversation starts with the next question";
        }
        String status = backend + ": " + text;
        return storeError != null ? status + " (" + storeError + ")" : status;
    }

    private static String resolveUserPrompt(
            ExplainSelectionPrompt preset,
            String question,
            String userPrompt
    ) {
        // A typed question always wins over the preset's configured instructions.
        if (question != null && !question.isBlank()) {
            return question.trim();
        }
        if (userPrompt != null && !userPrompt.isBlank()) {
            return userPrompt.trim();
        }
        return preset.defaultPrompt();
    }

    private void updateState(UnaryOperator<SessionViewState> transform) {
        // Every state carries the cached conversation status, so transforms need not copy it.
        state = transform.apply(state).withConversationStatus(conversationStatus);
        SessionViewState snapshot = state;
        for (Consumer<SessionViewState> listener : listeners) {
            listener.accept(snapshot);
        }
    }
}
