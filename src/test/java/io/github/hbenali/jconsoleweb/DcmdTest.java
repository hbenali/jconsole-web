package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Diagnostic commands (jcmd over JMX) against the test JVM itself: the two tiers, their checks and the audit. */
class DcmdTest {
    private static final String TOKEN = "dcmd-test-token-0123456789abcdef";
    private WebServer server;
    private Targets targets;
    private String base;
    private final HttpClient http = HttpClient.newHttpClient();
    private String auth = "Bearer " + TOKEN;
    private final List<String> audit = new CopyOnWriteArrayList<>();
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
        Audit.sink(audit::add);
    }

    private void startToken(String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--auth", "token", "--token", TOKEN));
        a.addAll(List.of(args));
        start(a.toArray(new String[0]));
    }

    /** Basic auth with an admin (ada) and a viewer (vic); signs in as the viewer. */
    private void startUsers(String... args) throws Exception {
        Path users = tmp.resolve("users");
        Files.writeString(users, "ada:" + Passwords.hash("admin-password-1".toCharArray()) + ":admin\n"
                + "vic:" + Passwords.hash("viewer-password".toCharArray()) + ":viewer\n");
        List<String> a = new ArrayList<>(List.of("--auth", "basic", "--users-file", users.toString()));
        a.addAll(List.of(args));
        start(a.toArray(new String[0]));
        as("vic:viewer-password");
    }

    private void as(String userPassword) {
        auth = "Basic " + Base64.getEncoder().encodeToString(userPassword.getBytes(StandardCharsets.UTF_8));
    }

    @AfterEach
    void stop() {
        Audit.sink(null);
        if (server != null) {
            server.stop();
            targets.close();
        }
    }

    private HttpResponse<String> run(String command, String arguments, String... headers) throws Exception {
        String body = "{\"command\":" + Json.write(command) + (arguments == null ? "" : ",\"arguments\":" + Json.write(arguments)) + "}";
        return post(body, headers);
    }

    private HttpResponse<String> post(String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/api/vms/self/dcmd")).header("Authorization", auth)
                .header("Content-Type", "application/json");
        for (int i = 0; i < headers.length; i += 2) {
            b.setHeader(headers[i], headers[i + 1]);
        }
        return http.send(b.POST(BodyPublishers.ofString(body)).build(), BodyHandlers.ofString());
    }

    private Map<?, ?> list() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/self/dcmd")).header("Authorization", auth)
                .build(), BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return (Map<?, ?>) Json.parse(r.body());
    }

    private static Map<?, ?> command(Map<?, ?> list, String name) {
        for (Object o : (List<?>) list.get("commands")) {
            if (((Map<?, ?>) o).get("name").equals(name)) {
                return (Map<?, ?>) o;
            }
        }
        return null;
    }

    private static String output(HttpResponse<String> r) throws Exception {
        assertEquals(200, r.statusCode(), r.body());
        return (String) ((Map<?, ?>) Json.parse(r.body())).get("output");
    }

    @Test
    void aViewerRunsTheSafeCommands() throws Exception {
        startUsers("--allow-write");
        Map<?, ?> l = list();
        assertEquals(true, l.get("available"));
        Map<?, ?> flags = command(l, "VM.flags");
        assertEquals("vmFlags", flags.get("operation"));
        assertEquals(true, flags.get("safe"));
        assertEquals(true, flags.get("allowed"));
        Map<?, ?> histo = command(l, "GC.class_histogram");
        assertEquals(false, histo.get("safe"));
        assertEquals(false, histo.get("allowed"), "a viewer cannot run the other commands");

        assertTrue(output(run("VM.version", null)).contains("JDK"));
        assertTrue(output(run("VM.flags", "")).contains("-XX:"));
        assertTrue(output(run("Thread.print", "-l")).contains("\"main\""));
        assertTrue(output(run("GC.heap_info", null)).length() > 0);
        assertTrue(output(run("VM.uptime", null)).contains("s"));
        assertTrue(output(run("VM.native_memory", "summary")).length() > 0);
        assertTrue(audit.stream().anyMatch(s -> s.contains("event=dcmd user=vic") && s.contains("command=VM.version")), audit.toString());
    }

    @Test
    void aTokenUserRunsSafeCommandsWithoutAllowWrite() throws Exception {
        startToken();
        assertTrue(output(run("VM.version", null)).contains("JDK"));
        assertTrue(output(run("Compiler.codecache", null)).length() > 0);
        assertTrue(output(run("VM.metaspace", null)).length() > 0);
        assertEquals(false, command(list(), "VM.command_line").get("allowed"));
    }

    @Test
    void aViewerCannotRunOtherCommands() throws Exception {
        startUsers("--allow-write");
        HttpResponse<String> r = run("VM.command_line", null);
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(audit.stream().anyMatch(s -> s.contains("event=write-denied user=vic")), audit.toString());
        assertFalse(audit.stream().anyMatch(s -> s.contains("event=write ")), audit.toString());
        as("ada:admin-password-1");
        assertTrue(output(run("VM.command_line", null)).length() > 0, "an admin may");
        assertTrue(audit.stream().anyMatch(s -> s.contains("event=write user=ada") && s.contains("command=VM.command_line")), audit.toString());
    }

    @Test
    void otherCommandsNeedAllowWrite() throws Exception {
        startToken();
        HttpResponse<String> r = run("VM.command_line", null);
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(audit.stream().anyMatch(s -> s.contains("event=write-denied")), audit.toString());
    }

    @Test
    void otherCommandsMustBeInTheOperationList() throws Exception {
        startToken("--allow-write", "--allow-operation", "java.lang:type=Memory#gc");
        HttpResponse<String> r = run("VM.command_line", null);
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("com.sun.management:type=DiagnosticCommand#vmCommandLine"), r.body());
        assertEquals(false, command(list(), "VM.command_line").get("allowed"));
        assertTrue(output(run("VM.version", null)).contains("JDK"), "the safe ones are reads, not writes");
        server.stop();
        targets.close();
        startToken("--allow-write", "--allow-operation", "com.sun.management:type=DiagnosticCommand#vmCommandLine");
        assertEquals(true, command(list(), "VM.command_line").get("allowed"));
        assertEquals(false, command(list(), "VM.system_properties").get("allowed"));
        assertTrue(output(run("VM.command_line", null)).length() > 0);
        assertEquals(403, run("VM.system_properties", null).statusCode());
    }

    @Test
    void safeCommandsTakeNoFreeFormArguments() throws Exception {
        startToken("--allow-write");
        String[][] bad = {{"VM.flags", "-all"}, {"Thread.print", "-e"}, {"Thread.print", "-l -e"}, {"VM.native_memory", "detail"},
            {"VM.native_memory", "summary.diff"}, {"VM.version", "x"}, {"VM.uptime", "-date"}, {"GC.heap_info", " "}};
        for (String[] b : bad) {
            HttpResponse<String> r = run(b[0], b[1]);
            assertEquals(400, r.statusCode(), b[0] + " " + b[1] + ": " + r.body());
        }
        assertEquals(400, post("{\"command\":\"VM.flags\",\"arguments\":[\"-all\"]}").statusCode());
    }

    @Test
    void otherCommandsTakeBoundedArguments() throws Exception {
        startToken("--allow-write");
        assertTrue(output(run("GC.class_histogram", "-all")).contains("java.lang.String"));
        // each of these the JVM itself would accept: the checks are ours
        assertEquals(400, run("GC.class_histogram", "-all\t").statusCode(), "no control characters");
        assertEquals(400, run("GC.class_histogram", "-all\n").statusCode(), "no line breaks");
        assertEquals(400, run("GC.class_histogram", "-all\u2028").statusCode());
        assertEquals(400, run("GC.class_histogram", " ".repeat(997) + "-all").statusCode(), "at most 1000 characters");
        assertTrue(output(run("GC.class_histogram", " ".repeat(996) + "-all")).contains("java.lang.String"));
        assertEquals(400, run("VM.command_line", "x").statusCode(), "a command without options takes no arguments");
    }

    @Test
    void unknownOrMalformedCommandsAreRefused() throws Exception {
        startToken("--allow-write");
        assertEquals(404, run("No.such_command", null).statusCode());
        assertEquals(400, run("../VM.version", null).statusCode());
        assertEquals(400, run("", null).statusCode());
        assertEquals(400, post("{}").statusCode());
        assertEquals(400, post("{\"command\":42}").statusCode());
        assertEquals(400, post("[]").statusCode());
    }

    @Test
    void aCrossSitePostIsRefusedEvenForSafeCommands() throws Exception {
        startUsers();
        assertEquals(403, run("VM.version", null, "Origin", "https://evil.example").statusCode());
        assertEquals(403, run("VM.version", null, "Origin", "null", "Sec-Fetch-Site", "cross-site").statusCode());
        assertEquals(415, run("VM.version", null, "Content-Type", "text/plain").statusCode(), "a form cannot post JSON");
        assertEquals(415, run("VM.version", null, "Content-Type", "application/x-www-form-urlencoded").statusCode());
        assertEquals(200, run("VM.version", null, "Origin", base).statusCode());
    }
}
