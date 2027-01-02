package dev.marregui.cdb.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.entry.Answer;
import dev.marregui.cdb.internal.entry.RowPage;
import dev.marregui.cdb.internal.request.StatementOptions;
import dev.marregui.cdb.internal.server.wire.ArrowReader;
import dev.marregui.cdb.internal.server.wire.ArrowWriter;
import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `/arrow` over HTTP: the rows of `/exec` as an Arrow stream, the same parameters, secrets and refusals, an error
/// before the first batch as `/exec` answers it, one after it as a connection cut with no end marker, and a client that
/// stops reading given up within the write bound.
class ArrowServerTest {

    /// Loopback answers in milliseconds; ten seconds only bound a hung server.
    private static final Duration WAIT = Duration.ofSeconds(10);
    /// Shorter than the slow query of these tests takes whole, longer than it takes between two batches.
    private static final long DEADLINE_MILLIS = 400;
    private static final long WRITE_MILLIS = 600;
    private static final CdbServer.Bounds SHORT = new CdbServer.Bounds(DEADLINE_MILLIS, 10, 1 << 20, 1_000,
            WRITE_MILLIS, 1);
    /// A busy machine takes more than `WRITE_MILLIS` to build a first part of 8 MiB, and an answer given up before that
    /// is out is empty.
    private static final long LARGE_WRITE_MILLIS = 3_000;
    private static final CdbServer.Bounds LARGE = new CdbServer.Bounds(DEADLINE_MILLIS, 10, 1 << 20, 1_000,
            LARGE_WRITE_MILLIS, 1);
    /// Longer than a test keeps a stream open.
    private static final CdbServer.Bounds LONG = new CdbServer.Bounds(WAIT.toMillis(), 10, 1 << 20, 1_000,
            WAIT.toMillis(), 1);
    /// A JVM that starts beside a full build needs seconds; a minute only bounds a hung one.
    private static final long LAUNCH_SECONDS = 60;
    private static final Pattern PORT = Pattern.compile("cdb serving \\[.*, port=(\\d+)");
    /// Its 5,000th row holds no JSON: some batches are out by then.
    private static final String FAILS_LATER = "SELECT x, cast(CASE WHEN x = 5000 THEN 'no' ELSE '[]' END AS json) j"
            + ", cast('repeated' AS SYMBOL) s FROM long_sequence(100000)";

    @TempDir
    private Path root;
    private HttpClient client;
    private Cdb cdb;
    private String owner;
    private String readOnly;
    private CdbServer server;

    /// A store with a table of three rows, one of them NULL, behind a server that asks for secrets.
    @BeforeEach
    void start() throws IOException {
        client = HttpClient.newHttpClient();
        cdb = Cdb.open(root.resolve("data"));
        cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY", 0);
        cdb.run("INSERT INTO t VALUES ('2026-01-01T00:00:00Z', 1, 'a'), ('2026-01-02T00:00:00Z', null, null),"
                + " ('2026-01-03T00:00:00Z', 3, 'c')", 0);
        final Path auth = root.resolve("auth");
        final Secrets secrets = Secrets.load(auth);
        owner = Files.readString(auth.resolve(Secrets.OWNER_FILE), StandardCharsets.US_ASCII).strip();
        readOnly = Files.readString(auth.resolve(Secrets.READ_ONLY_FILE), StandardCharsets.US_ASCII).strip();
        server = CdbServer.start(cdb, loopback(), secrets, null);
    }

    /// Stops the server, the store and the client.
    @AfterEach
    void stop() {
        server.close();
        cdb.close();
        client.close();
    }

    /// `GET` and `POST` answer the rows of the statement, with the media type of an Arrow stream, `limit` as `/exec`
    /// takes it and `$1` as `/query` binds it.
    @Test
    void answersAQueryAsAnArrowStream() throws Exception {
        final List<List<Object>> rows = List.of(List.of(1_767_225_600_000_000L, 1L, "a"),
                Arrays.asList(1_767_312_000_000_000L, null, null),
                List.of(1_767_398_400_000_000L, 3L, "c"));

        final HttpResponse<byte[]> got = get("SELECT * FROM t", "", owner);
        final HttpResponse<byte[]> posted = post("{\"sql\":\"SELECT * FROM t WHERE n = $1\",\"params\":[3]}", owner);

        assertThat(got.statusCode()).isEqualTo(200);
        assertThat(got.headers().firstValue("Content-Type")).hasValue(ArrowWriter.CONTENT_TYPE);
        final ArrowReader.Stream read = ArrowReader.read(got.body());
        assertThat(read.columns()).containsExactly(new ArrowReader.Column("ts", CdbType.TIMESTAMP),
                new ArrowReader.Column("n", CdbType.LONG), new ArrowReader.Column("s", CdbType.VARCHAR));
        assertThat(read.rows()).isEqualTo(rows);
        assertThat(posted.statusCode()).isEqualTo(200);
        assertThat(ArrowReader.read(posted.body()).rows()).containsExactly(rows.get(2));
        assertThat(ArrowReader.read(get("SELECT * FROM t", "&limit=1", owner).body()).rows())
                .containsExactly(rows.get(0));
        assertThat(ArrowReader.read(get("SELECT * FROM t", "&limit=2,3", owner).body()).rows())
                .containsExactly(rows.get(1), rows.get(2));
        assertThat(ArrowReader.read(get("SELECT * FROM t WHERE n = 9", "", owner).body()).rows()).isEmpty();
    }

    /// A query of many pages comes whole, its order kept, in batches of a page at most.
    @Test
    void manyPagesComeInOrder() throws Exception {
        final ArrowReader.Stream read = ArrowReader.read(
                get("SELECT x FROM long_sequence(100000)", "", readOnly).body());

        assertThat(read.batchRows()).hasSizeGreaterThan(90).allSatisfy(rows -> assertThat(rows).isBetween(1, 1_024));
        assertThat(read.rows()).hasSize(100_000);
        for (int row = 0; row < 100_000; row++) {
            assertThat(read.rows().get(row)).isEqualTo(List.of(row + 1L));
        }
    }

    /// An error before the first batch is `/exec`'s own answer, word for word: a statement that does not parse, a table
    /// that is not there, a bad limit; one of a body is `/query`'s, its position in the body's text.
    @Test
    void anErrorBeforeTheFirstBatchIsTheOneOfExec() throws Exception {
        for (final String target : List.of("?query=" + encoded("SELECT FROM"), "?query=" + encoded("SELECT * FROM u"),
                "?query=" + encoded("SELECT 1") + "&limit=x", "?query=")) {
            final HttpResponse<byte[]> exec = send(request("/exec" + target, owner).GET());
            final HttpResponse<byte[]> arrow = send(request("/arrow" + target, owner).GET());
            assertThat(arrow.statusCode()).as(target).isEqualTo(exec.statusCode());
            assertThat(text(arrow)).as(target).isEqualTo(text(exec));
        }
        final String body = "{\"sql\":\"SELECT $1, nope FROM t\",\"params\":[\"a long parameter\"]}";
        final HttpResponse<byte[]> query = send(request("/query", owner)
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        final HttpResponse<byte[]> arrow = post(body, owner);
        assertThat(arrow.statusCode()).isEqualTo(400).isEqualTo(query.statusCode());
        assertThat(text(arrow)).contains("\"position\":11").isEqualTo(text(query));
        final String view = "{\"sql\":\"EXPLAIN CREATE MATERIALIZED VIEW v AS SELECT ts, max(n) m FROM t WHERE n > $1"
                + " SAMPLE BY 1h\",\"params\":[3]}";
        final HttpResponse<byte[]> refused = post(view, owner);
        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat(text(refused)).contains("cannot create a materialized view with a parameter").isEqualTo(
                text(send(request("/query", owner).POST(HttpRequest.BodyPublishers.ofString(view)))));
    }

    /// An invalid dictionary option is a request error. An explicit false produces the default stream.
    @Test
    void validatesSymbolDictionaryOption() throws Exception {
        final String sql = "SELECT s FROM t";
        assertThat(get(sql, "&symbol_dictionary=1", owner).statusCode()).isEqualTo(400);
        assertThat(get(sql, "&symbol_dictionary=false", owner).body()).isEqualTo(get(sql, "", owner).body());
        final HttpResponse<byte[]> invalid = send(request("/arrow?symbol_dictionary=1", owner)
                .POST(HttpRequest.BodyPublishers.ofString(sql)));
        assertThat(invalid.statusCode()).isEqualTo(400);
    }

    /// The secrets and roles of `/exec` hold: none is 401, the read-only one reads and is refused a change with 403,
    /// a page's `Origin` and another machine's name are 403.
    @Test
    void theSecretsOfExecHold() throws Exception {
        final HttpResponse<byte[]> none = send(HttpRequest.newBuilder(uri("/arrow?query=SELECT%201")).GET());
        assertThat(none.statusCode()).isEqualTo(401);
        assertThat(none.headers().firstValue("WWW-Authenticate")).hasValue("Bearer realm=\"cdb\"");
        assertThat(get("SELECT 1", "", "0".repeat(64)).statusCode()).isEqualTo(401);
        assertThat(send(HttpRequest.newBuilder(uri("/arrow")).POST(HttpRequest.BodyPublishers.ofString("{}")))
                .statusCode()).isEqualTo(401);

        assertThat(get("SELECT 1", "", readOnly).statusCode()).isEqualTo(200);
        final HttpResponse<byte[]> change = get("DROP TABLE t", "", readOnly);
        assertThat(change.statusCode()).isEqualTo(403);
        assertThat(text(change)).contains("refuse a statement that changes the store with the read-only secret");

        assertThat(send(request("/arrow?query=SELECT%201", owner).header("Origin", "http://127.0.0.1").GET())
                .statusCode()).isEqualTo(403);
        assertThat(CdbServerAccessTest.Raw.send(server.port(), "GET", "/arrow?query=SELECT%201",
                Map.of("Host", "rebound.example", "Authorization", "Bearer " + owner), new byte[0]).status())
                .isEqualTo(403);
        assertThat(cdb.run("SELECT count() FROM t", 0).getLong(0, 0)).isEqualTo(3L);
    }

    /// A statement that changes the store is refused to the owner too, on `GET` and `POST`, and changes nothing; any
    /// other method is 405.
    @Test
    void onlyReadsAreAnswered() throws Exception {
        for (final String sql : List.of("DROP TABLE t", "TRUNCATE TABLE t", "UPDATE t SET n = 7",
                "INSERT INTO t VALUES ('2026-01-04T00:00:00Z', 4, 'd')", "CREATE TABLE u (n LONG)")) {
            final HttpResponse<byte[]> got = get(sql, "", owner);
            assertThat(got.statusCode()).as(sql).isEqualTo(400);
            assertThat(text(got)).contains("refuse a statement that changes the store [path=/arrow]");
            assertThat(post("{\"sql\":\"" + sql + "\"}", owner).statusCode()).as(sql).isEqualTo(400);
        }
        assertThat(cdb.run("SELECT sum(n) FROM t", 0).getLong(0, 0)).isEqualTo(4L);
        assertThat(cdb.run("SHOW TABLES", 0).rowCount()).isEqualTo(1);

        final HttpResponse<byte[]> put = send(request("/arrow", owner)
                .PUT(HttpRequest.BodyPublishers.ofString("SELECT 1")));
        assertThat(put.statusCode()).isEqualTo(405);
        assertThat(text(put)).contains("allowed=GET|POST");
    }

    /// A query that fails once batches are out has its connection cut: the client's read fails, what came has no end
    /// marker, the log holds the reason and `/metrics` counts the answer as cut.
    @ParameterizedTest
    @ValueSource(strings = {"", "&symbol_dictionary=true"})
    void aFailureLaterCutsTheConnection(final String option) throws Exception {
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler capture = capture(records);
        try {
            assertThatThrownBy(() -> get(FAILS_LATER, option, owner)).isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
        } finally {
            Logger.getLogger(CdbServer.class.getName()).removeHandler(capture);
        }

        assertThat(records).anySatisfy(record -> assertThat(record.getThrown()).isInstanceOf(CdbException.class)
                .hasMessageContaining("JSON"));
        awaitMetric("cdb_http_requests_total{path=\"/arrow\",status=\"cut\"} 1");
        final byte[] body = rawBody(FAILS_LATER, option);
        assertThat(body.length).isGreaterThan(1_024 * Long.BYTES);
        assertThat(new String(body, StandardCharsets.ISO_8859_1)).doesNotEndWith("\r\n0\r\n\r\n");
        assertThat(get("SELECT 1", "", owner).statusCode()).isEqualTo(200);
    }

    /// A query may run past its deadline as long as batches keep coming; one that stays that long without a batch is
    /// cancelled, and answered 408 when nothing was sent. The row limit of `/exec` does not hold.
    @Test
    void theDeadlineCountsFromTheLastBatch() throws Exception {
        final Paced backend = new Paced();
        try (final CdbServer paced = CdbServer.start(backend, loopback(), null, SHORT)) {
            backend.batches = 10;
            backend.pauseMillis = DEADLINE_MILLIS / 4;
            final long startNanos = System.nanoTime();
            final HttpResponse<byte[]> whole = open(paced, "");
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)).isGreaterThan(DEADLINE_MILLIS);
            assertThat(ArrowReader.read(whole.body()).rows()).hasSize(10 * Paced.BATCH_ROWS);

            backend.pauseMillis = 0;
            backend.stuckAt = 0;
            final HttpResponse<byte[]> late = open(paced, "");
            assertThat(late.statusCode()).isEqualTo(408);
            assertThat(text(late)).contains("cancel query past its deadline [deadlineMillis=" + DEADLINE_MILLIS);

            backend.stuckAt = 3;
            assertThatThrownBy(() -> open(paced, "")).isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
        }
    }

    /// A client that stops reading holds its query for the write bound and no longer: the query ends, the memory it
    /// held is given back, `/metrics` counts the answer as cut, and other clients are answered meanwhile.
    @ParameterizedTest
    @ValueSource(strings = {"", "&symbol_dictionary=true"})
    void aClientThatStopsReadingIsGivenUp(final String option) throws Exception {
        final Paced backend = new Paced();
        if (!option.isEmpty()) {
            // A repeated narrow symbol packs too tightly to fill the socket promptly.
            backend.batch = FakeRows.page(-1, List.of("s", CdbType.SYMBOL), List.of(List.of("x".repeat(8 << 20))));
        }
        final long usedBefore = QueryMemory.budget().usedBytes();
        try (final CdbServer paced = CdbServer.start(backend, loopback(), null, LARGE);
             final Socket silent = CdbServerAccessTest.Raw.open(paced.port())) {
            backend.batches = Integer.MAX_VALUE;
            CdbServerAccessTest.Raw.head(silent.getOutputStream(), "GET", "/arrow?query=SELECT%201" + option,
                    Map.of("Host", "127.0.0.1:" + paced.port()), 0);
            assertThat(silent.getInputStream().read()).isEqualTo('H');

            await(() -> QueryMemory.budget().usedBytes() > usedBefore);
            final long startNanos = System.nanoTime();
            await(() -> backend.failure != null);
            final long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertThat(tookMillis).isLessThan(LARGE_WRITE_MILLIS + WAIT.toMillis() / 2);
            assertThat(backend.failure).isInstanceOf(IOException.class);
            await(() -> QueryMemory.budget().usedBytes() == usedBefore);
            final HttpResponse<byte[]> metrics = send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + paced.port() + "/metrics")).GET());
            assertThat(text(metrics)).contains("cdb_http_requests_total{path=\"/arrow\",status=\"cut\"} 1\n");
            backend.batches = 1;
            assertThat(open(paced, option).statusCode()).isEqualTo(200);
        }
    }

    /// A client that reads slowly but never stops takes one batch of 40 MB whole, in several times the write bound: the
    /// bound is of each part the answer sends, not of all the rows a query hands over at once.
    @Test
    void aSlowClientTakesALargeBatchWhole() throws Exception {
        final Paced backend = new Paced();
        final int rows = 20 * Paced.BATCH_ROWS;
        backend.batch = texts(rows, 2_000);
        backend.batches = 1;
        try (final CdbServer paced = CdbServer.start(backend, loopback(), null, SHORT);
             final Socket slow = ask(paced)) {
            final InputStream in = slow.getInputStream();
            final byte[] part = new byte[1 << 16];
            final StringBuilder last = new StringBuilder();
            final long startNanos = System.nanoTime();
            long bytes = 0L;
            for (int count = in.read(part); count >= 0; count = in.read(part)) {
                bytes += count;
                last.append(new String(part, Math.max(0, count - 8), Math.min(8, count), StandardCharsets.ISO_8859_1));
                last.delete(0, Math.max(0, last.length() - 8));
                // 16 bytes a microsecond: a part of 1 MiB well within the bound
                final long dueNanos = bytes * 1_000L / 16L;
                LockSupport.parkNanos(dueNanos - (System.nanoTime() - startNanos));
            }

            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)).isGreaterThan(2 * WRITE_MILLIS);
            assertThat(bytes).isGreaterThan(rows * 2_000L);
            assertThat(last).endsWith("\r\n0\r\n\r\n");
            assertThat(backend.failure).isNull();
        }
    }

    /// A batch reaches the client when it is written, not when more follows it or the answer ends.
    @Test
    void aBatchIsSentAtOnce() throws Exception {
        final Paced backend = new Paced();
        backend.batch = texts(1, 100);
        backend.batches = 2;
        backend.stuckAt = 1;
        try (final CdbServer paced = CdbServer.start(backend, loopback(), null, LONG);
             final Socket socket = ask(paced)) {
            assertThat(readTo(socket, "x".repeat(100))).contains("x".repeat(100));
            assertThat(backend.failure).isNull();
        }
    }

    /// A query is asked for as many rows as its client wants, all of them when it names no bound: the one of `/exec`,
    /// here 10, does not hold.
    @Test
    void theRowLimitOfExecDoesNotHold() throws Exception {
        final Paced backend = new Paced();
        backend.batches = 1;
        try (final CdbServer paced = CdbServer.start(backend, loopback(), null, SHORT)) {
            assertThat(open(paced, "").statusCode()).isEqualTo(200);
            assertThat(backend.maxRows).isZero();
            assertThat(open(paced, "&limit=50").statusCode()).isEqualTo(200);
            assertThat(backend.maxRows).isEqualTo(50);
        }
    }

    /// With as many streams open as may be, one more is refused with 503 and the limit, and the 64 requests in flight
    /// are still to be had: 63 statements that wait and `/ready`. The gauge follows the streams, and one that ends
    /// makes room.
    @Test
    void streamsAreBoundedApartFromOtherRequests() throws Exception {
        final Paced backend = new Paced();
        final List<Socket> open = new ArrayList<>();
        try (final CdbServer paced = CdbServer.start(backend, loopback(), null, LONG)) {
            try {
                backend.batches = Integer.MAX_VALUE;
                for (int i = 0; i < Limits.MAX_ARROW_STREAMS; i++) {
                    final Socket socket = ask(paced);
                    open.add(socket);
                    assertThat(socket.getInputStream().read()).isEqualTo('H');
                }
                try (final Socket refused = ask(paced)) {
                    // its status first: a stream let through has no end
                    assertThat(new String(refused.getInputStream().readNBytes(12), StandardCharsets.US_ASCII))
                            .isEqualTo("HTTP/1.1 503");
                    assertThat(readTo(refused, "[limit=16]"))
                            .containsIgnoringCase("\r\nCdb-Unavailable: streams\r\n")
                            .contains("refuse a stream over the limit of streams at once [limit=16]");
                }
                assertThat(text(metrics(paced))).contains("\ncdb_arrow_streams 16\n");

                backend.held = true;
                for (int i = 1; i < Limits.MAX_REQUESTS; i++) {
                    final Socket socket = CdbServerAccessTest.Raw.open(paced.port());
                    open.add(socket);
                    CdbServerAccessTest.Raw.head(socket.getOutputStream(), "GET", "/exec?query=SELECT%201",
                            Map.of("Host", "127.0.0.1:" + paced.port()), 0);
                }
                await(() -> backend.running.get() == Limits.MAX_REQUESTS - 1);
                assertThat(send(HttpRequest.newBuilder(uri(paced, "/ready")).GET()).statusCode()).isEqualTo(200);
            } finally {
                backend.held = false;
                for (final Socket socket : open) {
                    socket.close();
                }
            }

            final long startNanos = System.nanoTime();
            while (!text(metrics(paced)).contains("\ncdb_arrow_streams 0\n")) {
                assertThat(System.nanoTime() - startNanos).as("nanoseconds waited").isLessThan(WAIT.toNanos());
            }
            backend.batches = 1;
            assertThat(open(paced, "").statusCode()).isEqualTo(200);
        }
    }

    /// With one place left, a client that reads a part of each of a hundred answers, one after the other, is refused
    /// none: each waits until the server has seen that the one before was left, which it does as it sends a batch.
    @Test
    void answersLeftOneAfterAnotherRefuseNone() throws Exception {
        final Paced backend = new Paced();
        backend.batches = Integer.MAX_VALUE;
        // of a few bytes, so no stream stands still in the middle of one
        backend.batch = texts(1, 1);
        backend.pauseMillis = 5;
        final List<Socket> open = new ArrayList<>();
        try (final CdbServer paced = CdbServer.start(backend, loopback(), null, LONG)) {
            try {
                for (int i = 1; i < Limits.MAX_ARROW_STREAMS; i++) {
                    final Socket socket = ask(paced);
                    open.add(socket);
                    assertThat(socket.getInputStream().read()).isEqualTo('H');
                }
                for (int i = 0; i < 100; i++) {
                    try (final Socket left = ask(paced)) {
                        assertThat(new String(left.getInputStream().readNBytes(12), StandardCharsets.US_ASCII))
                                .as("answer %d", i).isEqualTo("HTTP/1.1 200");
                    }
                }
            } finally {
                for (final Socket socket : open) {
                    socket.close();
                }
            }
        }
    }

    /// A stream that waits for a place is none of the 64 requests in flight: `/ready` is answered beside 63 statements
    /// while it waits. The wait is short, so a machine that stands still may need another try.
    @Test
    void aStreamThatWaitsKeepsNoRequestOut() throws Exception {
        final Paced backend = new Paced();
        final List<Socket> open = new ArrayList<>();
        try (final CdbServer paced = CdbServer.start(backend, loopback(), null, LONG)) {
            try {
                backend.batches = Integer.MAX_VALUE;
                for (int i = 0; i < Limits.MAX_ARROW_STREAMS; i++) {
                    final Socket socket = ask(paced);
                    open.add(socket);
                    assertThat(socket.getInputStream().read()).isEqualTo('H');
                }
                backend.held = true;
                for (int i = 1; i < Limits.MAX_REQUESTS; i++) {
                    final Socket socket = CdbServerAccessTest.Raw.open(paced.port());
                    open.add(socket);
                    CdbServerAccessTest.Raw.head(socket.getOutputStream(), "GET", "/exec?query=SELECT%201",
                            Map.of("Host", "127.0.0.1:" + paced.port()), 0);
                }
                await(() -> backend.running.get() == Limits.MAX_REQUESTS - 1);

                boolean answeredMeanwhile = false;
                for (int i = 0; i < 20 && !answeredMeanwhile; i++) {
                    try (final Socket waiting = ask(paced)) {
                        while (!answeredMeanwhile && waiting.getInputStream().available() == 0) {
                            answeredMeanwhile = isReady(paced) && waiting.getInputStream().available() == 0;
                        }
                    }
                }
                assertThat(answeredMeanwhile).isTrue();
            } finally {
                backend.held = false;
                for (final Socket socket : open) {
                    socket.close();
                }
            }
        }
    }

    /// A deadline that passes just as a batch arrives still cancels the query once the batch is sent, and the log says
    /// it was the deadline, not the server's stop.
    @ParameterizedTest
    @ValueSource(strings = {"", "&symbol_dictionary=true"})
    void aDeadlineThatPassesAsABatchArrivesIsNamed(final String option) throws Exception {
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler capture = capture(records);
        final Paced backend = new Paced();
        backend.batch = Paced.SYMBOL_BATCH;
        backend.batches = 3;
        backend.stuckAt = 1;
        backend.late = true;
        try (final CdbServer paced = CdbServer.start(backend, loopback(), null, SHORT)) {
            assertThatThrownBy(() -> open(paced, option)).isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
            await(() -> records.stream().anyMatch(record -> record.getThrown() instanceof CdbException));
        } finally {
            Logger.getLogger(CdbServer.class.getName()).removeHandler(capture);
        }

        assertThat(records).anySatisfy(record -> assertThat(record.getThrown()).isInstanceOf(CdbException.class)
                .hasMessageStartingWith("cancel query past its deadline [deadlineMillis=" + DEADLINE_MILLIS));
    }

    /// A stream its client leaves, and one the server's stop ends, each leave one line in the log that says which.
    @Test
    void aStreamCutShortIsLogged() throws Exception {
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler capture = capture(records);
        final Paced backend = new Paced();
        backend.batches = Integer.MAX_VALUE;
        final CdbServer paced = CdbServer.start(backend, loopback(), null, SHORT);
        try {
            try (final Socket leaving = ask(paced)) {
                assertThat(leaving.getInputStream().read()).isEqualTo('H');
            }
            await(() -> cuts(records).size() == 1);
            assertThat(cuts(records).getFirst()).startsWith("cut answer its client did not take [path=/arrow, error=");

            try (final Socket reading = ask(paced)) {
                assertThat(reading.getInputStream().read()).isEqualTo('H');
                paced.close();
            }
            assertThat(cuts(records)).hasSize(2).last().asString()
                    .startsWith("cut answer as the server stops [path=/arrow, error=");
        } finally {
            paced.close();
            Logger.getLogger(CdbServer.class.getName()).removeHandler(capture);
        }
    }

    /// A stop that cancels a stream between two batches leaves the same one line, and no warning: nothing went wrong.
    @Test
    void aStreamCancelledByTheStopIsLoggedOnce() throws Exception {
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler capture = capture(records);
        final Paced backend = new Paced();
        // small enough for the socket to take whole, so that no write is under way when the cancel comes
        backend.batch = texts(1, 10);
        backend.batches = 3;
        backend.stuckAt = 1;
        final CdbServer paced = CdbServer.start(backend, loopback(), null, LONG);
        try (final Socket reading = ask(paced)) {
            assertThat(reading.getInputStream().read()).isEqualTo('H');
            paced.close();
            assertThat(backend.failure).isInstanceOf(CdbException.class);
            assertThat(cuts(records)).singleElement().asString()
                    .startsWith("cut answer as the server stops [path=/arrow, error=")
                    .contains("cancel query as the server stops [ranMillis=");
            assertThat(records).extracting(LogRecord::getLevel).doesNotContain(Level.WARNING);
        } finally {
            paced.close();
            Logger.getLogger(CdbServer.class.getName()).removeHandler(capture);
        }
    }

    /// The line of a stream cut by a stop signal is in the log of the process, whose own hook ends logging at the same
    /// signal.
    @Test
    void aStopSignalLeavesItsLineInTheLog() throws Exception {
        final Path log = root.resolve("launched.log");
        final Process launched = ChildJvm.serve(root.resolve("launched").toString(), "0")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            final long startNanos = System.nanoTime();
            Matcher serving = PORT.matcher(Files.readString(log));
            while (!serving.find()) {
                assertThat(launched.isAlive()).as("alive").isTrue();
                assertThat(System.nanoTime() - startNanos).isLessThan(TimeUnit.SECONDS.toNanos(LAUNCH_SECONDS));
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
                serving = PORT.matcher(Files.readString(log));
            }
            final int port = Integer.parseInt(serving.group(1));
            try (final Socket reading = CdbServerAccessTest.Raw.open(port)) {
                CdbServerAccessTest.Raw.head(reading.getOutputStream(), "GET", "/arrow?query="
                        + encoded("SELECT x FROM long_sequence(4000000000)"), Map.of("Host", "127.0.0.1:" + port), 0);
                assertThat(reading.getInputStream().read()).isEqualTo('H');
                launched.destroy();
                assertThat(launched.waitFor(LAUNCH_SECONDS, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(Files.readString(log)).containsOnlyOnce("cut answer as the server stops [path=/arrow, error=");
        } finally {
            launched.destroyForcibly();
        }
    }

    // a stream asked for on a socket of its own, nothing of its answer read yet
    private static Socket ask(final CdbServer other) throws IOException {
        final Socket socket = CdbServerAccessTest.Raw.open(other.port());
        CdbServerAccessTest.Raw.head(socket.getOutputStream(), "GET", "/arrow?query=SELECT%201",
                Map.of("Host", "127.0.0.1:" + other.port()), 0);
        return socket;
    }

    private static void await(final BooleanSupplier condition) {
        final long startNanos = System.nanoTime();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - startNanos).as("nanoseconds waited").isLessThan(WAIT.toNanos());
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private static Handler capture(final List<LogRecord> records) {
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
        Logger.getLogger(CdbServer.class.getName()).addHandler(capture);
        return capture;
    }

    private static List<String> cuts(final List<LogRecord> records) {
        return records.stream().map(LogRecord::getMessage).filter(message -> message.startsWith("cut answer")).toList();
    }

    private static String encoded(final String sql) {
        return URLEncoder.encode(sql, StandardCharsets.UTF_8);
    }

    // false when the server closed the connection, as it does with a request over the limit of those in flight
    private static boolean isReady(final CdbServer other) throws IOException {
        try (final Socket socket = CdbServerAccessTest.Raw.open(other.port())) {
            CdbServerAccessTest.Raw.head(socket.getOutputStream(), "GET", "/ready",
                    Map.of("Host", "127.0.0.1:" + other.port()), 0);
            return socket.getInputStream().read() == 'H';
        } catch (final SocketException _) {
            return false;
        }
    }

    private static InetSocketAddress loopback() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    }

    // what came on the socket up to and with `end`, or all of it when the server closes sooner
    private static String readTo(final Socket socket, final String end) throws IOException {
        final StringBuilder answer = new StringBuilder();
        final byte[] part = new byte[8_192];
        for (int count = socket.getInputStream().read(part); count >= 0; count = socket.getInputStream().read(part)) {
            answer.append(new String(part, 0, count, StandardCharsets.ISO_8859_1));
            if (answer.indexOf(end) >= 0) {
                break;
            }
        }
        return answer.toString();
    }

    private static String text(final HttpResponse<byte[]> response) {
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private static RowPage texts(final int rows, final int length) {
        return FakeRows.page(-1, List.of("n", CdbType.LONG, "s", CdbType.VARCHAR),
                Collections.nCopies(rows, List.of(1L, "x".repeat(length))));
    }

    private static URI uri(final CdbServer other, final String target) {
        return URI.create("http://127.0.0.1:" + other.port() + target);
    }

    // the request is counted just after its connection drops
    private void awaitMetric(final String line) throws Exception {
        final long startNanos = System.nanoTime();
        String metrics;
        do {
            metrics = text(send(request("/metrics", owner).GET()));
        } while (!metrics.contains(line) && System.nanoTime() - startNanos < WAIT.toNanos());
        assertThat(metrics).contains(line);
    }

    private HttpResponse<byte[]> get(final String sql, final String extra, final String secret) throws Exception {
        return send(request("/arrow?query=" + encoded(sql) + extra, secret).GET());
    }

    private HttpResponse<byte[]> metrics(final CdbServer other) throws Exception {
        return send(HttpRequest.newBuilder(uri(other, "/metrics")).GET());
    }

    // the answer of a server without secrets
    private HttpResponse<byte[]> open(final CdbServer other, final String extra) throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + other.port() + "/arrow?query=SELECT%201"
                + extra)).GET());
    }

    private HttpResponse<byte[]> post(final String body, final String secret) throws Exception {
        return send(request("/arrow", secret).POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    // the body as it came on the socket, its chunks' sizes included, to where the server closed it
    private byte[] rawBody(final String sql, final String option) throws IOException {
        try (final Socket socket = CdbServerAccessTest.Raw.open(server.port())) {
            CdbServerAccessTest.Raw.head(socket.getOutputStream(), "GET", "/arrow?query=" + encoded(sql) + option,
                    Map.of("Host", "127.0.0.1:" + server.port(), "Authorization", "Bearer " + owner), 0);
            final InputStream in = socket.getInputStream();
            final ByteArrayOutputStream answer = new ByteArrayOutputStream();
            final byte[] part = new byte[8_192];
            try {
                for (int count = in.read(part); count >= 0; count = in.read(part)) {
                    answer.write(part, 0, count);
                }
            } catch (final IOException _) {
                // a reset is a cut as well: what came before it is what a client has
            }
            final String all = answer.toString(StandardCharsets.ISO_8859_1);
            return all.substring(all.indexOf("\r\n\r\n") + 4).getBytes(StandardCharsets.ISO_8859_1);
        }
    }

    private HttpRequest.Builder request(final String target, final String secret) {
        return HttpRequest.newBuilder(uri(target)).header("Authorization", "Bearer " + secret);
    }

    // the whole answer; the client's own timeout ends once the status is in, so the wait bounds the body
    private HttpResponse<byte[]> send(final HttpRequest.Builder request) throws Exception {
        return client.sendAsync(request.timeout(WAIT).build(), HttpResponse.BodyHandlers.ofByteArray())
                .get(2L * WAIT.toMillis(), TimeUnit.MILLISECONDS);
    }

    private URI uri(final String target) {
        return URI.create("http://127.0.0.1:" + server.port() + target);
    }

    /// Hands over `batches` batches within a query's memory, `pauseMillis` before each; unless told otherwise they are
    /// of 1,000 rows and 2 MB, more than a query holds uncounted. At batch `stuckAt` it waits for its cancel as the
    /// engine does; when `late` it then hands the batch over all the same. Notes what ended a query early.
    private static final class Paced extends FakeEngine {

        static final int BATCH_ROWS = 1_000;
        private static final RowPage BATCH = texts(BATCH_ROWS, 2_000);
        private static final RowPage SYMBOL_BATCH = FakeRows.page(-1, List.of("n", CdbType.LONG, "s", CdbType.SYMBOL),
                Collections.nCopies(BATCH_ROWS, List.of(1L, "x".repeat(2_000))));

        // the statements of /exec that wait
        final AtomicInteger running = new AtomicInteger();
        // written by the test thread between requests, read by the request's
        volatile RowPage batch = BATCH;
        volatile int batches;
        // written by the test thread, read by the requests' of /exec, which wait while it is set
        volatile boolean held;
        volatile boolean late;
        volatile long pauseMillis;
        volatile int stuckAt = -1;
        // written by the request's thread, read by the test's
        volatile Throwable failure;
        volatile int maxRows = -1;

        @Override
        public Answer run(final String sql, final StatementOptions options) {
            running.incrementAndGet();
            final long startNanos = System.nanoTime();
            while (held && System.nanoTime() - startNanos < WAIT.toNanos()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            running.decrementAndGet();
            return FakeRows.query(-1, List.of("n", CdbType.LONG), List.of(List.of(1L)));
        }

        @Override
        public <X extends Throwable> void stream(final String sql, final StatementOptions options, final Pages<X> pages)
                throws X {
            maxRows = options.maxRows();
            try {
                QueryMemory.<Void, X>scoped(() -> {
                    deliver(options.cancel(), pages);
                    return null;
                });
            } catch (final Throwable e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public CdbAppender appender() {
            return new RecordingAppender();
        }

        @Override
        public CdbHealth health() {
            return new CdbHealth(1, 0, 0L, 0L, 0L, 0L, 1L << 30, -1L, 0L, true, 0L, 0L, 0L, 100L, 0L);
        }

        private <X extends Throwable> void deliver(final CdbCancel cancel, final Pages<X> pages) throws X {
            for (int i = 0; i < batches; i++) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(pauseMillis));
                final long startNanos = System.nanoTime();
                while (i == stuckAt && !cancel.cancelled()
                        && System.nanoTime() - startNanos < WAIT.toNanos()) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                }
                if (cancel.cancelled() && !(late && i == stuckAt)) {
                    throw CdbException.queryCancelled();
                }
                pages.accept(batch);
            }
        }
    }
}
