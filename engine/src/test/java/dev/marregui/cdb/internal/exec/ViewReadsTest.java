package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.planner.ViewPlanner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// A read of a materialised view answers what its query answers, row for row and in time order, whichever part of the
/// view is stored and whichever is computed; it computes only what changed inside the time it is asked for, and hands
/// that on. The view is filled here by an `INSERT` of its query's rows, as nothing refreshes it.
class ViewReadsTest {

    // two days, so the base tables have two partitions and a view of hours has 48 buckets
    private static final int MINUTES = 2 * 24 * 60;
    private static final long NOW = 1_794_830_400_000_000L;
    private static final long SEED = Long.getLong("cdb.viewreads.seed", System.nanoTime());
    private static final Instant START = Instant.parse("2026-11-01T00:00:00Z");
    private static final int STEP_MINUTES = 7;

    @TempDir
    private Path root;

    /// The whole buckets of a computed time are counted by the calendar; without a bucket each stretch of time is one.
    /// Of two stretches both are counted: the second is the first eight years later, of as many days. A time with both
    /// its ends needs no store to tell where the rows are.
    @ParameterizedTest
    @CsvSource({
            "1, h, 2026-11-01T00:00:00Z, 2026-11-01T02:59:59.999999Z, 3",
            "15, m, 2026-11-01T00:15:00Z, 2026-11-01T00:59:59.999999Z, 3",
            "1, M, 2026-01-01T00:00:00Z, 2026-12-31T23:59:59.999999Z, 12",
            "3, M, 2026-01-01T00:00:00Z, 2026-12-31T23:59:59.999999Z, 4",
            "1, y, 2024-01-01T00:00:00Z, 2026-12-31T23:59:59.999999Z, 3",
            "0, '', 2024-01-01T00:00:00Z, 2026-12-31T23:59:59.999999Z, 1"
    })
    void countsTheBucketsOfATime(
            final long count,
            final String unit,
            final Instant from,
            final Instant to,
            final long buckets
    ) {
        final List<ViewInput> inputs = List.of(new ViewInput("t", ViewMapping.EXACT, count, unit, 0L, 0L));
        final TimeSpans computed = yearsLater(from, to, 0);

        assertThat(ViewReads.buckets(inputs, computed, null)).isEqualTo(buckets);
        assertThat(ViewReads.buckets(inputs, computed.union(yearsLater(from, to, 8)), null)).isEqualTo(2 * buckets);
    }

    /// A view whose inputs did not change since it was filled is its stored scan alone.
    @ParameterizedTest
    @EnumSource(Shape.class)
    void aCleanViewIsReadStored(final Shape shape) {
        try (final Store store = store(shape)) {
            fill(store);
            assertThat(expanded(store, "SELECT * FROM v")).startsWith("Scan v").doesNotContain("trades", "SetOp");
            assertAnswers(store, shape);
        }
    }

    /// A view that was never filled is its query alone.
    @ParameterizedTest
    @EnumSource(Shape.class)
    void aViewNeverFilledIsComputed(final Shape shape) {
        try (final Store store = store(shape)) {
            assertThat(expanded(store, "SELECT * FROM v")).contains("trades").doesNotContain("Scan v");
            assertAnswers(store, shape);
        }
    }

    /// A change in the middle is computed between two stored stretches; the whole of a view whose query reads
    /// everything is.
    @ParameterizedTest
    @EnumSource(Shape.class)
    void aChangeInTheMiddleIsComputed(final Shape shape) {
        try (final Store store = store(shape)) {
            fill(store);
            insert(store, "trades", 20 * 60 + 5);
            assertPieces(store, "SELECT * FROM v", shape == Shape.FULL ? 0 : 2, 1);
            assertAnswers(store, shape);
        }
    }

    /// A change of the other input, before the tolerance or the bucket it reaches into, is computed too.
    @ParameterizedTest
    @EnumSource(value = Shape.class, names = {"JOINED", "AS_OF_BUCKETS", "AS_OF_ROWS"})
    void aChangeOfTheOtherInputIsComputed(final Shape shape) {
        try (final Store store = store(shape)) {
            fill(store);
            // ten minutes before an hour ends: within the tolerance of rows of the next one
            insert(store, "quotes", 20 * 60 + 50);
            assertPieces(store, "SELECT * FROM v", 2, 1);
            assertAnswers(store, shape);
        }
    }

    /// Changes in the first and the last hour are computed on either side of the stored stretch; those outside of them
    /// hold no row and stay stored scans.
    @ParameterizedTest
    @EnumSource(value = Shape.class, names = "FULL", mode = EnumSource.Mode.EXCLUDE)
    void changesAtBothEdgesAreComputed(final Shape shape) {
        try (final Store store = store(shape)) {
            fill(store);
            insert(store, "trades", 1);
            insert(store, "trades", MINUTES - 1);
            assertPieces(store, "SELECT * FROM v", 3, 2);
            assertAnswers(store, shape);
        }
    }

    /// A condition on time that leaves the change out computes nothing; one that takes part of it computes it whole
    /// and answers the rows asked for.
    @ParameterizedTest
    @EnumSource(value = Shape.class, names = "FULL", mode = EnumSource.Mode.EXCLUDE)
    void onlyTheTimeAskedForIsComputed(final Shape shape) {
        try (final Store store = store(shape)) {
            fill(store);
            insert(store, "trades", 20 * 60 + 5);
            final String before = shape.time + " < '" + at(20 * 60) + "'";
            assertPieces(store, "SELECT * FROM v WHERE " + before, 1, 0);
            assertSame(store, "SELECT * FROM v WHERE " + before, shape.ordered(before));
            final String cut = shape.time + " >= '" + at(20 * 60 + 3) + "'";
            assertSame(store, "SELECT * FROM v WHERE " + cut, shape.ordered(cut));
        }
    }

    /// Hours whose rows were dropped from the table keep what the view stored, while a change of another hour is
    /// computed.
    @ParameterizedTest
    @EnumSource(value = Shape.class, names = {"SAMPLED", "GROUPED", "AS_OF_ROWS"})
    void droppedRowsKeepWhatWasStored(final Shape shape) {
        try (final Store store = store(shape)) {
            fill(store);
            final String first = shape.time + " < '" + at(24 * 60) + "'";
            final String second = shape.time + " >= '" + at(24 * 60) + "'";
            final ParallelRows.Answer stored = answer(store, shape.ordered(first));
            run(store, "ALTER TABLE trades DROP PARTITION LIST '2026-11-01'");
            insert(store, "trades", 30 * 60 + 5);
            assertPieces(store, "SELECT * FROM v WHERE " + first, 1, 0);
            assertThat(answer(store, "SELECT * FROM v WHERE " + first).differenceFrom(stored, false)).isNull();
            assertSame(store, "SELECT * FROM v WHERE " + second, shape.ordered(second));
        }
    }

    /// Changes, deletions and time conditions at random answer as the query does.
    @ParameterizedTest
    @EnumSource(Shape.class)
    void randomChangesAnswerAsTheQuery(final Shape shape) {
        System.out.println("ViewReadsTest seed=" + SEED);
        final Random random = new Random(SEED);
        try (final Store store = store(shape)) {
            fill(store);
            for (int round = 0; round < 12; round++) {
                for (int i = random.nextInt(4); i > 0; i--) {
                    insert(store, random.nextBoolean() ? "trades" : "quotes", random.nextInt(MINUTES));
                }
                if (random.nextInt(4) == 0) {
                    final int from = random.nextInt(MINUTES);
                    run(store, "DELETE FROM trades WHERE ts >= '" + at(from) + "' AND ts < '"
                            + at(from + random.nextInt(200)) + "'");
                }
                assertAnswers(store, shape);
                final int from = random.nextInt(MINUTES);
                final String where = shape.time + " >= '" + at(from) + "' AND " + shape.time + " < '"
                        + at(from + random.nextInt(MINUTES)) + "'";
                assertSame(store, "SELECT * FROM v WHERE " + where, shape.ordered(where));
            }
        }
    }

    /// A view over nanosecond times is cut and filtered in nanoseconds.
    @Test
    void nanosecondTimesAreCutInTheirUnit() {
        final String query = "SELECT ts, sum(qty) AS total FROM fine SAMPLE BY 1h";
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE fine (ts TIMESTAMP_NS, qty LONG) TIMESTAMP(ts) PARTITION BY DAY");
            for (int hour = 0; hour < 6; hour++) {
                run(store, "INSERT INTO fine VALUES ('2026-11-01T0" + hour + ":59:59.999999999Z', " + hour + ")");
            }
            create(store, "", query);
            fill(store);
            run(store, "INSERT INTO fine VALUES ('2026-11-01T03:00:00.000000000Z', 100)");
            assertPieces(store, "SELECT * FROM v", 2, 1);
            assertSame(store, "SELECT * FROM v", query);
            assertSame(store, "SELECT * FROM v WHERE ts > '2026-11-01T02:00:00.000000001Z'",
                    "SELECT * FROM (" + query + ") WHERE ts > '2026-11-01T02:00:00.000000001Z'");
        }
    }

    /// A view's last-instant slice includes the last row only when the input scan's upper end is open.
    @Test
    void narrowingAtTheLastInstantKeepsTheInputsUpperBound() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE t (ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY YEAR");
            run(store, "INSERT INTO t VALUES (5), (9223372036854775807)");
            final List<Field> fields = List.of(new Field("ts", CdbType.TIMESTAMP));
            final Plan.Scan stored = new Plan.Scan("v", new int[] {0}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(),
                    false, fields);
            final List<ViewInput> inputs = List.of(new ViewInput("t", ViewMapping.EXACT, 1, "U", 0L, 0L));
            // These input scans enforce their timestamp bounds without a residual predicate.
            for (final long upper : new long[] {Long.MAX_VALUE, 10L}) {
                final Plan.Scan scan = new Plan.Scan("t", new int[] {0}, Long.MIN_VALUE, upper, List.of(),
                        false, fields);
                final Plan.ViewScan view = new Plan.ViewScan("v", stored, scan, 0, inputs);
                final Plan last = ViewReads.restricted(view, Long.MAX_VALUE, Long.MAX_VALUE);
                assertThat(ParallelRows.drain(Executor.open(last, store, NOW)).rows())
                        .as("input upper bound %s", upper).isEqualTo(upper == Long.MAX_VALUE ? 1 : 0);
            }
        }
    }

    /// A view under a join, in a set of an `IN` and read twice in one query is the same rows as its query there.
    @Test
    void aViewInsideAQueryAnswersAsItsQuery() {
        try (final Store store = store(Shape.SAMPLED)) {
            fill(store);
            insert(store, "trades", 20 * 60 + 5);
            for (final String around : List.of(
                    "SELECT t.ts, x.total FROM trades t ASOF JOIN %s x ON (sym)",
                    "SELECT ts, qty FROM trades WHERE qty IN (SELECT total FROM %s)",
                    "SELECT count(*) FROM (SELECT ts FROM %1$s UNION ALL SELECT ts FROM %1$s)")) {
                assertSame(store, around.formatted("v"),
                        around.formatted('(' + Shape.SAMPLED.sql + " ORDER BY ts)"));
            }
        }
    }

    /// A statement that writes from a view reads it as a query does.
    @Test
    void aStatementReadsAView() {
        try (final Store store = store(Shape.SAMPLED)) {
            fill(store);
            insert(store, "trades", 20 * 60 + 5);
            run(store, "CREATE TABLE kept (ts TIMESTAMP, total LONG) TIMESTAMP(ts) PARTITION BY DAY");
            run(store, "INSERT INTO kept SELECT ts, total FROM v");
            final String query = "SELECT ts, total FROM (" + Shape.SAMPLED.sql + ")";
            assertThat(answer(store, "SELECT sum(total) AS s, count(*) AS n FROM kept").differenceFrom(
                    answer(store, "SELECT sum(total) AS s, count(*) AS n FROM (" + query + ")"), false)).isNull();
            run(store, "DELETE FROM kept WHERE total IN (SELECT total FROM v)");
            assertThat(answer(store, "SELECT * FROM kept").rows()).isZero();
        }
    }

    /// Rows older than the view keeps are still computed for a read.
    @Test
    void whatIsOlderThanTheViewKeepsIsComputed() {
        try (final Store store = store(Shape.SAMPLED)) {
            run(store, "ALTER TABLE v SET TTL 1 DAY");
            assertPieces(store, "SELECT * FROM v", 0, 1);
            assertAnswers(store, Shape.SAMPLED);
        }
    }

    /// A commit between the view's state being read and its scans opening is in the answer: the read is opened again.
    @Test
    void aCommitWhileTheScansOpenIsRead() {
        try (final Store store = store(Shape.SAMPLED)) {
            fill(store);
            final AtomicInteger opened = new AtomicInteger();
            final ParallelRows.Answer read = ScopedValue.where(ViewReads.AFTER_CAPTURE, () -> {
                if (opened.getAndIncrement() == 0) {
                    insert(store, "trades", 20 * 60 + 5);
                }
            }).call(() -> answer(store, "SELECT * FROM v"));
            assertThat(opened).hasValue(2);
            assertThat(read.differenceFrom(answer(store, Shape.SAMPLED.ordered()), false)).isNull();
        }
    }

    /// A table that commits each time the read opens does not hold it: after three more tries it answers.
    @Test
    void aReadStopsOpeningAgain() {
        try (final Store store = store(Shape.SAMPLED)) {
            fill(store);
            final AtomicInteger opened = new AtomicInteger();
            final ParallelRows.Answer read = ScopedValue.where(ViewReads.AFTER_CAPTURE,
                    () -> insert(store, "trades", 20 * 60 + opened.getAndIncrement()))
                    .call(() -> answer(store, "SELECT * FROM v"));
            assertThat(opened).hasValue(1 + Executor.VIEW_REBUILDS_MAX);
            assertThat(read.rows()).isPositive();
        }
    }

    /// What a read computed is asked to be stored once and recorded once, however often the cursor is closed; a read
    /// of stored rows alone does neither.
    @Test
    void whatIsComputedIsHandedOnAndRecorded() {
        try (final Store store = store(Shape.SAMPLED)) {
            final List<TimeSpans> requested = new ArrayList<>();
            store.views().listen(new Views.Listener() {
                @Override
                public void columnsChanged(final String view) {
                    // only the reads are of interest
                }

                @Override
                public void dirty(final String view) {
                    // only the reads are of interest
                }

                @Override
                public void requested(final String view, final TimeSpans output) {
                    assertThat(view).isEqualTo("v");
                    requested.add(output);
                }
            });
            final ParallelRows.Answer all = answer(store, "SELECT * FROM v");
            assertThat(requested).containsExactly(TimeSpans.ALL);
            assertSample(store, 48, all.rows());
            fill(store);
            requested.clear();
            answer(store, "SELECT * FROM v");
            assertThat(requested).isEmpty();
            assertSample(store, 48, all.rows());
            insert(store, "trades", 20 * 60 + 5);
            final Cursor rows = Executor.open(ParallelRows.plan(store, "SELECT * FROM v", NOW), store, NOW);
            rows.close();
            rows.close();
            final long hour = micros(20 * 60);
            assertThat(requested).containsExactly(TimeSpans.of(hour, hour + 3_600_000_000L - 1L));
            assertSample(store, 49, all.rows());
        }
    }

    /// A view that cannot be refreshed answers what it has stored.
    @Test
    void anInvalidViewAnswersWhatItHas() {
        try (final Store store = store(Shape.SAMPLED)) {
            fill(store);
            final ParallelRows.Answer stored = answer(store, "SELECT * FROM v");
            insert(store, "trades", 20 * 60 + 5);
            store.views().invalid("v", Views.Invalidity.NOT_PLANNED, "its query fails");
            assertThat(answer(store, "SELECT * FROM v").differenceFrom(stored, false)).isNull();
            store.views().valid("v");
            assertAnswers(store, Shape.SAMPLED);
        }
    }

    private static ParallelRows.Answer answer(final Store store, final String sql) {
        return ParallelRows.drain(Executor.open(ParallelRows.plan(store, sql, NOW), store, NOW));
    }

    private static void assertAnswers(final Store store, final Shape shape) {
        assertSame(store, "SELECT * FROM v", shape.ordered());
    }

    private static void assertPieces(final Store store, final String sql, final int stored, final int computed) {
        assertThat(Executor.explain(ParallelRows.plan(store, sql, NOW), store, NOW))
                .contains("-- pieces: " + stored + " stored, " + computed + " computed");
    }

    // the one sample of reads in this test's minute
    private static void assertSample(final Store store, final long buckets, final long rows) {
        assertThat(store.views().statuses().getFirst().samples()).filteredOn(Views.Sample::read).singleElement()
                .satisfies(s -> {
                    assertThat(s.buckets()).isEqualTo(buckets);
                    assertThat(s.rows()).isEqualTo(rows);
                    assertThat(s.nanos()).isPositive();
                });
    }

    private static void assertSame(final Store store, final String sql, final String expected) {
        assertThat(answer(store, sql).differenceFrom(answer(store, expected), false)).as(sql).isNull();
    }

    private static String at(final int minute) {
        return START.plus(minute, ChronoUnit.MINUTES).toString();
    }

    private static void create(final Store store, final String mode, final String query) {
        final Plan plan = Planner.plan(Parser.parse("CREATE MATERIALIZED VIEW v " + mode + "AS " + query), store::def,
                NOW);
        store.create(((Plan.CreateView) plan).def(), false);
    }

    private static String expanded(final Store store, final String sql) {
        return PlanText.of(ViewReads.expand(ParallelRows.plan(store, sql, NOW), store).plan(), _ -> null);
    }

    // stores the whole answer of the view's query, and says so
    private static void fill(final Store store) {
        final TableDef def = store.def("v");
        final Map<String, Long> upTo = store.views().begin("v");
        final Plan.ViewScan view = ViewPlanner.scan(def, store::def, NOW);
        final Plan rows = new Plan.Sort(view.query(), List.of(new Plan.SortKey(view.timestamp(), false)), -1);
        final int[] columns = IntStream.range(0, def.columns().size()).toArray();
        ScopedValue.where(Store.VIEW_WRITE, "v").run(() ->
                Executor.execute(new Plan.Insert("v", columns, null, List.of(rows)), store, NOW));
        final Map<String, TimeSpans> covered = new HashMap<>();
        for (final ViewInput in : def.view().inputs()) {
            covered.put(in.table(), TimeSpans.ALL);
        }
        store.views().cleared("v", TimeSpans.ALL, covered, upTo);
    }

    // one row more, that every query of a shape shows: the greatest of its hour
    private static void insert(final Store store, final String table, final int minute) {
        run(store, "INSERT INTO " + table + " VALUES ('" + at(minute) + "', 'b', " + (100_000 + minute) + ")");
    }

    private static long micros(final int minute) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, START.plus(minute, ChronoUnit.MINUTES));
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    private static TimeSpans yearsLater(final Instant from, final Instant to, final int years) {
        return TimeSpans.of(
                ChronoUnit.MICROS.between(Instant.EPOCH, from.atOffset(ZoneOffset.UTC).plusYears(years)),
                ChronoUnit.MICROS.between(Instant.EPOCH, to.atOffset(ZoneOffset.UTC).plusYears(years)));
    }

    // two tables with a row every few minutes for two days, and the view, not filled
    private Store store(final Shape shape) {
        final Store store = Store.open(root);
        try {
            for (final String table : List.of("trades", "quotes")) {
                run(store, "CREATE TABLE " + table + " (ts TIMESTAMP, sym SYMBOL, "
                        + ("trades".equals(table) ? "qty" : "price") + " LONG) TIMESTAMP(ts) PARTITION BY DAY");
                final StringBuilder rows = new StringBuilder("INSERT INTO ").append(table).append(" VALUES ");
                // the last hour of the quotes starts before that of the trades: each has rows of its own
                for (int minute = "trades".equals(table) ? 3 : 0; minute < MINUTES; minute += STEP_MINUTES) {
                    rows.append(minute < STEP_MINUTES ? "" : ", ").append("('").append(at(minute)).append("', '")
                            .append((char) ('a' + minute * 31 % 3)).append("', ").append(minute * 7919 % 1000)
                            .append(')');
                }
                run(store, rows.toString());
            }
            create(store, shape.mode, shape.sql);
            return store;
        } catch (final RuntimeException | Error e) {
            store.close();
            throw e;
        }
    }

    /// The queries read through a view: one per shape a view can have. The grouped one gives its rows out of time
    /// order.
    private enum Shape {
        SAMPLED("ts", "", "SELECT ts, sym, sum(qty) AS total, count(*) AS n FROM trades SAMPLE BY 1h"),
        GROUPED("hour", "", "SELECT timestamp_floor('1h', ts) AS hour, sym, max(qty) AS most FROM trades"
                + " GROUP BY hour, sym ORDER BY sym, hour"),
        JOINED("hour", "", "SELECT t.hour AS hour, t.q AS q, u.p AS p"
                + " FROM (SELECT timestamp_floor('1h', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour) t"
                + " JOIN (SELECT timestamp_floor('1h', ts) AS hour, max(price) AS p FROM quotes GROUP BY hour) u"
                + " ON t.hour = u.hour"),
        AS_OF_BUCKETS("hour", "", "SELECT timestamp_floor('1h', t.ts) AS hour, max(q.price) AS p, count(q.price) AS n"
                + " FROM trades t ASOF JOIN quotes q ON (sym) TOLERANCE 20m GROUP BY hour"),
        AS_OF_ROWS("ts", "", "SELECT t.ts, t.qty, q.price FROM trades t ASOF JOIN quotes q ON (sym) TOLERANCE 20m"),
        FULL("ts", "FULL REFRESH ", "SELECT * FROM trades LATEST ON ts PARTITION BY sym");

        private final String mode;
        private final String sql;
        private final String time;

        Shape(final String time, final String mode, final String sql) {
            this.time = time;
            this.mode = mode;
            this.sql = sql;
        }

        // the query's rows as the view gives them
        private String ordered() {
            return "SELECT * FROM (" + sql + ") ORDER BY " + time;
        }

        private String ordered(final String where) {
            return "SELECT * FROM (" + sql + ") WHERE " + where + " ORDER BY " + time;
        }
    }
}
