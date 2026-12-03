package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.time.Duration;
import java.util.ArrayList;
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
import javax.management.ObjectName;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXConnectorServerFactory;
import javax.management.remote.JMXServiceURL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Diagnostic commands against a JVM that misbehaves or has no DiagnosticCommand MBean, served over real RMI as a
 * --target: its MBean forwards to the test JVM's own but answers as {@link #mode} says.
 */
class DcmdHostileTest {
    private static final String TOKEN = "dcmd-hostile-test-token-0123456789";
    private static final ObjectName DCMD = name("com.sun.management:type=DiagnosticCommand");

    enum Mode { REAL, BIG, BLOCK, HANG }

    static volatile Mode mode = Mode.REAL;
    static volatile CountDownLatch release = new CountDownLatch(0);

    private static ObjectName name(String s) {
        try {
            return new ObjectName(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The platform's DiagnosticCommand MBean, with vmVersion answered according to {@link #mode}. */
    static final class Hostile implements DynamicMBean {
        private final MBeanServer real = ManagementFactory.getPlatformMBeanServer();

        @Override
        public Object getAttribute(String a) {
            throw new UnsupportedOperationException();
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
            try {
                if (op.equals("vmVersion")) {
                    switch (mode) {
                        case BIG:
                            return "x".repeat(3 * 1024 * 1024);
                        case BLOCK:
                            release.await(30, TimeUnit.SECONDS);
                            break;
                        case HANG:
                            Thread.sleep(120_000); // a JVM that stopped answering
                            break;
                        default:
                            break;
                    }
                }
                return real.invoke(DCMD, op, params, sig);
            } catch (MBeanException e) {
                throw e;
            } catch (Exception e) {
                throw new MBeanException(e);
            }
        }

        @Override
        public MBeanInfo getMBeanInfo() {
            try {
                return real.getMBeanInfo(DCMD);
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

    /** A JVM over RMI whose MBean server holds the hostile DiagnosticCommand MBean, or nothing at all. */
    private String target(boolean withDcmd) throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        Registry registry = LocateRegistry.createRegistry(port);
        closers.add(() -> java.rmi.server.UnicastRemoteObject.unexportObject(registry, true));
        MBeanServer mbs = MBeanServerFactory.newMBeanServer();
        if (withDcmd) {
            mbs.registerMBean(new Hostile(), DCMD);
        }
        String url = "service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi";
        JMXConnectorServer cs = JMXConnectorServerFactory.newJMXConnectorServer(new JMXServiceURL(url), new HashMap<>(), mbs);
        cs.start();
        closers.add(() -> {
            if (cs.isActive()) {
                cs.stop();
            }
        });
        return "bad=" + url;
    }

    private void start(boolean withDcmd) throws Exception {
        Config cfg = Config.parse(new String[] {"-p", "0", "--no-local", "--auth", "token", "--token", TOKEN,
            "--target", target(withDcmd)}, Map.of());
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
        if (server != null) {
            server.stop();
            targets.close();
        }
        for (int i = closers.size() - 1; i >= 0; i--) {
            closers.get(i).close();
        }
    }

    private HttpRequest version() {
        return HttpRequest.newBuilder(URI.create(base + "/api/vms/t0/dcmd")).header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(60))
                .POST(BodyPublishers.ofString("{\"command\":\"VM.version\"}")).build();
    }

    private HttpResponse<String> get() throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/t0/dcmd")).header("Authorization", "Bearer " + TOKEN)
                .build(), BodyHandlers.ofString());
    }

    @Test
    void aJvmWithoutTheMBeanHasNoCommands() throws Exception {
        start(false);
        HttpResponse<String> r = get();
        assertEquals(200, r.statusCode(), r.body());
        Map<?, ?> m = (Map<?, ?>) Json.parse(r.body());
        assertEquals(false, m.get("available"));
        assertEquals(List.of(), m.get("commands"));
        HttpResponse<String> run = http.send(version(), BodyHandlers.ofString());
        assertEquals(404, run.statusCode(), run.body());
    }

    @Test
    void aRemoteJvmRunsTheSafeCommands() throws Exception {
        start(true);
        Map<?, ?> m = (Map<?, ?>) Json.parse(get().body());
        assertEquals(true, m.get("available"));
        HttpResponse<String> r = http.send(version(), BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(((String) ((Map<?, ?>) Json.parse(r.body())).get("output")).contains("JDK"));
    }

    @Test
    void theOutputIsCapped() throws Exception {
        start(true);
        mode = Mode.BIG;
        HttpResponse<String> r = http.send(version(), BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        Map<?, ?> m = (Map<?, ?>) Json.parse(r.body());
        String out = (String) m.get("output");
        assertTrue(out.length() <= 2 * 1024 * 1024 + 200, "length " + out.length());
        assertTrue(out.endsWith("[output cut at 2 MiB]\n"), out.substring(out.length() - 60));
        assertEquals(true, m.get("truncated"));
    }

    @Test
    void atMostFourCommandsRunAtOnce() throws Exception {
        start(true);
        release = new CountDownLatch(1);
        mode = Mode.BLOCK;
        List<CompletableFuture<HttpResponse<String>>> held = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            held.add(http.sendAsync(version(), BodyHandlers.ofString()));
        }
        Thread.sleep(1500);
        HttpResponse<String> fifth = http.send(version(), BodyHandlers.ofString());
        assertEquals(429, fifth.statusCode(), fifth.body());
        release.countDown();
        mode = Mode.REAL;
        for (CompletableFuture<HttpResponse<String>> f : held) {
            assertEquals(200, f.get(30, TimeUnit.SECONDS).statusCode());
        }
        assertEquals(200, http.send(version(), BodyHandlers.ofString()).statusCode(), "every slot was given back");
    }

    @Test
    void aJvmThatStopsAnsweringIsCutOff() throws Exception {
        start(true);
        get(); // connected
        JmxCalls.callTimeoutMs = 2_000;
        mode = Mode.HANG;
        CompletableFuture<HttpResponse<String>> f = http.sendAsync(version(), BodyHandlers.ofString());
        HttpResponse<String> r = f.get(20, TimeUnit.SECONDS); // was: never
        assertEquals(502, r.statusCode(), r.body());
        assertFalse(targets.isOpen("t0"), "the stuck connection is dropped, so the next request reconnects");
        mode = Mode.REAL;
        assertEquals(200, http.send(version(), BodyHandlers.ofString()).statusCode());
    }
}
