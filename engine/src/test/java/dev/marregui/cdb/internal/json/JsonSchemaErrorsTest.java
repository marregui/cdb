package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `json_schema_errors`: every rule a document breaks, the first of them the one a write into a column with the
/// schema reports.
class JsonSchemaErrorsTest {

    private static final Pattern REFUSED = Pattern.compile("violation=(\\$[^ ]*): (.*)]", Pattern.DOTALL);

    @TempDir
    private Path root;
    private Cdb cdb;

    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// Entries come in the document's order, then the schema's; `anyOf`, `oneOf` and `not` are one entry, `allOf` is
    /// its parts; the path escapes a member's name as the refusal does.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', textBlock = """
            {"minimum":3}; 5; []
            {"minimum":3,"maximum":0}; 1; $ minimum,$ maximum
            {"type":"string","enum":["a"]}; 1; $ type,$ enum
            {"type":"integer","minimum":9}; 1.5; $ type,$ minimum
            {"items":{"minimum":3}}; [1,5,2]; $/0 minimum,$/2 minimum
            {"items":{"properties":{"rpm":{"minimum":0}}}}; [{"rpm":1},{"rpm":-1}]; $/1/rpm minimum
            {"maxItems":1,"items":false}; [1,2]; $/0 false schema,$ maxItems,$/1 false schema
            {"maxProperties":1,"properties":{"a":{"type":"null"}}}; {"b":1,"a":2,"c":3}; $ maxProperties,$/a type
            {"required":["z","y"],"additionalProperties":false}; {"a/b~c":1}; \
            $/a~1b~0c additionalProperties,$/y required,$/z required
            {"anyOf":[{"type":"string"},{"minimum":3}]}; 1; $ anyOf
            {"oneOf":[true,{"minimum":0}]}; 1; $ oneOf
            {"not":{"type":"number"}}; 1; $ not
            {"allOf":[{"minimum":3},{"items":true},{"const":7}]}; 1; $ minimum,$ const
            {"minLength":3}; "ab"; $ minLength
            {"maxLength":1}; "ab"; $ maxLength
            {"minLength":3,"maxLength":1}; "ab"; $ minLength,$ maxLength
            {"minItems":3,"maxItems":1}; [1,2]; $ maxItems,$ minItems
            {"minProperties":3,"maxProperties":1}; {"a":1,"b":2}; $ maxProperties,$ minProperties
            {"type":"object"}; {"a":1,"b":{"c":1,"c":2,"c":3},"a":2}; $/b/c duplicate key,$/a duplicate key
            {"required":["a","b"]}; {"a":1,"a":2}; $/a duplicate key,$/b required
            {"properties":{"a":{"maxLength":0}}}; {"a":"\\ud800"}; $ invalid JSON,$/a maxLength
            """)
    void everyBrokenRuleInOrder(final String schema, final String document, final String expected) {
        final List<String> found = errors(schema, document);
        assertThat(found).containsExactlyElementsOf("[]".equals(expected) ? List.of() : List.of(expected.split(",")));
        assertThat(found.isEmpty() ? null : found.getFirst()).isEqualTo(refusal(schema, document));
    }

    /// Random schemas and documents: the entries are the ones an enumeration written from the validation text finds,
    /// the first is the violation a write into a column with that schema reports, and none means the write is taken.
    @Test
    void theFirstEntryIsTheRefusalOfAWrite() {
        final long seed = Long.getLong("cdb.json.schema.seed", System.nanoTime());
        System.out.println("JsonSchemaErrorsTest seed=" + seed);
        final Random random = new Random(seed);
        int accepted = 0;
        int refused = 0;
        // each document is a commit: 60 columns with 40 documents each run in about ten seconds
        for (int s = 0; s < 60; s++) {
            final Object schema = JsonSchemaDifferentialTest.schemaObject(random, 0);
            final String schemaText = JsonSchemaDifferentialTest.write(schema, random);
            cdb.run("create table w (d json schema (" + schemaText + "))");
            for (int d = 0; d < 40; d++) {
                final Object document = JsonSchemaDifferentialTest.value(random, 0);
                final String text = spoilt(JsonSchemaDifferentialTest.write(document, random), random);
                final String as = "seed=" + seed + " schema=" + schemaText + " document=" + text;
                final List<String> found = errors(schemaText, text);
                final String violation = write(text);
                assertThat(found.isEmpty() ? null : found.getFirst()).as(as).isEqualTo(violation);
                if (!text.contains("\"dup\"") && !text.contains("\\ud800")) {
                    final List<String> expected = new ArrayList<>();
                    JsonSchemaDifferentialTest.broken(schema, document, "$", expected);
                    assertThat(found).as(as).containsExactlyInAnyOrderElementsOf(expected);
                }
                if (violation == null) {
                    accepted++;
                } else {
                    refused++;
                }
            }
            cdb.run("drop table w");
        }
        System.out.println("JsonSchemaErrorsTest accepted=" + accepted + " refused=" + refused);
        assertThat(accepted).isPositive();
        assertThat(refused).isPositive();
    }

    /// A document broken in more places than the limit gets the first ones, and the next document all of its own.
    @Test
    void atMostOneHundredEntries() {
        final String many = "[" + "1,".repeat(5_000) + "1]";
        final List<String> found = errors("{\"items\":{\"type\":\"string\"}}", many);
        assertThat(found).hasSize(JsonSchemaErrors.MAX).startsWith("$/0 type").endsWith("$/99 type");
        final StringBuilder names = new StringBuilder("{");
        for (int i = 0; i < 150; i++) {
            names.append("\"n").append(1000 + i).append("\":1,\"n").append(1000 + i).append("\":2,");
        }
        assertThat(errors("{}", names.append("\"z\":1}").toString())).hasSize(JsonSchemaErrors.MAX)
                .startsWith("$/n1000 duplicate key").endsWith("$/n1099 duplicate key");
        cdb.run("create table two (id long, d json)");
        cdb.run("insert into two values (1, " + many + "), (2, [\"a\", 1]), (3, []), (4, NULL)");
        final CdbResult result = cdb.run("select id, json_array_length(json_schema_errors(d,"
                + " '{\"items\":{\"type\":\"string\"}}')) from two order by id");
        assertThat(result.getLong(0, 1)).isEqualTo(JsonSchemaErrors.MAX);
        assertThat(result.getLong(1, 1)).isEqualTo(1L);
        assertThat(result.getLong(2, 1)).isZero();
        assertThat(result.isNull(3, 1)).isTrue();
    }

    /// Every entry has its whole path, so a long member name ends the entries before the hundredth: the first is there
    /// whole, and an answer is little longer than the document.
    @Test
    void aLongPathEndsTheEntriesSooner() {
        final String name = "n".repeat(1_000_000);
        final String element = "{\"additionalProperties\":{\"items\":{\"type\":\"string\"}}}";
        assertThat(errors(element, "{\"" + name + "\":[" + "1,".repeat(200) + "1]}"))
                .containsExactly("$/" + name + "/0 type");
        assertThat(errors("{}", "{\"" + name + "\":{\"a\":1,\"a\":2,\"b\":1,\"b\":2}}"))
                .containsExactly("$/" + name + "/a duplicate key");
        final String shorter = "n".repeat(1_000);
        assertThat(errors(element, "{\"" + shorter + "\":[" + "1,".repeat(200) + "1]}")).hasSizeBetween(15, 17);
    }

    /// The schema is a constant and is checked when the statement is planned, on an empty table too, with the error a
    /// declaration gives; a document that is no JSON is refused when its row is read.
    @Test
    void refusesBadArguments() {
        cdb.run("create table e (d json, v varchar)");
        for (final String schema : new String[] {"{\"$ref\":\"#\"}", "{\"minimum\":\"a\"}", "nope", "1",
                "{\"type\":\"object\",\"type\":\"array\"}"}) {
            String declared = null;
            try {
                JsonSchema.compile(schema);
            } catch (final CdbException e) {
                declared = e.getMessage();
            }
            assertThat(declared).as(schema).isNotNull();
            assertThatThrownBy(() -> cdb.run("explain select json_schema_errors(d, '" + schema + "') from e"))
                    .as(schema).isInstanceOf(CdbException.class).hasMessage(declared);
        }
        for (final String schema : new String[] {"v", "NULL", "d"}) {
            assertThatThrownBy(() -> cdb.run("select json_schema_errors(d, " + schema + ") from e")).as(schema)
                    .isInstanceOf(CdbException.class).hasMessageContaining("the schema must be a constant");
        }
        assertThatThrownBy(() -> cdb.run("select json_schema_errors(d) from e")).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> cdb.run("select json_schema_errors(1, '{}')")).isInstanceOf(CdbException.class);
        assertThat(cdb.run("select json_schema_errors(v, {\"type\":\"object\"}) from e").rowCount()).isZero();
        cdb.run("insert into e values (NULL, '{\"a\":')");
        assertThatThrownBy(() -> cdb.run("select json_schema_errors(v, '{}') from e"))
                .isInstanceOf(CdbException.class).hasMessageContaining("cannot check malformed JSON");
    }

    /// Failures counted by version and field: one row per entry, grouped by its path and rule.
    @Test
    void countsFailuresByField() {
        cdb.run("create table raw (version long, d json)");
        cdb.run("insert into raw values (1, {\"rpm\":-1}), (1, {\"rpm\":-2,\"t\":\"x\"}), (2, {\"rpm\":1}), (2, {})");
        final CdbResult result = cdb.run("""
                select version, e.value ->> 'path' as field, e.value ->> 'rule' as rule, count(*) as n
                from raw cross join json_each(json_schema_errors(d,
                    '{"properties":{"rpm":{"minimum":0},"t":{"type":"number"}},"required":["rpm"]}')) e
                group by version, field, rule order by version, field, rule
                """);
        final List<String> rows = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            rows.add(result.getLong(row, 0) + "|" + result.getText(row, 1) + "|" + result.getText(row, 2) + "|"
                    + result.getLong(row, 3));
        }
        assertThat(rows).containsExactly("1|$/rpm|minimum|2", "1|$/t|type|1", "2|$/rpm|required|1");
    }

    // about one document in eight gets a repeated name or an unpaired surrogate escape
    private static String spoilt(final String text, final Random random) {
        return switch (random.nextInt(16)) {
            case 0 -> "{\"dup\":" + text + ",\"a\":" + text + ",\"dup\":1}";
            case 1 -> "[" + text + ",{\"b\":\"\\ud800\"}]";
            default -> text;
        };
    }

    private List<String> errors(final String schema, final String document) {
        final CdbResult result = cdb.run("select e.value ->> 'path', e.value ->> 'rule' from json_each("
                + "json_schema_errors('" + document.replace("'", "''") + "', '" + schema.replace("'", "''") + "')) e");
        final List<String> found = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            found.add(result.getText(row, 0) + " " + result.getText(row, 1));
        }
        return found;
    }

    private String refusal(final String schema, final String document) {
        cdb.run("create table w (d json schema (" + schema + "))");
        try {
            return write(document);
        } finally {
            cdb.run("drop table w");
        }
    }

    // the path and the rule the refusal of a write names, or null when the write is taken
    private String write(final String document) {
        // the JSON value itself, whatever a text literal would make of it
        final byte[] utf8 = document.getBytes(StandardCharsets.UTF_8);
        assertThat(new Json().invalidAt(utf8, 0, utf8.length)).isEqualTo(Json.VALID);
        try {
            cdb.run("insert into w values ('" + document.replace("'", "''") + "')");
            return null;
        } catch (final CdbException e) {
            final Matcher refused = REFUSED.matcher(e.getMessage());
            assertThat(refused.find()).as(e.getMessage()).isTrue();
            return refused.group(1) + " " + rule(refused.group(2));
        }
    }

    private static String rule(final String reason) {
        return switch (reason) {
            case "rejected by the false schema" -> "false schema";
            case "duplicate key" -> reason;
            case "additional property" -> "additionalProperties";
            case "required property missing" -> "required";
            default -> reason.startsWith("invalid JSON") ? "invalid JSON"
                    : reason.startsWith("expected") ? "type" : reason.substring(reason.indexOf(' ') + 1);
        };
    }
}
