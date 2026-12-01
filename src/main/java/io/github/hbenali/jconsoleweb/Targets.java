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
    private final AtomicInteger dynamicSeq = new AtomicInteger();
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
                    String name = d.displayName();
                    if (name == null || name.isBlank()) {
                        name = "(unnamed)";
                    }
                    if (name.length() > 160) {
                        name = name.substring(0, 160) + "...";
                    }
                    out.add(new Vm("pid" + d.id(), name, "local", "pid " + d.id()));
                }
            } catch (RuntimeException | Error e) {
                // the attach API can be missing (JRE only) or restricted: just no local VMs
            }
        }
        return out;
    }

    // ---- connecting -------------------------------------------------------

    /** Registers a URL given by the browser (only when --allow-connect). */
    String addDynamic(String name, String url) throws TargetException {
        if (!cfg.allowConnect) {
            throw new TargetException(403, "connecting to arbitrary JMX URLs is disabled (start with --allow-connect)", null);
        }
        if (url == null || !url.startsWith("service:jmx:") || url.length() > 500) {
            throw new TargetException(400, "the URL must be a service:jmx: URL", null);
        }
        if (dynamic.size() >= MAX_DYNAMIC) {
            throw new TargetException(409, "too many connections; close one first", null);
        }
        String id = "c" + dynamicSeq.incrementAndGet();
        String label = name == null || name.isBlank() ? url : name.strip();
        dynamic.put(id, new Config.Target(label.length() > 120 ? label.substring(0, 120) : label, url));
        return id;
    }

    Conn get(String id) throws TargetException {
        Conn c = open.get(id);
        if (c != null) {
            return c;
        }
        synchronized (this) {
            c = open.get(id);
            if (c != null) {
                return c;
            }
            c = connect(id, null, null);
            open.put(id, c);
            return c;
        }
    }

    /** Connects with credentials given by the browser (dynamic targets only). */
    Conn getWithCredentials(String id, String user, String password) throws TargetException {
        if (!dynamic.containsKey(id)) {
            return get(id);
        }
        synchronized (this) {
            Conn old = open.remove(id);
            if (old != null) {
                closeQuietly(old);
            }
            Conn c = connect(id, user, password);
            open.put(id, c);
            return c;
        }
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
            if (id.matches("t\\d+")) {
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
        VirtualMachine vm = VirtualMachine.attach(pid);
        try {
            String addr = vm.startLocalManagementAgent();
            JMXConnector c = withTimeout(() -> JMXConnectorFactory.connect(new JMXServiceURL(addr)));
            return new Conn(id, c.getMBeanServerConnection(), c);
        } finally {
            vm.detach();
        }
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

    /** Close a connection and remove a browser-added target. */
    void close(String id) {
        drop(id);
        dynamic.remove(id);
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
