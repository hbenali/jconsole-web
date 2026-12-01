package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.Headers;
import java.io.ObjectInputFilter;
import java.net.InetAddress;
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

/** Regression tests for the findings of the manual security review. Each fails without its fix. */
class HardeningTest {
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
        Audit.sink(null);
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

    // ---- 1. JMX URL injection ---------------------------------------------------------

    @Test
    void dynamicUrlsAreLimitedToRmiOverJndiRmi() {
        assertEquals("localhost", Targets.dynamicHost("service:jmx:rmi:///jndi/rmi://localhost:9010/jmxrmi"));
        assertEquals("h.example.org", Targets.dynamicHost("service:jmx:rmi://h.example.org:9011/jndi/rmi://h.example.org:9010/jmxrmi"));
        assertEquals("h.example.org", Targets.dynamicHost("service:jmx:rmi://h.example.org/jndi/rmi://h.example.org/jmxrmi"));
        assertNull(Targets.dynamicHost("service:jmx:rmi:///jndi/ldap://attacker.example:1389/x"));       // JNDI injection
        assertNull(Targets.dynamicHost("service:jmx:rmi:///jndi/dns://attacker.example/x"));
        assertNull(Targets.dynamicHost("service:jmx:rmi:///stub/rO0ABXNy"));                              // caller-supplied stub
        assertNull(Targets.dynamicHost("service:jmx:iiop:///jndi/corbaname:iiop:h:1#x"));
        assertNull(Targets.dynamicHost("service:jmx:jmxmp://h:1"));
        assertNull(Targets.dynamicHost("service:jmx:rmi://a.example/jndi/rmi://b.example/x"));            // second host would hide the first
        assertNull(Targets.dynamicHost("service:jmx:rmi:///jndi/rmi://h:1/x\nservice:jmx:rmi:///jndi/ldap://e/x"));
        assertNull(Targets.dynamicHost(null));
    }

    @Test
    void connectRefusesJndiInjectionAndHostsOutsideTheList() throws Exception {
        start("--token", "test-token-123", "--allow-connect", "--allow-write", "--connect-allow-host", "ok.example.org");
        String a = "Bearer test-token-123";
        HttpResponse<String> r = req("POST", "/api/vms/connect", "{\"url\":\"service:jmx:rmi:///jndi/ldap://127.0.0.1:1389/x\"}",
                "Authorization", a, "Content-Type", "application/json");
        assertEquals(400, r.statusCode());
        r = req("POST", "/api/vms/connect", "{\"url\":\"service:jmx:rmi:///jndi/rmi://other.example.org:9010/jmxrmi\"}",
                "Authorization", a, "Content-Type", "application/json");
        assertEquals(403, r.statusCode());
        assertTrue(r.body().contains("--connect-allow-host"));
        // and the JSON content type is required here too
        assertEquals(415, req("POST", "/api/vms/connect", "{}", "Authorization", a, "Content-Type", "text/plain").statusCode());
    }

    // ---- 2. deserialization filter ----------------------------------------------------

    private static ObjectInputFilter.FilterInfo info(Class<?> c) {
        return new ObjectInputFilter.FilterInfo() {
            public Class<?> serialClass() { return c; }
            public long arrayLength() { return -1; }
            public long depth() { return 1; }
            public long references() { return 1; }
            public long streamBytes() { return 100; }
        };
    }

    @Test
    void serialFilterAllowsManagementTypesAndRejectsGadgetPackages() throws Exception {
        ObjectInputFilter f = SerialFilter.filter();
        assertEquals(ObjectInputFilter.Status.ALLOWED, f.checkInput(info(java.util.ArrayList.class)));
        assertEquals(ObjectInputFilter.Status.ALLOWED, f.checkInput(info(javax.management.ObjectName.class)));
        assertEquals(ObjectInputFilter.Status.ALLOWED, f.checkInput(info(javax.management.openmbean.CompositeDataSupport.class)));
        Class<?> templates = Class.forName("com.sun.org.apache.xalan.internal.xsltc.trax.TemplatesImpl");
        assertEquals(ObjectInputFilter.Status.REJECTED, f.checkInput(info(templates)));
        assertEquals(ObjectInputFilter.Status.REJECTED, f.checkInput(info(javax.script.SimpleBindings.class)));
        // limits
        ObjectInputFilter.FilterInfo deep = new ObjectInputFilter.FilterInfo() {
            public Class<?> serialClass() { return String.class; }
            public long arrayLength() { return -1; }
            public long depth() { return 41; }
            public long references() { return 1; }
            public long streamBytes() { return 1; }
        };
        assertEquals(ObjectInputFilter.Status.REJECTED, f.checkInput(deep));
    }

    // ---- 3. bearer brute force --------------------------------------------------------

    @Test
    void wrongBearerTokensAreThrottled() throws Exception {
        start("--token", "test-token-123");
        for (int i = 0; i < 10; i++) {
            assertEquals(401, req("GET", "/api/vms", null, "Authorization", "Bearer guess-" + i).statusCode());
        }
        assertEquals(429, req("GET", "/api/vms", null, "Authorization", "Bearer guess-x").statusCode());
        // locked out even with the right token for a minute, like the sign-in form
        assertEquals(429, req("GET", "/api/vms", null, "Authorization", "Bearer test-token-123").statusCode());
    }

    // ---- 5. lockout behind a proxy ----------------------------------------------------

    @Test
    void clientAddressBehindTrustedProxyIsTheNearestUntrustedHop() throws Exception {
        Config cfg = Config.parse(new String[] {"--auth", "header", "--trusted-proxy", "10.0.0.0/8"}, Map.of());
        Auth auth = new Auth(cfg);
        InetAddress proxy = InetAddress.getByName("10.0.0.5");
        Headers h = new Headers();
        h.add("X-Forwarded-For", "6.6.6.6, 203.0.113.7, 10.0.0.9");
        // the client may prepend anything; only hops added by trusted proxies count
        assertEquals("203.0.113.7", auth.clientAddress(proxy, h));
        // a peer that is not a trusted proxy cannot choose its own key
        assertEquals("198.51.100.4", auth.clientAddress(InetAddress.getByName("198.51.100.4"), h));
        Headers bad = new Headers();
        bad.add("X-Forwarded-For", "not-an-ip");
        assertEquals("10.0.0.5", auth.clientAddress(proxy, bad));
        assertEquals("10.0.0.5", auth.clientAddress(proxy, new Headers()));
    }

    // ---- 6. process list ---------------------------------------------------------------

    @Test
    void localVmNamesDropTheArguments() {
        assertEquals("com.example.Main", Targets.shortName("com.example.Main --db-password hunter2 -Dtoken=abc"));
        assertEquals("app.jar", Targets.shortName("app.jar --secret=x"));
        assertEquals("(unnamed)", Targets.shortName("  "));
        assertEquals("(unnamed)", Targets.shortName(null));
    }

    // ---- 7. OIDC pending-login flood ---------------------------------------------------

    @Test
    void oidcLoginStartsAreRateLimitedPerClient() throws Exception {
        // an issuer that cannot be reached still counts the attempt before any network call is needed
        start("--auth", "oidc", "--oidc-issuer", "http://127.0.0.1:1", "--oidc-client-id", "x",
                "--public-url", "http://127.0.0.1:8080", "--allowed-user", "u");
        for (int i = 0; i < 10; i++) {
            assertEquals(502, req("GET", "/oidc/login", null).statusCode());
        }
        assertEquals(429, req("GET", "/oidc/login", null).statusCode());
    }

    // ---- 9. __Host- cookies -------------------------------------------------------------

    @Test
    void httpsPublicUrlGivesHostPrefixedSecureCookies() throws Exception {
        Path users = tmp.resolve("u");
        Files.writeString(users, "alice:" + Passwords.hash("alice-password".toCharArray()) + "\n");
        start("--auth", "form", "--users-file", users.toString(), "--public-url", "https://jc.example.org");
        HttpResponse<String> r = req("POST", "/login", "username=alice&password=alice-password",
                "Content-Type", "application/x-www-form-urlencoded");
        assertEquals(303, r.statusCode());
        String c = r.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(c.startsWith("__Host-jcw_session="), c);
        assertTrue(c.contains("Secure") && c.contains("Path=/") && !c.contains("Domain"), c);
        String cookie = c.substring(0, c.indexOf(';'));
        assertEquals(200, req("GET", "/api/vms", null, "Cookie", cookie).statusCode());
    }

    // ---- env vars and secret files ------------------------------------------------------

    @Test
    void everyOptionCanComeFromTheEnvironment() {
        Config c = Config.parse(new String[0], Map.of(
                "JCONSOLE_WEB_PORT", "9123", "JCONSOLE_WEB_HOST", "0.0.0.0", "JCONSOLE_WEB_ALLOW_WRITE", "true",
                "JCONSOLE_WEB_NO_LOCAL", "1", "JCONSOLE_WEB_NO_SELF", "false", "JCONSOLE_WEB_AUTH", "form",
                "JCONSOLE_WEB_TARGET", "a=service:jmx:rmi:///jndi/rmi://h:1/x,\nb=service:jmx:rmi:///jndi/rmi://h:2/y",
                "JCONSOLE_WEB_TRUSTED_PROXY", "10.0.0.0/8, 192.168.0.0/16"));
        assertEquals(9123, c.port);
        assertEquals("0.0.0.0", c.host);
        assertTrue(c.allowWrite && c.noLocal);
        assertFalse(c.noSelf);
        assertEquals("form", c.auth);
        assertEquals(2, c.targets.size());
        assertEquals("b", c.targets.get(1).name());
        assertEquals(List.of("10.0.0.0/8", "192.168.0.0/16"), c.trustedProxies);
    }

    @Test
    void commandLineWinsOverTheEnvironment() {
        Config c = Config.parse(new String[] {"--port", "7000"}, Map.of("JCONSOLE_WEB_PORT", "9000"));
        assertEquals(7000, c.port);
    }

    @Test
    void badBooleanInTheEnvironmentIsAnError() {
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[0], Map.of("JCONSOLE_WEB_ALLOW_WRITE", "maybe")));
    }

    @Test
    void secretsCanBeReadFromFilesAndNeverFromBothPlaces() throws Exception {
        Path tok = tmp.resolve("token");
        Files.writeString(tok, "file-token-123456\n");
        Path jmx = tmp.resolve("jmxpw");
        Files.writeString(jmx, "jmx-secret\r\n");
        Path oidc = tmp.resolve("oidc");
        Files.writeString(oidc, "client-secret");
        Config c = Config.parse(new String[0], Map.of("JCONSOLE_WEB_TOKEN_FILE", tok.toString(),
                "JCONSOLE_WEB_JMX_PASSWORD_FILE", jmx.toString(), "JCONSOLE_WEB_OIDC_CLIENT_SECRET_FILE", oidc.toString()));
        assertEquals("file-token-123456", c.token);          // trailing newline removed
        assertEquals("jmx-secret", c.jmxPassword);
        assertEquals("client-secret", c.oidcClientSecret);
        // plain environment secrets still work
        Config p = Config.parse(new String[0], Map.of("JCONSOLE_WEB_JMX_PASSWORD", "pw", "JCONSOLE_WEB_OIDC_CLIENT_SECRET", "s"));
        assertEquals("pw", p.jmxPassword);
        assertEquals("s", p.oidcClientSecret);
        // both a secret and its file: refuse instead of guessing
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[0],
                Map.of("JCONSOLE_WEB_TOKEN", "plain-token-123", "JCONSOLE_WEB_TOKEN_FILE", tok.toString())));
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[0],
                Map.of("JCONSOLE_WEB_JMX_PASSWORD", "pw", "JCONSOLE_WEB_JMX_PASSWORD_FILE", jmx.toString())));
    }

    @Test
    void secretFilesAreChecked() throws Exception {
        Path empty = tmp.resolve("empty");
        Files.writeString(empty, "\n");
        assertThrows(IllegalArgumentException.class, () -> Config.readSecretFile("t", empty.toString()));
        assertThrows(IllegalArgumentException.class, () -> Config.readSecretFile("t", tmp.resolve("missing").toString()));
        assertThrows(IllegalArgumentException.class, () -> Config.readSecretFile("t", tmp.toString())); // a directory
        Path big = tmp.resolve("big");
        Files.writeString(big, "x".repeat(5000));
        assertThrows(IllegalArgumentException.class, () -> Config.readSecretFile("t", big.toString()));
    }

    // ---- audit log ------------------------------------------------------------------------

    @Test
    void writesAndFailedLoginsAreAuditedAndCannotForgeLines() throws Exception {
        List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
        Audit.sink(lines::add);
        start("--token", "test-token-123", "--allow-write");
        String a = "Bearer test-token-123";
        req("GET", "/api/vms", null, "Authorization", "Bearer wrong-token-x");
        // an operation name that tries to start a second log line
        req("POST", "/api/vms/self/invoke",
                "{\"name\":\"java.lang:type=Memory\",\"operation\":\"gc\\nFAKE event=login user=root\",\"signature\":[],\"params\":[]}",
                "Authorization", a, "Content-Type", "application/json");
        req("POST", "/api/vms/self/gc", "{}", "Authorization", a, "Content-Type", "application/json");
        assertTrue(lines.stream().anyMatch(l -> l.contains("event=login-failed") && l.contains("mode=token-bearer")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("event=write") && l.contains("action=gc") && l.contains("user=token")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("action=invoke") && l.contains("operation=gc?FAKE event=login user=root")), lines.toString());
        // no entry contains a line break, so the injected text stayed inside one event
        assertTrue(lines.stream().noneMatch(l -> l.contains("\n") || l.contains("\r")), lines.toString());
        assertTrue(lines.stream().noneMatch(l -> l.startsWith("FAKE")), lines.toString());
    }

    @Test
    void refusedWritesAreAudited() throws Exception {
        List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
        Audit.sink(lines::add);
        start("--token", "test-token-123"); // writes disabled
        assertEquals(403, req("POST", "/api/vms/self/gc", "{}", "Authorization", "Bearer test-token-123",
                "Content-Type", "application/json").statusCode());
        assertTrue(lines.stream().anyMatch(l -> l.contains("event=write-denied") && l.contains("action=gc")), lines.toString());
    }

    @Test
    void auditValuesAreReducedToPrintableAscii() {
        assertEquals("a?b?c", Audit.clean("a\nb\rc"));
        assertEquals("caf?", Audit.clean("caf\u00e9"));
        assertEquals("-", Audit.clean(null));
        assertEquals(300, Audit.clean("x".repeat(1000)).length());
    }

    // ---- LDAP ------------------------------------------------------------------------------

    @Test
    void ldapOverPlainTextIsRefusedExceptOnLoopback() {
        assertThrows(IllegalArgumentException.class, () -> Ldap.validate("ldap://dc.example.org:389", "uid={0},dc=x"));
        Ldap.validate("ldaps://dc.example.org:636", "uid={0},dc=x");
        Ldap.validate("ldap://localhost:389", "uid={0},dc=x");
        Ldap.validate("ldap://127.0.0.1/", "uid={0},dc=x");
        assertThrows(IllegalArgumentException.class, () -> Ldap.validate("ldaps://dc.example.org", "uid=nobody,dc=x")); // no {0}
    }
}
