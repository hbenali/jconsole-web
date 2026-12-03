package io.github.hbenali.jconsoleweb;

import java.io.IOException;

/**
 * Calls to a monitored JVM with a time limit. An RMI call has no timeout of its own: a JVM that stopped answering, or
 * a connection that died during the call (a stopped connector does not even fail an in-flight call), would hold the
 * request forever. Used by Flight Recorder, diagnostic commands and metrics.
 */
final class JmxCalls {
    /** How long one call may take by default. */
    static final long CALL_TIMEOUT_MS = 60_000;
    /** The limit above; tests lower it. */
    static volatile long callTimeoutMs = CALL_TIMEOUT_MS;

    /**
     * Threads for bounded calls. A call that timed out keeps its thread until the RMI layer gives up (a socket read
     * cannot be interrupted), so the pool is bounded: past this many running calls, new ones are refused (503).
     */
    static final int MAX_STUCK_CALLS = 32;

    static void setMaxStuckCalls(int n) { // tests
        CALLS.setMaximumPoolSize(n);
    }

    private JmxCalls() {}

    interface IoCall<T> {
        T call() throws Exception;
    }

    private static final java.util.concurrent.ThreadPoolExecutor CALLS = new java.util.concurrent.ThreadPoolExecutor(0,
            MAX_STUCK_CALLS, 60, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>(), run -> {
                Thread th = new Thread(run, "jmx-call");
                th.setDaemon(true);
                return th;
            });

    /**
     * Calls the JVM with a time limit. On timeout
     * {@code onStuck} runs (the caller drops the connection to that JVM) and the call fails as an IOException (502).
     * Most MXBean proxy methods (FlightRecorderMXBean, ...) do not declare IOException, so a lost connection may also arrive as an
     * UndeclaredThrowableException; it is turned back into the IOException it is.
     */
    static <T> T bounded(IoCall<T> call, long timeoutMs, Runnable onStuck) throws IOException, Targets.TargetException {
        java.util.concurrent.Future<T> f;
        try {
            f = CALLS.submit(call::call);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            throw new Targets.TargetException(503, "too many calls to JVMs that stopped answering; try again later", null);
        }
        try {
            return f.get(Math.max(1, timeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            f.cancel(true);
            onStuck.run();
            throw new IOException("the JVM did not answer within " + Math.max(1, timeoutMs / 1000) + " s");
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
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

    static <T> T bounded(IoCall<T> call, Runnable onStuck) throws IOException, Targets.TargetException {
        return bounded(call, callTimeoutMs, onStuck);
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
