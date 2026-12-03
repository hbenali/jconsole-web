package io.github.hbenali.jconsoleweb;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.management.AttributeChangeNotification;
import javax.management.MBeanNotificationInfo;
import javax.management.MBeanServerNotification;
import javax.management.Notification;
import javax.management.NotificationListener;
import javax.management.ObjectName;
import javax.management.remote.JMXConnectionNotification;

/**
 * MBean notifications (the JConsole "Notifications" node): one subscription is one listener on one MBean, feeding one
 * live stream. A notification comes from the monitored JVM, so everything in it is bounded: it is turned into JSON as it
 * arrives (type, message and user data each with a small budget), and a subscription keeps at most {@link #QUEUE} of
 * them; past that, new ones are counted as dropped, never stored.
 */
final class Notifications {
    private Notifications() {}

    /** Notifications waiting to be sent, per subscription. */
    static final int QUEUE = 256;
    /** Notifications sent in one event, at most. */
    static final int BATCH = 64;
    /** Characters kept of a type or class name. */
    static final int MAX_TYPE = 200;
    /** Characters kept of a message. */
    static final int MAX_MESSAGE = 2_000;
    /** The budget of one notification's values (user data, old and new attribute values). */
    static final int MAX_NODES = 2_000;
    static final long MAX_CHARS = 64 * 1024;
    static final int MAX_STRING = 16 * 1024;
    /** Notification types listed per MBean in its detail, at most. */
    static final int MAX_TYPES = 50;

    /** Characters waiting to be sent per subscription, at most (JSON text; past it notifications are dropped). */
    static final long MAX_QUEUED_CHARS = 1024 * 1024;
    /** Characters sent in one event, at most. */
    static final long MAX_BATCH_CHARS = 512 * 1024;

    /** A listener on one MBean and what it has received but not yet sent (as JSON text, counted in characters). */
    static final class Subscription implements NotificationListener {
        private final ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<>(QUEUE);
        private final AtomicLong queuedChars = new AtomicLong();
        private final AtomicLong seq = new AtomicLong();
        private final AtomicLong dropped = new AtomicLong();
        /** Notifications the JMX connector itself reports lost (its server-side buffer overflowed). */
        private final AtomicLong lost = new AtomicLong();
        /** The connector closed or failed: the stream ends. */
        private final AtomicBoolean closed = new AtomicBoolean();
        /** The stream is over: whatever still arrives (until the listener is removed) is ignored, nothing is kept. */
        private volatile boolean stopped;

        @Override
        public void handleNotification(Notification n, Object handback) {
            // runs on the JMX client's fetch thread, or for this JVM on whichever thread sent it: quick and never throws
            if (stopped) {
                return;
            }
            try {
                String json = Json.write(toJson(n, seq.incrementAndGet()));
                if (queuedChars.addAndGet(json.length()) > MAX_QUEUED_CHARS || !queue.offer(json)) {
                    queuedChars.addAndGet(-json.length());
                    dropped.incrementAndGet();
                }
            } catch (RuntimeException e) {
                dropped.incrementAndGet();
            }
        }

        /** Ends the subscription here: the queue is emptied and new notifications are ignored. */
        void stop() {
            stopped = true;
            queue.clear();
            queuedChars.set(0);
        }

        /** For the connector's own notifications (see {@link #connectionListener}). */
        void connectionEvent(Notification n) {
            String t = n.getType();
            if (JMXConnectionNotification.NOTIFS_LOST.equals(t)) {
                lost.addAndGet(n.getUserData() instanceof Long l && l > 0 ? l : 1);
            } else if (JMXConnectionNotification.CLOSED.equals(t) || JMXConnectionNotification.FAILED.equals(t)) {
                closed.set(true);
            }
        }

        NotificationListener connectionListener() {
            return (n, hb) -> connectionEvent(n);
        }

        boolean closed() {
            return closed.get();
        }

        /**
         * Up to {@link #BATCH} notifications (JSON objects) and {@link #MAX_BATCH_CHARS} characters, waiting at most
         * {@code waitMs} for the first.
         */
        List<String> next(long waitMs) throws InterruptedException {
            List<String> out = new ArrayList<>();
            String first = queue.poll(waitMs, TimeUnit.MILLISECONDS);
            if (first == null) {
                return out;
            }
            long chars = first.length();
            out.add(first);
            while (out.size() < BATCH) {
                String m = queue.peek();
                if (m == null || chars + m.length() > MAX_BATCH_CHARS) {
                    break;
                }
                out.add(queue.poll());
                chars += m.length();
            }
            queuedChars.addAndGet(-chars);
            return out;
        }

        /** Dropped here (the queue was full) since the subscription started. */
        long dropped() {
            return dropped.get();
        }

        /**
         * Reported lost by the JMX connector: the JVM's notification buffer overflowed, or a notification could not be
         * read (its user data uses a class the deserialization filter refuses: application classes).
         */
        long lost() {
            return lost.get();
        }
    }

    /**
     * Listener removals after a stream ended: a few threads of their own (not {@link JmxCalls#SHARED}, whose per-JVM
     * limit could refuse them), each removal bounded by the RMI response timeout. A removal that is refused or fails
     * costs little: the listener was stopped first, so it keeps nothing.
     */
    private static final java.util.concurrent.ThreadPoolExecutor REMOVALS = new java.util.concurrent.ThreadPoolExecutor(
            4, 4, 30, TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(4096), r -> {
                Thread t = new Thread(r, "jmx-unsubscribe");
                t.setDaemon(true);
                return t;
            }, new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());

    static {
        REMOVALS.allowCoreThreadTimeOut(true);
    }

    /** Runs a listener removal in the background; failures are ignored (the connection may be gone already). */
    static void removeLater(IoAction a) {
        REMOVALS.execute(() -> {
            try {
                a.run();
            } catch (Exception e) {
                // the MBean, the listener or the connection is gone
            }
        });
    }

    interface IoAction {
        void run() throws Exception;
    }

    /**
     * One notification as JSON. Only fields with bounded text are read: the source is named only when it is an
     * ObjectName (for this JVM it can be the MBean object itself, whose toString() is not ours to call).
     */
    static Map<String, Object> toJson(Notification n, long seq) {
        Values.Budget b = new Values.Budget(MAX_NODES, MAX_CHARS, MAX_STRING);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", seq);
        m.put("received", System.currentTimeMillis());
        m.put("timeStamp", n.getTimeStamp());
        m.put("sequenceNumber", n.getSequenceNumber());
        m.put("type", ThreadCompare.cap(n.getType(), MAX_TYPE));
        m.put("className", ThreadCompare.cap(n.getClass().getName(), MAX_TYPE));
        m.put("source", n.getSource() instanceof ObjectName on ? ThreadCompare.cap(on.getCanonicalName(), MAX_TYPE) : null);
        m.put("message", ThreadCompare.cap(n.getMessage(), MAX_MESSAGE));
        if (n instanceof AttributeChangeNotification a) {
            m.put("attributeName", ThreadCompare.cap(a.getAttributeName(), MAX_TYPE));
            m.put("attributeType", ThreadCompare.cap(a.getAttributeType(), MAX_TYPE));
            m.put("oldValue", Values.toJson(a.getOldValue(), b));
            m.put("newValue", Values.toJson(a.getNewValue(), b));
        }
        if (n instanceof MBeanServerNotification s && s.getMBeanName() != null) {
            m.put("mbeanName", ThreadCompare.cap(s.getMBeanName().getCanonicalName(), MAX_TYPE * 5));
        }
        m.put("userData", Values.toJson(n.getUserData(), b));
        return m;
    }

    /** What an MBean says it sends (its MBeanInfo), for the detail view. */
    static List<Object> describe(MBeanNotificationInfo[] infos) {
        List<Object> out = new ArrayList<>();
        if (infos == null) {
            return out;
        }
        for (MBeanNotificationInfo i : infos) {
            if (out.size() >= MAX_TYPES) {
                break;
            }
            List<Object> types = new ArrayList<>();
            String[] t = i.getNotifTypes();
            for (int k = 0; t != null && k < Math.min(t.length, MAX_TYPES); k++) {
                types.add(ThreadCompare.cap(t[k], MAX_TYPE));
            }
            String d = i.getDescription();
            out.add(Json.obj("className", ThreadCompare.cap(i.getName(), MAX_TYPE), "types", types,
                    "description", d == null || d.equals(i.getName()) ? null : ThreadCompare.cap(d, MAX_MESSAGE)));
        }
        return out;
    }
}
