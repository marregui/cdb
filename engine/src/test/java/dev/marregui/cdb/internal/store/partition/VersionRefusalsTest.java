package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A [Version] of one LONG column with files and columns added after it: what it answers of the columns without files,
/// and the reads it refuses, none of which leaves the version held.
class VersionRefusalsTest {

    private static final int ROWS = 4;
    private static final TableDef DEF = new TableDef("t", List.of(
            new ColumnDef("n", CdbType.LONG),
            new ColumnDef("s", CdbType.SYMBOL),
            new ColumnDef("u", CdbType.UUID),
            new ColumnDef("v", CdbType.VARCHAR)), -1, PartitionBy.NONE, List.of(), 0L);

    @TempDir
    Path dir;

    private Version version;

    @BeforeEach
    void open() throws IOException {
        final ByteBuffer file = ByteBuffer.allocate(ROWS * Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < ROWS; i++) {
            file.putLong(i);
        }
        Files.write(dir.resolve("n.d"), file.array());
        version = Version.open(dir, DEF, ROWS, Arrays.asList(null, null, null, null), 1, new Mappings());
    }

    /// A read that left the version held would keep its files mapped: `releaseIfIdle` refuses while one is.
    @AfterEach
    void unmap() {
        version.longs(0, 0L, ROWS, new long[ROWS]);
        assertThat(version.releaseIfIdle(System.nanoTime(), 0L)).as("released with no read in flight").isTrue();
        version.unmap();
    }

    /// A folder that is missing, and a first column whose file is, are refused by name.
    @Test
    void aMissingFolderOrFileIsRefused() throws IOException {
        final List<SymbolTable> none = Arrays.asList(null, null, null, null);
        assertThatThrownBy(() -> Version.open(dir.resolve("none"), DEF, ROWS, none)).isInstanceOf(CdbException.class)
                .hasMessageContaining("table=t, partition=none");
        final Path empty = Files.createDirectory(dir.resolve("empty"));
        assertThatThrownBy(() -> Version.open(empty, DEF, ROWS, none)).isInstanceOf(CdbException.class)
                .hasMessageContaining("n.d");
    }

    /// A column without files is NULL in every row: no filter keeps one, no text takes a byte, no row is damaged.
    @Test
    void aColumnWithoutFilesIsNull() {
        assertThat(version.mayHoldNull(1)).isTrue();
        assertThat(version.mayHoldNull(3)).isTrue();
        assertThat(version.refineUuid(2, 0L, ROWS, new int[ROWS], ROWS, 1L, 2L)).isZero();
        assertThat(version.textBytes(3, 0L, ROWS)).isZero();
        assertThat(version.textBytes(3, 0L, 0)).isZero();
        version.checkText(3, 0L, ROWS);
        version.checkRows(3, 0L, new int[] {1}, 1);
        final Vector uuids = Vector.of(CdbType.UUID, ROWS);
        version.read(2, 0L, ROWS, uuids, 0);
        assertThat(uuids.isNull(ROWS - 1)).isTrue();
    }

    /// A read as another type and a copy of files that are not there are refused, and the version closes after them.
    @Test
    void aReadOfAnotherTypeIsRefused() {
        assertThatThrownBy(() -> version.doubles(0, 0L, ROWS, new double[ROWS]))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("column=0, type=LONG, asked=DOUBLE");
        assertThatThrownBy(() -> version.keys(1, 0L, ROWS, new int[ROWS])).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("column=1");
        assertThatThrownBy(() -> version.uuids(0, 0L, ROWS, new long[2 * ROWS]))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("column=0, type=LONG, asked=UUID");
        final long[] read = new long[ROWS];
        version.longs(0, 0L, ROWS, read);
        assertThat(read).containsExactly(0L, 1L, 2L, 3L);
    }

    /// Nanoseconds are read as the microseconds' column is, and as no other type.
    @Test
    void nanosecondsAreReadAsATimestampAlone() throws IOException {
        final TableDef nanos = new TableDef("t", List.of(new ColumnDef("n", CdbType.TIMESTAMP_NS)), -1,
                PartitionBy.NONE, List.of(), 0L);
        final Version other = Version.open(dir, nanos, ROWS, Arrays.asList((SymbolTable) null), 1, new Mappings());
        try {
            final long[] read = new long[ROWS];
            other.longs(0, 0L, ROWS, read);
            assertThat(read).containsExactly(0L, 1L, 2L, 3L);
            assertThatThrownBy(() -> other.doubles(0, 0L, ROWS, new double[ROWS]))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("column=0, type=TIMESTAMP_NS, asked=DOUBLE");
        } finally {
            other.unmap();
        }
    }

    /// A column added to the table after the version was opened is NULL in every row of it.
    @Test
    void aColumnPastTheVersionsIsNull() {
        final int added = DEF.columns().size();
        assertThat(version.isPacked(added)).isFalse();
        assertThat(version.mayHoldNull(added)).isTrue();
        final long[] read = new long[ROWS];
        version.longs(added, 0L, ROWS, read);
        assertThat(read).containsOnly(Long.MIN_VALUE);
        version.checkText(added, 0L, ROWS);
        version.checkRows(added, 0L, new int[] {1}, 1);
    }

    /// A version of no rows holds no NULL.
    @Test
    void aVersionWithoutRowsHoldsNoNull() throws IOException {
        final Path folder = Files.createDirectory(dir.resolve("rowless"));
        Files.createFile(folder.resolve("n.d"));
        final Version rowless = Version.open(folder, DEF, 0L, Arrays.asList(null, null, null, null), 1,
                new Mappings());
        try {
            assertThat(rowless.mayHoldNull(1)).isFalse();
            assertThat(rowless.mayHoldNull(0)).isFalse();
        } finally {
            rowless.unmap();
        }
    }
}
