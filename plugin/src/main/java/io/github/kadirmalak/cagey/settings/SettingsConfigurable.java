package io.github.kadirmalak.cagey.settings;

import com.intellij.ide.DataManager;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.editor.ex.util.EditorUtil;
import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.ui.ComboBox;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.SimpleListCellRenderer;
import com.intellij.ui.TitledSeparator;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import io.github.kadirmalak.cagey.docker.CommandContainerStarter;
import io.github.kadirmalak.cagey.docker.DockerCliContainerFileInstaller;
import io.github.kadirmalak.cagey.docker.DockerCliContainerRemover;
import io.github.kadirmalak.cagey.docker.ProjectContainerResolver;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.prompt.ExplainSelectionPrompt;
import io.github.kadirmalak.cagey.prompt.PromptTemplateRenderer;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.AgentConfig;
import io.github.kadirmalak.cagey.transport.BridgeScript;
import io.github.kadirmalak.cagey.transport.DockerExecAgentClient;
import io.github.kadirmalak.cagey.transport.DockerExecConfig;
import io.github.kadirmalak.cagey.ui.SessionService;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class SettingsConfigurable implements Configurable {


    private final AgentCatalog agyCatalog = AgentCatalog.load("/agy.json");
    private final AgentCatalog codexCatalog = AgentCatalog.load("/codex.json");
    private final AgentCatalog claudeCatalog = AgentCatalog.load("/claude.json");
    private final Map<ExplainSelectionPrompt, JBTextArea> explainPromptAreas =
            new EnumMap<>(ExplainSelectionPrompt.class);

    private JPanel rootPanel;
    private JBTextField dockerField;
    private JBTextArea agyStartCommandArea;
    private JBTextArea codexStartCommandArea;
    private JBTextArea claudeStartCommandArea;
    private JBCheckBox autoStartContainerCheck;
    private JBTextField defaultWorkdirField;
    private JSpinner timeoutSpinner;
    private JSpinner bodyFontSizeSpinner;
    private JSpinner monoFontSizeSpinner;
    private ModelOptions agyModels;
    private ModelOptions codexModels;
    private ModelOptions claudeModels;
    private JBTextArea promptTemplateArea;

    @Override
    public String getDisplayName() {
        return "Cagey";
    }

    /** Shown above the agents' start commands, to show the placeholders in a working command. */
    static final String EXAMPLE_START_COMMAND = """
            docker run --rm -i -d --name {containerName} \\
              -e CLAUDE_CONFIG_DIR=/home/user/.claude \\
              -v "{projectPath}:{containerWorkspace}" \\
              -v "~/.claude:/home/user/.claude" \\
              container_image /bin/bash""";

    @Override
    public @Nullable JComponent createComponent() {
        dockerField = new JBTextField();
        dockerField.getEmptyText().setText("Auto-detect from PATH and standard install locations");
        agyStartCommandArea = createStartCommandArea();
        codexStartCommandArea = createStartCommandArea();
        claudeStartCommandArea = createStartCommandArea();
        JBTextArea exampleStartCommandArea = new JBTextArea(EXAMPLE_START_COMMAND);
        exampleStartCommandArea.setEditable(false);
        exampleStartCommandArea.setFont(EditorUtil.getEditorFont());
        autoStartContainerCheck = new JBCheckBox("Auto-start the project's container if not running");
        defaultWorkdirField = new JBTextField();
        timeoutSpinner = new JSpinner(
                new SpinnerNumberModel(SettingsState.DEFAULT_TIMEOUT_SECONDS, 5, 3600, 10)
        );
        bodyFontSizeSpinner = new JSpinner(
                new SpinnerNumberModel(SettingsState.DEFAULT_BODY_FONT_SIZE, 8, 36, 1)
        );
        monoFontSizeSpinner = new JSpinner(
                new SpinnerNumberModel(SettingsState.DEFAULT_MONO_FONT_SIZE, 8, 36, 1)
        );
        // Agents gain models faster than the bundled catalogs change, and Claude accepts aliases such as "opus", so
        // every model box also takes a typed model.
        agyModels = new ModelOptions(agyCatalog, "Default (container AGY_MODEL / agy settings)");
        codexModels = new ModelOptions(codexCatalog, "Default (container Codex settings)");
        claudeModels = new ModelOptions(claudeCatalog, "Default (container CLAUDE_MODEL / Claude settings)");
        String placeholderHint = "Placeholders: " + PromptTemplateRenderer.placeholderHelpText();
        JBLabel placeholdersLabel = new JBLabel(
                placeholderHint,
                UIUtil.ComponentStyle.SMALL,
                UIUtil.FontColor.BRIGHTER
        );

        promptTemplateArea = new JBTextArea(10, 60);
        promptTemplateArea.setLineWrap(true);
        promptTemplateArea.setWrapStyleWord(true);
        promptTemplateArea.setToolTipText(placeholderHint);
        JBScrollPane promptTemplateScroll = new JBScrollPane(promptTemplateArea);
        promptTemplateScroll.setPreferredSize(new Dimension(620, 170));

        JButton resetPromptTemplateBtn = new JButton("Reset Default");
        resetPromptTemplateBtn.addActionListener(
                e -> promptTemplateArea.setText(SettingsState.DEFAULT_PROMPT_TEMPLATE)
        );
        JPanel promptTemplateHeader = new JPanel(new BorderLayout());
        promptTemplateHeader.add(new JBLabel("Prompt Template:"), BorderLayout.WEST);
        promptTemplateHeader.add(resetPromptTemplateBtn, BorderLayout.EAST);

        FormBuilder formBuilder = FormBuilder.createFormBuilder()
                .addLabeledComponent(new JBLabel("Docker executable:"), dockerField, 1, false)
                .addComponent(new JBLabel(
                        "Each project uses the container cagey_<project directory name>, stopped when the project closes.",
                        UIUtil.ComponentStyle.SMALL,
                        UIUtil.FontColor.BRIGHTER
                ))
                .addComponent(autoStartContainerCheck)
                .addLabeledComponent(new JBLabel("Default container workspace:"), defaultWorkdirField, 1, false)
                .addLabeledComponent(new JBLabel("Request timeout (seconds):"), timeoutSpinner, 1, false)
                .addLabeledComponent(new JBLabel("Body font size (pt):"), bodyFontSizeSpinner, 1, false)
                .addLabeledComponent(new JBLabel("Code (monospace) font size (pt):"), monoFontSizeSpinner, 1, false)
                .addLabeledComponent(
                        new JBLabel("Example container start command:"), exampleStartCommandArea, 8, true
                )
                .addComponent(new JBLabel(
                        "Placeholders: {containerName}, {projectPath}, {containerWorkspace}. "
                                + "Lines are joined, with or without a trailing \\.",
                        UIUtil.ComponentStyle.SMALL,
                        UIUtil.FontColor.BRIGHTER
                ), 2)
                .addComponent(new JBLabel(
                        "Pick the agent in the Cagey side pane. Each agent's options:",
                        UIUtil.ComponentStyle.SMALL,
                        UIUtil.FontColor.BRIGHTER
                ), 8)
                .addComponent(new TitledSeparator(AgentBackend.CLAUDE.toString()), 8)
                .addLabeledComponent(new JBLabel("Container start command:"), new JBScrollPane(claudeStartCommandArea), 1, false)
                .addLabeledComponent(new JBLabel("Model:"), claudeModels.modelCombo, 1, false)
                .addComponentToRightColumn(leftAligned(
                        fixWidth(claudeModels.effortCombo, 120),
                        fixWidth(testButton(claudeStartCommandArea, AgentBackend.CLAUDE), 90)
                ), 4)
                .addComponent(new TitledSeparator(AgentBackend.CODEX.toString()), 8)
                .addLabeledComponent(new JBLabel("Container start command:"), new JBScrollPane(codexStartCommandArea), 1, false)
                .addLabeledComponent(new JBLabel("Model:"), codexModels.modelCombo, 1, false)
                .addComponentToRightColumn(leftAligned(
                        fixWidth(codexModels.effortCombo, 120),
                        fixWidth(testButton(codexStartCommandArea, AgentBackend.CODEX), 90)
                ), 4)
                .addComponent(new TitledSeparator(AgentBackend.AGY.toString()), 8)
                .addLabeledComponent(new JBLabel("Container start command:"), new JBScrollPane(agyStartCommandArea), 1, false)
                .addLabeledComponent(new JBLabel("Model:"), agyModels.modelCombo, 1, false)
                .addComponentToRightColumn(leftAligned(
                        fixWidth(agyModels.effortCombo, 120),
                        fixWidth(testButton(agyStartCommandArea, AgentBackend.AGY), 90)
                ), 4)
                .addSeparator(8)
                .addComponent(promptTemplateHeader)
                .addComponent(placeholdersLabel, 2)
                .addComponent(promptTemplateScroll, 4);
        for (ExplainSelectionPrompt preset : ExplainSelectionPrompt.values()) {
            addExplainPrompt(formBuilder, preset);
        }
        JPanel form = formBuilder.getPanel();

        rootPanel = new JPanel(new BorderLayout());
        rootPanel.setBorder(JBUI.Borders.empty(4));
        JBScrollPane formScroll = new JBScrollPane(form);
        formScroll.setBorder(JBUI.Borders.empty());
        rootPanel.add(formScroll, BorderLayout.CENTER);
        reset();
        return rootPanel;
    }

    @Override
    public boolean isModified() {
        SettingsState.State state = SettingsState.getInstance().getState();
        if (!dockerField.getText().trim().equals(state.dockerExecutable)) {
            return true;
        }
        if (!agyStartCommandArea.getText().trim().equals(nonNull(state.containerStartCommand))
                || !codexStartCommandArea.getText().trim().equals(nonNull(state.codexContainerStartCommand))
                || !claudeStartCommandArea.getText().trim().equals(nonNull(state.claudeContainerStartCommand))) {
            return true;
        }
        if (autoStartContainerCheck.isSelected() != state.autoStartContainer) {
            return true;
        }
        if (!defaultWorkdirField.getText().trim().equals(state.defaultContainerWorkspacePath)) {
            return true;
        }
        if (((Integer) timeoutSpinner.getValue()) != state.timeoutSeconds) {
            return true;
        }
        if (((Integer) bodyFontSizeSpinner.getValue()) != state.bodyFontSize) {
            return true;
        }
        if (((Integer) monoFontSizeSpinner.getValue()) != state.monoFontSize) {
            return true;
        }
        if (!codexModels.model().equals(nonNull(state.codexModel))
                || !codexModels.effort().equals(nonNull(state.codexEffort))) {
            return true;
        }
        if (!claudeModels.model().equals(nonNull(state.claudeModel))
                || !claudeModels.effort().equals(nonNull(state.claudeEffort))) {
            return true;
        }
        if (!agyModels.model().equals(nonNull(state.agyModel))) {
            return true;
        }
        if (!agyModels.effort().equals(nonNull(state.agyEffort))) {
            return true;
        }
        if (!promptTemplateArea.getText().trim().equals(state.effectivePromptTemplate())) {
            return true;
        }
        for (var entry : explainPromptAreas.entrySet()) {
            if (!entry.getValue().getText().trim().equals(state.userPromptFor(entry.getKey()))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void apply() {
        SettingsState.State state = SettingsState.getInstance().getState();
        String docker = dockerField.getText().trim();
        state.dockerExecutable = docker.isEmpty() ? SettingsState.DEFAULT_DOCKER_EXECUTABLE : docker;

        state.containerStartCommand = agyStartCommandArea.getText().trim();
        state.codexContainerStartCommand = codexStartCommandArea.getText().trim();
        state.claudeContainerStartCommand = claudeStartCommandArea.getText().trim();
        state.autoStartContainer = autoStartContainerCheck.isSelected();

        String workdir = defaultWorkdirField.getText().trim();
        state.defaultContainerWorkspacePath = workdir.isEmpty()
                ? SettingsState.DEFAULT_CONTAINER_WORKSPACE
                : workdir;

        state.timeoutSeconds = Math.max(5, (Integer) timeoutSpinner.getValue());
        state.bodyFontSize = Math.min(36, Math.max(8, (Integer) bodyFontSizeSpinner.getValue()));
        state.monoFontSize = Math.min(36, Math.max(8, (Integer) monoFontSizeSpinner.getValue()));
        codexModels.refreshOnModelChange();
        state.codexModel = codexModels.model();
        state.codexEffort = codexModels.effort();
        claudeModels.refreshOnModelChange();
        state.claudeModel = claudeModels.model();
        state.claudeEffort = claudeModels.effort();
        agyModels.refreshOnModelChange();
        state.agyModel = agyModels.model();
        state.agyEffort = agyModels.effort();
        String editedTemplate = promptTemplateArea.getText().trim();
        state.promptTemplate = editedTemplate.isEmpty()
                ? SettingsState.DEFAULT_PROMPT_TEMPLATE
                : editedTemplate;
        if (state.promptTemplates == null) {
            state.promptTemplates = new LinkedHashMap<>();
        }
        explainPromptAreas.forEach((preset, area) -> {
            String editedPrompt = area.getText().trim();
            state.promptTemplates.put(
                    preset.settingsKey(),
                    editedPrompt.isBlank() ? preset.defaultPrompt() : editedPrompt
            );
        });
        reset();
        // Refresh open project side panes immediately so font and workspace changes apply live.
        for (Project openProject : ProjectManager.getInstance().getOpenProjects()) {
            if (!openProject.isDisposed()) {
                SessionService.getInstance(openProject).getController().refreshResolvedContainer();
            }
        }
    }

    @Override
    public void reset() {
        SettingsState.State state = SettingsState.getInstance().getState();
        dockerField.setText(state.dockerExecutable);
        agyStartCommandArea.setText(nonNull(state.containerStartCommand));
        codexStartCommandArea.setText(nonNull(state.codexContainerStartCommand));
        claudeStartCommandArea.setText(nonNull(state.claudeContainerStartCommand));
        autoStartContainerCheck.setSelected(state.autoStartContainer);
        defaultWorkdirField.setText(state.defaultContainerWorkspacePath);
        timeoutSpinner.setValue(state.timeoutSeconds);
        bodyFontSizeSpinner.setValue(Math.min(36, Math.max(8, state.bodyFontSize)));
        monoFontSizeSpinner.setValue(Math.min(36, Math.max(8, state.monoFontSize)));
        codexModels.reset(nonNull(state.codexModel), nonNull(state.codexEffort));
        claudeModels.reset(nonNull(state.claudeModel), nonNull(state.claudeEffort));
        agyModels.reset(nonNull(state.agyModel), nonNull(state.agyEffort));
        promptTemplateArea.setText(state.effectivePromptTemplate());
        explainPromptAreas.forEach((preset, area) -> area.setText(state.userPromptFor(preset)));
    }

    @Override
    public void disposeUIResources() {
        rootPanel = null;
        explainPromptAreas.clear();
    }

    private void addExplainPrompt(FormBuilder formBuilder, ExplainSelectionPrompt preset) {
        int rows = preset == ExplainSelectionPrompt.DETAILED ? 7 : 2;
        JBTextArea area = new JBTextArea(rows, 60);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setToolTipText("Fills {user_prompt} when running Explain Selection (" + preset.label() + ").");
        explainPromptAreas.put(preset, area);

        JButton resetButton = new JButton("Reset Default");
        resetButton.addActionListener(e -> area.setText(preset.defaultPrompt()));
        JBLabel label = new JBLabel("Explain Selection (" + preset.label() + ") prompt:");
        label.setLabelFor(area);
        JPanel header = new JPanel(new BorderLayout());
        header.add(label, BorderLayout.WEST);
        header.add(resetButton, BorderLayout.EAST);
        formBuilder.addComponent(header, 6).addComponent(new JBScrollPane(area), 4);
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }

    /**
     * Lays components out left to right at their own widths, leaving the rest of the row empty. Model names and
     * efforts are short, so full-width boxes would be mostly blank.
     */
    private static JComponent leftAligned(JComponent... components) {
        JPanel row = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.gridy = 0;
        for (JComponent component : components) {
            row.add(component, c);
            c.insets = JBUI.insetsLeft(8);
        }
        c.weightx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        row.add(new JPanel(), c);
        return row;
    }

    private static <T extends JComponent> T fixWidth(T component, int width) {
        Dimension size = new Dimension(JBUI.scale(width), component.getPreferredSize().height);
        component.setPreferredSize(size);
        component.setMinimumSize(size);
        return component;
    }

    /** A Test button that checks the start command box's current text end to end. */
    private JButton testButton(JBTextArea startCommandArea, AgentBackend backend) {
        JButton testBtn = new JButton("Test");
        testBtn.setToolTipText(
                "Start a throwaway test_ container with the start command above and ask the agent a short question"
        );
        testBtn.addActionListener(e -> testStartCommand(testBtn, startCommandArea.getText(), backend));
        return testBtn;
    }

    /**
     * Tests the box's current, possibly unsaved, command end to end in a throwaway `test_` container: starts it,
     * asks the agent a short question through the bridge, then removes the container.
     */
    private void testStartCommand(JComponent source, String template, AgentBackend backend) {
        Project project = projectFor(source);
        // Placeholders need a project: its path and container name.
        if (project == null || project.getBasePath() == null) {
            Messages.showWarningDialog(
                    source, "Open a project first: the placeholders are filled in from it.", "Test Start Command"
            );
            return;
        }
        String projectPath = project.getBasePath();
        ResolvedContainer real = ProjectContainerResolver.resolveContainer(projectPath, defaultWorkdirField.getText());
        if (real == null) {
            Messages.showWarningDialog(source, "Cannot derive a container name from " + projectPath + ".", "Test Start Command");
            return;
        }
        ResolvedContainer target = ConnectionCheck.testContainer(real);
        List<String> cmd = CommandContainerStarter.buildStartCommand(
                template, target, projectPath, System.getProperty("user.home", "")
        );
        if (cmd.isEmpty()) {
            Messages.showWarningDialog(source, "Enter a start command first.", "Test Start Command");
            return;
        }

        int choice = Messages.showOkCancelDialog(
                project,
                "This starts a throwaway container '" + target.containerName() + "' from " + projectPath + ":\n\n"
                        + CommandContainerStarter.formatCommand(cmd)
                        + "\n\nThen it asks " + backend + " \"" + ConnectionCheck.QUESTION + "\" through the bridge, "
                        + "and removes the container. The project's own container isn't touched.",
                "Test " + backend + " Start Command",
                "Run",
                Messages.getCancelButton(),
                Messages.getQuestionIcon()
        );
        if (choice != Messages.OK) {
            return;
        }

        String docker = dockerField.getText();
        int timeoutSeconds = Math.max(5, (Integer) timeoutSpinner.getValue());
        ModelOptions models = modelsFor(backend);
        AgentConfig config = new AgentConfig(models.model(), models.effort(), backend);
        // The same Docker classes a real question uses, fed with the page's current values.
        ConnectionCheck check = new ConnectionCheck(
                new CommandContainerStarter(ignored -> template, () -> docker),
                new DockerExecAgentClient(
                        () -> new DockerExecConfig(docker, timeoutSeconds),
                        Runnable::run,
                        new DockerCliContainerFileInstaller(() -> docker),
                        BridgeScript.bundled()
                ),
                name -> DockerCliContainerRemover.forceRemove(docker, name)
        );
        ConnectionCheck.Result result;
        try {
            result = ProgressManager.getInstance().runProcessWithProgressSynchronously(
                    () -> check.run(target, projectPath, config),
                    "Testing " + backend + " in " + target.containerName(),
                    false,
                    project
            );
        } catch (InterruptedException ex) {
            // Only an IDE shutdown interrupts the test; there's nobody left to show a result to.
            Thread.currentThread().interrupt();
            return;
        }
        if (result.success()) {
            Messages.showInfoMessage(project, backend + " replied:\n\n" + result.detail(), "Connection Works");
        } else {
            Messages.showErrorDialog(project, result.detail(), "Connection Test Failed");
        }
    }

    private ModelOptions modelsFor(AgentBackend backend) {
        return switch (backend) {
            case CLAUDE -> claudeModels;
            case CODEX -> codexModels;
            case AGY -> agyModels;
        };
    }

    /** The project whose settings window this is, or the only open project. */
    private static Project projectFor(JComponent source) {
        Project fromContext = CommonDataKeys.PROJECT.getData(DataManager.getInstance().getDataContext(source));
        if (fromContext != null && !fromContext.isDefault()) {
            return fromContext;
        }
        Project[] open = ProjectManager.getInstance().getOpenProjects();
        return open.length == 1 ? open[0] : null;
    }

    private static JBTextArea createStartCommandArea() {
        // Multi-line so pasted commands keep their shape; CommandContainerStarter joins the lines when it runs.
        JBTextArea area = new JBTextArea(4, 60);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setToolTipText(
                "Run with project root as working directory. Lines ending in \\ and plain line breaks are both "
                        + "joined. Placeholders: {containerName}, {projectPath}, {containerWorkspace}."
        );
        return area;
    }

    private static String comboText(ComboBox<String> combo) {
        Object raw = combo.isEditable() && combo.getEditor() != null
                ? combo.getEditor().getItem()
                : combo.getSelectedItem();
        return raw != null ? raw.toString().trim() : "";
    }

    private static void setComboText(ComboBox<String> combo, String value) {
        combo.setSelectedItem(value);
        if (combo.isEditable() && combo.getEditor() != null) {
            combo.getEditor().setItem(value);
        }
    }

    private static class ModelOptions {

        private final AgentCatalog catalog;
        private final DefaultComboBoxModel<String> modelChoices;
        private final ComboBox<String> modelCombo;
        private final ComboBox<String> effortCombo;
        private String modelForEfforts;

        ModelOptions(AgentCatalog catalog, String defaultLabel) {
            this.catalog = catalog;
            modelChoices = new DefaultComboBoxModel<>(catalog.modelIdsWithDefault().toArray(String[]::new));
            modelCombo = new ComboBox<>(modelChoices);
            modelCombo.setEditable(true);
            modelCombo.setRenderer(new SimpleListCellRenderer<String>() {
                @Override
                public void customize(@NotNull JList<? extends String> list, String id, int index,
                                      boolean selected, boolean hasFocus) {
                    setText(id == null || id.isBlank() ? defaultLabel : catalog.displayNameFor(id));
                }
            });
            effortCombo = new ComboBox<>();
            // The effort box has no label of its own on the page.
            effortCombo.setToolTipText("Reasoning effort");
            effortCombo.setRenderer(new SimpleListCellRenderer<String>() {
                @Override
                public void customize(@NotNull JList<? extends String> list, String effort, int index,
                                      boolean selected, boolean hasFocus) {
                    setText(effort == null || effort.isBlank() ? "Default" : effort);
                }
            });
            modelCombo.addActionListener(e -> refreshOnModelChange());
            modelCombo.getEditor().getEditorComponent().addFocusListener(new FocusAdapter() {
                @Override
                public void focusLost(FocusEvent e) {
                    refreshOnModelChange();
                }
            });
        }

        String model() {
            return comboText(modelCombo);
        }

        String effort() {
            return comboText(effortCombo);
        }

        void reset(String model, String effort) {
            setComboText(modelCombo, model);
            updateEfforts(model, effort, true);
        }

        void refreshOnModelChange() {
            String model = model();
            if (!model.equals(modelForEfforts)) {
                updateEfforts(model, effort(), false);
            }
        }

        private void updateEfforts(String model, String current, boolean restoreSavedEffort) {
            modelForEfforts = model;
            AgentCatalog.ModelOption option = catalog.find(model);
            String description = option != null && !option.description().isBlank() ? option.description() : null;
            modelCombo.setToolTipText(description);
            List<String> choices = catalog.effortsForModel(model);
            // A typed model isn't in the catalog, so its efforts aren't known either: let the user type one.
            boolean editable = option == null;
            DefaultComboBoxModel<String> effortChoices = new DefaultComboBoxModel<>(choices.toArray(String[]::new));
            // A saved override can come from a newer catalog or a custom provider.
            if (restoreSavedEffort && !editable && !choices.contains(current)) {
                effortChoices.addElement(current);
            }
            effortCombo.setEditable(editable);
            effortCombo.setModel(effortChoices);
            String selected = editable || effortChoices.getIndexOf(current) >= 0 ? current : "";
            setComboText(effortCombo, selected);
        }
    }
}
