package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// PostgreSQL listener ownership across connection admission and shutdown.
class PgServerLifecycleTest {

    private static final InetSocketAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0);

    /// A failed native thread allocation closes that client and the listener accepts the next one.
    @Test
    void listenerSurvivesConnectionThreadCreationFailure(@TempDir final Path root) throws Exception {
        final AtomicBoolean failFirst = new AtomicBoolean(true);
        final ThreadFactory worker = Thread.ofPlatform().daemon().name("test-pg-session-", 0).factory();
        final ThreadFactory factory = task -> {
            if (failFirst.getAndSet(false)) {
                throw new OutOfMemoryError("cannot create test connection thread");
            }
            return worker.newThread(task);
        };
        try (final Cdb cdb = Cdb.open(root); final ServerSocket listener = new ServerSocket()) {
            listener.bind(LOOPBACK);
            try (final PgServer server = start(cdb, listener, factory); final Socket refused = socket(server)) {
                assertThat(refused.getInputStream().read()).isEqualTo(-1);
                assertThat(failFirst).isFalse();
                try (final Connection connection = connect(server);
                     final Statement statement = connection.createStatement();
                     final ResultSet rows = statement.executeQuery("select 1")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(1);
                }
            }
        }
    }

    /// A failed accept, as when the process is out of file descriptors or memory, leaves the door open for the next
    /// client.
    @Test
    void listenerSurvivesAFailedAccept(@TempDir final Path root) throws Exception {
        final AtomicInteger failures = new AtomicInteger(2);
        try (final Cdb cdb = Cdb.open(root); final ServerSocket listener = new ServerSocket() {
            @Override
            public Socket accept() throws IOException {
                return switch (failures.getAndDecrement()) {
                    case 2 -> throw new SocketException("Too many open files");
                    case 1 -> throw new OutOfMemoryError("injected");
                    default -> super.accept();
                };
            }
        }) {
            listener.bind(LOOPBACK);
            try (final PgServer server = start(cdb, listener, null);
                 final Connection connection = connect(server);
                 final Statement statement = connection.createStatement();
                 final ResultSet rows = statement.executeQuery("select 1")) {
                assertThat(rows.next()).isTrue();
                assertThat(failures.get()).isNegative();
            }
        }
    }

    /// Persistent thread exhaustion logs one stack and reports the suppressed failures on recovery or shutdown.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void listenerCoalescesRepeatedThreadCreationFailures(final boolean recover, @TempDir final Path root)
            throws Exception {
        final AtomicInteger failures = new AtomicInteger(3);
        final ThreadFactory worker = Thread.ofPlatform().daemon().name("test-pg-session-", 0).factory();
        final ThreadFactory factory = task -> {
            if (failures.getAndDecrement() > 0) {
                throw new OutOfMemoryError("cannot create test connection thread");
            }
            return worker.newThread(task);
        };
        try (final Cdb cdb = Cdb.open(root); final ServerSocket listener = new ServerSocket()) {
            listener.bind(LOOPBACK);
            try (final AdmissionLog log = new AdmissionLog(listener.getLocalPort())) {
                try (final PgServer server = start(cdb, listener, factory)) {
                    for (int refused = 0; refused < 3; refused++) {
                        try (final Socket connection = socket(server)) {
                            assertThat(connection.getInputStream().read()).isEqualTo(-1);
                        }
                    }
                    if (recover) {
                        try (final Connection recovered = connect(server)) {
                            assertThat(recovered.isClosed()).isFalse();
                        }
                    }
                }
                assertThat(log.warned.get()).isEqualTo(1);
                assertThat(log.recovered.get()).isEqualTo(recover ? 1 : 0);
                assertThat(log.stopped.get()).isEqualTo(recover ? 0 : 1);
                assertThat(log.suppressed.get()).isEqualTo(2);
            }
        }
    }

    /// Other thread creation errors close the listener and are reported with their cause.
    @Test
    void listenerStopsAfterUnexpectedThreadCreationError(@TempDir final Path root) throws Exception {
        final AtomicBoolean failFirst = new AtomicBoolean(true);
        final ThreadFactory worker = Thread.ofPlatform().daemon().name("test-pg-session-", 0).factory();
        final ThreadFactory factory = task -> {
            if (failFirst.getAndSet(false)) {
                throw new AssertionError("unexpected test thread failure");
            }
            return worker.newThread(task);
        };
        try (final Cdb cdb = Cdb.open(root); final ServerSocket listener = new ServerSocket()) {
            listener.bind(LOOPBACK);
            try (final AdmissionLog log = new AdmissionLog(listener.getLocalPort());
                 final PgServer server = start(cdb, listener, factory);
                 final Socket refused = socket(server)) {
                assertThat(refused.getInputStream().read()).isEqualTo(-1);
                assertThat(log.fatal.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(listener.isClosed()).isTrue();
                assertThatThrownBy(() -> connect(server).close()).isInstanceOf(SQLException.class);
            }
        }
    }

    /// Two servers in one process have different owner names on their active connection threads.
    @Test
    void connectionThreadNamesIdentifyTheListeningPort(@TempDir final Path root) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final PgServer first = PgServer.start(cdb, LOOPBACK);
             final PgServer second = PgServer.start(cdb, LOOPBACK);
             final Connection firstConnection = connect(first);
             final Connection secondConnection = connect(second)) {
            assertThat(firstConnection.isClosed()).isFalse();
            assertThat(secondConnection.isClosed()).isFalse();
            assertThat(Thread.getAllStackTraces().keySet()).extracting(Thread::getName)
                    .contains("cdb-pg-session-" + first.port() + "-1", "cdb-pg-session-" + second.port() + "-1");
        }
    }

    /// A socket returned by an in-flight accept after shutdown starts is closed at admission.
    @Test
    void lateAcceptIsClosedWhileShutdownIsStillClosingTheListener(@TempDir final Path root) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final LateAcceptListener listener = new LateAcceptListener();
             final PgServer server = start(cdb, listener, null);
             final ExecutorService closer = Executors.newSingleThreadExecutor(
                     Thread.ofPlatform().name("test-pg-close-owner").factory());
             final Socket client = socket(server)) {
            final Future<?> closing;
            try {
                assertThat(listener.accepted.await(5, TimeUnit.SECONDS)).isTrue();
                closing = closer.submit(server::close);
                assertThat(client.getInputStream().read()).isEqualTo(-1);
            } finally {
                listener.finishClose.countDown();
            }
            closing.get(5, TimeUnit.SECONDS);
        }
    }

    private static PgServer start(final Cdb cdb, final ServerSocket listener, final ThreadFactory factory) {
        return PgServer.start(cdb, listener, factory);
    }

    private static Socket socket(final PgServer server) throws IOException {
        final Socket socket = new Socket();
        try {
            socket.setSoTimeout(3_000);
            socket.connect(new InetSocketAddress("127.0.0.1", server.port()), 3_000);
            return socket;
        } catch (final IOException e) {
            socket.close();
            throw e;
        }
    }

    private static Connection connect(final PgServer server) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                + "/cdb?user=probe&sslmode=disable&socketTimeout=3&connectTimeout=3");
    }

    private static final class AdmissionLog extends Handler implements AutoCloseable {

        private final CountDownLatch fatal = new CountDownLatch(1);
        private final Logger logger = Logger.getLogger(PgServer.class.getName());
        private final int port;
        private final AtomicInteger recovered = new AtomicInteger();
        private final AtomicInteger stopped = new AtomicInteger();
        private final AtomicInteger suppressed = new AtomicInteger();
        private final AtomicInteger warned = new AtomicInteger();

        private AdmissionLog(final int port) {
            this.port = port;
            logger.addHandler(this);
        }

        @Override
        public void publish(final LogRecord record) {
            final String message = record.getMessage();
            if (message.contains("[port=" + port + "]") || message.contains("[port=" + port + ",")) {
                if (record.getThrown() instanceof OutOfMemoryError) {
                    warned.incrementAndGet();
                } else if (record.getThrown() instanceof AssertionError) {
                    fatal.countDown();
                } else if (message.startsWith("resumed admitting pg connections")
                        || message.startsWith("ended pg admission after thread allocation failures")) {
                    final int from = message.indexOf("suppressed=") + "suppressed=".length();
                    suppressed.addAndGet(Integer.parseInt(message, from, message.length() - 1, 10));
                    if (message.startsWith("resumed admitting pg connections")) {
                        recovered.incrementAndGet();
                    } else {
                        stopped.incrementAndGet();
                    }
                }
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            logger.removeHandler(this);
        }
    }

    private static final class LateAcceptListener extends ServerSocket {

        private final CountDownLatch accepted = new CountDownLatch(1);
        private final CountDownLatch finishClose = new CountDownLatch(1);
        private final CountDownLatch releaseAccept = new CountDownLatch(1);

        private LateAcceptListener() throws IOException {
            super(0, 0, LOOPBACK.getAddress());
        }

        @Override
        public Socket accept() throws IOException {
            final Socket connection = super.accept();
            accepted.countDown();
            try {
                await(releaseAccept);
                return connection;
            } catch (final IOException e) {
                connection.close();
                throw e;
            }
        }

        @Override
        public void close() throws IOException {
            super.close();
            releaseAccept.countDown();
            await(finishClose);
        }

        private static void await(final CountDownLatch latch) throws IOException {
            try {
                if (!latch.await(5, TimeUnit.SECONDS)) {
                    throw new SocketException("listener lifecycle did not reach the expected phase");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("listener lifecycle interrupted", e);
            }
        }
    }
}
