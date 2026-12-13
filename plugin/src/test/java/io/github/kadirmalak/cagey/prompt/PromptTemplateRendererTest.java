package io.github.kadirmalak.cagey.prompt;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kadirmalak.cagey.settings.SettingsState;
import io.github.kadirmalak.cagey.protocol.CodeContext;
import org.junit.Test;

public class PromptTemplateRendererTest {

    @Test
    public void Renders_Default_Template_With_Explain_Prompt() {
        CodeContext ctx = new CodeContext(
                "src/OrderController.java",
                "/workspace",
                10,
                20,
                "Java",
                "void create() {}",
                false
        );

        String rendered = PromptTemplateRenderer.render(
                SettingsState.DEFAULT_PROMPT_TEMPLATE,
                ExplainSelectionPrompt.DETAILED.defaultPrompt(),
                ctx
        );

        assertThat(rendered).isEqualTo("""
                Explain how the selected code fits into the codebase structure.
                Be concise and focus on:
                1. Role: what this code is responsible for.
                2. Upstream / callers: what invokes or triggers it.
                3. Downstream / dependencies: key collaborators, data, or side effects.
                4. Control / data flow: notable invariants or edge cases.

                Cite concrete locations using project-relative `path:line` references.

                Location: `src/OrderController.java:10-20`

                Selected code:
                ```
                void create() {}
                ```""");
    }

    @Test
    public void Renders_Default_Template_With_Question_And_Unsaved_Note() {
        CodeContext ctx = new CodeContext(
                "src/OrderController.java",
                "/workspace",
                12,
                12,
                "Java",
                "return order;",
                true
        );

        String rendered = PromptTemplateRenderer.render(
                SettingsState.DEFAULT_PROMPT_TEMPLATE,
                "  Why is this returned early?  ",
                ctx
        );

        assertThat(rendered).isEqualTo("""
                Why is this returned early?

                Cite concrete locations using project-relative `path:line` references.

                Location: `src/OrderController.java:12`
                Note: The editor buffer has unsaved local edits; treat the snippet below as authoritative.

                Selected code:
                ```
                return order;
                ```""");
    }

    @Test
    public void Renders_All_Supported_Placeholders_And_Leaves_Unknown_Braces_Untouched() {
        CodeContext ctx = new CodeContext(
                "src/App.kt",
                "/repo",
                5,
                9,
                "Kotlin",
                "fun run() = 1",
                false
        );
        // {workspace}, {language}, {question} and {tool} were placeholders earlier and must now stay literal.
        String template = """
                prompt={user_prompt}
                location={location}
                path={relativePath}
                lines={lines} ({startLine}..{endLine})
                retired={workspace} {language} {question} {tool}
                json={"keep": true}
                code={selection}""";

        String rendered = PromptTemplateRenderer.render(template, "Explain return value", ctx);

        assertThat(rendered).isEqualTo("""
                prompt=Explain return value
                location=src/App.kt:5-9
                path=src/App.kt
                lines=5-9 (5..9)
                retired={workspace} {language} {question} {tool}
                json={"keep": true}
                code=fun run() = 1""");
    }

    @Test
    public void Does_Not_Recursively_Expand_Placeholders_Or_Interpret_Regex_Metacharacters_In_Values() {
        // Regression guard: code selections and questions frequently contain braces, $1, and backslashes.
        CodeContext ctx = new CodeContext(
                "src/Template.java",
                "/workspace",
                1,
                3,
                "Java",
                "String s = \"{location} $1 \\\\n\";\n\nreturn s;",
                false
        );
        String template = """
                Ask: {user_prompt}
                ```
                {selection}
                ```""";

        String rendered = PromptTemplateRenderer.render(template, "What does {selection} do with $0?", ctx);

        assertThat(rendered).isEqualTo("""
                Ask: What does {selection} do with $0?
                ```
                String s = "{location} $1 \\\\n";

                return s;
                ```""");
    }

    @Test
    public void Collapses_Blank_Line_Around_Empty_Optional_Placeholder_And_Keeps_Multiline_Values() {
        CodeContext ctx = new CodeContext(
                "",
                "/workspace",
                3,
                7,
                "Python",
                "def a():\n    pass\n\ndef b():\n    pass",
                false
        );
        String template = """
                Location: {location}

                {unsavedNote}

                ```
                {selection}
                ```""";

        String rendered = PromptTemplateRenderer.render(template, "", ctx);

        assertThat(rendered).isEqualTo("""
                Location: lines 3-7

                ```
                def a():
                    pass

                def b():
                    pass
                ```""");
    }
}
