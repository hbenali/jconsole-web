package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.management.Attribute;
import javax.management.AttributeList;
import javax.management.DynamicMBean;
import javax.management.MBeanException;
import javax.management.MBeanInfo;
import javax.management.MBeanServer;
import javax.management.MBeanServerFactory;
import javax.management.ObjectName;
import javax.management.StandardMBean;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXConnectorServerFactory;
import javax.management.remote.JMXServiceURL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * GET /metrics (Prometheus text format): who may read it, what it says, and how a hostile or hanging JVM is bounded.
 * Remote JVMs are MBean servers in this JVM served over real RMI as --target.
 */
class PrometheusTest {
    private static final String TOKEN = "ui-token-0123456789abcdef";
    private static final String MTOKEN = "metrics-token-0123456789abcdef";

    enum Mode { REAL, HANG, SLOW }

    static volatile Mode mode = Mode.REAL;
    static volatile CountDownLatch release = new CountDownLatch(1);
    /** Calls of getAttribute(java.lang:type=Memory, HeapMemoryUsage) on the hostile JVM: one per collection of it. */
    static final AtomicInteger heapReads = new AtomicInteger();

    /** java.lang:type=Memory that forwards to the real one, but counts, hangs or is slow as {@link #mode} says. */
    static final class Gate implements DynamicMBean {
        private final MBeanServer real = ManagementFactory.getPlatformMBeanServer();
        private final ObjectName name;

        Gate(ObjectName name) {
            this.name = name;
        }

        @Override
        public Object getAttribute(String a) throws MBeanException {
            if (a.equals("HeapMemoryUsage")) {
                heapReads.incrementAndGet();
                try {
                    if (mode == Mode.HANG) {
                        release.await(60, TimeUnit.SECONDS); // a JVM that stopped answering
                    } else if (mode == Mode.SLOW) {
                        Thread.sleep(700);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                return real.getAttribute(name, a);
            } catch (Exception e) {
                throw new MBeanException(e);
            }
        }

        @Override
        public void setAttribute(Attribute a) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AttributeList getAttributes(String[] names) {
            AttributeList l = new AttributeList();
            for (String n : names) {
                try {
                    l.add(new Attribute(n, getAttribute(n)));
                } catch (MBeanException e) {
                    // left out, as a real MBean server does
                }
            }
            return l;
        }

        @Override
        public AttributeList setAttributes(AttributeList l) {
            return new AttributeList();
        }

        @Override
        public Object invoke(String op, Object[] params, String[] sig) throws MBeanException {
            try {
                return real.invoke(name, op, params, sig);
            } catch (Exception e) {
                throw new MBeanException(e);
            }
        }

        @Override
        public MBeanInfo getMBeanInfo() {
            try {
                return real.getMBeanInfo(name);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private WebServer server;
    private Targets targets;
    private String base;
    private final List<AutoCloseable> closers = new ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    @TempDir Path tmp;

    /** A JMX server over RMI with the gate MBean plus the given extra pools ("" = none), as NAME=URL. */
    private String hostileTarget(String targetName, List<String> poolNames, List<String> gcNames) throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        Registry registry = LocateRegistry.createRegistry(port);
        closers.add(() -> java.rmi.server.UnicastRemoteObject.unexportObject(registry, true));
        MBeanServer mbs = MBeanServerFactory.newMBeanServer();
        ObjectName mem = new ObjectName(ManagementFactory.MEMORY_MXBEAN_NAME);
        mbs.registerMBean(new Gate(mem), mem);
        MemoryPoolMXBean pool = ManagementFactory.getMemoryPoolMXBeans().get(0);
        for (String p : poolNames) {
            mbs.registerMBean(new StandardMBean(delegate(MemoryPoolMXBean.class, pool), MemoryPoolMXBean.class, true),
                    new ObjectName("java.lang:type=MemoryPool,name=" + ObjectName.quote(p)));
        }
        java.lang.management.GarbageCollectorMXBean gc = ManagementFactory.getGarbageCollectorMXBeans().get(0);
        for (String g : gcNames) {
            mbs.registerMBean(new StandardMBean(delegate(java.lang.management.GarbageCollectorMXBean.class, gc),
                    java.lang.management.GarbageCollectorMXBean.class, true),
                    new ObjectName("java.lang:type=GarbageCollector,name=" + ObjectName.quote(g)));
        }
        String url = "service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi";
        JMXConnectorServer cs = JMXConnectorServerFactory.newJMXConnectorServer(new JMXServiceURL(url), new HashMap<>(), mbs);
        cs.start();
        closers.add(() -> {
            if (cs.isActive()) {
                cs.stop();
            }
        });
        return targetName + "=" + url;
    }

    /** A new object per registration (an MXBean object can be registered only once per MBean server). */
    private static <T> T delegate(Class<T> type, T real) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, m, args) -> m.invoke(real, args)));
    }

    private static String deadTarget(String name) throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort(); // closed again: nothing listens there
        }
        return name + "=service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi";
    }

    private void start(Map<String, String> env, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("-p", "0", "--no-local"));
        if (!List.of(args).contains("--auth")) {
            a.addAll(List.of("--auth", "token", "--token", TOKEN));
        }
        a.addAll(List.of(args));
        Config cfg = Config.parse(a.toArray(new String[0]), env);
        cfg.validate();
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    private void start(String... args) throws Exception {
        start(Map.of("JCONSOLE_WEB_METRICS_TOKEN", MTOKEN), args);
    }

    @AfterEach
    void stop() throws Exception {
        mode = Mode.REAL;
        release.countDown();
        release = new CountDownLatch(1);
        heapReads.set(0);
        Prometheus.timeoutMs = Prometheus.TIMEOUT_MS;
        Prometheus.cacheMs = Prometheus.CACHE_MS;
        Prometheus.maxSeries = Prometheus.MAX_SERIES;
        Audit.sink(null);
        if (server != null) {
            server.stop();
            targets.close();
        }
        for (int i = closers.size() - 1; i >= 0; i--) {
            closers.get(i).close();
        }
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.GET().build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> scrape() throws Exception {
        HttpResponse<String> r = get("/metrics", "Authorization", "Bearer " + MTOKEN);
        assertEquals(200, r.statusCode(), r.body());
        return r;
    }

    // ---- a strict parser of the text exposition format 0.0.4 -------------------------------------------------------

    record Sample(String name, Map<String, String> labels, double value) {
        String label(String k) {
            return labels.get(k);
        }
    }

    /**
     * Parses and checks: every sample's family has one TYPE (and at most one HELP) before its first sample, all lines
     * of a family are together, label values use only the escapes \\ \" \n, no series appears twice.
     */
    static List<Sample> parse(String text) {
        assertTrue(text.isEmpty() || text.endsWith("\n"), "ends with a newline");
        Map<String, String> types = new HashMap<>();
        Set<String> helped = new HashSet<>();
        Set<String> closed = new HashSet<>();
        Set<String> sampled = new HashSet<>();
        Set<String> series = new HashSet<>();
        String current = null;
        List<Sample> out = new ArrayList<>();
        String[] lines = text.split("\n", -1);
        for (int ln = 0; ln < lines.length - 1; ln++) {
            String line = lines[ln];
            assertFalse(line.isEmpty(), "blank line " + ln);
            String fam;
            if (line.startsWith("# HELP ") || line.startsWith("# TYPE ")) {
                String[] p = line.substring(7).split(" ", 2);
                fam = p[0];
                assertTrue(fam.matches("[a-zA-Z_:][a-zA-Z0-9_:]*"), line);
                assertFalse(sampled.contains(fam), "HELP/TYPE after samples: " + line);
                if (line.startsWith("# HELP ")) {
                    assertTrue(helped.add(fam), "second HELP: " + line);
                } else {
                    assertTrue(p.length == 2 && p[1].matches("gauge|counter|summary|untyped|histogram"), line);
                    assertTrue(types.put(fam, p[1]) == null, "second TYPE: " + line);
                }
            } else if (line.startsWith("#")) {
                fail("unexpected comment: " + line);
                return out;
            } else {
                Sample s = sample(line);
                fam = types.containsKey(s.name) ? s.name : null;
                for (String suffix : List.of("_count", "_sum")) {
                    String b = s.name.endsWith(suffix) ? s.name.substring(0, s.name.length() - suffix.length()) : null;
                    if (fam == null && b != null && "summary".equals(types.get(b))) {
                        fam = b;
                    }
                }
                assertNotNull(fam, "sample without TYPE: " + line);
                sampled.add(fam);
                assertTrue(series.add(s.name + new TreeMap<>(s.labels)), "duplicate series: " + line);
                out.add(s);
            }
            if (!fam.equals(current)) {
                assertFalse(closed.contains(fam), "family " + fam + " is split: " + line);
                if (current != null) {
                    closed.add(current);
                }
                current = fam;
            }
        }
        return out;
    }

    private static Sample sample(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) != '{' && line.charAt(i) != ' ') {
            i++;
        }
        String name = line.substring(0, i);
        assertTrue(name.matches("[a-zA-Z_:][a-zA-Z0-9_:]*"), "metric name: " + line);
        Map<String, String> labels = new LinkedHashMap<>();
        if (i < line.length() && line.charAt(i) == '{') {
            i++;
            while (line.charAt(i) != '}') {
                int eq = line.indexOf('=', i);
                String ln = line.substring(i, eq);
                assertTrue(ln.matches("[a-zA-Z_][a-zA-Z0-9_]*"), "label name: " + line);
                assertEquals('"', line.charAt(eq + 1), line);
                StringBuilder v = new StringBuilder();
                int j = eq + 2;
                for (;; j++) {
                    char c = line.charAt(j);
                    if (c == '"') {
                        break;
                    }
                    if (c == '\\') {
                        char e = line.charAt(++j);
                        switch (e) {
                            case '\\' -> v.append('\\');
                            case '"' -> v.append('"');
                            case 'n' -> v.append('\n');
                            default -> fail("bad escape \\" + e + ": " + line);
                        }
                    } else {
                        assertTrue(c >= 0x20 && c != 0x7f, "control character in a label value: " + line);
                        v.append(c);
                    }
                }
                assertTrue(labels.put(ln, v.toString()) == null, "label twice: " + line);
                i = j + 1;
                if (line.charAt(i) == ',') {
                    i++;
                    assertTrue(line.charAt(i) != '}', "trailing comma: " + line);
                }
            }
            i++;
        }
        assertEquals(' ', line.charAt(i), line);
        String value = line.substring(i + 1);
        assertTrue(value.matches("-?[0-9]+(\\.[0-9]+)?([eE][-+]?[0-9]+)?"), "value: " + line);
        return new Sample(name, labels, Double.parseDouble(value));
    }

    private static List<Sample> of(List<Sample> all, String name, String target) {
        return all.stream().filter(s -> s.name.equals(name) && target.equals(s.label("target"))).toList();
    }

    private static double up(List<Sample> all, String target) {
        List<Sample> u = of(all, "jvm_up", target);
        assertEquals(1, u.size(), "one jvm_up for " + target);
        return u.get(0).value;
    }

    // ---- tests --------------------------------------------------------------------------------------------------------

    @Test
    void offUnlessAMetricsTokenIsConfiguredAndThenLooksLikeAnyUnknownPath() throws Exception {
        start(Map.of());
        HttpResponse<String> m = get("/metrics", "Authorization", "Bearer " + MTOKEN);
        HttpResponse<String> none = get("/no-such-thing");
        assertEquals(404, m.statusCode());
        assertEquals(none.body(), m.body());
        HttpResponse<String> post = http.send(HttpRequest.newBuilder(URI.create(base + "/metrics"))
                .POST(BodyPublishers.ofString("")).build(), BodyHandlers.ofString());
        HttpResponse<String> postNone = http.send(HttpRequest.newBuilder(URI.create(base + "/no-such-thing"))
                .POST(BodyPublishers.ofString("")).build(), BodyHandlers.ofString());
        assertEquals(postNone.statusCode(), post.statusCode());
    }

    @Test
    void onlyTheMetricsBearerTokenIsAccepted() throws Exception {
        start();
        assertEquals(401, get("/metrics").statusCode());
        assertEquals(401, get("/metrics", "Authorization", "Bearer wrong-token-0123456789").statusCode());
        assertEquals(401, get("/metrics", "Authorization", "Bearer " + TOKEN).statusCode(), "the UI token is not enough");
        assertEquals(401, get("/metrics", "Authorization", "bearer").statusCode());
        // a signed-in browser session does not open it either (so a page cannot be tricked into reading it)
        HttpResponse<String> login = http.send(HttpRequest.newBuilder(URI.create(base + "/login"))
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString("{\"token\":\"" + TOKEN + "\"}"))
                .build(), BodyHandlers.ofString());
        assertEquals(200, login.statusCode());
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
        assertEquals(200, get("/api/vms", "Cookie", cookie).statusCode());
        assertEquals(401, get("/metrics", "Cookie", cookie).statusCode());
        String basic = "Basic " + Base64.getEncoder().encodeToString(("x:" + MTOKEN).getBytes(StandardCharsets.UTF_8));
        assertEquals(401, get("/metrics", "Authorization", basic).statusCode());
        HttpResponse<String> ok = scrape();
        assertEquals("text/plain; version=0.0.4; charset=utf-8", ok.headers().firstValue("Content-Type").orElse(""));
        HttpResponse<String> post = http.send(HttpRequest.newBuilder(URI.create(base + "/metrics"))
                .header("Authorization", "Bearer " + MTOKEN).POST(BodyPublishers.ofString("")).build(), BodyHandlers.ofString());
        assertEquals(405, post.statusCode());
        HttpResponse<String> head = http.send(HttpRequest.newBuilder(URI.create(base + "/metrics"))
                .header("Authorization", "Bearer " + MTOKEN).method("HEAD", BodyPublishers.noBody()).build(), BodyHandlers.ofString());
        assertEquals(200, head.statusCode());
        assertEquals("", head.body());
    }

    @Test
    void basicModeCredentialsDoNotOpenMetrics() throws Exception {
        Path users = tmp.resolve("users");
        Files.writeString(users, "alice:" + Passwords.hash("alice-password".toCharArray()) + ":admin\n");
        start("--auth", "basic", "--users-file", users.toString());
        String basic = "Basic " + Base64.getEncoder().encodeToString("alice:alice-password".getBytes(StandardCharsets.UTF_8));
        assertEquals(200, get("/api/vms", "Authorization", basic).statusCode());
        assertEquals(401, get("/metrics", "Authorization", basic).statusCode());
        assertEquals(200, scrape().statusCode(), "the metrics token works in every mode");
    }

    @Test
    void wrongTokensAreThrottledPerAddressAndAudited() throws Exception {
        List<String> audit = new CopyOnWriteArrayList<>();
        Audit.sink(audit::add);
        start();
        for (int i = 0; i < 10; i++) {
            assertEquals(401, get("/metrics", "Authorization", "Bearer guess-" + i + "-0123456789").statusCode());
        }
        HttpResponse<String> blocked = get("/metrics", "Authorization", "Bearer " + MTOKEN);
        assertEquals(429, blocked.statusCode(), "even the right token waits once the address is blocked");
        assertEquals("60", blocked.headers().firstValue("Retry-After").orElse(""));
        assertEquals(10, audit.stream().filter(l -> l.contains("event=login-failed") && l.contains("mode=metrics")).count(),
                String.join("\n", audit));
        assertFalse(String.join("\n", audit).contains("guess-"), "never log a candidate token");
    }

    @Test
    void successfulScrapesAreNotAudited() throws Exception {
        List<String> audit = new CopyOnWriteArrayList<>();
        Audit.sink(audit::add);
        start();
        scrape();
        scrape();
        assertEquals(List.of(), audit);
    }

    @Test
    void selfMetricsInValidExpositionFormat() throws Exception {
        start();
        String body = scrape().body();
        List<Sample> all = parse(body);
        assertEquals(1.0, up(all, "self"));
        List<Sample> used = of(all, "jvm_memory_used_bytes", "self");
        assertEquals(Set.of("heap", "nonheap"), new HashSet<>(used.stream().map(s -> s.label("area")).toList()));
        assertTrue(used.stream().allMatch(s -> s.value > 0));
        assertEquals(2, of(all, "jvm_memory_committed_bytes", "self").size());
        assertFalse(of(all, "jvm_memory_pool_used_bytes", "self").isEmpty());
        for (String g : List.of("jvm_threads_current", "jvm_threads_daemon", "jvm_threads_peak", "jvm_threads_deadlocked",
                "jvm_classes_loaded", "jvm_classes_unloaded_total", "jvm_uptime_seconds", "jcw_scrape_duration_seconds")) {
            assertEquals(1, of(all, g, "self").size(), g + "\n" + body);
        }
        assertTrue(of(all, "jvm_threads_current", "self").get(0).value >= 1);
        assertEquals(0.0, of(all, "jvm_threads_deadlocked", "self").get(0).value);
        assertTrue(of(all, "jvm_classes_loaded", "self").get(0).value > 100);
        assertFalse(of(all, "jvm_gc_collection_seconds_count", "self").isEmpty());
        assertEquals(of(all, "jvm_gc_collection_seconds_count", "self").size(), of(all, "jvm_gc_collection_seconds_sum", "self").size());
        assertTrue(body.contains("# TYPE jvm_gc_collection_seconds summary\n"), body);
        assertTrue(body.contains("# TYPE jvm_classes_unloaded_total counter\n"), body);
        assertTrue(body.contains("# TYPE jvm_up gauge\n"), body);
        for (Sample s : of(all, "process_cpu_usage", "self")) {
            assertTrue(s.value >= 0 && s.value <= 1, "cpu " + s.value);
        }
        for (Sample s : all) {
            assertNotNull(s.label("target"), "every series names its target: " + s);
        }
    }

    @Test
    void noSelfLeavesItsOwnJvmOut() throws Exception {
        start("--no-self");
        List<Sample> all = parse(scrape().body());
        assertTrue(all.stream().noneMatch(s -> "self".equals(s.label("target"))), all.toString());
    }

    @Test
    void aDeadTargetIsDownWhileSelfStaysUp() throws Exception {
        // two targets with one name still give distinct series
        start("--target", deadTarget("dead"), "--target", deadTarget("dead"));
        List<Sample> all = parse(scrape().body());
        assertEquals(1.0, up(all, "self"));
        assertEquals(0.0, up(all, "dead"));
        List<Sample> ups = all.stream().filter(s -> s.name.equals("jvm_up")).toList();
        assertEquals(3, ups.size(), ups.toString());
        for (Sample s : all) {
            if (!s.label("target").equals("self")) {
                assertEquals("jvm_up", s.name, "a down target has no other series: " + s);
                assertEquals(0.0, s.value);
            }
        }
    }

    @Test
    void aHangingTargetIsCutOffDroppedAndNotCalledAgainWhileStuck() throws Exception {
        Prometheus.timeoutMs = 1500;
        start("--target", hostileTarget("hang", List.of(), List.of()));
        mode = Mode.HANG;
        long t0 = System.nanoTime();
        List<Sample> all = parse(scrape().body());
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertTrue(ms < 6000, "took " + ms + " ms");
        assertEquals(1.0, up(all, "self"));
        assertEquals(0.0, up(all, "hang"));
        assertTrue(all.stream().filter(s -> s.label("target").equals("hang")).count() == 1, all.toString());
        assertFalse(targets.isOpen("t0"), "the stuck connection is dropped");
        assertEquals(1, heapReads.get());
        // the stuck call still holds a thread: later scrapes do not pile up more calls to that JVM
        Prometheus.cacheMs = 0;
        for (int i = 0; i < 3; i++) {
            assertEquals(0.0, up(parse(scrape().body()), "hang"));
        }
        assertEquals(1, heapReads.get(), "one stuck call per target at most");
        // once it answers again, it is scraped again
        release.countDown();
        long until = System.currentTimeMillis() + 15_000;
        double u = 0;
        while (u != 1.0 && System.currentTimeMillis() < until) {
            Thread.sleep(200);
            mode = Mode.REAL;
            u = up(parse(scrape().body()), "hang");
        }
        assertEquals(1.0, u);
    }

    @Test
    void scrapesWithinTheCacheWindowAskTheJvmsOnce() throws Exception {
        start("--target", hostileTarget("app", List.of(), List.of()));
        String a = scrape().body();
        int reads = heapReads.get();
        assertEquals(1, reads);
        String b = scrape().body();
        assertEquals(a, b);
        assertEquals(reads, heapReads.get(), "served from the cache");
        assertEquals(1.0, up(parse(a), "app"));
        Prometheus.cacheMs = 0;
        scrape();
        assertEquals(reads + 1, heapReads.get(), "a scrape after the window asks again");
    }

    @Test
    void concurrentScrapesShareOneCollection() throws Exception {
        start("--target", hostileTarget("slow", List.of(), List.of()));
        mode = Mode.SLOW;
        List<CompletableFuture<HttpResponse<String>>> fs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            fs.add(http.sendAsync(HttpRequest.newBuilder(URI.create(base + "/metrics"))
                    .header("Authorization", "Bearer " + MTOKEN).build(), BodyHandlers.ofString()));
        }
        Set<String> bodies = new HashSet<>();
        for (CompletableFuture<HttpResponse<String>> f : fs) {
            HttpResponse<String> r = f.get(30, TimeUnit.SECONDS);
            assertEquals(200, r.statusCode());
            bodies.add(r.body());
        }
        assertEquals(1, heapReads.get(), "one collection for all concurrent scrapes");
        assertEquals(1, bodies.size());
    }

    @Test
    void hostileNamesAreEscapedShortenedAndCapped() throws Exception {
        List<String> pools = new ArrayList<>(List.of("quo\"te", "back\\slash", "new\nline", "cr\rtab\t", "x".repeat(500),
                "x".repeat(500) + "y"));
        for (int i = 0; i < 100; i++) {
            pools.add(String.format("zz%03d", i)); // sorted after the hostile names above
        }
        start("--target", hostileTarget("evil \"one\"\n", pools, List.of("g\"c\n1", "g\"c\n2")));
        String body = scrape().body();
        List<Sample> all = parse(body); // fails on a raw newline, a bad escape or a duplicate series
        String target = "evil \"one\"\n";
        assertEquals(1.0, up(all, target));
        assertTrue(body.contains("target=\"evil \\\"one\\\"\\n\""), body);
        List<Sample> ps = of(all, "jvm_memory_pool_used_bytes", target);
        assertTrue(ps.size() <= Prometheus.MAX_NAMES, "pools capped: " + ps.size());
        assertTrue(ps.size() >= 32, "but not all dropped: " + ps.size());
        Set<String> names = new HashSet<>(ps.stream().map(s -> s.label("pool")).toList());
        assertTrue(names.contains("quo\"te"), names.toString());
        assertTrue(names.contains("back\\slash"), names.toString());
        assertTrue(names.contains("new\nline"), names.toString());
        assertTrue(body.contains("pool=\"quo\\\"te\""), body);
        assertTrue(body.contains("pool=\"new\\nline\""), body);
        for (String n : names) {
            assertTrue(n.length() <= Prometheus.MAX_LABEL, "label shortened: " + n.length());
        }
        Set<String> gcs = new HashSet<>(of(all, "jvm_gc_collection_seconds_count", target).stream().map(s -> s.label("gc")).toList());
        assertEquals(Set.of("g\"c\n1", "g\"c\n2"), gcs);
    }

    @Test
    void theTotalNumberOfSeriesIsCapped() throws Exception {
        List<String> pools = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            pools.add("pool-" + i);
        }
        start("--target", hostileTarget("big", pools, List.of()));
        Prometheus.maxSeries = 50; // self fits, the big target does not
        List<Sample> all = parse(scrape().body());
        assertTrue(all.size() <= 50, "series: " + all.size());
        assertEquals(1.0, up(all, "self"));
        assertEquals(0.0, up(all, "big"));
        assertEquals(1, all.stream().filter(s -> s.label("target").equals("big")).count());
    }
}
