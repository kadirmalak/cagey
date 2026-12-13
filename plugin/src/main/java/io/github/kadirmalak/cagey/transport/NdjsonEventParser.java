package io.github.kadirmalak.cagey.transport;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import io.github.kadirmalak.cagey.protocol.AgentEvent;
import io.github.kadirmalak.cagey.protocol.AgentRequest;
import java.util.ArrayList;
import java.util.List;

public final class NdjsonEventParser {

    private static final Gson REQUEST_GSON = new GsonBuilder().serializeNulls().create();

    private NdjsonEventParser() {
    }

    public static String serializeRequest(AgentRequest req) {
        return REQUEST_GSON.toJson(req);
    }

    /**
     * Parses one NDJSON line emitted by `cagey_bridge.py`.
     * Returns `null` for blank lines or unknown event types (forward compatibility).
     */
    public static AgentEvent parseEventLine(String rawLine) {
        if (rawLine == null) {
            return null;
        }
        String line = rawLine.trim();
        if (line.isEmpty()) {
            return null;
        }

        JsonObject obj;
        try {
            JsonElement el = JsonParser.parseString(line);
            if (!el.isJsonObject()) {
                return new AgentEvent.Error("PROTOCOL_ERROR", "Expected JSON object, got: " + line);
            }
            obj = el.getAsJsonObject();
        } catch (JsonParseException ex) {
            return new AgentEvent.Error("PROTOCOL_ERROR", "Malformed NDJSON event: " + ex.getMessage());
        }

        String type = stringOrNull(obj, "type");
        if (type == null) {
            return null;
        }

        return switch (type) {
            case "status" -> new AgentEvent.Status(nonNull(stringOrNull(obj, "message")));
            case "delta" -> new AgentEvent.Delta(nonNull(stringOrNull(obj, "markdown")));
            case "session" -> new AgentEvent.Session(
                    nonNull(stringOrNull(obj, "sessionId")),
                    nonNull(stringOrNull(obj, "origin"))
            );
            case "done" -> new AgentEvent.Done(
                    longOrDefault(obj, "durationMs", 0L),
                    stringList(obj, "modifiedFiles")
            );
            case "error" -> {
                String code = stringOrNull(obj, "code");
                String msg = stringOrNull(obj, "message");
                yield new AgentEvent.Error(
                        code != null ? code : "AGENT_ERROR",
                        msg != null ? msg : "Unknown agent error"
                );
            }
            default -> null;
        };
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }

    private static String stringOrNull(JsonObject obj, String field) {
        JsonElement el = obj.get(field);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        try {
            return el.getAsString();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static long longOrDefault(JsonObject obj, String field, long defaultValue) {
        JsonElement el = obj.get(field);
        if (el == null || el.isJsonNull()) {
            return defaultValue;
        }
        try {
            return el.getAsLong();
        } catch (RuntimeException ex) {
            return defaultValue;
        }
    }

    private static List<String> stringList(JsonObject obj, String field) {
        JsonElement el = obj.get(field);
        if (el == null || !el.isJsonArray()) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        for (JsonElement item : el.getAsJsonArray()) {
            if (item == null || item.isJsonNull()) {
                continue;
            }
            try {
                items.add(item.getAsString());
            } catch (RuntimeException ignored) {
                // Ignore non-string array entries defensively.
            }
        }
        return List.copyOf(items);
    }
}
