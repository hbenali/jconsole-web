package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.management.JMX;
import javax.management.MBeanServerConnection;
import javax.management.MalformedObjectNameException;
import javax.management.ObjectName;
import jdk.management.jfr.ConfigurationInfo;
import jdk.management.jfr.FlightRecorderMXBean;
import jdk.management.jfr.RecordingInfo;

/**
 * Java Flight Recorder over JMX ({@code jdk.management.jfr:type=FlightRecorder}, JDK 11+ and 8u262+): list, start,
 * stop, download and close recordings. Works for remote JVMs too: recordings are read in blocks through the MBean.
 *
 * <p>What a browser may choose is bounded: only predefined configurations (no custom event settings), a name of plain
 * characters, a duration up to a day, and always a size limit, so a forgotten recording cannot fill the JVM's disk.
 */
final class Jfr {
    static final String MBEAN = "jdk.management.jfr:type=FlightRecorder";
    static final ObjectName NAME;

    static {
        try {
            NAME = new ObjectName(MBEAN);
        } catch (MalformedObjectNameException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static final int DEFAULT_MAX_MB = 250;
    static final int MAX_MB = 2048;
    static final int MAX_DURATION_SECONDS = 86_400;
    /** A download larger than this is refused (an outside recording may have no size limit). */
    static final long MAX_DOWNLOAD = 2L * MAX_MB * 1024 * 1024;
    /** Bytes per readStream() call: below the serial filter's array limit (1,000,000). */
    private static final int BLOCK = 512 * 1024;

    private Jfr() {}

    /** The Flight Recorder MBean of a JVM, or null when it has none (JDK without JFR, or not a HotSpot JVM). */
    static FlightRecorderMXBean recorder(MBeanServerConnection c) throws IOException {
        if (!c.isRegistered(NAME)) {
            return null;
        }
        return JMX.newMXBeanProxy(c, NAME, FlightRecorderMXBean.class);
    }

    private static FlightRecorderMXBean require(MBeanServerConnection c) throws IOException, Targets.TargetException {
        FlightRecorderMXBean r = recorder(c);
        if (r == null) {
            throw new Targets.TargetException(404, "this JVM has no Flight Recorder", null);
        }
        return r;
    }

    static Map<String, Object> list(MBeanServerConnection c) throws IOException {
        FlightRecorderMXBean r = recorder(c);
        if (r == null) {
            return Json.obj("available", false, "configurations", List.of(), "recordings", List.of());
        }
        List<Object> configs = new ArrayList<>();
        for (ConfigurationInfo ci : r.getConfigurations()) {
            configs.add(ci.getName());
        }
        List<Object> recs = new ArrayList<>();
        for (RecordingInfo ri : r.getRecordings()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ri.getId());
            m.put("name", Values.toJson(ri.getName()));
            m.put("state", ri.getState());
            m.put("startTime", ri.getStartTime());
            m.put("stopTime", ri.getStopTime());
            m.put("durationSeconds", ri.getDuration());
            m.put("size", ri.getSize());
            m.put("maxSize", ri.getMaxSize());
            m.put("maxAgeSeconds", ri.getMaxAge());
            m.put("toDisk", ri.isToDisk());
            recs.add(m);
        }
        return Json.obj("available", true, "configurations", configs, "recordings", recs);
    }

    /** Starts a recording; returns its id. Bad input is an IllegalArgumentException (400). */
    static long start(MBeanServerConnection c, String name, String configuration, long durationSeconds, long maxSizeMb)
            throws IOException, Targets.TargetException {
        if (name == null || !name.matches("[A-Za-z0-9 ._-]{1,64}")) {
            throw new IllegalArgumentException("name: 1-64 letters, digits, spaces, . _ -");
        }
        if (durationSeconds < 0 || durationSeconds > MAX_DURATION_SECONDS) {
            throw new IllegalArgumentException("durationSeconds: 0 (until stopped) to " + MAX_DURATION_SECONDS);
        }
        if (maxSizeMb < 1 || maxSizeMb > MAX_MB) {
            throw new IllegalArgumentException("maxSizeMb: 1 to " + MAX_MB);
        }
        FlightRecorderMXBean r = require(c);
        boolean known = false;
        for (ConfigurationInfo ci : r.getConfigurations()) {
            known |= ci.getName().equals(configuration);
        }
        if (!known) {
            throw new IllegalArgumentException("configuration: one of the JVM's predefined configurations");
        }
        long id = r.newRecording();
        try {
            r.setPredefinedConfiguration(id, configuration);
            // environment variables hold secrets (this server's own token and passwords when it records itself, the
            // target's credentials otherwise) and a recording is a file that travels: leave them out
            Map<String, String> settings = new LinkedHashMap<>(r.getRecordingSettings(id));
            settings.put("jdk.InitialEnvironmentVariable#enabled", "false");
            r.setRecordingSettings(id, settings);
            Map<String, String> options = new LinkedHashMap<>();
            options.put("name", name);
            options.put("disk", "true");
            options.put("maxSize", String.valueOf(maxSizeMb * 1024 * 1024));
            if (durationSeconds > 0) {
                options.put("duration", durationSeconds + " s");
            }
            r.setRecordingOptions(id, options);
            r.startRecording(id);
            return id;
        } catch (RuntimeException e) {
            closeQuietly(r, id); // never leave a half-configured recording behind (and keep the first error)
            throw e;
        }
    }

    private static RecordingInfo find(FlightRecorderMXBean r, long id) throws Targets.TargetException {
        for (RecordingInfo ri : r.getRecordings()) {
            if (ri.getId() == id) {
                return ri;
            }
        }
        throw new Targets.TargetException(404, "no such recording", null);
    }

    static void stop(MBeanServerConnection c, long id) throws IOException, Targets.TargetException {
        FlightRecorderMXBean r = require(c);
        if (!"RUNNING".equals(find(r, id).getState())) {
            throw new Targets.TargetException(409, "the recording is not running", null);
        }
        r.stopRecording(id);
    }

    static void close(MBeanServerConnection c, long id) throws IOException, Targets.TargetException {
        FlightRecorderMXBean r = require(c);
        find(r, id);
        r.closeRecording(id);
    }

    /** How long one download may take, whatever the JVM does (one byte per call, say). */
    private static final long DOWNLOAD_DEADLINE_MS = 15 * 60_000;
    /** readStream calls per download: far more than a real recording needs (blocks are up to 512 KiB). */
    static final int MAX_CALLS = 200_000;
    /** The limit above; tests lower it. */
    static volatile int maxCalls = MAX_CALLS;

    /**
     * One recording download. {@link #open} checks the recording, copies it when it is running (the recording keeps
     * running) and reads the first block, so that nothing is sent before the JVM has shown it can deliver. {@link #next}
     * gives the following blocks; {@link #close} closes the stream and the copy, also after a failure.
     */
    static final class Download implements AutoCloseable {
        private final FlightRecorderMXBean r;
        private final long id;
        private final long source;
        private final long stream;
        private final long deadline = System.currentTimeMillis() + DOWNLOAD_DEADLINE_MS;
        private byte[] first;
        private boolean done;
        private long total;
        private int calls;

        private final Runnable onStuck;
        private final String target;

        private Download(FlightRecorderMXBean r, String target, long id, long source, long stream, Runnable onStuck) {
            this.target = target;
            this.r = r;
            this.id = id;
            this.source = source;
            this.stream = stream;
            this.onStuck = onStuck;
        }

        /** A recorder call within the per-call limit and what is left of the download's deadline. */
        private <T> T call(JmxCalls.IoCall<T> c) throws IOException {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                throw new IOException("the recording takes too long to read");
            }
            // a call cut short by the download's deadline says nothing about the JVM: do not drop the connection then
            Runnable ifStuck = left >= JmxCalls.callTimeoutMs ? onStuck : () -> { };
            try {
                return JmxCalls.bounded(target, c, Math.min(JmxCalls.callTimeoutMs, left), ifStuck);
            } catch (Targets.TargetException e) {
                throw new IOException(e.getMessage(), e);
            }
        }

        /** Cleanup has its own time budget: it must also run after the download's deadline. */
        private void cleanup(JmxCalls.IoCall<Void> c) {
            try {
                JmxCalls.bounded(target, c, JmxCalls.callTimeoutMs, onStuck);
            } catch (IOException | Targets.TargetException | RuntimeException gone) {
                // already closed, or the connection is gone: nothing left to free from here
            }
        }

        /** The next block, null at the end. An IOException when the JVM misbehaves or a limit is reached. */
        byte[] next() throws IOException {
            if (first != null) {
                byte[] b = first;
                first = null;
                return b;
            }
            if (done) {
                return null;
            }
            if (++calls > maxCalls || System.currentTimeMillis() > deadline) {
                throw new IOException("the recording takes too long to read");
            }
            byte[] b = call(() -> r.readStream(stream));
            if (b == null) {
                done = true;
                return null;
            }
            if (b.length == 0) {
                // the JDK never sends an empty block; a JVM that does would keep the download alive forever
                throw new IOException("the JVM sent an empty block");
            }
            total += b.length;
            if (total > MAX_DOWNLOAD) {
                throw new IOException("the recording is larger than " + (MAX_DOWNLOAD >> 20) + " MiB");
            }
            return b;
        }

        @Override
        public void close() {
            cleanup(() -> { // some JDKs drop a stream read to its end: that error is fine
                r.closeStream(stream);
                return null;
            });
            if (source != id) {
                cleanup(() -> { // the copy of a running recording: never left on the JVM's disk
                    closeQuietly(r, source);
                    return null;
                });
            }
        }
    }

    /** Starts a download; see {@link Download}. Unknown recording 404, not started or closed 409, too large 413. */
    static Download open(MBeanServerConnection c, String target, long id, Runnable onStuck) throws IOException, Targets.TargetException {
        FlightRecorderMXBean r = JmxCalls.bounded(target, () -> require(c), onStuck);
        RecordingInfo ri = JmxCalls.bounded(target, () -> find(r, id), onStuck);
        String state = ri.getState();
        if (!"RUNNING".equals(state) && !"STOPPED".equals(state)) {
            throw new Targets.TargetException(409, "the recording has no data yet (" + state + ")", null);
        }
        if (ri.getSize() > MAX_DOWNLOAD) {
            throw new Targets.TargetException(413, "the recording is larger than " + (MAX_DOWNLOAD >> 20) + " MiB", null);
        }
        long source;
        try {
            source = "RUNNING".equals(state) ? JmxCalls.bounded(target, () -> r.cloneRecording(id, true), onStuck) : id;
        } catch (IOException e) {
            throw new Targets.TargetException(502, "the JVM could not copy the recording: " + Targets.rootMessage(e), e);
        }
        long stream;
        try {
            stream = JmxCalls.bounded(target, () -> r.openStream(source, Map.of("blockSize", String.valueOf(BLOCK))), onStuck);
        } catch (IOException | RuntimeException e) {
            if (source != id) {
                try {
                    JmxCalls.bounded(target, () -> {
                        closeQuietly(r, source);
                        return null;
                    }, onStuck);
                } catch (IOException gone) {
                    // nothing more to do on a dead connection
                }
            }
            throw new Targets.TargetException(502, "the JVM could not open the recording: " + Targets.rootMessage(e), e);
        }
        Download d = new Download(r, target, id, source, stream, onStuck);
        try {
            d.first = d.next();
            if (d.first == null) {
                d.first = new byte[0]; // an empty recording: an empty file
            }
            return d;
        } catch (IOException | RuntimeException e) {
            d.close();
            throw new Targets.TargetException(502, "the JVM could not read the recording: " + Targets.rootMessage(e), e);
        }
    }

    private static void closeQuietly(FlightRecorderMXBean r, long id) {
        try {
            r.closeRecording(id);
        } catch (IOException | RuntimeException e) {
            // gone already, or the connection is: nothing left to free on our side
        }
    }
}
