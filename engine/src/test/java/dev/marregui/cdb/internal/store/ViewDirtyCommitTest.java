package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.B;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY1;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY3;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY4;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.MV;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.change;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.membership;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.refresh;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Every way a table's rows change marks the time it touches in the view that reads the table, and no more: rows
/// written or replaced as time to compute again, rows dropped or expired as time that no longer can be. The view's own
/// table takes rows from its refresh alone, and is marked where its partitions go.
class ViewDirtyCommitTest {

    // no test holds a writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    @TempDir
    private Path root;

    /// A commit's time can go over a dropped partition with no row in it: that partition stays one whose rows are gone.
    @Test
    void aCommitAroundADroppedPartitionLeavesItGone() {
        try (final Store store = refreshed()) {
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-02'");
            for (final int directRows : new int[] {100, 1}) {
                store.directRows = directRows;
                write(store, DAY1 + 7L, DAY3 + 7L);

                assertThat(removed(store)).as("direct from " + directRows).isEqualTo(rowsOf(DAY2));
            }
        }
    }

    /// A detached partition's rows are gone until it is attached, whose time is then computed again; one kept as
    /// Parquet likewise.
    @Test
    void aDetachIsARemovalUntilItsAttach() {
        for (final PartitionAction detach : List.of(PartitionAction.DETACH, PartitionAction.DETACH_PARQUET)) {
            try (final Store store = refreshed(detach.name())) {
                membership(store, detach);

                assertThat(written(store)).as(detach.name()).isEqualTo(TimeSpans.NONE);
                assertThat(removed(store)).as(detach.name()).isEqualTo(rowsOf(DAY2));

                membership(store, PartitionAction.ATTACH);

                assertThat(written(store)).as(detach.name()).isEqualTo(day(DAY2));
                assertThat(removed(store)).as(detach.name()).isEqualTo(TimeSpans.NONE);
            }
        }
    }

    /// A commit that goes past the log into the partitions marks its time, as does a row earlier than all there are.
    @Test
    void aDirectCommitAndALateRowMarkTheirTime() {
        try (final Store store = refreshed()) {
            store.directRows = 1;
            write(store, DAY3 + 5L, DAY3 + 9L);

            assertThat(written(store)).isEqualTo(TimeSpans.of(DAY3 + 5L, DAY3 + 9L));

            refresh(store);
            write(store, DAY1 - 1L);

            assertThat(written(store)).isEqualTo(TimeSpans.of(DAY1 - 1L, DAY1 - 1L));
        }
    }

    /// A dropped partition leaves the time from its first row to its last as gone, and nothing to compute.
    @Test
    void aDropIsARemoval() {
        try (final Store store = refreshed()) {
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-02'");

            assertThat(written(store)).isEqualTo(TimeSpans.NONE);
            assertThat(removed(store)).isEqualTo(rowsOf(DAY2));
        }
    }

    /// A commit that fails brings no rows back: its partition stays gone, after the next commit too.
    @Test
    void aFailedCommitBringsNothingBack() {
        try (final Store store = refreshed()) {
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-02'");
            final Runnable enqueue = store.beforeEnqueue;
            store.beforeEnqueue = () -> {
                throw new CdbException("fail the commit", -1);
            };
            assertThatThrownBy(() -> write(store, DAY2 + 5L)).isInstanceOf(CdbException.class);
            store.beforeEnqueue = enqueue;

            assertThat(removed(store)).isEqualTo(rowsOf(DAY2));

            write(store, DAY3 + 5L);
            store.checkpoint(B.name());

            assertThat(removed(store)).isEqualTo(rowsOf(DAY2));
        }
    }

    /// A drop that fails takes no rows, so its partition is not one whose rows are gone; a logged commit that fails
    /// before it is queued leaves nothing a refresh could not take away.
    @Test
    void aFailedCommitKeepsNoRemoval() {
        try (final Store store = refreshed()) {
            final Runnable before = store.beforeTxnReplace;
            store.beforeTxnReplace = () -> {
                throw new CdbException("fail the checkpoint", -1);
            };
            assertThatThrownBy(() -> change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-02'"))
                    .isInstanceOf(CdbException.class);
            store.beforeTxnReplace = before;

            assertThat(removed(store)).isEqualTo(TimeSpans.NONE);

            final Runnable enqueue = store.beforeEnqueue;
            store.beforeEnqueue = () -> {
                throw new CdbException("fail the commit", -1);
            };
            assertThatThrownBy(() -> write(store, DAY3)).isInstanceOf(CdbException.class);
            store.beforeEnqueue = enqueue;
            refresh(store);

            assertThat(written(store)).isEqualTo(TimeSpans.NONE);
        }
    }

    /// A logged commit marks its first row's time to its last's, in whatever order they came, before it is applied.
    @Test
    void aLoggedCommitMarksItsTime() {
        try (final Store store = refreshed()) {
            store.applierPaused = true;
            write(store, DAY2 + 7L, DAY2 + 3L, DAY3 + 1L);

            assertThat(written(store)).isEqualTo(TimeSpans.of(DAY2 + 3L, DAY3 + 1L));
            assertThat(removed(store)).isEqualTo(TimeSpans.NONE);
            assertThat(status(store).state()).isEqualTo("valid");
            store.applierPaused = false;
        }
    }

    /// A time between two microseconds marks both.
    @Test
    void aNanosecondTimeMarksTheMicrosecondsAroundIt() {
        try (final Store store = Store.open(root)) {
            store.create(new TableDef(B.name(), List.of(new ColumnDef("ts", CdbType.TIMESTAMP_NS),
                    new ColumnDef("v", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L), false);
            store.create(MV, false);
            clear(store);
            write(store, DAY2 * 1_000L + 1_500L);

            assertThat(written(store)).isEqualTo(TimeSpans.of(DAY2 + 1L, DAY2 + 2L));

            clear(store);
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-02'");

            assertThat(removed(store)).isEqualTo(TimeSpans.of(DAY2 + 1L, DAY2 + 1L));
        }
    }

    /// A row the TTL takes in its own commit brings no partition back, and one a later commit makes expire before both
    /// are applied is gone again.
    @Test
    void aRowThatExpiresBringsNothingBack() {
        try (final Store store = refreshed()) {
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-02'");
            try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
                b.setTtl(Retention.DAY_MICROS);
                b.commit();
            }
            final TimeSpans gone = rowsOf(DAY1).union(rowsOf(DAY2));
            assertThat(removed(store)).isEqualTo(gone);

            write(store, DAY1 + 5L);

            assertThat(removed(store)).isEqualTo(gone);

            store.applierPaused = true;
            write(store, DAY2 + 5L);

            assertThat(removed(store)).isEqualTo(rowsOf(DAY1));

            write(store, DAY4 + 1L);
            store.applierPaused = false;
            store.checkpoint(B.name());

            assertThat(removed(store)).isEqualTo(gone);
        }
    }

    /// A row written where a partition was dropped brings the partition back, all of its time to compute, whether the
    /// commit is logged or direct, and before it is applied.
    @Test
    void aRowWhereRowsWereDroppedBringsThemBack() {
        for (final int directRows : new int[] {100, 1}) {
            final String as = "direct from " + directRows;
            try (final Store store = refreshed(as)) {
                change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-02'");
                store.directRows = directRows;
                store.applierPaused = true;
                write(store, DAY2 + 5L);

                assertThat(removed(store)).as(as).isEqualTo(TimeSpans.NONE);
                assertThat(written(store)).as(as).isEqualTo(day(DAY2));

                store.applierPaused = false;
                store.checkpoint(B.name());

                assertThat(removed(store)).as(as).isEqualTo(TimeSpans.NONE);
                assertThat(written(store)).as(as).isEqualTo(day(DAY2));
            }
            try (final Store store = Store.open(root.resolve(as))) {
                assertThat(removed(store)).as(as).isEqualTo(TimeSpans.NONE);
                assertThat(written(store)).as(as).isEqualTo(day(DAY2));
            }
        }
    }

    /// The replay of a log marks its commits again: the state on disk is as of the last checkpoint.
    @Test
    void aReplayedCommitMarksItsTime(@TempDir final Path other) throws IOException {
        final Path crashed = other.resolve("crashed");
        try (final Store store = refreshed()) {
            // a direct commit is a checkpoint, so the state on disk is clean but for its row
            store.directRows = 1;
            write(store, DAY2 + 1L);
            store.directRows = 100;
            write(store, DAY3 + 5L, DAY3 + 9L);
            SymbolBudgetTest.copyTree(root, crashed);
        }
        try (final Store store = Store.open(crashed)) {
            assertThat(written(store)).isEqualTo(TimeSpans.of(DAY2 + 1L, DAY2 + 1L)
                    .union(TimeSpans.of(DAY3 + 5L, DAY3 + 9L)));
        }
    }

    /// A truncate leaves all of time to compute, as nothing says which of it had rows.
    @Test
    void aTruncateMarksAllTime() {
        try (final Store store = refreshed()) {
            try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
                b.truncate();
                b.commit();
            }

            assertThat(written(store)).isEqualTo(TimeSpans.ALL);
            assertThat(removed(store)).isEqualTo(TimeSpans.NONE);
        }
    }

    /// A view created, and first refreshed, while a commit is under way has all of the table's time left to compute.
    @Test
    void aViewCreatedDuringACommitIsMarked() {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.directRows = 1;
            final Runnable before = store.beforeTxnReplace;
            store.beforeTxnReplace = () -> {
                store.beforeTxnReplace = before;
                store.create(MV, false);
                clear(store);
            };
            write(store, DAY1);

            assertThat(written(store)).isEqualTo(TimeSpans.ALL);
        }
    }

    /// The partition a commit makes expire is a removal, and the row that made it so time to compute.
    @Test
    void anExpiredPartitionIsARemoval() {
        try (final Store store = refreshed()) {
            try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
                b.setTtl(Retention.DAY_MICROS);
                b.commit();
            }
            refresh(store);
            final TimeSpans before = removed(store);
            write(store, DAY4 + 1L);
            store.checkpoint(B.name());

            assertThat(before).isEqualTo(rowsOf(DAY1));
            assertThat(removed(store)).isEqualTo(rowsOf(DAY1).union(rowsOf(DAY2)));
            assertThat(written(store)).isEqualTo(TimeSpans.of(DAY4 + 1L, DAY4 + 1L));
        }
    }

    /// A partition dropped, detached, attached or expired on the view's table is the view's own time to store again.
    @Test
    void marksTheViewsOwnTimeWhereItsPartitionsGo() {
        try (final Store store = refreshed()) {
            change(store, "ALTER TABLE mv DROP PARTITION LIST '2026-11-02'");

            assertThat(own(store)).isEqualTo(day(DAY2));
            assertThat(status(store).state()).isEqualTo("filling");

            refresh(store);
            assertThat(own(store)).isEqualTo(TimeSpans.NONE);
            for (final PartitionAction action : List.of(PartitionAction.DETACH, PartitionAction.ATTACH)) {
                clear(store);
                try (final TableWriter mv = store.writer(MV.name(), WAIT_MILLIS)) {
                    mv.changePartitionMembership(action, new long[] {DAY2});
                }
                assertThat(own(store)).as(action.name()).isEqualTo(day(DAY2));
            }
            clear(store);
            try (final TableWriter mv = store.writer(MV.name(), WAIT_MILLIS)) {
                mv.setTtl(Retention.DAY_MICROS);
                mv.commit();
            }

            assertThat(own(store)).isEqualTo(day(DAY1));
            assertThat(status(store).def().ttlMicrosOrMonths()).isEqualTo(Retention.DAY_MICROS);
        }
    }

    /// A table a view reads is not dropped, nor a view as a table; the view goes by its own drop, and the table then.
    @Test
    void refusesToDropWhatAViewNeeds() {
        try (final Store store = refreshed()) {
            assertThat(store.views().readers("B")).containsExactly(MV.name());
            assertThatThrownBy(() -> store.dropTable(B.name(), WAIT_MILLIS)).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> store.dropTable(MV.name(), WAIT_MILLIS)).isInstanceOf(CdbException.class);
            assertThat(store.dropView(B.name(), WAIT_MILLIS)).isFalse();

            assertThat(store.dropView(MV.name(), WAIT_MILLIS)).isTrue();

            assertThat(store.views().all()).isEmpty();
            assertThat(store.dropTable(B.name(), WAIT_MILLIS)).isTrue();
            assertThatThrownBy(() -> store.create(MV, false)).isInstanceOf(CdbException.class);
        }
    }

    /// The view's table takes neither rows nor columns but from its refresh: not from a writer, a statement or the
    /// line protocol. What was refused leaves it as it was.
    @Test
    void refusesToWriteAView() {
        try (final Store store = refreshed()) {
            final List<String> before = stored(store);
            for (final String sql : List.of(
                    "INSERT INTO mv VALUES ('2026-11-02T01:00:00.000000Z', 7)",
                    "UPDATE mv SET total = 1",
                    "DELETE FROM mv WHERE ts IN '2026-11-02'",
                    "TRUNCATE TABLE mv",
                    "ALTER TABLE mv ADD COLUMN extra LONG",
                    "ALTER TABLE mv RENAME COLUMN total TO sum")) {
                assertThatThrownBy(() -> change(store, sql)).as(sql).isInstanceOf(CdbException.class);
            }
            assertThatThrownBy(() -> ScopedValue.where(Store.VIEW_WRITE, "another").run(() -> {
                try (final TableWriter mv = store.writer(MV.name(), WAIT_MILLIS)) {
                    row(mv, DAY1, 1L);
                    mv.commit();
                }
            })).isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> {
                try (final CdbAppender lines = store.appender()) {
                    lines.table("MV").longColumn("total", 1L).at(DAY1);
                }
            }).isInstanceOf(CdbException.class);

            assertThat(stored(store)).isEqualTo(before);
        }
    }

    /// An `UPDATE`, a `DELETE` of some rows and one of a partition's all, and an `INSERT` that replaces a day, with
    /// rows and with none, mark the days they rewrite.
    @Test
    void statementsMarkTheDaysTheyRewrite() {
        try (final Store store = refreshed()) {
            for (final String sql : List.of(
                    "UPDATE b SET v = v + 1 WHERE ts IN '2026-11-02'",
                    "DELETE FROM b WHERE ts IN '2026-11-02' AND v = 3",
                    "INSERT INTO b REPLACE WHERE ts IN '2026-11-02' VALUES ('2026-11-02T01:00:00.000000Z', 7)",
                    "INSERT INTO b REPLACE WHERE ts IN '2026-11-02' SELECT * FROM b WHERE v = 0 AND v = 1")) {
                change(store, sql);

                assertThat(written(store)).as(sql).isEqualTo(day(DAY2));
                assertThat(removed(store)).as(sql).isEqualTo(TimeSpans.NONE);
                refresh(store);
                assertThat(written(store)).as("refreshed after " + sql).isEqualTo(TimeSpans.NONE);
            }
            change(store, "DELETE FROM b WHERE ts IN '2026-11-03'");

            assertThat(written(store)).isEqualTo(day(DAY3));
            assertThat(removed(store)).isEqualTo(TimeSpans.NONE);
        }
    }

    /// The listener hears of time to compute, not of rows that are gone, with the mark made by then.
    @Test
    void tellsTheListenerOfTimeToCompute() {
        try (final Store store = refreshed()) {
            final List<String> told = new ArrayList<>();
            store.views().listen(new Views.Listener() {
                @Override
                public void columnsChanged(final String view) {
                    told.add(view + " columns");
                }

                @Override
                public void dirty(final String view) {
                    told.add(view + ' ' + written(store));
                }

                @Override
                public void requested(final String view, final TimeSpans output) {
                    told.add(view + " asked " + output);
                }
            });
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'");
            write(store, DAY3);
            store.views().request(MV.name(), TimeSpans.of(1L, 2L));

            assertThat(told).containsExactly("mv " + TimeSpans.of(DAY3, DAY3), "mv asked " + TimeSpans.of(1L, 2L));
        }
    }

    /// What leaves every row as it was marks nothing: a partition compressed, and commits of a table no view reads.
    @Test
    void whatChangesNoRowMarksNothing() {
        try (final Store store = refreshed()) {
            final long version = store.views().dirty(MV.name()).version();
            membership(store, PartitionAction.COMPRESS);
            store.create(new TableDef("other", B.columns(), 0, PartitionBy.DAY, List.of(), 0L), false);
            try (final TableWriter other = store.writer("other", WAIT_MILLIS)) {
                row(other, DAY1, 1L);
                other.commit();
            }

            assertThat(store.views().dirty(MV.name()).version()).isEqualTo(version);
        }
    }

    // takes away every mark, as a refresh that stored all would
    private static void clear(final Store store) {
        final Map<String, Long> upTo = store.views().begin(MV.name());
        store.views().cleared(MV.name(), TimeSpans.ALL, Map.of(B.name(), TimeSpans.ALL), upTo);
    }

    private static TimeSpans day(final long start) {
        return TimeSpans.of(start, start + Retention.DAY_MICROS - 1L);
    }

    private static TimeSpans own(final Store store) {
        return store.views().dirty(MV.name()).own();
    }

    private static TimeSpans removed(final Store store) {
        return ViewDirtyPowerCutTest.removed(store);
    }

    // from the first to the last of the rows refreshed() writes to the day from start
    private static TimeSpans rowsOf(final long start) {
        return TimeSpans.of(start + 1L, start + 2L);
    }

    private static Views.Status status(final Store store) {
        return store.views().statuses().getFirst();
    }

    private static List<String> stored(final Store store) {
        try (final TableReader reader = store.freshReader(MV.name())) {
            return rows(reader);
        }
    }

    // one commit of a row at each of timestamps, in the unit of the table's column
    private static void write(final Store store, final long... timestamps) {
        try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
            for (int i = 0; i < timestamps.length; i++) {
                row(b, timestamps[i], i);
            }
            b.commit();
        }
    }

    private static TimeSpans written(final Store store) {
        return store.views().dirty(MV.name()).input().getOrDefault(B.name(), TimeSpans.NONE);
    }

    private Store refreshed() {
        return refreshed(".");
    }

    // a store whose table has two rows on each of three days, all of them stored in the view
    private Store refreshed(final String folder) {
        final Store store = Store.open(root.resolve(folder).normalize());
        store.create(B, false);
        store.create(MV, false);
        write(store, DAY1 + 1L, DAY1 + 2L, DAY2 + 1L, DAY2 + 2L, DAY3 + 1L, DAY3 + 2L);
        refresh(store);
        assertThat(ViewDirtyPowerCutTest.toCompute(store)).isEqualTo(TimeSpans.NONE);
        return store;
    }
}
