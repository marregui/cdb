package dev.marregui.cdb.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.server.wire.Rows;

import static org.assertj.core.api.Assertions.assertThat;

/// A request that ends while the whole heap is taken still gives its connection back, so the server goes on answering
/// once there is memory again. In a process of its own, as it fills the heap.
class FullHeapTest {

    private static final int CONNECTIONS = 4;
    private static final long HOLD_NANOS = TimeUnit.MILLISECONDS.toNanos(200L);
    private static final String FILL = "fill";
    // what the child's requests leave no room beside; its releasing thread drops it
    private static volatile Object[] held;
    private static volatile boolean full;

    /// Twice as many requests as the server may have connections open each fill the heap and fail; the next one is
    /// answered. With one connection leaked by each, every connection after the fourth would be reset.
    @Test
    void requestsThatFillTheHeapGiveTheirConnectionsBack() throws IOException, InterruptedException {
        final Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx64m", "-XX:+UseSerialGC",
                "-Djdk.httpserver.maxConnections=" + CONNECTIONS, "-cp", System.getProperty("java.class.path"),
                FullHeapTest.class.getName()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (Http http = new Http(); BufferedReader out = child.inputReader()) {
            final int port = Integer.parseInt(out.readLine());
            for (int i = 0; i < 2 * CONNECTIONS; i++) {
                try {
                    assertThat(http.exec(port, FILL, "").statusCode()).as("request %d", i).isEqualTo(500);
                } catch (final IOException _) {
                    // dropped without an answer: the connection may not leak then either
                }
            }
            assertThat(http.exec(port, "select x", "").statusCode()).isEqualTo(200);
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(10L, TimeUnit.SECONDS)).isTrue();
        }
    }

    /// The child: a server whose statement `fill` takes the whole heap and fails, the heap staying taken for
    /// `HOLD_NANOS` after. Prints its port, and runs until its parent ends it.
    public static void main(final String[] args) {
        final Rows one = FakeRows.query(-1, List.of("x", CdbType.LONG), List.of(List.of(1L)));
        final CdbServer server = CdbServer.start(new CdbServer.Backend() {

            @Override
            public Rows run(final String sql, final int maxRows, final Long maxLagMillis) {
                if (!sql.equals(FILL)) {
                    return one;
                }
                throw fill();
            }

            @Override
            public CdbAppender appender() {
                throw new UnsupportedOperationException("refuse writes [backend=full heap]");
            }
        }, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        System.out.println(server.port());
        while (!Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
            if (full) {
                LockSupport.parkNanos(HOLD_NANOS);
                full = false;
                held = null;
            }
        }
    }

    // ever smaller arrays, until not even one of 16 bytes fits
    private static OutOfMemoryError fill() {
        OutOfMemoryError last = null;
        for (int size = 1 << 20; size >= 16; size /= 4) {
            try {
                while (true) {
                    held = new Object[] {held, new byte[size]};
                }
            } catch (final OutOfMemoryError e) {
                last = e;
            }
        }
        full = true;
        return last;
    }
}
