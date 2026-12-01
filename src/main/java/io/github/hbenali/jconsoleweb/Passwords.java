package io.github.hbenali.jconsoleweb;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** PBKDF2-HMAC-SHA256 password hashes: {@code pbkdf2-sha256$ITERATIONS$SALT$HASH} (base64). */
final class Passwords {
    static final int ITERATIONS = 600_000;
    private static final String PREFIX = "pbkdf2-sha256";
    private static final int MIN_ITERATIONS = 100_000;
    private static final int MAX_ITERATIONS = 5_000_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Passwords() {}

    static String hash(char[] password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byte[] h = derive(password, salt, ITERATIONS);
        Base64.Encoder b = Base64.getEncoder().withoutPadding();
        return PREFIX + "$" + ITERATIONS + "$" + b.encodeToString(salt) + "$" + b.encodeToString(h);
    }

    /** True when {@code password} matches {@code stored}; false (never throws) for any malformed entry. */
    static boolean verify(String stored, char[] password) {
        try {
            String[] p = stored.split("\\$");
            if (p.length != 4 || !p[0].equals(PREFIX)) {
                return false;
            }
            int iter = Integer.parseInt(p[1]);
            if (iter < MIN_ITERATIONS || iter > MAX_ITERATIONS) {
                return false;
            }
            byte[] salt = Base64.getDecoder().decode(p[2]);
            byte[] want = Base64.getDecoder().decode(p[3]);
            return MessageDigest.isEqual(derive(password, salt, iter), want);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Same cost as a real check, so an unknown user cannot be told apart by timing. */
    static void burn(char[] password) {
        derive(password, new byte[16], ITERATIONS);
    }

    static boolean wellFormed(String stored) {
        String[] p = stored.split("\\$");
        if (p.length != 4 || !p[0].equals(PREFIX)) {
            return false;
        }
        try {
            int iter = Integer.parseInt(p[1]);
            Base64.getDecoder().decode(p[2]);
            Base64.getDecoder().decode(p[3]);
            return iter >= MIN_ITERATIONS && iter <= MAX_ITERATIONS;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        } finally {
            spec.clearPassword();
        }
    }

    /** {@code jconsole-web hash-password}: reads the password without echo (or from stdin) and prints its hash. */
    static void cli() {
        char[] pw;
        java.io.Console console = System.console();
        if (console != null) {
            pw = console.readPassword("Password: ");
            char[] again = console.readPassword("Repeat: ");
            if (pw == null || again == null || !java.util.Arrays.equals(pw, again)) {
                System.err.println("jconsole-web: the passwords do not match");
                System.exit(1);
            }
        } else {
            try {
                String line = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
                pw = line == null ? new char[0] : line.toCharArray();
            } catch (java.io.IOException e) {
                pw = new char[0];
            }
        }
        if (pw.length < 8) {
            System.err.println("jconsole-web: use a password of at least 8 characters");
            System.exit(1);
        }
        System.out.println(hash(pw));
    }
}
