package com.deepseek.dshstudio.server;

import com.deepseek.dshstudio.settings.DshSettingsState;
import com.deepseek.dshstudio.ui.DshIdeNotifications;
import com.deepseek.dshstudio.ui.DshToolWindowPanel;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 会话活动轮询器：长任务在后台完成时发一条 IDE 通知（非模态、不抢焦点、不打断当前编辑）。
 * <p>
 * 依据 dsh 0.2.x 的 {@code session.list}（SessionSummary 带 {@code running} 与标题）做轻量轮询，
 * 每 {@value #POLL_INTERVAL_MS} 毫秒一次只读 RPC。不采用 WebSocket 事件流（{@code /api/remote.mux}）：
 * 握手与协议复杂度高，而轮询开销在本地回环上可忽略。
 * <p>
 * 生命周期随 {@link DshServerManager}：构造时启动、{@code dispose()} 时停止。
 */
public final class DshSessionCompletionWatcher {

    /** 轮询间隔：session.list 是本地只读 RPC，3 秒一次开销可忽略。 */
    static final long POLL_INTERVAL_MS = 3_000L;

    private final Project project;
    private final DshSessionCompletionTracker tracker = new DshSessionCompletionTracker();
    private volatile boolean running;
    private volatile ScheduledFuture<?> future;

    public DshSessionCompletionWatcher(@NotNull Project project) {
        this.project = project;
    }

    /** 启动轮询（幂等）。 */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        future = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
                this::pollSafely, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /** 停止轮询并清空跟踪状态（幂等）。 */
    public synchronized void stop() {
        running = false;
        ScheduledFuture<?> f = future;
        future = null;
        if (f != null) {
            f.cancel(false);
        }
        tracker.reset();
    }

    private void pollSafely() {
        try {
            pollOnce();
        } catch (Throwable ignored) {
            // 轮询线程里任何异常都不能冒泡：ScheduledExecutor 会静默停掉后续执行
        }
    }

    /** 一轮轮询。 */
    void pollOnce() {
        if (!running || project.isDisposed()) {
            return;
        }
        DshSettingsState settings = DshSettingsState.getInstance();
        if (settings != null && !settings.notifyOnTaskCompletion) {
            tracker.reset();
            return;
        }
        DshServerManager manager = DshServerManager.getInstance(project);
        if (manager.getState() != DshServerManager.ServerState.RUNNING) {
            // 服务器没在跑（启动中 / 已停止）：清空跟踪，避免把「重启前 running」误判成完成
            tracker.reset();
            return;
        }
        List<DshSessionSummary> sessions;
        try {
            sessions = DshApiClient.getInstance(project).listSessions();
        } catch (Exception e) {
            // 瞬时失败（探测超时 / 服务器正忙）：保留状态，下一轮再试
            return;
        }
        List<DshSessionSummary> completed = tracker.update(System.currentTimeMillis(), sessions);
        for (DshSessionSummary session : completed) {
            if (DshToolWindowPanel.isHarnessTabVisible(project)) {
                continue; // 用户正盯着 Harness 页面，不必再打扰
            }
            DshIdeNotifications.notify(project,
                    "Harness 任务已完成",
                    StringUtil.escapeXmlEntities(session.displayTitle()) + " 的回合已结束。",
                    NotificationType.INFORMATION,
                    "打开 Harness",
                    () -> DshIdeNotifications.openHarnessTab(project));
        }
    }
}
