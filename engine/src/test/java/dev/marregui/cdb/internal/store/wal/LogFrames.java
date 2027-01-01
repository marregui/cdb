package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32C;

/// The bytes of a log file, for tests that damage, measure or make one. In a file of format 2 the zeros laid out for
/// the next commits follow the records.
public final class LogFrames {

    /// The first four bytes of every log.
    static final int MAGIC = 0x4C415743;
    /// The format before the salt.
    static final int FORMAT_1 = 1;
    /// The header of format 1: the magic and the version alone.
    static final int FORMAT_1_HEADER = 8;

    private LogFrames() {
    }

    /// The offset after the last frame, read from the frames' own length fields.
    public static long end(final Path file) throws IOException {
        final ByteBuffer log = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        int end = Wal.HEADER;
        while (log.capacity() - end >= Wal.FRAME && log.getInt(end) != 0) {
            end += Wal.FRAME + log.getInt(end);
        }
        return end;
    }

    /// The format 1 image of the format 2 log `image`: its 8-byte header, and each frame's CRC of the body alone.
    static byte[] formatOne(final byte[] image) {
        final ByteBuffer in = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer out = ByteBuffer.allocate(image.length - Wal.HEADER + FORMAT_1_HEADER)
                .order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(MAGIC).putInt(FORMAT_1);
        int at = Wal.HEADER;
        while (at < image.length) {
            final int length = in.getInt(at);
            final CRC32C crc = new CRC32C();
            crc.update(image, at + Wal.FRAME, length);
            out.putInt(length).putInt((int) crc.getValue()).put(image, at + Wal.FRAME, length);
            at += Wal.FRAME + length;
        }
        return out.array();
    }

    /// A header of format 2's length with `magic` and `version`, and a salt of zeros.
    static byte[] header(final int magic, final int version) {
        return ByteBuffer.allocate(Wal.HEADER).order(ByteOrder.LITTLE_ENDIAN).putInt(magic).putInt(version).array();
    }

    /// Cuts the file after its last frame and returns its bytes.
    public static byte[] trim(final Path file) throws IOException {
        try (final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(end(file));
        }
        return Files.readAllBytes(file);
    }
}
