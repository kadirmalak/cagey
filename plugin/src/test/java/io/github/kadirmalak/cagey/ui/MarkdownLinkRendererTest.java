package io.github.kadirmalak.cagey.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Paths;
import org.junit.Test;

public class MarkdownLinkRendererTest {

    @Test
    public void Linkifies_Inline_Code_And_Plain_Relative_File_References_With_Filename_Labels() {
        String md = "Called by `src/main/Routes.java:19-24`, `/workspace/src/main/App.java:7`, "
                + "`src/main/Config.java`, and delegates to src/main/OrderService.java:84.";

        String html = MarkdownLinkRenderer.renderMarkdownToHtml(md);

        String routesHref = MarkdownLinkRenderer.encodeCodeRefHref("src/main/Routes.java", 19);
        String appHref = MarkdownLinkRenderer.encodeCodeRefHref("src/main/App.java", 7);
        String cfgHref = MarkdownLinkRenderer.encodeCodeRefHref("src/main/Config.java", 1);
        String svcHref = MarkdownLinkRenderer.encodeCodeRefHref("src/main/OrderService.java", 84);
        assertThat(html)
                .contains("<code><a href=\"" + routesHref + "\">Routes.java:19-24</a></code>")
                .contains("<code><a href=\"" + appHref + "\">App.java:7</a></code>")
                .contains("<code><a href=\"" + cfgHref + "\">Config.java</a></code>")
                .contains("<a href=\"" + svcHref + "\">OrderService.java:84</a>");
        assertThat(MarkdownLinkRenderer.parseCodeRefHref(routesHref))
                .isEqualTo(new MarkdownLinkRenderer.CodeFileReference("src/main/Routes.java", 19));
    }

    @Test
    public void Shortens_Path_Labels_On_Existing_Local_Markdown_Links_Only() {
        String md = "See [src/main/OrderService.java:42](file:///workspace/src/main/OrderService.java#L42), "
                + "[the controller](file:///workspace/src/main/OrderController.java#L10), and "
                + "[https://example.com/docs/guide.html](https://example.com/docs/guide.html).";

        String html = MarkdownLinkRenderer.renderMarkdownToHtml(md);

        assertThat(html)
                .contains("<a href=\"file:///workspace/src/main/OrderService.java#L42\">OrderService.java:42</a>")
                .contains("<a href=\"file:///workspace/src/main/OrderController.java#L10\">the controller</a>")
                .contains("<a href=\"https://example.com/docs/guide.html\">https://example.com/docs/guide.html</a>");
    }

    @Test
    public void Parses_Agy_File_Uri_And_Relative_Markdown_Links() {
        assertThat(MarkdownLinkRenderer.parseLinkHref(
                "file:///workspace/src/main/OrderService.java#L42-L50",
                "/workspace",
                "/Users/kadir/repos/orders"
        )).isEqualTo(new MarkdownLinkRenderer.CodeFileReference("src/main/OrderService.java", 42));

        assertThat(MarkdownLinkRenderer.parseLinkHref(
                "file:///workspace/src/main/OrderService.java",
                "/workspace",
                "/Users/kadir/repos/orders"
        )).isEqualTo(new MarkdownLinkRenderer.CodeFileReference("src/main/OrderService.java", 1));

        assertThat(MarkdownLinkRenderer.parseLinkHref(
                "file:///Users/kadir/repos/orders/src/App.java#L9",
                "/workspace",
                "/Users/kadir/repos/orders"
        )).isEqualTo(new MarkdownLinkRenderer.CodeFileReference("src/App.java", 9));

        assertThat(MarkdownLinkRenderer.parseLinkHref(
                "./src/main/Routes.java:19-24",
                "/workspace",
                "/Users/kadir/repos/orders"
        )).isEqualTo(new MarkdownLinkRenderer.CodeFileReference("src/main/Routes.java", 19));

        assertThat(MarkdownLinkRenderer.parseLinkHref(
                "src/main/Routes.java#L12",
                "/workspace",
                "/Users/kadir/repos/orders"
        )).isEqualTo(new MarkdownLinkRenderer.CodeFileReference("src/main/Routes.java", 12));
    }

    @Test
    public void Does_Not_Linkify_Paths_Inside_Fenced_Code_Blocks() {
        String md = """
                ```java
                // src/main/Routes.java:19
                ```
                """;

        String html = MarkdownLinkRenderer.renderMarkdownToHtml(md);

        assertThat(html).doesNotContain(MarkdownLinkRenderer.CODE_REF_SCHEME);
    }

    @Test
    public void Blocks_Path_Traversal_In_Links_And_File_Resolution() {
        String md = "See `../../etc/passwd:1` for details.";
        String html = MarkdownLinkRenderer.renderMarkdownToHtml(md);

        assertThat(html).doesNotContain(MarkdownLinkRenderer.CODE_REF_SCHEME);
        assertThat(MarkdownLinkRenderer.parseCodeRefHref(
                MarkdownLinkRenderer.CODE_REF_SCHEME + "..%2F..%2Fetc%2Fpasswd#L1"
        )).isNull();
        assertThat(MarkdownLinkRenderer.parseLinkHref(
                "file:///etc/passwd#L1",
                "/workspace",
                "/home/user/project"
        )).isNull();
        assertThat(MarkdownLinkRenderer.parseLinkHref(
                "file:///workspace/../../etc/passwd#L1",
                "/workspace",
                "/home/user/project"
        )).isNull();
        assertThat(MarkdownLinkRenderer.resolveSafeProjectFile("/home/user/project", "../../etc/passwd")).isNull();
        assertThat(MarkdownLinkRenderer.resolveSafeProjectFile("/home/user/project", "src/App.java"))
                .isEqualTo(Paths.get("/home/user/project/src/App.java").toAbsolutePath().normalize());
    }

    @Test
    public void Matches_Shortened_Paths_On_Segment_Boundaries() {
        // Agents sometimes cite `ui/Foo.java:1` instead of the full project-relative path; the click handler
        // falls back to project files whose path ends with the reference.
        String file = "/home/user/project/src/main/java/io/github/kadirmalak/cagey/ui/SessionController.java";

        assertThat(MarkdownLinkRenderer.endsWithPathSegments(file, "ui/SessionController.java")).isTrue();
        assertThat(MarkdownLinkRenderer.endsWithPathSegments(file, "SessionController.java")).isTrue();
        assertThat(MarkdownLinkRenderer.endsWithPathSegments(file, "cagey/ui/SessionController.java"))
                .isTrue();
        assertThat(MarkdownLinkRenderer.endsWithPathSegments("src/ui/Foo.java", "src/ui/Foo.java")).isTrue();
        // A partial directory name must not match: `xui/` is not `ui/`.
        assertThat(MarkdownLinkRenderer.endsWithPathSegments("/p/src/xui/Foo.java", "ui/Foo.java")).isFalse();
        assertThat(MarkdownLinkRenderer.endsWithPathSegments(file, "other/SessionController.java"))
                .isFalse();
        assertThat(MarkdownLinkRenderer.endsWithPathSegments(file, "")).isFalse();
    }

    @Test
    public void Applies_Configured_Monospace_Font_Size_To_Code_And_Pre_Styles() {
        MarkdownLinkRenderer.MarkdownThemeColors colors = new MarkdownLinkRenderer.MarkdownThemeColors(
                "#2b2b2b",
                "#bbbbbb",
                "#3c3f41",
                "#555555",
                "#589df6",
                "SansSerif",
                "JetBrains Mono",
                15,
                18
        );

        String html = MarkdownLinkRenderer.renderMarkdownToHtml("`foo()`", colors, "/workspace");

        assertThat(html)
                .contains("font-size: 15pt;")
                .contains("font-size: 18pt;");
    }
}
