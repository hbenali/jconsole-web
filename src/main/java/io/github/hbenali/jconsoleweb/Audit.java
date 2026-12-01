package io.github.hbenali.jconsoleweb;

import java.time.Instant;
import java.util.function.Consumer;

/**
 * One line per security-relevant event on standard error: sign-ins (and failures), writes to monitored JVMs, refused
 * writes. Values that were written are never logged (they can be secrets); everything that comes from a client is
 * reduced to printable ASCII so a request cannot forge log lines.
 */
final class Audit {
    private static volatile Consumer<String> sink = System.err::println;

    private Audit() {}

    /** Tests replace the sink; null restores standard error. */
    static void sink(Consumer<String> s) {
        sink = s == null ? System.err::println : s;
    }

    static void event(String type, String user, String client, String detail) {
        sink.accept(Instant.now() + " audit event=" + clean(type) + " user=" + clean(user) + " ip=" + clean(client)
                + (detail == null || detail.isEmpty() ? "" : " " + clean(detail)));
    }

    static String clean(String s) {
        if (s == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder(Math.min(s.length(), 300));
        for (int i = 0; i < s.length() && sb.length() < 300; i++) {
            char c = s.charAt(i);
            sb.append(c >= 0x20 && c < 0x7f ? c : '?');
        }
        return sb.toString();
    }
}
