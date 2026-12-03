package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The analysis behind "Compare dumps": which threads did not move between samples, which burnt CPU. */
class ThreadCompareTest {
    private static ThreadCompare.Snap t(long id, String state, Long cpu, String... frames) {
        return new ThreadCompare.Snap(id, "t" + id, state, cpu, List.of(frames), null, null);
    }

    private static ThreadCompare.Sample s(ThreadCompare.Snap... threads) {
        return new ThreadCompare.Sample(0, List.of(threads), false);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> a, String key) {
        return (List<Map<String, Object>>) a.get(key);
    }

    private static List<Long> ids(Map<String, Object> a, String key) {
        List<Long> out = new ArrayList<>();
        for (Map<String, Object> m : list(a, key)) {
            out.add(((Number) m.get("id")).longValue());
        }
        return out;
    }

    @Test
    void aThreadWhoseTopFrameStaysIsStuckAndOneThatMovesIsNot() {
        Map<String, Object> a = ThreadCompare.analyze(List.of(
                s(t(1, "RUNNABLE", null, "a", "b", "c"), t(2, "RUNNABLE", null, "x", "m")),
                s(t(1, "RUNNABLE", null, "a", "b", "d"), t(2, "RUNNABLE", null, "y", "m")),
                s(t(1, "RUNNABLE", null, "a", "b", "c"), t(2, "RUNNABLE", null, "x", "m"))));
        assertEquals(List.of(1L), ids(a, "stuck"));
        Map<String, Object> one = list(a, "stuck").get(0);
        assertEquals("a", one.get("frame"));
        assertEquals(List.of("a", "b"), one.get("frames"), "the frames all samples share from the top");
        assertEquals("t1", one.get("name"));
        assertEquals("RUNNABLE", one.get("state"));
    }

    @Test
    void onlyRunnableOrBlockedInEverySampleCounts() {
        Map<String, Object> a = ThreadCompare.analyze(List.of(
                s(t(3, "WAITING", null, "w"), t(4, "RUNNABLE", null, "r"), t(5, "BLOCKED", null, "b"), t(6, "BLOCKED", null, "q"),
                        t(7, "TIMED_WAITING", null, "z")),
                s(t(3, "WAITING", null, "w"), t(4, "WAITING", null, "r"), t(5, "BLOCKED", null, "b"), t(6, "RUNNABLE", null, "q"),
                        t(7, "TIMED_WAITING", null, "z")),
                s(t(3, "WAITING", null, "w"), t(4, "RUNNABLE", null, "r"), t(5, "BLOCKED", null, "b"), t(6, "BLOCKED", null, "q"),
                        t(7, "TIMED_WAITING", null, "z"))));
        assertEquals(List.of(5L, 6L), ids(a, "stuck"));
        assertEquals(List.of(5L), ids(a, "blocked"), "BLOCKED in every sample");
    }

    @Test
    void threadsThatComeOrGoAreIgnoredAndCounted() {
        Map<String, Object> a = ThreadCompare.analyze(List.of(
                s(t(1, "RUNNABLE", 0L, "a"), t(7, "RUNNABLE", 0L, "a")),
                s(t(1, "RUNNABLE", 5L, "a"), t(7, "RUNNABLE", 900L, "a"), t(8, "BLOCKED", 0L, "b")),
                s(t(1, "RUNNABLE", 9L, "a"), t(8, "BLOCKED", 900L, "b"))));
        assertEquals(List.of(1L), ids(a, "stuck"));
        assertEquals(List.of(), ids(a, "blocked"));
        assertEquals(List.of(1L), ids(a, "hot"));
        assertEquals(2, ((Number) a.get("ignored")).intValue());
        assertEquals(1, ((Number) a.get("common")).intValue());
    }

    @Test
    void hotThreadsAreOrderedByCpuDeltaAndCapped() {
        List<ThreadCompare.Snap> first = new ArrayList<>();
        List<ThreadCompare.Snap> last = new ArrayList<>();
        for (int i = 1; i <= 15; i++) {
            first.add(t(i, "WAITING", 1000L, "f" + i));
            last.add(t(i, "WAITING", 1000L + i * 10L, "g" + i));
        }
        first.add(t(100, "RUNNABLE", 10L, "x"));
        last.add(t(100, "RUNNABLE", 10L, "x")); // used no CPU: not hot
        first.add(t(101, "RUNNABLE", null, "x"));
        last.add(t(101, "RUNNABLE", null, "y")); // no CPU time: not hot
        Map<String, Object> a = ThreadCompare.analyze(List.of(new ThreadCompare.Sample(0, first, false),
                new ThreadCompare.Sample(1, last, false)));
        assertEquals(List.of(15L, 14L, 13L, 12L, 11L, 10L, 9L, 8L, 7L, 6L), ids(a, "hot"));
        assertEquals(150L, ((Number) list(a, "hot").get(0).get("cpuMs")).longValue());
        assertEquals(true, a.get("cpuTime"));
    }

    @Test
    void withoutCpuTimeThereAreNoHotThreads() {
        Map<String, Object> a = ThreadCompare.analyze(List.of(s(t(1, "RUNNABLE", null, "a")), s(t(1, "RUNNABLE", null, "a"))));
        assertEquals(List.of(), ids(a, "hot"));
        assertEquals(false, a.get("cpuTime"));
    }

    @Test
    void emptyStacksAreNeverStuckButBlockedStillCounts() {
        Map<String, Object> a = ThreadCompare.analyze(List.of(
                s(t(1, "RUNNABLE", null), t(2, "BLOCKED", null), t(3, "RUNNABLE", null, "a")),
                s(t(1, "RUNNABLE", null), t(2, "BLOCKED", null), t(3, "RUNNABLE", null))));
        assertEquals(List.of(), ids(a, "stuck"));
        assertEquals(List.of(2L), ids(a, "blocked"));
        assertNull(list(a, "blocked").get(0).get("frame"));
    }

    @Test
    void listsAreCappedButCounted() {
        List<ThreadCompare.Snap> one = new ArrayList<>();
        for (int i = 0; i < ThreadCompare.MAX_LISTED + 10; i++) {
            one.add(t(i, "BLOCKED", null, "lock"));
        }
        Map<String, Object> a = ThreadCompare.analyze(List.of(new ThreadCompare.Sample(0, one, false),
                new ThreadCompare.Sample(1, one, false)));
        assertEquals(ThreadCompare.MAX_LISTED, list(a, "stuck").size());
        assertEquals(ThreadCompare.MAX_LISTED, list(a, "blocked").size());
        assertEquals(ThreadCompare.MAX_LISTED + 10, ((Number) a.get("stuckCount")).intValue());
        assertEquals(ThreadCompare.MAX_LISTED + 10, ((Number) a.get("blockedCount")).intValue());
    }

    @Test
    void nativeTopFramesAreListedAfterTheOthers() {
        Map<String, Object> a = ThreadCompare.analyze(List.of(
                s(t(1, "RUNNABLE", null, "sun.nio.ch.Net.poll(Native Method)"), t(2, "RUNNABLE", null, "app.Loop.spin(Loop.java:3)")),
                s(t(1, "RUNNABLE", null, "sun.nio.ch.Net.poll(Native Method)"), t(2, "RUNNABLE", null, "app.Loop.spin(Loop.java:3)"))));
        assertEquals(List.of(2L, 1L), ids(a, "stuck"));
        assertEquals(true, list(a, "stuck").get(1).get("native"));
        assertEquals(false, list(a, "stuck").get(0).get("native"));
    }

    @Test
    void aSnapIsBounded() {
        StackTraceElement[] deep = new StackTraceElement[100];
        Arrays.fill(deep, new StackTraceElement("C", "m", "C.java", 1));
        ThreadCompare.Budget b = new ThreadCompare.Budget(1_000_000);
        ThreadCompare.Snap s = ThreadCompare.snap(1, "n".repeat(5000), "RUNNABLE", 1L, deep, "l".repeat(5000), "o".repeat(5000), b);
        assertEquals(ThreadCompare.MAX_DEPTH, s.frames().size(), "a target may send more frames than asked for");
        assertTrue(s.name().length() <= ThreadCompare.MAX_NAME, "name " + s.name().length());
        assertTrue(s.lock().length() <= ThreadCompare.MAX_NAME);
        assertTrue(s.lockOwner().length() <= ThreadCompare.MAX_NAME);
        StackTraceElement huge = new StackTraceElement("C".repeat(5000), "m", "C.java", 1);
        ThreadCompare.Snap h = ThreadCompare.snap(2, "x", "RUNNABLE", null, new StackTraceElement[] {huge}, null, null, b);
        assertTrue(h.frames().get(0).length() <= ThreadCompare.MAX_FRAME, "frame " + h.frames().get(0).length());
        assertFalse(b.cut);
    }

    @Test
    void aSampleOverItsBudgetKeepsOnlyTopFrames() {
        StackTraceElement[] st = new StackTraceElement[10];
        Arrays.fill(st, new StackTraceElement("Cls", "method", "Cls.java", 1)); // "Cls.method(Cls.java:1)": 22 characters
        ThreadCompare.Budget b = new ThreadCompare.Budget(100);
        assertEquals(4, ThreadCompare.snap(1, "a", "RUNNABLE", null, st, null, null, b).frames().size());
        assertTrue(b.cut);
        assertEquals(1, ThreadCompare.snap(2, "b", "RUNNABLE", null, st, null, null, b).frames().size(), "the top frame stays");
    }

    @Test
    void parametersAreWholeNumbersInRange() {
        assertEquals(3, ThreadCompare.param(null, "count", 2, 5, 3));
        assertEquals(2, ThreadCompare.param("2", "count", 2, 5, 3));
        assertEquals(5, ThreadCompare.param("5", "count", 2, 5, 3));
        for (String bad : new String[] {"1", "6", "", "abc", "3.0", "+3", "-3", " 3", "99999999999999999999"}) {
            assertThrows(IllegalArgumentException.class, () -> ThreadCompare.param(bad, "count", 2, 5, 3), bad);
        }
    }
}
