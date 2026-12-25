package dev.marregui.cdb.internal.catalog;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.ExternalFile;

/**
 * The records of a CSV file as RFC 4180 writes them, one at a time: fields apart by commas, a field in double quotes
 * may hold commas, line breaks and doubled quotes, a record ends in LF, CR LF or the end of the file. A UTF-8 byte
 * order mark at the start is skipped. A quote anywhere else is refused rather than guessed at.
 */
final class CsvRecords implements Closeable {

    // the most bytes one record takes, its quoted line breaks included: the size of a request body the server takes by
    // default; it bounds what one missing closing quote makes the reader hold
    static final int MAX_RECORD_BYTES = 1 << 20;
    private static final int BUFFER_BYTES = 1 << 16;
    private static final int END = -1;

    private final byte[] buffer = new byte[BUFFER_BYTES];
    private final ExternalFile.Opened file;
    private final String name;
    private int count;
    private byte[] data = new byte[1024];
    private int[] ends = new int[16];
    private int length;
    private int limit;
    // the lines the current record starts on, and the reader is on
    private long line;
    private long lineAhead = 1;
    private int position;
    private boolean[] quoted = new boolean[16];
    private int recordBytes;
    private long totalBytes;

    private CsvRecords(final ExternalFile.Opened file, final String name) {
        this.file = file;
        this.name = name;
    }

    @Override
    public void close() throws IOException {
        file.close();
    }

    /** The bytes of every field of the record, unquoted, one after the other. */
    byte[] data() {
        return data;
    }

    /** Where field {@code i} ends in {@link #data}. */
    int end(final int i) {
        return ends[i];
    }

    /** The number of fields of the record. */
    int fields() {
        return count;
    }

    /** The line the record starts on, from 1. */
    long line() {
        return line;
    }

    /** Moves to the next record; false at the end of the file. */
    boolean next() throws IOException {
        if (position == limit && !fill()) {
            return false;
        }
        line = lineAhead;
        count = 0;
        length = 0;
        recordBytes = 0;
        boolean more = true;
        while (more) {
            more = field();
        }
        totalBytes += recordBytes;
        return true;
    }

    /** Opens {@code file} at its first record. */
    static CsvRecords open(final ExternalFile file) throws IOException {
        final CsvRecords records = new CsvRecords(file.open(), file.name());
        try {
            records.skipByteOrderMark();
            return records;
        } catch (final IOException | RuntimeException | Error failure) {
            try {
                records.close();
            } catch (final IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** True when field {@code i} was in quotes. */
    boolean quoted(final int i) {
        return quoted[i];
    }

    /** Where field {@code i} starts in {@link #data}. */
    int start(final int i) {
        return i == 0 ? 0 : ends[i - 1];
    }

    /** The bytes the records read so far took. */
    long totalBytes() {
        return totalBytes;
    }

    private void append(final int b) {
        if (length == data.length) {
            // at most MAX_RECORD_BYTES bytes are appended, so the length cannot overflow
            data = Arrays.copyOf(data, length * 2);
        }
        data[length++] = (byte) b;
    }

    // true when a comma ends the field
    private boolean field() throws IOException {
        int b = read();
        final boolean inQuotes = b == '"';
        if (inQuotes) {
            b = quotedField();
        } else {
            while (b != ',' && b != '\n' && b != '\r' && b != END) {
                if (b == '"') {
                    throw malformed("with a quote inside an unquoted field");
                }
                append(b);
                b = read();
            }
        }
        if (count == ends.length) {
            ends = Arrays.copyOf(ends, count * 2);
            quoted = Arrays.copyOf(quoted, count * 2);
        }
        ends[count] = length;
        quoted[count] = inQuotes;
        count++;
        if (b == '\r') {
            b = read();
            if (b != '\n' && b != END) {
                throw malformed("with a carriage return and no line feed");
            }
        }
        if (b == '\n') {
            lineAhead++;
        }
        return b == ',';
    }

    private boolean fill() throws IOException {
        position = 0;
        limit = 0;
        final int read = file.channel().read(ByteBuffer.wrap(buffer));
        if (read <= 0) {
            return false;
        }
        limit = read;
        return true;
    }

    private CdbException malformed(final String what) {
        return new CdbException("cannot read CSV record " + what + " [file=" + name + ", line=" + line + ']', -1);
    }

    // the byte after the closing quote
    private int quotedField() throws IOException {
        while (true) {
            int b = read();
            if (b == '"') {
                b = read();
                if (b != '"') {
                    if (b != ',' && b != '\n' && b != '\r' && b != END) {
                        throw malformed("with text after a closing quote");
                    }
                    return b;
                }
            } else if (b == END) {
                throw malformed("without its closing quote");
            } else if (b == '\n') {
                lineAhead++;
            }
            append(b);
        }
    }

    private int read() throws IOException {
        if (position == limit && !fill()) {
            return END;
        }
        if (++recordBytes > MAX_RECORD_BYTES) {
            throw new CdbException("cannot read CSV record longer than the limit [file=" + name + ", line=" + line
                    + ", limitBytes=" + MAX_RECORD_BYTES + ']', -1);
        }
        return buffer[position++] & 0xFF;
    }

    private void skipByteOrderMark() throws IOException {
        final ByteBuffer start = ByteBuffer.wrap(buffer);
        while (start.position() < 3 && file.channel().read(start) >= 0) {
            // a read may give fewer bytes than the mark takes
        }
        limit = start.position();
        if (limit >= 3 && (buffer[0] & 0xFF) == 0xEF && (buffer[1] & 0xFF) == 0xBB && (buffer[2] & 0xFF) == 0xBF) {
            position = 3;
        }
    }
}
