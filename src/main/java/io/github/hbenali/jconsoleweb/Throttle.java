package io.github.hbenali.jconsoleweb;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Failed-login limiter: too many failures per key (client address, user name) in a minute locks that key.
 *
 * <p>The tables are bounded, but a full table never stops counting. When a new key needs room, a key whose failures
 * have expired goes first, otherwise the key with the fewest failures among the oldest few, the newest of them on a
 * tie. Pushing out an account with n failures therefore takes thousands of other keys with at least n failures each
 * within the minute (each one a password check, from thousands of addresses past the per-address limit). Account
 * keys ({@code user:...}) live in their own table, so a flood of client addresses cannot touch them at all.
 */
final class Throttle {
    private static final int MAX_FAILURES = 10;
    private static final long WINDOW_MS = 60_000;
    private static final int MAX_KEYS = 10_000;
    /** How many of the least recently failed keys are looked at to choose the one to evict. */
    private static final int EVICTION_SCAN = 64;
    /** Insertion order is "last failed" order: a key is re-inserted on every failure, so the eldest is the stalest. */
    private final Map<String, Deque<Long>> accounts = new LinkedHashMap<>();
    private final Map<String, Deque<Long>> others = new LinkedHashMap<>();

    private Map<String, Deque<Long>> table(String key) {
        return key.startsWith("user:") ? accounts : others;
    }

    private static void expire(Deque<Long> d, long now) {
        while (!d.isEmpty() && d.peekFirst() < now - WINDOW_MS) {
            d.pollFirst();
        }
    }

    synchronized boolean blocked(String... keys) {
        long now = System.currentTimeMillis();
        for (String k : keys) {
            Map<String, Deque<Long>> t = table(k);
            Deque<Long> d = t.get(k);
            if (d == null) {
                continue;
            }
            expire(d, now);
            if (d.isEmpty()) {
                t.remove(k);
            } else if (d.size() >= MAX_FAILURES) {
                return true;
            }
        }
        return false;
    }

    synchronized void fail(String... keys) {
        long now = System.currentTimeMillis();
        for (String k : keys) {
            Map<String, Deque<Long>> t = table(k);
            Deque<Long> d = t.remove(k); // re-inserted below: moves to the "most recent" end
            if (d == null) {
                d = new ArrayDeque<>();
                makeRoom(t, now);
            }
            d.addLast(now);
            while (d.size() > MAX_FAILURES) {
                d.pollFirst(); // more than the limit adds nothing: keep each entry small
            }
            t.put(k, d);
        }
    }

    /** Frees one slot of a full table: an expired key among the oldest, else the oldest with the fewest failures. */
    private static void makeRoom(Map<String, Deque<Long>> t, long now) {
        if (t.size() < MAX_KEYS) {
            return;
        }
        String victim = null;
        int fewest = Integer.MAX_VALUE;
        Iterator<Map.Entry<String, Deque<Long>>> it = t.entrySet().iterator();
        for (int i = 0; i < EVICTION_SCAN && it.hasNext(); i++) {
            Map.Entry<String, Deque<Long>> e = it.next();
            expire(e.getValue(), now);
            int n = e.getValue().size();
            if (n <= fewest) { // among keys alike the newest goes: the eldest is the one an attacker tries to push out
                fewest = n;
                victim = e.getKey();
                if (n == 0) {
                    break;
                }
            }
        }
        t.remove(victim);
    }
}
