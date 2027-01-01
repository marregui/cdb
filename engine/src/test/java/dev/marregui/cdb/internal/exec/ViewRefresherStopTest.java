package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static org.assertj.core.api.Assertions.assertThat;

/// What the refresher of the views says of a failure as it stops, and how long it leaves a view alone.
class ViewRefresherStopTest {

    private static final Logger LOGGER = Logger.getLogger(ViewRefresher.class.getName());

    private final List<LogRecord> records = new CopyOnWriteArrayList<>();

    @TempDir
    private Path root;

    private Handler capture;
    private Db db;

    @BeforeEach
    void open() {
        db = new Db(root);
        db.createBase();
        capture = new Handler() {

            @Override
            public void close() {
            }

            @Override
            public void flush() {
            }

            @Override
            public void publish(final LogRecord record) {
                records.add(record);
            }
        };
        LOGGER.addHandler(capture);
    }

    @AfterEach
    void close() {
        LOGGER.setLevel(null);
        LOGGER.removeHandler(capture);
        db.close();
    }

    /// A plan that fails for its own cause as the refresher stops is logged: only one the stop ended is not.
    @ParameterizedTest
    @ValueSource(strings = {"error", "refused", "cancelled"})
    void aPlanThatFailsAsItStopsIsLogged(final String kind) {
        final CountDownLatch planning = new CountDownLatch(1);
        final RuntimeException failure = failure(kind);
        try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            refresher.planner = _ -> {
                planning.countDown();
                awaitStop();
                throw failure;
            };
            refresher.start();
            refresher.columnsChanged("w");
            await(planning);
        }

        assertLogged(kind, failure);
    }

    /// A refresh that fails for its own cause as the refresher stops is logged: only one the stop ended is not.
    @ParameterizedTest
    @ValueSource(strings = {"error", "refused", "cancelled"})
    void aRefreshThatFailsAsItStopsIsLogged(final String kind) {
        db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
        final CountDownLatch refreshing = new CountDownLatch(1);
        final RuntimeException failure = failure(kind);
        try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            // read as the refresh begins
            refresher.clockMicros = () -> {
                refreshing.countDown();
                awaitStop();
                throw failure;
            };
            refresher.start();
            await(refreshing);
        }

        assertLogged(kind, failure);
    }

    /// A refresh that fails with the log turned off waits before it is tried again, as one that is logged.
    @Test
    void aFailureThatIsNotLoggedWaitsAsWell() {
        LOGGER.setLevel(Level.OFF);
        db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
        final AtomicInteger tries = new AtomicInteger();
        final AtomicInteger passes = new AtomicInteger();
        final int looks = 5;
        final long startNanos = System.nanoTime();
        try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            refresher.clockMicros = () -> {
                tries.incrementAndGet();
                throw new IllegalStateException("injected");
            };
            count(refresher, passes);
            refresher.start();
            awaitTrue(() -> tries.get() > 0);
            look(refresher, passes, looks, TimeSpans.ALL);
            // each wait is at least as long as the first
            assertThat(tries.get() - 1L).isLessThanOrEqualTo((System.nanoTime() - startNanos)
                    / ViewRefresher.RETRY_NANOS);
        }
        assertThat(records).isEmpty();
    }

    /// A view whose delay reaches past the end of time has no bucket to close: nothing of it is stored, and it is not
    /// taken for due each time it is looked at.
    @Test
    void aDelayPastTheEndOfTimeClosesNothing() {
        db.run("CREATE MATERIALIZED VIEW w REFRESH ON CLOSE DELAY 106751991d PARTITION BY DAY AS " + HOURLY);
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger passes = new AtomicInteger();
        final int looks = 5;
        try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            refresher.clockMicros = () -> {
                reads.incrementAndGet();
                return Db.NOW_MICROS;
            };
            count(refresher, passes);
            refresher.start();
            awaitTrue(() -> passes.get() > 0);
            look(refresher, passes, looks, TimeSpans.NONE);
            // one that is due reads it again
            final int read = reads.get();
            assertThat(read).isBetween(looks, passes.get() + 1);
        }
        assertThat(db.stored("w")).isEmpty();
        assertThat(db.dirty("w").isEmpty()).isFalse();
    }

    // until the refresher, whose thread this runs on, is told to stop
    private static void awaitStop() {
        awaitTrue(() -> Store.READ_CANCEL.get().cancelled());
    }

    // counts the passes of refresher, before its start
    private static void count(final ViewRefresher refresher, final AtomicInteger passes) {
        final Supplier<List<Views.Status>> listed = refresher.statuses;
        refresher.statuses = () -> {
            passes.incrementAndGet();
            return listed.get();
        };
    }

    private static RuntimeException failure(final String kind) {
        return switch (kind) {
            case "error" -> new IllegalStateException("injected");
            case "refused" -> new CdbException("injected", -1);
            default -> CdbException.queryCancelled();
        };
    }

    // has the refresher look at its views that many times more
    private static void look(
            final ViewRefresher refresher,
            final AtomicInteger passes,
            final int times,
            final TimeSpans asked
    ) {
        for (int i = 0; i < times; i++) {
            final int seen = passes.get();
            refresher.requested("w", asked);
            awaitTrue(() -> passes.get() > seen);
        }
    }

    private void assertLogged(final String kind, final RuntimeException failure) {
        if ("cancelled".equals(kind)) {
            assertThat(records).isEmpty();
        } else {
            assertThat(records).singleElement().satisfies(r -> assertThat(r.getThrown()).isSameAs(failure));
        }
    }
}
