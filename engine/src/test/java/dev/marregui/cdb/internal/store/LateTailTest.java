package dev.marregui.cdb.internal.store;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [LateTail] keeps a tail as long as the late rows need and no longer than a piece of the partition.
class LateTailTest {

    private static final LateTail.Limits LIMITS = new LateTail.Limits(1_000, 100);
    private static final long PIECE = 1_000L;

    /// Late rows the tail holds leave its length; at a move it keeps twice their reach, halves at most when they come
    /// closer to the end, and goes once none was late.
    @Test
    void aMoveFollowsTheReachOfTheLateRows() {
        final LateTail tail = new LateTail();
        assertThat(tail.rows(LIMITS, PIECE)).isEqualTo(100L);
        tail.reached(90L, false, LIMITS, PIECE);
        tail.reached(40L, false, LIMITS, PIECE);
        assertThat(tail.rows(LIMITS, PIECE)).as("before the move").isEqualTo(100L);
        assertThat(tail.move(LIMITS, PIECE)).isEqualTo(180L);
        tail.reached(10L, false, LIMITS, PIECE);
        assertThat(tail.move(LIMITS, PIECE)).as("never under the least").isEqualTo(100L);
        assertThat(tail.move(LIMITS, PIECE)).as("no row was late").isZero();
        assertThat(tail.rows(LIMITS, PIECE)).isEqualTo(100L);
    }

    /// A row the tail did not reach makes the next tails longer at once, up to a piece.
    @Test
    void aMissedRowLengthensTheTailAtOnce() {
        final LateTail tail = new LateTail();
        tail.reached(300L, true, LIMITS, PIECE);
        assertThat(tail.rows(LIMITS, PIECE)).isEqualTo(600L);
        tail.reached(900L, true, LIMITS, PIECE);
        assertThat(tail.rows(LIMITS, PIECE)).isEqualTo(PIECE);
        assertThat(tail.move(LIMITS, PIECE)).isEqualTo(PIECE);
        tail.reached(10L, false, LIMITS, PIECE);
        assertThat(tail.move(LIMITS, PIECE)).as("halves").isLessThan(PIECE).isGreaterThanOrEqualTo(PIECE / 2L);
    }

    /// A row farther from the end than a piece is no reason for a tail: the part it falls in is cut there.
    @Test
    void aRowFartherThanAPieceIsNotFollowed() {
        final LateTail tail = new LateTail();
        tail.reached(PIECE + 1L, true, LIMITS, PIECE);
        assertThat(tail.rows(LIMITS, PIECE)).isEqualTo(100L);
        assertThat(tail.move(LIMITS, PIECE)).isZero();
    }

    /// Pieces grow with the partition, so a partition of any size has a bounded number of them.
    @Test
    void piecesGrowWithThePartition() {
        assertThat(LIMITS.pieceRows(64_000L)).isEqualTo(1_000L);
        assertThat(LIMITS.pieceRows(6_400_000L)).isEqualTo(100_000L);
    }
}
