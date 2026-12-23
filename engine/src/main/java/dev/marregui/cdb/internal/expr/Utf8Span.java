package dev.marregui.cdb.internal.expr;

import java.nio.charset.StandardCharsets;

import dev.marregui.cdb.internal.vector.Vector;

/** The UTF-8 bytes of one text value of a vector, re-pointed from row to row. */
public final class Utf8Span {

    byte[] bytes;
    int from;
    int to;

    public byte[] bytes() {
        return bytes;
    }

    public int from() {
        return from;
    }

    public int to() {
        return to;
    }

    /** Points at value {@code i} of the text vector {@code in}; false for NULL. */
    public boolean of(final Vector in, final int i) {
        if (in.isNull(i)) {
            return false;
        }
        bytes = in.utf8(i);
        if (bytes == null) {
            // a SYMBOL held as its dictionary key
            bytes = in.textAt(i).getBytes(StandardCharsets.UTF_8);
            from = 0;
            to = bytes.length;
        } else {
            from = in.utf8Start(i);
            to = from + in.utf8Length(i);
        }
        return true;
    }
}
