package io.github.kadirmalak.cagey.ui;

import io.github.kadirmalak.cagey.docker.ProjectContainerResolver;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

public final class MarkdownLinkRenderer {

    public static final String CODE_REF_SCHEME = "code-ref://";

    private static final List<Extension> MARKDOWN_EXTENSIONS = List.of(TablesExtension.create());
    private static final Parser MARKDOWN_PARSER = Parser.builder()
            .extensions(MARKDOWN_EXTENSIONS)
            .build();
    private static final HtmlRenderer HTML_RENDERER = HtmlRenderer.builder()
            .extensions(MARKDOWN_EXTENSIONS)
            .escapeHtml(true)
            .build();

    // Matches inline <code>path:42</code>, <code>path:42-50</code>, or <code>dir/path.ext</code>.
    private static final Pattern CODE_TAG_REF_PATTERN = Pattern.compile(
            "<code>((?:\\./|/)?[A-Za-z0-9_./-]+\\.[A-Za-z0-9_+-]+)(?::(\\d+)(?:-\\d+)?)?</code>"
    );

    // Matches bare relative/path.ext:42 (or ./relative/path.ext:42) outside HTML tags/anchors.
    private static final Pattern PLAIN_TEXT_REF_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_./:-])((?:\\./)?[A-Za-z0-9_-]+(?:/[A-Za-z0-9_.-]+)+\\.[A-Za-z0-9_+-]+):(\\d+)(?:-\\d+)?"
    );

    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<(/?)([A-Za-z0-9]+)\\b[^>]*>");
    private static final Pattern EXISTING_ANCHOR_PATTERN = Pattern.compile(
            "<a\\s+href=\"([^\"]+)\">(<code>)?([^<]+?)(</code>)?</a>"
    );
    private static final Pattern PATH_LIKE_LABEL_PATTERN = Pattern.compile(
            "^(?:\\./|/)?[A-Za-z0-9_./-]+/[A-Za-z0-9_.-]+\\.[A-Za-z0-9_+-]+(?::\\d+(?:-\\d+)?)?$"
    );
    private static final Pattern LINE_FRAGMENT_PATTERN = Pattern.compile("^L?(\\d+)(?:-L?\\d+)?$");
    private static final Pattern TRAILING_LINE_PATTERN = Pattern.compile("^(.*):(\\d+)(?:-\\d+)?$");

    public record CodeFileReference(
            String relativePath,
            int line
    ) {
    }

    public record MarkdownThemeColors(
            String backgroundHex,
            String foregroundHex,
            String codeBackgroundHex,
            String borderHex,
            String linkHex,
            String fontFamily,
            String monoFontFamily,
            int fontSizePt,
            int monoFontSizePt
    ) {
        public static MarkdownThemeColors defaults() {
            return new MarkdownThemeColors(
                    "#2b2b2b",
                    "#bbbbbb",
                    "#3c3f41",
                    "#555555",
                    "#589df6",
                    "SansSerif",
                    "Monospaced",
                    13,
                    14
            );
        }
    }

    private MarkdownLinkRenderer() {
    }

    public static String renderMarkdownToHtml(String markdown) {
        return renderMarkdownToHtml(markdown, MarkdownThemeColors.defaults(), "/workspace");
    }

    public static String renderMarkdownToHtml(String markdown, MarkdownThemeColors colors) {
        return renderMarkdownToHtml(markdown, colors, "/workspace");
    }

    public static String renderMarkdownToHtml(
            String markdown,
            MarkdownThemeColors colors,
            String containerWorkspacePath
    ) {
        Node doc = MARKDOWN_PARSER.parse(markdown != null ? markdown : "");
        String rawBody = HTML_RENDERER.render(doc);
        String linkedBody = linkifyFileReferences(rawBody, containerWorkspacePath);

        return """
                <html>
                <head>
                <style>
                    body {
                        font-family: %s;
                        font-size: %dpt;
                        color: %s;
                        background-color: %s;
                        margin: 8px 10px;
                        line-height: 1.45;
                    }
                    a { color: %s; text-decoration: underline; }
                    code {
                        font-family: %s;
                        font-size: %dpt;
                        background-color: %s;
                        padding: 1px 3px;
                    }
                    pre {
                        font-family: %s;
                        font-size: %dpt;
                        background-color: %s;
                        border: 1px solid %s;
                        padding: 6px 8px;
                        margin: 6px 0;
                    }
                    pre code { padding: 0; background-color: transparent; font-size: %dpt; }
                    h1, h2, h3, h4 { margin: 10px 0 4px 0; }
                    p { margin: 4px 0 8px 0; }
                    ul, ol { margin: 4px 0 8px 18px; padding: 0; }
                    li { margin: 2px 0; }
                    hr { border: 0; border-top: 1px solid %s; margin: 10px 0; }
                    table { border-collapse: collapse; margin: 6px 0; }
                    th, td { border: 1px solid %s; padding: 3px 6px; }
                </style>
                </head>
                <body>%s</body>
                </html>
                """.formatted(
                colors.fontFamily(),
                colors.fontSizePt(),
                colors.foregroundHex(),
                colors.backgroundHex(),
                colors.linkHex(),
                colors.monoFontFamily(),
                colors.monoFontSizePt(),
                colors.codeBackgroundHex(),
                colors.monoFontFamily(),
                colors.monoFontSizePt(),
                colors.codeBackgroundHex(),
                colors.borderHex(),
                colors.monoFontSizePt(),
                colors.borderHex(),
                colors.borderHex(),
                linkedBody
        );
    }

    public static String linkifyFileReferences(String html) {
        return linkifyFileReferences(html, "/workspace");
    }

    public static String linkifyFileReferences(String html, String containerWorkspacePath) {
        // Pass 1: linkify <code>path:line</code> or <code>dir/path.ext</code> outside <pre> and <a>.
        // Placing <a> inside <code> keeps Swing HTMLEditorKit link styling and click hit-testing reliable.
        String step1 = transformOutsideTags(
                html,
                Set.of("pre", "a"),
                chunk -> replaceCodeTagRefs(chunk, containerWorkspacePath)
        );

        // Pass 2: linkify bare path/to/file.ext:line outside tags/anchors/code/pre.
        String step2 = transformOutsideTags(
                step1,
                Set.of("pre", "code", "a"),
                chunk -> replacePlainTextRefs(chunk, containerWorkspacePath)
        );

        // Pass 3: shorten path-like link text on existing local-file <a> tags (e.g. from agy markdown links).
        return transformOutsideTags(
                step2,
                Set.of("pre"),
                chunk -> shortenExistingFileAnchorLabels(chunk, containerWorkspacePath)
        );
    }

    public static String shortenPathLabel(String rawLabel) {
        if (rawLabel == null || rawLabel.isBlank()) {
            return rawLabel != null ? rawLabel : "";
        }
        String unified = rawLabel.replace('\\', '/');
        int lastSlash = unified.lastIndexOf('/');
        if (lastSlash < 0 || lastSlash == unified.length() - 1) {
            return rawLabel;
        }
        return unified.substring(lastSlash + 1);
    }

    public static String encodeCodeRefHref(String relativePath, int line) {
        String encoded = URLEncoder.encode(relativePath, StandardCharsets.UTF_8);
        return CODE_REF_SCHEME + encoded + "#L" + line;
    }

    public static CodeFileReference parseCodeRefHref(String href) {
        if (href == null || !href.startsWith(CODE_REF_SCHEME)) {
            return null;
        }
        String body = href.substring(CODE_REF_SCHEME.length());
        int hashIdx = body.lastIndexOf("#L");
        if (hashIdx <= 0) {
            return null;
        }
        String encodedPath = body.substring(0, hashIdx);
        int line;
        try {
            line = Integer.parseInt(body.substring(hashIdx + 2));
        } catch (NumberFormatException ex) {
            return null;
        }
        if (line < 1) {
            return null;
        }
        String decodedPath;
        try {
            decodedPath = URLDecoder.decode(encodedPath, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return null;
        }
        if (!isSafeRelativePath(decodedPath)) {
            return null;
        }
        return new CodeFileReference(decodedPath, line);
    }

    /**
     * Parses any clickable file link href from rendered Markdown:
     * - `code-ref://...#L42`
     * - `file:///workspace/src/Foo.java#L42-L50` (standard `agy` Markdown link format)
     * - `file:///host/project/src/Foo.java#L42`
     * - Relative links like `src/Foo.java#L42`, `./src/Foo.java:42`, or `src/Foo.java`
     */
    public static CodeFileReference parseLinkHref(
            String href,
            String containerWorkspacePath,
            String projectBasePath
    ) {
        if (href == null || href.isBlank()) {
            return null;
        }
        String trimmed = href.trim();
        if (trimmed.startsWith(CODE_REF_SCHEME)) {
            return parseCodeRefHref(trimmed);
        }
        if (trimmed.startsWith("http://")
                || trimmed.startsWith("https://")
                || trimmed.startsWith("mailto:")
                || trimmed.startsWith("#")) {
            return null;
        }

        String rawPath;
        String fragment = null;

        if (trimmed.startsWith("file://")) {
            try {
                URI uri = URI.create(trimmed);
                rawPath = uri.getPath();
                fragment = uri.getFragment();
            } catch (IllegalArgumentException ex) {
                int hashIdx = trimmed.indexOf('#');
                String beforeHash = hashIdx >= 0 ? trimmed.substring(0, hashIdx) : trimmed;
                fragment = hashIdx >= 0 ? trimmed.substring(hashIdx + 1) : null;
                rawPath = beforeHash.substring("file://".length());
            }
        } else {
            int hashIdx = trimmed.indexOf('#');
            rawPath = hashIdx >= 0 ? trimmed.substring(0, hashIdx) : trimmed;
            fragment = hashIdx >= 0 ? trimmed.substring(hashIdx + 1) : null;
            rawPath = decodePathDefensively(rawPath);
        }

        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }

        int line = 1;
        if (fragment != null && !fragment.isBlank()) {
            Matcher fragMatcher = LINE_FRAGMENT_PATTERN.matcher(fragment.trim());
            if (fragMatcher.matches()) {
                line = parsePositiveInt(fragMatcher.group(1), 1);
            }
        }

        Matcher trailingLineMatcher = TRAILING_LINE_PATTERN.matcher(rawPath);
        if (trailingLineMatcher.matches()) {
            rawPath = trailingLineMatcher.group(1);
            line = parsePositiveInt(trailingLineMatcher.group(2), line);
        }

        String relative = toRelativeProjectPath(rawPath, containerWorkspacePath, projectBasePath);
        if (relative == null) {
            return null;
        }
        return new CodeFileReference(relative, line);
    }

    public static boolean isSafeRelativePath(String path) {
        if (path == null || path.isBlank() || path.startsWith("/") || path.startsWith("\\")) {
            return false;
        }
        String[] segments = path.replace('\\', '/').split("/");
        for (String seg : segments) {
            if ("..".equals(seg)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Resolves a relative file path against `projectBasePath`, rejecting any traversal outside the project root.
     */
    public static Path resolveSafeProjectFile(String projectBasePath, String relativePath) {
        if (projectBasePath == null || projectBasePath.isBlank() || !isSafeRelativePath(relativePath)) {
            return null;
        }
        try {
            Path root = Paths.get(projectBasePath).toAbsolutePath().normalize();
            Path resolved = root.resolve(relativePath).normalize();
            if (!resolved.startsWith(root)) {
                return null;
            }
            return resolved;
        } catch (InvalidPathException ex) {
            return null;
        }
    }

    /**
     * Whether `filePath` ends with `relativePath` at a path-segment boundary, so a shortened agent reference like
     * `ui/Foo.java` matches `src/main/java/app/ui/Foo.java` but not `src/main/java/app/xui/Foo.java`.
     */
    public static boolean endsWithPathSegments(String filePath, String relativePath) {
        if (filePath == null || relativePath == null || relativePath.isBlank()) {
            return false;
        }
        String file = filePath.replace('\\', '/');
        String suffix = relativePath.replace('\\', '/');
        return file.equals(suffix) || file.endsWith("/" + suffix);
    }

    private static String toRelativeProjectPath(
            String rawPath,
            String containerWorkspacePath,
            String projectBasePath
    ) {
        String normalized = rawPath.trim().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }

        if (normalized.startsWith("/")) {
            String stripped = stripPrefix(normalized, containerWorkspacePath);
            if (stripped == null) {
                stripped = stripPrefix(normalized, projectBasePath);
            }
            if (stripped == null) {
                return null;
            }
            normalized = stripped;
        }

        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }

        if (!isSafeRelativePath(normalized)) {
            return null;
        }
        return normalized;
    }

    private static String stripPrefix(String absolutePath, String prefixPath) {
        if (prefixPath == null || prefixPath.isBlank()) {
            return null;
        }
        String normalizedPrefix = ProjectContainerResolver.normalizeProjectPath(prefixPath);
        if (normalizedPrefix.isEmpty() || normalizedPrefix.equals("/")) {
            return null;
        }
        String prefixWithSlash = normalizedPrefix + "/";
        if (absolutePath.startsWith(prefixWithSlash)) {
            return absolutePath.substring(prefixWithSlash.length());
        }
        return null;
    }

    private static String replaceCodeTagRefs(String chunk, String containerWorkspacePath) {
        Matcher matcher = CODE_TAG_REF_PATTERN.matcher(chunk);
        StringBuilder out = new StringBuilder(chunk.length());
        while (matcher.find()) {
            String rawPath = matcher.group(1);
            String lineGroup = matcher.group(2);
            // Require either a line number or a slash in the path so plain identifiers like `foo.bar` aren't linked.
            if (lineGroup == null && !rawPath.contains("/")) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            String relative = toRelativeProjectPath(rawPath, containerWorkspacePath, /* projectBasePath = */ null);
            if (relative == null) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            int line = lineGroup != null ? parsePositiveInt(lineGroup, 1) : 1;
            String innerText = matcher.group(0)
                    .substring("<code>".length(), matcher.group(0).length() - "</code>".length());
            String shortLabel = shortenPathLabel(innerText);
            String href = encodeCodeRefHref(relative, line);
            String replacement = "<code><a href=\"" + href + "\">" + shortLabel + "</a></code>";
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String replacePlainTextRefs(String chunk, String containerWorkspacePath) {
        Matcher matcher = PLAIN_TEXT_REF_PATTERN.matcher(chunk);
        StringBuilder out = new StringBuilder(chunk.length());
        while (matcher.find()) {
            String rawPath = matcher.group(1);
            String relative = toRelativeProjectPath(rawPath, containerWorkspacePath, /* projectBasePath = */ null);
            if (relative == null) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            int line = parsePositiveInt(matcher.group(2), 1);
            String href = encodeCodeRefHref(relative, line);
            String shortLabel = shortenPathLabel(matcher.group(0));
            String replacement = "<a href=\"" + href + "\">" + shortLabel + "</a>";
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String shortenExistingFileAnchorLabels(String chunk, String containerWorkspacePath) {
        Matcher matcher = EXISTING_ANCHOR_PATTERN.matcher(chunk);
        StringBuilder out = new StringBuilder(chunk.length());
        while (matcher.find()) {
            String href = matcher.group(1);
            String openCode = matcher.group(2);
            String label = matcher.group(3);
            String closeCode = matcher.group(4);

            CodeFileReference parsed = parseLinkHref(href, containerWorkspacePath, /* projectBasePath = */ null);
            if (parsed == null || !PATH_LIKE_LABEL_PATTERN.matcher(label.trim()).matches()) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }

            String shortLabel = shortenPathLabel(label.trim());
            String replacement;
            if (openCode != null && closeCode != null) {
                // Keep <a> inside <code> for consistent Swing HTMLEditorKit link rendering.
                replacement = "<code><a href=\"" + href + "\">" + shortLabel + "</a></code>";
            } else {
                replacement = "<a href=\"" + href + "\">" + shortLabel + "</a>";
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static int parsePositiveInt(String text, int fallback) {
        try {
            int parsed = Integer.parseInt(text);
            return parsed >= 1 ? parsed : fallback;
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String decodePathDefensively(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return raw;
        }
    }

    private static String transformOutsideTags(
            String html,
            Set<String> skipTags,
            Function<String, String> transform
    ) {
        StringBuilder out = new StringBuilder(html.length());
        int depth = 0;
        int cursor = 0;
        int activeSegmentStart = 0;

        Matcher matcher = HTML_TAG_PATTERN.matcher(html);
        while (matcher.find()) {
            boolean isClosing = "/".equals(matcher.group(1));
            String tagName = matcher.group(2).toLowerCase();
            if (!skipTags.contains(tagName)) {
                continue;
            }

            if (!isClosing) {
                if (depth == 0 && matcher.start() > activeSegmentStart) {
                    out.append(transform.apply(html.substring(activeSegmentStart, matcher.start())));
                } else if (depth > 0 && matcher.start() > cursor) {
                    out.append(html, cursor, matcher.start());
                }
                out.append(matcher.group(0));
                depth++;
                cursor = matcher.end();
                activeSegmentStart = cursor;
            } else {
                if (matcher.start() > cursor) {
                    out.append(html, cursor, matcher.start());
                }
                out.append(matcher.group(0));
                depth = Math.max(0, depth - 1);
                cursor = matcher.end();
                activeSegmentStart = cursor;
            }
        }

        if (cursor < html.length()) {
            String tail = html.substring(cursor);
            if (depth == 0) {
                out.append(transform.apply(tail));
            } else {
                out.append(tail);
            }
        }

        return out.toString();
    }
}
