package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The values the JSON functions pass around: numbers, paths, operands, predicates, containment, projection mappings,
/// canonical text and schema assertions, each through its public methods and on the inputs the other tests leave out.
class JsonValueEdgeTest {

    private static byte[] bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String canonical(final String text) {
        final byte[] a = bytes(text);
        return new JsonEquality().canonical(a, 0, a.length);
    }

    private static boolean contains(final String whole, final String part) {
        final byte[] a = bytes(whole);
        final byte[] b = bytes(part);
        return new JsonContainment().contains(a, 0, a.length, b, 0, b.length);
    }

    private static boolean map(final JsonProjection projection, final String mappings) {
        final byte[] a = bytes(mappings);
        return projection.map(a, 0, a.length);
    }

    /// Numbers order by value also when an exponent is too long for a `long`.
    @ParameterizedTest
    @CsvSource({
            "1e99999999999999999999, 1, 1",
            "1e99999999999999999999, 1e-99999999999999999999, 1",
            "1, 1e99999999999999999999, -1",
            "1e99999999999999999999, 1e999999999999999999999, -1",
            "1e999999999999999999999, 1e99999999999999999999, 1",
            "-1e99999999999999999999, -1e999999999999999999999, 1",
            "1e-99999999999999999999, 1e-999999999999999999999, 1",
            "123456789012345678901234567890123456789012345678901234567890, 1, 1",
    })
    void numbersOrderAcrossAnyExponent(final String left, final String right, final int sign) {
        final int order = JsonNumber.parse(left).compareTo(JsonNumber.parse(right));
        assertThat(Integer.signum(order)).isEqualTo(sign);
    }

    /// A number equals another of the same value, and nothing else.
    @Test
    void numbersEqualByValue() {
        assertThat(JsonNumber.parse("10")).isEqualTo(JsonNumber.parse("1e1"))
                .hasSameHashCodeAs(JsonNumber.parse("1e1"))
                .isNotEqualTo(JsonNumber.parse("11"))
                .isNotEqualTo("10");
    }

    /// Spellings of one number have one canonical text, also past a carry into or out of a huge exponent.
    @ParameterizedTest
    @CsvSource({
            "0.1e1000000000000000000000, 1e999999999999999999999",
            "10e999999999999999999999, 1e1000000000000000000000",
            "0.1e-999999999999999999999, 1e-1000000000000000000000",
            "10e-1000000000000000000000, 1e-999999999999999999999",
    })
    void oneValueHasOneCanonicalText(final String left, final String right) {
        assertThat(canonical(left)).isEqualTo(canonical(right));
    }

    /// Each short escape of a string means the character it stands for.
    @Test
    void canonicalTextDecodesEveryEscape() {
        assertThat(canonical("\"\\b\\f\\n\\r\\t\\/\\\"\\\\\"")).isEqualTo(canonical(
                "\"\\u0008\\u000c\\u000a\\u000d\\u0009/\\u0022\\u005c\""));
        assertThat(canonical("\"\\b\"")).isNotEqualTo(canonical("\"b\""));
    }

    /// Paths are values: equal steps are one path, and `text` reads back, quoting the names that need it.
    @Test
    void pathsAreValues() {
        final JsonPath path = JsonPath.parse("$.a[1]");
        assertThat(path).isEqualTo(JsonPath.member("a").then(JsonPath.element(1)))
                .hasSameHashCodeAs(JsonPath.member("a").then(JsonPath.element(1)))
                .isNotEqualTo(JsonPath.parse("$.a[2]"))
                .isNotEqualTo(JsonPath.parse("$.b[1]"))
                .isNotEqualTo("$.a[1]");
        for (final String name : List.of("", "a.b", "a[0]", "plain")) {
            final JsonPath member = JsonPath.member(name);
            assertThat(JsonPath.parse(member.text())).isEqualTo(member);
        }
    }

    /// A lambda's literal is a value of JSON or a SQL NULL; anything else is refused.
    @Test
    void literalsAreValues() {
        assertThat(JsonOperand.literal("a")).isEqualTo(JsonOperand.literal("a"))
                .hasSameHashCodeAs(JsonOperand.literal("a"))
                .isNotEqualTo(JsonOperand.literal("b"))
                .isNotEqualTo("a");
        assertThatThrownBy(() -> JsonOperand.literal(1L)).isInstanceOf(CdbException.class)
                .hasMessage("cannot use literal in a JSON lambda [value=1]");
    }

    /// `<` and its kin can order a number, a string and an unknown NULL, never a boolean or JSON null.
    @Test
    void onlySomeLiteralsAreOrderable() {
        assertThat(JsonOperand.literal("a").isOrderable()).isTrue();
        assertThat(JsonOperand.literal(JsonNumber.parse("1")).isOrderable()).isTrue();
        assertThat(JsonOperand.literal(JsonOperand.SqlNull.VALUE).isOrderable()).isTrue();
        assertThat(JsonOperand.literal(Boolean.TRUE).isOrderable()).isFalse();
        assertThat(JsonOperand.literal(null).isOrderable()).isFalse();
        assertThat(JsonOperand.column(0).isOrderable()).isTrue();
    }

    /// Two `LIKE` tests are one when operand, pattern text and case rule are; the SQL that named them is no part.
    @Test
    void likePredicatesAreValues() {
        final JsonPredicate like = like(0, "a%", false);
        assertThat(like).isEqualTo(like(0, "a%", false).named("other"))
                .hasSameHashCodeAs(like(0, "a%", false))
                .isNotEqualTo(like(1, "a%", false))
                .isNotEqualTo(like(0, "b%", false))
                .isNotEqualTo(like(0, "a%", true))
                .isNotEqualTo(JsonPredicate.truthy(JsonOperand.column(0)))
                .isNotEqualTo("a%");
    }

    private static JsonPredicate like(final int column, final String pattern, final boolean ignoreCase) {
        final TextPattern compiled = new TextPattern();
        compiled.of(pattern, ignoreCase);
        return JsonPredicate.like(JsonOperand.column(column), pattern, compiled, ignoreCase);
    }

    /// A double JSON cannot hold is absent, and a long keeps every digit and its sign.
    @Test
    void valuesFromSqlNumbers() {
        final JsonValue value = new JsonValue();
        value.setDouble(Double.POSITIVE_INFINITY);
        assertThat(value.isAbsent()).isTrue();
        value.setDouble(Double.NaN);
        assertThat(value.isAbsent()).isTrue();
        final JsonValue text = new JsonValue();
        final byte[] number = bytes("-9223372036854775808");
        text.read(new Json(), number, 0, number.length);
        value.setLong(Long.MIN_VALUE);
        assertThat(value.compare(text, new JsonEquality())).isZero();
        value.setLong(0L);
        text.setDouble(0.0);
        assertThat(value.compare(text, new JsonEquality())).isZero();
    }

    /// An array holds a scalar, an object never does and an array never holds an object that is not an element.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[1,2]       | 2           | true",
            "[1,2]       | {}          | false",
            "[{\"a\":1}] | {\"a\":1}   | false",
            "[1]         | [[1]]       | false",
            "1           | 1           | true",
            "{\"a\":1}   | 1           | false",
            "[[1]]       | 1           | false",
            "{\"a\":{}}  | {\"a\":1}   | false",
            "{\"a\":[1]} | {\"a\":1}   | false",
            "{\"a\":1}   | {\"b\":1}   | false",
    })
    void containmentFollowsTheShapes(final String whole, final String part, final boolean expected) {
        assertThat(contains(whole, part)).isEqualTo(expected);
    }

    /// Containment is recursive, so its depth is bounded.
    @Test
    void containmentRefusesTooDeepAValue() {
        final String deep = "[".repeat(300) + "]".repeat(300);
        assertThatThrownBy(() -> contains(deep, deep)).isInstanceOf(CdbException.class)
                .hasMessage("cannot test containment of JSON nested so deep [limit=256]");
    }

    /// Mappings are an array of objects naming each end once as a string; JSON null maps nothing.
    @Test
    void projectionMappingsAreCheckedElementByElement() {
        final JsonProjection projection = new JsonProjection();
        assertThat(map(projection, " null ")).isFalse();
        assertThat(map(projection, "[{\"from\":\"$.a\",\"to\":\"$.b\"}]")).isTrue();
        final byte[] document = bytes("{\"a\":1}");
        assertThat(projection.project(document, 0, document.length)).isTrue();
        assertThat(new String(projection.bytes(), 0, projection.length(), StandardCharsets.UTF_8))
                .isEqualTo("{\"b\":1}");
        for (final String refused : List.of("nullx", "{}", "[", "null 1", "1")) {
            assertThatThrownBy(() -> map(new JsonProjection(), refused)).isInstanceOf(CdbException.class)
                    .hasMessage("refuse projection mappings that are not a JSON array [mappings=" + refused + ']');
        }
        for (final String element : List.of("1", "[]", "{\"from\":1,\"to\":\"$.b\"}", "{\"from\":\"$.a\"}",
                "{\"to\":\"$.a\"}", "{\"from\":\"$.a\",\"to\":2}",
                "{\"from\":\"$.a\",\"from\":\"$.b\",\"to\":\"$.c\"}",
                "{\"from\":\"$.a\",\"to\":\"$.b\",\"to\":\"$.c\"}",
                "{\"from\":\"$.a\",\"to\":\"$.b\",\"x\":\"y\"}")) {
            assertThatThrownBy(() -> map(new JsonProjection(), '[' + element + ']'))
                    .isInstanceOf(CdbException.class)
                    .hasMessage("refuse invalid projection mapping [element=0, mapping=" + element + ']');
        }
    }

    /// A mapping's names are decoded, so an escaped path names the member it spells.
    @Test
    void projectionMappingsDecodeTheirNames() {
        final JsonProjection projection = new JsonProjection();
        assertThat(map(projection, "[{\"from\":\"$.\\u0061\",\"to\":\"$.\\u0062\"}]")).isTrue();
        final byte[] document = bytes("{\"a\":1}");
        assertThat(projection.project(document, 0, document.length)).isTrue();
        assertThat(new String(projection.bytes(), 0, projection.length(), StandardCharsets.UTF_8))
                .isEqualTo("{\"b\":1}");
    }

    /// An edit's result grows as far as its value needs.
    @Test
    void editHoldsAValueLongerThanItsFirstBuffer() {
        final JsonEdit edit = new JsonEdit("$.a");
        final String value = '"' + "x".repeat(5_000) + '"';
        final byte[] document = bytes("{\"a\":1}");
        edit.set(document, 0, document.length, bytes(value));
        assertThat(new String(edit.bytes(), 0, edit.length(), StandardCharsets.UTF_8))
                .isEqualTo("{\"a\":" + value + '}');
    }

    /// `const` and `enum` compare by value: each kind matches its own kind only.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "false            | false            | true",
            "false            | true             | false",
            "1                | -1               | false",
            "1                | \"1\"            | false",
            "-1               | -1.0             | true",
            "[1,2]            | [1]              | false",
            "[1]              | [1,2]            | false",
            "[1,2]            | [1,3]            | false",
            "[1]              | 1                | false",
            "{\"b\":1,\"d\":2}  | {\"d\":2,\"b\":1}  | true",
            "{\"b\":1,\"d\":2}  | {\"b\":1,\"c\":2}  | false",
            "{\"b\":1,\"d\":2}  | {\"b\":1,\"e\":2}  | false",
            "{\"b\":1,\"d\":2}  | {\"a\":1,\"d\":2}  | false",
            "{\"b\":1,\"d\":2}  | {\"b\":1}        | false",
            "{\"b\":1}        | {\"b\":1,\"d\":2}  | false",
            "{\"b\":1}        | {\"b\":2}        | false",
            "{\"b\":1}        | []               | false",
            "{\"b\":1}        | {\"\\u0062\":1}    | true",
    })
    void constMatchesByValue(final String constant, final String document, final boolean matches) {
        final JsonSchema schema = JsonSchema.compile("{\"const\":" + constant + '}');
        assertThat(schema.violation(document) == null).isEqualTo(matches);
    }

    /// Two declarations are equivalent when they are the same JSON value, however each is spelt.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"default\":{\"a\":1,\"b\":2}} | {\"default\":{\"b\":2.0,\"a\":1}} | true",
            "{\"default\":{\"a\":1}}         | {\"default\":{\"a\":1,\"b\":2}}   | false",
            "{\"default\":{\"a\":1}}         | {\"default\":{\"b\":1}}           | false",
            "{\"default\":{\"a\":1}}         | {\"default\":[1]}                 | false",
            "{\"default\":[1]}               | {\"default\":{\"a\":1}}           | false",
            "{\"default\":[1,2]}             | {\"default\":[1]}                 | false",
            "{\"default\":[1]}               | {\"default\":[1,2]}               | false",
            "{\"default\":[1,2]}             | {\"default\":[1,2]}               | true",
    })
    void definitionsCompareAsValues(final String left, final String right, final boolean equivalent) {
        assertThat(JsonSchema.compile(left).equivalentDefinition(JsonSchema.compile(right))).isEqualTo(equivalent);
    }

    /// The source text is a schema's identity.
    @Test
    void schemaIdentityIsItsText() {
        assertThat(JsonSchema.compile("{}")).isEqualTo(JsonSchema.compile("{}"))
                .hasSameHashCodeAs(JsonSchema.compile("{}"))
                .isNotEqualTo(JsonSchema.compile("{ }"))
                .isNotEqualTo("{}");
    }

    /// A schema says which of its declarations is wrong.
    @Test
    void schemaRefusesWhatItCannotCompile() {
        JsonSchema.compile("{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\"}");
        assertThatThrownBy(() -> JsonSchema.compile("{\"anyOf\":{}}")).isInstanceOf(CdbException.class)
                .hasMessageContaining("expected a schema array");
        assertThatThrownBy(() -> JsonSchema.compile("{\"const\":" + "[".repeat(80) + "]".repeat(80) + '}'))
                .isInstanceOf(CdbException.class)
                .hasMessage("invalid JSON schema [reason=literal nesting exceeds schema depth limit]");
    }

    /// A violation deeper than the first buffers is still named by its whole path.
    @Test
    void errorPathsGrowWithTheDocument() {
        String schemaText = "{\"type\":\"string\"}";
        String document = "1";
        for (int i = 0; i < 20; i++) {
            schemaText = "{\"items\":" + schemaText + '}';
            document = '[' + document + ']';
        }
        final JsonSchemaErrors found = new JsonSchemaErrors();
        final byte[] a = bytes(document);
        JsonSchema.compile(schemaText).errors(new Json(), a, 0, a.length, found);
        assertThat(found.text().toString()).contains("$" + "/0".repeat(20));
    }

    /// A document with more faults than the array takes is cut off at its limit, whichever rule finds them.
    @Test
    void errorsStopAtTheLimit() {
        final StringBuilder names = new StringBuilder();
        final StringBuilder repeated = new StringBuilder("{");
        for (int i = 0; i < JsonSchemaErrors.MAX + 10; i++) {
            names.append(i == 0 ? "" : ",").append("\"k").append(i).append('"');
            repeated.append(i == 0 ? "" : ",").append("\"k").append(i).append("\":1,\"k").append(i).append("\":2");
        }
        for (final String document : List.of("{}", repeated.append('}').toString())) {
            final JsonSchemaErrors found = new JsonSchemaErrors();
            final byte[] a = bytes(document);
            JsonSchema.compile("{\"required\":[" + names + "]}").errors(new Json(), a, 0, a.length, found);
            assertThat(found.text().toString().split("\"path\"", -1)).hasSize(JsonSchemaErrors.MAX + 1);
        }
    }
}
