package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static dev.marregui.cdb.CdbType.LONG;
import static dev.marregui.cdb.CdbType.SYMBOL;
import static dev.marregui.cdb.CdbType.TIMESTAMP;
import static dev.marregui.cdb.CdbType.TIMESTAMP_NS;
import static dev.marregui.cdb.CdbType.VARCHAR;
import static org.assertj.core.api.Assertions.assertThat;

/// Mirrored microsecond and nanosecond tables give the same answers when their instants are exactly equal.
class TimestampNsMirrorTest {

    private static final long DAY_MICROS = 86_400_000_000L;

    @TempDir
    private Path root;

    /// Replays one seeded corpus through both representations, then compares query results and partition names.
    @Test
    void mirrorsSqlAndPartitionLifecycle() {
        final long seed = Long.getLong("cdb.timestampNs.seed", 97L);
        System.out.println("TimestampNsMirrorTest seed=" + seed);
        final Random random = new Random(seed);
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE b (ts TIMESTAMP_NS, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            for (int i = 0; i < 80; i++) {
                final long micros = random.nextInt(-2, 3) * DAY_MICROS + random.nextInt(7);
                final String key = "k" + random.nextInt(3);
                final String rest = ", '" + key + "', " + i + ')';
                cdb.run("INSERT INTO a VALUES (" + micros + rest);
                cdb.run("INSERT INTO b VALUES (" + Timestamps.nanosExact(micros) + rest);
            }
            for (final String select : List.of(
                    "SELECT ts, k, v FROM %1$s ORDER BY ts, v",
                    "SELECT ts, k, v FROM %1$s WHERE ts >= '1969-12-31' AND ts < '1970-01-02' ORDER BY ts, v",
                    "SELECT ts, k, v FROM %1$s WHERE ts IN '1969-12-31' ORDER BY ts, v",
                    "SELECT ts, k, v FROM %1$s LATEST ON ts PARTITION BY k ORDER BY k")) {
                mirror(cdb, select, true, TIMESTAMP, SYMBOL, LONG);
            }
            mirror(cdb, "SELECT l.ts, l.v, r.v FROM %1$s l ASOF JOIN %1$s r ON (k) TOLERANCE 1U ORDER BY l.v",
                    true, TIMESTAMP, LONG, LONG);
            mirror(cdb, "SELECT ts, lag(ts) OVER (PARTITION BY k ORDER BY ts, v) FROM %1$s ORDER BY v",
                    true, TIMESTAMP, TIMESTAMP);
            mirror(cdb, "SELECT k, min(ts), max(ts), count_distinct(ts) FROM %1$s GROUP BY k ORDER BY k",
                    true, SYMBOL, TIMESTAMP, TIMESTAMP, LONG);
            mirror(cdb, "SELECT ts, v FROM %1$s ORDER BY ts DESC, v LIMIT 5", true, TIMESTAMP, LONG);
            comparePartitions(cdb);
            for (final String write : List.of(
                    "UPDATE %1$s SET v = v + 100 WHERE ts IN '1970-01-01'",
                    "DELETE FROM %1$s WHERE ts IN '1969-12-30'",
                    "ALTER TABLE %1$s DROP PARTITION WHERE ts < '1970-01-01'",
                    "ALTER TABLE %1$s SET TTL 1 DAYS")) {
                final long changedInA = cdb.run(write.formatted("a")).updateCount();
                final long changedInB = cdb.run(write.formatted("b")).updateCount();
                assertThat(changedInB).as("%s", write).isEqualTo(changedInA);
                mirror(cdb, "SELECT ts, k, v FROM %1$s ORDER BY ts, v", true, TIMESTAMP, SYMBOL, LONG);
                comparePartitions(cdb);
            }
            assertThat(cdb.run("SELECT count() FROM table_partitions('a')").getLong(0, 0)).isLessThan(3);
        }
    }

    /// Two occupied buckets separated by one empty bucket exercise FILL for every shared time unit.
    @Test
    void mirrorsEveryFilledSampleUnit() {
        final List<String> units = List.of("U", "T", "s", "m", "h", "d", "M", "y");
        final long[] endsMicros = {2, 2000, 2_000_000, 120_000_000, 7_200_000_000L, 2 * DAY_MICROS,
                59 * DAY_MICROS, 730 * DAY_MICROS};
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE b (ts TIMESTAMP_NS, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            for (int i = 0; i < units.size(); i++) {
                final long endMicros = endsMicros[i];
                cdb.run("INSERT INTO a VALUES (0, 3), (" + endMicros + ", 5)");
                cdb.run("INSERT INTO b VALUES (0, 3), (" + Timestamps.nanosExact(endMicros) + ", 5)");
                final String sample = "SELECT ts, sum(v) FROM %1$s SAMPLE BY 1" + units.get(i);
                for (final String table : List.of("a", "b")) {
                    assertThat(cdb.run(sample.formatted(table)).rowCount()).isEqualTo(2);
                    final CdbResult filled = cdb.run(sample.formatted(table) + " FILL(PREV)");
                    assertThat(filled.rowCount()).as("%s on %s", sample, table).isEqualTo(3);
                    assertThat(filled.getLong(1, 1)).isEqualTo(3);
                }
                mirror(cdb, sample + " FILL(PREV)", true, TIMESTAMP, LONG);
                cdb.run("TRUNCATE TABLE a");
                cdb.run("TRUNCATE TABLE b");
            }
        }
    }

    // the store's own catalogue names the partitions its _txn holds; no second reader of _txn is kept here
    private static void comparePartitions(final Cdb cdb) {
        mirror(cdb, "SELECT name, minTimestamp, maxTimestamp FROM table_partitions('%1$s') ORDER BY name",
                false, VARCHAR, TIMESTAMP, TIMESTAMP);
    }

    private static void mirror(
            final Cdb cdb,
            final String sql,
            final boolean nanosTimestamps,
            final CdbType... expectedTypes
    ) {
        final CdbResult micros = cdb.run(sql.formatted("a"));
        final CdbResult nanos = cdb.run(sql.formatted("b"));
        assertThat(nanos.rowCount()).as("%s", sql).isEqualTo(micros.rowCount());
        assertThat(micros.columnCount()).as("%s", sql).isEqualTo(expectedTypes.length);
        assertThat(nanos.columnCount()).as("%s", sql).isEqualTo(expectedTypes.length);
        for (int col = 0; col < expectedTypes.length; col++) {
            final CdbType type = expectedTypes[col];
            final boolean scale = nanosTimestamps && type == TIMESTAMP;
            assertThat(micros.type(col)).as("%s", sql).isEqualTo(type);
            assertThat(nanos.type(col)).as("%s", sql).isEqualTo(scale ? TIMESTAMP_NS : type);
            for (int row = 0; row < micros.rowCount(); row++) {
                assertThat(nanos.isNull(row, col)).as("%s", sql).isEqualTo(micros.isNull(row, col));
                if (!micros.isNull(row, col)) {
                    // a scaled column holds exactly the same instant: no sub-microsecond offset passes
                    final Object expected = scale ? Timestamps.nanosExact(micros.getLong(row, col))
                            : value(micros, row, col);
                    assertThat(value(nanos, row, col)).as("%s row %s column %s", sql, row, col)
                            .isEqualTo(expected);
                }
            }
        }
    }

    private static Object value(final CdbResult result, final int row, final int col) {
        return switch (result.type(col)) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> result.getLong(row, col);
            case SYMBOL, VARCHAR, JSON -> result.getText(row, col);
            case DOUBLE -> result.getDouble(row, col);
            case BOOLEAN -> result.getBoolean(row, col);
            case UUID -> result.getUuid(row, col);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.at(result, row, col);
        };
    }
}
