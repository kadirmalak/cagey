package io.github.kadirmalak.cagey.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kadirmalak.cagey.protocol.AgentBackend;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class FileConversationStoreTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T14:05:00Z"), ZoneOffset.UTC);

    @Rule
    public TemporaryFolder project = new TemporaryFolder();

    @Test
    public void Keeps_One_Conversation_Per_Agent() throws IOException {
        FileConversationStore store = new FileConversationStore(() -> project.getRoot().getPath(), CLOCK);

        store.save(AgentBackend.CLAUDE, "claude-old");
        store.save(AgentBackend.CODEX, "codex-thread");
        store.save(AgentBackend.CLAUDE, "claude-new");

        Path file = project.getRoot().toPath().resolve(".cagey/session.json");
        assertThat(JsonParser.parseString(Files.readString(file))).isEqualTo(JsonParser.parseString("""
                {
                  "claude": {
                    "sessionId": "claude-new",
                    "resumeCommand": "claude --resume claude-new",
                    "updatedAt": "2026-12-13T14:05:00Z"
                  },
                  "codex": {
                    "sessionId": "codex-thread",
                    "resumeCommand": "codex resume codex-thread",
                    "updatedAt": "2026-12-13T14:05:00Z"
                  }
                }
                """));
        assertThat(store.load(AgentBackend.CLAUDE)).isEqualTo("claude-new");
        assertThat(store.load(AgentBackend.AGY)).isNull();
        // The folder ignores itself so session IDs never end up in a commit.
        assertThat(Files.readString(file.resolveSibling(".gitignore"))).isEqualTo("*\n");
    }

    @Test
    public void Clear_Forgets_Only_That_Agent() throws IOException {
        FileConversationStore store = new FileConversationStore(() -> project.getRoot().getPath(), CLOCK);
        store.save(AgentBackend.CLAUDE, "claude-conversation");
        store.save(AgentBackend.AGY, "agy-conversation");

        store.clear(AgentBackend.CLAUDE);

        assertThat(store.load(AgentBackend.CLAUDE)).isNull();
        assertThat(store.load(AgentBackend.AGY)).isEqualTo("agy-conversation");
    }

    @Test
    public void Has_Nothing_To_Resume_Without_A_File_Or_Project() throws IOException {
        assertThat(new FileConversationStore(() -> project.getRoot().getPath(), CLOCK).load(AgentBackend.CLAUDE))
                .isNull();
        assertThat(new FileConversationStore(() -> null, CLOCK).load(AgentBackend.CLAUDE)).isNull();
    }

    @Test
    public void Reports_A_Corrupt_File() throws IOException {
        Path dir = Files.createDirectories(project.getRoot().toPath().resolve(".cagey"));
        Files.writeString(dir.resolve("session.json"), "{not json");
        FileConversationStore store = new FileConversationStore(() -> project.getRoot().getPath(), CLOCK);

        assertThatThrownBy(() -> store.load(AgentBackend.CLAUDE))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("is not valid JSON");
    }
}
