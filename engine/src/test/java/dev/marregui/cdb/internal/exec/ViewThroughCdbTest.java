package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;

import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Views as a caller of the database has them, with its refresher at work: a read equals the query on the base tables,
/// whatever was refreshed, dropped or changed before it.
class ViewThroughCdbTest {

    private static final String BY_HOUR = "SELECT ts AS b, max(x) AS m FROM a SAMPLE BY 1h";
    private static final String BY_T2 = "SELECT t2 AS b, x FROM a";
    private static final long SEED = Long.getLong("cdb.viewcdb.seed", System.nanoTime());

    @TempDir
    private Path root;

    /// A view with `FULL REFRESH` answers its query on the rows that are left once a partition is dropped or detached.
    @ParameterizedTest
    @ValueSource(strings = {"DROP", "DETACH"})
    void aFullViewFollowsAPartitionThatGoes(final String change) {
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            final String query = "SELECT ts, v * 2 AS twice FROM t";
            cdb.run("CREATE MATERIALIZED VIEW w FULL REFRESH AS " + query);
            cdb.run("REFRESH MATERIALIZED VIEW w");

            cdb.run("ALTER TABLE t " + change + " PARTITION LIST '2026-02-01'");

            assertThat(cdb.run("SELECT * FROM w").rowCount()).isEqualTo(cdb.run(query).rowCount()).isEqualTo(2);
        }
    }

    /// The buckets a refresh counts are those it computed, months of unequal length too.
    @Test
    void monthsAreCountedAsTheyAre() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE m (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY MONTH");
            for (int month = 2; month <= 12; month++) {
                cdb.run("INSERT INTO m VALUES ('2026-%02d-01', 1)".formatted(month));
            }
            cdb.run("CREATE MATERIALIZED VIEW mm PARTITION BY NONE AS SELECT ts, sum(v) AS s FROM m SAMPLE BY 1M");
            cdb.run("REFRESH MATERIALIZED VIEW mm");

            final CdbResult stats = cdb.run("SELECT sum(refreshed_buckets) FROM materialized_view_stats()");
            assertThat(cdb.run("SELECT * FROM mm").rowCount()).isEqualTo(11);
            assertThat(stats.getLong(0, 0)).isEqualTo(11L);
        }
    }

    /// A view whose bucket has no unit there is, as release 1.16.0 took one, opens, is listed as invalid with what to
    /// do about it, and can be dropped; a read or a refresh of it is refused with that reason, whether its table
    /// has rows or not and also once its query no longer plans; it is listed the same throughout, and its table takes
    /// rows all the same.
    @ParameterizedTest
    @ValueSource(strings = {"", "REFRESH ON CLOSE "})
    void aViewOfAnUnknownUnitIsRefusedByItsUnit(final String refresh) throws IOException {
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            cdb.run("CREATE MATERIALIZED VIEW w " + refresh + "AS SELECT timestamp_floor('1h', ts) AS b, sum(v) AS s"
                    + " FROM t GROUP BY b");
            cdb.run("REFRESH MATERIALIZED VIEW w");
        }
        final Path meta = root.resolve("w").resolve(TableFiles.META);
        final TableDef made = TableFiles.decodeMeta(Files.readString(meta), meta.toString());
        final ViewInput in = made.view().inputs().getFirst();
        Files.writeString(meta, TableFiles.encodeMeta(made.withView(new ViewDef(
                made.view().query().replace("'1h'", "'1-'"), made.view().refresh(),
                List.of(new ViewInput(in.table(), in.mapping(), 1, null, 0, 0))))));
        try (final Cdb cdb = Cdb.open(root)) {
            assertRefusedWithoutUnit(cdb);
            cdb.run("INSERT INTO t VALUES ('2026-02-01T09:30:00Z', 100)");
            assertRefusedWithoutUnit(cdb);
            assertThat(cdb.run("EXPLAIN SELECT * FROM w").rowCount()).isPositive();
            assertListedWithoutUnit(cdb);
            assertThat(cdb.run("SELECT * FROM materialized_view_stats()").rowCount()).isNotNegative();
            assertThat(cdb.run("SELECT max(v) FROM t").getLong(0, 0)).isEqualTo(100L);
            cdb.run("ALTER TABLE t DROP COLUMN v");
            assertRefusedWithoutUnit(cdb);
            cdb.run("TRUNCATE TABLE t");
            assertRefusedWithoutUnit(cdb);
            cdb.run("DROP MATERIALIZED VIEW w");
        }
    }

    /// Rows written into a dropped range make it live again: its bucket is what the query gives.
    @Test
    void rowsWrittenIntoADroppedRangeAreShown() {
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            cdb.run("CREATE MATERIALIZED VIEW d AS SELECT ts, sum(v) AS s FROM t SAMPLE BY 1d");
            cdb.run("REFRESH MATERIALIZED VIEW d");
            cdb.run("ALTER TABLE t DROP PARTITION LIST '2026-02-01'");

            cdb.run("INSERT INTO t VALUES ('2026-02-01T09:00:00Z', 100)");

            assertThat(cdb.run("SELECT * FROM d WHERE ts < '2026-02-02'").getLong(0, 1)).isEqualTo(100L);
        }
    }

    /// A refresh of one range of a view stored whole takes the rows with a NULL time from every read after it.
    @Test
    void aRangeRefreshKeepsRowsWithNoTime() {
        try (final Cdb cdb = Cdb.open(root)) {
            base(cdb);
            cdb.run("CREATE MATERIALIZED VIEW v FULL REFRESH AS " + BY_T2);
            assertThat(rows(cdb, "SELECT x FROM v ORDER BY x")).isEqualTo(rows(cdb, "SELECT x FROM a ORDER BY x"));
            cdb.run("REFRESH MATERIALIZED VIEW v RANGE '2026-06-01' TO '2026-06-02'");
            assertThat(rows(cdb, "SELECT x FROM v ORDER BY x")).isEqualTo(rows(cdb, "SELECT x FROM a ORDER BY x"));
        }
    }

    /// The same with no refresh asked for: a read of one day has the background store that day.
    @Test
    void aReadOfOneDayKeepsRowsWithNoTime() {
        try (final Cdb cdb = Cdb.open(root)) {
            base(cdb);
            cdb.run("CREATE MATERIALIZED VIEW v FULL REFRESH AS " + BY_T2);
            cdb.run("SELECT * FROM v WHERE b >= '2026-06-01' AND b < '2026-06-02'");
            // the refresh the read asked for stores nothing, and says why
            awaitTrue(() -> cdb.run("SELECT reason FROM materialized_views() WHERE reason IS NOT NULL").rowCount()
                    == 1);
            assertThat(rows(cdb, "SELECT x FROM v ORDER BY x")).isEqualTo(rows(cdb, "SELECT x FROM a ORDER BY x"));
        }
    }

    /// Two column changes that leave the query planning, with a restart or a crash after each.
    @Test
    void aColumnOfOtherValuesIsSeenAfterARestart() {
        final String[][] pairs = {{"ALTER TABLE a RENAME COLUMN x TO z", "ALTER TABLE a RENAME COLUMN y TO x"},
                {"ALTER TABLE a DROP COLUMN x", "ALTER TABLE a ADD COLUMN x LONG"},
                {"ALTER TABLE a DROP COLUMN x", "ALTER TABLE a RENAME COLUMN y TO x"}};
        for (int i = 0; i < 24; i++) {
            Path at = root.resolve("p" + i);
            Cdb cdb = Cdb.open(at);
            base(cdb);
            cdb.run("CREATE MATERIALIZED VIEW v AS " + BY_HOUR);
            cdb.run("REFRESH MATERIALIZED VIEW v");
            for (int step = 0; step < 2; step++) {
                cdb.run(pairs[i / 8][step]);
                final int how = i % 8;
                if ((how & 1 << step) != 0) {
                    final Path next = root.resolve("p" + i + "s" + step);
                    if ((how & 4) != 0) {
                        copy(at, next);
                        cdb.close();
                        at = next;
                    } else {
                        cdb.close();
                    }
                    cdb = Cdb.open(at);
                }
            }
            final List<String> want = rows(cdb, "SELECT m FROM (" + BY_HOUR + ") ORDER BY b");
            final List<String> got = rows(cdb, "SELECT m FROM v ORDER BY b");
            assertThat(got).as("case " + i).isEqualTo(want);
            cdb.close();
        }
    }

    /// `max(ts)` under `FULL REFRESH`, as the manual advises, over a table that is still empty.
    @Test
    void aViewOfOneTotalRefreshesOverAnEmptyTable() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE e (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE MATERIALIZED VIEW v FULL REFRESH AS SELECT max(ts) AS b, max(x) AS m FROM e");
            assertThatCode(() -> cdb.run("REFRESH MATERIALIZED VIEW v")).doesNotThrowAnyException();
        }
    }

    /// A left join whose time comes from the right side: a row with no match has no time.
    @Test
    void aViewOfALeftJoinRefreshesWithARowUnmatched() {
        try (final Cdb cdb = Cdb.open(root)) {
            base(cdb);
            cdb.run("CREATE TABLE c (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO c VALUES ('2026-06-01', 1)");
            cdb.run("CREATE MATERIALIZED VIEW v FULL REFRESH AS SELECT c.ts AS b, a.x FROM a LEFT JOIN c ON a.x = c.x");
            assertThatCode(() -> cdb.run("REFRESH MATERIALIZED VIEW v")).doesNotThrowAnyException();
        }
    }

    /// A view with a dirty part answers as a table that holds the rows of its query, where the time order matters.
    @Test
    void aViewStandsWhereATableCan() {
        final List<String> reads = List.of("SELECT * FROM {v}", "SELECT a.ts, a.x, v.m FROM a ASOF JOIN {v} v",
                "SELECT a.ts, a.x, v.m FROM a ASOF JOIN {v} v ON (y)", "SELECT v.b, v.m, a.x FROM {v} v ASOF JOIN a",
                "SELECT v.b, v.m, a.x FROM {v} v ASOF JOIN a ON (y) TOLERANCE 10m",
                "SELECT a.ts, v.m FROM a ASOF JOIN (SELECT b, y, m FROM {v} WHERE m > 3) v ON (y)",
                "SELECT a.ts, v.m FROM a ASOF JOIN {v} v ON (y) WHERE a.ts >= '2026-06-02' AND v.b < '2026-06-03'",
                "SELECT b, sum(m) AS s FROM {v} SAMPLE BY 5h", "SELECT b, sum(m) AS s FROM {v} SAMPLE BY 7h FILL(PREV)",
                "SELECT b, min(m) AS s FROM {v} WHERE b >= '2026-06-01' AND b < '2026-06-05' SAMPLE BY 1h FILL(LINEAR)",
                "SELECT * FROM {v} LATEST ON b PARTITION BY y", "SELECT first(m), last(m), min(b), max(b) FROM {v}",
                "SELECT y, first(m), last(m) FROM {v} GROUP BY y ORDER BY y", "SELECT * FROM {v} LIMIT 5",
                "SELECT * FROM {v} LIMIT -5", "SELECT * FROM {v} WHERE b > '2026-06-02' LIMIT 3",
                "SELECT b, m, lag(m) OVER (PARTITION BY y ORDER BY b) AS w FROM {v}",
                "SELECT * FROM {v} WHERE b IN ('2026-06-01T03:00:00Z', '2026-06-03T00:00:00Z')");
        final String query = "SELECT ts AS b, y, max(x) AS m FROM a SAMPLE BY 1h";
        System.out.println("ViewThroughCdbTest seed=" + SEED);
        final Random random = new Random(SEED);
        final List<String> wrong = new ArrayList<>();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP, x LONG, y LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE t (b TIMESTAMP, y LONG, m LONG) TIMESTAMP(b) PARTITION BY DAY");
            cdb.run("CREATE MATERIALIZED VIEW v REFRESH EVERY 9d AS " + query);
            for (int round = 0; round < 12; round++) {
                final StringBuilder sql = new StringBuilder("INSERT INTO a VALUES ");
                final long day = 1_780_272_000_000_000L + random.nextInt(4) * 86_400_000_000L;
                for (int i = 0; i < 20; i++) {
                    sql.append(i == 0 ? "(" : ", (").append(day + random.nextInt(24 * 60) * 60_000_000L)
                            .append("::TIMESTAMP, ").append(random.nextInt(100)).append(", ").append(random.nextInt(3))
                            .append(')');
                }
                cdb.run(sql.toString());
                cdb.run("TRUNCATE TABLE t");
                cdb.run("INSERT INTO t " + query);
                for (final String read : reads) {
                    final String want = outcome(cdb, read.replace("{v}", "t"));
                    final String got = outcome(cdb, read.replace("{v}", "v"));
                    if (!want.equals(got)) {
                        wrong.add("round " + round + ' ' + read + "\n  " + want + "\n  " + got);
                    }
                }
                if (round % 3 == 0) {
                    cdb.run("REFRESH MATERIALIZED VIEW v");
                }
            }
        }
        assertThat(wrong).isEmpty();
    }

    static void copy(final Path from, final Path to) {
        try (final Stream<Path> files = Files.walk(from)) {
            for (final Path file : files.toList()) {
                Files.copy(file, to.resolve(from.relativize(file).toString()));
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static List<String> rows(final Cdb cdb, final String sql) {
        final CdbResult result = cdb.run(sql);
        final List<String> rows = new ArrayList<>();
        for (int r = 0; r < result.rowCount(); r++) {
            final List<String> row = new ArrayList<>();
            for (int c = 0; c < result.columnCount(); c++) {
                final CdbType type = result.type(c);
                row.add(result.isNull(r, c) ? "null"
                        : type == CdbType.LONG || type == CdbType.TIMESTAMP ? String.valueOf(result.getLong(r, c))
                        : result.getText(r, c));
            }
            rows.add(row.toString());
        }
        return rows;
    }

    private static void assertListedWithoutUnit(final Cdb cdb) {
        assertThat(rows(cdb, "SELECT state, reason FROM materialized_views()")).containsExactly("[invalid, its bucket"
                + " has no unit of time: it can be neither read nor refreshed, drop it and create it again]");
    }

    private static void assertRefusedWithoutUnit(final Cdb cdb) {
        for (final String sql : List.of("SELECT * FROM w", "SELECT count(*) FROM w", "REFRESH MATERIALIZED VIEW w",
                "REFRESH MATERIALIZED VIEW w FULL",
                "SELECT * FROM w WHERE b >= '2026-02-01' AND b < '2026-02-02'")) {
            assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOf(CdbException.class)
                    .hasMessage("cannot read or refresh a materialized view [view=w, reason=its bucket has no unit of"
                            + " time: it can be neither read nor refreshed, drop it and create it again]");
        }
        assertListedWithoutUnit(cdb);
    }

    private static void base(final Cdb cdb) {
        cdb.run("CREATE TABLE a (ts TIMESTAMP, x LONG, y LONG, d DOUBLE, t2 TIMESTAMP) TIMESTAMP(ts)"
                + " PARTITION BY DAY");
        cdb.run("INSERT INTO a VALUES ('2026-06-01T00:00:00Z', 1, 100, 1.5, '2026-06-01'),"
                + " ('2026-06-01T01:00:00Z', 2, 200, 2.5, NULL), ('2026-06-02T01:00:00Z', 3, 300, 3.5, '2026-06-03')");
    }

    private static void create(final Cdb cdb) {
        cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO t VALUES ('2026-02-01T01:00:00Z', 1), ('2026-02-01T02:00:00Z', 2),"
                + " ('2026-02-02T01:00:00Z', 4), ('2026-02-03T01:00:00Z', 8)");
    }

    private static String outcome(final Cdb cdb, final String sql) {
        try {
            return rows(cdb, sql).toString();
        } catch (final CdbException e) {
            return "fails " + e.getMessage();
        }
    }
}
