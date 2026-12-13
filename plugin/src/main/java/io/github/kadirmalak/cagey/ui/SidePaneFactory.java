package io.github.kadirmalak.cagey.ui;

import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import org.jetbrains.annotations.NotNull;

public class SidePaneFactory implements ToolWindowFactory, DumbAware {

    public static final String TOOL_WINDOW_ID = "Cagey";

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        SessionService sessionSvc = SessionService.getInstance(project);
        SidePane panel = new SidePane(project, sessionSvc);
        Content content = ContentFactory.getInstance().createContent(panel, "", false);
        Disposer.register(content, panel);
        toolWindow.getContentManager().addContent(content);
        // Opening the pane signals a question is coming; start the container now rather than then.
        sessionSvc.getController().prestartContainer();
    }
}
