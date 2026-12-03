package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.management.remote.JMXAuthenticator;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXConnectorServerFactory;
import javax.management.remote.JMXPrincipal;
import javax.management.remote.JMXServiceURL;
import javax.security.auth.Subject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Connection handling: ids, locking, failure caching, credentials of browser-added targets (audit 2026-12-03). */
class TargetsTest {
    private Targets targets;
    private final List<AutoCloseable> closers = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        if (targets != null) {
            targets.close();
        }
        for (int i = closers.size() - 1; i >= 0; i--) {
            closers.get(i).close();
        }
    }

    private Targets targets(String... args) {
        List<String> a = new ArrayList<>(List.of("-p", "0", "--no-local"));
        a.addAll(List.of(args));
        Config cfg = Config.parse(a.toArray(new String[0]), Map.of());
        cfg.validate();
        targets = new Targets(cfg);
        return targets;
    }

    /** A TCP port that accepts connections and never answers: a JMX connect to it hangs until the timeout. */
    private int blackHole() throws Exception {
        ServerSocket s = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        List<Socket> held = new ArrayList<>();
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    held.add(s.accept());
                }
            } catch (Exception done) {
                // closed
            }
        });
        t.setDaemon(true);
        t.start();
        closers.add(() -> {
            s.close();
            for (Socket h : held) {
                h.close();
            }
        });
        return s.getLocalPort();
    }

    private static String url(int port) {
        return "service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi";
    }

    @Test
    void aTargetHasOneIdNotOnePerSpellingOfItsNumber() throws Exception {
        Targets t = targets("--target", "hole=" + url(blackHole()));
        for (String alias : new String[] {"t00", "t000", "t01", "t+0"}) {
            Targets.TargetException e = assertThrows(Targets.TargetException.class, () -> t.get(alias), alias);
            assertEquals(404, e.status, alias + " must not open another connection to t0");
        }
    }

    @Test
    void aHangingTargetDoesNotBlockConnectsToOthers() throws Exception {
        Targets t = targets("--target", "hole=" + url(blackHole()));
        CompletableFuture<Void> hanging = CompletableFuture.runAsync(() -> {
            try {
                t.get("t0");
            } catch (Targets.TargetException expected) {
                // times out
            }
        });
        Thread.sleep(300); // the hanging connect now holds whatever lock it takes
        long start = System.nanoTime();
        assertNotNull(t.get("self"));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(ms < 2_000, "connecting to self waited " + ms + " ms behind a hanging target");
        hanging.cancel(true);
    }

    @Test
    void aFailedConnectIsRememberedBrieflySoRepeatedRequestsDoNotEachWait() throws Exception {
        Targets t = targets("--target", "hole=" + url(blackHole()));
        Targets.TargetException first = assertThrows(Targets.TargetException.class, () -> t.get("t0"));
        assertEquals(502, first.status);
        long start = System.nanoTime();
        Targets.TargetException again = assertThrows(Targets.TargetException.class, () -> t.get("t0"));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals(502, again.status);
        assertTrue(ms < 1_000, "the second request waited " + ms + " ms for the same unreachable target");
    }

    @Test
    void aBrowserAddedTargetKeepsItsCredentialsForReconnects() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        Registry registry = LocateRegistry.createRegistry(port);
        closers.add(() -> java.rmi.server.UnicastRemoteObject.unexportObject(registry, true));
        Map<String, Object> env = new HashMap<>();
        env.put(JMXConnectorServer.AUTHENTICATOR, (JMXAuthenticator) credentials -> {
            if (credentials instanceof String[] c && c.length == 2 && "ops".equals(c[0]) && "s3cret-pass".equals(c[1])) {
                return new Subject(true, java.util.Set.of(new JMXPrincipal("ops")), java.util.Set.of(), java.util.Set.of());
            }
            throw new SecurityException("bad credentials");
        });
        JMXConnectorServer server = JMXConnectorServerFactory.newJMXConnectorServer(
                new JMXServiceURL(url(port)), env, ManagementFactory.getPlatformMBeanServer());
        server.start();
        closers.add(server::stop);

        Targets t = targets("--allow-connect");
        String id = t.addDynamic("auth", url(port));
        assertNotNull(t.getWithCredentials(id, "ops", "s3cret-pass"));
        t.drop(id); // what an I/O error on the connection does
        assertNotNull(t.get(id), "the reconnect must use the credentials the browser gave");
    }

    @Test
    void aTargetClosedJustBeforeItsConnectionIsStoredLeavesNothingBehind() throws Exception {
        int port = jmxServer();
        Targets t = targets("--allow-connect");
        String id = t.addDynamic("racy", url(port));
        t.beforeStore = () -> t.close(id); // the browser closes the target in the last moment of the connect
        Targets.TargetException e = assertThrows(Targets.TargetException.class, () -> t.get(id));
        assertEquals(404, e.status);
        t.beforeStore = null;
        Targets.TargetException after = assertThrows(Targets.TargetException.class, () -> t.get(id));
        assertEquals(404, after.status, "a closed target must not stay usable through a leftover connection");
    }

    @Test
    void credentialsForATargetClosedMeanwhileAreNotKept() throws Exception {
        int port = jmxServer();
        Targets t = targets("--allow-connect");
        String id = t.addDynamic("closing", url(port));
        java.util.concurrent.CountDownLatch inConnect = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        t.beforeStore = () -> {
            inConnect.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> {
            try {
                t.get(id); // holds the id's lock inside its connect
            } catch (Targets.TargetException expected) {
                // 404: closed meanwhile
            }
        });
        assertTrue(inConnect.await(10, TimeUnit.SECONDS));
        t.beforeStore = null;
        CompletableFuture<Integer> withCreds = CompletableFuture.supplyAsync(() -> {
            try {
                t.getWithCredentials(id, "ops", "secret-for-a-closed-target");
                return 200;
            } catch (Targets.TargetException e) {
                return e.status;
            }
        });
        Thread.sleep(300); // now waiting for the lock
        t.close(id);
        release.countDown();
        first.get(10, TimeUnit.SECONDS);
        assertEquals(404, withCreds.get(10, TimeUnit.SECONDS));
        assertFalse(t.hasCredentials(id), "the browser's JMX password must not outlive its target");
    }

    @Test
    void droppingAStuckConnectionLeavesANewerOneAlone() throws Exception {
        int port = jmxServer();
        Targets t = targets("--target", "a=" + url(port));
        Targets.Conn old = t.get("t0");
        t.drop("t0", old);
        Targets.Conn fresh = t.get("t0");
        assertTrue(fresh != old, "a new connection after the drop");
        t.drop("t0", old); // a late drop for the old, stuck connection
        assertTrue(t.isOpen("t0"), "the newer connection stays");
        assertTrue(t.get("t0") == fresh);
    }

    /** A real, unauthenticated JMX connector server on a free port. */
    private int jmxServer() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        Registry registry = LocateRegistry.createRegistry(port);
        closers.add(() -> java.rmi.server.UnicastRemoteObject.unexportObject(registry, true));
        JMXConnectorServer server = JMXConnectorServerFactory.newJMXConnectorServer(
                new JMXServiceURL(url(port)), new HashMap<>(), ManagementFactory.getPlatformMBeanServer());
        server.start();
        closers.add(server::stop);
        return port;
    }

    @Test
    void closingADynamicTargetDuringItsConnectLeavesNoConnectionBehind() throws Exception {
        Targets t = targets("--allow-connect");
        String id = t.addDynamic("hole", url(blackHole()));
        CompletableFuture<Integer> connecting = CompletableFuture.supplyAsync(() -> {
            try {
                t.get(id);
                return 200;
            } catch (Targets.TargetException e) {
                return e.status;
            }
        });
        Thread.sleep(300);
        t.close(id);
        connecting.get(30, TimeUnit.SECONDS);
        assertTrue(t.list().stream().noneMatch(v -> v.id().equals(id)), "closed targets are not listed");
        assertThrows(Targets.TargetException.class, () -> t.get(id));
    }
}
