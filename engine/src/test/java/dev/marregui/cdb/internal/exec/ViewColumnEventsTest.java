package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.internal.exec.ViewColumnWindowTest.Told;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.Store;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.JOINED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.LISTED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.open;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.outcome;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.micros;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.beforeTxnReplace;
import static dev.marregui.cdb.internal.exec.ViewThroughCdbTest.copy;
import static dev.marregui.cdb.internal.exec.ViewThroughCdbTest.rows;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.append;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.join;
import static org.assertj.core.api.Assertions.assertThat;

/// A column an appender adds, against each other event of the view and the store.
class ViewColumnEventsTest {

    @TempDir
    private Path root;

    /// One flush adds a column to two tables, and the commit of one of them fails: the view goes by what is there.
    @ParameterizedTest
    @CsvSource({"0,runtime", "1,runtime", "2,runtime", "1,error", "2,error"})
    void aFlushOfTwoTables(final int failing, final String kind) throws Exception {
        try (final Db db = open(root)) {
            db.run("CREATE TABLE a (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            final AtomicInteger commits = new AtomicInteger();
            final AtomicBoolean on = new AtomicBoolean(true);
            beforeTxnReplace(db.store, () -> {
                if (on.get() && commits.incrementAndGet() == failing) {
                    if (kind.equals("error")) {
                        throw new StackOverflowError("injected");
                    }
                    throw new IllegalStateException("injected");
                }
            });
            final String flushed = outcome(() -> {
                try (final CdbAppender appender = db.store.appender()) {
                    final long at = micros("2026-11-10T05:00:00.000001Z");
                    appender.table("t").longColumn("v", 1L).longColumn("w", 1L).at(at);
                    appender.table("a").longColumn("v", 1L).longColumn("w", 1L).at(at);
                    appender.flush();
                }
                return "flushed";
            });
            on.set(false);
            assertThat(flushed.startsWith("failed")).isEqualTo(failing > 0);
            final boolean plans = !outcome(() -> db.query(JOINED)).startsWith("failed");
            assertThat(plans).isEqualTo(failing == 1);
            assertThat(db.query(LISTED)).containsExactly(plans ? "valid" : "invalid");
        }
    }

    /// A client that asks all the time and has seen the query fail finds every view that has it invalid at once.
    @ParameterizedTest
    @CsvSource({"append,1", "append,100", "alter,1", "alter,100"})
    void aListingAfterTheQueryFailed(final String change, final int views) throws Exception {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO t VALUES ('2026-11-10', 1)");
            cdb.run("CREATE TABLE c (ts TIMESTAMP, w LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO c VALUES ('2026-11-10', 7)");
            for (int i = 0; i < views; i++) {
                cdb.run("CREATE MATERIALIZED VIEW j" + i + " REFRESH ON READ FULL REFRESH PARTITION BY DAY AS "
                        + JOINED);
                cdb.run("REFRESH MATERIALIZED VIEW j" + i);
            }
            final CountDownLatch asking = new CountDownLatch(1);
            final AtomicReference<String> listed = new AtomicReference<>();
            final Thread reader = Thread.ofPlatform().daemon().name("ViewColumnEventsTest-reader").start(() -> {
                while (!outcome(() -> cdb.run(JOINED)).startsWith("failed")) {
                    asking.countDown();
                }
                listed.set(outcome(() -> rows(cdb,
                        "SELECT count(*) FROM materialized_views() WHERE state = 'invalid'")));
            });
            await(asking);
            if (change.equals("append")) {
                try (final CdbAppender appender = cdb.appender()) {
                    appender.table("t").longColumn("v", 1L).longColumn("w", 1L)
                            .at(micros("2026-11-10T05:00:00.000001Z"));
                    appender.flush();
                }
            } else {
                cdb.run("ALTER TABLE t ADD COLUMN w LONG");
            }
            join(List.of(reader));
            assertThat(listed).hasValue("[[" + views + "]]");
        }
    }

    /// The store is closed while one reader plans and another waits for it: the close ends, and so do both.
    @Test
    void aStoreClosedWhileAReaderWaits() throws Exception {
        final CountDownLatch planning = new CountDownLatch(1);
        final CountDownLatch goOn = new CountDownLatch(1);
        final AtomicReference<String> planned = new AtomicReference<>();
        final AtomicReference<String> waited = new AtomicReference<>();
        try (final Db db = open(root)) {
            try {
                append(db, "w");
                final Thread planner = Thread.ofPlatform().daemon().name("ViewColumnEventsTest-planner")
                        .start(() -> planned.set(outcome(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                            planning.countDown();
                            await(goOn);
                        }).call(() -> db.query(READ)))));
                await(planning);
                final Thread waiter = Thread.ofPlatform().daemon().name("ViewColumnEventsTest-waiter")
                        .start(() -> waited.set(outcome(() -> db.query(READ))));
                awaitTrue(() -> ViewUnplannedReadTest.waitsForPlan(waiter));
                db.store.close();
                goOn.countDown();
                join(List.of(planner, waiter));
                assertThat(planned.get()).startsWith("failed");
                assertThat(waited.get()).startsWith("failed");
            } finally {
                goOn.countDown();
            }
        }
    }

    /// The view's refresh is altered, or it is made again, with the change marked or while its query is planned.
    @ParameterizedTest
    @CsvSource({"false,alter", "true,alter", "false,again", "true,again"})
    void alteredOrMadeAgain(final boolean planning, final String event) {
        try (final Db db = open(root)) {
            final AtomicBoolean fired = new AtomicBoolean();
            final Runnable once = () -> {
                if (fired.compareAndSet(false, true)) {
                    if (event.equals("alter")) {
                        db.run("ALTER MATERIALIZED VIEW joined SET REFRESH ON COMMIT");
                    } else {
                        db.run("DROP MATERIALIZED VIEW joined");
                        db.run("CREATE MATERIALIZED VIEW joined REFRESH ON READ PARTITION BY DAY AS "
                                + "SELECT ts, sum(v) AS w FROM t SAMPLE BY 1h");
                    }
                }
            };
            append(db, "w");
            if (planning) {
                // as a statement of the database is run, but for its next try when the view is another one
                outcome(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, once)
                        .where(Store.PLANNED_UNDER, db.store.plannedDefs()).call(() -> db.query(READ)));
            } else {
                once.run();
            }
            assertThat(fired).isTrue();
            if (event.equals("alter")) {
                assertThat(db.query(LISTED)).containsExactly("invalid");
            } else {
                assertThat(db.query(LISTED)).doesNotContain("invalid");
                assertThat(db.query(READ)).isEqualTo(db.query("SELECT ts, sum(v) AS w FROM t SAMPLE BY 1h"));
            }
        }
    }

    /// The power goes once the column is durable and before the view is marked: the next open plans the view.
    @Test
    void killedBeforeTheMark(@TempDir final Path copies) {
        final Path copy = copies.resolve("copy");
        final AtomicBoolean copied = new AtomicBoolean();
        try (final Db db = open(root)) {
            db.store.views().listen(new Told(() -> {
                if (db.store.def("t").columnIndex("w") >= 0 && copied.compareAndSet(false, true)) {
                    copy(root, copy);
                }
            }));
            append(db, "w");
        }
        assertThat(copied).isTrue();
        try (final Cdb cdb = Cdb.open(copy)) {
            assertThat(rows(cdb, LISTED)).containsExactly("[invalid]");
        }
    }

    /// The column comes while the view itself is refreshed, at each step of it.
    @ParameterizedTest
    @CsvSource({"plan,w", "reflected,w", "writer,w", "plan,extra", "reflected,extra", "writer,extra"})
    void whileItIsRefreshed(final String step, final String column) {
        try (final Db db = open(root)) {
            final AtomicBoolean fired = new AtomicBoolean();
            final Runnable once = () -> {
                if (fired.compareAndSet(false, true)) {
                    append(db, column);
                }
            };
            db.run("INSERT INTO t (ts, k, v) VALUES ('2026-11-10T01:00:00Z', 'a', 9)");
            final ScopedValue<Runnable> hook = switch (step) {
                case "plan" -> ViewRunner.AFTER_PLAN;
                case "reflected" -> ViewRunner.BEFORE_REFLECTED;
                default -> ViewRunner.BEFORE_WRITER;
            };
            // it can be refused, for the column that came
            outcome(() -> ScopedValue.where(hook, once).call(() -> db.run("REFRESH MATERIALIZED VIEW joined")));
            assertThat(fired).isTrue();
            if (column.equals("w")) {
                assertThat(db.query(LISTED)).containsExactly("invalid");
            } else {
                assertThat(db.query(READ)).isEqualTo(db.query(JOINED));
                assertThat(db.query(LISTED)).containsExactly("valid");
            }
        }
    }
}
