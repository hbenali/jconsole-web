package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Built-in TLS: options, key/certificate checks and the HTTPS server. */
class TlsTest {
    private static final String TOKEN = "tls-test-token-123";
    private WebServer server;
    private Targets targets;
    @TempDir Path tmp;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
            targets.close();
        }
    }

    static Path fixture(String name) {
        try {
            return Path.of(TlsTest.class.getResource("/tls/" + name).toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Config config(String... args) {
        Config c = Config.parse(args, Map.of());
        c.validate();
        return c;
    }

    private static String validateError(String cert, String key) {
        List<String> a = new ArrayList<>(List.of("--auth", "token", "--token", TOKEN));
        if (cert != null) {
            a.addAll(List.of("--tls-cert", cert));
        }
        if (key != null) {
            a.addAll(List.of("--tls-key", key));
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> config(a.toArray(new String[0])));
        return e.getMessage();
    }

    // ---- options and checks ------------------------------------------------------------

    @Test
    void certAndKeyGoTogether() {
        String cert = fixture("ec-cert.pem").toString();
        String key = fixture("ec-key.pem").toString();
        assertTrue(validateError(cert, null).contains("--tls-key"));
        assertTrue(validateError(null, key).contains("--tls-cert"));
        Config c = config("--tls-cert", cert, "--tls-key", key);
        assertNotNull(c.tls);
        assertNull(config().tls, "no TLS by default");
    }

    @Test
    void environmentVariablesSetTheFiles() {
        Config c = Config.parse(new String[0], Map.of("JCONSOLE_WEB_TLS_CERT", fixture("ec-cert.pem").toString(),
                "JCONSOLE_WEB_TLS_KEY", fixture("ec-key.pem").toString()));
        c.validate();
        assertNotNull(c.tls);
        assertTrue(Config.USAGE.contains("--tls-cert") && Config.USAGE.contains("--tls-key"));
    }

    @Test
    void missingOrEmptyFilesAreRefused() throws IOException {
        String key = fixture("ec-key.pem").toString();
        assertTrue(validateError(tmp.resolve("nope.pem").toString(), key).contains("nope.pem"));
        Path empty = Files.createFile(tmp.resolve("empty.pem"));
        assertTrue(validateError(empty.toString(), key).contains("no certificate"));
        assertTrue(validateError(fixture("ec-cert.pem").toString(), empty.toString()).contains("no private key"));
        // a certificate where the key belongs: no PEM key block
        assertTrue(validateError(fixture("ec-cert.pem").toString(), fixture("ec-cert.pem").toString()).contains("no private key"));
    }

    @Test
    void traditionalKeyFormsGetTheConversionCommand() {
        String rsa = validateError(fixture("rsa-chain.pem").toString(), fixture("rsa-key-pkcs1.pem").toString());
        assertTrue(rsa.contains("PKCS#1") && rsa.contains("openssl pkcs8 -topk8 -nocrypt"), rsa);
        String ec = validateError(fixture("ec-cert.pem").toString(), fixture("ec-key-sec1.pem").toString());
        assertTrue(ec.contains("SEC1") && ec.contains("openssl pkcs8 -topk8 -nocrypt"), ec);
    }

    @Test
    void encryptedKeysAreRefused() {
        String m = validateError(fixture("ec-cert.pem").toString(), fixture("ec-key-encrypted.pem").toString());
        assertTrue(m.contains("encrypted") && m.contains("openssl pkcs8 -topk8 -nocrypt"), m);
    }

    @Test
    void aKeyThatDoesNotMatchTheCertificateIsRefused() {
        String m = validateError(fixture("ec-cert.pem").toString(), fixture("other-ec-key.pem").toString());
        assertTrue(m.contains("does not match"), m);
        m = validateError(fixture("ec-cert.pem").toString(), fixture("rsa-key.pem").toString());
        assertTrue(m.contains("does not match"), m);
        m = validateError(fixture("rsa-chain.pem").toString(), fixture("ec-key.pem").toString());
        assertTrue(m.contains("does not match"), m);
    }

    @Test
    void expiredCertificatesAreRefusedAndSoonExpiringOnesWarned() throws Exception {
        String m = validateError(fixture("expired-cert.pem").toString(), fixture("expired-key.pem").toString());
        assertTrue(m.contains("expired"), m);
        X509Certificate leaf = Tls.load(fixture("ec-cert.pem"), fixture("ec-key.pem"), Instant.now()).leaf();
        Instant end = leaf.getNotAfter().toInstant();
        Tls soon = Tls.load(fixture("ec-cert.pem"), fixture("ec-key.pem"), end.minus(Duration.ofDays(10)));
        assertTrue(soon.warnings().stream().anyMatch(w -> w.contains("expires")), soon.warnings().toString());
        Tls later = Tls.load(fixture("ec-cert.pem"), fixture("ec-key.pem"), end.minus(Duration.ofDays(40)));
        assertFalse(later.warnings().stream().anyMatch(w -> w.contains("expires")), later.warnings().toString());
        assertThrows(IllegalArgumentException.class,
                () -> Tls.load(fixture("ec-cert.pem"), fixture("ec-key.pem"), end.plusSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> Tls.load(fixture("ec-cert.pem"), fixture("ec-key.pem"),
                leaf.getNotBefore().toInstant().minusSeconds(3600)), "not valid yet");
    }

    @Test
    void aKeyReadableByOthersIsWarnedAbout() throws Exception {
        Path key = Files.copy(fixture("ec-key.pem"), tmp.resolve("key.pem"));
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"));
        Tls open = Tls.load(fixture("ec-cert.pem"), key, Instant.now());
        assertTrue(open.warnings().stream().anyMatch(w -> w.contains("readable by everyone")), open.warnings().toString());
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        assertTrue(Tls.load(fixture("ec-cert.pem"), key, Instant.now()).warnings().isEmpty());
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r-----"));
        assertTrue(Tls.load(fixture("ec-cert.pem"), key, Instant.now()).warnings().stream()
                .anyMatch(w -> w.contains("readable by its group")), "group readable");
    }

    @Test
    void rsaEcAndEd25519KeysLoad() throws Exception {
        assertEquals(2, Tls.load(fixture("rsa-chain.pem"), fixture("rsa-key.pem"), Instant.now()).chain().length);
        assertEquals(1, Tls.load(fixture("ec-cert.pem"), fixture("ec-key.pem"), Instant.now()).chain().length);
        assertEquals(1, Tls.load(fixture("ed25519-cert.pem"), fixture("ed25519-key.pem"), Instant.now()).chain().length);
        // a PEM made here (not by openssl), to check the decoder itself: line breaks and a stray CR
        var kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String pem = "-----BEGIN PRIVATE KEY-----\r\n" + Base64.getMimeEncoder().encodeToString(kp.getPrivate().getEncoded())
                + "\r\n-----END PRIVATE KEY-----\n";
        assertEquals(kp.getPrivate().getEncoded().length, Tls.parseKey(pem, "Ed25519").getEncoded().length);
    }

    @Test
    void tlsSilencesThePlainTextWarning() {
        assertNotNull(config("--auth", "token", "--token", TOKEN, "--host", "0.0.0.0").plainTextSecretsWarning());
        assertNull(config("--auth", "token", "--token", TOKEN, "--host", "0.0.0.0",
                "--tls-cert", fixture("ec-cert.pem").toString(), "--tls-key", fixture("ec-key.pem").toString())
                .plainTextSecretsWarning());
    }

    @Test
    void theListenUrlIsHttpsWithTls() {
        assertEquals("http://127.0.0.1:8080/", Main.url(config(), 8080));
        assertEquals("https://localhost:8443/jc/", Main.url(config("--host", "0.0.0.0", "--auth", "token", "--token", TOKEN,
                "--base-path", "/jc", "--tls-cert", fixture("ec-cert.pem").toString(), "--tls-key",
                fixture("ec-key.pem").toString()), 8443));
    }

    @Test
    void serverParametersAllowOnlyTls12And13WithForwardSecrecyAndAead() throws Exception {
        Tls t = Tls.load(fixture("rsa-chain.pem"), fixture("rsa-key.pem"), Instant.now());
        SSLParameters p = Tls.serverParameters(t.context());
        assertEquals(List.of("TLSv1.3", "TLSv1.2"), List.of(p.getProtocols()));
        assertFalse(p.getNeedClientAuth() || p.getWantClientAuth());
        assertTrue(p.getCipherSuites().length > 0);
        for (String s : p.getCipherSuites()) {
            boolean tls13 = s.startsWith("TLS_AES_") || s.startsWith("TLS_CHACHA20_");
            boolean ecdheAead = s.startsWith("TLS_ECDHE_") && (s.contains("_GCM_") || s.contains("CHACHA20"));
            assertTrue(tls13 || ecdheAead, s);
        }
    }

    // ---- the HTTPS server -----------------------------------------------------------------

    private int startTls(String cert, String key, String... extra) throws Exception {
        List<String> all = new ArrayList<>(List.of("-p", "0", "--no-local", "--no-self", "--auth", "token", "--token", TOKEN,
                "--tls-cert", fixture(cert).toString(), "--tls-key", fixture(key).toString()));
        all.addAll(List.of(extra));
        Config cfg = Config.parse(all.toArray(new String[0]), Map.of());
        cfg.validate();
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        return server.port();
    }

    private static SSLContext trusting(String certFile) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        try (InputStream in = Files.newInputStream(fixture(certFile))) {
            int i = 0;
            for (var c : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                ks.setCertificateEntry("c" + i++, c);
            }
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static HttpClient client(String trust) throws Exception {
        return HttpClient.newBuilder().sslContext(trusting(trust)).followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private static HttpResponse<String> send(HttpClient c, String method, String url, String body, String... h)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10));
        for (int i = 0; i < h.length; i += 2) {
            b.header(h[i], h[i + 1]);
        }
        b.method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body));
        return c.send(b.build(), BodyHandlers.ofString());
    }

    @Test
    void servesHttpsWithSecureHostCookiesAndHsts() throws Exception {
        int port = startTls("ec-cert.pem", "ec-key.pem");
        HttpClient c = client("ec-cert.pem");
        String base = "https://localhost:" + port;
        HttpResponse<String> page = send(c, "GET", base + "/", null);
        assertEquals(200, page.statusCode());
        assertEquals("max-age=31536000", page.headers().firstValue("Strict-Transport-Security").orElse(null));
        HttpResponse<String> health = send(c, "GET", base + "/healthz", null);
        assertEquals("ok\n", health.body());
        assertEquals("max-age=31536000", health.headers().firstValue("Strict-Transport-Security").orElse(null));

        HttpResponse<String> login = send(c, "POST", base + "/login", "token=" + TOKEN,
                "Content-Type", "application/x-www-form-urlencoded", "Origin", base);
        assertEquals(303, login.statusCode(), login.body());
        String setCookie = login.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(setCookie.startsWith("__Host-jcw_session="), setCookie);
        assertTrue(setCookie.contains("; Secure"), setCookie);
        assertTrue(setCookie.contains("Path=/;"), setCookie);
        String session = setCookie.substring(0, setCookie.indexOf(';'));
        HttpResponse<String> info = send(c, "GET", base + "/api/info", null, "Cookie", session);
        assertEquals(200, info.statusCode(), info.body());

        // same-origin check over https: the Host-derived https origin is accepted, an http one is not
        assertEquals(403, send(c, "POST", base + "/logout", null, "Cookie", session,
                "Origin", "http://localhost:" + port).statusCode());
        assertEquals(403, send(c, "POST", base + "/logout", null, "Cookie", session,
                "Origin", "https://evil.example:" + port).statusCode());
        assertEquals(303, send(c, "POST", base + "/logout", null, "Cookie", session, "Origin", base).statusCode());
    }

    @Test
    void servesAChainLeafFirst() throws Exception {
        int port = startTls("rsa-chain.pem", "rsa-key.pem");
        // trusts only the CA: the server must send the intermediate-free chain leaf first for the handshake to verify
        HttpResponse<String> r = send(client("ca-cert.pem"), "GET", "https://127.0.0.1:" + port + "/healthz", null);
        assertEquals(200, r.statusCode());
    }

    @Test
    void plainHttpCookiesStayAsTheyWere() throws Exception {
        // control: without TLS (and without an https public URL) no HSTS, no Secure cookie
        Config cfg = Config.parse(new String[] {"-p", "0", "--no-local", "--no-self", "--auth", "token", "--token", TOKEN}, Map.of());
        cfg.validate();
        targets = new Targets(cfg);
        server = new WebServer(cfg, targets);
        server.start();
        HttpClient c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        String base = "http://127.0.0.1:" + server.port();
        HttpResponse<String> r = send(c, "POST", base + "/login", "token=" + TOKEN,
                "Content-Type", "application/x-www-form-urlencoded", "Origin", base);
        assertTrue(r.headers().firstValue("Set-Cookie").orElseThrow().startsWith("jcw_session="));
        assertFalse(r.headers().firstValue("Strict-Transport-Security").isPresent());
    }

    @Test
    void oldProtocolsAndPlainHttpAreRefused() throws Exception {
        int port = startTls("ec-cert.pem", "ec-key.pem");
        SSLContext ctx = trusting("ec-cert.pem");
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            s.setEnabledProtocols(new String[] {"TLSv1.1"});
            assertThrows(SSLHandshakeException.class, s::startHandshake);
        }
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            s.setEnabledProtocols(new String[] {"TLSv1.2"});
            s.startHandshake();
            assertEquals("TLSv1.2", s.getSession().getProtocol());
        }
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port)) {
            // enabled by the JDK by default, but no AEAD: the live server must apply serverParameters
            s.setSoTimeout(5000);
            s.setEnabledProtocols(new String[] {"TLSv1.2"});
            s.setEnabledCipherSuites(new String[] {"TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256"});
            assertThrows(SSLHandshakeException.class, s::startHandshake);
        }
        HttpClient plain = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        assertThrows(IOException.class, () -> send(plain, "GET", "http://127.0.0.1:" + port + "/healthz", null));
        // and the server still answers afterwards
        assertEquals("ok\n", send(client("ec-cert.pem"), "GET", "https://localhost:" + port + "/healthz", null).body());
    }

    @Test
    void ed25519CertificatesWork() throws Exception {
        int port = startTls("ed25519-cert.pem", "ed25519-key.pem");
        HttpResponse<String> r = send(client("ed25519-cert.pem"), "GET", "https://localhost:" + port + "/healthz", null);
        assertEquals("ok\n", r.body());
    }
}
