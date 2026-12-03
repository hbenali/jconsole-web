package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.management.JMException;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

/**
 * "Compare dumps" on the Threads tab: a few thread samples some seconds apart, and what did not change between them.
 * A thread that is RUNNABLE or BLOCKED in every sample on the same top frame is stuck (a loop, a lock, a call that
 * never returns); the CPU time used between the first and the last sample shows the hot ones. Everything a JVM sends
 * is bounded: threads per sample, frames per thread, characters per name and frame, and stack characters per sample.
 */
final class ThreadCompare {
    private ThreadCompare() {}

    static final int MIN_COUNT = 2;
    static final int MAX_COUNT = 5;
    static final int DEFAULT_COUNT = 3;
    static final int MIN_INTERVAL_MS = 500;
    static final int MAX_INTERVAL_MS = 5000;
    static final int DEFAULT_INTERVAL_MS = 2000;
    /** Frames asked for per thread (and kept, whatever the JVM sends). */
    static final int MAX_DEPTH = 32;
    /** Characters kept of a thread or lock name. */
    static final int MAX_NAME = 200;
    /** Characters kept of one stack frame. */
    static final int MAX_FRAME = 300;
    /** Threads per sample by default. */
    static final int MAX_THREADS = 2000;
    /** Threads per sample; tests lower it. */
    static volatile int maxThreads = MAX_THREADS;
    /** Stack characters per sample; past them a thread keeps its top frame only. */
    static final int FRAME_BUDGET = 1_500_000;
    /** Entries per result list (the counts say how many there were). */
    static final int MAX_LISTED = 50;
    /** How many hot threads are listed. */
    static final int HOT = 10;
    /** Time one comparison may hold an HTTP worker by default, sampling and waiting included. */
    static final long MAX_REQUEST_MS = 25_000;
    /** The limit above; tests lower it. */
    static volatile long maxRequestMs = MAX_REQUEST_MS;
    /** No answer to one sample for this long (within the request budget): the JVM is stuck, not slow. */
    static final long STUCK_AFTER_MS = 20_000;
    static volatile long stuckAfterMs = STUCK_AFTER_MS;

    private static final ObjectName THREADING = name();

    private static ObjectName name() {
        try {
            return new ObjectName(ManagementFactory.THREAD_MXBEAN_NAME);
        } catch (JMException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One thread in one sample. */
    record Snap(long id, String name, String state, Long cpuMs, List<String> frames, String lock, String lockOwner) {}

    /** One sample: when it was taken, its threads, and whether a limit cut it short. */
    record Sample(long at, List<Snap> threads, boolean truncated) {}

    /** Stack characters one sample may still use. */
    static final class Budget {
        int left;
        boolean cut;

        Budget(int left) {
            this.left = left;
        }
    }

    /** A query parameter: absent is {@code dflt}; anything but a whole number in [min, max] is a 400. */
    static int param(String raw, String name, int min, int max, int dflt) {
        if (raw == null) {
            return dflt;
        }
        if (raw.matches("\\d{1,6}")) {
            int v = Integer.parseInt(raw);
            if (v >= min && v <= max) {
                return v;
            }
        }
        throw new IllegalArgumentException(name + ": a whole number from " + min + " to " + max);
    }

    /** At most {@code max} characters, a cut one ending in an ellipsis; a surrogate pair is never split. */
    static String cap(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        int end = max - 1;
        if (Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end) + "…";
    }

    /** One thread, bounded: at most {@link #MAX_DEPTH} frames, the top one always, the rest while the budget lasts. */
    static Snap snap(long id, String name, String state, Long cpuMs, StackTraceElement[] st, String lock, String lockOwner,
            Budget b) {
        List<String> frames = new ArrayList<>();
        for (int i = 0; st != null && i < Math.min(st.length, MAX_DEPTH); i++) {
            String f = cap(String.valueOf(st[i]), MAX_FRAME);
            if (i > 0 && f.length() > b.left) {
                b.cut = true;
                break;
            }
            b.left = Math.max(0, b.left - f.length());
            frames.add(f);
        }
        return new Snap(id, cap(name, MAX_NAME), state, cpuMs, frames, cap(lock, MAX_NAME), cap(lockOwner, MAX_NAME));
    }

    /**
     * One sample, read with three calls (thread ids, thread infos, CPU times) rather than one per thread. {@code skip}
     * is a thread id left out (the sampling thread itself when the target is this JVM), or -1.
     */
    static Sample sample(MBeanServerConnection c, long skip) throws IOException, JMException, Targets.TargetException {
        long at = System.currentTimeMillis();
        Object all = c.getAttribute(THREADING, "AllThreadIds");
        if (!(all instanceof long[] ids0)) {
            throw new Targets.TargetException(502, "the JVM sent no thread ids", null);
        }
        long[] ids = Arrays.stream(ids0).filter(x -> x != skip).toArray();
        boolean truncated = ids.length > maxThreads;
        if (truncated) {
            ids = Arrays.copyOf(ids, maxThreads);
        }
        Object infos = c.invoke(THREADING, "getThreadInfo", new Object[] {ids, MAX_DEPTH},
                new String[] {long[].class.getName(), int.class.getName()});
        if (!(infos instanceof CompositeData[] cds)) {
            throw new Targets.TargetException(502, "the JVM sent no thread information", null);
        }
        Map<Long, Long> cpu = new HashMap<>();
        try {
            Object t = c.invoke(THREADING, "getThreadCpuTime", new Object[] {ids}, new String[] {long[].class.getName()});
            if (t instanceof long[] ns && ns.length == ids.length) {
                for (int i = 0; i < ids.length; i++) {
                    if (ns[i] >= 0) {
                        cpu.put(ids[i], ns[i] / 1_000_000);
                    }
                }
            }
        } catch (JMException | RuntimeException e) {
            // no com.sun.management.ThreadMXBean, or CPU time is off: samples without it
        }
        Budget b = new Budget(FRAME_BUDGET);
        List<Snap> threads = new ArrayList<>();
        for (int i = 0; i < Math.min(cds.length, maxThreads); i++) {
            if (cds[i] == null) {
                continue; // ended in between
            }
            ThreadInfo t;
            try {
                t = ThreadInfo.from(cds[i]);
            } catch (IllegalArgumentException e) {
                throw new Targets.TargetException(502, "the JVM sent malformed thread information", null);
            }
            if (t.getThreadId() == skip) {
                continue;
            }
            threads.add(snap(t.getThreadId(), t.getThreadName(), String.valueOf(t.getThreadState()), cpu.get(t.getThreadId()),
                    t.getStackTrace(), t.getLockName(), t.getLockOwnerName(), b));
        }
        return new Sample(at, threads, truncated || cds.length > maxThreads || b.cut);
    }

    /**
     * Takes {@code count} samples {@code intervalMs} apart (from the start of one to the start of the next). Each one is
     * a bounded call to {@code target} ({@code stuck} drops the connection when it hangs), and the whole run ends within
     * {@link #maxRequestMs} (or is a 504): it holds an HTTP worker all along.
     */
    static List<Sample> take(MBeanServerConnection c, String target, int count, long intervalMs, Runnable stuck)
            throws IOException, Targets.TargetException {
        boolean self = c == ManagementFactory.getPlatformMBeanServer();
        long start = System.nanoTime();
        long deadline = start + TimeUnit.MILLISECONDS.toNanos(maxRequestMs);
        List<Sample> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            long wait = start + TimeUnit.MILLISECONDS.toNanos(i * intervalMs) - System.nanoTime();
            try {
                if (wait > 0) {
                    TimeUnit.NANOSECONDS.sleep(wait);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Targets.TargetException(503, "the server is stopping", null);
            }
            long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0) {
                throw tooSlow(count);
            }
            // a call cut short by this request's time limit says nothing about the JVM: it answers, only slowly, so its
            // connection (and every user's live view on it) stays. A call that had the stuck limit (20 s, within the
            // 25 s budget) and still no answer is stuck: dropping the connection frees the JVM's call slots
            long limit = Math.min(JmxCalls.callTimeoutMs, left);
            boolean cutByRequest = limit < Math.min(JmxCalls.callTimeoutMs, stuckAfterMs);
            java.util.concurrent.atomic.AtomicBoolean outOfTime = new java.util.concurrent.atomic.AtomicBoolean();
            try {
                out.add(JmxCalls.bounded(target, () -> sample(c, self ? Thread.currentThread().getId() : -1),
                        limit, cutByRequest ? () -> outOfTime.set(true) : stuck));
            } catch (IOException e) {
                if (outOfTime.get()) {
                    throw tooSlow(count);
                }
                throw e;
            }
        }
        return out;
    }

    private static Targets.TargetException tooSlow(int count) {
        return new Targets.TargetException(504, "the JVM answers too slowly for " + count + " samples within "
                + maxRequestMs / 1000 + " s; try fewer samples or a shorter interval", null);
    }

    private static boolean busy(String state) {
        return state.equals("RUNNABLE") || state.equals("BLOCKED");
    }

    private static String top(Snap t) {
        return t.frames().isEmpty() ? null : t.frames().get(0);
    }

    /**
     * What the samples say, over the threads present in all of them (the others are counted as {@code ignored}):
     * {@code stuck} (RUNNABLE or BLOCKED every time, same top frame; non-native frames first), {@code blocked} (BLOCKED
     * every time) and {@code hot} (most CPU time used from the first sample to the last).
     */
    static Map<String, Object> analyze(List<Sample> samples) {
        List<Map<Long, Snap>> byId = new ArrayList<>();
        Map<Long, Integer> seen = new LinkedHashMap<>();
        for (Sample s : samples) {
            Map<Long, Snap> m = new LinkedHashMap<>();
            for (Snap t : s.threads()) {
                if (m.putIfAbsent(t.id(), t) == null) {
                    seen.merge(t.id(), 1, Integer::sum);
                }
            }
            byId.add(m);
        }
        List<Map<String, Object>> stuck = new ArrayList<>();
        List<Map<String, Object>> blocked = new ArrayList<>();
        List<Map<String, Object>> hot = new ArrayList<>();
        int common = 0;
        int ignored = 0;
        boolean cpuTime = false;
        for (Map.Entry<Long, Integer> e : seen.entrySet()) {
            if (e.getValue() != samples.size()) {
                ignored++;
                continue;
            }
            common++;
            List<Snap> all = new ArrayList<>();
            for (Map<Long, Snap> m : byId) {
                all.add(m.get(e.getKey()));
            }
            Snap first = all.get(0);
            Snap last = all.get(all.size() - 1);
            String frame = top(first);
            boolean sameTop = frame != null && all.stream().allMatch(t -> frame.equals(top(t)));
            if (sameTop && all.stream().allMatch(t -> busy(t.state()))) {
                Map<String, Object> m = entry(last);
                m.put("frame", frame);
                m.put("frames", commonPrefix(all));
                m.put("native", frame.endsWith("(Native Method)"));
                stuck.add(m);
            }
            if (all.stream().allMatch(t -> t.state().equals("BLOCKED"))) {
                Map<String, Object> m = entry(last);
                m.put("frame", top(last));
                blocked.add(m);
            }
            if (first.cpuMs() != null && last.cpuMs() != null) {
                cpuTime = true;
                long d = last.cpuMs() - first.cpuMs();
                if (d > 0) {
                    Map<String, Object> m = entry(last);
                    m.put("cpuMs", d);
                    m.put("frame", top(last));
                    m.put("frames", last.frames());
                    hot.add(m);
                }
            }
        }
        stuck.sort(Comparator.comparing((Map<String, Object> m) -> (Boolean) m.get("native")));
        hot.sort(Comparator.comparing((Map<String, Object> m) -> -(Long) m.get("cpuMs")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("common", common);
        out.put("ignored", ignored);
        out.put("cpuTime", cpuTime);
        // wall time from the first sample to the last: CPU ms over it is the share of one core each hot thread used
        out.put("elapsedMs", samples.isEmpty() ? 0 : samples.get(samples.size() - 1).at() - samples.get(0).at());
        out.put("stuckCount", stuck.size());
        out.put("stuck", new ArrayList<>(stuck.subList(0, Math.min(MAX_LISTED, stuck.size()))));
        out.put("blockedCount", blocked.size());
        out.put("blocked", new ArrayList<>(blocked.subList(0, Math.min(MAX_LISTED, blocked.size()))));
        out.put("hot", new ArrayList<>(hot.subList(0, Math.min(HOT, hot.size()))));
        return out;
    }

    private static Map<String, Object> entry(Snap t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.id());
        m.put("name", t.name());
        m.put("state", t.state());
        m.put("lock", t.lock());
        m.put("lockOwner", t.lockOwner());
        return m;
    }

    /** The frames every sample has in the same place, from the top down to the first difference. */
    private static List<String> commonPrefix(List<Snap> all) {
        List<String> p = all.get(0).frames();
        int n = p.size();
        for (Snap t : all) {
            int i = 0;
            while (i < n && i < t.frames().size() && p.get(i).equals(t.frames().get(i))) {
                i++;
            }
            n = i;
        }
        return new ArrayList<>(p.subList(0, n));
    }

    /** The response: the samples and their analysis. */
    static Map<String, Object> toJson(List<Sample> samples) {
        List<Object> out = new ArrayList<>();
        for (Sample s : samples) {
            List<Object> threads = new ArrayList<>();
            for (Snap t : s.threads()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", t.id());
                m.put("name", t.name());
                m.put("state", t.state());
                m.put("cpuMs", t.cpuMs());
                m.put("frames", t.frames());
                threads.add(m);
            }
            out.add(Json.obj("at", s.at(), "truncated", s.truncated(), "threads", threads));
        }
        return Json.obj("samples", out, "analysis", analyze(samples));
    }
}
