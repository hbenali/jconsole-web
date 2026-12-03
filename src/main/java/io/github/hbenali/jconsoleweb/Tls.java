package io.github.hbenali.jconsoleweb;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * Built-in TLS: a PEM certificate chain and a PKCS#8 PEM key, checked at start (key matches the leaf, leaf valid now),
 * turned into an {@link SSLContext}. Read once: a renewed certificate needs a restart.
 */
final class Tls {
    /** Larger files are not certificates or keys; refusing them keeps a wrong path from filling the heap. */
    private static final long MAX_FILE = 1024 * 1024;
    private static final Duration EXPIRY_WARNING = Duration.ofDays(30);
    /** The byte order mark some editors put first; not part of the PEM text. */
    private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    private static final String CONVERT = "convert it with: openssl pkcs8 -topk8 -nocrypt -in KEY.pem -out key-pkcs8.pem";

    private final SSLContext context;
    private final X509Certificate[] chain;
    private final List<String> warnings;

    private Tls(SSLContext context, X509Certificate[] chain, List<String> warnings) {
        this.context = context;
        this.chain = chain;
        this.warnings = List.copyOf(warnings);
    }

    SSLContext context() {
        return context;
    }

    X509Certificate leaf() {
        return chain[0];
    }

    X509Certificate[] chain() {
        return chain.clone();
    }

    /** Things worth telling the operator that do not stop the start (certificate expiring soon, key readable by others). */
    List<String> warnings() {
        return warnings;
    }

    /** Loads and checks the certificate chain (leaf first) and its private key; refuses with a message that never shows key material. */
    static Tls load(Path certFile, Path keyFile, Instant now) {
        // each renegotiation a client asks for costs the server a signature: TLS 1.3 has none, and 1.2 clients do not
        // need it (read by the JDK at the first server handshake, so set before there is one)
        System.setProperty("jdk.tls.rejectClientInitiatedRenegotiation", "true");
        X509Certificate[] chain = readChain(certFile);
        PrivateKey key = parseKey(read("--tls-key", keyFile), chain[0].getPublicKey().getAlgorithm());
        List<String> warnings = new ArrayList<>();
        X509Certificate leaf = chain[0];
        Instant notAfter = leaf.getNotAfter().toInstant();
        if (now.isAfter(notAfter)) {
            throw new IllegalArgumentException("--tls-cert " + certFile + ": the certificate expired on " + notAfter);
        }
        if (now.isBefore(leaf.getNotBefore().toInstant())) {
            throw new IllegalArgumentException("--tls-cert " + certFile + ": the certificate is not valid before "
                    + leaf.getNotBefore().toInstant() + " (check the clock)");
        }
        if (now.plus(EXPIRY_WARNING).isAfter(notAfter)) {
            warnings.add("the TLS certificate expires on " + notAfter + "; renew it and restart jconsole-web");
        }
        if (!matches(key, leaf.getPublicKey())) {
            throw new IllegalArgumentException("--tls-key " + keyFile + " does not match the certificate in " + certFile
                    + " (the first certificate in the file must be the server's own, the chain follows it)");
        }
        String perms = othersCanRead(keyFile);
        if (perms != null) {
            warnings.add("the TLS key " + keyFile + " is " + perms + "; chmod 600 it");
        }
        try {
            char[] pw = new char[0];
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            ks.setKeyEntry("server", key, pw, chain);
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, pw);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, new SecureRandom());
            return new Tls(ctx, chain, warnings);
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalArgumentException("cannot set up TLS with " + certFile + ": " + e.getMessage(), e);
        }
    }

    /**
     * TLS 1.3 and 1.2 only, no client certificates, and of the JDK's enabled suites only those with forward secrecy and
     * an AEAD cipher (TLS 1.3 suites are all of that kind; for 1.2: ECDHE with GCM or ChaCha20-Poly1305).
     */
    static SSLParameters serverParameters(SSLContext ctx) {
        SSLParameters p = ctx.getDefaultSSLParameters();
        List<String> supported = List.of(ctx.getSupportedSSLParameters().getProtocols());
        List<String> protocols = new ArrayList<>();
        for (String v : List.of("TLSv1.3", "TLSv1.2")) {
            if (supported.contains(v)) {
                protocols.add(v);
            }
        }
        List<String> suites = new ArrayList<>();
        for (String s : p.getCipherSuites()) {
            boolean tls13 = s.startsWith("TLS_AES_") || s.startsWith("TLS_CHACHA20_");
            boolean ecdheAead = s.startsWith("TLS_ECDHE_") && (s.contains("_GCM_") || s.contains("CHACHA20"));
            if (tls13 || ecdheAead) {
                suites.add(s);
            }
        }
        p.setProtocols(protocols.toArray(new String[0]));
        p.setCipherSuites(suites.toArray(new String[0]));
        p.setNeedClientAuth(false);
        p.setWantClientAuth(false);
        return p;
    }

    private static String read(String option, Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                throw new IllegalArgumentException(option + " " + file + ": not a readable file");
            }
            if (Files.size(file) > MAX_FILE) {
                throw new IllegalArgumentException(option + " " + file + ": larger than 1 MiB, not a PEM file");
            }
            byte[] b = Files.readAllBytes(file);
            int from = b.length >= 3 && b[0] == BOM[0] && b[1] == BOM[1] && b[2] == BOM[2] ? 3 : 0;
            return StandardCharsets.US_ASCII.newDecoder().decode(java.nio.ByteBuffer.wrap(b, from, b.length - from)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IllegalArgumentException(option + " " + file + ": not a PEM text file", e);
        } catch (IOException e) {
            throw new IllegalArgumentException(option + " " + file + ": cannot read it (" + e.getClass().getSimpleName() + ")", e);
        }
    }

    private static X509Certificate[] readChain(Path file) {
        String text = read("--tls-cert", file);
        List<X509Certificate> out = new ArrayList<>();
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            for (Pem m : blocks(text)) {
                if (!m.type().equals("CERTIFICATE")) {
                    continue; // e.g. a key in a combined file: ignored here, never echoed
                }
                Collection<? extends Certificate> certs =
                        cf.generateCertificates(new ByteArrayInputStream(Base64.getMimeDecoder().decode(m.body())));
                for (Certificate c : certs) {
                    out.add((X509Certificate) c);
                }
            }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("--tls-cert " + file + ": not a valid PEM certificate", e);
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("--tls-cert " + file + ": no certificate found (expected PEM "
                    + "-----BEGIN CERTIFICATE----- blocks, the server's own first)");
        }
        return out.toArray(new X509Certificate[0]);
    }

    /** An unencrypted PKCS#8 PEM key of the given algorithm (RSA, EC, EdDSA/Ed25519...); other forms get a fix-it message. */
    static PrivateKey parseKey(String text, String algorithm) {
        for (Pem m : blocks(text)) {
            switch (m.type()) {
                case "PRIVATE KEY" -> {
                    try {
                        byte[] der = Base64.getMimeDecoder().decode(m.body());
                        return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
                    } catch (GeneralSecurityException | IllegalArgumentException e) {
                        // most often a key of another type than the certificate's
                        throw new IllegalArgumentException("--tls-key does not match the certificate: it is not a valid "
                                + algorithm + " PKCS#8 key", e);
                    }
                }
                case "ENCRYPTED PRIVATE KEY" -> throw new IllegalArgumentException("--tls-key is encrypted (a passphrase"
                        + " cannot be given); " + CONVERT + " and keep that file readable by this user only");
                case "RSA PRIVATE KEY" -> throw new IllegalArgumentException("--tls-key is a PKCS#1 RSA key"
                        + " (BEGIN RSA PRIVATE KEY" + legacyEncrypted(m.body()) + "); PKCS#8 (BEGIN PRIVATE KEY) is needed: "
                        + CONVERT);
                case "EC PRIVATE KEY" -> throw new IllegalArgumentException("--tls-key is a SEC1 EC key"
                        + " (BEGIN EC PRIVATE KEY" + legacyEncrypted(m.body()) + "); PKCS#8 (BEGIN PRIVATE KEY) is needed: "
                        + CONVERT);
                case "OPENSSH PRIVATE KEY", "DSA PRIVATE KEY" -> throw new IllegalArgumentException("--tls-key: "
                        + m.type() + " is not supported; use an RSA, EC or Ed25519 key in PKCS#8 form (BEGIN PRIVATE KEY)");
                default -> { } // EC PARAMETERS, CERTIFICATE...: skip
            }
        }
        throw new IllegalArgumentException("--tls-key: no private key found (expected PEM -----BEGIN PRIVATE KEY-----)");
    }

    /** One PEM block: the word(s) after BEGIN, and the lines between BEGIN and END. */
    record Pem(String type, String body) {}

    /**
     * The PEM blocks of a text, line by line (linear, whatever the file holds): a BEGIN line opens a block, the END line
     * with the same type closes it; text outside blocks, and a block never closed, are skipped.
     */
    static List<Pem> blocks(String pem) {
        String text = pem.replace('\r', '\n'); // CRLF and old CR-only files alike (blank lines do not matter)
        List<Pem> out = new ArrayList<>();
        String type = null;
        StringBuilder body = new StringBuilder();
        int i = 0;
        while (i <= text.length()) {
            int nl = text.indexOf('\n', i);
            int end = nl < 0 ? text.length() : nl;
            String line = text.substring(i, end).strip();
            i = end + 1;
            if (line.startsWith("-----BEGIN ") && line.endsWith("-----") && line.length() > 16
                    && line.substring(11, line.length() - 5).matches("[A-Z0-9 ]{1,40}")) {
                type = line.substring(11, line.length() - 5);
                body.setLength(0);
            } else if (type != null && line.equals("-----END " + type + "-----")) {
                out.add(new Pem(type, body.toString()));
                type = null;
            } else if (type != null) {
                body.append(line).append('\n');
            }
        }
        return out;
    }

    /** OpenSSL's old encrypted form keeps the traditional header and adds Proc-Type: 4,ENCRYPTED. */
    private static String legacyEncrypted(String body) {
        return body.contains("ENCRYPTED") ? ", encrypted" : "";
    }

    /** Signs a random nonce with the key and verifies it with the certificate's public key. */
    private static boolean matches(PrivateKey key, PublicKey pub) {
        String alg = switch (pub.getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            case "EdDSA", "Ed25519", "Ed448" -> "EdDSA";
            default -> throw new IllegalArgumentException("--tls-cert: unsupported key type " + pub.getAlgorithm()
                    + " (use RSA, EC or Ed25519)");
        };
        try {
            byte[] nonce = new byte[32];
            new SecureRandom().nextBytes(nonce);
            Signature s = Signature.getInstance(alg);
            s.initSign(key);
            s.update(nonce);
            byte[] sig = s.sign();
            Signature v = Signature.getInstance(alg);
            v.initVerify(pub);
            v.update(nonce);
            return v.verify(sig);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /** "readable by its group"/"readable by everyone" when POSIX permissions say so, otherwise null (also off POSIX). */
    private static String othersCanRead(Path file) {
        try {
            Set<PosixFilePermission> p = Files.getPosixFilePermissions(file);
            if (p.contains(PosixFilePermission.OTHERS_READ)) {
                return "readable by everyone";
            }
            if (p.contains(PosixFilePermission.GROUP_READ)) {
                return "readable by its group";
            }
            return null;
        } catch (UnsupportedOperationException | IOException e) {
            return null;
        }
    }
}
