package dev.marregui.cdb.internal.parquet;

import java.io.IOException;

import org.apache.parquet.column.Dictionary;
import org.apache.parquet.column.values.ValuesReader;

import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Reads the values of a flat column of numbers, times, booleans or UUIDs in runs: one loop for each step of a run, with
 * the column's form chosen outside it. The numbers of a dictionary are made cdb's once, and its codes look them up.
 */
final class FixedValues {

    // the codes of a run, then what is read for them; one entry for each row, unset for a NULL
    private final int[] codes = new int[Page.CAPACITY];
    private final FileColumn column;
    // the dictionary's numbers as cdb's, in the array of the column's kind; null with no dictionary
    private final double[] dictionaryDoubles;
    private final long[] dictionaryLongs;
    private final double[] doubles;
    private final String file;
    private final long[] longs;
    private final ChunkPages pages;
    private final boolean[] present = new boolean[Page.CAPACITY];
    // the codes of numbers cdb cannot hold, which fail the row that uses them; null when there are none
    private boolean[] refused;

    FixedValues(final String file, final FileColumn column, final ChunkPages pages) {
        this.file = file;
        this.column = column;
        this.pages = pages;
        final boolean isLong = column.isLong();
        final boolean isDouble = column.isDouble();
        longs = isLong ? new long[Page.CAPACITY] : null;
        doubles = isDouble ? new double[Page.CAPACITY] : null;
        final Dictionary dictionary = pages.dictionary();
        final int size = dictionary == null ? 0 : dictionary.getMaxId() + 1;
        dictionaryLongs = isLong && dictionary != null ? new long[size] : null;
        dictionaryDoubles = isDouble && dictionary != null ? new double[size] : null;
        for (int code = 0; code < size && (isLong || isDouble); code++) {
            try {
                if (isLong) {
                    dictionaryLongs[code] = column.longOf(dictionary, code);
                } else {
                    dictionaryDoubles[code] = column.doubleOf(dictionary, code);
                }
            } catch (final ArithmeticException | IllegalArgumentException _) {
                if (refused == null) {
                    refused = new boolean[size];
                }
                refused[code] = true;
            }
        }
    }

    /** Reads the next {@code rows} rows, at most a page's, to the front of {@code out}. */
    void read(final Vector out, final int rows) throws IOException {
        int row = 0;
        while (row < rows) {
            final int run = Math.min(rows - row, pages.left());
            for (int i = 0; i < run; i++) {
                present[i] = pages.isPresent();
            }
            try {
                if (longs != null) {
                    readLongs(run);
                    for (int i = 0; i < run; i++) {
                        if (present[i]) {
                            out.setLong(row + i, longs[i]);
                        } else {
                            out.setNull(row + i);
                        }
                    }
                } else if (doubles != null) {
                    readDoubles(run);
                    for (int i = 0; i < run; i++) {
                        if (present[i]) {
                            out.setDouble(row + i, doubles[i]);
                        } else {
                            out.setNull(row + i);
                        }
                    }
                } else {
                    readOthers(out, row, run);
                }
            } catch (final ArithmeticException | IllegalArgumentException failure) {
                throw column.refused(file, failure);
            }
            row += run;
        }
    }

    private void readCodes(final int run) {
        final ValuesReader values = pages.values();
        for (int i = 0; i < run; i++) {
            if (present[i]) {
                codes[i] = values.readValueDictionaryId();
            }
        }
        if (refused != null) {
            for (int i = 0; i < run; i++) {
                if (present[i] && refused[codes[i]]) {
                    // fails as it did when the dictionary was read
                    if (longs != null) {
                        column.longOf(pages.dictionary(), codes[i]);
                    } else {
                        column.doubleOf(pages.dictionary(), codes[i]);
                    }
                }
            }
        }
    }

    private void readDoubles(final int run) {
        if (!pages.isCoded()) {
            column.readDoubles(pages.values(), present, doubles, run);
            return;
        }
        readCodes(run);
        for (int i = 0; i < run; i++) {
            if (present[i]) {
                doubles[i] = dictionaryDoubles[codes[i]];
            }
        }
    }

    private void readLongs(final int run) {
        if (!pages.isCoded()) {
            column.readLongs(pages.values(), present, longs, run);
            return;
        }
        readCodes(run);
        for (int i = 0; i < run; i++) {
            if (present[i]) {
                longs[i] = dictionaryLongs[codes[i]];
            }
        }
    }

    // booleans and UUIDs, which a dictionary's decoder looks up itself
    private void readOthers(final Vector out, final int row, final int run) {
        final ValuesReader values = pages.values();
        if (column.form() == FileColumn.Form.BOOLEAN) {
            for (int i = 0; i < run; i++) {
                if (present[i]) {
                    out.setBoolean(row + i, values.readBoolean());
                } else {
                    out.setNull(row + i);
                }
            }
            return;
        }
        for (int i = 0; i < run; i++) {
            if (present[i]) {
                FileColumn.uuid(values.readBytes(), out, row + i);
            } else {
                out.setNull(row + i);
            }
        }
    }
}
