package io.github.kadirmalak.cagey.conversation;

import io.github.kadirmalak.cagey.protocol.AgentBackend;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Keeps conversations in `<project>/.cagey/session.json`, one entry per agent, e.g.
 * `{"claude": {"sessionId": "…", "resumeCommand": "claude --resume …", "updatedAt": "…"}}`.
 * The resume command is there for continuing the conversation from a terminal.
 */
public class FileConversationStore implements ConversationStore {

    public static final String DIR_NAME = ".cagey";
    public static final String FILE_NAME = "session.json";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Supplier<String> projectBasePathFn;
    private final Clock clock;

    public FileConversationStore(Supplier<String> projectBasePathFn, Clock clock) {
        this.projectBasePathFn = projectBasePathFn;
        this.clock = clock;
    }

    public static String resumeCommand(AgentBackend agent, String sessionId) {
        return switch (agent) {
            case CLAUDE -> "claude --resume " + sessionId;
            case CODEX -> "codex resume " + sessionId;
            case AGY -> "agy --resume " + sessionId;
        };
    }

    @Override
    public String load(AgentBackend agent) throws IOException {
        Path file = file();
        // A project without a base path or without a saved file has nothing to resume.
        if (file == null || !Files.exists(file)) {
            return null;
        }
        JsonElement entry = read(file).get(agent.adapter());
        if (entry == null || !entry.isJsonObject()) {
            return null;
        }
        JsonElement id = entry.getAsJsonObject().get("sessionId");
        return id != null && id.isJsonPrimitive() && !id.getAsString().isBlank() ? id.getAsString() : null;
    }

    @Override
    public void save(AgentBackend agent, String sessionId) throws IOException {
        Path file = file();
        if (file == null) {
            return;
        }
        JsonObject root = Files.exists(file) ? read(file) : new JsonObject();
        JsonObject entry = new JsonObject();
        entry.addProperty("sessionId", sessionId);
        entry.addProperty("resumeCommand", resumeCommand(agent, sessionId));
        entry.addProperty("updatedAt", Instant.now(clock).toString());
        root.add(agent.adapter(), entry);
        write(file, root);
    }

    @Override
    public void clear(AgentBackend agent) throws IOException {
        Path file = file();
        if (file == null || !Files.exists(file)) {
            return;
        }
        JsonObject root = read(file);
        if (root.remove(agent.adapter()) != null) {
            write(file, root);
        }
    }

    private Path file() {
        String base = projectBasePathFn.get();
        return base == null || base.isBlank() ? null : Path.of(base, DIR_NAME, FILE_NAME);
    }

    private static JsonObject read(Path file) throws IOException {
        try {
            JsonElement root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (!root.isJsonObject()) {
                throw new IOException(file + " is not a JSON object.");
            }
            return root.getAsJsonObject();
        } catch (JsonParseException ex) {
            throw new IOException(file + " is not valid JSON: " + ex.getMessage(), ex);
        }
    }

    private static void write(Path file, JsonObject root) throws IOException {
        Path dir = file.getParent();
        Files.createDirectories(dir);
        Path ignore = dir.resolve(".gitignore");
        if (!Files.exists(ignore)) {
            // Session IDs are personal state; keep the whole folder out of version control.
            Files.writeString(ignore, "*\n", StandardCharsets.UTF_8);
        }
        // Write a sibling file and move it into place, so a crash never leaves half a file behind.
        Path tmp = Files.createTempFile(dir, FILE_NAME, ".tmp");
        try {
            Files.writeString(tmp, GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
