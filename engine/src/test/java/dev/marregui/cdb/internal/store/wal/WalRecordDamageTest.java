package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/// A record whose CRC holds and whose bytes say no commit is corruption, not a torn end: the scan refuses it, names its
/// place and what is wrong, leaves the file as it is, and gives back the rows it had read.
class WalRecordDamageTest {

    private static final int TRUNCATE = 1;
    private static final int DEFINITION = 2;
    private static final TableDef DEF = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("b", CdbType.BOOLEAN),
            new ColumnDef("v", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L);

    private final OpenBlocks blocks = new OpenBlocks();

    @TempDir
    Path dir;

    /// The blocks a test leaves are gone before the next.
    @AfterEach
    void clear() {
        blocks.close();
    }

    static Stream<Arguments> damaged() {
        final byte[] definition = TableFiles.encodeMeta(DEF).getBytes(StandardCharsets.UTF_8);
        return Stream.of(
                arguments("unknown flags", body(b -> rows(b.put((byte) 4), 1, 3).putLong(0L).put((byte) 1).putInt(-1))),
                arguments("definition of negative length",
                        body(b -> b.put((byte) DEFINITION).putInt(-1).putShort((short) 0))),
                arguments("text past the record", body(b -> b.put((byte) DEFINITION).putInt(9).putShort((short) 0))),
                arguments("refuse log record with unreadable definition",
                        body(b -> b.put((byte) DEFINITION).putInt(4).put("name".getBytes(StandardCharsets.UTF_8)))),
                arguments("row count past the record",
                        body(b -> b.put((byte) DEFINITION).putInt(definition.length).put(definition))),
                arguments("rows past the record", body(b -> rows(b.put((byte) 0), 2, 3).putLong(0L).putLong(0L))),
                arguments("rows past the record", body(b -> rows(b.put((byte) TRUNCATE), -1, 3))),
                arguments("boolean other than 0, 1 or 3",
                        body(b -> rows(b.put((byte) 0), 1, 3).putLong(0L).put((byte) 2).putInt(-1))),
                arguments("text of negative length",
                        body(b -> rows(b.put((byte) 0), 1, 3).putLong(0L).put((byte) 1).putInt(-2))),
                arguments("text past the record",
                        body(b -> rows(b.put((byte) 0), 1, 3).putLong(0L).put((byte) 1).putInt(1))),
                arguments("text length past the record", body(b -> rows(b.put((byte) 0), 2, 3).putLong(0L).putLong(0L)
                        .putShort((short) 0).putInt(4).putInt(0))),
                arguments("bytes past the rows",
                        body(b -> rows(b.put((byte) 0), 1, 3).putLong(0L).put((byte) 1).putInt(-1).put((byte) 0))));
    }

    /// Each kind of damage is refused by its name, with the record's offset and transaction, before a record after it.
    @ParameterizedTest(name = "{index} {0}")
    @MethodSource("damaged")
    void aRecordThatSaysNoCommitIsRefused(final String problem, final byte[] body) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final byte[] image = log(body);
        Files.write(file, image);
        final long open = RowBlock.liveBytes();
        assertThatThrownBy(() -> blocks.scan(Wal.open(dir), 0L, DEF)).isInstanceOf(CdbException.class)
                .hasMessageContaining(problem).hasMessageContaining("offset=" + Wal.HEADER + ", txn=1");
        assertThat(Files.readAllBytes(file)).isEqualTo(image);
        assertThat(RowBlock.liveBytes()).isEqualTo(open);
    }

    /// The same bytes without damage are a commit: the cases above are refused for their damage alone.
    @Test
    void theRecordWithoutDamageIsRead() throws IOException {
        Files.write(dir.resolve(Wal.FILE),
                log(body(b -> rows(b.put((byte) TRUNCATE), 1, 3).putLong(5L).put((byte) 1).putInt(1).put((byte) 'x'))));
        final List<Wal.Entry> entries = blocks.scan(Wal.open(dir), 0L, DEF);
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().truncate()).isTrue();
        assertThat(entries.getFirst().rows().getLong(0, 0)).isEqualTo(5L);
        assertThat(entries.getFirst().rows().textAt(2, 0)).isEqualTo("x");
    }

    /// A commit of more columns than a record can count is refused before it reaches the log.
    @Test
    void aRecordOverTheColumnLimitIsRefused() throws IOException {
        final int columns = 0xFFFF + 1;
        final Wal wal = Wal.open(dir);
        final RowBlock rows = blocks.keep(new RowBlock(Collections.nCopies(columns,
                new ColumnDef("b", CdbType.BOOLEAN)), 1));
        rows.size = 1;
        assertThatThrownBy(() -> wal.append(1L, false, null, rows)).isInstanceOf(CdbException.class)
                .hasMessageContaining("columns=65536, limit=65535");
        assertThat(wal.records()).isZero();
    }

    private static ByteBuffer rows(final ByteBuffer body, final int rows, final int columns) {
        return body.putInt(rows).putShort((short) columns);
    }

    private static byte[] body(final Consumer<ByteBuffer> rest) {
        final ByteBuffer body = ByteBuffer.allocate(1_024).order(ByteOrder.LITTLE_ENDIAN).putLong(1L);
        rest.accept(body);
        final byte[] bytes = new byte[body.position()];
        body.flip().get(bytes);
        return bytes;
    }

    private static byte[] log(final byte[] body) {
        final byte[] salt = {1, 2, 3, 4, 5, 6, 7, 8};
        final CRC32C crc = new CRC32C();
        crc.update(salt);
        crc.update(body);
        return ByteBuffer.allocate(Wal.HEADER + Wal.FRAME + body.length).order(ByteOrder.LITTLE_ENDIAN)
                .put(LogFrames.header(LogFrames.MAGIC, 2), 0, 8).put(salt).putInt(body.length)
                .putInt((int) crc.getValue()).put(body).array();
    }
}
