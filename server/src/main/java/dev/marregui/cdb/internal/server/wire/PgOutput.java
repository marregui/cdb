package dev.marregui.cdb.internal.server.wire;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;

import org.jetbrains.annotations.TestOnly;

/**
 * The backend messages of one PostgreSQL connection, framed into one buffer: {@link #begin} writes a message's type
 * and room for its length, {@link #end} fills the length in. The buffer goes to the socket at {@link #flush}, and at
 * the end of a message once it holds {@link #SEND_BYTES}, so a large result streams rather than piling up. A DataRow's
 * values are written in place, each after its byte length, with no array per value. A message left unfinished, as by a
 * value that failed, is dropped by the next {@link #begin}. One connection's thread only.
 */
public final class PgOutput {

    /** A sizing choice, not measured: a result is sent in pieces of about this size between flushes. */
    private static final int SEND_BYTES = 64 << 10;
    /**
     * The most handed to the socket at once, as much as a TLS record carries: each piece taken starts
     * {@link #stalledNanos} again. A full socket takes the next piece only once its client has read a good part of the
     * buffers between them, 110 to 600 KB measured over loopback on Linux and macOS, so a smaller piece would not
     * tell a slower client from one that reads nothing.
     */
    private static final int WRITE_BYTES = 16 << 10;
    private static final HexFormat HEX = HexFormat.of();
    private static final int INITIAL_BYTES = 8 << 10;
    /** A sizing choice: longer than nearly every number, timestamp and symbol, so one copy takes the whole text. */
    static final int BULK_CHARS = 256;
    /**
     * A sizing choice, not measured: a buffer grown past this by one large message goes back to {@link #INITIAL_BYTES}
     * once sent, so an idle connection does not keep its largest row's memory.
     */
    private static final int SHRINK_BYTES = 1 << 20;
    // the largest array every JVM allocates
    private static final int MAX_BYTES = Integer.MAX_VALUE - 8;

    private final OutputStream out;
    // formats one number or timestamp at a time: append(long) and append(double) write into it without a String
    private final StringBuilder scratch = new StringBuilder(32);
    // a text's next chars, copied out of it at once: charAt checks its index and its text's coder at every char
    private final char[] bulk = new char[BULK_CHARS];
    private byte[] buffer = new byte[INITIAL_BYTES];
    // the bytes the socket took, in all
    private long sent;
    private int size;
    // how much of the buffer the socket took: more than 0 only while it is sent, and after a send that failed
    private int taken;
    private int start = -1;
    // whether a piece is with the socket and since when: written by the connection's thread, the time before the flag,
    // and read by the server's deadline thread, the flag first; both stay as they were after a write that failed
    private volatile boolean writing;
    private volatile long writingSinceNanos;

    public PgOutput(final OutputStream out) {
        this.out = out;
    }

    /** Starts a message of {@code type}, in the place of one that was begun and never ended. */
    public PgOutput begin(final char type) {
        if (start >= 0) {
            size = start - 1;
        }
        int8(type);
        start = size;
        return int32(0);
    }

    /** Ends the message begun last, sending what is buffered once it is large. */
    public void end() throws IOException {
        put32(start, size - start);
        start = -1;
        if (size >= SEND_BYTES) {
            send();
        }
    }

    public PgOutput int8(final int value) {
        ensure(1);
        buffer[size++] = (byte) value;
        return this;
    }

    public PgOutput int16(final int value) {
        ensure(2);
        buffer[size++] = (byte) (value >>> 8);
        buffer[size++] = (byte) value;
        return this;
    }

    public PgOutput int32(final int value) {
        ensure(4);
        buffer[size++] = (byte) (value >>> 24);
        buffer[size++] = (byte) (value >>> 16);
        buffer[size++] = (byte) (value >>> 8);
        buffer[size++] = (byte) value;
        return this;
    }

    PgOutput int64(final long value) {
        ensure(8);
        put32(size, (int) (value >>> 32));
        put32(size + 4, (int) value);
        size += 8;
        return this;
    }

    /** {@code value}'s IEEE 754 bits as {@link java.nio.ByteBuffer#putDouble} writes them, a NaN's payload kept. */
    PgOutput float8(final double value) {
        return int64(Double.doubleToRawLongBits(value));
    }

    /**
     * A value of {@code text} in UTF-8 after its byte length, as a DataRow carries it; an unpaired surrogate becomes
     * {@code ?}, as {@link String#getBytes(java.nio.charset.Charset)} writes it.
     */
    PgOutput text(final CharSequence text) {
        final int length = text.length();
        ensure(4L + length);
        final int at = size;
        size += 4;
        int i = asciiPrefix(text, length);
        if (i < length) {
            // three bytes per char at most: a surrogate pair is four bytes for two chars
            ensure(3L * (length - i));
            while (i < length) {
                i = utf8(text, i, length);
            }
        }
        put32(at, size - at - 4);
        return this;
    }

    /**
     * A value of {@code bytes} in PostgreSQL's text form, {@code \x} and two lowercase hex digits a byte, after its
     * length.
     */
    PgOutput hex(final byte[] bytes) {
        final long length = 2L + 2L * bytes.length;
        ensure(Integer.BYTES + length);
        // what ensure let through is an int
        int32(Math.toIntExact(length)).int8('\\').int8('x');
        for (final byte value : bytes) {
            buffer[size++] = (byte) HEX.toHighHexDigit(value);
            buffer[size++] = (byte) HEX.toLowHexDigit(value);
        }
        return this;
    }

    /** Starts a value whose byte length is known at its {@link #endValue} only; returns what that takes. */
    int beginValue() {
        final int at = size;
        int32(0);
        return at;
    }

    PgOutput endValue(final int at) {
        put32(at, size - at - Integer.BYTES);
        return this;
    }

    /** {@code text}, which is ASCII, with no length: a part of a value between {@link #beginValue} and its end. */
    PgOutput ascii(final CharSequence text) {
        final int length = text.length();
        ensure(length);
        for (int i = 0; i < length; i++) {
            buffer[size++] = (byte) text.charAt(i);
        }
        return this;
    }

    /**
     * An empty builder to format one number into before {@link #text} or {@link #ascii}; this connection's, valid until
     * the next call.
     */
    StringBuilder scratch() {
        scratch.setLength(0);
        return scratch;
    }

    /** {@code text} in UTF-8, then a zero byte; one inside it would end it early and is sent as U+FFFD. */
    public PgOutput cstring(final String text) {
        bytes(text.replace('\0', '\uFFFD').getBytes(StandardCharsets.UTF_8));
        return int8(0);
    }

    public PgOutput bytes(final byte[] bytes) {
        ensure(bytes.length);
        System.arraycopy(bytes, 0, buffer, size, bytes.length);
        size += bytes.length;
        return this;
    }

    /** Sends everything buffered. */
    public void flush() throws IOException {
        send();
        out.flush();
    }

    /**
     * How many bytes the socket took so far. A send that failed adds the pieces taken before the one that failed, and
     * none of that one, whatever part of it went out.
     */
    public long sent() {
        return sent + taken;
    }

    /**
     * How long the socket has taken nothing of what is being sent, 0 when nothing is; from any thread. Each piece the
     * socket takes starts the time again, so it grows for a client that has stopped reading, and for one that takes
     * long to read what the buffers between them hold.
     */
    public long stalledNanos() {
        return writing ? Math.max(0L, System.nanoTime() - writingSinceNanos) : 0L;
    }

    /** Whether the socket has what it was given whole: false after a write that failed part of the way. */
    public boolean isIntact() {
        return !writing;
    }

    /** How many bytes were written here so far: a message is sent whole once {@link #sent} reaches its end. */
    public long written() {
        return sent + size;
    }

    /** The buffer's length now. */
    @TestOnly
    int capacity() {
        return buffer.length;
    }

    // between whole messages only (end sends after closing its message), so nothing buffered is lost to the shrink
    private void send() throws IOException {
        while (taken < size) {
            final int piece = Math.min(WRITE_BYTES, size - taken);
            writingSinceNanos = System.nanoTime();
            writing = true;
            out.write(buffer, taken, piece);
            taken += piece;
        }
        writing = false;
        sent += size;
        size = 0;
        taken = 0;
        if (buffer.length > SHRINK_BYTES) {
            buffer = new byte[INITIAL_BYTES];
        }
    }

    // writes the chars of text before its first non-ASCII one, room for them ensured; returns that one's index, or the
    // length
    private int asciiPrefix(final CharSequence text, final int length) {
        for (int from = 0; from < length; from += BULK_CHARS) {
            final int n = Math.min(BULK_CHARS, length - from);
            text.getChars(from, from + n, bulk, 0);
            int seen = 0;
            for (int i = 0; i < n; i++) {
                seen |= bulk[i];
                buffer[size + i] = (byte) bulk[i];
            }
            if (seen >= 0x80) {
                int ascii = 0;
                while (bulk[ascii] < 0x80) {
                    ascii++;
                }
                size += ascii;
                return from + ascii;
            }
            size += n;
        }
        return length;
    }

    // the char at i, with the one after it for a surrogate pair, in UTF-8; returns the index of the next char
    private int utf8(final CharSequence text, final int i, final int length) {
        final char c = text.charAt(i);
        if (c < 0x80) {
            buffer[size++] = (byte) c;
        } else if (c < 0x800) {
            buffer[size++] = (byte) (0xC0 | c >> 6);
            buffer[size++] = (byte) (0x80 | c & 0x3F);
        } else if (!Character.isSurrogate(c)) {
            buffer[size++] = (byte) (0xE0 | c >> 12);
            buffer[size++] = (byte) (0x80 | c >> 6 & 0x3F);
            buffer[size++] = (byte) (0x80 | c & 0x3F);
        } else if (Character.isHighSurrogate(c) && i + 1 < length && Character.isLowSurrogate(text.charAt(i + 1))) {
            final int code = Character.toCodePoint(c, text.charAt(i + 1));
            buffer[size++] = (byte) (0xF0 | code >> 18);
            buffer[size++] = (byte) (0x80 | code >> 12 & 0x3F);
            buffer[size++] = (byte) (0x80 | code >> 6 & 0x3F);
            buffer[size++] = (byte) (0x80 | code & 0x3F);
            return i + 2;
        } else {
            buffer[size++] = '?';
        }
        return i + 1;
    }

    private void put32(final int at, final int value) {
        buffer[at] = (byte) (value >>> 24);
        buffer[at + 1] = (byte) (value >>> 16);
        buffer[at + 2] = (byte) (value >>> 8);
        buffer[at + 3] = (byte) value;
    }

    private void ensure(final long more) {
        if (size + more > buffer.length) {
            final long needed = size + more;
            if (needed > MAX_BYTES) {
                throw new IllegalStateException("message over the buffer limit [bytes=" + needed + ']');
            }
            buffer = Arrays.copyOf(buffer, (int) Math.min(Math.max((long) buffer.length * 2, needed), MAX_BYTES));
        }
    }
}
