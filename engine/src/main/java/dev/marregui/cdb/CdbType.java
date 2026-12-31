package dev.marregui.cdb;

/**
 * The column and value types cdb stores and computes. NULL uses a sentinel per type: {@link Long#MIN_VALUE}
 * for LONG and both timestamp types, and in both halves of a UUID ({@link Uuids}), NaN for DOUBLE, a null reference
 * for SYMBOL, VARCHAR, JSON, BINARY and the array types, a third value of its byte for BOOLEAN; a BOOLEAN column made
 * before BOOLEAN had a NULL keeps false for it. TIMESTAMP counts microseconds since the epoch, UTC. TIMESTAMP_NS counts
 * nanoseconds.
 * INT columns of a {@code CREATE TABLE} are stored as LONG.
 * JSON is a VARCHAR whose every value is one JSON text (RFC 8259), checked when it is written; it is stored,
 * compared and hashed as its text.
 * DOUBLE_ARRAY and LONG_ARRAY ({@code DOUBLE[]} and {@code LONG[]} in SQL) hold one-dimensional arrays, stored as their
 * elements of 8 little-endian bytes. A NULL array is not an empty one; a NULL element is the element type's sentinel.
 * BINARY holds any bytes, kept as they are given: no value is refused for what it holds. NULL is not the empty value.
 */
public enum CdbType {
    BOOLEAN,
    LONG,
    DOUBLE,
    TIMESTAMP,
    SYMBOL,
    VARCHAR,
    JSON,
    TIMESTAMP_NS,
    UUID,
    DOUBLE_ARRAY,
    LONG_ARRAY,
    BINARY;

    /** The type's name in {@code /exec} JSON, in {@code table_columns()} and in messages. */
    public String sqlName() {
        return switch (this) {
            case DOUBLE_ARRAY -> "DOUBLE[]";
            case LONG_ARRAY -> "LONG[]";
            default -> name();
        };
    }

    /** True for the array types (DOUBLE_ARRAY, LONG_ARRAY). */
    public boolean isArray() {
        return this == DOUBLE_ARRAY || this == LONG_ARRAY;
    }

    /** True for the types held as text in pages and results (SYMBOL, VARCHAR, JSON). */
    public boolean isText() {
        return this == SYMBOL || this == VARCHAR || this == JSON;
    }

    public boolean isTimestamp() {
        return this == TIMESTAMP || this == TIMESTAMP_NS;
    }

    /** True for the types stored as variable-width UTF-8 text in their own files (VARCHAR, JSON). */
    public boolean isVarchar() {
        return this == VARCHAR || this == JSON;
    }

    /**
     * True for the types whose values vary in length and are stored as bytes in a data file, with an end offset per row
     * in an index file (VARCHAR, JSON, BINARY and the array types).
     */
    public boolean isVariable() {
        return isVarchar() || isArray() || this == BINARY;
    }

    /** {@link #sqlName()}, so that a message names a type as SQL does; files hold {@link #name()}. */
    @Override
    public String toString() {
        return sqlName();
    }
}
