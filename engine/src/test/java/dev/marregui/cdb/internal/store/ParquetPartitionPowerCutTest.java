package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.ParquetFormat;
import dev.marregui.cdb.internal.store.partition.ParquetFormats;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// A power cut at any point of a change to or from Parquet leaves a disk that opens to a state some change answered,
/// or the one in flight: every row either attached, or in a Parquet file that reads back whole, never both and never
/// neither. One seeded workload runs once under a [DiskModel]; every cut point is then opened on its strict image
/// and on an adversarial one, and must take a further detach to Parquet and attach that a reopen keeps.
class ParquetPartitionPowerCutTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final long DAY3 = DAY2 + Retention.DAY_MICROS;
    private static final long SEED = Long.getLong("cdb.powercut.seed", System.nanoTime());
    // the workload holds no writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("k", CdbType.SYMBOL),
            new ColumnDef("l", CdbType.LONG),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("u", CdbType.UUID),
            new ColumnDef("a", CdbType.LONG_ARRAY),
            new ColumnDef("b", CdbType.BINARY)), 3, PartitionBy.DAY, List.of(), 0L);
    // ANSWERED.get(j): the state once answer j returned, 0 the empty store; ANSWERED_AT.get(j): operations by then;
    // ANSWERED_PARQUET.get(j): the Parquet partitions the table had then
    private static final List<String> ANSWERED = new ArrayList<>();
    private static final List<Integer> ANSWERED_AT = new ArrayList<>();
    private static final List<Integer> ANSWERED_PARQUET = new ArrayList<>();

    @TempDir
    static Path dir;

    private static DiskModel model;

    @BeforeAll
    static void runTheWorkload() throws IOException {
        System.out.println("ParquetPartitionPowerCutTest seed=" + SEED + " (replay with -Dcdb.powercut.seed)");
        final Path root = Files.createDirectories(dir.resolve("store"));
        model = new DiskModel(root);
        ANSWERED.add("");
        ANSWERED_AT.add(0);
        ANSWERED_PARQUET.add(0);
        final Random random = new Random(SEED);
        StoreFiles.recorder = model;
        try (Store store = Store.open(root)) {
            store.create(M, false);
            answer(store);
            try (TableWriter w = store.writer(M.name(), WAIT_MILLIS)) {
                for (final long day : new long[] {DAY1, DAY2, DAY3}) {
                    for (int i = 0; i < 4; i++) {
                        row(w, random, day + random.nextLong(Retention.DAY_MICROS));
                    }
                }
                w.commit();
                answer(store);
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1, DAY2});
                answer(store);
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
                answer(store);
                w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY3});
                answer(store);
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY3});
                answer(store);
                w.changePartitionMembership(PartitionAction.DROP_DETACHED, new long[] {DAY2});
                answer(store);
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY3});
                answer(store);
            }
        } finally {
            StoreFiles.recorder = null;
        }
        System.out.println("ParquetPartitionPowerCutTest operations=" + model.operations() + " answers="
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

    /// The workload went through Parquet: some answer has two Parquet partitions, and the last has none.
    @Test
    void theWorkloadKeptPartitionsInParquet() {
        assertThat(ANSWERED_PARQUET).contains(2);
        assertThat(ANSWERED_PARQUET.getLast()).isZero();
    }

    private static void verify(final Set<String> verified, final String kind, final int k,
            final SortedMap<String, byte[]> image) throws IOException {
        final Path target = dir.resolve(kind + "-" + k);
        DiskModel.write(target, image);
        try {
            final String opened;
            try (Store store = Store.open(target)) {
                opened = state(store);
                final int j = answered(k);
                final List<String> allowed = j + 1 < ANSWERED.size()
                        ? List.of(ANSWERED.get(j), ANSWERED.get(j + 1)) : List.of(ANSWERED.get(j));
                assertThat(allowed).as(kind + " image at k=" + k + " op=" + model.describe(Math.max(0, k - 1))
                        + " seed=" + SEED).contains(opened);
                if (!verified.add(opened) || store.def(M.name()) == null) {
                    return;
                }
                // the image takes a further change, which a reopen keeps
                try (TableWriter w = store.writer(M.name(), WAIT_MILLIS)) {
                    final List<PartitionInfo> partitions = store.partitionListing(M.name()).partitions();
                    final long[] attached = partitions.stream().filter(p -> !p.detached())
                            .mapToLong(p -> Retention.floor(p.minTimestampMicros(), PartitionBy.DAY)).toArray();
                    final long[] detached = partitions.stream().filter(PartitionInfo::detached)
                            .mapToLong(p -> Retention.floor(p.minTimestampMicros(), PartitionBy.DAY)).toArray();
                    w.changePartitionMembership(PartitionAction.ATTACH, detached);
                    w.changePartitionMembership(PartitionAction.DETACH_PARQUET, attached);
                }
            }
            final String changed;
            try (Store store = Store.open(target)) {
                changed = state(store);
            }
            try (Store store = Store.open(target)) {
                assertThat(state(store)).as(kind + " reopen at k=" + k).isEqualTo(changed);
            }
        } finally {
            delete(target);
        }
    }

    // the last answer given by operation k
    private static int answered(final int k) {
        int j = 0;
        while (j + 1 < ANSWERED_AT.size() && ANSWERED_AT.get(j + 1) <= k) {
            j++;
        }
        return j;
    }

    private static void answer(final Store store) {
        ANSWERED_AT.add(model.operations());
        ANSWERED.add(state(store));
        try (TableReader reader = store.backupReader(M.name())) {
            ANSWERED_PARQUET.add(reader.parquetPartitions().size());
        }
    }

    // the table's partitions by start and format, its attached rows sorted, and each Parquet file's rows read back
    private static String state(final Store store) {
        if (store.def(M.name()) == null) {
            return "";
        }
        final StringBuilder out = new StringBuilder();
        try (TableReader reader = store.backupReader(M.name())) {
            final List<String> attached = new ArrayList<>(rows(reader));
            for (final PartitionReader p : reader.detachedPartitions()) {
                out.append("detached=").append(p.lowerBound()).append(' ');
            }
            for (final ParquetPartition p : reader.parquetPartitions()) {
                out.append("parquet=").append(p.lowerBoundMicros()).append(' ');
                attached.addAll(parquetRows(reader.def(), p));
            }
            attached.sort(null);
            out.append('\n').append(String.join("\n", attached));
        }
        return out.toString();
    }

    // every row of a Parquet partition, read through the codec as the store reads it to attach
    private static List<String> parquetRows(final TableDef def, final ParquetPartition p) {
        final List<String> out = new ArrayList<>();
        try (ParquetFormat.Rows rows = ParquetFormats.installed().open(p.file(), def, p.lowerBoundMicros(), p.rows(),
                p.minTimestamp(), p.maxTimestamp(), ParquetPartition.Origin.CDB)) {
            while (rows.next()) {
                out.add("p:" + rows.textValue(0) + '|' + rows.longValue(1) + '|' + rows.textValue(2) + '|'
                        + rows.longValue(3) + '|' + rows.uuidHigh(4) + '|' + rows.uuidLow(4) + '|'
                        + Arrays.toString(rows.arrayValue(5)) + '|' + Arrays.toString(rows.arrayValue(6)));
            }
        } catch (final IOException e) {
            throw new AssertionError("cannot read Parquet partition [file=" + p.file() + ']', e);
        }
        return out;
    }

    private static void row(final TableWriter w, final Random random, final long ts) {
        w.newRow(ts);
        w.putText(0, "k" + random.nextInt(3));
        w.putLong(1, random.nextLong());
        w.putText(2, random.nextBoolean() ? null : "v" + random.nextInt());
        UuidSamples.put(w, 4, UuidSamples.next(random));
        ArraySamples.put(w, 5, ArraySamples.next(random, CdbType.LONG_ARRAY));
        ArraySamples.put(w, 6, ArraySamples.next(random, CdbType.BINARY));
        w.endRow();
    }

    private static void delete(final Path target) throws IOException {
        try (Stream<Path> paths = Files.walk(target)) {
            for (final Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
