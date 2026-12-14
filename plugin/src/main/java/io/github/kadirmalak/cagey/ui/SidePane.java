package io.github.kadirmalak.cagey.ui;

import io.github.kadirmalak.cagey.settings.SettingsConfigurable;
import io.github.kadirmalak.cagey.settings.SettingsState;
import com.intellij.icons.AllIcons;
import com.intellij.ide.BrowserUtil;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.colors.EditorColorsManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.options.ShowSettingsUtil;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectUtil;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.search.FilenameIndex;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.openapi.ui.ComboBox;
import com.intellij.ui.ColorUtil;
import com.intellij.ui.JBColor;
import com.intellij.ui.SimpleListCellRenderer;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.CodeContext;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.FlowLayout;
import java.awt.Font;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JEditorPane;
import javax.swing.JList;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollBar;
import javax.swing.event.HyperlinkEvent;
import org.jetbrains.annotations.NotNull;

public class SidePane extends JPanel implements Disposable {

    private final Project project;
    private final SessionService sessionSvc;
    private final SessionController controller;

    private final JButton containerButton = new JButton("No container");
    private final ComboBox<AgentBackend> agentCombo = new ComboBox<>(AgentBackend.values());
    private final JButton historyPrevBtn = createHistoryButton("<", "Previous response");
    private final JButton historyNextBtn = createHistoryButton(">", "Next response");
    private final JBLabel historyLabel = new JBLabel("");
    private final JButton stopRetryBtn = new JButton("Retry");
    private final JButton clearBtn = new JButton("Clear");
    private final JButton newConversationBtn = new JButton("New Conversation");
    private final JButton settingsBtn = createIconButton(AllIcons.General.Settings, "Cagey settings");
    private final JBLabel conversationLabel = new JBLabel("");

    private final JEditorPane contentPane = new JEditorPane("text/html", "");
    private final JBScrollPane scrollPane;
    private final JBLabel statusLabel = new JBLabel("Select code and press Alt+Shift+1 to explain.");
    private final JBTextField questionInput = new JBTextField();
    private final JButton sendBtn = new JButton("Send");

    private final Consumer<SessionController.SessionViewState> stateListener = this::renderState;

    private String lastRenderedMarkdown;
    private int lastRenderedBodyFontSize = -1;
    private int lastRenderedMonoFontSize = -1;
    private int lastFocusCounter;

    public SidePane(Project project, SessionService sessionSvc) {
        super(new BorderLayout());
        this.project = project;
        this.sessionSvc = sessionSvc;
        this.controller = sessionSvc.getController();

        contentPane.setEditable(false);
        contentPane.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true);
        contentPane.setBorder(JBUI.Borders.empty(4));
        contentPane.addHyperlinkListener(ev -> {
            if (ev.getEventType() == HyperlinkEvent.EventType.ACTIVATED) {
                handleHyperlink(ev.getDescription());
            } else if (ev.getEventType() == HyperlinkEvent.EventType.ENTERED) {
                contentPane.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                contentPane.setToolTipText(formatLinkTooltip(ev.getDescription()));
            } else if (ev.getEventType() == HyperlinkEvent.EventType.EXITED) {
                contentPane.setCursor(Cursor.getDefaultCursor());
                contentPane.setToolTipText(/* text = */ null);
            }
        });

        this.scrollPane = new JBScrollPane(contentPane);
        this.scrollPane.setBorder(JBUI.Borders.empty());

        questionInput.getEmptyText().setText("Ask a question or follow-up (Enter to send)...");
        questionInput.addActionListener(e -> submitQuestion());
        sendBtn.addActionListener(e -> submitQuestion());

        buildLayout();
        wireControls();
        controller.addListener(stateListener);
    }

    @Override
    public void dispose() {
        controller.removeListener(stateListener);
    }

    private static JButton createIconButton(Icon icon, String tooltip) {
        JButton button = new JButton(icon);
        button.setMargin(JBUI.insets(0));
        button.setPreferredSize(JBUI.size(24, 24));
        button.setToolTipText(tooltip);
        button.getAccessibleContext().setAccessibleName(tooltip);
        return button;
    }

    private static JButton createHistoryButton(String text, String tooltip) {
        JButton button = new JButton(text);
        button.setMargin(JBUI.insets(0));
        button.setPreferredSize(JBUI.size(24, 24));
        button.setToolTipText(tooltip);
        button.getAccessibleContext().setAccessibleName(tooltip);
        return button;
    }

    private void buildLayout() {
        JPanel leftHeader = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        leftHeader.add(new JBLabel("Agent:"));
        leftHeader.add(agentCombo);
        leftHeader.add(containerButton);

        JPanel rightHeader = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 2));
        rightHeader.add(historyPrevBtn);
        rightHeader.add(historyLabel);
        rightHeader.add(historyNextBtn);
        rightHeader.add(stopRetryBtn);
        rightHeader.add(newConversationBtn);
        rightHeader.add(settingsBtn);
        // rightHeader.add(clearBtn);

        JPanel headerRow = new JPanel(new BorderLayout());
        headerRow.setBorder(JBUI.Borders.customLineBottom(JBColor.border()));
        headerRow.add(leftHeader, BorderLayout.WEST);
        headerRow.add(rightHeader, BorderLayout.EAST);

        conversationLabel.setFont(conversationLabel.getFont().deriveFont(Font.BOLD));
        // The session ID is meant to be pasted into a terminal to resume the conversation there.
        conversationLabel.setCopyable(true);
        JPanel conversationRow = new JPanel(new BorderLayout());
        conversationRow.setBorder(JBUI.Borders.compound(
                JBUI.Borders.customLineBottom(JBColor.border()),
                JBUI.Borders.empty(2, 6)
        ));
        conversationRow.add(conversationLabel, BorderLayout.CENTER);

        JPanel topStack = new JPanel();
        topStack.setLayout(new BoxLayout(topStack, BoxLayout.Y_AXIS));
        topStack.add(headerRow);
        topStack.add(conversationRow);

        JPanel inputRow = new JPanel(new BorderLayout(4, 0));
        inputRow.setBorder(JBUI.Borders.empty(4));
        inputRow.add(questionInput, BorderLayout.CENTER);
        inputRow.add(sendBtn, BorderLayout.EAST);

        JPanel statusBar = new JPanel(new BorderLayout());
        statusBar.setBorder(JBUI.Borders.empty(2, 6));
        statusBar.add(statusLabel, BorderLayout.CENTER);

        JPanel bottomStack = new JPanel(new BorderLayout());
        bottomStack.setBorder(JBUI.Borders.customLineTop(JBColor.border()));
        bottomStack.add(statusBar, BorderLayout.NORTH);
        bottomStack.add(inputRow, BorderLayout.CENTER);

        add(topStack, BorderLayout.NORTH);
        add(scrollPane, BorderLayout.CENTER);
        add(bottomStack, BorderLayout.SOUTH);
    }

    private void wireControls() {
        agentCombo.setSelectedItem(sessionSvc.selectedAgent());
        agentCombo.setToolTipText(
                "Applies to this project. Switching stops its container; the next question starts the new agent"
        );
        agentCombo.addActionListener(e -> sessionSvc.selectAgent((AgentBackend) agentCombo.getSelectedItem()));
        containerButton.addActionListener(e -> showContainerMenu());
        historyPrevBtn.addActionListener(e -> controller.selectPrevious());
        historyNextBtn.addActionListener(e -> controller.selectNext());
        clearBtn.addActionListener(e -> controller.clearHistory());
        newConversationBtn.setToolTipText("Forget the saved conversation of the selected agent and start a new one");
        newConversationBtn.addActionListener(e -> controller.startNewConversation());
        settingsBtn.addActionListener(e -> openSettings());
        stopRetryBtn.addActionListener(e -> {
            if (controller.currentState().isRunning()) {
                controller.cancelActive();
            } else {
                controller.retryCurrent();
            }
        });
    }

    private void showContainerMenu() {
        ResolvedContainer resolved = controller.currentState().resolvedContainer();
        // A project without a base directory has no container to start or stop.
        if (resolved == null) {
            return;
        }
        JPopupMenu menu = new JPopupMenu();
        JMenuItem startItem = new JMenuItem("Start Container '" + resolved.containerName() + "'");
        startItem.addActionListener(e -> controller.startProjectContainer());
        menu.add(startItem);
        JMenuItem stopItem = new JMenuItem("Stop Container '" + resolved.containerName() + "'");
        stopItem.addActionListener(e -> controller.stopProjectContainer());
        menu.add(stopItem);
        menu.show(containerButton, 0, containerButton.getHeight());
    }

    private void openSettings() {
        ShowSettingsUtil.getInstance().showSettingsDialog(project, SettingsConfigurable.class);
        // The dialog is modal: settings that affect the container are saved by the time it returns.
        controller.refreshResolvedContainer();
    }

    private void submitQuestion() {
        String text = questionInput.getText().trim();
        if (text.isEmpty()) {
            return;
        }
        questionInput.setText("");
        controller.submitQuestion(text);
    }

    private void renderState(SessionController.SessionViewState state) {
        ResolvedContainer resolved = state.resolvedContainer();
        if (resolved != null) {
            containerButton.setText("Container: " + resolved.containerName());
            containerButton.setToolTipText(resolved.containerName() + " (workdir: " + resolved.workspacePath() + ")");
        } else {
            containerButton.setText("No container");
            containerButton.setToolTipText("The project has no base directory to name a container after");
        }

        conversationLabel.setText(state.conversationStatus() != null ? state.conversationStatus() : "");

        int total = state.history().size();
        historyLabel.setText(total > 0 ? (state.currentIndex() + 1) + "/" + total : "0/0");
        historyPrevBtn.setEnabled(state.currentIndex() > 0);
        historyNextBtn.setEnabled(state.currentIndex() >= 0 && state.currentIndex() < total - 1);

        SessionController.SessionEntry entry = state.currentEntry();
        stopRetryBtn.setText(state.isRunning() ? "Stop" : "Retry");
        stopRetryBtn.setToolTipText(state.isRunning() ? "Cancel the current request" : "Retry the selected request");
        stopRetryBtn.setEnabled(state.isRunning() || entry != null);
        clearBtn.setEnabled(total > 0 || state.attachedContext() != null);

        String markdownToDisplay = buildDisplayMarkdown(state);
        int currentBodyFontSize = currentBodyFontSize();
        int currentMonoFontSize = currentMonoFontSize();
        if (!markdownToDisplay.equals(lastRenderedMarkdown)
                || currentBodyFontSize != lastRenderedBodyFontSize
                || currentMonoFontSize != lastRenderedMonoFontSize) {
            lastRenderedMarkdown = markdownToDisplay;
            lastRenderedBodyFontSize = currentBodyFontSize;
            lastRenderedMonoFontSize = currentMonoFontSize;
            JScrollBar scrollBar = scrollPane.getVerticalScrollBar();
            boolean wasNearBottom = scrollBar.getValue() + scrollBar.getVisibleAmount() >= scrollBar.getMaximum() - 40;
            contentPane.setText(MarkdownLinkRenderer.renderMarkdownToHtml(
                    markdownToDisplay,
                    currentThemeColors(currentBodyFontSize, currentMonoFontSize),
                    activeWorkspacePath(state)
            ));
            if (wasNearBottom) {
                contentPane.setCaretPosition(contentPane.getDocument().getLength());
            }
        }

        if (state.containerStatusMessage() != null && !state.containerStatusMessage().isBlank()) {
            statusLabel.setText(state.containerStatusMessage());
        } else if (entry != null && entry.errorMessage() != null) {
            statusLabel.setText(entry.errorMessage());
        } else if (entry != null && !entry.status().isBlank()) {
            statusLabel.setText(entry.status());
        } else if (state.attachedContext() != null) {
            statusLabel.setText("Selection attached. Type a question below and press Enter.");
        } else {
            statusLabel.setText("Select code and press Alt+Shift+1 (Explain) or Alt+Shift+Q (Ask).");
        }

        sendBtn.setEnabled(!state.isRunning());

        if (state.focusQuestionInputCounter() > lastFocusCounter) {
            lastFocusCounter = state.focusQuestionInputCounter();
            questionInput.requestFocusInWindow();
        }
    }

    private String buildDisplayMarkdown(SessionController.SessionViewState state) {
        SessionController.SessionEntry entry = state.currentEntry();
        if (entry != null) {
            StringBuilder sb = new StringBuilder();
            if (entry.sentPrompt() != null && !entry.sentPrompt().isBlank()) {
                sb.append("#### Sent to Agent\n\n")
                        .append(entry.sentPrompt())
                        .append("\n\n---\n\n")
                        .append("#### Agent Response\n\n");
            }
            sb.append(entry.markdown());
            if (entry.errorMessage() != null) {
                if (!entry.markdown().isEmpty()) {
                    sb.append("\n\n---\n\n");
                }
                sb.append("**Error:** `").append(entry.errorMessage()).append("`");
            } else if (entry.markdown().isEmpty() && entry.isRunning()) {
                String pendingStatus = entry.status().isBlank() ? "Waiting for agent..." : entry.status();
                sb.append("_").append(pendingStatus).append("_");
            }
            return sb.toString();
        }

        CodeContext attached = state.attachedContext();
        if (attached != null) {
            return "Attached selection: `" + attached.relativePath() + ":" + formatLineRange(attached) + "`\n\n"
                    + "Enter a question below to ask the agent.";
        }

        return """
                ### Cagey

                - Press **Alt+Shift+1** for **Explain Selection (Basic)**.
                - Press **Alt+Shift+2** for **Explain Selection (Detailed)**.
                - Press **Alt+Shift+3** for **Explain Selection (Help)**.
                - Press **Alt+Shift+Q** to ask a custom question about the selected code.
                - Requests run in the container `cagey_<project directory name>`.
                """;
    }

    private String formatLineRange(CodeContext ctx) {
        if (ctx.startLine() == ctx.endLine()) {
            return String.valueOf(ctx.startLine());
        }
        return ctx.startLine() + "-" + ctx.endLine();
    }

    private String formatLinkTooltip(String href) {
        if (href == null || href.isBlank()) {
            return null;
        }
        MarkdownLinkRenderer.CodeFileReference codeRef = MarkdownLinkRenderer.parseLinkHref(
                href,
                activeWorkspacePath(controller.currentState()),
                project.getBasePath()
        );
        if (codeRef != null) {
            return codeRef.relativePath() + ":" + codeRef.line();
        }
        return href;
    }

    private void handleHyperlink(String href) {
        if (href == null || href.isBlank()) {
            return;
        }
        if (href.startsWith("http://") || href.startsWith("https://")) {
            BrowserUtil.browse(href);
            return;
        }
        String workspacePath = activeWorkspacePath(controller.currentState());
        MarkdownLinkRenderer.CodeFileReference codeRef = MarkdownLinkRenderer.parseLinkHref(
                href,
                workspacePath,
                project.getBasePath()
        );
        if (codeRef != null) {
            openProjectFile(codeRef.relativePath(), codeRef.line());
        } else {
            statusLabel.setText("Unsupported link: " + href);
        }
    }

    private String activeWorkspacePath(SessionController.SessionViewState state) {
        if (state.resolvedContainer() != null && !state.resolvedContainer().workspacePath().isBlank()) {
            return state.resolvedContainer().workspacePath();
        }
        return SettingsState.getInstance().getState().defaultContainerWorkspacePath;
    }

    private void openProjectFile(String relativePath, int line) {
        VirtualFile vf = null;
        Path resolvedPath = MarkdownLinkRenderer.resolveSafeProjectFile(project.getBasePath(), relativePath);
        if (resolvedPath != null) {
            vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(resolvedPath);
        }
        if (vf != null) {
            openFileAtLine(vf, line);
            return;
        }
        // Fallback for references that omit leading directories: bare filenames (`OrderService.java:42`)
        // or shortened paths (`ui/OrderController.java:7`). Match project files by name, then by path suffix.
        // The file index needs a read action, and newer IDEs no longer grant one implicitly on the EDT,
        // so search in a background read action (after indexing finishes) and act on the result on the EDT.
        ReadAction.nonBlocking(() -> FilenameIndex.getVirtualFilesByName(
                                MarkdownLinkRenderer.shortenPathLabel(relativePath),
                                GlobalSearchScope.projectScope(project)
                        ).stream()
                        .filter(f -> MarkdownLinkRenderer.endsWithPathSegments(f.getPath(), relativePath))
                        .sorted(Comparator.comparing(VirtualFile::getPath))
                        .toList())
                .inSmartMode(project)
                .expireWith(this)
                .finishOnUiThread(ModalityState.defaultModalityState(), matches -> {
                    if (matches.isEmpty()) {
                        statusLabel.setText("File not found in project: " + relativePath);
                    } else if (matches.size() == 1) {
                        openFileAtLine(matches.get(0), line);
                    } else {
                        chooseAndOpenFile(matches, line);
                    }
                })
                .submit(AppExecutorUtil.getAppExecutorService());
    }

    private void chooseAndOpenFile(List<VirtualFile> files, int line) {
        VirtualFile projectDir = ProjectUtil.guessProjectDir(project);
        JBPopupFactory.getInstance()
                .createPopupChooserBuilder(files)
                .setTitle("Choose File")
                .setRenderer(new SimpleListCellRenderer<VirtualFile>() {
                    @Override
                    public void customize(@NotNull JList<? extends VirtualFile> list, VirtualFile f, int index,
                                          boolean selected, boolean hasFocus) {
                        if (f == null) {
                            setText("");
                            return;
                        }
                        String relative = projectDir != null ? VfsUtilCore.getRelativePath(f, projectDir) : null;
                        setText(relative != null ? relative : f.getPath());
                    }
                })
                .setItemChosenCallback(f -> openFileAtLine(f, line))
                .createPopup()
                .showInFocusCenter();
    }

    private void openFileAtLine(VirtualFile vf, int line) {
        new OpenFileDescriptor(project, vf, Math.max(0, line - 1), 0).navigate(true);
    }

    private int currentBodyFontSize() {
        int configured = SettingsState.getInstance().getState().bodyFontSize;
        return Math.min(36, Math.max(8, configured > 0 ? configured : SettingsState.DEFAULT_BODY_FONT_SIZE));
    }

    private int currentMonoFontSize() {
        int configured = SettingsState.getInstance().getState().monoFontSize;
        return Math.min(36, Math.max(8, configured > 0 ? configured : SettingsState.DEFAULT_MONO_FONT_SIZE));
    }

    private MarkdownLinkRenderer.MarkdownThemeColors currentThemeColors(int bodyFontSizePt, int monoFontSizePt) {
        Color bg = UIUtil.getPanelBackground();
        Color fg = UIUtil.getLabelForeground();
        Color codeBg = JBColor.isBright() ? ColorUtil.darker(bg, 1) : ColorUtil.brighter(bg, 1);
        Color border = JBColor.border();
        Color link = JBUI.CurrentTheme.Link.Foreground.ENABLED;
        Font labelFont = JBUI.Fonts.label();
        String monoFont = EditorColorsManager.getInstance().getGlobalScheme().getEditorFontName();

        return new MarkdownLinkRenderer.MarkdownThemeColors(
                "#" + ColorUtil.toHex(bg),
                "#" + ColorUtil.toHex(fg),
                "#" + ColorUtil.toHex(codeBg),
                "#" + ColorUtil.toHex(border),
                "#" + ColorUtil.toHex(link),
                labelFont.getFamily(),
                monoFont != null && !monoFont.isBlank() ? monoFont : "Monospaced",
                bodyFontSizePt,
                monoFontSizePt
        );
    }
}
