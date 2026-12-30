package com.deepseek.dshstudio.ui;

import com.deepseek.dshstudio.approval.DshApprovalRequest;
import com.deepseek.dshstudio.approval.DshIdeApprovalServer;
import com.deepseek.dshstudio.approval.DshApprovalPreview.Preview;
import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffManager;
import com.intellij.diff.DiffRequestPanel;
import com.intellij.diff.contents.DocumentContent;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * 工具窗口「文件审批」标签页：用 IDE 原生 DiffManager 展示 agent 拟写入的 before/after，
 * 由用户决定放行还是拒绝。
 * <p>
 * 三个动作：
 * <ul>
 *   <li><b>允许一次</b>：回传 {@code allow}，dsh 按原参数执行写入；</li>
 *   <li><b>仅应用左侧</b>：把左侧（可逐处 apply 过 hunk 的文档）写回文件，并回传 {@code deny}
 *       阻止 dsh 再按原参数覆盖 —— 实现「逐处接受/拒绝」；</li>
 *   <li><b>拒绝</b>：回传 {@code deny}，文件保持不动。</li>
 * </ul>
 * 所有方法均在 EDT 调用（由 {@link DshIdeApprovalServer} 调度）；超时/异常时 {@code onDecide}
 * 由服务端 fail-closed 置为 deny。
 */
public final class DshApprovalPanel extends JPanel implements Disposable {

    private static final Logger LOG = Logger.getInstance(DshApprovalPanel.class);

    private final @NotNull Project project;
    private final @NotNull DiffRequestPanel diffPanel;
    private final @NotNull JLabel titleLabel = new JLabel("等待 agent 的文件改动…", SwingConstants.LEFT);
    private final @NotNull JLabel countdownLabel = new JLabel("", SwingConstants.RIGHT);
    private final @NotNull JButton allowButton = new JButton("允许一次");
    private final @NotNull JButton partialButton = new JButton("仅应用左侧");
    private final @NotNull JButton denyButton = new JButton("拒绝");
    private final @NotNull Runnable onRequestShown;

    private volatile @Nullable DshApprovalRequest currentRequest;
    private volatile @Nullable Consumer<String> currentDecide;
    private volatile @Nullable DocumentContent leftContent;
    private volatile @Nullable Timer countdownTimer;
    private volatile int secondsLeft;

    public DshApprovalPanel(@NotNull Project project, @NotNull Runnable onRequestShown) {
        super(new BorderLayout());
        this.project = project;
        this.onRequestShown = onRequestShown;
        this.diffPanel = DiffManager.getInstance().createRequestPanel(project, this, null);

        JPanel header = new JPanel(new BorderLayout(8, 0));
        header.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        titleLabel.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 8));
        header.add(titleLabel, BorderLayout.CENTER);
        header.add(countdownLabel, BorderLayout.EAST);
        add(header, BorderLayout.NORTH);
        add(diffPanel.getComponent(), BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout(8, 0));
        footer.setBorder(BorderFactory.createEmptyBorder(4, 8, 6, 8));
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        allowButton.addActionListener(e -> finish("allow"));
        partialButton.addActionListener(e -> applyLeftAndDeny());
        denyButton.addActionListener(e -> finish("deny"));
        buttons.add(allowButton);
        buttons.add(partialButton);
        buttons.add(denyButton);
        footer.add(new JLabel("左侧可逐处应用；「仅应用左侧」会写入左侧内容并拒绝 dsh 覆盖"), BorderLayout.WEST);
        footer.add(buttons, BorderLayout.EAST);
        add(footer, BorderLayout.SOUTH);

        setButtonsEnabled(false);
    }

    /** 展示一次审批请求；服务端会在另一个线程等待 {@code onDecide}。 */
    public void show(@NotNull DshApprovalRequest request, @NotNull Consumer<String> onDecide) {
        Preview preview = request.preview;
        if (preview == null) {
            titleLabel.setText("无法解析 " + request.toolName + " 的改动（已自动拒绝）");
            countdownLabel.setText("");
            setButtonsEnabled(false);
            onDecide.accept("deny");
            return;
        }
        currentRequest = request;
        currentDecide = onDecide;
        leftContent = null;
        titleLabel.setText(request.toolName + "  →  " + preview.path);
        countdownLabel.setText(DshIdeApprovalServer.APPROVAL_TIMEOUT_SECONDS + "s");
        setButtonsEnabled(true);

        try {
            String fileName = preview.path.isEmpty() ? "patch.diff"
                    : Path.of(preview.path).getFileName().toString();
            FileType fileType = FileTypeManager.getInstance().getFileTypeByFileName(fileName);
            DocumentContent left = preview.editable
                    ? DiffContentFactory.getInstance().createEditable(project, preview.before, fileType)
                    : DiffContentFactory.getInstance().create(project, preview.before, fileType, true);
            DocumentContent right = DiffContentFactory.getInstance().create(project, preview.after, fileType, true);
            leftContent = left;
            SimpleDiffRequest diffRequest = new SimpleDiffRequest(
                    "文件改动确认 · " + preview.path,
                    left, right,
                    "当前文件", "拟写入内容");
            diffPanel.setRequest(diffRequest);
        } catch (Exception e) {
            LOG.warn("Failed to build approval diff", e);
            titleLabel.setText("生成原生 Diff 失败：" + e.getMessage() + "（请拒绝或等待超时）");
            allowButton.setEnabled(false);
            partialButton.setEnabled(false);
        }

        startCountdown();
        onRequestShown.run();
    }

    /** 超时或服务器停止时清空待审批态；服务端已按 fail-closed 回传 deny。 */
    public void closeIfPending() {
        stopCountdown();
        currentRequest = null;
        currentDecide = null;
        leftContent = null;
        setButtonsEnabled(false);
        countdownLabel.setText("已结束");
    }

    private void startCountdown() {
        stopCountdown();
        secondsLeft = DshIdeApprovalServer.APPROVAL_TIMEOUT_SECONDS;
        Timer t = new Timer(1000, e -> {
            secondsLeft--;
            countdownLabel.setText(Math.max(0, secondsLeft) + "s");
            if (secondsLeft <= 0) stopCountdown();
        });
        countdownTimer = t;
        t.start();
    }

    private void stopCountdown() {
        Timer t = countdownTimer;
        countdownTimer = null;
        if (t != null) t.stop();
    }

    private void setButtonsEnabled(boolean enabled) {
        allowButton.setEnabled(enabled);
        partialButton.setEnabled(enabled);
        denyButton.setEnabled(enabled);
    }

    private void finish(@NotNull String decision) {
        Consumer<String> cb = currentDecide;
        currentDecide = null;
        currentRequest = null;
        leftContent = null;
        stopCountdown();
        setButtonsEnabled(false);
        countdownLabel.setText("已" + ("allow".equals(decision) ? "允许" : "拒绝"));
        if (cb != null) cb.accept(decision);
    }

    /** 用户在原生 diff 左侧逐处接受/还原后，直接把左侧文本写盘，并通知 dsh 不要再覆盖。 */
    private void applyLeftAndDeny() {
        DshApprovalRequest req = currentRequest;
        DocumentContent left = leftContent;
        if (req == null || req.preview == null || !req.preview.editable
                || req.preview.targetFile == null || left == null) {
            finish("deny");
            return;
        }
        Path target = req.preview.targetFile;
        String text = left.getDocument().getText();
        try {
            Path parent = target.getParent();
            if (parent != null) Files.createDirectories(parent);
            if (!Files.exists(target)) Files.createFile(target);
            VirtualFile vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target);
            if (vf == null || !vf.isWritable()) {
                throw new java.io.IOException("IDE 无法写入目标文件: " + target);
            }
            WriteAction.run(() -> vf.setBinaryContent(text.getBytes(StandardCharsets.UTF_8)));
            titleLabel.setText("已应用左侧改动到 " + req.preview.path + "（已阻止 dsh 覆盖）");
        } catch (Exception e) {
            LOG.warn("Failed to apply partial diff", e);
            com.intellij.notification.NotificationGroupManager.getInstance()
                    .getNotificationGroup(com.deepseek.dshstudio.DshStudioConstants.NOTIFICATION_GROUP_ID)
                    .createNotification("应用左侧改动失败", String.valueOf(e.getMessage()),
                            com.intellij.notification.NotificationType.WARNING)
                    .notify(project);
            finish("deny");
            return;
        }
        finish("deny");
    }

    @Override
    public void dispose() {
        stopCountdown();
        currentDecide = null;
        currentRequest = null;
    }
}
