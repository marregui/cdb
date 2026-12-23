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
/// offsets even once no row is left to compare. The same table uncorrupted answers every one of those queries.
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
        } finally {
            written.close();
        }
        corrupt(root.resolve("bad"));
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

    private static void write(final Store target, final String table) {
        target.create(new TableDef(table, List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("l", CdbType.LONG),
                new ColumnDef("v", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = target.writer(table, WAIT_MILLIS)) {
            for (int r = 0; r < ROWS; r++) {
                writer.newRow(START_MICROS + r);
                writer.putLong(1, r);
                writer.putText(2, "ok");
                writer.endRow();
            }
            writer.commit();
        }
    }

    // row BAD of the table's one VARCHAR column ends before it starts
    private static void corrupt(final Path table) throws IOException {
        final List<Path> indexes;
        try (final Stream<Path> files = Files.walk(table)) {
            indexes = files.filter(p -> p.getFileName().toString().equals("v.i")).toList();
        }
        assertThat(indexes).as("the column's offset files").hasSize(1);
        final ByteBuffer end = ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(0, 1L);
        try (final FileChannel channel = FileChannel.open(indexes.getFirst(), StandardOpenOption.WRITE)) {
            channel.write(end, (long) BAD * Long.BYTES);
        }
    }
}
