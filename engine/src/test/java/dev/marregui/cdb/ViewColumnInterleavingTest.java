package dev.marregui.cdb;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;
import java.util.random.RandomGenerator;
import java.util.random.RandomGenerator.SplittableGenerator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.exec.TwoSeedRandom;

import static org.assertj.core.api.Assertions.assertThat;

/// Views read while the columns of their tables change, while they are dropped and made again, while rows come in and
/// while they are refreshed. A view answers what its query answers, or is listed `invalid` with a reason and answers
/// the rows it has stored.
///
/// The check of one read needs no pause of the other threads. A reader takes the query's answer, then the listing, the
/// view's answer and the listing again, then the query's answer once more. What the query answered alike both times it
/// answered all the while between, as no answer comes back once it has changed: rows are only added, a later row only
/// raises the value of its bucket, and the read counts only if no change of columns began during it and at most one was
/// already running, which commits once. So the view had one right answer, bucket by bucket, and a bucket that changed
/// between the two answers of the query is not judged. A read that judges nothing is made again, a few times.
///
/// The seeds give each thread its statements. The order the threads run them in is the machine's, and so is the number
/// of steps of the threads that go on until the last change of columns and the last making of a view: a run repeated
/// from its seeds makes the same changes and views, not the same interleaving.
class ViewColumnInterleavingTest {

    /// How often a reader makes a read again that judged nothing.
    private static final int ATTEMPTS = 3;
    /// The buckets the rows fall in, an hour each, over the day partitions of two days.
    private static final int BUCKETS = 16;
    /// Each with the statement that takes it back.
    private static final List<Change> CHANGES = List.of(
            new Change("ALTER TABLE t ADD COLUMN w LONG", "ALTER TABLE t DROP COLUMN w"),
            new Change("ALTER TABLE t DROP COLUMN spare", "ALTER TABLE t ADD COLUMN spare LONG"),
            new Change("ALTER TABLE t RENAME COLUMN spare TO kept", "ALTER TABLE t RENAME COLUMN kept TO spare"),
            new Change("ALTER TABLE t ADD COLUMN extra LONG", "ALTER TABLE t DROP COLUMN extra"),
            new Change("ALTER TABLE u ADD COLUMN extra LONG", "ALTER TABLE u DROP COLUMN extra"));
    private static final List<String> CLAUSES = List.of("REFRESH ON READ", "REFRESH ON COMMIT", "REFRESH EVERY 20T");
    /// How long the threads get to end once a run does: as long as a statement under way waits at most.
    private static final long END_SECONDS = 30L;
    /// The columns of t that come and go: one a view reads, one that makes a name of the join ambiguous, one unread.
    private static final List<String> FIELDS = List.of("spare", "w", "extra");
    /// The statements shown of each thread.
    private static final int LAST = 8;
    /// Of the order of what a change of columns or the making of a view takes.
    private static final long MAX_APART_NANOS = TimeUnit.MILLISECONDS.toNanos(4);
    /// Of the order of what a commit takes, so that the tables are at rest about half of the time.
    private static final long MAX_PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(60);
    /// The part of a run, in percent, a view is there for before a run that never judged a read of it fails: one there
    /// for less may have had no read that no change came between.
    private static final int MIN_THERE_PERCENT = 50;
    /// All give the same columns, so that a view made again with another query has the table it had.
    private static final List<String> QUERIES = List.of(
            "SELECT ts, sum(qty) AS q FROM t SAMPLE BY 1h",
            "SELECT ts, max(qty) AS q FROM t SAMPLE BY 1h",
            "SELECT ts, sum(spare) AS q FROM t SAMPLE BY 1h",
            "SELECT timestamp_floor('1h', t.ts) AS ts, sum(w) AS q FROM t ASOF JOIN u ON (sym) TOLERANCE 10s"
                    + " GROUP BY 1");
    private static final int READERS = 3;
    private static final Instant START = Instant.parse("2026-06-20T16:00:00Z");
    /// The column changes, and the times a view is made again. A step takes seconds on a loaded machine: this many stay
    /// under a minute there. The other threads do what they can meanwhile.
    private static final int STEPS = Integer.getInteger("cdb.view.interleave.steps", 12);
    /// The readers, and one thread each for SQL rows, appended rows, columns, making views, refreshing them, and
    /// watching for a query that is refused.
    private static final int THREADS = READERS + 6;
    private static final List<String> VIEWS = List.of("v0", "v1", "v2", "v3");
    /// The most a run may take before the test calls it stuck: a statement waits 30 s at most, and a loaded machine
    /// needs under 3 s for a step.
    private static final long WAIT_SECONDS = 120L + 5L * STEPS;

    @TempDir
    private Path root;

    /// The check itself: it tells each wrong answer, and none where a change came between or the view was made again.
    @Test
    void aWrongAnswerIsTold() {
        final Answer rows = new Answer(Map.of(1L, "5", 2L, "7"), null, false);
        final Answer more = new Answer(Map.of(1L, "6", 2L, "7"), null, false);
        final Answer other = new Answer(Map.of(1L, "5", 2L, "8"), null, false);
        final Answer none = new Answer(Map.of(), null, false);
        final Answer refused = new Answer(Map.of(), "ambiguous", false);
        final Listed valid = new Listed("valid", null, "q", 2L);
        final Listed filling = new Listed("filling", null, "q", 0L);
        final Listed invalid = new Listed("invalid", "ambiguous", "q", 2L);
        final Listed silent = new Listed("invalid", null, "q", 2L);

        assertThat(new Read(true, Made.NEVER, valid, rows, valid, rows, valid, rows).verdict())
                .isEqualTo(Verdict.RIGHT);
        assertThat(new Read(true, Made.NEVER, valid, rows, valid, other, valid, rows).verdict())
                .isEqualTo(Verdict.OTHER_ROWS);
        assertThat(new Read(true, Made.NEVER, valid, rows, valid, refused, valid, rows).verdict())
                .isEqualTo(Verdict.REFUSED_WHILE_ITS_QUERY_RUNS);
        // only the bucket that stayed is judged
        assertThat(new Read(true, Made.NEVER, valid, rows, valid, more, valid, more).verdict())
                .isEqualTo(Verdict.RIGHT);
        assertThat(new Read(true, Made.NEVER, valid, rows, valid, other, valid, more).verdict())
                .isEqualTo(Verdict.OTHER_ROWS);
        assertThat(new Read(true, Made.NEVER, valid, refused, valid, rows, valid, refused).verdict())
                .isEqualTo(Verdict.VALID_WHILE_REFUSED);
        assertThat(new Read(true, Made.NEVER, filling, refused, filling, none, filling, refused).verdict())
                .isEqualTo(Verdict.FILLING_WHILE_REFUSED);
        assertThat(new Read(true, Made.NEVER, valid, refused, valid, rows, invalid, refused).verdict())
                .isEqualTo(Verdict.VALID_WHILE_REFUSED);
        assertThat(new Read(true, Made.NEVER, valid, refused, invalid, rows, invalid, refused).verdict())
                .isEqualTo(Verdict.RIGHT);
        assertThat(new Read(true, Made.NEVER, valid, refused, invalid, none, invalid, refused).verdict())
                .isEqualTo(Verdict.NOT_WHAT_IS_STORED);
        assertThat(new Read(true, Made.NEVER, valid, refused, silent, rows, silent, refused).verdict())
                .isEqualTo(Verdict.NO_REASON);
        assertThat(new Read(true, Made.NEVER, valid, rows, valid, rows, valid, refused).verdict())
                .isEqualTo(Verdict.NOT_JUDGED);
        assertThat(new Read(false, Made.NEVER, valid, rows, valid, other, valid, rows).verdict())
                .isEqualTo(Verdict.NOT_JUDGED);
        assertThat(new Read(true, Made.ONCE, invalid, refused, valid, none, valid, rows).verdict())
                .isEqualTo(Verdict.EMPTY_WHEN_MADE_AGAIN);
        assertThat(new Read(true, Made.OFTEN, invalid, refused, valid, none, valid, rows).verdict())
                .isEqualTo(Verdict.NOT_JUDGED);
    }

    /// The check once all is still: a view is there with the rows of its query, or invalid for the reason its query is
    /// refused with, or gone when it was dropped and not made again.
    @Test
    void aWrongViewAtRestIsTold() {
        final Answer rows = new Answer(Map.of(1L, "5"), null, false);
        final Answer other = new Answer(Map.of(1L, "6"), null, false);
        final Answer refused = new Answer(Map.of(), "ambiguous", false);
        final Listed valid = new Listed("valid", null, "q", 1L);
        final Listed invalid = new Listed("invalid", "cannot plan: ambiguous", "q", 1L);
        final Listed otherwise = new Listed("invalid", "unknown", "q", 1L);
        final Listed silent = new Listed("invalid", null, "q", 1L);

        assertThat(new Rest(true, rows, valid, rows).verdict()).isEqualTo(Verdict.RIGHT);
        assertThat(new Rest(true, rows, valid, other).verdict()).isEqualTo(Verdict.WRONG_AT_REST);
        assertThat(new Rest(true, rows, valid, refused).verdict()).isEqualTo(Verdict.WRONG_AT_REST);
        assertThat(new Rest(true, rows, invalid, rows).verdict()).isEqualTo(Verdict.WRONG_AT_REST);
        assertThat(new Rest(true, refused, invalid, rows).verdict()).isEqualTo(Verdict.RIGHT);
        assertThat(new Rest(true, refused, valid, rows).verdict()).isEqualTo(Verdict.WRONG_AT_REST);
        assertThat(new Rest(true, refused, otherwise, rows).verdict()).isEqualTo(Verdict.WRONG_AT_REST);
        assertThat(new Rest(true, refused, silent, rows).verdict()).isEqualTo(Verdict.WRONG_AT_REST);
        assertThat(new Rest(true, rows, null, rows).verdict()).isEqualTo(Verdict.LOST);
        assertThat(new Rest(false, rows, null, refused).verdict()).isEqualTo(Verdict.RIGHT);
        assertThat(new Rest(false, rows, null, rows).verdict()).isEqualTo(Verdict.THERE_AFTER_ITS_DROP);
        assertThat(new Rest(false, rows, valid, refused).verdict()).isEqualTo(Verdict.THERE_AFTER_ITS_DROP);
    }

    /// Every read a reader can judge is right while columns, views and rows change, and some read is judged of each
    /// view that was there for most of the run. Once all is still, each view gives the rows of its query, or is invalid
    /// for the reason its query is refused with, both as the run left it and after a refresh.
    @Test
    void readsUnderColumnChangesAreTheQuerysOrInvalid() throws Exception {
        final TwoSeedRandom seeds = TwoSeedRandom.of("cdb.view.interleave", "ViewColumnInterleavingTest");
        System.out.println("ViewColumnInterleavingTest [cdb.view.interleave.steps=" + STEPS + ']');
        try (final Cdb cdb = Cdb.open(root)) {
            final Load load = new Load(cdb, new SplittableRandom(seeds.nextLong()));
            load.run();
            load.checkAtRest();
            System.out.println("ViewColumnInterleavingTest judged=" + load.judged + " wrong=" + load.wrong + ' '
                    + load.failures.keySet());
            assertThat(load.failures.values()).as("wrong answers, the seeds are in the output").isEmpty();
            assertThat(load.neverJudged()).as("views no read of which was judged, of %s", load.judged).isEmpty();
        }
    }

    private static <T> T any(final List<T> of, final RandomGenerator random) {
        return of.get(random.nextInt(of.size()));
    }

    /// The rows of a query, each bucket's value by its time, or why it was refused.
    ///
    /// @param passing refused for the machine's load, which says nothing of the query
    private record Answer(Map<Long, String> rows, String refusalOrNull, boolean passing) {

        @Override
        public String toString() {
            return refused() ? "refused: " + refusalOrNull : rows.toString();
        }

        private boolean refused() {
            return refusalOrNull != null;
        }
    }

    private record Change(String statement, String undo) {
    }

    /// The last statements of one thread, each with the ticks of the test's clock it began and ended at.
    private static final class Journal {

        private final AtomicLong clock;
        private final Deque<String> last = new ArrayDeque<>();
        private final String name;
        private int step;

        private Journal(final String name, final AtomicLong clock) {
            this.name = name;
            this.clock = clock;
        }

        @Override
        public synchronized String toString() {
            return name + ", step " + step + ":\n    " + String.join("\n    ", last);
        }

        private synchronized void begun(final String what) {
            if (last.size() == LAST) {
                last.removeFirst();
            }
            last.addLast(clock.incrementAndGet() + ".. " + what);
        }

        private synchronized void ended(final String how) {
            last.addLast(last.removeLast() + " .." + clock.incrementAndGet() + ' ' + how);
        }

        private synchronized void step(final int number) {
            step = number;
        }

        private synchronized String where() {
            return name + ", step " + step;
        }
    }

    /// A view's row of `materialized_views()`.
    private record Listed(String state, String reasonOrNull, String query, long storedRows) {

        private boolean invalid() {
            return "invalid".equals(state);
        }
    }

    /// Two tables, the views of them, and the threads that change and read them.
    private static final class Load {

        private final Cdb cdb;
        // the threads whose steps are counted: the others end with them
        private final CountDownLatch changing = new CountDownLatch(2);
        private final AtomicLong clock = new AtomicLong();
        // the changes of columns, and the appended rows that can make one: those begun, and those that ended
        private final AtomicInteger columnsBegun = new AtomicInteger();
        private final AtomicInteger columnsEnded = new AtomicInteger();
        // the first of each kind
        private final ConcurrentMap<Verdict, String> failures = new ConcurrentSkipListMap<>();
        private final List<Journal> journals = new ArrayList<>();
        // by view: the reads judged
        private final AtomicIntegerArray judged = new AtomicIntegerArray(VIEWS.size());
        // by view: odd while it is dropped and made again
        private final List<AtomicInteger> made = VIEWS.stream().map(_ -> new AtomicInteger()).toList();
        // each row a larger one than those before
        private final AtomicLong quantity = new AtomicLong();
        // by view, changed only while the view is made again
        private final AtomicReferenceArray<String> queries = new AtomicReferenceArray<>(QUERIES.toArray(String[]::new));
        private final SplittableGenerator random;
        // by view; the maker's while the threads run, the main thread's before and after
        private final List<Stay> stays = VIEWS.stream().map(_ -> new Stay()).toList();
        // ended when a run fails, so that neither thread waits for one that is gone
        private final Phaser together = new Phaser(2);
        private final AtomicInteger wrong = new AtomicInteger();
        // of the main thread
        private long ranNanos;
        // written by the main thread when a run ends or fails, read by every thread before a step
        private volatile boolean stopping;

        private Load(final Cdb cdb, final SplittableGenerator random) {
            this.cdb = cdb;
            this.random = random;
            cdb.run("CREATE TABLE t (ts TIMESTAMP, sym SYMBOL, qty LONG, spare LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE u (ts TIMESTAMP, sym SYMBOL, w LONG) TIMESTAMP(ts) PARTITION BY DAY");
            for (int bucket = 0; bucket < BUCKETS; bucket++) {
                final Instant at = START.plusSeconds(3_600L * bucket);
                cdb.run("INSERT INTO t VALUES ('" + at + "', 'a', " + quantity.incrementAndGet() + ", 1)");
                cdb.run("INSERT INTO u VALUES ('" + at + "', 'a', 1)");
            }
            for (int view = 0; view < VIEWS.size(); view++) {
                cdb.run("CREATE MATERIALIZED VIEW " + VIEWS.get(view) + ' ' + any(CLAUSES, random) + " AS "
                        + QUERIES.get(view));
                cdb.run("REFRESH MATERIALIZED VIEW " + VIEWS.get(view));
            }
        }

        // The making of a view waits for the commits under way in its tables: writers without a pause leave it hardly a
        // moment. The pause waits for nothing.
        private static Step paced(final Step step) {
            return (own, journal) -> {
                step.run(own, journal);
                LockSupport.parkNanos(own.nextLong(MAX_PAUSE_NANOS));
            };
        }

        // null when it ran
        private static String refusal(final Journal journal, final String what, final Runnable work) {
            journal.begun(what);
            try {
                work.run();
            } catch (final CdbException e) {
                journal.ended("refused: " + e.getMessage());
                return String.valueOf(e.getMessage());
            }
            journal.ended("done");
            return null;
        }

        private Answer answer(final String sql) {
            final CdbResult result;
            try {
                result = cdb.run(sql);
            } catch (final CdbException e) {
                return new Answer(Map.of(), String.valueOf(e.getMessage()), e.isNotYetApplied() || e.isMemoryBusy());
            }
            final Map<Long, String> rows = new TreeMap<>();
            for (int row = 0; row < result.rowCount(); row++) {
                // a bucket answered twice has both values, which no query gives
                rows.merge(result.getLong(row, 0), result.isNull(row, 1) ? "null" : "" + result.getLong(row, 1),
                        (one, two) -> one + " and " + two);
            }
            return new Answer(rows, null, false);
        }

        private void append(final RandomGenerator own, final Journal journal) {
            final long atMicros = (START.getEpochSecond() + 3_600L * own.nextInt(BUCKETS) + own.nextInt(30))
                    * 1_000_000L;
            final long value = quantity.incrementAndGet();
            final String field = own.nextInt(100) < 25 ? any(FIELDS, own) : null;
            final Runnable row = () -> {
                try (final CdbAppender appender = cdb.appender()) {
                    appender.table("t").symbol("sym", "a").longColumn("qty", value);
                    if (field != null) {
                        appender.longColumn(field, 1L);
                    }
                    appender.at(atMicros);
                    appender.flush();
                }
            };
            final String what = "append to t: qty=" + value + (field == null ? "" : ", " + field + "=1");
            if (field == null) {
                refusal(journal, what, row);
            } else {
                changing(() -> refusal(journal, what, row));
            }
        }

        // a change the table refuses, as the appender made it before, counts as made
        private void changeColumns(final RandomGenerator own, final Journal journal, final boolean[] changed) {
            final int index = own.nextInt(changed.length);
            final Change change = CHANGES.get(index);
            meet(own);
            changing(() -> refusal(journal, changed[index] ? change.undo : change.statement));
            changed[index] = !changed[index];
        }

        private void changing(final Runnable change) {
            columnsBegun.incrementAndGet();
            try {
                change.run();
            } finally {
                columnsEnded.incrementAndGet();
            }
        }

        // with every thread ended: what is right now stays so. A refresh repairs what a view has wrong, so each is
        // judged before it as well
        private void checkAtRest() {
            for (int view = 0; view < VIEWS.size(); view++) {
                final Answer query = checkAtRest(view, "as the run left it");
                if (stays.get(view).there && !query.refused()) {
                    String refreshed = "refreshed";
                    try {
                        cdb.run("REFRESH MATERIALIZED VIEW " + VIEWS.get(view));
                    } catch (final CdbException e) {
                        refreshed = "refresh refused: " + e.getMessage();
                        wrong.incrementAndGet();
                        failures.putIfAbsent(Verdict.REFRESH_REFUSED, VIEWS.get(view) + ' ' + refreshed
                                + lastStatements());
                    }
                    checkAtRest(view, refreshed);
                }
            }
        }

        // returns what the view's query answers
        private Answer checkAtRest(final int view, final String when) {
            final String name = VIEWS.get(view);
            final Answer query = answer(queries.get(view));
            final Rest rest = new Rest(stays.get(view).there, query, listed(name), answer("SELECT * FROM " + name));
            final Verdict verdict = rest.verdict();
            if (verdict != Verdict.RIGHT) {
                wrong.incrementAndGet();
                failures.putIfAbsent(verdict, name + " at rest, " + when + rest + lastStatements());
            }
            return query;
        }

        private void insert(final RandomGenerator own, final Journal journal) {
            final int second = own.nextInt(30);
            final String at = "'" + START.plusSeconds(3_600L * own.nextInt(BUCKETS) + second) + "'";
            switch (own.nextInt(3)) {
                // the later row of u the larger: the row a join takes then only ever grows
                case 0 -> require(journal, "INSERT INTO u (ts, sym, w) VALUES (" + at + ", 'a', " + (second + 1) + ')');
                case 1 -> require(journal, "INSERT INTO t (ts, sym, qty) VALUES (" + at + ", 'a', "
                        + quantity.incrementAndGet() + ')');
                // refused while t has no such column
                default -> refusal(journal, "INSERT INTO t (ts, sym, qty, spare) VALUES (" + at + ", 'a', "
                        + quantity.incrementAndGet() + ", 1)");
            }
        }

        private String lastStatements() {
            final StringBuilder text = new StringBuilder("\n  the last statements, from tick .. to tick:");
            journals.forEach(journal -> text.append("\n  ").append(journal));
            return text.toString();
        }

        private Listed listed(final String view) {
            final CdbResult result = cdb.run("SELECT state, reason, query, stored_rows FROM materialized_views()"
                    + " WHERE view_name = '" + view + "'");
            return result.rowCount() == 0 ? null : new Listed(result.getText(0, 0),
                    result.isNull(0, 1) ? null : result.getText(0, 1), result.getText(0, 2), result.getLong(0, 3));
        }

        private Made made(final int view, final int madeBefore) {
            final int makings = madeBefore % 2 == 0 ? made.get(view).get() - madeBefore : Integer.MAX_VALUE;
            return makings == 0 ? Made.NEVER : makings <= 2 ? Made.ONCE : Made.OFTEN;
        }

        // with the query it had, or another; refused, and left out until its next turn, while the query does not plan
        private void makeAgain(final RandomGenerator own, final Journal journal) {
            final int view = own.nextInt(VIEWS.size());
            final boolean dropFirst = own.nextBoolean();
            made.get(view).incrementAndGet();
            try {
                if (own.nextBoolean()) {
                    queries.set(view, any(QUERIES, own));
                }
                if (!dropFirst) {
                    meet(own);
                }
                require(journal, "DROP MATERIALIZED VIEW IF EXISTS " + VIEWS.get(view));
                stays.get(view).ends();
                if (dropFirst) {
                    meet(own);
                }
                final String refusalOrNull = refusal(journal, "CREATE MATERIALIZED VIEW " + VIEWS.get(view) + ' '
                        + any(CLAUSES, own) + " AS " + queries.get(view));
                if (refusalOrNull == null) {
                    stays.get(view).begins();
                }
            } finally {
                made.get(view).incrementAndGet();
            }
        }

        // The thread that changes columns and the one that makes views begin each step together, a random moment apart:
        // left to themselves they are seldom at work at the same time.
        private void meet(final RandomGenerator own) {
            try {
                together.awaitAdvanceInterruptibly(together.arrive(), WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("cannot meet the other thread", e);
            } catch (final TimeoutException e) {
                throw new IllegalStateException("cannot meet the other thread", e);
            }
            final long untilNanos = System.nanoTime() + own.nextLong(MAX_APART_NANOS);
            while (System.nanoTime() - untilNanos < 0) {
                Thread.onSpinWait();
            }
        }

        private List<String> neverJudged() {
            final List<String> never = new ArrayList<>();
            for (int view = 0; view < VIEWS.size(); view++) {
                if (judged.get(view) == 0 && stays.get(view).thereNanos * 100 >= ranNanos * MIN_THERE_PERCENT) {
                    never.add(VIEWS.get(view));
                }
            }
            return never;
        }

        // no rows: whether the query plans is all that is asked
        private Answer planned(final String query) {
            try {
                cdb.describe(query);
                return new Answer(Map.of(), null, false);
            } catch (final CdbException e) {
                return new Answer(Map.of(), String.valueOf(e.getMessage()), e.isNotYetApplied() || e.isMemoryBusy());
            }
        }

        private void read(final RandomGenerator own, final Journal journal) {
            final int view = own.nextInt(VIEWS.size());
            for (int attempt = 0; attempt < ATTEMPTS && !stopping; attempt++) {
                journal.begun("read " + VIEWS.get(view));
                final Read read = read(view);
                final Verdict verdict = read == null ? Verdict.NOT_JUDGED : told(journal, view, read);
                journal.ended(verdict.name());
                if (verdict != Verdict.NOT_JUDGED) {
                    return;
                }
            }
        }

        // null for a view that is not there
        private Read read(final int view) {
            final String name = VIEWS.get(view);
            // the ended ones first: one that ends between the two counts as running
            final int endedBefore = columnsEnded.get();
            final int begunBefore = columnsBegun.get();
            final int madeBefore = made.get(view).get();
            final Listed first = listed(name);
            if (first == null) {
                return null;
            }
            final Answer before = answer(first.query);
            final Listed second = listed(name);
            final Answer viewed = answer("SELECT * FROM " + name);
            final Listed third = listed(name);
            if (second == null || third == null) {
                return null;
            }
            final Answer after = answer(third.query);
            return new Read(steady(endedBefore, begunBefore), made(view, madeBefore), first, before, second, viewed,
                    third, after);
        }

        // refused for a view that is invalid or dropped
        private void refresh(final RandomGenerator own, final Journal journal) {
            refusal(journal, "REFRESH MATERIALIZED VIEW " + any(VIEWS, own) + (own.nextInt(4) == 0 ? " FULL" : ""));
        }

        private String refusal(final Journal journal, final String statement) {
            return refusal(journal, statement, () -> cdb.run(statement));
        }

        private void require(final Journal journal, final String statement) {
            final String refusalOrNull = refusal(journal, statement);
            if (refusalOrNull != null) {
                throw new IllegalStateException("cannot run [statement=" + statement + ", refusal=" + refusalOrNull
                        + ']');
            }
        }

        private void run() throws InterruptedException {
            final ExecutorService threads = Executors.newFixedThreadPool(THREADS,
                    Thread.ofPlatform().name("ViewColumnInterleavingTest-", 0L).daemon().factory());
            try {
                final CyclicBarrier start = new CyclicBarrier(THREADS);
                final CompletionService<Void> running = new ExecutorCompletionService<>(threads);
                final long startNanos = System.nanoTime();
                stays.forEach(Stay::begins);
                running.submit(steps("rows", start, false, paced(this::insert)), null);
                running.submit(steps("appender", start, false, paced(this::append)), null);
                final boolean[] changed = new boolean[CHANGES.size()];
                running.submit(steps("columns", start, true,
                        (own, journal) -> changeColumns(own, journal, changed)), null);
                running.submit(steps("maker", start, true, this::makeAgain), null);
                running.submit(steps("refresher", start, false, paced(this::refresh)), null);
                running.submit(steps("watcher", start, false, this::watch), null);
                for (int reader = 0; reader < READERS; reader++) {
                    running.submit(steps("reader " + reader, start, false, this::read), null);
                }
                final long deadlineNanos = startNanos + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
                // in the order they end: one that failed is told before those that wait for it
                for (int ended = 0; ended < THREADS; ended++) {
                    final Future<Void> threadOrNull = running.poll(deadlineNanos - System.nanoTime(),
                            TimeUnit.NANOSECONDS);
                    if (threadOrNull == null) {
                        throw new AssertionError("a thread is stuck" + lastStatements());
                    }
                    if (threadOrNull.state() == Future.State.FAILED) {
                        throw new AssertionError("a thread failed" + lastStatements(), threadOrNull.exceptionNow());
                    }
                }
                stays.forEach(Stay::counts);
                ranNanos = System.nanoTime() - startNanos;
            } finally {
                stopping = true;
                together.forceTermination();
                threads.shutdown();
                // past it the store is closed under what still runs
                if (!threads.awaitTermination(END_SECONDS, TimeUnit.SECONDS)) {
                    System.out.println("ViewColumnInterleavingTest threads still run" + lastStatements());
                }
            }
        }

        private boolean steady(final int endedBefore, final int begunBefore) {
            return columnsBegun.get() == begunBefore && begunBefore - endedBefore <= 1;
        }

        // a changer makes its STEPS steps, the others as many as they can until the changers have made theirs
        private Runnable steps(final String name, final CyclicBarrier start, final boolean changer, final Step step) {
            final RandomGenerator own = random.split();
            final Journal journal = new Journal(name, clock);
            journals.add(journal);
            return () -> {
                // the pool has a thread for each task, so the name holds for as long as the thread runs
                Thread.currentThread().setName("ViewColumnInterleavingTest-" + name);
                try {
                    start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("cannot start [thread=" + name + ']', e);
                } catch (final BrokenBarrierException | TimeoutException e) {
                    throw new IllegalStateException("cannot start [thread=" + name + ']', e);
                }
                try {
                    for (int i = 0; !stopping && (changer ? i < STEPS : changing.getCount() > 0); i++) {
                        journal.step(i);
                        step.run(own, journal);
                    }
                } finally {
                    if (changer) {
                        changing.countDown();
                    }
                }
            };
        }

        private Verdict told(final Journal journal, final int view, final Read read) {
            final Verdict verdict = read.verdict();
            if (verdict != Verdict.NOT_JUDGED) {
                judged.incrementAndGet(view);
                if (verdict != Verdict.RIGHT) {
                    wrong.incrementAndGet();
                    failures.computeIfAbsent(verdict, _ -> VIEWS.get(view) + ' ' + verdict + ", seen by "
                            + journal.where() + read + lastStatements());
                }
            }
            return verdict;
        }

        // Plans the query of a view, which is quick, and only once it is refused reads the view: so a refusal is seen
        // soon after the change that caused it.
        private void watch(final RandomGenerator own, final Journal journal) {
            final int view = own.nextInt(VIEWS.size());
            final int endedBefore = columnsEnded.get();
            final int begunBefore = columnsBegun.get();
            final int madeBefore = made.get(view).get();
            final String query = queries.get(view);
            final Answer before = planned(query);
            if (!before.refused()) {
                return;
            }
            final Listed listed = listed(VIEWS.get(view));
            final Answer viewed = answer("SELECT * FROM " + VIEWS.get(view));
            final Listed again = listed(VIEWS.get(view));
            final Answer after = planned(query);
            if (listed == null || again == null) {
                return;
            }
            journal.begun("watch " + VIEWS.get(view));
            journal.ended(told(journal, view, new Read(steady(endedBefore, begunBefore), made(view, madeBefore), listed,
                    before, listed, viewed, again, after)).name());
        }
    }

    /// How often a view was dropped and made again during a read.
    private enum Made { NEVER, ONCE, OFTEN }

    /// What a reader saw, in the order it saw it.
    ///
    /// @param steady no change of columns began, and one at most was running
    private record Read(
            boolean steady,
            Made made,
            Listed first,
            Answer before,
            Listed second,
            Answer viewed,
            Listed third,
            Answer after
    ) {

        @Override
        public String toString() {
            return "\n  made again: " + made + "\n  listed: " + first + "\n  query: " + before + "\n  listed: " + second
                    + "\n  view: " + viewed + "\n  listed: " + third + "\n  query: " + after;
        }

        private Verdict ofOneView() {
            if (before.refused() != after.refused()) {
                return Verdict.NOT_JUDGED;
            }
            if (before.refused() && !(second.invalid() && third.invalid())) {
                return "valid".equals(second.state) || "valid".equals(third.state) ? Verdict.VALID_WHILE_REFUSED
                        : Verdict.FILLING_WHILE_REFUSED;
            }
            if (second.invalid() && third.invalid()) {
                if (second.reasonOrNull == null || third.reasonOrNull == null) {
                    return Verdict.NO_REASON;
                }
                // a refresh that began before the view was invalid can still store
                return second.storedRows == third.storedRows
                        && (viewed.refused() || viewed.rows.size() != third.storedRows) ? Verdict.NOT_WHAT_IS_STORED
                        : Verdict.RIGHT;
            }
            if (second.invalid() || third.invalid()) {
                return Verdict.NOT_JUDGED;
            }
            if (viewed.refused()) {
                // neither dropped nor under a second change of columns, and no thread of the test cancels a read
                return Verdict.REFUSED_WHILE_ITS_QUERY_RUNS;
            }
            final TreeSet<Long> buckets = new TreeSet<>(before.rows.keySet());
            buckets.addAll(after.rows.keySet());
            buckets.addAll(viewed.rows.keySet());
            boolean judged = false;
            for (final Long bucket : buckets) {
                final String valueOrNull = before.rows.get(bucket);
                if (valueOrNull == null ? after.rows.get(bucket) == null
                        : valueOrNull.equals(after.rows.get(bucket))) {
                    judged = true;
                    if (valueOrNull == null || !valueOrNull.equals(viewed.rows.get(bucket))) {
                        return Verdict.OTHER_ROWS;
                    }
                }
            }
            return judged ? Verdict.RIGHT : Verdict.NOT_JUDGED;
        }

        // The view before had rows stored, and the query of the one after runs, and ran when the view was made: with
        // one change of columns at most it did so all the while, over tables that always have rows. So either view has
        // rows to answer, whichever of them the read was of.
        private Verdict ofTwoViews() {
            final boolean bothHaveRows = first.storedRows > 0 && !third.invalid() && !after.refused()
                    && !after.rows.isEmpty();
            return bothHaveRows && !viewed.refused() && viewed.rows.isEmpty() ? Verdict.EMPTY_WHEN_MADE_AGAIN
                    : Verdict.NOT_JUDGED;
        }

        private Verdict verdict() {
            if (!steady || before.passing || viewed.passing || after.passing) {
                return Verdict.NOT_JUDGED;
            }
            return switch (made) {
                case NEVER -> ofOneView();
                case ONCE -> ofTwoViews();
                case OFTEN -> Verdict.NOT_JUDGED;
            };
        }
    }

    /// What a view is once every thread ended.
    ///
    /// @param there whether the test made it after it last dropped it
    private record Rest(boolean there, Answer query, Listed listedOrNull, Answer viewed) {

        @Override
        public String toString() {
            return "\n  made: " + there + "\n  query: " + query + "\n  listed: " + listedOrNull + "\n  view: " + viewed;
        }

        private Verdict verdict() {
            if (!there) {
                return listedOrNull == null && viewed.refused() ? Verdict.RIGHT : Verdict.THERE_AFTER_ITS_DROP;
            }
            if (listedOrNull == null) {
                return Verdict.LOST;
            }
            final boolean right = query.refused()
                    ? listedOrNull.invalid() && listedOrNull.reasonOrNull != null
                            && listedOrNull.reasonOrNull.contains(query.refusalOrNull)
                    : !listedOrNull.invalid() && viewed.equals(query);
            return right ? Verdict.RIGHT : Verdict.WRONG_AT_REST;
        }
    }

    /// Whether a view is there, and how long it was.
    private static final class Stay {

        private long sinceNanos;
        private boolean there;
        private long thereNanos;

        private void begins() {
            there = true;
            sinceNanos = System.nanoTime();
        }

        // adds the time up to now
        private void counts() {
            if (there) {
                final long nowNanos = System.nanoTime();
                thereNanos += nowNanos - sinceNanos;
                sinceNanos = nowNanos;
            }
        }

        private void ends() {
            counts();
            there = false;
        }
    }

    /// One step of a thread, drawn from its own generator.
    private interface Step {
        void run(RandomGenerator own, Journal journal);
    }

    /// What a read showed.
    private enum Verdict {
        NOT_JUDGED,
        RIGHT,
        FILLING_WHILE_REFUSED,
        VALID_WHILE_REFUSED,
        OTHER_ROWS,
        REFUSED_WHILE_ITS_QUERY_RUNS,
        NO_REASON,
        NOT_WHAT_IS_STORED,
        EMPTY_WHEN_MADE_AGAIN,
        WRONG_AT_REST,
        REFRESH_REFUSED,
        LOST,
        THERE_AFTER_ITS_DROP
    }
}
