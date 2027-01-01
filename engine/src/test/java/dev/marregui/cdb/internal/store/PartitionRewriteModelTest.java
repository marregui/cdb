package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/// Every commit to a store that always rewrites (`appendInPlace` off) reads as a model of the commit's rules: the
/// committed rows and the new, in written order, sorted by timestamp, stable, then with dedup keys every row a later
/// row of its timestamp and keys replaces dropped. Seeded commits over two partitions cover each column type as a key
/// and as a value, NULLs, empty and non-ASCII text, a text over a MiB, more than a chunk of committed rows at one
/// timestamp of which some are replaced, and columns added after a partition was written.
class PartitionRewriteModelTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final int COMMITS = 40;
    private static final int CUT_COMMITS = 60;
    // a hundred times what the commit takes on a laptop, half of what it took row by row
    private static final Duration ONE_TIMESTAMP_BOUND = Duration.ofSeconds(10L);
    private static final TableDef TIMES = new TableDef("m", List.of(new ColumnDef("ts", CdbType.TIMESTAMP)), 0,
            PartitionBy.DAY, List.of(), 0L);
    // the commit of more committed rows at one timestamp than a rewrite reads at a time, and the one that replaces some
    private static final int GROUP_AT = 5;
    private static final int GROUP_REPLACED_AT = 25;
    private static final int GROUP = 1_500;
    private static final long GROUP_TS = DAY1 + 7_000L;
    // the commit of a text longer than a rewrite's buffer, and the one that adds the late columns, to DAY1 alone
    private static final int HUGE_AT = 10;
    private static final int HUGE_CHARS = 1_500_000;
    private static final int ADD_AT = 15;
    // no other writer exists in this test: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    private static final List<ColumnDef> COLUMNS = List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("k", CdbType.LONG),
            new ColumnDef("t", CdbType.VARCHAR),
            new ColumnDef("sym", CdbType.SYMBOL),
            new ColumnDef("x", CdbType.DOUBLE),
            new ColumnDef("flag", CdbType.BOOLEAN),
            new ColumnDef("j", CdbType.JSON),
            new ColumnDef("note", CdbType.VARCHAR),
            new ColumnDef("u", CdbType.UUID),
            new ColumnDef("a", CdbType.DOUBLE_ARRAY),
            new ColumnDef("bin", CdbType.BINARY));
    private static final List<ColumnDef> LATE = List.of(
            new ColumnDef("lateL", CdbType.LONG),
            new ColumnDef("lateV", CdbType.VARCHAR),
            new ColumnDef("lateS", CdbType.SYMBOL),
            new ColumnDef("lateB", CdbType.BOOLEAN),
            new ColumnDef("lateD", CdbType.DOUBLE),
            new ColumnDef("lateJ", CdbType.JSON),
            new ColumnDef("lateU", CdbType.UUID),
            new ColumnDef("lateA", CdbType.LONG_ARRAY),
            new ColumnDef("lateBin", CdbType.BINARY));
    private static final String[] TEXTS = {"a", "b", "é", "", null, "ünï-€"};
    private static final String[] SYMBOLS = {"s0", "s1", "s2", null};
    private static final Double[] DOUBLES = {0.5, -1.0, 2.25, null};
    private static final String[] JSONS = {"{\"a\":1}", "[1,2]", null};

    /// [#COMMITS] seeded commits read as the model after each one and after a reopen. Replay with
    /// `-Dcdb.rewrite.seed=<seed>` on the test JVM.
    @ParameterizedTest
    @EnumSource(Keys.class)
    void everyRewriteReadsAsTheModel(final Keys keys, @TempDir final Path root) {
        final long seed = Long.getLong("cdb.rewrite.seed", System.nanoTime());
        System.out.println("everyRewriteReadsAsTheModel keys=" + keys + " seed=" + seed);
        final Random random = new Random(seed);
        final Model model = new Model(keys);
        try (final Store store = Store.open(root)) {
            store.appendInPlace = false;
            // every commit a checkpoint on this thread, its own rewrite
            store.directRows = 0;
            store.create(new TableDef("m", COLUMNS, 0, PartitionBy.DAY, keys.columns, 0L), false);
            for (int commit = 0; commit < COMMITS; commit++) {
                try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                    if (commit == ADD_AT) {
                        for (final ColumnDef late : LATE) {
                            w.addColumn(late);
                            model.add(late.type());
                        }
                    }
                    final List<Object[]> batch = batch(random, commit, model.types.size());
                    for (final Object[] row : batch) {
                        write(w, model.types, row);
                    }
                    w.commit();
                    model.commit(batch);
                }
                assertThat(read(store)).as("seed=%d commit=%d", seed, commit).isEqualTo(model.lines());
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).as("seed=%d reopened", seed).isEqualTo(model.lines());
        }
    }

    /// Seeded commits, most rows a little late, some hours late, to a store that cuts partitions into parts of few
    /// rows: the table reads as the model after each, the parts of a partition stay in time order with no timestamp in
    /// two, a listing has one line per partition, and a reader held across commits keeps its rows; through reopens, a
    /// column rename, compression and a detach and attach. Replay with `-Dcdb.rewrite.seed=<seed>`.
    @ParameterizedTest
    @EnumSource(Keys.class)
    void everyCutPartitionReadsAsTheModel(final Keys keys, @TempDir final Path root) {
        final long seed = Long.getLong("cdb.rewrite.seed", System.nanoTime());
        System.out.println("everyCutPartitionReadsAsTheModel keys=" + keys + " seed=" + seed);
        final Random random = new Random(seed);
        final Model model = new Model(keys);
        final long[] days = {DAY1, DAY2};
        int mostParts = 0;
        Store store = cutting(root, random);
        // a reader of the table as it was some commits ago, and the rows it had then
        TableReader held = null;
        List<String> heldLines = List.of();
        try {
            store.create(new TableDef("m", COLUMNS, 0, PartitionBy.DAY, keys.columns, 0L), false);
            for (int commit = 0; commit < CUT_COMMITS; commit++) {
                try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                    if (commit == ADD_AT) {
                        for (final ColumnDef late : LATE) {
                            w.addColumn(late);
                            model.add(late.type());
                        }
                    }
                    // the rows of a commit of the other test, moved to times that rise with the commits
                    final List<Object[]> batch = batch(random, HUGE_AT + 1 + commit, model.types.size());
                    for (final Object[] row : batch) {
                        final int at = random.nextInt(12) == 0 ? random.nextInt(commit + 1) : commit;
                        row[0] = days[at * 2 / CUT_COMMITS] + (at * 10L + random.nextInt(14)) * 1_000L;
                        write(w, model.types, row);
                    }
                    w.commit();
                    model.commit(batch);
                }
                final String as = "seed=" + seed + " commit=" + commit;
                mostParts = Math.max(mostParts, checkParts(store, as));
                assertThat(read(store)).as(as).isEqualTo(model.lines());
                if (held != null && random.nextInt(4) == 0) {
                    assertThat(rows(held)).as(as + " held reader").isEqualTo(heldLines);
                    held.close();
                    held = null;
                }
                if (held == null) {
                    held = store.reader("m");
                    heldLines = rows(held);
                }
                switch (random.nextInt(12)) {
                    case 0 -> {
                        held.close();
                        held = null;
                        store.close();
                        store = cutting(root, random);
                    }
                    case 1 -> change(store, PartitionAction.COMPRESS);
                    case 2 -> change(store, PartitionAction.DECOMPRESS);
                    case 3 -> {
                        change(store, PartitionAction.DETACH);
                        change(store, PartitionAction.ATTACH);
                    }
                    case 4 -> {
                        // shares the parts' files under another name, and back
                        rename(store, "note", "noted");
                        rename(store, "noted", "note");
                    }
                    default -> {
                        continue;
                    }
                }
                checkParts(store, as + " changed");
                assertThat(read(store)).as(as + " changed").isEqualTo(model.lines());
            }
        } finally {
            if (held != null) {
                held.close();
            }
            store.close();
        }
        assertThat(mostParts).as("seed=%d most parts of a partition", seed).isGreaterThan(3);
    }

    /// A day without its middle takes it newest first, a commit a row: the rows gather in parts of a piece, not in one
    /// part each, and read back in order.
    @Test
    void aGapFilledNewestFirstKeepsFewParts(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.partLimits = new LateTail.Limits(8, 2);
            store.directRows = 0;
            store.create(TIMES, false);
            commitTimes(store, LongStream.concat(LongStream.range(0L, 40L), LongStream.range(440L, 480L)));
            for (long row = 439L; row >= 40L; row--) {
                commitTimes(store, LongStream.of(row));
            }
            assertTimes(store, 480);
            // 480 rows, a piece of 8, each part at least half of one
            assertThat(checkParts(store, "gap")).isLessThanOrEqualTo(120);
        }
    }

    /// Commits of more rows than a piece, each with one row before the day's first: those rows gather in the first
    /// part, not in one part per commit, and read back in order.
    @Test
    void rowsBeforeTheFirstPartInLargeCommitsKeepFewParts(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.partLimits = new LateTail.Limits(8, 2);
            store.directRows = 0;
            store.create(TIMES, false);
            commitTimes(store, LongStream.range(40L, 60L));
            for (long commit = 1L; commit <= 40L; commit++) {
                final long live = 40L + 20L * commit;
                commitTimes(store, LongStream.concat(LongStream.of(40L - commit), LongStream.range(live, live + 20L)));
            }
            assertTimes(store, 860);
            // the 40 early rows in pieces of 8, each part at least half of one, and the live rows after them
            assertThat(checkParts(store, "early rows")).isLessThanOrEqualTo(12);
        }
    }

    /// One commit far larger than the day it falls in, its first row late, is cut by the size of the day it makes.
    @Test
    void aLargeCommitWithALateRowMakesPartsOfTheNewDaysSize(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.partLimits = new LateTail.Limits(8, 2);
            store.directRows = 0;
            store.create(TIMES, false);
            commitTimes(store, LongStream.range(0L, 10L).filter(row -> row != 8L));
            commitTimes(store, LongStream.concat(LongStream.of(8L), LongStream.range(10L, 10_000L)));
            assertTimes(store, 10_000);
            // 64 pieces of 156 rows
            assertThat(checkParts(store, "large commit")).isBetween(32, 65);
        }
    }

    /// Most rows of a day at one timestamp, half of them replaced by one commit: the end of the timestamp is found in
    /// few steps. A walk of it row by row took 23 s where this takes a tenth of one.
    @Test
    void aCommitThatReplacesManyRowsOfOneTimestampIsQuick(@TempDir final Path root) {
        final int ids = 200_000;
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(new TableDef("m", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("n", CdbType.LONG)), 0, PartitionBy.DAY, List.of("ts", "n"), 0L), false);
            for (final int step : new int[] {1, 2}) {
                assertTimeoutPreemptively(ONE_TIMESTAMP_BOUND, () -> {
                    try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                        for (int id = 0; id < ids; id += step) {
                            w.newRow(DAY1);
                            w.putLong(1, id);
                            w.endRow();
                        }
                        w.commit();
                    }
                });
            }
            try (final TableReader r = store.reader("m")) {
                assertThat(r.rowCount()).isEqualTo(ids);
            }
        }
    }

    private static void commitTimes(final Store store, final LongStream rows) {
        try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
            rows.forEach(row -> {
                w.newRow(DAY1 + row * 1_000L);
                w.endRow();
            });
            w.commit();
        }
    }

    private static void assertTimes(final Store store, final int count) {
        try (final TableReader r = store.reader("m")) {
            assertThat(StoreRows.timestamps(r)).containsExactlyElementsOf(
                    LongStream.range(0L, count).map(row -> DAY1 + row * 1_000L).boxed().toList());
        }
    }

    // a store whose partitions are cut into pieces of 8 rows, its commits logged or direct
    private static Store cutting(final Path root, final Random random) {
        final Store store = Store.open(root);
        store.partLimits = new LateTail.Limits(8, 2);
        store.directRows = random.nextBoolean() ? 0 : Integer.MAX_VALUE;
        return store;
    }

    private static void change(final Store store, final PartitionAction action) {
        try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
            w.changePartitionMembership(action, new long[] {DAY1});
        }
    }

    private static void rename(final Store store, final String from, final String to) {
        try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
            w.renameColumn(from, to);
            w.commit();
        }
    }

    // the most parts of one partition
    private static int checkParts(final Store store, final String as) {
        int most = 0;
        try (final TableReader r = store.reader("m")) {
            final List<PartitionReader> parts = r.partitions();
            int end;
            for (int i = 0; i < parts.size(); i = end) {
                end = PartitionReader.partsEnd(parts, i);
                most = Math.max(most, end - i);
                for (int part = i + 1; part < end; part++) {
                    assertThat(parts.get(part).minTimestamp()).as(as)
                            .isGreaterThan(parts.get(part - 1).maxTimestamp());
                }
            }
            assertThat(store.partitions("m")).as(as).hasSize(PartitionReader.countPartitions(parts));
        }
        return most;
    }

    // the rows of one commit, of width columns
    private static List<Object[]> batch(final Random random, final int commit, final int width) {
        final List<Object[]> rows = new ArrayList<>();
        if (commit == GROUP_AT || commit == GROUP_REPLACED_AT) {
            for (int i = 0; i < GROUP; i++) {
                // every key set tells the group's rows apart; the second commit repeats some of their keys
                if (commit == GROUP_AT || i % 97 == 0 || (i >= 1_023 && i <= 1_025) || i == GROUP - 1) {
                    final Object[] row = new Object[width];
                    row[0] = GROUP_TS;
                    row[1] = 1_000L + i;
                    row[2] = "g" + i;
                    row[3] = "g" + i;
                    row[4] = (double) i;
                    row[5] = i % 2 == 0;
                    row[7] = (commit == GROUP_AT ? "first-" : "replaced-") + i;
                    // neither half alone tells the group's rows apart
                    row[8] = new UUID(i / 40, i % 40);
                    row[9] = new double[] {i, commit};
                    late(random, row);
                    rows.add(row);
                }
            }
        }
        final int n = 1 + random.nextInt(60);
        for (int i = 0; i < n; i++) {
            final Object[] row = new Object[width];
            final long day = commit == ADD_AT || random.nextInt(10) < 7 ? DAY1 : DAY2;
            row[0] = day + random.nextInt(40) * 1_000L;
            row[1] = random.nextInt(10) == 0 ? null : (long) random.nextInt(6);
            row[2] = TEXTS[random.nextInt(TEXTS.length)];
            row[3] = SYMBOLS[random.nextInt(SYMBOLS.length)];
            row[4] = DOUBLES[random.nextInt(DOUBLES.length)];
            row[5] = flag(random);
            row[6] = JSONS[random.nextInt(JSONS.length)];
            row[7] = commit == HUGE_AT && i == 0 ? "N".repeat(HUGE_CHARS) + 'é' : note(random);
            row[8] = uuid(random);
            row[9] = ArraySamples.next(random, CdbType.DOUBLE_ARRAY);
            row[10] = ArraySamples.next(random, CdbType.BINARY);
            late(random, row);
            rows.add(row);
        }
        return rows;
    }

    // the late columns' values of row, when it has them
    private static void late(final Random random, final Object[] row) {
        if (row.length == COLUMNS.size()) {
            return;
        }
        final int c = COLUMNS.size();
        row[c] = random.nextInt(4) == 0 ? null : random.nextLong();
        row[c + 1] = random.nextInt(4) == 0 ? null : note(random);
        row[c + 2] = SYMBOLS[random.nextInt(SYMBOLS.length)];
        row[c + 3] = flag(random);
        row[c + 4] = DOUBLES[random.nextInt(DOUBLES.length)];
        row[c + 5] = JSONS[random.nextInt(JSONS.length)];
        row[c + 6] = uuid(random);
        row[c + 7] = ArraySamples.next(random, CdbType.LONG_ARRAY);
        row[c + 8] = ArraySamples.next(random, CdbType.BINARY);
    }

    private static Boolean flag(final Random random) {
        return random.nextInt(4) == 0 ? null : random.nextBoolean();
    }

    private static String note(final Random random) {
        if (random.nextInt(10) == 0) {
            return null;
        }
        final String chars = "abcé€";
        final StringBuilder note = new StringBuilder();
        final int length = random.nextInt(200);
        for (int i = 0; i < length; i++) {
            note.append(chars.charAt(random.nextInt(chars.length())));
        }
        return note.toString();
    }

    // one of a few, so that keys repeat
    private static UUID uuid(final Random random) {
        final int i = random.nextInt(UuidSamples.SORTED.size() + 1);
        return i == UuidSamples.SORTED.size() ? null : UuidSamples.SORTED.get(i);
    }

    // a null value is left unset: NULL, as the model reads it
    private static void write(final TableWriter w, final List<CdbType> types, final Object[] row) {
        w.newRow((Long) row[0]);
        for (int c = 1; c < row.length; c++) {
            if (row[c] == null) {
                continue;
            }
            switch (types.get(c)) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> w.putLong(c, (Long) row[c]);
                case DOUBLE -> w.putDouble(c, (Double) row[c]);
                case BOOLEAN -> w.putBoolean(c, (Boolean) row[c]);
                case SYMBOL, VARCHAR, JSON -> w.putText(c, (String) row[c]);
                case UUID -> UuidSamples.put(w, c, (UUID) row[c]);
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.put(w, c, row[c]);
            }
        }
        w.endRow();
    }

    private static List<String> read(final Store store) {
        try (final TableReader r = store.reader("m")) {
            return rows(r);
        }
    }

    /// The dedup keys of the table: none, a LONG and a VARCHAR, a SYMBOL, a DOUBLE and a BOOLEAN, or a UUID, each with
    /// the timestamp.
    enum Keys {

        NONE(List.of()),
        LONG_AND_TEXT(List.of("ts", "k", "t")),
        SYMBOL_DOUBLE_AND_BOOLEAN(List.of("ts", "sym", "x", "flag")),
        UUID(List.of("ts", "u"));

        final List<String> columns;

        Keys(final List<String> columns) {
            this.columns = columns;
        }
    }

    /// The table's rows by the commit's rules alone, kept as values; [#lines] formats them as [StoreRows] does.
    private static final class Model {

        final List<CdbType> types = new ArrayList<>();
        private final int[] keys;
        private List<Object[]> rows = new ArrayList<>();

        Model(final Keys keys) {
            for (final ColumnDef column : COLUMNS) {
                types.add(column.type());
            }
            this.keys = keys.columns.stream()
                    .mapToInt(name -> COLUMNS.stream().map(ColumnDef::name).toList().indexOf(name))
                    .toArray();
        }

        // a column added: the committed rows read NULL there
        void add(final CdbType type) {
            types.add(type);
            final List<Object[]> widened = new ArrayList<>(rows.size());
            for (final Object[] row : rows) {
                widened.add(Arrays.copyOf(row, types.size()));
            }
            rows = widened;
        }

        void commit(final List<Object[]> batch) {
            final List<Object[]> all = new ArrayList<>(rows);
            for (final Object[] row : batch) {
                all.add(row.clone());
            }
            // List.sort is stable: the committed rows, then the new in written order, on each timestamp
            all.sort(Comparator.comparingLong(row -> (Long) row[0]));
            rows = keys.length == 0 ? all : dropReplaced(all);
        }

        // each row a later row of its timestamp and keys replaces, dropped
        private List<Object[]> dropReplaced(final List<Object[]> sorted) {
            final boolean[] dropped = new boolean[sorted.size()];
            int groupEnd = sorted.size();
            while (groupEnd > 0) {
                final long ts = (Long) sorted.get(groupEnd - 1)[0];
                final Set<List<Object>> seen = new HashSet<>();
                int i = groupEnd - 1;
                for (; i >= 0 && (Long) sorted.get(i)[0] == ts; i--) {
                    final Object[] row = sorted.get(i);
                    final Object[] key = new Object[keys.length];
                    for (int k = 0; k < keys.length; k++) {
                        key[k] = row[keys[k]];
                    }
                    dropped[i] = !seen.add(Arrays.asList(key));
                }
                groupEnd = i + 1;
            }
            final List<Object[]> kept = new ArrayList<>();
            for (int i = 0; i < sorted.size(); i++) {
                if (!dropped[i]) {
                    kept.add(sorted.get(i));
                }
            }
            return kept;
        }

        List<String> lines() {
            final List<String> lines = new ArrayList<>(rows.size());
            for (final Object[] row : rows) {
                final StringBuilder line = new StringBuilder();
                for (int c = 0; c < row.length; c++) {
                    if (c > 0) {
                        line.append('|');
                    }
                    final Object value = row[c];
                    if (value == null) {
                        line.append("null");
                    } else if (value instanceof final String text) {
                        line.append('"').append(text).append('"');
                    } else if (types.get(c).isArray() || types.get(c) == CdbType.BINARY) {
                        line.append(ArraySamples.text(value));
                    } else {
                        line.append(value);
                    }
                }
                lines.add(line.toString());
            }
            return lines;
        }
    }
}
