package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The API description (src/main/resources/web/openapi.json) against the router: every path the router matches is
 * described, and every described operation reaches a handler (not the router's own "not found").
 */
class OpenApiTest {
    private static final String TOKEN = "openapi-test-token-0123";
    private static final Path SPEC = Path.of("src/main/resources/web/openapi.json");
    private static final Path ROUTER = Path.of("src/main/java/io/github/hbenali/jconsoleweb/WebServer.java");
    /** Routes for the browser, not the API: the page itself and the OIDC redirects. */
    private static final Set<String> PAGES = Set.of("/", "/oidc/login", "/oidc/callback");

    private WebServer server;
    private Targets targets;
    private String base;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    @BeforeEach
    void setUp() throws Exception {
        Config cfg = Config.parse(new String[] {"-p", "0", "--token", TOKEN, "--no-local"}, Map.of());
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void tearDown() {
        server.stop();
        targets.close();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec() throws Exception {
        return (Map<String, Object>) Json.parse(Files.readString(SPEC));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> paths() throws Exception {
        return (Map<String, Object>) spec().get("paths");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDescriptionIsOpenApi31WithTheProjectsVersion() throws Exception {
        Map<String, Object> s = spec();
        assertEquals("3.1.0", s.get("openapi"));
        String pom = Files.readString(Path.of("pom.xml"));
        Matcher m = Pattern.compile("<artifactId>jconsole-web</artifactId>\\s*<version>([^<]+)</version>").matcher(pom);
        assertTrue(m.find());
        assertEquals(m.group(1), ((Map<String, Object>) s.get("info")).get("version"), "bump info.version with the project");
    }

    @Test
    void theServerServesTheDescription() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/openapi.json"))
                .header("Authorization", "Bearer " + TOKEN).build(), BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        assertEquals(Files.readString(SPEC), r.body());
        assertEquals(401, http.send(HttpRequest.newBuilder(URI.create(base + "/api/openapi.json")).build(),
                BodyHandlers.ofString()).statusCode(), "behind sign-in like the rest of the API");
    }

    @Test
    void everyPathTheRouterMatchesIsDescribed() throws Exception {
        String src = Files.readString(ROUTER);
        Set<String> segments = new TreeSet<>();
        for (String p : paths().keySet()) {
            for (String part : p.split("/")) {
                segments.add(part);
            }
        }
        List<String> missing = new ArrayList<>();
        Matcher seg = Pattern.compile("\\b(?:seg\\[\\d]|what)\\.equals\\(\"([^\"]+)\"\\)").matcher(src);
        while (seg.find()) {
            if (!segments.contains(seg.group(1))) {
                missing.add(seg.group(1));
            }
        }
        Matcher path = Pattern.compile("\\b(?:path|getRawPath\\(\\))\\.equals\\(\"(/[^\"]*)\"\\)").matcher(src);
        int pathCount = 0;
        while (path.find()) {
            pathCount++;
            if (!PAGES.contains(path.group(1)) && !paths().containsKey(path.group(1))) {
                missing.add(path.group(1));
            }
        }
        assertTrue(pathCount >= 4, "the router's top-level paths were found");
        assertTrue(segments.contains("notifications") && segments.contains("snapshot"));
        assertTrue(missing.isEmpty(), "routed but not in openapi.json: " + missing);
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyDescribedApiOperationReachesAHandler() throws Exception {
        List<String> unrouted = new ArrayList<>();
        int checked = 0;
        for (Map.Entry<String, Object> e : paths().entrySet()) {
            if (!e.getKey().startsWith("/api/")) {
                continue;
            }
            Map<String, Object> item = (Map<String, Object>) e.getValue();
            for (String method : List.of("get", "post", "delete")) {
                Map<String, Object> op = (Map<String, Object>) item.get(method);
                if (op == null) {
                    continue;
                }
                String url = base + e.getKey().replace("{id}", "self").replace("{tid}", "1").replace("{rid}", "1");
                String query = requiredQuery((List<Object>) item.get("parameters"), (List<Object>) op.get("parameters"));
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url + query)).timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + TOKEN);
                switch (method) {
                    case "get" -> b.GET();
                    case "delete" -> b.DELETE();
                    // an empty object: enough to be routed, never enough to change anything
                    default -> b.header("Content-Type", "application/json").POST(BodyPublishers.ofString("{}"));
                }
                // streams stay open: read the status, then only a short body
                HttpResponse<InputStream> r = http.send(b.build(), BodyHandlers.ofInputStream());
                String body;
                try (InputStream in = r.body()) {
                    body = r.statusCode() == 404 || r.statusCode() == 405
                            ? new String(in.readNBytes(200), StandardCharsets.UTF_8) : "";
                }
                checked++;
                if (body.equals("{\"error\":\"not found\"}") || body.contains("method not allowed")) {
                    unrouted.add(method.toUpperCase(java.util.Locale.ROOT) + " " + e.getKey() + " -> " + r.statusCode());
                }
            }
        }
        assertTrue(checked >= 25, "checked " + checked);
        assertTrue(unrouted.isEmpty(), "in openapi.json but not routed: " + unrouted);
    }

    @SuppressWarnings("unchecked")
    private static String requiredQuery(List<Object> pathParams, List<Object> opParams) {
        StringBuilder q = new StringBuilder();
        List<Object> all = new ArrayList<>();
        if (pathParams != null) {
            all.addAll(pathParams);
        }
        if (opParams != null) {
            all.addAll(opParams);
        }
        for (Object o : all) {
            Map<String, Object> p = (Map<String, Object>) o;
            if ("query".equals(p.get("in")) && Boolean.TRUE.equals(p.get("required"))) {
                Object example = p.get("example");
                assertNotNull(example, "a required query parameter has an example: " + p.get("name"));
                q.append(q.length() == 0 ? '?' : '&').append(p.get("name")).append('=')
                        .append(URLEncoder.encode(String.valueOf(example), StandardCharsets.UTF_8));
            }
        }
        return q.toString();
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyReferenceResolves() throws Exception {
        Map<String, Object> s = spec();
        String text = Files.readString(SPEC);
        Matcher m = Pattern.compile("\"\\$ref\": \"#/components/(\\w+)/([\\w-]+)\"").matcher(text);
        Map<String, Object> components = (Map<String, Object>) s.get("components");
        int refs = 0;
        while (m.find()) {
            refs++;
            Map<String, Object> group = (Map<String, Object>) components.get(m.group(1));
            assertNotNull(group, m.group(1));
            assertTrue(group.containsKey(m.group(2)), "unresolved $ref " + m.group());
        }
        assertTrue(refs > 20);
        assertFalse(text.contains("\"$ref\": \"#/definitions"), "OpenAPI 3 refs only");
    }
}
