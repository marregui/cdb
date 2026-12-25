package dev.marregui.cdb.internal.parquet;

import org.apache.parquet.column.ColumnDescriptor;
import org.apache.parquet.column.ColumnReader;
import org.apache.parquet.schema.MessageType;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The lists of a LIST column in one row group, one per row, read as array values. A list ends where the levels of the
 * column say, so its entries are counted against those the file states, and a column that ends early or late throws.
 */
final class ListValues {

    // the definition level from which a list has an entry; one below it the list is empty, further down it is NULL
    private final int filled;
    private final ColumnReader reader;
    // the entries not passed: an element, or one that stands for an empty or a NULL list
    private long entries;
    private boolean passed;
    // the lists after this one
    private long rows;

    /** At the first of the {@code rows} lists, at least one, that {@code entries} entries of {@code reader} hold. */
    ListValues(final MessageType schema, final ColumnReader reader, final long entries, final long rows) {
        final ColumnDescriptor column = reader.getDescriptor();
        this.reader = reader;
        this.entries = entries;
        this.rows = rows - 1L;
        // the path is the list, what repeats in it and, unless that is the element itself, the element
        filled = schema.getMaxDefinitionLevel(column.getPath()[0], column.getPath()[1]);
        check();
    }

    /** True when this list was read, or passed, to its end. */
    boolean isPassed() {
        return passed;
    }

    /** Moves to the next row's list, past what is unread of this one; there is a next one. */
    void next() {
        while (!passed) {
            if (isElement()) {
                reader.skip();
            }
            pass();
        }
        rows--;
        passed = false;
        check();
    }

    /**
     * Reads the list, once, to value {@code i} of {@code out}. Returns the bytes its elements take; when they are more
     * than {@code maxBytes} the rest of the list is left unread, and the value is not to be used.
     */
    long read(final Vector out, final int i, final long maxBytes) {
        final int level = reader.getCurrentDefinitionLevel();
        if (level < filled) {
            if (level == filled - 1) {
                out.startArray(i);
            } else {
                out.setNull(i);
            }
            pass();
            return 0L;
        }
        out.startArray(i);
        long bytes = 0L;
        while (!passed && bytes <= maxBytes) {
            if (out.type == CdbType.DOUBLE_ARRAY) {
                out.appendDouble(i, isElement() ? reader.getDouble() : Double.NaN);
            } else {
                out.appendLong(i, isElement() ? reader.getLong() : Vector.NULL_LONG);
            }
            bytes += Long.BYTES;
            pass();
        }
        return bytes;
    }

    // a list takes one entry at least, and the last list of the group its last entry
    private void check() {
        if (entries <= rows) {
            throw new IllegalStateException("list column has fewer entries than its row group has rows left [column="
                    + reader.getDescriptor().getPath()[0] + ", entries=" + entries + ", rows=" + (rows + 1L) + ']');
        }
    }

    // false for a NULL element, and for the entry of an empty or a NULL list
    private boolean isElement() {
        return reader.getCurrentDefinitionLevel() == reader.getDescriptor().getMaxDefinitionLevel();
    }

    private void pass() {
        entries--;
        reader.consume();
        passed = entries == 0L || reader.getCurrentRepetitionLevel() == 0;
        if (passed && rows == 0L && entries != 0L) {
            throw new IllegalStateException("list column has entries past its row group's rows [column="
                    + reader.getDescriptor().getPath()[0] + ", entries=" + entries + ']');
        }
    }
}
