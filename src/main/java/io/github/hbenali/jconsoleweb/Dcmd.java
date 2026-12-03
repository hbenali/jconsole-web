package io.github.hbenali.jconsoleweb;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import javax.management.Descriptor;
import javax.management.MBeanException;
import javax.management.MBeanOperationInfo;
import javax.management.MBeanServerConnection;
import javax.management.MalformedObjectNameException;
import javax.management.ObjectName;
import javax.management.ReflectionException;
import javax.management.RuntimeMBeanException;

/**
 * Diagnostic commands (what {@code jcmd} runs) over JMX, through HotSpot's
 * {@code com.sun.management:type=DiagnosticCommand} MBean. Each command is an operation named in camelCase
 * ({@code vmFlags} for {@code VM.flags}) that takes the command's options as a String[] and returns its text output.
 *
 * <p>Two tiers. A fixed list of {@link #SAFE} commands only reads what the UI already shows (version, flags, threads,
 * heap and code cache summaries) and takes no free-form options, so every signed-in user may run them. Every other
 * command can change the JVM or reveal more (GC.class_histogram forces a full GC, GC.heap_dump writes files, VM.info
 * prints environment variables, VM.set_flag, JVMTI.agent_load runs code), so {@code WebServer} treats it as a write.
 */
final class Dcmd {
    static final String MBEAN = "com.sun.management:type=DiagnosticCommand";
    static final ObjectName NAME;

    static {
        try {
            NAME = new ObjectName(MBEAN);
        } catch (MalformedObjectNameException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Characters of output sent to the browser; the rest is cut with a marker (a thread dump can be huge). */
    static final int MAX_OUTPUT = 2 * 1024 * 1024;
    static final String CUT_MARKER = "\n[output cut at 2 MiB]\n";
    /** Length of the free-form options of a non-safe command. */
    static final int MAX_ARGUMENTS = 1000;

    /**
     * The safe commands and the exact options each accepts (the key, "" for none), mapped to what is sent: nothing else
     * reaches the JVM, so a viewer cannot turn Thread.print into a file write or VM.native_memory into a baseline.
     */
    private static final Map<String, Map<String, String>> SAFE = Map.of(
            "VM.version", Map.of("", ""),
            "VM.uptime", Map.of("", ""),
            "VM.flags", Map.of("", ""),
            "GC.heap_info", Map.of("", ""),
            "Thread.print", Map.of("", "", "-l", "-l"),
            "Compiler.codecache", Map.of("", ""),
            "VM.metaspace", Map.of("", ""),
            "VM.native_memory", Map.of("", "summary", "summary", "summary"));

    /** The choices the page offers for a safe command (empty for every other command). */
    private static final Map<String, List<String>> SAFE_CHOICES = Map.of("Thread.print", List.of("", "-l"),
            "VM.native_memory", List.of("summary"));

    private Dcmd() {}

    /** One command the JVM offers: its jcmd name, MBean operation, and whether the operation takes options at all. */
    record Command(String name, String operation, String description, boolean takesArguments) {
        boolean safe() {
            return SAFE.containsKey(name);
        }

        List<String> choices() {
            return safe() ? SAFE_CHOICES.getOrDefault(name, List.of("")) : List.of();
        }
    }

    /**
     * The MBean operation HotSpot names a command after (VM.native_memory is vmNativeMemory,
     * Compiler.CodeHeap_Analytics is compilerCodeHeapAnalytics): the first part in lower case, then each part after a
     * '.' or '_' starting in upper case. The JVM supplies both names, so a command whose operation is not its own is
     * left out: otherwise a JVM could offer any operation under a safe name.
     */
    static String operationFor(String name) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        boolean upper = false;
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch == '.' || ch == '_') {
                first = false;
                upper = true;
            } else if (upper) {
                sb.append(Character.toUpperCase(ch));
                upper = false;
            } else {
                sb.append(first ? Character.toLowerCase(ch) : ch);
            }
        }
        return sb.toString();
    }

    static boolean isSafe(String name) {
        return SAFE.containsKey(name);
    }

    /** The JVM's commands, safe ones first; empty when it has no DiagnosticCommand MBean (not HotSpot, or hidden). */
    static List<Command> list(MBeanServerConnection c) throws Exception {
        if (!c.isRegistered(NAME)) {
            return List.of();
        }
        List<Command> out = new ArrayList<>();
        for (MBeanOperationInfo op : c.getMBeanInfo(NAME).getOperations()) {
            Descriptor d = op.getDescriptor();
            Object name = d == null ? null : d.getFieldValue("dcmd.name");
            if (!(name instanceof String n) || !validName(n) || Boolean.FALSE.equals(d.getFieldValue("dcmd.enabled"))) {
                continue; // not a command, or one this JVM has switched off
            }
            if (!op.getName().equals(operationFor(n))) {
                continue; // an operation offered under another command's name: never what HotSpot does
            }
            Object desc = d.getFieldValue("dcmd.description");
            boolean args = op.getSignature().length == 1 && String[].class.getName().equals(op.getSignature()[0].getType());
            if (op.getSignature().length > 1 || (op.getSignature().length == 1 && !args)) {
                continue; // not the shape the MBean documents: nothing we know how to call
            }
            out.add(new Command(n, op.getName(), desc instanceof String s ? s : "", args));
        }
        out.sort(Comparator.comparing((Command x) -> !x.safe()).thenComparing(Command::name));
        return out;
    }

    /** A jcmd name: {@code VM.flags}, {@code GC.class_histogram}, {@code help}. */
    static boolean validName(String s) {
        return s != null && s.matches("[A-Za-z][A-Za-z0-9_]{0,63}(\\.[A-Za-z][A-Za-z0-9_]{0,63}){0,3}");
    }

    static Command find(List<Command> commands, String name) {
        for (Command cmd : commands) {
            if (cmd.name().equals(name)) {
                return cmd;
            }
        }
        return null;
    }

    /**
     * The options to send for a command, checked: a safe command takes only the exact strings it lists, any other at
     * most {@link #MAX_ARGUMENTS} characters without control characters, split on white space. Bad input is an
     * IllegalArgumentException (400).
     */
    static String[] arguments(Command cmd, String text) {
        String a = text == null ? "" : text;
        if (cmd.safe()) {
            String sent = SAFE.get(cmd.name()).get(a);
            if (sent == null) {
                throw new IllegalArgumentException(cmd.name() + " takes " + (SAFE.get(cmd.name()).size() == 1 ? "no options"
                        : "only " + String.join(" or ", SAFE_CHOICES.get(cmd.name()).stream().filter(s -> !s.isEmpty()).toList())));
            }
            return sent.isEmpty() ? new String[0] : new String[] {sent};
        }
        if (a.length() > MAX_ARGUMENTS) {
            throw new IllegalArgumentException("arguments: at most " + MAX_ARGUMENTS + " characters");
        }
        for (int i = 0; i < a.length(); i++) {
            char ch = a.charAt(i);
            int type = Character.getType(ch);
            if (Character.isISOControl(ch) || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                throw new IllegalArgumentException("arguments: no control characters or line breaks");
            }
        }
        String s = a.strip();
        String[] out = s.isEmpty() ? new String[0] : s.split("\\s+");
        if (out.length > 0 && !cmd.takesArguments()) {
            throw new IllegalArgumentException(cmd.name() + " takes no options");
        }
        return out;
    }

    /** What a command printed, cut to {@link #MAX_OUTPUT} characters. */
    record Output(String text, boolean truncated) {}

    /**
     * Runs a command (call it through {@link JmxCalls#bounded}). An error the command itself reports (an unknown option,
     * say) is an IllegalArgumentException (400) with the JVM's message.
     */
    static Output run(MBeanServerConnection c, Command cmd, String[] args) throws Exception {
        Object r;
        try {
            r = cmd.takesArguments()
                    ? c.invoke(NAME, cmd.operation(), new Object[] {args}, new String[] {String[].class.getName()})
                    : c.invoke(NAME, cmd.operation(), null, null);
        } catch (MBeanException | RuntimeMBeanException | ReflectionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof SecurityException se) {
                throw se;
            }
            throw new IllegalArgumentException(cmd.name() + " failed: " + Targets.rootMessage(cause), e);
        }
        return cap(r == null ? "" : String.valueOf(r));
    }

    static Output cap(String s) {
        if (s.length() <= MAX_OUTPUT) {
            return new Output(s, false);
        }
        int end = Character.isHighSurrogate(s.charAt(MAX_OUTPUT - 1)) ? MAX_OUTPUT - 1 : MAX_OUTPUT; // keep pairs whole
        return new Output(s.substring(0, end) + CUT_MARKER, true);
    }
}
