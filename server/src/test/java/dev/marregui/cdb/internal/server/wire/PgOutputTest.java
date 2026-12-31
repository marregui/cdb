package dev.marregui.cdb.internal.server.wire;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The PostgreSQL output buffer: a value's text written in place is the UTF-8 `String.getBytes` makes, after its byte
/// length, and a buffer a large row grew goes back to its first size once sent, so an idle connection keeps no
/// memory of its largest row.
class PgOutputTest {

    private static final int MIB = 1 << 20;
    /// Enough random strings to meet every encoding branch many times over; well under a second.
    private static final int STRINGS = 20_000;

    /// Text with every UTF-8 width, surrogate pairs and unpaired surrogates (a high one at the end, before a non-low
    /// char, a low one alone) is written as its length, then the bytes of `String.getBytes(UTF_8)`.
    @Test
    void writesTextAsTheUtf8OfGetBytes() throws IOException {
        final String high = String.valueOf((char) 0xD83D);
        final String low = String.valueOf((char) 0xDE00);
        // the last string holds each width's first and last char: 0x7F, 0x80, 0x7FF, 0x800, 0xFFFF
        final String edges = "" + (char) 0x7F + (char) 0x80 + (char) 0x7FF + (char) 0x800 + (char) 0xFFFF;
        for (final String text : new String[] {"", "plain", "café", "日本", high + low, high, low,
                high + "x", "x" + low + high, low + high, "a" + high + low + "b" + edges}) {
            assertThat(written(text)).as("text %s", text.codePoints().boxed().toList()).isEqualTo(expected(text));
        }
    }

    /// Random strings over the whole char range, surrogates included, are written as `String.getBytes(UTF_8)`
    /// writes them. The seed is printed and replayed through `cdb.pg.seed`.
    @Test
    void writesRandomTextAsTheUtf8OfGetBytes() throws IOException {
        final long seed = Long.getLong("cdb.pg.seed", System.nanoTime());
        System.out.println("PgOutputTest.writesRandomTextAsTheUtf8OfGetBytes seed=" + seed);
        final SplittableRandom random = new SplittableRandom(seed);
        for (int i = 0; i < STRINGS; i++) {
            final char[] chars = new char[random.nextInt(24)];
            for (int c = 0; c < chars.length; c++) {
                chars[c] = switch (random.nextInt(4)) {
                    case 0 -> (char) random.nextInt(0x80);
                    case 1 -> (char) random.nextInt(0x80, 0x800);
                    case 2 -> (char) random.nextInt(0xD800, 0xE000);
                    default -> (char) random.nextInt(0x10000);
                };
            }
            final String text = new String(chars);
            assertThat(written(text)).as("seed=%d, string %d", seed, i).isEqualTo(expected(text));
        }
    }

    /// A message in the pieces the socket took before the one that failed is sent, and the one after it is not: a
    /// statement answered whole is not taken for a cut one when its client leaves during the next answer.
    @Test
    void countsWhatTheSocketTookBeforeASendFailed() throws IOException {
        final int[] pieces = {0};
        final PgOutput out = new PgOutput(new OutputStream() {
            @Override
            public void write(final int b) {
                throw new AssertionError("written a byte at a time");
            }

            @Override
            public void write(final byte[] bytes, final int from, final int length) throws IOException {
                if (++pieces[0] == 2) {
                    throw new IOException("connection reset");
                }
            }
        });
        out.begin('C').cstring("CREATE TABLE").end();
        final long first = out.written();
        out.begin('D').int16(1).text("x".repeat(40 << 10)).end();
        final long second = out.written();

        assertThatThrownBy(out::flush).isInstanceOf(IOException.class);
        assertThat(out.sent()).isGreaterThanOrEqualTo(first).isLessThan(second);
        assertThat(out.written()).isEqualTo(second);
        assertThat(out.isIntact()).isFalse();
    }

    /// A 4 MiB DataRow grows the buffer past it; once the row is sent the buffer is back at its first size, a small
    /// row after it leaves it there, and both rows reach the socket whole.
    @Test
    void shrinksTheBufferAfterSendingALargeRow() throws IOException {
        final ByteArrayOutputStream socket = new ByteArrayOutputStream();
        final PgOutput out = new PgOutput(socket);
        final int initial = out.capacity();
        final String large = "x".repeat(4 * MIB);
        out.begin('D').int16(1).text(large);
        assertThat(out.capacity()).isGreaterThan(4 * MIB);
        out.end();
        assertThat(out.capacity()).isEqualTo(initial);
        out.begin('D').int16(1).text("small").end();
        out.flush();
        assertThat(out.capacity()).isEqualTo(initial);
        final ByteArrayOutputStream rows = new ByteArrayOutputStream();
        rows.write(dataRow(large));
        rows.write(dataRow("small"));
        assertThat(socket.toByteArray()).isEqualTo(rows.toByteArray());
    }

    /// A row that grows the buffer to no more than 1 MiB leaves it grown after the send: the next rows of its size
    /// reuse it.
    @Test
    void keepsABufferOfAtMostOneMibAfterASend() throws IOException {
        final PgOutput out = new PgOutput(OutputStream.nullOutputStream());
        final int initial = out.capacity();
        out.begin('D').int16(1).text("x".repeat(MIB / 2)).end();
        assertThat(out.capacity()).isGreaterThan(initial).isLessThanOrEqualTo(MIB);
    }

    /// A message left unfinished, as by a value that failed, leaves no byte: the next one takes its place, also where
    /// it had grown the buffer, and the messages before it are sent.
    @Test
    void dropsAMessageLeftUnfinished() throws IOException {
        final ByteArrayOutputStream socket = new ByteArrayOutputStream();
        final PgOutput out = new PgOutput(socket);
        out.begin('D').int16(1).text("first").end();
        out.begin('D').int16(2).text("x".repeat(2 * MIB)).beginValue();
        out.begin('D').int16(1).text("second").end();
        out.flush();
        final ByteArrayOutputStream rows = new ByteArrayOutputStream();
        rows.write(dataRow("first"));
        rows.write(dataRow("second"));
        assertThat(socket.toByteArray()).isEqualTo(rows.toByteArray());
    }

    /// ASCII is copied out of a text a piece at a time: texts around one and two pieces long, whole ASCII, then with
    /// a char of each UTF-8 width and an unpaired surrogate at each place beside a piece's edge, at the start and at
    /// the end, from a String and from a builder, are the bytes of `String.getBytes(UTF_8)`.
    @Test
    void writesTextLongerThanOneCopyAsTheUtf8OfGetBytes() throws IOException {
        final int bulk = PgOutput.BULK_CHARS;
        final String[] odd = {"é", "日", "😀", String.valueOf((char) 0xD83D), String.valueOf((char) 0xDE00)};
        for (final int length : new int[] {1, bulk - 1, bulk, bulk + 1, 2 * bulk - 1, 2 * bulk, 2 * bulk + 1, 20_000}) {
            final StringBuilder ascii = new StringBuilder();
            for (int i = 0; i < length; i++) {
                ascii.append((char) (i % 0x80));
            }
            assertWritten(ascii.toString(), "ascii, length " + length);
            for (final int at : new int[] {0, 1, bulk - 2, bulk - 1, bulk, bulk + 1, 2 * bulk - 1, 2 * bulk, length}) {
                if (at <= length) {
                    for (final String c : odd) {
                        assertWritten(new StringBuilder(ascii).insert(at, c).toString(),
                                "length " + length + ", U+" + Integer.toHexString(c.codePointAt(0)) + " at " + at);
                    }
                }
            }
        }
    }

    private static void assertWritten(final String text, final String what) throws IOException {
        final byte[] expected = expected(text);
        assertThat(written(text)).as("%s", what).isEqualTo(expected);
        assertThat(written(new StringBuilder(text))).as("builder, %s", what).isEqualTo(expected);
    }

    private static byte[] written(final CharSequence text) throws IOException {
        final ByteArrayOutputStream socket = new ByteArrayOutputStream();
        final PgOutput out = new PgOutput(socket);
        out.text(text).flush();
        return socket.toByteArray();
    }

    private static byte[] expected(final String text) throws IOException {
        final ByteArrayOutputStream socket = new ByteArrayOutputStream();
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        new PgOutput(socket).int32(bytes.length).bytes(bytes).flush();
        return socket.toByteArray();
    }

    // a DataRow of one text column as the protocol frames it: 'D', the length, the column count, the value
    private static byte[] dataRow(final String text) throws IOException {
        final ByteArrayOutputStream row = new ByteArrayOutputStream();
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        final int length = 4 + 2 + 4 + bytes.length;
        row.write('D');
        row.write(new byte[] {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length});
        row.write(new byte[] {0, 1});
        row.write(new byte[] {(byte) (bytes.length >>> 24), (byte) (bytes.length >>> 16), (byte) (bytes.length >>> 8),
                (byte) bytes.length});
        row.write(bytes);
        return row.toByteArray();
    }
}
