package dev.marregui.cdb.internal.exec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An array or a BINARY value has no order and no hash: the operators' comparisons refuse it by name rather than answer
/// something for it.
class ArrayKeysRefusedTest {

    /// The hash, the equality and the order of a join's or a sort's key refuse each of these types.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"DOUBLE_ARRAY", "LONG_ARRAY", "BINARY"})
    void aValueWithoutAnOrderIsNoKey(final CdbType type) {
        final Vector v = Vector.of(type, 1);
        final String what = type == CdbType.BINARY ? " a BINARY value" : " an array";
        assertThatThrownBy(() -> Rows.hash(v, 0))
                .isInstanceOf(CdbException.class).hasMessage("cannot join on" + what + " [type=" + type + ']');
        assertThatThrownBy(() -> Rows.same(v, 0, v, 0))
                .isInstanceOf(CdbException.class).hasMessage("cannot join on" + what + " [type=" + type + ']');
        assertThatThrownBy(() -> Rows.sortCompare(v, 0, v, 0, true))
                .isInstanceOf(CdbException.class).hasMessage("cannot order by" + what + " [type=" + type + ']');
    }

    /// A bound that follows the rows kept is put on numbers and instants alone.
    @Test
    void aTextHasNoRunningBound() {
        assertThatThrownBy(() -> new RuntimeBound(0, CdbType.VARCHAR))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("cannot bound a column of this type [type=VARCHAR]");
    }
}
