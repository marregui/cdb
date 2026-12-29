package dev.marregui.cdb;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A read of a materialised view against its query on the tables, after every statement of a random sequence: the same
/// rows in time order, whatever is stored and whatever the background refreshed meanwhile. Rows whose partitions left a
/// table are the one exception: this test remembers what the view held before they left, and expects that. What it
/// remembers comes from its own statements and the tables' rows, never from the view's listings.
class ViewDifferentialTest {

    private static final long SECOND = 1_000_000_000L;
    private static final long HOUR = 3_600L * SECOND;
    private static final long DAY = 24L * HOUR;
    /// The partitions the first rows are spread over: enough to drop some and still write to others.
    private static final int PARTITIONS = 12;
    /// Reads of a new view, one after the other: they go on while its first refresh in the background runs and ends.
    private static final int READS = 500;
    /// Failing sequences shown; their count is always told.
    private static final int SHOWN = 3;
    /// Statements after each view is made: every kind comes about twice.
    private static final int STEPS = 35;
    private static final Instant START = Instant.parse("2026-06-20T00:00:00Z");
    private static final List<String> SYMBOLS = List.of("a", "b", "c");
    /// Views made and changed in one run: half a minute on an idle machine, and every shape about three times.
    private static final int VIEWS = 20;
    private static final List<String> REFRESHES = List.of("", "REFRESH ON READ", "REFRESH ON COMMIT",
            "REFRESH ON CLOSE", "REFRESH ON CLOSE DELAY 1s", "REFRESH EVERY 1s", "REFRESH EVERY 50T");

    @TempDir
    private Path root;

    /// Random views over random tables, each through a random sequence of changes, refreshes, removals and reopenings.
    @Test
    void randomChangesAnswerAsTheQuery() {
        assertSequences(Steps.CHANGES, Long.getLong("cdb.view.seed", System.nanoTime()));
    }

    /// The same with the refresh clause changed on the way.
    @Test
    void randomChangesUnderAChangingRefreshClauseAnswerAsTheQuery() {
        assertSequences(Steps.CLAUSES, Long.getLong("cdb.view.seed", System.nanoTime()));
    }

    /// A sequence where a TTL of one month takes a month of the view's, stored from rows that left its table.
    @Test
    void aMonthTheViewsTtlTookIsNotExpected(@TempDir final Path folder) {
        final Sequence sequence = new Sequence(folder, new Random(2_685_967_115_204_541L * 31L + 4L), Steps.CLAUSES);
        assertThat(sequence.run()).as(() -> String.join(";\n", sequence.log)).isNull();
    }

    /// Partitions that leave the tables, by a drop, a detach or a TTL of theirs, and partitions a TTL of the view takes
    /// of what it kept of them, in one sequence.
    @ParameterizedTest
    @ValueSource(longs = {1L, 2L, 3L})
    void removalsOfTheTablesAndOfTheViewsTtlAnswerAsTheQuery(final long seed) {
        assertSequences(Steps.REMOVALS, seed);
    }

    /// A row written into a dropped range makes the range live again: its buckets show what the query shows, and those
    /// of another dropped range keep what they held.
    @ParameterizedTest
    @EnumSource(value = Shape.class, names = {"SAMPLED", "JOINED", "AS_OF_BUCKETS", "AS_OF_ROWS"})
    void aRowWrittenIntoADroppedRangeIsShown(final Shape shape) {
        try (final Cdb cdb = Cdb.open(root)) {
            final String query = small(cdb, shape);
            cdb.run("REFRESH MATERIALIZED VIEW v");
            final List<Row> first = rows(cdb, "SELECT * FROM v WHERE ts < '2026-06-21'");
            cdb.run("ALTER TABLE t DROP PARTITION LIST '2026-06-20', '2026-06-21'");
            for (final String table : List.of("t", "u")) {
                cdb.run("INSERT INTO " + table + " VALUES ('2026-06-21T06:00:01Z', 'a', 40, 4.5)");
            }
            assertThat(rows(cdb, "SELECT * FROM v WHERE ts < '2026-06-21'")).isNotEmpty().isEqualTo(first);
            final String live = " WHERE ts >= '2026-06-21T06:00:00Z' AND ts < '2026-06-21T07:00:00Z'";
            assertThat(rows(cdb, "SELECT * FROM v" + live)).isNotEmpty()
                    .isEqualTo(rows(cdb, "SELECT * FROM (" + query + ")" + live));
        }
    }

    /// One commit with a row before and a row after a dropped range wrote nothing into it: the range keeps its rows.
    @ParameterizedTest
    @EnumSource(value = Shape.class, names = {"SAMPLED", "JOINED", "AS_OF_BUCKETS", "AS_OF_ROWS"})
    void aCommitAroundADroppedRangeKeepsIt(final Shape shape) {
        try (final Cdb cdb = Cdb.open(root)) {
            small(cdb, shape);
            cdb.run("REFRESH MATERIALIZED VIEW v");
            final String second = "SELECT * FROM v WHERE ts >= '2026-06-21' AND ts < '2026-06-22'";
            final List<Row> held = rows(cdb, second);
            cdb.run("ALTER TABLE t DROP PARTITION LIST '2026-06-21'");
            cdb.run("INSERT INTO t VALUES ('2026-06-20T06:00:01Z', 'a', 40, 4.5), ('2026-06-22T06:00:01Z', 'a', 41,"
                    + " 4.5)");
            assertThat(rows(cdb, second)).isNotEmpty().isEqualTo(held);
            cdb.run("REFRESH MATERIALIZED VIEW v FULL");
            assertThat(rows(cdb, second)).isEqualTo(held);
        }
    }

    /// A partition the view detached comes back to it, and the view answers its query with it out and with it back; a
    /// partition it never detached is refused.
    @Test
    void aViewAttachesOnlyWhatItDetached() {
        try (final Cdb cdb = Cdb.open(root)) {
            final String query = small(cdb, Shape.SAMPLED) + " ORDER BY ts";
            cdb.run("REFRESH MATERIALIZED VIEW v");
            cdb.run("ALTER TABLE v DETACH PARTITION LIST '2026-06-20'");
            assertThat(rows(cdb, "SELECT * FROM v")).isEqualTo(rows(cdb, query));
            assertThatThrownBy(() -> cdb.run("ALTER TABLE v ATTACH PARTITION LIST '2026-06-21'"))
                    .isInstanceOf(CdbException.class);
            cdb.run("ALTER TABLE v ATTACH PARTITION LIST '2026-06-20'");
            assertThat(rows(cdb, "SELECT * FROM v")).isEqualTo(rows(cdb, query));
        }
    }

    /// A view without a mapping answers its query from the moment it is made, under every refresh clause.
    @ParameterizedTest
    @MethodSource("refreshes")
    void aNewViewWithoutAMappingAnswersItsQuery(final String clause) {
        try (final Cdb cdb = Cdb.open(root)) {
            small(cdb, Shape.SAMPLED);
            final String query = Shape.AS_OF_FULL.query(new Bucket(1, "h"), "", 0);
            cdb.run("CREATE MATERIALIZED VIEW w " + clause + " FULL REFRESH AS " + query);
            final List<Row> expected = rows(cdb, query + " ORDER BY ts");
            assertThat(expected).hasSize(3);
            // expected: three rows at every read; came, under both ON CLOSE clauses: none, once the first refresh
            // in the background had run
            for (int read = 0; read < READS; read++) {
                assertThat(rows(cdb, "SELECT * FROM w")).as("read %d", read).isEqualTo(expected);
            }
        }
    }

    /// A view without a mapping keeps nothing: once a partition leaves a table, by any statement, it answers from the
    /// rows that are left.
    @ParameterizedTest
    @ValueSource(strings = {"DROP", "DETACH"})
    void aViewWithoutAMappingFollowsADroppedPartition(final String verb) {
        try (final Cdb cdb = Cdb.open(root)) {
            table(cdb, "t", false, "DAY");
            table(cdb, "u", false, "DAY");
            cdb.run("INSERT INTO u VALUES ('2026-06-20T06:00:00Z', 'a', 1, 0.5), ('2026-06-21T06:00:00Z', 'a', 2, 1.5),"
                    + " ('2026-06-22T06:00:00Z', 'a', 3, 2.5)");
            cdb.run("INSERT INTO t VALUES ('2026-06-21T07:00:00Z', 'a', 1, 0.5)");
            final String query = Shape.AS_OF_FULL.query(new Bucket(1, "h"), "", 0);
            cdb.run("CREATE MATERIALIZED VIEW w FULL REFRESH AS " + query);
            cdb.run("REFRESH MATERIALIZED VIEW w");
            cdb.run("ALTER TABLE u " + verb + " PARTITION LIST '2026-06-21'");
            // expected: p=0.5, of the row of the first day; came: p=1.5, of the row that is gone
            assertThat(rows(cdb, "SELECT * FROM w")).hasSize(1).isEqualTo(rows(cdb, query));
        }
    }

    /// What a TTL takes from a view is computed again at the next read, for the tables still hold its rows: of a view
    /// with a mapping and of one without, with the TTL and after it.
    @ParameterizedTest
    @EnumSource(value = Shape.class, names = {"AS_OF_BUCKETS", "AS_OF_FULL"})
    void aTimeToLiveOfTheViewLosesNothingItsTablesHold(final Shape shape) {
        try (final Cdb cdb = Cdb.open(root)) {
            small(cdb, Shape.SAMPLED);
            final String query = shape.query(new Bucket(1, "h"), "10s", 0);
            cdb.run("CREATE MATERIALIZED VIEW w REFRESH EVERY 50T FULL REFRESH AS " + query);
            cdb.run("REFRESH MATERIALIZED VIEW w");
            final List<Row> expected = rows(cdb, query + " ORDER BY ts");
            assertThat(expected).hasSize(3);
            // expected: three rows at every read; came, without a mapping, soon after the last statement: two, without
            // the first day's, though its rows are still in t and u
            for (final String statement : List.of("ALTER TABLE w SET TTL 1 DAYS", "REFRESH MATERIALIZED VIEW w FULL",
                    "ALTER TABLE w SET TTL 0 DAYS")) {
                cdb.run(statement);
                for (int read = 0; read < READS; read++) {
                    assertThat(rows(cdb, "SELECT * FROM w")).as("read %d after %s", read, statement)
                            .isEqualTo(expected);
                }
            }
        }
    }

    /// A bucket that starts in one day and ends in the next lost no row when the next day's partition, with rows only
    /// after the bucket, was dropped: dropped from the view, it is computed again.
    @Test
    void aBucketNextToADroppedPartitionIsComputedAgain() {
        try (final Cdb cdb = Cdb.open(root)) {
            table(cdb, "t", false, "DAY");
            cdb.run("INSERT INTO t VALUES ('2026-06-20T23:00:00Z', 'a', 1, 0.5), ('2026-06-21T12:00:00Z', 'a', 2, 0.5),"
                    + " ('2026-06-22T12:00:00Z', 'a', 3, 0.5)");
            cdb.run("CREATE MATERIALIZED VIEW v AS SELECT ts, sum(qty) AS q FROM t SAMPLE BY 7h");
            cdb.run("REFRESH MATERIALIZED VIEW v");
            final List<Row> all = rows(cdb, "SELECT * FROM v");
            cdb.run("ALTER TABLE t DROP PARTITION LIST '2026-06-21'");
            assertThat(rows(cdb, "SELECT * FROM v")).hasSize(3).isEqualTo(all);
            cdb.run("ALTER TABLE v DROP PARTITION LIST '2026-06-20'");
            // expected: q=1, 2, 3; came: q=2, 3, without the bucket that starts on 2026-06-20T22:00:00Z, though
            // its only row is still in t
            assertThat(rows(cdb, "SELECT * FROM v")).isEqualTo(all);
        }
    }

    /// A time finer than the column in a condition means to a view what it means to a table.
    @Test
    void aTimeFinerThanTheColumnComparesAsOnTheQuery() {
        try (final Cdb cdb = Cdb.open(root)) {
            table(cdb, "t", false, "DAY");
            cdb.run("INSERT INTO t VALUES ('2026-06-20T06:00:00.000001Z', 'a', 1, 0.5)");
            final String query = "SELECT ts, sum(qty) AS q FROM t SAMPLE BY 1U";
            cdb.run("CREATE MATERIALIZED VIEW v AS " + query);
            final String after = " WHERE ts >= '2026-06-20T06:00:00.000001999Z'";
            assertThat(rows(cdb, "SELECT * FROM v" + after))
                    .isEqualTo(rows(cdb, "SELECT * FROM (" + query + ")" + after))
                    .hasSameSizeAs(rows(cdb, "SELECT ts FROM t" + after));
        }
    }

    /// Each refresh clause can take the place of each other one, and the view answers its query after a change.
    @ParameterizedTest
    @MethodSource("clauses")
    void aChangedRefreshClauseKeepsTheAnswer(final String from, final String to) {
        try (final Cdb cdb = Cdb.open(root)) {
            table(cdb, "t", false, "DAY");
            cdb.run("INSERT INTO t VALUES ('2026-06-20T06:00:00Z', 'a', 1, 0.5)");
            cdb.run("CREATE MATERIALIZED VIEW v " + from + " AS SELECT ts, sum(qty) AS q FROM t SAMPLE BY 1h");
            cdb.run("ALTER MATERIALIZED VIEW v SET " + to);
            cdb.run("INSERT INTO t VALUES ('2026-06-20T06:30:00Z', 'a', 2, 0.5)");
            assertThat(rows(cdb, "SELECT * FROM v"))
                    .isEqualTo(rows(cdb, "SELECT ts, sum(qty) AS q FROM t SAMPLE BY 1h ORDER BY ts"));
        }
    }

    private static List<String> refreshes() {
        return REFRESHES;
    }

    private static Stream<Arguments> clauses() {
        return Stream.of(
                Arguments.of("REFRESH ON READ", "REFRESH ON COMMIT"),
                Arguments.of("REFRESH ON COMMIT", "REFRESH ON CLOSE DELAY 1s"),
                Arguments.of("REFRESH ON CLOSE", "REFRESH EVERY 1s"),
                Arguments.of("REFRESH EVERY 1s", "REFRESH ON READ")
        );
    }

    // every sequence of one seed, each in a store of its own; fails with the first that failed and their statements
    private void assertSequences(final Steps steps, final long seed) {
        System.out.println("ViewDifferentialTest seed=" + seed);
        final List<String> failures = new ArrayList<>();
        int failed = 0;
        for (int i = 0; i < VIEWS; i++) {
            final Sequence sequence = new Sequence(root.resolve(steps.name().toLowerCase(Locale.ROOT) + i),
                    new Random(seed * 31L + i), steps);
            final String failure = sequence.run();
            if (failure != null) {
                failed++;
                if (failures.size() < SHOWN) {
                    failures.add("view " + i + ": " + failure + "\n" + String.join(";\n", sequence.log) + ';');
                }
            }
        }
        System.out.println("ViewDifferentialTest views=" + VIEWS + " failed=" + failed);
        assertThat(failures).as("seed=%d failed=%d of %d", seed, failed, VIEWS).isEmpty();
    }

    // t and u with a row in each of three days, and v over them in hours; the view's query
    private static String small(final Cdb cdb, final Shape shape) {
        table(cdb, "t", false, "DAY");
        table(cdb, "u", false, "DAY");
        for (int day = 20; day < 23; day++) {
            cdb.run("INSERT INTO t VALUES ('2026-06-" + day + "T06:00:00Z', 'a', " + day + ", 0.5)");
            cdb.run("INSERT INTO u VALUES ('2026-06-" + day + "T06:00:00Z', 'a', " + day + ", 1.5)");
        }
        final String query = shape.query(new Bucket(1, "h"), "10s", 0);
        cdb.run("CREATE MATERIALIZED VIEW v AS " + query);
        return query;
    }

    private static void table(final Cdb cdb, final String name, final boolean nanos, final String partitionBy) {
        cdb.run(tableSql(name, nanos, partitionBy));
    }

    private static String tableSql(final String name, final boolean nanos, final String partitionBy) {
        return "CREATE TABLE " + name + " (ts " + (nanos ? "TIMESTAMP_NS" : "TIMESTAMP")
                + ", sym SYMBOL, qty LONG, price DOUBLE) TIMESTAMP(ts) PARTITION BY " + partitionBy;
    }

    // the answer of sql, whose first column is its time
    private static List<Row> rows(final Cdb cdb, final String sql) {
        final CdbResult result = cdb.run(sql);
        final long unit = result.type(0) == CdbType.TIMESTAMP_NS ? 1L : 1_000L;
        final List<Row> rows = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            final StringBuilder text = new StringBuilder();
            for (int column = 1; column < result.columnCount(); column++) {
                text.append(result.columnName(column)).append('=').append(value(result, row, column)).append(' ');
            }
            rows.add(new Row(result.getLong(row, 0) * unit, text.toString()));
        }
        return rows;
    }

    private static String value(final CdbResult result, final int row, final int column) {
        if (result.isNull(row, column)) {
            return "NULL";
        }
        return switch (result.type(column)) {
            case DOUBLE -> Double.toString(result.getDouble(row, column));
            case LONG -> Long.toString(result.getLong(row, column));
            default -> result.getText(row, column);
        };
    }

    private static long nanosOf(final Instant instant) {
        return instant.getEpochSecond() * SECOND + instant.getNano();
    }

    private static String quoted(final long nanos) {
        return "'" + Instant.ofEpochSecond(Math.floorDiv(nanos, SECOND), Math.floorMod(nanos, SECOND)) + "'";
    }

    /// A time bucket as the statements write it, and the buckets of a time as the calendar gives them.
    private record Bucket(int count, String unit) {

        private long lengthNanos() {
            return count * switch (unit) {
                case "s" -> SECOND;
                case "m" -> 60L * SECOND;
                case "h" -> HOUR;
                case "d" -> DAY;
                case "w" -> 7L * DAY;
                default -> 31L * DAY;
            };
        }

        private long start(final long nanos) {
            if ("M".equals(unit)) {
                return nanosOf(month(nanos).atStartOfDay(ZoneOffset.UTC).toInstant());
            }
            // weeks start on Monday, three days before the first Thursday's midnight all other units count from
            final long shift = "w".equals(unit) ? 3L * DAY : 0L;
            return Math.floorDiv(nanos + shift, lengthNanos()) * lengthNanos() - shift;
        }

        private long end(final long nanos) {
            return "M".equals(unit) ? nanosOf(month(nanos).plusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant()) - 1L
                    : start(nanos) + lengthNanos() - 1L;
        }

        private static LocalDate month(final long nanos) {
            return LocalDate.ofInstant(Instant.ofEpochSecond(Math.floorDiv(nanos, SECOND)), ZoneOffset.UTC)
                    .withDayOfMonth(1);
        }

        @Override
        public String toString() {
            return count + unit;
        }
    }

    /// One row of an answer: its time in nanoseconds and its other columns as text.
    private record Row(long nanos, String text) {
    }

    /// Times from `from` to `to` in nanoseconds, both included.
    private record Span(long from, long to) {

        private boolean meets(final long start, final long end) {
            return from <= end && start <= to;
        }
    }

    /// The kinds of query a view takes, over the tables `t` and `u`.
    private enum Shape {

        SAMPLED, SAMPLED_BY_SYMBOL, GROUPED, JOINED, AS_OF_BUCKETS, AS_OF_ROWS, AS_OF_FULL;

        private boolean readsBoth() {
            return ordinal() >= JOINED.ordinal();
        }

        private boolean asOf() {
            return ordinal() >= AS_OF_BUCKETS.ordinal();
        }

        private boolean bucketed() {
            return ordinal() <= AS_OF_BUCKETS.ordinal();
        }

        private String query(final Bucket bucket, final String tolerance, final int above) {
            final String floor = "timestamp_floor('" + bucket + "', ";
            return switch (this) {
                case SAMPLED -> "SELECT ts, count(*) AS n, sum(qty) AS q, min(price) AS lo, max(price) AS hi,"
                        + " avg(price) AS p, last(qty) AS l FROM t WHERE qty > " + above + " SAMPLE BY " + bucket;
                case SAMPLED_BY_SYMBOL -> "SELECT ts, sym, count(*) AS n, sum(qty) AS q, first(price) AS f FROM t"
                        + " WHERE qty > " + above + " SAMPLE BY " + bucket;
                case GROUPED -> "SELECT " + floor + "ts) AS ts, sym, sum(qty) AS q, sum(price) AS p FROM t WHERE qty > "
                        + above + " GROUP BY 1, sym";
                case JOINED -> "SELECT x.b AS ts, x.q AS q, y.p AS p, y.n AS n FROM (SELECT " + floor + "ts) AS b,"
                        + " sum(qty) AS q FROM t WHERE qty > " + above + " GROUP BY b) x JOIN (SELECT " + floor
                        + "ts) AS b, avg(price) AS p, count(*) AS n FROM u GROUP BY b) y ON x.b = y.b";
                case AS_OF_BUCKETS -> "SELECT " + floor + "t.ts) AS ts, count(u.price) AS n, sum(t.qty) AS q,"
                        + " sum(u.price) AS p FROM t ASOF JOIN u ON (sym) TOLERANCE " + tolerance + " GROUP BY 1";
                case AS_OF_ROWS -> "SELECT t.ts AS ts, t.sym AS sym, t.qty AS q, u.price AS p FROM t ASOF JOIN u"
                        + " ON (sym) TOLERANCE " + tolerance;
                case AS_OF_FULL -> "SELECT t.ts AS ts, t.sym AS sym, t.qty AS q, u.price AS p FROM t ASOF JOIN u"
                        + " ON (sym)";
            };
        }
    }

    /// A table under the view, as the statements left it: which partitions they removed, with the times of the rows
    /// those held, and which of them can come back.
    private static final class Base {

        private final List<Long> detached = new ArrayList<>();
        private final String name;
        private final boolean nanos;
        private final Map<Long, Span> removed = new TreeMap<>();
        private int ttlPartitions;

        private Base(final String name, final boolean nanos) {
            this.name = name;
            this.nanos = nanos;
        }
    }

    /// The statements a sequence draws from.
    private enum Steps {

        /// Every change of the rows, the tables' partitions and the view's.
        CHANGES,
        /// Those, and changes of the refresh clause.
        CLAUSES,
        /// Rows, partitions that leave the tables or come back, and a TTL of the view.
        REMOVALS
    }

    /// One store, its tables and its view, and what the view is expected to answer after each statement.
    private static final class Sequence {

        private final Bucket bucket;
        private final Path folder;
        private final List<Row> held = new ArrayList<>();
        private final List<String> log = new ArrayList<>();
        private final long partitionNanos;
        private final String query;
        private final Random random;
        private final Shape shape;
        private final Steps steps;
        private final List<Base> tables = new ArrayList<>();
        private final int toleranceSeconds;
        private final boolean viewByMonth;
        private Cdb cdb;

        private Sequence(final Path folder, final Random random, final Steps steps) {
            this.folder = folder;
            this.random = random;
            this.steps = steps;
            shape = Shape.values()[random.nextInt(Shape.values().length)];
            partitionNanos = random.nextInt(3) == 0 ? HOUR : DAY;
            final List<Bucket> units = partitionNanos == HOUR
                    ? List.of(new Bucket(30, "s"), new Bucket(5, "m"), new Bucket(7, "m"), new Bucket(1, "h"),
                    new Bucket(3, "h"))
                    : List.of(new Bucket(15, "m"), new Bucket(1, "h"), new Bucket(7, "h"), new Bucket(1, "d"),
                    new Bucket(2, "d"), new Bucket(1, "h"), new Bucket(1, "M"), new Bucket(7, "d"));
            final boolean week = shape == Shape.GROUPED && partitionNanos == DAY && random.nextInt(4) == 0;
            bucket = week ? new Bucket(1, "w") : units.get(random.nextInt(units.size()));
            toleranceSeconds = 1 + random.nextInt(partitionNanos == HOUR ? 600 : 7_200);
            query = shape.query(bucket, toleranceSeconds + "s", random.nextInt(10));
            // a view's own months hold several of the tables' days
            viewByMonth = partitionNanos == DAY && random.nextInt(4) == 0;
            final boolean nanos = random.nextInt(3) == 0;
            tables.add(new Base("t", nanos));
            tables.add(new Base("u", nanos));
        }

        // null, or what went wrong first
        private String run() {
            try {
                cdb = Cdb.open(folder);
                create();
                check();
                for (int step = 0; step < STEPS; step++) {
                    step();
                    check();
                }
                return null;
            } catch (final CdbException | AssertionError e) {
                return e.getClass().getSimpleName() + ": " + e.getMessage();
            } finally {
                if (cdb != null) {
                    cdb.close();
                }
            }
        }

        private void create() {
            for (final Base table : tables) {
                sql(tableSql(table.name, table.nanos, partitionNanos == HOUR ? "HOUR" : "DAY"));
                final List<Long> times = new ArrayList<>();
                for (int i = 0; i < 120; i++) {
                    times.add(randomTime());
                }
                insert(table, times);
            }
            final String clause = REFRESHES.get(random.nextInt(REFRESHES.size()));
            final String full = shape == Shape.AS_OF_FULL ? " FULL REFRESH" : "";
            sql("CREATE MATERIALIZED VIEW v " + clause + full + (viewByMonth ? " PARTITION BY MONTH" : "") + " AS "
                    + query);
        }

        private void step() {
            final Base table = tables.get(shape.readsBoth() ? random.nextInt(2) : 0);
            if (steps == Steps.REMOVALS) {
                stepOfRemovals(table);
                return;
            }
            switch (random.nextInt(steps == Steps.CLAUSES ? 19 : 17)) {
                case 0, 1, 2 -> insertInOrder(table);
                case 3, 4, 5 -> insertLate(table);
                case 6 -> change(table, "UPDATE " + table.name + " SET qty = qty + 3, price = price + 0.5");
                case 7 -> change(table, "DELETE FROM " + table.name);
                case 8 -> replace(table);
                case 9 -> removePartitions(table, random.nextBoolean() ? "DROP" : "DETACH");
                case 10 -> attach(table);
                case 11 -> timeToLive(table);
                case 12 -> sql("REFRESH MATERIALIZED VIEW v" + (random.nextBoolean() ? " FULL" : ""));
                case 13 -> {
                    final long from = randomTime();
                    sql("REFRESH MATERIALIZED VIEW v RANGE " + quoted(from) + " TO "
                            + quoted(from + random.nextLong(3L * partitionNanos)));
                }
                case 14 -> removeFromView(false);
                case 15 -> reopen();
                case 16 -> {
                    // rarely: it leaves little for the statements after it to change
                    if (random.nextInt(4) == 0) {
                        truncate(table);
                    }
                }
                default -> sql("ALTER MATERIALIZED VIEW v SET "
                        + REFRESHES.get(1 + random.nextInt(REFRESHES.size() - 1)));
            }
        }

        private void stepOfRemovals(final Base table) {
            switch (random.nextInt(9)) {
                case 0 -> insertInOrder(table);
                case 1 -> insertLate(table);
                case 2, 3 -> removePartitions(table, random.nextBoolean() ? "DROP" : "DETACH");
                case 4 -> attach(table);
                case 5 -> timeToLive(table);
                case 6, 7 -> removeFromView(true);
                default -> reopen();
            }
        }

        private void reopen() {
            log.add("-- close and open");
            cdb.close();
            cdb = Cdb.open(folder);
        }

        private void insertInOrder(final Base table) {
            final List<Long> now = times(table);
            final long newest = now.isEmpty() ? nanosOf(START) : now.getLast();
            final List<Long> times = new ArrayList<>();
            for (int i = 1 + random.nextInt(5); i > 0; i--) {
                times.add(rounded(newest + SECOND + random.nextLong(partitionNanos * 5L / 4L)));
            }
            times.sort(Comparator.naturalOrder());
            if (!writable(table, times.getFirst(), times.getLast())) {
                return;
            }
            if (table.ttlPartitions == 0) {
                insert(table, times);
            } else {
                removing(table, () -> insert(table, times));
            }
        }

        private void insertLate(final Base table) {
            final List<Long> now = times(table);
            // a row older than the table keeps would go in the commit that brings it
            final long oldest = table.ttlPartitions == 0 || now.isEmpty() ? Long.MIN_VALUE
                    : now.getLast() - (table.ttlPartitions - 1L) * partitionNanos;
            final long newest = table.ttlPartitions == 0 || now.isEmpty() ? Long.MAX_VALUE : now.getLast();
            final List<Long> times = new ArrayList<>();
            for (int i = 1 + random.nextInt(4); i > 0; i--) {
                final long time = randomTime();
                if (time > oldest && time <= newest && writable(table, time, time)) {
                    times.add(time);
                }
            }
            if (!times.isEmpty()) {
                insert(table, times);
            }
        }

        private void change(final Base table, final String statement) {
            if (random.nextInt(6) == 0 && writable(table, Long.MIN_VALUE, Long.MAX_VALUE)) {
                sql(statement + " WHERE sym = '" + SYMBOLS.get(random.nextInt(3)) + "'");
                return;
            }
            final Span range = randomRange();
            if (writable(table, range.from, range.to)) {
                sql(statement + " WHERE " + within("ts", range)
                        + (random.nextBoolean() ? " AND sym = '" + SYMBOLS.get(random.nextInt(3)) + "'" : ""));
            }
        }

        private void replace(final Base table) {
            final Span range = randomRange();
            if (writable(table, range.from, range.to)) {
                final String condition = within("ts", range);
                sql("INSERT INTO " + table.name + " REPLACE WHERE " + condition
                        + " SELECT ts, sym, qty + 1, price FROM " + table.name + " WHERE " + condition
                        + " AND qty > " + random.nextInt(60));
            }
        }

        private void truncate(final Base table) {
            // which left rows a removed right row reached is told by the left rows still there
            if (shape.asOf() && !tables.get(1).removed.isEmpty()) {
                return;
            }
            table.detached.clear();
            sql("TRUNCATE TABLE " + table.name);
        }

        private void removePartitions(final Base table, final String verb) {
            final List<Long> partitions = times(table).stream().map(this::partition).distinct().toList();
            if (partitions.size() < 4) {
                return;
            }
            final long first = partitions.get(random.nextInt(partitions.size() / 2));
            final List<Long> gone = random.nextBoolean() ? List.of(first)
                    : List.of(first, partitions.get(random.nextInt(partitions.size() / 2)));
            removing(table, () -> sql("ALTER TABLE " + table.name + ' ' + verb + " PARTITION LIST "
                    + String.join(", ", gone.stream().distinct().map(p -> name(p, partitionNanos == HOUR)).toList())));
            if ("DETACH".equals(verb)) {
                gone.stream().distinct().forEach(table.detached::add);
            }
        }

        private void attach(final Base table) {
            if (table.detached.isEmpty()) {
                return;
            }
            final long partition = table.detached.remove(random.nextInt(table.detached.size()));
            // what a TTL would drop again at once stays away
            if (table.ttlPartitions > 0) {
                return;
            }
            sql("ALTER TABLE " + table.name + " ATTACH PARTITION LIST " + name(partition, partitionNanos == HOUR));
            table.removed.remove(partition);
            held.removeIf(row -> !frozen(row.nanos));
        }

        // sets or takes away the TTL, and writes a row: the write is what applies it
        private void timeToLive(final Base table) {
            if (table.ttlPartitions > 0) {
                table.ttlPartitions = 0;
                sql("ALTER TABLE " + table.name + " SET TTL 0 DAYS");
            } else if (bucket.lengthNanos() <= partitionNanos) {
                final List<Long> now = times(table);
                if (now.isEmpty()) {
                    return;
                }
                final long time = now.getLast() + SECOND;
                if (writable(table, time, time)) {
                    table.ttlPartitions = 3 + random.nextInt(6);
                    removing(table, () -> {
                        sql("ALTER TABLE " + table.name + " SET TTL " + table.ttlPartitions
                                + (partitionNanos == HOUR ? " HOURS" : " DAYS"));
                        insert(table, List.of(time));
                    });
                }
            }
        }

        // drops partitions of the view's own table, one or those a TTL takes, always the TTL's when byTtl: what its
        // tables can still give is computed again, the rest is lost
        private void removeFromView(final boolean byTtl) {
            sql("REFRESH MATERIALIZED VIEW v");
            final List<Row> before = expected();
            if (before.isEmpty()) {
                return;
            }
            final boolean hours = partitionNanos == HOUR;
            final long at = before.get(random.nextInt(before.size())).nanos;
            final boolean one = !byTtl && random.nextBoolean();
            final long newest = before.getLast().nanos;
            final int kept = viewByMonth ? 1 : 2 + random.nextInt(4);
            final long lostFrom = one ? viewPartition(at).from : Long.MIN_VALUE;
            // the TTL takes a partition that ends at or before the newest row less its length: of months, those before
            // the month that lies the TTL before the newest row's
            final long lostTo = one ? viewPartition(at).to
                    : viewByMonth ? nanosOf(Bucket.month(newest).minusMonths(kept).atStartOfDay(ZoneOffset.UTC)
                            .toInstant()) - 1L
                    : viewPartition(newest - kept * partitionNanos).from - 1L;
            for (final Row row : rows(cdb, "SELECT * FROM (" + query + ") ORDER BY ts")) {
                // a kept bucket that its tables still give in part is neither all lost nor all there
                if (row.nanos >= lostFrom && row.nanos <= lostTo && frozen(row.nanos)) {
                    return;
                }
            }
            if (one) {
                sql("ALTER TABLE v DROP PARTITION LIST " + (viewByMonth
                        ? "'" + Instant.ofEpochSecond(at / SECOND).toString().substring(0, 7) + "'"
                        : name(partition(at), hours)));
            } else {
                sql("ALTER TABLE v SET TTL " + kept + (viewByMonth ? " MONTHS" : hours ? " HOURS" : " DAYS"));
                sql("REFRESH MATERIALIZED VIEW v FULL");
                check(before.stream().filter(row -> !frozen(row.nanos) || row.nanos > lostTo).toList());
                sql("ALTER TABLE v SET TTL 0 DAYS");
            }
            held.removeIf(row -> row.nanos >= lostFrom && row.nanos <= lostTo);
        }

        // runs a statement that takes whole partitions from the table; the view, all of it stored before, keeps its
        // rows over the times of the rows that went
        private void removing(final Base table, final Runnable statement) {
            sql("REFRESH MATERIALIZED VIEW v");
            final List<Row> before = expected();
            final List<Long> had = times(table);
            statement.run();
            final List<Long> has = times(table).stream().map(this::partition).distinct().toList();
            for (final long time : had) {
                final long partition = partition(time);
                if (!has.contains(partition)) {
                    final Span span = table.removed.get(partition);
                    // had is in order: the partition's first row makes the span, each later one ends it
                    table.removed.put(partition, new Span(span == null ? time : span.from, time));
                }
            }
            held.clear();
            before.stream().filter(row -> frozen(row.nanos)).forEach(held::add);
        }

        private void check() {
            check(expected());
        }

        private void check(final List<Row> expected) {
            assertAnswer("SELECT * FROM v", expected);
            final Span range = randomRange();
            assertAnswer("SELECT * FROM v WHERE " + within("ts", range),
                    expected.stream().filter(row -> range.from <= row.nanos && row.nanos <= range.to).toList());
            final long from = randomTime();
            assertAnswer("SELECT * FROM v WHERE ts >= " + quoted(from),
                    expected.stream().filter(row -> from <= row.nanos).toList());
        }

        private void assertAnswer(final String read, final List<Row> expected) {
            final List<Row> actual = rows(cdb, read);
            assertThat(actual).as("the times of %s", read).isSortedAccordingTo(Comparator.comparingLong(Row::nanos));
            final List<Row> wrong = new ArrayList<>(inOneOrder(actual));
            final List<Row> missing = new ArrayList<>(inOneOrder(expected));
            if (!wrong.equals(missing)) {
                final List<Row> common = List.copyOf(wrong);
                expected.forEach(wrong::remove);
                common.forEach(missing::remove);
                throw new AssertionError(read + "\n  expected and not answered: " + shown(missing)
                        + "\n  answered and not expected: " + shown(wrong) + "\n  after");
            }
        }

        // the rows of the query where nothing was removed, and those the view held where something was
        private List<Row> expected() {
            final List<Row> expected = new ArrayList<>(held);
            for (final Row row : rows(cdb, "SELECT * FROM (" + query + ") ORDER BY ts")) {
                if (!frozen(row.nanos)) {
                    expected.add(row);
                }
            }
            return inOneOrder(expected);
        }

        // whether a row of the view at this time was made from rows since removed
        private boolean frozen(final long nanos) {
            for (final Base table : tables) {
                for (final Span span : table.removed.values()) {
                    final Span reached = reached(table, span.from, span.to);
                    if (reached != null && reached.meets(nanos, nanos)) {
                        return true;
                    }
                }
            }
            return false;
        }

        // the view's times that rows of table from one time to another make; null where none can be told
        private Span reached(final Base table, final long from, final long to) {
            if (shape == Shape.AS_OF_FULL) {
                return null;
            }
            // a view's marks and its tolerance are in microseconds
            final long first = Math.floorDiv(from, 1_000L) * 1_000L;
            final long last = Math.floorDiv(to, 1_000L) * 1_000L + 999L
                    + (shape.asOf() && "u".equals(table.name) ? toleranceSeconds * SECOND : 0L);
            return shape.bucketed() ? new Span(bucket.start(first), bucket.end(last)) : new Span(first, last);
        }

        // whether a change of table's rows from one time to another stays clear of every bucket that lost rows
        private boolean writable(final Base table, final long from, final long to) {
            if (tables.stream().allMatch(base -> base.removed.isEmpty())) {
                return true;
            }
            if (from == Long.MIN_VALUE) {
                return false;
            }
            for (final long partition : table.removed.keySet()) {
                if (new Span(partition, partition + partitionNanos - 1L).meets(from, to)) {
                    return false;
                }
            }
            final long margin = toleranceSeconds * SECOND + (shape.bucketed() ? bucket.lengthNanos() : SECOND);
            for (final Base base : tables) {
                for (final Span span : base.removed.values()) {
                    final Span reached = reached(base, span.from, span.to);
                    if (reached != null && reached.meets(from - margin, to + margin)) {
                        return false;
                    }
                }
            }
            return true;
        }

        private void insert(final Base table, final List<Long> times) {
            final List<String> values = new ArrayList<>();
            for (final long time : times) {
                final String price = random.nextInt(12) == 0 ? "NULL" : Double.toString(random.nextInt(200) / 2.0);
                values.add("(" + quoted(table.nanos ? time : Math.floorDiv(time, 1_000L) * 1_000L) + ", '"
                        + SYMBOLS.get(random.nextInt(3)) + "', " + random.nextInt(100) + ", " + price + ")");
            }
            sql("INSERT INTO " + table.name + " VALUES " + String.join(", ", values));
        }

        // the times of the table's rows, in order
        private List<Long> times(final Base table) {
            return rows(cdb, "SELECT ts FROM " + table.name + " ORDER BY ts").stream().map(Row::nanos).toList();
        }

        private long partition(final long nanos) {
            return Math.floorDiv(nanos, partitionNanos) * partitionNanos;
        }

        private Span viewPartition(final long nanos) {
            final Bucket month = new Bucket(1, "M");
            return viewByMonth ? new Span(month.start(nanos), month.end(nanos))
                    : new Span(partition(nanos), partition(nanos) + partitionNanos - 1L);
        }

        private Span randomRange() {
            final long from = randomTime();
            return new Span(from, from + random.nextLong(random.nextBoolean() ? partitionNanos / 4L
                    : 3L * partitionNanos));
        }

        private long randomTime() {
            return rounded(nanosOf(START) + random.nextLong(PARTITIONS * partitionNanos));
        }

        // now and then the first or the last instant of a bucket, where being off by one shows
        private long rounded(final long nanos) {
            final long time = switch (random.nextInt(6)) {
                case 0 -> Math.max(nanosOf(START), bucket.start(nanos));
                case 1 -> bucket.end(nanos);
                default -> nanos;
            };
            return tables.getFirst().nanos ? time : Math.floorDiv(time, 1_000L) * 1_000L;
        }

        // a range of the column in whole units of its type: from is included, the instant after to is not
        private String within(final String column, final Span range) {
            return tables.getFirst().nanos
                    ? column + " >= " + quoted(range.from) + " AND " + column + " <= " + quoted(range.to)
                    : column + " >= " + quoted(Math.ceilDiv(range.from, 1_000L) * 1_000L) + " AND " + column + " < "
                            + quoted((Math.floorDiv(range.to, 1_000L) + 1L) * 1_000L);
        }

        private void sql(final String statement) {
            log.add(statement);
            cdb.run(statement);
        }

        private static String name(final long partition, final boolean hours) {
            return "'" + DateTimeFormatter.ofPattern(hours ? "yyyy-MM-dd'T'HH" : "yyyy-MM-dd")
                    .format(Instant.ofEpochSecond(partition / SECOND).truncatedTo(ChronoUnit.HOURS)
                            .atOffset(ZoneOffset.UTC)) + "'";
        }

        // rows of one time have no order of their own
        private static List<Row> inOneOrder(final List<Row> rows) {
            return rows.stream().sorted(Comparator.comparingLong(Row::nanos).thenComparing(Row::text)).toList();
        }

        private static String shown(final List<Row> rows) {
            return rows.size() + " " + rows.stream().limit(4).map(row -> quoted(row.nanos) + ' ' + row.text).toList();
        }
    }
}
