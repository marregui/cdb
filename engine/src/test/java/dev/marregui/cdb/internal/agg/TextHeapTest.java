package dev.marregui.cdb.internal.agg;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// The heap a column of values and a count of distinct values say they take, for texts and for the chains of a merge.
class TextHeapTest {

    private static final int VALUES = 1_000;
    private static final SymbolDictionary DICTIONARY = new SymbolDictionary() {
        @Override
        public String valueOf(final int key) {
            return "x".repeat(200) + key;
        }

        @Override
        public int size() {
            return VALUES;
        }

        @Override
        public int keyOf(final String value) {
            throw new AssertionError("cannot look up a value here [value=" + value + ']');
        }
    };

    /// A SYMBOL's text read from a vector without a dictionary is a copy, and counts as a VARCHAR's does.
    @Test
    void aSymbolWithoutADictionaryCountsItsText() {
        assertThat(filled(CdbType.SYMBOL).heapBytes()).isEqualTo(filled(CdbType.VARCHAR).heapBytes())
                .isGreaterThan(200L * VALUES);
    }

    /// The count follows the texts from one column to another, and a text replaced leaves the count.
    @Test
    void theCountFollowsTheTexts() {
        final Values from = filled(CdbType.SYMBOL);
        final Values to = new Values(CdbType.SYMBOL);
        to.ensure(VALUES);
        for (int i = 0; i < VALUES; i++) {
            to.set(i, from, i);
        }
        assertThat(to.heapBytes()).isGreaterThan(200L * VALUES);
        final Vector none = Vector.of(CdbType.SYMBOL, 1);
        none.setNull(0);
        for (int i = 0; i < VALUES; i++) {
            to.set(i, none, 0);
        }
        assertThat(to.heapBytes()).isLessThan(20L * VALUES);
    }

    /// A dictionary's texts count nothing until a copied one comes; then each counts, and each replaced leaves the
    /// count, down to the references alone.
    @Test
    void theDictionarysTextsCountFromTheFirstCopiedOne() {
        final Values values = new Values(CdbType.SYMBOL);
        values.ensure(VALUES + 1);
        final long references = values.heapBytes();
        final Vector keyed = Vector.of(CdbType.SYMBOL, 1);
        for (int i = 0; i < VALUES; i++) {
            keyed.setSymbol(0, DICTIONARY, i);
            values.set(i, keyed, 0);
        }
        assertThat(values.heapBytes()).isEqualTo(references);
        final Vector copied = Vector.of(CdbType.SYMBOL, 1);
        copied.setText(0, "a copy");
        values.set(VALUES, copied, 0);
        assertThat(values.heapBytes()).isGreaterThan(references + 200L * VALUES);
        final Vector none = Vector.of(CdbType.SYMBOL, 1);
        none.setNull(0);
        for (int i = 0; i <= VALUES; i++) {
            values.set(i, none, 0);
        }
        assertThat(values.heapBytes()).isEqualTo(references);
    }

    /// Every empty text read from a vector is one and the same String, so a SYMBOL column that keeps them counts
    /// nothing.
    @Test
    void emptyTextsTakeNoHeap() {
        final Vector empty = Vector.of(CdbType.SYMBOL, 2);
        empty.setText(0, "");
        empty.setText(1, "");
        assertThat(empty.textAt(0)).isEmpty();
        assertThat(empty.textAt(1)).isSameAs(empty.textAt(0));
        final Values values = new Values(CdbType.SYMBOL);
        final long references = values.heapBytes();
        values.set(0, empty, 0);
        assertThat(values.heapBytes()).isEqualTo(references);
    }

    /// Merged from, a count of distinct values holds a chain a group, which it counts until it gains a pair.
    @Test
    void theChainsOfAMergeCount() {
        for (final CdbType type : List.of(CdbType.LONG, CdbType.VARCHAR)) {
            final Accumulator from = distinct(type);
            from.ensure(1);
            final Vector value = Vector.of(type, 1);
            for (int i = 0; i < VALUES; i++) {
                set(value, i);
                from.add(0, value, 0);
            }
            final long before = from.heapBytes();
            final Accumulator to = distinct(type);
            to.ensure(1);
            to.merge(0, from, 0);
            // a slot a pair at least, and at most half of the slots taken
            assertThat(from.heapBytes()).as("%s", type).isGreaterThanOrEqualTo(before + 2L * Integer.BYTES * VALUES);
            set(value, VALUES);
            from.add(0, value, 0);
            assertThat(from.heapBytes()).as("%s", type).isLessThan(before + 1_000L);
        }
    }

    private static Accumulator distinct(final CdbType type) {
        return type.isText() ? new TextCountDistinctAccumulator() : new LongCountDistinctAccumulator(false);
    }

    private static void set(final Vector value, final int i) {
        if (value.type.isText()) {
            value.setText(0, "value " + i);
        } else {
            value.setLong(0, i);
        }
    }

    private static Values filled(final CdbType type) {
        final Values values = new Values(type);
        values.ensure(VALUES);
        final Vector one = Vector.of(type, 1);
        for (int i = 0; i < VALUES; i++) {
            one.setText(0, "x".repeat(200) + i);
            values.set(i, one, 0);
        }
        return values;
    }
}
