package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What every part of a query answers for a BOOLEAN that is NULL. A comparison with it is NULL, as for any type, and
/// `NOT`, `AND` and `OR` are three-valued; a test that is NULL takes no row and no branch.
class NullBooleanSqlTest {

    // three frames, so a pool of workers shares each scan
    private static final int BIG_ROWS = 2 * Frames.FRAME_ROWS + 3_000;
    private static final long DAY_MICROS = 86_400_000_000L;
    private static final long NOW_MICROS = 1_793_491_200_000_000L;
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    @TempDir
    private Path root;

    private Cdb cdb;

    @BeforeEach
    void writeTable() {
        cdb = Cdb.open(root.resolve("small"));
        cdb.run("CREATE TABLE t (ts TIMESTAMP, k LONG, alarm BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO t VALUES ('2026-11-15T00:00:00Z', 1, true), ('2026-11-15T01:00:00Z', 2, false),"
                + " ('2026-11-15T02:00:00Z', 3, NULL)");
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// The newest buckets read first give the rows the whole scan gives, NULL first and last in each bucket, from a
    /// table and from a materialised view of it. Of 60 days the short read may take a quarter, which two buckets fit.
    @ParameterizedTest
    @CsvSource({"d, alarm", "v, a"})
    void theLatestBucketsKeepNull(final String from, final String column) {
        writeDays(60);
        cdb.run("CREATE MATERIALIZED VIEW v AS SELECT ts, last(alarm) a FROM d SAMPLE BY 1h");
        cdb.run("REFRESH MATERIALIZED VIEW v");
        final String sample = "SELECT ts, first(" + column + ") f, last(" + column + ") l, count(" + column
                + ") c, count_if(NOT " + column + ") n FROM " + from + " SAMPLE BY 1d ORDER BY ts";

        assertThat(cdb.explain(sample + " DESC LIMIT 2")).contains("latest=2");
        final List<String> all = rows(cdb.run(sample));
        assertThat(all).hasSize(60).last().asString().endsWith("|||1|0");
        assertThat(rows(cdb.run(sample + " DESC LIMIT 2"))).containsExactly(all.get(59), all.get(58));
    }

    /// A time range the scan takes over leaves the test of a BOOLEAN beside it as it was.
    @ParameterizedTest
    @CsvSource({"alarm, 2", "NOT alarm, 2", "alarm != true, 2", "alarm IS NOT TRUE, 10", "alarm IS NULL, 8",
        "NOT alarm AND k > 0.5, 2", "alarm = false OR alarm IS NULL, 10"})
    void aTimeRangeBesideATestOfNull(final String test, final long expected) {
        writeDays(8);

        assertThat(cdb.run("SELECT count() FROM d WHERE ts >= '2026-11-05' AND (" + test + ')').getLong(0, 0))
                .isEqualTo(expected);
    }

    /// One expression over `alarm` true, false and NULL, in this order.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "alarm; true; false; ''",
            "alarm IS NULL; false; false; true",
            "alarm IS NOT NULL; true; true; false",
            "alarm = true; true; false; ''",
            "alarm = false; false; true; ''",
            "alarm = NULL; ''; ''; ''",
            "alarm != true; false; true; ''",
            "alarm != false; true; false; ''",
            "alarm != NULL; ''; ''; ''",
            "alarm IS DISTINCT FROM true; false; true; true",
            "alarm IS NOT DISTINCT FROM NULL; false; false; true",
            "alarm IS TRUE; true; false; false",
            "alarm IS NOT FALSE; true; false; true",
            "alarm IS UNKNOWN; false; false; true",
            "alarm = alarm; true; true; ''",
            "alarm IN (true); true; false; ''",
            "alarm IN (false, NULL); ''; true; ''",
            "alarm NOT IN (true); false; true; ''",
            "NOT alarm; false; true; ''",
            "NOT NOT alarm; true; false; ''",
            "NOT (alarm = false); true; false; ''",
            "NOT (alarm != true); true; false; ''",
            "alarm AND false; false; false; false",
            "alarm AND true; true; false; ''",
            "alarm AND NULL; ''; false; ''",
            "alarm OR true; true; true; true",
            "alarm OR false; true; false; ''",
            "alarm OR NULL; true; ''; ''",
            "alarm OR NOT alarm; true; true; ''",
            "alarm AND NOT alarm; false; false; ''",
            "NOT (alarm AND k > 0); false; true; ''",
            "NOT alarm OR NOT (k > 0); false; true; ''",
            "NOT (alarm OR k > 9); false; true; ''",
            "CASE WHEN alarm THEN 'on' ELSE 'off' END; on; off; off",
            "CASE WHEN NOT alarm THEN 'off' ELSE 'on' END; on; off; on",
            "CASE WHEN k > 9 THEN alarm END; ''; ''; ''",
            "CASE WHEN k > 0 THEN alarm ELSE true END; true; false; ''",
            "CASE WHEN k > 2 THEN false ELSE alarm END; true; false; false",
            "coalesce(alarm, false); true; false; false",
            "coalesce(alarm, true); true; false; true",
            "coalesce(alarm, NULL); true; false; ''",
            "alarm::LONG; 1; 0; ''",
            "alarm::DOUBLE; 1.0; 0.0; ''",
            "alarm::VARCHAR; true; false; ''",
            "alarm::VARCHAR IS NULL; false; false; true",
            "alarm::VARCHAR::BOOLEAN; true; false; ''",
            "alarm::LONG::BOOLEAN; true; false; ''",
            "alarm::DOUBLE::BOOLEAN; true; false; ''",
            "NULL::BOOLEAN; ''; ''; ''",
            "('yes')::BOOLEAN; true; true; true",
            "('x' || alarm); xtrue; xfalse; ''",
            "alarm || 'x'; truex; falsex; ''",
            "concat('a', alarm, 'b'); atrueb; afalseb; ab",
            "length(alarm::VARCHAR); 4; 5; ''"
    })
    void expressionOverTrueFalseAndNull(
            final String expression, final String onTrue, final String onFalse, final String onNull) {
        assertThat(rows(cdb.run("SELECT " + expression + " v FROM t ORDER BY k")))
                .containsExactly(onTrue, onFalse, onNull);
    }

    /// A row is taken only where its test is true: `WHERE`, `HAVING` and the `ON` of a join, over the same tests.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "x; 1", "NOT x; 2", "x IS NULL; 3", "x = false; 2", "x != true; 2", "x IS NOT TRUE; 2,3", "x OR k > 2; 1,3",
            "NOT (x AND k > 0); 2", "NOT (x AND k > 9); 1,2,3", "x IN (true, NULL); 1", "x OR NOT x; 1,2",
            "NOT (NOT x); 1"})
    void nullTestTakesNoRow(final String test, final String keys) {
        final String[] expected = keys.split(",");
        final String onT = test.replace("x", "t.alarm").replace("k", "t.k");
        assertThat(rows(cdb.run("SELECT k FROM t WHERE " + onT))).containsExactlyInAnyOrder(expected);
        assertThat(rows(cdb.run("SELECT k FROM t GROUP BY k HAVING " + test.replace("x", "first(alarm)"))))
                .containsExactlyInAnyOrder(expected);
        assertThat(rows(cdb.run("SELECT t.k FROM t JOIN t b ON t.k = b.k AND (" + onT + ')')))
                .containsExactlyInAnyOrder(expected);
        assertThat(rows(cdb.run("SELECT t.k FROM t LEFT JOIN t b ON t.k = b.k AND (" + onT
                + ") WHERE b.k IS NOT NULL"))).containsExactlyInAnyOrder(expected);
    }

    /// NULL is a key of its own for `GROUP BY`, `DISTINCT`, `UNION`, `LATEST ON` and a window's partition.
    @Test
    void nullIsItsOwnKey() {
        cdb.run("INSERT INTO t VALUES ('2026-11-15T03:00:00Z', 4, NULL), ('2026-11-15T04:00:00Z', 5, false)");
        assertThat(rows(cdb.run("SELECT alarm, count() c, sum(k) s FROM t GROUP BY alarm")))
                .containsExactlyInAnyOrder("true|1|1", "false|2|7", "|2|7");
        assertThat(rows(cdb.run("SELECT DISTINCT alarm FROM t"))).containsExactlyInAnyOrder("true", "false", "");
        assertThat(rows(cdb.run("SELECT alarm FROM t WHERE k > 1 UNION SELECT NULL::BOOLEAN")))
                .containsExactlyInAnyOrder("false", "");
        assertThat(rows(cdb.run("SELECT alarm FROM t WHERE k = 3 UNION ALL SELECT false")))
                .containsExactlyInAnyOrder("", "false");
        assertThat(rows(cdb.run("SELECT k, alarm FROM t LATEST ON ts PARTITION BY alarm")))
                .containsExactlyInAnyOrder("1|true", "4|", "5|false");
        assertThat(rows(cdb.run("SELECT k, count() OVER (PARTITION BY alarm) c FROM t ORDER BY k")))
                .containsExactly("1|1", "2|2", "3|2", "4|2", "5|2");
    }

    /// False sorts before true, and true before NULL; descending turns the order round.
    @Test
    void nullSortsLast() {
        assertThat(rows(cdb.run("SELECT alarm FROM t ORDER BY alarm"))).containsExactly("false", "true", "");
        assertThat(rows(cdb.run("SELECT alarm FROM t ORDER BY alarm DESC"))).containsExactly("", "true", "false");
        assertThat(rows(cdb.run("SELECT alarm FROM t ORDER BY alarm LIMIT 1"))).containsExactly("false");
        assertThat(rows(cdb.run("SELECT alarm FROM t ORDER BY alarm DESC LIMIT 2"))).containsExactly("", "true");
        assertThat(rows(cdb.run("SELECT k, row_number() OVER (ORDER BY alarm) r FROM t ORDER BY k")))
                .containsExactly("1|2", "2|1", "3|3");
    }

    /// `count` and `count(DISTINCT)` leave NULL out, a conditional count takes no NULL test, and `first` and `last`
    /// answer the NULL of their row.
    @Test
    void aggregatesOfNull() {
        assertThat(rows(cdb.run("SELECT count() a, count(alarm) b, count(DISTINCT alarm) c, count_distinct(alarm) d,"
                + " count_if(alarm) e, count_if(NOT alarm) f, first(alarm) g, last(alarm) h FROM t")))
                .containsExactly("3|2|2|2|1|1|true|");
        assertThat(rows(cdb.run("SELECT count(alarm) b, count(DISTINCT alarm) c, first(alarm) g FROM t WHERE k = 3")))
                .containsExactly("0|0|");
    }

    /// `min` and `max` take no BOOLEAN, NULL or not.
    @ParameterizedTest
    @ValueSource(strings = {"min", "max"})
    void noOrderAggregateOfBoolean(final String name) {
        assertThatThrownBy(() -> cdb.run("SELECT " + name + "(alarm) FROM t")).isInstanceOf(CdbException.class);
    }

    /// An empty bucket of `SAMPLE BY` answers what its `FILL` says, and a bucket whose value is NULL keeps it.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "''; true,false,,true", "FILL(NONE); true,false,,true", "FILL(NULL); true,false,,,true",
            "FILL(PREV); true,false,,,true", "FILL(LINEAR); true,false,,,true", "FILL(1); true,false,,,true"})
    void sampleByFills(final String fill, final String expected) {
        cdb.run("INSERT INTO t VALUES ('2026-11-15T04:00:00Z', 5, true)");
        assertThat(rows(cdb.run("SELECT first(alarm) a FROM t SAMPLE BY 1h " + fill)))
                .containsExactly(expected.split(",", -1));
    }

    /// A bucket filled from one that holds false answers false: only the row's own NULL is NULL.
    @Test
    void fillRepeatsThePreviousValue() {
        cdb.run("INSERT INTO t VALUES ('2026-11-15T04:00:00Z', 5, false), ('2026-11-15T06:00:00Z', 7, NULL)");
        assertThat(rows(cdb.run("SELECT last(alarm) a FROM t SAMPLE BY 1h FILL(PREV)")))
                .containsExactly("true", "false", "", "", "false", "false", "");
    }

    /// The window functions carry a NULL value, answer NULL where there is no row, and count values only.
    @Test
    void windowFunctionsKeepNull() {
        assertThat(rows(cdb.run("SELECT k, lag(alarm) OVER (ORDER BY ts) a,"
                + " first_value(alarm) OVER (ORDER BY ts DESC) b,"
                + " count(alarm) OVER (ORDER BY ts) c FROM t ORDER BY k")))
                .containsExactly("1|||1", "2|true||2", "3|false||2");
    }

    /// A join without a match answers NULL, whose comparison is NULL too; NULL keys match nothing.
    @Test
    void joinsWithoutAMatchAnswerNull() {
        cdb.run("CREATE TABLE r (ts TIMESTAMP, k LONG, alarm BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO r VALUES ('2026-11-15T00:30:00Z', 2, false), ('2026-11-15T01:30:00Z', 3, NULL)");
        assertThat(rows(cdb.run("SELECT t.k, r.alarm, r.alarm IS NULL n, r.alarm = false f, NOT r.alarm o"
                + " FROM t LEFT JOIN r ON t.k = r.k ORDER BY t.k")))
                .containsExactly("1||true||", "2|false|false|true|true", "3||true||");
        assertThat(rows(cdb.run("SELECT t.k, r.k, r.alarm FROM t ASOF JOIN r ORDER BY t.k")))
                .containsExactly("1||", "2|2|false", "3|3|");
        assertThat(rows(cdb.run("SELECT t.k, r.k FROM t JOIN r ON t.alarm = r.alarm")))
                .containsExactly("2|2");
    }

    /// `IN (SELECT …)` never finds a NULL, and its opposite is true of no row once the subquery answers one.
    @Test
    void inSubqueryNeverMatchesNull() {
        assertThat(rows(cdb.run("SELECT k FROM t WHERE alarm IN (SELECT alarm FROM t WHERE k > 1) ORDER BY k")))
                .containsExactly("2");
        assertThat(rows(cdb.run("SELECT k FROM t WHERE alarm NOT IN (SELECT alarm FROM t WHERE k < 2) ORDER BY k")))
                .containsExactly("2");
        assertThat(rows(cdb.run("SELECT k FROM t WHERE alarm NOT IN (SELECT alarm FROM t WHERE k > 2) ORDER BY k")))
                .isEmpty();
    }

    /// A JSON member that is missing or null reads as NULL, one that is there as its value.
    @Test
    void missingJsonMemberIsNull() {
        cdb.run("CREATE TABLE j (ts TIMESTAMP, doc JSON) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO j VALUES ('2026-11-15T00:00:00Z', '{\"on\":true}'), ('2026-11-15T01:00:00Z',"
                + " '{\"on\":false}'), ('2026-11-15T02:00:00Z', '{\"on\":null}'), ('2026-11-15T03:00:00Z', '{}'),"
                + " ('2026-11-15T04:00:00Z', NULL)");
        assertThat(rows(cdb.run("SELECT (doc ->> 'on')::BOOLEAN v, NOT (doc ->> 'on')::BOOLEAN w FROM j")))
                .containsExactly("true|false", "false|true", "|", "|", "|");
        assertThat(rows(cdb.run("SELECT count() c FROM j WHERE NOT (doc ->> 'on')::BOOLEAN"))).containsExactly("1");
    }

    /// `UPDATE` sets NULL, replaces NULL, and counts a row whose test is NULL out.
    @Test
    void updateToAndFromNull() {
        cdb.run("UPDATE t SET alarm = NULL WHERE k = 1");
        assertThat(rows(cdb.run("SELECT k, alarm FROM t ORDER BY k"))).containsExactly("1|", "2|false", "3|");
        cdb.run("UPDATE t SET alarm = true WHERE NOT alarm");
        assertThat(rows(cdb.run("SELECT k, alarm FROM t ORDER BY k"))).containsExactly("1|", "2|true", "3|");
        cdb.run("UPDATE t SET alarm = false WHERE alarm IS NULL");
        assertThat(rows(cdb.run("SELECT k, alarm FROM t ORDER BY k"))).containsExactly("1|false", "2|true", "3|false");
        cdb.run("UPDATE t SET alarm = CASE WHEN k > 1 THEN NOT alarm END");
        assertThat(rows(cdb.run("SELECT k, alarm FROM t ORDER BY k"))).containsExactly("1|", "2|false", "3|true");
    }

    /// `INSERT … SELECT` copies a NULL and what an expression over it answers, and a column it leaves out is NULL.
    @Test
    void insertSelectCopiesNull() {
        cdb.run("CREATE TABLE c (ts TIMESTAMP, alarm BOOLEAN, off BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO c SELECT ts, alarm, NOT alarm FROM t");
        cdb.run("INSERT INTO c (ts) SELECT ts + 1 FROM t WHERE k = 1");
        assertThat(rows(cdb.run("SELECT alarm, off FROM c"))).containsExactly("true|false", "|", "false|true", "|");
    }

    /// Over more rows than a frame, whose alarms go true, false, NULL in turn, each plan answers the same on one thread
    /// and on a pool, and the answer is the one counted by hand.
    @Test
    void manyRowsAnswerTheSameSerialAndParallel() {
        final int nulls = BIG_ROWS / 3;
        final int falses = (BIG_ROWS + 1) / 3;
        final int trues = BIG_ROWS - nulls - falses;
        try (final Store store = Store.open(root.resolve("big")); final QueryPool pool = QueryPool.of(3)) {
            store.create(new TableDef("big", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("n", CdbType.LONG), new ColumnDef("alarm", CdbType.BOOLEAN)), 0, PartitionBy.DAY,
                    List.of(), 0L), false);
            try (final TableWriter writer = store.writer("big", WAIT_MILLIS)) {
                for (int i = 0; i < BIG_ROWS; i++) {
                    writer.newRow(NOW_MICROS + i * 2 * DAY_MICROS / BIG_ROWS);
                    writer.putLong(1, i);
                    if (i % 3 != 2) {
                        writer.putBoolean(2, i % 3 == 0);
                    }
                    writer.endRow();
                }
                writer.commit();
            }
            final long[][] grouped = answer(store, pool, "SELECT alarm, count() c, count(alarm) v, first(alarm) f,"
                    + " last(alarm) l FROM big GROUP BY alarm ORDER BY alarm");
            assertThat(grouped[0]).containsExactly(0, 1, Vector.NULL_BOOLEAN);
            assertThat(grouped[1]).containsExactly(falses, trues, nulls);
            assertThat(grouped[2]).containsExactly(falses, trues, 0);
            assertThat(grouped[3]).containsExactly(0, 1, Vector.NULL_BOOLEAN);
            assertThat(grouped[4]).containsExactly(0, 1, Vector.NULL_BOOLEAN);
            assertThat(answer(store, pool, "SELECT DISTINCT alarm FROM big")[0])
                    .containsExactlyInAnyOrder(1, 0, Vector.NULL_BOOLEAN);
            assertThat(answer(store, pool, "SELECT count() c FROM big WHERE alarm")[0]).containsExactly(trues);
            assertThat(answer(store, pool, "SELECT count() c FROM big WHERE NOT alarm")[0]).containsExactly(falses);
            assertThat(answer(store, pool, "SELECT count() c FROM big WHERE alarm != true")[0])
                    .containsExactly(falses);
            assertThat(answer(store, pool, "SELECT count() c FROM big WHERE alarm IS DISTINCT FROM true")[0])
                    .containsExactly(falses + nulls);
            assertThat(answer(store, pool, "SELECT count() c FROM big WHERE alarm IS NULL")[0]).containsExactly(nulls);
            assertThat(answer(store, pool, "SELECT NOT alarm a FROM big")[0]).containsExactly(IntStream
                    .range(0, BIG_ROWS).mapToLong(i -> i % 3 == 2 ? Vector.NULL_BOOLEAN : i % 3).toArray());
            final long[] ascending = answer(store, pool, "SELECT alarm, n FROM big ORDER BY alarm, n")[0];
            final long[] descending = answer(store, pool, "SELECT alarm, n FROM big ORDER BY alarm DESC, n")[0];
            assertThat(ascending).containsExactly(IntStream.range(0, BIG_ROWS)
                    .mapToLong(i -> i < falses ? 0 : i < falses + trues ? 1 : Vector.NULL_BOOLEAN).toArray());
            assertThat(descending).containsExactly(IntStream.range(0, BIG_ROWS)
                    .mapToLong(i -> i < nulls ? Vector.NULL_BOOLEAN : i < nulls + trues ? 1 : 0).toArray());
        }
    }

    // the cells of each column, the same from the serial plan and from the pool's
    private static long[][] answer(final Store store, final QueryPool pool, final String sql) {
        final Plan plan = ParallelRows.plan(store, sql, NOW_MICROS);
        final ParallelRows.Answer serial = ParallelRows.drain(SerialPlans.open(plan, store, NOW_MICROS));
        final ParallelRows.Answer parallel = ParallelRows.drain(
                Executor.open(plan, store, NOW_MICROS, new QueryContext(null, pool)));
        assertThat(parallel.differenceFrom(serial, false)).as(sql).isNull();
        return parallel.bits();
    }

    // days of three rows from 2026-11-01 on: NULL, true on an even day and false on an odd one, NULL
    private void writeDays(final int days) {
        cdb.run("CREATE TABLE d (ts TIMESTAMP, k LONG, alarm BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
        final StringBuilder values = new StringBuilder();
        for (int day = 1; day <= days; day++) {
            final long at = NOW_MICROS + (day - 1) * DAY_MICROS;
            values.append(day == 1 ? "(" : ", (").append(at).append(", 1, NULL), (").append(at + 3_600_000_000L)
                    .append(", 1, ").append(day % 2 == 0).append("), (").append(at + 7_200_000_000L)
                    .append(", 1, NULL)");
        }
        cdb.run("INSERT INTO d VALUES " + values);
    }
}
