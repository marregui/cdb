package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.ByteBuffer;

import org.apache.parquet.column.Dictionary;
import org.apache.parquet.column.values.ValuesReader;
import org.apache.parquet.io.api.Binary;

import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Reads the values of a flat column of texts or binaries in runs. Some rows are read ahead of the page they go to, as
 * only their lengths say how many it takes: {@link #ready} says how many, {@link #bytes} what each would add to it, and
 * {@link #read} moves past them. A text of the column's dictionary is checked once.
 */
final class TextValues {

    // the values read ahead stop here: enough short ones for a whole page, and little where each is an array of its
    // own; a sizing hint
    private static final long AHEAD_BYTES = 64L << 10;

    // per code of the dictionary, true once its text was found to be one cdb holds
    private final boolean[] checked;
    // per row read ahead its code, where they are codes; the key of it where the texts are set as keys
    private final int[] codes = new int[Page.CAPACITY];
    private final FileColumn column;
    private final Dictionary dictionary;
    private final String file;
    private final Json json;
    // the dictionary's texts by key, null when the values are set as bytes
    private final TextDictionary keyed;
    // per row read ahead the bytes it adds to a page
    private final int[] lengths = new int[Page.CAPACITY];
    private final ChunkPages pages;
    private final boolean[] present = new boolean[Page.CAPACITY];
    // per row read ahead its value, where they are no codes
    private final Binary[] values = new Binary[Page.CAPACITY];
    // whether the rows read ahead are codes
    private boolean coded;
    // why the row after those read ahead cannot be read, null when it was not tried: thrown once it is the next, as
    // one before it may be refused first
    private Exception damage;
    private int end;
    private int next;

    /** The values of {@code column} in {@code pages}, those {@code keyed} holds set as its keys; it may be null. */
    TextValues(
            final String file,
            final FileColumn column,
            final ChunkPages pages,
            final TextDictionary keyed,
            final Json json
    ) {
        this.file = file;
        this.column = column;
        this.pages = pages;
        this.keyed = keyed;
        this.json = json;
        dictionary = pages.dictionary();
        checked = dictionary == null ? null : new boolean[dictionary.getMaxId() + 1];
    }

    /** The bytes that the row {@code row} after the next, one that is {@link #ready}, adds to a page. */
    int bytes(final int row) {
        return lengths[next + row];
    }

    /** Reads the next {@code rows} rows, all {@link #ready}, to {@code out} from row {@code at} on. */
    void read(final Vector out, final int at, final int rows) {
        try {
            for (int i = 0; i < rows; i++) {
                final int from = next + i;
                if (!present[from]) {
                    out.setNull(at + i);
                } else if (!coded) {
                    set(out, at + i, values[from], false);
                } else if (keyed != null) {
                    out.setSymbol(at + i, keyed, codes[from]);
                } else {
                    set(out, at + i, dictionary.decodeToBinary(codes[from]), checked[codes[from]]);
                    checked[codes[from]] = true;
                }
            }
        } catch (final IllegalArgumentException failure) {
            throw column.refused(file, failure);
        }
        next += rows;
    }

    /** How many of the next rows are read ahead, at least one; there is a next row. Fails when that one is damaged. */
    int ready() throws IOException {
        if (next == end) {
            readAhead();
        }
        return end - next;
    }

    private void readAhead() throws IOException {
        if (damage instanceof final IOException failure) {
            throw failure;
        }
        if (damage instanceof final RuntimeException failure) {
            throw failure;
        }
        final int most = Math.min(pages.left(), Page.CAPACITY);
        final ValuesReader reader = pages.values();
        coded = pages.isCoded();
        next = 0;
        end = 0;
        long bytes = 0L;
        try {
            while (end < most && bytes < AHEAD_BYTES) {
                bytes += readAhead(reader, end);
                end++;
            }
        } catch (final IOException | RuntimeException failure) {
            if (end == 0) {
                throw failure;
            }
            damage = failure;
        }
    }

    // reads the page's next row to entry i; the bytes of its own that it takes, none for a code
    private int readAhead(final ValuesReader reader, final int i) throws IOException {
        present[i] = pages.isPresent();
        lengths[i] = 0;
        if (!present[i]) {
            return 0;
        }
        if (!coded) {
            values[i] = reader.readBytes();
            lengths[i] = values[i].length();
            return lengths[i];
        }
        final int code = reader.readValueDictionaryId();
        if (keyed == null) {
            codes[i] = code;
            lengths[i] = dictionary.decodeToBinary(code).length();
        } else {
            codes[i] = keyed.keyOfCode(code);
        }
        return 0;
    }

    // sets a value that cdb holds: a text must be UTF-8, and one of a JSON column JSON
    private void set(final Vector out, final int i, final Binary value, final boolean known) {
        if (column.form() == FileColumn.Form.BINARY) {
            out.setBinary(i, value.getBytesUnsafe());
            return;
        }
        final ByteBuffer view = value.toByteBuffer();
        final boolean viewed = view.hasArray();
        final byte[] utf8 = viewed ? view.array() : value.getBytesUnsafe();
        final int from = viewed ? view.arrayOffset() + view.position() : 0;
        final int length = value.length();
        if (!known) {
            if (!FileColumn.isUtf8(utf8, from, length)) {
                throw new IllegalArgumentException("text is not UTF-8");
            }
            if (column.form() == FileColumn.Form.JSON && json.invalidAt(utf8, from, from + length) != Json.VALID) {
                throw new IllegalArgumentException("text is not JSON");
            }
        }
        out.setText(i, utf8, from, length);
    }
}
