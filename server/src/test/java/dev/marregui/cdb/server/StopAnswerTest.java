package dev.marregui.cdb.server;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.server.ingest.Waits;
import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.server.wire.Metrics;
import dev.marregui.cdb.internal.server.wire.Rows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a request is told when it meets a server that stops: the stop, also when its deadline has passed too or every
/// place for a stream is taken.
class StopAnswerTest {

    /// The steps waited for take milliseconds, a stop as long as its last request: the bound is on a hang, not on
    /// speed.
    private static final Duration WAIT = Duration.ofSeconds(10L);
    /// Past every wait here, so that a loaded machine still sends the last bytes before the connections close. The stop
    /// ends with its last request.
    private static final int STOP_DELAY_SECONDS = 30;
    /// A statement without a deadline, so only the stop cancels it.
    private static final String UNBOUNDED = "BACKUP TO 'nowhere'";

    private final Held backend = new Held();
    private final List<Socket> holders = new ArrayList<>();

    @AfterEach
    void closeHolders() throws IOException {
        for (final Socket holder : holders) {
            holder.close();
        }
    }

    /// A query whose text arrives once the stop has cancelled the others is not run and is told of the stop. Its
    /// deadline, none at all, has passed as well by any clock: the answer names who cancelled it.
    @Test
    void aQueryThatComesAfterTheCancelIsToldOfTheStop() throws Exception {
        try (final CdbServer server = start(0L); final Socket late = CdbServerAccessTest.Raw.open(server.port())) {
            hold(server, "/query", 1);

            final CdbServerAccessTest.Answer answer = lateAnswer(server, late, "/query", "select 1", true);

            assertStopping(answer, "cancel query as the server stops [ranMillis=");
            assertThat(backend.statements).containsExactly(UNBOUNDED);
        }
    }

    /// The table of a document is not made either once the stop has cancelled the statements that ran.
    @Test
    void aDocumentTableAfterTheCancelIsToldOfTheStop() throws Exception {
        try (final CdbServer server = start(0L); final Socket late = CdbServerAccessTest.Raw.open(server.port())) {
            hold(server, "/query", 1);

            final CdbServerAccessTest.Answer answer =
                    lateAnswer(server, late, "/ingest/t?doc=d", "{\"a\":1}\n", false);

            assertStopping(answer, "cancel query as the server stops [ranMillis=");
            assertThat(backend.statements).containsExactly(UNBOUNDED);
        }
    }

    /// A stream that finds every place taken while the server stops is refused for the stop: a client told of too many
    /// streams would ask this server again.
    @Test
    void aStreamRefusedByTheStopIsToldOfTheStop() throws Exception {
        try (final CdbServer server = start(WAIT.toMillis());
             final Socket late = CdbServerAccessTest.Raw.open(server.port())) {
            hold(server, "/arrow", Limits.MAX_ARROW_STREAMS);

            final CdbServerAccessTest.Answer answer = lateAnswer(server, late, "/arrow", "select 1", true);

            assertStopping(answer, "refuse a stream as the server stops");
        }
    }

    /// A query that reaches its end although the stop asked it to give up gets its rows.
    @Test
    void aQueryThatEndsDespiteTheStopIsAnswered() throws Exception {
        backend.endsWhole = true;
        try (final CdbServer server = start(WAIT.toMillis())) {
            hold(server, "/query", 1);
            final Thread stop = Thread.ofPlatform().name("test-stop").start(server::close);
            assertThat(backend.cancelled.await(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            backend.release.countDown();

            assertThat(CdbServerAccessTest.Raw.read(holders.getFirst()).status()).isEqualTo(200);

            assertThat(stop.join(WAIT)).isTrue();
        }
    }

    /// A stop that cannot have its cancel scheduled says so, and has closed the port all the same.
    @Test
    void aStopThatCannotScheduleItsCancelClosesThePort() {
        final CdbServer server = start(0L);
        server.scheduler().shutdownNow();

        assertThatThrownBy(server::close).isInstanceOf(RejectedExecutionException.class);

        assertThatThrownBy(() -> CdbServerAccessTest.Raw.open(server.port()).close())
                .isInstanceOf(ConnectException.class);
    }

    /// A thread asked to end while it waits for a stream's place is told of a stop, not of too many streams: every
    /// place may be free.
    @Test
    void anInterruptedStreamIsToldOfAStop() throws Exception {
        final Admission admission = new Admission(0, WAIT.toMillis(), new Metrics());
        try {
            final CompletableFuture<Unavailable> why = new CompletableFuture<>();
            admission.execute(() -> {
                Thread.currentThread().interrupt();
                why.complete(admission.startStream());
            });
            assertThat(why.get(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isEqualTo(Unavailable.STOPPING);
        } finally {
            admission.close();
        }
    }

    /// An answer that fails before it is sent is answered 500 without the headers it had set: the reason of a 503, the
    /// challenge of a 401.
    @ParameterizedTest
    @ValueSource(strings = {"Cdb-Unavailable", "WWW-Authenticate"})
    void aFailureInPlaceOfAnAnswerKeepsNoneOfItsHeaders(final String header) throws IOException {
        final Admission admission = new Admission(0, WAIT.toMillis(), new Metrics());
        final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        try {
            server.setExecutor(admission);
            server.createContext("/", exchange -> {
                exchange.getResponseHeaders().set(header, "set");
                CdbServer.answerFailure(exchange, new IllegalStateException("cannot send"));
                exchange.close();
            });
            server.start();

            final int port = server.getAddress().getPort();
            final CdbServerAccessTest.Answer answer =
                    CdbServerAccessTest.Raw.send(port, "GET", "/", host(port), new byte[0]);

            assertThat(answer.status()).isEqualTo(500);
            assertThat(answer.head()).doesNotContainIgnoringCase(header);
        } finally {
            server.stop(0);
            admission.close();
        }
    }

    private static void assertStopping(final CdbServerAccessTest.Answer answer, final String error) {
        assertThat(answer.status()).isEqualTo(503);
        assertThat(answer.head()).containsIgnoringCase("\r\nCdb-Unavailable: stopping");
        assertThat(answer.body()).contains(error);
    }

    private static Map<String, String> host(final int port) {
        return Map.of("Host", "localhost:" + port);
    }

    // `count` requests that run until the test releases them, all running on return
    private void hold(final CdbServer server, final String target, final int count) throws IOException {
        final byte[] sql = UNBOUNDED.getBytes(StandardCharsets.UTF_8);
        final byte[] body = target.equals("/arrow") ? "select 0".getBytes(StandardCharsets.UTF_8) : sql;
        for (int i = 0; i < count; i++) {
            final Socket holder = CdbServerAccessTest.Raw.open(server.port());
            holders.add(holder);
            CdbServerAccessTest.Raw.head(holder.getOutputStream(), "POST", target, host(server.port()),
                    body.length);
            holder.getOutputStream().write(body);
        }
        Waits.awaitTrue(() -> backend.running.get() >= count);
    }

    // stops the server and answers a request on a connection that the server has taken, as it was opened before those
    // of the requests that run, but whose last byte, of its body or of its head, arrives once the stop has cancelled
    // what ran
    private CdbServerAccessTest.Answer lateAnswer(final CdbServer server, final Socket late, final String target,
            final String body, final boolean inBody) throws Exception {
        final ByteArrayOutputStream request = new ByteArrayOutputStream();
        final byte[] sent = body.getBytes(StandardCharsets.UTF_8);
        CdbServerAccessTest.Raw.head(request, "POST", target, host(server.port()), sent.length);
        final int headLength = request.size();
        request.write(sent);
        final byte[] bytes = request.toByteArray();
        final int cut = (inBody ? bytes.length : headLength) - 1;
        late.getOutputStream().write(bytes, 0, cut);
        final Thread stop = Thread.ofPlatform().name("test-stop").start(server::close);
        try {
            assertThat(backend.cancelled.await(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            late.getOutputStream().write(bytes, cut, bytes.length - cut);
            return CdbServerAccessTest.Raw.read(late);
        } finally {
            backend.release.countDown();
            assertThat(stop.join(WAIT)).isTrue();
        }
    }

    private CdbServer start(final long deadlineMillis) {
        return CdbServer.start(backend, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null,
                new CdbServer.Bounds(deadlineMillis, Limits.MAX_ROWS, Limits.BODY_BUDGET_BYTES,
                        Limits.BODY_WAIT_MILLIS, Limits.RESPONSE_WRITE_MILLIS, STOP_DELAY_SECONDS));
    }

    /// Runs each statement until the test releases it, past its cancel too, as a query deep in a long step does; it
    /// then gives up as the engine does, or with `endsWhole` answers a row.
    private static final class Held implements CdbServer.Backend {

        final CountDownLatch cancelled = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger running = new AtomicInteger();
        final List<String> statements = new CopyOnWriteArrayList<>();
        // written by the test thread before its requests, read by theirs
        volatile boolean endsWhole;

        @Override
        public Rows run(final String sql, final int maxRows, final Long maxLagMillis) {
            throw new UnsupportedOperationException("the server passes a cancel");
        }

        @Override
        public Rows run(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
                final CdbCancel cancel) {
            statements.add(sql);
            hold(cancel);
            return FakeRows.query(-1, List.of("n", CdbType.LONG), List.of(List.of(1L)));
        }

        @Override
        public void stream(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
                final CdbCancel cancel, final CdbServer.Batches batches) {
            statements.add(sql);
            hold(cancel);
        }

        @Override
        public CdbAppender appender() {
            return new RecordingAppender();
        }

        private void hold(final CdbCancel cancel) {
            running.incrementAndGet();
            final long startNanos = System.nanoTime();
            while (release.getCount() > 0L && System.nanoTime() - startNanos < WAIT.toNanos()) {
                if (cancel.cancelled()) {
                    cancelled.countDown();
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
            }
            if (!endsWhole) {
                throw CdbException.queryCancelled();
            }
        }
    }
}
