package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.management.ObjectName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** --allow-operation / --allow-attribute: with a list, only the listed writes are possible. */
class WritePolicyTest {
    private static final String TOKEN = "write-policy-test-token-0123456789";
    private WebServer server;
    private Targets targets;
    private String base;
    private final HttpClient http = HttpClient.newHttpClient();

    private static Config config(String... args) {
        List<String> all = new ArrayList<>(List.of("-p", "0", "--no-local"));
        all.addAll(List.of(args));
        Config cfg = Config.parse(all.toArray(new String[0]), Map.of());
        cfg.validate();
        return cfg;
    }

    private void start(String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--auth", "token", "--token", TOKEN));
        a.addAll(List.of(args));
        Config cfg = config(a.toArray(new String[0]));
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
            targets.close();
        }
    }

    private HttpResponse<String> post(String path, String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString(json)).build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + TOKEN).build(),
                BodyHandlers.ofString());
    }

    @Test
    void patternsMatchMBeanAndName() throws Exception {
        WritePolicy p = WritePolicy.of(List.of("java.lang:type=Memory#gc", "com.example:type=Cache,*#clear*"), List.of("com.example:*#Level"));
        assertTrue(p.restricted());
        assertTrue(p.mayInvoke(new ObjectName("java.lang:type=Memory"), "gc"));
        assertFalse(p.mayInvoke(new ObjectName("java.lang:type=Memory"), "gcx"));
        assertFalse(p.mayInvoke(new ObjectName("java.lang:type=Threading"), "gc"));
        assertTrue(p.mayInvoke(new ObjectName("com.example:type=Cache,name=users"), "clearAll"));
        assertFalse(p.mayInvoke(new ObjectName("com.example:type=Other,name=users"), "clearAll"));
        assertTrue(p.maySet(new ObjectName("com.example:type=Log"), "Level"));
        assertFalse(p.maySet(new ObjectName("com.example:type=Log"), "level"), "names are case-sensitive, like JMX");
        assertFalse(p.maySet(new ObjectName("java.lang:type=Memory"), "Verbose"));
        WritePolicy open = WritePolicy.of(List.of(), List.of());
        assertFalse(open.restricted());
        assertTrue(open.mayInvoke(new ObjectName("java.lang:type=Memory"), "anything"));
    }

    @Test
    void aStarInTheNameIsTheOnlyWildcard() throws Exception {
        WritePolicy p = WritePolicy.of(List.of("*:*#reset.Peak"), List.of());
        assertFalse(p.mayInvoke(new ObjectName("a:b=c"), "resetXPeak"), "a dot is a dot, not a regex");
        assertTrue(WritePolicy.of(List.of("*:*#reset*"), List.of()).mayInvoke(new ObjectName("a:b=c"), "resetPeakThreadCount"));
    }

    @Test
    void badPatternsAndAListWithoutWritesAreRefusedAtStart() {
        String[][] cases = {
            {"OBJECT-NAME-PATTERN#NAME", "--allow-write", "--allow-operation", "java.lang:type=Memory"},
            {"not a valid MBean name", "--allow-write", "--allow-operation", "not an object name#gc"},
            {"OBJECT-NAME-PATTERN#NAME", "--allow-write", "--allow-operation", "java.lang:type=Memory#"},
            {"not an operation or attribute name", "--allow-write", "--allow-attribute", "java.lang:type=Memory#a(b)"},
            // an allowlist without --allow-write allows nothing: say so instead of starting
            {"need --allow-write", "--allow-operation", "java.lang:type=Memory#gc"},
        };
        for (String[] c : cases) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> config(java.util.Arrays.copyOfRange(c, 1, c.length)), String.join(" ", c));
            assertTrue(e.getMessage().contains(c[0]), e.getMessage());
        }
    }

    @Test
    void environmentListsOfPatternsSplitOnNewlinesOnly() {
        Config c = Config.parse(new String[] {"-p", "0"}, Map.of("JCONSOLE_WEB_ALLOW_WRITE", "true",
                "JCONSOLE_WEB_ALLOW_OPERATION", "java.lang:type=GarbageCollector,name=G1 Young Generation#*\njava.lang:type=Memory#gc"));
        c.validate();
        assertEquals(List.of("java.lang:type=GarbageCollector,name=G1 Young Generation#*", "java.lang:type=Memory#gc"), c.allowOperations);
    }

    @Test
    void anEnvironmentListThatIsSetButEmptyIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[] {"-p", "0"},
                Map.of("JCONSOLE_WEB_ALLOW_WRITE", "true", "JCONSOLE_WEB_ALLOW_OPERATION", " \n \n")).validate(),
                "a blank list would silently mean: every write allowed");
        assertTrue(e.getMessage().contains("JCONSOLE_WEB_ALLOW_OPERATION"), e.getMessage());
    }

    @Test
    void onlyListedOperationsAndAttributesCanBeWritten() throws Exception {
        start("--allow-write", "--allow-operation", "java.lang:type=Memory#gc", "--allow-attribute", "java.lang:type=Memory#Verbose");
        assertEquals(200, post("/api/vms/self/gc", "{}").statusCode());
        assertEquals(200, post("/api/vms/self/invoke", "{\"name\":\"java.lang:type=Memory\",\"operation\":\"gc\"}").statusCode());
        HttpResponse<String> other = post("/api/vms/self/invoke", "{\"name\":\"java.lang:type=Threading\",\"operation\":\"resetPeakThreadCount\"}");
        assertEquals(403, other.statusCode(), other.body());
        assertTrue(other.body().contains("--allow-operation"), other.body());
        assertEquals(200, post("/api/vms/self/attribute", "{\"name\":\"java.lang:type=Memory\",\"attribute\":\"Verbose\",\"value\":\"false\"}").statusCode());
        assertEquals(403, post("/api/vms/self/attribute",
                "{\"name\":\"java.lang:type=ClassLoading\",\"attribute\":\"Verbose\",\"value\":\"false\"}").statusCode());
    }

    @Test
    void gcIsAnOperationLikeAnyOther() throws Exception {
        start("--allow-write", "--allow-operation", "java.lang:type=Threading#resetPeakThreadCount");
        assertEquals(403, post("/api/vms/self/gc", "{}").statusCode());
        assertEquals(false, ((Map<?, ?>) Json.parse(get("/api/info").body())).get("allowGc"), "the page hides its GC button");
    }

    @Test
    void theMBeanViewShowsWhatTheListAllows() throws Exception {
        start("--allow-write", "--allow-operation", "java.lang:type=Threading#resetPeakThreadCount");
        String d = get("/api/vms/self/mbean?name=" + URLEncoder.encode("java.lang:type=Threading", StandardCharsets.UTF_8)).body();
        Map<?, ?> m = (Map<?, ?>) Json.parse(d);
        for (Object o : (List<?>) m.get("operations")) {
            Map<?, ?> op = (Map<?, ?>) o;
            boolean listed = op.get("name").equals("resetPeakThreadCount");
            assertEquals(listed, op.get("allowed"), String.valueOf(op.get("name")));
        }
        for (Object o : (List<?>) m.get("attributes")) {
            Map<?, ?> a = (Map<?, ?>) o;
            if (Boolean.TRUE.equals(a.get("writable"))) {
                assertEquals(false, a.get("allowed"), String.valueOf(a.get("name")));
            }
        }
    }

    @Test
    void withoutAListEveryWriteStaysPossible() throws Exception {
        start("--allow-write");
        assertEquals(200, post("/api/vms/self/invoke", "{\"name\":\"java.lang:type=Threading\",\"operation\":\"resetPeakThreadCount\"}").statusCode());
    }
}
