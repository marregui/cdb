package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.beforeTxnReplace;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// One refresh of a view against what changes under it: another refresh, another view of its name, a budget too small,
/// a row that cannot be stored.
class ViewRunnerTest {

    @TempDir
    private Path root;

    /// A time to refresh grows to whole buckets, without the reach of a join; a view without buckets takes it as it is.
    @Test
    void aTimeToRefreshIsWholeBuckets() {
        final long hourMicros = 3_600_000_000L;
        final TimeSpans asked = TimeSpans.of(hourMicros + 1L, 2L * hourMicros);
        final RefreshPolicy onRead = new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0L);
        final ViewInput rows = new ViewInput("t", ViewMapping.BOUNDED, 0L, "", 5L, 5L);
        final ViewInput hours = new ViewInput("u", ViewMapping.BOUNDED, 1L, "h", hourMicros, hourMicros);

        assertThat(ViewRunner.aligned(new ViewDef("", onRead, List.of(rows, hours)), asked))
                .isEqualTo(TimeSpans.of(hourMicros, 3L * hourMicros - 1L));
        assertThat(ViewRunner.aligned(new ViewDef("", onRead, List.of(rows)), asked)).isEqualTo(asked);
    }

    /// Rows planned under a view's old query are not stored in the view made again under its name between the plan and
    /// the write.
    @Test
    void anOldPlanWritesNothingToANewView() {
        final String other = HOURLY.replace("sum(v)", "max(v)");
        final AtomicBoolean made = new AtomicBoolean();
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_PLAN, () -> {
                if (made.compareAndSet(false, true)) {
                    db.run("DROP MATERIALIZED VIEW w");
                    db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + other);
                }
            }).run(() -> db.refresh("w", TimeSpans.ALL, false)))
                    .hasMessage("cannot refresh a materialized view dropped meanwhile [view=w]");
            assertThat(made).isTrue();
            assertThat(db.stored("w")).isEmpty();
            assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(other));
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(other));
        }
    }

    /// Values computed before a column was dropped and added again are not taken as those of the new column.
    /// With one refresh, or with a commit in place of the column change, the same steps are right.
    @ParameterizedTest
    @CsvSource({"true,true", "false,true", "true,false", "false,false"})
    void aSecondRefreshKeepsTheMarksOfTheFirst(final boolean second, final boolean column) throws Exception {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final CountDownLatch read = new CountDownLatch(1);
            final CountDownLatch go = new CountDownLatch(1);
            final Thread first = new Thread(() -> {
                try {
                    db.refresh("w", TimeSpans.ALL, false);
                } catch (final CdbException _) {
                    // refused once its column is gone: what a read answers then is asked below
                }
            }, "first");
            beforeTxnReplace(db.store, () -> {
                if (Thread.currentThread() == first) {
                    read.countDown();
                    await(go);
                }
            });
            first.start();
            await(read);
            if (column) {
                db.run("ALTER TABLE t DROP COLUMN v");
                db.run("ALTER TABLE t ADD COLUMN v LONG");
            } else {
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000), ('2026-11-11T01:00:00Z', 'a', 9)");
            }
            try {
                if (second) {
                    db.refresh("w", TimeSpans.ALL, true);
                }
            } catch (final CdbException _) {
                // refused while the first holds the view's writer
            }
            go.countDown();
            awaitTrue(() -> !first.isAlive());
            assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// Buckets that never fit the memory budget do not keep the older ones, which fit, from being stored.
    @ParameterizedTest
    @ValueSource(ints = {7, 9, 12})
    void bucketsTooLargeHoldBackNoOther(final int large) {
        try (final Db db = new Db(root)) {
            db.run("CREATE TABLE b (ts TIMESTAMP, id LONG, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            // four old days of 600 ids, then the large days of 60 000
            db.run("INSERT INTO b SELECT timestamp_sequence('2026-11-06', 144000000), x, x % 7"
                    + " FROM long_sequence(2400)");
            db.run("INSERT INTO b SELECT timestamp_sequence('2026-11-10', 1440000), x, x % 7 FROM long_sequence("
                    + large * 60_000 + ')');
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS SELECT ts, id, sum(v) AS total FROM b SAMPLE BY 1d");
            final QueryMemory.Budget small = new QueryMemory.Budget(2L << 20);
            for (int i = 0; i < 3; i++) {
                try {
                    QueryMemory.scoped(small, () -> db.refresh("w", TimeSpans.ALL, true));
                } catch (final CdbException _) {
                    // the large days, over the budget each time
                }
            }
            assertThat(db.stored("w")).hasSize(4 * 600);
        }
    }

    /// Rows written and never marked as such stay to be computed, and the next refresh stores them once.
    @Test
    void theMarkFailsAfterTheWrite() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final Plan.ViewScan scan = db.scan("w");
            final Plan.Insert insert = new Plan.Insert("w", scan.stored().columns(), null, List.of(scan.query()));
            final AtomicBoolean threw = new AtomicBoolean();
            try {
                ScopedValue.where(Store.VIEW_WRITE, "w").run(() -> InsertRunner.run(insert, db.store, Db.NOW_MICROS,
                        Db.context(null), true, UpdateRunner.WAIT_MILLIS, new InsertRunner.Steps() {

                            @Override
                            public void read() {
                            }

                            @Override
                            public void stored() {
                                throw new IllegalStateException("injected");
                            }

                            @Override
                            public void taken() {
                            }
                        }));
            } catch (final IllegalStateException _) {
                threw.set(true);
            }
            assertThat(threw).isTrue();
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            assertThat(db.dirty("w").isEmpty()).isFalse();
            assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A view stored whole whose rows hold a NULL time stores nothing and fails no refresh; the view says why, after a
    /// restart too, until a refresh finds no such row.
    @Test
    void aNullTimeIsNotStoredAndSaid() {
        final String query = "SELECT at, v FROM n";
        try (final Db db = new Db(root)) {
            db.run("CREATE TABLE n (ts TIMESTAMP, at TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO n VALUES ('2026-11-10', '2026-11-10', 1), ('2026-11-11', NULL, 2)");
            db.run("CREATE MATERIALIZED VIEW w FULL REFRESH PARTITION BY DAY AS " + query);
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEmpty();
            assertThat(db.dirty("w").isEmpty()).isFalse();
            assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(query)).hasSize(2);
            assertThat(db.status("w").invalidityOrNull()).isNull();
            assertThat(db.status("w").reason()).contains("NULL time");
        }
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").invalidityOrNull()).isNull();
            assertThat(db.status("w").reason()).isNotNull().contains("NULL time");
            db.run("DELETE FROM n WHERE v = 2");
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(query)).hasSize(1);
            assertThat(db.status("w").reason()).isNull();
        }
    }
}
