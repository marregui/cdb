package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.JOINED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.LISTED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.STOP_SECONDS;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.open;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.outcome;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static org.assertj.core.api.Assertions.assertThat;

/// Two changes of one table's columns are under way at once, and a view that reads it is planned across both.
class ViewTwoChangesTest {

    @TempDir
    private Path root;

    /// `w` is in `t`, so `joined` is invalid. One change is to drop it and another to add it, and both were announced:
    /// a plan that sees the table without `w`, and ends with it there again, does not count for the columns there are.
    @Test
    void aPlanAcrossTwoChangesDoesNotCountForTheColumnsThereAre() throws Exception {
        final CountDownLatch planning = new CountDownLatch(1);
        final CountDownLatch gone = new CountDownLatch(1);
        final CountDownLatch planned = new CountDownLatch(1);
        final CountDownLatch back = new CountDownLatch(1);
        final List<String> seen = new ArrayList<>();
        try (final Db db = open(root); final BoundedPool other = new BoundedPool("ViewTwoChangesTest-other", 1)) {
            db.run("ALTER TABLE t ADD COLUMN w LONG");
            assertThat(db.query(LISTED)).containsExactly("invalid");
            ViewRunner.changeColumns("t", db.store, () -> ViewRunner.changeColumns("t", db.store, () -> {
                final Future<?> plan = other.submit(() -> db.store.views().plan("joined", () -> {
                    planning.countDown();
                    await(gone);
                    ViewRunner.revalidate("joined", db.store);
                    planned.countDown();
                    await(back);
                }));
                await(planning);
                alter(db, writer -> writer.dropColumn("w"));
                gone.countDown();
                await(planned);
                alter(db, writer -> writer.addColumn(new ColumnDef("w", CdbType.LONG)));
                back.countDown();
                seen.add(outcome(() -> plan.get(STOP_SECONDS, TimeUnit.SECONDS)));
                seen.add(outcome(() -> db.query(JOINED)));
                seen.add(outcome(() -> db.query(LISTED)));
            }));
        }
        assertThat(seen).hasSize(3);
        assertThat(seen.getFirst()).isEqualTo("null");
        assertThat(seen.get(1)).startsWith("failed");
        assertThat(seen.getLast()).isEqualTo("[invalid]");
    }

    // changes the columns of t with no count of its own
    private static void alter(final Db db, final Consumer<TableWriter> change) {
        try (final TableWriter writer = db.store.writer("t", UpdateRunner.WAIT_MILLIS)) {
            change.accept(writer);
            UpdateRunner.commitCheckpoint(writer);
        }
    }
}
