package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PasswordsTest {
    @Test
    void hashVerifiesAndIsSalted() {
        String a = Passwords.hash("correct horse".toCharArray());
        String b = Passwords.hash("correct horse".toCharArray());
        assertNotEquals(a, b, "salt must differ");
        assertTrue(Passwords.wellFormed(a));
        assertTrue(Passwords.verify(a, "correct horse".toCharArray()));
        assertFalse(Passwords.verify(a, "correct horse ".toCharArray()));
        assertFalse(Passwords.verify(a, new char[0]));
    }

    @Test
    void malformedOrWeakEntriesNeverVerifyAndNeverThrow() {
        String ok = Passwords.hash("pw".toCharArray());
        String[] parts = ok.split("\\$");
        String[] bad = {"", "plain", "pbkdf2$1$a$b", parts[0] + "$100$" + parts[2] + "$" + parts[3],
            parts[0] + "$99999999$" + parts[2] + "$" + parts[3], parts[0] + "$x$" + parts[2] + "$" + parts[3],
            parts[0] + "$" + parts[1] + "$!!!$" + parts[3], "other$" + parts[1] + "$" + parts[2] + "$" + parts[3]};
        for (String s : bad) {
            assertFalse(Passwords.verify(s, "pw".toCharArray()), s);
            assertFalse(Passwords.wellFormed(s), s);
        }
        assertEquals(4, parts.length);
    }
}
