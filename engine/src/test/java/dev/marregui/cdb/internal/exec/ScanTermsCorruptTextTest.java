package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A VARCHAR column whose end offsets are corrupt at one row, scanned with a term that keeps no row of that row's
/// chunk: the query is refused in every order of its terms, serial and parallel, as the text term checks the chunk's
/// offsets even once no row is left to compare. The same table uncorrupted answers every one of those queries. A filter
/// that the scan decides refuses a damaged text or SYMBOL key among the rows the scan's terms left it, and no other.
class ScanTermsCorruptTextTest {

    // three frames; the corrupt row sits in the second, past the chunks a frame runs before it first re-orders
    private static final int ROWS = 2 * Frames.FRAME_ROWS + 5_000;
    private static final int BAD = Frames.FRAME_ROWS + 40 * Page.CAPACITY + 7;
    private static final long START_MICROS = 1_793_491_200_000_000L;
    // no other writer exists in this test: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // keeps the last row alone: no row of the corrupt row's chunk
    private static final String LAST = "l >= " + (ROWS - 1);
    private static final String TEXT = "v = 'ok'";

    @TempDir
    static Path root;

    private static Store store;
    private static QueryPool pool;

    @BeforeAll
    static void writeTables() throws IOException {
        final Store written = Store.open(root);
        try {
            write(written, "good");
            write(written, "bad");
            write(written, "badkey");
        } finally {
            written.close();
        }
        // the text of row BAD ends before it starts
        corrupt(root.resolve("bad"), "v.i", (long) BAD * Long.BYTES,
                ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(0, 1L));
        // the key of row BAD is past the dictionary's two values
        corrupt(root.resolve("badkey"), "s.d", (long) BAD * Integer.BYTES,
                ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 1_000_000));
        store = Store.open(root);
        pool = QueryPool.of(3);
    }

    @AfterAll
    static void closeAll() {
        try {
            if (pool != null) {
                pool.close();
            }
        } finally {
            if (store != null) {
                store.close();
            }
        }
    }

    /// A term of the scan drops the damaged row and keeps later rows of its chunk, so that the filter never sees the
    /// damage: the query answers.
    @Test
    void answersWhenAScanTermDropsTheRow() {
        final String after = "l > " + (BAD + 10) + " AND ";
        for (final String table : List.of("bad", "badkey")) {
            for (final String filter : List.of("l + 0 = " + (BAD + 20), "s LIKE 'la%'")) {
                assertThat(rows("*", table, after + filter)).as("%s: %s", table, filter).isEqualTo(1);
            }
        }
    }

    /// The text term written last, the term that keeps nothing first: refused serial and parallel.
    @Test
    void refusedWithTheTextTermLast() {
        assertRefusedEverywhere(LAST + " AND " + TEXT);
    }

    /// The text term written first, so the cursor learns to run it last: refused serial and parallel.
    @Test
    void refusedWithTheTextTermFirst() {
        assertRefusedEverywhere(TEXT + " AND " + LAST);
    }

    /// Three terms in every order, the always-true one in each place: refused serial and parallel.
    @Test
    void refusedInEveryOrderOfThreeTerms() {
        final String all = "l >= 0";
        for (final List<String> order : List.of(
                List.of(LAST, TEXT, all),
                List.of(LAST, all, TEXT),
                List.of(TEXT, LAST, all),
                List.of(TEXT, all, LAST),
                List.of(all, LAST, TEXT),
                List.of(all, TEXT, LAST))) {
            assertRefusedEverywhere(String.join(" AND ", order));
        }
    }

    /// A filter that the scan decides on its own columns drops the row with the damaged text or key: refused as when
    /// every column was read first.
    @Test
    void refusedWhenTheFilterDropsTheRow() {
        for (final String where : List.of("l < 0 OR l = " + (ROWS - 1), "l + 0 = " + (ROWS - 1), "s LIKE 'la%'")) {
            assertThat(rows("*", "good", where)).as(where).isEqualTo(1);
            for (final String table : List.of("bad", "badkey")) {
                assertThatThrownBy(() -> rows("*", table, where)).as("%s: %s", table, where)
                        .isInstanceOf(CdbException.class);
            }
        }
        // a key that only the filter reads
        assertThatThrownBy(() -> rows("l", "badkey", "s LIKE 'la%'")).isInstanceOf(CdbException.class);
    }

    private static void assertRefusedEverywhere(final String where) {
        final Plan good = ParallelRows.plan(store, "SELECT l FROM good WHERE " + where, START_MICROS);
        final Plan bad = ParallelRows.plan(store, "SELECT l FROM bad WHERE " + where, START_MICROS);
        assertThat(ParallelRows.drain(SerialPlans.open(good, store, START_MICROS)).rows())
                .as("serial, uncorrupted: %s", where).isEqualTo(1);
        assertThat(ParallelRows.drain(Executor.open(good, store, START_MICROS, new QueryContext(null, pool))).rows())
                .as("parallel, uncorrupted: %s", where).isEqualTo(1);
        assertThatThrownBy(() -> ParallelRows.drain(SerialPlans.open(bad, store, START_MICROS)))
                .as("serial: %s", where).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> ParallelRows.drain(
                Executor.open(bad, store, START_MICROS, new QueryContext(null, pool))))
                .as("parallel: %s", where).isInstanceOf(CdbException.class);
    }

    // writes over a place in the table's one file of that name
    private static void corrupt(final Path table, final String name, final long at, final ByteBuffer bytes)
            throws IOException {
        final List<Path> found;
        try (final Stream<Path> files = Files.walk(table)) {
            found = files.filter(p -> p.getFileName().toString().equals(name)).toList();
        }
        assertThat(found).as("the files %s of %s", name, table).hasSize(1);
        try (final FileChannel channel = FileChannel.open(found.getFirst(), StandardOpenOption.WRITE)) {
            assertThat(channel.size()).isGreaterThanOrEqualTo(at + bytes.remaining());
            channel.write(bytes, at);
        }
    }

    // how many rows the workers answer
    private static long rows(final String columns, final String table, final String where) {
        final Plan plan = ParallelRows.plan(store, "SELECT " + columns + " FROM " + table + " WHERE " + where,
                START_MICROS);
        return ParallelRows.drain(Executor.open(plan, store, START_MICROS, new QueryContext(null, pool))).rows();
    }

    private static void write(final Store target, final String table) {
        target.create(new TableDef(table, List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("l", CdbType.LONG),
                new ColumnDef("v", CdbType.VARCHAR),
                new ColumnDef("s", CdbType.SYMBOL)), 0, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = target.writer(table, WAIT_MILLIS)) {
            for (int r = 0; r < ROWS; r++) {
                writer.newRow(START_MICROS + r);
                writer.putLong(1, r);
                writer.putText(2, "ok");
                writer.putText(3, r == ROWS - 1 ? "last" : "x");
                writer.endRow();
            }
            writer.commit();
        }
    }
}
