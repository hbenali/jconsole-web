package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.management.Attribute;
import javax.management.AttributeList;
import javax.management.DynamicMBean;
import javax.management.MBeanException;
import javax.management.MBeanInfo;
import javax.management.MBeanServer;
import javax.management.MBeanServerFactory;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXConnectorServerFactory;
import javax.management.remote.JMXServiceURL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Flight Recorder downloads against a JVM that misbehaves: its recorder MBean forwards to the real one but answers
 * readStream as the test says (review of the JFR feature, 2026-12-03). Served over real RMI, as a --target.
 */
class JfrHostileTest {
    private static final String TOKEN = "jfr-hostile-test-token-0123456789";

    enum Mode { REAL, EMPTY, FAIL_AFTER_FIRST, FAIL_FIRST, BLOCK, HANG, DRIP, DIE_IN_LIST, DIE_IN_CLONE }

    /** The connector serving the hostile recorder, so a mode can cut the connection from the JVM's side. */
    static volatile JMXConnectorServer connector;

    static volatile Mode mode = Mode.REAL;
    static volatile CountDownLatch release = new CountDownLatch(0);

    /** The platform's FlightRecorder MBean, with readStream replaced according to {@link #mode}. */
    static final class Hostile implements DynamicMBean {
        private final MBeanServer real = ManagementFactory.getPlatformMBeanServer();

        @Override
        public Object getAttribute(String a) throws javax.management.AttributeNotFoundException, MBeanException,
                javax.management.ReflectionException {
            if (a.equals("Recordings") && mode == Mode.DIE_IN_LIST) {
                dieMidCall();
            }
            try {
                return real.getAttribute(Jfr.NAME, a);
            } catch (javax.management.InstanceNotFoundException e) {
                throw new MBeanException(e);
            }
        }

        @Override
        public void setAttribute(Attribute a) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AttributeList getAttributes(String[] names) {
            try {
                return real.getAttributes(Jfr.NAME, names);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public AttributeList setAttributes(AttributeList l) {
            return new AttributeList();
        }

        private int reads;

        /** The JVM's side of the connection goes away while a call is running; the call itself never answers. */
        private static void dieMidCall() {
            new Thread(() -> {
                try {
                    connector.stop();
                } catch (IOException ignored) {
                    // already stopped
                }
            }).start();
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public Object invoke(String op, Object[] params, String[] sig) throws MBeanException, javax.management.ReflectionException {
            try {
                if (op.equals("cloneRecording") && mode == Mode.DIE_IN_CLONE) {
                    dieMidCall();
                }
                if (op.equals("readStream")) {
                    switch (mode) {
                        case HANG:
                            Thread.sleep(120_000); // a JVM that stopped answering
                            break;
                        case DRIP:
                            return new byte[] {1};
                        case EMPTY:
                            return new byte[0];
                        case FAIL_FIRST:
                            throw new MBeanException(new IOException("disk gone"));
                        case FAIL_AFTER_FIRST:
                            if (reads++ > 0) {
                                throw new MBeanException(new IOException("disk gone"));
                            }
                            break;
                        case BLOCK:
                            release.await(30, TimeUnit.SECONDS);
                            break;
                        default:
                            break;
                    }
                }
                return real.invoke(Jfr.NAME, op, params, sig);
            } catch (MBeanException e) {
                throw e;
            } catch (Exception e) {
                throw new MBeanException(e);
            }
        }

        @Override
        public MBeanInfo getMBeanInfo() {
            try {
                return real.getMBeanInfo(Jfr.NAME);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private WebServer server;
    private Targets targets;
    private String base;
    private final List<AutoCloseable> closers = new ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<Long> started = new ArrayList<>();
    private String auth = "Bearer " + TOKEN;
    @TempDir Path tmp;

    private String hostileTarget() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        Registry registry = LocateRegistry.createRegistry(port);
        closers.add(() -> java.rmi.server.UnicastRemoteObject.unexportObject(registry, true));
        MBeanServer mbs = MBeanServerFactory.newMBeanServer();
        mbs.registerMBean(new Hostile(), Jfr.NAME);
        String url = "service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi";
        JMXConnectorServer cs = JMXConnectorServerFactory.newJMXConnectorServer(new JMXServiceURL(url), new HashMap<>(), mbs);
        cs.start();
        connector = cs;
        closers.add(() -> {
            if (cs.isActive()) {
                cs.stop();
            }
        });
        return "bad=" + url;
    }

    private void start(String... extra) throws Exception {
        List<String> a = new ArrayList<>(List.of("-p", "0", "--no-local", "--allow-write", "--target", hostileTarget()));
        if (extra.length == 0 || !extra[0].equals("--auth")) {
            a.addAll(List.of("--auth", "token", "--token", TOKEN));
        }
        a.addAll(List.of(extra));
        Config cfg = Config.parse(a.toArray(new String[0]), Map.of());
        cfg.validate();
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() throws Exception {
        mode = Mode.REAL;
        release.countDown();
        JmxCalls.callTimeoutMs = JmxCalls.CALL_TIMEOUT_MS;
        Jfr.maxCalls = Jfr.MAX_CALLS;
        if (server != null) {
            auth = "Bearer " + TOKEN;
            for (long id : started) {
                post("{\"action\":\"close\",\"id\":" + id + "}");
            }
            server.stop();
            targets.close();
        }
        for (int i = closers.size() - 1; i >= 0; i--) {
            closers.get(i).close();
        }
    }

    private HttpResponse<String> post(String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/t0/jfr")).header("Authorization", auth)
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString(json)).build(), BodyHandlers.ofString());
    }

    private long record() throws Exception {
        HttpResponse<String> r = post("{\"action\":\"start\",\"name\":\"hostile\",\"configuration\":\"default\",\"maxSizeMb\":16}");
        assertEquals(200, r.statusCode(), r.body());
        long id = ((Number) ((Map<?, ?>) Json.parse(r.body())).get("id")).longValue();
        started.add(id);
        return id;
    }

    private HttpResponse<InputStream> download(long id, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/api/vms/t0/jfr/" + id + "/download"))
                .header("Authorization", auth).timeout(Duration.ofSeconds(60));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), BodyHandlers.ofInputStream());
    }

    private int recordings() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/t0/jfr")).header("Authorization", auth)
                .build(), BodyHandlers.ofString());
        return ((List<?>) ((Map<?, ?>) Json.parse(r.body())).get("recordings")).size();
    }

    @Test
    void aStreamOfEmptyBlocksEndsTheDownloadAndFreesItsSlot() throws Exception {
        start();
        long id = record();
        mode = Mode.EMPTY;
        long t0 = System.nanoTime();
        for (int i = 0; i < 3; i++) { // more than the 2 slots: each must have been given back
            HttpResponse<InputStream> r = download(id);
            assertTrue(r.statusCode() >= 500, "status " + r.statusCode());
            r.body().close();
        }
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0) < 20, "empty blocks must not keep a download alive");
        mode = Mode.REAL;
        HttpResponse<InputStream> ok = download(id);
        assertEquals(200, ok.statusCode());
        ok.body().readAllBytes();
    }

    @Test
    void aDownloadThatBreaksMidwayIsNotDeliveredAsComplete() throws Exception {
        start();
        long id = record();
        Thread.sleep(1500); // enough data for more than one block
        mode = Mode.FAIL_AFTER_FIRST;
        HttpResponse<InputStream> r = download(id);
        assertEquals(200, r.statusCode(), "the first block was fine");
        assertThrows(IOException.class, () -> r.body().readAllBytes(), "the browser must see a broken download, not a short file");
    }

    @Test
    void aDownloadThatFailsBeforeAnyByteGetsAnErrorStatus() throws Exception {
        start();
        long id = record();
        int before = recordings();
        mode = Mode.FAIL_FIRST;
        HttpResponse<InputStream> r = download(id);
        assertEquals(502, r.statusCode());
        r.body().close();
        mode = Mode.REAL;
        assertEquals(before, recordings(), "the copy of the running recording is closed on failure too");
    }

    @Test
    void theCopyOfARunningRecordingIsClosedAfterTheDownload() throws Exception {
        start();
        long id = record();
        int before = recordings();
        HttpResponse<InputStream> r = download(id);
        assertEquals(200, r.statusCode());
        r.body().readAllBytes();
        assertEquals(before, recordings());
    }

    @Test
    void atMostTwoDownloadsRunAtOnce() throws Exception {
        start();
        long id = record();
        release = new CountDownLatch(1);
        mode = Mode.BLOCK;
        List<CompletableFuture<HttpResponse<InputStream>>> held = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            held.add(http.sendAsync(HttpRequest.newBuilder(URI.create(base + "/api/vms/t0/jfr/" + id + "/download"))
                    .header("Authorization", auth).build(), BodyHandlers.ofInputStream()));
        }
        Thread.sleep(1500);
        HttpResponse<InputStream> third = download(id);
        assertEquals(429, third.statusCode());
        third.body().close();
        release.countDown();
        mode = Mode.REAL;
        for (CompletableFuture<HttpResponse<InputStream>> f : held) {
            f.get(30, TimeUnit.SECONDS).body().readAllBytes();
        }
    }

    @Test
    void downloadsAreRefusedWhenOpenStreamIsNotListed() throws Exception {
        start("--allow-operation", "jdk.management.jfr:type=FlightRecorder#startRecording",
                "--allow-operation", "jdk.management.jfr:type=FlightRecorder#closeRecording");
        long id = record();
        HttpResponse<InputStream> r = download(id);
        assertEquals(403, r.statusCode());
        r.body().close();
    }

    @Test
    void aRecordingThatHasNotStartedHasNothingToDownload() throws Exception {
        start();
        HttpResponse<String> r = post("{\"action\":\"start\",\"name\":\"later\",\"configuration\":\"default\"}");
        long id = ((Number) ((Map<?, ?>) Json.parse(r.body())).get("id")).longValue();
        started.add(id);
        assertEquals(200, post("{\"action\":\"stop\",\"id\":" + id + "}").statusCode());
        // a NEW recording: made directly on the recorder, never started
        long fresh = (Long) ManagementFactory.getPlatformMBeanServer().invoke(Jfr.NAME, "newRecording", null, null);
        started.add(fresh);
        HttpResponse<InputStream> d = download(fresh);
        assertEquals(409, d.statusCode());
        d.body().close();
    }

    @Test
    void aBasicAuthDownloadWithoutFetchMetadataIsRefused() throws Exception {
        Path users = tmp.resolve("users");
        Files.writeString(users, "ada:" + Passwords.hash("admin-password-1".toCharArray()) + ":admin\n");
        start("--auth", "basic", "--users-file", users.toString());
        auth = "Basic " + Base64.getEncoder().encodeToString("ada:admin-password-1".getBytes(StandardCharsets.UTF_8));
        long id = record();
        // an old browser following a link on another site resends Basic credentials and sends neither header
        HttpResponse<InputStream> r = download(id);
        assertEquals(403, r.statusCode());
        r.body().close();
        HttpResponse<InputStream> fromPage = download(id, "Sec-Fetch-Site", "same-origin");
        assertEquals(200, fromPage.statusCode());
        fromPage.body().readAllBytes();
    }

    @Test
    void aJvmThatStopsAnsweringDoesNotKeepTheDownloadSlots() throws Exception {
        start();
        long id = record();
        JmxCalls.callTimeoutMs = 2_000;
        mode = Mode.HANG;
        List<CompletableFuture<HttpResponse<InputStream>>> hung = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            hung.add(http.sendAsync(HttpRequest.newBuilder(URI.create(base + "/api/vms/t0/jfr/" + id + "/download"))
                    .header("Authorization", auth).build(), BodyHandlers.ofInputStream()));
        }
        for (CompletableFuture<HttpResponse<InputStream>> f : hung) {
            HttpResponse<InputStream> r = f.get(20, TimeUnit.SECONDS); // was: never
            assertTrue(r.statusCode() >= 500, "status " + r.statusCode());
            r.body().close();
        }
        assertTrue(!targets.isOpen("t0"), "the stuck connection is dropped, so the next request reconnects");
        mode = Mode.REAL;
        HttpResponse<InputStream> after = download(id); // reconnects: the stuck connection was dropped
        assertEquals(200, after.statusCode());
        after.body().readAllBytes();
    }

    @Test
    void stuckCallsCannotPileUpThreadsWithoutLimit() throws Exception {
        start();
        long id = record();
        JmxCalls.callTimeoutMs = 1_000;
        JmxCalls.setMaxStuckCalls(1);
        try {
            mode = Mode.HANG;
            HttpResponse<InputStream> first = download(id); // its call stays stuck in the pool's only thread
            first.body().close();
            HttpResponse<InputStream> second = download(id);
            assertEquals(503, second.statusCode(), "no thread left for another call to a stuck JVM");
            second.body().close();
        } finally {
            JmxCalls.setMaxStuckCalls(JmxCalls.MAX_STUCK_CALLS);
        }
    }

    @Test
    void aJvmSendingOneByteAtATimeIsCutOff() throws Exception {
        start();
        long id = record();
        Jfr.maxCalls = 50;
        mode = Mode.DRIP;
        // cut off after the call limit as a broken transfer; 50 bytes may not even have left the buffer with the headers
        CompletableFuture<Throwable> outcome = CompletableFuture.supplyAsync(() -> {
            try {
                download(id).body().readAllBytes();
                return null;
            } catch (Exception e) {
                return e;
            }
        });
        Throwable t = outcome.get(15, TimeUnit.SECONDS); // a TimeoutException here: the call limit did not apply
        assertTrue(t instanceof IOException, "a broken transfer, got " + t);
    }

    @Test
    void aConnectionLostDuringAListIsA502() throws Exception {
        start();
        record();
        release = new CountDownLatch(1); // the dying call never answers
        JmxCalls.callTimeoutMs = 2_000;
        mode = Mode.DIE_IN_LIST;
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/t0/jfr")).header("Authorization", auth)
                .timeout(Duration.ofSeconds(30)).build(), BodyHandlers.ofString());
        assertEquals(502, r.statusCode(), r.body()); // the call never answers: cut off, connection dropped
        started.clear(); // the target is gone; the recording is closed with the test JVM's recorder below
    }

    @Test
    void aConnectionLostDuringTheCopyIsA502() throws Exception {
        start();
        long id = record();
        release = new CountDownLatch(1);
        JmxCalls.callTimeoutMs = 2_000;
        mode = Mode.DIE_IN_CLONE;
        HttpResponse<InputStream> r = download(id);
        assertEquals(502, r.statusCode());
        r.body().close();
        started.clear();
        ManagementFactory.getPlatformMBeanServer().invoke(Jfr.NAME, "closeRecording", new Object[] {id}, new String[] {"long"});
    }

    @Test
    void aLostConnectionWrappedByAProxyIsStillAnIoFailure() {
        IOException io = new IOException("connection reset");
        // FlightRecorderMXBean.getRecordings() and others declare no IOException: the proxy wraps it
        assertEquals(io, JmxCalls.ioCause(new java.lang.reflect.UndeclaredThrowableException(io)));
        assertEquals(io, JmxCalls.ioCause(io));
        assertEquals(null, JmxCalls.ioCause(new java.lang.reflect.UndeclaredThrowableException(new Exception("other"))));
        assertEquals(null, JmxCalls.ioCause(new IllegalStateException()));
    }

    @Test
    void stopAndCloseNeedARecordingId() throws Exception {
        start();
        assertEquals(400, post("{\"action\":\"stop\"}").statusCode());
        assertEquals(400, post("{\"action\":\"close\"}").statusCode());
    }
}
