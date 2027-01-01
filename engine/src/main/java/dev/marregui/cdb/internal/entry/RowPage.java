package dev.marregui.cdb.internal.entry;

import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

/**
 * One page of a query's rows, read by column. {@code fields} are the query's columns, and {@code rows} holds one vector
 * for each, or none at all when it has no rows; {@code timestampIndex} is the column of the designated timestamp, -1
 * without one.
 */
public record RowPage(List<Field> fields, Page rows, int timestampIndex) {

    /** The most rows a page a query answers holds. */
    public static final int CAPACITY = Page.CAPACITY;

    public int columnCount() {
        return fields.size();
    }

    public String columnName(final int column) {
        return fields.get(column).name();
    }

    public CdbType type(final int column) {
        return fields.get(column).type();
    }

    public int rowCount() {
        return rows.size;
    }

    /** The values of {@code column}, of a page that has rows. */
    public PageColumn column(final int column) {
        return new PageColumn(rows.columns[column]);
    }
}
