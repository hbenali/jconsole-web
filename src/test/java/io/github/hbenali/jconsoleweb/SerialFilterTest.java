package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ObjectInputFilter;
import java.io.ObjectInputFilter.Status;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class SerialFilterTest {
    private static ObjectInputFilter.FilterInfo info(Class<?> c, long depth, long refs, long bytes, long array) {
        return new ObjectInputFilter.FilterInfo() {
            public Class<?> serialClass() { return c; }
            public long arrayLength() { return array; }
            public long depth() { return depth; }
            public long references() { return refs; }
            public long streamBytes() { return bytes; }
        };
    }

    @Test
    void allowsJmxAndJdkTypes() {
        ObjectInputFilter f = SerialFilter.filter();
        assertEquals(Status.ALLOWED, f.checkInput(info(String.class, 1, 1, 10, -1)));
        assertEquals(Status.ALLOWED, f.checkInput(info(ArrayList.class, 1, 1, 10, -1)));
        assertEquals(Status.ALLOWED, f.checkInput(info(javax.management.ObjectName.class, 1, 1, 10, -1)));
    }

    @Test
    void refusesForeignClassesAndOversizedStreams() {
        ObjectInputFilter f = SerialFilter.filter();
        assertEquals(Status.REJECTED, f.checkInput(info(SerialFilterTest.class, 1, 1, 10, -1)), "application classes are refused");
        assertEquals(Status.REJECTED, f.checkInput(info(String.class, 21, 1, 10, -1)),
                "too deep: nested HashSets cost 2^depth to hash; real JMX payloads measured at 12 (attributes) and 10 (thread dumps)");
        assertEquals(Status.ALLOWED, f.checkInput(info(String.class, 20, 1, 10, -1)));
        assertEquals(Status.REJECTED, f.checkInput(info(String.class, 1, 1, 17_000_000, -1)), "too many bytes");
        assertEquals(Status.REJECTED, f.checkInput(info(byte[].class, 1, 1, 10, 2_000_000)), "array too long");
        assertTrue(SerialFilter.PATTERN.endsWith("!*"), "everything not listed stays denied");
    }
}
