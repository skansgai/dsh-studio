package com.deepseek.dshstudio.server;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link DshSessionCompletionTracker} 的判定规则回归测试：
 * 长任务完成通知一次、短任务不通知、会话消失不误报、多会话互不干扰。
 */
public class DshSessionCompletionTrackerTest {

    private static DshSessionSummary session(String id, boolean running) {
        return new DshSessionSummary(id, "会话 " + id, 0L, running, false);
    }

    @Test
    public void longTaskCompletionIsReportedOnce() {
        DshSessionCompletionTracker tracker = new DshSessionCompletionTracker(1000L);

        assertTrue(tracker.update(0L, Arrays.asList(session("a", true))).isEmpty());
        assertTrue(tracker.update(500L, Arrays.asList(session("a", true))).isEmpty());

        List<DshSessionSummary> done = tracker.update(1200L, Arrays.asList(session("a", false)));
        assertEquals(1, done.size());
        assertEquals("a", done.get(0).sessionId);
        assertEquals(0, tracker.trackedCount());

        // 完成后同一会话不再重复通知
        assertTrue(tracker.update(9000L, Arrays.asList(session("a", false))).isEmpty());
    }

    @Test
    public void shortTaskIsNotReported() {
        DshSessionCompletionTracker tracker = new DshSessionCompletionTracker(1000L);

        assertTrue(tracker.update(0L, Arrays.asList(session("b", true))).isEmpty());
        assertTrue(tracker.update(600L, Arrays.asList(session("b", false))).isEmpty());
        assertEquals(0, tracker.trackedCount());
    }

    @Test
    public void durationCountsFromFirstObservation() {
        DshSessionCompletionTracker tracker = new DshSessionCompletionTracker(1000L);

        assertTrue(tracker.update(100L, Arrays.asList(session("c", true))).isEmpty());
        assertTrue(tracker.update(900L, Arrays.asList(session("c", true))).isEmpty());
        List<DshSessionSummary> done = tracker.update(1100L, Arrays.asList(session("c", false)));
        assertEquals(1, done.size());
    }

    @Test
    public void sessionDisappearingIsDroppedWithoutNotification() {
        DshSessionCompletionTracker tracker = new DshSessionCompletionTracker(1000L);

        assertTrue(tracker.update(0L, Arrays.asList(session("d", true))).isEmpty());
        assertTrue(tracker.update(2000L, Collections.emptyList()).isEmpty());
        assertEquals(0, tracker.trackedCount());
        // 状态已丢弃：之后即使再看到它空闲，也不当成「刚完成」
        assertTrue(tracker.update(3000L, Arrays.asList(session("d", false))).isEmpty());
    }

    @Test
    public void multipleSessionsAreTrackedIndependently() {
        DshSessionCompletionTracker tracker = new DshSessionCompletionTracker(1000L);

        assertTrue(tracker.update(0L, Arrays.asList(session("x", true), session("y", true))).isEmpty());
        List<DshSessionSummary> first = tracker.update(1200L,
                Arrays.asList(session("x", false), session("y", true)));
        assertEquals(1, first.size());
        assertEquals("x", first.get(0).sessionId);
        assertEquals(1, tracker.trackedCount());

        List<DshSessionSummary> second = tracker.update(2400L,
                Arrays.asList(session("x", false), session("y", false)));
        assertEquals(1, second.size());
        assertEquals("y", second.get(0).sessionId);
    }

    @Test
    public void resetClearsTracking() {
        DshSessionCompletionTracker tracker = new DshSessionCompletionTracker(1000L);

        assertTrue(tracker.update(0L, Arrays.asList(session("e", true))).isEmpty());
        tracker.reset();
        assertEquals(0, tracker.trackedCount());
        assertTrue(tracker.update(5000L, Arrays.asList(session("e", false))).isEmpty());
    }
}
