package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Regression tests for the medium and low findings of the 2026-12-03 audit. Each failed before its fix. */
class AuditFollowUpTest {
    private static final String TOKEN = "audit-follow-up-token-0123456789";
    private WebServer server;
    private Targets targets;
    private String base;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final List<InputStream> openStreams = new ArrayList<>();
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
    void tearDown() throws Exception {
        for (InputStream s : openStreams) {
            s.close();
        }
        if (server != null) {
            server.stop();
            targets.close();
        }
    }

    private HttpResponse<String> req(String method, String path, String body, String... h) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        for (int i = 0; i < h.length; i += 2) {
            b.header(h[i], h[i + 1]);
        }
        b.method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body));
        return http.send(b.build(), BodyHandlers.ofString());
    }

    /** Raw HTTP/1.1 (HttpClient refuses to set Host): returns the status line and the headers. */
    private String raw(String method, String path, String body, String... h) throws Exception {
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(15_000);
            StringBuilder sb = new StringBuilder(method + " " + path + " HTTP/1.1\r\n");
            for (int i = 0; i < h.length; i += 2) {
                sb.append(h[i]).append(": ").append(h[i + 1]).append("\r\n");
            }
            byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            sb.append("Content-Length: ").append(b.length).append("\r\nConnection: close\r\n\r\n");
            s.getOutputStream().write(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            s.getOutputStream().write(b);
            String resp = new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            return resp.substring(0, Math.max(0, resp.indexOf("\r\n\r\n")));
        }
    }

    private static Config config(String... args) {
        List<String> all = new ArrayList<>(List.of("-p", "0", "--no-local"));
        all.addAll(List.of(args));
        Config cfg = Config.parse(all.toArray(new String[0]), Map.of());
        cfg.validate();
        return cfg;
    }

    // ---- throttling ----------------------------------------------------------------------

    @Test
    void theThrottleKeepsCountingWhenItsTableIsFull() {
        Throttle t = new Throttle();
        for (int i = 0; i < 10_050; i++) {
            t.fail("ip:10." + (i >> 16) + "." + ((i >> 8) & 255) + "." + (i & 255));
        }
        for (int i = 0; i < 10; i++) {
            t.fail("user:bob");
        }
        assertTrue(t.blocked("user:bob"), "a flood of addresses must not switch off the per-account lockout");
    }

    @Test
    void ipv6ClientsShareOneThrottleKeyPerSlash64() {
        assertEquals(Auth.throttleAddress("2001:db8:1:2::1"), Auth.throttleAddress("2001:db8:1:2:ffff:ffff:ffff:fffe"));
        assertNotEquals(Auth.throttleAddress("2001:db8:1:2::1"), Auth.throttleAddress("2001:db8:1:3::1"));
        assertEquals("192.0.2.7", Auth.throttleAddress("192.0.2.7"));
    }

    // ---- sessions ------------------------------------------------------------------------

    @Test
    void anLdapSessionFollowsItsUsersFileRole() throws Exception {
        Path users = tmp.resolve("users");
        Files.writeString(users, "alice:" + Passwords.hash("alice-password".toCharArray()) + ":admin\n");
        Auth auth = new Auth(config("--auth", "form", "--users-file", users.toString(), "--ldap-url", "ldaps://ldap.example.org",
                "--ldap-dn-template", "uid={0},dc=example,dc=org", "--allow-write"));
        auth.ldap = new Ldap("ldaps://ldap.example.org", "uid={0},dc=example,dc=org") {
            @Override
            boolean bind(String user, char[] password) {
                return true;
            }
        };
        String id = auth.newSession(auth.verifyPassword("carol", "directory-password", "10.0.0.2"));
        assertTrue(auth.fromSession(id).admin(), "carol is not in the file: the --admin-user default (everyone) applies");
        Files.writeString(users, Files.readString(users) + "carol:" + Passwords.hash("unused-password".toCharArray()) + ":viewer\n");
        Files.setLastModifiedTime(users, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        assertFalse(auth.fromSession(id).admin(), "a viewer role added for an LDAP user applies to the open session");
    }

    // ---- configuration ---------------------------------------------------------------------

    @Test
    void openOrAmbiguousSettingsAreRefusedAtStartup() {
        assertThrows(IllegalArgumentException.class,
                () -> config("--auth", "header", "--trusted-proxy", "0.0.0.0/0", "--host", "0.0.0.0"), "every IPv4 address as proxy");
        assertThrows(IllegalArgumentException.class,
                () -> config("--auth", "header", "--trusted-proxy", "::/0", "--host", "0.0.0.0"), "every IPv6 address as proxy");
        assertThrows(IllegalArgumentException.class, () -> config("--auth", "form", "--ldap-url", "ldaps://a.example ldap://b.example",
                "--ldap-dn-template", "uid={0},dc=x"), "JNDI would fall back to the second, clear-text URL");
        assertThrows(IllegalArgumentException.class, () -> Config.normalizeBasePath("/a/."), "a trailing dot segment");
        assertThrows(IllegalArgumentException.class, () -> config("--auth", "oidc", "--oidc-issuer", "https://idp.example",
                "--oidc-client-id", "c", "--public-url", "https://jc.example.org", "--base-path", "/jc", "--oidc-allow-any"),
                "the OIDC callback would land outside the base path");
    }

    @Test
    void secretsOverPlainHttpOnTheNetworkAreWarnedAbout() {
        assertTrue(config("--auth", "token", "--token", TOKEN, "--host", "0.0.0.0").plainTextSecretsWarning().contains("plain http"));
        assertEquals(null, config("--auth", "token", "--token", TOKEN).plainTextSecretsWarning(), "loopback is fine");
        assertEquals(null, config("--auth", "token", "--token", TOKEN, "--host", "0.0.0.0", "--public-url", "https://jc.example.org")
                .plainTextSecretsWarning(), "TLS terminated in front");
    }

    // ---- HTTP surface ------------------------------------------------------------------------

    @Test
    void oneSignedInUserCannotTakeEveryLiveStream() throws Exception {
        start("--auth", "token", "--token", TOKEN);
        for (int i = 0; i < 4; i++) {
            HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/self/stream"))
                    .header("Authorization", "Bearer " + TOKEN).build(), BodyHandlers.ofInputStream());
            assertEquals(200, r.statusCode());
            openStreams.add(r.body());
        }
        // read the status only: before the fix the fifth stream is accepted and never ends
        HttpResponse<InputStream> fifth = http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/self/stream"))
                .header("Authorization", "Bearer " + TOKEN).timeout(java.time.Duration.ofSeconds(10)).build(),
                BodyHandlers.ofInputStream());
        openStreams.add(fifth.body());
        assertEquals(429, fifth.statusCode(), "a fifth stream of the same user is refused, others keep their share");
    }

    @Test
    void underABasePathTheSessionCookieKeepsTheHostPrefix() throws Exception {
        start("--auth", "token", "--token", TOKEN, "--base-path", "/jc", "--public-url", "https://jc.example.org/jc");
        String r = raw("POST", "/jc/login", "token=" + TOKEN, "Content-Type", "application/x-www-form-urlencoded",
                "Origin", "https://jc.example.org", "Host", "jc.example.org");
        assertTrue(r.startsWith("HTTP/1.1 303"), r);
        String c = r.lines().filter(l -> l.regionMatches(true, 0, "Set-Cookie:", 0, 11)).findFirst().orElseThrow().substring(11).strip();
        assertTrue(c.startsWith("__Host-jcw_session_jc="), "a sibling subdomain cannot set or toss a __Host- cookie: " + c);
        assertTrue(c.contains("; Path=/;") && c.contains("Secure") && !c.contains("Domain"), c);
    }

    @Test
    void thePublicUrlPathIsNotPartOfTheAllowedOrigin() throws Exception {
        start("--auth", "token", "--token", TOKEN, "--base-path", "/jc", "--public-url", "https://jc.example.org/jc");
        // a proxy that rewrites Host: only the configured public origin can vouch for the request
        String r = raw("POST", "/jc/logout", "", "Origin", "https://jc.example.org", "Host", "127.0.0.1:" + server.port());
        assertTrue(r.startsWith("HTTP/1.1 303"), "Origin https://jc.example.org is the public URL's origin: " + r);
    }

    @Test
    void writesNeedExactlyTheJsonMediaType() throws Exception {
        start("--auth", "token", "--token", TOKEN, "--allow-write");
        for (String ct : new String[] {"application/jsonfoo", "application/json-patch+json", "text/plain"}) {
            HttpResponse<String> r = req("POST", "/api/vms/self/gc", "{}", "Authorization", "Bearer " + TOKEN, "Content-Type", ct);
            assertEquals(415, r.statusCode(), ct);
        }
        assertEquals(200, req("POST", "/api/vms/self/gc", "{}", "Authorization", "Bearer " + TOKEN,
                "Content-Type", "Application/JSON; charset=utf-8").statusCode());
    }

    @Test
    void healthEndpointAnswersWithoutSignInAndSaysNothingElse() throws Exception {
        start("--auth", "token", "--token", TOKEN, "--base-path", "/jc");
        HttpResponse<String> r = req("GET", "/healthz", null);
        assertEquals(200, r.statusCode());
        assertEquals("ok\n", r.body());
        assertEquals(405, req("POST", "/healthz", "").statusCode());
    }


    // ---- review round 2 ------------------------------------------------------------------------

    /** A hostile MBean: every attribute returns the same list, 400 references to one 25,000-character string. */
    public interface SharedMBean {
        List<String> getA0();
    }

    @Test
    void oneBudgetCoversAWholeMBeanResponseNotEachAttribute() throws Exception {
        String big = "x".repeat(25_000);
        List<String> shared = new ArrayList<>(java.util.Collections.nCopies(400, big));
        int k = 10;
        javax.management.MBeanAttributeInfo[] infos = new javax.management.MBeanAttributeInfo[k];
        for (int i = 0; i < k; i++) {
            infos[i] = new javax.management.MBeanAttributeInfo("A" + i, "java.util.List", "", true, false, false);
        }
        javax.management.DynamicMBean hostile = new javax.management.DynamicMBean() {
            @Override
            public Object getAttribute(String a) {
                return shared;
            }

            @Override
            public void setAttribute(javax.management.Attribute a) {}

            @Override
            public javax.management.AttributeList getAttributes(String[] names) {
                javax.management.AttributeList l = new javax.management.AttributeList();
                for (String n : names) {
                    l.add(new javax.management.Attribute(n, shared));
                }
                return l;
            }

            @Override
            public javax.management.AttributeList setAttributes(javax.management.AttributeList l) {
                return new javax.management.AttributeList();
            }

            @Override
            public Object invoke(String op, Object[] p, String[] s) {
                return null;
            }

            @Override
            public javax.management.MBeanInfo getMBeanInfo() {
                return new javax.management.MBeanInfo("Hostile", "", infos, null, null, null);
            }
        };
        javax.management.ObjectName name = new javax.management.ObjectName("jcw.test:type=Hostile");
        javax.management.MBeanServer mbs = java.lang.management.ManagementFactory.getPlatformMBeanServer();
        mbs.registerMBean(hostile, name);
        try {
            String json = Json.write(MBeans.detail(mbs, name)); // threw "the response is too large" (40M chars)
            assertTrue(json.length() < 5_000_000, "one response holds " + json.length() + " characters");
        } finally {
            mbs.unregisterMBean(name);
        }
    }

    @Test
    void aSharedTokenIsCappedPerClientNotForTheWholeServer() throws Exception {
        start("--auth", "token", "--token", TOKEN, "--trusted-proxy", "127.0.0.1");
        for (int i = 0; i < 6; i++) {
            HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/self/stream"))
                    .header("Authorization", "Bearer " + TOKEN).header("X-Forwarded-For", "192.0.2." + (10 + i))
                    .timeout(java.time.Duration.ofSeconds(10)).build(), BodyHandlers.ofInputStream());
            openStreams.add(r.body());
            assertEquals(200, r.statusCode(), "colleague " + i + " sharing the token gets a stream");
        }
    }

    @Test
    void junkUserNamesCannotEvictAnAccountsFailures() {
        Throttle t = new Throttle();
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < 3; i++) {
                t.fail("user:victim");
            }
            for (int i = 0; i < 10_000; i++) {
                t.fail("user:junk" + round + "_" + i);
            }
        }
        t.fail("user:victim");
        assertTrue(t.blocked("user:victim"), "10 failures of victim within the minute, spread between junk names");
    }

    @Test
    void aBlockedAccountStaysBlockedWhateverElseFails() {
        Throttle t = new Throttle();
        for (int i = 0; i < 10; i++) {
            t.fail("user:victim");
        }
        for (int i = 0; i < 10_000; i++) {
            for (int j = 0; j < 10; j++) {
                t.fail("user:junk" + i);
            }
        }
        assertTrue(t.blocked("user:victim"), "among keys alike, the newest goes: 10,000 junk keys at the limit do not free the victim");
    }

    @Test
    void sqlDatesShowTheirInstant() {
        assertEquals("1970-01-01T00:00:00Z", Values.toJson(new java.sql.Date(0)));
        assertEquals("1970-01-01T00:00:00Z", Values.toJson(new java.sql.Time(0)));
    }

    @Test
    void publicProxyRangesAreRefusedInEveryMode() {
        for (String p : new String[] {"2000::/7", "2001::/16", "3.0.0.0/8", "172.0.0.0/8"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> config("--auth", "header", "--trusted-proxy", p, "--host", "0.0.0.0"), p);
        }
        assertThrows(IllegalArgumentException.class, () -> config("--auth", "token", "--token", TOKEN, "--trusted-proxy",
                "0.0.0.0/0"), "XFF from anyone would let each client pick its throttle key");
        for (String ok : new String[] {"10.0.0.0/8", "172.16.0.0/12", "172.17.0.0/16", "192.168.0.0/16", "fc00::/7",
                "fd12:3456:789a::/48", "2001:db8:1::/48", "203.0.113.0/24", "127.0.0.1", "::1"}) {
            config("--auth", "header", "--trusted-proxy", ok, "--host", "0.0.0.0");
        }
    }

    @Test
    void cookieNamesOfDifferentBasePathsNeverCollide() {
        java.util.Set<String> names = new java.util.HashSet<>();
        for (String bp : new String[] {"/a-b", "/a_b", "/a.b", "/a/b", "/a~b"}) {
            names.add(WebServer.cookieSuffix(bp));
        }
        assertEquals(5, names.size(), names.toString());
        assertEquals("", WebServer.cookieSuffix(""));
    }

    @Test
    void everyIntegralNumberBeyondTwoToThe53IsAString() {
        assertEquals("\"9223372036854775807\"", Json.write(new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)));
        java.util.concurrent.atomic.LongAdder a = new java.util.concurrent.atomic.LongAdder();
        a.add(1L << 60);
        assertEquals("\"" + (1L << 60) + "\"", Json.write(a));
        assertEquals("42", Json.write(new java.util.concurrent.atomic.AtomicInteger(42)));
    }

    @Test
    void hugeNumbersFromAJvmAreNotPrinted() {
        java.math.BigInteger big = java.math.BigInteger.ONE.shiftLeft(1_000_000);
        long start = System.nanoTime();
        Object out = Values.toJson(List.of(big, big, big));
        assertTrue(System.nanoTime() - start < 1_000_000_000L, "no seconds spent printing a million-bit number");
        assertEquals("[\"(truncated: too large)\",\"(truncated: too large)\",\"(truncated: too large)\"]", Json.write(out));
        assertEquals("12345678901234567890", Values.toJson(new java.math.BigInteger("12345678901234567890")).toString());
    }

    @Test
    void commonValueTypesStillShowTheirContent() {
        assertEquals(true, Values.toJson(new java.util.concurrent.atomic.AtomicBoolean(true)));
        assertEquals("127.0.0.1:80", String.valueOf(Values.toJson(new java.net.InetSocketAddress("127.0.0.1", 80))).replace("/", ""));
        Object err = Values.toJson(new IllegalStateException("boom"));
        assertEquals("java.lang.IllegalStateException: boom", err);
        assertEquals(Map.of("name", "Heap", "value", 5), Values.toJson(new javax.management.Attribute("Heap", 5)));
    }

    @Test
    void containerMapKeysDoNotOverwriteEachOther() {
        Map<Object, String> m = new java.util.LinkedHashMap<>();
        m.put(List.of(1), "a");
        m.put(List.of(2), "b");
        assertEquals(2, ((Map<?, ?>) Values.toJson(m)).size());
    }

    @Test
    void anExplicitDefaultPortInThePublicUrlStillMatchesTheBrowsersOrigin() throws Exception {
        start("--auth", "token", "--token", TOKEN, "--public-url", "https://jc.example.org:443");
        String r = raw("POST", "/logout", "", "Origin", "https://jc.example.org", "Host", "127.0.0.1:" + server.port());
        assertTrue(r.startsWith("HTTP/1.1 303"), r);
    }

    @Test
    void theOidcPublicUrlMustEndWithTheWholeBasePathSegment() {
        assertThrows(IllegalArgumentException.class, () -> config("--auth", "oidc", "--oidc-issuer", "https://idp.example",
                "--oidc-client-id", "c", "--public-url", "https://jc.example.org/xjc", "--base-path", "/jc", "--oidc-allow-any"));
        config("--auth", "oidc", "--oidc-issuer", "https://idp.example", "--oidc-client-id", "c",
                "--public-url", "https://jc.example.org/tools/jc", "--base-path", "/jc", "--oidc-allow-any");
    }

    @Test
    void aBasicModeRoleChangeAppliesWithoutWaitingForTheCache() throws Exception {
        Path users = tmp.resolve("users");
        Files.writeString(users, "dave:" + Passwords.hash("dave-password-1".toCharArray()) + ":admin\n");
        Auth auth = new Auth(config("--auth", "basic", "--users-file", users.toString(), "--allow-write"));
        String h = "Basic " + java.util.Base64.getEncoder().encodeToString("dave:dave-password-1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(auth.verifyBasic(h, "10.0.0.3").admin());
        Files.writeString(users, Files.readString(users).replace(":admin", ":viewer"));
        Files.setLastModifiedTime(users, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        assertFalse(auth.verifyBasic(h, "10.0.0.3").admin(), "the cached admin role must follow the users file");
    }

    @Test
    void aRequestThatNeverCompletesIsDropped() throws Exception {
        start("--auth", "token", "--token", TOKEN);
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", server.port())) {
            s.setSoTimeout(25_000);
            s.getOutputStream().write("GET /api/vms HTTP/1.1\r\nHost: 127.0.0.1\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            long start = System.nanoTime();
            int b = s.getInputStream().read(); // the server gives up: close, or a 408 before it
            long sec = java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
            assertTrue(sec <= 15, "a partial request held the connection " + sec + " s (read " + b + ")");
        }
    }
}
