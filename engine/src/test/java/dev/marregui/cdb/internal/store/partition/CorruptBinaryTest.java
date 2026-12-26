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

/// A BINARY column whose end offsets are damaged: an end past the file and one before its start are each refused by the
/// column and the row, on every path that reads the values.
class CorruptBinaryTest {

    private static final TableDef DEF = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("b", CdbType.BINARY)), 0, PartitionBy.DAY, List.of(), 0L);

    @TempDir
    private Path dir;

    /// The files undamaged, the end of a NULL the complement of its end: the values the damaged ones start from.
    @Test
    void intactOffsetsRead() throws IOException {
        final Version version = open(1L, ~1L, 1L, 6L);
        try {
            final Vector values = Vector.of(CdbType.BINARY, 4);
            version.read(1, 0L, 4, values, 0);
            assertThat(ArraySamples.at(values, 0)).isEqualTo("\\x00");
            assertThat(ArraySamples.at(values, 1)).isNull();
            assertThat(ArraySamples.at(values, 2)).isEqualTo("\\x");
            assertThat(ArraySamples.at(values, 3)).isEqualTo("\\xff80c3287f");
        } finally {
            version.unmap();
        }
    }

    /// An end after the last byte of the file, in a row before the last.
    @Test
    void anEndPastTheFileIsRefused() throws IOException {
        assertRefused(1L, 7L, 6L);
    }

    /// A last end after the last byte of the file: the partition does not open.
    @Test
    void aLastEndPastTheFileIsRefusedAtOpen() {
        assertThatThrownBy(() -> open(1L, 2L, 7L)).isInstanceOf(CdbException.class)
                .hasMessageContaining("refuse partition file shorter than its rows").hasMessageContaining("b.d");
    }

    /// An end before the value's start.
    @Test
    void anEndBeforeItsStartIsRefused() throws IOException {
        assertRefused(4L, 3L, 6L);
    }

    private void assertRefused(final long... ends) throws IOException {
        final Version version = open(ends);
        try {
            final Vector values = Vector.of(CdbType.BINARY, 3);
            refused(() -> version.read(1, 0L, 3, values, 0));
            refused(() -> version.fetch(1, new long[]{1L}, 0, 1, values, 0));
            refused(() -> version.copyEnds(1, 0L, 3, new byte[3 * Long.BYTES], 0, 0L));
        } finally {
            version.unmap();
        }
    }

    // a partition of one row per end, the BINARY column's data six bytes that are no UTF-8
    private Version open(final long... ends) throws IOException {
        final Path folder = Files.createDirectories(dir.resolve("p"));
        final long[] times = new long[ends.length];
        for (int i = 0; i < times.length; i++) {
            times[i] = 1_700_000_000_000_000L + i;
        }
        Files.write(folder.resolve("ts.d"), littleEndian(times));
        Files.write(folder.resolve("b.i"), littleEndian(ends));
        Files.write(folder.resolve("b.d"), new byte[]{0, -1, -128, -61, 40, 127});
        return Version.open(folder, DEF, ends.length,
                List.of(SymbolTable.open(folder.resolve("ts.sym")), SymbolTable.open(folder.resolve("b.sym"))));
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
                .hasMessageContaining("refuse corrupt binary offsets").hasMessageContaining("column=1, row=1");
    }
}
