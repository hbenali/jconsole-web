package io.github.hbenali.jconsoleweb;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal JSON writer and parser (maps, lists, strings, numbers, booleans, null). */
final class Json {
    private static final int MAX_DEPTH = 32;
    /** No response is larger than this (characters): whatever a monitored JVM sends, the server does not run out of memory. */
    static final int MAX_OUTPUT = 16 * 1024 * 1024;
    private static final long JS_SAFE = 9007199254740991L; // 2^53 - 1

    private Json() {}

    // ---- writer -----------------------------------------------------------

    /** Writes a value; throws IllegalStateException("the response is too large") beyond {@link #MAX_OUTPUT}. */
    static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value);
        return sb.toString();
    }

    private static void bound(StringBuilder sb) {
        if (sb.length() > MAX_OUTPUT) {
            throw new IllegalStateException("the response is too large");
        }
    }

    static void write(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String s) {
            quote(sb, s);
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                sb.append("null");
            } else {
                sb.append(v);
            }
        } else if (v instanceof Long l && (l > JS_SAFE || l < -JS_SAFE)) {
            // beyond 2^53 a JS number would silently lose digits: send a string (Math.abs(Long.MIN_VALUE) is negative)
            sb.append('"').append(l).append('"');
        } else if (v instanceof java.math.BigInteger || v instanceof java.math.BigDecimal) {
            sb.append('"').append(v).append('"'); // arbitrary precision: JS would round it
        } else if (v instanceof Integer || v instanceof Short || v instanceof Byte || v instanceof Long || v instanceof Boolean) {
            sb.append(v);
        } else if (v instanceof java.util.concurrent.atomic.AtomicLong || v instanceof java.util.concurrent.atomic.AtomicInteger
                || v instanceof java.util.concurrent.atomic.LongAdder || v instanceof java.util.concurrent.atomic.LongAccumulator) {
            // integral, and printed from their long value (beyond 2^53 a string, as for Long)
            long l = ((Number) v).longValue();
            if (l > JS_SAFE || l < -JS_SAFE) {
                sb.append('"').append(l).append('"');
            } else {
                sb.append(l);
            }
        } else if (v instanceof Number n) {
            // DoubleAdder and other Number types: their double value, never their own toString()
            double d = n.doubleValue();
            sb.append(Double.isNaN(d) || Double.isInfinite(d) ? "null" : Double.toString(d));
        } else if (v instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                quote(sb, String.valueOf(e.getKey()));
                sb.append(':');
                write(sb, e.getValue());
                bound(sb);
            }
            sb.append('}');
        } else if (v instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object o : it) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                write(sb, o);
                bound(sb);
            }
            sb.append(']');
        } else {
            quote(sb, v.toString());
        }
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    // escape controls and the JS line separators so output is safe anywhere
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        bound(sb);
    }

    /** Insertion-ordered map builder: {@code Json.obj("a", 1, "b", 2)}. */
    static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    // ---- parser -----------------------------------------------------------

    static final class ParseException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ParseException(String message) {
            super(message);
        }
    }

    static Object parse(String text) {
        Parser p = new Parser(text);
        p.ws();
        Object v = p.value(0);
        p.ws();
        if (p.i != text.length()) {
            throw new ParseException("trailing data at " + p.i);
        }
        return v;
    }

    private static final class Parser {
        final String s;
        int i;

        Parser(String s) {
            this.s = s;
        }

        void ws() {
            while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
        }

        Object value(int depth) {
            if (depth > MAX_DEPTH) {
                throw new ParseException("too deeply nested");
            }
            if (i >= s.length()) {
                throw new ParseException("unexpected end");
            }
            char c = s.charAt(i);
            switch (c) {
                case '{':
                    return object(depth);
                case '[':
                    return array(depth);
                case '"':
                    return string();
                case 't':
                    return literal("true", Boolean.TRUE);
                case 'f':
                    return literal("false", Boolean.FALSE);
                case 'n':
                    return literal("null", null);
                default:
                    return number();
            }
        }

        Object literal(String word, Object result) {
            if (!s.startsWith(word, i)) {
                throw new ParseException("bad literal at " + i);
            }
            i += word.length();
            return result;
        }

        Object number() {
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            if (start == i) {
                throw new ParseException("unexpected character at " + i);
            }
            String n = s.substring(start, i);
            try {
                if (n.indexOf('.') < 0 && n.indexOf('e') < 0 && n.indexOf('E') < 0) {
                    return Long.parseLong(n);
                }
                return Double.parseDouble(n);
            } catch (NumberFormatException e) {
                throw new ParseException("bad number at " + start);
            }
        }

        String string() {
            i++; // opening quote
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (i >= s.length()) {
                    throw new ParseException("unterminated string");
                }
                char c = s.charAt(i++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                if (i >= s.length()) {
                    throw new ParseException("unterminated escape");
                }
                char e = s.charAt(i++);
                switch (e) {
                    case '"', '\\', '/' -> sb.append(e);
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (i + 4 > s.length()) {
                            throw new ParseException("bad unicode escape");
                        }
                        try {
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        } catch (NumberFormatException ex) {
                            throw new ParseException("bad unicode escape");
                        }
                        i += 4;
                    }
                    default -> throw new ParseException("bad escape \\" + e);
                }
            }
        }

        List<Object> array(int depth) {
            i++;
            List<Object> out = new ArrayList<>();
            ws();
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
                return out;
            }
            while (true) {
                ws();
                out.add(value(depth + 1));
                ws();
                if (i >= s.length()) {
                    throw new ParseException("unterminated array");
                }
                char c = s.charAt(i++);
                if (c == ']') {
                    return out;
                }
                if (c != ',') {
                    throw new ParseException("expected , or ] at " + (i - 1));
                }
            }
        }

        Map<String, Object> object(int depth) {
            i++;
            Map<String, Object> out = new LinkedHashMap<>();
            ws();
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
                return out;
            }
            while (true) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') {
                    throw new ParseException("expected string key at " + i);
                }
                String key = string();
                ws();
                if (i >= s.length() || s.charAt(i++) != ':') {
                    throw new ParseException("expected : at " + (i - 1));
                }
                ws();
                out.put(key, value(depth + 1));
                ws();
                if (i >= s.length()) {
                    throw new ParseException("unterminated object");
                }
                char c = s.charAt(i++);
                if (c == '}') {
                    return out;
                }
                if (c != ',') {
                    throw new ParseException("expected , or } at " + (i - 1));
                }
            }
        }
    }
}
