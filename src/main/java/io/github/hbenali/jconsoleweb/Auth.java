package io.github.hbenali.jconsoleweb;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Who is calling: sessions, token, password, trusted-proxy header and OIDC identities. */
final class Auth {
    /** A signed-in user. {@code admin} may write when --allow-write is on. */
    record Principal(String name, boolean admin) {}

    /** A failure with an HTTP status and a message that is safe to show. */
    static final class AuthException extends Exception {
        private static final long serialVersionUID = 1L;
        final int status;

        AuthException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    static final long SESSION_MS = 12L * 3600 * 1000;
    private static final SecureRandom RANDOM = new SecureRandom();

    final Config cfg;
    final String mode;
    final Throttle throttle = new Throttle();
    final UserStore users;
    final Ldap ldap;
    final Oidc oidc; // null unless --auth oidc
    private final byte[] tokenDigest;
    private final List<Cidr> proxies = new ArrayList<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    private record Session(Principal who, long expires) {}

    Auth(Config cfg) {
        this.cfg = cfg;
        this.mode = cfg.auth;
        this.tokenDigest = cfg.token == null ? null : sha256(cfg.token);
        this.users = new UserStore(cfg.usersFile);
        this.ldap = new Ldap(cfg.ldapUrl, cfg.ldapDnTemplate);
        for (String p : cfg.trustedProxies) {
            proxies.add(Cidr.parse(p));
        }
        this.oidc = mode.equals("oidc") ? new Oidc(cfg, cfg.oidcClientSecret) : null;
    }

    /** Whether the mode keeps a server-side session behind a cookie. */
    boolean usesSessions() {
        return mode.equals("token") || mode.equals("form") || mode.equals("oidc") || mode.equals("basic");
    }

    boolean canSignOut() {
        return mode.equals("token") || mode.equals("form") || mode.equals("oidc");
    }

    boolean isAdmin(String name, Boolean fromFile) {
        if (fromFile != null) {
            return fromFile;
        }
        return cfg.adminUsers.isEmpty() || cfg.adminUsers.contains(name);
    }

    // ---- sessions ---------------------------------------------------------

    String newSession(Principal p) {
        long now = System.currentTimeMillis();
        if (sessions.size() > 500) {
            sessions.values().removeIf(s -> s.expires < now);
        }
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        sessions.put(id, new Session(p, now + SESSION_MS));
        return id;
    }

    Principal fromSession(String id) {
        if (id == null) {
            return null;
        }
        Session s = sessions.get(id);
        if (s == null) {
            return null;
        }
        if (s.expires < System.currentTimeMillis()) {
            sessions.remove(id);
            return null;
        }
        return s.who;
    }

    void endSession(String id) {
        if (id != null) {
            sessions.remove(id);
        }
    }

    // ---- credentials ------------------------------------------------------

    /** Token mode. Counts failures per client address. */
    Principal verifyToken(String candidate, String client) throws AuthException {
        if (throttle.blocked("ip:" + client)) {
            throw new AuthException(429, "too many failed attempts, wait a minute");
        }
        if (candidate != null && tokenDigest != null && MessageDigest.isEqual(sha256(candidate), tokenDigest)) {
            return new Principal("token", isAdmin("token", null));
        }
        throttle.fail("ip:" + client);
        return null;
    }

    /** Bearer token on API calls (token mode only); does not count failures to keep probes cheap to ignore. */
    boolean bearerOk(String candidate) {
        return tokenDigest != null && MessageDigest.isEqual(sha256(candidate), tokenDigest);
    }

    /** Form and basic modes: users file first, then LDAP. */
    Principal verifyPassword(String user, String password, String client) throws AuthException {
        if (user == null || password == null || user.isEmpty() || user.length() > 128 || password.length() > 1024) {
            throw new AuthException(401, "wrong user name or password");
        }
        String ukey = "user:" + user.toLowerCase(Locale.ROOT);
        if (throttle.blocked("ip:" + client, ukey)) {
            throw new AuthException(429, "too many failed attempts, wait a minute");
        }
        char[] pw = password.toCharArray();
        try {
            if (users.configured()) {
                UserStore.Entry e = users.verify(user, pw);
                if (e != null) {
                    return new Principal(user, isAdmin(user, e.admin()));
                }
            }
            if (ldap.configured() && ldap.bind(user, pw)) {
                return new Principal(user, isAdmin(user, null));
            }
        } finally {
            java.util.Arrays.fill(pw, '\0');
        }
        throttle.fail("ip:" + client, ukey);
        throw new AuthException(401, "wrong user name or password");
    }

    /** Basic mode: parses the Authorization header. Null when it is absent or not Basic. */
    Principal verifyBasic(String header, String client) throws AuthException {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
            return null;
        }
        String decoded;
        try {
            decoded = new String(Base64.getDecoder().decode(header.substring(6).strip()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
        int colon = decoded.indexOf(':');
        if (colon < 0) {
            return null;
        }
        return verifyPassword(decoded.substring(0, colon), decoded.substring(colon + 1), client);
    }

    /** Header mode: the user name set by a trusted reverse proxy. */
    Principal fromHeader(InetAddress remote, com.sun.net.httpserver.Headers headers) throws AuthException {
        boolean trusted = false;
        for (Cidr c : proxies) {
            if (c.contains(remote)) {
                trusted = true;
                break;
            }
        }
        if (!trusted) {
            throw new AuthException(403, "requests must come through the trusted reverse proxy");
        }
        List<String> values = headers.get(cfg.authHeader);
        if (values == null || values.isEmpty()) {
            throw new AuthException(401, "the proxy did not send the " + cfg.authHeader + " header");
        }
        if (values.size() != 1) {
            throw new AuthException(400, "ambiguous " + cfg.authHeader + " header");
        }
        String v = values.get(0).strip();
        if (!v.matches("[\\w.@+\\-\\\\/ ]{1,128}")) {
            throw new AuthException(400, "invalid user name in " + cfg.authHeader);
        }
        if (!cfg.allowedUsers.isEmpty() && !cfg.allowedUsers.contains(v.toLowerCase(Locale.ROOT))) {
            throw new AuthException(403, "your account is not allowed to use this console");
        }
        return new Principal(v, isAdmin(v, null));
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
