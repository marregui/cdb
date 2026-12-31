package dev.marregui.cdb.internal.store;

/**
 * How many rows the tail of a table's partitions keeps: the last part of a partition that takes late rows, small so
 * that a commit with late rows writes it anew at little cost, and long enough to hold the rows they fall between. It
 * follows how far from the end the late rows reach, and is not stored: a table opened again starts from the least.
 * A tail keeps no more than a piece of its partition: a row later than that has the part it falls in cut there, which
 * writes less. Guarded by the table's apply lock.
 */
final class LateTail {

    // the rows kept at a move, unset until a late row or a move sets them
    private long rows;
    // the farthest from the partition's end, in committed rows, that a late row fell since the last move
    private long reach;

    /**
     * The rows a tail is cut to in a partition of pieces of {@code pieceRows}. It takes rows up to twice as many before
     * the oldest move to the part before it.
     */
    long rows(final Limits limits, final long pieceRows) {
        return Math.clamp(rows, Math.min(limits.tailRows(), pieceRows), pieceRows);
    }

    /**
     * Records a late row {@code depth} committed rows from its partition's end; {@code missed} when the tail did not
     * reach it, which makes the next ones longer at once.
     */
    void reached(final long depth, final boolean missed, final Limits limits, final long pieceRows) {
        if (depth > pieceRows) {
            return;
        }
        reach = Math.max(reach, depth);
        if (missed) {
            rows = Math.max(rows(limits, pieceRows), 2L * depth);
        }
    }

    /**
     * The rows to keep in the tail as the others move out of it: twice the reach of the late rows since the last move,
     * and at least half of what it kept then; 0, no tail, when no row was late since.
     */
    long move(final Limits limits, final long pieceRows) {
        if (reach == 0L) {
            rows = 0L;
            return 0L;
        }
        rows = Math.max(rows(limits, pieceRows) / 2L, 2L * reach);
        reach = 0L;
        return rows(limits, pieceRows);
    }

    /**
     * The sizes a partition is cut by: the least rows of a piece, and the least a tail keeps. 65,536 rows, 4 MB of
     * eight columns, is the most a late row has written again, twice, in a partition of up to 4 million: with 10,000
     * rows a second, a fifth of them 10 to 60 s late, tails of up to 65,536 rows wrote 12 to 17 MB a second and of up
     * to 262,144 12 to 43. A tail of 16,384 holds the last second and a half of them.
     */
    record Limits(int pieceRows, int tailRows) {

        static final Limits DEFAULT = new Limits(65_536, 16_384);
        // so a partition is cut into at most about 128 parts of half a piece, and one that grows keeps those it had:
        // queries over 240 parts took up to 1.7 times those over one
        private static final int MOST_PIECES = 64;

        long pieceRows(final long partitionRows) {
            return Math.max(pieceRows, partitionRows / MOST_PIECES);
        }
    }
}
