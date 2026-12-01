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
    private static final int MAX_STRING = 20_000;

    private Values() {}

    /** Upper bound on the values of one conversion, however the structure is shaped or shared. */
    private static final int MAX_NODES = 20_000;
    private static final String TOO_LARGE = "(truncated: too large)";

    static Object toJson(Object v) {
        return toJson(v, 0, new int[] {MAX_NODES});
    }

    private static Object toJson(Object v, int depth, int[] budget) {
        if (--budget[0] < 0) {
            return TOO_LARGE;
        }
        if (v == null || v instanceof Boolean || v instanceof Number) {
            return v;
        }
        if (v instanceof CharSequence || v instanceof Character || v instanceof Enum<?>) {
            return cut(v.toString());
        }
        if (depth >= MAX_DEPTH) {
            return cut(String.valueOf(v));
        }
        if (v instanceof Date d) {
            return d.toInstant().toString();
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
                if (budget[0] <= 0) {
                    out.put("...", TOO_LARGE);
                    break;
                }
                if (out.size() >= MAX_ITEMS) {
                    break;
                }
                out.put(String.valueOf(e.getKey()), toJson(e.getValue(), depth + 1, budget));
            }
            return out;
        }
        if (v instanceof Collection<?> c) {
            List<Object> out = new ArrayList<>();
            for (Object o : c) {
                if (budget[0] <= 0) {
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
                if (budget[0] <= 0) {
                    out.add(TOO_LARGE);
                    break;
                }
                out.add(toJson(Array.get(v, i), depth + 1, budget));
            }
            return out;
        }
        return cut(String.valueOf(v));
    }

    private static String cut(String s) {
        return s.length() > MAX_STRING ? s.substring(0, MAX_STRING) + "... (truncated)" : s;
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
