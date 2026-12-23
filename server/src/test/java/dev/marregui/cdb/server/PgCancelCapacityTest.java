package dev.marregui.cdb.server;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.ServerErrorMessage;

import dev.marregui.cdb.Cdb;

import static org.assertj.core.api.Assertions.assertThat;

/// Real CancelRequests can overlap even when all regular PostgreSQL places are occupied.
class PgCancelCapacityTest {

    private static final InetSocketAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0);
    private static final String LONG_QUERY = "select max(x) from long_sequence(200000000000)";
    // PostgreSQL 3.0 packet codes.
    private static final int PROTOCOL_3 = 196_608;
    private static final int SSL_REQUEST = 80_877_103;
    private static final int CANCEL_REQUEST = 80_877_102;

    /// Four cancel connections overlap, or one silent connection coexists with a successful cancel.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationAtCapacity(final boolean silentClient, @TempDir final Path root) throws IOException {
        final int count = silentClient ? 1 : 4;
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, LOOPBACK);
             final Clients clients = new Clients(server.port())) {
            final List<Client> queries = new ArrayList<>();
            final List<Long> keys = new ArrayList<>();
            for (int i = 0; i < PgServer.MAX_CONNECTIONS; i++) {
                final Client client = clients.open();
                final long key = client.startup();
                if (i < count) {
                    queries.add(client);
                    keys.add(key);
                }
            }
            for (final Client client : queries) {
                client.query();
            }
            awaitSessions(server, count, frame -> frame.getClassName().endsWith(".GroupByCursor"), "queries running");

            if (silentClient) {
                clients.open();
                awaitSessions(server, 1, frame -> frame.getClassName().equals(PgSession.class.getName())
                        && frame.getMethodName().equals("startup"), "silent connection in startup");
            }
            final List<Client> cancels = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                final Client client = clients.open();
                // Hold each connection after its negotiation reply until all cancel connections are admitted.
                client.negotiate();
                cancels.add(client);
            }
            for (int i = 0; i < count; i++) {
                cancels.get(i).cancel(keys.get(i));
            }
            for (final Client client : queries) {
                assertThat(client.errorState()).isEqualTo("57014");
            }
        }
    }

    private static void awaitSessions(
            final PgServer server,
            final int expected,
            final Predicate<StackTraceElement> matches,
            final String phase
    ) {
        final String prefix = "cdb-pg-session-" + server.port() + '-';
        final long startNanos = System.nanoTime();
        long backoffNanos = TimeUnit.MICROSECONDS.toNanos(100);
        long observed;
        do {
            observed = Thread.getAllStackTraces().entrySet().stream()
                    .filter(entry -> entry.getKey().getName().startsWith(prefix))
                    .filter(entry -> Arrays.stream(entry.getValue()).anyMatch(matches))
                    .count();
            if (observed >= expected) {
                return;
            }
            LockSupport.parkNanos(server, backoffNanos);
            backoffNanos = Math.min(backoffNanos * 2, TimeUnit.MILLISECONDS.toNanos(10));
        } while (!Thread.currentThread().isInterrupted()
                && System.nanoTime() - startNanos < TimeUnit.SECONDS.toNanos(3));
        assertThat(observed).as(phase).isGreaterThanOrEqualTo(expected);
    }

    private record Client(DataInputStream in, DataOutputStream out) {

        private long startup() throws IOException {
            final byte[] parameters = "user\0probe\0\0".getBytes(StandardCharsets.UTF_8);
            out.writeInt(8 + parameters.length);
            out.writeInt(PROTOCOL_3);
            out.write(parameters);
            out.flush();
            long key = 0L;
            boolean gotKey = false;
            while (true) {
                final int type = in.readUnsignedByte();
                final byte[] body = in.readNBytes(in.readInt() - Integer.BYTES);
                if (type == 'K') {
                    key = ByteBuffer.wrap(body).getLong();
                    gotKey = true;
                } else if (type == 'Z') {
                    assertThat(gotKey).as("received BackendKeyData").isTrue();
                    return key;
                }
            }
        }

        private void query() throws IOException {
            final byte[] text = LONG_QUERY.getBytes(StandardCharsets.UTF_8);
            out.writeByte('Q');
            out.writeInt(Integer.BYTES + text.length + 1);
            out.write(text);
            out.writeByte(0);
            out.flush();
        }

        private void negotiate() throws IOException {
            out.writeInt(8);
            out.writeInt(SSL_REQUEST);
            out.flush();
            assertThat(in.read()).as("cancel negotiation reply").isEqualTo('N');
        }

        private void cancel(final long key) throws IOException {
            out.writeInt(16);
            out.writeInt(CANCEL_REQUEST);
            out.writeLong(key);
            out.flush();
        }

        private String errorState() throws IOException {
            assertThat(in.read()).as("first response to the cancelled query").isEqualTo('E');
            final byte[] body = in.readNBytes(in.readInt() - Integer.BYTES);
            return new ServerErrorMessage(new String(body, StandardCharsets.UTF_8)).getSQLState();
        }
    }

    private static final class Clients implements AutoCloseable {

        private final int port;
        private final List<Socket> sockets = new ArrayList<>();

        private Clients(final int port) {
            this.port = port;
        }

        private Client open() throws IOException {
            final Socket socket = new Socket();
            sockets.add(socket);
            // Enough for the loaded CI runner, shorter than the query's server deadline.
            socket.setSoTimeout(3_000);
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(LOOPBACK.getAddress(), port), 3_000);
            return new Client(new DataInputStream(socket.getInputStream()),
                    new DataOutputStream(new BufferedOutputStream(socket.getOutputStream())));
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            for (final Socket socket : sockets) {
                try {
                    socket.close();
                } catch (final IOException e) {
                    if (failure == null) {
                        failure = e;
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
