package io.github.kadirmalak.cagey.settings;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kadirmalak.cagey.docker.CommandContainerStarter;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.AgentConfig;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.components.JBTextArea;
import com.intellij.util.ui.UIUtil;
import java.util.List;
import java.util.stream.IntStream;
import javax.swing.JComboBox;
import javax.swing.JComponent;

public class SettingsConfigurableTest extends BasePlatformTestCase {

    public void testAgy_Accepts_A_Typed_Model() {
        // agy gains models faster than the bundled agy.json changes, so its model box must take one by hand.
        SettingsState settings = SettingsState.getInstance();
        SettingsState.State original = settings.getState();
        settings.loadState(new SettingsState.State());

        SettingsConfigurable configurable = new SettingsConfigurable();
        try {
            JComponent form = configurable.createComponent();
            JComboBox<?> model = comboWithItem(form, "gemini-4-neon");
            assertThat(model.isEditable()).isTrue();
            model.getEditor().setItem("gemini-5-new");
            configurable.apply();
            // The typed model isn't in the catalog, so its effort is typed too.
            JComboBox<?> effort = UIUtil.findComponentsOfType(form, JComboBox.class).get(
                    UIUtil.findComponentsOfType(form, JComboBox.class).indexOf(model) + 1
            );
            assertThat(effort.isEditable()).isTrue();
            effort.getEditor().setItem("turbo");
            configurable.apply();

            assertThat(settings.getState().toAgentConfig(AgentBackend.AGY))
                    .isEqualTo(new AgentConfig("gemini-5-new", "turbo", AgentBackend.AGY));
        } finally {
            configurable.disposeUIResources();
            settings.loadState(original);
        }
    }

    public void testCodex_Picker_Persists_A_Supported_Effort() {
        SettingsState settings = SettingsState.getInstance();
        SettingsState.State original = settings.getState();
        SettingsState.State state = new SettingsState.State();
        state.codexModel = "gpt-6.2-sol";
        state.codexEffort = "ultra";
        settings.loadState(state);

        SettingsConfigurable configurable = new SettingsConfigurable();
        try {
            JComponent form = configurable.createComponent();
            JComboBox<?> model = comboWithItem(form, "gpt-6.2-sol");
            JComboBox<?> effort = comboWithItem(form, "ultra");
            assertThat(effort.getSelectedItem()).isEqualTo("ultra");

            model.setSelectedItem("gpt-6-luna");
            assertThat(model.getToolTipText()).isEqualTo("Focused, repeatable tasks");
            assertThat(items(effort)).isEqualTo(List.of("", "low", "medium", "high", "xhigh", "max"));
            assertThat(effort.getSelectedItem()).isEqualTo("");
            effort.setSelectedItem("high");
            configurable.apply();

            assertThat(settings.getState().toAgentConfig(AgentBackend.CODEX))
                    .isEqualTo(new AgentConfig(
                            "gpt-6-luna",
                            "high",
                            AgentBackend.CODEX
                    ));
        } finally {
            configurable.disposeUIResources();
            settings.loadState(original);
        }
    }

    public void testEvery_Agents_Options_Are_Editable_At_Once() {
        SettingsState settings = SettingsState.getInstance();
        SettingsState.State original = settings.getState();
        // Distinct commands, so each agent's field can be found by its text.
        SettingsState.State initial = new SettingsState.State();
        initial.containerStartCommand = "old-agy";
        initial.codexContainerStartCommand = "old-codex";
        initial.claudeContainerStartCommand = "old-claude";
        settings.loadState(initial);

        SettingsConfigurable configurable = new SettingsConfigurable();
        try {
            JComponent form = configurable.createComponent();
            // No agent picker: all three sections are on the form together.
            assertThat(UIUtil.findComponentsOfType(form, JComboBox.class))
                    .noneMatch(combo -> items(combo).contains(AgentBackend.CODEX));
            JBTextArea agy = textAreaWithText(form, "old-agy");
            JBTextArea codex = textAreaWithText(form, "old-codex");
            JBTextArea claude = textAreaWithText(form, "old-claude");
            agy.setText("start-agy {containerName}");
            codex.setText("start-codex {containerName}");
            claude.setText("start-claude {containerName}");
            assertThat(configurable.isModified()).isTrue();
            configurable.apply();

            assertThat(settings.getState().containerStartCommandFor(AgentBackend.AGY))
                    .isEqualTo("start-agy {containerName}");
            assertThat(settings.getState().containerStartCommandFor(AgentBackend.CODEX))
                    .isEqualTo("start-codex {containerName}");
            assertThat(settings.getState().containerStartCommandFor(AgentBackend.CLAUDE))
                    .isEqualTo("start-claude {containerName}");
        } finally {
            configurable.disposeUIResources();
            settings.loadState(original);
        }
    }

    public void testMulti_Line_Start_Command_Is_Kept_And_Runs() {
        // Users paste docker commands with or without `\` continuations; both must save as typed and run as one.
        SettingsState settings = SettingsState.getInstance();
        SettingsState.State original = settings.getState();
        SettingsState.State initial = new SettingsState.State();
        initial.claudeContainerStartCommand = "old-claude";
        settings.loadState(initial);
        ResolvedContainer target = new ResolvedContainer("cagey_orders", "/workspace");
        List<String> expected = List.of("docker", "run", "-d", "--name", "cagey_orders", "img");

        SettingsConfigurable configurable = new SettingsConfigurable();
        try {
            JComponent form = configurable.createComponent();
            JBTextArea claude = textAreaWithText(form, "old-claude");
            for (String pasted : List.of(
                    "docker run -d \\\n  --name {containerName} \\\n  img",
                    "docker run -d\n  --name {containerName}\n  img"
            )) {
                claude.selectAll();
                claude.replaceSelection(pasted);
                configurable.apply();

                String saved = settings.getState().containerStartCommandFor(AgentBackend.CLAUDE);
                assertThat(saved).isEqualTo(pasted);
                assertThat(CommandContainerStarter.buildStartCommand(saved, target, "/Users/me/orders", "/Users/me"))
                        .isEqualTo(expected);
            }
        } finally {
            configurable.disposeUIResources();
            settings.loadState(original);
        }
    }

    public void testExample_Start_Command_Runs_As_Shown() {
        // The example on the settings page must work if pasted as is.
        List<String> cmd = CommandContainerStarter.buildStartCommand(
                SettingsConfigurable.EXAMPLE_START_COMMAND, new ResolvedContainer("cagey_orders", "/workspace"), "/Users/me/orders", "/Users/me"
        );

        assertThat(cmd).isEqualTo(List.of(
                "docker", "run", "--rm", "-i", "-d", "--name", "cagey_orders",
                "-e", "CLAUDE_CONFIG_DIR=/home/user/.claude",
                "-v", "/Users/me/orders:/workspace",
                "-v", "/Users/me/.claude:/home/user/.claude",
                "container_image", "/bin/bash"
        ));
    }

    private static JBTextArea textAreaWithText(JComponent root, String value) {
        return UIUtil.findComponentsOfType(root, JBTextArea.class)
                .stream()
                .filter(field -> value.equals(field.getText()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing field with text " + value));
    }

    private static JComboBox<?> comboWithItem(JComponent root, Object value) {
        return UIUtil.findComponentsOfType(root, JComboBox.class)
                .stream()
                .filter(combo -> items(combo).contains(value))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing combo item " + value));
    }

    private static List<?> items(JComboBox<?> combo) {
        return IntStream.range(0, combo.getItemCount())
                .mapToObj(combo::getItemAt)
                .toList();
    }
}
