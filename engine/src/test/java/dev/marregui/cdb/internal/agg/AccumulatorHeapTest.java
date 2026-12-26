package dev.marregui.cdb.internal.agg;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the accumulators that keep objects per group report of their heap, and that they ask the query's budget for
/// it before they take it.
class AccumulatorHeapTest {

    private static final int GROUPS = 10_000;
    /// An object's header and fields, an array's header and what rounds either up take at least this on a 64-bit JVM
    /// with compressed references.
    private static final int OBJECT_BYTES = 16;
    private static final long BUDGET_BYTES = 8L << 20;
    /// Eight of these pass the budget, one does not.
    private static final int PART_BYTES = 1 << 20;

    /// A group's builder and the array it writes to count, not its characters alone.
    @ParameterizedTest
    @ValueSource(strings = {"json_array_agg", "json_object_agg"})
    void theObjectsOfAJsonGroupCount(final String function) {
        final Vector value = Vector.of(CdbType.VARCHAR, 1);
        value.setText(0, "\"a\":1");
        final Accumulator accumulator = json(function);
        accumulator.ensure(GROUPS);
        for (int g = 0; g < GROUPS; g++) {
            accumulator.add(g, value, 0);
        }
        // the builder's header, count, coder and reference, then its array
        assertThat(accumulator.heapBytes()).isGreaterThanOrEqualTo(GROUPS * (OBJECT_BYTES + 8L + OBJECT_BYTES + 16L));
    }

    /// Text that arrives between two counts of the heap is refused once it would pass the budget, in one group and in
    /// many, and in a merge.
    @ParameterizedTest
    @ValueSource(ints = {1, 16})
    void aJsonGroupAsksBeforeItGrows(final int groups) {
        final Vector value = Vector.of(CdbType.VARCHAR, 1);
        value.setText(0, "x".repeat(PART_BYTES));
        assertRefused(() -> {
            final Accumulator accumulator = json("json_array_agg");
            accumulator.ensure(groups);
            for (int i = 0; i < 16; i++) {
                accumulator.add(i % groups, value, 0);
            }
        });
        final Accumulator partial = json("json_array_agg");
        partial.add(0, value, 0);
        assertRefused(() -> {
            final Accumulator accumulator = json("json_array_agg");
            accumulator.ensure(groups);
            for (int i = 0; i < 16; i++) {
                accumulator.merge(i % groups, partial, 0);
            }
        });
    }

    /// Text past Latin-1 takes two bytes a character: it counts so, from the first value or from a later one that
    /// widens what the group holds, added and merged, and is refused before it passes the budget.
    @Test
    void wideJsonTextCountsTwoBytesACharacter() {
        final Vector latin = Vector.of(CdbType.VARCHAR, 1);
        latin.setText(0, "x".repeat(PART_BYTES));
        final Vector wide = Vector.of(CdbType.VARCHAR, 1);
        wide.setText(0, "\u65E5");
        final Accumulator accumulator = json("json_array_agg");
        accumulator.add(0, latin, 0);
        assertThat(accumulator.heapBytes()).isGreaterThanOrEqualTo(PART_BYTES);
        accumulator.add(0, wide, 0);
        assertThat(accumulator.heapBytes()).isGreaterThanOrEqualTo(2L * PART_BYTES);
        final Accumulator merged = json("json_array_agg");
        merged.merge(0, accumulator, 0);
        assertThat(merged.heapBytes()).isGreaterThanOrEqualTo(2L * PART_BYTES);
        // twelve groups of half a megabyte of characters fit the budget at a byte each, and pass it at two
        final Vector text = Vector.of(CdbType.VARCHAR, 1);
        text.setText(0, "\u65E5".repeat(PART_BYTES / 2));
        assertRefused(() -> {
            final Accumulator groups = json("json_array_agg");
            groups.ensure(16);
            for (int g = 0; g < 12; g++) {
                groups.add(g, text, 0);
            }
        });
    }

    /// What was counted is not asked for again: text within the budget is kept, however often the heap is counted.
    @Test
    void whatIsCountedIsNotAskedForAgain() {
        final Vector value = Vector.of(CdbType.VARCHAR, 1);
        value.setText(0, "x".repeat(PART_BYTES / 16));
        final QueryMemory.Budget budget = new QueryMemory.Budget(BUDGET_BYTES);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory.Holding holding = QueryMemory.hold();
            final Accumulator accumulator = json("json_array_agg");
            accumulator.ensure(64);
            for (int g = 0; g < 64; g++) {
                accumulator.add(g, value, 0);
                holding.set(accumulator.heapBytes());
            }
            holding.release();
            return null;
        });
        assertThat(budget.refused()).isZero();
    }

    /// The accumulator each group of arrays has counts with its own arrays' headers.
    @Test
    void theObjectsOfAnArrayGroupCount() {
        final Vector value = Vector.of(CdbType.LONG_ARRAY, 1);
        value.setLongArray(0, new long[] {1L});
        final Accumulator accumulator = arraySum();
        accumulator.ensure(GROUPS);
        for (int g = 0; g < GROUPS; g++) {
            accumulator.add(g, value, 0);
        }
        // sixteen positions of two longs and a flag, in three arrays of one object
        assertThat(accumulator.heapBytes()).isGreaterThanOrEqualTo(GROUPS * (16L * 17L + 4L * OBJECT_BYTES));
    }

    /// Long arrays of many groups are refused before their positions are made, added and merged.
    @Test
    void anArrayGroupAsksBeforeItGrows() {
        final Vector value = Vector.of(CdbType.LONG_ARRAY, 1);
        value.setLongArray(0, new long[PART_BYTES / Long.BYTES]);
        assertRefused(() -> {
            final Accumulator accumulator = arraySum();
            accumulator.ensure(16);
            for (int g = 0; g < 16; g++) {
                accumulator.add(g, value, 0);
            }
        });
        final Accumulator partial = arraySum();
        partial.add(0, value, 0);
        assertRefused(() -> {
            final Accumulator accumulator = arraySum();
            accumulator.ensure(16);
            for (int g = 0; g < 16; g++) {
                accumulator.merge(g, partial, 0);
            }
        });
    }

    private static Accumulator arraySum() {
        return Aggregates.create(new Bound.Agg("array_elem_sum", List.of(new Bound.Column(0, CdbType.LONG_ARRAY)),
                false, CdbType.LONG_ARRAY));
    }

    private static void assertRefused(final Runnable work) {
        final QueryMemory.Budget budget = new QueryMemory.Budget(BUDGET_BYTES);
        assertThatThrownBy(() -> QueryMemory.scoped(budget, () -> {
            work.run();
            return null;
        })).isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());
        assertThat(budget.usedBytes()).isZero();
    }

    private static Accumulator json(final String function) {
        return Aggregates.create(new Bound.Agg(function, List.of(new Bound.Column(0, CdbType.VARCHAR)), false,
                CdbType.JSON));
    }
}
