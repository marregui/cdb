package dev.marregui.cdb.server;

import java.io.BufferedReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A row whose PostgreSQL message does not fit in the heap is an error the client reads, and its connection goes on. In
/// a process of its own, whose heap is small.
class PgRowMemoryTest {

    // 48 MiB, which a query may hold in a heap of 256 MiB; as text some 110 MiB, which the buffer cannot grow to
    // beside it
    private static final int ELEMENTS = 6 << 20;

    @TempDir
    private Path root;

    /// The row before the large one, the error in the place of the large one, then the next statement's answer, on one
    /// connection.
    @Test
    void aRowTooLargeForTheHeapIsAnError() throws Exception {
        final double[] thirds = new double[ELEMENTS];
        for (int i = 0; i < ELEMENTS; i++) {
            thirds[i] = (i + 1) / 3.0;
        }
        try (final Cdb cdb = Cdb.open(root); final CdbAppender out = cdb.appender()) {
            out.table("t").doubleArrayColumn("a", new double[] {1.5}).at(1L);
            out.table("t").doubleArrayColumn("a", thirds).at(2L);
            out.flush();
        }
        final Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m",
                "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                PgRowMemoryTest.class.getName(), root.toString()).redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try (final BufferedReader out = child.inputReader();
             // Loopback answers in milliseconds, the large row in a second or two: the limits only bound a hung server.
             final Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + out.readLine()
                     + "/qdb?connectTimeout=5&socketTimeout=60&binaryTransfer=false", "admin", "quest");
             final Statement statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.executeQuery("SELECT a FROM t ORDER BY timestamp"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("54000"))
                    .hasMessageContaining("cannot hold a row's message in memory [row=1");
            try (final ResultSet rows = statement.executeQuery("SELECT dim_length(a, 1) FROM t ORDER BY timestamp")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(1L);
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(ELEMENTS);
            }
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(10L, TimeUnit.SECONDS)).isTrue();
        }
    }

    /// The child: a server on the store of the given folder. Prints its port, and runs until its parent ends it.
    public static void main(final String[] args) {
        final Cdb cdb = Cdb.open(Path.of(args[0]));
        System.out.println(PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).port());
        while (!Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(1L));
        }
    }
}
