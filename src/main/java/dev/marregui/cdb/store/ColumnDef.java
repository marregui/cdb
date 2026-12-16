package dev.marregui.cdb.store;

import dev.marregui.cdb.CdbType;

/**
 * One column of a table: its name, as written, its type and, for a SYMBOL, its dictionary
 * capacity, whether the dictionary is cached, whether the column is indexed and the index's value block capacity. They
 * are 0 and false for the other types.
 */
public record ColumnDef(
        String name,
        CdbType type,
        int symbolCapacity,
        boolean symbolCached,
        boolean indexed,
        int indexBlockCapacity
) {

    /** The inherited SQL compatibility default for SYMBOL dictionary capacity when CREATE TABLE names none. */
    public static final int DEFAULT_SYMBOL_CAPACITY = 256;

    /**
     * The index block capacity reported for a SYMBOL column created without {@code INDEX CAPACITY},
     * including a column created without {@code INDEX}. The value preserves the inherited SQL compatibility default.
     */
    public static final int DEFAULT_INDEX_BLOCK_CAPACITY = 256;

    /** A column created without options. A SYMBOL defaults to cached and unindexed. */
    public ColumnDef(final String name, final CdbType type) {
        this(name, type, type == CdbType.SYMBOL ? DEFAULT_SYMBOL_CAPACITY : 0, type == CdbType.SYMBOL, false,
                type == CdbType.SYMBOL ? DEFAULT_INDEX_BLOCK_CAPACITY : 0);
    }
}
