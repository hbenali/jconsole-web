package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Starts the real server in-process (monitoring its own JVM) and talks HTTP to it. */
class WebServerTest {
    private static final String TOKEN = "test-token-123";
    private WebServer server;
    private Targets targets;
    private String base;
    // do not follow redirects: we assert on them
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private void start(String... args) throws Exception {
        String[] all = new String[args.length + 5];
        all[0] = "-p"; all[1] = "0"; all[2] = "--token"; all[3] = TOKEN; all[4] = "--no-local";
        System.arraycopy(args, 0, all, 5, args.length);
        Config cfg = Config.parse(all, Map.of());
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @BeforeEach
    void setUp() throws Exception {
        start();
    }

    @AfterEach
    void tearDown() {
        server.stop();
        targets.close();
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.GET().build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.POST(BodyPublishers.ofString(body)).build(), BodyHandlers.ofString());
    }

    private static final String AUTH = "Authorization";
    private static final String BEARER = "Bearer " + TOKEN;

    @Test
    void apiRequiresAuthentication() throws Exception {
        assertEquals(401, get("/api/vms").statusCode());
        assertEquals(401, get("/api/vms", AUTH, "Bearer wrong-token-xx").statusCode());
        assertEquals(401, get("/api/vms/self/mbeans").statusCode());
        assertEquals(200, get("/api/vms", AUTH, BEARER).statusCode());
    }

    @Test
    void themeScriptIsServedAndLinkedFromLoginAndIndex() throws Exception {
        HttpResponse<String> js = get("/theme.js");
        assertEquals(200, js.statusCode());
        assertTrue(js.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"));
        assertTrue(get("/").body().contains("src=\"theme.js\""), "login page must apply the saved theme");
        assertTrue(get("/", AUTH, BEARER).body().contains("id=\"theme\""), "index needs the theme switch");
        assertTrue(get("/", AUTH, BEARER).body().contains("id=\"ver\""), "index needs the version footer");
    }

    @Test
    void unauthenticatedIndexIsTheLoginPage() throws Exception {
        assertTrue(get("/").body().contains("action=\"login\""));
    }

    @Test
    void tokenInTheQueryStringNoLongerSignsIn() throws Exception {
        // the token used to be accepted in /?token=..., which lands in history, proxy logs and Referer headers
        HttpResponse<String> r = get("/?token=" + TOKEN);
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Set-Cookie").isEmpty(), "no session from a query string");
        assertTrue(r.body().contains("action=\"login\""), "still the sign-in page");
    }

    @Test
    void formPostWithOriginNullIsAcceptedOnlyWhenTheBrowserSaysSameOrigin() throws Exception {
        // Chrome and Firefox send "Origin: null" for same-origin form posts when Referrer-Policy is no-referrer, so the
        // sign-in form was refused in real browsers; a post from another site must still be refused
        String form = "application/x-www-form-urlencoded";
        assertEquals(303, post("/login", "token=" + TOKEN, "Content-Type", form, "Origin", "null", "Sec-Fetch-Site", "same-origin").statusCode());
        assertEquals(403, post("/login", "token=" + TOKEN, "Content-Type", form, "Origin", "null", "Sec-Fetch-Site", "cross-site").statusCode());
        assertEquals(403, post("/login", "token=" + TOKEN, "Content-Type", form, "Origin", "null").statusCode());
        assertEquals(403, post("/login", "token=" + TOKEN, "Content-Type", form, "Origin", "http://evil.example", "Sec-Fetch-Site", "same-origin").statusCode());
    }

    @Test
    void signInFormSetsAHardenedCookieAndLoginScriptIsServed() throws Exception {
        HttpResponse<String> js = get("/login.js");
        assertEquals(200, js.statusCode());
        assertTrue(js.body().contains("#token="), "the fragment sign-in script");
        assertTrue(get("/").body().contains("src=\"login.js\""));
        HttpResponse<String> r = post("/login", "token=" + TOKEN, "Content-Type", "application/x-www-form-urlencoded");
        assertEquals(303, r.statusCode());
        String c = r.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(c.contains("HttpOnly") && c.contains("SameSite=Strict"), c);
        String cookie = c.substring(0, c.indexOf(';'));
        assertEquals(200, get("/api/info", "Cookie", cookie).statusCode());
        assertTrue(get("/", "Cookie", cookie).body().contains("tab-overview"));
        assertEquals(401, post("/login", "token=nope-nope-nope", "Content-Type", "application/x-www-form-urlencoded").statusCode());
    }

    @Test
    void securityHeadersAreSet() throws Exception {
        HttpResponse<String> r = get("/");
        assertTrue(r.headers().firstValue("Content-Security-Policy").orElse("").contains("script-src 'self'"));
        assertEquals("nosniff", r.headers().firstValue("X-Content-Type-Options").orElse(""));
    }

    @Test
    void loginIsRateLimited() throws Exception {
        for (int i = 0; i < 10; i++) {
            assertEquals(401, post("/login", "{\"token\":\"wrong-wrong-" + i + "\"}", "Content-Type", "application/json").statusCode());
        }
        // locked out, even with the right token
        assertEquals(429, post("/login", "{\"token\":\"" + TOKEN + "\"}", "Content-Type", "application/json").statusCode());
    }

    @Test
    void dnsRebindingHostIsRefused() throws Exception {
        // java.net.http forbids setting Host, so use a raw socket
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", server.port())) {
            s.getOutputStream().write(("GET /api/info HTTP/1.1\r\nHost: evil.example\r\nAuthorization: " + BEARER
                    + "\r\nConnection: close\r\n\r\n").getBytes());
            String resp = new String(s.getInputStream().readAllBytes());
            assertTrue(resp.startsWith("HTTP/1.1 421"), resp);
        }
    }

    @Test
    void writesAreDisabledByDefault() throws Exception {
        HttpResponse<String> r = post("/api/vms/self/gc", "{}", AUTH, BEARER, "Content-Type", "application/json");
        assertEquals(403, r.statusCode());
        assertTrue(r.body().contains("--allow-write"));
    }

    @Test
    void arbitraryConnectIsDisabledByDefault() throws Exception {
        HttpResponse<String> r = post("/api/vms/connect", "{\"url\":\"service:jmx:rmi:///jndi/rmi://127.0.0.1:1/x\"}",
                AUTH, BEARER, "Content-Type", "application/json");
        assertEquals(403, r.statusCode());
    }

    @Test
    void readsOwnJvm() throws Exception {
        HttpResponse<String> r = get("/api/vms/self/sample", AUTH, BEARER);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"heap\""));
        assertEquals(200, get("/api/vms/self/threads", AUTH, BEARER).statusCode());
        assertEquals(200, get("/api/vms/self/mbean?name=java.lang:type=Memory", AUTH, BEARER).statusCode());
        assertEquals(400, get("/api/vms/self/mbean?name=java.lang:*", AUTH, BEARER).statusCode());
        assertEquals(404, get("/api/vms/nope/sample", AUTH, BEARER).statusCode());
    }

    @Test
    void crossOriginAndNonJsonWritesAreRefusedWhenWritesAreEnabled() throws Exception {
        tearDown();
        start("--allow-write");
        String host = "127.0.0.1:" + server.port();
        // Origin of another site
        assertEquals(403, post("/api/vms/self/gc", "{}", AUTH, BEARER, "Content-Type", "application/json",
                "Origin", "http://evil.example").statusCode());
        // same origin works
        assertEquals(200, post("/api/vms/self/gc", "{}", AUTH, BEARER, "Content-Type", "application/json",
                "Origin", "http://" + host).statusCode());
        // a "simple" content type (what a cross-site form can send) is refused
        assertEquals(415, post("/api/vms/self/gc", "{}", AUTH, BEARER, "Content-Type", "text/plain").statusCode());
    }

    @Test
    void invokeChecksTheDeclaredSignature() throws Exception {
        tearDown();
        start("--allow-write");
        String ok = "{\"name\":\"java.lang:type=Memory\",\"operation\":\"gc\",\"signature\":[],\"params\":[]}";
        assertEquals(200, post("/api/vms/self/invoke", ok, AUTH, BEARER, "Content-Type", "application/json").statusCode());
        String bad = "{\"name\":\"java.lang:type=Memory\",\"operation\":\"gc\",\"signature\":[\"int\"],\"params\":[\"1\"]}";
        assertEquals(400, post("/api/vms/self/invoke", bad, AUTH, BEARER, "Content-Type", "application/json").statusCode());
    }

    @Test
    void basePathMovesTheWholeApp() throws Exception {
        tearDown();
        start("--base-path", "/jc/");
        assertEquals(404, get("/").statusCode());
        assertEquals(404, get("/api/info").statusCode());
        assertEquals(404, get("/jcx/").statusCode());
        HttpResponse<String> r = get("/jc");
        assertEquals(302, r.statusCode());
        assertEquals("/jc/", r.headers().firstValue("Location").orElse(""));
        assertEquals(200, get("/jc/style.css").statusCode());
        assertEquals(401, get("/jc/api/info").statusCode());
        assertEquals(200, get("/jc/api/info", "Authorization", "Bearer " + TOKEN).statusCode());
        String page = get("/jc/").body();
        assertTrue(page.contains("action=\"login\""), page);
        assertTrue(page.contains("href=\"style.css\""), page);
    }

    @Test
    void basePathIsValidated() {
        assertEquals("", Config.normalizeBasePath("/"));
        assertEquals("/a/b", Config.normalizeBasePath("a//b/"));
        for (String bad : new String[] {"/a/../b", "/a b", "/a?x", "/..", "/a\\b"}) {
            assertThrows(IllegalArgumentException.class, () -> Config.normalizeBasePath(bad), bad);
        }
    }
}
