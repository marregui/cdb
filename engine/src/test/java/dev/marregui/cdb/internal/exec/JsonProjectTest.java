package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;

import static dev.marregui.cdb.internal.exec.SqlRows.columns;
import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

/// `json_project` builds a new object from members and elements of a document: one value from a path to a path, or
/// the mappings of a JSON array in order, joined from a table of them per source.
class JsonProjectTest {

    private static final String DOC = "'{\"a\":{\"b\":[{\"c\":1},{\"c\":2},{\"c\":3}]},\"n\":null,\"s\":\"x\","
            + "\"o\":{\"k\":1}}'";

    @TempDir
    private Path root;

    /// One value is copied to a member of a new object, of type JSON, and nothing else of the document comes with it.
    @Test
    void copiesOneValueIntoANewObject() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult result = cdb.run("select json_project(" + DOC + ", '$.s', '$.label') p");
            assertThat(columns(result)).containsExactly("p:JSON");
            assertThat(rows(result)).containsExactly("{\"label\":\"x\"}");
        }
    }

    /// The paths of the one-value form, against the document above.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "$.a.b[2].c | $.third | {\"third\":3}",
            "$.a.b[0] | $.first | {\"first\":{\"c\":1}}",
            "$.s | $.p.q.r | {\"p\":{\"q\":{\"r\":\"x\"}}}",
            "$.o | $[\"a.b\"] | {\"a.b\":{\"k\":1}}",
            "$.n | $.copied | {\"copied\":null}",
            "$.missing | $.gone | {}",
            "$.a.b[9] | $.gone | {}",
            "$.o.k | $.all.o | {\"all\":{\"o\":1}}",
    })
    void oneValueForm(final String from, final String to, final String expected) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select json_project(" + DOC + ", '" + from + "', '" + to + "') p").getText(0, 0))
                    .isEqualTo(expected);
        }
    }

    /// The mappings are applied in their order, and the members of the result follow it.
    @Test
    void mappingsApplyInOrder() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(project(cdb, "[{\"from\":\"$.s\",\"to\":\"$.z\"},{\"from\":\"$.a.b[1].c\",\"to\":\"$.y\"},"
                    + "{\"from\":\"$.o.k\",\"to\":\"$.w.k\"}]")).isEqualTo("{\"z\":\"x\",\"y\":2,\"w\":{\"k\":1}}");
            assertThat(project(cdb, "[]")).isEqualTo("{}");
        }
    }

    /// Two mappings to one member: the last one that finds its source wins, in the member's first place.
    @Test
    void lastMappingWins() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(project(cdb, "[{\"from\":\"$.s\",\"to\":\"$.v\"},{\"from\":\"$.o.k\",\"to\":\"$.u\"},"
                    + "{\"from\":\"$.a.b[2].c\",\"to\":\"$.v\"}]")).isEqualTo("{\"v\":3,\"u\":1}");
            assertThat(project(cdb, "[{\"from\":\"$.s\",\"to\":\"$.v\"},{\"from\":\"$.missing\",\"to\":\"$.v\"}]"))
                    .isEqualTo("{\"v\":\"x\"}");
            assertThat(project(cdb, "[{\"from\":\"$.s\",\"to\":\"$.v.w\"},{\"from\":\"$.n\",\"to\":\"$.v\"}]"))
                    .isEqualTo("{\"v\":null}");
        }
    }

    /// A missing source leaves its destination out; a JSON `null` source is copied as `null`.
    @Test
    void missingIsLeftOutAndNullIsCopied() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(project(cdb, "[{\"from\":\"$.missing\",\"to\":\"$.m\"},{\"from\":\"$.n\",\"to\":\"$.n\"},"
                    + "{\"from\":\"$.s.deeper\",\"to\":\"$.d\"}]")).isEqualTo("{\"n\":null}");
        }
    }

    /// A destination below an object already written goes into that object, a copied one included.
    @Test
    void writesIntoObjectsAlreadyThere() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(project(cdb, "[{\"from\":\"$.s\",\"to\":\"$.p.a\"},{\"from\":\"$.n\",\"to\":\"$.p.b\"}]"))
                    .isEqualTo("{\"p\":{\"a\":\"x\",\"b\":null}}");
            assertThat(project(cdb, "[{\"from\":\"$.o\",\"to\":\"$.p\"},{\"from\":\"$.s\",\"to\":\"$.p.m\"}]"))
                    .isEqualTo("{\"p\":{\"k\":1,\"m\":\"x\"}}");
        }
    }

    /// Writing below a member that holds a value other than an object fails, naming both destinations.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "[{\"from\":\"$.s\",\"to\":\"$.a\"},{\"from\":\"$.n\",\"to\":\"$.a.b\"}] | [path=$.a.b, under=$.a]",
            "[{\"from\":\"$.n\",\"to\":\"$.a\"},{\"from\":\"$.s\",\"to\":\"$.a.b.c\"}] | [path=$.a.b.c, under=$.a]",
            "[{\"from\":\"$.o\",\"to\":\"$.p\"},{\"from\":\"$.s\",\"to\":\"$.p.k.z\"}] | [path=$.p.k.z, under=$.p]",
            "[{\"from\":\"$.a.b\",\"to\":\"$.q.r\"},{\"from\":\"$.s\",\"to\":\"$.q.r.t\"}]"
                    + " | [path=$.q.r.t, under=$.q.r]",
    })
    void belowAValueFails(final String mappings, final String values) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> project(cdb, mappings)).isInstanceOf(CdbException.class)
                    .hasMessage("cannot project below a value " + values);
        }
    }

    /// A path that breaks the grammar, a wildcard included, or a destination that is no object member, fails naming
    /// the path.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "$.a[*] | $.x | refuse invalid JSON path [path=$.a[*], at=4]",
            "a | $.x | refuse invalid JSON path [path=a, at=0]",
            "$.s | $.x[0] | cannot project to an array element [path=$.x[0]]",
            "$.s | $[0] | cannot project to an array element [path=$[0]]",
            "$.s | $ | cannot project to the whole document [path=$]",
            "$.s | `` | cannot project to the whole document [path=]",
            "$.s | $.x. | refuse invalid JSON path [path=$.x., at=3]",
    })
    void badPathsFail(final String from, final String to, final String message) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("select json_project(" + DOC + ", '" + from + "', '" + to + "') p"))
                    .isInstanceOf(CdbException.class).hasMessage(message);
            assertThatThrownBy(() -> project(cdb, "[{\"from\":\"" + from + "\",\"to\":\"" + to + "\"}]"))
                    .isInstanceOf(CdbException.class).hasMessage(message);
        }
    }

    /// Mappings that are not an array of objects with exactly a string `from` and a string `to` fail, naming the
    /// element at fault.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{\"from\":\"$.s\",\"to\":\"$.x\"} | refuse projection mappings that are not a JSON array"
                    + " [mappings={\"from\":\"$.s\",\"to\":\"$.x\"}]",
            "[{\"from\":\"$.s\" | refuse projection mappings that are not a JSON array [mappings=[{\"from\":\"$.s\"]",
            "[1] | refuse invalid projection mapping [element=0, mapping=1]",
            "[{\"from\":\"$.s\",\"to\":\"$.x\"},{\"from\":\"$.s\"}] | refuse invalid projection mapping"
                    + " [element=1, mapping={\"from\":\"$.s\"}]",
            "[{\"from\":\"$.s\",\"to\":7}] | refuse invalid projection mapping"
                    + " [element=0, mapping={\"from\":\"$.s\",\"to\":7}]",
            "[{\"from\":\"$.s\",\"to\":\"$.x\",\"as\":\"y\"}] | refuse invalid projection mapping"
                    + " [element=0, mapping={\"from\":\"$.s\",\"to\":\"$.x\",\"as\":\"y\"}]",
            "[{\"from\":\"$.s\",\"from\":\"$.n\",\"to\":\"$.x\"}] | refuse invalid projection mapping"
                    + " [element=0, mapping={\"from\":\"$.s\",\"from\":\"$.n\",\"to\":\"$.x\"}]",
    })
    void invalidMappingsFail(final String mappings, final String message) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> project(cdb, mappings)).isInstanceOf(CdbException.class).hasMessage(message);
        }
    }

    /// A SQL `NULL` document, one that is not an object or not JSON at all, and `NULL` mappings give `NULL`.
    @Test
    void nullAndNonObjectInputsGiveNull() {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String document : new String[] {"null", "'[1]'", "'7'", "'\"s\"'", "'{'", "JSON: null",
                    "cast(null as json)"}) {
                assertThat(cdb.run("select json_project(" + document + ", '$.a', '$.b') p").isNull(0, 0))
                        .as(document).isTrue();
                assertThat(cdb.run("select json_project(" + document + ", '[{\"from\":\"$.a\",\"to\":\"$.b\"}]') p")
                        .isNull(0, 0)).as(document).isTrue();
            }
            assertThat(cdb.run("select json_project(" + DOC + ", null) p").isNull(0, 0)).isTrue();
            assertThat(cdb.run("select json_project(" + DOC + ", cast(null as json)) p").isNull(0, 0)).isTrue();
        }
    }

    /// Arguments of the wrong kind are refused when the statement is bound or compiled.
    @Test
    void refusesArgumentsOfTheWrongKind() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (id long, doc json, path varchar, ts timestamp) timestamp(ts) partition by day");
            cdb.run("insert into t values (1, '{\"a\":1}', '$.a', '2026-06-01T00:00:00Z')");
            assertThatThrownBy(() -> cdb.run("select json_project(1, '$.a', '$.b') p"))
                    .isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("select json_project(doc) p from t")).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("select json_project(doc, path, '$.b') p from t"))
                    .isInstanceOf(CdbException.class).hasMessage("argument must be a constant [function=json_project]");
        }
    }

    /// Per-source mappings live in a table with one JSON column, joined to the source: each row is projected by the
    /// mappings of its own source; a source without mappings drops out of the inner join and is `NULL` in a left one.
    @Test
    void joinFormProjectsEachSourceByItsMappings() {
        try (final Cdb cdb = Cdb.open(root)) {
            createSources(cdb);
            assertThat(rows(cdb.run("""
                    select e.id, json_project(e.payload, m.mapping) p
                    from events e join mappings m on e.source = m.source
                    order by e.id"""))).containsExactly(
                    "1|{\"device\":\"motor-7\",\"reading\":{\"rpm\":1800}}",
                    "2|{\"device\":\"motor-8\",\"reading\":{\"rpm\":null}}",
                    "3|{\"device\":\"pump-1\",\"reading\":{\"rpm\":42}}",
                    "4|{\"device\":\"pump-2\"}");
            assertThat(rows(cdb.run("""
                    select e.id, json_project(e.payload, m.mapping) p
                    from events e left join mappings m on e.source = m.source
                    where e.id >= 4 order by e.id"""))).containsExactly("4|{\"device\":\"pump-2\"}", "5|");
        }
    }

    /// Many rows joined to a few mapping rows, across pages, each projected by its own source's mappings.
    @Test
    void joinFormAcrossPages() {
        try (final Cdb cdb = Cdb.open(root)) {
            createSources(cdb);
            cdb.run("""
                    insert into events select x + 10, case when x % 2 = 0 then 'motor' else 'pump' end,
                      json_object('id', concat('d', x), 'speed', x, 'stats', json_array(0, x)),
                      x * 1000000 from long_sequence(3000)""");
            final List<String> projected = rows(cdb.run("""
                    select e.id, json_project(e.payload, m.mapping) p
                    from events e join mappings m on e.source = m.source
                    where e.id > 10 order by e.id"""));
            assertThat(projected).hasSize(3000);
            assertThat(projected.getFirst()).isEqualTo("11|{\"device\":\"d1\",\"reading\":{\"rpm\":1}}");
            assertThat(projected.get(1)).isEqualTo("12|{\"device\":\"d2\"}");
            assertThat(projected.getLast()).isEqualTo("3010|{\"device\":\"d3000\"}");
            assertThat(projected.get(2998)).isEqualTo("3009|{\"device\":\"d2999\",\"reading\":{\"rpm\":2999}}");
        }
    }

    /// `UPDATE … SET col = json_project(…)` replaces each kept row's document with its projection.
    @Test
    void updateSetsTheProjection() {
        try (final Cdb cdb = Cdb.open(root)) {
            createSources(cdb);
            cdb.run("update events set payload = json_project(payload, '$.rpm', '$.reading.rpm') where id <= 2");
            assertThat(rows(cdb.run("select id, payload from events order by id"))).containsExactly(
                    "1|{\"reading\":{\"rpm\":1800}}",
                    "2|{\"reading\":{\"rpm\":null}}",
                    "3|{\"id\":\"pump-1\",\"stats\":[7,42]}",
                    "4|{\"id\":\"pump-2\"}",
                    "5|{\"id\":\"valve-1\"}");
        }
    }

    /// `INSERT … SELECT` writes the projections of the join into a JSON column.
    @Test
    void insertSelectWritesTheProjection() {
        try (final Cdb cdb = Cdb.open(root)) {
            createSources(cdb);
            cdb.run("create table readings (id long, reading json, ts timestamp) timestamp(ts) partition by day");
            cdb.run("""
                    insert into readings select e.id, json_project(e.payload, m.mapping), e.ts
                    from events e join mappings m on e.source = m.source""");
            assertThat(rows(cdb.run("select id, reading ->> 'device' d, reading -> 'reading' r from readings"
                    + " order by id"))).containsExactly(
                    "1|motor-7|{\"rpm\":1800}", "2|motor-8|{\"rpm\":null}", "3|pump-1|{\"rpm\":42}", "4|pump-2|");
        }
    }

    /// `EXPLAIN` shows the call in the projection, its columns by position and its paths as written, in both forms,
    /// and the one-value form is computed per frame, as a row-local function is.
    @Test
    void explainShowsTheCall() {
        try (final Cdb cdb = Cdb.open(root)) {
            createSources(cdb);
            assertThat(String.join("\n", rows(cdb.run(
                    "explain select json_project(payload, '$.rpm', '$.r') p from events"))))
                    .contains("Project [p:JSON=json_project($2, '$.rpm', '$.r')] -- per frame");
            assertThat(String.join("\n", rows(cdb.run("explain select json_project(e.payload, m.mapping) p"
                    + " from events e join mappings m on e.source = m.source"))))
                    .contains("p:JSON=json_project($");
        }
    }

    /// Mappings that are JSON `null`, as a mapping column may hold, give `NULL`, as SQL `NULL` mappings do.
    @Test
    void jsonNullMappingsGiveNull() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select json_project(" + DOC + ", 'null') p").isNull(0, 0)).isTrue();
            assertThat(cdb.run("select json_project(" + DOC + ", ' null ') p").isNull(0, 0)).isTrue();
        }
    }

    /// A thousand mappings, each copying a 10 kB value, write a result of 10 MB once: the cost follows the mappings
    /// and the result, not their product. Building the result one edit at a time copied it whole per mapping, about
    /// 5 GB here, and ran a 4 GB heap out of memory.
    @Test
    void manyMappingsOfLargeValuesCostTheirResult() {
        final int mappings = 1_000;
        final int valueBytes = 10_000;
        final StringBuilder array = new StringBuilder("[");
        for (int m = 0; m < mappings; m++) {
            array.append(m == 0 ? "" : ",").append("{\"from\":\"$.big\",\"to\":\"$.m").append(m).append("\"}");
        }
        final String doc = "'{\"big\":\"" + "x".repeat(valueBytes) + "\"}'";
        // ten seconds is far above the result's own copy, a few milliseconds, and far below the old cost
        assertThat(assertTimeout(Duration.ofSeconds(10), () -> {
            try (final Cdb cdb = Cdb.open(root)) {
                return cdb.run("select json_project(" + doc + ", '" + array.append(']') + "') p").getText(0, 0);
            }
            // braces, commas, and per member "m<digits>":"<value>"
        })).hasSize(2 + (mappings - 1) + mappings * (valueBytes + 6) + countDigits(mappings))
                .startsWith("{\"m0\":\"xxx").endsWith("xxx\"}");
    }

    /// The bounds are refused naming them: more than 1,024 mappings, a destination deeper than 256 steps, a result
    /// over 16 MiB.
    @Test
    void theBoundsAreRefusedNamingThem() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> project(cdb, mappings(1_025, "$.s"))).isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse projection mappings over the limit [limit=1024]");
            assertThat(project(cdb, mappings(1_024, "$.s"))).startsWith("{\"m0\":\"x\"");
            final String deep = "$" + ".d".repeat(257);
            assertThatThrownBy(() -> cdb.run("select json_project(" + DOC + ", '$.s', '" + deep + "') p"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("steps=257, limit=256");
            final String big = "'{\"big\":\"" + "x".repeat(20_000) + "\"}'";
            assertThatThrownBy(() -> cdb.run("select json_project(" + big + ", '" + mappings(1_000, "$.big")
                    + "') p")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse projection result over the limit").hasMessageContaining("16777216");
        }
    }

    /// Writing below an object a mapping copied keeps that object's members as written: a repeated name stays
    /// repeated, and a path below the name reaches the first, as it does in the document.
    @Test
    void aCopiedObjectKeepsItsRepeatedNames() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select json_project('{\"o\":{\"k\":1,\"k\":2}}', '[{\"from\":\"$.o\",\"to\":"
                    + "\"$.p\"},{\"from\":\"$.o.k\",\"to\":\"$.p.first\"}]') p").getText(0, 0))
                    .isEqualTo("{\"p\":{\"k\":1,\"k\":2,\"first\":1}}");
        }
    }

    // n mappings of from to members m0, m1, ...
    private static String mappings(final int n, final String from) {
        final StringBuilder array = new StringBuilder("[");
        for (int m = 0; m < n; m++) {
            array.append(m == 0 ? "" : ",").append("{\"from\":\"").append(from).append("\",\"to\":\"$.m")
                    .append(m).append("\"}");
        }
        return array.append(']').toString();
    }

    // the decimal digits of the names m0 to m{n - 1}
    private static int countDigits(final int n) {
        int digits = 0;
        for (int m = 0; m < n; m++) {
            digits += Integer.toString(m).length();
        }
        return digits;
    }

    // events from two sources, each with its own mappings; source 'valve' has none
    private static void createSources(final Cdb cdb) {
        cdb.run("create table events (id long, source symbol, payload json, ts timestamp) timestamp(ts)"
                + " partition by day");
        cdb.run("create table mappings (source symbol, mapping json, ts timestamp) timestamp(ts) partition by day");
        cdb.run("""
                insert into events values
                  (1, 'motor', '{"id":"motor-7","rpm":1800,"temp":71}', '2026-06-01T00:00:00Z'),
                  (2, 'motor', '{"id":"motor-8","rpm":null}', '2026-06-01T00:00:01Z'),
                  (3, 'pump', '{"id":"pump-1","stats":[7,42]}', '2026-06-01T00:00:02Z'),
                  (4, 'pump', '{"id":"pump-2"}', '2026-06-01T00:00:03Z'),
                  (5, 'valve', '{"id":"valve-1"}', '2026-06-01T00:00:04Z')""");
        cdb.run("""
                insert into mappings values
                  ('motor', '[{"from":"$.id","to":"$.device"},{"from":"$.rpm","to":"$.reading.rpm"}]',
                   '2026-06-01T00:00:00Z'),
                  ('pump', '[{"from":"$.id","to":"$.device"},{"from":"$.stats[1]","to":"$.reading.rpm"},
                   {"from":"$.speed","to":"$.reading.rpm"}]', '2026-06-01T00:00:00Z')""");
    }

    private static String project(final Cdb cdb, final String mappings) {
        return cdb.run("select json_project(" + DOC + ", '" + mappings + "') p").getText(0, 0);
    }
}
