package dev.marregui.cdb.server;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.server.ingest.Waits;
import dev.marregui.cdb.internal.server.wire.JsonWriter;
import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.server.wire.Rows;

import static org.assertj.core.api.Assertions.assertThat;

/// The bounds the server holds a client's work to, each shortened for the test: a query's deadline (408), a result's
/// rows (400), the bytes of the bodies held at once (503), the time to write an answer (the connection dropped), the
/// JDK server's own bounds set by the launcher; and log lines that name a request by its path, never by its statement.
class CdbServerLimitsTest {

    /// Short enough for a test, long enough that a query of the fake answers well inside it.
    private static final long DEADLINE_MILLIS = 300;
    /// Bounds small enough to reach with a few rows and a short body, the wait short enough to keep the test fast.
    private static final int MAX_ROWS = 3;
    private static final long BUDGET_BYTES = 1_000;
    private static final long BODY_WAIT_MILLIS = 300;
    /// Short enough for a test, long enough to write any answer of the fake to a client that reads it.
    private static final long WRITE_MILLIS = 1_000;
    /// Far more than the sockets between server and client buffer.
    private static final int UNBUFFERED_BYTES = 32 << 20;
    /// A fake query waits this long at most for its cancel, then answers: the bound of a deadline that never came.
    private static final long STUCK_MILLIS = 10_000;
    /// Past the fake's wait, so that a loaded machine still answers before the connections close. The stop ends with
    /// its last request.
    private static final int PATIENT_STOP_SECONDS = 30;
    private static final CdbServer.Bounds BOUNDS = new CdbServer.Bounds(DEADLINE_MILLIS, MAX_ROWS, BUDGET_BYTES,
            BODY_WAIT_MILLIS, WRITE_MILLIS, 1);

    private Slow backend;
    private CdbServer server;

    /// A fresh backend and a server with the test's bounds and no secrets, on a free loopback port.
    @BeforeEach
    void startServer() {
        backend = new Slow();
        server = CdbServer.start(backend, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null, BOUNDS);
    }

    /// Stops the server.
    @AfterEach
    void stopServer() {
        server.close();
    }

    /// An IN subquery's set is bounded as a result is: the executor's copy of the row limit is the server's.
    @Test
    void anInSubqueryIsBoundedAsAResultIs() {
        assertThat(Executor.IN_SUBQUERY_MAX_ROWS).isEqualTo(Limits.MAX_ROWS);
    }

    /// A query still running at its deadline is cancelled through its `CdbCancel` and answered 408 in QuestDB's error
    /// shape; a query that ends sooner is answered as usual.
    @Test
    void aQueryPastItsDeadlineIs408() throws IOException {
        backend.stuck = true;
        final long startNanos = System.nanoTime();

        final CdbServerAccessTest.Answer cancelled = exec("select * from stuck");

        final long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertThat(cancelled.status()).isEqualTo(408);
        assertThat(cancelled.body()).startsWith("{\"query\":\"select * from stuck\",\"error\":\"cancel query past its"
                + " deadline [deadlineMillis=" + DEADLINE_MILLIS + ", ranMillis=").endsWith("]\",\"position\":-1}");
        assertThat(tookMillis).isGreaterThanOrEqualTo(DEADLINE_MILLIS).isLessThan(STUCK_MILLIS);
        assertThat(backend.cancels).hasSize(1).allSatisfy(cancel -> assertThat(cancel.cancelled()).isTrue());

        backend.stuck = false;
        assertThat(exec("select 1").status()).isEqualTo(200);
        assertThat(backend.cancels.get(1).cancelled()).isFalse();
    }

    /// A query that still runs as the server stops is cancelled while its connection is open: its client is told to ask
    /// again with a 503 that names the stop, long before the query's own deadline.
    @Test
    void aQueryRunningAtTheStopIsToldSo() throws IOException {
        backend.stuck = true;
        final Socket asked;
        try (final CdbServer stopping = startPatient()) {
            asked = ask(stopping);
            awaitRunning(1);
        }
        try (final Socket client = asked) {
            final CdbServerAccessTest.Answer answer = CdbServerAccessTest.Raw.read(client);
            assertThat(answer.status()).isEqualTo(503);
            assertThat(answer.head()).containsIgnoringCase("\r\nCdb-Unavailable: stopping");
            assertThat(answer.body()).contains("cancel query as the server stops [ranMillis=");
        }
    }

    /// A request over the limit of requests at once is dropped unanswered, as the server has no thread to answer it
    /// with; the ones within the limit go on.
    @Test
    void aRequestOverTheLimitIsDropped() throws IOException {
        backend.stuck = true;
        final List<Socket> running = new ArrayList<>();
        try (final CdbServer busy = startPatient()) {
            for (int i = 0; i < Limits.MAX_REQUESTS; i++) {
                running.add(ask(busy));
            }
            awaitRunning(Limits.MAX_REQUESTS);
            try (final Socket over = ask(busy)) {
                assertThat(closedUnanswered(over)).isTrue();
            }
            assertThat(backend.cancels).hasSize(Limits.MAX_REQUESTS)
                    .noneSatisfy(cancel -> assertThat(cancel.cancelled()).isTrue());
        } finally {
            for (final Socket socket : running) {
                socket.close();
            }
        }
    }

    /// The statement `/ingest` makes a document's table with runs under a query's deadline: past it, the request is
    /// answered 408 as a query is, not 400 as a request at fault; a statement the store refuses stays 400.
    @Test
    void aDocumentTableNotMadeByTheDeadlineIs408() throws IOException {
        final byte[] body = "{\"a\":1}\n".getBytes(StandardCharsets.UTF_8);
        backend.stuck = true;
        final CdbServerAccessTest.Answer late = CdbServerAccessTest.Raw.send(server.port(), "POST",
                "/ingest/t?doc=body", Map.of("Host", host()), body);
        assertThat(late.status()).isEqualTo(408);
        assertThat(late.body()).contains("cancel query past its deadline [deadlineMillis=" + DEADLINE_MILLIS);

        backend.stuck = false;
        backend.crash = new CdbException("refused", -1);
        assertThat(CdbServerAccessTest.Raw.send(server.port(), "POST", "/ingest/t?doc=body", Map.of("Host", host()),
                body).status()).isEqualTo(400);
    }

    /// An execution failure keeps its error response when the cancellation flag is also set.
    @Test
    void aLateCancelPreservesAnExecutionFailure() throws IOException {
        backend.failAfterCancel = true;
        final CdbServerAccessTest.Answer answer = exec("insert into t values (1)");
        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.body()).isEqualTo(JsonWriter.error(
                "insert into t values (1)", "commit in doubt [table=t]", -1));
    }

    /// A query asking for every row reads one past the bound: a result of more rows than the bound is answered 400
    /// rather than cut short, one of the bound's rows is answered whole; a `limit` under the bound passes as asked; a
    /// statement that changes the store is not counted.
    @Test
    void aResultOverTheRowLimitIs400() throws IOException {
        backend.rows = MAX_ROWS + 1;
        final CdbServerAccessTest.Answer over = exec("select * from big");
        assertThat(over.status()).isEqualTo(400);
        assertThat(over.body()).isEqualTo("{\"query\":\"select * from big\",\"error\":\"refuse result over the row"
                + " limit [limit=" + MAX_ROWS + "]\",\"position\":-1}");

        backend.rows = MAX_ROWS;
        final CdbServerAccessTest.Answer whole = exec("select * from fits");
        assertThat(whole.status()).isEqualTo(200);
        assertThat(whole.body()).contains("\"count\":" + MAX_ROWS);

        backend.rows = 2;
        assertThat(CdbServerAccessTest.Raw.send(server.port(), "GET", "/exec?query=select%201&limit=2",
                Map.of("Host", host()), new byte[0]).status()).isEqualTo(200);
        backend.updated = true;
        assertThat(exec("update t set x = 1").status()).isEqualTo(200);

        assertThat(backend.asked).containsExactly(MAX_ROWS + 1, MAX_ROWS + 1, 2, MAX_ROWS + 1);
    }

    /// While one body holds most of the budget, another that needs more than is left waits its bounded time and is
    /// answered 503 without being read; once the first is written, the budget is free again.
    @Test
    void aBodyPastTheBudgetIs503() throws IOException {
        final byte[] body = lines(BUDGET_BYTES * 3 / 4);
        try (final Socket holder = CdbServerAccessTest.Raw.open(server.port())) {
            final OutputStream out = holder.getOutputStream();
            CdbServerAccessTest.Raw.head(out, "POST", "/write", Map.of("Host", host()), body.length);
            out.write(body, 0, 1);
            out.flush();

            // the holder takes its share once the server has read its headers: a body sent before may still pass
            final List<Integer> statuses = new ArrayList<>();
            final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            int status = 0;
            while (status != 503 && System.nanoTime() - deadlineNanos < 0) {
                status = CdbServerAccessTest.Raw.send(server.port(), "POST", "/write", Map.of("Host", host()), body)
                        .status();
                statuses.add(status);
            }
            assertThat(status).as(statuses.toString()).isEqualTo(503);
            assertThat(statuses).allSatisfy(seen -> assertThat(seen).isIn(204, 503));
            final byte[] statement = ("select 1 --" + " ".repeat(body.length)).getBytes(StandardCharsets.UTF_8);
            for (final CdbServerAccessTest.Answer refused : List.of(
                    CdbServerAccessTest.Raw.send(server.port(), "POST", "/write", Map.of("Host", host()), body),
                    CdbServerAccessTest.Raw.send(server.port(), "POST", "/query", Map.of("Host", host()), statement))) {
                assertThat(refused.status()).isEqualTo(503);
                assertThat(refused.head()).containsIgnoringCase("\r\nCdb-Unavailable: body-memory");
            }

            out.write(body, 1, body.length - 1);
            out.flush();
            assertThat(CdbServerAccessTest.Raw.read(holder).status()).isEqualTo(204);
        }
        final CdbServerAccessTest.Answer again = CdbServerAccessTest.Raw.send(server.port(), "POST", "/write",
                Map.of("Host", host()), body);
        assertThat(again.status()).isEqualTo(204);
    }

    /// No log line of a refused, failed, timed-out or answered request carries its statement, and a failed one names
    /// its path.
    @Test
    void logLinesNameThePathNeverTheStatement() throws IOException {
        final String statement = "select 'kept-to-itself-7f3a' from t";
        final Logger logger = Logger.getLogger(CdbServer.class.getName());
        final Level level = logger.getLevel();
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
                // records are kept in memory
            }

            @Override
            public void close() {
                // nothing is held
            }
        };
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            backend.crash = new IllegalStateException("broken");
            assertThat(exec(statement).status()).isEqualTo(500);
            backend.crash = null;
            backend.stuck = true;
            assertThat(exec(statement).status()).isEqualTo(408);
            backend.stuck = false;
            assertThat(exec(statement).status()).isEqualTo(200);
            assertThat(CdbServerAccessTest.Raw.exec(server.port(), "rebound.example:1", statement, Map.of()).status())
                    .isEqualTo(403);
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(level);
        }

        assertThat(records).anySatisfy(record -> assertThat(record.getMessage()).contains("[path=/exec]"));
        assertThat(records).allSatisfy(record -> {
            assertThat(record.getMessage()).doesNotContain("kept-to-itself");
            if (record.getThrown() != null) {
                assertThat(String.valueOf(record.getThrown().getMessage())).doesNotContain("kept-to-itself");
            }
        });
    }

    /// A backup takes as long as the store is large: it runs past a query's deadline uncancelled, and past the time a
    /// response may take to write, as that starts with the response, and its client hears that it is done.
    @Test
    void aBackupRunsPastEveryDeadlineAndIsAnswered() throws IOException {
        backend.updated = true;
        backend.runMillis = WRITE_MILLIS + WRITE_MILLIS / 2;
        final CdbServerAccessTest.Answer answer = exec("backup to '/b'");
        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body()).contains("{\"dml\":\"OK\",\"updated\":1}");
        assertThat(backend.cancels).hasSize(1).allSatisfy(cancel -> assertThat(cancel.cancelled()).isFalse());
    }

    /// Only a backup has no deadline: a query of a table named `backup` or `backup_data` keeps it, as does a statement
    /// that starts as a backup and does not parse.
    @Test
    void onlyABackupStatementHasNoDeadline() {
        for (final String sql : List.of("backup to '/b'", " /* nightly */ BACKUP TO '/b';",
                "bac\u212aup to '/b'")) {
            assertThat(Limits.deadlineMillis(sql, DEADLINE_MILLIS)).as(sql).isEqualTo(Long.MAX_VALUE);
        }
        for (final String sql : List.of("backup", "backup_data order by ts", "backup order by ts", "backup to",
                "select 1", "")) {
            assertThat(Limits.deadlineMillis(sql, DEADLINE_MILLIS)).as(sql).isEqualTo(DEADLINE_MILLIS);
        }
    }

    /// A request the JDK's server has not handed over is bounded too, as when it reads a head that never ends or writes
    /// an answer of its own: the connection is dropped at the write bound.
    @Test
    void aRequestNeverHandedOverIsDroppedAtTheWriteBound() throws IOException {
        final long startNanos = System.nanoTime();
        try (final Socket client = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            client.setSoTimeout((int) STUCK_MILLIS);
            client.getOutputStream().write("GET /exec?query=select HTTP/1.1\r\n".getBytes(StandardCharsets.US_ASCII));
            assertThat(client.getInputStream().read()).isEqualTo(-1);
        }
        assertThat(System.nanoTime() - startNanos).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(WRITE_MILLIS));
        assertThat(exec("select 1").status()).isEqualTo(200);
    }

    /// A client that does not read its answer loses its connection at the write bound: a byte it sends then fails.
    @Test
    void anAnswerNobodyReadsIsDroppedAtTheWriteBound() throws IOException {
        backend.text = "x".repeat(UNBUFFERED_BYTES);
        final long startNanos = System.nanoTime();
        try (final Socket client = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            final OutputStream request = client.getOutputStream();
            request.write(("GET /exec?query=select HTTP/1.1\r\nHost: " + host() + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            boolean dropped = false;
            while (!dropped && System.nanoTime() - startNanos < TimeUnit.MILLISECONDS.toNanos(STUCK_MILLIS)) {
                try {
                    request.write('x');
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                } catch (final IOException _) {
                    dropped = true;
                }
            }
            assertThat(dropped).isTrue();
            assertThat(System.nanoTime() - startNanos).isGreaterThanOrEqualTo(
                    TimeUnit.MILLISECONDS.toNanos(WRITE_MILLIS));
        }
        assertThat(exec("select 1").status()).isEqualTo(200);
    }

    /// The launcher sets the JDK server's request time and connection bounds from `Limits`, and keeps a bound its
    /// operator set on the command line. It leaves the JDK's response time unset, as that one counts the statement.
    @Test
    void theJdkBoundsAreSetUnlessGiven() {
        final List<String> names = List.of("sun.net.httpserver.maxReqTime", "sun.net.httpserver.maxRspTime",
                "jdk.httpserver.maxConnections");
        final List<String> before = new ArrayList<>();
        for (final String name : names) {
            before.add(System.getProperty(name));
        }
        try {
            System.clearProperty(names.get(0));
            System.clearProperty(names.get(1));
            System.setProperty(names.get(2), "7");

            CdbServer.applyJdkLimits();

            assertThat(System.getProperty(names.get(0))).isEqualTo(Integer.toString(Limits.HTTP_MAX_REQUEST_SECONDS));
            assertThat(System.getProperty(names.get(1))).isNull();
            assertThat(System.getProperty(names.get(2))).isEqualTo("7");
        } finally {
            for (int i = 0; i < names.size(); i++) {
                if (before.get(i) == null) {
                    System.clearProperty(names.get(i));
                } else {
                    System.setProperty(names.get(i), before.get(i));
                }
            }
        }
    }

    private CdbServerAccessTest.Answer exec(final String sql) throws IOException {
        return CdbServerAccessTest.Raw.exec(server.port(), host(), sql, Map.of());
    }

    // a query asked for on a socket of its own, nothing of its answer read yet
    private static Socket ask(final CdbServer other) throws IOException {
        final Socket socket = CdbServerAccessTest.Raw.open(other.port());
        CdbServerAccessTest.Raw.head(socket.getOutputStream(), "GET", "/exec?query=select",
                Map.of("Host", "127.0.0.1:" + other.port()), 0);
        return socket;
    }

    // true when the server closes without a byte; the request it never read makes the close a reset
    private static boolean closedUnanswered(final Socket socket) throws IOException {
        try {
            return socket.getInputStream().read() == -1;
        } catch (final SocketException _) {
            return true;
        }
    }

    private void awaitRunning(final int queries) {
        Waits.awaitTrue(() -> backend.cancels.size() >= queries);
    }

    // a server whose queries may run until the fake gives up
    private CdbServer startPatient() {
        return CdbServer.start(backend, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null,
                new CdbServer.Bounds(STUCK_MILLIS, MAX_ROWS, BUDGET_BYTES, BODY_WAIT_MILLIS, STUCK_MILLIS,
                        PATIENT_STOP_SECONDS));
    }

    private String host() {
        return "127.0.0.1:" + server.port();
    }

    // line protocol of about `bytes` bytes, whole lines
    private static byte[] lines(final long bytes) {
        final String line = "t f=1i 1\n";
        return line.repeat((int) (bytes / line.length())).getBytes(StandardCharsets.UTF_8);
    }

    /// Answers a query of `rows` rows, or a change; with `stuck`, runs until its cancel or `STUCK_MILLIS`, then fails
    /// as the engine does; with `crash`, throws it; with `runMillis`, runs that long; with `text`, answers it
    /// once. Records the rows each query asked for and each cancel.
    private static final class Slow implements CdbServer.Backend {

        final List<Integer> asked = new CopyOnWriteArrayList<>();
        final List<CdbCancel> cancels = new CopyOnWriteArrayList<>();
        // the fields below: written by the test thread between requests, read by the request's virtual thread, which
        // also clears text
        volatile boolean stuck;
        volatile boolean updated;
        volatile boolean failAfterCancel;
        volatile int rows = 1;
        volatile RuntimeException crash;
        volatile long runMillis;
        volatile String text;

        @Override
        public Rows run(final String sql, final int maxRows, final Long maxLagMillis) {
            throw new UnsupportedOperationException("the server passes a cancel");
        }

        @Override
        public Rows run(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
                final CdbCancel cancel) {
            asked.add(maxRows);
            cancels.add(cancel);
            if (crash != null) {
                throw crash;
            }
            if (failAfterCancel) {
                cancel.cancel();
                throw new CdbException("commit in doubt [table=t]", -1);
            }
            if (stuck) {
                // the engine's drain checks its cancel at each page; this one at each millisecond
                final long startNanos = System.nanoTime();
                while (!cancel.cancelled()
                        && System.nanoTime() - startNanos < TimeUnit.MILLISECONDS.toNanos(STUCK_MILLIS)) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                }
                throw CdbException.queryCancelled();
            }
            final long runNanos = TimeUnit.MILLISECONDS.toNanos(runMillis);
            final long fromNanos = System.nanoTime();
            while (System.nanoTime() - fromNanos < runNanos) {
                LockSupport.parkNanos(runNanos - (System.nanoTime() - fromNanos));
            }
            if (text != null) {
                final String answer = text;
                text = null;
                return FakeRows.query(-1, List.of("s", CdbType.VARCHAR), List.of(List.of(answer)));
            }
            if (updated) {
                return FakeRows.updated(1);
            }
            final List<List<Object>> cells = new ArrayList<>();
            for (long i = 0; i < Math.min(rows, maxRows); i++) {
                cells.add(List.of(i));
            }
            return FakeRows.query(-1, List.of("n", CdbType.LONG), cells);
        }

        @Override
        public CdbAppender appender() {
            return new RecordingAppender();
        }
    }
}
