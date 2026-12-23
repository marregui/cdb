package dev.marregui.cdb.internal.expr;

import java.nio.charset.StandardCharsets;

import dev.marregui.cdb.internal.json.JsonEquality;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The comparison keys of JSON values: two values are equal by value ({@link JsonEquality}) exactly when their keys are
 * equal Strings, so a set of keys answers IN. A malformed text, which a JSON value never is once written, keys as
 * itself behind a NUL, a character no canonical form starts with, so it equals only identical text. Not thread-safe:
 * one per evaluating function.
 */
final class JsonKeys {

    private final JsonEquality equality = new JsonEquality();

    /** The key of value {@code i} of {@code v}; null when it is NULL. */
    String of(final Vector v, final int i) {
        if (v.isNull(i)) {
            return null;
        }
        final byte[] utf8 = v.utf8(i);
        if (utf8 == null) {
            return of(v.textAt(i));
        }
        final int from = v.utf8Start(i);
        final int to = from + v.utf8Length(i);
        final String canonical = equality.canonical(utf8, from, to);
        return canonical != null ? canonical : '\0' + new String(utf8, from, to - from, StandardCharsets.UTF_8);
    }

    /** The key of the JSON text {@code text}. */
    String of(final String text) {
        final byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        final String canonical = equality.canonical(utf8, 0, utf8.length);
        return canonical != null ? canonical : '\0' + text;
    }
}
