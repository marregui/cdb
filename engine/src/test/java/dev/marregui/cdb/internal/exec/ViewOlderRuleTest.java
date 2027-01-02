package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.ViewDef;

import static org.assertj.core.api.Assertions.assertThat;

/// The answers of a view cdb 1.16.0 or an earlier release made, over rows with NULL in every column. Its stored rows
/// stay beside the ones computed now, so each comparison, search, sum and cast of its query answers as that release
/// did: the rows expected here are those 1.16.0 gave.
class ViewOlderRuleTest {

    private static final String LIMITED = "SELECT ts, id, l, d, count() AS n FROM t SAMPLE BY 1m ORDER BY ";
    private static final int ROWS = 6;

    @TempDir
    private Path root;

    /// The rows all tests read: one of values, one of NULLs, and NULL against a value both ways round.
    @BeforeEach
    void createTables() {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            db.run("CREATE TABLE t (ts TIMESTAMP, id LONG, l LONG, m LONG, d DOUBLE, s VARCHAR, p VARCHAR, at"
                    + " TIMESTAMP, j JSON, k JSON) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO t VALUES"
                    + " ('2026-11-10T00:01', 1, 5, 5, 2.5, 'a', 'a%', '2026-11-10T00:01', '1', '2'),"
                    + " ('2026-11-10T00:02', 2, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL),"
                    + " ('2026-11-10T00:03', 3, NULL, 5, NULL, 'a', NULL, '2026-11-10T00:03', NULL, '1'),"
                    + " ('2026-11-10T00:04', 4, 3, 7, 3.5, '', '', NULL, '[1]', '[1]'),"
                    + " ('2026-11-10T00:05', 5, 9223372036854775807, 2, -2.5, 'A', 'a', '2026-11-11', '2', '2'),"
                    + " ('2026-11-10T00:06', 6, 7, 3, 0.5, NULL, 'a%', NULL, '3', NULL)");
            db.run("CREATE TABLE u (at TIMESTAMP, n LONG, l LONG, s VARCHAR) TIMESTAMP(at) PARTITION BY DAY");
            db.run("INSERT INTO u SELECT ts, id, m, p FROM t");
        }
    }

    /// Each condition holds for the same rows in `WHERE`, in a `CASE` and as an aggregate's argument, and is false, not
    /// NULL, for all others: `NOT` of it holds for them, and `count` counts every row.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', textBlock = """
            l = m;                                      1,2
            l = 5;                                      1
            l = NULL;                                   2,3
            l != m;                                     3,4,5,6
            l <> 5;                                     2,3,4,5,6
            l < m;                                      4
            l > m;                                      5,6
            l <= m;                                     1,2,4
            l >= m;                                     1,2,5,6
            l > 5;                                      5,6
            l <= 5;                                     1,4
            j <= k;                                     1,2,5
            l IN (5, NULL);                             1,2,3
            l IN (3, m);                                1,2,4
            l NOT IN (5, NULL);                         4,5,6
            l NOT IN (5, 7);                            2,3,4,5
            at IN ('2026-11-10', '2026-11-12');         1,3
            at NOT IN ('2026-11-10', '2026-11-12');     2,4,5,6
            l BETWEEN m AND 7;                          1,6
            l BETWEEN m AND 3;                          1,4
            l BETWEEN 7 AND 3;                          1,4,6
            l BETWEEN 3 AND 6;                          1,4
            l NOT BETWEEN 3 AND 6;                      2,3,5,6
            s LIKE '';                                  ""
            s NOT LIKE '';                              1,2,3,4,5,6
            s LIKE 'a%';                                1,3
            s NOT LIKE 'a%';                            2,4,5,6
            s ILIKE 'A%';                               1,3,5
            s LIKE p;                                   1
            s = p;                                      2,4
            s <> '';                                    1,2,3,5,6
            NOT l < m;                                  1,2,3,5,6
            NOT (l < m OR s = 'a');                     2,5,6
            l = m AND NOT s = 'a';                      2
            CASE l WHEN m THEN true ELSE false END;     1,2
            s::BOOLEAN = (l > 5);                       1,2,3,4
            """)
    void aConditionHoldsForTheSameRows(final String condition, final String ids) {
        final List<String> rows = ids.isEmpty() ? List.of() : List.of(ids.split(","));
        final List<String> others = IntStream.rangeClosed(1, ROWS).mapToObj(String::valueOf)
                .filter(id -> !rows.contains(id)).toList();
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, "held", "SELECT ts, id, count() AS n FROM t WHERE " + condition + " SAMPLE BY 1m");
            create(db, "negated", "SELECT ts, id, count() AS n FROM t WHERE NOT (" + condition + ") SAMPLE BY 1m");
            create(db, "chosen", "SELECT ts, max(CASE WHEN " + condition + " THEN id ELSE -id END) AS id FROM t"
                    + " SAMPLE BY 1m");
            create(db, "counted", "SELECT ts, count(" + condition + ") AS n FROM t SAMPLE BY 1h");

            assertThat(db.query("SELECT id FROM held")).isEqualTo(rows);
            assertThat(db.query("SELECT id FROM negated")).isEqualTo(others);
            assertThat(db.query("SELECT id FROM chosen WHERE id > 0")).isEqualTo(rows);
            assertThat(db.query("SELECT n FROM counted")).containsExactly(String.valueOf(ROWS));
        }
    }

    /// A value is the one the earlier release stored: a sum past the range comes round, a cast drops the
    /// fraction, a NULL text adds nothing and its length is -1.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', textBlock = """
            l + m;                              10,null,null,10,-9223372036854775807,10
            m - l;                              0,null,null,4,-9223372036854775805,-4
            l * m;                              25,null,null,21,-2,21
            -l;                                 -5,null,null,-3,-9223372036854775807,-7
            s || p;                             aa%,,a,,Aa,a%
            length(s);                          1,-1,1,0,1,-1
            d::LONG;                            2,null,null,3,-2,0
            round(d)::LONG;                     3,null,null,4,-2,1
            array_sum(ARRAY[d, d]::LONG[]);     4,0,0,6,-4,0
            array_sum(ARRAY[l, m]);             10,0,5,10,-9223372036854775807,10
            array_sum(array_cum_sum(ARRAY[l, m]));     15,0,5,13,0,17
            dot_product(ARRAY[l, m], ARRAY[m, m]);     50,0,25,70,2,30
            array_sum(ARRAY[l, m] * 2);         20,0,10,20,2,20
            dateadd('d', l, ts)::LONG;  1794700860000000,null,null,1794528240000000,1794182700000000,1794873960000000
            dateadd('y', l, ts)::LONG;  1952035260000000,null,null,1888963440000000,1762733100000000,2015193960000000
            dateadd('M', l, ts)::LONG;  1807315260000000,null,null,1802217840000000,1791687468000000,1812585960000000
            datediff('d', ts, dateadd('d', l, ts::TIMESTAMP_NS));  5,null,null,3,null,7
            d::TIMESTAMP::LONG;                 2,null,null,3,-2,0
            d::TIMESTAMP_NS::LONG;              2,null,null,3,-2,0
            concat(' ', id)::LONG;              null,null,null,null,null,null
            concat('+', id)::LONG;              null,null,null,null,null,null
            s::BOOLEAN;                         0,0,0,0,0,0
            """)
    void aValueIsTheOneStored(final String value, final String values) {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, "mv", "SELECT ts, id, " + value + " AS x, count() AS n FROM t SAMPLE BY 1m");

            // the rows as drained have the number that stands for the NULL of a LONG
            final String[] expected = values.replace("null", String.valueOf(Long.MIN_VALUE)).split(",", -1);
            assertThat(db.query("SELECT id, x FROM mv")).isEqualTo(IntStream.rangeClosed(1, ROWS)
                    .mapToObj(id -> id + "|" + expected[id - 1]).toList());
        }
    }

    /// A query that today is refused, or gives a column another type, is read as it was: grouped by a constant text, a
    /// set operation ordered by a column with its table's name, the default of `lag` made the type of its value.
    @Test
    void aQueryThatTodayIsReadOtherwiseKeepsItsRows() {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            older(db, "lagged", "SELECT ts, id, lag(l, 1, 1) OVER (ORDER BY ts) AS x FROM t", "1, 1)", "1, 1.5)");
            older(db, "grouped", "SELECT max(ts) AS ts, count() AS n FROM t GROUP BY id > 0", "id > 0", "'z'");
            older(db, "united", "SELECT m.ts, m.id FROM t m UNION SELECT m.ts, m.id FROM t m ORDER BY id LIMIT 2",
                    "BY id", "BY m.id");

            assertThat(db.query("SELECT id, x FROM lagged")).containsExactly("1|1", "2|5", "3|" + Long.MIN_VALUE,
                    "4|" + Long.MIN_VALUE, "5|3", "6|" + Long.MAX_VALUE);
            assertThat(db.query("SELECT n FROM grouped")).containsExactly(String.valueOf(ROWS));
            assertThat(db.query("SELECT id FROM united")).containsExactly("1", "2");
        }
    }

    /// A join pairs the same rows: a key that is NULL on both sides matches.
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            t.l = u.l;              1|1,2|2
            t.s = u.s;              2|2,4|4
            t.l != u.l;             3|3,4|4,5|5,6|6
            t.l <= u.l;             1|1,2|2,4|4
            t.s LIKE u.s;           1|1
            """)
    void aJoinPairsTheSameRows(final String condition, final String pairs) {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, "mv", "SELECT t.ts, t.id, u.n, count() AS c FROM t JOIN u ON t.ts = u.at AND " + condition
                    + " SAMPLE BY 1m");

            assertThat(db.query("SELECT id, n FROM mv")).containsExactly(pairs.split(","));
        }
    }

    /// A limit keeps the same rows: NULL sorts as smaller than every number that is not a DOUBLE, and as larger than
    /// every DOUBLE.
    @Test
    void aLimitKeepsTheSameRows() {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, "low", LIMITED + "l, id LIMIT 3");
            create(db, "high", LIMITED + "l DESC, id LIMIT 3");
            create(db, "low_double", LIMITED + "d, id LIMIT 3");
            create(db, "high_double", LIMITED + "d DESC, id LIMIT 3");

            assertThat(db.query("SELECT id FROM low")).containsExactly("2", "3", "4");
            assertThat(db.query("SELECT id FROM high")).containsExactly("1", "5", "6");
            assertThat(db.query("SELECT id FROM low_double")).containsExactly("1", "5", "6");
            assertThat(db.query("SELECT id FROM high_double")).containsExactly("2", "3", "4");
        }
    }

    // the view name of query as an earlier release made it: without the mark a new one carries
    private static void create(final ViewRefreshTest.Db db, final String name, final String query) {
        store(db, name, query, query, query.contains(" LIMIT ") ? " FULL REFRESH" : "");
    }

    // the view of a query that an earlier release took: defined by query, whose columns it has, where old stood for now
    private static void older(final ViewRefreshTest.Db db, final String name, final String query, final String now,
            final String old) {
        assertThat(query).contains(now);
        store(db, name, query, query.replace(now, old), " FULL REFRESH");
    }

    private static void store(final ViewRefreshTest.Db db, final String name, final String query, final String text,
            final String refresh) {
        final TableDef def = ((Plan.CreateView) db.plan("CREATE MATERIALIZED VIEW " + name + refresh
                + " PARTITION BY DAY AS " + query)).def();
        final List<ColumnDef> columns = def.columns().stream()
                .map(c -> c.type() == CdbType.BOOLEAN ? c.asNullAsFalse() : c).toList();
        db.store.create(new TableDef(def.name(), columns, def.timestampIndex(), def.partitionBy(), def.dedupKeys(), 0L)
                .withView(new ViewDef(text, def.view().refresh(), def.view().inputs())), false);
    }
}
