package io.github.hbenali.jconsoleweb;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * Coverage-guided fuzz targets for the parsers that read untrusted text. Under a plain {@code mvn test} each
 * target only replays its seed inputs; set {@code JAZZER_FUZZ=1} to really fuzz (CI does, for a short time):
 * <pre>JAZZER_FUZZ=1 mvn -B test -Dtest=ParserFuzzTest</pre>
 * The only exceptions a target may throw are the documented ones; anything else is a finding.
 */
class ParserFuzzTest {
    @FuzzTest(maxDuration = "20s")
    void jsonParserOnlyThrowsParseException(FuzzedDataProvider data) {
        String text = data.consumeRemainingAsString();
        Object v;
        try {
            v = Json.parse(text);
        } catch (Json.ParseException expected) {
            return;
        }
        // what we can read we can write, and the result reads back the same
        assertEquals(Json.write(v), Json.write(Json.parse(Json.write(v))));
    }

    @FuzzTest(maxDuration = "20s")
    void trustedProxyCidrOnlyThrowsIllegalArgument(FuzzedDataProvider data) {
        try {
            Cidr.parse(data.consumeRemainingAsString());
        } catch (IllegalArgumentException expected) {
            // refused input is the normal outcome for garbage
        }
    }

    @FuzzTest(maxDuration = "20s")
    void typedValuesOnlyThrowIllegalArgument(FuzzedDataProvider data) {
        String[] types = {"java.lang.String", "boolean", "int", "long", "short", "byte", "double", "float", "char", "java.lang.Object"};
        String type = types[data.consumeInt(0, types.length - 1)];
        try {
            Values.parse(type, data.consumeRemainingAsString());
        } catch (IllegalArgumentException expected) {
            // not a value of that type
        }
    }

    @FuzzTest(maxDuration = "20s")
    void passwordEntriesNeverThrow(FuzzedDataProvider data) {
        // wellFormed() must classify any string without throwing (it guards the users file at start-up)
        Passwords.wellFormed(data.consumeRemainingAsString());
    }
}
