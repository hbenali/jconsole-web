package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.management.AttributeChangeNotification;
import javax.management.ListenerNotFoundException;
import javax.management.MBeanServer;
import javax.management.Notification;
import javax.management.NotificationBroadcasterSupport;
import javax.management.NotificationFilter;
import javax.management.NotificationListener;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeDataSupport;
import javax.management.openmbean.CompositeType;
import javax.management.openmbean.OpenType;
import javax.management.openmbean.SimpleType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * MBean notifications, GC events on the live stream, watched attributes, the All JVMs dashboard and snapshots, against
 * the server's own JVM.
 */
public class LiveFeaturesTest {
    private static final String TOKEN = "live-features-test-token-0123";
    private static final ObjectName PING = name("jcw.test:type=Ping");

    /** A test MBean that sends notifications on request and counts its listeners. */
    public interface PingMBean {
        int getListeners();

        long getCounter();

        String getLabel();
    }

    public static final class Ping extends NotificationBroadcasterSupport implements PingMBean {
        final AtomicInteger listeners = new AtomicInteger();
        private long seq;

        @Override
        public int getListeners() {
            return listeners.get();
        }

        @Override
        public long getCounter() {
            return 42;
        }

        @Override
        public String getLabel() {
            return "not a number";
        }

        @Override
        public void addNotificationListener(NotificationListener l, NotificationFilter f, Object hb) {
            super.addNotificationListener(l, f, hb);
            listeners.incrementAndGet();
        }

        @Override
        public void removeNotificationListener(NotificationListener l) throws ListenerNotFoundException {
            super.removeNotificationListener(l);
            listeners.decrementAndGet();
        }

        @Override
        public void removeNotificationListener(NotificationListener l, NotificationFilter f, Object hb)
                throws ListenerNotFoundException {
            super.removeNotificationListener(l, f, hb);
            listeners.decrementAndGet();
        }

        void ping(String message) {
            Notification n = new Notification("jcw.test.ping", PING, ++seq, message);
            n.setUserData(Map.of("n", seq));
            sendNotification(n);
        }
    }

    private WebServer server;
    private Targets targets;
    private String base;
    private Ping ping;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static ObjectName name(String s) {
        try {
            return new ObjectName(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void start(String... extra) throws Exception {
        List<String> args = new ArrayList<>(List.of("-p", "0", "--token", TOKEN, "--no-local"));
        args.addAll(List.of(extra));
        Config cfg = Config.parse(args.toArray(new String[0]), Map.of());
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @BeforeEach
    void setUp() throws Exception {
        MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
        ping = new Ping();
        mbs.registerMBean(ping, PING);
        start();
    }

    @AfterEach
    void tearDown() throws Exception {
        server.stop();
        targets.close();
        ManagementFactory.getPlatformMBeanServer().unregisterMBean(PING);
        Dashboard.cacheMs = Dashboard.CACHE_MS;
        Dashboard.timeoutMs = Dashboard.TIMEOUT_MS;
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + TOKEN)
                .timeout(Duration.ofSeconds(30)).build(), BodyHandlers.ofString());
    }

    private HttpResponse<InputStream> open(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + TOKEN).build(),
                BodyHandlers.ofInputStream());
    }

    private static String enc(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** Reads SSE lines until one contains {@code want}; fails after the deadline. */
    private static String readUntil(BufferedReader r, String want, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        StringBuilder seen = new StringBuilder();
        while (System.currentTimeMillis() < end) {
            String line = r.readLine();
            if (line == null) {
                break;
            }
            seen.append(line).append('\n');
            if (line.contains(want)) {
                return line;
            }
        }
        throw new AssertionError("no line with " + want + " in:\n" + seen);
    }

    private static void waitFor(java.util.function.BooleanSupplier cond, long ms, Runnable poke) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                throw new AssertionError("condition not met in " + ms + " ms");
            }
            poke.run();
            Thread.sleep(100);
        }
    }

    // ---- notifications -----------------------------------------------------------------------------------------

    @Test
    void notificationStreamDeliversAndRemovesItsListenerWhenTheBrowserLeaves() throws Exception {
        HttpResponse<InputStream> r = open("/api/vms/self/notifications?name=" + enc(PING.toString()));
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
        BufferedReader in = new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8));
        readUntil(in, "event: subscribed", 5000);
        assertEquals(1, ping.listeners.get());
        ping.ping("hello-from-the-test");
        String line = readUntil(in, "hello-from-the-test", 5000);
        assertTrue(line.contains("\"type\":\"jcw.test.ping\""), line);
        assertTrue(line.contains("\"source\":\"jcw.test:type=Ping\""), line);
        assertTrue(line.contains("\"userData\":{\"n\":1}"), line);
        r.body().close();
        // the next write fails once the browser is gone; then the listener is removed
        waitFor(() -> ping.listeners.get() == 0, 10_000, () -> ping.ping("after-close"));
    }

    @Test
    void notificationStreamRefusesWhatItCannotListenTo() throws Exception {
        HttpResponse<String> r = get("/api/vms/self/notifications?name=" + enc("java.lang:type=Runtime"));
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(404, get("/api/vms/self/notifications?name=" + enc("jcw.test:type=Nope")).statusCode());
        assertEquals(400, get("/api/vms/self/notifications?name=" + enc("jcw.test:*")).statusCode());
        assertEquals(400, get("/api/vms/self/notifications").statusCode());
        assertEquals(0, ping.listeners.get());
    }

    @Test
    void notificationStreamsCountAgainstTheLiveStreamLimit() throws Exception {
        List<HttpResponse<InputStream>> open = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                HttpResponse<InputStream> r = open("/api/vms/self/notifications?name=" + enc(PING.toString()));
                assertEquals(200, r.statusCode());
                readUntil(new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8)), "subscribed", 5000);
                open.add(r);
            }
            HttpResponse<String> fifth = get("/api/vms/self/notifications?name=" + enc(PING.toString()));
            assertEquals(429, fifth.statusCode());
            assertEquals(4, ping.listeners.get(), "a refused stream adds no listener");
        } finally {
            for (HttpResponse<InputStream> r : open) {
                r.body().close();
            }
        }
        waitFor(() -> ping.listeners.get() == 0, 10_000, () -> ping.ping("x"));
    }

    @Test
    void mbeanDetailSaysWhetherItSendsNotifications() throws Exception {
        String memory = get("/api/vms/self/mbean?name=" + enc("java.lang:type=Memory")).body();
        assertTrue(memory.contains("\"broadcaster\":true"), memory);
        assertTrue(memory.contains("java.management.memory.threshold.exceeded"), memory);
        assertTrue(get("/api/vms/self/mbean?name=" + enc(PING.toString())).body().contains("\"broadcaster\":true"));
        assertTrue(get("/api/vms/self/mbean?name=" + enc("java.lang:type=Runtime")).body().contains("\"broadcaster\":false"));
    }

    @Test
    void notificationJsonIsBounded() {
        Notification n = new Notification("t".repeat(5000), new Object() {
            @Override
            public String toString() {
                throw new AssertionError("the source's toString() must not be called");
            }
        }, 7, "m".repeat(100_000));
        n.setUserData("u".repeat(1_000_000));
        Map<String, Object> m = Notifications.toJson(n, 1);
        assertNull(m.get("source"));
        assertTrue(((String) m.get("type")).length() <= Notifications.MAX_TYPE);
        assertTrue(((String) m.get("message")).length() <= Notifications.MAX_MESSAGE);
        assertTrue(Json.write(m).length() < 40_000, "one notification stays small");

        AttributeChangeNotification a = new AttributeChangeNotification(PING, 1, 2, "changed", "Level", "int", 1, 2);
        Map<String, Object> am = Notifications.toJson(a, 2);
        assertEquals("Level", am.get("attributeName"));
        assertEquals(1, am.get("oldValue"));
        assertEquals(2, am.get("newValue"));
        assertEquals("jcw.test:type=Ping", am.get("source"));
    }

    @Test
    void aSubscriptionKeepsABoundedQueueAndCountsWhatItDrops() throws Exception {
        Notifications.Subscription sub = new Notifications.Subscription();
        for (int i = 0; i < Notifications.QUEUE + 44; i++) {
            sub.handleNotification(new Notification("t", PING, i, "m"), null);
        }
        assertEquals(44, sub.dropped());
        sub.connectionEvent(new javax.management.remote.JMXConnectionNotification(
                javax.management.remote.JMXConnectionNotification.NOTIFS_LOST, this, "c1", 1, "lost", 7L));
        assertEquals(7, sub.lost());
        assertFalse(sub.closed());
        sub.connectionEvent(new javax.management.remote.JMXConnectionNotification(
                javax.management.remote.JMXConnectionNotification.FAILED, this, "c1", 2, "failed", null));
        assertTrue(sub.closed());
        assertEquals(Notifications.BATCH, sub.next(10).size());
        int total = Notifications.BATCH;
        for (List<String> b = sub.next(10); !b.isEmpty(); b = sub.next(10)) {
            total += b.size();
        }
        assertEquals(Notifications.QUEUE, total);
    }

    @Test
    void aSubscriptionBoundsTheCharactersItKeepsAndNothingOnceStopped() throws Exception {
        Notifications.Subscription sub = new Notifications.Subscription();
        String big = "x".repeat(Notifications.MAX_STRING);
        for (int i = 0; i < Notifications.QUEUE; i++) {
            Notification n = new Notification("t", PING, i, "m");
            n.setUserData(java.util.List.of(big, big, big)); // about 48 K characters each
            sub.handleNotification(n, null);
        }
        long kept = 0;
        int n = 0;
        for (List<String> b = sub.next(10); !b.isEmpty(); b = sub.next(10)) {
            long chars = b.stream().mapToLong(String::length).sum();
            assertTrue(chars <= Notifications.MAX_BATCH_CHARS || b.size() == 1, "one event stays small");
            kept += chars;
            n += b.size();
        }
        assertTrue(kept <= Notifications.MAX_QUEUED_CHARS, "kept " + kept);
        assertEquals(Notifications.QUEUE - n, sub.dropped());
        sub.stop();
        sub.handleNotification(new Notification("t", PING, 1, "m"), null);
        assertTrue(sub.next(10).isEmpty(), "a stopped subscription keeps nothing");
    }

    @Test
    void aNotificationStreamIsNotOpenedForAnotherSite() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/self/notifications?name=" + enc(PING.toString())))
                .header("Authorization", "Bearer " + TOKEN).header("Sec-Fetch-Site", "cross-site").build(), BodyHandlers.ofString());
        assertEquals(403, r.statusCode());
        assertEquals(0, ping.listeners.get());
    }

    // ---- GC events ----------------------------------------------------------------------------------------------

    @Test
    void gcEventsReportACollectionOfThisJvm() throws Exception {
        Targets.Conn self = new Targets.Conn("gc-test", ManagementFactory.getPlatformMBeanServer(), null);
        GcEvents g = GcEvents.subscribe(self, "gc-test", () -> { });
        assertNotNull(g, "a HotSpot JVM sends GC notifications");
        try {
            List<Object> got = new ArrayList<>();
            waitFor(() -> {
                got.addAll(g.drain());
                return got.stream().anyMatch(e -> "System.gc()".equals(((Map<?, ?>) e).get("cause")));
            }, 10_000, System::gc);
            Map<?, ?> e = (Map<?, ?>) got.stream().filter(x -> "System.gc()".equals(((Map<?, ?>) x).get("cause"))).findFirst().orElseThrow();
            assertNotNull(e.get("name"));
            assertTrue(e.get("durationMs") instanceof Long, String.valueOf(e));
            assertTrue(e.get("before") instanceof Long && e.get("after") instanceof Long, String.valueOf(e));
        } finally {
            g.close(self, "gc-test");
        }
    }

    @Test
    void gcEventParsingRefusesWhatIsNotAGcNotification() throws Exception {
        CompositeType t = new CompositeType("x", "x", new String[] {"gcName"}, new String[] {"x"},
                new OpenType<?>[] {SimpleType.STRING});
        assertNull(GcEvents.parse(new CompositeDataSupport(t, new String[] {"gcName"}, new Object[] {"G1"})));
        CompositeType t2 = new CompositeType("y", "y", new String[] {"gcName", "gcAction", "gcInfo"}, new String[] {"a", "b", "c"},
                new OpenType<?>[] {SimpleType.STRING, SimpleType.STRING, SimpleType.LONG});
        Map<String, Object> m = GcEvents.parse(new CompositeDataSupport(t2, new String[] {"gcName", "gcAction", "gcInfo"},
                new Object[] {"ZGC Cycles", "end of GC cycle", 5L}));
        assertNotNull(m);
        assertNull(m.get("durationMs"));
        assertEquals(false, m.get("pause"), "a concurrent cycle is not a pause");
    }

    @Test
    void liveStreamSamplesCarryGcEvents() throws Exception {
        HttpResponse<InputStream> r = open("/api/vms/self/stream?interval=500");
        assertEquals(200, r.statusCode());
        BufferedReader in = new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8));
        try {
            readUntil(in, "\"gcEvents\":[", 5000);
            System.gc();
            readUntil(in, "\"cause\":\"System.gc()\"", 10_000);
        } finally {
            r.body().close();
        }
    }

    // ---- watched attributes -------------------------------------------------------------------------------------

    @Test
    void valuesReadNumbersOnly() throws Exception {
        String q = "[{\"name\":\"java.lang:type=Memory\",\"attribute\":\"HeapMemoryUsage\",\"key\":\"used\"},"
                + "{\"name\":\"jcw.test:type=Ping\",\"attribute\":\"Counter\"},"
                + "{\"name\":\"jcw.test:type=Ping\",\"attribute\":\"Label\"},"
                + "{\"name\":\"jcw.test:type=Ping\",\"attribute\":\"Nope\"},"
                + "{\"name\":\"jcw.test:type=Gone\",\"attribute\":\"X\"}]";
        HttpResponse<String> r = get("/api/vms/self/values?q=" + enc(q));
        assertEquals(200, r.statusCode(), r.body());
        Map<?, ?> body = (Map<?, ?>) Json.parse(r.body());
        List<?> v = (List<?>) body.get("values");
        assertTrue(((Number) ((Map<?, ?>) v.get(0)).get("value")).longValue() > 0);
        assertEquals(42, ((Number) ((Map<?, ?>) v.get(1)).get("value")).intValue());
        assertEquals("not a number", ((Map<?, ?>) v.get(2)).get("error"));
        assertNotNull(((Map<?, ?>) v.get(3)).get("error"));
        assertEquals("no such MBean", ((Map<?, ?>) v.get(4)).get("error"));
    }

    @Test
    void valuesQueryIsValidated() throws Exception {
        assertEquals(400, get("/api/vms/self/values").statusCode());
        assertEquals(400, get("/api/vms/self/values?q=" + enc("{}")).statusCode());
        assertEquals(400, get("/api/vms/self/values?q=" + enc("[]")).statusCode());
        assertEquals(400, get("/api/vms/self/values?q=" + enc("[{\"name\":\"java.lang:*\",\"attribute\":\"X\"}]")).statusCode());
        assertEquals(400, get("/api/vms/self/values?q=" + enc("[{\"name\":\"java.lang:type=Memory\"}]")).statusCode());
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i <= Watch.MAX_ITEMS; i++) {
            many.append(i == 0 ? "" : ",").append("{\"name\":\"java.lang:type=Memory\",\"attribute\":\"A").append(i).append("\"}");
        }
        assertEquals(400, get("/api/vms/self/values?q=" + enc(many + "]")).statusCode());
        assertThrows(IllegalArgumentException.class, () -> Watch.parse("[{\"name\":\"a:b=c\",\"attribute\":\"\"}]"));
    }

    // ---- All JVMs ---------------------------------------------------------------------------------------------

    @Test
    void dashboardReadsThisJvmAndReportsADeadTargetQuickly() throws Exception {
        server.stop();
        targets.close();
        Dashboard.timeoutMs = 3_000;
        start("--target", "dead=service:jmx:rmi:///jndi/rmi://127.0.0.1:1/jmxrmi");
        long t0 = System.nanoTime();
        HttpResponse<String> r = get("/api/dashboard");
        assertTrue(System.nanoTime() - t0 < 15_000_000_000L, "a dead target must not hold the page");
        assertEquals(200, r.statusCode(), r.body());
        List<?> vms = (List<?>) ((Map<?, ?>) Json.parse(r.body())).get("vms");
        Map<?, ?> self = (Map<?, ?>) vms.get(0);
        assertEquals("self", self.get("id"));
        assertEquals("up", self.get("state"), String.valueOf(self));
        assertTrue(((Number) self.get("heapUsed")).longValue() > 0);
        assertTrue(((Number) self.get("threads")).intValue() > 0);
        Map<?, ?> dead = (Map<?, ?>) vms.get(1);
        assertEquals("t0", dead.get("id"));
        assertEquals("down", dead.get("state"));
        assertNotNull(dead.get("error"));
        assertEquals(401, http.send(HttpRequest.newBuilder(URI.create(base + "/api/dashboard")).build(), BodyHandlers.ofString())
                .statusCode());
    }

    // ---- snapshot -----------------------------------------------------------------------------------------------

    @Test
    void snapshotIsAnAttachmentWithoutSecrets() throws Exception {
        System.setProperty("jcw.test.db.password", "hunter2-in-a-property");
        System.setProperty("jcw.test.url", "jdbc:postgresql://app:hunter3-in-a-url@db/x");
        try {
            HttpResponse<String> r = get("/api/vms/self/snapshot");
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(r.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment; filename=\"jvm-self-"));
            String b = r.body();
            assertFalse(b.contains("hunter2-in-a-property"), "secret property value leaked");
            assertFalse(b.contains("hunter3-in-a-url"), "URL password leaked");
            assertTrue(b.contains(Snapshot.REDACTED));
            Map<?, ?> m = (Map<?, ?>) Json.parse(b);
            assertEquals(Snapshot.FORMAT, m.get("format"));
            assertTrue(((String) m.get("threadDump")).contains("java.lang.Thread.State"));
            assertTrue(((Map<?, ?>) m.get("diagnosticCommands")).get("VM.flags") instanceof String);
            assertTrue(((Map<?, ?>) m.get("summary")).get("systemProperties") instanceof Map<?, ?>);
        } finally {
            System.clearProperty("jcw.test.db.password");
            System.clearProperty("jcw.test.url");
        }
    }

    @Test
    void snapshotIsNotTakenForAnotherSite() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/self/snapshot"))
                .header("Authorization", "Bearer " + TOKEN).header("Sec-Fetch-Site", "cross-site").build(), BodyHandlers.ofString());
        assertEquals(403, r.statusCode());
    }

    @Test
    void redactionReplacesSecretLookingValues() {
        assertEquals("-Djavax.net.ssl.keyStorePassword=(redacted)", Snapshot.redactArgument("-Djavax.net.ssl.keyStorePassword=changeit"));
        assertEquals("-Dapp.api_key=(redacted)", Snapshot.redactArgument("-Dapp.api_key=abc"));
        assertEquals("-Xmx1g", Snapshot.redactArgument("-Xmx1g"));
        assertEquals("-Dcom.sun.management.jmxremote.authenticate=false",
                Snapshot.redactArgument("-Dcom.sun.management.jmxremote.authenticate=false"));
        assertEquals("-Dhttp.session.id=(redacted)", Snapshot.redactArgument("-Dhttp.session.id=abc"));
        // the whole value of a secret option, whatever it holds
        assertEquals("-Ddb.password=(redacted)", Snapshot.redactArgument("-Ddb.password=abc,def;ghi"));
        assertEquals("--db.pw=(redacted)", Snapshot.redactArgument("--db.pw=x y"));
        assertEquals("-Dapp.bearer=(redacted)", Snapshot.redactArgument("-Dapp.bearer=xyz"));
        assertEquals("-Durl=https://u:(redacted)@h/x", Snapshot.redactArgument("-Durl=https://u:p/a@b@h/x"));
        assertEquals("-Durl=jdbc:oracle:thin:scott/(redacted)@db:1521/x", Snapshot.redactArgument("-Durl=jdbc:oracle:thin:scott/tiger@db:1521/x"));
        assertEquals("-Dhome=/opt/app", Snapshot.redactArgument("-Dhome=/opt/app"));
        assertEquals("-Dfile.encoding=UTF-8", Snapshot.redactArgument("-Dfile.encoding=UTF-8"));
        assertEquals("-javaagent:/a.jar=host=x,token=(redacted)", Snapshot.redactArgument("-javaagent:/a.jar=host=x,token=s3cr3t"));
        assertEquals("--db.url=https://u:(redacted)@h/x", Snapshot.redactArgument("--db.url=https://u:pw@h/x"));
        Map<String, String> p = Snapshot.redactProperties(Map.of("sun.java.command", "com.acme.Main --password hunter2",
                "my.secret", "x", "java.version", "25"));
        assertEquals("com.acme.Main (redacted)", p.get("sun.java.command"));
        assertEquals(Snapshot.REDACTED, p.get("my.secret"));
        assertEquals("25", p.get("java.version"));
    }

    // ---- hot threads --------------------------------------------------------------------------------------------

    @Test
    void compareAnalysisGivesElapsedTimeAndTheHotThreadsStack() {
        ThreadCompare.Snap a = new ThreadCompare.Snap(1, "hot", "RUNNABLE", 100L, List.of("a.B.c(B.java:1)", "a.B.d(B.java:2)"), null, null);
        ThreadCompare.Snap b = new ThreadCompare.Snap(1, "hot", "RUNNABLE", 1100L, List.of("a.B.c(B.java:1)", "a.B.d(B.java:2)"), null, null);
        Map<String, Object> an = ThreadCompare.analyze(List.of(new ThreadCompare.Sample(1000, List.of(a), false),
                new ThreadCompare.Sample(3000, List.of(b), false)));
        assertEquals(2000L, an.get("elapsedMs"));
        Map<?, ?> hot = (Map<?, ?>) ((List<?>) an.get("hot")).get(0);
        assertEquals(1000L, hot.get("cpuMs"));
        assertEquals(2, ((List<?>) hot.get("frames")).size());
    }
}
