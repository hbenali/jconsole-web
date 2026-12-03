package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Users file: one {@code name:hash[:admin|viewer]} per line (# comments). Re-read when the file changes,
 * so users can be added without a restart. Only hashes from {@code hash-password} are accepted.
 */
final class UserStore {
    record Entry(String hash, Boolean admin) {}

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._@+-]{1,128}");

    /**
     * The one name of an account typed at the sign-in form (or found in the users file): outer whitespace dropped,
     * lower case, plain ASCII only; null when the name does not qualify. A directory normalizes the bind DN (spaces,
     * NBSP, fullwidth letters, case), so any looser rule lets several typed names reach one LDAP account while
     * missing its users-file role, its throttle key and the --admin-user list.
     */
    static String canonical(String name) {
        if (name == null) {
            return null;
        }
        String n = name.strip();
        return NAME.matcher(n).matches() ? n.toLowerCase(Locale.ROOT) : null;
    }

    private final Path file;
    private volatile Map<String, Entry> users = Map.of();
    private volatile long loadedAt = -1;

    UserStore(String file) {
        this.file = file == null ? null : Path.of(file);
        if (this.file != null) {
            reload(); // fail at startup on a bad file
        }
    }

    boolean configured() {
        return file != null;
    }

    private synchronized void reload() {
        try {
            long m = Files.getLastModifiedTime(file).toMillis();
            if (m == loadedAt) {
                return;
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            Map<String, Entry> map = new HashMap<>();
            int n = 0;
            for (String raw : lines) {
                n++;
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                String[] p = line.split(":", 3);
                String name = canonical(p[0]);
                if (p.length < 2 || name == null || !Passwords.wellFormed(p[1])) {
                    throw new IllegalArgumentException(file + ":" + n
                            + ": expected name:hash[:admin|viewer] (name: letters, digits, . _ @ + -) with a hash from"
                            + " 'jconsole-web hash-password'");
                }
                Boolean admin = null;
                if (p.length == 3 && !p[2].isBlank()) {
                    admin = switch (p[2].strip()) {
                        case "admin" -> Boolean.TRUE;
                        case "viewer" -> Boolean.FALSE;
                        default -> throw new IllegalArgumentException(file + ":" + n + ": the role must be admin or viewer");
                    };
                }
                // names are canonical (lower case ASCII): a directory (LDAP) matches them case-insensitively, so "BOB"
                // must not slip past the role written for "bob"
                if (map.put(name, new Entry(p[1], admin)) != null) {
                    throw new IllegalArgumentException(file + ":" + n + ": duplicate user (names are case-insensitive)");
                }
            }
            users = map;
            loadedAt = m;
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot read users file " + file + ": " + e.getMessage(), e);
        }
    }

    /** The entry when the password is right, else null. Costs the same either way. */
    Entry verify(String user, char[] password) {
        try {
            reload();
        } catch (IllegalArgumentException e) {
            // keep serving the last good version when an edit leaves the file broken
        }
        String name = canonical(user);
        Entry e = name == null ? null : users.get(name);
        if (e == null) {
            Passwords.burn(password);
            return null;
        }
        return Passwords.verify(e.hash(), password) ? e : null;
    }

    /** The current entry for a name (the file is re-read when it changed), or null when the user is gone. */
    Entry find(String user) {
        try {
            reload();
        } catch (IllegalArgumentException e) {
            // keep the last good version
        }
        String name = canonical(user);
        return name == null ? null : users.get(name);
    }

    int size() {
        return users.size();
    }
}
