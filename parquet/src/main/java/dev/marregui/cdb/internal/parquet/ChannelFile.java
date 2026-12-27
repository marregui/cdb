package dev.marregui.cdb.internal.parquet;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

import org.apache.parquet.io.DelegatingSeekableInputStream;
import org.apache.parquet.io.InputFile;
import org.apache.parquet.io.SeekableInputStream;

import dev.marregui.cdb.internal.store.files.ExternalFile;

/**
 * The checked open file as Parquet's reader takes it. Every stream reads from a place of its own, so different threads
 * may each use one; closing a stream leaves the file open.
 */
record ChannelFile(ExternalFile.Opened opened, String name) implements InputFile, Closeable {

    @Override
    public void close() throws IOException {
        opened.close();
    }

    @Override
    public long getLength() throws IOException {
        return opened.channel().size();
    }

    @Override
    public SeekableInputStream newStream() {
        final PlacedStream stream = new PlacedStream(opened.channel());
        return new DelegatingSeekableInputStream(stream) {

            @Override
            public long getPos() {
                return stream.position;
            }

            @Override
            public void seek(final long position) {
                stream.position = position;
            }
        };
    }

    @Override
    public String toString() {
        return name;
    }

    /** Reads the channel from a position it keeps itself; the channel's own is not used. */
    private static final class PlacedStream extends InputStream {

        private final FileChannel channel;
        private long position;

        private PlacedStream(final FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public int read() throws IOException {
            final byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(final byte[] bytes, final int offset, final int length) throws IOException {
            final int read = channel.read(ByteBuffer.wrap(bytes, offset, length), position);
            position += Math.max(0, read);
            return read;
        }
    }
}
