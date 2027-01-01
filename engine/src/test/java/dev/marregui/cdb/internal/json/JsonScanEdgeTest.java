package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/// The scanner's public entry points on the bounds and the broken texts the grammar tests do not reach.
class JsonScanEdgeTest {

    private final Json json = new Json();

    private static byte[] bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /// A position outside the text, or one that holds no bracket, starts no container.
    @Test
    void containerSpanNeedsABracketInsideTheText() {
        assertThat(Json.containerSpan("[]", -1)).isEqualTo(-1);
        assertThat(Json.containerSpan("[]", 2)).isEqualTo(-1);
        assertThat(Json.containerSpan("x[]", 0)).isEqualTo(-1);
        assertThat(Json.containerSpan("{\"a\":1} x", 0)).isEqualTo(7);
        assertThat(Json.containerSpan("[\"a]", 0)).isEqualTo(-1);
        assertThat(Json.containerSpan("[[]", 0)).isEqualTo(-1);
    }

    /// An inline scalar ends where its grammar does; a bound, a cut word or a lone surrogate ends none.
    @Test
    void scalarEndRefusesWhatIsNoScalar() {
        assertThat(json.scalarEnd("1", -1)).isEqualTo(-1);
        assertThat(json.scalarEnd("1", 1)).isEqualTo(-1);
        assertThat(json.scalarEnd("x", 0)).isEqualTo(-1);
        assertThat(json.scalarEnd("tru", 0)).isEqualTo(-1);
        assertThat(json.scalarEnd("fals", 0)).isEqualTo(-1);
        assertThat(json.scalarEnd("\"\ud800\"", 0)).isEqualTo(-1);
        assertThat(json.scalarEnd("2E+5,", 0)).isEqualTo(4);
        assertThat(json.scalarEnd("2e-5]", 0)).isEqualTo(4);
        assertThat(json.scalarEnd("2E5", 0)).isEqualTo(3);
        assertThat(json.scalarEnd("-3.5)", 0)).isEqualTo(4);
    }

    /// Only a complete root array has a length.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "``          | -1",
            "`  `        | -1",
            "7           | -1",
            "[           | -1",
            "` [ ] `     | 0",
            "[] x        | -1",
            "[1          | -1",
            "[1,         | -1",
            "[x]         | -1",
            "[1}         | -1",
            "[1] 2       | -1",
            "`[1, [2]] ` | 2",
    })
    void arrayLengthCountsOnlyAWholeArray(final String text, final int length) {
        final byte[] a = bytes(text);
        assertThat(json.arrayLength(a, 0, a.length)).isEqualTo(length);
    }

    /// Surrogate escapes come in pairs, high then low.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"\\uD83D\\uDE00\" | true",
            "\"\\u0041\"        | true",
            "\"\\uDE00\"        | false",
            "\"\\uD83D\"        | false",
            "\"\\uD83Dabcdefgh\" | false",
            "\"\\uD83D\\n1234\"  | false",
            "\"\\uD83D\\u0041\"  | false",
            "\"\\uD83D\\u00\"    | false",
            "\"\\uD83D\\uZZZZ\"  | false",
            "\"\\n\"             | true",
            "\"\\q\"             | false",
            "[1                   | false",
            "1 x                  | false",
    })
    void surrogateEscapesArePairs(final String text, final boolean valid) {
        assertThat(written(bytes(text))).isEqualTo(valid);
    }

    // what a write checks: the schema's scan is the one that reads code points
    private boolean written(final byte[] a) {
        return JsonSchema.compile("{}").violation(json, a, 0, a.length) == null;
    }

    /// RFC 3629: no lone continuation or overlong lead, no surrogate, nothing above U+10FFFF, no cut sequence.
    @ParameterizedTest
    @CsvSource({
            "c280, true", "e0a080, true", "ed9fbf, true", "ee8080, true", "f0908080, true", "f48fbfbf, true",
            "80, false", "c1bf, false", "f5808080, false", "c2, false", "e2, false", "e09fbf, false",
            "eda080, false", "f08fbfbf, false", "f4908080, false", "c241, false", "e282c0, false",
    })
    void stringsHoldOnlyWellFormedUtf8(final String hex, final boolean valid) {
        final byte[] body = HexFormat.of().parseHex(hex);
        final byte[] a = new byte[body.length + 2];
        a[0] = '"';
        System.arraycopy(body, 0, a, 1, body.length);
        a[a.length - 1] = '"';
        assertThat(written(a)).isEqualTo(valid);
    }

    /// The type of a text is that of its root value, and of nothing for a broken one.
    @Test
    void typeOfNamesTheRootValue() {
        for (final String[] pair : new String[][]{{"{}", "object"}, {"[]", "array"}, {"\"\"", "string"},
                {"true", "boolean"}, {"false", "boolean"}, {"null", "null"}, {" -1", "number"}}) {
            final byte[] a = bytes(pair[0]);
            assertThat(json.typeOf(a, 0, a.length)).isEqualTo(pair[1]);
        }
        assertThat(json.typeOf(bytes("{"), 0, 1)).isNull();
    }

    /// `find` answers absent, never a wrong value, for a path into a text that is broken or of another shape.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "[1]          | $.a",
            "{\"a\" 1}    | $.a",
            "{            | $.a",
            "{\"b\"         | $.a",
            "{\"b\":1,      | $.a",
            "[            | $[0]",
            "{\"a         | $.a",
            "{\"b\":1     | $.a",
            "{1:2}        | $.a",
            "{\"b\":x}    | $.a",
            "{\"a\":1}    | $[0]",
            "[]           | $[0]",
            "[1]          | $[1]",
            "[x,2]        | $[1]",
            "``           | $.a",
            "``           | $[0]",
    })
    void findAnswersAbsentForWhatIsNotThere(final String text, final String path) {
        final byte[] a = bytes(text);
        assertThat(json.find(a, 0, a.length, JsonPath.parse(path))).isEqualTo(Json.ABSENT);
    }
}
