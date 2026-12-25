import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** A connection of the PostgreSQL wire that runs simple queries and reads text, enough to need no driver. */
final class Wire implements Closeable {

    /** The server is on this machine: a connection takes milliseconds unless the server hangs. */
    private static final int CONNECT_TIMEOUT_MILLIS = 5_000;
    private static final int PROTOCOL_3 = 196_608;
    /** Past the server's own limit of 60 s for a statement, so the server's answer comes first. */
    private static final int READ_TIMEOUT_MILLIS = 70_000;

    private final DataInputStream in;
    private final long openedNanos = System.nanoTime();
    private final DataOutputStream out;
    private final Socket socket = new Socket();

    Wire(final int port, final String secret) throws IOException {
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MILLIS);
            socket.setSoTimeout(READ_TIMEOUT_MILLIS);
            socket.setTcpNoDelay(true);
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16));
            out = new DataOutputStream(socket.getOutputStream());
            final byte[] startup = "user\0soak\0database\0cdb\0\0".getBytes(StandardCharsets.UTF_8);
            final ByteArrayOutputStream message = new ByteArrayOutputStream();
            final DataOutputStream fields = new DataOutputStream(message);
            fields.writeInt(startup.length + 8);
            fields.writeInt(PROTOCOL_3);
            fields.write(startup);
            out.write(message.toByteArray());
            send('p', secret);
            untilReady(_ -> { });
        } catch (final IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }

    /** When the connection began to be opened, by {@link System#nanoTime()}. */
    long openedNanos() {
        return openedNanos;
    }

    /** Runs {@code sql} and passes each row's values as text, {@code null} for a NULL; answers the number of rows. */
    long query(final String sql, final Consumer<String[]> rows) throws IOException {
        send('Q', sql);
        return untilReady(rows);
    }

    private void send(final char type, final String text) throws IOException {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        final ByteArrayOutputStream message = new ByteArrayOutputStream(bytes.length + 6);
        final DataOutputStream fields = new DataOutputStream(message);
        fields.writeByte(type);
        fields.writeInt(bytes.length + 5);
        fields.write(bytes);
        fields.writeByte(0);
        out.write(message.toByteArray());
    }

    private long untilReady(final Consumer<String[]> rows) throws IOException {
        long count = 0;
        String error = null;
        while (true) {
            final int type = in.readUnsignedByte();
            final int length = in.readInt() - 4;
            switch (type) {
                case 'D' -> {
                    final String[] values = new String[in.readUnsignedShort()];
                    for (int i = 0; i < values.length; i++) {
                        final int size = in.readInt();
                        values[i] = size < 0 ? null : new String(in.readNBytes(size), StandardCharsets.UTF_8);
                    }
                    rows.accept(values);
                    count++;
                }
                case 'E' -> {
                    error = new String(in.readNBytes(length), StandardCharsets.UTF_8).replace('\0', ' ');
                    if (error.contains("SFATAL")) {
                        throw new IOException("wire session refused [error=" + error + ']');
                    }
                }
                case 'Z' -> {
                    in.skipNBytes(length);
                    if (error != null) {
                        throw new IOException("wire query refused [error=" + error + ']');
                    }
                    return count;
                }
                default -> in.skipNBytes(length);
            }
        }
    }
}
