package dev.marregui.cdb.internal.expr;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.expr.Exprs.NOW_MICROS;
import static dev.marregui.cdb.internal.expr.Exprs.lit;
import static org.assertj.core.api.Assertions.assertThat;

/// A text constant fills every row of its page without a copy per row.
class TextConstantSizeTest {

    // a page of copies of this text is 1 GiB, twice the test JVM's 512 MiB heap
    private static final int TEXT_BYTES = 1024 * 1024;

    /// A 1 MiB literal compiles and reads the same at the first and the last row of a full page.
    @Test
    void aLargeTextConstantIsEncodedOnce() {
        final String text = "j".repeat(TEXT_BYTES);
        final Vector v = Functions.compile(lit(text), NOW_MICROS).eval(new Page(new Vector[0], Page.CAPACITY));

        assertThat(v.textAt(0)).isEqualTo(text);
        assertThat(v.textAt(Page.CAPACITY - 1)).isEqualTo(text);
    }
}
