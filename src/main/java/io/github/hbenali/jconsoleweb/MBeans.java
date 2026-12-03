package io.github.hbenali.jconsoleweb;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.management.Attribute;
import javax.management.AttributeList;
import javax.management.MBeanAttributeInfo;
import javax.management.MBeanFeatureInfo;
import javax.management.MBeanInfo;
import javax.management.MBeanOperationInfo;
import javax.management.MBeanParameterInfo;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;

/** The JConsole "MBeans" tab: browse, read, write and invoke. */
final class MBeans {
    private MBeans() {}

    /** All MBean names, grouped by domain. */
    static List<Object> tree(MBeanServerConnection c) throws Exception {
        Map<String, List<Object>> byDomain = new TreeMap<>();
        for (ObjectName n : new TreeSet<>(c.queryNames(null, null))) {
            byDomain.computeIfAbsent(n.getDomain(), k -> new ArrayList<>())
                    .add(Json.obj("name", n.getCanonicalName(), "keys", orderedKeys(n)));
        }
        List<Object> out = new ArrayList<>();
        byDomain.forEach((d, l) -> out.add(Json.obj("domain", d, "mbeans", l)));
        return out;
    }

    /**
     * The key properties as [[key, value], ...] in the order they were written (the canonical name sorts
     * them, which would scramble hierarchies such as type=Manager,host=localhost,context=/app).
     * Quoted values may contain commas, so this is a small scanner rather than a split.
     */
    static List<Object> orderedKeys(ObjectName n) {
        String s = n.getKeyPropertyListString();
        List<Object> out = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            int eq = s.indexOf('=', i);
            if (eq < 0) {
                break;
            }
            String key = s.substring(i, eq);
            int j = eq + 1;
            if (j < s.length() && s.charAt(j) == '"') {
                j++;
                while (j < s.length() && s.charAt(j) != '"') {
                    j += s.charAt(j) == '\\' ? 2 : 1;
                }
                j = Math.min(j + 1, s.length());
            } else {
                while (j < s.length() && s.charAt(j) != ',') {
                    j++;
                }
            }
            out.add(List.of(key, s.substring(eq + 1, Math.min(j, s.length()))));
            i = j + 1;
        }
        return out;
    }

    static Map<String, Object> detail(MBeanServerConnection c, ObjectName name) throws Exception {
        return detail(c, name, WritePolicy.of(List.of(), List.of()));
    }

    /** {@code allowed} on attributes and operations: whether --allow-operation / --allow-attribute permit writing them. */
    static Map<String, Object> detail(MBeanServerConnection c, ObjectName name, WritePolicy policy) throws Exception {
        MBeanInfo info = c.getMBeanInfo(name);
        List<String> readable = new ArrayList<>();
        for (MBeanAttributeInfo a : info.getAttributes()) {
            if (a.isReadable()) {
                readable.add(a.getName());
            }
        }
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        Values.Budget budget = new Values.Budget(); // one for all attributes: they may all share one large value
        if (!readable.isEmpty()) {
            try {
                AttributeList got = c.getAttributes(name, readable.toArray(new String[0]));
                for (Attribute a : got.asList()) {
                    values.put(a.getName(), Values.toJson(a.getValue(), budget));
                }
            } catch (Exception e) {
                // fall back to one by one below
            }
            for (String a : readable) {
                if (!values.containsKey(a)) {
                    try {
                        values.put(a, Values.toJson(c.getAttribute(name, a), budget));
                    } catch (Exception e) {
                        errors.put(a, Targets.rootMessage(e));
                    }
                }
            }
        }
        List<Object> attrs = new ArrayList<>();
        for (MBeanAttributeInfo a : info.getAttributes()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", a.getName());
            m.put("type", a.getType());
            m.put("description", desc(a, a.getName()));
            m.put("readable", a.isReadable());
            m.put("writable", a.isWritable());
            m.put("editable", a.isWritable() && Values.editable(a.getType()));
            m.put("allowed", a.isWritable() && policy.maySet(name, a.getName()));
            m.put("value", values.get(a.getName()));
            m.put("error", errors.get(a.getName()));
            attrs.add(m);
        }
        List<Object> ops = new ArrayList<>();
        for (MBeanOperationInfo o : info.getOperations()) {
            List<Object> params = new ArrayList<>();
            boolean simple = true;
            for (MBeanParameterInfo p : o.getSignature()) {
                params.add(Json.obj("name", p.getName(), "type", p.getType(), "description", desc(p, p.getName())));
                simple &= Values.editable(p.getType());
            }
            ops.add(Json.obj("name", o.getName(), "returnType", o.getReturnType(), "description", desc(o, o.getName()),
                    "params", params, "invocable", simple, "impact", impact(o.getImpact()),
                    "allowed", policy.mayInvoke(name, o.getName())));
        }
        boolean broadcaster = info.getNotifications() != null && info.getNotifications().length > 0;
        if (!broadcaster) {
            try {
                broadcaster = c.isInstanceOf(name, javax.management.NotificationBroadcaster.class.getName());
            } catch (java.io.IOException e) {
                throw e;
            } catch (Exception e) {
                // cannot tell: no Notifications section
            }
        }
        Map<String, Object> out = Json.obj("name", name.getCanonicalName(), "className", info.getClassName(),
                "description", info.getDescription(), "attributes", attrs, "operations", ops);
        out.put("broadcaster", broadcaster);
        out.put("notifications", Notifications.describe(info.getNotifications()));
        return out;
    }

    private static String desc(MBeanFeatureInfo f, String own) {
        String d = f.getDescription();
        return d == null || d.equals(own) ? null : d;
    }

    private static String impact(int i) {
        return switch (i) {
            case MBeanOperationInfo.INFO -> "info";
            case MBeanOperationInfo.ACTION -> "action";
            case MBeanOperationInfo.ACTION_INFO -> "action/info";
            default -> "unknown";
        };
    }

    static Object setAttribute(MBeanServerConnection c, ObjectName name, String attr, Object input) throws Exception {
        for (MBeanAttributeInfo a : c.getMBeanInfo(name).getAttributes()) {
            if (a.getName().equals(attr)) {
                if (!a.isWritable()) {
                    throw new IllegalArgumentException("attribute is read-only");
                }
                c.setAttribute(name, new Attribute(attr, Values.parse(a.getType(), input)));
                try {
                    return Values.toJson(c.getAttribute(name, attr));
                } catch (Exception e) {
                    return null; // write-only
                }
            }
        }
        throw new IllegalArgumentException("no such attribute");
    }

    static Object invoke(MBeanServerConnection c, ObjectName name, String op, List<?> signature, List<?> params)
            throws Exception {
        List<?> sig = signature == null ? List.of() : signature;
        List<?> args = params == null ? List.of() : params;
        for (MBeanOperationInfo o : c.getMBeanInfo(name).getOperations()) {
            MBeanParameterInfo[] ps = o.getSignature();
            if (!o.getName().equals(op) || ps.length != sig.size() || ps.length != args.size()) {
                continue;
            }
            boolean same = true;
            for (int i = 0; i < ps.length; i++) {
                same &= ps[i].getType().equals(sig.get(i));
            }
            if (!same) {
                continue;
            }
            Object[] values = new Object[ps.length];
            String[] types = new String[ps.length];
            for (int i = 0; i < ps.length; i++) {
                types[i] = ps[i].getType();
                values[i] = Values.parse(types[i], args.get(i));
            }
            return Values.toJson(c.invoke(name, op, values, types));
        }
        throw new IllegalArgumentException("no such operation with that signature");
    }
}
