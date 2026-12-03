package io.github.hbenali.jconsoleweb;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import javax.management.MalformedObjectNameException;
import javax.management.ObjectName;

/**
 * Which writes --allow-write permits. Without --allow-operation / --allow-attribute every write is possible (as
 * before); with either list, only the writes it names are, the others are refused (an operation list alone allows no
 * attribute writes, and the other way round). Running GC and Flight Recorder actions are MBean operations too.
 *
 * <p>An entry is {@code OBJECT-NAME-PATTERN#NAME}: the JMX ObjectName pattern syntax for the MBean
 * ({@code java.lang:type=Memory}, {@code com.example:type=Cache,*}, {@code *:*}) and a case-sensitive name in which
 * {@code *} matches any run of characters ({@code reset*}).
 */
final class WritePolicy {
    private record Rule(ObjectName mbean, Pattern name) {
        boolean matches(ObjectName on, String n) {
            return mbean.apply(on) && name.matcher(n).matches();
        }
    }

    private final List<Rule> operations;
    private final List<Rule> attributes;
    private final boolean restricted;

    private WritePolicy(List<Rule> operations, List<Rule> attributes) {
        this.operations = operations;
        this.attributes = attributes;
        this.restricted = !operations.isEmpty() || !attributes.isEmpty();
    }

    /** Parses both lists; a bad entry is an IllegalArgumentException naming the option. */
    static WritePolicy of(List<String> operations, List<String> attributes) {
        return new WritePolicy(parse("--allow-operation", operations), parse("--allow-attribute", attributes));
    }

    private static List<Rule> parse(String option, List<String> entries) {
        List<Rule> out = new ArrayList<>();
        for (String e : entries) {
            int hash = e.lastIndexOf('#');
            if (hash <= 0 || hash == e.length() - 1) {
                throw new IllegalArgumentException(option + " expects OBJECT-NAME-PATTERN#NAME, e.g. java.lang:type=Memory#gc: " + e);
            }
            String name = e.substring(hash + 1);
            if (!name.matches("[A-Za-z0-9_$.*]{1,200}")) {
                throw new IllegalArgumentException(option + ": not an operation or attribute name: " + name);
            }
            try {
                out.add(new Rule(new ObjectName(e.substring(0, hash)), glob(name)));
            } catch (MalformedObjectNameException ex) {
                throw new IllegalArgumentException(option + ": not a valid MBean name or pattern: " + e.substring(0, hash), ex);
            }
        }
        return List.copyOf(out);
    }

    /** {@code *} is the only wildcard; everything else is literal. */
    private static Pattern glob(String name) {
        List<String> parts = new ArrayList<>();
        for (String part : name.split("\\*", -1)) {
            parts.add(Pattern.quote(part));
        }
        return Pattern.compile(String.join(".*", parts));
    }

    boolean restricted() {
        return restricted;
    }

    boolean mayInvoke(ObjectName mbean, String operation) {
        return !restricted || operations.stream().anyMatch(r -> r.matches(mbean, operation));
    }

    boolean maySet(ObjectName mbean, String attribute) {
        return !restricted || attributes.stream().anyMatch(r -> r.matches(mbean, attribute));
    }
}
