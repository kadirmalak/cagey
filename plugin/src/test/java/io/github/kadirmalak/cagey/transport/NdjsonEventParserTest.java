package io.github.kadirmalak.cagey.transport;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.protocol.AgentConfig;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.AgentEvent;
import io.github.kadirmalak.cagey.protocol.AgentRequest;
import io.github.kadirmalak.cagey.protocol.CodeContext;
import java.util.List;
import org.junit.Test;

public class NdjsonEventParserTest {

    @Test
    public void Parses_All_Standard_Bridge_Events() {
        assertThat(NdjsonEventParser.parseEventLine(
                """
                {"type":"status","message":"Reading src/App.java..."}
                """
        )).isEqualTo(new AgentEvent.Status("Reading src/App.java..."));

        assertThat(NdjsonEventParser.parseEventLine(
                """
                {"type":"delta","markdown":"Hello `world`"}
                """
        )).isEqualTo(new AgentEvent.Delta("Hello `world`"));

        assertThat(NdjsonEventParser.parseEventLine(
                """
                {"type":"session","sessionId":"sess-1","origin":"resumed"}
                """
        )).isEqualTo(new AgentEvent.Session("sess-1", "resumed"));

        assertThat(NdjsonEventParser.parseEventLine(
                """
                {"type":"done","durationMs":2450,"modifiedFiles":["src/A.java","src/B.java"]}
                """
        )).isEqualTo(new AgentEvent.Done(2450L, List.of("src/A.java", "src/B.java")));

        assertThat(NdjsonEventParser.parseEventLine(
                """
                {"type":"error","code":"AGENT_FAILED","message":"agy exited 1"}
                """
        )).isEqualTo(new AgentEvent.Error("AGENT_FAILED", "agy exited 1"));
    }

    @Test
    public void Ignores_Blank_Lines_And_Unknown_Event_Types() {
        assertThat(NdjsonEventParser.parseEventLine("   ")).isNull();
        assertThat(NdjsonEventParser.parseEventLine(
                """
                {"type":"future_metric","tokens":123}
                """
        )).isNull();
    }

    @Test
    public void Returns_Protocol_Error_For_Malformed_Json() {
        AgentEvent ev = NdjsonEventParser.parseEventLine("{not valid json");
        assertThat(ev).isInstanceOf(AgentEvent.Error.class);
        assertThat(((AgentEvent.Error) ev).code()).isEqualTo("PROTOCOL_ERROR");
    }

    @Test
    public void Serializes_Request_And_Builds_Docker_Exec_Command() {
        AgentRequest req = AgentRequest.create(
                "req-1",
                "explain_selection",
                "Explain concisely.\n\nLocation: `src/Main.java:3-8`",
                "What calls this?",
                new CodeContext(
                        "src/Main.java",
                        "/workspace",
                        3,
                        8,
                        "Java",
                        "void main() {}",
                        false
                ),
                new AgentConfig("flash", "medium"),
                "sess-1",
                true
        );
        String json = NdjsonEventParser.serializeRequest(req);
        assertThat(json)
                .contains("\"tool\":\"explain_selection\"")
                .contains("\"prompt\":\"Explain concisely.\\n\\nLocation: `src/Main.java:3-8`\"")
                .contains("\"containerWorkspacePath\":\"/workspace\"")
                .contains("\"model\":\"flash\"")
                .contains("\"effort\":\"medium\"")
                .doesNotContain("\"mode\"")
                .contains("\"sessionId\":\"sess-1\"")
                .contains("\"newConversation\":true");

        List<String> cmd = DockerExecAgentClient.buildDockerExecCommand(
                new DockerExecConfig("/usr/local/bin/docker", 60),
                new ResolvedContainer("dev-agent", "/workspace"),
                AgentBackend.AGY,
                "/tmp/cagey-bridge-0123456789ab.py"
        );
        assertThat(cmd).containsExactly(
                "/usr/local/bin/docker",
                "exec",
                "-i",
                "-w",
                "/workspace",
                "dev-agent",
                "python3",
                "/tmp/cagey-bridge-0123456789ab.py",
                "--adapter",
                "agy"
        );
    }

    @Test
    public void Adds_Claude_Adapter_Without_Timeout_To_Docker_Command() {
        List<String> cmd = DockerExecAgentClient.buildDockerExecCommand(
                new DockerExecConfig("docker", 60),
                new ResolvedContainer("project-agent", "/workspace"),
                AgentBackend.CLAUDE,
                "/tmp/cagey-bridge-0123456789ab.py"
        );

        assertThat(cmd).containsExactly(
                "docker", "exec", "-i", "-w", "/workspace", "project-agent",
                "python3", "/tmp/cagey-bridge-0123456789ab.py", "--adapter", "claude"
        );
    }

    @Test
    public void Adds_Codex_Adapter_And_Timeout_To_Docker_Command() {
        List<String> cmd = DockerExecAgentClient.buildDockerExecCommand(
                new DockerExecConfig("docker", 60),
                new ResolvedContainer("project-agent", "/workspace"),
                AgentBackend.CODEX,
                "/tmp/cagey-bridge-0123456789ab.py"
        );

        assertThat(cmd).containsExactly(
                "docker", "exec", "-i", "-w", "/workspace", "project-agent",
                "python3", "/tmp/cagey-bridge-0123456789ab.py", "--adapter", "codex", "--timeout-seconds", "60"
        );
    }
}
