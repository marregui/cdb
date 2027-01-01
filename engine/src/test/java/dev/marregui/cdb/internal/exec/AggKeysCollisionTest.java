package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.NumberedDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// Two values of one hash are two groups: the table compares what it finds in a slot, it does not trust the hash.
class AggKeysCollisionTest {

    // among so many values two share their 32 bits of hash but for one run in a hundred million
    private static final int VALUES = 400_000;

    /// Two symbols of one dictionary with one hash get a group each, from rows and when the groups of one table are
    /// added to another that has met one of them, and keep them when they come again.
    @Test
    void symbolsOfOneHashAreTwoGroups() {
        final Vector[] keys = {Vector.of(CdbType.SYMBOL, 2)};
        final NumberedDictionary dictionary = new NumberedDictionary("v", VALUES);
        final int[] pair = ofOneHash(dictionary);
        keys[0].setSymbol(0, dictionary, pair[0]);
        keys[0].setSymbol(1, dictionary, pair[1]);
        final AggKeys rows = new AggKeys(List.of(CdbType.SYMBOL));
        assertThat(rows.hash(keys, 0)).as("seed %d", Hashing.seed()).isEqualTo(rows.hash(keys, 1));
        assertThat(rows.groupOf(keys, 0)).isZero();
        assertThat(rows.groupOf(keys, 1)).isOne();
        final AggKeys merged = new AggKeys(List.of(CdbType.SYMBOL));
        assertThat(merged.groupOf(rows, 1)).isZero();
        assertThat(merged.groupOf(rows, 0)).isOne();
        assertThat(merged.groupOf(rows, 1)).isZero();
        assertThat(merged.groupOf(keys, 0)).isOne();
        assertThat(merged.size()).isEqualTo(2);
    }

    /// The keys of two values of `dictionary` that a table of groups hashes alike.
    private static int[] ofOneHash(final NumberedDictionary dictionary) {
        final AggKeys keys = new AggKeys(List.of(CdbType.SYMBOL));
        final Vector[] value = {Vector.of(CdbType.SYMBOL, 1)};
        final long[] hashed = new long[VALUES];
        for (int key = 0; key < VALUES; key++) {
            value[0].setSymbol(0, dictionary, key);
            hashed[key] = (long) keys.hash(value, 0) << Integer.SIZE | key;
        }
        Arrays.sort(hashed);
        for (int i = 1; i < VALUES; i++) {
            if (hashed[i] >> Integer.SIZE == hashed[i - 1] >> Integer.SIZE) {
                return new int[] {(int) hashed[i - 1], (int) hashed[i]};
            }
        }
        throw new AssertionError("no two values of one hash [seed=" + Hashing.seed() + ']');
    }
}
