package io.github.kadirmalak.cagey.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertTrue;

import io.github.kadirmalak.cagey.docker.ContainerFileInstaller;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.protocol.AgentEvent;
import io.github.kadirmalak.cagey.protocol.AgentRequest;
import io.github.kadirmalak.cagey.protocol.CodeContext;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class DockerExecAgentClientTest {

    private static final BridgeScript BRIDGE = BridgeScript.of("print('bridge')".getBytes(StandardCharsets.UTF_8));

    /** Records installs instead of running Docker, and answers with a fixed result. */
    private static class FakeContainerFileInstaller implements ContainerFileInstaller {

        public final List<String> installs = Collections.synchronizedList(new ArrayList<>());
        private final InstallResult result;

        FakeContainerFileInstaller(InstallResult result) {
            this.result = result;
        }

        @Override
        public InstallResult installIfMissing(String containerName, String path, byte[] content) {
            installs.add(containerName + ":" + path);
            return result;
        }
    }

    private static AgentRequest explainRequest() {
        return AgentRequest.create(
                "it-1",
                "explain_selection",
                "Explain this\n\nLocation: `src/App.java:1-4`",
                "Explain this",
                new CodeContext(
                        "src/App.java",
                        "/workspace",
                        1,
                        4,
                        "Java",
                        "void main() {}",
                        false
                )
        );
    }

    @Test
    public void Streams_End_To_End_With_Python_Bridge_Mock_Adapter() throws Exception {
        File bridgeScript = new File("../bridge/cagey_bridge.py").getCanonicalFile();
        assertTrue("Expected bridge script at " + bridgeScript, bridgeScript.isFile());

        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch doneLatch = new CountDownLatch(1);
        AtomicReference<List<String>> capturedCmd = new AtomicReference<>(List.of());
        FakeContainerFileInstaller installer = new FakeContainerFileInstaller(ContainerFileInstaller.InstallResult.ok());

        // Run the real Python bridge in mock mode while asserting the docker exec command shape.
        DockerExecAgentClient client = new DockerExecAgentClient(
                () -> new DockerExecConfig("docker", 15),
                runnable -> new Thread(runnable).start(),
                cmd -> {
                    capturedCmd.set(cmd);
                    return new ProcessBuilder("python3", bridgeScript.getAbsolutePath(), "--adapter", "mock").start();
                },
                installer,
                BRIDGE
        );

        client.send(
                new ResolvedContainer("my-agy-container", "/workspace"),
                explainRequest(),
                events::add,
                doneLatch::countDown
        );

        assertTrue("Timed out waiting for mock bridge stream", doneLatch.await(10, TimeUnit.SECONDS));
        assertThat(installer.installs).containsExactly("my-agy-container:" + BRIDGE.containerPath());
        assertThat(capturedCmd.get()).containsExactly(
                "docker",
                "exec",
                "-i",
                "-w",
                "/workspace",
                "my-agy-container",
                "python3",
                BRIDGE.containerPath(),
                "--adapter",
                "agy"
        );
        assertThat(events).isNotEmpty();
        assertThat(events.get(0)).isInstanceOf(AgentEvent.Status.class);
        assertThat(events)
                .anySatisfy(ev -> {
                    assertThat(ev).isInstanceOf(AgentEvent.Delta.class);
                    assertThat(((AgentEvent.Delta) ev).markdown()).contains("src/App.java:1-4");
                });
        assertThat(events.get(events.size() - 1)).isInstanceOf(AgentEvent.Done.class);
    }

    @Test
    public void Failed_Bridge_Install_Skips_The_Request() throws Exception {
        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch doneLatch = new CountDownLatch(1);
        List<List<String>> execs = Collections.synchronizedList(new ArrayList<>());
        DockerExecAgentClient client = new DockerExecAgentClient(
                () -> new DockerExecConfig("docker", 15),
                Runnable::run,
                cmd -> {
                    execs.add(cmd);
                    throw new AssertionError("The bridge must not run without its script.");
                },
                new FakeContainerFileInstaller(ContainerFileInstaller.InstallResult.failure("/tmp is read-only")),
                BRIDGE
        );

        client.send(new ResolvedContainer("cagey_orders", "/workspace"), explainRequest(), events::add, doneLatch::countDown);

        assertTrue(doneLatch.await(1, TimeUnit.SECONDS));
        assertThat(execs).isEmpty();
        assertThat(events).containsExactly(new AgentEvent.Error("BRIDGE_INSTALL_FAILED", "/tmp is read-only"));
    }

    @Test
    public void Bundles_The_Repository_Bridge() throws Exception {
        byte[] repoScript = Files.readAllBytes(new File("../bridge/cagey_bridge.py").toPath());

        assertThat(BridgeScript.bundled().content()).isEqualTo(repoScript);
    }

    @Test
    public void Bridge_Path_Changes_With_Content() {
        BridgeScript v1 = BridgeScript.of("v1".getBytes(StandardCharsets.UTF_8));
        BridgeScript v2 = BridgeScript.of("v2".getBytes(StandardCharsets.UTF_8));

        assertThat(v1.containerPath()).matches("/tmp/cagey-bridge-[0-9a-f]{12}\\.py");
        assertThat(v2.containerPath()).isNotEqualTo(v1.containerPath());
        assertThat(BridgeScript.of("v1".getBytes(StandardCharsets.UTF_8)).containerPath())
                .isEqualTo(v1.containerPath());
    }
}
