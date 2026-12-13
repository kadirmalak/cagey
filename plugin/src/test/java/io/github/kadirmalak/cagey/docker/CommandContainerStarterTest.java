package io.github.kadirmalak.cagey.docker;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.settings.SettingsState;

import java.io.File;
import java.util.List;
import org.junit.Test;

public class CommandContainerStarterTest {

    @Test
    public void Default_Commands_Are_Blank() {
        // Users bring their own start command, so nothing runs until they configure one.
        SettingsState.State settings = new SettingsState.State();
        for (AgentBackend backend : AgentBackend.values()) {
            List<String> cmd = CommandContainerStarter.buildStartCommand(
                    settings.containerStartCommandFor(backend),
                    new ResolvedContainer("cagey_orders", "/workspace"),
                    "/Users/me/repos/orders",
                    "/Users/me"
            );

            assertThat(cmd).isEmpty();
        }
    }

    @Test
    public void Expands_Project_Workspace_Placeholders_And_Key_Value_Tilde() {
        List<String> cmd = CommandContainerStarter.buildStartCommand(
                "~/bin/start-agent DIR={projectPath} WS={containerWorkspace} CFG=~/cfg/agy.json NAME={containerName}",
                new ResolvedContainer("dev-1", "/workspace"),
                "/Users/kadir/proj",
                "/Users/kadir"
        );

        assertThat(cmd).containsExactly(
                "/Users/kadir/bin/start-agent",
                "DIR=/Users/kadir/proj",
                "WS=/workspace",
                "CFG=/Users/kadir/cfg/agy.json",
                "NAME=dev-1"
        );
    }

    @Test
    public void Joins_Multi_Line_Commands() {
        // Regression: `\` + line break used to become an argument of its own, which broke pasted shell commands.
        String command = """
                docker run -d \\
                  --name {containerName} \\
                  -v "{projectPath}:{containerWorkspace}"
                  img""";

        List<String> cmd = CommandContainerStarter.buildStartCommand(
                command, new ResolvedContainer("cagey_orders", "/workspace"), "/Users/me/orders", "/Users/me"
        );

        assertThat(cmd).containsExactly(
                "docker", "run", "-d", "--name", "cagey_orders", "-v", "/Users/me/orders:/workspace", "img"
        );
    }

    @Test
    public void Allows_Spaces_After_Line_Continuation() {
        // Pasted commands often keep spaces or tabs after the `\`; they used to turn it into an escaped space.
        String command = "docker run -d \\  \n  --name {containerName} \\\t\r\n  img";

        List<String> cmd = CommandContainerStarter.buildStartCommand(
                command, new ResolvedContainer("cagey_orders", "/workspace"), "/Users/me/orders", "/Users/me"
        );

        assertThat(cmd).containsExactly("docker", "run", "-d", "--name", "cagey_orders", "img");
    }

    @Test
    public void Formats_Command_For_Display() {
        // The Test button shows this; arguments with spaces or quotes must read as one argument each.
        String shown = CommandContainerStarter.formatCommand(List.of(
                "docker", "run", "-v", "/Users/me/My Project:/workspace", "-e", "A=\"x\"", ""
        ));

        assertThat(shown).isEqualTo("docker run -v \"/Users/me/My Project:/workspace\" -e \"A=\\\"x\\\"\" \"\"");
    }

    @Test
    public void Refuses_To_Start_Without_Project_Root_Directory() throws Exception {
        // Regression guard: without a project root the command used to inherit the IDE's cwd (often `/`).
        CommandContainerStarter starter = new CommandContainerStarter(
                backend -> "touch should-not-run",
                () -> "docker"
        );
        ResolvedContainer target = new ResolvedContainer("orders-agy", "/workspace");
        File regularFile = File.createTempFile("not-a-project", ".txt");
        regularFile.deleteOnExit();

        assertThat(starter.startContainer(target, /* projectBasePath = */ null, AgentBackend.AGY)).isEqualTo(
                ContainerStarter.StartResult.failure(
                        "Cannot run container start command: IntelliJ project root is unknown."
                )
        );
        assertThat(starter.startContainer(target, "  ", AgentBackend.AGY)).isEqualTo(
                ContainerStarter.StartResult.failure(
                        "Cannot run container start command: IntelliJ project root is unknown."
                )
        );
        assertThat(starter.startContainer(target, regularFile.getPath(), AgentBackend.AGY)).isEqualTo(
                ContainerStarter.StartResult.failure(
                        "Cannot run container start command: project root '" + regularFile.getPath()
                                + "' is not a directory."
                )
        );
    }

    @Test
    public void Prepends_Docker_Binary_Dir_To_Path_Once() {
        String sep = File.pathSeparator;
        String augmented = CommandContainerStarter.augmentPathWithDockerDir(
                "/usr/bin" + sep + "/bin",
                "/Users/kadir/.docker/bin/docker"
        );
        assertThat(augmented).isEqualTo("/Users/kadir/.docker/bin" + sep + "/usr/bin" + sep + "/bin");

        String alreadyPresent = CommandContainerStarter.augmentPathWithDockerDir(
                augmented,
                "/Users/kadir/.docker/bin/docker"
        );
        assertThat(alreadyPresent).isEqualTo(augmented);
    }
}
