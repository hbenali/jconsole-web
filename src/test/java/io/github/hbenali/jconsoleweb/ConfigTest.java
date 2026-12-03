package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class ConfigTest {
    @Test
    void defaultsAreSafe() {
        Config c = Config.parse(new String[0], Map.of());
        assertEquals("127.0.0.1", c.host);
        assertFalse(c.allowWrite);
        assertFalse(c.allowConnect);
    }

    @Test
    void parsesOptionsAndEnv() {
        Config c = Config.parse(new String[] {"-p", "9000", "--host=0.0.0.0", "--allow-write", "-t",
                "a=service:jmx:rmi:///jndi/rmi://h:1/jmxrmi", "--interval", "1000"},
                Map.of("JCONSOLE_WEB_TOKEN", "abcdefgh12", "JCONSOLE_WEB_JMX_PASSWORD", "pw"));
        assertEquals(9000, c.port);
        assertEquals("0.0.0.0", c.host);
        assertTrue(c.allowWrite);
        assertEquals("a", c.targets.get(0).name());
        assertEquals("abcdefgh12", c.token);
        assertEquals("pw", c.jmxPassword);
    }

    @Test
    void rejectsBadInput() {
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[] {"--port", "99999"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[] {"--bogus"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[] {"--token", "short"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[] {"-t", "x=http://evil"}, Map.of()));
    }

    @Test
    void metricsTokenComesOnlyFromTheEnvironmentOrAFile(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        assertEquals(null, Config.parse(new String[0], Map.of()).metricsToken, "off by default");
        assertEquals("metrics-0123456789", Config.parse(new String[0],
                Map.of("JCONSOLE_WEB_METRICS_TOKEN", "metrics-0123456789")).metricsToken);
        java.nio.file.Path f = tmp.resolve("mt");
        java.nio.file.Files.writeString(f, "file-token-0123456789\n");
        assertEquals("file-token-0123456789", Config.parse(new String[] {"--metrics-token-file", f.toString()}, Map.of()).metricsToken);
        assertEquals("file-token-0123456789", Config.parse(new String[0],
                Map.of("JCONSOLE_WEB_METRICS_TOKEN_FILE", f.toString())).metricsToken);
        IllegalArgumentException both = assertThrows(IllegalArgumentException.class, () -> Config.parse(
                new String[] {"--metrics-token-file", f.toString()}, Map.of("JCONSOLE_WEB_METRICS_TOKEN", "metrics-0123456789")));
        assertFalse(both.getMessage().contains("metrics-0123456789"), "never echo a secret");
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[0], Map.of("JCONSOLE_WEB_METRICS_TOKEN", "short")));
        // no option carries the secret itself: argv shows in the process list
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[] {"--metrics-token", "metrics-0123456789"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> Config.parse(new String[] {"--metrics-token=metrics-0123456789"}, Map.of()));
        // the UI token must not double as the metrics token (and the other way round)
        Config same = Config.parse(new String[] {"--token", "same-token-0123456789"},
                Map.of("JCONSOLE_WEB_METRICS_TOKEN", "same-token-0123456789"));
        assertThrows(IllegalArgumentException.class, same::validate);
        assertTrue(Config.USAGE.contains("--metrics-token-file"));
        assertTrue(Config.USAGE.contains("JCONSOLE_WEB_METRICS_TOKEN"));
    }
}
