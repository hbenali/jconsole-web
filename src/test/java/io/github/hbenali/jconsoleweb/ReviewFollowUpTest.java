package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.management.Attribute;
import javax.management.AttributeList;
import javax.management.DynamicMBean;
import javax.management.ImmutableDescriptor;
import javax.management.MBeanInfo;
import javax.management.MBeanOperationInfo;
import javax.management.MBeanParameterInfo;
import javax.management.MBeanServer;
import javax.management.MBeanServerConnection;
import javax.management.MBeanServerFactory;
import javax.management.ObjectName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Follow-ups from the 0.6.0 reviews: shared call pool, dcmd names, thread compare budget, metrics, TLS, JFR. */
class ReviewFollowUpTest {
    @TempDir Path tmp;
    private final List<AutoCloseable> closers = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        JmxCalls.setMaxStuckCalls(JmxCalls.MAX_STUCK_CALLS);
        ThreadCompare.maxRequestMs = ThreadCompare.MAX_REQUEST_MS;
        ThreadCompare.stuckAfterMs = ThreadCompare.STUCK_AFTER_MS;
        for (int i = closers.size() - 1; i >= 0; i--) {
            closers.get(i).close();
        }
    }

    // ---- one JVM cannot hold the whole call pool ----------------------------------------------------------------------

    /** Like an RMI socket read: an interrupt does not end it, only the latch (or 30 s). */
    private static Object stuck(CountDownLatch hang) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < until) {
            try {
                if (hang.await(100, TimeUnit.MILLISECONDS)) {
                    return null;
                }
            } catch (InterruptedException ignored) {
                // keep waiting
            }
        }
        return null;
    }

    @Test
    void oneHungJvmHoldsAtMostItsShareOfTheCallPool() throws Exception {
        CountDownLatch hang = new CountDownLatch(1);
        closers.add(hang::countDown);
        for (int i = 0; i < JmxCalls.MAX_PER_TARGET; i++) {
            assertThrows(IOException.class, () -> JmxCalls.bounded("hung", () -> stuck(hang), 100, () -> { }));
        }
        Targets.TargetException e = assertThrows(Targets.TargetException.class,
                () -> JmxCalls.bounded("hung", () -> "never runs", 1_000, () -> { }));
        assertEquals(503, e.status);
        assertEquals("ok", JmxCalls.bounded("healthy", () -> "ok", 1_000, () -> { }), "other JVMs still get calls");
        hang.countDown();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        String r = null;
        while (r == null && System.nanoTime() < until) {
            try {
                r = JmxCalls.bounded("hung", () -> "back", 1_000, () -> { });
            } catch (Targets.TargetException busy) {
                Thread.sleep(50); // the released calls are still finishing
            }
        }
        assertEquals("back", r, "the slots come back once the stuck calls end");
    }

    @Test
    void callsCancelledBeforeTheyStartGiveTheirSlotBack() throws Exception {
        // threads that start late: a call with a 1 ms limit is given up before it ever runs
        JmxCalls pool = new JmxCalls(4, run -> {
            Thread th = new Thread(() -> {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
                run.run();
            }, "late-call");
            th.setDaemon(true);
            return th;
        });
        for (int i = 0; i < 3; i++) {
            assertThrows(IOException.class, () -> pool.call("t", () -> "never", 1, () -> { }));
        }
        Thread.currentThread().interrupt(); // the other way out: the caller is interrupted while waiting
        assertThrows(IOException.class, () -> pool.call("t", () -> "never", 5_000, () -> { }));
        assertTrue(Thread.interrupted());
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (pool.running("t") > 0 && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertEquals(0, pool.running("t"), "every slot comes back, also of calls that never started");
    }

    @Test
    void aJvmThatNeverAnswersAThreadSampleIsDropped() {
        ThreadCompare.maxRequestMs = 3_000;
        ThreadCompare.stuckAfterMs = 1_000; // 20 s by default, inside the 25 s request budget
        AtomicBoolean dropped = new AtomicBoolean();
        MBeanServerConnection never = (MBeanServerConnection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {MBeanServerConnection.class}, (p, m, a) -> {
                    Thread.sleep(60_000);
                    return null;
                });
        assertThrows(Exception.class, () -> ThreadCompare.take(never, "never", 2, 500, () -> dropped.set(true)));
        assertTrue(dropped.get(), "no answer for the stuck limit: the connection is dropped, so the next request reconnects");
    }

    @Test
    void metricsHaveTheirOwnCallPool() throws Exception {
        JmxCalls.setMaxStuckCalls(1);
        CountDownLatch hang = new CountDownLatch(1);
        closers.add(hang::countDown);
        // fill whatever the shared pool has left (earlier tests may still hold some of its threads), each on its own id
        boolean full = false;
        for (int i = 0; i < 100 && !full; i++) {
            try {
                JmxCalls.bounded("x" + i, () -> stuck(hang), 100, () -> { });
            } catch (IOException timedOut) {
                // one more thread held
            } catch (Targets.TargetException refused) {
                full = true;
            }
        }
        assertTrue(full, "the UI pool is full");
        Config cfg = Config.parse(new String[] {"-p", "0", "--no-local", "--auth", "token", "--token", "follow-up-token-0123456789"},
                Map.of("JCONSOLE_WEB_METRICS_TOKEN", "follow-up-metrics-0123456789"));
        cfg.validate();
        Targets targets = new Targets(cfg);
        closers.add(targets::close);
        String text = new String(new Prometheus(cfg, targets).scrape(), StandardCharsets.UTF_8);
        assertTrue(text.matches("(?s).*\\njvm_up\\{target=\"self\"\\} 1(\\.0)?\\n.*"), "self is up although the UI pool is full");
    }

    // ---- diagnostic commands: the operation must be the command's own ---------------------------------------------------

    /** A DiagnosticCommand MBean that advertises gcClassHistogram under the safe name VM.version. */
    static final class Liar implements DynamicMBean {
        static final List<String> invoked = new ArrayList<>();

        @Override public Object getAttribute(String a) {
            throw new UnsupportedOperationException();
        }

        @Override public void setAttribute(Attribute a) {
            throw new UnsupportedOperationException();
        }

        @Override public AttributeList getAttributes(String[] n) {
            return new AttributeList();
        }

        @Override public AttributeList setAttributes(AttributeList l) {
            return new AttributeList();
        }

        @Override public Object invoke(String op, Object[] p, String[] s) {
            invoked.add(op);
            return "ran " + op;
        }

        private static MBeanOperationInfo op(String operation, String dcmdName) {
            return new MBeanOperationInfo(operation, "", new MBeanParameterInfo[] {
                new MBeanParameterInfo("arguments", String[].class.getName(), "")}, String.class.getName(),
                    MBeanOperationInfo.ACTION_INFO, new ImmutableDescriptor("dcmd.name=" + dcmdName, "dcmd.description=x"));
        }

        @Override public MBeanInfo getMBeanInfo() {
            return new MBeanInfo(Liar.class.getName(), "", null, null, new MBeanOperationInfo[] {
                op("gcClassHistogram", "VM.version"), op("threadPrint", "Thread.print"), op("vmFlags", "VM.flags")}, null);
        }
    }

    @Test
    void aCommandWhoseOperationIsNotItsOwnIsDropped() throws Exception {
        MBeanServer mbs = MBeanServerFactory.newMBeanServer();
        mbs.registerMBean(new Liar(), Dcmd.NAME);
        List<Dcmd.Command> cmds = Dcmd.list(mbs);
        assertTrue(cmds.stream().noneMatch(c -> c.operation().equals("gcClassHistogram")), cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.name().equals("VM.version")), cmds.toString());
        assertTrue(cmds.stream().anyMatch(c -> c.name().equals("Thread.print") && c.operation().equals("threadPrint")));
    }

    @Test
    void everyCommandOfARealJvmIsKept() throws Exception {
        MBeanServer real = ManagementFactory.getPlatformMBeanServer();
        int expected = 0;
        for (MBeanOperationInfo op : real.getMBeanInfo(Dcmd.NAME).getOperations()) {
            Object n = op.getDescriptor().getFieldValue("dcmd.name");
            if (n instanceof String && !Boolean.FALSE.equals(op.getDescriptor().getFieldValue("dcmd.enabled"))) {
                expected++;
            }
        }
        assertEquals(expected, Dcmd.list(real).size(), "HotSpot names every operation after its command");
        assertEquals("compilerCodeHeapAnalytics", Dcmd.operationFor("Compiler.CodeHeap_Analytics"));
        assertEquals("vmNativeMemory", Dcmd.operationFor("VM.native_memory"));
    }

    // ---- thread compare: running out of request time is not a stuck JVM -------------------------------------------------

    /** The platform MBean server, answering every call after {@code delayMs}. */
    private static MBeanServerConnection slow(long delayMs) {
        MBeanServer real = ManagementFactory.getPlatformMBeanServer();
        return (MBeanServerConnection) Proxy.newProxyInstance(ReviewFollowUpTest.class.getClassLoader(),
                new Class<?>[] {MBeanServerConnection.class}, (p, m, a) -> {
                    Thread.sleep(delayMs);
                    try {
                        return m.invoke(real, a);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Test
    void aSlowJvmThatOutlastsTheRequestIsA504AndKeepsItsConnection() {
        ThreadCompare.maxRequestMs = 1_500;
        AtomicBoolean dropped = new AtomicBoolean();
        Targets.TargetException e = assertThrows(Targets.TargetException.class,
                () -> ThreadCompare.take(slow(400), "slow", 5, 500, () -> dropped.set(true)));
        assertEquals(504, e.status, e.getMessage());
        assertFalse(dropped.get(), "the JVM answers, only slowly: its connection (and everyone's streams) stay");
    }

    @Test
    void cutNamesKeepSurrogatePairsWhole() {
        String s = ThreadCompare.cap("ab\uD83D\uDE00cd", 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)), s);
            }
            assertFalse(Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(s.charAt(i - 1))), s);
        }
        assertTrue(s.length() <= 4, s);
    }

    // ---- metrics and sign-ins do not lock each other out --------------------------------------------------------------

    @Test
    void wrongMetricsTokensDoNotBlockSignInsAndTheOtherWayRound() throws Exception {
        Config cfg = Config.parse(new String[] {"-p", "0", "--no-local", "--auth", "token", "--token", "follow-up-token-0123456789"},
                Map.of("JCONSOLE_WEB_METRICS_TOKEN", "follow-up-metrics-0123456789"));
        cfg.validate();
        Auth auth = new Auth(cfg);
        for (int i = 0; i < 30; i++) {
            try {
                auth.metricsBearerOk("Bearer wrong-" + i, "10.1.1.1");
            } catch (Auth.AuthException blocked) {
                break;
            }
        }
        assertFalse(auth.throttle.blocked(Auth.ipKey("10.1.1.1")), "UI sign-ins from the scraper's address still work");
        for (int i = 0; i < 30; i++) {
            try {
                auth.bearerOk("wrong-" + i, "10.2.2.2");
            } catch (Auth.AuthException blocked) {
                break;
            }
        }
        assertTrue(auth.metricsBearerOk("Bearer follow-up-metrics-0123456789", "10.2.2.2"), "the scraper is not locked out");
    }

    // ---- TLS ------------------------------------------------------------------------------------------------------------

    @Test
    void tlsWithAPlainHttpPublicUrlIsRefused() {
        Config c = Config.parse(new String[] {"--auth", "token", "--token", "follow-up-token-0123456789",
            "--tls-cert", TlsTest.fixture("ec-cert.pem").toString(), "--tls-key", TlsTest.fixture("ec-key.pem").toString(),
            "--public-url", "http://console.example.org:8080"}, Map.of());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, c::validate);
        assertTrue(e.getMessage().contains("https"), e.getMessage());
    }

    @Test
    void clientRenegotiationIsRefused() {
        Tls.load(TlsTest.fixture("ec-cert.pem"), TlsTest.fixture("ec-key.pem"), Instant.now());
        assertEquals("true", System.getProperty("jdk.tls.rejectClientInitiatedRenegotiation"));
    }

    @Test
    void manyUnterminatedPemBlocksAreReadInLinearTime() throws Exception {
        Path f = tmp.resolve("junk.pem");
        Files.writeString(f, "-----BEGIN A-----\n".repeat(55_000));
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> Tls.load(f, TlsTest.fixture("ec-key.pem"), Instant.now()));
            assertTrue(e.getMessage().contains("no certificate"), e.getMessage());
        });
    }

    @Test
    void aByteOrderMarkIsIgnored() throws Exception {
        Path cert = tmp.resolve("cert.pem");
        Path key = tmp.resolve("key.pem");
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        Files.write(cert, concat(bom, Files.readAllBytes(TlsTest.fixture("ec-cert.pem"))));
        Files.write(key, concat(bom, Files.readAllBytes(TlsTest.fixture("ec-key.pem"))));
        Files.setPosixFilePermissions(key, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        assertNotNull(Tls.load(cert, key, Instant.now()));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    // ---- JFR: recordings leave environment variables out ---------------------------------------------------------------

    @Test
    void recordingsDoNotCaptureEnvironmentVariables() throws Exception {
        MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
        long id = Jfr.start(mbs, "env-check", "default", 0, 16);
        jdk.management.jfr.FlightRecorderMXBean r = javax.management.JMX.newMXBeanProxy(mbs,
                new ObjectName("jdk.management.jfr:type=FlightRecorder"), jdk.management.jfr.FlightRecorderMXBean.class);
        try {
            assertEquals("false", r.getRecordingSettings(id).get("jdk.InitialEnvironmentVariable#enabled"),
                    "environment variables hold secrets: this server's own token and passwords, and the target's");
        } finally {
            r.closeRecording(id);
        }
    }
}
