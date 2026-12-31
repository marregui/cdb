package dev.marregui.cdb.internal.store.schema;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonSchema;

/**
 * One column of a table: its name, as written, its type and, for a SYMBOL, its dictionary
 * capacity, whether the dictionary is cached, whether the column is indexed and the index's value block capacity. They
 * are 0 and false for the other types. {@code generated} is non-null for a column whose value the writer computes from
 * a JSON column of the same row; such a column has no JSON schema. {@code nullAsFalse} is true for a BOOLEAN column
 * made before a BOOLEAN could be NULL: a value it misses is stored and read as {@code false}.
 */
public record ColumnDef(
        String name,
        CdbType type,
        int symbolCapacity,
        boolean symbolCached,
        boolean indexed,
        int indexBlockCapacity,
        JsonSchema schema,
        boolean pending,
        Generated generated,
        boolean nullAsFalse
) {

    /** The inherited SQL compatibility default for SYMBOL dictionary capacity when CREATE TABLE names none. */
    public static final int DEFAULT_SYMBOL_CAPACITY = 256;

    /**
     * The index block capacity reported for a SYMBOL column created without {@code INDEX CAPACITY},
     * including a column created without {@code INDEX}. The value preserves the inherited SQL compatibility default.
     */
    public static final int DEFAULT_INDEX_BLOCK_CAPACITY = 256;

    public ColumnDef {
        if (schema == null && pending || schema != null && type != CdbType.JSON) {
            throw new IllegalArgumentException("refuse JSON schema options [column=" + name + ", type=" + type + ']');
        }
        if (schema != null && generated != null) {
            throw new IllegalArgumentException("refuse JSON schema of a generated column [column=" + name + ']');
        }
        if (nullAsFalse && type != CdbType.BOOLEAN) {
            throw new IllegalArgumentException("refuse false for NULL [column=" + name + ", type=" + type + ']');
        }
    }

    public ColumnDef(
            final String name,
            final CdbType type,
            final int symbolCapacity,
            final boolean symbolCached,
            final boolean indexed,
            final int indexBlockCapacity
    ) {
        this(name, type, symbolCapacity, symbolCached, indexed, indexBlockCapacity, null, false, null, false);
    }

    /** A column created without options. A SYMBOL defaults to cached and unindexed. */
    public ColumnDef(final String name, final CdbType type) {
        this(name, type, type == CdbType.SYMBOL ? DEFAULT_SYMBOL_CAPACITY : 0, type == CdbType.SYMBOL, false,
                type == CdbType.SYMBOL ? DEFAULT_INDEX_BLOCK_CAPACITY : 0);
    }

    /** This BOOLEAN column as one made before a BOOLEAN could be NULL. */
    public ColumnDef asNullAsFalse() {
        return new ColumnDef(name, type, symbolCapacity, symbolCached, indexed, indexBlockCapacity, schema, pending,
                generated, true);
    }

    public ColumnDef withGenerated(final Generated value) {
        return new ColumnDef(name, type, symbolCapacity, symbolCached, indexed, indexBlockCapacity, schema, pending,
                value, nullAsFalse);
    }

    public ColumnDef withName(final String value) {
        return new ColumnDef(value, type, symbolCapacity, symbolCached, indexed, indexBlockCapacity, schema, pending,
                generated, nullAsFalse);
    }

    public ColumnDef withSchema(final JsonSchema value, final boolean pending) {
        return new ColumnDef(name, type, symbolCapacity, symbolCached, indexed, indexBlockCapacity, value, pending,
                generated, nullAsFalse);
    }
}
