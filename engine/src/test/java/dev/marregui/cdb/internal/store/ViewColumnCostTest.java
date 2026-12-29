package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.ViewFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.store.ViewAppendedColumnTest.createStored;
import static dev.marregui.cdb.internal.store.ViewColumnPowerCutTest.createTable;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.store;
import static org.assertj.core.api.Assertions.assertThat;

/// The disk operations of the statements on columns, and of an appender's flush.
class ViewColumnCostTest {

    // counted with no call of Views.columnsChanged in the flush
    private static final int FLUSH_OPERATIONS = 2;

    /// A flush that adds no column does no more for the view that reads the table than mark its rows: nobody is told of
    /// a change of columns, as one that adds a column does, and it does the disk operations of a flush without that.
    @Test
    void aFlushThatAddsNoColumnCostsNoMoreForAView(@TempDir final Path dir) {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            createTable(cdb);
            createStored(cdb);
            final List<String> told = new ArrayList<>();
            store(cdb).views().listen(new Views.Listener() {

                @Override
                public void columnsChanged(final String view) {
                    told.add(view);
                }

                @Override
                public void dirty(final String view) {
                    // each commit does
                }

                @Override
                public void requested(final String view, final TimeSpans output) {
                    // no read here
                }
            });
            try (final CdbAppender appender = cdb.appender()) {
                final int before = model.operations();
                appender.table("b").longColumn("v", 1L).at(DAY2);
                appender.flush();
                assertThat(model.operations() - before).isEqualTo(FLUSH_OPERATIONS);
                assertThat(told).isEmpty();
                appender.table("b").longColumn("w", 1L).at(DAY2);
                appender.flush();
                assertThat(told).containsExactly("mv");
            }
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// No view reads the table: no statement does more operations for there being views, none of them on a view.
    @Test
    void statementsCostNoMoreWithoutAView(@TempDir final Path dir) {
        // each on the table the ones before it leave, with the operations counted before there were views
        final Map<String, Integer> most = new LinkedHashMap<>();
        // 82 then, and 5 since for the _txn that names the definition before a table's first change of it
        most.put("ALTER TABLE b ADD COLUMN w LONG", 87);
        most.put("ALTER TABLE b RENAME COLUMN w TO x", 90);
        most.put("ALTER TABLE b DROP COLUMN x", 90);
        most.put("ALTER TABLE b ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"})", 18);
        most.put("ALTER TABLE b ALTER COLUMN doc DROP SCHEMA", 18);
        most.put("ALTER TABLE b SET TTL 5000 DAYS", 12);
        most.put("ALTER TABLE b SET COMPRESSION ON", 12);
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG, u LONG, doc JSON) TIMESTAMP(ts) PARTITION BY DAY");
            for (int day = 1; day <= 4; day++) {
                cdb.run("INSERT INTO b (ts, v, u) VALUES ('2026-11-0" + day + "T01:00:00Z', " + day + ", 10)");
            }
            most.forEach((sql, operations) -> {
                final int before = model.operations();
                cdb.run(sql);
                assertThat(model.operations() - before).as(sql).isLessThanOrEqualTo(operations);
            });
        } finally {
            StoreFiles.recorder = null;
        }
        for (int k = 0; k < model.operations(); k++) {
            assertThat(model.describe(k)).doesNotContain(ViewFiles.VIEW);
        }
    }
}
