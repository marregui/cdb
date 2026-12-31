package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.ColumnPacker;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Compressed partitions: every value survives compression, a restart and the way back; rows that arrive in one, a
/// change of its columns, a detach, a move to Parquet and a failure at any step leave the table's rows as a table of
/// plain partitions has them; and the store compresses the closed partitions of a table that asks for it by itself.
/// Seed in the output; replay with `-Dcdb.store.seed=<seed>`.
class CompressedPartitionTest {

    private static final int L = 1;
    private static final int D = 2;
    private static final int TS = 6;
    private static final TableDef ALL = new TableDef("all", List.of(
            new ColumnDef("sym", CdbType.SYMBOL),
            new ColumnDef("l", CdbType.LONG),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("b", CdbType.BOOLEAN),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("j", CdbType.JSON),
            new ColumnDef("ts", CdbType.TIMESTAMP)), TS, PartitionBy.DAY, List.of(), 0L);
    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final long DAY3 = DAY2 + Retention.DAY_MICROS;
    // rows a day: over one block, so a partition has a whole one and a part
    private static final int PER_DAY = 5_000;
    private static final long SEED = Long.getLong("cdb.store.seed", System.nanoTime());
    // the tests hold no writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 5_000L;
    // a bound on a hang, not on speed
    private static final long RUN_SECONDS = 60L;

    @TempDir
    private Path root;

    @BeforeAll
    static void printSeed() {
        System.out.println("CompressedPartitionTest seed=" + SEED + " (replay with -Dcdb.store.seed)");
    }

    /// Every type reads back unchanged after COMPRESS, after a restart, and after DECOMPRESS; the partitions are listed
    /// as compressed and take less disk, and a second request changes nothing.
    @Test
    void everyValueSurvivesCompressionAndTheWayBack() {
        final List<String> before;
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            before = fill(store, new Random(SEED));
            final long plain = bytes(store);
            assertThat(change(store, PartitionAction.COMPRESS, DAY1, DAY2)).isEqualTo(2L);
            assertThat(change(store, PartitionAction.COMPRESS, DAY1, DAY2)).isZero();
            assertThat(formats(store)).containsExactly("compressed", "compressed", "native");
            assertThat(allRows(store)).isEqualTo(before);
            assertThat(bytes(store)).isLessThan(plain);
            assertThat(files("ts.z")).hasSize(2);
        }
        try (final Store store = Store.open(root)) {
            assertThat(formats(store)).containsExactly("compressed", "compressed", "native");
            assertThat(allRows(store)).isEqualTo(before);
            assertThat(change(store, PartitionAction.DECOMPRESS, DAY1, DAY2, DAY3)).isEqualTo(2L);
            assertThat(allRows(store)).isEqualTo(before);
            assertThat(files("ts.z")).isEmpty();
        }
        try (final Store store = Store.open(root)) {
            assertThat(formats(store)).containsExactly("native", "native", "native");
            assertThat(allRows(store)).isEqualTo(before);
        }
    }

    /// A row late for a compressed partition, one after its last and a replacement of one of its rows give the table
    /// the rows a plain partition would have, and the partition is plain again.
    @ParameterizedTest
    @ValueSource(strings = {"first", "middle", "last", "replaced"})
    void aRowArrivingInACompressedPartitionMakesItPlain(final String where) {
        final TableDef def = where.equals("replaced")
                ? new TableDef("all", ALL.columns(), TS, PartitionBy.DAY, List.of("ts"), 0L) : ALL;
        final long ts = switch (where) {
            case "first" -> DAY1;
            case "middle" -> DAY1 + 777_500_000L;
            case "last" -> DAY2 - 1L;
            default -> DAY1 + 1_000L * 1_000_000L;
        };
        final List<List<String>> read = new ArrayList<>();
        for (final boolean compressed : new boolean[] {false, true}) {
            try (final Store store = Store.open(root.resolve(Boolean.toString(compressed)))) {
                store.create(def, false);
                fill(store, new Random(SEED));
                if (compressed) {
                    change(store, PartitionAction.COMPRESS, DAY1, DAY2);
                }
                try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                    row(w, new Random(SEED + 1), 7, ts);
                    w.commit();
                }
                read.add(allRows(store));
                assertThat(formats(store)).containsExactly("native", compressed ? "compressed" : "native", "native");
            }
            // the late row came through the log: a restart reads the same
            try (final Store store = Store.open(root.resolve(Boolean.toString(compressed)))) {
                assertThat(allRows(store)).isEqualTo(read.getLast());
            }
        }
        assertThat(read.get(1)).isEqualTo(read.get(0));
    }

    /// Rows in the log when the store stops reach a compressed partition at the next open.
    @Test
    void theLogReplaysIntoACompressedPartition() {
        final List<String> expected;
        final Path live = root.resolve("live");
        final Path crashed = root.resolve("crashed");
        try (final Store store = Store.open(live)) {
            store.create(ALL, false);
            fill(store, new Random(SEED));
            change(store, PartitionAction.COMPRESS, DAY1);
            store.checkpoint("all");
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                row(w, new Random(SEED), 3, DAY1 + 5L);
                w.commit();
            }
            expected = allRows(store);
            copy(live.resolve("all"), crashed.resolve("all"));
        }
        try (final Store store = Store.open(crashed)) {
            assertThat(allRows(store)).isEqualTo(expected);
        }
    }

    /// A replaced column of a compressed partition is packed again in the same commit, its others shared; a column
    /// dropped, renamed or added keeps the partition compressed.
    @Test
    void columnChangesKeepAPartitionCompressed() {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED));
            change(store, PartitionAction.COMPRESS, DAY1, DAY2);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.addColumn(new ColumnDef("extra", CdbType.LONG));
                w.commit();
                w.renameColumn("d", "double");
                w.commit();
                w.dropColumn("j");
                w.commit();
            }
            assertThat(formats(store)).containsExactly("compressed", "compressed", "native");
            assertThat(files("double.z")).hasSize(2);
            final List<String> after = allRows(store);
            for (int i = 0; i < before.size(); i++) {
                final String[] f = before.get(i).split("[|]", -1);
                assertThat(after.get(i)).isEqualTo(String.join("|", f[0], f[1], f[2], f[3], f[4], f[6], "null"));
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(formats(store)).containsExactly("compressed", "compressed", "native");
            assertThat(allRows(store)).hasSize(3 * PER_DAY);
        }
    }

    /// A compressed partition detaches, attaches, is compressed and plain again while detached, and goes to Parquet
    /// and back, with its rows; back from Parquet it is plain.
    @Test
    void aCompressedPartitionDetachesAttachesAndGoesToParquet() {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED));
            change(store, PartitionAction.COMPRESS, DAY1);
            change(store, PartitionAction.DETACH, DAY1, DAY2);
            assertThat(formats(store)).containsExactly("compressed", "native", "native");
            assertThat(change(store, PartitionAction.COMPRESS, DAY1, DAY2)).isEqualTo(1L);
            assertThat(change(store, PartitionAction.DECOMPRESS, DAY1)).isEqualTo(1L);
            assertThat(formats(store)).containsExactly("native", "compressed", "native");
        }
        try (final Store store = Store.open(root)) {
            assertThat(store.partitionListing("all").partitions()).extracting(PartitionInfo::detached)
                    .containsExactly(true, true, false);
            change(store, PartitionAction.ATTACH, DAY1, DAY2);
            final List<String> before = allRows(store);
            assertThat(before).hasSize(3 * PER_DAY);
            change(store, PartitionAction.DETACH_PARQUET, DAY2);
            assertThat(change(store, PartitionAction.COMPRESS, DAY2)).as("a Parquet one stays").isZero();
            change(store, PartitionAction.ATTACH, DAY2);
            assertThat(formats(store)).containsExactly("native", "native", "native");
            assertThat(allRows(store)).isEqualTo(before);
        }
    }

    /// A reader opened before keeps reading the plain files, which are deleted once it closes.
    @Test
    void aHeldReaderKeepsThePlainFiles() {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED));
            try (final TableReader held = store.reader("all")) {
                change(store, PartitionAction.COMPRESS, DAY1, DAY2);
                assertThat(rows(held)).isEqualTo(before);
                assertThat(files("ts.d")).hasSize(3);
            }
            assertThat(files("ts.d")).hasSize(1);
        }
    }

    /// A failure before the change's `_txn` is in place deletes the folders written and leaves the table as it was.
    @ParameterizedTest
    @EnumSource(value = PartitionAction.class, names = {"COMPRESS", "DECOMPRESS"})
    void aFailedChangeLeavesTheTableAsItWas(final PartitionAction action) {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED));
            if (action == PartitionAction.DECOMPRESS) {
                change(store, PartitionAction.COMPRESS, DAY1, DAY2);
            }
            final List<String> formats = formats(store);
            final List<Path> folders = folders();
            final Runnable saved = store.beforeTxnReplace;
            store.beforeTxnReplace = () -> {
                throw new IllegalStateException("injected failure before txn replace");
            };
            assertThatThrownBy(() -> change(store, action, DAY1, DAY2)).isInstanceOf(IllegalStateException.class);
            store.beforeTxnReplace = saved;
            assertThat(formats(store)).isEqualTo(formats);
            assertThat(folders()).containsExactlyInAnyOrderElementsOf(folders);
            assertThat(allRows(store)).isEqualTo(before);
            assertThat(change(store, action, DAY1, DAY2)).isEqualTo(2L);
            assertThat(allRows(store)).isEqualTo(before);
        }
    }

    /// The transaction file marks a compressed partition with a prefix that a release without them refuses as a line it
    /// cannot read, and names a missing packed file when the mark is taken away.
    @Test
    void theTransactionFileSaysThatAPartitionIsCompressed() throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            fill(store, new Random(SEED));
            change(store, PartitionAction.COMPRESS, DAY1);
            change(store, PartitionAction.COMPRESS, DAY2);
            change(store, PartitionAction.DETACH, DAY2);
        }
        final Path txn = root.resolve("all").resolve(TableFiles.TXN);
        final List<String> lines = Files.readAllLines(txn);
        assertThat(lines).filteredOn(l -> l.startsWith("@packed=2026-11-01.")).hasSize(1);
        assertThat(lines).filteredOn(l -> l.startsWith("@packed=@detached=2026-11-02.")).hasSize(1);
        Files.write(txn, lines.stream().map(l -> l.replace("@packed=", "")).toList());
        try (final Store store = Store.open(root)) {
            assertThatThrownBy(() -> store.reader("all").close()).isInstanceOf(CdbException.class);
        }
    }

    /// The store compresses the closed partitions of a table that asks for it, never the newest, and leaves the
    /// partitions of a table that does not; also when late rows cut them, and the newest, into parts.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theStoreCompressesClosedPartitionsByItself(final boolean cut) throws InterruptedException {
        try (final Store store = Store.open(root)) {
            if (cut) {
                store.partLimits = new LateTail.Limits(8, 2);
            }
            store.compressor().quietNanos = TimeUnit.MILLISECONDS.toNanos(20L);
            store.create(ALL.withCompressed(true), false);
            store.create(new TableDef("plain", ALL.columns(), TS, PartitionBy.DAY, List.of(), 0L), false);
            final List<String> before = fill(store, new Random(SEED));
            fill(store, "plain", new Random(SEED));
            await(store, "compressed", "compressed", "native");
            assertThat(allRows(store)).isEqualTo(before);
            assertThat(store.partitionListing("plain").partitions()).extracting(PartitionInfo::format)
                    .containsOnly("native");
            // a late row in a closed day and one in the newest: plain, then the closed day compressed again once quiet
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                row(w, new Random(SEED), 1, DAY1 + 3L);
                row(w, new Random(SEED), 1, DAY3 + 3L);
                w.commit();
            }
            final List<String> late = allRows(store);
            assertThat(late).hasSize(before.size() + 2);
            await(store, "compressed", "compressed", "native");
            assertThat(allRows(store)).isEqualTo(late);
            try (final TableReader r = store.reader("all")) {
                final List<PartitionReader> newest = r.partitions().stream().filter(v -> v.minTimestamp() >= DAY3)
                        .toList();
                assertThat(newest).hasSizeGreaterThan(cut ? 1 : 0).noneMatch(v -> ((Version) v).packed);
            }
            // a day later the partition that was the newest is closed
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                row(w, new Random(SEED), 1, DAY3 + Retention.DAY_MICROS);
                w.commit();
            }
            await(store, "compressed", "compressed", "compressed", "native");
        }
        // the close waited for the thread, so nothing is deleted under the walk
        assertThat(folders()).noneMatch(p -> p.getFileName().toString().endsWith(".0"));
        try (final Store store = Store.open(root)) {
            assertThat(store.def("all").compressed()).isTrue();
            assertThat(store.def("plain").compressed()).isFalse();
            assertThat(allRows(store)).hasSize(3 * PER_DAY + 3);
        }
    }

    /// Compression turned off, and the partitions made plain, while the thread is at work: none is compressed after it,
    /// so a release without compression opens the root.
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5})
    void nothingIsCompressedOnceCompressionIsOff(final int run) throws IOException {
        try (final Store store = Store.open(root)) {
            store.compressor().quietNanos = 1L;
            store.create(ALL.withCompressed(true), false);
            fill(store, new Random(SEED + run));
            store.compressor().wake();
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.setCompressed(false);
                w.commit();
            }
            change(store, PartitionAction.DECOMPRESS, DAY1, DAY2);
        }
        assertThat(Files.readAllLines(root.resolve("all").resolve(TableFiles.TXN)))
                .noneMatch(l -> l.startsWith("@packed="));
    }

    /// Files made for a partition before compression was turned off are not taken after it.
    @Test
    void aPartitionPreparedBeforeCompressionWasOffIsNotTaken() throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED));
            assertThat(adopt(store)).isFalse();
            assertThat(formats(store)).containsExactly("native", "native", "native");
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.setCompressed(true);
                w.commit();
            }
            assertThat(adopt(store)).isTrue();
            assertThat(formats(store)).containsExactly("compressed", "native", "native");
            assertThat(allRows(store)).isEqualTo(before);
        }
    }

    /// A transaction file the thread cannot write leaves the table as it was, and taking commits.
    @Test
    void aSwapThatCannotBeWrittenLeavesTheTableTakingCommits() throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(ALL.withCompressed(true), false);
            final List<String> before = fill(store, new Random(SEED));
            // a folder that is not empty where the new file is written: every write of it fails
            final Path blocked = root.resolve("all").resolve(TableFiles.TXN + ".tmp");
            Files.createDirectories(blocked.resolve("full"));
            assertThatThrownBy(() -> adopt(store)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("DirectoryNotEmptyException");
            Files.delete(blocked.resolve("full"));
            Files.delete(blocked);
            assertThat(formats(store)).containsExactly("native", "native", "native");
            assertThat(allRows(store)).isEqualTo(before);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                row(w, new Random(SEED), 1, DAY3 + Retention.DAY_MICROS - 1L);
                w.commit();
            }
            assertThat(adopt(store)).isTrue();
            assertThat(allRows(store)).hasSize(before.size() + 1);
        }
        try (final Store store = Store.open(root)) {
            assertThat(formats(store)).containsExactly("compressed", "native", "native");
            assertThat(allRows(store)).hasSize(3 * PER_DAY + 1);
        }
    }

    /// The plain files of a partition are deleted before the thread compresses the one after the next, so a pass over
    /// a large table needs room for a partition or two, not for the whole table twice.
    @Test
    void aPassDeletesThePlainFilesAsItGoes() throws InterruptedException {
        try (final Store store = Store.open(root)) {
            store.create(ALL.withCompressed(true), false);
            final int days = 8;
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                for (int day = 0; day < days; day++) {
                    row(w, new Random(SEED), day, DAY1 + day * Retention.DAY_MICROS);
                }
                w.commit();
            }
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicInteger swaps = new AtomicInteger();
            store.beforeTxnReplace = () -> {
                // in the compressor, before each swap: a folder a partition, the one prepared and the new one, so the
                // plain files of every partition swapped before are gone
                swaps.incrementAndGet();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (partitionFolders() > days + 2) {
                    if (System.nanoTime() - deadline > 0L) {
                        failure.compareAndSet(null, new AssertionError("plain files kept [swap=" + swaps + ']'));
                        return;
                    }
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
                }
            };
            store.compressor().quietNanos = 1L;
            final String[] formats = new String[days];
            Arrays.fill(formats, "compressed");
            formats[days - 1] = "native";
            await(store, formats);
            assertThat(failure.get()).isNull();
            assertThat(swaps.get()).isEqualTo(days - 1);
        }
    }

    /// A table dropped while the thread is at work on it is no failure of the thread.
    @Test
    void aTableDroppedDuringAPassIsNoFailure() throws InterruptedException {
        final AtomicInteger failures = new AtomicInteger();
        final Handler handler = new Handler() {
            @Override
            public void close() {
            }

            @Override
            public void flush() {
            }

            @Override
            public void publish(final LogRecord record) {
                // this test's table alone, as other tests may log beside it
                if (record.getThrown() != null && String.valueOf(record.getThrown()).contains("dropped_midway")) {
                    failures.incrementAndGet();
                }
            }
        };
        final Logger logger = Logger.getLogger(Applier.class.getName());
        logger.addHandler(handler);
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("dropped_midway", ALL.columns(), TS, PartitionBy.DAY, List.of(), 0L)
                    .withCompressed(true), false);
            try (final TableWriter w = store.writer("dropped_midway", WAIT_MILLIS)) {
                for (int i = 0; i < 12 * PER_DAY; i++) {
                    row(w, new Random(SEED + i), i, DAY1 + i / PER_DAY * Retention.DAY_MICROS + i);
                }
                w.commit();
            }
            final AtomicBoolean asked = new AtomicBoolean();
            final Thread dropper = Thread.ofPlatform().name("compress-test-dropper")
                    .unstarted(() -> store.dropTable("dropped_midway", WAIT_MILLIS));
            // in the thread's first swap, which holds the writer the drop waits for
            store.beforeTxnReplace = () -> {
                if (Thread.currentThread().getName().startsWith("cdb-compressor") && asked.compareAndSet(false, true)) {
                    dropper.start();
                }
            };
            store.compressor().quietNanos = 1L;
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RUN_SECONDS);
            while (store.def("dropped_midway") != null) {
                assertThat(System.nanoTime() - deadline).isNegative();
                store.compressor().wake();
                TimeUnit.MILLISECONDS.sleep(5L);
            }
            dropper.join(TimeUnit.SECONDS.toMillis(RUN_SECONDS));
            // a table filled after the drop is compressed: the pass the drop fell into has ended
            store.create(ALL.withCompressed(true), false);
            fill(store, new Random(SEED));
            await(store, "compressed", "compressed", "native");
        } finally {
            logger.removeHandler(handler);
        }
        assertThat(failures.get()).isZero();
    }

    /// Writers and readers run beside the compressor, rows arriving late in the partitions it works on: every read
    /// sees whole commits, none is lost, and once the writers rest every closed partition is compressed.
    @Test
    void writersAndReadersRunBesideTheCompressor() throws InterruptedException {
        try (final Store store = Store.open(root)) {
            store.compressor().quietNanos = TimeUnit.MILLISECONDS.toNanos(1L);
            store.create(ALL.withCompressed(true), false);
            fill(store, new Random(SEED));
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicBoolean stop = new AtomicBoolean();
            final CountDownLatch done = new CountDownLatch(2);
            final int commits = 150;
            Thread.ofPlatform().name("compress-test-writer").start(() -> {
                final Random random = new Random(SEED + 2);
                try {
                    for (int i = 0; i < commits; i++) {
                        try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                            // two rows a commit, one in each closed day
                            row(w, random, i, DAY1 + random.nextInt(80_000) * 1_000_000L);
                            row(w, random, i, DAY2 + random.nextInt(80_000) * 1_000_000L);
                            w.commit();
                        }
                        store.compressor().wake();
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    stop.set(true);
                    done.countDown();
                }
            });
            Thread.ofPlatform().name("compress-test-reader").start(() -> {
                try {
                    long last = 0L;
                    while (!stop.get()) {
                        final List<String> read = allRows(store);
                        if (read.size() < last || read.size() % 2 != 0) {
                            throw new AssertionError("rows lost or half a commit [rows=" + read.size() + ", last="
                                    + last + ']');
                        }
                        last = read.size();
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            });
            assertThat(done.await(RUN_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get()).as("seed=" + SEED).isNull();
            assertThat(allRows(store)).hasSize(3 * PER_DAY + 2 * commits);
            await(store, "compressed", "compressed", "native");
            assertThat(allRows(store)).hasSize(3 * PER_DAY + 2 * commits);
        }
    }

    // what the store's thread does with the first partition, here on the test's; whether the table took it
    private boolean adopt(final Store store) throws IOException {
        final Path prepared = Files.createDirectory(root.resolve("prepared"));
        final TableState state = StreamSupport.stream(store.states().spliterator(), false)
                .filter(s -> s.current().def().name().equals("all")).findFirst().orElseThrow();
        final TableState.Snapshot held = state.acquire();
        try (final DefaultWriter w = store.writerUnlessDropped("all", WAIT_MILLIS)) {
            final Version v = held.partitions().getFirst();
            ColumnPacker.compress(prepared, held.def(), v);
            return w.adoptCompressed(v, prepared);
        } finally {
            state.release(held);
            StoreFiles.deleteFolder(prepared);
        }
    }

    // the version folders of the table on disk
    private long partitionFolders() {
        try (final DirectoryStream<Path> folders = Files.newDirectoryStream(root.resolve("all"), "2026-*")) {
            long count = 0L;
            for (final Path _ : folders) {
                count++;
            }
            return count;
        } catch (final IOException e) {
            throw new AssertionError("cannot list the table [root=" + root + ']', e);
        }
    }

    // waits, with a bound, until the partitions of the table have these formats
    private static void await(final Store store, final String... formats) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RUN_SECONDS);
        while (!formats(store).equals(List.of(formats))) {
            assertThat(System.nanoTime() - deadline).as("formats=%s", formats(store)).isNegative();
            store.compressor().wake();
            TimeUnit.MILLISECONDS.sleep(5L);
        }
    }

    private static long change(final Store store, final PartitionAction action, final long... days) {
        try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
            return w.changePartitionMembership(action, days);
        }
    }

    private static List<String> formats(final Store store) {
        return store.partitionListing("all").partitions().stream().map(PartitionInfo::format).toList();
    }

    private static long bytes(final Store store) {
        return store.partitionListing("all").partitions().stream().mapToLong(PartitionInfo::diskBytes).sum();
    }

    private static List<String> allRows(final Store store) {
        try (final TableReader r = store.reader("all")) {
            return rows(r);
        }
    }

    private static List<String> fill(final Store store, final Random random) {
        return fill(store, "all", random);
    }

    // PER_DAY rows a day over DAY1..DAY3, committed; every row of the table, in read order
    private static List<String> fill(final Store store, final String table, final Random random) {
        try (final TableWriter w = store.writer(table, WAIT_MILLIS)) {
            for (final long day : new long[] {DAY1, DAY2, DAY3}) {
                for (int i = 0; i < PER_DAY; i++) {
                    row(w, random, i, day + i * 1_000_000L);
                }
            }
            w.commit();
        }
        try (final TableReader r = store.reader(table)) {
            return rows(r);
        }
    }

    // one row, a NULL in each column now and then
    private static void row(final TableWriter w, final Random random, final int i, final long ts) {
        w.newRow(ts);
        if (random.nextInt(9) != 0) {
            w.putText(0, "sym-" + random.nextInt(40));
        }
        if (random.nextInt(9) != 0) {
            w.putLong(L, random.nextInt(500) == 0 ? Long.MAX_VALUE : i * 5L);
        }
        if (random.nextInt(9) != 0) {
            w.putDouble(D, i < 4_096 ? random.nextInt(20_000) / 100.0 : random.nextGaussian());
        }
        w.putBoolean(3, random.nextBoolean());
        if (random.nextInt(9) != 0) {
            w.putText(4, "v" + random.nextInt(1_000));
        }
        if (random.nextInt(9) != 0) {
            w.putText(5, "{\"k\":" + random.nextInt(100) + '}');
        }
        w.endRow();
    }

    private List<Path> files(final String name) {
        return walk(p -> p.getFileName().toString().equals(name));
    }

    private List<Path> folders() {
        return walk(p -> Files.isDirectory(p) && p.getFileName().toString().startsWith("2026-"));
    }

    private List<Path> walk(final Predicate<Path> kept) {
        try (final Stream<Path> files = Files.walk(root)) {
            return files.filter(kept).toList();
        } catch (final IOException e) {
            throw new AssertionError("cannot list the store [root=" + root + ']', e);
        }
    }

    private static void copy(final Path from, final Path to) {
        try (final Stream<Path> files = Files.walk(from)) {
            for (final Path file : files.toList()) {
                final Path target = to.resolve(from.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(file, target);
                }
            }
        } catch (final IOException e) {
            throw new AssertionError("cannot copy the table [from=" + from + ']', e);
        }
    }
}
