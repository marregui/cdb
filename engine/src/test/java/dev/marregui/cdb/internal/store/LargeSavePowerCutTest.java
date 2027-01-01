package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.Eventually.await;
import static dev.marregui.cdb.internal.store.PowerCuts.answered;
import static dev.marregui.cdb.internal.store.PowerCuts.delete;
import static dev.marregui.cdb.internal.store.PowerCuts.difference;
import static dev.marregui.cdb.internal.store.PowerCuts.fingerprint;
import static dev.marregui.cdb.internal.store.PowerCuts.mix;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// A power cut at any operation of a large save, one whose files are many, while a day of the table expires or the
/// store closes. Every image opens to the rows the answered commits left, or those of the commit under way too, by a
/// model that computes them from the rows written and the TTL alone: an expired day is there whole or not at all. The
/// opened store then takes a row that a reopen keeps.
///
/// Each test runs its save under a [DiskModel] and checks the strict image of every cut and, at every third, a seeded
/// mix of what was not forced. It sets [StoreFiles#recorder], a static: safe because cdb's tests run no two classes at
/// once in one JVM.
class LargeSavePowerCutTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    // the rows from which a commit is written as a checkpoint, lowered so the large ones here are
    private static final int DIRECT_ROWS = 40;
    private static final String[] KEYS = {"a", "b", "c"};
    // every wait here is for a step of milliseconds: one this long is a hang
    private static final long LATCH_SECONDS = 30L;
    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("k", CdbType.SYMBOL),
            new ColumnDef("x", CdbType.LONG),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 3, PartitionBy.DAY, List.of(), 2L * Retention.DAY_MICROS);
    private static final long SECOND_MICROS = 1_000_000L;
    private static final long SEED = Long.getLong("cdb.powercut.seed", System.nanoTime());
    private static final int STRIDE = 3;
    // no writer is held across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    // the operations recorded by each answer
    private final List<Integer> answeredAt = new ArrayList<>();
    // the rows the model holds after each answer, sorted
    private final List<Map<String, List<String>>> answers = new ArrayList<>();
    private final Model rows = new Model();

    @TempDir
    Path dir;

    private HeldDisk disk;
    private Path root;

    /// The store closes with large commits in its log that nothing applied: the close writes their rows, lets the days
    /// they make expire go, and checkpoints.
    @Test
    void aCloseThatAppliesTheLargeCommits() throws IOException {
        final int from;
        try (final Store store = open(root)) {
            create(store);
            commit(store, 0, 3, 3);
            final TableState state = state(store);
            assertEventually(() -> state.checkpointed().txn() == 1L, "the first days are checkpointed");
            store.applierPaused = true;
            commit(store, 3, 2, 6);
            commit(store, 2, 3, 6);
            assertThat(state.current().txn()).as("nothing applied before the close").isEqualTo(1L);
            from = disk.model.operations();
        }
        assertAllCheckpointed();
        cuts(from);
    }

    /// The store closes while the checkpointer forces the files of a large commit: the close waits for the folder at
    /// hand, forces the others and checkpoints.
    @Test
    void aCloseWhileTheFilesAreForced() throws Exception {
        final int from;
        final Store store = open(root);
        try {
            create(store);
            store.aheadForces = 0;
            // the newest day is forced first, so the others are left to the close
            disk.hold("2026-11-03");
            commit(store, 0, 3, 6);
            disk.awaitHeld();
            from = disk.model.operations();
            closeAside(store);
        } finally {
            disk.release();
            store.close();
        }
        assertAllCheckpointed();
        cuts(from);
    }

    /// One commit of many rows, written as a checkpoint, makes the two oldest days expire.
    @Test
    void aDayExpiresInTheLargeCommit() throws IOException {
        final int from;
        try (final Store store = open(root)) {
            create(store);
            store.directRows = DIRECT_ROWS;
            commit(store, 0, 3, 3);
            final TableState state = state(store);
            assertEventually(() -> state.checkpointed().txn() == 1L, "the first days are checkpointed");
            from = disk.model.operations();
            commit(store, 3, 2, DIRECT_ROWS / 2);
            assertThat(state.checkpointed().txn()).as("the large commit is a checkpoint").isEqualTo(2L);
            assertThat(rows.days()).isEqualTo(3);
            assertThat(read(store)).isEqualTo(answers.getLast());
        }
        cuts(from);
    }

    /// A commit makes the oldest day expire while the checkpointer forces that day's files, those of a large commit
    /// before it: the day's folder stays until the force lets go, and no image reads a part of it.
    @Test
    void aDayExpiresWhileItsFilesAreForced() throws Exception {
        final int from;
        try (final Store store = open(root)) {
            create(store);
            store.aheadForces = 0;
            from = disk.model.operations();
            disk.hold("2026-11-01");
            commit(store, 0, 3, 6);
            final TableState state = state(store);
            try {
                disk.awaitHeld();
                assertThat(state.checkpointed().txn()).as("the first commit's files still being forced").isZero();
                commit(store, 3, 1, 6);
                assertThat(rows.days()).as("days 2 to 4").isEqualTo(3);
                assertThat(read(store)).isEqualTo(answers.getLast());
            } finally {
                disk.release();
            }
            assertEventually(() -> state.checkpointed().txn() == 2L, "both commits are checkpointed");
        }
        cuts(from);
    }

    /// The model of an empty root, recording from here.
    @BeforeEach
    void start() throws IOException {
        System.out.println("LargeSavePowerCutTest seed=" + SEED);
        root = dir.resolve("store");
        Files.createDirectories(root);
        disk = new HeldDisk(root);
        StoreFiles.recorder = disk;
    }

    /// The recorder is gone before the next test.
    @AfterEach
    void stop() {
        disk.release();
        StoreFiles.recorder = null;
    }

    // every applied commit is due for a checkpoint
    private static Store open(final Path root) {
        final Store store = Store.open(root);
        store.checkpointRecords = 1;
        return store;
    }

    private static Map<String, List<String>> read(final Store store) {
        try (final TableReader reader = store.reader(M.name())) {
            return Model.state(rows(reader));
        }
    }

    private static TableState state(final Store store) {
        return store.states().iterator().next();
    }

    private static void write(final Store store, final List<Row> added) {
        try (final TableWriter writer = store.writer(M.name(), WAIT_MILLIS)) {
            for (final Row row : added) {
                writer.newRow(row.ts());
                writer.putText(0, row.key());
                writer.putLong(1, row.x());
                writer.putText(2, row.text());
                writer.endRow();
            }
            writer.commit();
        }
    }

    private void answer() {
        answeredAt.add(disk.model.operations());
        answers.add(rows.state());
    }

    // the close left nothing to the next open
    private void assertAllCheckpointed() {
        StoreFiles.recorder = null;
        try (final Store store = open(root)) {
            assertThat(state(store).wal.records()).as("records left in the log").isZero();
            assertThat(read(store)).isEqualTo(answers.getLast());
        }
    }

    private void check(final Path image, final int k, final String cut) {
        final int j = answered(answeredAt, k);
        final List<Map<String, List<String>>> allowed = answers.subList(j, Math.min(j + 2, answers.size()));
        final Map<String, List<String>> probed;
        try (final Store store = open(image)) {
            final Map<String, List<String>> found = read(store);
            if (!allowed.contains(found)) {
                fail("image reads no answered state" + cut + ": " + difference(found, allowed));
            }
            // at the first instant of the day after, so no day expires by it that had not
            final List<String> foundRows = found.get(M.name());
            final List<String> expected = new ArrayList<>(foundRows.subList(1, foundRows.size()));
            final Row probe = new Row(DAY1 + 4L * Retention.DAY_MICROS, -1L);
            write(store, List.of(probe));
            expected.add(probe.line());
            final Model left = new Model();
            left.addLines(expected);
            probed = left.state();
            assertThat(read(store)).as("image lost a row" + cut).isEqualTo(probed);
        }
        try (final Store store = open(image)) {
            assertThat(read(store)).as("reopened image lost a row" + cut).isEqualTo(probed);
        }
    }

    // closes the store on a thread of its own, the held force let go once the close waits for it
    private void closeAside(final Store store) throws InterruptedException {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread close = Thread.ofPlatform().name("LargeSavePowerCutTest-close").start(() -> {
            try {
                store.close();
            } catch (final Throwable e) {
                failure.set(e);
            }
        });
        try {
            // its first wait is for the checkpointer, told to stop before it
            assertEventually(() -> close.getState() == Thread.State.TIMED_WAITING, "the close waits for the force");
        } finally {
            disk.release();
            close.join(TimeUnit.SECONDS.toMillis(LATCH_SECONDS));
        }
        assertThat(close.isAlive()).as("the close still runs").isFalse();
        assertThat(failure.get()).isNull();
    }

    // one commit of `perDay` rows on each of `days` days from day `first` on
    private void commit(final Store store, final int first, final int days, final int perDay) {
        final List<Row> added = new ArrayList<>();
        for (int d = first; d < first + days; d++) {
            for (int i = 0; i < perDay; i++) {
                added.add(new Row(DAY1 + d * Retention.DAY_MICROS + (rows.written() + added.size()) * SECOND_MICROS,
                        rows.written() + added.size()));
            }
        }
        write(store, added);
        rows.add(added);
        answer();
    }

    private void create(final Store store) {
        store.create(M, false);
        answer();
    }

    // the images of every cut from operation `from` on
    private void cuts(final int from) throws IOException {
        StoreFiles.recorder = null;
        final int n = disk.model.operations();
        assertThat(n).as("operations of the save").isGreaterThan(from + STRIDE);
        final Set<String> verified = new HashSet<>();
        for (int k = from; k <= n; k++) {
            final DiskModel cut = disk.model.at(k);
            verify(verified, "strict", k, cut.strictImage(), SEED);
            if (k % STRIDE == 0) {
                final long seed = mix(SEED * 1_000_003L + k);
                verify(verified, "adversarial", k, cut.adversarialImage(seed), seed);
            }
        }
        System.out.println("LargeSavePowerCutTest operations=" + (n - from) + " images=" + verified.size());
    }

    // an image equal to one checked against the same answers is not checked again
    private void verify(final Set<String> verified, final String kind, final int k,
            final SortedMap<String, byte[]> image, final long seed) throws IOException {
        if (!verified.add(answered(answeredAt, k) + ":" + fingerprint(image))) {
            return;
        }
        final Path target = dir.resolve(kind + "-" + k);
        DiskModel.write(target, image);
        final String cut = " [kind=" + kind + ", k=" + k + ", op=" + disk.model.describe(k - 1) + ", seed=" + SEED
                + ", imageSeed=" + seed + ']';
        try {
            check(target, k, cut);
        } catch (final RuntimeException e) {
            throw new AssertionError("cannot open the image or commit to it" + cut, e);
        } finally {
            delete(target);
        }
    }

    /// A [DiskModel] that, once told to hold a day, stops the next force of one of its column files, before it is
    /// recorded, until released.
    private static final class HeldDisk extends ModelRecorder {

        // the day whose column files are held, none once one was; written by the test, read by the forcing threads
        private final AtomicReference<String> armed = new AtomicReference<>();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        HeldDisk(final Path root) {
            super(new DiskModel(root));
        }

        @Override
        public void forcing(final Path file) throws IOException {
            final String day = armed.get();
            if (day != null && file.getFileName().toString().endsWith(".d")
                    && file.getParent().getFileName().toString().startsWith(day) && armed.compareAndSet(day, null)) {
                entered.countDown();
                await(released, "the test lets the force go");
            }
            model.forcing(file);
        }

        void awaitHeld() {
            await(entered, "a force is held");
        }

        void hold(final String day) {
            armed.set(day);
        }

        void release() {
            released.countDown();
        }
    }

    /// The rows the table must hold: those written but the ones of a day that ended two days or more before the newest
    /// row of some commit.
    private static final class Model {

        private List<String> lines = new ArrayList<>();
        private int written;

        // the shape [PowerCuts#difference] reads: the table's definition, then its rows sorted
        static Map<String, List<String>> state(final List<String> lines) {
            final List<String> sorted = new ArrayList<>(lines);
            sorted.sort(null);
            sorted.addFirst(M.name());
            return Map.of(M.name(), sorted);
        }

        void add(final List<Row> added) {
            written += added.size();
            addLines(added.stream().map(Row::line).toList());
        }

        void addLines(final List<String> added) {
            lines.addAll(added);
            final long newest = lines.stream().mapToLong(Model::ts).max().orElseThrow();
            final List<String> kept = new ArrayList<>();
            for (final String line : lines) {
                final long dayEnd = (day(line) + 1L) * Retention.DAY_MICROS;
                if (newest - dayEnd < 2L * Retention.DAY_MICROS) {
                    kept.add(line);
                }
            }
            lines = kept;
        }

        long days() {
            return lines.stream().mapToLong(Model::day).distinct().count();
        }

        Map<String, List<String>> state() {
            return state(lines);
        }

        int written() {
            return written;
        }

        private static long day(final String line) {
            return Math.floorDiv(ts(line), Retention.DAY_MICROS);
        }

        private static long ts(final String line) {
            return Long.parseLong(line.substring(line.lastIndexOf('|') + 1));
        }
    }

    /// A row written: its other columns follow from `x`.
    private record Row(long ts, long x) {

        String key() {
            return KEYS[(int) Math.floorMod(x, (long) KEYS.length)];
        }

        // as [StoreRows] reads it
        String line() {
            return '"' + key() + "\"|" + x + "|\"" + text() + "\"|" + ts;
        }

        String text() {
            return "v" + x;
        }
    }
}
