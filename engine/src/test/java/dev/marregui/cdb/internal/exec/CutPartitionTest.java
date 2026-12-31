package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.internal.store.files.TableFiles;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// A partition that late rows cut into parts answers every statement as the same rows written in time order, in one
/// part: `late` and `ordered` hold the same rows of two days, those of the first enough to be cut.
class CutPartitionTest {

    private static final String COLUMNS = " (ts TIMESTAMP, k SYMBOL, n LONG, d DOUBLE, t VARCHAR) TIMESTAMP(ts)"
            + " PARTITION BY DAY";
    // a row every 400 ms of the first day, 216,000: more than three pieces of the store's 65,536 rows
    private static final int ROWS = 216_000;
    private static final String VALUES = "SELECT CAST(x * 400000 AS TIMESTAMP), 'k' || (x % 7), x, x * 0.5, 't' || x "
            + "FROM long_sequence(" + ROWS + ") WHERE ";
    // the late rows: some near the end, some in the middle, one before all others
    private static final String LATE = "x = 1 OR x % 1000 = 7 AND x > 100000 AND x < 140000 "
            + "OR x > 215000 AND x % 3 = 0";

    @TempDir
    private Path root;

    /// Reads, changes of rows, columns, partitions and formats, and what a reopen finds, each on both tables.
    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE % SET d = -1 WHERE n % 50000 = 3",
        "UPDATE % SET t = 'new' WHERE n = 100007",
        "DELETE FROM % WHERE n = 100007",
        "DELETE FROM % WHERE n < 120000",
        "INSERT INTO % REPLACE WHERE ts >= '1970-01-01T12:00:00Z' AND ts < '1970-01-01T12:01:00Z' "
                + "SELECT '1970-01-01T12:00:30Z'::timestamp, 'r', -5, 0.5, 'replaced' FROM long_sequence(1)",
        "ALTER TABLE % RENAME COLUMN d TO e",
        "ALTER TABLE % DROP COLUMN t",
        "ALTER TABLE % ADD COLUMN more LONG",
        "ALTER TABLE % COMPRESS PARTITION LIST '1970-01-01'",
        "ALTER TABLE % DETACH PARTITION LIST '1970-01-01'",
        "ALTER TABLE % DETACH PARTITION LIST '1970-01-01' TO PARQUET",
        "ALTER TABLE % DROP PARTITION LIST '1970-01-01'",
        "TRUNCATE TABLE %"})
    void answersAsRowsInOrder(final String statement) {
        try (final Cdb cdb = Cdb.open(root)) {
            fill(cdb);
            final long changed = cdb.run(statement.replaceFirst("%", "ordered")).updateCount();
            assertThat(cdb.run(statement.replaceFirst("%", "late")).updateCount()).isEqualTo(changed);
            assertSame(cdb);
            if (statement.contains("DETACH")) {
                assertThat(cdb.run("ALTER TABLE ordered ATTACH PARTITION LIST '1970-01-01'").updateCount()).isOne();
                assertThat(cdb.run("ALTER TABLE late ATTACH PARTITION LIST '1970-01-01'").updateCount()).isOne();
                assertSame(cdb);
            }
            if (statement.contains("TO PARQUET") || statement.startsWith("DELETE")) {
                assertThat(partLines("late")).as("written as one part again").isZero();
            } else if (statement.contains("DETACH")) {
                assertThat(partLines("late")).isGreaterThan(2L);
            }
            // a late row more, into what the statement left
            cdb.run("INSERT INTO ordered (ts, k, n) VALUES ('1970-01-01T13:00:00.000001Z', 'after', 1)");
            cdb.run("INSERT INTO late (ts, k, n) VALUES ('1970-01-01T13:00:00.000001Z', 'after', 1)");
            assertSame(cdb);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertSame(cdb);
        }
    }

    /// A cut day with keys, under a view, stays the same rows as it is compressed, takes a repeated and a new late row
    /// while compressed, is made plain, set aside and brought back, and expires.
    @Test
    void aCompressedKeyedDayUnderAViewAnswersAsRowsInOrder() {
        try (final Cdb cdb = Cdb.open(root)) {
            fill(cdb, " DEDUP UPSERT KEYS(ts, k)");
            for (final String table : List.of("ordered", "late")) {
                cdb.run("CREATE MATERIALIZED VIEW " + table + "_view REFRESH ON READ PARTITION BY DAY AS SELECT ts, k, "
                        + "count() c, sum(n) s FROM " + table + " SAMPLE BY 1m");
            }
            cdb.run("CREATE TABLE asked (ts TIMESTAMP, k SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO asked SELECT CAST(x * 77777777 AS TIMESTAMP), 'k' || (x % 9) "
                    + "FROM long_sequence(1500)");
            assertSameJoined(cdb);
            for (final String statement : List.of(
                    "ALTER TABLE % COMPRESS PARTITION LIST '1970-01-01'",
                    "INSERT INTO % (ts, k, n) VALUES ('1970-01-01T11:06:40Z', 'k5', -1), "
                            + "('1970-01-01T11:06:40.000001Z', 'k5', -2)",
                    "ALTER TABLE % DECOMPRESS PARTITION LIST '1970-01-01'",
                    "ALTER TABLE % DETACH PARTITION LIST '1970-01-01'",
                    "ALTER TABLE % ATTACH PARTITION LIST '1970-01-01'",
                    "ALTER TABLE % SET TTL 1 DAYS",
                    "INSERT INTO % (ts, k, n) VALUES ('1970-01-04T13:00:00Z', 'k5', 1)")) {
                cdb.run(statement.replaceFirst("%", "ordered"));
                cdb.run(statement.replaceFirst("%", "late"));
                assertSame(cdb);
                assertSameJoined(cdb);
            }
            assertThat(cdb.run("SELECT count() FROM late").getLong(0, 0)).as("rows left by the TTL").isOne();
        }
    }

    /// A backup of a cut partition, with a time to live or without, holds its rows; so does one of it detached.
    @Test
    void aBackupHoldsTheRows(@TempDir final Path backups) {
        try (final Cdb cdb = Cdb.open(root)) {
            fill(cdb);
            cdb.run("ALTER TABLE late SET TTL 3 DAYS");
            cdb.run("BACKUP TO '" + backups.resolve("attached") + '\'');
            cdb.run("ALTER TABLE late DETACH PARTITION LIST '1970-01-01'");
            cdb.run("ALTER TABLE ordered DETACH PARTITION LIST '1970-01-01'");
            cdb.run("BACKUP TO '" + backups.resolve("detached") + '\'');
        }
        try (final Cdb cdb = Cdb.open(backups.resolve("attached"))) {
            assertSame(cdb);
        }
        try (final Cdb cdb = Cdb.open(backups.resolve("detached"))) {
            assertSame(cdb);
            cdb.run("ALTER TABLE late ATTACH PARTITION LIST '1970-01-01'");
            cdb.run("ALTER TABLE ordered ATTACH PARTITION LIST '1970-01-01'");
            assertSame(cdb);
        }
    }

    private void fill(final Cdb cdb) {
        fill(cdb, "");
    }

    private void fill(final Cdb cdb, final String keys) {
        cdb.run("CREATE TABLE ordered" + COLUMNS + keys);
        cdb.run("CREATE TABLE late" + COLUMNS + keys);
        cdb.run("INSERT INTO ordered " + VALUES + "true");
        cdb.run("INSERT INTO late " + VALUES + "NOT (" + LATE + ')');
        cdb.run("INSERT INTO late " + VALUES + '(' + LATE + ") AND x > 130000");
        cdb.run("INSERT INTO late " + VALUES + '(' + LATE + ") AND x <= 130000");
        for (final String table : List.of("ordered", "late")) {
            cdb.run("INSERT INTO " + table + " VALUES ('1970-01-02T10:00:00Z', 'k', 1, 1, 't')");
        }
        assertSame(cdb);
        assertThat(folders("late")).as("parts of the first day").isGreaterThan(2L);
        assertThat(folders("ordered")).isOne();
    }

    // the lines of the table's _txn that an older cdb refuses, one per part of a cut partition
    private long partLines(final String table) {
        try (final Stream<String> lines = Files.lines(root.resolve(table).resolve(TableFiles.TXN))) {
            return lines.filter(line -> line.startsWith("@part=")).count();
        } catch (final IOException e) {
            throw new IllegalStateException("cannot read _txn [table=" + table + ']', e);
        }
    }

    // the folders of the first day's versions
    private long folders(final String table) {
        try (final Stream<Path> versions = Files.list(root.resolve(table))) {
            return versions.filter(v -> v.getFileName().toString().startsWith("1970-01-01.")).count();
        } catch (final IOException e) {
            throw new IllegalStateException("cannot list table [table=" + table + ']', e);
        }
    }

    // the view over each table, and each table as the one looked up by time
    private static void assertSameJoined(final Cdb cdb) {
        for (final String query : List.of("SELECT * FROM %_view ORDER BY ts, k",
                "SELECT count(), sum(b.n) FROM asked a ASOF JOIN % b ON (k)")) {
            assertThat(rows(cdb.run(query.replace("%", "late")))).as(query)
                    .isEqualTo(rows(cdb.run(query.replace("%", "ordered"))));
        }
    }

    private static void assertSame(final Cdb cdb) {
        for (final String query : List.of(
                "SELECT count(), sum(n), min(ts), max(ts), min(k), max(k) FROM %",
                "SELECT * FROM % WHERE n % 9973 = 1 OR n < 0 OR n >= 100000 AND n < 100020",
                "SELECT * FROM % LIMIT 3",
                "SELECT * FROM % LIMIT -3",
                "SELECT * FROM % WHERE ts >= '1970-01-01T13:00:00Z' LIMIT 3",
                "SELECT ts, k, count(), sum(n) FROM % SAMPLE BY 6h ORDER BY ts, k",
                "SELECT k, ts, n FROM % LATEST ON ts PARTITION BY k ORDER BY k",
                "SELECT count() FROM (SELECT n, lag(ts) OVER (ORDER BY ts) p, ts FROM % LIMIT 150000) WHERE p > ts",
                "SELECT name, minTimestamp, maxTimestamp, numRows, active, state, format FROM table_partitions('%')")) {
            assertThat(rows(cdb.run(query.replace("FROM %", "FROM late").replace("'%'", "'late'")))).as(query)
                    .isEqualTo(rows(cdb.run(query.replace("FROM %", "FROM ordered").replace("'%'", "'ordered'"))));
        }
    }
}
