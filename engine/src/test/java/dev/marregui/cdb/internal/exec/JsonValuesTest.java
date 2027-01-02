package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.SqlRows.columns;
import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// JSON values in SQL: compared with SQL values, edited in place, tested for containment and gathered from rows.
class JsonValuesTest {

    private static final String CREATE =
            "create table t (id long, doc json, ts timestamp) timestamp(ts) partition by day";

    @TempDir
    private Path root;

    /// A SQL value meets JSON as the JSON value it spells: exact numbers, a string never a number or a boolean.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "JSON: 50 = 50 | true",
            "JSON: 5e1 = 50 | true",
            "50.0 = JSON: 50 | true",
            "JSON: 9007199254740993 = 9007199254740992 | false",
            "JSON: 9 < 10 | true",
            "JSON: 9 > JSON: 10 | false",
            "JSON: \"9\" = 9 | false",
            "JSON: \"9\" < 10 | false",
            "JSON: \"a\" = 'a' | true",
            "JSON: \"\\u0061\" = 'a' | true",
            "JSON: \"a\" < 'b' | true",
            "JSON: true = true | true",
            "JSON: true = 'true' | false",
            "JSON: true != 'true' | true",
            "JSON: true >= true | false",
            "JSON: null = null | false",
            "JSON: null = 'null' | false",
            "JSON: 5 between 1 and 10 | true",
            "JSON: 5 between 10 and 1 | false",
            "JSON: 5 between symmetric 10 and 1 | true",
            "JSON: \"5\" between 1 and 10 | false",
            "JSON: 5 in (1, 5.0) | true",
            "JSON: 5 in ('5', 6) | false",
            "JSON: 5 not in ('5', 6) | true",
            "5 in (JSON: 5, JSON: 6) | true",
            "json_contains(JSON: [1,2,3], JSON: [3,1.0,3]) | true",
            "json_contains(JSON: [1,2,3], JSON: [4]) | false",
            "json_contains(JSON: [1,2,3], 2) | true",
            "json_contains(JSON: [\"hot\",\"new\"], 'hot') | true",
            "json_contains(JSON: [[1,2]], JSON: [1]) | false",
            "json_contains(JSON: [[1,2]], JSON: [[1]]) | true",
            "json_contains(JSON: {\"a\":{\"b\":1,\"c\":2},\"d\":3}, JSON: {\"a\":{\"c\":2}}) | true",
            "json_contains(JSON: {\"a\":{\"b\":1}}, JSON: {\"b\":1}) | false",
            "json_contains(JSON: {\"a\":[{\"k\":1,\"v\":2}]}, JSON: {\"a\":[{\"v\":2}]}) | true",
            "json_contains(JSON: {\"a\":1}, JSON: {}) | true",
            "json_contains(JSON: {\"a\":1}, JSON: []) | false",
            "json_contains(JSON: {\"a\":null}, JSON: {\"a\":null}) | true",
            "json_contains(JSON: {\"a\":1,\"a\":2}, JSON: {\"a\":2}) | true",
            "json_contains(JSON: {\"a\":1,\"a\":2}, JSON: {\"a\":1}) | false",
            "json_contains(JSON: {\"a\":2}, JSON: {\"a\":1,\"\\u0061\":2}) | true",
            "JSON: -9223372036854775807 = -9223372036854775807 | true",
            "json_contains(null, JSON: 1) | false",
            "json_contains('[1', 1) | false",
    })
    void valuesMeetByJsonRules(final String test, final boolean expected) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select " + test + " x").getBoolean(0, 0)).isEqualTo(expected);
        }
    }

    /// Columns follow the same rules as constants, in a filter, an IN over a subquery and a join.
    @Test
    void columnsMeetByJsonRules() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("""
                    insert into t values (1, '{"price":9,"sku":"tea","ref":2}', '2026-06-01T00:00:00Z'),
                      (2, '{"price":10.5,"sku":"cup","ref":1.0}', '2026-06-01T00:00:01Z'),
                      (3, '{"price":"12"}', '2026-06-01T00:00:02Z'), (4, null, '2026-06-01T00:00:03Z')""");
            assertThat(rows(cdb.run("select id from t where doc -> 'price' > 9.5"))).containsExactly("2");
            assertThat(rows(cdb.run("select id from t where 9.5 > doc -> 'price'"))).containsExactly("1");
            assertThat(rows(cdb.run("select id from t where doc -> 'sku' = 'cup'"))).containsExactly("2");
            assertThat(rows(cdb.run("select id from t where doc -> 'ref' in (select id from t)")))
                    .containsExactly("1", "2");
            assertThat(rows(cdb.run("select id from t where id in (select doc -> 'ref' from t) order by id")))
                    .containsExactly("1", "2");
            assertThat(rows(cdb.run("select a.id, b.id from t a join t b on a.doc -> 'ref' = b.id order by a.id")))
                    .containsExactly("1|2", "2|1");
        }
    }

    /// Timestamp comparisons require SQL text from a JSON field, including membership against a subquery.
    @Test
    void timestampRejectsJsonAtBind() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into t values (1, '{\"y\":2026,\"s\":\"2026-01-01\"}', '2026-01-01T00:00:00Z')");
            for (final String predicate : List.of("doc -> 'y' = ts", "doc -> 'y' in (select ts from t)",
                    "ts in (select doc -> 's' from t)")) {
                assertThatThrownBy(() -> cdb.describe("select id from t where " + predicate))
                        .isInstanceOf(CdbException.class)
                        .hasMessageStartingWith("cannot apply function to argument types");
            }
            assertThat(rows(cdb.run("select id from t where doc ->> 's' = ts"))).containsExactly("1");
        }
    }

    /// A set replaces, adds a last member or appends an element, and a removal takes a value out; the rest keeps its
    /// spelling.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "json_set('{\"a\": 1.0, \"b\":{\"c\" : 2}}', '$.b.c', 3) | {\"a\": 1.0, \"b\":{\"c\" : 3}}",
            "json_set('{\"a\":1}', '$.gift', true) | {\"a\":1,\"gift\":true}",
            "json_set('{}', '$.x', 'q\"') | {\"x\":\"q\\\"\"}",
            "json_set('{}', '$.x', null) | {\"x\":null}",
            "json_set('{}', '$.x', JSON: [1, 2]) | {\"x\":[1, 2]}",
            "json_set('[1,2]', '$[0]', 1.5) | [1.5,2]",
            "json_set('[1,2]', '$[2]', 3) | [1,2,3]",
            "json_set('[]', '$[0]', 3) | [3]",
            "json_set('{\"a\":1}', '$', 5) | 5",
            "json_set('{}', '$.a.b', 1) | {\"a\":{\"b\":1}}",
            "json_set('{\"x\": 1}', '$.a[\"b.c\"].d', JSON: [2]) | {\"x\": 1,\"a\":{\"b.c\":{\"d\":[2]}}}",
            "json_set('{\"a\":{\"z\":0}}', '$.a.b.c', null) | {\"a\":{\"z\":0,\"b\":{\"c\":null}}}",
            "json_set('[{\"z\":0}]', '$[0].b.c', 'v') | [{\"z\":0,\"b\":{\"c\":\"v\"}}]",
            "json_set('{\"a\":1,\"b\":2,\"a\":3}', '$.a', 4) | {\"a\":4,\"b\":2}",
            "json_set('{\"\\u0061\":1}', '$.a', 4) | {\"\\u0061\":4}",
            "json_remove('{\"a\":1,\"b\":2,\"a\":3}', '$.a') | {\"b\":2}",
            "json_remove('{\"a\":1}', '$.a') | {}",
            "json_remove('{\"a\":[1,2,3]}', '$.a[1]') | {\"a\":[1,3]}",
            "json_remove('{\"a\":1}', '$.b.c') | {\"a\":1}",
            "json_remove('[1]', '$.a') | [1]",
    })
    void editsKeepTheRestOfTheDocument(final String edit, final String expected) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select " + edit + " x").getText(0, 0)).isEqualTo(expected);
            assertThat(cdb.run("select json_set(null, '$.a', 1) x").isNull(0, 0)).isTrue();
        }
    }

    /// A missing array and a missing element of one that is there are told apart.
    @Test
    void missingArrayAndMissingElement() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("select json_set('{}', '$.a[0]', 1)"))
                    .hasMessageContaining("its array is missing");
            assertThatThrownBy(() -> cdb.run("select json_set('{\"a\":[1]}', '$.a[1].b', 1)"))
                    .hasMessageContaining("its array element is missing");
        }
    }

    /// An edit that has no place to happen fails rather than leaving the document as it was.
    @ParameterizedTest
    @ValueSource(strings = {"json_set('{}', '$.a[0]', 1)", "json_set('{}', '$.a[0].b', 1)",
            "json_set('[]', '$[0].b', 1)", "json_set('{\"a\":null}', '$.a.b', 1)",
            "json_set('{\"a\":[]}', '$.a.b.c', 1)", "json_set('7', '$.a.b', 1)",
            "json_set('[1]', '$[2]', 1)", "json_set('[1]', '$.a', 1)",
            "json_set('{\"a\":1}', '$.a.b', 1)", "json_set('{', '$.a', 1)", "json_remove('{}', '$')",
            "json_set('{}', 'a', 1)", "JSON: {\"a\":1} = '{\"a\":1}'",
            "JSON: {\"a\":1} = ' {\"a\":1}\n'", "json_contains(JSON: {}, '{}')",
            "json_array_agg(1, 2)"})
    void refusesWhatHasNoPlace(final String call) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("select " + call + " x")).isInstanceOf(CdbException.class);
        }
    }

    /// `json_array_agg` gathers each group in time order, across partitions read as separate frames; NULL is JSON
    /// `null`, and no row is NULL.
    @Test
    void arrayAggKeepsTimeOrder() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table e (k symbol, n long, s varchar, ts timestamp) timestamp(ts) partition by day");
            cdb.run("""
                    insert into e values ('a', 3, 'z', '2026-06-03T00:00:00Z'), ('a', 1, 'x"', '2026-06-01T00:00:00Z'),
                      ('b', 9, null, '2026-06-01T12:00:00Z'), ('a', 2, 'y', '2026-06-02T00:00:00Z'),
                      ('b', null, 'w', '2026-06-04T00:00:00Z')""");
            assertThat(rows(cdb.run("select k, json_array_agg(n) n, json_array_agg(s) s from e group by k order by k")))
                    .containsExactly("a|[1,2,3]|[\"x\\\"\",\"y\",\"z\"]", "b|[9,null]|[null,\"w\"]");
            assertThat(rows(cdb.run("select json_array_agg(json_object('n', n)) x from e where k = 'a'")))
                    .containsExactly("[{\"n\":1},{\"n\":2},{\"n\":3}]");
            assertThat(cdb.run("select json_array_agg(n) x from e where n > 100").isNull(0, 0)).isTrue();
            assertThat(cdb.run("select json_array_length(json_array_agg(x)) n, json_array_agg(x) = JSON: [0] z"
                    + " from long_sequence(5000)").getLong(0, 0)).isEqualTo(5000);
            final List<String> sampled = rows(cdb.run("select json_array_agg(n) x from e sample by 2d"));
            assertThat(String.join("", sampled)).contains("1", "2", "3", "9", "null");
        }
    }

    /// `json_object_agg` gathers a group's members in time order across frames: a repeated name stays twice, as
    /// `json_object` keeps it, NULL is JSON `null`, and no row is NULL.
    @Test
    void objectAggGathersMembers() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table e (k symbol, name varchar, n double, ts timestamp) timestamp(ts) partition by day");
            cdb.run("""
                    insert into e values ('a', 'z', 3.5, '2026-06-03T00:00:00Z'),
                      ('a', 'x"', 1, '2026-06-01T00:00:00Z'),
                      ('b', 'q', null, '2026-06-01T12:00:00Z'), ('a', 'z', 2, '2026-06-04T00:00:00Z')""");
            assertThat(rows(cdb.run("select k, json_object_agg(name, n) o from e group by k order by k")))
                    .containsExactly("a|{\"x\\\"\":1.0,\"z\":3.5,\"z\":2.0}", "b|{\"q\":null}");
            assertThat(rows(cdb.run("select json_object_agg(k, json_array(n)) o from e where name = 'q'")))
                    .containsExactly("{\"b\":[null]}");
            assertThat(rows(cdb.run("select json_object_agg(k, ts) o from e where name = 'q'")))
                    .containsExactly("{\"b\":\"2026-06-01T12:00:00.000000Z\"}");
            assertThat(cdb.run("select json_object_agg(name, n) x from e where n > 100").isNull(0, 0)).isTrue();
            assertThat(cdb.run("select json_object_agg(x::varchar, x) -> '4999' = 4999 z from long_sequence(5000)")
                    .getBoolean(0, 0)).isTrue();
            for (final String call : List.of("json_object_agg(null, n)", "json_object_agg(n, name)",
                    "json_object_agg(name)", "json_object_agg(name, n, n)", "json_object_agg(distinct name, n)",
                    "json_object_agg(json_array(1), n)", "json_object_agg(name, n) over ()",
                    "json_member(name, n)")) {
                assertThatThrownBy(() -> cdb.run("select " + call + " x from e")).as(call)
                        .isInstanceOf(CdbException.class);
            }
        }
    }

    /// `ABSENT ON NULL` leaves out the members whose value is SQL NULL, a missing path among them, and keeps a JSON
    /// `null`; without it every member stays.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "json_object('a', null, 'b', 2 absent on null) | {\"b\":2}",
            "json_object('a', 1, 'b', null ABSENT ON NULL) | {\"a\":1}",
            "json_object('a', 1, 'b', null, 'c', 'x' absent on null) | {\"a\":1,\"c\":\"x\"}",
            "json_object('a', null absent on null) | {}",
            "json_object(absent on null) | {}",
            "json_object('a', JSON: {\"x\":null} -> 'x', 'b', JSON: {} -> 'x' absent on null) | {\"a\":null}",
            "json_object('a', null, 'b', false) | {\"a\":null,\"b\":false}",
            "json_object('o', json_object('p', null absent on null) absent on null) | {\"o\":{}}",
    })
    void absentOnNull(final String call, final String expected) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select " + call + " x").getText(0, 0)).isEqualTo(expected);
        }
    }

    /// The clause belongs to `json_object` alone, is written whole, and tells two calls of one query apart.
    @Test
    void absentOnNullIsPartOfTheCall() {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String call : List.of("json_array(null absent on null)", "json_object('a', 1 absent)",
                    "json_object('a', 1 absent on)", "json_object(null, null absent on null)",
                    "json_object('a' absent on null)")) {
                assertThatThrownBy(() -> cdb.run("select " + call + " x")).as(call)
                        .isInstanceOf(CdbException.class);
            }
            assertThat(rows(cdb.run("select max(json_object('a', x)), max(json_object('a', null absent on null)),"
                    + " max(json_object('a', null)) from long_sequence(1)")))
                    .containsExactly("{\"a\":1}|{}|{\"a\":null}");
            assertThat(columns(cdb.run("select json_object('a', x absent on null) from long_sequence(1)")))
                    .containsExactly("json_object('a', x absent on null):JSON");
        }
    }

    /// UPDATE computes its values for the rows its WHERE keeps and for no other, so one that would fail does not.
    @Test
    void updateComputesOnlyTheRowsItChanges() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("""
                    insert into t values (1, '{"a":1}', '2026-06-01T00:00:00Z'), (2, '[]', '2026-06-01T00:00:01Z'),
                      (3, '{"a":3}', '2026-06-01T00:00:02Z'), (4, '[]', '2026-06-01T00:00:03Z'),
                      (5, '{"a":5}', '2026-06-01T00:00:04Z')""");
            assertThat(cdb.run("update t set doc = json_set(doc, '$.gift', id) where json_type(doc) = 'object'")
                    .updateCount()).isEqualTo(3);
            assertThat(rows(cdb.run("select id, doc from t order by id"))).containsExactly("1|{\"a\":1,\"gift\":1}",
                    "2|[]", "3|{\"a\":3,\"gift\":3}", "4|[]", "5|{\"a\":5,\"gift\":5}");
            assertThat(cdb.run("update t set doc = json_set(doc, '$.a.b', 1) where id > 100").updateCount()).isZero();
            assertThatThrownBy(() -> cdb.run("update t set doc = json_set(doc, '$.gift', 1)"))
                    .isInstanceOf(CdbException.class);
        }
    }
}
