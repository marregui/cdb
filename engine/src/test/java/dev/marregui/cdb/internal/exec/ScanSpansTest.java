package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.planner.PlainPlans;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// A filter that allows several stretches of the designated timestamp makes the scan read the rows of those only, and
/// every query over it answers what it answers with the scan's shortcuts off: the same rows in the same order. The
/// tables have a partition an hour for six hours and two rows a minute at one instant; `t` counts microseconds, `fine`
/// nanoseconds. In a condition `@01:10` is that time of the day.
class ScanSpansTest {

    // the most spans a scan keeps
    private static final int CAP = 64;
    private static final int MINUTES = 6 * 60;
    private static final long NOW = 1_794_830_400_000_000L;
    private static final long SEED = Long.getLong("cdb.timespans.seed", System.nanoTime());
    private static final Instant START = Instant.parse("2026-11-15T00:00:00Z");
    private static final List<String> TABLES = List.of("t", "fine");
    private static final String TWO_SPANS = "(ts BETWEEN @01:10 AND @01:19 OR ts >= @03:50 AND ts < @04:20)";

    @TempDir
    static Path root;

    private static Store store;

    /// A list of single seconds keeps a span each up to the cap; one more and the scan reads from the first to the
    /// last of them.
    @Test
    void aListOverTheCapKeepsItsRangeOnly() {
        for (final String table : TABLES) {
            final long unit = "t".equals(table) ? 1 : 1_000;
            final long first = ChronoUnit.MICROS.between(Instant.EPOCH, START) * unit;
            for (final int count : new int[] {1, 2, CAP, CAP + 1}) {
                // a second of every third minute, the first given twice
                final String list = IntStream.rangeClosed(0, count).mapToObj(i -> minute(i % count * 3))
                        .collect(Collectors.joining(", "));
                final Plan.Scan scan = scan(assertSame(store, "SELECT * FROM " + table + " WHERE ts IN (" + list
                        + ')'));
                assertThat(spans(scan)).as("%s seconds", count).isEqualTo(count == 1 || count > CAP ? 0 : count);
                assertThat(scan.fromColumnUnit()).isEqualTo(first);
                assertThat(scan.toColumnUnit()).isEqualTo(first + ((count - 1) * 180L + 1) * 1_000_000 * unit);
                final long rows = count > CAP ? 2 * (3L * (count - 1) + 1) : 2L * count;
                assertFrames(store, scan, Frames.FRAME_ROWS, rows);
            }
        }
    }

    /// Queries over two spans that read backwards, stop early, sort, group by time or keep the latest rows, and one
    /// whose filter has another term that leaves rows of the spans out.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM %s WHERE %s ORDER BY ts DESC LIMIT 25",
            "SELECT * FROM %s WHERE %s ORDER BY ts DESC LIMIT 15, 30",
            "SELECT * FROM %s WHERE %s LIMIT 25",
            "SELECT * FROM %s WHERE %s LIMIT -25",
            "SELECT ts, n, s FROM %s WHERE %s ORDER BY n, ts LIMIT 12",
            "SELECT * FROM %s WHERE %s AND n > 500",
            "SELECT ts, sum(n) AS total, count(*) AS rows FROM %s WHERE %s SAMPLE BY 7m",
            "SELECT ts, sum(n) AS total FROM %s WHERE %s SAMPLE BY 5m ORDER BY ts DESC LIMIT 3",
            "SELECT ts, sum(n) AS total FROM %s WHERE %s SAMPLE BY 5m ORDER BY ts DESC LIMIT 30",
            "SELECT * FROM %s WHERE %s LATEST ON ts PARTITION BY s"
    })
    void aQueryOverSpansAnswersAsWithout(final String query) {
        for (final String table : TABLES) {
            final Plan.Scan scan = scan(assertSame(store, query.formatted(table, TWO_SPANS)));
            assertThat(spans(scan)).isEqualTo(2);
            // 10 and 30 minutes of two rows each
            assertFrames(store, scan, Frames.FRAME_ROWS, 80);
        }
    }

    /// An empty list of spans is a scan of no row, whatever its range.
    @Test
    void aScanOfNoSpansReadsNoRow() {
        final Plan.Scan scan = new Plan.Scan("t", new int[] {0}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                List.of(new Field("ts", CdbType.TIMESTAMP)), false,
                new Plan.TimeRanges(new long[0], new long[0], false));
        assertFrames(store, scan, Frames.FRAME_ROWS, 0);
        assertThat(answer(scan, store).rows()).isZero();
    }

    /// A materialised view whose query filters on several stretches computes them only, also when the read asks for a
    /// part of its time; an OR over the view answers as over its query.
    @Test
    void aViewOverSpansAnswersAsItsQuery() {
        final String query = timed("SELECT ts, sum(n) AS total, count(*) AS rows FROM t WHERE " + TWO_SPANS
                + " SAMPLE BY 10m");
        final Plan.CreateView create = (Plan.CreateView) Planner.plan(
                Parser.parse("CREATE MATERIALIZED VIEW v AS " + query), store::def, NOW);
        store.create(create.def(), false);
        for (final String where : List.of("", " WHERE ts >= @01:10 AND ts < @04:00", " WHERE ts >= @02:00",
                " WHERE ts = @01:10 OR ts >= @04:10", " WHERE ts < @01:00")) {
            final Plan plan = assertSame(store, "SELECT * FROM v" + where);
            final Plan plain = PlainPlans.of(timed("SELECT * FROM (" + query + ')' + where), store::def, NOW);
            assertThat(answer(plan, store).differenceFrom(answer(plain, store), false)).as(where).isNull();
            assertThat(PlanText.of(ViewReads.expand(plan, store).plan(), _ -> null)).contains("Scan t", " spans [");
        }
    }

    /// An OR with a condition on another column, or with a value the plan does not know, says nothing about the
    /// time: the scan reads every row.
    @ParameterizedTest
    @ValueSource(strings = {
            "ts < @01:00 OR n = 5",
            "ts < @01:00 OR ts > @03:00 AND s = 'a'",
            "ts < @01:00 OR ts != @03:00",
            "ts < @01:00 OR ts > NULL",
            "ts < @01:00 OR ts > dateadd('y', 300000, now())"
    })
    void anOrThatIsNotAllTimeHasNoSpans(final String condition) {
        for (final String table : TABLES) {
            final Plan.Scan scan = scan(assertSame(store, "SELECT * FROM " + table + " WHERE " + condition));
            assertThat(scan.spans()).isNull();
            assertThat(scan.fromColumnUnit()).isEqualTo(Long.MIN_VALUE);
            assertThat(scan.toColumnUnit()).isEqualTo(Long.MAX_VALUE);
        }
    }

    /// Closes the store.
    @AfterAll
    static void close() {
        store.close();
    }

    /// Conditions on the timestamp alone, with the spans the scan gets, 0 where its range says it all: the frames hold
    /// the rows of the answer and no other.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // overlapping, touching and nested
            "ts >= @01:10 AND ts < @01:30 OR ts >= @01:20 AND ts < @01:40 | 0",
            "ts >= @01:10 AND ts < @01:20 OR ts >= @01:20 AND ts < @01:30 | 0",
            "ts BETWEEN @01:10 AND @04:30 OR ts = @02:00 | 0",
            // in one partition, across several, out of order
            "ts BETWEEN @01:10 AND @01:19 OR ts BETWEEN @01:30 AND @01:39 | 2",
            "ts = @05:00 OR ts BETWEEN @01:50 AND @03:10 OR ts = @00:00 | 3",
            // reversed and empty
            "ts BETWEEN @01:30 AND @01:10 OR ts = @03:00 | 2",
            "ts > @02:00 AND ts < @01:00 OR ts = @03:00 | 0",
            "ts > @02:00 AND ts < @01:00 OR ts > @04:00 AND ts < @03:00 | 0",
            // unbounded, and with no row in a span
            "ts < @00:30 OR ts >= @05:30 | 2",
            "ts > @05:50 OR ts <= @00:02 OR ts = '2026-11-15T03:00:30Z' | 3",
            "ts = '2020-01-01T00:00:00Z' OR ts = '2030-01-01T00:00:00Z' | 2",
            // lists, and an OR cut by another OR or by a range
            "ts IN ('2026-11-15T01', '2026-11-15T03:30') | 2",
            "(ts < @02:00 OR ts >= @04:00) AND (ts < @01:00 OR ts >= @01:30 AND ts < @04:30) | 3",
            "(ts < @02:00 OR ts >= @04:00) AND (ts > @02:30 AND ts < @02:40 OR ts = @03:00) | 0",
            "ts >= @00:30 AND (ts < @01:00 OR ts >= @05:00) AND ts < @05:30 | 2",
            "ts >= @02:00 AND (ts < @01:00 OR ts >= @05:00) | 0"
    })
    void onlyTheRowsOfTheSpansAreRead(final String condition, final int spans) {
        for (final String table : TABLES) {
            final String sql = "SELECT * FROM " + table + " WHERE " + condition;
            final Plan plan = assertSame(store, sql);
            final Plan.Scan scan = scan(plan);
            assertThat(spans(scan)).as(condition).isEqualTo(spans);
            final int rows = answer(plan, store).rows();
            assertFrames(store, scan, Frames.FRAME_ROWS, rows);
            assertFrames(store, scan, 7, rows);
            final Plan backwards = assertSame(store, sql + " ORDER BY ts DESC");
            assertFrames(store, scan(backwards), 7, rows);
        }
    }

    /// Random ORs of bounds, stretches and instants, one or two of them, over both units: the same rows in the same
    /// order, and no row read that is not in the answer while there are spans. Seed in the output; replay with
    /// `-Dcdb.timespans.seed=<seed>`.
    @Test
    void randomSpansAnswerAsTheFilter() {
        System.out.printf("%s=%d%n", "cdb.timespans.seed", SEED);
        final Random random = new Random(SEED);
        int withSpans = 0;
        for (int i = 0; i < 200; i++) {
            final StringBuilder where = new StringBuilder();
            for (int k = random.nextInt(2); k >= 0; k--) {
                where.append('(');
                for (int j = 1 + random.nextInt(4); j >= 0; j--) {
                    final String one = minute(random.nextInt(MINUTES + 20) - 10);
                    final String other = minute(random.nextInt(MINUTES + 20) - 10);
                    where.append(switch (random.nextInt(5)) {
                        case 0 -> "ts < " + one + " AND ts >= " + other;
                        case 1 -> "ts BETWEEN " + one + " AND " + other;
                        case 2 -> "ts = " + one;
                        case 3 -> one + (random.nextBoolean() ? " < " : " <= ") + "ts AND ts <= " + other;
                        default -> random.nextInt(4) > 0 ? "ts IN (" + one + ", " + other + ')'
                                : "ts " + (random.nextBoolean() ? "< " : "> ") + one;
                    }).append(j > 0 ? " OR " : ")");
                }
                where.append(k > 0 ? " AND " : "");
            }
            final Plan plan = assertSame(store, "SELECT * FROM " + TABLES.get(i % 2) + " WHERE " + where
                    + (random.nextBoolean() ? " ORDER BY ts DESC" : ""));
            assertFrames(store, scan(plan), 1 + random.nextInt(50), answer(plan, store).rows());
            withSpans += spans(scan(plan)) > 0 ? 1 : 0;
        }
        assertThat(withSpans).isPositive();
    }

    /// Two spans that end at the first and the last instants a table can hold, over nine rows stamped with them. The
    /// spans are built, as SQL has no text for the last microseconds.
    @ParameterizedTest
    @CsvSource({
            // the ends of the first span and of the second, and the rows in them
            "-1, -1, 9223372036854775807, 9223372036854775807, 2",
            "0, 0, 9223372036854775806, 9223372036854775806, 2",
            "-9223372036854775808, 0, 9223372036854775807, 9223372036854775807, 3",
            "-9223372036854775808, -1, 9223372036854775806, 9223372036854775807, 3",
            "1000, 1000, 1002, 9223372036854775806, 4",
            "-9223372036854775808, -2, 2000, 9223372036854775804, 0",
            "1, 999, 1001, 9223372036854775805, 3"
    })
    void spansHoldTheLastInstants(
            final long from,
            final long to,
            final long nextFrom,
            final long nextTo,
            final int rows,
            @TempDir final Path edges
    ) {
        try (final Store own = Store.open(edges)) {
            for (final CdbType type : List.of(CdbType.TIMESTAMP, CdbType.TIMESTAMP_NS)) {
                final String table = type + "_edges";
                run(own, "CREATE TABLE " + table + " (ts " + type + ", n LONG) TIMESTAMP(ts) PARTITION BY YEAR");
                run(own, "INSERT INTO " + table + " VALUES (-1, 1), (0, 2), (999, 3), (1000, 4), (1000, 5),"
                        + " (1001, 6), (9223372036854775805, 7), (9223372036854775806, 8), (9223372036854775807, 9)");
                final boolean nanoseconds = type == CdbType.TIMESTAMP_NS;
                final Plan.Scan scan = new Plan.Scan(table, new int[] {0}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(),
                        false, List.of(new Field("ts", type)), nanoseconds,
                        new Plan.TimeRanges(new long[] {from, nextFrom}, new long[] {to, nextTo}, nanoseconds));
                assertFrames(own, scan, Frames.FRAME_ROWS, rows);
                assertThat(answer(scan, own).rows()).as("%s", type).isEqualTo(rows);
            }
        }
    }

    /// The latest buckets come from the last of many frames: a frame a span, more than the fewest that path needs.
    @Test
    void theLatestBucketsAreReadFromTheLastSpans() {
        final String spans = "ts IN ('2026-11-15T00:01', '2026-11-15T00:03', '2026-11-15T01:05',"
                + " '2026-11-15T01:07', '2026-11-15T01:09', '2026-11-15T02:11',"
                + " '2026-11-15T03:13', '2026-11-15T03:15', '2026-11-15T04:17', '2026-11-15T04:19',"
                + " '2026-11-15T05:21', '2026-11-15T05:23')";
        for (final String table : TABLES) {
            for (int limit = 1; limit <= 13; limit++) {
                final Plan plan = assertSame(store, "SELECT ts, sum(n) AS total, count(*) AS rows FROM " + table
                        + " WHERE " + spans + " SAMPLE BY 1m ORDER BY ts DESC LIMIT " + limit);
                assertThat(spans(scan(plan))).isEqualTo(12);
            }
        }
    }

    /// `EXPLAIN` shows the spans after the range they lie in, and nothing when there are none.
    @Test
    void thePlanShowsTheSpans() {
        assertThat(PlanText.of(assertSame(store, "SELECT ts FROM t WHERE ts < @01:00 OR ts >= @05:00"), _ -> null))
                .contains("[-inf, +inf) spans [-inf, 2026-11-15T01:00:00Z), [2026-11-15T05:00:00Z, +inf)");
        assertThat(PlanText.of(assertSame(store, "SELECT ts FROM t WHERE ts < @01:00"), _ -> null))
                .doesNotContain("spans");
    }

    /// The scan's own range still cuts the spans, as the filter may have left its bounds out.
    @Test
    void theRangeCutsTheSpans() {
        final long first = ChronoUnit.MICROS.between(Instant.EPOCH, START);
        final long minute = 60_000_000L;
        // minutes 10 to 19 and 70 to 79 inside a range of minutes 15 to 71
        final Plan.TimeRanges spans = new Plan.TimeRanges(new long[] {first + 10 * minute, first + 70 * minute},
                new long[] {first + 19 * minute, first + 79 * minute}, false);
        final Plan.Scan scan = new Plan.Scan("t", new int[] {0}, first + 15 * minute, first + 72 * minute,
                List.of(), false, List.of(new Field("ts", CdbType.TIMESTAMP)), false, spans);
        assertFrames(store, scan, Frames.FRAME_ROWS, 2 * (5 + 2));
    }

    /// Fills the tables once: every case but the last instants' only reads them.
    @BeforeAll
    static void writeTables() {
        store = Store.open(root.resolve("shared"));
        fill(store);
    }

    private static ParallelRows.Answer answer(final Plan plan, final Store store) {
        return ParallelRows.drain(Executor.open(plan, store, NOW));
    }

    // the frames of scan, in its order, hold rows rows and are no longer than frameRows; no two share a row
    private static void assertFrames(final Store store, final Plan.Scan scan, final int frameRows, final long rows) {
        try (final TableReader reader = store.reader(scan.table())) {
            final List<Frames.Frame> frames = Frames.of(scan, reader, frameRows);
            Frames.Frame last = null;
            long held = 0;
            for (final Frames.Frame frame : scan.newestFirst() ? frames.reversed() : frames) {
                assertThat(frame.toRow() - frame.fromRow()).isBetween(1L, (long) frameRows);
                if (last != null && last.partition() == frame.partition()) {
                    assertThat(frame.fromRow()).isGreaterThanOrEqualTo(last.toRow());
                } else if (last != null) {
                    assertThat(frame.partition()).isGreaterThan(last.partition());
                }
                held += frame.toRow() - frame.fromRow();
                last = frame;
            }
            assertThat(held).as("rows in the frames of %s", scan).isEqualTo(rows);
        }
    }

    // the plan of sql, whose answer is the one of the plan without shortcuts
    private static Plan assertSame(final Store store, final String sql) {
        final String text = timed(sql);
        final Plan plan = ParallelRows.plan(store, text, NOW);
        final Plan plain = PlainPlans.of(text, store::def, NOW);
        assertThat(answer(plan, store).differenceFrom(answer(plain, store), false)).as(text).isNull();
        return plan;
    }

    // the rows are written in two commits, so that a partition can have more than one part
    private static void fill(final Store store) {
        for (final String table : TABLES) {
            run(store, "CREATE TABLE " + table + " (ts " + ("t".equals(table) ? "TIMESTAMP" : "TIMESTAMP_NS")
                    + ", n LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY HOUR");
            for (int half = 0; half < 2; half++) {
                final StringBuilder rows = new StringBuilder("INSERT INTO ").append(table).append(" VALUES ");
                for (int m = 0; m < MINUTES; m++) {
                    rows.append(m == 0 ? "(" : ", (").append(minute(m)).append(", ")
                            .append(m % 7 == 0 ? "NULL" : String.valueOf((2 * m + half) * 7919 % 1000)).append(", '")
                            .append((char) ('a' + m * 31 % 5)).append("')");
                }
                run(store, rows.toString());
            }
        }
    }

    private static String minute(final int minute) {
        return '\'' + START.plus(minute, ChronoUnit.MINUTES).toString() + '\'';
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    private static Plan.Scan scan(final Plan plan) {
        return switch (plan) {
            case Plan.Scan scan -> scan;
            case Plan.Filter filter -> scan(filter.child());
            case Plan.Project project -> scan(project.child());
            case Plan.Sort sort -> scan(sort.child());
            case Plan.Limit limit -> scan(limit.child());
            case Plan.SampleBy sample -> scan(sample.child());
            case Plan.LatestOn latest -> scan(latest.child());
            default -> throw new AssertionError("no scan under " + plan);
        };
    }

    private static int spans(final Plan.Scan scan) {
        return scan.spans() == null ? 0 : scan.spans().from().length;
    }

    private static String timed(final String sql) {
        return sql.replaceAll("@(\\d\\d:\\d\\d)", "'2026-11-15T$1:00Z'");
    }
}
