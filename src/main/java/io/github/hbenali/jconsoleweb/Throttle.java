package io.github.hbenali.jconsoleweb;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/** Failed-login limiter: too many failures per key (client address, user name) in a minute locks that key. */
final class Throttle {
    private static final int MAX_FAILURES = 10;
    private static final long WINDOW_MS = 60_000;
    private static final int MAX_KEYS = 10_000;
    private final Map<String, Deque<Long>> failures = new HashMap<>();

    synchronized boolean blocked(String... keys) {
        long now = System.currentTimeMillis();
        for (String k : keys) {
            Deque<Long> d = failures.get(k);
            if (d == null) {
                continue;
            }
            while (!d.isEmpty() && d.peekFirst() < now - WINDOW_MS) {
                d.pollFirst();
            }
            if (d.isEmpty()) {
                failures.remove(k);
            } else if (d.size() >= MAX_FAILURES) {
                return true;
            }
        }
        return false;
    }

    synchronized void fail(String... keys) {
        long now = System.currentTimeMillis();
        if (failures.size() > MAX_KEYS) {
            failures.values().removeIf(d -> d.isEmpty() || d.peekLast() < now - WINDOW_MS);
        }
        if (failures.size() > MAX_KEYS) {
            return; // under a flood of distinct keys, do not grow without bound
        }
        for (String k : keys) {
            failures.computeIfAbsent(k, x -> new ArrayDeque<>()).addLast(now);
        }
    }
}
