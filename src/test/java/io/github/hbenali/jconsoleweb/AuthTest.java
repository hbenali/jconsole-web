package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The non-default authentication modes, against the real server. */
class AuthTest {
    private WebServer server;
    private Targets targets;
    private String base;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    @TempDir Path tmp;

    private void start(String... args) throws Exception {
        List<String> all = new ArrayList<>(List.of("-p", "0", "--no-local"));
        all.addAll(List.of(args));
        Config cfg = Config.parse(all.toArray(new String[0]), Map.of());
        cfg.validate();
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
            targets.close();
        }
    }

    private HttpResponse<String> get(String path, String... h) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        for (int i = 0; i < h.length; i += 2) {
            b.header(h[i], h[i + 1]);
        }
        return http.send(b.GET().build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body, String... h) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        for (int i = 0; i < h.length; i += 2) {
            b.header(h[i], h[i + 1]);
        }
        return http.send(b.POST(BodyPublishers.ofString(body)).build(), BodyHandlers.ofString());
    }

    private static String cookieOf(HttpResponse<?> r) {
        String c = r.headers().allValues("Set-Cookie").stream().filter(x -> x.startsWith("jcw_session=") && !x.startsWith("jcw_session=;"))
                .findFirst().orElseThrow();
        return c.substring(0, c.indexOf(';'));
    }

    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String JSON = "application/json";

    private Path usersFile() throws Exception {
        Path f = tmp.resolve("users");
        Files.writeString(f, "# test users\nalice:" + Passwords.hash("alice-password".toCharArray()) + ":admin\n"
                + "bob:" + Passwords.hash("bob-password-1".toCharArray()) + ":viewer\n");
        return f;
    }

    // ---- none -----------------------------------------------------------------

    @Test
    void noneNeedsNoSignIn() throws Exception {
        start("--auth", "none");
        assertEquals(200, get("/api/vms").statusCode());
        assertTrue(get("/").body().contains("tab-overview"));
        assertTrue(get("/api/info").body().contains("\"auth\":\"none\""));
    }

    @Test
    void noneIsRefusedOffLoopback() {
        Config c = Config.parse(new String[] {"--auth", "none", "--host", "0.0.0.0"}, Map.of());
        assertThrows(IllegalArgumentException.class, c::validate);
        Config ok = Config.parse(new String[] {"--auth", "none", "--host", "0.0.0.0", "--insecure-allow-anonymous"}, Map.of());
        ok.validate();
    }

    // ---- basic ------------------------------------------------------------------

    @Test
    void basicChallengesAndChecksPasswords() throws Exception {
        start("--auth", "basic", "--users-file", usersFile().toString());
        HttpResponse<String> r = get("/api/vms");
        assertEquals(401, r.statusCode());
        assertTrue(r.headers().firstValue("WWW-Authenticate").orElse("").startsWith("Basic"));
        assertEquals(401, get("/").statusCode());
        String good = "Basic " + Base64.getEncoder().encodeToString("alice:alice-password".getBytes(StandardCharsets.UTF_8));
        String bad = "Basic " + Base64.getEncoder().encodeToString("alice:nope-nope-nope".getBytes(StandardCharsets.UTF_8));
        String ghost = "Basic " + Base64.getEncoder().encodeToString("mallory:alice-password".getBytes(StandardCharsets.UTF_8));
        assertEquals(401, get("/api/vms", "Authorization", bad).statusCode());
        assertEquals(401, get("/api/vms", "Authorization", ghost).statusCode());
        HttpResponse<String> ok = get("/api/vms", "Authorization", good);
        assertEquals(200, ok.statusCode());
        // no server-side session is created for Basic clients (a polling client without a cookie jar would grow the
        // session table without bound); a verified header is only cached briefly
        assertTrue(ok.headers().allValues("Set-Cookie").isEmpty(), ok.headers().allValues("Set-Cookie").toString());
        assertEquals(200, get("/api/vms", "Authorization", good).statusCode());
    }

    @Test
    void viewerRoleCannotWrite() throws Exception {
        start("--auth", "basic", "--users-file", usersFile().toString(), "--allow-write");
        String alice = "Basic " + Base64.getEncoder().encodeToString("alice:alice-password".getBytes(StandardCharsets.UTF_8));
        String bob = "Basic " + Base64.getEncoder().encodeToString("bob:bob-password-1".getBytes(StandardCharsets.UTF_8));
        assertEquals(200, post("/api/vms/self/gc", "{}", "Authorization", alice, "Content-Type", JSON).statusCode());
        HttpResponse<String> r = post("/api/vms/self/gc", "{}", "Authorization", bob, "Content-Type", JSON);
        assertEquals(403, r.statusCode());
        assertTrue(r.body().contains("read-only"));
        assertTrue(get("/api/info", "Authorization", bob).body().contains("\"allowWrite\":false"));
    }

    @Test
    void usersFileRejectsPlaintextPasswords() throws Exception {
        Path f = tmp.resolve("bad");
        Files.writeString(f, "alice:plain-text-password\n");
        assertThrows(IllegalArgumentException.class, () -> new UserStore(f.toString()));
    }

    // ---- form -------------------------------------------------------------------

    @Test
    void formLoginIssuesAHardenedSession() throws Exception {
        start("--auth", "form", "--users-file", usersFile().toString());
        assertTrue(get("/").body().contains("name=\"username\""));
        assertEquals(401, get("/api/vms").statusCode());
        HttpResponse<String> bad = post("/login", "username=alice&password=wrong-wrong", "Content-Type", FORM);
        assertEquals(401, bad.statusCode());
        assertTrue(bad.body().contains("Wrong user name or password."));
        HttpResponse<String> ok = post("/login", "username=alice&password=alice-password", "Content-Type", FORM);
        assertEquals(303, ok.statusCode());
        String set = ok.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(set.contains("HttpOnly") && set.contains("SameSite=Strict"), set);
        String cookie = cookieOf(ok);
        assertEquals(200, get("/api/vms", "Cookie", cookie).statusCode());
        assertTrue(get("/api/info", "Cookie", cookie).body().contains("\"user\":\"alice\""));
        // sign out ends the session on the server
        assertEquals(303, post("/logout", "", "Cookie", cookie).statusCode());
        assertEquals(401, get("/api/vms", "Cookie", cookie).statusCode());
    }

    @Test
    void formLoginLocksOutAfterRepeatedFailures() throws Exception {
        start("--auth", "form", "--users-file", usersFile().toString());
        for (int i = 0; i < 10; i++) {
            assertEquals(401, post("/login", "username=alice&password=wrong-" + i, "Content-Type", FORM).statusCode());
        }
        // locked even with the right password
        assertEquals(429, post("/login", "username=alice&password=alice-password", "Content-Type", FORM).statusCode());
    }

    @Test
    void formLoginRefusesCrossOriginPosts() throws Exception {
        start("--auth", "form", "--users-file", usersFile().toString());
        assertEquals(403, post("/login", "username=alice&password=alice-password", "Content-Type", FORM,
                "Origin", "http://evil.example").statusCode());
    }

    // ---- header (reverse proxy) -------------------------------------------------

    @Test
    void headerModeNeedsATrustedProxy() {
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[] {"--auth", "header"}, Map.of()).validate());
    }

    @Test
    void headerModeTrustsOnlyTheListedProxies() throws Exception {
        start("--auth", "header", "--trusted-proxy", "127.0.0.0/8");
        assertEquals(401, get("/api/vms").statusCode()); // trusted peer, but no header
        HttpResponse<String> r = get("/api/info", "X-Forwarded-User", "carol@example.org");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"user\":\"carol@example.org\""));
        assertEquals(400, get("/api/vms", "X-Forwarded-User", "evil<user>").statusCode());
        tearDown();
        // the peer (127.0.0.1) is not in the list: a forged header must not work
        start("--auth", "header", "--trusted-proxy", "10.0.0.0/8");
        assertEquals(403, get("/api/vms", "X-Forwarded-User", "root").statusCode());
    }

    @Test
    void headerModeHonoursAllowedUsers() throws Exception {
        start("--auth", "header", "--trusted-proxy", "127.0.0.1", "--allowed-user", "dave");
        assertEquals(200, get("/api/vms", "X-Forwarded-User", "Dave").statusCode());
        assertEquals(403, get("/api/vms", "X-Forwarded-User", "eve").statusCode());
    }

    // ---- misc ---------------------------------------------------------------------

    @Test
    void samlIsNotBuiltInAndSaysWhatToDo() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Config.parse(new String[] {"--auth", "saml"}, Map.of()).validate());
        assertTrue(e.getMessage().contains("--auth header"));
    }

    @Test
    void passwordHashes() {
        String h = Passwords.hash("correct horse".toCharArray());
        assertTrue(Passwords.verify(h, "correct horse".toCharArray()));
        assertFalse(Passwords.verify(h, "wrong".toCharArray()));
        assertFalse(Passwords.verify("garbage", "x".toCharArray()));
        assertFalse(Passwords.verify("pbkdf2-sha256$1$AAAA$AAAA", "x".toCharArray())); // too few iterations
    }

    @Test
    void ldapDnEscaping() {
        assertEquals("a\\,b\\=c", Ldap.escapeDn("a,b=c"));
        assertEquals("\\#x", Ldap.escapeDn("#x"));
        // a name that tries to add an RDN stays one value
        assertEquals("bob\\,ou\\=admins", Ldap.escapeDn("bob,ou=admins"));
    }

    @Test
    void cidrMatching() throws Exception {
        assertTrue(Cidr.parse("10.1.0.0/16").contains(InetAddress.getByName("10.1.200.3")));
        assertFalse(Cidr.parse("10.1.0.0/16").contains(InetAddress.getByName("10.2.0.1")));
        assertTrue(Cidr.parse("127.0.0.1").contains(InetAddress.getByName("127.0.0.1")));
        assertFalse(Cidr.parse("127.0.0.1").contains(InetAddress.getByName("::1")));
        assertThrows(IllegalArgumentException.class, () -> Cidr.parse("proxy.example.org"));
    }

    @Test
    void oidcNeedsARestriction() {
        Config c = Config.parse(new String[] {"--auth", "oidc", "--oidc-issuer", "https://idp.example", "--oidc-client-id", "x",
                "--public-url", "https://jc.example"}, Map.of());
        assertThrows(IllegalArgumentException.class, c::validate);
        Config ok = Config.parse(new String[] {"--auth", "oidc", "--oidc-issuer", "https://idp.example", "--oidc-client-id", "x",
                "--public-url", "https://jc.example", "--allowed-email-domain", "example.org"}, Map.of());
        ok.validate();
        Config plain = Config.parse(new String[] {"--auth", "oidc", "--oidc-issuer", "http://idp.example", "--oidc-client-id", "x",
                "--public-url", "https://jc.example", "--allowed-user", "a"}, Map.of());
        assertThrows(IllegalArgumentException.class, plain::validate);
    }

    // ---- oidc against a fake identity provider ------------------------------------

    /** Minimal OpenID provider: discovery and a token endpoint that checks PKCE. */
    private static final class FakeIdp {
        final HttpServer srv;
        final String issuer;
        final AtomicReference<String> challenge = new AtomicReference<>();
        final AtomicReference<String> nonce = new AtomicReference<>();
        final Map<String, Object> claims = new HashMap<>();
        volatile String tokenNonceOverride;
        volatile int tokenCalls;

        FakeIdp() throws Exception {
            srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            issuer = "http://127.0.0.1:" + srv.getAddress().getPort();
            srv.createContext("/.well-known/openid-configuration", ex -> reply(ex, Json.write(Json.obj(
                    "issuer", issuer, "authorization_endpoint", issuer + "/authorize", "token_endpoint", issuer + "/token"))));
            srv.createContext("/token", ex -> {
                tokenCalls++;
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> f = new HashMap<>();
                for (String p : body.split("&")) {
                    int e = p.indexOf('=');
                    f.put(URLDecoder.decode(p.substring(0, e), StandardCharsets.UTF_8), URLDecoder.decode(p.substring(e + 1), StandardCharsets.UTF_8));
                }
                try {
                    String want = Base64.getUrlEncoder().withoutPadding().encodeToString(
                            MessageDigest.getInstance("SHA-256").digest(f.get("code_verifier").getBytes(StandardCharsets.US_ASCII)));
                    if (!want.equals(challenge.get()) || !"good-code".equals(f.get("code"))) {
                        ex.sendResponseHeaders(400, -1);
                        ex.close();
                        return;
                    }
                } catch (Exception e) {
                    ex.sendResponseHeaders(500, -1);
                    ex.close();
                    return;
                }
                Map<String, Object> c = new HashMap<>(claims);
                c.put("iss", issuer);
                c.put("nonce", tokenNonceOverride != null ? tokenNonceOverride : nonce.get());
                c.put("exp", System.currentTimeMillis() / 1000 + 300);
                String jwt = b64("{\"alg\":\"none\"}") + "." + b64(Json.write(c)) + ".sig";
                reply(ex, Json.write(Json.obj("id_token", jwt, "token_type", "Bearer")));
            });
            srv.start();
        }

        static String b64(String s) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
        }

        static void reply(com.sun.net.httpserver.HttpExchange ex, String body) throws java.io.IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        }
    }

    private static Map<String, String> query(String url) {
        Map<String, String> m = new HashMap<>();
        for (String p : URI.create(url).getRawQuery().split("&")) {
            int e = p.indexOf('=');
            m.put(p.substring(0, e), URLDecoder.decode(p.substring(e + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private HttpResponse<String> oidcCallback(FakeIdp idp, String code, boolean tamperState) throws Exception {
        HttpResponse<String> login = get("/oidc/login");
        assertEquals(302, login.statusCode());
        String loc = login.headers().firstValue("Location").orElseThrow();
        assertTrue(loc.startsWith(idp.issuer + "/authorize?"), loc);
        Map<String, String> q = query(loc);
        assertEquals("code", q.get("response_type"));
        assertEquals("S256", q.get("code_challenge_method"));
        assertEquals(base + "/oidc/callback", q.get("redirect_uri"));
        idp.challenge.set(q.get("code_challenge"));
        idp.nonce.set(q.get("nonce"));
        String pre = login.headers().firstValue("Set-Cookie").orElseThrow();
        String preCookie = pre.substring(0, pre.indexOf(';'));
        assertTrue(pre.contains("SameSite=Lax"), pre);
        String state = tamperState ? "forged" : q.get("state");
        return get("/oidc/callback?code=" + URLEncoder.encode(code, StandardCharsets.UTF_8) + "&state=" + state, "Cookie", preCookie);
    }

    @Test
    void oidcFullFlow() throws Exception {
        FakeIdp idp = idpAt("--allowed-email-domain", "example.org");
        try {
            HttpResponse<String> r = oidcCallback(idp, "good-code", false);
            assertEquals(200, r.statusCode());
            assertTrue(r.body().contains("http-equiv=\"refresh\""));
            String cookie = cookieOf(r);
            HttpResponse<String> info = get("/api/info", "Cookie", cookie);
            assertEquals(200, info.statusCode());
            assertTrue(info.body().contains("\"user\":\"frank\""));
            assertEquals(302, get("/").headers().firstValue("Location").map(x -> 302).orElse(0)); // anonymous "/" goes to /oidc/login
        } finally {
            idp.srv.stop(0);
        }
    }

    @Test
    void oidcRejectsForgedStateWrongNonceAndStrangers() throws Exception {
        FakeIdp idp = idpAt("--allowed-user", "someone-else");
        try {
            assertEquals(400, oidcCallback(idp, "good-code", true).statusCode());
            // frank is not in the allow list
            HttpResponse<String> r = oidcCallback(idp, "good-code", false);
            assertEquals(403, r.statusCode());
            assertTrue(r.body().contains("not allowed"));
            idp.tokenNonceOverride = "replayed-nonce";
        } finally {
            idp.srv.stop(0);
        }
        FakeIdp idp2 = idpAt("--allowed-email-domain", "example.org");
        try {
            idp2.tokenNonceOverride = "replayed-nonce";
            HttpResponse<String> r = oidcCallback(idp2, "good-code", false);
            assertEquals(403, r.statusCode());
            assertTrue(r.body().contains("nonce"));
            // wrong audience
            idp2.tokenNonceOverride = null;
            idp2.claims.put("aud", "another-client");
            assertEquals(403, oidcCallback(idp2, "good-code", false).statusCode());
        } finally {
            idp2.srv.stop(0);
        }
    }

    @Test
    void oidcStateIsSingleUse() throws Exception {
        FakeIdp idp = idpAt("--allowed-email-domain", "example.org");
        try {
            HttpResponse<String> login = get("/oidc/login");
            Map<String, String> q = query(login.headers().firstValue("Location").orElseThrow());
            idp.challenge.set(q.get("code_challenge"));
            idp.nonce.set(q.get("nonce"));
            String pre = login.headers().firstValue("Set-Cookie").orElseThrow();
            String pc = pre.substring(0, pre.indexOf(';'));
            String url = "/oidc/callback?code=good-code&state=" + q.get("state");
            assertEquals(200, get(url, "Cookie", pc).statusCode());
            assertEquals(403, get(url, "Cookie", pc).statusCode()); // replay
        } finally {
            idp.srv.stop(0);
        }
    }

    /** Starts the server for the fake provider; the redirect URI must carry the server's real port. */
    private FakeIdp idpAt(String... extra) throws Exception {
        FakeIdp idp = new FakeIdp();
        idp.claims.put("aud", "jcw-client");
        idp.claims.put("preferred_username", "frank");
        idp.claims.put("email", "frank@example.org");
        idp.claims.put("email_verified", true);
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            port = s.getLocalPort();
        }
        List<String> args = new ArrayList<>(List.of("--auth", "oidc", "--oidc-issuer", idp.issuer, "--oidc-client-id", "jcw-client",
                "--public-url", "http://127.0.0.1:" + port));
        args.addAll(List.of(extra));
        List<String> all = new ArrayList<>(List.of("-p", Integer.toString(port), "--no-local"));
        all.addAll(args);
        Config cfg = Config.parse(all.toArray(new String[0]), Map.of());
        cfg.validate();
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
        return idp;
    }

    // ---- fixes from the AI scan (0.3.1) -------------------------------------------

    @Test
    void oidcEmailMustBeVerifiedNotMerelyNotUnverified() throws Exception {
        FakeIdp idp = idpAt("--allowed-email-domain", "example.org");
        try {
            idp.claims.remove("email_verified"); // a provider that never says: not a yes
            assertEquals(403, oidcCallback(idp, "good-code", false).statusCode());
            idp.claims.put("email_verified", false);
            assertEquals(403, oidcCallback(idp, "good-code", false).statusCode());
            idp.claims.put("email_verified", true);
            assertEquals(200, oidcCallback(idp, "good-code", false).statusCode());
        } finally {
            idp.srv.stop(0);
        }
    }

    @Test
    void oidcUnverifiedEmailIsNotUsedAsTheIdentity() throws Exception {
        // no preferred_username: the identity used to fall back to the (unverified) e-mail, which an --allowed-user or
        // --admin-user entry could then match
        FakeIdp idp = idpAt("--allowed-user", "boss@example.org", "--allow-write", "--admin-user", "boss@example.org");
        try {
            idp.claims.remove("preferred_username");
            idp.claims.put("email", "boss@example.org");
            idp.claims.put("email_verified", false);
            idp.claims.put("sub", "attacker-subject");
            assertEquals(403, oidcCallback(idp, "good-code", false).statusCode());
            idp.claims.remove("email_verified");
            assertEquals(403, oidcCallback(idp, "good-code", false).statusCode());
            idp.claims.put("email_verified", true);
            HttpResponse<String> ok = oidcCallback(idp, "good-code", false);
            assertEquals(200, ok.statusCode());
            assertTrue(get("/api/info", "Cookie", cookieOf(ok)).body().contains("\"user\":\"boss@example.org\""));
        } finally {
            idp.srv.stop(0);
        }
    }

    private static String cookieFor(HttpResponse<?> loginResponse) {
        return cookieOf(loginResponse);
    }

    @Test
    void formSessionEndsWhenTheUsersFileEntryIsRemoved() throws Exception {
        Path f = usersFile();
        start("--auth", "form", "--users-file", f.toString());
        String cookie = cookieFor(post("/login", "username=bob&password=bob-password-1", "Content-Type", FORM));
        assertEquals(200, get("/api/info", "Cookie", cookie).statusCode());
        Files.writeString(f, "alice:" + Passwords.hash("alice-password".toCharArray()) + ":admin\n");
        Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        assertEquals(401, get("/api/info", "Cookie", cookie).statusCode(), "a removed user keeps no session");
    }

    @Test
    void formSessionEndsWhenThePasswordChangesAndFollowsRoleChanges() throws Exception {
        Path f = usersFile();
        start("--auth", "form", "--users-file", f.toString(), "--allow-write");
        String alice = cookieFor(post("/login", "username=alice&password=alice-password", "Content-Type", FORM));
        assertTrue(get("/api/info", "Cookie", alice).body().contains("\"allowWrite\":true"));
        // demoted (same password hash, new role): the existing session loses write access at once
        String sameHash = Files.readAllLines(f).stream().filter(l -> l.startsWith("alice:")).findFirst().orElseThrow().split(":")[1];
        Files.writeString(f, "alice:" + sameHash + ":viewer\n");
        Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        HttpResponse<String> info = get("/api/info", "Cookie", alice);
        assertEquals(200, info.statusCode());
        assertTrue(info.body().contains("\"allowWrite\":false"), info.body());
        // new password (a fresh hash): the old session is gone
        Files.writeString(f, "alice:" + Passwords.hash("another-password".toCharArray()) + ":viewer\n");
        Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 20_000));
        assertEquals(401, get("/api/info", "Cookie", alice).statusCode());
    }

    @Test
    void ldapSignInKeepsAnExplicitViewerRoleFromTheUsersFile() throws Exception {
        Path f = usersFile(); // bob is a viewer here
        List<String> a = new ArrayList<>(List.of("-p", "0", "--no-local", "--auth", "form", "--users-file", f.toString(),
                "--ldap-url", "ldaps://ldap.example.org", "--ldap-dn-template", "uid={0},dc=example,dc=org", "--allow-write"));
        Config cfg = Config.parse(a.toArray(new String[0]), Map.of());
        cfg.validate();
        Auth auth = new Auth(cfg);
        auth.ldap = new Ldap("ldaps://ldap.example.org", "uid={0},dc=example,dc=org") {
            @Override
            boolean bind(String user, char[] password) {
                return true; // the directory accepts any password
            }
        };
        Auth.Principal bob = auth.verifyPassword("bob", "not-the-file-password", "10.0.0.1");
        assertNotNull(bob);
        assertFalse(bob.admin(), "the file says viewer; LDAP accepting the password must not promote bob");
        Auth.Principal carol = auth.verifyPassword("carol", "whatever-pass", "10.0.0.2"); // only in the directory
        assertTrue(carol.admin(), "users the file does not mention keep the --admin-user rules (all, here)");
    }

    @Test
    void ldapSignInWithAnotherLetterCaseStillGetsTheUsersFileViewerRole() throws Exception {
        Path f = usersFile(); // bob is a viewer here
        List<String> a = new ArrayList<>(List.of("-p", "0", "--no-local", "--auth", "form", "--users-file", f.toString(),
                "--ldap-url", "ldaps://ldap.example.org", "--ldap-dn-template", "uid={0},dc=example,dc=org", "--allow-write"));
        Config cfg = Config.parse(a.toArray(new String[0]), Map.of());
        cfg.validate();
        Auth auth = new Auth(cfg);
        auth.ldap = new Ldap("ldaps://ldap.example.org", "uid={0},dc=example,dc=org") {
            @Override
            boolean bind(String user, char[] password) {
                return true; // directories match uid case-insensitively
            }
        };
        assertFalse(auth.verifyPassword("BOB", "not-the-file-password", "10.0.0.1").admin(),
                "BOB is bob: the viewer role must not be dodged by changing the letter case");
    }

    @Test
    void ldapSignInWithSpacesOrLookalikeLettersCannotDodgeTheViewerRole() throws Exception {
        // a directory normalizes the bind DN (drops outer spaces, folds NBSP and fullwidth letters), so each of these
        // binds as bob; the users-file role must still apply or the name must be refused
        Path f = usersFile(); // bob is a viewer here
        List<String> a = new ArrayList<>(List.of("-p", "0", "--no-local", "--auth", "form", "--users-file", f.toString(),
                "--ldap-url", "ldaps://ldap.example.org", "--ldap-dn-template", "uid={0},dc=example,dc=org", "--allow-write"));
        Config cfg = Config.parse(a.toArray(new String[0]), Map.of());
        cfg.validate();
        Auth auth = new Auth(cfg);
        auth.ldap = new Ldap("ldaps://ldap.example.org", "uid={0},dc=example,dc=org") {
            @Override
            boolean bind(String user, char[] password) {
                return true;
            }
        };
        for (String variant : List.of("bob ", " bob", "bob\u00a0", "\uff42\uff4f\uff42", "bob\t", "b\u200bob")) {
            Auth.Principal p;
            try {
                p = auth.verifyPassword(variant, "not-the-file-password", "10.0.0.1");
            } catch (Auth.AuthException e) {
                continue; // refused: fine
            }
            assertFalse(p.admin(), "'" + variant + "' must not get admin: bob is a viewer in the users file");
            assertEquals("bob", p.name(), "one account, one name (throttle keys, audit, --admin-user)");
        }
    }

    @Test
    void adminUserListIsCaseInsensitiveLikeEveryOtherNameCheck() throws Exception {
        List<String> a = new ArrayList<>(List.of("-p", "0", "--no-local", "--auth", "form", "--ldap-url", "ldaps://ldap.example.org",
                "--ldap-dn-template", "uid={0},dc=example,dc=org", "--allow-write", "--admin-user", "Carol"));
        Config cfg = Config.parse(a.toArray(new String[0]), Map.of());
        cfg.validate();
        Auth auth = new Auth(cfg);
        auth.ldap = new Ldap("ldaps://ldap.example.org", "uid={0},dc=example,dc=org") {
            @Override
            boolean bind(String user, char[] password) {
                return true;
            }
        };
        assertTrue(auth.verifyPassword("carol", "whatever-pass", "10.0.0.2").admin());
        assertTrue(auth.verifyPassword("CAROL", "whatever-pass", "10.0.0.2").admin());
        assertFalse(auth.verifyPassword("dave", "whatever-pass", "10.0.0.3").admin());
    }

    @Test
    void oidcNamesAreNotUnicodeCaseFoldedIntoAnAllowedOrAdminName() throws Exception {
        // KELVIN SIGN U+212A lower-cases (Locale.ROOT) to ASCII 'k': "\u212Aate" is another account than kate
        FakeIdp idp = idpAt("--allowed-user", "kate", "--allow-write", "--admin-user", "kate");
        try {
            idp.claims.put("preferred_username", "\u212Aate");
            assertEquals(403, oidcCallback(idp, "good-code", false).statusCode(), "not on the allow-list");
            idp.claims.put("preferred_username", "Kate");
            HttpResponse<String> ok = oidcCallback(idp, "good-code", false);
            assertEquals(200, ok.statusCode(), "ASCII letter case still does not matter for --allowed-user");
        } finally {
            idp.srv.stop(0);
        }
        tearDown();
        idp = idpAt("--oidc-allow-any", "--allow-write", "--admin-user", "kate");
        try {
            idp.claims.put("preferred_username", "\u212Aate");
            HttpResponse<String> r = oidcCallback(idp, "good-code", false);
            assertEquals(200, r.statusCode());
            assertTrue(get("/api/info", "Cookie", cookieOf(r)).body().contains("\"allowWrite\":false"),
                    "\\u212Aate must not match --admin-user kate");
            idp.claims.put("preferred_username", "kate");
            r = oidcCallback(idp, "good-code", false);
            assertTrue(get("/api/info", "Cookie", cookieOf(r)).body().contains("\"allowWrite\":true"));
        } finally {
            idp.srv.stop(0);
        }
    }

    @Test
    void anOverlongOidcNameIsRefusedNotTruncated() throws Exception {
        // a cut name could equal an --admin-user entry the full name does not
        FakeIdp idp = idpAt("--oidc-allow-any");
        try {
            idp.claims.put("preferred_username", "a".repeat(129));
            assertEquals(403, oidcCallback(idp, "good-code", false).statusCode());
            idp.claims.put("preferred_username", "a".repeat(128));
            assertEquals(200, oidcCallback(idp, "good-code", false).statusCode());
        } finally {
            idp.srv.stop(0);
        }
    }

    @Test
    void formModeRefusesAnAdminUserThatCanNeverMatch() {
        Config cfg = Config.parse(new String[] {"-p", "0", "--no-local", "--auth", "form", "--ldap-url", "ldaps://ldap.example.org",
                "--ldap-dn-template", "uid={0},dc=example,dc=org", "--allow-write", "--admin-user", "Bob Smith"}, Map.of());
        assertThrows(IllegalArgumentException.class, cfg::validate);
    }

    @Test
    void headerModeMatchesAdminUserExactly() throws Exception {
        Config cfg = Config.parse(new String[] {"-p", "0", "--no-local", "--auth", "header", "--trusted-proxy", "127.0.0.1/32",
                "--allow-write", "--admin-user", "bob"}, Map.of());
        cfg.validate();
        Auth auth = new Auth(cfg);
        InetAddress proxy = InetAddress.getByName("127.0.0.1");
        com.sun.net.httpserver.Headers h = new com.sun.net.httpserver.Headers();
        h.add("X-Forwarded-User", "bob");
        assertTrue(auth.fromHeader(proxy, h).admin());
        h.set("X-Forwarded-User", "Bob"); // may be another account upstream: no case folding for --admin-user
        assertFalse(auth.fromHeader(proxy, h).admin());
    }

    @Test
    void usersFileRefusesNamesThatCannotBeTyped() throws Exception {
        Path f = tmp.resolve("odd-users");
        String h = Passwords.hash("bob-password-1".toCharArray());
        for (String name : List.of("bob smith", "\uff42\uff4f\uff42", "bob\u00a0x", "DOMAIN\\bob")) {
            Files.writeString(f, name + ":" + h + ":viewer\n");
            assertThrows(IllegalArgumentException.class, () -> new UserStore(f.toString()), name);
        }
        Files.writeString(f, " Bob :" + h + ":viewer\n");
        assertFalse(new UserStore(f.toString()).find("BOB").admin(), "outer spaces and case are folded on load");
    }

    @Test
    void oidcConfiguredUserClaimHasNoFallbackToASelfChosenUserName() throws Exception {
        // --oidc-user-claim email: an unverified e-mail must not fall back to preferred_username, which many providers
        // let the user pick (here: the admin's address)
        FakeIdp idp = idpAt("--oidc-user-claim", "email", "--allowed-user", "boss@example.org", "--allow-write",
                "--admin-user", "boss@example.org");
        try {
            idp.claims.put("preferred_username", "boss@example.org");
            idp.claims.put("email", "attacker@evil.example");
            idp.claims.put("email_verified", false);
            idp.claims.put("sub", "attacker-subject");
            assertEquals(403, oidcCallback(idp, "good-code", false).statusCode());
            idp.claims.remove("email_verified");
            assertEquals(403, oidcCallback(idp, "good-code", false).statusCode());
            idp.claims.put("email", "boss@example.org");
            idp.claims.put("email_verified", true);
            HttpResponse<String> ok = oidcCallback(idp, "good-code", false);
            assertEquals(200, ok.statusCode());
            assertTrue(get("/api/info", "Cookie", cookieOf(ok)).body().contains("\"allowWrite\":true"));
        } finally {
            idp.srv.stop(0);
        }
    }
}
