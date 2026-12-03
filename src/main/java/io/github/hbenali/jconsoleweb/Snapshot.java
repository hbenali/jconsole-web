package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Download snapshot": one JSON file with what a support ticket needs about a JVM (VM summary, memory pools, a live
 * sample, the thread table, a full thread dump, VM flags and heap layout). The file is meant to be shared, so values
 * that look like secrets are replaced: system properties and options whose name says password, secret, token,
 * credential and the like, passwords in URLs, and the program arguments in {@code sun.java.command}.
 */
final class Snapshot {
    private Snapshot() {}

    static final String FORMAT = "jconsole-web-snapshot/1";
    static final String REDACTED = "(redacted)";
    /** Characters kept of the thread dump. */
    static final int MAX_DUMP = 2 * 1024 * 1024;
    /** The safe diagnostic commands included (read-only, no options; see {@link Dcmd}). */
    static final List<String> COMMANDS = List.of("VM.flags", "GC.heap_info");
    /** Time one snapshot may take by default, all parts together: it holds an HTTP worker all along. */
    static final long MAX_REQUEST_MS = 90_000;
    /** The limit above; tests lower it. */
    static volatile long maxRequestMs = MAX_REQUEST_MS;

    /**
     * A name that says its value is a secret. Not "auth" or "session" alone: jmxremote.authenticate=false is what a
     * support ticket needs to see.
     */
    private static final Pattern SECRET_NAME = Pattern.compile(
            "(?i).*(pass(word|wd|phrase)?|pwd|secret|token|credential|api[._-]?key|private[._-]?key|access[._-]?key"
                    + "|authorization|bearer|cookie|session[._-]?(id|key|secret)|signature|(^|[._-])pw([._-]|$)).*");
    /** name=value inside a JVM option (-Dname=value, --name=value, -javaagent:agent.jar=name=value,name2=value2). */
    private static final Pattern PAIR = Pattern.compile("([A-Za-z0-9_.\\-]+)=([^,;&\\s]*)");
    /** The password of user:password@ in a URL, up to the last @ (a password may hold / and @). */
    private static final Pattern USERINFO = Pattern.compile("(://[^/:@\\s]*):\\S*@");
    /** user/password@ (Oracle and other JDBC URLs). */
    private static final Pattern SLASH_USERINFO = Pattern.compile("(:[A-Za-z0-9_$#.\\-]+)/\\S*@");
    /** A whole option -Dname=value, --name=value or name=value: a secret name hides everything after the first =. */
    private static final Pattern OPTION = Pattern.compile("(-D|--)?([A-Za-z0-9_.\\-]+)=(.*)", Pattern.DOTALL);

    /** A value with any URL password replaced. */
    static String maskUrls(String s) {
        if (s == null) {
            return null;
        }
        String r = USERINFO.matcher(s).replaceAll("$1:" + Matcher.quoteReplacement(REDACTED) + "@");
        return SLASH_USERINFO.matcher(r).replaceAll("$1/" + Matcher.quoteReplacement(REDACTED) + "@");
    }

    /** A JVM option with every secret-looking name=value replaced, and URL passwords masked. */
    static String redactArgument(String arg) {
        if (arg == null) {
            return null;
        }
        Matcher whole = OPTION.matcher(arg);
        if (whole.matches() && SECRET_NAME.matcher(whole.group(2)).matches()) {
            return (whole.group(1) == null ? "" : whole.group(1)) + whole.group(2) + "=" + REDACTED;
        }
        Matcher m = PAIR.matcher(maskUrls(arg));
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String repl = SECRET_NAME.matcher(m.group(1)).matches() ? m.group(1) + "=" + REDACTED : m.group();
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** System properties as they go into the file. */
    static Map<String, String> redactProperties(Map<?, ?> props) {
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<?, ?> e : props.entrySet()) {
            String k = String.valueOf(e.getKey());
            String v = e.getValue() == null ? null : String.valueOf(e.getValue());
            if (SECRET_NAME.matcher(k).matches()) {
                v = REDACTED;
            } else if (k.equals("sun.java.command") && v != null) {
                // the main class or jar, then the program's own arguments: those often carry credentials
                String main = v.strip().split("\\s+", 2)[0];
                v = main.length() < v.strip().length() ? main + " " + REDACTED : main;
            } else {
                v = redactArgument(v);
            }
            out.put(k, v);
        }
        return out;
    }

    /** The VM summary with its secrets replaced (a copy; the original is the VM Summary tab's). */
    static Map<String, Object> redactSummary(Map<String, Object> summary) {
        Map<String, Object> s = new LinkedHashMap<>(summary);
        if (s.get("inputArguments") instanceof List<?> args) {
            List<Object> out = new ArrayList<>();
            for (Object a : args) {
                out.add(redactArgument(a == null ? null : String.valueOf(a)));
            }
            s.put("inputArguments", out);
        }
        for (String k : List.of("classPath", "libraryPath", "bootClassPath")) {
            if (s.get(k) instanceof String v) {
                s.put(k, maskUrls(v));
            }
        }
        if (s.get("systemProperties") instanceof Map<?, ?> p) {
            s.put("systemProperties", redactProperties(p));
        }
        return s;
    }

    /**
     * Reads everything. Each part is one bounded call; a part the JVM refuses (the Threads view needs a control role,
     * the diagnostic commands a HotSpot JVM) is an {"error": ...} in its place. A lost connection is thrown.
     */
    static Map<String, Object> take(Targets.Conn c, String id, Map<String, Object> vm, Runnable stuck) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(maxRequestMs);
        Parts p = new Parts(id, stuck, deadline);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("format", FORMAT);
        out.put("generatedBy", "jconsole-web " + Main.version());
        out.put("generatedAt", java.time.Instant.now().toString());
        out.put("redaction", "values named like passwords, secrets, tokens, credentials, keys or sessions, URL passwords"
                + " and program arguments are replaced with " + REDACTED);
        out.put("vm", vm);
        out.put("summary", p.part(() -> redactSummary(Metrics.summary(c.mbs))));
        out.put("sample", p.part(() -> Metrics.sample(c.mbs)));
        out.put("memoryPools", p.part(() -> Metrics.memoryPools(c.mbs)));
        out.put("threads", p.part(() -> Metrics.threads(c.mbs)));
        out.put("threadDump", p.part(() -> {
            String d = Metrics.threadDump(c.mbs);
            return d.length() > MAX_DUMP ? d.substring(0, MAX_DUMP) + "\n[thread dump cut at 2 MiB]\n" : d;
        }));
        Map<String, Object> diag = new LinkedHashMap<>();
        Object list = p.part(() -> Dcmd.list(c.mbs));
        for (String name : COMMANDS) {
            Dcmd.Command cmd = list instanceof List<?> l ? Dcmd.find(cast(l), name) : null;
            if (cmd == null || !cmd.safe()) {
                diag.put(name, Json.obj("error", "not offered by this JVM"));
                continue;
            }
            diag.put(name, p.part(() -> Dcmd.run(c.mbs, cmd, Dcmd.arguments(cmd, "")).text()));
        }
        out.put("diagnosticCommands", diag);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Dcmd.Command> cast(List<?> l) {
        return (List<Dcmd.Command>) l;
    }

    /** The parts of one snapshot, each a bounded call, all within one deadline. */
    private record Parts(String id, Runnable stuck, long deadline) {
        /**
         * One part: its value, or {"error": why} when the JVM refused it (any failure but a lost connection, which is
         * thrown: JmxCalls would report every other checked exception as a lost connection too). A part cut short by
         * the snapshot's own deadline says nothing about the JVM, so its connection stays (no {@code stuck}).
         */
        Object part(JmxCalls.IoCall<Object> call) throws IOException {
            long left = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0) {
                return Json.obj("error", "left out: the snapshot ran out of time");
            }
            long limit = Math.min(JmxCalls.callTimeoutMs, left);
            boolean cutByDeadline = limit < JmxCalls.callTimeoutMs;
            try {
                return JmxCalls.bounded(id, () -> {
                    try {
                        return call.call();
                    } catch (Exception e) {
                        IOException io = JmxCalls.ioCause(e);
                        if (io != null) {
                            throw io;
                        }
                        return Json.obj("error", Targets.rootMessage(e));
                    }
                }, limit, cutByDeadline ? () -> { } : stuck);
            } catch (Targets.TargetException e) {
                return Json.obj("error", e.getMessage());
            } catch (IOException e) {
                if (cutByDeadline && java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()) <= 0) {
                    return Json.obj("error", "left out: the snapshot ran out of time");
                }
                throw e;
            }
        }
    }
}
