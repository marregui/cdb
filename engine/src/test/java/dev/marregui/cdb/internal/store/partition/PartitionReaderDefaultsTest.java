package dev.marregui.cdb.internal.store.partition;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a [PartitionReader] of the plain reads alone answers: the vector forms and the filters built on them, and a
/// refusal of the types it has no read for.
class PartitionReaderDefaultsTest {

    private static final int ROWS = 6;

    private final PartitionReader plain = new Plain();
    private final PartitionReader withUuids = new PlainWithUuids();

    /// A vector filled through the plain reads holds their values from the index asked for: LONG, DOUBLE,
    /// BOOLEAN, VARCHAR and UUID, one for each way a value is stored.
    @Test
    void readFillsAVectorThroughThePlainReads() {
        final Vector longs = Vector.of(CdbType.LONG, ROWS);
        plain.read(0, 1L, 3, longs, 2);
        assertThat(new long[] {longs.getLong(2), longs.getLong(3), longs.getLong(4)}).containsExactly(1L, 2L, 3L);
        final Vector doubles = Vector.of(CdbType.DOUBLE, ROWS);
        plain.read(0, 2L, 2, doubles, 1);
        assertThat(new double[] {doubles.getDouble(1), doubles.getDouble(2)}).containsExactly(2.5, 3.5);
        final Vector booleans = Vector.of(CdbType.BOOLEAN, ROWS);
        plain.read(0, 0L, 2, booleans, 0);
        assertThat(booleans.getBoolean(0)).isTrue();
        assertThat(booleans.getBoolean(1)).isFalse();
        final Vector texts = Vector.of(CdbType.VARCHAR, ROWS);
        plain.read(0, 4L, 1, texts, 5);
        assertThat(texts.textAt(5)).isEqualTo("v4");
        final Vector uuids = Vector.of(CdbType.UUID, ROWS);
        withUuids.read(0, 3L, 2, uuids, 0);
        assertThat(new long[] {uuids.uuidHigh(1), uuids.uuidLow(1)}).containsExactly(1L, 4L);
    }

    /// A UUID filter keeps the rows whose two halves are the constant's, among all rows of a chunk or some of them.
    @Test
    void refineUuidComparesBothHalves() {
        final int[] sel = new int[ROWS];
        assertThat(withUuids.refineUuid(0, 0L, ROWS, sel, ROWS, 1L, 4L)).isOne();
        assertThat(sel[0]).isEqualTo(4);
        assertThat(withUuids.refineUuid(0, 1L, 5, new int[] {0, 3, 4, 0, 0}, 3, 0L, 4L)).isZero();
        final int[] some = {0, 3, 4, 0, 0};
        assertThat(withUuids.refineUuid(0, 1L, 5, some, 3, 1L, 4L)).isOne();
        assertThat(some[0]).isEqualTo(3);
    }

    /// A text filter keeps no NULL: not for `=`, nor for `!=`, which keeps the other values.
    @Test
    void refineTextKeepsNoNull() {
        final PartitionReader texts = new Plain() {
            @Override
            public void texts(final int column, final long from, final int n, final String[] dst) {
                super.texts(column, from, n, dst);
                dst[1] = null;
            }
        };
        final int[] sel = new int[ROWS];
        assertThat(texts.refineText(0, 0L, ROWS, sel, ROWS, Compare.NE, "v3")).isEqualTo(4);
        assertThat(sel).startsWith(0, 2, 4, 5);
        assertThat(texts.refineText(0, 0L, ROWS, sel, ROWS, Compare.EQ, "v3")).isOne();
        assertThat(sel[0]).isEqualTo(3);
        assertThat(texts.refineText(0, 0L, ROWS, new int[] {1, 3, 0, 0, 0, 0}, 2, Compare.NE, "v3")).isZero();
    }

    /// Without more knowledge a column may hold NULL; arrays, BINARY, UUID columns and SYMBOL keys have no plain read.
    @Test
    void whatThePlainReadsLackIsRefused() {
        assertThat(plain.mayHoldNull(0)).isTrue();
        for (final CdbType type : new CdbType[] {CdbType.DOUBLE_ARRAY, CdbType.LONG_ARRAY, CdbType.BINARY}) {
            assertThatThrownBy(() -> plain.read(0, 0L, 1, Vector.of(type, 1), 0)).as("%s", type)
                    .isInstanceOf(UnsupportedOperationException.class);
        }
        assertThatThrownBy(() -> plain.symbolKeys(0, 0L, 1, new int[1]))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> plain.read(0, 0L, 1, Vector.of(CdbType.UUID, 1), 0))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    /// The bytes of texts are those of their UTF-8, none for a NULL.
    @Test
    void textBytesCountsNullAsNone() {
        final PartitionReader texts = new Plain() {
            @Override
            public void texts(final int column, final long from, final int n, final String[] dst) {
                super.texts(column, from, n, dst);
                dst[0] = null;
                dst[1] = "\u00e9";
            }
        };
        assertThat(texts.textBytes(0, 0L, 3)).isEqualTo(4L);
        assertThat(plain.textBytes(0, 0L, 3)).isEqualTo(6L);
    }

    /// Row `r` holds r, r + 0.5, whether r is even, and "v" and r.
    private static class Plain implements PartitionReader {

        @Override
        public long lowerBound() {
            return Long.MIN_VALUE;
        }

        @Override
        public long minTimestamp() {
            return 0L;
        }

        @Override
        public long maxTimestamp() {
            return ROWS - 1L;
        }

        @Override
        public long rowCount() {
            return ROWS;
        }

        @Override
        public void longs(final int column, final long from, final int n, final long[] dst) {
            for (int i = 0; i < n; i++) {
                dst[i] = from + i;
            }
        }

        @Override
        public void doubles(final int column, final long from, final int n, final double[] dst) {
            for (int i = 0; i < n; i++) {
                dst[i] = from + i + 0.5;
            }
        }

        @Override
        public void booleans(final int column, final long from, final int n, final byte[] dst) {
            for (int i = 0; i < n; i++) {
                dst[i] = (byte) ((from + i) % 2L == 0L ? 1 : 0);
            }
        }

        @Override
        public void texts(final int column, final long from, final int n, final String[] dst) {
            for (int i = 0; i < n; i++) {
                dst[i] = "v" + (from + i);
            }
        }
    }

    /// Row `r` holds the UUID of 1 and r too.
    private static final class PlainWithUuids extends Plain {

        @Override
        public void uuids(final int column, final long from, final int n, final long[] dst) {
            for (int i = 0; i < n; i++) {
                dst[2 * i] = 1L;
                dst[2 * i + 1] = from + i;
            }
        }
    }
}
