package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/// `JsonEquality`: the canonical forms of JSON values, equal exactly when the values are equal as jsonb compares them.
class JsonEqualityTest {

    /// Each row is two texts and whether they hold one value: number spellings and exponents of any size, member
    /// order, repeated names (the last wins), string escapes, and kinds that never meet.
    @ParameterizedTest(name = "{0} vs {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "1 | 1.0 | true",
        "1 | 10e-1 | true",
        "1 | 0.001e3 | true",
        "120 | 1.2E+2 | true",
        "-0 | 0 | true",
        "0.0e99 | 0 | true",
        "1 | 2 | false",
        "1 | -1 | false",
        "1e99999999999999999999 | 10e99999999999999999998 | true",
        "1e99999999999999999999 | 1e99999999999999999998 | false",
        "1e-99999999999999999999 | 0.1e-99999999999999999998 | true",
        "1e100000000000000000000 | 1000e99999999999999999997 | true",
        "`\"1e123456789\"` | 1e123456789 | false",
        "`\"a\"` | `\"\\u0061\"` | true",
        "`\"\\ud83d\\ude00\"` | `\"😀\"` | true",
        "`\"\\/\"` | `\"/\"` | true",
        "`\"a\"` | `\"A\"` | false",
        "`\"1\"` | 1 | false",
        "true | true | true",
        "true | false | false",
        "null | null | true",
        "null | `\"null\"` | false",
        "`{\"a\":1,\"b\":2}` | ` { \"b\" : 2 , \"a\" : 1.00 } ` | true",
        "`{\"a\":2,\"a\":1}` | `{\"a\":1}` | true",
        "`{\"a\":1,\"a\":2}` | `{\"a\":1}` | false",
        "`{\"a\":1}` | `{\"a\":1,\"b\":1}` | false",
        "`{\"a\":1}` | `{\"b\":1}` | false",
        "`{}` | `[]` | false",
        "`[1,[2,{\"x\":[]}]]` | `[1.0,[2,{\"x\":[ ]}]]` | true",
        "`[1,2]` | `[2,1]` | false",
        "`[1]` | `[1,1]` | false",
    })
    void comparesByValue(final String left, final String right, final boolean equal) {
        final JsonEquality equality = new JsonEquality();
        assertThat(canonical(equality, left)).isNotNull();
        assertThat(Objects.equals(canonical(equality, left), canonical(equality, right))).isEqualTo(equal);
    }

    /// A malformed text has no canonical form.
    @Test
    void malformedTextHasNoCanonicalForm() {
        final JsonEquality equality = new JsonEquality();
        assertThat(canonical(equality, "[1,")).isNull();
        assertThat(canonical(equality, "{\"a\":1} x")).isNull();
    }

    /// Nesting 200,000 deep is compared without recursion, so no stack overflow.
    @Test
    void deepNestingDoesNotRecurse() {
        final int depth = 200_000;
        final JsonEquality equality = new JsonEquality();
        final String one = canonical(equality, "[".repeat(depth) + "1" + "]".repeat(depth));
        assertThat(canonical(equality, "[".repeat(depth) + "1.0" + "]".repeat(depth))).isEqualTo(one);
        assertThat(canonical(equality, "[".repeat(depth) + "2" + "]".repeat(depth))).isNotEqualTo(one);
    }

    /// A number of a million digits, and one with a million-digit exponent, take one linear pass: before, the
    /// comparison of the first took 41.7 s through SQL.
    @Test
    void longNumbersAreLinear() {
        final JsonEquality equality = new JsonEquality();
        final String digits = "7".repeat(1_000_000);
        assertThat(canonical(equality, digits)).isEqualTo(canonical(equality, digits + ".000e0"));
        final String lessOne = digits.substring(1) + "6";
        assertThat(canonical(equality, "1e" + digits)).isEqualTo(canonical(equality, "10e" + lessOne));
    }

    /// A value inside a larger array has the canonical form of its own span.
    @Test
    void readsSpansInPlace() {
        final byte[] a = "xx{\"k\":1}yy".getBytes(StandardCharsets.UTF_8);
        final JsonEquality equality = new JsonEquality();
        assertThat(equality.canonical(a, 2, 9)).isEqualTo(canonical(equality, "{\"k\":1.0}"));
    }

    private static String canonical(final JsonEquality equality, final String text) {
        final byte[] a = text.getBytes(StandardCharsets.UTF_8);
        return equality.canonical(a, 0, a.length);
    }
}
