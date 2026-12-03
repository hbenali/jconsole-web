package io.github.hbenali.jconsoleweb;

import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/** The JVMs the browser can look at, and the (lazily opened, cached) JMX connections to them. */
final class Targets {
    private static final int CONNECT_TIMEOUT_S = 10;
    private static final int MAX_DYNAMIC = 16;

    /** Thrown for unknown ids and refused connects; the message is safe to show. */
    static final class TargetException extends Exception {
        private static final long serialVersionUID = 1L;
        final int status;

        TargetException(int status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
        }
    }

    /** A listed JVM. */
    record Vm(String id, String name, String kind, String detail) {}

    /** An open connection. */
    static final class Conn {
        final String id;
        final MBeanServerConnection mbs;
        final JMXConnector connector; // null for the own JVM

        Conn(String id, MBeanServerConnection mbs, JMXConnector connector) {
            this.id = id;
            this.mbs = mbs;
            this.connector = connector;
        }
    }

    private final Config cfg;
    private final Map<String, Conn> open = new ConcurrentHashMap<>();
    private final Map<String, Config.Target> dynamic = new ConcurrentHashMap<>();
    /** Credentials a browser gave for a dynamic target, kept so a reconnect after an I/O error still logs in. */
    private final Map<String, String[]> dynamicCredentials = new ConcurrentHashMap<>();
    private final AtomicInteger dynamicSeq = new AtomicInteger();
    /** One lock per known target id: a target that hangs only delays requests to that same target. */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    /** A failed connect, answered again for a few seconds instead of every request waiting for its own timeout. */
    private record Failure(TargetException error, long until) {}
    private final Map<String, Failure> failures = new ConcurrentHashMap<>();
    /** For tests: whether credentials are kept for this id. */
    boolean hasCredentials(String id) {
        return dynamicCredentials.containsKey(id);
    }

    /** Test hook: runs after a connect succeeded, just before the connection is stored. */
    volatile Runnable beforeStore;
    private static final long FAILURE_CACHE_MS = 5_000;
    private final ExecutorService connector = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "jmx-connect");
        t.setDaemon(true);
        return t;
    });

    Targets(Config cfg) {
        this.cfg = cfg;
    }

    // ---- listing ----------------------------------------------------------

    List<Vm> list() {
        List<Vm> out = new ArrayList<>();
        if (!cfg.noSelf) {
            out.add(new Vm("self", "jconsole-web (this JVM)", "self", "pid " + ProcessHandle.current().pid()));
        }
        for (int i = 0; i < cfg.targets.size(); i++) {
            Config.Target t = cfg.targets.get(i);
            out.add(new Vm("t" + i, t.name(), "remote", t.url()));
        }
        for (Map.Entry<String, Config.Target> e : new java.util.TreeMap<>(dynamic).entrySet()) {
            out.add(new Vm(e.getKey(), e.getValue().name(), "remote", e.getValue().url()));
        }
        if (!cfg.noLocal) {
            long self = ProcessHandle.current().pid();
            try {
                for (VirtualMachineDescriptor d : VirtualMachine.list()) {
                    if (d.id().equals(Long.toString(self))) {
                        continue;
                    }
                    String name = shortName(d.displayName());
                    out.add(new Vm("pid" + d.id(), name, "local", "pid " + d.id()));
                }
            } catch (RuntimeException | Error e) {
                // the attach API can be missing (JRE only) or restricted: just no local VMs
            }
        }
        return out;
    }

    /** Main class or jar only: the arguments after it often hold passwords and tokens. */
    static String shortName(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return "(unnamed)";
        }
        String first = displayName.strip().split("\\s+", 2)[0];
        return first.length() > 160 ? first.substring(0, 160) + "..." : first;
    }

    // ---- connecting -------------------------------------------------------

    /**
     * Only the plain RMI-over-JNDI form is accepted for URLs typed in the browser:
     * {@code service:jmx:rmi:///jndi/rmi://host:port/name} (or with the host before /jndi). Everything else a JMX URL can
     * express is refused on purpose: {@code /jndi/ldap://} and {@code /jndi/dns://} (JNDI injection), {@code /stub/...}
     * (a serialized stub supplied by the caller), {@code iiop}, {@code jmxmp}.
     */
    private static final java.util.regex.Pattern DYNAMIC_URL = java.util.regex.Pattern.compile(
            "service:jmx:rmi://(?:(?<h1>[A-Za-z0-9.\\-]{1,253}|\\[[0-9A-Fa-f:.]+\\])(?::\\d{1,5})?)?"
                    + "/jndi/rmi://(?<h2>[A-Za-z0-9.\\-]{1,253}|\\[[0-9A-Fa-f:.]+\\])(?::\\d{1,5})?/[A-Za-z0-9_.\\-]{1,100}");

    /** The host an acceptable dynamic URL connects to, or null when the URL is not acceptable. */
    static String dynamicHost(String url) {
        if (url == null || url.length() > 300) {
            return null;
        }
        java.util.regex.Matcher m = DYNAMIC_URL.matcher(url);
        if (!m.matches()) {
            return null;
        }
        String h1 = m.group("h1");
        String h2 = m.group("h2");
        if (h1 != null && !h1.equalsIgnoreCase(h2)) {
            return null; // two different hosts: the second is the real registry, so do not let the first hide it
        }
        return h2.toLowerCase(java.util.Locale.ROOT);
    }

    /** Registers a URL given by the browser (only when --allow-connect). */
    synchronized String addDynamic(String name, String url) throws TargetException {
        if (!cfg.allowConnect) {
            throw new TargetException(403, "connecting to arbitrary JMX URLs is disabled (start with --allow-connect)", null);
        }
        String host = dynamicHost(url);
        if (host == null) {
            throw new TargetException(400, "only service:jmx:rmi:///jndi/rmi://host:port/name URLs are accepted", null);
        }
        if (!cfg.connectAllowHosts.isEmpty() && !cfg.connectAllowHosts.contains(host)) {
            throw new TargetException(403, "that host is not in the allowed list (--connect-allow-host)", null);
        }
        if (dynamic.size() >= MAX_DYNAMIC) {
            throw new TargetException(409, "too many connections; close one first", null);
        }
        String id = "c" + dynamicSeq.incrementAndGet();
        String label = name == null || name.isBlank() ? url : name.strip();
        dynamic.put(id, new Config.Target(label.length() > 120 ? label.substring(0, 120) : label, url));
        return id;
    }

    /** The id of a configured target: t0, t1, ... with no other spelling (t00 would be a second connection to t0). */
    private static final java.util.regex.Pattern TARGET_ID = java.util.regex.Pattern.compile("t(0|[1-9][0-9]{0,8})");

    /** Refuses ids that name no target before any lock or connection is made for them. */
    private void requireKnown(String id) throws TargetException {
        boolean known = (id.equals("self") && !cfg.noSelf)
                || (TARGET_ID.matcher(id).matches() && Integer.parseInt(id.substring(1)) < cfg.targets.size())
                || dynamic.containsKey(id)
                || (!cfg.noLocal && id.matches("pid[1-9][0-9]{0,18}") && listedLocally(id.substring(3)));
        if (!known) {
            throw new TargetException(404, "unknown JVM", null);
        }
    }

    /** Only JVMs the attach API lists get a lock and a cache entry, so made-up pids cannot grow the maps. */
    private static boolean listedLocally(String pid) {
        try {
            for (VirtualMachineDescriptor d : VirtualMachine.list()) {
                if (d.id().equals(pid)) {
                    return true;
                }
            }
        } catch (RuntimeException | Error e) {
            // no attach API: no local JVMs
        }
        return false;
    }

    private Object lockFor(String id) {
        return locks.computeIfAbsent(id, k -> new Object());
    }

    Conn get(String id) throws TargetException {
        Conn c = open.get(id);
        if (c != null) {
            return c;
        }
        requireKnown(id);
        synchronized (lockFor(id)) {
            c = open.get(id);
            if (c != null) {
                return c;
            }
            Failure f = failures.get(id);
            if (f != null) {
                if (f.until() > System.currentTimeMillis()) {
                    throw f.error();
                }
                failures.remove(id);
            }
            String[] cred = dynamicCredentials.get(id);
            return remember(id, cred == null ? null : cred[0], cred == null ? null : cred[1]);
        }
    }

    /** Connects with credentials given by the browser (dynamic targets only); they are kept for reconnects. */
    Conn getWithCredentials(String id, String user, String password) throws TargetException {
        if (!dynamic.containsKey(id)) {
            return get(id);
        }
        synchronized (lockFor(id)) {
            if (!dynamic.containsKey(id)) {
                throw new TargetException(404, "unknown JVM", null); // closed while we waited: keep no credentials
            }
            Conn old = open.remove(id);
            if (old != null) {
                closeQuietly(old);
            }
            if (user != null && !user.isEmpty() && password != null) {
                dynamicCredentials.put(id, new String[] {user, password});
            } else {
                dynamicCredentials.remove(id);
            }
            failures.remove(id);
            return remember(id, user, password);
        }
    }

    /** Connects (the caller holds the id's lock) and caches the connection, or the failure for a few seconds. */
    private Conn remember(String id, String user, String password) throws TargetException {
        Conn c;
        try {
            c = connect(id, user, password);
        } catch (TargetException e) {
            if (id.startsWith("c") && !dynamic.containsKey(id)) {
                dynamicCredentials.remove(id); // closed during the connect: nothing of it stays
                throw new TargetException(404, "unknown JVM", null);
            }
            if (e.status >= 500) {
                failures.put(id, new Failure(e, System.currentTimeMillis() + FAILURE_CACHE_MS));
            }
            throw e;
        }
        failures.remove(id);
        Runnable hook = beforeStore;
        if (hook != null) {
            hook.run();
        }
        open.put(id, c);
        // Stored first, checked after: close() removes the target from `dynamic` before dropping the connection, so
        // either it sees the stored connection and drops it, or this check sees the target gone and does.
        if (id.startsWith("c") && !dynamic.containsKey(id)) {
            open.remove(id, c);
            closeQuietly(c);
            dynamicCredentials.remove(id);
            throw new TargetException(404, "unknown JVM", null);
        }
        return c;
    }

    private Conn connect(String id, String user, String password) throws TargetException {
        try {
            if (id.equals("self") && !cfg.noSelf) {
                return new Conn(id, ManagementFactory.getPlatformMBeanServer(), null);
            }
            if (id.startsWith("pid") && !cfg.noLocal) {
                String pid = id.substring(3);
                boolean listed = false;
                for (VirtualMachineDescriptor d : VirtualMachine.list()) {
                    if (d.id().equals(pid)) {
                        listed = true;
                        break;
                    }
                }
                if (!listed) {
                    throw new TargetException(404, "no such local JVM (it may have exited)", null);
                }
                return attachLocal(id, pid);
            }
            Config.Target t = null;
            String u = user;
            String p = password;
            if (TARGET_ID.matcher(id).matches()) {
                int i = Integer.parseInt(id.substring(1));
                if (i < cfg.targets.size()) {
                    t = cfg.targets.get(i);
                    u = cfg.jmxUser;
                    p = cfg.jmxPassword;
                }
            } else {
                t = dynamic.get(id);
            }
            if (t == null) {
                throw new TargetException(404, "unknown JVM", null);
            }
            return connectUrl(id, t.url(), u, p);
        } catch (TargetException e) {
            throw e;
        } catch (Exception e) {
            throw new TargetException(502, "could not connect: " + rootMessage(e), e);
        }
    }

    private Conn attachLocal(String id, String pid) throws Exception {
        // attach and agent start have no timeout of their own: a stopped (SIGSTOP) JVM would hang them forever
        String addr = withTimeout(() -> {
            VirtualMachine vm = VirtualMachine.attach(pid);
            try {
                return vm.startLocalManagementAgent();
            } finally {
                vm.detach();
            }
        });
        JMXConnector c = withTimeout(() -> JMXConnectorFactory.connect(new JMXServiceURL(addr)));
        return new Conn(id, c.getMBeanServerConnection(), c);
    }

    private Conn connectUrl(String id, String url, String user, String password) throws Exception {
        Map<String, Object> env = new HashMap<>();
        if (user != null && !user.isEmpty() && password != null) {
            env.put(JMXConnector.CREDENTIALS, new String[] {user, password});
        }
        JMXConnector c = withTimeout(() -> JMXConnectorFactory.connect(new JMXServiceURL(url), env));
        return new Conn(id, c.getMBeanServerConnection(), c);
    }

    @FunctionalInterface
    private interface IoCall<T> {
        T call() throws Exception;
    }

    private <T> T withTimeout(IoCall<T> call) throws Exception {
        Future<T> f = connector.submit(call::call);
        try {
            return f.get(CONNECT_TIMEOUT_S, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw new IOException("timed out after " + CONNECT_TIMEOUT_S + "s");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }

    // ---- lifecycle --------------------------------------------------------

    /** Forget a broken connection so the next request reconnects. */
    void drop(String id) {
        Conn c = open.remove(id);
        if (c != null) {
            closeQuietly(c);
        }
    }

    /**
     * Drops this connection if it is still the one cached for the id (a newer one, made after another request found
     * this one broken, stays), and closes it in the background: closing a connector to a JVM that stopped answering
     * makes a remote call of its own, which would hold the caller for another RMI timeout.
     */
    void drop(String id, Conn c) {
        if (c != null && open.remove(id, c) && c.connector != null) {
            Thread t = new Thread(() -> closeQuietly(c), "jmx-close");
            t.setDaemon(true);
            t.start();
        }
    }

    boolean isOpen(String id) {
        return open.containsKey(id);
    }

    /** The open connection for the id, or null: never connects (nor attaches). */
    Conn peek(String id) {
        return open.get(id);
    }

    /** Whether {@code c} is still the connection cached for the id (false once it was dropped or replaced). */
    boolean isCurrent(String id, Conn c) {
        return open.get(id) == c;
    }

    /** Close a connection and remove a browser-added target. */
    void close(String id) {
        dynamic.remove(id); // first: a connect finishing meanwhile sees the target is gone (remember())
        dynamicCredentials.remove(id);
        failures.remove(id);
        drop(id);
        if (id.startsWith("c")) {
            locks.remove(id);
        }
    }

    void close() {
        for (String id : new ArrayList<>(open.keySet())) {
            drop(id);
        }
        connector.shutdownNow();
    }

    private static void closeQuietly(Conn c) {
        if (c.connector != null) {
            try {
                c.connector.close();
            } catch (IOException ignored) {
                // already gone
            }
        }
    }

    Map<String, Object> describe(Vm v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.id());
        m.put("name", v.name());
        m.put("kind", v.kind());
        m.put("detail", v.detail());
        m.put("connected", open.containsKey(v.id()));
        return m;
    }
}
