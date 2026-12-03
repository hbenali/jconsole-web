package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import javax.management.MBeanServerConnection;
import javax.management.MalformedObjectNameException;
import javax.management.ObjectName;

/**
 * The "All JVMs" tab: one row of vital signs per JVM (heap, CPU, threads, deadlocks, GC, uptime). It reads this JVM,
 * the --target JVMs, the browser-added connections and the local JVMs that are already connected; a local JVM nobody
 * opened is listed but not read, since reading it would attach to it and start its management agent.
 *
 * <p>Bounded like /metrics ({@link Prometheus}): calls on a pool of their own, one call of at most {@link #timeoutMs}
 * per JVM, a JVM whose earlier call is still stuck is skipped, and the rows are cached for {@link #cacheMs} with one
 * collection at a time, however many browsers poll.
 */
final class Dashboard {
    static final long TIMEOUT_MS = 5_000;
    /** The limit above; tests lower it. */
    static volatile long timeoutMs = TIMEOUT_MS;
    static final long CACHE_MS = 3_000;
    /** The cache time above; tests change it. */
    static volatile long cacheMs = CACHE_MS;
    /** Garbage collectors summed per JVM, at most. */
    static final int MAX_COLLECTORS = 16;
    /** Rows read, at most (the others are listed as skipped). */
    static final int MAX_READ = 64;
    /** Every JVM read at once (threads are made on demand and time out), so none waits behind another's limit. */
    private static final int PARALLEL = MAX_READ;
    private static final long STUCK_FORGET_NS = TimeUnit.MINUTES.toNanos(15);

    private static final ObjectName MEMORY = name(ManagementFactory.MEMORY_MXBEAN_NAME);
    private static final ObjectName THREADING = name(ManagementFactory.THREAD_MXBEAN_NAME);
    private static final ObjectName CLASS_LOADING = name(ManagementFactory.CLASS_LOADING_MXBEAN_NAME);
    private static final ObjectName RUNTIME = name(ManagementFactory.RUNTIME_MXBEAN_NAME);
    private static final ObjectName OS = name(ManagementFactory.OPERATING_SYSTEM_MXBEAN_NAME);
    private static final ObjectName COLLECTORS = name(ManagementFactory.GARBAGE_COLLECTOR_MXBEAN_DOMAIN_TYPE + ",*");

    private record InFlight(long since) {}

    private final Targets targets;
    private final ThreadPoolExecutor pool;
    private final JmxCalls calls = new JmxCalls("dashboard-call", 2 * PARALLEL);
    private final ReentrantLock collecting = new ReentrantLock();
    private final Map<String, InFlight> inFlight = new ConcurrentHashMap<>();
    private volatile List<Object> cached;
    private volatile long cachedAt;

    Dashboard(Targets targets) {
        this.targets = targets;
        pool = new ThreadPoolExecutor(PARALLEL, PARALLEL, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "dashboard");
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
    }

    /** The rows: the cached ones within the cache window or while another request collects. */
    List<Object> rows() {
        List<Object> c = cached;
        if (c != null && fresh()) {
            return c;
        }
        if (!collecting.tryLock()) {
            if (c != null) {
                return c;
            }
            collecting.lock();
        }
        try {
            c = cached;
            if (c != null && fresh()) {
                return c;
            }
            c = collect();
            cached = c;
            cachedAt = System.nanoTime();
            return c;
        } finally {
            collecting.unlock();
        }
    }

    private boolean fresh() {
        return System.nanoTime() - cachedAt < TimeUnit.MILLISECONDS.toNanos(cacheMs);
    }

    private List<Object> collect() {
        long limit = timeoutMs;
        List<Targets.Vm> vms = targets.list();
        List<Future<Map<String, Object>>> futures = new ArrayList<>();
        int read = 0;
        for (Targets.Vm v : vms) {
            boolean idle = v.kind().equals("local") && !targets.isOpen(v.id());
            if (idle || read >= MAX_READ) {
                futures.add(null);
            } else {
                read++;
                boolean local = v.kind().equals("local");
                futures.add(pool.submit(() -> one(v.id(), local, limit)));
            }
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limit + 1_000);
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < vms.size(); i++) {
            Targets.Vm v = vms.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", v.id());
            row.put("name", v.name());
            row.put("kind", v.kind());
            row.put("detail", v.detail());
            Future<Map<String, Object>> f = futures.get(i);
            if (f == null) {
                row.put("state", v.kind().equals("local") ? "idle" : "skipped");
                out.add(row);
                continue;
            }
            Map<String, Object> r;
            try {
                r = f.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException | ExecutionException e) {
                // not cancel(true): a task that started late (queued behind others) has its own time limit, and an
                // interrupted call would look like a lost connection and drop it for everyone
                f.cancel(false);
                r = Json.obj("state", "down", "error", "no answer in time");
            } catch (InterruptedException e) {
                f.cancel(false);
                Thread.currentThread().interrupt();
                r = Json.obj("state", "down", "error", "interrupted");
            }
            row.putAll(r);
            out.add(row);
        }
        return out;
    }

    /** One JVM's row data: state up and its numbers, or down (or busy: an earlier call is still stuck) and why. */
    private Map<String, Object> one(String id, boolean local, long limit) {
        InFlight mine = new InFlight(System.nanoTime());
        InFlight prev = inFlight.putIfAbsent(id, mine);
        if (prev != null) {
            if (mine.since() - prev.since() < STUCK_FORGET_NS) {
                return Json.obj("state", "down", "error", "an earlier call is still waiting for this JVM");
            }
            inFlight.put(id, mine);
        }
        AtomicReference<Targets.Conn> conn = new AtomicReference<>();
        AtomicBoolean stuck = new AtomicBoolean();
        try {
            Map<String, Object> m = calls.call(id, () -> {
                try {
                    // a local JVM only through a connection someone opened: get() would attach to it again
                    Targets.Conn c = local ? targets.peek(id) : targets.get(id);
                    if (c == null) {
                        return null;
                    }
                    conn.set(c);
                    return read(c.mbs);
                } finally {
                    inFlight.remove(id, mine);
                }
            }, limit, () -> {
                stuck.set(true);
                Targets.Conn c = conn.get();
                if (c != null) {
                    targets.drop(id, c);
                }
            });
            if (m == null) {
                return Json.obj("state", "idle");
            }
            m.put("state", "up");
            return m;
        } catch (IOException e) {
            Targets.Conn c = conn.get();
            if (Thread.currentThread().isInterrupted()) {
                return Json.obj("state", "down", "error", "interrupted"); // the server is stopping, the JVM is fine
            }
            if (c != null && !stuck.get()) {
                targets.drop(id, c);
            }
            return Json.obj("state", "down", "error", stuck.get() ? "no answer in time" : "connection lost: " + Targets.rootMessage(e));
        } catch (Targets.TargetException e) {
            return Json.obj("state", "down", "error", e.getMessage());
        } catch (RuntimeException e) {
            return Json.obj("state", "down", "error", Targets.rootMessage(e));
        } finally {
            if (!stuck.get()) {
                inFlight.remove(id, mine);
            }
        }
    }

    /** The numbers of one JVM; a missing or refused attribute is null. */
    static Map<String, Object> read(MBeanServerConnection mbs) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        Object heap = Prometheus.attr(mbs, MEMORY, "HeapMemoryUsage");
        m.put("heapUsed", Prometheus.part(heap, "used"));
        m.put("heapCommitted", Prometheus.part(heap, "committed"));
        Number max = Prometheus.part(heap, "max");
        m.put("heapMax", max != null && max.longValue() < 0 ? null : max);
        Number cpu = Prometheus.number(Prometheus.attr(mbs, OS, "ProcessCpuLoad"));
        m.put("cpu", cpu == null || cpu.doubleValue() < 0 ? null : Math.min(1.0, cpu.doubleValue()));
        m.put("threads", Prometheus.number(Prometheus.attr(mbs, THREADING, "ThreadCount")));
        m.put("deadlocked", Prometheus.deadlocked(mbs));
        m.put("classes", Prometheus.number(Prometheus.attr(mbs, CLASS_LOADING, "LoadedClassCount")));
        Number up = Prometheus.number(Prometheus.attr(mbs, RUNTIME, "Uptime"));
        m.put("uptimeMs", up == null || up.longValue() < 0 ? null : up.longValue());
        long count = 0;
        long time = 0;
        boolean any = false;
        int seen = 0;
        for (ObjectName on : Prometheus.names(mbs, COLLECTORS)) {
            if (++seen > MAX_COLLECTORS) {
                break;
            }
            Number n = Prometheus.number(Prometheus.attr(mbs, on, "CollectionCount"));
            Number t = Prometheus.number(Prometheus.attr(mbs, on, "CollectionTime"));
            if (n != null && t != null && n.longValue() >= 0 && t.longValue() >= 0) {
                any = true;
                count = saturated(count, n.longValue());
                time = saturated(time, t.longValue());
            }
        }
        m.put("gcCount", any ? count : null);
        m.put("gcTimeMs", any ? time : null);
        m.put("ts", System.currentTimeMillis());
        return m;
    }

    /** a + b for non-negative numbers, Long.MAX_VALUE instead of overflowing (a JVM sends what it likes). */
    private static long saturated(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }

    private static ObjectName name(String s) {
        try {
            return new ObjectName(s);
        } catch (MalformedObjectNameException e) {
            throw new IllegalStateException(e);
        }
    }
}
