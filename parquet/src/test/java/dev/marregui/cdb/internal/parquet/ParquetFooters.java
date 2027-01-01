package dev.marregui.cdb.internal.parquet;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import org.apache.parquet.format.FileMetaData;
import org.apache.parquet.format.Util;

/// Rewrites what a Parquet file's footer says, which no writer does: the pages stay as they are.
final class ParquetFooters {

    // after the footer: its length and the magic number
    private static final int TAIL = Integer.BYTES + 4;

    private ParquetFooters() {
    }

    /// `file` with its footer changed by `change`.
    static byte[] changed(final byte[] file, final Consumer<FileMetaData> change) throws IOException {
        final int length = ByteBuffer.wrap(file, file.length - TAIL, Integer.BYTES)
                .order(ByteOrder.LITTLE_ENDIAN).getInt();
        final int start = file.length - TAIL - length;
        final FileMetaData footer = Util.readFileMetaData(new ByteArrayInputStream(file, start, length));
        change.accept(footer);
        final ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        Util.writeFileMetaData(footer, encoded);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(file, 0, start);
        encoded.writeTo(out);
        out.write(ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(encoded.size()).array());
        out.write("PAR1".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }
}
