package io.github.hbenali.jconsoleweb;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Who is calling: sessions, token, password, trusted-proxy header and OIDC identities. */
final class Auth {
    /** The {@code credential} of a directory (LDAP) sign-in: its role is re-read from the users file like a file sign-in. */
    static final String LDAP_CREDENTIAL = "(ldap)";

    /**
     * A signed-in user. {@code admin} may write when --allow-write is on. {@code credential} is the users-file hash a
     * form sign-in was checked against, {@link #LDAP_CREDENTIAL} for a directory sign-in, null for other sign-ins: a
     * users-file session is only honoured while that user still exists with the same hash, and both follow role
     * changes in the users file.
     */
    record Principal(String name, boolean admin, String credential) {
        Principal(String name, boolean admin) {
            this(name, admin, null);
        }
    }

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
    Ldap ldap; // replaceable in tests
    final Oidc oidc; // null unless --auth oidc
    private final byte[] tokenDigest;
    /** Digest of the /metrics bearer token; null when the endpoint is off. */
    private final byte[] metricsDigest;
    private final List<Cidr> proxies = new ArrayList<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final java.util.Set<String> adminCanonical = new java.util.HashSet<>();

    private record Session(Principal who, long expires) {}

    Auth(Config cfg) {
        this.cfg = cfg;
        this.mode = cfg.auth;
        this.tokenDigest = cfg.token == null ? null : sha256(cfg.token);
        this.metricsDigest = cfg.metricsToken == null ? null : sha256(cfg.metricsToken);
        this.users = new UserStore(cfg.usersFile);
        this.ldap = new Ldap(cfg.ldapUrl, cfg.ldapDnTemplate);
        for (String a : cfg.adminUsers) {
            String c = UserStore.canonical(a);
            if (c != null) {
                adminCanonical.add(c);
            }
        }
        for (String p : cfg.trustedProxies) {
            proxies.add(Cidr.parse(p));
        }
        this.oidc = mode.equals("oidc") ? new Oidc(cfg, cfg.oidcClientSecret) : null;
    }

    boolean canSignOut() {
        return mode.equals("token") || mode.equals("form") || mode.equals("oidc");
    }

    /**
     * Header, OIDC and token principals: --admin-user matches the name exactly. No case folding here: those names come
     * from other systems where "Admin" and "admin" may be two accounts, and Unicode folding maps e.g. KELVIN SIGN to 'k'.
     */
    boolean isAdmin(String name, Boolean fromFile) {
        if (fromFile != null) {
            return fromFile;
        }
        return cfg.adminUsers.isEmpty() || cfg.adminUsers.contains(name);
    }

    /** Form/basic principals carry a canonical name (UserStore.canonical), so --admin-user is canonicalized too. */
    private boolean isAdminCanonical(String canonicalName, Boolean fromFile) {
        if (fromFile != null) {
            return fromFile;
        }
        return cfg.adminUsers.isEmpty() || adminCanonical.contains(canonicalName);
    }

    /** Lower-cases A-Z only: no Unicode case mapping can turn another account's name into an ASCII one. */
    static String foldAscii(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return sb.toString();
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
        Principal p = current(s.who);
        if (p == null) {
            sessions.remove(id);
        }
        return p;
    }

    /**
     * A remembered sign-in (session or cached basic header) as it stands now, or null when it no longer holds. A
     * users-file sign-in lives only as long as its entry (removed user or new password end it); users-file and LDAP
     * sign-ins both take the role the users file gives now.
     */
    private Principal current(Principal p) {
        if (LDAP_CREDENTIAL.equals(p.credential())) {
            // the directory checked the password at sign-in; the users file still decides the role, now
            UserStore.Entry e = users.configured() ? users.find(p.name()) : null;
            boolean admin = isAdminCanonical(p.name(), e == null ? null : e.admin());
            return admin == p.admin() ? p : new Principal(p.name(), admin, p.credential());
        }
        if (p.credential() != null) {
            UserStore.Entry e = users.find(p.name());
            if (e == null || !e.hash().equals(p.credential())) {
                return null;
            }
            boolean admin = isAdminCanonical(p.name(), e.admin());
            if (admin != p.admin()) {
                return new Principal(p.name(), admin, p.credential());
            }
        }
        return p;
    }

    void endSession(String id) {
        if (id != null) {
            sessions.remove(id);
        }
    }

    // ---- credentials ------------------------------------------------------

    /** Token mode. Counts failures per client address. */
    Principal verifyToken(String candidate, String client) throws AuthException {
        if (throttle.blocked(ipKey(client))) {
            throw new AuthException(429, "too many failed attempts, wait a minute");
        }
        if (candidate != null && tokenDigest != null && MessageDigest.isEqual(sha256(candidate), tokenDigest)) {
            Audit.event("login", "token", client, "mode=token");
            return new Principal("token", isAdmin("token", null));
        }
        throttle.fail(ipKey(client));
        Audit.event("login-failed", "-", client, "mode=token");
        return null;
    }

    /** Bearer token on API calls (token mode only). Wrong tokens count as failures, like the sign-in form. */
    boolean bearerOk(String candidate, String client) throws AuthException {
        if (throttle.blocked(ipKey(client))) {
            throw new AuthException(429, "too many failed attempts, wait a minute");
        }
        if (tokenDigest != null && MessageDigest.isEqual(sha256(candidate), tokenDigest)) {
            return true;
        }
        throttle.fail(ipKey(client));
        Audit.event("login-failed", "-", client, "mode=token-bearer");
        return false;
    }

    /**
     * GET /metrics: only {@code Authorization: Bearer <metrics token>}, in every mode (no session, no Basic, no UI
     * token). A wrong token counts against the client address (apart from sign-ins) and is audited; a request without
     * a bearer token is refused without counting (a scraper missing its configuration is not guessing).
     */
    boolean metricsBearerOk(String authorization, String client) throws AuthException {
        // its own count: a scraper with a stale token must not lock UI sign-ins from its address, nor the other way round
        String key = "metrics:" + throttleAddress(client);
        if (throttle.blocked(key)) {
            throw new AuthException(429, "too many failed attempts, wait a minute");
        }
        if (metricsDigest == null || authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        if (MessageDigest.isEqual(sha256(authorization.substring(7).strip()), metricsDigest)) {
            return true;
        }
        throttle.fail(key);
        Audit.event("login-failed", "-", client, "mode=metrics");
        return false;
    }

    /** Form and basic modes: users file first, then LDAP. */
    Principal verifyPassword(String typed, String password, String client) throws AuthException {
        // one canonical name per account for the file, LDAP, throttle key, audit and admin checks (UserStore.canonical)
        String user = UserStore.canonical(typed);
        if (user == null && typed != null && !typed.isEmpty()) {
            Audit.event("login-failed", "-", client, "mode=" + mode + " reason=invalid user name");
        }
        if (user == null || password == null || password.length() > 1024) {
            throw new AuthException(401, "wrong user name or password");
        }
        String ukey = "user:" + user;
        if (throttle.blocked(ipKey(client), ukey)) {
            Audit.event("login-blocked", user, client, "mode=" + mode);
            throw new AuthException(429, "too many failed attempts, wait a minute");
        }
        char[] pw = password.toCharArray();
        try {
            if (users.configured()) {
                UserStore.Entry e = users.verify(user, pw);
                if (e != null) {
                    Audit.event("login", user, client, "mode=" + mode + " source=users-file");
                    return new Principal(user, isAdminCanonical(user, e.admin()), e.hash());
                }
            }
            if (ldap.configured() && ldap.bind(user, pw)) {
                Audit.event("login", user, client, "mode=" + mode + " source=ldap");
                // an explicit role in the users file also applies when the password was accepted by LDAP
                UserStore.Entry fileEntry = users.configured() ? users.find(user) : null;
                return new Principal(user, isAdminCanonical(user, fileEntry == null ? null : fileEntry.admin()), LDAP_CREDENTIAL);
            }
        } finally {
            java.util.Arrays.fill(pw, '\0');
        }
        throttle.fail(ipKey(client), ukey);
        Audit.event("login-failed", user, client, "mode=" + mode);
        throw new AuthException(401, "wrong user name or password");
    }

    private record Cached(Principal who, long expires) {}

    private final Map<String, Cached> basicCache = new ConcurrentHashMap<>();
    private static final long BASIC_CACHE_MS = 60_000;

    /**
     * Basic mode: parses the Authorization header. Null when it is absent or not Basic. A successful check is
     * remembered for a minute under the hash of the header, so polling clients do not pay for PBKDF2 on every request
     * and no server-side session is created for them.
     */
    Principal verifyBasic(String header, String client) throws AuthException {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
            return null;
        }
        String key = Base64.getEncoder().encodeToString(sha256(header));
        long now = System.currentTimeMillis();
        Cached c = basicCache.get(key);
        if (c != null && c.expires > now) {
            Principal p = current(c.who); // role changes and removed users apply now, not when the entry expires
            if (p != null) {
                return p;
            }
            basicCache.remove(key); // the password changed: check the header again (it fails, and is counted)
        }
        Principal p = checkBasic(header, client);
        if (p != null) {
            if (basicCache.size() > 1000) {
                basicCache.values().removeIf(x -> x.expires < now);
            }
            if (basicCache.size() <= 1000) {
                basicCache.put(key, new Cached(p, now + BASIC_CACHE_MS));
            }
        }
        return p;
    }

    private Principal checkBasic(String header, String client) throws AuthException {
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
        if (!isProxy(remote)) {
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
        if (!cfg.allowedUsers.isEmpty() && !cfg.allowedUsers.contains(foldAscii(v))) {
            throw new AuthException(403, "your account is not allowed to use this console");
        }
        return new Principal(v, isAdmin(v, null));
    }

    /**
     * The address to count failed logins against. Behind a trusted proxy that is the nearest address in
     * X-Forwarded-For that is not itself a trusted proxy (so a client cannot pick its own key by sending the header);
     * otherwise the peer address.
     */
    String clientAddress(InetAddress peer, com.sun.net.httpserver.Headers headers) {
        if (!isProxy(peer)) {
            return peer.getHostAddress();
        }
        List<String> xff = headers.get("X-Forwarded-For");
        if (xff == null || xff.isEmpty()) {
            return peer.getHostAddress();
        }
        String[] hops = String.join(",", xff).split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String h = hops[i].strip();
            if (!h.matches("[0-9A-Fa-f:.]{2,45}")) {
                return peer.getHostAddress(); // not an address literal: do not trust it
            }
            try {
                InetAddress a = InetAddress.getByName(h);
                if (!isProxy(a)) {
                    return a.getHostAddress();
                }
            } catch (java.net.UnknownHostException e) {
                return peer.getHostAddress();
            }
        }
        return peer.getHostAddress();
    }

    /**
     * The address failed logins are counted against: an IPv6 client is keyed by its /64, since one host usually owns
     * a whole /64 and could otherwise pick a new address for every guess.
     */
    static String throttleAddress(String client) {
        if (client == null || client.indexOf(':') < 0) {
            return client;
        }
        try {
            byte[] a = InetAddress.getByName(client).getAddress();
            if (a.length != 16) {
                return client;
            }
            java.util.Arrays.fill(a, 8, 16, (byte) 0);
            return InetAddress.getByAddress(a).getHostAddress() + "/64";
        } catch (java.net.UnknownHostException e) {
            return client;
        }
    }

    static String ipKey(String client) {
        return "ip:" + throttleAddress(client);
    }

    boolean isProxy(InetAddress a) {
        for (Cidr c : proxies) {
            if (c.contains(a)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
