package dev.marregui.cdb.internal.store;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonLookup;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.vector.TextValues;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Computes the generated columns of one table definition as a row ends: each value is what a query's {@code CAST} of
 * the column's lookup gives on the row's document, by the same {@link JsonLookup} and {@link TextValues}. A path that
 * names nothing, a NULL document and a text its type does not read give NULL, and so does, in a JSON column, a text
 * that is not JSON, which {@code CAST} refuses. A LONG column gives NULL for a text with a blank or a {@code +} at an
 * end ({@link TextValues#toBareLong}), which {@code CAST} reads: the rows a table has were computed so, and nothing
 * tells an older column from a new one. A BOOLEAN column that is never NULL ({@link ColumnDef#nullAsFalse})
 * reads every text other than {@code true} as false, as it did when it was made. One writer's, not safe for concurrent
 * use.
 */
final class GeneratedColumns {

    private final TableDef def;
    // per generated column, in the order of the definition: its index, its source's and its lookup
    private final int[] targets;
    private final int[] sources;
    private final JsonLookup[] lookups;
    private final AsciiSpan text = new AsciiSpan();
    // checks a text on its way into a JSON column
    private final Json json = new Json();
    private byte[] document = new byte[0];

    GeneratedColumns(final TableDef def) {
        this.def = def;
        final List<ColumnDef> columns = def.columns();
        final int n = (int) columns.stream().map(ColumnDef::generated).filter(Objects::nonNull).count();
        targets = new int[n];
        sources = new int[n];
        lookups = new JsonLookup[n];
        int at = 0;
        for (int c = 0; c < columns.size(); c++) {
            final Generated generated = columns.get(c).generated();
            if (generated != null) {
                targets[at] = c;
                sources[at] = def.columnIndex(generated.source());
                lookups[at++] = new JsonLookup(generated.path(), generated.asText());
            }
        }
    }

    TableDef def() {
        return def;
    }

    /** Sets every generated column of row {@code row}, whose other columns are set. */
    void fill(final RowBlock rows, final int row) {
        int loaded = -1;
        int length = -1;
        for (int g = 0; g < targets.length; g++) {
            if (sources[g] != loaded) {
                loaded = sources[g];
                length = rows.valueLength(loaded, row);
                if (length > document.length) {
                    document = new byte[Math.max(length, (int) Math.min(Integer.MAX_VALUE - 8, 2L * document.length))];
                }
                if (length >= 0) {
                    rows.copyValue(loaded, row, document, 0);
                }
            }
            final JsonLookup lookup = lookups[g];
            if (length < 0 || !lookup.find(document, 0, length)) {
                rows.setNull(targets[g], row);
            } else {
                set(rows, targets[g], row, lookup.bytes(), lookup.start(), lookup.length());
            }
        }
    }

    private void set(
            final RowBlock rows,
            final int c,
            final int row,
            final byte[] utf8,
            final int from,
            final int length
    ) {
        switch (rows.types[c]) {
            case LONG -> rows.setLong(c, row, TextValues.toBareLong(text.of(utf8, from, length)));
            case TIMESTAMP, TIMESTAMP_NS ->
                    rows.setLong(c, row, TextValues.toLong(text.of(utf8, from, length), rows.types[c]));
            case DOUBLE -> rows.setDouble(c, row, TextValues.toJavaDouble(text.of(utf8, from, length).toString()));
            case BOOLEAN -> {
                text.of(utf8, from, length);
                if (def.columns().get(c).nullAsFalse()) {
                    rows.setBoolean(c, row, TextValues.toBoolean(text));
                } else {
                    final byte bits = TextValues.readBoolean(text);
                    if (bits == Vector.NULL_BOOLEAN) {
                        rows.setNull(c, row);
                    } else {
                        rows.setBoolean(c, row, bits == 1);
                    }
                }
            }
            case UUID -> {
                text.of(utf8, from, length);
                if (Uuids.isText(text)) {
                    rows.setUuid(c, row, Uuids.high(text), Uuids.low(text));
                } else {
                    rows.setNull(c, row);
                }
            }
            case SYMBOL, VARCHAR -> rows.setText(c, row, utf8, from, length);
            case JSON -> {
                if (json.invalidAt(utf8, from, from + length) == Json.VALID) {
                    rows.setText(c, row, utf8, from, length);
                } else {
                    rows.setNull(c, row);
                }
            }
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw new IllegalStateException(
                    "no definition generates an array or a BINARY value [type=" + rows.types[c] + ']');
        }
    }

    /**
     * Bytes read as characters, one each: ASCII as it is, and a byte of a longer UTF-8 sequence as a character no
     * number, timestamp, UUID or BOOLEAN has, so such a text reads as the text itself would.
     */
    private static final class AsciiSpan implements CharSequence {

        private byte[] bytes;
        private int from;
        private int length;

        private AsciiSpan of(final byte[] source, final int start, final int count) {
            bytes = source;
            from = start;
            length = count;
            return this;
        }

        @Override
        public char charAt(final int index) {
            Objects.checkIndex(index, length);
            return (char) (bytes[from + index] & 0xff);
        }

        @Override
        public int length() {
            return length;
        }

        @Override
        public CharSequence subSequence(final int start, final int end) {
            Objects.checkFromToIndex(start, end, length);
            return new AsciiSpan().of(bytes, from + start, end - start);
        }

        @Override
        public String toString() {
            return new String(bytes, from, length, StandardCharsets.ISO_8859_1);
        }
    }
}
