package dev.marregui.cdb.internal.exec;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.agg.Values;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// Keys a user can write in plain patterns, and every table's hash of them: the low 32 bits a table keeps differ for
/// nearly every key, so no probe or chain walks through the keys of one hash. Packed LONG and UUID keys have equal
/// halves under a hash that folds them; texts of the blocks `Aa` and `BB` have one [String#hashCode].
class UserKeyHashTest {

    private static final int KEYS = 65_536;
    // a perfect 32-bit hash of 65,536 keys has 0.5 equal pairs on average; 1 in 64 is far past chance
    private static final int FEWEST_HASHES = KEYS - KEYS / 64;
    // 2 to the 16 texts, one block per bit of the key
    private static final int BLOCKS = 16;

    /// LONG keys packed as `high * 2^32 + low` hash apart as one key, as the join key and as a row of a set operator.
    @Test
    void packedLongsHashApart() {
        final Vector longs = Vector.of(CdbType.LONG, KEYS);
        for (int i = 0; i < KEYS; i++) {
            longs.setLong(i, (long) (i >>> 8) << 32 | i & 0xFF);
        }
        assertHashedApart(longs);
    }

    /// DOUBLE keys whose bits differ in the high half only, small whole numbers, hash apart.
    @Test
    void wholeDoublesHashApart() {
        final Vector doubles = Vector.of(CdbType.DOUBLE, KEYS);
        for (int i = 0; i < KEYS; i++) {
            doubles.setDouble(i, i + 1.0);
        }
        assertHashedApart(doubles);
    }

    /// UUID keys whose halves hold small numbers hash apart.
    @Test
    void packedUuidsHashApart() {
        final Vector uuids = Vector.of(CdbType.UUID, KEYS);
        for (int i = 0; i < KEYS; i++) {
            uuids.setUuid(i, i >>> 8, i & 0xFF);
        }
        assertHashedApart(uuids);
    }

    /// Texts with one `String.hashCode` hash apart, held as bytes.
    @Test
    void textsOfOneStringHashCodeHashApart() {
        final Vector texts = Vector.of(CdbType.VARCHAR, KEYS);
        for (int i = 0; i < KEYS; i++) {
            texts.setText(i, colliding(i));
        }
        assertThat(colliding(0).hashCode()).isEqualTo(colliding(KEYS - 1).hashCode());
        assertHashedApart(texts);
    }

    /// Texts made of two blocks whose first eight bytes are each other's complement but for one bit, which a signed
    /// product tells apart by its sign alone, hash apart for whatever seed.
    @Test
    void textsOfComplementaryBlocksHashApart() {
        final Vector texts = Vector.of(CdbType.VARCHAR, KEYS);
        for (int i = 0; i < KEYS; i++) {
            texts.setText(i, blocks(i, "\u00E9\u00E9\u00E9\u00E9aaaaaaaa", "=V<V<V<V`aaaaaaa"));
        }
        assertHashedApart(texts);
    }

    /// Two key columns that hold one value, or a value and its neighbour, hash apart: a hash that joined them by XOR
    /// alone would give every such row the same.
    @Test
    void rowsOfOneValueTwiceHashApart() {
        final Vector longs = Vector.of(CdbType.LONG, KEYS);
        final Vector next = Vector.of(CdbType.LONG, KEYS);
        for (int i = 0; i < KEYS; i++) {
            longs.setLong(i, i);
            next.setLong(i, i + 1L);
        }
        final AggKeys keys = new AggKeys(List.of(CdbType.LONG, CdbType.LONG));
        for (final Vector second : new Vector[] {longs, next}) {
            final Set<Integer> grouped = new HashSet<>();
            final Set<Integer> rows = new HashSet<>();
            final Vector[] columns = {longs, second};
            final Page page = new Page(columns, KEYS);
            for (int i = 0; i < KEYS; i++) {
                grouped.add(keys.hash(columns, i));
                rows.add((int) Rows.hash(page, i));
            }
            assertThat(grouped).as("group key").hasSizeGreaterThan(FEWEST_HASHES);
            assertThat(rows).as("set operator's row").hasSizeGreaterThan(FEWEST_HASHES);
        }
    }

    /// A value and the group it is counted in hash apart, for groups of few values, values of few groups, and a value
    /// equal to its group.
    @Test
    void valuesOfGroupsHashApart() {
        for (int shift = 0; shift <= 16; shift += 4) {
            final Set<Integer> direct = new HashSet<>();
            final Set<Integer> hashed = new HashSet<>();
            for (int i = 0; i < KEYS; i++) {
                final int group = shift == 0 ? i : i >>> shift;
                final long value = shift == 0 ? i : i & (1 << shift) - 1;
                direct.add((int) Hashing.ofInGroup(value, group));
                hashed.add((int) Hashing.inGroup((int) Hashing.of(value), group));
            }
            assertThat(direct).as("value, shift=%d", shift).hasSizeGreaterThan(FEWEST_HASHES);
            assertThat(hashed).as("hashed value, shift=%d", shift).hasSizeGreaterThan(FEWEST_HASHES);
        }
    }

    private static void assertHashedApart(final Vector keys) {
        final Page page = new Page(new Vector[] {Vector.of(keys.type, 1)}, 1);
        final Set<Integer> grouped = new HashSet<>();
        final Set<Integer> joined = new HashSet<>();
        final Set<Integer> rows = new HashSet<>();
        for (int i = 0; i < KEYS; i++) {
            final long group = Values.hash(keys, i);
            final long join = Rows.hash(keys, i);
            page.columns[0].copy(keys, i, 0);
            final long row = Rows.hash(page, 0);
            grouped.add((int) group);
            joined.add((int) join);
            rows.add((int) row);
        }
        assertThat(grouped).as("group key").hasSizeGreaterThan(FEWEST_HASHES);
        assertThat(joined).as("join key").hasSizeGreaterThan(FEWEST_HASHES);
        assertThat(rows).as("set operator's row").hasSizeGreaterThan(FEWEST_HASHES);
    }

    /// Text `i`: bit `b` of `i` picks `Aa` or `BB` for block `b`.
    private static String colliding(final int i) {
        return blocks(i, "Aa", "BB");
    }

    private static String blocks(final int i, final String zero, final String one) {
        final StringBuilder out = new StringBuilder(zero.length() * BLOCKS);
        for (int b = 0; b < BLOCKS; b++) {
            out.append((i >>> b & 1) == 0 ? zero : one);
        }
        return out.toString();
    }
}
