package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import javax.management.openmbean.CompositeData;

/**
 * GET /metrics: the Prometheus text format (0.0.4) for this JVM ({@code self}, unless --no-self) and the --target JVMs.
 * Browser-added connections and local (attach) JVMs are left out: they come and go with the UI.
 *
 * <p>Everything a JVM controls is bounded: each JVM is read with one {@link JmxCalls#bounded} call of at most
 * {@link #timeoutMs} (a JVM that does not answer in time is {@code jvm_up 0} and its connection is dropped), a JVM whose
 * earlier call is still stuck is not called again, pool and collector names are capped in number and length, the
 * whole output in series and bytes. The rendered output is cached for {@link #cacheMs} and only one collection runs at
 * a time, so frequent or parallel scrapes cost the JVMs one collection per window.
 */
final class Prometheus {
    static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";
    /**
     * How long one JVM may take to answer one scrape; separate from (and much shorter than) the UI's JMX limit, and
     * below Prometheus' default scrape_timeout (10 s) so a hanging JVM shows as down instead of failing the scrape.
     */
    static final long TIMEOUT_MS = 8_000;
    /** The limit above; tests lower it. */
    static volatile long timeoutMs = TIMEOUT_MS;
    /** How long a rendered scrape is served again. */
    static final long CACHE_MS = 5_000;
    /** The cache time above; tests change it. */
    static volatile long cacheMs = CACHE_MS;
    /** Memory pools and garbage collectors read per JVM, at most. */
    static final int MAX_NAMES = 64;
    /** Longest label value taken from a JVM or a target name, in chars (longer ones are cut). */
    static final int MAX_LABEL = 128;
    /** Series in one scrape, at most: a JVM whose series do not fit is reported as down. */
    static final int MAX_SERIES = 10_000;
    /** The series limit above; tests lower it. */
    static volatile int maxSeries = MAX_SERIES;
    /** Bytes of one scrape, at most (same rule as the series limit). */
    static final int MAX_BYTES = 4 * 1024 * 1024;
    /** JVMs collected in parallel. */
    private static final int PARALLEL = 32;
    /**
     * A call that timed out keeps its thread until RMI gives up (a socket read cannot be interrupted); until then that
     * JVM is not called again. After this long the marker is ignored, in case the call never reports back.
     */
    private static final long STUCK_FORGET_NS = TimeUnit.MINUTES.toNanos(15);

    /** A metric family: HELP and TYPE once, then all its samples (of every JVM) together. */
    private record Family(String name, String type, String help) {}

    private static final Family UP = new Family("jvm_up", "gauge", "1 if the JVM answered this scrape in time, else 0.");
    private static final Family MEM_USED = new Family("jvm_memory_used_bytes", "gauge", "Used heap or non-heap memory.");
    private static final Family MEM_COMMITTED = new Family("jvm_memory_committed_bytes", "gauge",
            "Heap or non-heap memory committed by the JVM.");
    private static final Family MEM_MAX = new Family("jvm_memory_max_bytes", "gauge",
            "Maximum heap or non-heap memory (absent when undefined).");
    private static final Family POOL_USED = new Family("jvm_memory_pool_used_bytes", "gauge", "Used memory of a memory pool.");
    private static final Family THREADS = new Family("jvm_threads_current", "gauge", "Live threads.");
    private static final Family DAEMON = new Family("jvm_threads_daemon", "gauge", "Live daemon threads.");
    private static final Family PEAK = new Family("jvm_threads_peak", "gauge", "Peak live threads since start or reset.");
    private static final Family DEADLOCKED = new Family("jvm_threads_deadlocked", "gauge",
            "Threads deadlocked on monitors or ownable synchronizers.");
    private static final Family CLASSES = new Family("jvm_classes_loaded", "gauge", "Classes currently loaded.");
    private static final Family UNLOADED = new Family("jvm_classes_unloaded_total", "counter", "Classes unloaded since start.");
    private static final Family GC = new Family("jvm_gc_collection_seconds", "summary",
            "Collections and time spent in them, per garbage collector.");
    private static final Family CPU = new Family("process_cpu_usage", "gauge", "Recent CPU usage of the JVM process, 0 to 1.");
    private static final Family UPTIME = new Family("jvm_uptime_seconds", "gauge", "Time since the JVM started.");
    private static final Family DURATION = new Family("jcw_scrape_duration_seconds", "gauge",
            "How long reading this JVM took.");
    /** Output order. */
    private static final List<Family> FAMILIES = List.of(UP, MEM_USED, MEM_COMMITTED, MEM_MAX, POOL_USED, THREADS, DAEMON,
            PEAK, DEADLOCKED, CLASSES, UNLOADED, GC, CPU, UPTIME, DURATION);

    private static final ObjectName MEMORY = name(ManagementFactory.MEMORY_MXBEAN_NAME);
    private static final ObjectName THREADING = name(ManagementFactory.THREAD_MXBEAN_NAME);
    private static final ObjectName CLASS_LOADING = name(ManagementFactory.CLASS_LOADING_MXBEAN_NAME);
    private static final ObjectName RUNTIME = name(ManagementFactory.RUNTIME_MXBEAN_NAME);
    private static final ObjectName OS = name(ManagementFactory.OPERATING_SYSTEM_MXBEAN_NAME);
    private static final ObjectName POOLS = name(ManagementFactory.MEMORY_POOL_MXBEAN_DOMAIN_TYPE + ",*");
    private static final ObjectName COLLECTORS = name(ManagementFactory.GARBAGE_COLLECTOR_MXBEAN_DOMAIN_TYPE + ",*");

    /** One exposition line (without its newline) of a family. */
    private record Sample(Family family, String line) {}

    /** A JVM to scrape: the target id and its (unique, escaped) label value. */
    private record Scraped(String id, String label) {}

    /** Marks a call to a JVM that has not come back yet. */
    private record InFlight(long since) {}

    private final Targets targets;
    private final List<Scraped> jvms = new ArrayList<>();
    private final ThreadPoolExecutor pool;
    private final ReentrantLock collecting = new ReentrantLock();
    private final Map<String, InFlight> inFlight = new ConcurrentHashMap<>();
    private volatile byte[] cached;
    private volatile long cachedAt;

    /**
     * Calls for scrapes only: a full scrape plus as many calls again stuck on JVMs that stopped answering. UI features
     * use {@link JmxCalls#SHARED}, so neither can starve the other.
     */
    private final JmxCalls calls = new JmxCalls("metrics-call", 2 * PARALLEL);

    Prometheus(Config cfg, Targets targets) {
        this.targets = targets;
        Set<String> used = new HashSet<>();
        if (!cfg.noSelf) {
            jvms.add(new Scraped("self", "self"));
            used.add("self");
        }
        for (int i = 0; i < cfg.targets.size(); i++) {
            // the configured name; one used twice (or "self") gets the id added so every series stays unique
            String n = cut(cfg.targets.get(i).name());
            String label = n;
            for (int k = 2; !used.add(label); k++) {
                label = n + " (t" + i + (k > 2 ? "-" + k : "") + ")";
            }
            jvms.add(new Scraped("t" + i, label));
        }
        int n = Math.max(1, Math.min(PARALLEL, jvms.size()));
        pool = new ThreadPoolExecutor(n, n, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "metrics");
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
    }

    /**
     * The current exposition. Within the cache window the previous one; while another request collects, that one's
     * result (or, before the first, wait for it).
     */
    byte[] scrape() {
        byte[] c = cached;
        if (c != null && fresh()) {
            return c;
        }
        if (!collecting.tryLock()) {
            if (c != null) {
                return c; // a collection is running: the last copy now, not a second load on the JVMs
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

    private byte[] collect() {
        long limit = timeoutMs;
        List<Future<List<Sample>>> futures = new ArrayList<>();
        for (Scraped s : jvms) {
            futures.add(pool.submit(() -> one(s, limit)));
        }
        // one() returns within the limit; the grace covers thread start-up. Whatever is later counts as down.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limit + 1_000);
        List<List<Sample>> results = new ArrayList<>();
        for (Future<List<Sample>> f : futures) {
            List<Sample> r = null;
            try {
                r = f.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException | ExecutionException e) {
                f.cancel(true);
            } catch (InterruptedException e) {
                f.cancel(true);
                Thread.currentThread().interrupt();
            }
            results.add(r);
        }
        return render(results);
    }

    /** The samples of one JVM, or null when it is down, too slow, or still stuck in an earlier call. */
    private List<Sample> one(Scraped s, long limit) {
        InFlight mine = new InFlight(System.nanoTime());
        InFlight prev = inFlight.putIfAbsent(s.id(), mine);
        if (prev != null) {
            if (mine.since() - prev.since() < STUCK_FORGET_NS) {
                return null;
            }
            inFlight.put(s.id(), mine);
        }
        AtomicReference<Targets.Conn> conn = new AtomicReference<>();
        AtomicBoolean stuck = new AtomicBoolean();
        try {
            List<Sample> out = calls.call(s.id(), () -> {
                try {
                    Targets.Conn c = targets.get(s.id());
                    conn.set(c);
                    return read(c.mbs, "target=\"" + s.label() + "\"");
                } finally {
                    inFlight.remove(s.id(), mine);
                }
            }, limit, () -> {
                stuck.set(true);
                Targets.Conn c = conn.get();
                if (c != null) {
                    targets.drop(s.id(), c); // the next scrape reconnects
                }
            });
            out.add(new Sample(DURATION, DURATION.name() + "{target=\"" + s.label() + "\"} "
                    + seconds(System.nanoTime() - mine.since(), 1e9)));
            return out;
        } catch (IOException e) {
            Targets.Conn c = conn.get();
            if (c != null && !stuck.get()) {
                targets.drop(s.id(), c); // lost or broken: reconnect next time (a stuck one was dropped above)
            }
            return null;
        } catch (Targets.TargetException | RuntimeException e) {
            return null; // cannot connect (the failure is cached by Targets), or too many stuck calls (503)
        } finally {
            if (!stuck.get()) {
                inFlight.remove(s.id(), mine); // the call is over (or never started): no longer in flight
            }
        }
    }

    /** Reads one JVM. Missing MBeans or attributes (or ones the JVM refuses) leave their series out. */
    private static List<Sample> read(MBeanServerConnection mbs, String target) throws IOException {
        List<Sample> out = new ArrayList<>();
        for (String area : List.of("heap", "nonheap")) {
            Object u = attr(mbs, MEMORY, area.equals("heap") ? "HeapMemoryUsage" : "NonHeapMemoryUsage");
            String l = target + ",area=\"" + area + "\"";
            add(out, MEM_USED, "", l, part(u, "used"));
            add(out, MEM_COMMITTED, "", l, part(u, "committed"));
            Number max = part(u, "max");
            add(out, MEM_MAX, "", l, max != null && max.longValue() < 0 ? null : max);
        }
        Set<String> seen = new HashSet<>();
        for (ObjectName on : names(mbs, POOLS)) {
            String p = keyName(on);
            if (p != null && seen.add(p)) {
                add(out, POOL_USED, "", target + ",pool=\"" + p + "\"", part(attr(mbs, on, "Usage"), "used"));
            }
        }
        add(out, THREADS, "", target, number(attr(mbs, THREADING, "ThreadCount")));
        add(out, DAEMON, "", target, number(attr(mbs, THREADING, "DaemonThreadCount")));
        add(out, PEAK, "", target, number(attr(mbs, THREADING, "PeakThreadCount")));
        add(out, DEADLOCKED, "", target, deadlocked(mbs));
        add(out, CLASSES, "", target, number(attr(mbs, CLASS_LOADING, "LoadedClassCount")));
        add(out, UNLOADED, "", target, number(attr(mbs, CLASS_LOADING, "UnloadedClassCount")));
        seen.clear();
        for (ObjectName on : names(mbs, COLLECTORS)) {
            String g = keyName(on);
            if (g == null || !seen.add(g)) {
                continue;
            }
            Number count = number(attr(mbs, on, "CollectionCount"));
            Number ms = number(attr(mbs, on, "CollectionTime"));
            if (count != null && ms != null && count.longValue() >= 0 && ms.longValue() >= 0) {
                String l = target + ",gc=\"" + g + "\"";
                add(out, GC, "_count", l, count);
                add(out, GC, "_sum", l, ms.longValue() / 1000.0);
            }
        }
        Number cpu = number(attr(mbs, OS, "ProcessCpuLoad"));
        add(out, CPU, "", target, cpu == null || cpu.doubleValue() < 0 ? null : Math.min(1.0, cpu.doubleValue()));
        Number up = number(attr(mbs, RUNTIME, "Uptime"));
        add(out, UPTIME, "", target, up == null || up.longValue() < 0 ? null : up.longValue() / 1000.0);
        return out;
    }

    /**
     * ThreadMXBean.findDeadlockedThreads: a short stop of the JVM that walks the threads' locks, cheap enough once per
     * cache window. An operation, so a read-only JMX role is refused: then the series is left out.
     */
    private static Number deadlocked(MBeanServerConnection mbs) throws IOException {
        try {
            Object r = mbs.invoke(THREADING, "findDeadlockedThreads", null, null);
            return r == null ? 0 : r instanceof long[] ids ? ids.length : null;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    /** One attribute; null when the MBean or attribute is missing or refused. A broken connection is thrown. */
    private static Object attr(MBeanServerConnection mbs, ObjectName on, String attribute) throws IOException {
        try {
            return mbs.getAttribute(on, attribute);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    /** The MBeans matching a pattern: at most {@link #MAX_NAMES}, in name order when the JVM sends a sane number. */
    private static List<ObjectName> names(MBeanServerConnection mbs, ObjectName pattern) throws IOException {
        Set<ObjectName> found;
        try {
            found = mbs.queryNames(pattern, null);
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            return List.of();
        }
        if (found == null) {
            return List.of();
        }
        List<ObjectName> l = new ArrayList<>(Math.min(found.size(), 4096));
        for (ObjectName on : found) {
            if (on == null) {
                continue;
            }
            l.add(on);
            if (l.size() >= 4096) {
                break;
            }
        }
        java.util.Collections.sort(l);
        return l.size() > MAX_NAMES ? l.subList(0, MAX_NAMES) : l;
    }

    /** The name= key of an ObjectName, unquoted, cut and escaped for a label value; null when absent. */
    private static String keyName(ObjectName on) {
        String n = on.getKeyProperty("name");
        if (n == null) {
            return null;
        }
        if (n.startsWith("\"")) {
            try {
                n = ObjectName.unquote(n);
            } catch (IllegalArgumentException e) {
                // keep it as it is
            }
        }
        return cut(n);
    }

    private static Number part(Object usage, String key) {
        if (usage instanceof CompositeData cd) {
            try {
                return number(cd.get(key));
            } catch (RuntimeException e) {
                return null; // no such item
            }
        }
        return null;
    }

    private static Number number(Object o) {
        if (o instanceof Long || o instanceof Integer || o instanceof Short || o instanceof Byte) {
            return (Number) o;
        }
        if ((o instanceof Double || o instanceof Float) && Double.isFinite(((Number) o).doubleValue())) {
            return (Number) o;
        }
        return null;
    }

    private static void add(List<Sample> out, Family f, String suffix, String labels, Number v) {
        if (v == null) {
            return;
        }
        String value = v instanceof Double || v instanceof Float ? format(v.doubleValue()) : Long.toString(v.longValue());
        out.add(new Sample(f, f.name() + suffix + "{" + labels + "} " + value));
    }

    private static String seconds(long amount, double perSecond) {
        return format(amount / perSecond);
    }

    private static String format(double d) {
        if (d == Math.rint(d) && Math.abs(d) < 1e15) {
            return Long.toString((long) d);
        }
        return Double.toString(d);
    }

    /**
     * The whole exposition: each family once (HELP, TYPE, then the samples of every JVM). A JVM whose series would pass
     * the series or byte limit is reported as down instead.
     */
    private byte[] render(List<List<Sample>> results) {
        int series = maxSeries - jvms.size(); // every JVM has its jvm_up line
        long bytes = MAX_BYTES - 64L * 1024; // headroom for HELP/TYPE and the jvm_up lines
        List<List<Sample>> admitted = new ArrayList<>();
        for (List<Sample> r : results) {
            if (r != null) {
                long size = 0;
                for (Sample s : r) {
                    size += utf8Length(s.line()) + 1;
                }
                if (r.size() <= series && size <= bytes) {
                    series -= r.size();
                    bytes -= size;
                } else {
                    r = null;
                }
            }
            admitted.add(r);
        }
        StringBuilder sb = new StringBuilder();
        for (Family f : FAMILIES) {
            int mark = sb.length();
            sb.append("# HELP ").append(f.name()).append(' ').append(f.help()).append('\n');
            sb.append("# TYPE ").append(f.name()).append(' ').append(f.type()).append('\n');
            int header = sb.length();
            for (int i = 0; i < jvms.size(); i++) {
                List<Sample> r = admitted.get(i);
                if (f == UP) {
                    sb.append("jvm_up{target=\"").append(jvms.get(i).label()).append("\"} ").append(r == null ? 0 : 1).append('\n');
                } else if (r != null) {
                    for (Sample s : r) {
                        if (s.family() == f) {
                            sb.append(s.line()).append('\n');
                        }
                    }
                }
            }
            if (sb.length() == header) {
                sb.setLength(mark); // no samples: no HELP/TYPE either
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static long utf8Length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * A label value: at most {@link #MAX_LABEL} chars (a surrogate pair is not split), escaped as the text format
     * wants (backslash, double quote, line feed); other control characters and unpaired surrogates become '_'.
     */
    static String cut(String v) {
        String s = v;
        if (s.length() > MAX_LABEL) {
            int end = Character.isHighSurrogate(s.charAt(MAX_LABEL - 1)) ? MAX_LABEL - 1 : MAX_LABEL;
            s = s.substring(0, end);
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            switch (cp) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                default -> {
                    if (cp < 0x20 || cp == 0x7f || (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)) {
                        sb.append('_');
                    } else {
                        sb.appendCodePoint(cp);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static ObjectName name(String s) {
        try {
            return new ObjectName(s);
        } catch (MalformedObjectNameException e) {
            throw new IllegalStateException(e);
        }
    }
}
