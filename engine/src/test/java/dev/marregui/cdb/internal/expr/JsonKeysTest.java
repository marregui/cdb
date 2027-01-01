package dev.marregui.cdb.internal.expr;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.NumberedDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// The keys JSON values are matched by: one key for one value however it is written.
class JsonKeysTest {

    private static final String BROKEN = "[1";

    private final JsonKeys keys = new JsonKeys();

    /// Two texts of one value have one key, also where a column holds one of them.
    @Test
    void oneKeyForOneValue() {
        final Vector column = Vector.of(CdbType.JSON, 2);
        column.setText(0, "{\"b\": 1.0, \"a\": [2]}");
        column.setNull(1);
        assertThat(keys.of(column, 0)).isEqualTo(keys.of("{\"a\":[2],\"b\":1}")).isNotEqualTo(keys.of("{\"a\":[2]}"));
        assertThat(keys.of(column, 1)).isNull();
    }

    /// A text that is no JSON is a value of its own, the same from a column as on its own, and equal to no JSON text
    /// that looks like its key.
    @Test
    void textThatIsNoJsonIsItsOwnKey() {
        final Vector column = Vector.of(CdbType.VARCHAR, 1);
        column.setText(0, BROKEN);
        assertThat(keys.of(column, 0)).isEqualTo(keys.of(BROKEN)).isNotEqualTo(keys.of("[1]"))
                .isNotEqualTo(keys.of('"' + BROKEN + '"'));
    }

    /// A SYMBOL held as its dictionary's key has the key of its text.
    @Test
    void symbolHasTheKeyOfItsText() {
        final Vector column = Vector.of(CdbType.SYMBOL, 1);
        column.setSymbol(0, new NumberedDictionary("1", 3), 2);
        assertThat(keys.of(column, 0)).isEqualTo(keys.of("12.0"));
    }
}
