package io.github.hbenali.jconsoleweb;

import java.lang.management.ClassLoadingMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.MonitorInfo;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;

/** The JConsole "Overview", "Memory", "Threads" and "VM Summary" tabs, read through the platform MXBeans. */
final class Metrics {
    private Metrics() {}

    private static <T> T proxy(MBeanServerConnection c, String name, Class<T> type) throws Exception {
        return ManagementFactory.newPlatformMXBeanProxy(c, name, type);
    }

    private static Map<String, Object> usage(MemoryUsage u) {
        return Json.obj("used", u.getUsed(), "committed", u.getCommitted(), "max", u.getMax(), "init", u.getInit());
    }

    /** One live sample: what the Overview charts plot. */
    static Map<String, Object> sample(MBeanServerConnection c) throws Exception {
        MemoryMXBean mem = proxy(c, ManagementFactory.MEMORY_MXBEAN_NAME, MemoryMXBean.class);
        ThreadMXBean th = proxy(c, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);
        ClassLoadingMXBean cl = proxy(c, ManagementFactory.CLASS_LOADING_MXBEAN_NAME, ClassLoadingMXBean.class);
        RuntimeMXBean rt = proxy(c, ManagementFactory.RUNTIME_MXBEAN_NAME, RuntimeMXBean.class);

        Map<String, Object> s = new LinkedHashMap<>();
        s.put("ts", System.currentTimeMillis());
        s.put("uptime", rt.getUptime());
        s.put("heap", usage(mem.getHeapMemoryUsage()));
        s.put("nonHeap", usage(mem.getNonHeapMemoryUsage()));
        s.put("threads", Json.obj(
                "live", th.getThreadCount(),
                "peak", th.getPeakThreadCount(),
                "daemon", th.getDaemonThreadCount(),
                "started", th.getTotalStartedThreadCount()));
        s.put("classes", Json.obj(
                "loaded", cl.getLoadedClassCount(),
                "total", cl.getTotalLoadedClassCount(),
                "unloaded", cl.getUnloadedClassCount()));

        ObjectName os = new ObjectName(ManagementFactory.OPERATING_SYSTEM_MXBEAN_NAME);
        s.put("cpu", Json.obj(
                "process", attr(c, os, "ProcessCpuLoad", "CpuLoad", "SystemCpuLoad"),
                "system", attr(c, os, "CpuLoad", "SystemCpuLoad"),
                "processors", attr(c, os, "AvailableProcessors"),
                "load", attr(c, os, "SystemLoadAverage")));

        long count = 0;
        long time = 0;
        List<Object> gcs = new ArrayList<>();
        for (ObjectName gc : c.queryNames(new ObjectName(ManagementFactory.GARBAGE_COLLECTOR_MXBEAN_DOMAIN_TYPE + ",*"), null)) {
            Object n = attr(c, gc, "CollectionCount");
            Object t = attr(c, gc, "CollectionTime");
            long cn = n instanceof Number x ? x.longValue() : 0;
            long ct = t instanceof Number x ? x.longValue() : 0;
            count += Math.max(cn, 0);
            time += Math.max(ct, 0);
            gcs.add(Json.obj("name", attr(c, gc, "Name"), "count", cn, "timeMs", ct));
        }
        s.put("gc", Json.obj("count", count, "timeMs", time, "collectors", gcs));
        return s;
    }

    /** First readable attribute among {@code names}, or null. */
    private static Object attr(MBeanServerConnection c, ObjectName on, String... names) {
        for (String n : names) {
            try {
                Object v = c.getAttribute(on, n);
                if (v instanceof Double d && d < 0) {
                    continue; // -1 means "not available"
                }
                return v;
            } catch (Exception ignored) {
                // try the next name (attribute was renamed across JDK versions)
            }
        }
        return null;
    }

    static Map<String, Object> summary(MBeanServerConnection c) throws Exception {
        RuntimeMXBean rt = proxy(c, ManagementFactory.RUNTIME_MXBEAN_NAME, RuntimeMXBean.class);
        ClassLoadingMXBean cl = proxy(c, ManagementFactory.CLASS_LOADING_MXBEAN_NAME, ClassLoadingMXBean.class);
        ThreadMXBean th = proxy(c, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);
        MemoryMXBean mem = proxy(c, ManagementFactory.MEMORY_MXBEAN_NAME, MemoryMXBean.class);
        ObjectName os = new ObjectName(ManagementFactory.OPERATING_SYSTEM_MXBEAN_NAME);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("vmName", rt.getVmName());
        m.put("vmVendor", rt.getVmVendor());
        m.put("vmVersion", rt.getVmVersion());
        m.put("specVersion", rt.getSpecVersion());
        m.put("name", rt.getName());
        m.put("startTime", rt.getStartTime());
        m.put("uptime", rt.getUptime());
        m.put("inputArguments", rt.getInputArguments());
        m.put("classPath", safe(rt::getClassPath));
        m.put("libraryPath", safe(rt::getLibraryPath));
        m.put("bootClassPath", safe(rt::getBootClassPath));
        m.put("os", Json.obj(
                "name", attr(c, os, "Name"),
                "version", attr(c, os, "Version"),
                "arch", attr(c, os, "Arch"),
                "processors", attr(c, os, "AvailableProcessors"),
                "physicalMemory", attr(c, os, "TotalMemorySize", "TotalPhysicalMemorySize"),
                "freePhysicalMemory", attr(c, os, "FreeMemorySize", "FreePhysicalMemorySize"),
                "committedVirtualMemory", attr(c, os, "CommittedVirtualMemorySize"),
                "openFileDescriptors", attr(c, os, "OpenFileDescriptorCount"),
                "maxFileDescriptors", attr(c, os, "MaxFileDescriptorCount")));
        m.put("threads", Json.obj("live", th.getThreadCount(), "peak", th.getPeakThreadCount(),
                "daemon", th.getDaemonThreadCount(), "started", th.getTotalStartedThreadCount()));
        m.put("classes", Json.obj("loaded", cl.getLoadedClassCount(), "total", cl.getTotalLoadedClassCount(),
                "unloaded", cl.getUnloadedClassCount()));
        m.put("heap", usage(mem.getHeapMemoryUsage()));
        m.put("nonHeap", usage(mem.getNonHeapMemoryUsage()));
        m.put("pendingFinalization", mem.getObjectPendingFinalizationCount());
        Map<String, String> props = new TreeMap<>(rt.getSystemProperties());
        m.put("systemProperties", props);
        return m;
    }

    private interface Getter {
        String get();
    }

    private static String safe(Getter g) {
        try {
            return g.get();
        } catch (RuntimeException e) {
            return null; // e.g. boot class path is unsupported on modern JVMs
        }
    }

    static List<Object> memoryPools(MBeanServerConnection c) throws Exception {
        List<Object> pools = new ArrayList<>();
        Set<ObjectName> names = c.queryNames(new ObjectName(ManagementFactory.MEMORY_POOL_MXBEAN_DOMAIN_TYPE + ",*"), null);
        for (ObjectName n : new java.util.TreeSet<>(names)) {
            MemoryPoolMXBean p = ManagementFactory.newPlatformMXBeanProxy(c, n.getCanonicalName(), MemoryPoolMXBean.class);
            MemoryUsage u = p.getUsage();
            MemoryUsage peak = p.getPeakUsage();
            pools.add(Json.obj(
                    "name", p.getName(),
                    "type", String.valueOf(p.getType()),
                    "usage", u == null ? null : usage(u),
                    "peak", peak == null ? null : usage(peak)));
        }
        return pools;
    }

    // ---- threads ----------------------------------------------------------

    static Map<String, Object> threads(MBeanServerConnection c) throws Exception {
        ThreadMXBean th = proxy(c, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);
        long[] ids = th.getAllThreadIds();
        ThreadInfo[] infos = th.getThreadInfo(ids, 0);
        boolean cpu = false;
        try {
            cpu = th.isThreadCpuTimeSupported() && th.isThreadCpuTimeEnabled();
        } catch (RuntimeException ignored) {
            // not available over this connection
        }
        List<Object> rows = new ArrayList<>();
        long cpuAt = System.currentTimeMillis();
        for (int i = 0; i < infos.length; i++) {
            ThreadInfo t = infos[i];
            if (t == null) {
                continue; // died in between
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", t.getThreadId());
            r.put("name", t.getThreadName());
            r.put("state", String.valueOf(t.getThreadState()));
            r.put("daemon", t.isDaemon());
            r.put("priority", t.getPriority());
            r.put("lock", t.getLockName());
            r.put("lockOwnerId", t.getLockOwnerId() < 0 ? null : t.getLockOwnerId());
            r.put("lockOwnerName", t.getLockOwnerName());
            r.put("blockedCount", t.getBlockedCount());
            r.put("waitedCount", t.getWaitedCount());
            r.put("cpuMs", cpu ? nanosToMs(th.getThreadCpuTime(t.getThreadId())) : null);
            rows.add(r);
        }
        long[] dead = null;
        try {
            dead = th.findDeadlockedThreads();
        } catch (RuntimeException ignored) {
            // unsupported on this JVM
        }
        List<Object> deadlocked = new ArrayList<>();
        if (dead != null) {
            Arrays.stream(dead).forEach(deadlocked::add);
        }
        // when the CPU times were read (between the page's two reads: the CPU % column), by this server's clock
        return Json.obj("threads", rows, "deadlocked", deadlocked, "cpuTime", cpu,
                "peak", th.getPeakThreadCount(), "ts", cpuAt);
    }

    private static Object nanosToMs(long ns) {
        return ns < 0 ? null : ns / 1_000_000;
    }

    static Map<String, Object> thread(MBeanServerConnection c, long id, int depth) throws Exception {
        ThreadMXBean th = proxy(c, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);
        ThreadInfo t = th.getThreadInfo(new long[] {id}, true, true, depth)[0];
        if (t == null) {
            return null;
        }
        List<Object> stack = new ArrayList<>();
        for (StackTraceElement e : t.getStackTrace()) {
            stack.add(e.toString());
        }
        List<Object> locks = new ArrayList<>();
        for (MonitorInfo m : t.getLockedMonitors()) {
            locks.add(m.toString());
        }
        return Json.obj("id", t.getThreadId(), "name", t.getThreadName(), "state", String.valueOf(t.getThreadState()),
                "lock", t.getLockName(), "lockOwnerName", t.getLockOwnerName(),
                "stack", stack, "lockedMonitors", locks);
    }

    /** Full thread dump as text, in the spirit of jstack. */
    static String threadDump(MBeanServerConnection c) throws Exception {
        ThreadMXBean th = proxy(c, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);
        StringBuilder sb = new StringBuilder();
        for (ThreadInfo t : th.dumpAllThreads(true, true)) {
            sb.append('"').append(t.getThreadName()).append("\" #").append(t.getThreadId())
                    .append(t.isDaemon() ? " daemon" : "").append(" prio=").append(t.getPriority()).append('\n');
            sb.append("   java.lang.Thread.State: ").append(t.getThreadState());
            if (t.getLockName() != null) {
                sb.append(" on ").append(t.getLockName());
                if (t.getLockOwnerName() != null) {
                    sb.append(" owned by \"").append(t.getLockOwnerName()).append("\" #").append(t.getLockOwnerId());
                }
            }
            sb.append('\n');
            StackTraceElement[] st = t.getStackTrace();
            MonitorInfo[] mons = t.getLockedMonitors();
            for (int i = 0; i < st.length; i++) {
                sb.append("\tat ").append(st[i]).append('\n');
                for (MonitorInfo m : mons) {
                    if (m.getLockedStackDepth() == i) {
                        sb.append("\t- locked ").append(m).append('\n');
                    }
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    static void gc(MBeanServerConnection c) throws Exception {
        proxy(c, ManagementFactory.MEMORY_MXBEAN_NAME, MemoryMXBean.class).gc();
    }
}
