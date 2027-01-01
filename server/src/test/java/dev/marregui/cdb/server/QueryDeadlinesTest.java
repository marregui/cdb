package dev.marregui.cdb.server;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;

/// The running queries of a server as it stops: all cancelled, none that comes after escapes, and each knows who
/// cancelled it first.
class QueryDeadlinesTest {

    /// Longer than any test: a query cancelled sooner was not cancelled by its deadline.
    private static final long FAR_MILLIS = TimeUnit.HOURS.toMillis(1L);
    /// The steps waited for take milliseconds: the bound is on a hang, not on speed.
    private static final long WAIT_SECONDS = 10L;

    private final QueryDeadlines deadlines = new QueryDeadlines("test-deadlines");

    @AfterEach
    void stop() {
        deadlines.scheduler().shutdownNow();
    }

    /// The first step of a stop cancels what runs then and what comes later, each with the stop as its cause, and keeps
    /// the scheduler for what is still to be answered.
    @Test
    void aStopCancelsWhatRunsAndWhatComesLater() {
        final QueryDeadlines.Query running = query();
        final QueryDeadlines.Query later = query();
        deadlines.watch(running, FAR_MILLIS);

        deadlines.cancelFromNow();
        deadlines.watch(later, FAR_MILLIS).run();

        assertThat(running.cancel.cancelled()).isTrue();
        assertThat(running.cause()).isEqualTo(QueryDeadlines.Cause.STOP);
        assertThat(later.cancel.cancelled()).isTrue();
        assertThat(later.cause()).isEqualTo(QueryDeadlines.Cause.STOP);
        assertThat(deadlines.scheduler().isShutdown()).isFalse();
    }

    /// A statement of the PostgreSQL wire that its client cancelled, and that ends only after its deadline, says
    /// that it was cancelled and not that its time ran out; one the deadline cancelled says so.
    @Test
    void aCancelRequestBeforeTheDeadlineIsTheCause() throws Exception {
        final QueryDeadlines.Query asked = query();
        asked.cancel(QueryDeadlines.Cause.REQUEST);
        deadlines.watch(asked, 0L);
        final QueryDeadlines.Query late = query();
        deadlines.watch(late, 0L);
        awaitScheduler();

        final CdbException failure = CdbException.queryCancelled();
        final long startNanos = System.nanoTime();
        assertThat(PgSession.refusal(failure, asked.cause(), startNanos, 0L))
                .hasMessage(failure.getMessage());
        assertThat(PgSession.refusal(failure, late.cause(), startNanos, 0L))
                .hasMessageStartingWith("cancel statement past its deadline [deadlineMillis=0");
    }

    /// A query that ended by itself is cancelled by nobody: a stop that comes after leaves it alone.
    @Test
    void aQueryThatEndedHasNoCause() {
        final QueryDeadlines.Query ended = query();
        deadlines.watch(ended, FAR_MILLIS).run();

        deadlines.cancelFromNow();

        assertThat(ended.cancel.cancelled()).isFalse();
        assertThat(ended.cause()).isNull();
    }

    /// A stop that finds a query its deadline already cancelled does not take the cause over.
    @Test
    void aDeadlineBeforeTheStopIsTheCause() throws Exception {
        final QueryDeadlines.Query query = query();
        deadlines.watch(query, 0L);
        awaitScheduler();
        assertThat(query.cancel.cancelled()).isTrue();

        deadlines.cancelFromNow();

        assertThat(query.cause()).isEqualTo(QueryDeadlines.Cause.DEADLINE);
    }

    /// A deadline that passes once the stop cancelled the query, before the query noticed, does not take the cause
    /// over.
    @Test
    void aStopBeforeTheDeadlineIsTheCause() throws Exception {
        final CountDownLatch stopped = new CountDownLatch(1);
        // holds the scheduler's one thread, so the deadline cannot fire before the stop
        final Future<Boolean> held = deadlines.scheduler().submit(() -> stopped.await(WAIT_SECONDS, TimeUnit.SECONDS));
        final QueryDeadlines.Query query = query();
        deadlines.watch(query, 0L);

        deadlines.cancelFromNow();
        stopped.countDown();
        assertThat(held.get(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        awaitScheduler();

        assertThat(query.cause()).isEqualTo(QueryDeadlines.Cause.STOP);
    }

    /// A query that registers after the last sweep is cancelled at once, as its deadline would never fire.
    @Test
    void aQueryAfterTheStopIsCancelledAtOnce() {
        deadlines.cancelAll();
        final QueryDeadlines.Query late = query();

        final Runnable ended = deadlines.watch(late, FAR_MILLIS);

        assertThat(late.cancel.cancelled()).isTrue();
        ended.run();
    }

    /// Queries that register one after the other as the stop sweeps are all cancelled: before it, in it and after.
    @Test
    void noQueryFallsBetweenItsStartAndTheStop() throws Exception {
        // takes a tenth of a second, and failed each of three runs with the registration outside the lock
        final int rounds = 300;
        final CyclicBarrier start = new CyclicBarrier(2);
        try (final ExecutorService requests =
                Executors.newSingleThreadExecutor(Thread.ofPlatform().name("test-request").factory())) {
            for (int i = 0; i < rounds; i++) {
                final QueryDeadlines round = new QueryDeadlines("test-deadlines-" + i);
                try {
                    final Future<List<QueryDeadlines.Query>> registered = requests.submit(() -> {
                        start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                        return registerUntilCancelled(round);
                    });
                    start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    round.cancelFromNow();

                    assertThat(registered.get(WAIT_SECONDS, TimeUnit.SECONDS)).as("round %d", i)
                            .allMatch(query -> query.cause() == QueryDeadlines.Cause.STOP);
                } finally {
                    round.scheduler().shutdownNow();
                }
            }
        }
    }

    // every task due by now has run: the scheduler has one thread and takes them in the order they fall due
    private void awaitScheduler() throws Exception {
        deadlines.scheduler().submit(() -> { }).get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static QueryDeadlines.Query query() {
        return new QueryDeadlines.Query(new CdbCancel());
    }

    // back to back, so that the stop meets a registration under way; the bound ends it if the stop never shows
    private static List<QueryDeadlines.Query> registerUntilCancelled(final QueryDeadlines deadlines) {
        final List<QueryDeadlines.Query> queries = new ArrayList<>();
        final long startNanos = System.nanoTime();
        do {
            queries.add(query());
            deadlines.watch(queries.getLast(), FAR_MILLIS);
        } while (queries.getLast().cause() == null
                && System.nanoTime() - startNanos < TimeUnit.SECONDS.toNanos(1L));
        return queries;
    }
}
