package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Cast;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.partition.ExternalRows;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The rows of a CSV file under its header. An empty field without quotes is NULL; any other text is converted to its
 * column's type as {@code CAST} converts it, and one that does not convert ends the statement.
 */
public final class CsvRows implements ExternalRows {

    // the part of the file one read passes before it hands its rows out, whatever columns they need: it bounds the time
    // between two checks of the statement's cancel; four of the longest records
    private static final long READ_BYTES = 4L * CsvRecords.MAX_RECORD_BYTES;
    // the characters of a refused value a message repeats, enough to recognise it
    private static final int SHOWN_CHARS = 64;

    private final List<Field> fields;
    private final Json json = new Json();
    private final String name;
    // per field its place in a record, -1 for one that is not read
    private final int[] places;
    private final CsvRecords records;
    private final int width;

    private CsvRows(
            final CsvRecords records,
            final String name,
            final List<Field> fields,
            final int[] places,
            final int width
    ) {
        this.records = records;
        this.name = name;
        this.fields = fields;
        this.places = places;
        this.width = width;
    }

    /** The column names of {@code file}, from its first record. */
    public static List<String> header(final ExternalFile file) {
        try (final CsvRecords records = CsvRecords.open(file)) {
            return header(records, file.name());
        } catch (final IOException failure) {
            throw new CdbException("cannot read file [file=" + file.name() + ']', failure);
        }
    }

    @Override
    public void close() throws IOException {
        records.close();
    }

    @Override
    public boolean read(final Page page) throws IOException {
        final long stop = records.totalBytes() + READ_BYTES;
        while (!page.isFull() && records.totalBytes() < stop) {
            if (!records.next()) {
                return page.size > 0;
            }
            if (records.fields() != width) {
                throw new CdbException("cannot read CSV record with another number of fields than the header [file="
                        + name + ", line=" + records.line() + ", fields=" + records.fields() + ", header=" + width
                        + ']', -1);
            }
            for (int i = 0; i < places.length; i++) {
                if (places[i] >= 0) {
                    value(page.columns[i], page.size, i, places[i]);
                }
            }
            page.size++;
        }
        return true;
    }

    /** The rows of {@code file}: the {@code needed} ones of {@code fields}, found in the header by name. */
    static CsvRows open(final ExternalFile file, final List<Field> fields, final boolean[] needed) throws IOException {
        final CsvRecords records = CsvRecords.open(file);
        try {
            final List<String> header = header(records, file.name());
            final int[] places = new int[fields.size()];
            Arrays.fill(places, -1);
            for (int i = 0; i < places.length; i++) {
                for (int c = 0; needed[i] && places[i] < 0 && c < header.size(); c++) {
                    if (header.get(c).equalsIgnoreCase(fields.get(i).name())) {
                        places[i] = c;
                    }
                }
            }
            return new CsvRows(records, file.name(), fields, places, header.size());
        } catch (final RuntimeException | IOException | Error failure) {
            try {
                records.close();
            } catch (final IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static List<String> header(final CsvRecords records, final String name) throws IOException {
        if (!records.next()) {
            throw new CdbException("cannot read CSV file without a header [file=" + name + ']', -1);
        }
        final List<String> names = new ArrayList<>(records.fields());
        for (int i = 0; i < records.fields(); i++) {
            final String column = text(records, i);
            if (column == null || column.isBlank()) {
                throw new CdbException("cannot read CSV column without a readable name [file=" + name + ", column="
                        + (i + 1) + ']', -1);
            }
            names.add(column);
        }
        return names;
    }

    // null when the bytes are not UTF-8
    private static String text(final CsvRecords records, final int field) {
        final int start = records.start(field);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(records.data(), start, records.end(field) - start)).toString();
        } catch (final CharacterCodingException _) {
            return null;
        }
    }

    private boolean isAscii(final int from, final int to) {
        final byte[] data = records.data();
        for (int i = from; i < to; i++) {
            if (data[i] < 0) {
                return false;
            }
        }
        return true;
    }

    private void value(final Vector out, final int row, final int field, final int place) {
        final int start = records.start(place);
        final int end = records.end(place);
        if (start == end && !records.quoted(place)) {
            out.setNull(row);
            return;
        }
        final boolean converted;
        if (out.type.isText()) {
            converted = (isAscii(start, end) || text(records, place) != null)
                    && (fields.get(field).type() != CdbType.JSON
                            || json.invalidAt(records.data(), start, end) == Json.VALID);
            if (converted) {
                out.setText(row, records.data(), start, end - start);
            }
        } else {
            final String text = text(records, place);
            converted = text != null && Cast.read(text, out, row);
        }
        if (!converted) {
            final String text = new String(records.data(), start, end - start, StandardCharsets.UTF_8);
            throw new CdbException("cannot convert CSV value [file=" + name + ", line=" + records.line()
                    + ", column=" + fields.get(field).name() + ", type=" + fields.get(field).type() + ", value="
                    + (text.length() > SHOWN_CHARS ? text.substring(0, SHOWN_CHARS) + "..." : text) + ']', -1);
        }
    }
}
