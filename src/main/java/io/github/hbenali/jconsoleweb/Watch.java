package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.management.Attribute;
import javax.management.AttributeList;
import javax.management.InstanceNotFoundException;
import javax.management.JMException;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

/**
 * Watched attributes: the numbers behind the charts a user adds from the MBeans tab. One request reads every watched
 * attribute of a JVM, one getAttributes call per MBean; only numbers (and booleans, as 0 and 1) come back.
 */
final class Watch {
    private Watch() {}

    /** Attributes read per request, at most (the page asks for 8 charts of up to 4 items each). */
    static final int MAX_ITEMS = 32;
    /** How long one read may take. */
    static final long CALL_MS = 10_000;
    /** Characters of an attribute or item name. */
    static final int MAX_NAME = 200;

    /** One number to read: an attribute, or one item of a composite attribute (HeapMemoryUsage, used). */
    record Item(ObjectName name, String attribute, String key) {}

    /** The {@code q} parameter: a JSON array of {name, attribute, key?}. Anything else is a 400. */
    static List<Item> parse(String q) {
        if (q == null || q.isEmpty()) {
            throw new IllegalArgumentException("q: a JSON array of {name, attribute, key}");
        }
        if (q.length() > 16 * 1024) {
            throw new IllegalArgumentException("q: too long");
        }
        if (!(Json.parse(q) instanceof List<?> l) || l.isEmpty() || l.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("q: a JSON array of 1 to " + MAX_ITEMS + " attributes");
        }
        List<Item> out = new ArrayList<>();
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("name") instanceof String n) || !(m.get("attribute") instanceof String a)
                    || !word(a) || (m.get("key") != null && !(m.get("key") instanceof String k && word(k)))) {
                throw new IllegalArgumentException("q: each entry needs a name and an attribute (and an optional key)");
            }
            out.add(new Item(WebServer.objectName(n), a, (String) m.get("key")));
        }
        return out;
    }

    private static boolean word(String s) {
        return !s.isEmpty() && s.length() <= MAX_NAME;
    }

    /** The values, in the order asked: {"value": number} or {"error": why}. A lost connection is thrown. */
    static Map<String, Object> read(MBeanServerConnection c, List<Item> items) throws IOException {
        Map<ObjectName, Set<String>> byMBean = new LinkedHashMap<>();
        for (Item i : items) {
            byMBean.computeIfAbsent(i.name(), k -> new LinkedHashSet<>()).add(i.attribute());
        }
        Map<ObjectName, Map<String, Object>> got = new LinkedHashMap<>();
        Map<ObjectName, String> failed = new LinkedHashMap<>();
        for (Map.Entry<ObjectName, Set<String>> e : byMBean.entrySet()) {
            try {
                AttributeList al = c.getAttributes(e.getKey(), e.getValue().toArray(new String[0]));
                Map<String, Object> values = new LinkedHashMap<>();
                for (Object o : al) {
                    if (o instanceof Attribute a) {
                        values.put(a.getName(), a.getValue());
                    }
                }
                got.put(e.getKey(), values);
            } catch (InstanceNotFoundException ex) {
                failed.put(e.getKey(), "no such MBean");
            } catch (JMException | RuntimeException ex) {
                failed.put(e.getKey(), "cannot read: " + Targets.rootMessage(ex));
            }
        }
        List<Object> values = new ArrayList<>();
        for (Item i : items) {
            String err = failed.get(i.name());
            if (err != null) {
                values.add(Json.obj("error", err));
                continue;
            }
            Map<String, Object> m = got.get(i.name());
            if (!m.containsKey(i.attribute())) {
                values.add(Json.obj("error", "cannot read this attribute"));
                continue;
            }
            Object v = m.get(i.attribute());
            if (i.key() != null) {
                v = v instanceof CompositeData cd && cd.containsKey(i.key()) ? cd.get(i.key()) : null;
            }
            Number n = number(v);
            values.add(n == null ? Json.obj("error", "not a number") : Json.obj("value", n));
        }
        return Json.obj("ts", System.currentTimeMillis(), "values", values);
    }

    /** A plottable number: whole and finite decimal numbers, booleans as 0 and 1; anything else is null. */
    static Number number(Object o) {
        if (o instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (o instanceof Long || o instanceof Integer || o instanceof Short || o instanceof Byte) {
            return (Number) o;
        }
        if ((o instanceof Double || o instanceof Float) && Double.isFinite(((Number) o).doubleValue())) {
            return (Number) o;
        }
        if (o instanceof java.util.concurrent.atomic.AtomicLong a) {
            return a.get();
        }
        if (o instanceof java.util.concurrent.atomic.AtomicInteger a) {
            return a.get();
        }
        return null;
    }
}
