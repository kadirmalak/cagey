package io.github.kadirmalak.cagey.settings;

import com.google.gson.Gson;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** An agent's selectable models and their efforts, loaded from {@code /<agent>.json}. */
public final class AgentCatalog {

    private static final Gson GSON = new Gson();

    private final List<ModelOption> models;
    private final Map<String, ModelOption> byId;
    // Offered for a model missing from the list, e.g. a custom ID typed into the combo box.
    private final List<String> defaultEfforts;

    private static class RawCatalog {

        List<RawModelEntry> models;
        List<String> defaultEfforts;
    }

    private static class RawModelEntry {

        String id;
        String name;
        String description;
        List<String> efforts;
    }

    public record ModelOption(
            String id,
            String name,
            String description,
            List<String> efforts
    ) {
        public ModelOption {
            efforts = efforts == null ? List.of() : List.copyOf(efforts);
        }
    }

    private AgentCatalog(List<ModelOption> models, List<String> defaultEfforts) {
        this.models = List.copyOf(models);
        this.defaultEfforts = List.copyOf(defaultEfforts);
        Map<String, ModelOption> map = new LinkedHashMap<>();
        for (ModelOption option : this.models) {
            map.put(option.id(), option);
        }
        this.byId = Map.copyOf(map);
    }

    public static AgentCatalog load(String resourcePath) {
        try (InputStream stream = AgentCatalog.class.getResourceAsStream(resourcePath)) {
            if (stream == null) {
                return new AgentCatalog(List.of(), List.of());
            }
            try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                return fromRaw(GSON.fromJson(reader, RawCatalog.class));
            }
        } catch (IOException ex) {
            return new AgentCatalog(List.of(), List.of());
        }
    }

    static AgentCatalog parseJson(String json) {
        return fromRaw(GSON.fromJson(json, RawCatalog.class));
    }

    public List<ModelOption> models() {
        return models;
    }

    public List<String> modelIdsWithDefault() {
        List<String> ids = new ArrayList<>(models.size() + 1);
        ids.add("");
        for (ModelOption option : models) {
            ids.add(option.id());
        }
        return List.copyOf(ids);
    }

    public ModelOption find(String modelId) {
        return modelId == null ? null : byId.get(modelId.trim());
    }

    public String displayNameFor(String modelId) {
        ModelOption option = find(modelId);
        if (option == null || option.name().isBlank()) {
            return modelId;
        }
        return option.name();
    }

    public List<String> effortsForModel(String modelId) {
        ModelOption option = find(modelId);
        List<String> efforts = option == null ? defaultEfforts : option.efforts();
        List<String> result = new ArrayList<>(efforts.size() + 1);
        result.add("");
        result.addAll(efforts);
        return List.copyOf(result);
    }

    private static AgentCatalog fromRaw(RawCatalog raw) {
        if (raw == null) {
            return new AgentCatalog(List.of(), List.of());
        }
        List<RawModelEntry> rawModels = raw.models != null ? raw.models : List.of();
        List<ModelOption> parsed = new ArrayList<>(rawModels.size());
        for (RawModelEntry entry : rawModels) {
            if (entry == null || entry.id == null || entry.id.isBlank()) {
                continue;
            }
            parsed.add(new ModelOption(
                    entry.id.trim(),
                    entry.name != null ? entry.name.trim() : "",
                    entry.description != null ? entry.description.trim() : "",
                    trimmedNonBlank(entry.efforts)
            ));
        }
        return new AgentCatalog(parsed, trimmedNonBlank(raw.defaultEfforts));
    }

    private static List<String> trimmedNonBlank(List<String> values) {
        if (values == null) {
            return List.of();
        }
        return values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).toList();
    }
}
