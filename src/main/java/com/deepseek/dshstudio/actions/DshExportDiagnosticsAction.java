package com.deepseek.dshstudio.actions;

import com.deepseek.dshstudio.diagnostics.DshDiagnosticReport;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

/**
 * Tools 菜单入口：一键导出诊断报告（IDE / 插件 / Node / 运行时 / 端口 / Server Log，token 已脱敏）。
 */
public final class DshExportDiagnosticsAction extends AnAction {

    @Override
    public void update(@NotNull AnActionEvent e) {
        e.getPresentation().setEnabled(e.getProject() != null);
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        if (project != null) {
            DshDiagnosticReport.export(project, null);
        }
    }
}
