package io.github.hbenali.jconsoleweb;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.management.openmbean.CompositeData;
import javax.management.openmbean.TabularData;

/** Converts JMX attribute values to JSON-friendly structures, and user input back to typed values. */
final class Values {
    private static final int MAX_DEPTH = 6;
    private static final int MAX_ITEMS = 500;
    /** One string value at most (the page formats and folds long XML/JSON values); the response budget still applies. */
    static final int MAX_STRING = 256 * 1024;

    private Values() {}

    /** Upper bounds of one conversion, however the structure is shaped or shared: values and characters. */
    private static final int MAX_NODES = 20_000;
    private static final long MAX_CHARS = 4_000_000;
    private static final String TOO_LARGE = "(truncated: too large)";

    /** Numbers with more bits than this are not printed: a JVM could send millions of digits (seconds of CPU). */
    private static final int MAX_NUMBER_BITS = 8_192;

    /**
     * What one response may still produce. Share one budget across every value of a response (all attributes of an
     * MBean): a fresh budget per value would multiply the limit by the number of attributes.
     */
    static final class Budget {
        private int nodes;
        private long chars;
        private final int maxString;

        Budget() {
            this(MAX_NODES, MAX_CHARS, MAX_STRING);
        }

        /** A smaller budget, for values that arrive many at a time (notifications on a live stream). */
        Budget(int nodes, long chars, int maxString) {
            this.nodes = nodes;
            this.chars = chars;
            this.maxString = maxString;
        }

        /** The text, cut to the per-string limit, or null when the characters of this conversion are spent. */
        String text(String s) {
            String c = s.length() > maxString ? s.substring(0, maxString) + "... (truncated)" : s;
            chars -= c.length();
            return chars < 0 ? null : c;
        }
    }

    /**
     * Converts a JMX value from a monitored JVM, which may be hostile: a value that is small on the wire can share
     * references (one long string, one child listed twice per level), so values and characters are both budgeted, and
     * toString() is only called on types whose text is bounded by nature, never on containers or unknown classes.
     */
    static Object toJson(Object v) {
        return toJson(v, new Budget());
    }

    /** Converts one value of a response, drawing on the response's budget. */
    static Object toJson(Object v, Budget budget) {
        return toJson(v, 0, budget);
    }

    private static Object toJson(Object v, int depth, Budget budget) {
        if (--budget.nodes < 0) {
            return TOO_LARGE;
        }
        if (v instanceof java.math.BigInteger b) {
            return number(b, b.bitLength(), budget);
        }
        if (v instanceof java.math.BigDecimal b) {
            // a huge scale prints as an exponent, a huge unscaled value as millions of digits
            return Math.abs((long) b.scale()) > MAX_NUMBER_BITS ? TOO_LARGE : number(b, b.unscaledValue().bitLength(), budget);
        }
        if (v == null || v instanceof Boolean || v instanceof Number) {
            return v;
        }
        if (v instanceof java.util.concurrent.atomic.AtomicBoolean b) {
            return b.get();
        }
        if (v instanceof CharSequence || v instanceof Character || v instanceof Enum<?> || plainText(v)) {
            String s = budget.text(v.toString());
            return s == null ? TOO_LARGE : s;
        }
        if (v instanceof Throwable t) {
            // an operation's error: class and message only (no cause chain, no overridden toString())
            String msg = t.getMessage();
            String s = budget.text(t.getClass().getName() + (msg == null ? "" : ": " + msg));
            return s == null ? TOO_LARGE : s;
        }
        if (v instanceof Date d) {
            return java.time.Instant.ofEpochMilli(d.getTime()).toString(); // java.sql.Date/Time refuse toInstant()
        }
        if (depth >= MAX_DEPTH) {
            return "(nested too deep: " + v.getClass().getName() + ")";
        }
        if (v instanceof javax.management.Attribute a) {
            // an AttributeList (setAttributes, some operations) holds these
            Map<String, Object> m = new LinkedHashMap<>();
            String n = budget.text(String.valueOf(a.getName()));
            m.put("name", n == null ? TOO_LARGE : n);
            m.put("value", toJson(a.getValue(), depth + 1, budget));
            return m;
        }
        if (v instanceof CompositeData cd) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (String k : cd.getCompositeType().keySet()) {
                m.put(k, toJson(cd.get(k), depth + 1, budget));
            }
            return m;
        }
        if (v instanceof TabularData td) {
            List<Object> rows = new ArrayList<>();
            for (Object row : td.values()) {
                if (rows.size() >= MAX_ITEMS) {
                    break;
                }
                rows.add(toJson(row, depth + 1, budget));
            }
            return rows;
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (budget.nodes <= 0 || budget.chars <= 0) {
                    out.put("...", TOO_LARGE);
                    break;
                }
                if (out.size() >= MAX_ITEMS) {
                    break;
                }
                String key = String.valueOf(toJson(e.getKey(), MAX_DEPTH, budget)); // text or a type name, never expanded
                if (out.containsKey(key)) {
                    // keys that print alike (two containers, two long texts cut the same way) must not overwrite each other
                    int n = 2;
                    while (out.containsKey(key + " #" + n)) {
                        n++;
                    }
                    key = key + " #" + n;
                }
                out.put(key, toJson(e.getValue(), depth + 1, budget));
            }
            return out;
        }
        if (v instanceof Collection<?> c) {
            List<Object> out = new ArrayList<>();
            for (Object o : c) {
                if (budget.nodes <= 0 || budget.chars <= 0) {
                    out.add(TOO_LARGE);
                    break;
                }
                if (out.size() >= MAX_ITEMS) {
                    break;
                }
                out.add(toJson(o, depth + 1, budget));
            }
            return out;
        }
        if (v.getClass().isArray()) {
            int n = Math.min(Array.getLength(v), MAX_ITEMS);
            List<Object> out = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                if (budget.nodes <= 0 || budget.chars <= 0) {
                    out.add(TOO_LARGE);
                    break;
                }
                out.add(toJson(Array.get(v, i), depth + 1, budget));
            }
            return out;
        }
        return "(" + v.getClass().getName() + ")";
    }

    /** An arbitrary-precision number, or the marker when it is too long to print; its digits count as characters. */
    private static Object number(Number n, int bits, Budget budget) {
        if (bits > MAX_NUMBER_BITS) {
            return TOO_LARGE;
        }
        budget.chars -= bits / 3 + 2; // about the number of decimal digits
        return budget.chars < 0 ? TOO_LARGE : n;
    }

    /** JDK value types whose toString() only joins a few fields of their own (each cut by the per-string limit). */
    private static boolean plainText(Object v) {
        return v instanceof javax.management.ObjectName || v instanceof java.net.URI || v instanceof java.net.URL
                || v instanceof java.net.InetAddress || v instanceof java.net.InetSocketAddress
                || v instanceof java.util.UUID || v instanceof java.io.File
                || v instanceof java.nio.file.Path || v instanceof java.time.temporal.TemporalAccessor
                || v instanceof java.time.Duration || v instanceof java.util.Locale || v instanceof Class<?>
                || v instanceof StackTraceElement || v instanceof java.nio.charset.Charset
                || v instanceof java.util.Currency;
    }

    /** Parses text typed in the browser into the declared JMX type; only simple types are supported. */
    static Object parse(String type, Object input) {
        if (input instanceof Boolean || input instanceof Number) {
            input = String.valueOf(input);
        }
        if (!(input instanceof String s)) {
            throw new IllegalArgumentException("a text value is required");
        }
        try {
            switch (type) {
                case "java.lang.String":
                    return s;
                case "boolean":
                case "java.lang.Boolean":
                    if (!s.equalsIgnoreCase("true") && !s.equalsIgnoreCase("false")) {
                        throw new IllegalArgumentException("expected true or false");
                    }
                    return Boolean.parseBoolean(s);
                case "int":
                case "java.lang.Integer":
                    return Integer.valueOf(s.strip());
                case "long":
                case "java.lang.Long":
                    return Long.valueOf(s.strip());
                case "short":
                case "java.lang.Short":
                    return Short.valueOf(s.strip());
                case "byte":
                case "java.lang.Byte":
                    return Byte.valueOf(s.strip());
                case "double":
                case "java.lang.Double":
                    return Double.valueOf(s.strip());
                case "float":
                case "java.lang.Float":
                    return Float.valueOf(s.strip());
                case "char":
                case "java.lang.Character":
                    if (s.length() != 1) {
                        throw new IllegalArgumentException("expected one character");
                    }
                    return s.charAt(0);
                default:
                    throw new IllegalArgumentException("type " + type + " cannot be entered here");
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a valid " + type + ": " + s);
        }
    }

    static boolean editable(String type) {
        try {
            parse(type, "0");
            return true;
        } catch (IllegalArgumentException e) {
            return type.equals("boolean") || type.equals("java.lang.Boolean")
                    || type.equals("java.lang.String") || type.equals("char") || type.equals("java.lang.Character")
                    || type.matches("java\\.lang\\.(Integer|Long|Short|Byte|Double|Float)|int|long|short|byte|double|float");
        }
    }
}
