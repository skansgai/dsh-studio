package com.deepseek.dshstudio.ui;

import com.deepseek.dshstudio.DshStudioConstants;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationAction;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * IDE 通知与「点击直达」辅助：统一走 {@code DshStudio.Notifications} 分组（BALLOON）。
 * <p>
 * 通知本身是非模态气球，不抢焦点、不打断当前编辑；只有用户点了动作按钮才会激活工具窗口。
 */
public final class DshIdeNotifications {

    private DshIdeNotifications() {
    }

    /**
     * 弹一条 IDE 通知。
     *
     * @param actionText 动作按钮文案；与 action 同时为 null 时不加按钮
     */
    public static void notify(@NotNull Project project, @NotNull String title, @NotNull String content,
                              @NotNull NotificationType type,
                              @Nullable String actionText, @Nullable Runnable action) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (project.isDisposed()) {
                return;
            }
            Notification notification = NotificationGroupManager.getInstance()
                    .getNotificationGroup(DshStudioConstants.NOTIFICATION_GROUP_ID)
                    .createNotification(title, content, type);
            if (actionText != null && action != null) {
                notification.addAction(new NotificationAction(actionText) {
                    @Override
                    public void actionPerformed(@NotNull AnActionEvent e, @NotNull Notification n) {
                        n.expire();
                        action.run();
                    }
                });
            }
            notification.notify(project);
        });
    }

    /** 打开（激活）工具窗口。 */
    public static void openToolWindow(@NotNull Project project) {
        if (project.isDisposed()) {
            return;
        }
        ToolWindow toolWindow = ToolWindowManager.getInstance(project)
                .getToolWindow(DshStudioConstants.TOOL_WINDOW_ID);
        if (toolWindow == null) {
            return;
        }
        toolWindow.activate(null, true, true);
    }

    /** 打开工具窗口并切到 Harness 标签页。 */
    public static void openHarnessTab(@NotNull Project project) {
        openToolWindow(project);
        ApplicationManager.getApplication().invokeLater(() -> {
            if (project.isDisposed()) {
                return;
            }
            DshToolWindowPanel panel = DshToolWindowPanel.find(project);
            if (panel != null) {
                panel.selectHarnessTab();
            }
        });
    }

    /** 打开工具窗口并切到「文件审批」标签页。 */
    public static void openApprovalTab(@NotNull Project project) {
        openToolWindow(project);
        ApplicationManager.getApplication().invokeLater(() -> {
            if (project.isDisposed()) {
                return;
            }
            DshToolWindowPanel panel = DshToolWindowPanel.find(project);
            if (panel != null) {
                panel.selectApprovalTab();
            }
        });
    }
}
