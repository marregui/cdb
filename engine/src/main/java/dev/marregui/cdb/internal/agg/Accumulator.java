package dev.marregui.cdb.internal.agg;

import dev.marregui.cdb.internal.vector.Vector;

/**
 * The state of one aggregate for every group of an operator, groups numbered from 0. A group's state starts empty:
 * its result is then the aggregate's value over no rows (0 for the counts, NULL for the others).
 */
public interface Accumulator {

    /** The answer of {@link #openSettle} of an accumulator that works its results out as they are written. */
    long NOT_SETTLED = -1L;

    /** Makes room for groups {@code [0, groups)}; call before adding to a new group. */
    void ensure(int groups);

    /** Adds value {@code row} of {@code value} (null for {@code count()}, which reads no value) to {@code group}. */
    void add(int group, Vector value, int row);

    /** Adds value {@code i} of {@code value} to group {@code groups[i]}, for {@code i} in {@code [0, size)}. */
    void addAll(int[] groups, Vector value, int size);

    /**
     * Adds values {@code [from, to)} of {@code value} (null for {@code count()}) to {@code group}: the run of rows of
     * one group a time-ordered input gives; an accumulator overrides it with a loop free of per-row dispatch. A sum
     * of DOUBLE values adds a long range in another order than {@link #add} would, so its last digits depend on how the
     * rows are cut into ranges: the snapshot and the plan decide that, never the threads.
     */
    default void addRange(final int group, final Vector value, final int from, final int to) {
        for (int row = from; row < to; row++) {
            add(group, value, row);
        }
    }

    /** The heap the state of every group takes, estimated. */
    long heapBytes();

    /**
     * Adds the state of group {@code fromGroup} of {@code from}, an accumulator of the same aggregate that saw a later
     * frame's rows, to {@code group}: the result is the one this accumulator would give had it seen both frames' rows
     * in frame order (first keeps its own value when it has one, last takes {@code from}'s when it has one). Call
     * {@link #ensure} first. {@code from} keeps its results, gets no more values and must not be this accumulator.
     */
    void merge(int group, Accumulator from, int fromGroup);

    /**
     * Prepares {@link #settle} of the groups {@code [0, groups)}, after which nothing is added or merged: the most
     * bytes that takes past {@link #heapBytes} while {@code threads} threads each settle one group at a time, or
     * {@link #NOT_SETTLED} when a group's result is not worth working out before it is written.
     */
    default long openSettle(final int groups, final int threads) {
        return NOT_SETTLED;
    }

    /**
     * Works out the result of {@code group} for {@link #write} and lets go of its values; after {@link #openSettle}
     * gave a number of bytes, once a group, different groups on any threads at once. A result that cannot be is left to
     * {@link #write}, which fails.
     */
    default void settle(final int group) {
    }

    /** Ends the settling, on the thread that opened it, once every {@link #settle} has returned. */
    default void closeSettle() {
    }

    /** Writes the result of {@code group} to value {@code row} of {@code out}, a vector of the aggregate's type. */
    void write(int group, Vector out, int row);
}
