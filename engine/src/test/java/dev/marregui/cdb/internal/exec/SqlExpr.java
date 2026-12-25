package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.CdbType;

/// Test helper: one SQL expression written for cdb and for the reference engine. A TIMESTAMP is a whole number of
/// microseconds there. `bound` is the largest magnitude a number can have; `bits` is how many binary digits a DOUBLE's
/// fraction has at most, or `ANY_BITS`, so a sum of it is known to be exact or not; `tolerance` is the
/// reference's expression of how far the engines may differ, from the values the answer is computed of, or null for an
/// exact value.
record SqlExpr(CdbType type, String cdb, String ref, double bound, int bits, String tolerance) {

    static final int ANY_BITS = -1;
    // above it a double no longer holds every whole number, so a sum depends on its order
    private static final double EXACT_LIMIT = 0x1.0p53;

    /// A DOUBLE the engines may round differently, by at most what `tolerance` answers.
    static SqlExpr approximate(final String cdb, final String ref, final String tolerance) {
        return new SqlExpr(CdbType.DOUBLE, cdb, ref, 0, ANY_BITS, tolerance);
    }

    /// An exact number up to `bound` in magnitude, its DOUBLE fraction at most `bits` binary digits long; or an array
    /// of such numbers.
    static SqlExpr number(final CdbType type, final String cdb, final String ref, final double bound, final int bits) {
        final boolean lossy = bits == ANY_BITS || bound * Math.scalb(1.0, bits) >= EXACT_LIMIT;
        return new SqlExpr(type, cdb, ref, bound, lossy ? ANY_BITS : bits, null);
    }

    /// An exact expression that is no number and no array.
    static SqlExpr of(final CdbType type, final String cdb, final String ref) {
        return new SqlExpr(type, cdb, ref, 0, 0, null);
    }

    boolean exact() {
        return tolerance == null;
    }

    boolean isNumber() {
        return type == CdbType.LONG || type == CdbType.DOUBLE;
    }

    boolean isText() {
        return type == CdbType.SYMBOL || type == CdbType.VARCHAR;
    }

    /// Whether the value may group, join and tell rows apart: no document and no array.
    boolean isKey() {
        return type != CdbType.JSON && !type.isArray();
    }

    /// Whether the value can order rows the same way on both engines: exact, and a key.
    boolean ordersRows() {
        return exact() && isKey();
    }

    /// Whether `other` compares with this one: two numbers, two texts, two arrays or one type.
    boolean pairsWith(final SqlExpr other) {
        return type == other.type || isNumber() && other.isNumber() || isText() && other.isText()
                || type.isArray() && other.type.isArray();
    }

    /// Whether a sum over `rows` rows answers the same bits in any order.
    boolean sumsExactly(final double rows) {
        return bits != ANY_BITS && bound * rows * Math.scalb(1.0, bits) < EXACT_LIMIT;
    }
}
