package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.span;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What is left of a view, of its marks and of what was open, when something fails or goes away while it is read,
/// planned or refreshed.
class ViewFailuresTest {

    @TempDir
    private Path root;

    /// A column is added to a table of two views neither of which can be planned: both were tried, the first failure
    /// is the one thrown and carries the second, and the next read of each plans it and answers its query.
    @Test
    void everyViewIsPlannedThoughTheFirstFails() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("CREATE MATERIALIZED VIEW z PARTITION BY DAY AS " + HOURLY);
            final List<IllegalStateException> thrown = new ArrayList<>();

            assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                thrown.add(new IllegalStateException("injected"));
                throw thrown.getLast();
            }).run(() -> db.run("ALTER TABLE t ADD COLUMN extra LONG")))
                    .satisfies(e -> assertThat(e).isSameAs(thrown.getFirst()))
                    .satisfies(e -> assertThat(e.getSuppressed()).containsExactly(thrown.getLast()));

            assertThat(thrown).hasSize(2);
            for (final String view : List.of("w", "z")) {
                assertThat(db.query("SELECT * FROM " + view)).isEqualTo(db.query(HOURLY));
            }
        }
    }

    /// A change of columns that fails, after which a view cannot be planned either: the change's failure is thrown,
    /// with the plan's.
    @Test
    void theFailureOfTheChangeIsTheOneThrown() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final IllegalStateException change = new IllegalStateException("change");
            final IllegalStateException plan = new IllegalStateException("plan");

            assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                throw plan;
            }).run(() -> ViewRunner.changeColumns("t", db.store, () -> {
                throw change;
            }))).satisfies(e -> assertThat(e).isSameAs(change))
                    .satisfies(e -> assertThat(e.getSuppressed()).containsExactly(plan));
        }
    }

    /// A view dropped since it was listed is shown in the state it was listed in.
    @Test
    void aViewDroppedSinceItWasListedKeepsItsState() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final Views.Status listed = db.status("w");
            db.run("DROP MATERIALIZED VIEW w");

            assertThat(ViewRunner.state(listed, db.store)).isEqualTo("filling");
        }
    }

    /// A drop of two days of a view, whose rows cannot be computed again, names them both and not the day between.
    @Test
    void theNoteNamesEachRangeThatIsLost() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("INSERT INTO t VALUES ('2026-11-12T05:00:00Z', 'a', 1)");
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10', '2026-11-12'");

            assertThat(db.frozenNote("ALTER TABLE w DROP PARTITION LIST '2026-11-10', '2026-11-12'"))
                    .isEqualTo("loses for good the buckets whose input rows are gone"
                            + " [ranges=2026-11-10T00:00:00Z..2026-11-10T23:00:00Z,"
                            + " 2026-11-12T05:00:00Z..2026-11-12T05:00:00Z]");
        }
    }

    /// A read whose rows are open when what it computed cannot be handed on closes them, and throws that failure, with
    /// the one of the close if that fails too.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReadThatCannotHandOnItsRangesClosesItsRows(final boolean closeFails) {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final IllegalStateException asked = new IllegalStateException("asked");
            final IllegalStateException closed = new IllegalStateException("closed");
            final ViewReads.Expanded read = ViewReads.expand(db.plan("SELECT * FROM w"), db.store);
            db.store.views().listen(new Views.Listener() {
                @Override
                public void columnsChanged(final String view) {
                    // only the read is of interest
                }

                @Override
                public void dirty(final String view) {
                    // only the read is of interest
                }

                @Override
                public void requested(final String view, final TimeSpans output) {
                    throw asked;
                }
            });
            final AtomicInteger closes = new AtomicInteger();
            final Cursor rows = new Cursor() {
                @Override
                public void close() {
                    closes.incrementAndGet();
                    if (closeFails) {
                        throw closed;
                    }
                }

                @Override
                public List<Field> fields() {
                    return List.of();
                }

                @Override
                public Page next() {
                    return null;
                }
            };

            assertThatThrownBy(() -> ViewReads.answered(rows, read, db.store, Db.NOW_MICROS, 0L))
                    .satisfies(e -> assertThat(e).isSameAs(asked))
                    .satisfies(e -> assertThat(e.getSuppressed()).isEqualTo(
                            closeFails ? new Throwable[] {closed} : new Throwable[0]));
            assertThat(closes).hasValue(1);
        }
    }

    /// A refresh of a view computed whole reflects the changes of its inputs once all of its output is computed, and
    /// none for a part of it, whichever end is open.
    @Test
    void aPartOfAViewComputedWholeCoversNothing() {
        final ViewInput whole = new ViewInput("t", ViewMapping.FULL, 0, null, 0L, 0L);
        final TimeSpans day = span("2026-11-10T00:00:00Z", "2026-11-11T00:00:00Z");
        final long start = day.fromMicros()[0];

        assertThat(ViewSpans.covered(whole, TimeSpans.ALL)).isEqualTo(TimeSpans.ALL);
        for (final TimeSpans part : List.of(day, TimeSpans.of(Long.MIN_VALUE, start),
                TimeSpans.of(start, Long.MAX_VALUE), TimeSpans.ALL.minus(day))) {
            assertThat(ViewSpans.covered(whole, part)).as(part.toString()).isEqualTo(TimeSpans.NONE);
        }
    }

    /// A refresher closed by an interrupted thread has ended all the same when the close returns, as the store closes
    /// next; the thread is still interrupted.
    @Test
    void anInterruptedCloseWaitsForTheRefresher() {
        final Thread closing = Thread.currentThread();
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final AtomicBoolean ended = new AtomicBoolean();
        final boolean kept;
        try (final Db db = new Db(root)) {
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "interrupted")) {
                refresher.statuses = () -> {
                    reached.countDown();
                    await(interrupted);
                    // the wait of the close has taken the interrupt
                    awaitTrue(() -> !closing.isInterrupted());
                    ended.set(true);
                    return db.store.views().statuses();
                };
                refresher.start();
                await(reached);
                closing.interrupt();
                interrupted.countDown();
            } finally {
                // read and cleared: the store's files are closed by an interrupted thread's use of them
                kept = Thread.interrupted();
            }
        }
        assertThat(ended).isTrue();
        assertThat(kept).isTrue();
    }

    /// `ON CLOSE` of a view that has a row per row of its input and no bucket stores the rows whose time has passed by
    /// the clock, and none after it.
    @Test
    void onCloseOfAViewWithoutBucketsStoresThePast() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE TABLE u (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO u SELECT ts, k, v FROM t WHERE v > 2");
            final String query = "SELECT t.ts, t.v, u.v AS before FROM t ASOF JOIN u ON (k) TOLERANCE 20m";
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON CLOSE PARTITION BY DAY AS " + query);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = () -> ViewRefreshTest.micros("2026-11-10T12:00:00Z");
                refresher.start();
                final List<String> past = db.query("SELECT * FROM (" + query + ") WHERE ts < '2026-11-10T12:00:00Z'");
                assertThat(past).isNotEmpty();
                awaitTrue(() -> db.stored("w").equals(past));
                assertThat(db.status("w").state()).isNotEqualTo("valid");
            }
        }
    }

    /// A refresh of a view that is not there is refused by its name.
    @Test
    void aViewThatIsNotThereIsRefused() {
        try (final Db db = new Db(root)) {
            db.createBase();
            assertThatThrownBy(() -> db.refresh("nothing", TimeSpans.ALL, false)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("nothing");
        }
    }
}
