package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.internal.store.partition.PartitionReader;

/// A partition whose columns 1, 2 and 3 cannot be read from the rows `from[0]`, `from[1]` and `from[2]` on.
record DamagedPartition(PartitionReader p, int[] from) implements PartitionReader {

    @Override
    public long lowerBound() {
        return p.lowerBound();
    }

    @Override
    public long minTimestamp() {
        return p.minTimestamp();
    }

    @Override
    public long maxTimestamp() {
        return p.maxTimestamp();
    }

    @Override
    public long rowCount() {
        return p.rowCount();
    }

    @Override
    public void longs(final int column, final long first, final int n, final long[] dst) {
        check(column, first + n);
        p.longs(column, first, n, dst);
    }

    @Override
    public void doubles(final int column, final long first, final int n, final double[] dst) {
        check(column, first + n);
        p.doubles(column, first, n, dst);
    }

    @Override
    public void booleans(final int column, final long first, final int n, final byte[] dst) {
        check(column, first + n);
        p.booleans(column, first, n, dst);
    }

    @Override
    public void texts(final int column, final long first, final int n, final String[] dst) {
        check(column, first + n);
        p.texts(column, first, n, dst);
    }

    private void check(final int column, final long end) {
        if (column > 0 && end > from[column - 1]) {
            throw new Damage(column);
        }
    }

    /// The failed read of `column`.
    static final class Damage extends RuntimeException {

        private static final long serialVersionUID = 1L;

        final int column;

        Damage(final int column) {
            super("cannot read column [column=" + column + ']');
            this.column = column;
        }
    }
}
