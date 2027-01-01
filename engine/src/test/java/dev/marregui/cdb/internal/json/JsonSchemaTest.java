package dev.marregui.cdb.internal.json;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// Schema assertions on source JSON tokens, including exact numbers, decoded property names and nested schemas.
class JsonSchemaTest {

    /// Valid hot-path rows reuse the scanner, decoded member names and exact-number buffers.
    @Test
    void validRowsAllocateNothingAfterWarmup() {
        final ThreadMXBean memory = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        assumeTrue(memory != null && memory.isThreadAllocatedMemoryEnabled());
        final JsonSchema schema = JsonSchema.compile("""
                {"type":"object","required":["s","n"],"properties":{
                  "s":{"type":"string","maxLength":5},"n":{"type":"integer","minimum":0}}}
                """);
        final byte[] document = "{\"\\u0073\":\"café\",\"n\":50.0}".getBytes(StandardCharsets.UTF_8);
        final Json scanner = new Json();
        final int rows = 200_000;
        assertThat(validRows(schema, scanner, document, rows)).isEqualTo(rows);
        assertThat(validRows(schema, scanner, document, rows)).isEqualTo(rows);

        // the compiled code may arrive during any round, on a busy machine a late one, and that round allocates a few
        // hundred bytes once; what is allocated once in up to 600 000 rows leaves no three rounds clean
        long allocated = Long.MAX_VALUE;
        int clean = 0;
        for (int round = 0; round < 20 && clean < 3; round++) {
            final long before = memory.getCurrentThreadAllocatedBytes();
            final int valid = validRows(schema, scanner, document, rows);
            allocated = memory.getCurrentThreadAllocatedBytes() - before;
            clean = allocated == 0L ? clean + 1 : 0;
            assertThat(valid).isEqualTo(rows);
        }
        assertThat(clean).as("rounds of %s valid rows in a row without allocation [lastBytes=%s]", rows, allocated)
                .isEqualTo(3);
    }

    /// Nested validation handles required, escaped and additional properties, and Unicode code-point length.
    @Test
    void checksObjectsAndArrays() {
        final JsonSchema schema = JsonSchema.compile("""
                {"type":"object","required":["rooms"],"maxProperties":2,"additionalProperties":false,
                 "properties":{"rooms":{"type":"array","minItems":1,"maxItems":2,
                   "items":{"type":"string","minLength":1,"maxLength":1}},"extra":false}}
                """);
        assertThat(schema.violation("{\"r\\u006foms\":[\"\\uD83D\\uDE00\"]}")).isNull();
        assertThat(schema.violation("{\"rooms\":[]}")).startsWith("$/rooms");
        assertThat(schema.violation("{\"rooms\":[\"ab\"]}")).startsWith("$/rooms/0");
        assertThat(schema.violation("{\"rooms\":[\"a\"],\"other\":1}")).startsWith("$/other");
        assertThat(schema.violation("{\"rooms\":[\"a\"],\"extra\":null}")).startsWith("$/extra");
        assertThat(schema.violation("{\"rooms\":[\"a\"],\"r\\u006foms\":[\"b\"]}")).startsWith("$/rooms");
        assertThat(schema.violation("{}")).startsWith("$/rooms");
        assertThat(schema.violation("[")).startsWith("$");
    }

    /// Compiled member names match UTF-8 bytes and escapes, including when nested validation reuses the decoder.
    @Test
    void matchesCompiledNamesAndReportsNestedPaths() {
        final JsonSchema schema = JsonSchema.compile("""
                {"required":["é","x/y"],"additionalProperties":false,
                 "properties":{"é":{"type":"number"},"x/y":{"items":{"required":["m~n"],
                   "properties":{"m~n":{"type":"boolean"}}}}}}
                """);
        assertThat(schema.violation("{\"\\u00e9\":1,\"x\\/y\":[{\"m\\u007en\":true}]}")).isNull();
        assertThat(schema.violation("{\"é\":1,\"x\\/y\":[{\"m\\u007en\":0}]}"))
                .startsWith("$/x~1y/0/m~0n:");
        assertThat(schema.violation("{\"é\":1,\"x\\/y\":[{}]}")).startsWith("$/x~1y/0/m~0n:");
        assertThat(schema.violation("{\"\\u00e9\":1}")).startsWith("$/x~1y:");
    }

    /// The number format compares exact values across decimal scales, even beyond an int-sized exponent.
    @Test
    void comparesNumbersWithoutRounding() {
        final JsonSchema schema = JsonSchema.compile("""
                {"type":["integer","null"],"exclusiveMinimum":-1e99999999999999999999,
                 "maximum":1e99999999999999999999}
                """);
        assertThat(schema.violation("null")).isNull();
        assertThat(schema.violation("-0e-99999999999999999999999")).isNull();
        assertThat(schema.violation("10e99999999999999999998")).isNull();
        assertThat(schema.violation("9e99999999999999999998")).isNull();
        assertThat(schema.violation("11e99999999999999999998")).contains("maximum");
        assertThat(schema.violation("-10e99999999999999999998")).contains("exclusiveMinimum");
        assertThat(schema.violation("9e-99999999999999999999999")).contains("integer");
        assertThat(schema.violation("\"45\"")).contains("string");
    }

    /// Very wide exponents retain exact order through a carry or borrow across the entire exponent.
    @Test
    void comparesNumbersWithVeryWideExponents() {
        final int exponentDigits = 200_000;
        final String nines = "9".repeat(exponentDigits);
        final String next = "1" + "0".repeat(exponentDigits);
        final JsonNumber positive = JsonNumber.parse("1e" + next);
        final JsonNumber negative = JsonNumber.parse("1e-" + next);
        assertThat(JsonNumber.parse("10e" + nines)).isEqualTo(positive).hasSameHashCodeAs(positive);
        assertThat(JsonNumber.parse("0.1e-" + nines)).isEqualTo(negative).hasSameHashCodeAs(negative);
        assertThat(JsonNumber.parse("1e" + nines)).isLessThan(positive);
        assertThat(JsonNumber.parse("1e-" + nines)).isGreaterThan(negative);
        assertThat(positive.isInteger()).isTrue();
        assertThat(negative.isInteger()).isFalse();
        assertThat(JsonNumber.parse("2e+" + "0".repeat(exponentDigits) + "3"))
                .isEqualTo(JsonNumber.parse("2000"));
    }

    /// Quadrupling exponent length stays well below the sixteenfold cost of quadratic decimal conversion.
    @Test
    void exponentCostScalesWithDigitCount() {
        final ThreadMXBean clock = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        assumeTrue(clock != null && clock.isCurrentThreadCpuTimeSupported() && clock.isThreadCpuTimeEnabled());
        final String small = "10e" + "9".repeat(50_000);
        final String large = "10e" + "9".repeat(200_000);
        final int samples = 7;
        final long[] smallNanos = new long[samples];
        final long[] largeNanos = new long[samples];
        // Warm both sizes before sampling. The leading 10 also exercises carry across the exponent.
        exponentCpuNanos(clock, small);
        exponentCpuNanos(clock, large);
        exponentCpuNanos(clock, small);
        exponentCpuNanos(clock, large);
        for (int i = 0; i < samples; i++) {
            if ((i & 1) == 0) {
                smallNanos[i] = exponentCpuNanos(clock, small);
                largeNanos[i] = exponentCpuNanos(clock, large);
            } else {
                largeNanos[i] = exponentCpuNanos(clock, large);
                smallNanos[i] = exponentCpuNanos(clock, small);
            }
        }
        Arrays.sort(smallNanos);
        Arrays.sort(largeNanos);
        final long smallMedian = smallNanos[samples / 2];
        final long largeMedian = largeNanos[samples / 2];
        // Allow twice the linear ratio to account for cache and JVM variation.
        assertThat(largeMedian).as("200k median CPU ns against 50k median CPU ns=%s", smallMedian)
                .isLessThanOrEqualTo(8 * smallMedian);
    }

    private static long exponentCpuNanos(final ThreadMXBean clock, final String text) {
        // Batch several parses so the two clock reads are small relative to parser work.
        final int parses = 6;
        int integers = 0;
        final long start = clock.getCurrentThreadCpuTime();
        for (int i = 0; i < parses; i++) {
            if (JsonNumber.parse(text).isInteger()) {
                integers++;
            }
        }
        final long elapsed = clock.getCurrentThreadCpuTime() - start;
        assertThat(integers).isEqualTo(parses);
        return elapsed;
    }

    /// The scanner reuses its numeric state across values on both sides of the compact exponent limits.
    @Test
    void cursorComparesCompactAndWideMagnitudes() {
        final JsonNumber.Cursor cursor = new JsonNumber.Cursor();
        final JsonNumber upper = JsonNumber.parse("0.1e9223372036854775807");
        final JsonNumber above = JsonNumber.parse("1e9223372036854775807");
        final JsonNumber lower = JsonNumber.parse("0.1e-9223372036854775808");
        final JsonNumber below = JsonNumber.parse("0.01e-9223372036854775808");
        assertThat(read(cursor, "1e9223372036854775806").compareTo(upper)).isZero();
        assertThat(read(cursor, "1e9223372036854775806").compareTo(above)).isNegative();
        assertThat(read(cursor, "1e-9223372036854775809").compareTo(lower)).isZero();
        assertThat(read(cursor, "1e-9223372036854775809").compareTo(below)).isPositive();
        assertThat(read(cursor, "-0e1000000000000000000000000").isZero()).isTrue();
        assertThat(read(cursor, "52.0").compareTo(JsonNumber.parse("52"))).isZero();
    }

    private static JsonNumber.Cursor read(final JsonNumber.Cursor cursor, final String text) {
        final byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        return cursor.read(bytes, 0, bytes.length);
    }

    /// Const uses structural equality, including exact numbers, decoded strings and reordered object members.
    @Test
    void constMatchesStructureAndExactNumbers() {
        final JsonSchema schema = JsonSchema.compile("""
                {"const":{"a":[1,{"π":"x\\u002fy","empty":null}],"b":9007199254740993}}
                """);
        assertThat(schema.violation("""
                {"b":9007199254740993.0,"a":[1e0,{"empty":null,"\\u03c0":"x/y"}]}
                """)).isNull();
        assertThat(schema.violation("""
                {"b":9007199254740992,"a":[1,{"empty":null,"π":"x/y"}]}
                """)).contains("fails const");
        assertThat(schema.violation("""
                {"a":[{"π":"x/y","empty":null},1],"b":9007199254740993}
                """)).contains("fails const");
        assertThat(JsonSchema.compile("{\"const\":\"x\"}").violation("\"x\" \n")).isNull();
        assertThat(JsonSchema.compile("{\"const\":null}").violation("null")).isNull();
    }

    /// Enum accepts any matching value without coercion, and an empty enumeration has no match.
    @Test
    void enumMatchesAnyExactValue() {
        final JsonSchema schema = JsonSchema.compile("{\"enum\":[null,\"x\\u002fy\",[1,2],{\"a\":true}]}");
        assertThat(schema.violation("null")).isNull();
        assertThat(schema.violation("\"x/y\"")).isNull();
        assertThat(schema.violation("[1.0,2.0]")).isNull();
        assertThat(schema.violation("{\"\\u0061\":true}")).isNull();
        assertThat(schema.violation("[2,1]")).contains("fails enum");
        assertThat(schema.violation("[\"1\",2]")).contains("fails enum");
        assertThat(schema.violation("{\"a\":true,\"b\":null}")).contains("fails enum");
        assertThat(JsonSchema.compile("{\"enum\":[]}").violation("null")).contains("fails enum");
        assertThatThrownBy(() -> JsonSchema.compile("{\"enum\":1}")).isInstanceOf(CdbException.class);
    }

    /// Boolean subschemas and composition count matches correctly, including two matching branches in oneOf.
    @Test
    void combinesSubschemas() {
        final JsonSchema schema = JsonSchema.compile("""
                {"allOf":[true,{"not":{"type":"null"}}],
                 "anyOf":[{"type":"object"},{"type":"array"}],
                 "oneOf":[{"minProperties":1},{"maxProperties":0}]}
                """);
        assertThat(schema.violation("{}")).isNull();
        assertThat(schema.violation("{\"x\":0}")).isNull();
        assertThat(schema.violation("0")).contains("anyOf");
        assertThat(schema.violation("[]")).contains("oneOf");
        assertThat(schema.violation("null")).contains("not");
        assertThat(JsonSchema.compile("{\"items\":false}").violation("[]")).isNull();
        assertThat(JsonSchema.compile("{\"items\":false}").violation("[1]")).startsWith("$/0");
    }

    /// Duplicate names are refused at any depth before schema assertions can interpret the object.
    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"not\":{\"required\":[\"a\"]}}",
            "{\"oneOf\":[{\"required\":[\"a\"]},{\"type\":\"object\"}]}",
            "{\"anyOf\":[{\"properties\":{\"a\":true}},true]}", "{\"maxProperties\":100}"})
    void rejectsDuplicateNamesBeforeAssertions(final String text) {
        final JsonSchema schema = JsonSchema.compile(text);
        assertThat(schema.violation("{\"a\":1,\"\\u0061\":2}")).isEqualTo("$/a: duplicate key");
        assertThat(schema.violation("{\"nested\":[{}, {\"a/b\":1,\"a\\/b\":2}]}"))
                .isEqualTo("$/nested/1/a~1b: duplicate key");
    }

    /// Schema strings and documents require scalar values, including in otherwise unchecked members.
    @Test
    void rejectsLoneSurrogatesInNamesAndValues() {
        final JsonSchema schema = JsonSchema.compile("{}");
        assertThat(schema.violation("{\"\\uD800\":1,\"?\":2}")).contains("invalid JSON");
        assertThat(schema.violation("{\"n\":[\"\\uDC00\"]}")).contains("invalid JSON");
        assertThat(schema.violation("\"\\uD800\\u0041\"")).contains("invalid JSON");
        assertThat(schema.violation("\"" + (char) 0xd800 + '"')).contains("unpaired surrogate");
        assertThat(schema.violation("{\"😀\":\"\\uD83D\\uDE00\"}")).isNull();
        assertThatThrownBy(() -> JsonSchema.compile("{\"default\":\"\\uD800\"}"))
                .isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> JsonSchema.compile("{\"description\":\"" + (char) 0xdc00 + "\"}"))
                .isInstanceOf(CdbException.class).hasMessageContaining("character=16");
    }

    /// A byte-oriented checked write also rejects UTF-8 encoded surrogates and malformed sequences.
    @Test
    void rejectsMalformedUtf8InCheckedDocuments() {
        final JsonSchema schema = JsonSchema.compile("{}");
        final Json scanner = new Json();
        final byte[][] invalid = {
                {'"', (byte) 0xed, (byte) 0xa0, (byte) 0x80, '"'},
                {'"', (byte) 0xc0, (byte) 0x80, '"'},
                {'"', (byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80, '"'},
                {'"', (byte) 0xc2, '"'}
        };
        for (final byte[] input : invalid) {
            assertThat(schema.violation(scanner, input, 0, input.length)).contains("invalid JSON");
        }
    }

    /// Keywords that carry instance values still require unique object member names in their schema text.
    @ParameterizedTest
    @ValueSource(strings = {"{\"default\":{\"a\":1,\"a\":2}}", "{\"const\":{\"a\":1,\"a\":2}}",
            "{\"enum\":[{\"a\":1,\"a\":2}]}"})
    void rejectsDuplicateNamesInSchemaValues(final String schema) {
        assertThatThrownBy(() -> JsonSchema.compile(schema)).isInstanceOf(CdbException.class)
                .hasMessageContaining("/a: duplicate key");
    }

    /// Schema error paths follow JSON Pointer escaping through property, array and keyword steps.
    @Test
    void declarationErrorsUsePointerPaths() {
        assertThatThrownBy(() -> JsonSchema.compile("""
                {"properties":{"a/b~":{"items":{"type":"unknown"}}}}
                """)).isInstanceOf(CdbException.class)
                .hasMessageContaining("path=$/properties/a~1b~0/items/type, reason=unknown type, type=unknown");
        assertThatThrownBy(() -> JsonSchema.compile("{\"additionalProperties\":{\"required\":0}}"))
                .isInstanceOf(CdbException.class).hasMessageContaining("path=$/additionalProperties/required");
        assertThatThrownBy(() -> JsonSchema.compile("{\"$schema\":\"unknown\"}"))
                .isInstanceOf(CdbException.class).hasMessageContaining("path=$/$schema");
    }

    /// The schema assertion depth cap is reported separately from the reason.
    @Test
    void reportsTheSchemaNestingLimit() {
        final int limit = 64;
        final String open = "{\"items\":";
        final String accepted = open.repeat(limit) + "{}" + "}".repeat(limit);
        assertThat(JsonSchema.compile(accepted).violation("[".repeat(limit) + "0" + "]".repeat(limit))).isNull();
        assertThatThrownBy(() -> JsonSchema.compile(open + accepted + '}'))
                .isInstanceOf(CdbException.class).hasMessageContaining("reason=schema nesting exceeds limit, limit=64");
    }

    /// Numeric conversion errors preserve their cause alongside the affected schema keyword.
    @Test
    void badCountKeepsTheConversionCause() {
        assertThatThrownBy(() -> JsonSchema.compile("{\"maxItems\":1.5}")).isInstanceOf(CdbException.class)
                .hasMessageContaining("path=$/maxItems").hasCauseInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> JsonSchema.compile("{\"minLength\":\"2\"}")).isInstanceOf(CdbException.class)
                .hasMessageContaining("path=$/minLength").hasCauseInstanceOf(NumberFormatException.class);
    }

    /// Invalid or unsupported declarations are rejected when compiled.
    @ParameterizedTest
    @ValueSource(strings = {"", "true", "{\"x\":1}", "{\"type\":[]}", "{\"type\":\"float\"}",
            "{\"required\":[\"x\",\"x\"]}", "{\"items\":[]}", "{\"maxItems\":-1}", "{\"minLength\":\"2\"}",
            "{\"minimum\":true}", "{\"properties\":{\"x\":{},\"x\":{}}}", "{\"allOf\":[]}", "{\"title\":1}"})
    void refusesInvalidSchemas(final String text) {
        assertThatThrownBy(() -> JsonSchema.compile(text)).isInstanceOf(CdbException.class);
    }

    private static int validRows(final JsonSchema schema, final Json scanner, final byte[] document, final int rows) {
        int valid = 0;
        for (int i = 0; i < rows; i++) {
            if (schema.violation(scanner, document, 0, document.length) == null) {
                valid++;
            }
        }
        return valid;
    }
}
