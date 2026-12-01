package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ValuesTest {
    @Test
    void parsesEverySupportedType() {
        assertEquals("x y", Values.parse("java.lang.String", "x y"));
        assertEquals(true, Values.parse("boolean", "TRUE"));
        assertEquals(false, Values.parse("java.lang.Boolean", "false"));
        assertEquals(42, Values.parse("int", " 42 "));
        assertEquals(42L, Values.parse("long", "42"));
        assertEquals((short) 7, Values.parse("short", "7"));
        assertEquals((byte) 7, Values.parse("byte", "7"));
        assertEquals(1.5d, Values.parse("double", "1.5"));
        assertEquals(1.5f, Values.parse("float", "1.5"));
        assertEquals('c', Values.parse("char", "c"));
        assertEquals(5, Values.parse("int", 5), "numbers sent as JSON numbers are accepted");
    }

    @Test
    void rejectsBadInputWithAReadableMessage() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Values.parse("int", "abc")).getMessage().contains("not a valid int"));
        assertThrows(IllegalArgumentException.class, () -> Values.parse("boolean", "yes"));
        assertThrows(IllegalArgumentException.class, () -> Values.parse("char", "ab"));
        assertThrows(IllegalArgumentException.class, () -> Values.parse("byte", "300"));
        assertThrows(IllegalArgumentException.class, () -> Values.parse("java.lang.Object", "x"));
        assertThrows(IllegalArgumentException.class, () -> Values.parse("int", List.of(1)));
        assertThrows(IllegalArgumentException.class, () -> Values.parse("int", null));
    }

    @Test
    void editableMatchesWhatCanBeParsed() {
        for (String t : new String[] {"int", "long", "boolean", "java.lang.String", "char", "double", "java.lang.Integer"}) {
            assertTrue(Values.editable(t), t);
        }
        for (String t : new String[] {"java.lang.Object", "[I", "java.util.Map", "javax.management.ObjectName"}) {
            assertFalse(Values.editable(t), t);
        }
    }

    @Test
    void sharedReferencesCannotExpandWithoutBound() {
        // six levels of 500 references to the same next level: tiny when serialized, 500^6 values when expanded
        Object level = new Object[] {"leaf"};
        for (int d = 0; d < 6; d++) {
            Object[] next = new Object[500];
            java.util.Arrays.fill(next, level);
            level = next;
        }
        long t = System.nanoTime();
        String json = Json.write(Values.toJson(level));
        assertTrue(json.length() < 2_000_000, "output stays bounded, was " + json.length());
        assertTrue(json.contains("too large"), "the cut is visible to the reader");
        assertTrue((System.nanoTime() - t) / 1_000_000 < 5_000, "and it is quick");
    }

    @Test
    void toJsonBoundsSizeAndDepth() {
        assertEquals(5, Values.toJson(5));
        assertEquals("S", Values.toJson('S'));
        String big = "a".repeat(30_000);
        assertTrue(((String) Values.toJson(big)).endsWith("(truncated)"));
        Object nested = "leaf";
        for (int i = 0; i < 20; i++) {
            nested = List.of(nested);
        }
        assertTrue(Json.write(Values.toJson(nested)).length() < 200, "deep structures are cut, not expanded");
        Object m = Values.toJson(Map.of("k", 1));
        assertEquals(Map.of("k", 1), m);
        assertEquals(List.of(1, 2), Values.toJson(new int[] {1, 2}));
    }
}
