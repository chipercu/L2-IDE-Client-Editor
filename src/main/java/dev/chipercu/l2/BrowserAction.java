package dev.chipercu.l2;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.nio.file.Path;

public final class BrowserAction extends DumbAwareAction {
    @Override public void actionPerformed(@NotNull AnActionEvent event) {
        Project project = event.getProject();
        if (project == null) return;
        var selected = browse(project, null);
        if (selected != null) ExportAction.showForm(project, selected);
    }

    static AssetBrowser.Selection browse(Project project, Path input) {
        var dialog = new Browser(project, input);
        dialog.show();
        return dialog.selected;
    }

    private static final class Browser extends DialogWrapper {
        private final AssetBrowser browser;
        private AssetBrowser.Selection selected;

        Browser(Project project, Path input) {
            super(project);
            setTitle("Lineage II · Просмотр ассетов");
            var prefs = PropertiesComponent.getInstance(project);
            String previous = prefs.getValue("l2.browser.previous", prefs.getValue("l2.export.source", ""));
            String last = prefs.getValue("l2.export.last", "");
            if (input == null && !previous.isBlank()) input = Path.of(previous);
            browser = new AssetBrowser(input, last.isBlank() ? null : Path.of(last),
                    path -> prefs.setValue("l2.browser.previous", path.toString()),
                    item -> { selected = item; doOKAction(); });
            init();
            setCancelButtonText("Закрыть");
        }

        @Override protected Action @NotNull [] createActions() { return new Action[]{getCancelAction()}; }
        @Override protected JComponent createCenterPanel() { return browser; }
        @Override protected void dispose() {
            browser.stop();
            super.dispose();
        }
    }
}
