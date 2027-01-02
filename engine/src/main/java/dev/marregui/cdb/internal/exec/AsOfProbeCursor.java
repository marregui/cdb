package dev.marregui.cdb.internal.exec;

import java.util.List;

import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * One frame of an ASOF join's left rows, which ascend by time, each with the right row an {@link AsOfTable} finds for
 * it. The left's vectors are passed on, not copied, unless the right gives texts, whose bytes bound a page. A column
 * nobody reads is left unwritten. Where a left row has a value out of its type's range, the rows before it come first,
 * and the error when the next is asked for.
 */
final class AsOfProbeCursor implements Cursor {

    private final List<Field> fields;
    private final AsOfTable.Finder finder;
    private final Cursor left;
    private final RangedInput lefts;
    // the output columns read above the join, of each side
    private final int[] leftColumns;
    private final int[] rightColumns;
    // null unless the right gives texts
    private final RowsPacker packer;
    // each right page's columns of rightColumns, for the packer
    private final Page[] packed;
    private final int[] rowOf = new int[Page.CAPACITY];
    private final AsOfTable table;
    // the vectors of the right columns nobody reads, shared by the pages handed out as nothing is written to them
    private final Vector[] unread;
    private Page leftPage;
    private int leftRow;

    AsOfProbeCursor(
            final Cursor left,
            final AsOfTable table,
            final List<Field> fields,
            final int[] leftColumns,
            final int[] rightColumns
    ) {
        this.left = left;
        lefts = new RangedInput(left);
        this.table = table;
        this.fields = fields;
        this.leftColumns = leftColumns;
        this.rightColumns = rightColumns;
        finder = table.finder();
        final int width = left.fields().size();
        boolean texts = false;
        for (final int column : rightColumns) {
            texts |= fields.get(width + column).type().isText() || fields.get(width + column).type().isVariable();
        }
        packer = texts ? new RowsPacker(fields) : null;
        packed = texts ? new Page[table.pageCount()] : null;
        unread = new Vector[fields.size() - width];
        if (!texts) {
            for (int c = 0; c < unread.length; c++) {
                unread[c] = Vector.of(fields.get(width + c).type(), Page.CAPACITY);
            }
        }
    }

    @Override
    public List<Field> fields() {
        return fields;
    }

    @Override
    public Page next() {
        if (packer != null) {
            return nextPacked();
        }
        final Page page = left.next();
        if (page == null) {
            return null;
        }
        final int size = page.size;
        for (int r = 0; r < size; r++) {
            rowOf[r] = finder.find(page, r);
        }
        final int width = page.columns.length;
        final Vector[] columns = new Vector[fields.size()];
        System.arraycopy(page.columns, 0, columns, 0, width);
        System.arraycopy(unread, 0, columns, width, unread.length);
        for (final int column : rightColumns) {
            final Vector out = Vector.of(fields.get(width + column).type(), Page.CAPACITY);
            for (int r = 0; r < size; r++) {
                final int row = rowOf[r];
                if (row == AsOfTable.NONE) {
                    out.setNull(r);
                } else {
                    out.copy(table.pageOf(row).columns[column], row & Rows.ROW_MASK, r);
                }
            }
            columns[width + column] = out;
        }
        return new Page(columns, size);
    }

    @Override
    public void close() {
        left.close();
    }

    // the joined rows copied into pages closed by their texts too
    private Page nextPacked() {
        while (!packer.isFull()) {
            if (leftPage == null || leftRow == leftPage.size) {
                leftPage = lefts.next();
                leftRow = 0;
                if (leftPage == null) {
                    return lefts.end(packer.flush());
                }
            }
            final int row = finder.find(leftPage, leftRow);
            packer.appendJoined(leftPage, leftRow++, row == AsOfTable.NONE ? null : packedPageOf(row),
                    row & Rows.ROW_MASK, leftColumns, rightColumns);
        }
        return packer.full();
    }

    private Page packedPageOf(final int row) {
        final int index = table.pageIndex(row);
        if (packed[index] == null) {
            final Page page = table.pageOf(row);
            final Vector[] columns = new Vector[rightColumns.length];
            for (int c = 0; c < columns.length; c++) {
                columns[c] = page.columns[rightColumns[c]];
            }
            packed[index] = new Page(columns, page.size);
        }
        return packed[index];
    }
}
