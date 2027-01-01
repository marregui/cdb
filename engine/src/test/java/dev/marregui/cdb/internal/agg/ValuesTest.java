package dev.marregui.cdb.internal.agg;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A column of keys or kept values, in every type: a kept value equals the one it was kept from, in a page and in
/// another column, differs from every other, and is written back as it was.
class ValuesTest {

    private static final int ROWS = 4;

    /// Rows 0 and 1 are equal, row 2 differs and row 3 is NULL: the three forms of equality agree, and equal rows hash
    /// alike.
    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = {"DOUBLE_ARRAY", "LONG_ARRAY", "BINARY"})
    void equalityOfEachType(final CdbType type) {
        final Vector in = sample(type);
        final Values kept = new Values(type);
        final Values other = new Values(type);
        for (int i = 0; i < ROWS; i++) {
            kept.set(i, in, i);
            other.set(i, kept, i);
        }
        for (int a = 0; a < ROWS; a++) {
            for (int b = 0; b < ROWS; b++) {
                final boolean same = a == b || a + b == 1;
                assertThat(Values.equal(in, a, b)).as("rows %d and %d", a, b).isEqualTo(same);
                assertThat(kept.sameAs(a, in, b)).as("kept %d and row %d", a, b).isEqualTo(same);
                assertThat(kept.sameAs(a, other, b)).as("kept %d and copied %d", a, b).isEqualTo(same);
            }
        }
        assertThat(Values.hash(in, 0)).isEqualTo(Values.hash(in, 1)).isNotEqualTo(Values.hash(in, 2));
        final Vector out = Vector.of(type, ROWS);
        for (int i = 0; i < ROWS; i++) {
            other.write(i, out, i);
            assertThat(other.sameAs(i, out, i)).as("written %d", i).isTrue();
            assertThat(out.isNull(i)).as("written %d", i).isEqualTo(i == 3);
        }
    }

    /// UUIDs that share one half are two keys.
    @Test
    void uuidsThatShareAHalf() {
        final Vector in = Vector.of(CdbType.UUID, 3);
        in.setUuid(0, 1L, 2L);
        in.setUuid(1, 1L, 3L);
        in.setUuid(2, 4L, 2L);
        final Values kept = new Values(CdbType.UUID);
        final Values other = new Values(CdbType.UUID);
        kept.set(0, in, 0);
        for (int i = 1; i < 3; i++) {
            other.set(i, in, i);
            assertThat(Values.equal(in, 0, i)).isFalse();
            assertThat(kept.sameAs(0, in, i)).isFalse();
            assertThat(kept.sameAs(0, other, i)).isFalse();
        }
    }

    /// An array and bytes are kept and written but are no key: comparing or hashing them is refused.
    @ParameterizedTest
    @EnumSource(names = {"DOUBLE_ARRAY", "LONG_ARRAY", "BINARY"})
    void arraysAreNoKeys(final CdbType type) {
        final Vector in = Vector.of(type, 2);
        in.setNull(0);
        in.setNull(1);
        final Values kept = new Values(type);
        kept.set(0, in, 0);
        final Values other = new Values(type);
        other.set(0, kept, 0);
        final Vector out = Vector.of(type, 1);
        other.write(0, out, 0);
        assertThat(out.isNull(0)).isTrue();
        assertThatThrownBy(() -> Values.equal(in, 0, 1)).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> Values.hash(in, 0)).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> kept.sameAs(0, in, 0)).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> kept.sameAs(0, other, 0)).isInstanceOf(CdbException.class);
    }

    /// The heap a column counts grows with its capacity, by the bytes a value of its type takes.
    @Test
    void heapOfAGrownColumn() {
        for (final CdbType type : CdbType.values()) {
            final int bytes = switch (type) {
                case BOOLEAN -> 1;
                case UUID -> 16;
                case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE -> 8;
                case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> Values.REFERENCE_BYTES;
            };
            final Values values = new Values(type);
            values.ensure(1_000);
            assertThat(values.heapBytes()).as("%s", type).isEqualTo(1_000L * bytes);
        }
    }

    /// More values than one array holds are refused, a count past a LONG included, and the growth before stops there.
    @Test
    void growthStopsAtOneArray() {
        assertThat(Values.grownCapacity(Integer.MAX_VALUE - 100, Integer.MAX_VALUE - 50L))
                .isEqualTo(Integer.MAX_VALUE - 8);
        assertThatThrownBy(() -> Values.grownCapacity(16, Integer.MAX_VALUE)).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> Values.grownCapacity(16, -1)).isInstanceOf(CdbException.class);
    }

    private static Vector sample(final CdbType type) {
        final Vector in = Vector.of(type, ROWS);
        for (int i = 0; i < ROWS - 1; i++) {
            final int value = i == 2 ? 1 : 0;
            switch (type) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> in.setLong(i, value);
                case DOUBLE -> in.setDouble(i, value);
                case BOOLEAN -> in.setBoolean(i, value == 1);
                case SYMBOL, VARCHAR, JSON -> in.setText(i, Integer.toString(value));
                case UUID -> in.setUuid(i, value, 7L);
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw new IllegalArgumentException(type.toString());
            }
        }
        in.setNull(ROWS - 1);
        return in;
    }
}
