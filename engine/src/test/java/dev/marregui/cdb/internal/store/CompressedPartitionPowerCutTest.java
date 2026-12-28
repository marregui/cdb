package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.SortedMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.PowerCuts.answered;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// A power cut at any point of a change that compresses partitions, writes into a compressed one, changes its columns
/// or makes it plain leaves a disk that opens to a state some change answered, or the one in flight, formats
/// included. One seeded workload runs once under a [DiskModel]; every cut point is then opened on its
/// strict image and on an adversarial one, and must take a further change that a reopen keeps.
class CompressedPartitionPowerCutTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final long DAY3 = DAY2 + Retention.DAY_MICROS;
    private static final long SEED = Long.getLong("cdb.powercut.seed", System.nanoTime());
    // the workload holds no writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // rows a day: enough that a packed file, whose header takes 80 bytes, is worth its place
    private static final int PER_DAY = 60;
    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("k", CdbType.SYMBOL),
            new ColumnDef("l", CdbType.LONG),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 4, PartitionBy.DAY, List.of(), 0L);
    // ANSWERED.get(j): the state once answer j returned, 0 the empty store; ANSWERED_AT.get(j): operations by then
    private static final List<String> ANSWERED = new ArrayList<>();
    private static final List<Integer> ANSWERED_AT = new ArrayList<>();

    @TempDir
    static Path dir;

    private static DiskModel model;

    @BeforeAll
    static void runTheWorkload() throws IOException {
        System.out.println("CompressedPartitionPowerCutTest seed=" + SEED + " (replay with -Dcdb.powercut.seed)");
        final Path root = Files.createDirectories(dir.resolve("store"));
        model = new DiskModel(root);
        ANSWERED.add("");
        ANSWERED_AT.add(0);
        final Random random = new Random(SEED);
        StoreFiles.recorder = model;
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            answer(store);
            try (final DefaultWriter w = store.writerUnlessDropped(M.name(), WAIT_MILLIS)) {
                for (final long day : new long[] {DAY1, DAY2, DAY3}) {
                    for (int i = 0; i < PER_DAY; i++) {
                        row(w, random, day + i * 1_000_000L);
                    }
                }
                w.commit();
                answer(store);
                w.changePartitionMembership(PartitionAction.COMPRESS, new long[] {DAY1, DAY2});
                answer(store);
                row(w, random, DAY1 + 10L);
                w.commit();
                answer(store);
                w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY2});
                answer(store);
                w.changePartitionMembership(PartitionAction.DECOMPRESS, new long[] {DAY2});
                answer(store);
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY2});
                answer(store);
                w.changePartitionMembership(PartitionAction.COMPRESS, new long[] {DAY1});
                answer(store);
                w.renameColumn("d", "double");
                w.commit();
                answer(store);
            }
        } finally {
            StoreFiles.recorder = null;
        }
        System.out.println("CompressedPartitionPowerCutTest operations=" + model.operations() + " answers="
                + ANSWERED.size());
    }

    /// The durable state after every operation opens to the last answered change or the one in flight.
    @Test
    void everyStrictImageReadsAnAnsweredChange() throws IOException {
        final Set<String> verified = new HashSet<>();
        for (int k = 0; k <= model.operations(); k++) {
            verify(verified, "strict", k, model.at(k).strictImage());
        }
    }

    /// The same on adversarial images: at every operation, one seeded mix of what was not forced.
    @Test
    void everyAdversarialImageReadsAnAnsweredChange() throws IOException {
        final Set<String> verified = new HashSet<>();
        for (int k = 0; k <= model.operations(); k++) {
            verify(verified, "adversarial", k, model.at(k).adversarialImage(SEED * 31L + k));
        }
    }

    /// The workload had two compressed partitions at once, one of them detached later, and ends with one.
    @Test
    void theWorkloadCompressedPartitions() {
        assertThat(ANSWERED).anyMatch(s -> s.startsWith("[compressed, compressed, native]"));
        assertThat(ANSWERED).anyMatch(s -> s.startsWith("[native, compressed detached, native]"));
        assertThat(ANSWERED.getLast()).startsWith("[compressed, native, native]");
    }

    private static void verify(final Set<String> verified, final String kind, final int k,
            final SortedMap<String, byte[]> image) throws IOException {
        final Path target = dir.resolve(kind + "-" + k);
        DiskModel.write(target, image);
        try {
            try (final Store store = Store.open(target)) {
                final String opened = state(store);
                final int j = answered(ANSWERED_AT, k);
                final List<String> allowed = j + 1 < ANSWERED.size()
                        ? List.of(ANSWERED.get(j), ANSWERED.get(j + 1)) : List.of(ANSWERED.get(j));
                assertThat(allowed).as(kind + " image at k=" + k + " op=" + model.describe(Math.max(0, k - 1))
                        + " seed=" + SEED).contains(opened);
                if (!verified.add(opened) || store.def(M.name()) == null) {
                    return;
                }
                // the image takes a further change, which a reopen keeps
                try (final TableWriter w = store.writer(M.name(), WAIT_MILLIS)) {
                    w.changePartitionMembership(PartitionAction.COMPRESS, new long[] {DAY1, DAY2, DAY3});
                }
            }
            final String changed;
            try (final Store store = Store.open(target)) {
                changed = state(store);
                assertThat(changed).doesNotContain("native");
            }
            try (final Store store = Store.open(target)) {
                assertThat(state(store)).as(kind + " reopen at k=" + k).isEqualTo(changed);
            }
        } finally {
            delete(target);
        }
    }

    private static void answer(final Store store) {
        ANSWERED_AT.add(model.operations());
        ANSWERED.add(state(store));
    }

    // the table's partitions by format, then its attached and its detached rows
    private static String state(final Store store) {
        if (store.def(M.name()) == null) {
            return "";
        }
        final List<String> formats = store.partitionListing(M.name()).partitions().stream()
                .map(p -> p.format() + (p.detached() ? " detached" : "")).toList();
        final StringBuilder out = new StringBuilder(formats.toString());
        try (final TableReader reader = store.backupReader(M.name())) {
            out.append(reader.def().columns().get(2).name()).append('\n').append(String.join("\n", rows(reader)));
            for (final PartitionReader p : reader.detachedPartitions()) {
                out.append("\ndetached\n").append(String.join("\n", rows(reader.def(), p)));
            }
        }
        return out.toString();
    }

    private static void row(final TableWriter w, final Random random, final long ts) {
        w.newRow(ts);
        w.putText(0, "k" + random.nextInt(3));
        w.putLong(1, random.nextInt(200));
        w.putDouble(2, random.nextInt(200) / 10.0);
        w.putText(3, random.nextBoolean() ? null : "v" + random.nextInt());
        w.endRow();
    }

    private static void delete(final Path target) throws IOException {
        try (final Stream<Path> paths = Files.walk(target)) {
            for (final Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
