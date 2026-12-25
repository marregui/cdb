package dev.marregui.cdb;

/**
 * The column and value types cdb stores and computes. NULL uses a sentinel per type: {@link Long#MIN_VALUE}
 * for LONG and both timestamp types, and in both halves of a UUID ({@link Uuids}), NaN for DOUBLE, a null reference
 * for SYMBOL, VARCHAR and JSON; BOOLEAN has no NULL (false). TIMESTAMP counts microseconds since the epoch, UTC.
 * TIMESTAMP_NS counts nanoseconds.
 * INT columns of a {@code CREATE TABLE} are stored as LONG.
 * JSON is a VARCHAR whose every value is one JSON text (RFC 8259), checked when it is written; it is stored,
 * compared and hashed as its text.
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
    UUID;

    /** The type's name in {@code /exec} JSON and in {@code table_columns()}. */
    public String sqlName() {
        return name();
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
}
