package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Properties;

/** Entry point: parse options, start the server, stop it on SIGINT/SIGTERM. */
public final class Main {
    private Main() {}

    /** Held here: java.util.logging keeps loggers weakly, so a level set on an unreferenced one can be lost. */
    private static final java.util.logging.Logger NOTIFICATION_LOG = java.util.logging.Logger.getLogger("javax.management.remote.misc");

    static String version() {
        try (InputStream in = Main.class.getResourceAsStream("/version.properties")) {
            Properties p = new Properties();
            if (in != null) {
                p.load(in);
            }
            return p.getProperty("version", "dev");
        } catch (IOException e) {
            return "dev";
        }
    }

    /** The URL the console answers on, as printed at start. */
    static String url(Config cfg, int port) {
        String shown = cfg.host.equals("0.0.0.0") || cfg.host.equals("::") ? "localhost" : cfg.host;
        String hostPart = shown.contains(":") ? "[" + shown + "]" : shown;
        return (cfg.tlsCert != null ? "https://" : "http://") + hostPart + ":" + port + cfg.basePath + "/";
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 1 && args[0].equals("hash-password")) {
            Passwords.cli();
            return;
        }
        Config cfg;
        try {
            cfg = Config.parse(args, System.getenv());
        } catch (IllegalArgumentException e) {
            System.err.println("jconsole-web: " + e.getMessage());
            System.err.println("Try --help.");
            System.exit(2);
            return;
        }
        if (cfg.help) {
            System.out.print(Config.USAGE);
            return;
        }
        if (cfg.version) {
            System.out.println(version());
            return;
        }
        try {
            cfg.validate();
        } catch (IllegalArgumentException e) {
            System.err.println("jconsole-web: " + e.getMessage());
            System.exit(2);
            return;
        }
        if (cfg.auth.equals("token") && cfg.token == null) {
            byte[] b = new byte[24];
            new SecureRandom().nextBytes(b);
            cfg.token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
            cfg.tokenGenerated = true;
        }

        if (!cfg.noSerialFilter && !SerialFilter.install()) {
            System.out.println("Note: a serial filter was already set (-Djdk.serialFilter); jconsole-web leaves it as it is.");
        }
        // The JMX client logs a warning for every notification it cannot read (application classes, which the serial
        // filter refuses): one subscription to a busy MBean would flood the log. The page counts them as not received.
        NOTIFICATION_LOG.setLevel(java.util.logging.Level.SEVERE);
        // An RMI call to a JVM that stopped answering would otherwise wait forever, holding a worker thread. Both values
        // are read once, so they are set before the first RMI connection: responseTimeout bounds waiting for an answer on
        // an open connection (generous: heap dumps are slow), handshakeTimeout opening one to a frozen JVM. A JMX call
        // may still take a few of these, since the JMX client retries once after an I/O error.
        if (System.getProperty("sun.rmi.transport.tcp.responseTimeout") == null) {
            System.setProperty("sun.rmi.transport.tcp.responseTimeout", "300000");
        }
        if (System.getProperty("sun.rmi.transport.tcp.handshakeTimeout") == null) {
            System.setProperty("sun.rmi.transport.tcp.handshakeTimeout", "20000");
        }
        Targets targets = new Targets(cfg);
        WebServer server = new WebServer(cfg, targets);
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            targets.close();
        }, "shutdown"));

        String url = url(cfg, server.port());
        System.out.println("jconsole-web " + version() + " listening on " + url);
        if (cfg.tls != null) {
            for (String w : cfg.tls.warnings()) {
                System.out.println("WARNING: " + w);
            }
        }
        switch (cfg.auth) {
            case "token" -> {
                if (cfg.tokenGenerated) {
                    System.out.println("Open " + url + "#token=" + cfg.token);
                } else {
                    System.out.println("Sign in with the configured token.");
                }
            }
            case "none" -> System.out.println("WARNING: authentication is off (--auth none): anyone who can reach this port has access.");
            default -> System.out.println("Authentication: " + cfg.auth);
        }
        String plain = cfg.plainTextSecretsWarning();
        if (plain != null) {
            System.out.println("WARNING: " + plain);
        }
        if (cfg.allowWrite && cfg.auth.equals("none")) {
            System.out.println("WARNING: --allow-write without authentication.");
        } else if (cfg.allowWrite) {
            System.out.println("WARNING: --allow-write is on: signed-in users can invoke MBean operations.");
        }
        Thread.currentThread().join();
    }
}
