package io.github.hbenali.jconsoleweb;

import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.management.JMException;
import javax.management.Notification;
import javax.management.NotificationFilterSupport;
import javax.management.NotificationListener;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;
import javax.management.openmbean.TabularData;

/**
 * Garbage collections as they happen, for the Overview's GC chart: a listener for HotSpot's GC notifications
 * ({@code com.sun.management.gc.notification}) on every collector, for as long as a live stream runs. Each collection
 * becomes a small record (collector, action, cause, duration, heap before and after); at most {@link #MAX_EVENTS} wait
 * between two samples, older ones give way.
 */
final class GcEvents implements NotificationListener {
    static final String TYPE = "com.sun.management.gc.notification";
    /** Collections kept between two samples. */
    static final int MAX_EVENTS = 64;
    /** Collectors listened to, at most. */
    static final int MAX_COLLECTORS = 16;
    /** Memory pools summed per collection, at most. */
    static final int MAX_POOLS = 64;
    /** How long subscribing may take. */
    static final long CALL_MS = 10_000;
    private static final int MAX_TEXT = 100;
    private static final ObjectName COLLECTORS = name(ManagementFactory.GARBAGE_COLLECTOR_MXBEAN_DOMAIN_TYPE + ",*");
    /** Pools outside the heap, left out of the heap before/after sums. */
    private static final java.util.regex.Pattern NON_HEAP =
            java.util.regex.Pattern.compile("(?i).*(metaspace|codeheap|code cache|compressed class).*");

    private final ArrayDeque<Map<String, Object>> events = new ArrayDeque<>();
    /** The collectors listened to so far (also those added by a subscribe call that then failed). */
    private final List<ObjectName> subscribed = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile boolean stopped;

    private GcEvents() {}

    /**
     * Listens to the collectors of the JVM {@code id}; null when it has none or will not say (not a HotSpot JVM, the
     * call failed; listeners added before a failure are removed again). One bounded call; {@code stuck} runs when the
     * JVM does not answer within {@link #CALL_MS}.
     */
    static GcEvents subscribe(Targets.Conn c, String id, Runnable stuck) {
        GcEvents g = new GcEvents();
        try {
            JmxCalls.bounded(id, () -> {
                List<ObjectName> names = new ArrayList<>();
                Set<ObjectName> found = c.mbs.queryNames(COLLECTORS, null);
                if (found != null) {
                    for (ObjectName on : new java.util.TreeSet<>(found)) {
                        if (names.size() >= MAX_COLLECTORS) {
                            break;
                        }
                        names.add(on);
                    }
                }
                NotificationFilterSupport f = new NotificationFilterSupport();
                f.enableType(TYPE);
                for (ObjectName on : names) {
                    if (g.stopped) {
                        break; // timed out meanwhile: add nothing more
                    }
                    try {
                        c.mbs.addNotificationListener(on, g, f, null);
                        g.subscribed.add(on);
                    } catch (JMException | RuntimeException e) {
                        // not a broadcaster, or gone: no events from this one
                    }
                }
                return null;
            }, CALL_MS, stuck);
        } catch (Exception e) {
            g.close(c, id);
            return null;
        }
        if (g.subscribed.isEmpty()) {
            return null;
        }
        return g;
    }

    /** Stops keeping events and removes the listeners in the background: the stream that owned them is over. */
    void close(Targets.Conn c, String id) {
        stopped = true;
        synchronized (events) {
            events.clear();
        }
        List<ObjectName> names = new ArrayList<>(subscribed);
        subscribed.clear();
        if (names.isEmpty()) {
            return;
        }
        Notifications.removeLater(() -> {
            for (ObjectName on : names) {
                try {
                    c.mbs.removeNotificationListener(on, this);
                } catch (JMException | RuntimeException e) {
                    // already gone
                }
            }
        });
    }

    @Override
    public void handleNotification(Notification n, Object handback) {
        if (stopped || !TYPE.equals(n.getType()) || !(n.getUserData() instanceof CompositeData cd)) {
            return;
        }
        Map<String, Object> e = parse(cd);
        if (e == null) {
            return;
        }
        synchronized (events) {
            if (events.size() >= MAX_EVENTS) {
                events.removeFirst();
            }
            events.addLast(e);
        }
    }

    /** The collections since the last call. */
    List<Object> drain() {
        synchronized (events) {
            List<Object> out = new ArrayList<>(events);
            events.clear();
            return out;
        }
    }

    /**
     * One GarbageCollectionNotificationInfo, read item by item (a JVM may send anything under that type): null when
     * it is not one. {@code pause} is false for a collector's concurrent cycles (ZGC and Shenandoah "Cycles"), whose
     * duration is mostly time the application kept running.
     */
    static Map<String, Object> parse(CompositeData cd) {
        try {
            String name = text(item(cd, "gcName"));
            String action = text(item(cd, "gcAction"));
            if (name == null || action == null) {
                return null;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", System.currentTimeMillis());
            m.put("name", name);
            m.put("action", action);
            m.put("cause", text(item(cd, "gcCause")));
            Long duration = null;
            Long id = null;
            Long before = null;
            Long after = null;
            if (item(cd, "gcInfo") instanceof CompositeData gi) {
                duration = whole(gi, "duration");
                id = whole(gi, "id");
                before = heapUsed(gi, "memoryUsageBeforeGc");
                after = heapUsed(gi, "memoryUsageAfterGc");
            }
            m.put("id", id);
            m.put("durationMs", duration != null && duration >= 0 ? duration : null);
            m.put("before", before);
            m.put("after", after);
            m.put("pause", !(name + " " + action).toLowerCase(Locale.ROOT).contains("cycle"));
            return m;
        } catch (RuntimeException e) {
            return null; // a composite type that is not what it says
        }
    }

    /** An item of a composite value, or null when it has none of that name. */
    private static Object item(CompositeData cd, String key) {
        return cd.containsKey(key) ? cd.get(key) : null;
    }

    private static String text(Object o) {
        return o instanceof String s ? ThreadCompare.cap(s, MAX_TEXT) : null;
    }

    private static Long whole(CompositeData cd, String key) {
        return cd.containsKey(key) && cd.get(key) instanceof Long l ? l : null;
    }

    /** Used bytes summed over the heap pools of a GcInfo memory map ({pool name -> MemoryUsage}). */
    private static Long heapUsed(CompositeData gi, String key) {
        if (!gi.containsKey(key) || !(gi.get(key) instanceof TabularData td)) {
            return null;
        }
        long sum = 0;
        int n = 0;
        Collection<?> rows = td.values();
        for (Object row : rows) {
            if (++n > MAX_POOLS) {
                break;
            }
            if (row instanceof CompositeData r && r.containsKey("key") && r.containsKey("value")
                    && r.get("key") instanceof String pool && !NON_HEAP.matcher(pool).matches()
                    && r.get("value") instanceof CompositeData u && u.containsKey("used") && u.get("used") instanceof Long used
                    && used > 0) {
                sum += used;
            }
        }
        return sum;
    }

    private static ObjectName name(String s) {
        try {
            return new ObjectName(s);
        } catch (JMException e) {
            throw new IllegalStateException(e);
        }
    }
}
