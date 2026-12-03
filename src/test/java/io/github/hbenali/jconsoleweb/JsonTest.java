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
    void everyNumberJavaScriptWouldRoundIsAString() {
        assertEquals("\"-9223372036854775808\"", Json.write(Long.MIN_VALUE), "Math.abs(Long.MIN_VALUE) is negative");
        assertEquals("9007199254740991", Json.write(9007199254740991L));
        assertEquals("-9007199254740991", Json.write(-9007199254740991L));
        assertEquals("\"9007199254740992\"", Json.write(9007199254740992L));
        assertEquals("\"-9007199254740992\"", Json.write(-9007199254740992L));
        assertEquals("\"123456789012345678901234567890\"", Json.write(new java.math.BigInteger("123456789012345678901234567890")));
        assertEquals("\"0.1000000000000000055511151231257827\"", Json.write(new java.math.BigDecimal("0.1000000000000000055511151231257827")));
    }

    @Test
    void outputHasAHardCeiling() {
        String mb = "x".repeat(1_000_000);
        List<String> big = java.util.Collections.nCopies(20, mb);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> Json.write(big));
        assertEquals("the response is too large", e.getMessage());
    }

    @Test
    void rejectsGarbageAndDeepNesting() {
        assertThrows(Json.ParseException.class, () -> Json.parse("{\"a\":}"));
        assertThrows(Json.ParseException.class, () -> Json.parse("[1,2] x"));
        assertThrows(Json.ParseException.class, () -> Json.parse("[".repeat(100)));
    }
}
