package io.github.kadirmalak.cagey.docker;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kadirmalak.cagey.transport.DockerExecAgentClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DockerCliContainerFileInstallerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final byte[] SCRIPT = "print('bridge')\n".getBytes(StandardCharsets.UTF_8);

    /**
     * Runs the install command on this machine: drops `docker exec -i <container>` and runs the `sh -c` part,
     * so the real shell script is exercised against a temporary folder.
     */
    private static DockerExecAgentClient.ProcessStarter localShell(UnaryOperator<List<String>> tweak) {
        return cmd -> new ProcessBuilder(tweak.apply(new ArrayList<>(cmd.subList(4, cmd.size())))).start();
    }

    private static DockerCliContainerFileInstaller installer(DockerExecAgentClient.ProcessStarter starter) {
        return new DockerCliContainerFileInstaller(() -> "docker", starter, 10_000);
    }

    @Test
    public void Installs_Missing_File() throws Exception {
        Path target = tmp.getRoot().toPath().resolve("cagey-bridge-abc.py");

        ContainerFileInstaller.InstallResult result = installer(localShell(cmd -> cmd))
                .installIfMissing("cagey_orders", target.toString(), SCRIPT);

        assertThat(result).isEqualTo(ContainerFileInstaller.InstallResult.ok());
        assertThat(Files.readAllBytes(target)).isEqualTo(SCRIPT);
        // Only the installed file: the temporary copy was renamed, not left behind.
        assertThat(tmp.getRoot().list()).containsExactly("cagey-bridge-abc.py");
    }

    @Test
    public void Keeps_Existing_File() throws Exception {
        Path target = tmp.getRoot().toPath().resolve("cagey-bridge-abc.py");
        Files.writeString(target, "already here");

        ContainerFileInstaller.InstallResult result = installer(localShell(cmd -> cmd))
                .installIfMissing("cagey_orders", target.toString(), SCRIPT);

        // The hash in the path means an existing file is already the right content.
        assertThat(result).isEqualTo(ContainerFileInstaller.InstallResult.ok());
        assertThat(Files.readString(target)).isEqualTo("already here");
    }

    @Test
    public void Rejects_Truncated_Content() throws Exception {
        Path target = tmp.getRoot().toPath().resolve("cagey-bridge-abc.py");
        // Expecting one byte more than arrives stands in for a stream cut off mid-copy.
        UnaryOperator<List<String>> expectOneMoreByte = cmd -> {
            int last = cmd.size() - 1;
            cmd.set(last, String.valueOf(Integer.parseInt(cmd.get(last)) + 1));
            return cmd;
        };

        ContainerFileInstaller.InstallResult result = installer(localShell(expectOneMoreByte))
                .installIfMissing("cagey_orders", target.toString(), SCRIPT);

        assertThat(result.success()).isFalse();
        assertThat(result.message()).contains("could not write");
        // A partial bridge must never be installed: later requests would trust it.
        assertThat(tmp.getRoot().list()).isEmpty();
    }

    @Test
    public void Runs_Through_Docker_Exec_In_The_Container() throws Exception {
        List<List<String>> captured = new ArrayList<>();
        installer(cmd -> {
            captured.add(cmd);
            return new ProcessBuilder("true").start();
        }).installIfMissing("cagey_orders", "/tmp/cagey-bridge-abc.py", SCRIPT);

        assertThat(captured).containsExactly(List.of(
                "docker", "exec", "-i", "cagey_orders",
                "sh", "-c", DockerCliContainerFileInstaller.INSTALL_SCRIPT,
                "sh", "/tmp/cagey-bridge-abc.py", String.valueOf(SCRIPT.length)
        ));
    }
}
