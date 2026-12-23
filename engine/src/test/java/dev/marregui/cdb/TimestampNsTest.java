package dev.marregui.cdb;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.store.schema.PartitionBy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Designated nanosecond timestamps through SQL, including their sub-microsecond precision on disk.
class TimestampNsTest {

    @TempDir
    private Path root;

    /// Adjacent timestamps survive dedup, sort in both directions and remain distinguishable in query operators.
    @Test
    void distinguishesAdjacentNanoseconds() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("""
                    CREATE TABLE ticks (ts TIMESTAMP_NS, sym SYMBOL, v LONG)
                    TIMESTAMP(ts) PARTITION BY DAY DEDUP UPSERT KEYS(ts, sym)
                    """);
            cdb.run("INSERT INTO ticks VALUES (-999, 'a', 2), (-1000, 'a', 1), (-998, 'a', 3)");
            cdb.run("INSERT INTO ticks VALUES (-999, 'a', 20)");
            assertThat(longs(cdb.run("SELECT v FROM ticks"))).containsExactly(1L, 20L, 3L);
            assertThat(longs(cdb.run("SELECT v FROM ticks ORDER BY ts DESC LIMIT 2"))).containsExactly(3L, 20L);
            assertThat(longs(cdb.run("SELECT v FROM ticks WHERE ts = '1969-12-31T23:59:59.999999001Z'")))
                    .containsExactly(20L);
            assertThat(longs(cdb.run("SELECT v FROM ticks WHERE ts IN '1969-12-31T23:59:59.999999001Z'")))
                    .containsExactly(20L);
            assertThat(longs(cdb.run("SELECT v FROM ticks WHERE ts >= (-1)::TIMESTAMP AND ts < -998")))
                    .containsExactly(1L, 20L);
            assertThat(longs(cdb.run("SELECT v FROM ticks LATEST ON ts PARTITION BY sym"))).containsExactly(3L);
            assertThat(longs(cdb.run("SELECT lag(v, 1, 0) OVER (ORDER BY ts) FROM ticks")))
                    .containsExactly(0L, 1L, 20L);
            assertThat(longs(cdb.run("SELECT lag(ts, 1, '1969-12-31T23:59:59.999998Z'::TIMESTAMP)"
                    + " OVER (ORDER BY ts) FROM ticks")))
                    .containsExactly(-2000L, -1000L, -999L);
            final CdbResult buckets = cdb.run("SELECT ts, sum(v) FROM ticks SAMPLE BY 1n");
            assertThat(buckets.type(0)).isEqualTo(CdbType.TIMESTAMP_NS);
            assertThat(buckets.timestampIndex()).isZero();
            assertThat(longs(buckets)).containsExactly(-1000L, -999L, -998L);
            final CdbResult microBucket = cdb.run("SELECT ts, sum(v) FROM ticks SAMPLE BY 1U");
            assertThat(longs(microBucket)).containsExactly(-1000L);
            assertThat(microBucket.getLong(0, 1)).isEqualTo(24L);
            assertThat(longs(cdb.run("SELECT r.v FROM ticks l ASOF JOIN ticks r ON (sym)")))
                    .containsExactly(1L, 20L, 3L);

            cdb.run("CREATE TABLE micros (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO micros VALUES (-2, 4), (-1, 8), (0, 16)");
            assertThat(longs(cdb.run("SELECT r.v FROM ticks l ASOF JOIN micros r TOLERANCE 1U")))
                    .containsExactly(8L, 8L, 8L);
            assertThat(longs(cdb.run("SELECT r.v FROM micros l ASOF JOIN ticks r TOLERANCE 1U")))
                    .containsExactly(null, 1L, 3L);
            assertThatThrownBy(() -> cdb.run("SELECT ts, sum(v) FROM micros SAMPLE BY 1n"))
                    .isInstanceOf(CdbException.class);
        }
    }

    /// The last nanosecond belongs to the old partition and midnight belongs to the new one, including before 1970.
    @Test
    void partitionsAtMidnightBeforeAndAfterEpoch() {
        final String[] midnights = {"1968-01-01", "1970-01-01", "2024-01-01"};
        final String[] mondays = {"1968-01-01", "1969-12-29", "2024-01-01"};
        final String[] starts = {"1967-12-31", "1969-12-31", "2023-12-31"};
        try (final Cdb cdb = Cdb.open(root)) {
            for (final PartitionBy by : PartitionBy.values()) {
                final String table = "ticks_" + by.name();
                cdb.run("CREATE TABLE " + table + " (ts TIMESTAMP_NS, v LONG) TIMESTAMP(ts) PARTITION BY " + by);
                for (int i = 0; i < midnights.length; i++) {
                    final String midnight = by == PartitionBy.WEEK ? mondays[i] : midnights[i];
                    final long nanos = ChronoUnit.NANOS.between(Instant.EPOCH,
                            Instant.parse(midnight + "T00:00:00Z"));
                    cdb.run("INSERT INTO " + table + " VALUES (" + (nanos - 1) + ", " + (i * 2)
                            + "), (" + nanos + ", " + (i * 2 + 1) + ")");
                }
                assertThat(longs(cdb.run("SELECT v FROM " + table))).containsExactly(0L, 1L, 2L, 3L, 4L, 5L);
                if (by == PartitionBy.NONE) {
                    assertThat(cdb.run("SELECT name FROM table_partitions('" + table + "')").rowCount()).isOne();
                    continue;
                }
                for (int i = 0; i < midnights.length; i++) {
                    final String before = switch (by) {
                        case HOUR -> starts[i] + "T23";
                        case DAY -> starts[i];
                        case WEEK -> List.of("1967-W52", "1969-W52", "2023-W52").get(i);
                        case MONTH -> starts[i].substring(0, 7);
                        case YEAR -> starts[i].substring(0, 4);
                        case NONE -> throw new AssertionError(by);
                    };
                    final String after = switch (by) {
                        case HOUR -> midnights[i] + "T00";
                        case DAY -> midnights[i];
                        case WEEK -> List.of("1968-W01", "1970-W01", "2024-W01").get(i);
                        case MONTH -> midnights[i].substring(0, 7);
                        case YEAR -> midnights[i].substring(0, 4);
                        case NONE -> throw new AssertionError(by);
                    };
                    final CdbResult partition = cdb.run("SELECT minTimestamp, maxTimestamp FROM table_partitions('"
                            + table + "') WHERE name IN ('" + before + "', '" + after + "') ORDER BY name");
                    final String midnight = by == PartitionBy.WEEK ? mondays[i] : midnights[i];
                    final long micros = ChronoUnit.MICROS.between(Instant.EPOCH,
                            Instant.parse(midnight + "T00:00:00Z"));
                    assertThat(longs(partition)).as("%s around %s", by, midnight).containsExactly(micros - 1, micros);
                    assertThat(partition.type(0)).isEqualTo(CdbType.TIMESTAMP);
                    assertThat(partition.getLong(0, 1)).isEqualTo(micros - 1);
                    assertThat(partition.getLong(1, 1)).isEqualTo(micros);
                }
            }
        }
    }

    /// ASOF respects chronology and the tolerance on both sides of the nanosecond range.
    @Test
    void joinsAcrossTheWholeMicrosecondRange() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS, id LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE b (ts TIMESTAMP, id LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES (-9223372036854775807, 1), (-999, 2), (9223372036854775807, 3)");
            cdb.run("INSERT INTO b VALUES (-9223373036854776, 4), (-2, 5), (0, 6), (9223373036854776, 7)");
            assertThat(longs(cdb.run("SELECT r.id FROM a l ASOF JOIN b r TOLERANCE 1U")))
                    .containsExactly(null, null, null);
            assertThat(longs(cdb.run("SELECT r.id FROM b l ASOF JOIN a r TOLERANCE 1U")))
                    .containsExactly(null, null, 2L, null);
            assertThat(longs(cdb.run("SELECT r.id FROM a l ASOF JOIN b r TOLERANCE 2U WHERE l.id = 2")))
                    .containsExactly(5L);
            assertThat(longs(cdb.run("SELECT r.id FROM a l ASOF JOIN b r WHERE l.id = 3"))).containsExactly(6L);
            assertThat(longs(cdb.run("SELECT r.id FROM b l ASOF JOIN a r WHERE l.id = 4")))
                    .containsExactly((Long) null);
        }
    }

    /// Numeric and linear fills keep the low bits and the smallest finite timestamp.
    @Test
    void fillsTimestampAggregatesInLongs() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS, v TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES (0, 1700000000000000001), (2, 1700000000000000005)");
            for (final String fill : List.of("1700000000000000001", "LINEAR")) {
                final CdbResult result = cdb.run("SELECT min(v) FROM a SAMPLE BY 1n FILL(" + fill + ")");
                assertThat(result.type(0)).isEqualTo(CdbType.TIMESTAMP_NS);
                assertThat(longs(result)).containsExactly(1700000000000000001L,
                        "LINEAR".equals(fill) ? 1700000000000000003L : 1700000000000000001L, 1700000000000000005L);
            }
            cdb.run("UPDATE a SET v = -9223372036854775807");
            for (final String fill : List.of("-9223372036854775807", "LINEAR")) {
                assertThat(longs(cdb.run("SELECT min(v) FROM a SAMPLE BY 1n FILL(" + fill + ")")))
                        .containsExactly(Long.MIN_VALUE + 1, Long.MIN_VALUE + 1, Long.MIN_VALUE + 1);
            }
        }
    }

    /// A fill below the range, given or extrapolated, stops at the smallest timestamp rather than at NULL, and a
    /// fractional fill truncates toward zero as a TIMESTAMP fill does.
    @Test
    void clampsTimestampFillsAboveNull() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS, v TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES (0, 10), (2, 20)");
            assertThat(longs(cdb.run("SELECT min(v) FROM a SAMPLE BY 1n FILL(-99999999999999999999)")))
                    .containsExactly(10L, Long.MIN_VALUE + 1, 20L);
            assertThat(longs(cdb.run("SELECT min(v) FROM a SAMPLE BY 1n FILL(-1.9)")))
                    .containsExactly(10L, -1L, 20L);

            cdb.run("CREATE TABLE k (ts TIMESTAMP_NS, sym SYMBOL, v TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO k VALUES (0, 'a', -9223372036854775000), (1, 'a', -9223372036854775807),"
                    + " (2, 'b', 0)");
            final CdbResult result = cdb.run("SELECT sym, min(v) FROM k SAMPLE BY 1n FILL(LINEAR)");
            final List<Long> extrapolated = new ArrayList<>();
            for (int r = 0; r < result.rowCount(); r++) {
                if ("a".equals(result.getText(r, 0))) {
                    extrapolated.add(result.isNull(r, 1) ? null : result.getLong(r, 1));
                }
            }
            assertThat(extrapolated).containsExactly(-9223372036854775000L, Long.MIN_VALUE + 1, Long.MIN_VALUE + 1);
        }
    }

    /// A nanosecond timestamp compared with a BOOLEAN, a DOUBLE or JSON is refused when the query is bound, as a
    /// microsecond one is with a BOOLEAN or a DOUBLE.
    @Test
    void refusesComparisonsWithNonTimeTypes() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS, b BOOLEAN, j JSON) TIMESTAMP(ts) PARTITION BY DAY");
            for (final String operand : List.of("b", "true", "1.5", "j")) {
                assertThatThrownBy(() -> cdb.run("SELECT ts = " + operand + " FROM a"))
                        .isInstanceOf(CdbException.class).hasMessageContaining("cannot apply function");
            }
        }
    }

    /// A nanosecond literal past either end of the range is refused, and the refusal names the range in microseconds.
    @Test
    void refusesOutOfRangeLiteralsNamingTheRange() {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String literal : List.of("2300-01-01T00:00:00.000000001Z", "1600-01-01T00:00:00Z")) {
                assertThatThrownBy(() -> cdb.run("SELECT '" + literal + "'::TIMESTAMP_NS"))
                        .isInstanceOf(CdbException.class)
                        .hasMessageContaining("min=" + Timestamps.NANOS_RANGE_MIN_MICROS)
                        .hasMessageContaining("max=" + Timestamps.NANOS_RANGE_MAX_MICROS);
            }
        }
    }

    /// A calendar stride whose preceding bucket cannot be calculated is a SQL error.
    @Test
    void rejectsUnrepresentableSampleStrides() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES (-9223372036854775807, 1), (-1, 2)");
            for (final String stride : List.of("100000000y", "100000000M")) {
                assertThatThrownBy(() -> cdb.run("SELECT ts, sum(v) FROM a SAMPLE BY " + stride + " FILL(0)"))
                        .isInstanceOf(CdbException.class).hasMessageContaining(stride);
            }
        }
    }

    /// Seven, eight and nine fraction digits cover 100, 10 and 1 ns, respectively, in a designated scan.
    @Test
    void intervalWidthsKeepTheirLastWrittenDigit() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES (-1001), (-1000), (-999), (-991), (-990), (-901), (-900)");
            final List<List<Long>> expected = List.of(List.of(-1000L, -999L, -991L, -990L, -901L),
                    List.of(-1000L, -999L, -991L), List.of(-1000L));
            final String second = "1969-12-31T23:59:59.";
            final List<String> fractions = List.of("9999990", "99999900", "999999000");
            for (int i = 0; i < fractions.size(); i++) {
                final String interval = "'" + second + fractions.get(i) + "Z'";
                for (final String column : List.of("ts", "ts::LONG::TIMESTAMP_NS")) {
                    assertThat(longs(cdb.run("SELECT ts FROM a WHERE " + column + " IN " + interval)))
                            .isEqualTo(expected.get(i));
                }
            }
        }
    }

    /// EXPLAIN prints the inclusive lower and exclusive upper bounds with their nanosecond digits.
    @Test
    void explainsNanosecondBounds() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            final CdbResult result = cdb.run("EXPLAIN SELECT v FROM a WHERE ts = 123456700");
            final StringBuilder plan = new StringBuilder();
            for (int i = 0; i < result.rowCount(); i++) {
                plan.append(result.getText(i, 0)).append('\n');
            }
            assertThat(plan.toString()).contains("[1970-01-01T00:00:00.123456700Z, 1970-01-01T00:00:00.123456701Z)");
        }
    }

    private static List<Long> longs(final CdbResult result) {
        final List<Long> values = new ArrayList<>();
        for (int r = 0; r < result.rowCount(); r++) {
            values.add(result.isNull(r, 0) ? null : result.getLong(r, 0));
        }
        return values;
    }
}
