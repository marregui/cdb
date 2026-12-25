package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An array column whose files are damaged: an end that is no whole number of elements after its start, one past the
/// file, and one before its start are each refused by the column and the row, on every path that reads the values.
class CorruptArrayTest {

    private static final TableDef DEF = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("a", CdbType.LONG_ARRAY)), 0, PartitionBy.DAY, List.of(), 0L);

    @TempDir
    private Path dir;

    /// The files undamaged, the end of a NULL the complement of its end: the arrays the damaged ones start from.
    @Test
    void intactOffsetsRead() throws IOException {
        final Version version = open(8L, ~8L, 24L);
        try {
            final Vector arrays = Vector.of(CdbType.LONG_ARRAY, 3);
            version.read(1, 0L, 3, arrays, 0);
            assertThat(ArraySamples.at(arrays, 0)).isEqualTo("[1]");
            assertThat(ArraySamples.at(arrays, 1)).isNull();
            assertThat(ArraySamples.at(arrays, 2)).isEqualTo("[2, 3]");
        } finally {
            version.unmap();
        }
    }

    /// 12 bytes are no whole number of elements.
    @Test
    void aPartOfAnElementIsRefused() throws IOException {
        assertRefused(8L, 20L, 24L);
    }

    /// An end after the last byte of the file, in a row before the last.
    @Test
    void anEndPastTheFileIsRefused() throws IOException {
        assertRefused(8L, 32L, 24L);
    }

    /// A last end after the last byte of the file: the partition does not open.
    @Test
    void aLastEndPastTheFileIsRefusedAtOpen() {
        assertThatThrownBy(() -> open(8L, 16L, 40L)).isInstanceOf(CdbException.class)
                .hasMessageContaining("refuse partition file shorter than its rows").hasMessageContaining("a.d");
    }

    /// An end before the array's start.
    @Test
    void anEndBeforeItsStartIsRefused() throws IOException {
        assertRefused(16L, 8L, 24L);
    }

    private void assertRefused(final long... ends) throws IOException {
        final Version version = open(ends);
        try {
            final Vector arrays = Vector.of(CdbType.LONG_ARRAY, 3);
            refused(() -> version.read(1, 0L, 3, arrays, 0));
            refused(() -> version.fetch(1, new long[]{1L}, 0, 1, arrays, 0));
            refused(() -> version.copyEnds(1, 0L, 3, new byte[3 * Long.BYTES], 0, 0L));
        } finally {
            version.unmap();
        }
    }

    // a partition of one row per end, the array column's data the longs 1, 2 and 3
    private Version open(final long... ends) throws IOException {
        final Path folder = Files.createDirectories(dir.resolve("p"));
        final long[] times = new long[ends.length];
        for (int i = 0; i < times.length; i++) {
            times[i] = 1_700_000_000_000_000L + i;
        }
        Files.write(folder.resolve("ts.d"), littleEndian(times));
        Files.write(folder.resolve("a.i"), littleEndian(ends));
        Files.write(folder.resolve("a.d"), littleEndian(1L, 2L, 3L));
        return Version.open(folder, DEF, ends.length,
                List.of(SymbolTable.open(folder.resolve("ts.sym")), SymbolTable.open(folder.resolve("a.sym"))));
    }

    private static byte[] littleEndian(final long... values) {
        final ByteBuffer bytes = ByteBuffer.allocate(values.length * Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (final long value : values) {
            bytes.putLong(value);
        }
        return bytes.array();
    }

    private static void refused(final ThrowableAssert.ThrowingCallable read) {
        assertThatThrownBy(read).isInstanceOf(CdbException.class)
                .hasMessageContaining("refuse corrupt array offsets").hasMessageContaining("column=1, row=1");
    }
}
