package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;

import static dev.marregui.cdb.internal.store.PowerCuts.delete;
import static dev.marregui.cdb.internal.store.PowerCuts.fingerprint;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/// What SQL answers and what a power cut leaves for each end of a checkpoint: `_txn` moved and forced, moved and not
/// forced, never moved; and for a disk that fills at any write of a statement. Every image opens, reads the rows its
/// answers promised, and takes a row that a reopen keeps.
///
/// It sets [StoreFiles#recorder], a static: safe because cdb's tests run no two classes at once in one JVM.
class CheckpointOutcomePowerCutTest {

    private static final String FULL = "No space left on device";
    // far over the writes of one statement on two rows: reached, the disk is refusing writes it should not
    private static final int MAX_WRITES = 200;
    private static final List<String> SEEDED = List.of("x=1 v=a", "x=2 v=b");
    private static final String TABLE = "m";
    private static final String TXN_IMAGE = TABLE + '/' + TableFiles.TXN;

    @TempDir
    Path dir;

    /// The disk fills at each write of a statement in turn, the write half done, and stays full until the store closed.
    /// A refusal names the full disk and leaves the rows as they were, for this store and for the next; an INSERT
    /// answered before the disk filled keeps its row.
    @ParameterizedTest
    @EnumSource
    void aFullDiskLosesNothing(final Change change) throws IOException {
        int writes = 0;
        int refused = 0;
        boolean full = true;
        while (full) {
            assertThat(writes).as("writes of one statement").isLessThan(MAX_WRITES);
            final Path root = Files.createDirectory(dir.resolve("store" + writes));
            final FullDisk disk = new FullDisk(new DiskModel(root));
            seed(root, disk);
            final CdbException refusal;
            try (final Cdb cdb = Cdb.open(root)) {
                disk.fillAfter(writes);
                refusal = catchThrowableOfType(CdbException.class, () -> cdb.run(change.sql));
                if (refusal != null) {
                    refused++;
                    // the operator reads in the refusal what to repair
                    assertThat(refusal).as("writes=" + writes).isNotInstanceOf(CommitInDoubtException.class)
                            .hasMessageContaining(FULL);
                    assertThat(rows(cdb)).as("refused, writes=" + writes).isEqualTo(SEEDED);
                }
            }
            StoreFiles.recorder = null;
            full = disk.refused();
            final List<List<String>> left = List.of(refusal == null ? change.after : SEEDED);
            verify(new HashSet<>(), disk.model, disk.model.operations(), disk.model.strictImage(), left);
            verify(new HashSet<>(), disk.model, disk.model.operations(), disk.model.killImage(), left);
            writes++;
        }
        assertThat(refused).as("writes whose failure refuses the statement").isPositive();
        System.out.println("CheckpointOutcomePowerCutTest change=" + change + " writes=" + (writes - 1) + " refused="
                + refused);
    }

    /// An INSERT answered from the log, its rows checkpointed by the close: whatever that checkpoint ends as, the rows
    /// are there after a cut at any operation of the close.
    @ParameterizedTest
    @EnumSource
    void anAnsweredInsertSurvivesEveryEndOfItsCheckpoint(final Outcome outcome) throws IOException {
        final Path root = Files.createDirectory(dir.resolve("store"));
        final DiskModel disk = new DiskModel(root);
        seed(root, disk);
        final int from;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(Change.INSERT.sql);
            assertThat(rows(cdb)).isEqualTo(Change.INSERT.after);
            from = disk.operations();
            outcome.arm(disk, root.resolve(TABLE));
        }
        StoreFiles.recorder = null;
        assertTxn(outcome, disk, from);
        final Set<String> verified = new HashSet<>();
        for (int k = from; k <= disk.operations(); k++) {
            verify(verified, disk, k, disk.at(k).strictImage(), List.of(Change.INSERT.after));
        }
        verify(verified, disk, disk.operations(), disk.killImage(), List.of(Change.INSERT.after));
    }

    /// An UPDATE, which is a checkpoint of its own: durable, it is answered and its rows survive every later cut; not
    /// forced, it is answered in doubt, read by this store and there or not after a cut, whole either way; never moved,
    /// it is refused and the rows before it stand.
    @ParameterizedTest
    @EnumSource
    void anUpdateEndsAsItsCheckpointDoes(final Outcome outcome) throws IOException {
        final Path root = Files.createDirectory(dir.resolve("store"));
        final DiskModel disk = new DiskModel(root);
        seed(root, disk);
        final int from = disk.operations();
        final int answered;
        final List<String> updated = Change.UPDATE.after;
        try (final Cdb cdb = Cdb.open(root)) {
            outcome.arm(disk, root.resolve(TABLE));
            final CdbException refusal =
                    catchThrowableOfType(CdbException.class, () -> cdb.run(Change.UPDATE.sql));
            answered = disk.operations();
            switch (outcome) {
                case DURABLE -> assertThat(refusal).isNull();
                case NOT_FORCED -> {
                    assertThat(refusal).isInstanceOf(CommitInDoubtException.class).hasCauseInstanceOf(
                            IOException.class);
                    assertThat(((CommitInDoubtException) refusal).written()).isTrue();
                }
                case NOT_MOVED -> assertThat(refusal).isNotNull().isNotInstanceOf(CommitInDoubtException.class);
            }
            assertThat(rows(cdb)).isEqualTo(outcome == Outcome.NOT_MOVED ? SEEDED : updated);
        }
        StoreFiles.recorder = null;
        assertTxn(outcome, disk, from);
        final Set<String> verified = new HashSet<>();
        for (int k = from; k <= disk.operations(); k++) {
            final List<List<String>> allowed;
            if (outcome != Outcome.DURABLE) {
                allowed = List.of(SEEDED);
            } else {
                allowed = k < answered ? List.of(SEEDED, updated) : List.of(updated);
            }
            verify(verified, disk, k, disk.at(k).strictImage(), allowed);
        }
        verify(verified, disk, disk.operations(), disk.killImage(),
                List.of(outcome == Outcome.NOT_MOVED ? SEEDED : updated));
    }

    /// The recorder is gone before the next test.
    @AfterEach
    void stop() {
        StoreFiles.recorder = null;
    }

    // where the checkpoint since operation `from` left `_txn`: on the disk, in the cache alone, or nowhere
    private static void assertTxn(final Outcome outcome, final DiskModel disk, final int from) {
        final byte[] before = disk.at(from).strictImage().get(TXN_IMAGE);
        final byte[] onDisk = disk.strictImage().get(TXN_IMAGE);
        final byte[] inCache = disk.killImage().get(TXN_IMAGE);
        if (outcome == Outcome.DURABLE) {
            assertThat(onDisk).as("_txn on the disk").isNotEqualTo(before);
        } else {
            assertThat(onDisk).as("_txn on the disk").isEqualTo(before);
        }
        if (outcome == Outcome.NOT_MOVED) {
            assertThat(inCache).as("_txn in the cache").isEqualTo(before);
        } else {
            assertThat(inCache).as("_txn in the cache").isNotEqualTo(before);
        }
    }

    // each row's columns but its timestamp, which orders them
    private static List<String> rows(final Cdb cdb) {
        final CdbResult result = cdb.run("SELECT * FROM m ORDER BY ts");
        final List<String> rows = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            final List<String> cells = new ArrayList<>();
            for (int c = 0; c < result.columnCount(); c++) {
                if (result.type(c) == CdbType.LONG) {
                    cells.add(result.columnName(c) + '=' + result.getLong(row, c));
                } else if (result.type(c) == CdbType.VARCHAR) {
                    cells.add(result.columnName(c) + '=' + (result.isNull(row, c) ? "null" : result.getText(row, c)));
                }
            }
            rows.add(String.join(" ", cells));
        }
        return rows;
    }

    // the seeded table, checkpointed by a close, recorded by `recorder` from the empty root on
    private static void seed(final Path root, final StoreFiles.Recorder recorder) {
        StoreFiles.recorder = recorder;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE m (ts TIMESTAMP, x LONG, v VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO m VALUES ('2026-11-01T00:00:00Z', 1, 'a'), ('2026-11-02T00:00:00Z', 2, 'b')");
        }
    }

    // opens an image not checked before: it reads one of the allowed states, and keeps a row put in it
    private void verify(final Set<String> verified, final DiskModel disk, final int k,
            final SortedMap<String, byte[]> image, final List<List<String>> allowed) throws IOException {
        if (!verified.add(allowed + ":" + fingerprint(image))) {
            return;
        }
        final String cut = "k=" + k + ", op=" + disk.describe(k - 1);
        final Path target = dir.resolve("image");
        DiskModel.write(target, image);
        try {
            final List<String> expected;
            try (final Cdb cdb = Cdb.open(target)) {
                final List<String> found = rows(cdb);
                assertThat(allowed).as(cut).contains(found);
                cdb.run("INSERT INTO m (ts, x) VALUES ('2026-11-03T00:00:00Z', 9)");
                expected = new ArrayList<>(found);
                expected.add(found.getFirst().contains(" v=") ? "x=9 v=null" : "x=9");
                assertThat(rows(cdb)).as("after a commit, " + cut).isEqualTo(expected);
            }
            try (final Cdb cdb = Cdb.open(target)) {
                assertThat(rows(cdb)).as("reopened, " + cut).isEqualTo(expected);
            }
        } finally {
            delete(target);
        }
    }

    /// A statement and the rows the seeded table has after it.
    private enum Change {

        INSERT("INSERT INTO m VALUES ('2026-11-02T01:00:00Z', 3, 'c')", List.of("x=1 v=a", "x=2 v=b", "x=3 v=c")),
        UPDATE("UPDATE m SET x = x + 100", List.of("x=101 v=a", "x=102 v=b")),
        DROP_COLUMN("ALTER TABLE m DROP COLUMN v", List.of("x=1", "x=2"));

        final List<String> after;
        final String sql;

        Change(final String sql, final List<String> after) {
            this.sql = sql;
            this.after = after;
        }
    }

    /// A [DiskModel] whose disk fills after some writes: the first write over leaves half its bytes, the later ones
    /// none.
    private static final class FullDisk extends ModelRecorder {

        // guarded by this: written by the test's thread, counted down by any thread that writes
        private int left = Integer.MAX_VALUE;
        private boolean refused;

        FullDisk(final DiskModel model) {
            super(model);
        }

        @Override
        public synchronized void wrote(final Path file, final long position, final ByteBuffer bytes)
                throws IOException {
            if (left > 0) {
                left--;
                model.wrote(file, position, bytes);
                return;
            }
            if (!refused) {
                refused = true;
                model.wrote(file, position, bytes.slice(bytes.position(), bytes.remaining() / 2));
            }
            throw new IOException(FULL);
        }

        synchronized void fillAfter(final int writes) {
            left = writes;
        }

        synchronized boolean refused() {
            return refused;
        }
    }

    /// How a checkpoint ends.
    private enum Outcome {

        DURABLE, NOT_FORCED, NOT_MOVED;

        // makes the next checkpoint of the table in `folder` end so
        void arm(final DiskModel disk, final Path folder) {
            final Path txn = folder.resolve(TableFiles.TXN);
            switch (this) {
                case DURABLE -> {
                }
                case NOT_FORCED -> {
                    final AtomicBoolean moved = new AtomicBoolean();
                    disk.afterMove(path -> {
                        if (txn.equals(path)) {
                            moved.set(true);
                        }
                    });
                    disk.failFolderForce(path -> folder.equals(path) && moved.get());
                }
                case NOT_MOVED -> disk.failForce(path -> path.equals(folder.resolve(TableFiles.TXN + ".tmp")));
            }
        }
    }
}
