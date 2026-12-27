package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.store.DestructiveSchedules.Model;
import dev.marregui.cdb.internal.store.DestructiveSchedules.Refused;
import dev.marregui.cdb.internal.store.DestructiveSchedules.Target;

import static org.assertj.core.api.Assertions.assertThat;

/// `DELETE`, `TRUNCATE`, `ALTER TABLE ... DROP PARTITION` and `DROP TABLE` race line-protocol writers and readers of
/// an in-process `Cdb`: every read sees one whole snapshot, the state after some prefix of the changes that ran; no row
/// goes missing that no statement removed; nothing fails but a statement on a table that is not there. The schedules
/// are `DestructiveSchedules`', which `DestructiveHttpTest` runs over `CdbServer`.
class DestructiveStressTest {

    /// A serial schedule of 240 changes, drawn from the seeds, runs on one thread while four readers count each
    /// batch's rows: each read equals the model after some change between the last one finished before it and the
    /// last one started after it, each change answers the model's update count or is refused exactly when the table
    /// is absent, and the table holds the model's rows at the end and after a reopen.
    @Test
    void readersSeeWholeSnapshotsAcrossEverySerialChange(@TempDir final Path root) throws Exception {
        final SplittableRandom random = DestructiveSchedules.random("readersSeeWholeSnapshotsAcrossEverySerialChange");
        final Model end;
        try (final Cdb cdb = Cdb.open(root)) {
            end = DestructiveSchedules.serial(new LocalTarget(cdb), random, DestructiveSchedules.SERIAL_OPS);
            assertEnd(cdb, end);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertEnd(cdb, end);
        }
    }

    /// Two line-protocol writers append 100 batches each while a third thread deletes the other class and drops the
    /// last two days' partitions 60 times, all three contending for the table's writer, and four readers read: no
    /// statement fails, every protected batch (class 0, days 1 and 2) appended before a read is in it whole, no read
    /// holds a batch nobody appended, and every protected batch is there at the end.
    @Test
    void contendedChangesLoseNoProtectedRow(@TempDir final Path root) throws Exception {
        final SplittableRandom random = DestructiveSchedules.random("contendedChangesLoseNoProtectedRow");
        try (final Cdb cdb = Cdb.open(root)) {
            DestructiveSchedules.contended(new LocalTarget(cdb), random);
        }
    }

    /// Two line-protocol writers append 100 batches each while a third thread runs 40 `TRUNCATE`, `DROP TABLE` and
    /// `DROP TABLE IF EXISTS`, all contending for the table's writer, and four readers read: every read holds whole
    /// batches only, a suffix of the commits that no destroy split; every batch acknowledged after the last destroy
    /// ended is in every later read; a write after a drop recreates the table; a statement, a read or a write is
    /// refused only when a drop can have left the table absent.
    @Test
    void truncatesAndDropsRaceWritersAndReaders(@TempDir final Path root) throws Exception {
        final SplittableRandom random = DestructiveSchedules.random("truncatesAndDropsRaceWritersAndReaders");
        try (final Cdb cdb = Cdb.open(root)) {
            DestructiveSchedules.dropping(new LocalTarget(cdb), random);
        }
    }

    // the table holds the model's rows, or is gone when the model dropped it
    private static void assertEnd(final Cdb cdb, final Model end) throws Exception {
        if (end.present()) {
            assertThat(new LocalTarget(cdb).rows()).as("rows at the end").isEqualTo(end.rows());
        } else {
            assertThat(cdb.tables()).as("tables at the end").doesNotContain(DestructiveSchedules.TABLE);
        }
    }

    /// The in-process target: `Cdb.appender()` and `Cdb.run`, a `CdbException` taken as the refusal.
    static final class LocalTarget implements Target {

        private final Cdb cdb;

        LocalTarget(final Cdb cdb) {
            this.cdb = cdb;
        }

        @Override
        public void append(final long batch, final long cls, final int day) throws Refused {
            try (final CdbAppender appender = cdb.appender()) {
                for (int n = 0; n < DestructiveSchedules.ROWS; n++) {
                    appender.table(DestructiveSchedules.TABLE).longColumn("b", batch).longColumn("c",
                            cls).longColumn("n", n)
                            .at(DestructiveSchedules.micros(batch, day, n));
                }
                appender.flush();
            } catch (final CdbException e) {
                throw new Refused(e.getMessage(), e);
            }
        }

        @Override
        public long execute(final String sql) throws Refused {
            return query(sql).updateCount();
        }

        @Override
        public Map<Long, Long> counts() throws Refused {
            final CdbResult result = query("SELECT b, count() FROM " + DestructiveSchedules.TABLE);
            final Map<Long, Long> counts = new HashMap<>();
            for (int r = 0; r < result.rowCount(); r++) {
                counts.put(result.getLong(r, 0), result.getLong(r, 1));
            }
            return counts;
        }

        @Override
        public Set<Long> rows() throws Refused {
            final CdbResult result = query("SELECT b, n FROM " + DestructiveSchedules.TABLE);
            final Set<Long> rows = new HashSet<>();
            for (int r = 0; r < result.rowCount(); r++) {
                rows.add(result.getLong(r, 0) * 16L + result.getLong(r, 1));
            }
            return rows;
        }

        private CdbResult query(final String sql) throws Refused {
            try {
                return cdb.run(sql);
            } catch (final CdbException e) {
                throw new Refused(e.getMessage(), e);
            }
        }
    }
}
