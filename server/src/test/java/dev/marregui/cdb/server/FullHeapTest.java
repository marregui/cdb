package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    // the line the child prints once its server listens; whole only with its end
    private static final Pattern PORT = Pattern.compile("(?m)^port (\\d+)\\R");
    // a JVM starts in a second or two: the bound is on a hang, not on speed
    private static final long START_NANOS = TimeUnit.SECONDS.toNanos(60L);
    // what the child's requests leave no room beside; its releasing thread drops it
    private static volatile Object[] held;
    private static volatile boolean full;

    /// Twice as many requests as the server may have connections open each fill the heap and fail; the next one is
    /// answered. With one connection leaked by each, every connection after the fourth would be reset. A failure
    /// shows what the child printed.
    @Test
    void requestsThatFillTheHeapGiveTheirConnectionsBack(@TempDir final Path dir)
            throws IOException, InterruptedException {
        final Path output = dir.resolve("child.txt");
        final Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx64m", "-XX:+UseSerialGC",
                "-Djdk.httpserver.maxConnections=" + CONNECTIONS, "-cp", System.getProperty("java.class.path"),
                FullHeapTest.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try (final Http http = new Http()) {
            final int port = port(child, output);
            for (int i = 0; i < 2 * CONNECTIONS; i++) {
                try {
                    assertThat(http.exec(port, FILL, "").statusCode()).as("request %d", i).isEqualTo(500);
                } catch (final IOException _) {
                    // dropped without an answer: the connection may not leak then either
                }
            }
            assertThat(http.exec(port, "select x", "").statusCode()).isEqualTo(200);
        } catch (final IOException | AssertionError e) {
            throw new AssertionError("the child's server failed [output=" + Files.readString(output) + ']', e);
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(10L, TimeUnit.SECONDS)).isTrue();
        }
    }

    // the port the child's server listens on, once the child has printed it
    private static int port(final Process child, final Path output) throws IOException, InterruptedException {
        final long start = System.nanoTime();
        boolean ended = false;
        while (true) {
            final Matcher port = PORT.matcher(Files.readString(output));
            if (port.find()) {
                return Integer.parseInt(port.group(1));
            }
            assertThat(ended).as("the child ended before it printed its port").isFalse();
            assertThat(System.nanoTime() - start).as("nanoseconds without a port").isLessThan(START_NANOS);
            ended = child.waitFor(10L, TimeUnit.MILLISECONDS);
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
        System.out.println("port " + server.port());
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
