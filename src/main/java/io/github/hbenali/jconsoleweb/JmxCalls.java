package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Calls to a monitored JVM with a time limit. An RMI call has no timeout of its own: a JVM that stopped answering, or
 * a connection that died during the call (a stopped connector does not even fail an in-flight call), would hold the
 * request forever.
 *
 * <p>A call that timed out keeps its thread until the RMI layer gives up (a socket read cannot be interrupted), so a
 * pool is bounded twice: in total, and per JVM ({@link #MAX_PER_TARGET}), so one JVM that stopped answering cannot hold
 * every thread and turn away the calls to all the others. {@link #SHARED} serves the UI features (Flight Recorder,
 * diagnostic commands, thread dump comparison); /metrics has a pool of its own, so scrapes and UI features cannot
 * starve each other.
 */
final class JmxCalls {
    /** How long one call may take by default. */
    static final long CALL_TIMEOUT_MS = 60_000;
    /** The limit above; tests lower it. */
    static volatile long callTimeoutMs = CALL_TIMEOUT_MS;

    /** Running calls in the shared pool; past this many, new ones are refused (503). */
    static final int MAX_STUCK_CALLS = 64;
    /** Running calls to one JVM (stuck ones included), in each pool. */
    static final int MAX_PER_TARGET = 8;

    static final JmxCalls SHARED = new JmxCalls("jmx-call", MAX_STUCK_CALLS);

    static void setMaxStuckCalls(int n) { // tests
        SHARED.pool.setMaximumPoolSize(n);
    }

    interface IoCall<T> {
        T call() throws Exception;
    }

    private final ThreadPoolExecutor pool;
    /** Calls running per JVM id; an id leaves the map when its last call ends, so gone JVMs do not pile up. */
    private final ConcurrentHashMap<String, Integer> running = new ConcurrentHashMap<>();

    JmxCalls(String threadName, int maxThreads) {
        this(maxThreads, run -> {
            Thread th = new Thread(run, threadName);
            th.setDaemon(true);
            return th;
        });
    }

    JmxCalls(int maxThreads, java.util.concurrent.ThreadFactory threads) {
        pool = new ThreadPoolExecutor(0, maxThreads, 60, TimeUnit.SECONDS, new SynchronousQueue<>(), threads);
    }

    /** Calls a JVM through the shared pool; see {@link #call}. */
    static <T> T bounded(String target, IoCall<T> call, long timeoutMs, Runnable onStuck)
            throws IOException, Targets.TargetException {
        return SHARED.call(target, call, timeoutMs, onStuck);
    }

    static <T> T bounded(String target, IoCall<T> call, Runnable onStuck) throws IOException, Targets.TargetException {
        return SHARED.call(target, call, callTimeoutMs, onStuck);
    }

    /**
     * Calls the JVM {@code target} (its id) with a time limit. On timeout {@code onStuck} runs (the caller drops the
     * connection to that JVM) and the call fails as an IOException (502). Too many calls running, in this pool or to
     * this JVM, is a 503. Most MXBean proxy methods (FlightRecorderMXBean, ...) do not declare IOException, so a lost
     * connection may also arrive as an UndeclaredThrowableException; it is turned back into the IOException it is.
     */
    <T> T call(String target, IoCall<T> call, long timeoutMs, Runnable onStuck) throws IOException, Targets.TargetException {
        boolean[] taken = {false};
        running.compute(target, (k, v) -> {
            int n = v == null ? 0 : v;
            if (n >= MAX_PER_TARGET) {
                return v;
            }
            taken[0] = true;
            return n + 1;
        });
        if (!taken[0]) {
            throw new Targets.TargetException(503, "too many calls to this JVM are still running; try again later", null);
        }
        // the slot is given back exactly once: by the call when it ends, or by the caller when the call never started
        // (a cancelled task that has not begun never runs, so its finally would never come)
        java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
        Future<T> f;
        try {
            f = pool.submit(() -> {
                if (!claimed.compareAndSet(false, true)) {
                    return null; // given up before it started: the caller gave the slot back
                }
                try {
                    return call.call();
                } finally {
                    release(target); // when the call really ends, not when the caller stopped waiting
                }
            });
        } catch (RejectedExecutionException e) {
            release(target);
            throw new Targets.TargetException(503, "too many calls to JVMs that stopped answering; try again later", null);
        }
        try {
            return f.get(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            if (claimed.compareAndSet(false, true)) {
                release(target);
            }
            onStuck.run();
            throw new IOException("the JVM did not answer within " + Math.max(1, timeoutMs / 1000) + " s");
        } catch (InterruptedException e) {
            f.cancel(true);
            if (claimed.compareAndSet(false, true)) {
                release(target);
            }
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            IOException io = ioCause(c);
            if (io != null) {
                throw io;
            }
            if (c instanceof Targets.TargetException te) {
                throw te;
            }
            if (c instanceof RuntimeException re) {
                throw re;
            }
            if (c instanceof Error err) {
                throw err;
            }
            throw new IOException(c);
        }
    }

    int running(String target) { // tests
        return running.getOrDefault(target, 0);
    }

    private void release(String target) {
        running.computeIfPresent(target, (k, v) -> v <= 1 ? null : v - 1);
    }

    /** The IOException a failure stands for: itself, or the one an MXBean proxy wrapped; null for anything else. */
    static IOException ioCause(Throwable t) {
        if (t instanceof IOException io) {
            return io;
        }
        if (t instanceof java.lang.reflect.UndeclaredThrowableException u && u.getCause() instanceof IOException io) {
            return io;
        }
        return null;
    }
}
