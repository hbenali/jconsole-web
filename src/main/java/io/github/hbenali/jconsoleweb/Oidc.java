package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenID Connect relying party: authorization code flow with PKCE and a nonce.
 *
 * <p>The ID token is received directly from the token endpoint over TLS, which OpenID Connect Core 3.1.3.7
 * accepts in place of verifying its signature; issuer, audience, expiry and nonce are still checked.
 * For that reason plain http endpoints are only accepted on loopback (for local identity providers).
 */
final class Oidc {
    /** Safe to show to the user. */
    static final class OidcException extends Exception {
        private static final long serialVersionUID = 1L;

        OidcException(String message) {
            super(message);
        }
    }

    record Login(String redirectUrl, String state) {}

    private record Pending(String nonce, String verifier, long expires) {}

    private static final long PENDING_MS = 10 * 60 * 1000L;
    private static final int MAX_BODY = 1 << 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Config cfg;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<String, Pending> pending = new HashMap<>();
    private final String redirectUri;
    private final String clientSecret;
    private volatile Map<String, Object> discovery;
    private volatile long discoveredAt;

    Oidc(Config cfg, String clientSecret) {
        this.cfg = cfg;
        this.clientSecret = clientSecret;
        this.redirectUri = cfg.publicUrl.replaceAll("/+$", "") + "/oidc/callback";
    }

    static boolean secureOrLoopback(String url) {
        URI u = URI.create(url);
        String h = u.getHost() == null ? "" : u.getHost();
        return "https".equals(u.getScheme())
                || ("http".equals(u.getScheme()) && (h.equals("localhost") || h.equals("127.0.0.1") || h.equals("[::1]") || h.equals("::1")));
    }

    private Map<String, Object> discover() throws OidcException {
        Map<String, Object> d = discovery;
        if (d != null && System.currentTimeMillis() - discoveredAt < 3_600_000L) {
            return d;
        }
        String issuer = cfg.oidcIssuer.replaceAll("/+$", "");
        Map<String, Object> doc = getJson(issuer + "/.well-known/openid-configuration");
        if (!issuer.equals(String.valueOf(doc.get("issuer")).replaceAll("/+$", ""))) {
            throw new OidcException("the identity provider reports a different issuer");
        }
        for (String k : List.of("authorization_endpoint", "token_endpoint")) {
            if (!(doc.get(k) instanceof String s) || !secureOrLoopback(s)) {
                throw new OidcException("the identity provider's " + k + " is missing or not https");
            }
        }
        discovery = doc;
        discoveredAt = System.currentTimeMillis();
        return doc;
    }

    /** Starts a login: returns where to send the browser and the state to bind it to. */
    Login begin() throws OidcException {
        Map<String, Object> d = discover();
        String state = random(24);
        String nonce = random(24);
        String verifier = random(48);
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier));
        synchronized (pending) {
            long now = System.currentTimeMillis();
            pending.values().removeIf(p -> p.expires < now);
            if (pending.size() > 500) {
                throw new OidcException("too many logins in progress, try again in a minute");
            }
            pending.put(state, new Pending(nonce, verifier, now + PENDING_MS));
        }
        String url = d.get("authorization_endpoint") + (String.valueOf(d.get("authorization_endpoint")).contains("?") ? "&" : "?")
                + "response_type=code"
                + "&client_id=" + enc(cfg.oidcClientId)
                + "&redirect_uri=" + enc(redirectUri)
                + "&scope=" + enc(cfg.oidcScopes)
                + "&state=" + enc(state)
                + "&nonce=" + enc(nonce)
                + "&code_challenge=" + enc(challenge)
                + "&code_challenge_method=S256";
        return new Login(url, state);
    }

    /** Completes a login; returns the user name and the claims that were checked. */
    Map<String, Object> complete(String code, String state) throws OidcException {
        Pending p;
        synchronized (pending) {
            p = pending.remove(state);
        }
        if (p == null || p.expires < System.currentTimeMillis()) {
            throw new OidcException("the login expired or was already used, start again");
        }
        Map<String, Object> d = discover();
        String form = "grant_type=authorization_code"
                + "&code=" + enc(code)
                + "&redirect_uri=" + enc(redirectUri)
                + "&client_id=" + enc(cfg.oidcClientId)
                + "&code_verifier=" + enc(p.verifier)
                + (clientSecret != null ? "&client_secret=" + enc(clientSecret) : "");
        Map<String, Object> tok = postForm(String.valueOf(d.get("token_endpoint")), form);
        if (!(tok.get("id_token") instanceof String jwt)) {
            throw new OidcException("the identity provider returned no ID token");
        }
        Map<String, Object> claims = claims(jwt);
        long now = System.currentTimeMillis() / 1000;
        if (!cfg.oidcIssuer.replaceAll("/+$", "").equals(String.valueOf(claims.get("iss")).replaceAll("/+$", ""))) {
            throw new OidcException("the ID token has the wrong issuer");
        }
        Object aud = claims.get("aud");
        boolean audOk = aud instanceof String s ? s.equals(cfg.oidcClientId)
                : aud instanceof List<?> l && l.contains(cfg.oidcClientId);
        if (!audOk) {
            throw new OidcException("the ID token is for another client");
        }
        if (aud instanceof List<?> l && l.size() > 1 && !cfg.oidcClientId.equals(claims.get("azp"))) {
            throw new OidcException("the ID token has an unexpected authorized party");
        }
        if (!(claims.get("exp") instanceof Number exp) || exp.longValue() + 60 < now) {
            throw new OidcException("the ID token has expired");
        }
        if (!MessageDigest.isEqual(String.valueOf(claims.get("nonce")).getBytes(StandardCharsets.UTF_8),
                p.nonce.getBytes(StandardCharsets.UTF_8))) {
            throw new OidcException("the ID token nonce does not match");
        }
        return claims;
    }

    /** Applies --allowed-user / --allowed-email-domain / --allowed-group; returns the display name. */
    String authorize(Map<String, Object> claims) throws OidcException {
        // an e-mail address only counts when the provider says it verified it (a missing claim is not a yes)
        boolean emailVerified = Boolean.TRUE.equals(claims.get("email_verified"));
        String name = null;
        // the fallbacks only apply to the default claim: an explicitly chosen claim (e.g. email) that is missing or
        // unverified must not fall back to preferred_username, which many providers let the user pick
        String[] candidates = "preferred_username".equals(cfg.oidcUserClaim)
                ? new String[] {"preferred_username", "email", "sub"}
                : new String[] {cfg.oidcUserClaim};
        for (String n : candidates) {
            if (n == null || ("email".equals(n) && !emailVerified)) {
                continue;
            }
            if (claims.get(n) instanceof String s && !s.isBlank()) {
                name = s;
                break;
            }
        }
        if (name == null) {
            throw new OidcException("the ID token has no usable user name");
        }
        // ASCII-only folding: Unicode case mapping would turn e.g. KELVIN SIGN into 'k' and match another account
        String email = claims.get("email") instanceof String e && emailVerified ? Auth.foldAscii(e) : null;
        boolean ok = false;
        if (cfg.allowedUsers.contains(Auth.foldAscii(name)) || (email != null && cfg.allowedUsers.contains(email))) {
            ok = true;
        }
        if (!ok && email != null) {
            int at = email.lastIndexOf('@');
            ok = at > 0 && cfg.allowedEmailDomains.contains(email.substring(at + 1));
        }
        if (!ok && !cfg.allowedGroups.isEmpty()) {
            Object g = claims.get(cfg.oidcGroupClaim);
            List<?> groups = g instanceof List<?> l ? l : g instanceof String s ? List.of(s) : List.of();
            for (Object o : groups) {
                if (cfg.allowedGroups.contains(String.valueOf(o))) {
                    ok = true;
                    break;
                }
            }
        }
        if (!ok && cfg.oidcAllowAny) {
            ok = true;
        }
        if (!ok) {
            throw new OidcException("your account is not allowed to use this console");
        }
        if (name.length() > 128) {
            // never cut: a cut name could equal an --admin-user entry the full name does not
            throw new OidcException("the user name in the ID token is too long");
        }
        return name;
    }

    private static String firstString(Map<String, Object> claims, String... names) {
        for (String n : names) {
            if (n != null && claims.get(n) instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        return null;
    }

    private static Map<String, Object> claims(String jwt) throws OidcException {
        String[] parts = jwt.split("\\.");
        if (parts.length < 2) {
            throw new OidcException("malformed ID token");
        }
        try {
            Object o = Json.parse(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> out = new HashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        } catch (IllegalArgumentException | Json.ParseException e) {
            // fall through
        }
        throw new OidcException("malformed ID token");
    }

    // ---- http -------------------------------------------------------------

    private Map<String, Object> getJson(String url) throws OidcException {
        if (!secureOrLoopback(url)) {
            throw new OidcException("the issuer must use https");
        }
        return send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json").GET().build());
    }

    private Map<String, Object> postForm(String url, String form) throws OidcException {
        return send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build());
    }

    private Map<String, Object> send(HttpRequest req) throws OidcException {
        try {
            HttpResponse<InputStream> r = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (InputStream in = r.body()) {
                body = in.readNBytes(MAX_BODY);
            }
            if (r.statusCode() / 100 != 2) {
                throw new OidcException("the identity provider answered HTTP " + r.statusCode());
            }
            Object o = Json.parse(new String(body, StandardCharsets.UTF_8));
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> out = new HashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
            throw new OidcException("unexpected answer from the identity provider");
        } catch (IOException | Json.ParseException e) {
            throw new OidcException("could not talk to the identity provider");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OidcException("interrupted");
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
