package io.github.kadirmalak.cagey.settings;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kadirmalak.cagey.docker.ContainerStarter;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.AgentConfig;
import io.github.kadirmalak.cagey.protocol.AgentEvent;
import io.github.kadirmalak.cagey.protocol.AgentRequest;
import io.github.kadirmalak.cagey.transport.AgentClient;
import io.github.kadirmalak.cagey.transport.AgentRequestHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.Test;

public class ConnectionCheckTest {

    private static final ResolvedContainer TEST_CONTAINER = new ResolvedContainer("test_cagey_orders", "/workspace");
    private static final AgentConfig CLAUDE = new AgentConfig("opus", "high", AgentBackend.CLAUDE);

    /** Records each start and answers with a fixed result. */
    private static class FakeContainerStarter implements ContainerStarter {
        final List<String> started = new ArrayList<>();
        final StartResult result;

        FakeContainerStarter(StartResult result) {
            this.result = result;
        }

        @Override
        public StartResult startContainer(ResolvedContainer target, String projectBasePath, AgentBackend backend) {
            started.add(target.containerName() + " " + projectBasePath + " " + backend.name());
            return result;
        }
    }

    /** Records each request and replays fixed events synchronously, as the real client does on a direct executor. */
    private static class FakeAgentClient implements AgentClient {
        final List<AgentRequest> requests = new ArrayList<>();
        final List<String> targets = new ArrayList<>();
        final List<AgentEvent> events;

        FakeAgentClient(AgentEvent... events) {
            this.events = List.of(events);
        }

        @Override
        public AgentRequestHandle send(
                ResolvedContainer target, AgentRequest req, Consumer<AgentEvent> onEvent, Runnable onComplete
        ) {
            targets.add(target.containerName());
            requests.add(req);
            events.forEach(onEvent);
            onComplete.run();
            return () -> {
            };
        }
    }

    @Test
    public void Uses_A_Separate_Container() {
        ResolvedContainer real = new ResolvedContainer("cagey_orders", "/src");

        assertThat(ConnectionCheck.testContainer(real)).isEqualTo(new ResolvedContainer("test_cagey_orders", "/src"));
    }

    @Test
    public void Starts_Asks_And_Removes() throws Exception {
        FakeContainerStarter starter = new FakeContainerStarter(ContainerStarter.StartResult.ok());
        FakeAgentClient client = new FakeAgentClient(
                new AgentEvent.Delta("O"), new AgentEvent.Delta("K\n"), new AgentEvent.Done(0L, List.of())
        );
        List<String> removed = new ArrayList<>();

        ConnectionCheck.Result result = new ConnectionCheck(starter, client, removed::add)
                .run(TEST_CONTAINER, "/Users/me/orders", CLAUDE);

        assertThat(result).isEqualTo(new ConnectionCheck.Result(true, "OK"));
        assertThat(starter.started).containsExactly("test_cagey_orders /Users/me/orders CLAUDE");
        assertThat(client.targets).containsExactly("test_cagey_orders");
        // The page's current model and effort are what gets tested.
        assertThat(client.requests.get(0).config()).isEqualTo(CLAUDE);
        assertThat(client.requests.get(0).prompt()).isEqualTo(ConnectionCheck.QUESTION);
        // Once for a leftover from an earlier test, once to clean up.
        assertThat(removed).containsExactly("test_cagey_orders", "test_cagey_orders");
    }

    @Test
    public void Reports_A_Failed_Start_And_Still_Removes() throws Exception {
        FakeContainerStarter starter = new FakeContainerStarter(
                ContainerStarter.StartResult.failure("Unable to find image 'container_image:latest'")
        );
        FakeAgentClient client = new FakeAgentClient();
        List<String> removed = new ArrayList<>();

        ConnectionCheck.Result result = new ConnectionCheck(starter, client, removed::add)
                .run(TEST_CONTAINER, "/Users/me/orders", CLAUDE);

        assertThat(result).isEqualTo(new ConnectionCheck.Result(
                false, "The start command failed:\n\nUnable to find image 'container_image:latest'"
        ));
        assertThat(client.requests).isEmpty();
        // A command can fail after creating the container, so cleanup runs anyway.
        assertThat(removed).containsExactly("test_cagey_orders", "test_cagey_orders");
    }

    @Test
    public void Reports_An_Agent_Error() throws Exception {
        FakeContainerStarter starter = new FakeContainerStarter(ContainerStarter.StartResult.ok());
        FakeAgentClient client = new FakeAgentClient(
                new AgentEvent.Error("CODEX_AUTH_REQUIRED", "Authenticate Codex as the container user with codex login.")
        );
        List<String> removed = new ArrayList<>();

        ConnectionCheck.Result result = new ConnectionCheck(starter, client, removed::add)
                .run(TEST_CONTAINER, "/Users/me/orders", CLAUDE);

        assertThat(result).isEqualTo(new ConnectionCheck.Result(
                false,
                "The container started, but the agent failed (CODEX_AUTH_REQUIRED):\n\n"
                        + "Authenticate Codex as the container user with codex login."
        ));
        assertThat(removed).containsExactly("test_cagey_orders", "test_cagey_orders");
    }
}
