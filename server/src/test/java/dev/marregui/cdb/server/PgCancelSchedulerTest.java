package dev.marregui.cdb.server;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.internal.server.wire.PgOutput;
import dev.marregui.cdb.internal.server.wire.Rows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A CPU-bound statement must leave the server able to accept its PostgreSQL CancelRequest.
class PgCancelSchedulerTest {

    private static final String LONG_QUERY = "select max(x) from long_sequence(200000000000)";
    private static final InetSocketAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0);

    /// One virtual-thread carrier exposes starvation without relying on the machine's processor count or load.
    @Test
    void aQueryCanBeCancelledWithOneVirtualThreadCarrier(@TempDir final Path root) throws Exception {
        runChild(root, "pg");
    }

    /// Cancel stops an INSERT's running source scan and releases the writer without committing rows.
    @Test
    void anInsertSourceCanBeCancelled(@TempDir final Path root) throws Exception {
        runChild(root, "insert");
    }

    /// Cancel stops an UPDATE or DELETE while it scans an IN subquery, before it rewrites the target.
    @ParameterizedTest
    @ValueSource(strings = {"update", "delete"})
    void aChangeSubqueryCanBeCancelled(final String scenario, @TempDir final Path root) throws Exception {
        runChild(root, scenario);
    }

    /// Full session capacity still permits a CancelRequest and refuses another login.
    @Test
    void aQueryCanBeCancelledAtTheSessionLimit(@TempDir final Path root) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, LOOPBACK);
             final Connection running = connect(server);
             final IdleSessions idle = new IdleSessions()) {
            for (int connected = 1; connected < PgServer.MAX_CONNECTIONS; connected++) {
                idle.connections.add(connect(server));
            }
            assertThatThrownBy(() -> connect(server).close()).isInstanceOf(SQLException.class);
            assertPgCancellation(running, 1);
        }
    }

    /// Cancel-only startup declines SSL or GSSENC and dispatches the cancel that follows.
    @ParameterizedTest
    @ValueSource(ints = {80_877_103, 80_877_104})
    void cancelOnlyStartupAcceptsCancelAfterNegotiation(final int negotiationCode) throws Exception {
        final int process = 42;
        final int key = 123;
        // PostgreSQL 3.0 sends an eight-byte negotiation packet and a sixteen-byte cancel packet.
        final byte[] packets = ByteBuffer.allocate(24).putInt(8).putInt(negotiationCode)
                .putInt(16).putInt(80_877_102).putInt(process).putInt(key).array();
        final ByteArrayOutputStream answer = new ByteArrayOutputStream();
        final ArrayList<Integer> cancelled = new ArrayList<>();
        try (final DataInputStream in = new DataInputStream(new ByteArrayInputStream(packets))) {
            final PgSession session = new PgSession(null, in, new PgOutput(answer), 0, 0,
                    null, (id, secret) -> {
                        cancelled.add(id);
                        cancelled.add(secret);
                    }, null, null);
            assertThat(session.startup(true)).isFalse();
        }
        assertThat(answer.toByteArray()).containsExactly((byte) 'N');
        assertThat(cancelled).containsExactly(process, key);
    }

    /// CancelRequest and the PG deadline still work when HTTP owns the only carrier.
    @Test
    void pgCancellationSurvivesHttpCarrierSaturation(@TempDir final Path root) throws Exception {
        runChild(root, "pg-with-http");
    }

    /// An HTTP query can hit its own deadline while occupying the only carrier.
    @Test
    void httpDeadlineSurvivesHttpCarrierSaturation(@TempDir final Path root) throws Exception {
        runChild(root, "http");
    }

    /// HTTP shutdown sets the query flag even while its request occupies the sole carrier.
    @Test
    void httpCloseStopsRunningQuery(@TempDir final Path root) throws Exception {
        runChild(root, "http-close");
    }

    /// A backup has no deadline over PG wire: with one of a millisecond, a query is cancelled and every table is still
    /// copied.
    @Test
    void aBackupHasNoDeadline(@TempDir final Path root) throws Exception {
        final int tables = 8;
        try (final Cdb cdb = Cdb.open(root.resolve("db"))) {
            for (int i = 0; i < tables; i++) {
                cdb.run("CREATE TABLE t" + i + " (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
                cdb.run("INSERT INTO t" + i + " SELECT dateadd('s', CAST(x AS INT), '2026-01-01T00:00:00Z'), x"
                        + " FROM long_sequence(20000)");
            }
            try (final PgServer server = PgServer.start(cdb, LOOPBACK, null, 3_000, 10_000, 1L, 10);
                 final Connection connection = connect(server);
                 final Statement statement = connection.createStatement()) {
                assertThatThrownBy(() -> statement.executeQuery(LONG_QUERY)).isInstanceOfSatisfying(SQLException.class,
                        cancelled -> assertThat(cancelled.getSQLState()).isEqualTo("57014"));
                statement.execute("backup to '" + root.resolve("backup") + "'");
            }
        }
        try (final Cdb backup = Cdb.open(root.resolve("backup"))) {
            for (int i = 0; i < tables; i++) {
                assertThat(backup.run("SELECT count() FROM t" + i).getLong(0, 0)).isEqualTo(20_000L);
            }
        }
    }

    /// Closing a server cancels its running read and joins the connection thread.
    @Test
    void pgCloseStopsRunningQuery(@TempDir final Path root) throws Exception {
        runChild(root, "close");
    }

    private static void runChild(final Path root, final String scenario) throws Exception {
        final Path output = root.resolve("child.log");
        final Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djdk.virtualThreadScheduler.parallelism=1", "-Djdk.virtualThreadScheduler.maxPoolSize=1",
                "--enable-native-access=ALL-UNNAMED", "-Xmx256m", "-cp", System.getProperty("java.class.path"),
                PgCancelSchedulerTest.class.getName(), root.resolve("db").toString(), scenario)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            // Includes JVM startup and the server's bounded drain on a failed check.
            assertThat(child.waitFor(30, TimeUnit.SECONDS)).as("cancel probe output: %s", Files.readString(output))
                    .isTrue();
            assertThat(child.exitValue()).as("cancel probe output: %s", Files.readString(output)).isZero();
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    /// Runs the real server and pgjdbc in a JVM whose scheduler settings are fixed at launch.
    public static void main(final String[] args) throws Exception {
        try (final Cdb cdb = Cdb.open(Path.of(args[0]))) {
            switch (args[1]) {
                case "pg" -> {
                    try (final PgServer server = PgServer.start(cdb, LOOPBACK);
                         final Connection connection = connect(server)) {
                        assertPgCancellation(connection, 1);
                    }
                }
                case "pg-with-http" -> {
                    try (final PgServer forCancel = PgServer.start(cdb, LOOPBACK);
                         final PgServer forDeadline = PgServer.start(cdb, LOOPBACK, null, 3_000, 10_000, 500L, 10);
                         final Connection cancel = connect(forCancel);
                         final Connection deadline = connect(forDeadline)) {
                        withHttpQuery(cdb, () -> {
                            assertPgCancellation(cancel, 1);
                            assertPgCancellation(deadline, 0);
                        }, false);
                    }
                }
                case "http" -> withHttpQuery(cdb, null, false);
                case "http-close" -> withHttpQuery(cdb, null, true);
                case "close" -> assertPgClose(cdb);
                case "insert" -> assertChangeCancellation(cdb, args[1], "insert into target select 7::long union all "
                        + LONG_QUERY);
                case "update" -> assertChangeCancellation(cdb, args[1],
                        "update target set x = 2 where x in (" + LONG_QUERY + ')');
                case "delete" -> assertChangeCancellation(cdb, args[1],
                        "delete from target where x in (" + LONG_QUERY + ')');
                default -> throw new IllegalArgumentException("unknown scenario [scenario=" + args[1] + ']');
            }
        }
    }

    private static void assertChangeCancellation(final Cdb cdb, final String scenario, final String sql)
            throws Exception {
        cdb.run("create table target (x long)");
        try (final PgServer server = PgServer.start(cdb, LOOPBACK);
             final Connection connection = connect(server);
             final Statement statement = connection.createStatement();
             final ExecutorService runner = Executors.newSingleThreadExecutor(
                     Thread.ofPlatform().name("test-pg-" + scenario + "-client").factory())) {
            final Future<String> result = runner.submit(() -> {
                try {
                    statement.executeUpdate(sql);
                    return "completed";
                } catch (final SQLException e) {
                    return e.getSQLState();
                }
            });
            assertThat(awaitGroupScan(server)).as("running change source scan [sql=%s]", sql).isNotNull();
            statement.cancel();
            // The socket allows five seconds; cancellation should complete before it expires.
            assertThat(result.get(2, TimeUnit.SECONDS)).isEqualTo("57014");
            try (final ResultSet rows = statement.executeQuery("select count() from target")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isZero();
            }
            assertThat(statement.executeUpdate("insert into target values (1)")).isEqualTo(1);
        }
    }

    private static Connection connect(final PgServer server) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                + "/cdb?user=probe&sslmode=disable&socketTimeout=5&cancelSignalTimeout=1");
    }

    private static void assertPgCancellation(final Connection connection, final int clientTimeoutSeconds)
            throws SQLException {
        try (final Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(clientTimeoutSeconds);
            try (final ResultSet rows = statement.executeQuery(LONG_QUERY)) {
                throw new AssertionError("statement completed before cancellation [row=" + rows.next() + ']');
            } catch (final SQLException cancelled) {
                assertThat(cancelled.getSQLState()).isEqualTo("57014");
            }
            try (final ResultSet rows = statement.executeQuery("select 1")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(1);
            }
        }
    }

    @SuppressWarnings("try") // close is the operation under test in the shutdown scenario
    private static void withHttpQuery(final Cdb cdb, final PgCheck pgCheck, final boolean stopHttp) throws Exception {
        final LongQuery backend = new LongQuery(cdb);
        final CdbServer.Bounds defaults = CdbServer.Bounds.DEFAULT;
        final CdbServer.Bounds bounds = new CdbServer.Bounds(pgCheck != null || stopHttp ? 25_000 : 500,
                defaults.maxRows(), defaults.bodyBudgetBytes(), defaults.bodyWaitMillis(),
                defaults.responseWriteMillis(), defaults.stopDelaySeconds());
        try (final CdbServer http = CdbServer.start(backend, LOOPBACK, null, bounds);
             final HttpClient client = HttpClient.newHttpClient()) {
            final HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http.port()
                    + "/exec?query=" + URLEncoder.encode(LONG_QUERY, StandardCharsets.UTF_8)))
                    .timeout(Duration.ofSeconds(5)).build();
            final CompletableFuture<HttpResponse<String>> response =
                    client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            try {
                assertThat(backend.started.await(5, TimeUnit.SECONDS)).isTrue();
                if (stopHttp) {
                    http.close();
                    assertThat(backend.finished.getCount()).as("running query after HTTP close").isZero();
                    assertThat(backend.cancel.get().cancelled()).as("query cancellation on HTTP close").isTrue();
                } else if (pgCheck != null) {
                    pgCheck.run();
                    assertThat(response).isNotDone();
                } else {
                    assertThat(response.get(6, TimeUnit.SECONDS).statusCode()).isEqualTo(408);
                }
            } finally {
                final CdbCancel cancel = backend.cancel.get();
                if (cancel != null) {
                    cancel.cancel();
                }
            }
        }
    }

    @SuppressWarnings("try") // close is the operation under test
    private static void assertPgClose(final Cdb cdb) throws Exception {
        try (final PgServer server = PgServer.start(cdb, LOOPBACK, null, 3_000, 10_000, 20_000L, 10);
             final Connection connection = connect(server);
             final ExecutorService runner = Executors.newSingleThreadExecutor(
                     Thread.ofPlatform().name("test-pg-close-client").factory())) {
            final Future<Boolean> result = runner.submit(() -> {
                try (final Statement statement = connection.createStatement();
                     final ResultSet rows = statement.executeQuery(LONG_QUERY)) {
                    return rows.next();
                } catch (final SQLException _) {
                    return false;
                }
            });
            final Thread session = awaitGroupScan(server);
            assertThat(session).as("running query session").isNotNull();
            server.close();
            assertThat(session.join(Duration.ofSeconds(1))).as("query session after server close").isTrue();
            assertThat(result.get(2, TimeUnit.SECONDS)).isFalse();
        }
    }

    private static Thread awaitGroupScan(final PgServer server) {
        final String prefix = "cdb-pg-session-" + server.port() + '-';
        final long startNanos = System.nanoTime();
        long backoffNanos = TimeUnit.MILLISECONDS.toNanos(1);
        Thread session;
        do {
            session = Thread.getAllStackTraces().entrySet().stream()
                    .filter(entry -> entry.getKey().getName().startsWith(prefix))
                    .filter(entry -> Arrays.stream(entry.getValue())
                            .anyMatch(frame -> frame.getClassName().endsWith(".GroupByCursor")
                                    && frame.getMethodName().equals("next")))
                    .map(Map.Entry::getKey).findFirst().orElse(null);
            if (session == null) {
                LockSupport.parkNanos(server, backoffNanos);
                backoffNanos = Math.min(backoffNanos * 2, TimeUnit.MILLISECONDS.toNanos(20));
            }
        } while (session == null && !Thread.currentThread().isInterrupted()
                && System.nanoTime() - startNanos < TimeUnit.SECONDS.toNanos(3));
        return session;
    }

    @FunctionalInterface
    private interface PgCheck {
        void run() throws SQLException;
    }

    private static final class IdleSessions implements AutoCloseable {

        private final ArrayList<Connection> connections = new ArrayList<>();

        @Override
        public void close() throws SQLException {
            SQLException failure = null;
            for (final Connection connection : connections) {
                try {
                    connection.close();
                } catch (final SQLException e) {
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

    private static final class LongQuery implements CdbServer.Backend {

        private final AtomicReference<CdbCancel> cancel = new AtomicReference<>();
        private final Cdb cdb;
        private final CountDownLatch finished = new CountDownLatch(1);
        private final CountDownLatch started = new CountDownLatch(1);

        private LongQuery(final Cdb cdb) {
            this.cdb = cdb;
        }

        @Override
        public Rows run(final String sql, final int maxRows, final Long maxLagMillis) {
            throw new IllegalStateException("query must receive a cancel token");
        }

        @Override
        public Rows run(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
                final CdbCancel token) {
            cancel.set(token);
            started.countDown();
            try {
                cdb.run(sql, offset, maxRows, token);
                throw new IllegalStateException("query completed before cancellation");
            } finally {
                finished.countDown();
            }
        }

        @Override
        public CdbAppender appender() {
            return cdb.appender();
        }
    }
}
