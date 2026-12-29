package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ_SPARES;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.open;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.outcome;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.append;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.join;
import static org.assertj.core.api.Assertions.assertThat;

/// The refresher is closed while it plans views again whose input an appender gave a column.
class ViewRefresherCloseTest {

    @TempDir
    private Path root;

    /// It waits for the plan of another thread: the close ends the wait, and nothing is logged as failed.
    @Test
    void aWaitThatACloseEndsIsNoFailure() throws Exception {
        final CountDownLatch planning = new CountDownLatch(1);
        final CountDownLatch goOn = new CountDownLatch(1);
        final AtomicLong logged = new AtomicLong();
        try (final Db db = open(root)) {
            append(db, "extra");
            final Thread planner = planner(db, READ, planning, goOn);
            try {
                await(planning);
                try (final Held held = new Held(db)) {
                    held.refresher.message = text -> {
                        logged.incrementAndGet();
                        return text;
                    };
                    held.waitForAPlan();
                    held.refresher.close();
                    assertThat(held.thread.get().isAlive()).isFalse();
                    assertThat(logged).hasValue(0L);
                }
            } finally {
                goOn.countDown();
                join(List.of(planner));
            }
        }
    }

    /// Two views are to be planned and the first fails as the close begins: the other is left to the next read.
    @Test
    void plansNoOtherViewOnceClosed() throws Exception {
        final CountDownLatch planning = new CountDownLatch(2);
        final CountDownLatch goOn = new CountDownLatch(1);
        try (final Db db = open(root)) {
            append(db, "extra");
            final List<Thread> planners = List.of(planner(db, READ, planning, goOn),
                    planner(db, READ_SPARES, planning, goOn));
            try {
                await(planning);
                try (final Held held = new Held(db)) {
                    final Thread closer = Thread.ofPlatform().daemon().name("ViewRefresherCloseTest-closer")
                            .unstarted(held.refresher::close);
                    // on the refresher's thread, between the two views
                    held.refresher.message = text -> {
                        // the interrupt that made the first fail
                        Thread.interrupted();
                        goOn.countDown();
                        awaitTrue(() -> planners.stream().noneMatch(Thread::isAlive));
                        closer.start();
                        // it waits for this thread once it has said that it closes
                        awaitTrue(() -> closer.getState() == Thread.State.TIMED_WAITING);
                        return text;
                    };
                    held.waitForAPlan();
                    held.thread.get().interrupt();
                    awaitTrue(() -> closer.getState() == Thread.State.TERMINATED);
                    assertThat(held.thread.get().isAlive()).isFalse();
                }
            } finally {
                goOn.countDown();
                join(planners);
            }
            assertThat(isPlannedBy(db, READ)).isTrue();
            assertThat(isPlannedBy(db, READ_SPARES)).isTrue();
        }
    }

    // whether the read finds its view yet to be planned
    private static boolean isPlannedBy(final Db db, final String read) {
        final AtomicBoolean planned = new AtomicBoolean();
        ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> planned.set(true)).run(() -> db.query(read));
        return planned.get();
    }

    // plans the view of the read until goOn, and fails then, which leaves the view to be planned
    private static Thread planner(
            final Db db,
            final String read,
            final CountDownLatch planning,
            final CountDownLatch goOn
    ) {
        return Thread.ofPlatform().daemon().name("ViewRefresherCloseTest-planner")
                .start(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                    planning.countDown();
                    await(goOn);
                    throw new IllegalStateException("injected");
                }).run(() -> outcome(() -> db.query(read))));
    }

    /// A refresher whose first pass is held until a column came, so that the next one finds every view of it.
    private static final class Held implements AutoCloseable {

        private final Db db;
        private final CountDownLatch go = new CountDownLatch(1);
        private final CountDownLatch reached = new CountDownLatch(1);
        private final ViewRefresher refresher;
        private final AtomicReference<Thread> thread = new AtomicReference<>();

        private Held(final Db db) {
            this.db = db;
            refresher = new ViewRefresher(db.store, "close");
            refresher.statuses = () -> {
                thread.set(Thread.currentThread());
                reached.countDown();
                await(go);
                return db.store.views().statuses();
            };
        }

        @Override
        public void close() {
            go.countDown();
            refresher.close();
        }

        // starts it, and returns once it waits for the plan of another thread
        private void waitForAPlan() {
            refresher.start();
            await(reached);
            append(db, "extra2");
            go.countDown();
            awaitTrue(() -> ViewUnplannedReadTest.waitsForPlan(thread.get()));
        }
    }
}
