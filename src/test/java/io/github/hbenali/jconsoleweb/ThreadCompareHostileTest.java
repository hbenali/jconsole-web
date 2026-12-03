package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.management.Attribute;
import javax.management.AttributeList;
import javax.management.DynamicMBean;
import javax.management.MBeanException;
import javax.management.MBeanInfo;
import javax.management.MBeanServer;
import javax.management.MBeanServerFactory;
import javax.management.ObjectName;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXConnectorServerFactory;
import javax.management.remote.JMXServiceURL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Thread samples from a JVM over real RMI whose ThreadMXBean answers normally or never. */
class ThreadCompareHostileTest {
    private static final String TOKEN = "thread-compare-hostile-token-0123";
    private static final ObjectName THREADING = name(ManagementFactory.THREAD_MXBEAN_NAME);

    static volatile boolean hang;
    static volatile CountDownLatch release = new CountDownLatch(1);

    private static ObjectName name(String s) {
        try {
            return new ObjectName(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The platform ThreadMXBean; with {@link #hang} every call waits until the test ends. */
    static final class Hostile implements DynamicMBean {
        private final MBeanServer real = ManagementFactory.getPlatformMBeanServer();

        private static void maybeHang() {
            if (hang) {
                try {
                    release.await(120, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public Object getAttribute(String a) throws MBeanException {
            maybeHang();
            try {
                return real.getAttribute(THREADING, a);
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
            return new AttributeList();
        }

        @Override
        public AttributeList setAttributes(AttributeList l) {
            return new AttributeList();
        }

        @Override
        public Object invoke(String op, Object[] params, String[] sig) throws MBeanException {
            maybeHang();
            try {
                return real.invoke(THREADING, op, params, sig);
            } catch (Exception e) {
                throw new MBeanException(e);
            }
        }

        @Override
        public MBeanInfo getMBeanInfo() {
            try {
                return real.getMBeanInfo(THREADING);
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

    private void start() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        Registry registry = LocateRegistry.createRegistry(port);
        closers.add(() -> java.rmi.server.UnicastRemoteObject.unexportObject(registry, true));
        MBeanServer mbs = MBeanServerFactory.newMBeanServer();
        mbs.registerMBean(new Hostile(), THREADING);
        String url = "service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi";
        JMXConnectorServer cs = JMXConnectorServerFactory.newJMXConnectorServer(new JMXServiceURL(url), new HashMap<>(), mbs);
        cs.start();
        closers.add(cs::stop);
        Config cfg = Config.parse(new String[] {"-p", "0", "--no-local", "--auth", "token", "--token", TOKEN, "--target",
            "bad=" + url}, Map.of());
        cfg.validate();
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() throws Exception {
        hang = false;
        release.countDown();
        release = new CountDownLatch(1);
        JmxCalls.callTimeoutMs = JmxCalls.CALL_TIMEOUT_MS;
        ThreadCompare.maxRequestMs = ThreadCompare.MAX_REQUEST_MS;
        if (server != null) {
            server.stop();
            targets.close();
        }
        for (int i = closers.size() - 1; i >= 0; i--) {
            closers.get(i).close();
        }
    }

    private HttpResponse<String> samples() throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/t0/threads/samples?count=2&intervalMs=500"))
                .header("Authorization", "Bearer " + TOKEN).timeout(Duration.ofSeconds(20)).build(), BodyHandlers.ofString());
    }

    @Test
    void samplesComeOverRmi() throws Exception {
        start();
        HttpResponse<String> r = samples();
        assertEquals(200, r.statusCode(), r.body());
        Map<?, ?> body = (Map<?, ?>) Json.parse(r.body());
        assertEquals(2, ((List<?>) body.get("samples")).size());
        assertFalse(((List<?>) ((Map<?, ?>) ((List<?>) body.get("samples")).get(0)).get("threads")).isEmpty());
    }

    @Test
    void aThreadMxBeanThatNeverAnswersIsCutOffAndDropped() throws Exception {
        start();
        assertEquals(200, samples().statusCode()); // connected
        JmxCalls.callTimeoutMs = 2_000;
        hang = true;
        long t0 = System.nanoTime();
        HttpResponse<String> r = samples();
        assertEquals(502, r.statusCode(), r.body());
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0) < 10);
        assertFalse(targets.isOpen("t0"), "the stuck connection is dropped, so the next request reconnects");
        hang = false;
        assertEquals(200, samples().statusCode());
    }

    @Test
    void theWholeRequestHasATimeLimitBelowTheCallTimeout() throws Exception {
        start();
        ThreadCompare.maxRequestMs = 3_000; // the call limit stays at 60 s
        hang = true;
        long t0 = System.nanoTime();
        HttpResponse<String> r = samples(); // a java.net.http.HttpTimeoutException after 20 s: no request limit
        // out of request time, not a stuck call: 504, and the connection everyone's live view uses stays
        assertEquals(504, r.statusCode(), r.body());
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0) < 10);
        assertTrue(targets.isOpen("t0"), "only a call past the full call limit drops the connection");
    }
}
