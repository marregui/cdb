package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.internal.entry.Answer;
import dev.marregui.cdb.internal.entry.Engine;
import dev.marregui.cdb.internal.request.StatementOptions;
import dev.marregui.cdb.internal.server.ingest.Waits;

import static org.assertj.core.api.Assertions.assertThat;

/// The writes a server holds when it stops while a commit stalls: one that was answered is in the store, one that is
/// not was never answered.
class StopWriteTest {

    /// The steps waited for take milliseconds, a stop a second: the bound is on a hang, not on speed.
    private static final Duration WAIT = Duration.ofSeconds(10L);

    /// A write is answered, the next stalls in its commit and a third waits behind it as the server stops. The stop
    /// closes both connections unanswered, and the store that closes before the stall ends has the first row alone.
    @Test
    @SuppressWarnings("try") // the store closes while the commit still stalls, before its block ends
    void aStopLosesOnlyWritesItNeverAnswered(@TempDir final Path root) throws Exception {
        try (final Cdb cdb = Cdb.open(root)) {
            final Stalling backend = new Stalling(Engine.of(cdb));
            final CdbServer server =
                    CdbServer.start(backend, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread stopping = Thread.ofPlatform().name("test-stop")
                    .uncaughtExceptionHandler((_, e) -> failure.set(e)).unstarted(server::close);
            try (final Socket answered = CdbServerAccessTest.Raw.open(server.port());
                    final Socket stalled = CdbServerAccessTest.Raw.open(server.port());
                    final Socket queued = CdbServerAccessTest.Raw.open(server.port())) {
                send(server, answered, 1);
                assertThat(CdbServerAccessTest.Raw.read(answered).status()).isEqualTo(204);
                send(server, stalled, 2);
                Waits.awaitTrue(() -> backend.appenders.get() == 2);
                send(server, queued, 3);
                Waits.awaitTrue(() -> server.queued("t") == 1);

                stopping.start();

                assertThat(unanswered(stalled)).isTrue();
                assertThat(unanswered(queued)).isTrue();
                // as the launcher does once the stop's own bound has passed with the commit still stalled
                cdb.close();
            } finally {
                backend.release.countDown();
                if (stopping.getState() != Thread.State.NEW) {
                    assertThat(stopping.join(WAIT)).as("the stop under way ended").isTrue();
                    assertThat(failure.get()).isNull();
                }
                server.close();
            }
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select f from t").rowCount()).isEqualTo(1);
            assertThat(cdb.run("select f from t where f = 1").rowCount()).isEqualTo(1);
        }
    }

    private static void send(final CdbServer server, final Socket socket, final int value) throws IOException {
        final byte[] line = ("t f=" + value + "i " + value + "000000000\n").getBytes(StandardCharsets.UTF_8);
        CdbServerAccessTest.Raw.head(socket.getOutputStream(), "POST", "/write",
                Map.of("Host", "localhost:" + server.port()), line.length);
        socket.getOutputStream().write(line);
    }

    // whether the server closed the connection without a byte of an answer
    private static boolean unanswered(final Socket socket) throws IOException {
        try {
            return socket.getInputStream().read() < 0;
        } catch (final SocketException _) {
            return true;
        }
    }

    /// A store whose second commit stalls before it takes the table's writer, until the test releases it.
    private static final class Stalling extends FakeEngine {

        final AtomicInteger appenders = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        private final Engine store;

        private Stalling(final Engine store) {
            this.store = store;
        }

        @Override
        public Answer run(final String sql, final StatementOptions options) {
            return store.run(sql, options);
        }

        @Override
        public CdbAppender appender() {
            if (appenders.incrementAndGet() == 2) {
                try {
                    assertThat(release.await(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted in a stalled commit", e);
                }
            }
            return store.appender();
        }
    }
}
