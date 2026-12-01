package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JsonTest {
    @Test
    void roundTrips() {
        String s = Json.write(Json.obj("a", 1, "b", List.of("x", true, 2.5), "c", "q\"\n "));
        Object back = Json.parse(s);
        assertEquals(Map.of("a", 1L, "b", List.of("x", true, 2.5), "c", "q\"\n "), back);
        // line separators are escaped so the output is safe inside JS
        assertEquals(false, s.contains(" "));
    }

    @Test
    void bigLongsBecomeStringsAndNanBecomesNull() {
        assertEquals("\"9223372036854775807\"", Json.write(Long.MAX_VALUE));
        assertEquals("null", Json.write(Double.NaN));
    }

    @Test
    void rejectsGarbageAndDeepNesting() {
        assertThrows(Json.ParseException.class, () -> Json.parse("{\"a\":}"));
        assertThrows(Json.ParseException.class, () -> Json.parse("[1,2] x"));
        assertThrows(Json.ParseException.class, () -> Json.parse("[".repeat(100)));
    }
}
