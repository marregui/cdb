package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/// Where the records of a log file of format 2 end, for tests that damage or measure them: the file goes on after them
/// with the zeros laid out for the next commits.
public final class LogFrames {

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

    /// Cuts the file after its last frame and returns its bytes.
    public static byte[] trim(final Path file) throws IOException {
        try (final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(end(file));
        }
        return Files.readAllBytes(file);
    }
}
