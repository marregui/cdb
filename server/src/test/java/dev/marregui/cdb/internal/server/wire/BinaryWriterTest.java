package dev.marregui.cdb.internal.server.wire;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.entry.RowPage;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.server.FakeRows;

import static org.assertj.core.api.Assertions.assertThat;

/// The writers of a `BINARY`: the base64 of the JSON answer, joined from pieces, the hex of the PostgreSQL wire and
/// the bytes and offsets of an Arrow batch.
class BinaryWriterTest {

    private static final List<Object> COLUMN = List.of("b", CdbType.BINARY);
    // the bytes whose base64 fills one write of the JSON answer
    private static final int STEP = JsonWriter.CHUNK_CHARS / 4 * 3;

    /// A value about one piece and several is one base64 text with padding at its end only, and no write is longer than
    /// a chunk.
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, STEP - 1, STEP, STEP + 1, STEP + 2, 2 * STEP, 5 * STEP + 1})
    void jsonIsOneBase64Text(final int length) throws IOException {
        final byte[] value = counted(length);
        final List<Integer> writes = new ArrayList<>();
        final StringWriter json = new StringWriter() {
            @Override
            public void write(final char[] chars, final int from, final int count) {
                writes.add(count);
                super.write(chars, from, count);
            }
        };

        JsonWriter.lines("q", FakeRows.query(-1, COLUMN, List.of(List.of(value))), json);

        assertThat(json.toString().lines().toList().getLast())
                .isEqualTo("[\"" + Base64.getEncoder().encodeToString(value) + "\"]");
        assertThat(Collections.max(writes)).isLessThanOrEqualTo(JsonWriter.CHUNK_CHARS);
    }

    /// The hex form's length is that of its characters, not of its bytes, about the buffer's first size and past it.
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 4_088, 4_089, 4_090, 100_000})
    void hexIsCountedAsItIsSent(final int length) throws IOException {
        final byte[] value = counted(length);
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        final PgOutput out = new PgOutput(sent);

        out.begin('D').hex(value).end();
        out.flush();

        final ByteBuffer message = ByteBuffer.wrap(sent.toByteArray());
        assertThat(message.get()).isEqualTo((byte) 'D');
        assertThat(message.getInt()).isEqualTo(message.capacity() - 1);
        final byte[] text = new byte[message.getInt()];
        message.get(text);
        assertThat(message.hasRemaining()).isFalse();
        assertThat(new String(text, StandardCharsets.US_ASCII))
                .isEqualTo("\\x" + HexFormat.of().formatHex(value));
    }

    /// NULL and the empty value stay apart in an Arrow batch, and a batch of any size reads back in as many parts as it
    /// was written.
    @Test
    void arrowKeepsNullAndEmptyApart() throws IOException {
        final List<List<Object>> rows = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            rows.add(Collections.singletonList(i % 3 == 0 ? null : counted(i % 3 == 1 ? 0 : i * 100)));
        }
        final byte[] stream = QueryMemory.<byte[], IOException>scoped(() -> {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final ArrowWriter writer = new ArrowWriter(out);
            final RowPage batch = FakeRows.page(-1, COLUMN, rows);
            int from = 0;
            do {
                from = writer.batch(batch, from);
            } while (from < rows.size());
            writer.end();
            return out.toByteArray();
        });

        final ArrowReader.Stream read = ArrowReader.read(stream);

        assertThat(read.columns()).containsExactly(new ArrowReader.Column("b", CdbType.BINARY));
        assertThat(read.rows()).hasSameSizeAs(rows);
        for (int i = 0; i < rows.size(); i++) {
            assertThat(Arrays.equals((byte[]) read.rows().get(i).getFirst(), (byte[]) rows.get(i).getFirst()))
                    .as("row %d", i).isTrue();
        }
    }

    // the bytes 0 to 255, over and over
    private static byte[] counted(final int length) {
        final byte[] value = new byte[length];
        for (int i = 0; i < length; i++) {
            value[i] = (byte) i;
        }
        return value;
    }
}
