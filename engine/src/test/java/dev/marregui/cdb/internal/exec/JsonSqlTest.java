package dev.marregui.cdb.internal.exec;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.json.JsonNumber;
import dev.marregui.cdb.internal.json.JsonOperand;
import dev.marregui.cdb.internal.json.JsonPredicate;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.TextValues;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.SqlRows.columns;
import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// The JSON type end to end through SQL: its DDL and listings, the check of every write path (INSERT VALUES,
/// INSERT SELECT, UPDATE, the appender's string fields, casts), `json_extract`, `json_exists`, `->` and `->>` with
/// their precedence, NULLs, VARCHAR and SYMBOL arguments, comparing, grouping and sorting as text, a reopen, and the
/// frontear packet log's queries.
class JsonSqlTest {

    private static final String CREATE = "create table t (doc json, ts timestamp) timestamp(ts) partition by day";
    private static final String T1 = "'2026-11-21T10:00:00.000000Z'";
    private static final String T2 = "'2026-11-21T10:00:01.000000Z'";
    private static final String T3 = "'2026-11-21T10:00:02.000000Z'";
    private static final String T4 = "'2026-11-21T10:00:03.000000Z'";
    private static final String T5 = "'2026-11-21T10:00:04.000000Z'";
    private static final long T1_MICROS = 1_763_719_200_000_000L;
    // every value kind; escapes in a string; a number and an object written as no formatter would; a repeated name
    private static final String DOC = "{\"s\":\"a\\nb\\u00e9\\uD83D\\uDE00\\\"\",\"n\":1.50e3,\"t\":true,\"f\":false,"
            + "\"z\":null,\"o\":{\"x\": [1,  2]},\"a\":[10,\"y\"],\"k\":1,\"k\":2,\"q\\\"\":\"quoted\",\"e\":\"\"}";
    private static final String DECODED_S = "a\nbé" + new String(Character.toChars(0x1F600)) + '"';

    @TempDir
    private Path root;

    /// `json` is a column type of CREATE TABLE and ALTER TABLE ADD COLUMN: `table_columns` and the result name it
    /// `JSON`, and `SHOW CREATE TABLE` prints it.
    @Test
    void jsonIsAColumnType() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            assertThat(rows(cdb.run("select \"column\", type from table_columns('t')")))
                    .containsExactly("doc|JSON", "ts|TIMESTAMP");
            assertThat(rows(cdb.run("show create table t"))).containsExactly(
                    "CREATE TABLE 't' ( \n\tdoc JSON,\n\tts TIMESTAMP\n) timestamp(ts) PARTITION BY DAY;");
            cdb.run("alter table t add column extra json");
            assertThat(rows(cdb.run("select \"column\", type from table_columns('t')")))
                    .containsExactly("doc|JSON", "ts|TIMESTAMP", "extra|JSON");
            cdb.run("insert into t values ('{\"a\":1}', " + T1 + ", '[true]')");
            final CdbResult result = cdb.run("select doc, extra from t");
            assertThat(columns(result)).containsExactly("doc:JSON", "extra:JSON");
            assertThat(result.type(0).isText()).isTrue();
            assertThat(result.type(0).isVarchar()).isTrue();
            assertThat(rows(result)).containsExactly("{\"a\":1}|[true]");
            assertThatThrownBy(() -> cdb.run("insert into t values ('{\"a\":1}', " + T2 + ", '[true')"))
                    .isInstanceOf(CdbException.class);
            assertThat(count(cdb, "t")).isEqualTo(1);
        }
        assertThat(CdbType.JSON.isText()).isTrue();
        assertThat(CdbType.JSON.isVarchar()).isTrue();
    }

    /// Inline documents are typed SQL values and keep their original spelling through writes and lookups.
    @Test
    void inlineJsonValues() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table docs (id long, doc json schema ({\"type\":\"object\"}))");
            cdb.run("insert into docs values (1, {\"samples\":[{\"rpm\":1800.00}]}), (2, NULL)");
            cdb.run("update docs set doc = {\"samples\":[{\"rpm\":1900.00}]} where id = 1");
            assertThat(cdb.run("select doc from docs where id = 1").getText(0, 0))
                    .isEqualTo("{\"samples\":[{\"rpm\":1900.00}]}");
            final CdbResult literals = cdb.run("""
                    select {"a":[1,{"b":"x"}]} as obj, [true, null] as arr, JSON: null as jnull,
                           JSON: "a\\\"; $1" as str, JSON: -1.50e3 as num, JSON: false as flag, NULL as missing
                    """);
            assertThat(columns(literals)).containsExactly("obj:JSON", "arr:JSON", "jnull:JSON", "str:JSON",
                    "num:JSON", "flag:JSON", "missing:VARCHAR");
            assertThat(literals.getText(0, 2)).isEqualTo("null");
            assertThat(literals.getText(0, 3)).isEqualTo("\"a\\\"; $1\"");
            assertThat(literals.getText(0, 4)).isEqualTo("-1.50e3");
            assertThat(literals.isNull(0, 6)).isTrue();
            assertThat(rows(cdb.run("select json_any([{\"a\":[\"x\"]}], x => x.a[0] === 'x') as hit")))
                    .containsExactly("true");
            cdb.run("create table json (json long)");
            cdb.run("insert into json values (42)");
            final CdbResult identifiers = cdb.run("select json -1 as n, json \"a\\\", t.json \"n2\" from json \"t\"");
            assertThat(columns(identifiers)).containsExactly("n:LONG", "a\\:LONG", "n2:LONG");
            assertThat(rows(identifiers)).containsExactly("41|42|42");
            cdb.run("delete from json where json -1 != 41");
            assertThat(rows(cdb.run("select json from json"))).containsExactly("42");
            for (final String malformed : List.of("[1,]", "[{}] {}", "JSON: 01", "JSON: 1e", "JSON: 1L",
                    "JSON: \"a\\q\"", "JSON:", "JSON: [1", "[{\"x\":1}}]")) {
                assertThatThrownBy(() -> cdb.run("select " + malformed)).isInstanceOf(CdbException.class);
            }
        }
    }

    /// Builders keep JSON values typed; lookups and inspection distinguish missing values from JSON null.
    @Test
    void buildAndInspectJsonValues() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table input (label varchar, rpm long)");
            cdb.run("insert into input values ('a\"b', 1800), ('other', 1200)");
            final CdbResult docs = cdb.run("""
                    select json_object('label', label, 'samples', json_array(rpm, null, [true])) as doc
                    from input order by rpm desc
                    """);
            assertThat(columns(docs)).containsExactly("doc:JSON");
            assertThat(docs.getText(0, 0)).isEqualTo("{\"label\":\"a\\\"b\",\"samples\":[1800,null,[true]]}");
            assertThat(docs.getText(1, 0)).isEqualTo("{\"label\":\"other\",\"samples\":[1200,null,[true]]}");
            assertThat(rows(cdb.run("""
                    select json_type(json_extract_json({"a":null}, '$.a')),
                           json_type(json_extract_json({"a":null}, '$.missing')),
                           json_array_length('[[],{},1,null]'), json_array_length([]),
                           json_array_length(JSON: null), json_type('[1,]'), json_type('true trailing'),
                           json_type(JSON: "abc"), json_type(true::json), json_type(JSON: 1)
                    """))).containsExactly("null||4|0||||string|boolean|number");
            assertThat(rows(cdb.run("""
                    select json_any(json_extract_json({"samples":[{"rpm":1800}]}, '$.samples'), x => x.rpm >= 1700)
                    """))).containsExactly("true");
            assertThat(rows(cdb.run("select json_array(), json_object()"))).containsExactly("[]|{}");
            assertThat(rows(cdb.run("select json_array(NULL, true), json_array(false, NULL)")))
                    .containsExactly("[null,true]|[false,null]");
            assertThat(rows(cdb.run("select json_array('2026-06-01T10:00:00Z'::TIMESTAMP, false, 1.5)")))
                    .containsExactly("[\"2026-06-01T10:00:00.000000Z\",false,1.5]");
            assertThat(rows(cdb.run("select json_object('a', NULL, 'a', 1)"))).containsExactly("{\"a\":null,\"a\":1}");
            assertThat(cdb.run("select json_extract_json({\"a\":null}, '$.a')").type(0)).isEqualTo(CdbType.JSON);
            assertThatThrownBy(() -> cdb.run("select json_object('key')")).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("select json_object(NULL, 1)")).isInstanceOf(CdbException.class);
        }
    }

    /// Arrows one after another are one lookup and answer as each step on the value of the one before: members, array
    /// elements, repeated names, JSON null and missing values on the way, over JSON, VARCHAR and malformed text.
    @Test
    void arrowsInARowAnswerStepByStep() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table d (id long, doc json, txt varchar)");
            final List<String> docs = List.of("{\"a\":{\"b\":42}}", "{\"a\":{\"b\":\"x\\ny\"}}",
                    "{\"a\":[{\"b\":-7}]}",
                    "{\"a\":null}", "{\"a\":{\"b\":null}}", "{\"a\":5}", "{\"a\":{\"c\":1},\"a\":{\"b\":2}}", "[1]",
                    "{\"a.b\":{\"b\":3},\"a\":{\"b\":[4,{\"b\":5}]}}", "7");
            for (int i = 0; i < docs.size(); i++) {
                cdb.run("insert into d values (" + i + ", '" + docs.get(i) + "', '" + docs.get(i) + "')");
            }
            cdb.run("insert into d values (90, NULL, NULL), (91, NULL, '{\"a\":{\"b\":42}} x')");
            for (final String doc : List.of("doc", "txt")) {
                for (final String[] steps : new String[][] {{"'a'", "'b'"}, {"'a'", "0", "'b'"}, {"'a.b'", "'b'"},
                        {"'a'", "'b'", "1", "'b'"}, {"'a'", "-1"}}) {
                    String chain = doc;
                    String stepped = doc;
                    for (int s = 0; s < steps.length; s++) {
                        final String arrow = s + 1 < steps.length ? " -> " : " ->> ";
                        chain += arrow + steps[s];
                        // a cast to text and back is no arrow, so each lookup is alone
                        stepped = "cast(cast(" + stepped + " as varchar) as json)" + arrow + steps[s];
                    }
                    final String rows = " from d where id < 91 order by id";
                    assertThat(rows(cdb.run("select " + chain + rows))).as(chain)
                            .isEqualTo(rows(cdb.run("select " + stepped + rows)));
                }
            }
            assertThat(rows(cdb.run("select txt -> 'a' ->> 'b', txt -> 'a' from d where id = 91")))
                    .containsExactly("|");
            assertThat(rows(cdb.run("select id from d where cast(doc -> 'a' ->> 'b' as long) = 42")))
                    .containsExactly("0");
        }
    }

    /// A text read as a LONG straight from its bytes is the LONG its String gives: signs, zeros, group marks, a
    /// suffix, 18, 19 and 20 digits, and text that is no number.
    @Test
    void textReadsAsTheSameLongFromBytes() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table n (v varchar)");
            final List<String> texts = List.of("0", "-0", "007", "-42", "42L", "1_000", "", "-", "+5", " 5", "5 ",
                    "4.0",
                    "999999999999999999", "-999999999999999999", "1000000000000000000", "9223372036854775807",
                    "9223372036854775808", "12345678901234567890", "\u0661");
            for (final String text : texts) {
                cdb.run("insert into n values ('" + text + "')");
            }
            final CdbResult read = cdb.run("select cast(v as long) from n");
            for (int i = 0; i < texts.size(); i++) {
                final long expected = TextValues.toLong(texts.get(i), CdbType.LONG);
                assertThat(read.isNull(i, 0)).as(texts.get(i)).isEqualTo(expected == Vector.NULL_LONG);
                if (expected != Vector.NULL_LONG) {
                    assertThat(read.getLong(i, 0)).as(texts.get(i)).isEqualTo(expected);
                }
            }
        }
    }

    /// The edges of inline JSON and its functions: a JSON `coalesce` stays JSON inside a builder, an infinite double
    /// becomes JSON null, `JSON:` also takes a container, a table function prints a literal as SQL spells it, DISTINCT
    /// is refused outside an aggregate, and a lookup gives NULL for a text that is not one JSON text.
    @Test
    void jsonValueEdges() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select coalesce(NULL, {\"a\":1})").type(0)).isEqualTo(CdbType.JSON);
            assertThat(rows(cdb.run("select json_array(coalesce(NULL, {\"a\":1}), coalesce(NULL, 'x'))")))
                    .containsExactly("[{\"a\":1},\"x\"]");
            assertThat(rows(cdb.run("select json_array(1e308 * 10, -1e308 * 10, 1.0 / 0, 2.5)")))
                    .containsExactly("[null,null,null,2.5]");
            assertThat(rows(cdb.run("select json_object('inf', 1e308 * 10)"))).containsExactly("{\"inf\":null}");
            final CdbResult tagged = cdb.run("select JSON: {\"a\":1} as obj, JSON:[1, 2] as arr");
            assertThat(columns(tagged)).containsExactly("obj:JSON", "arr:JSON");
            assertThat(rows(tagged)).containsExactly("{\"a\":1}|[1, 2]");
            assertThatThrownBy(() -> cdb.run("select * from long_sequence(JSON: 2)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("count=JSON: 2]");
            assertThatThrownBy(() -> cdb.run("select json_array(distinct 1)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("DISTINCT");
            assertThatThrownBy(() -> cdb.run("select upper(distinct 'a')")).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("select sum(distinct x) over () from long_sequence(3)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("window");
            assertThat(rows(cdb.run("select count(distinct x) from long_sequence(3)"))).containsExactly("3");
            assertThat(rows(cdb.run("""
                    select json_extract('{"a":1', '$.a'), json_extract_json('{"a":1', '$.a'), '{"a":1' ->> 'a',
                           '{"a":1' -> 'a', json_exists('{"a":1', '$.a'), json_extract('{"a":1} x', '$.a'),
                           json_extract('{"a":1}', '$.a')
                    """))).containsExactly("||||false||1");
        }
    }

    /// Two JSON values meet by value in `=`, `!=`, IN, IN (subquery) and a join, as jsonb compares them: numbers by
    /// value, members in any order, a repeated name by its last value; a number never equals a string; a JSON value
    /// meeting a VARCHAR still compares as text, and ordering, grouping and DISTINCT stay textual.
    @Test
    void jsonEqualityIsByValue() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb.run("""
                    select JSON: 1 = JSON: 1.0, JSON: 1 = JSON: 1e0, JSON: 1 != JSON: 1.0, JSON: 0 = JSON: -0,
                           {"a":1,"b":[1,{"c":"x"}]} = {"b":[1.0,{"c":"\\u0078"}],"a":1e0},
                           {"a":2,"a":1} = {"a":1}, {"a":1} = {"a":1,"b":null}, [1,2] = [2,1], JSON: "1" = JSON: 1,
                           JSON: null = JSON: null, JSON: 1e99999999999 = JSON: 1e99999999999,
                           JSON: 1e123456789 = JSON: "1e123456789", [1e123456789] in (["1e123456789"])
                    """))).containsExactly("true|true|false|true|true|true|false|false|false|true|true|false|false");
            cdb.run("create table d (doc json, ts timestamp) timestamp(ts) partition by day");
            cdb.run("insert into d values ('{\"a\": 1}', " + T1 + "), ('{\"a\":1.0}', " + T2 + "), ('{\"a\":2}', "
                    + T3 + "), (NULL, " + T4 + ")");
            assertThat(cdb.run("select count() from d where doc = {\"a\":1}").getLong(0, 0)).isEqualTo(2);
            assertThat(cdb.run("select count() from d where doc != {\"a\":1}").getLong(0, 0)).isEqualTo(1);
            assertThat(cdb.run("select count() from d where doc in ({\"a\":2}, {\"a\":1e0})").getLong(0, 0))
                    .isEqualTo(3);
            assertThat(cdb.run("select count() from d where doc::varchar = '{\"a\":1.0}'").getLong(0, 0))
                    .isEqualTo(1);
            assertThat(cdb.run("select count() from d where doc = NULL").getLong(0, 0)).isZero();
            assertThat(cdb.run("select count() from d where doc is null").getLong(0, 0)).isEqualTo(1);
            cdb.run("create table e (key json, label varchar)");
            cdb.run("insert into e values ('{\"a\":1}', 'one'), ('{\"a\":3}', 'three')");
            assertThat(rows(cdb.run("select d.doc, e.label from d join e on d.doc = e.key order by d.ts")))
                    .containsExactly("{\"a\": 1}|one", "{\"a\":1.0}|one");
            assertThat(cdb.run("select count() from d where doc in (select key from e)").getLong(0, 0)).isEqualTo(2);
            assertThat(cdb.run("select count() from d where doc not in (select key from e)").getLong(0, 0))
                    .isEqualTo(1);
            assertThat(cdb.run("select distinct doc from d").rowCount()).isEqualTo(4);
        }
    }

    /// Whitespace around a root number cannot let it bypass a schema minimum.
    @Test
    void trailingWhitespaceNumberBelowMinimumIsRefused() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (doc json schema ({\"type\":\"integer\",\"minimum\":10}))");
            assertThatThrownBy(() -> cdb.run("insert into t values ('5 ')")).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("insert into t values (' 5\n')")).isInstanceOf(CdbException.class);
            assertThat(cdb.run("select doc from t").rowCount()).isZero();
        }
    }

    /// A valid number under the maximum keeps its whitespace when stored.
    @Test
    void trailingWhitespaceNumberWithinMaximumIsAccepted() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (doc json schema ({\"type\":\"integer\",\"maximum\":60}))");
            cdb.run("insert into t values ('50'), (' 50 ')");
            assertThat(rows(cdb.run("select doc from t"))).containsExactly("50", " 50 ");
        }
    }

    /// String lengths count code points inside the value, with surrounding whitespace retained on disk.
    @Test
    void trailingWhitespaceStringWithinMaxLengthIsAccepted() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (doc json schema ({\"type\":\"string\",\"maxLength\":2}))");
            cdb.run("insert into t values ('\"ab\"'), (' \"ab\"\t')");
            assertThat(rows(cdb.run("select doc from t"))).containsExactly("\"ab\"", " \"ab\"\t");
        }
    }

    /// DOUBLE PRECISION has the same meaning in a column declaration and a cast.
    @Test
    void doublePrecisionWorksInColumnDeclarations() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (d DOUBLE PRECISION)");
            cdb.run("INSERT INTO t VALUES (CAST(2.5 AS DOUBLE PRECISION))");
            final CdbResult result = cdb.run("SELECT d FROM t");
            assertThat(result.type(0)).isEqualTo(CdbType.DOUBLE);
            assertThat(result.getDouble(0, 0)).isEqualTo(2.5);
        }
    }

    /// Text writes refuse a Java lone surrogate before UTF-8 encoding can replace it.
    @ParameterizedTest
    @ValueSource(strings = {"json", "json schema ({})", "varchar", "symbol"})
    void textWritesRejectUnpairedUtf16(final String type) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table probe (doc " + type + ")");
            final String quote = type.startsWith("json") ? "\"" : "";
            for (final int prefix : new int[] {0, 9, 17, 33}) {
                final String value = quote + "a".repeat(prefix) + (char) 0xd800 + quote;
                assertThatThrownBy(() -> cdb.run("insert into probe values ('" + value + "')"))
                        .isInstanceOf(CdbException.class).hasMessageContaining("unpaired surrogate");
            }
            assertThat(cdb.run("select doc from probe").rowCount()).isZero();
            final String valid = quote + "a?😀" + quote;
            cdb.run("insert into probe values ('" + valid + "')");
            assertThat(cdb.run("select doc from probe").getText(0, 0)).isEqualTo(valid);
        }
    }

    /// An actual JSON escape remains part of the stored bytes in a plain column.
    @Test
    void plainJsonKeepsAnEscapedLoneSurrogate() {
        try (final Cdb cdb = Cdb.open(root)) {
            final String value = "\"\\ud800\"";
            cdb.run("create table probe (doc json)");
            cdb.run("insert into probe values ('" + value + "')");
            assertThat(cdb.run("select doc from probe").getText(0, 0)).isEqualTo(value);
        }
    }

    /// A declaration keeps its schema and original JSON across reopen, with SQL NULL distinct from JSON null.
    @Test
    void declaredSchemaSurvivesReopen() {
        final String schema = """
                {"type":"object","required":["device"],"properties":{
                    "device":{"type":"string","default":"unknown"},
                    "rpm":{"type":"number","minimum":9007199254740993}
                }}""";
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table events (ts timestamp designated partition by day, payload json schema ("
                    + schema + "))");
            cdb.run("insert into events values (" + T1 + ", ' {\"device\":\"A\",\"rpm\":9007199254740993} ')");
            cdb.run("insert into events values (" + T2 + ", null)");
            assertThatThrownBy(() -> cdb.run("insert into events values (" + T3 + ", 'null')"))
                    .isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("insert into events values (" + T3 + ", '{}')"))
                    .isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("insert into events values (" + T3
                    + ", '{\"device\":\"A\",\"rpm\":9007199254740992.9}')")).isInstanceOf(CdbException.class);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult payloads = cdb.run("select payload from events");
            assertThat(payloads.getText(0, 0)).isEqualTo(" {\"device\":\"A\",\"rpm\":9007199254740993} ");
            assertThat(payloads.isNull(1, 0)).isTrue();
            final String definition = cdb.run("show create table events").getText(0, 0);
            cdb.run(definition.replace("'events'", "schema_copy"));
            assertThatThrownBy(() -> cdb.run("insert into schema_copy values (" + T1 + ", '{}')"))
                    .isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("insert into events values (" + T3 + ", 'false')"))
                    .isInstanceOf(CdbException.class);
        }
    }

    /// SHOW CREATE can be run verbatim against a fresh store and retains a pending schema.
    @Test
    void showCreateRoundTripsPendingSchema() {
        final String show = "show create table t";
        try (final Cdb source = Cdb.open(root.resolve("source"));
             final Cdb copy = Cdb.open(root.resolve("copy"))) {
            source.run(CREATE);
            source.run("alter table t alter column doc set schema ({\"type\":\"integer\"}) for new writes");
            final String definition = source.run(show).getText(0, 0);
            assertThat(definition).contains("FOR NEW WRITES");
            copy.run(definition);
            assertThat(copy.run(show).getText(0, 0)).isEqualTo(definition);
            assertThatThrownBy(() -> copy.run("insert into t values ('{}', " + T1 + ")"))
                    .isInstanceOf(CdbException.class);
        }
    }

    /// Idempotent ADD compares schema values structurally and retains the original declaration and pending state.
    @Test
    void addIfNotExistsComparesSchemaValues() {
        final String original = "{\"const\":{\"n\":1,\"values\":[\"é\",null]}}";
        final String equivalent = "{ \"const\": {\"values\":[\"\\u00e9\",null],\"n\":1.0} }";
        final String different = "{\"const\":{\"n\":1,\"values\":[null,\"é\"]}}";
        final String add = "alter table t add column if not exists doc json schema (";
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (doc json schema (" + original + ") for new writes)");
            final String before = cdb.run("show create table t").getText(0, 0);
            cdb.run(add + equivalent + ") for new writes");
            assertThatThrownBy(() -> cdb.run(add + different + ") for new writes"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("schema mismatch");
            assertThatThrownBy(() -> cdb.run(add + equivalent + ")"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("schema mismatch");
            assertThat(cdb.run("show create table t").getText(0, 0)).isEqualTo(before);
        }
    }

    /// Definition comparison extends to annotations nested beyond the schema assertion depth limit, and an equal one
    /// leaves the table's definition as it was.
    @Test
    void addIfNotExistsComparesDeepDefaults() {
        final String open = "{\"default\":" + "[".repeat(80);
        final String close = "]".repeat(80) + '}';
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (doc json schema (" + open + "1" + close + "))");
            final String before = cdb.run("show create table t").getText(0, 0);
            cdb.run("alter table t add column if not exists doc json schema (" + open + "1.0" + close + ")");
            assertThat(cdb.run("show create table t").getText(0, 0)).isEqualTo(before);
        }
    }

    /// Numeric parser errors keep their source position and the failure from parsing the number.
    @Test
    void numericParserErrorsKeepTheirCause() {
        final String number = "99999999999999999999";
        final String index = "select json_any('[0]', x => x[" + number + "] === 1)";
        final String literal = "select " + number;
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String sql : List.of(index, literal)) {
                assertThatThrownBy(() -> cdb.run(sql)).isInstanceOfSatisfying(CdbException.class, failure -> {
                    assertThat(failure.position()).isEqualTo(sql.indexOf(number));
                    assertThat(failure.getCause()).isInstanceOf(NumberFormatException.class);
                });
            }
        }
    }

    /// A rejected attachment leaves the old definition active. A repaired table accepts the schema and rejects
    /// invalid updates and multi-row inserts. Dropping the schema allows any JSON value again.
    @Test
    void schemaChangeChecksHistoryAtomically() {
        final String change = "alter table t alter column doc set schema ({\"type\":\"integer\"})";
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('[]', " + T1 + ")");
            assertThatThrownBy(() -> cdb.run(change)).isInstanceOf(CdbException.class);
            cdb.run("insert into t values ('true', " + T2 + ")");
            cdb.run("update t set doc = '3'");
            cdb.run(change);
            assertThatThrownBy(() -> cdb.run("update t set doc = '0.5'")).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("insert into t values ('7', " + T3 + "), ('{}', " + T4 + ")"))
                    .isInstanceOf(CdbException.class);
            assertThat(rows(cdb.run("select doc from t"))).containsExactly("3", "3");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("insert into t values ('{}', " + T3 + ")"))
                    .isInstanceOf(CdbException.class);
            cdb.run("alter table t alter column doc drop schema");
            cdb.run("insert into t values ('{}', " + T3 + ")");
            assertThat(rows(cdb.run("select doc from t"))).containsExactly("3", "3", "{}");
        }
    }

    /// A staged schema checks new values and permits slow repairs, including a reopen before validation.
    @Test
    void stagedSchemaAllowsIncrementalRepair() {
        final String validate = "alter table t alter column doc validate schema";
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('[]', " + T1 + "), ('{}', " + T2 + "), ('4', " + T3 + ")");
            cdb.run("alter table t alter column doc set schema ({\"type\":\"integer\"}) for new writes");
            assertThatThrownBy(() -> cdb.run(validate)).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("insert into t values ('true', " + T4 + ")"))
                    .isInstanceOf(CdbException.class);
            cdb.run("update t set doc = '3' where ts = " + T1);
            assertThat(rows(cdb.run("select doc from t"))).containsExactly("3", "{}", "4");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run(validate)).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("update t set doc = '[]' where ts = " + T3))
                    .isInstanceOf(CdbException.class);
            cdb.run("delete from t where ts = " + T2);
            cdb.run(validate);
            assertThat(rows(cdb.run("select doc from t"))).containsExactly("3", "4");
        }
    }

    /// Schema changes distinguish a missing column from an existing column of another type.
    @Test
    void schemaChangeReportsMissingColumn() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            assertThatThrownBy(() -> cdb.run("alter table t alter column nope set schema ({})"))
                    .isInstanceOf(CdbException.class).hasMessage("cannot find column [table=t, column=nope]");
            assertThatThrownBy(() -> cdb.run("alter table t alter column ts set schema ({})"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("column other than JSON");
        }
    }

    /// Adding an existing JSON column with a schema only succeeds when that declaration is already in force.
    @Test
    void addIfNotExistsChecksDeclaredSchema() {
        try (final Cdb cdb = Cdb.open(root)) {
            final String add = "alter table t add column if not exists doc json schema ({\"type\":\"integer\"})";
            cdb.run(CREATE);
            assertThatThrownBy(() -> cdb.run(add)).isInstanceOf(CdbException.class);
            cdb.run("alter table t alter column doc set schema ({\"type\":\"number\"})");
            assertThatThrownBy(() -> cdb.run(add)).isInstanceOf(CdbException.class);
            cdb.run("alter table t alter column doc set schema ({\"type\":\"integer\"}) for new writes");
            assertThatThrownBy(() -> cdb.run(add)).isInstanceOf(CdbException.class);
            cdb.run("alter table t alter column doc validate schema");
            assertThat(cdb.run(add).updateCount()).isZero();
        }
    }

    /// Array lambdas use typed predicates and preserve the distinction between absent paths and explicit JSON null.
    @Test
    void arrayLambdasCompareJsonValues() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult result = cdb.run("""
                    select json_any('[{"rpm":9007199254740992.9},{"rpm":9007199254740993}]',
                                    s => s.rpm >= 9007199254740993) a,
                           json_all('[{"rpm":9007199254740992.9},{"rpm":9007199254740993}]',
                                    s => s.rpm >= 9007199254740993) b,
                           json_any('[{},{"rpm":null}]', s => s?.rpm === null) c,
                           json_all('[{},{"rpm":null}]', s => s?.rpm === null) d,
                           json_any('[{"rpm":"1700"}]', s => s.rpm >= 1700) e,
                           json_any('[{"craft":["run"]}]', s => s.craft[0] === 'run') f,
                           json_any('[{"rpm":0},{"rpm":2000,"ok":true}]',
                                    s => s.rpm < 0 || (s.rpm >= 1700 && !(s.ok === false))) g,
                           json_any('[]', n => n > 0) h,
                           json_all('[]', n => n > 0) i,
                           json_all(null, n => n > 0) j,
                           json_all('[1,]', n => n > 0) k,
                           json_any('[{}]', n => !(n?.x > 0)) l
                    """);
            assertThat(rows(result))
                    .containsExactly("true|false|true|false|false|true|true|false|true|false|false|false");
            assertThat(cdb.run("select json_any('[{}]', s => s.rpm >= 1700)").getBoolean(0, 0)).isFalse();
            assertThatThrownBy(() -> cdb.run("select json_any('[{}]', s => s.engine.rpm >= 1700)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("lambda path [step=engine]");
            assertThatThrownBy(() -> cdb.run("select json_any('[1]', n => m > 0)"))
                    .isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("select json_any(7, n => n > 0)")).isInstanceOf(CdbException.class);
        }
    }

    /// Unary negation binds before comparisons, and parentheses still permit negating a whole predicate.
    @Test
    void arrayLambdaNegationBindsBeforeComparison() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult result = cdb.run("""
                    select json_any('[{"a":0}]', x => !x.a === true) a,
                           json_any('[{"a":0}]', x => !(x.a === 1)) b,
                           json_any('[{"a":0}]', x => (!x.a) === true) c,
                           json_any('[{"a":1}]', x => !!x.a === true) d,
                           json_any('[{}]', x => !x?.a === true) e,
                           json_all('[null,false,-0,""]', x => !x) f,
                           json_any('[[],{},"a",2,true]', x => !x) g
                    """);
            assertThat(rows(result)).containsExactly("true|true|true|true|false|true|false");
        }
    }

    /// Negating a path cannot silently turn a numeric comparison into a comparison with a BOOLEAN.
    @ParameterizedTest
    @ValueSource(strings = {"< 1", "<= 1", "> 1", ">= 1", "=== 1", "!== 'true'", "= null", "!= 1"})
    void arrayLambdaRefusesAmbiguousNegation(final String comparison) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("select json_any('[{\"a\":0}]', x => !x.a " + comparison + ")"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("use !(...) to negate a comparison");
            assertThat(cdb.run("select json_any('[{\"a\":0}]', x => !(x.a >= 1))").getBoolean(0, 0)).isTrue();
        }
    }

    /// The quantifier runs on stored JSON reached through -> and can filter a table.
    @Test
    void arrayLambdasFilterStoredJson() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('{\"s\":[{\"rpm\":1700}]}', " + T1
                    + "), ('{\"s\":[{\"rpm\":0}]}', " + T2 + "), ('{}', " + T3 + ")");
            assertThat(rows(cdb.run("select doc from t where json_any(doc -> 's', s => s?.rpm >= 1700)")))
                    .containsExactly("{\"s\":[{\"rpm\":1700}]}");
        }
    }

    /// Predicate payloads reach the quantifier before the generic VARCHAR constant path can interpret them.
    @Test
    void predicateKernelDoesNotReadThePayloadTypeTag() {
        final JsonPredicate predicate = JsonPredicate.comparison(JsonOperand.path(0, List.of()),
                JsonPredicate.Operator.EQ, JsonOperand.literal("on"));
        final String[] documents = {"[\"off\",\"on\"]", "[\"on\"]", "[]", "null", "[", null};
        final boolean[] any = {true, true, false, false, false, false};
        final boolean[] all = {false, true, true, false, false, false};
        final Vector input = Vector.of(CdbType.VARCHAR, documents.length);
        for (int i = 0; i < documents.length; i++) {
            input.setText(i, documents[i]);
        }
        final Page page = new Page(new Vector[] {input}, documents.length);
        for (final CdbType tag : List.of(CdbType.VARCHAR, CdbType.LONG)) {
            assertQuantifier("json_any", predicate, tag, page, any);
            assertQuantifier("json_all", predicate, tag, page, all);
        }
    }

    /// Both quantifiers evaluate numeric arrays without allocating per page, row or element after warm-up.
    @Test
    void numericArrayQuantifiersAllocateNothingAfterWarmup() {
        final ThreadMXBean memory = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        assumeTrue(memory != null && memory.isThreadAllocatedMemoryEnabled());
        final JsonPredicate predicate = JsonPredicate.comparison(JsonOperand.path(0, List.of()),
                JsonPredicate.Operator.GE, JsonOperand.literal(JsonNumber.parse("2.5")));
        final List<Bound> args = List.of(new Bound.Column(0, CdbType.JSON),
                new Bound.Constant(predicate, CdbType.VARCHAR));
        final VectorFn any = Functions.compile(new Bound.Call("json_any", args, CdbType.BOOLEAN), T1_MICROS);
        final VectorFn all = Functions.compile(new Bound.Call("json_all", args, CdbType.BOOLEAN), T1_MICROS);
        final Vector input = Vector.of(CdbType.JSON, Page.CAPACITY);
        final String[] documents = {"[0,2,2.50]", "[2.500,3e0,4]", "[0,1e0,2]"};
        final int completeGroups = Page.CAPACITY - Page.CAPACITY % documents.length;
        for (int i = 0; i < completeGroups; i++) {
            input.setText(i, documents[i % documents.length]);
        }
        final Page page = new Page(new Vector[] {input}, completeGroups);
        final int passes = 200;
        final int expected = passes * page.size;
        assertThat(countNumericMatches(any, all, page, passes)).isEqualTo(expected);

        // the compiled code may arrive during any round, on a busy machine a late one, and that round allocates some
        // 34 kB once; an allocation per page, row or element shows in every round
        long allocated = Long.MAX_VALUE;
        for (int round = 0; round < 20 && allocated != 0L; round++) {
            final long before = memory.getCurrentThreadAllocatedBytes();
            final int matches = countNumericMatches(any, all, page, passes);
            allocated = memory.getCurrentThreadAllocatedBytes() - before;
            assertThat(matches).isEqualTo(expected);
        }
        assertThat(allocated).as("bytes over %s rows for each quantifier", expected).isZero();
    }

    private static int countNumericMatches(final VectorFn any, final VectorFn all, final Page page, final int passes) {
        int matches = 0;
        for (int p = 0; p < passes; p++) {
            final Vector some = any.eval(page);
            final Vector every = all.eval(page);
            for (int i = 0; i < page.size; i++) {
                matches += (some.getBoolean(i) ? 1 : 0) + (every.getBoolean(i) ? 1 : 0);
            }
        }
        return matches;
    }

    private static void assertQuantifier(
            final String function,
            final JsonPredicate predicate,
            final CdbType tag,
            final Page page,
            final boolean[] expected
    ) {
        final Bound.Call call = new Bound.Call(function,
                List.of(new Bound.Column(0, CdbType.VARCHAR), new Bound.Constant(predicate, tag)), CdbType.BOOLEAN);
        final Vector result = Functions.compile(call, T1_MICROS).eval(page);
        for (int i = 0; i < expected.length; i++) {
            assertThat(result.getBoolean(i)).as("%s, predicate tag %s, row %d", function, tag, i)
                    .isEqualTo(expected[i]);
        }
    }

    /// INSERT VALUES takes any one JSON text, the whitespace around it kept, and NULL; the text is read back as
    /// written.
    @Test
    void insertValuesTakesEveryJsonText() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            final List<String> texts = List.of("{\"a\":1}", "[1,2]", "\"s\"", "12.5", "-0", "true", "false", "null",
                    " {\"w\" : 1} ", "{}", "[]", DOC);
            for (int i = 0; i < texts.size(); i++) {
                cdb.run("insert into t values ('" + texts.get(i) + "', " + (T1_MICROS + i) + ")");
            }
            cdb.run("insert into t values (null, " + T1 + ")");
            final CdbResult result = cdb.run("select doc from t where doc is not null");
            for (int i = 0; i < texts.size(); i++) {
                assertThat(result.getText(i, 0)).isEqualTo(texts.get(i));
            }
            assertThat(count(cdb, "t")).isEqualTo(texts.size() + 1);
            assertThat(cdb.run("select doc from t where doc is null").rowCount()).isEqualTo(1);
        }
    }

    /// INSERT VALUES of a text that is not one JSON text is refused with a `CdbException`, and none of the
    /// statement's rows is written, the valid ones before and after it included.
    @ParameterizedTest
    @ValueSource(strings = {"{", "", "   ", "01", "[1,]", "{\"a\" 1}", "tru", "abc", "{\"a\":1} x", "\"open",
            "{\"a\":1}{\"b\":2}", "\\\"s\\\""})
    void insertValuesRefusesAnInvalidText(final String text) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            assertThatThrownBy(() -> cdb.run("insert into t values ('{\"a\":1}', " + T1 + "), ('" + text + "', "
                    + T2 + "), ('[2]', " + T3 + ")")).isInstanceOf(CdbException.class);
            assertThat(count(cdb, "t")).isZero();
        }
    }

    /// INSERT SELECT checks every row it writes: one invalid text among valid ones refuses the statement and writes
    /// none of them; the valid rows alone are written.
    @Test
    void insertSelectChecksEveryRow() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("create table src (s varchar, ts timestamp) timestamp(ts) partition by day");
            cdb.run("insert into src values ('{\"a\":1}', " + T1 + "), ('bad', " + T2 + "), ('[3]', " + T3 + "),"
                    + " (null, " + T4 + ")");
            assertThatThrownBy(() -> cdb.run("insert into t select s, ts from src"))
                    .isInstanceOf(CdbException.class);
            assertThat(count(cdb, "t")).isZero();
            assertThat(cdb.run("insert into t select s, ts from src where s != 'bad' or s is null").updateCount())
                    .isEqualTo(3);
            assertThat(rows(cdb.run("select doc from t"))).containsExactly("{\"a\":1}", "[3]", "");
        }
    }

    /// UPDATE checks the new texts: one invalid text, on any row, refuses the statement and changes no row; a valid
    /// text and NULL are set.
    @Test
    void updateChecksTheNewTexts() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table u (doc json, raw varchar, ts timestamp) timestamp(ts) partition by day");
            cdb.run("insert into u values ('{\"a\":1}', '[1]', " + T1 + "), ('{\"a\":2}', '[2', " + T2 + ")");
            assertThatThrownBy(() -> cdb.run("update u set doc = '{\"a\":'")).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("update u set doc = raw")).isInstanceOf(CdbException.class);
            assertThat(rows(cdb.run("select doc from u"))).containsExactly("{\"a\":1}", "{\"a\":2}");
            cdb.run("update u set doc = raw where raw = '[1]'");
            cdb.run("update u set doc = null where raw = '[2'");
            assertThat(rows(cdb.run("select doc from u"))).containsExactly("[1]", "");
            cdb.run("update u set doc = '{\"b\": [true]}'");
            assertThat(rows(cdb.run("select doc from u"))).containsExactly("{\"b\": [true]}", "{\"b\": [true]}");
        }
    }

    /// The appender's string field into an existing JSON column is checked: an invalid text refuses that row with a
    /// `CdbException`, and the rows around it are written.
    @Test
    void appenderChecksStringFieldsIntoJson() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table a (doc json, timestamp timestamp) timestamp(timestamp) partition by day");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("a").stringColumn("doc", "{\"n\":1}").at(T1_MICROS);
                assertThatThrownBy(() -> appender.table("a").stringColumn("doc", "{\"n\":").at(T1_MICROS + 1L))
                        .isInstanceOf(CdbException.class);
                appender.table("a").stringColumn("doc", " [2] ").at(T1_MICROS + 2L);
                appender.flush();
            }
            assertThat(rows(cdb.run("select doc from a"))).containsExactly("{\"n\":1}", " [2] ");
            assertThat(rows(cdb.run("select \"column\", type from table_columns('a')")))
                    .containsExactly("doc|JSON", "timestamp|TIMESTAMP");
        }
    }

    /// `cast(x as json)` and `x::json` check the text and give a JSON value; JSON cast to VARCHAR keeps the text;
    /// NULL casts to NULL.
    @Test
    void castToJsonChecksTheText() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult cast = cdb.run("select cast('{\"a\": 1}' as json) c, '[1,2]'::json d,"
                    + " cast(null as json) n");
            assertThat(columns(cast)).containsExactly("c:JSON", "d:JSON", "n:JSON");
            assertThat(cast.getText(0, 0)).isEqualTo("{\"a\": 1}");
            assertThat(cast.getText(0, 1)).isEqualTo("[1,2]");
            assertThat(cast.isNull(0, 2)).isTrue();
            assertThatThrownBy(() -> cdb.run("select cast('{' as json)")).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("select 'x'::json")).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("select cast('' as json)")).isInstanceOf(CdbException.class);

            cdb.run(CREATE);
            cdb.run("insert into t values ('{\"a\":  [1]}', " + T1 + ")");
            final CdbResult back = cdb.run("select cast(doc as varchar) v, doc::varchar w from t");
            assertThat(columns(back)).containsExactly("v:VARCHAR", "w:VARCHAR");
            assertThat(rows(back)).containsExactly("{\"a\":  [1]}|{\"a\":  [1]}");

            cdb.run("create table src (s varchar, ts timestamp) timestamp(ts) partition by day");
            cdb.run("insert into src values ('[1]', " + T1 + "), ('[1', " + T2 + ")");
            assertThatThrownBy(() -> cdb.run("select cast(s as json) from src")).isInstanceOf(CdbException.class);
            assertThat(rows(cdb.run("select s::json from src where s = '[1]'"))).containsExactly("[1]");
        }
    }

    /// `json_extract` gives a string's decoded contents and any other value's text exactly as in the document; JSON
    /// `null` and a missing path give NULL; an object member is the first of its name; every path form works.
    @Test
    void jsonExtractGivesDecodedStringsAndRawText() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('" + DOC + "', " + T1 + ")");
            final CdbResult r = cdb.run("select json_extract(doc, '$.s') s, json_extract(doc, '$.n') n,"
                    + " json_extract(doc, '$.t') t, json_extract(doc, '$.f') f, json_extract(doc, '$.z') z,"
                    + " json_extract(doc, '$.o') o, json_extract(doc, '$.o.x[1]') x1, json_extract(doc, '$.a[1]') a1,"
                    + " json_extract(doc, '$.k') k, json_extract(doc, '$[\"q\\\"\"]') q,"
                    + " json_extract(doc, '$.missing') m, json_extract(doc, '.n') bare, json_extract(doc, '$') whole,"
                    + " json_extract(doc, '$.a[2]') past, json_extract(doc, '$.e') e from t");
            assertThat(r.type(0)).isEqualTo(CdbType.VARCHAR);
            assertThat(r.getText(0, 0)).isEqualTo(DECODED_S);
            assertThat(r.getText(0, 1)).isEqualTo("1.50e3");
            assertThat(r.getText(0, 2)).isEqualTo("true");
            assertThat(r.getText(0, 3)).isEqualTo("false");
            assertThat(r.isNull(0, 4)).isTrue();
            assertThat(r.getText(0, 5)).isEqualTo("{\"x\": [1,  2]}");
            assertThat(r.getText(0, 6)).isEqualTo("2");
            assertThat(r.getText(0, 7)).isEqualTo("y");
            assertThat(r.getText(0, 8)).isEqualTo("1");
            assertThat(r.getText(0, 9)).isEqualTo("quoted");
            assertThat(r.isNull(0, 10)).isTrue();
            assertThat(r.getText(0, 11)).isEqualTo("1.50e3");
            assertThat(r.getText(0, 12)).isEqualTo(DOC);
            assertThat(r.isNull(0, 13)).isTrue();
            assertThat(r.isNull(0, 14)).isFalse();
            assertThat(r.getText(0, 14)).isEmpty();
        }
    }

    /// `json_extract` of a NULL input, or of input that is not JSON where the path leads, is NULL.
    @Test
    void jsonExtractOfNullOrBrokenInputIsNull() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult r = cdb.run("select json_extract(cast(null as varchar), '$.a') n,"
                    + " json_extract('not json', '$') w, json_extract('{\"x\":tru,\"a\":1}', '$.a') b,"
                    + " json_extract('{\"a\":\"open', '$.a') o, json_extract('[1,', '$[1]') c from long_sequence(1)");
            for (int c = 0; c < r.columnCount(); c++) {
                assertThat(r.isNull(0, c)).as(r.columnName(c)).isTrue();
            }
        }
    }

    /// `json_extract` and `json_exists` read VARCHAR and SYMBOL columns as JSON texts.
    @Test
    void jsonFunctionsTakeVarcharAndSymbol() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table v (sym symbol, txt varchar, ts timestamp) timestamp(ts) partition by day");
            cdb.run("insert into v values ('{\"a\":\"s1\"}', '{\"a\":[7]}', " + T1 + "),"
                    + " ('nope', '{\"b\":1}', " + T2 + ")");
            assertThat(rows(cdb.run("select json_extract(sym, '$.a'), json_extract(txt, '$.a[0]'),"
                    + " json_exists(sym, '$.a'), json_exists(txt, '$.b') from v")))
                    .containsExactly("s1|7|true|false", "||false|true");
            assertThat(rows(cdb.run("select sym ->> 'a', txt -> 'a' from v"))).containsExactly("s1|[7]", "|");
        }
    }

    /// A path that is not a constant, or does not parse, is refused with a `CdbException`.
    @Test
    void jsonExtractRefusesABadOrVaryingPath() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table p (doc json, path varchar, ts timestamp) timestamp(ts) partition by day");
            cdb.run("insert into p values ('{\"a\":1}', '$.a', " + T1 + ")");
            assertThatThrownBy(() -> cdb.run("select json_extract(doc, path) from p"))
                    .isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("select json_exists(doc, path) from p"))
                    .isInstanceOf(CdbException.class);
            for (final String bad : List.of("$[", "a", "$..a", "$[x]", "$[\"a\"")) {
                assertThatThrownBy(() -> cdb.run("select json_extract(doc, '" + bad + "') from p")).as(bad)
                        .isInstanceOf(CdbException.class);
                assertThatThrownBy(() -> cdb.run("select json_exists(doc, '" + bad + "') from p")).as(bad)
                        .isInstanceOf(CdbException.class);
            }
        }
    }

    /// `json_exists` is true when the path names a value, JSON `null` included, and false for a missing path, a NULL
    /// input or input that is not JSON.
    @Test
    void jsonExistsTellsWhetherAPathNamesAValue() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('" + DOC + "', " + T1 + "), (null, " + T2 + ")");
            final CdbResult r = cdb.run("select json_exists(doc, '$.z') z, json_exists(doc, '$.a[1]') a1,"
                    + " json_exists(doc, '$.missing') m, json_exists(doc, '$.a[2]') past, json_exists(doc, '$') whole"
                    + " from t");
            assertThat(r.type(0)).isEqualTo(CdbType.BOOLEAN);
            assertThat(rows(r)).containsExactly("true|true|false|false|true", "false|false|false|false|false");
            assertThat(cdb.run("select json_exists('not json', '$') from long_sequence(1)").getBoolean(0, 0))
                    .isFalse();
            assertThat(cdb.run("select json_exists('[1, oops', '$[1]') from long_sequence(1)").getBoolean(0, 0))
                    .isFalse();
        }
    }

    /// `a -> k` gives the value's JSON text, typed JSON: a string keeps its quotes and escapes, JSON `null` is the
    /// text `null`; a string key names a member, an integer key an element, a negative or missing one nothing.
    @Test
    void arrowGivesTheValuesJsonText() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('" + DOC + "', " + T1 + ")");
            final CdbResult r = cdb.run("select doc -> 's' s, doc -> 'z' z, doc -> 'o' o, doc -> 'a' -> 1 a1,"
                    + " doc -> 'a' -> 5 a5, doc -> 'a' -> -1 neg, doc -> 'missing' m, doc -> 'n' n, doc -> 'k' k,"
                    + " doc -> 0 idx from t");
            assertThat(r.type(0)).isEqualTo(CdbType.JSON);
            assertThat(r.type(3)).isEqualTo(CdbType.JSON);
            assertThat(r.getText(0, 0)).isEqualTo("\"a\\nb\\u00e9\\uD83D\\uDE00\\\"\"");
            assertThat(r.isNull(0, 1)).isFalse();
            assertThat(r.getText(0, 1)).isEqualTo("null");
            assertThat(r.getText(0, 2)).isEqualTo("{\"x\": [1,  2]}");
            assertThat(r.getText(0, 3)).isEqualTo("\"y\"");
            assertThat(r.isNull(0, 4)).isTrue();
            assertThat(r.isNull(0, 5)).isTrue();
            assertThat(r.isNull(0, 6)).isTrue();
            assertThat(r.getText(0, 7)).isEqualTo("1.50e3");
            assertThat(r.getText(0, 8)).isEqualTo("1");
            assertThat(r.isNull(0, 9)).isTrue();
        }
    }

    /// `a ->> k` gives VARCHAR as `json_extract` gives it for one step: a string decoded, JSON `null` as NULL.
    @Test
    void doubleArrowGivesText() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('" + DOC + "', " + T1 + "), (null, " + T2 + ")");
            final CdbResult r = cdb.run("select doc ->> 's' s, doc ->> 'z' z, doc -> 'o' ->> 'x' x,"
                    + " doc -> 'a' ->> 0 a0, doc -> 'a' ->> 1 a1, doc ->> 'n' n, doc ->> 'missing' m from t");
            assertThat(r.type(0)).isEqualTo(CdbType.VARCHAR);
            assertThat(r.getText(0, 0)).isEqualTo(DECODED_S);
            assertThat(r.isNull(0, 1)).isTrue();
            assertThat(r.getText(0, 2)).isEqualTo("[1,  2]");
            assertThat(r.getText(0, 3)).isEqualTo("10");
            assertThat(r.getText(0, 4)).isEqualTo("y");
            assertThat(r.getText(0, 5)).isEqualTo("1.50e3");
            assertThat(r.isNull(0, 6)).isTrue();
            for (int c = 0; c < r.columnCount(); c++) {
                assertThat(r.isNull(1, c)).as("NULL doc, " + r.columnName(c)).isTrue();
            }
        }
    }

    /// `->` and `->>` bind as `||` does: left to right among themselves and with `||`, above a comparison, so
    /// `doc ->> 'k' = 'v'` filters and `'x' || doc ->> 'n'` reads `n` of the concatenation.
    @Test
    void arrowsBindAsConcatenation() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('{\"status\":\"ok\",\"n\":1}', " + T1 + "),"
                    + " ('{\"status\":\"down\",\"n\":2}', " + T2 + ")");
            assertThat(rows(cdb.run("select doc ->> 'n' from t where doc ->> 'status' = 'ok'")))
                    .containsExactly("1");
            assertThat(rows(cdb.run("select doc ->> 'n' from t where doc ->> 'n' != '1'"))).containsExactly("2");
            assertThat(rows(cdb.run("select doc ->> 'status' || '!' from t"))).containsExactly("ok!", "down!");
            final CdbResult concat = cdb.run("select 'x' || doc ->> 'n' from t");
            assertThat(concat.isNull(0, 0)).isTrue();
            assertThat(concat.isNull(1, 0)).isTrue();
            assertThat(rows(cdb.run("select doc ->> 'n' = '2' from t"))).containsExactly("false", "true");
        }
    }

    /// A JSON value compares by value, and groups, sorts and is distinct as its text: two texts of one meaning but
    /// other whitespace are two groups. A document in quotes is a string, which no document equals, so it is refused.
    @Test
    void jsonComparesByValueAndGroupsAndSortsAsText() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('{\"b\":1}', " + T1 + "), ('{\"a\":1}', " + T2 + "),"
                    + " ('{\"a\":1}', " + T3 + "), ('[]', " + T4 + "), ('{\"a\": 1}', " + T5 + ")");
            assertThat(rows(cdb.run("select doc, count() from t group by doc order by doc")))
                    .containsExactly("[]|1", "{\"a\": 1}|1", "{\"a\":1}|2", "{\"b\":1}|1");
            assertThat(rows(cdb.run("select doc from t order by doc desc limit 2")))
                    .containsExactly("{\"b\":1}", "{\"a\":1}");
            assertThat(cdb.run("select count() from t where doc = JSON: {\"a\":1}").getLong(0, 0)).isEqualTo(3);
            assertThat(cdb.run("select count() from t where doc != JSON: {\"a\":1}").getLong(0, 0)).isEqualTo(2);
            assertThatThrownBy(() -> cdb.run("select count() from t where doc = '{\"a\":1}'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("write it as JSON: ");
            assertThat(cdb.run("select count() from t where doc < '{'").getLong(0, 0)).isZero();
            assertThat(cdb.run("select distinct doc from t").rowCount()).isEqualTo(4);
            assertThat(rows(cdb.run("select doc ->> 'a' a, count() from t group by doc ->> 'a' order by a")))
                    .containsExactly("1|3", "|2");
        }
    }

    /// The JSON type, its values and its check survive a close and a reopen of the database.
    @Test
    void jsonSurvivesAReopen() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values ('" + DOC + "', " + T1 + ")");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb.run("select \"column\", type from table_columns('t')")))
                    .containsExactly("doc|JSON", "ts|TIMESTAMP");
            final CdbResult r = cdb.run("select doc, doc ->> 's' from t");
            assertThat(r.type(0)).isEqualTo(CdbType.JSON);
            assertThat(r.getText(0, 0)).isEqualTo(DOC);
            assertThat(r.getText(0, 1)).isEqualTo(DECODED_S);
            assertThatThrownBy(() -> cdb.run("insert into t values ('{', " + T2 + ")"))
                    .isInstanceOf(CdbException.class);
            cdb.run("insert into t values ('[]', " + T2 + ")");
            assertThat(count(cdb, "t")).isEqualTo(2);
        }
    }

    /// The frontear packet log's three queries: a filter on one payload member projecting two others, a self-join
    /// of questions to replies on the correlation member, and a count per status.
    @Test
    void frontearPacketQueries() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table frontear_packet (ts timestamp, topic symbol, payload json) timestamp(ts)"
                    + " partition by day");
            cdb.run("insert into frontear_packet values"
                    + " (" + T1 + ", 'question', '" + packet("comando", true, "editing", "ok", "c1") + "'),"
                    + " (" + T2 + ", 'reply', '" + packet("kit", false, "idle", "ok", "c1") + "'),"
                    + " (" + T3 + ", 'question', '" + packet("comando", false, "reviewing", "error", "c2") + "'),"
                    + " (" + T4 + ", 'reply', '" + packet("edge", true, "building", "ok", "c2") + "'),"
                    + " (" + T5 + ", 'question', '" + packet("other", false, "idle", "pending", "c3") + "')");

            final CdbResult mine = cdb.run("select ts, payload->>'busy' busy, payload->>'activity' activity"
                    + " from frontear_packet where payload->>'slug' = 'comando'");
            assertThat(columns(mine)).containsExactly("ts:TIMESTAMP", "busy:VARCHAR", "activity:VARCHAR");
            assertThat(rows(mine)).containsExactlyInAnyOrder("2026-11-21T10:00:00Z|true|editing",
                    "2026-11-21T10:00:02Z|false|reviewing");

            final CdbResult pairs = cdb.run("select q.ts, r.ts from frontear_packet q join frontear_packet r"
                    + " on q.payload->>'correlation' = r.payload->>'correlation'"
                    + " where q.topic = 'question' and r.topic = 'reply'");
            assertThat(rows(pairs)).containsExactlyInAnyOrder("2026-11-21T10:00:00Z|2026-11-21T10:00:01Z",
                    "2026-11-21T10:00:02Z|2026-11-21T10:00:03Z");

            assertThat(rows(cdb.run("select payload->>'status' status, count() from frontear_packet"
                    + " group by payload->>'status' order by status")))
                    .containsExactly("error|1", "ok|3", "pending|1");
        }
    }

    private static String packet(final String slug, final boolean busy, final String activity, final String status,
            final String correlation) {
        return "{\"slug\":\"" + slug + "\",\"busy\":" + busy + ",\"activity\":\"" + activity + "\",\"status\":\""
                + status + "\",\"correlation\":\"" + correlation + "\"}";
    }

    private static long count(final Cdb cdb, final String table) {
        return cdb.run("select count() from " + table).getLong(0, 0);
    }
}
