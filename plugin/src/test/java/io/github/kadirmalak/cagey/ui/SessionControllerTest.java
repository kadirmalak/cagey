package io.github.kadirmalak.cagey.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kadirmalak.cagey.transport.AgentRequestHandle;
import io.github.kadirmalak.cagey.conversation.ConversationStore;
import io.github.kadirmalak.cagey.docker.ContainerLister;
import io.github.kadirmalak.cagey.docker.ContainerStarter;
import io.github.kadirmalak.cagey.docker.ContainerStopper;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.prompt.ExplainSelectionPrompt;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.AgentConfig;
import io.github.kadirmalak.cagey.protocol.AgentEvent;
import io.github.kadirmalak.cagey.protocol.AgentRequest;
import io.github.kadirmalak.cagey.protocol.CodeContext;
import io.github.kadirmalak.cagey.settings.SettingsState;
import io.github.kadirmalak.cagey.transport.AgentClient;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.Test;

public class SessionControllerTest {

    private static final Executor DIRECT_EXECUTOR = Runnable::run;

    private static class FakeContainerLister implements ContainerLister {

        private final ListResult result;

        public FakeContainerLister(ListResult result) {
            this.result = result;
        }

        @Override
        public ListResult listRunningContainers() {
            return result;
        }
    }

    private static class FakeContainerStarter implements ContainerStarter {

        public final List<ResolvedContainer> startedTargets = new ArrayList<>();
        public final List<String> startedProjectPaths = new ArrayList<>();
        public final List<AgentBackend> startedBackends = new ArrayList<>();
        private final StartResult result;

        public FakeContainerStarter(StartResult result) {
            this.result = result;
        }

        @Override
        public StartResult startContainer(ResolvedContainer target, String projectBasePath, AgentBackend backend) {
            startedTargets.add(target);
            startedProjectPaths.add(projectBasePath);
            startedBackends.add(backend);
            return result;
        }
    }

    private static class FakeContainerStopper implements ContainerStopper {

        public final List<String> stoppedNames = new ArrayList<>();
        private final StopResult result;

        public FakeContainerStopper(StopResult result) {
            this.result = result;
        }

        @Override
        public StopResult stopContainer(String containerName) {
            stoppedNames.add(containerName);
            return result;
        }
    }

    /** Keeps conversations in a map instead of `.cagey/session.json`. */
    private static class FakeConversationStore implements ConversationStore {

        public final Map<AgentBackend, String> saved = new EnumMap<>(AgentBackend.class);

        @Override
        public String load(AgentBackend agent) {
            return saved.get(agent);
        }

        @Override
        public void save(AgentBackend agent, String sessionId) {
            saved.put(agent, sessionId);
        }

        @Override
        public void clear(AgentBackend agent) {
            saved.remove(agent);
        }
    }

    private static class FakeAgentClient implements AgentClient {

        public static class RecordedCall {

            public final ResolvedContainer target;
            public final AgentRequest req;
            public final Consumer<AgentEvent> onEvent;
            public final Runnable onComplete;
            public boolean cancelled;

            public RecordedCall(
                    ResolvedContainer target,
                    AgentRequest req,
                    Consumer<AgentEvent> onEvent,
                    Runnable onComplete
            ) {
                this.target = target;
                this.req = req;
                this.onEvent = onEvent;
                this.onComplete = onComplete;
            }
        }

        public final List<RecordedCall> calls = new ArrayList<>();

        @Override
        public AgentRequestHandle send(
                ResolvedContainer target,
                AgentRequest req,
                Consumer<AgentEvent> onEvent,
                Runnable onComplete
        ) {
            RecordedCall call = new RecordedCall(target, req, onEvent, onComplete);
            calls.add(call);
            return () -> call.cancelled = true;
        }
    }

    @Test
    public void Streams_Explain_Selection_And_Sends_Follow_Up_As_New_Entry() {
        FakeContainerLister lister = new FakeContainerLister(ContainerLister.ListResult.success(List.of()));
        FakeAgentClient client = new FakeAgentClient();
        List<List<String>> refreshedFiles = new ArrayList<>();
        AtomicInteger idSeq = new AtomicInteger();

        AgentConfig configuredAgent = new AgentConfig("flash", "low");
        SessionController controller = new SessionController(
                () -> new ResolvedContainer("dev-agy", "/workspace"),
                () -> configuredAgent,
                () -> "{user_prompt}\n\nLocation: `{location}`\n```\n{selection}\n```",
                preset -> "Instructions for " + preset.label(),
                lister,
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                refreshedFiles::add,
                () -> "id-" + idSeq.incrementAndGet(),
                10
        );

        controller.explainSelection(sampleContext(), ExplainSelectionPrompt.BASIC);
        assertThat(client.calls).hasSize(1);
        FakeAgentClient.RecordedCall firstCall = client.calls.get(0);
        assertThat(firstCall.req.tool()).isEqualTo("explain_selection");
        assertThat(firstCall.req.prompt())
                .isEqualTo(controller.currentState().currentEntry().sentPrompt())
                .isEqualTo("""
                        Instructions for Basic

                        Location: `src/OrderController.java:10-20`
                        ```
                        void create() {}
                        ```""");
        assertThat(firstCall.req.config()).isEqualTo(configuredAgent);

        firstCall.onEvent.accept(new AgentEvent.Status("Reading OrderService.java..."));
        firstCall.onEvent.accept(new AgentEvent.Delta("Handles order creation."));
        firstCall.onEvent.accept(new AgentEvent.Done(1500L, List.of("src/OrderController.java")));
        firstCall.onComplete.run();

        SessionController.SessionEntry afterFirst = controller.currentState().currentEntry();
        assertThat(afterFirst).isNotNull();
        assertThat(afterFirst.isRunning()).isFalse();
        assertThat(afterFirst.sentPrompt())
                .contains("Instructions for Basic")
                .contains("`src/OrderController.java:10-20`")
                .contains("```\nvoid create() {}\n```");
        assertThat(afterFirst.markdown()).isEqualTo("Handles order creation.");
        assertThat(refreshedFiles).containsExactly(List.of("src/OrderController.java"));

        // The container continues its own conversation, so a follow-up is just the raw question.
        controller.submitQuestion("Who calls it?");
        assertThat(client.calls).hasSize(2);
        FakeAgentClient.RecordedCall followUpCall = client.calls.get(1);
        assertThat(followUpCall.req.prompt()).isEqualTo("Who calls it?");
        assertThat(followUpCall.req.question()).isEqualTo("Who calls it?");
        assertThat(followUpCall.req.context()).isNull();
        assertThat(followUpCall.req.config()).isEqualTo(configuredAgent);

        followUpCall.onEvent.accept(new AgentEvent.Delta("Router calls it."));
        followUpCall.onEvent.accept(new AgentEvent.Done(800L, List.of()));
        followUpCall.onComplete.run();

        assertThat(controller.currentState().history()).hasSize(2);
        assertThat(controller.currentState().currentEntry().markdown()).isEqualTo("Router calls it.");
    }

    @Test
    public void Reports_Missing_Container_Without_Sending() {
        // A project without a base directory has no name to derive a container from.
        FakeAgentClient client = new FakeAgentClient();
        SessionController controller = new SessionController(
                () -> null,
                new FakeContainerLister(ContainerLister.ListResult.success(List.of())),
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                }
        );

        controller.explainSelection(sampleContext(), ExplainSelectionPrompt.HELP);

        assertThat(client.calls).isEmpty();
        assertThat(controller.currentState().history()).isEmpty();
        assertThat(controller.currentState().containerStatusMessage())
                .isEqualTo("Cannot pick a container: the project has no base directory.");
    }

    @Test
    public void Ignores_Late_Events_After_Cancel() {
        FakeAgentClient client = new FakeAgentClient();
        SessionController controller = new SessionController(
                () -> new ResolvedContainer("dev-agy", "/workspace"),
                new FakeContainerLister(ContainerLister.ListResult.success(List.of())),
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                }
        );

        controller.explainSelection(sampleContext(), ExplainSelectionPrompt.BASIC);
        FakeAgentClient.RecordedCall call = client.calls.get(0);
        call.onEvent.accept(new AgentEvent.Delta("Partial "));

        controller.cancelActive();
        assertThat(call.cancelled).isTrue();
        assertThat(controller.currentState().isRunning()).isFalse();

        // Late chunk arriving from background thread after cancel must be ignored.
        call.onEvent.accept(new AgentEvent.Delta("ignored"));
        assertThat(controller.currentState().currentEntry().markdown()).isEqualTo("Partial ");
    }

    @Test
    public void Retry_Resends_The_Question_And_Clear_Empties_The_Pane() {
        FakeAgentClient client = new FakeAgentClient();
        AtomicInteger idSeq = new AtomicInteger();
        SessionController controller = new SessionController(
                () -> new ResolvedContainer("project-codex", "/workspace"),
                () -> new AgentConfig("", "", AgentBackend.CODEX),
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                new FakeContainerLister(ContainerLister.ListResult.success(List.of())),
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                },
                () -> "id-" + idSeq.incrementAndGet(),
                10
        );

        controller.explainSelection(sampleContext(), ExplainSelectionPrompt.BASIC);
        controller.submitQuestion("Tell me more");
        assertThat(client.calls.get(1).req.prompt()).isEqualTo("Tell me more");
        controller.retryCurrent();
        assertThat(client.calls.get(2).req.prompt()).isEqualTo("Tell me more");
        controller.clearHistory();
        assertThat(controller.currentState().history()).isEmpty();
        controller.submitQuestion("Continue");

        assertThat(client.calls).hasSize(4);
        assertThat(client.calls.get(3).req.prompt()).isEqualTo("Continue");
    }

    @Test
    public void Auto_Starts_With_The_Queued_Request_Backend() {
        FakeContainerLister lister = new FakeContainerLister(
                ContainerLister.ListResult.success(List.of("other-container"))
        );
        FakeContainerStarter starter = new FakeContainerStarter(ContainerStarter.StartResult.ok());
        FakeAgentClient client = new FakeAgentClient();
        AtomicReference<AgentConfig> config = new AtomicReference<>(
                new AgentConfig("", "", AgentBackend.CODEX)
        );
        List<Runnable> pending = new ArrayList<>();

        SessionController controller = new SessionController(
                () -> new ResolvedContainer("orders-codex", "/workspace"),
                config::get,
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                lister,
                starter,
                backend -> backend == AgentBackend.CODEX,
                () -> "/Users/kadir/repos/orders",
                client,
                pending::add,
                Runnable::run,
                files -> {
                },
                () -> "id-1",
                10
        );

        controller.explainSelection(sampleContext(), ExplainSelectionPrompt.BASIC);
        config.set(AgentConfig.empty());
        pending.remove(0).run();

        assertThat(starter.startedTargets).containsExactly(new ResolvedContainer("orders-codex", "/workspace"));
        assertThat(starter.startedProjectPaths).containsExactly("/Users/kadir/repos/orders");
        assertThat(starter.startedBackends).containsExactly(AgentBackend.CODEX);
        assertThat(client.calls).singleElement().satisfies(call ->
                assertThat(call.req.config().backend()).isEqualTo(AgentBackend.CODEX)
        );

        controller.startProjectContainer();
        pending.remove(0).run();
        assertThat(starter.startedBackends).containsExactly(AgentBackend.CODEX, AgentBackend.AGY);
    }

    @Test
    public void Skips_Auto_Start_When_Container_Is_Already_Running() {
        FakeContainerLister lister = new FakeContainerLister(
                ContainerLister.ListResult.success(List.of("orders-agy"))
        );
        FakeContainerStarter starter = new FakeContainerStarter(ContainerStarter.StartResult.ok());
        FakeAgentClient client = new FakeAgentClient();

        SessionController controller = new SessionController(
                () -> new ResolvedContainer("orders-agy", "/workspace"),
                AgentConfig::empty,
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                lister,
                starter,
                backend -> true,
                () -> "/Users/kadir/repos/orders",
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                },
                () -> "id-1",
                10
        );

        controller.explainSelection(sampleContext(), ExplainSelectionPrompt.BASIC);

        assertThat(starter.startedTargets).isEmpty();
        assertThat(client.calls).hasSize(1);
    }

    @Test
    public void Reports_Error_And_Aborts_Request_When_Auto_Start_Fails() {
        FakeContainerLister lister = new FakeContainerLister(
                ContainerLister.ListResult.success(List.of())
        );
        FakeContainerStarter starter = new FakeContainerStarter(
                ContainerStarter.StartResult.failure("Makefile target failed")
        );
        FakeAgentClient client = new FakeAgentClient();

        SessionController controller = new SessionController(
                () -> new ResolvedContainer("orders-agy", "/workspace"),
                AgentConfig::empty,
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                lister,
                starter,
                backend -> true,
                () -> "/Users/kadir/repos/orders",
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                },
                () -> "id-1",
                10
        );

        controller.explainSelection(sampleContext(), ExplainSelectionPrompt.BASIC);

        assertThat(starter.startedTargets).hasSize(1);
        assertThat(client.calls).isEmpty();
        assertThat(controller.currentState().isRunning()).isFalse();
        assertThat(controller.currentState().currentEntry().errorMessage())
                .isEqualTo("CONTAINER_START_FAILED: Makefile target failed");
    }

    @Test
    public void Stop_Mapped_Container_Cancels_Active_Request_And_Handles_Already_Stopped() {
        FakeContainerStopper runningStopper = new FakeContainerStopper(ContainerStopper.StopResult.stopped());
        FakeAgentClient client = new FakeAgentClient();

        SessionController controller = new SessionController(
                () -> new ResolvedContainer("orders-agy", "/workspace"),
                AgentConfig::empty,
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                new FakeContainerLister(ContainerLister.ListResult.success(List.of("orders-agy"))),
                (target, basePath, backend) -> ContainerStarter.StartResult.ok(),
                runningStopper,
                backend -> false,
                () -> "/Users/kadir/repos/orders",
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                },
                () -> "id-1",
                new FakeConversationStore(),
                10
        );

        controller.explainSelection(sampleContext(), ExplainSelectionPrompt.BASIC);
        controller.stopProjectContainer();

        assertThat(client.calls.get(0).cancelled).isTrue();
        assertThat(runningStopper.stoppedNames).containsExactly("orders-agy");
        assertThat(controller.currentState().containerStatusMessage()).isEqualTo("Stopped container 'orders-agy'.");

        // Benign no-op when container is not running.
        FakeContainerStopper idleStopper = new FakeContainerStopper(ContainerStopper.StopResult.alreadyStopped());
        SessionController idleController = new SessionController(
                () -> new ResolvedContainer("orders-agy", "/workspace"),
                AgentConfig::empty,
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                new FakeContainerLister(ContainerLister.ListResult.success(List.of())),
                (target, basePath, backend) -> ContainerStarter.StartResult.ok(),
                idleStopper,
                backend -> false,
                () -> "/Users/kadir/repos/orders",
                new FakeAgentClient(),
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                },
                () -> "id-2",
                new FakeConversationStore(),
                10
        );

        idleController.stopProjectContainer();
        assertThat(idleStopper.stoppedNames).containsExactly("orders-agy");
        assertThat(idleController.currentState().containerStatusMessage())
                .isEqualTo("Container 'orders-agy' is not running.");
    }

    @Test
    public void Resumes_Stored_Conversation_And_Starts_A_New_One_On_Request() {
        FakeAgentClient client = new FakeAgentClient();
        FakeConversationStore store = new FakeConversationStore();
        store.saved.put(AgentBackend.CLAUDE, "stored-conversation");
        store.saved.put(AgentBackend.CODEX, "codex-thread");
        AtomicInteger idSeq = new AtomicInteger();
        SessionController controller = claudeController(client, store, idSeq);
        assertThat(controller.currentState().conversationStatus())
                .isEqualTo("Claude: Next question resumes conversation stored-conversation");

        controller.submitQuestion("Where were we?");
        assertThat(client.calls.get(0).req.sessionId()).isEqualTo("stored-conversation");
        assertThat(client.calls.get(0).req.newConversation()).isFalse();
        client.calls.get(0).onEvent.accept(new AgentEvent.Session("stored-conversation", "resumed"));
        client.calls.get(0).onEvent.accept(new AgentEvent.Done(10L, List.of()));
        assertThat(controller.currentState().conversationStatus())
                .isEqualTo("Claude: Resumed conversation stored-conversation");

        controller.startNewConversation();
        // Only the selected agent's conversation is forgotten.
        assertThat(store.saved).containsExactly(Map.entry(AgentBackend.CODEX, "codex-thread"));
        assertThat(controller.currentState().history()).isEmpty();
        assertThat(controller.currentState().conversationStatus())
                .isEqualTo("Claude: New conversation starts with the next question");

        controller.submitQuestion("Fresh start");
        assertThat(client.calls.get(1).req.sessionId()).isEmpty();
        assertThat(client.calls.get(1).req.newConversation()).isTrue();
        client.calls.get(1).onEvent.accept(new AgentEvent.Session("fresh-conversation", "new"));
        assertThat(store.saved).containsEntry(AgentBackend.CLAUDE, "fresh-conversation");
        assertThat(controller.currentState().conversationStatus())
                .isEqualTo("Claude: New conversation fresh-conversation");

        controller.submitQuestion("Next");
        assertThat(client.calls.get(2).req.sessionId()).isEqualTo("fresh-conversation");
        assertThat(client.calls.get(2).req.newConversation()).isFalse();
    }

    @Test
    public void Switching_Agent_Stops_The_Container_And_Shows_That_Agents_Conversation() {
        FakeAgentClient client = new FakeAgentClient();
        FakeConversationStore store = new FakeConversationStore();
        store.saved.put(AgentBackend.CODEX, "codex-thread");
        FakeContainerStopper stopper = new FakeContainerStopper(ContainerStopper.StopResult.stopped());
        AtomicReference<AgentBackend> selected = new AtomicReference<>(AgentBackend.CLAUDE);
        SessionController controller = new SessionController(
                () -> new ResolvedContainer("cagey_orders", "/workspace"),
                () -> new AgentConfig("", "", selected.get()),
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                new FakeContainerLister(ContainerLister.ListResult.success(List.of("cagey_orders"))),
                (target, basePath, backend) -> ContainerStarter.StartResult.ok(),
                stopper,
                backend -> false,
                () -> "/Users/kadir/repos/orders",
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                },
                () -> "id-1",
                store,
                10
        );
        controller.submitQuestion("Hello");

        selected.set(AgentBackend.CODEX);
        controller.switchAgent();

        // The running container serves the old agent only, so it has to go.
        assertThat(client.calls.get(0).cancelled).isTrue();
        assertThat(stopper.stoppedNames).containsExactly("cagey_orders");
        assertThat(controller.currentState().conversationStatus())
                .isEqualTo("Codex: Next question resumes conversation codex-thread");
    }

    @Test
    public void Switching_Back_Resumes_Instead_Of_Showing_Live() {
        FakeAgentClient client = new FakeAgentClient();
        FakeConversationStore store = new FakeConversationStore();
        AtomicInteger ids = new AtomicInteger();
        AtomicReference<AgentBackend> selected = new AtomicReference<>(AgentBackend.CLAUDE);
        SessionController controller = new SessionController(
                () -> new ResolvedContainer("cagey_orders", "/workspace"),
                () -> new AgentConfig("", "", selected.get()),
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                new FakeContainerLister(ContainerLister.ListResult.success(List.of("cagey_orders"))),
                (target, basePath, backend) -> ContainerStarter.StartResult.ok(),
                new FakeContainerStopper(ContainerStopper.StopResult.stopped()),
                backend -> false,
                () -> "/Users/kadir/repos/orders",
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                },
                // Distinct IDs: errors are routed to the pane entry with the request's ID.
                () -> "id-" + ids.incrementAndGet(),
                store,
                10
        );
        controller.submitQuestion("Hello");
        client.calls.get(0).onEvent.accept(new AgentEvent.Session("claude-conversation", "new"));

        selected.set(AgentBackend.CODEX);
        controller.switchAgent();
        selected.set(AgentBackend.CLAUDE);
        controller.switchAgent();

        // The stop ended the live conversation, so the header must not still call it live.
        assertThat(controller.currentState().conversationStatus())
                .isEqualTo("Claude: Next question resumes conversation claude-conversation");

        // The next request resumes from the store, so a failure gets the New Conversation hint.
        controller.submitQuestion("Where were we?");
        client.calls.get(1).onEvent.accept(new AgentEvent.Error("AGENT_FAILED", "No conversation found."));
        assertThat(controller.currentState().currentEntry().errorMessage()).isEqualTo(
                "AGENT_FAILED: No conversation found. "
                        + "If the saved conversation can no longer be resumed, click New Conversation."
        );
    }

    /**
     * Holds background tasks until the test runs them, newest first: on a thread pool, a task submitted
     * later can finish first.
     */
    private static class FakeBackgroundExecutor implements Executor {

        private final List<Runnable> pending = new ArrayList<>();

        @Override
        public void execute(Runnable task) {
            pending.add(task);
        }

        public void runAllNewestFirst() {
            while (!pending.isEmpty()) {
                pending.remove(pending.size() - 1).run();
            }
        }
    }

    /** Docker whose containers start and stop for real in a set, so listing reflects earlier tasks. */
    private static class FakeDocker implements ContainerLister, ContainerStarter, ContainerStopper {

        public final Set<String> running = new HashSet<>();
        public final List<AgentBackend> startedBackends = new ArrayList<>();

        @Override
        public ListResult listRunningContainers() {
            return ListResult.success(List.copyOf(running));
        }

        @Override
        public StartResult startContainer(ResolvedContainer target, String projectBasePath, AgentBackend backend) {
            running.add(target.containerName());
            startedBackends.add(backend);
            return StartResult.ok();
        }

        @Override
        public StopResult stopContainer(String containerName) {
            return running.remove(containerName) ? StopResult.stopped() : StopResult.alreadyStopped();
        }
    }

    /** A controller with auto-start on, wired to the fake Docker and executor. */
    private static SessionController autoStartController(
            FakeDocker docker,
            Executor background,
            AtomicReference<AgentBackend> selected,
            FakeAgentClient client
    ) {
        return new SessionController(
                () -> new ResolvedContainer("cagey_orders", "/workspace"),
                () -> new AgentConfig("", "", selected.get()),
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                docker,
                docker,
                docker,
                backend -> true,
                () -> "/Users/kadir/repos/orders",
                client,
                background,
                Runnable::run,
                files -> {
                },
                () -> "id-1",
                new FakeConversationStore(),
                10
        );
    }

    @Test
    public void Switch_Starts_The_New_Agents_Container() {
        FakeDocker docker = new FakeDocker();
        docker.running.add("cagey_orders");
        FakeBackgroundExecutor background = new FakeBackgroundExecutor();
        AtomicReference<AgentBackend> selected = new AtomicReference<>(AgentBackend.CLAUDE);
        SessionController controller =
                autoStartController(docker, background, selected, new FakeAgentClient());

        selected.set(AgentBackend.CODEX);
        controller.switchAgent();
        background.runAllNewestFirst();

        // Started after the stop, without waiting for a question.
        assertThat(docker.running).containsExactly("cagey_orders");
        assertThat(docker.startedBackends).containsExactly(AgentBackend.CODEX);
        assertThat(controller.currentState().containerStatusMessage())
                .isEqualTo("Container 'cagey_orders' is running.");
    }

    @Test
    public void Prestart_Leaves_Running_Container_Alone() {
        FakeDocker docker = new FakeDocker();
        docker.running.add("cagey_orders");
        SessionController controller = autoStartController(
                docker, DIRECT_EXECUTOR, new AtomicReference<>(AgentBackend.CLAUDE), new FakeAgentClient());

        controller.prestartContainer();

        assertThat(docker.startedBackends).isEmpty();
    }

    @Test
    public void Closing_Project_Drops_Queued_Start() {
        FakeDocker docker = new FakeDocker();
        FakeBackgroundExecutor background = new FakeBackgroundExecutor();
        SessionController controller = autoStartController(
                docker, background, new AtomicReference<>(AgentBackend.CLAUDE), new FakeAgentClient());

        controller.prestartContainer();
        controller.dispose();
        background.runAllNewestFirst();

        // The closing project stops its container; a late start would leave it running.
        assertThat(docker.startedBackends).isEmpty();
    }

    @Test
    public void Question_After_Switch_Waits_For_The_Stop() {
        FakeAgentClient client = new FakeAgentClient();
        FakeDocker docker = new FakeDocker();
        docker.running.add("cagey_orders");
        FakeBackgroundExecutor background = new FakeBackgroundExecutor();
        AtomicReference<AgentBackend> selected = new AtomicReference<>(AgentBackend.CLAUDE);
        SessionController controller = new SessionController(
                () -> new ResolvedContainer("cagey_orders", "/workspace"),
                () -> new AgentConfig("", "", selected.get()),
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                docker,
                docker,
                docker,
                backend -> true,
                () -> "/Users/kadir/repos/orders",
                client,
                background,
                Runnable::run,
                files -> {
                },
                () -> "id-1",
                new FakeConversationStore(),
                10
        );

        selected.set(AgentBackend.CODEX);
        controller.switchAgent();
        controller.submitQuestion("Hello");
        background.runAllNewestFirst();

        // Before the fix, the question's container check ran before the stop, found the Claude
        // container still running and sent the Codex request into it.
        assertThat(docker.startedBackends).containsExactly(AgentBackend.CODEX);
        assertThat(client.calls).hasSize(1);
        assertThat(client.calls.get(0).req.config().backend()).isEqualTo(AgentBackend.CODEX);
    }

    @Test
    public void Suggests_New_Conversation_When_Resuming_Fails() {
        FakeAgentClient client = new FakeAgentClient();
        FakeConversationStore store = new FakeConversationStore();
        store.saved.put(AgentBackend.CLAUDE, "deleted-conversation");
        SessionController controller = claudeController(client, store, new AtomicInteger());

        controller.submitQuestion("Where were we?");
        client.calls.get(0).onEvent.accept(new AgentEvent.Error("AGENT_FAILED", "No conversation found."));

        assertThat(controller.currentState().currentEntry().errorMessage()).isEqualTo(
                "AGENT_FAILED: No conversation found. "
                        + "If the saved conversation can no longer be resumed, click New Conversation."
        );
    }

    private static SessionController claudeController(
            FakeAgentClient client,
            FakeConversationStore store,
            AtomicInteger idSeq
    ) {
        return new SessionController(
                () -> new ResolvedContainer("cagey_orders", "/workspace"),
                () -> new AgentConfig("", "", AgentBackend.CLAUDE),
                () -> SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt::defaultPrompt,
                new FakeContainerLister(ContainerLister.ListResult.success(List.of("cagey_orders"))),
                (target, basePath, backend) -> ContainerStarter.StartResult.ok(),
                name -> ContainerStopper.StopResult.alreadyStopped(),
                backend -> false,
                () -> "/Users/kadir/repos/orders",
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                },
                () -> "id-" + idSeq.incrementAndGet(),
                store,
                10
        );
    }

    @Test
    public void Fills_User_Prompt_With_Question_And_Sends_Raw_Question_Without_Context() {
        FakeAgentClient client = new FakeAgentClient();
        SessionController controller = new SessionController(
                () -> new ResolvedContainer("dev-agy", "/workspace"),
                AgentConfig::empty,
                () -> "Q: {user_prompt}\nFile: {relativePath} ({lines})\n```\n{selection}\n```",
                // Explain instructions must not leak into question prompts.
                preset -> "Explain instructions",
                new FakeContainerLister(ContainerLister.ListResult.success(List.of())),
                client,
                DIRECT_EXECUTOR,
                Runnable::run,
                files -> {
                },
                () -> "id-ask",
                10
        );

        controller.prepareQuestionForSelection(sampleContext());
        controller.submitQuestion("Is this thread-safe?");

        assertThat(client.calls).hasSize(1);
        FakeAgentClient.RecordedCall askCall = client.calls.get(0);
        assertThat(askCall.req.tool()).isEqualTo("explain_selection");
        assertThat(askCall.req.prompt()).isEqualTo("""
                Q: Is this thread-safe?
                File: src/OrderController.java (10-20)
                ```
                void create() {}
                ```""");

        // Submitting a question with no selection context and no active conversation sends the raw question.
        controller.clearHistory();
        controller.submitQuestion("Summarize this repository.");
        assertThat(client.calls).hasSize(2);
        assertThat(client.calls.get(1).req.prompt()).isEqualTo("Summarize this repository.");
    }

    private CodeContext sampleContext() {
        return new CodeContext(
                "src/OrderController.java",
                "/workspace",
                10,
                20,
                "Java",
                "void create() {}",
                false
        );
    }
}
