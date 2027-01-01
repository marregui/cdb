package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a commit asks the disk for covers what it then writes. The same seeded commits go to two stores: the first
/// takes each one with room to spare, and its column files before and after say how many bytes the commit wrote; the
/// second is given one byte less, and must refuse. So the rules that price a commit agree with those that write it.
class PartRulesTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final int COMMITS = 45;
    // the commits that add a fixed and a text column, which the parts written before them lack
    private static final int ADD_LONG_AT = 15;
    private static final int ADD_TEXT_AT = 30;
    // no other writer exists in this test: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    private static final List<ColumnDef> COLUMNS = List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("k", CdbType.LONG),
            new ColumnDef("note", CdbType.VARCHAR),
            new ColumnDef("sym", CdbType.SYMBOL));

    /// Commits of rows mostly in order, some late, some before a day's first row, over days of parts of few rows, with
    /// columns added on the way, with and without dedup keys. Replay with `-Dcdb.rewrite.seed=<seed>`.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCommitIsRefusedWithAByteLessThanItWrites(final boolean keyed, @TempDir final Path root) throws IOException {
        final long seed = Long.getLong("cdb.rewrite.seed", System.nanoTime());
        System.out.println("aCommitIsRefusedWithAByteLessThanItWrites keyed=" + keyed + " seed=" + seed);
        final Random random = new Random(seed);
        final TableDef def = new TableDef("m", COLUMNS, 0, PartitionBy.DAY, keyed ? List.of("ts", "k") : List.of(), 0L);
        final Path measured = root.resolve("measured");
        try (final Store roomy = cutting(measured, def); final Store tight = cutting(root.resolve("tight"), def)) {
            int columns = COLUMNS.size();
            for (int commit = 0; commit < COMMITS; commit++) {
                final String as = "seed=" + seed + " commit=" + commit;
                final ColumnDef added = switch (commit) {
                    case ADD_LONG_AT -> new ColumnDef("lateL", CdbType.LONG);
                    case ADD_TEXT_AT -> new ColumnDef("lateV", CdbType.VARCHAR);
                    default -> null;
                };
                columns += added == null ? 0 : 1;
                final List<long[]> batch = batch(random, commit);
                final Map<Path, Long> before = sizes(measured.resolve("m"));
                commit(roomy, added, batch, columns);
                final long writtenBytes = growth(before, sizes(measured.resolve("m")));
                assertThat(writtenBytes).as(as).isPositive();

                final StorageBudget budget = tight.budget();
                final int width = columns;
                budget.usableBytes = () -> writtenBytes - 1L;
                assertThatThrownBy(() -> commit(tight, added, batch, width)).as(as).isInstanceOf(CdbException.class)
                        .hasMessageContaining("refuse write, the disk is nearly full");
                budget.usableBytes = () -> Long.MAX_VALUE;
                commit(tight, added, batch, columns);
            }
            try (final TableReader a = roomy.reader("m"); final TableReader b = tight.reader("m")) {
                assertThat(rows(b)).as("seed=%d", seed).isEqualTo(rows(a));
            }
        }
    }

    // a store that cuts partitions into pieces of 8 rows, writes each commit on its own thread and keeps no reserve
    private static Store cutting(final Path root, final TableDef def) {
        final Store store = Store.open(root);
        store.partLimits = new LateTail.Limits(8, 2);
        store.directRows = 0;
        store.budget().reserveBytes = 0L;
        store.create(def, false);
        return store;
    }

    // rows of (timestamp, key) at times that rise with the commits over two days, one commit in three with late rows
    private static List<long[]> batch(final Random random, final int commit) {
        final List<long[]> batch = new ArrayList<>();
        final int size = 1 + random.nextInt(12);
        final boolean late = random.nextInt(3) == 0;
        for (int i = 0; i < size; i++) {
            final int at = late && random.nextInt(3) == 0 ? random.nextInt(commit + 1) : commit;
            final long day = at * 2L / COMMITS;
            batch.add(new long[] {DAY1 + day * Retention.DAY_MICROS + at * 10L + random.nextInt(14),
                    random.nextInt(3)});
        }
        return batch;
    }

    private static void commit(final Store store, final ColumnDef added, final List<long[]> batch, final int columns) {
        try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
            if (added != null) {
                w.addColumn(added);
            }
            for (final long[] row : batch) {
                w.newRow(row[0]);
                w.putLong(1, row[1]);
                w.putText(2, "note-" + row[1]);
                w.putText(3, "s" + row[1]);
                if (columns > COLUMNS.size()) {
                    w.putLong(COLUMNS.size(), row[0]);
                }
                w.endRow();
            }
            w.commit();
        }
    }

    // the bytes of each column file of the table's partitions, by its path
    private static Map<Path, Long> sizes(final Path table) throws IOException {
        final Map<Path, Long> sizes = new HashMap<>();
        try (final Stream<Path> files = Files.walk(table, 2)) {
            for (final Path file : files.filter(f -> f.getNameCount() == table.getNameCount() + 2).toList()) {
                sizes.put(file, Files.size(file));
            }
        }
        return sizes;
    }

    private static long growth(final Map<Path, Long> before, final Map<Path, Long> after) {
        long bytes = 0L;
        for (final Map.Entry<Path, Long> file : after.entrySet()) {
            bytes += Math.max(0L, file.getValue() - before.getOrDefault(file.getKey(), 0L));
        }
        return bytes;
    }
}
