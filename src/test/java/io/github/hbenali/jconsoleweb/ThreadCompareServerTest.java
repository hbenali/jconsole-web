package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** GET /api/vms/{id}/threads/samples against the server's own JVM, with threads that spin, block and wait. */
class ThreadCompareServerTest {
    private static final String TOKEN = "thread-compare-test-token-0123";
    private static final Object LOCK = new Object();
    private static volatile boolean running = true;
    private static volatile long spins;

    private WebServer server;
    private Targets targets;
    private String base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<Thread> threads = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Config cfg = Config.parse(new String[] {"-p", "0", "--token", TOKEN, "--no-local"}, Map.of());
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void tearDown() throws Exception {
        running = false;
        release.countDown();
        for (Thread t : threads) {
            t.join(5000);
        }
        running = true;
        ThreadCompare.maxThreads = ThreadCompare.MAX_THREADS;
        server.stop();
        targets.close();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + TOKEN)
                .timeout(Duration.ofSeconds(40)).build(), BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> getAsync(String path) {
        return http.sendAsync(HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + TOKEN)
                .build(), BodyHandlers.ofString());
    }

    private void thread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
        threads.add(t);
    }

    private static void spin() {
        while (running) { spins++; } // one line: the top frame is the same wherever the sample hits it
    }

    private void await() {
        try {
            release.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void deep(int n) {
        if (n > 0) {
            deep(n - 1);
        } else {
            await();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object o) {
        return (List<Map<String, Object>>) o;
    }

    private static List<String> names(Map<?, ?> analysis, String key) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> m : list(analysis.get(key))) {
            out.add((String) m.get("name"));
        }
        return out;
    }

    @Test
    void parametersOutOfRangeAreRefused() throws Exception {
        for (String q : new String[] {"count=1", "count=6", "count=x", "count=", "intervalMs=499", "intervalMs=5001",
                "intervalMs=-1", "intervalMs=1e3", "count=3&intervalMs=99999999999"}) {
            HttpResponse<String> r = get("/api/vms/self/threads/samples?" + q);
            assertEquals(400, r.statusCode(), q + ": " + r.body());
        }
    }

    @Test
    void aSpinningThreadIsStuckAndHotAndABlockedOneIsBlocked() throws Exception {
        thread("tdc-spinner", ThreadCompareServerTest::spin);
        thread("tdc-holder", () -> {
            synchronized (LOCK) {
                await();
            }
        });
        Thread.sleep(200);
        thread("tdc-blocked", () -> {
            synchronized (LOCK) {
                spins++;
            }
        });
        Thread.sleep(200);
        long t0 = System.nanoTime();
        HttpResponse<String> r = get("/api/vms/self/threads/samples?count=3&intervalMs=500");
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(took >= 1000, "two intervals of 500 ms, took " + took);
        Map<?, ?> body = (Map<?, ?>) Json.parse(r.body());
        List<Map<String, Object>> samples = list(body.get("samples"));
        assertEquals(3, samples.size());
        long a = ((Number) samples.get(0).get("at")).longValue();
        long b = ((Number) samples.get(2).get("at")).longValue();
        assertTrue(b - a >= 900, "samples are spread out: " + (b - a));
        Map<?, ?> analysis = (Map<?, ?>) body.get("analysis");
        assertTrue(names(analysis, "stuck").contains("tdc-spinner"), r.body());
        assertTrue(names(analysis, "stuck").contains("tdc-blocked"), "BLOCKED on the same frame");
        assertTrue(names(analysis, "hot").contains("tdc-spinner"), "the spinner burns CPU");
        assertTrue(names(analysis, "blocked").contains("tdc-blocked"));
        assertTrue(!names(analysis, "stuck").contains("tdc-holder"), "WAITING is not stuck");
        Map<String, Object> spinner = list(analysis.get("stuck")).stream().filter(m -> m.get("name").equals("tdc-spinner"))
                .findFirst().orElseThrow();
        assertTrue(((String) spinner.get("frame")).contains("ThreadCompareServerTest.spin"), spinner.toString());
        Map<String, Object> blocked = list(analysis.get("blocked")).stream().filter(m -> m.get("name").equals("tdc-blocked"))
                .findFirst().orElseThrow();
        assertEquals("tdc-holder", blocked.get("lockOwner"));
        List<Map<String, Object>> hot = list(analysis.get("hot"));
        for (int i = 1; i < hot.size(); i++) {
            assertTrue(((Number) hot.get(i - 1).get("cpuMs")).longValue() >= ((Number) hot.get(i).get("cpuMs")).longValue());
        }
        // other jmx-call threads (idle, or left by earlier tests) may show; the one taking the sample may not
        for (Map<String, Object> th : list(samples.get(0).get("threads"))) {
            for (Object frame : (List<?>) th.get("frames")) {
                assertTrue(!String.valueOf(frame).contains("ThreadCompare.sample"), "the sampling thread itself is left out: " + th);
            }
        }
    }

    @Test
    void stacksAndThreadCountsAreCapped() throws Exception {
        thread("tdc-deep", () -> deep(100));
        Thread.sleep(200);
        HttpResponse<String> r = get("/api/vms/self/threads/samples?count=2&intervalMs=500");
        assertEquals(200, r.statusCode(), r.body());
        boolean seen = false;
        for (Map<String, Object> th : list(list(((Map<?, ?>) Json.parse(r.body())).get("samples")).get(0).get("threads"))) {
            int n = ((List<?>) th.get("frames")).size();
            assertTrue(n <= ThreadCompare.MAX_DEPTH, th.get("name") + ": " + n);
            if (th.get("name").equals("tdc-deep")) {
                seen = true;
                assertEquals(ThreadCompare.MAX_DEPTH, n);
            }
        }
        assertTrue(seen);
        ThreadCompare.maxThreads = 3;
        r = get("/api/vms/self/threads/samples?count=2&intervalMs=500");
        assertEquals(200, r.statusCode(), r.body());
        for (Map<String, Object> s : list(((Map<?, ?>) Json.parse(r.body())).get("samples"))) {
            assertTrue(list(s.get("threads")).size() <= 3, "threads per sample: " + list(s.get("threads")).size());
            assertEquals(true, s.get("truncated"));
        }
    }

    @Test
    void atMostTwoComparisonsRunAtOnce() throws Exception {
        List<CompletableFuture<HttpResponse<String>>> held = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            held.add(getAsync("/api/vms/self/threads/samples?count=2&intervalMs=3000"));
        }
        Thread.sleep(1000);
        HttpResponse<String> third = get("/api/vms/self/threads/samples?count=2&intervalMs=500");
        assertEquals(429, third.statusCode(), third.body());
        for (CompletableFuture<HttpResponse<String>> f : held) {
            assertEquals(200, f.get(30, TimeUnit.SECONDS).statusCode());
        }
        assertEquals(200, get("/api/vms/self/threads/samples?count=2&intervalMs=500").statusCode(), "the slots are given back");
    }
}
