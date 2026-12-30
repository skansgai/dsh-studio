package com.deepseek.dshstudio.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 长任务完成判定（纯逻辑，不依赖 IDE，便于单测）。
 * <p>
 * 输入每一轮 {@code session.list} 的快照，输出「这一轮刚刚结束、且运行时长达到阈值」的会话：
 * <ul>
 *   <li>只认 {@code running=true → false} 的跳变，不会对一直空闲的会话误报；</li>
 *   <li>运行时长从<b>首次观察到 running=true</b> 起算（插件可能在中途才开始观察）；</li>
 *   <li>时长不足阈值（短问答）的不通知；</li>
 *   <li>会话从列表消失时丢弃跟踪状态，不通知；</li>
 *   <li>同一会话完成后即清除状态，不会重复通知。</li>
 * </ul>
 */
public final class DshSessionCompletionTracker {

    /** 达到这个运行时长才算「长任务」，短问答不打扰用户。 */
    public static final long LONG_TASK_THRESHOLD_MS = 15_000L;

    private final long thresholdMs;
    /** sessionId → 首次观察到 running=true 的时间（毫秒）。 */
    private final Map<String, Long> runningSince = new HashMap<>();

    public DshSessionCompletionTracker() {
        this(LONG_TASK_THRESHOLD_MS);
    }

    public DshSessionCompletionTracker(long thresholdMs) {
        this.thresholdMs = thresholdMs;
    }

    /**
     * 喂入一轮 {@code session.list} 快照。
     *
     * @param nowMs    本轮时间（毫秒，单调即可）
     * @param sessions 本轮列表
     * @return 刚刚结束且达到阈值的长任务会话
     */
    public List<DshSessionSummary> update(long nowMs, List<DshSessionSummary> sessions) {
        List<DshSessionSummary> completed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (sessions != null) {
            for (DshSessionSummary session : sessions) {
                if (session == null || session.sessionId == null) {
                    continue;
                }
                seen.add(session.sessionId);
                if (session.running) {
                    if (!runningSince.containsKey(session.sessionId)) {
                        runningSince.put(session.sessionId, nowMs);
                    }
                    continue;
                }
                Long since = runningSince.remove(session.sessionId);
                if (since != null && nowMs - since >= thresholdMs) {
                    completed.add(session);
                }
            }
        }
        runningSince.keySet().retainAll(seen);
        return completed;
    }

    /** 清空跟踪状态（服务器停止 / 关闭通知时调用）。 */
    public void reset() {
        runningSince.clear();
    }

    /** 当前正在跟踪（观察到 running=true 且尚未结束）的会话数。 */
    public int trackedCount() {
        return runningSince.size();
    }
}
