package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Java Flight Recorder control: list, start, stop, download and close recordings of a JVM. */
class JfrTest {
    private static final String TOKEN = "jfr-test-token-0123456789abcdef";
    private WebServer server;
    private Targets targets;
    private String base;
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<Long> started = new ArrayList<>();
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

    private void startToken(String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--auth", "token", "--token", TOKEN));
        a.addAll(List.of(args));
        start(a.toArray(new String[0]));
    }

    @AfterEach
    void stop() throws Exception {
        if (server != null) {
            for (long id : started) {
                post("/api/vms/self/jfr", "{\"action\":\"close\",\"id\":" + id + "}");
            }
            server.stop();
            targets.close();
        }
    }

    private String auth = "Bearer " + TOKEN;

    private HttpResponse<String> post(String path, String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", auth)
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString(json)).build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", auth);
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), BodyHandlers.ofString());
    }

    private long startRecording(String body) throws Exception {
        HttpResponse<String> r = post("/api/vms/self/jfr", body);
        assertEquals(200, r.statusCode(), r.body());
        long id = ((Number) ((Map<?, ?>) Json.parse(r.body())).get("id")).longValue();
        started.add(id);
        return id;
    }

    private Map<?, ?> recording(long id) throws Exception {
        Map<?, ?> list = (Map<?, ?>) Json.parse(get("/api/vms/self/jfr").body());
        for (Object o : (List<?>) list.get("recordings")) {
            Map<?, ?> r = (Map<?, ?>) o;
            if (((Number) r.get("id")).longValue() == id) {
                return r;
            }
        }
        return null;
    }

    @Test
    void aRecordingCanBeStartedListedDownloadedStoppedAndClosed() throws Exception {
        startToken("--allow-write");
        Map<?, ?> list = (Map<?, ?>) Json.parse(get("/api/vms/self/jfr").body());
        assertEquals(true, list.get("available"));
        assertTrue(((List<?>) list.get("configurations")).contains("default"), list.toString());

        long id = startRecording("{\"action\":\"start\",\"name\":\"test-rec\",\"configuration\":\"default\",\"maxSizeMb\":16}");
        Map<?, ?> rec = recording(id);
        assertEquals("test-rec", rec.get("name"));
        assertEquals("RUNNING", rec.get("state"));
        assertEquals(16L * 1024 * 1024, ((Number) rec.get("maxSize")).longValue());

        // a running recording is downloaded from a stopped copy; it keeps running
        HttpResponse<byte[]> dl = http.send(HttpRequest.newBuilder(URI.create(base + "/api/vms/self/jfr/" + id + "/download"))
                .header("Authorization", auth).build(), BodyHandlers.ofByteArray());
        assertEquals(200, dl.statusCode());
        assertTrue(dl.headers().firstValue("Content-Disposition").orElse("").contains("attachment; filename=\"self-" + id + ".jfr\""));
        byte[] b = dl.body();
        assertTrue(b.length > 4 && b[0] == 'F' && b[1] == 'L' && b[2] == 'R' && b[3] == 0, "a JFR file starts with FLR\\0");
        assertEquals("RUNNING", recording(id).get("state"));
        int before = ((List<?>) ((Map<?, ?>) Json.parse(get("/api/vms/self/jfr").body())).get("recordings")).size();

        assertEquals(200, post("/api/vms/self/jfr", "{\"action\":\"stop\",\"id\":" + id + "}").statusCode());
        assertEquals("STOPPED", recording(id).get("state"));
        assertEquals(200, post("/api/vms/self/jfr", "{\"action\":\"close\",\"id\":" + id + "}").statusCode());
        assertEquals(null, recording(id));
        assertEquals(before - 1, ((List<?>) ((Map<?, ?>) Json.parse(get("/api/vms/self/jfr").body())).get("recordings")).size(),
                "the copy made for the download is closed too");
    }

    @Test
    void startOptionsAreCheckedAndBounded() throws Exception {
        startToken("--allow-write");
        String[] bad = {
            "{\"action\":\"start\",\"name\":\"x\",\"configuration\":\"/etc/passwd\"}",
            "{\"action\":\"start\",\"name\":\"x\",\"configuration\":\"default\",\"maxSizeMb\":0}",
            "{\"action\":\"start\",\"name\":\"x\",\"configuration\":\"default\",\"maxSizeMb\":100000}",
            "{\"action\":\"start\",\"name\":\"x\",\"configuration\":\"default\",\"durationSeconds\":-1}",
            "{\"action\":\"start\",\"name\":\"x\",\"configuration\":\"default\",\"durationSeconds\":999999}",
            "{\"action\":\"start\",\"name\":\"<script>\",\"configuration\":\"default\"}",
            "{\"action\":\"explode\"}",
            "{\"action\":\"stop\",\"id\":\"1; rm\"}",
        };
        for (String b : bad) {
            assertEquals(400, post("/api/vms/self/jfr", b).statusCode(), b);
        }
        long id = startRecording("{\"action\":\"start\",\"name\":\"timed\",\"configuration\":\"profile\",\"durationSeconds\":120}");
        Map<?, ?> rec = recording(id);
        assertEquals(120L, ((Number) rec.get("durationSeconds")).longValue());
        assertTrue(((Number) rec.get("maxSize")).longValue() > 0, "a size limit is always set: " + rec);
        assertEquals(404, post("/api/vms/self/jfr", "{\"action\":\"stop\",\"id\":987654321}").statusCode());
        assertEquals(404, get("/api/vms/self/jfr/987654321/download").statusCode());
    }

    @Test
    void flightRecordingsNeedWriteAccess() throws Exception {
        startToken();
        assertEquals(403, get("/api/vms/self/jfr").statusCode());
        assertEquals(403, post("/api/vms/self/jfr", "{\"action\":\"start\",\"name\":\"x\",\"configuration\":\"default\"}").statusCode());
    }

    @Test
    void viewersCannotRecordOrDownload() throws Exception {
        Path users = tmp.resolve("users");
        Files.writeString(users, "vic:" + Passwords.hash("viewer-password".toCharArray()) + ":viewer\n");
        start("--auth", "basic", "--users-file", users.toString(), "--allow-write");
        auth = "Basic " + Base64.getEncoder().encodeToString("vic:viewer-password".getBytes(StandardCharsets.UTF_8));
        assertEquals(403, get("/api/vms/self/jfr").statusCode());
        assertEquals(403, post("/api/vms/self/jfr", "{\"action\":\"start\",\"name\":\"x\",\"configuration\":\"default\"}").statusCode());
        assertEquals(403, get("/api/vms/self/jfr/1/download").statusCode());
    }

    @Test
    void aDownloadStartedByAnotherSiteIsRefused() throws Exception {
        startToken("--allow-write");
        long id = startRecording("{\"action\":\"start\",\"name\":\"csrf\",\"configuration\":\"default\"}");
        assertEquals(403, get("/api/vms/self/jfr/" + id + "/download", "Sec-Fetch-Site", "cross-site").statusCode(),
                "a download copies the recording on the JVM: not from a link on another site");
        assertEquals(403, get("/api/vms/self/jfr/" + id + "/download", "Origin", "https://evil.example").statusCode());
    }

    @Test
    void theOperationListAlsoGovernsFlightRecordings() throws Exception {
        startToken("--allow-write", "--allow-operation", "java.lang:type=Memory#gc");
        HttpResponse<String> r = post("/api/vms/self/jfr", "{\"action\":\"start\",\"name\":\"x\",\"configuration\":\"default\"}");
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("jdk.management.jfr:type=FlightRecorder"), r.body());
        server.stop();
        targets.close();
        startToken("--allow-write", "--allow-operation", "jdk.management.jfr:type=FlightRecorder#*");
        startRecording("{\"action\":\"start\",\"name\":\"listed\",\"configuration\":\"default\"}");
    }
}
