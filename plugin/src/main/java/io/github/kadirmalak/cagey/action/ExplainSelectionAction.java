package io.github.kadirmalak.cagey.action;

import io.github.kadirmalak.cagey.settings.SettingsState;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import io.github.kadirmalak.cagey.prompt.ExplainSelectionPrompt;
import io.github.kadirmalak.cagey.protocol.CodeContext;
import io.github.kadirmalak.cagey.ui.SessionService;
import io.github.kadirmalak.cagey.ui.SidePaneFactory;
import org.jetbrains.annotations.NotNull;

public abstract class ExplainSelectionAction extends AnAction {

    private final ExplainSelectionPrompt preset;

    private ExplainSelectionAction(ExplainSelectionPrompt preset) {
        this.preset = preset;
    }

    public static final class Basic extends ExplainSelectionAction {

        public Basic() {
            super(ExplainSelectionPrompt.BASIC);
        }
    }

    public static final class Detailed extends ExplainSelectionAction {

        public Detailed() {
            super(ExplainSelectionPrompt.DETAILED);
        }
    }

    public static final class Help extends ExplainSelectionAction {

        public Help() {
            super(ExplainSelectionPrompt.HELP);
        }
    }

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        VirtualFile file = e.getData(CommonDataKeys.VIRTUAL_FILE);
        e.getPresentation().setEnabledAndVisible(project != null && editor != null && file != null);
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        VirtualFile file = e.getData(CommonDataKeys.VIRTUAL_FILE);
        if (project == null || editor == null || file == null) {
            return;
        }

        SessionService svc = SessionService.getInstance(project);
        String resolvedWorkspace = svc.resolveWorkspacePath();
        String workspacePath = resolvedWorkspace != null
                ? resolvedWorkspace
                : SettingsState.getInstance().getState().defaultContainerWorkspacePath;
        CodeContext ctx = SelectionContextExtractor.extractCodeContext(project, editor, file, workspacePath);

        ToolWindow toolWindow = ToolWindowManager.getInstance(project)
                .getToolWindow(SidePaneFactory.TOOL_WINDOW_ID);
        if (toolWindow != null) {
            toolWindow.show(() -> svc.explainSelection(ctx, preset));
        } else {
            svc.explainSelection(ctx, preset);
        }
    }
}
