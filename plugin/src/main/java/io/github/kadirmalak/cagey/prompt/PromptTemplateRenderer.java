package io.github.kadirmalak.cagey.prompt;

import io.github.kadirmalak.cagey.protocol.CodeContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PromptTemplateRenderer {

    public static final String UNSAVED_CHANGES_NOTE =
            "Note: The editor buffer has unsaved local edits; treat the snippet below as authoritative.";

    public static final List<String> SUPPORTED_PLACEHOLDERS = List.of(
            "{user_prompt}",
            "{location}",
            "{relativePath}",
            "{lines}",
            "{startLine}",
            "{endLine}",
            "{selection}",
            "{unsavedNote}"
    );

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile(
            "\\{(user_prompt|location|relativePath|lines|startLine|endLine|selection|unsavedNote)\\}"
    );

    private PromptTemplateRenderer() {
    }

    public static String placeholderHelpText() {
        return String.join(", ", SUPPORTED_PLACEHOLDERS);
    }

    public static String render(
            String template,
            String userPrompt,
            CodeContext context
    ) {
        if (template == null || template.isBlank()) {
            return "";
        }

        Map<String, String> values = buildValues(userPrompt, context);
        String normalized = template.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n", -1);
        List<String> renderedLines = new ArrayList<>(lines.length);
        boolean skipNextBlankLine = false;

        for (String line : lines) {
            Matcher matcher = PLACEHOLDER_PATTERN.matcher(line);
            if (!matcher.find()) {
                if (skipNextBlankLine && line.isBlank()) {
                    skipNextBlankLine = false;
                    continue;
                }
                skipNextBlankLine = false;
                renderedLines.add(line);
                continue;
            }

            // Expand all known placeholders in a single pass so replacement values are never re-interpolated.
            StringBuilder expanded = new StringBuilder();
            do {
                String value = values.getOrDefault(matcher.group(1), "");
                matcher.appendReplacement(expanded, Matcher.quoteReplacement(value));
            } while (matcher.find());
            matcher.appendTail(expanded);

            String expandedLine = expanded.toString();
            // Drop placeholder-only lines that evaluate to empty (e.g. {unsavedNote} on saved buffers).
            if (expandedLine.isBlank()) {
                boolean prevLineWasBlank = !renderedLines.isEmpty()
                        && renderedLines.get(renderedLines.size() - 1).isBlank();
                if (prevLineWasBlank) {
                    skipNextBlankLine = true;
                }
                continue;
            }

            skipNextBlankLine = false;
            renderedLines.add(expandedLine);
        }

        return String.join("\n", renderedLines).trim();
    }

    private static Map<String, String> buildValues(
            String userPrompt,
            CodeContext context
    ) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("user_prompt", userPrompt != null ? userPrompt.trim() : "");

        if (context == null) {
            values.put("location", "");
            values.put("relativePath", "");
            values.put("lines", "");
            values.put("startLine", "");
            values.put("endLine", "");
            values.put("selection", "");
            values.put("unsavedNote", "");
            return values;
        }

        String relativePath = context.relativePath() != null ? context.relativePath() : "";
        String lineRange = context.startLine() == context.endLine()
                ? String.valueOf(context.startLine())
                : context.startLine() + "-" + context.endLine();
        String location = !relativePath.isBlank()
                ? relativePath + ":" + lineRange
                : "lines " + lineRange;
        String selection = context.selection() != null ? context.selection() : "";

        values.put("location", location);
        values.put("relativePath", relativePath);
        values.put("lines", lineRange);
        values.put("startLine", String.valueOf(context.startLine()));
        values.put("endLine", String.valueOf(context.endLine()));
        values.put("selection", selection);
        values.put("unsavedNote", context.hasUnsavedChanges() ? UNSAVED_CHANGES_NOTE : "");
        return values;
    }
}
