package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.wal.Wal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A change the disk may or may not keep is not answered as a statement at fault: the client is told that its outcome
/// is not known, so it does not run it again blindly.
class CommitInDoubtWireTest {

    /// The store's file operations are watched no longer.
    @AfterEach
    void unwatch() {
        StoreFiles.recorder = null;
    }

    /// The force of a table's folder fails after its transaction file was moved into place: the wire answers
    /// PostgreSQL's `statement_completion_unknown`, to a simple and to a prepared statement.
    @Test
    void aChangeInDoubtHasACodeOfItsOwn(@TempDir final Path root) throws SQLException {
        final FailingFolderForce disk = new FailingFolderForce();
        StoreFiles.recorder = disk;
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Connection simple = PgClient.connect(server.port(), "simple");
             final Connection extended = PgClient.connect(server.port(), "extended");
             final Statement statement = simple.createStatement()) {
            for (final String table : new String[] {"a", "b"}) {
                statement.execute("create table " + table + " (x long)");
                statement.execute("insert into " + table + " values (42)");
            }

            disk.table = "a";
            assertThatThrownBy(() -> statement.execute("truncate table a")).isInstanceOfSatisfying(
                    SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("40003"));
            disk.table = "b";
            try (final PreparedStatement prepared = extended.prepareStatement("truncate table b")) {
                assertThatThrownBy(prepared::execute).isInstanceOfSatisfying(
                        SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("40003"));
            }
            disk.table = null;
            assertThat(statement.execute("select 1")).isTrue();
        }
    }

    /// Over HTTP the same failure is a 500, in the address and in the body, as `/write` answers it: a 400 would say
    /// that nothing was changed. The table is empty to the next read, and a statement at fault stays a 400.
    @Test
    void aChangeInDoubtIsNoFaultOfTheStatementOverHttp(@TempDir final Path root) throws Exception {
        final FailingFolderForce disk = new FailingFolderForce();
        StoreFiles.recorder = disk;
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Http http = new Http()) {
            for (final String table : new String[] {"a", "b"}) {
                cdb.run("create table " + table + " (x long)");
                cdb.run("insert into " + table + " values (42)");
            }

            disk.table = "a";
            final HttpResponse<String> address = http.exec(server.port(), "truncate table a", "");
            assertThat(address.statusCode()).as(address.body()).isEqualTo(500);
            disk.table = "b";
            final HttpResponse<String> body = http.post(server.port(), "/query", "truncate table b");
            assertThat(body.statusCode()).as(body.body()).isEqualTo(500);
            disk.table = null;
            for (final String table : new String[] {"a", "b"}) {
                assertThat(cdb.run("select x from " + table).rowCount()).isZero();
            }
            assertThat(http.exec(server.port(), "truncate table absent", "").statusCode()).isEqualTo(400);
        }
    }

    /// The force of the log fails under a row: the log is cut back, but the device may hold the row all the same. The
    /// line protocol and the SQL of both listeners tell the client so and none of them shows the row. Each table takes
    /// rows again once the store is opened again.
    @Test
    void aRowTheLogMayHoldIsInDoubtToEveryClient(@TempDir final Path root) throws Exception {
        final FailingLogForce disk = new FailingLogForce();
        StoreFiles.recorder = disk;
        final List<String> tables = List.of("lines", "web", "pg");
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final PgServer wire = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Http http = new Http();
             final Connection connection = PgClient.connect(wire.port(), "extended");
             final Statement statement = connection.createStatement()) {
            for (final String table : tables) {
                cdb.run("create table " + table + " (x long, ts timestamp) timestamp(ts) partition by day");
            }

            disk.failing = root.resolve("lines").resolve(Wal.FILE);
            final HttpResponse<String> lines = http.post(server.port(), "/write", "lines x=1i 1000\n");
            assertThat(lines.statusCode()).as(lines.body()).isEqualTo(500);
            disk.failing = root.resolve("web").resolve(Wal.FILE);
            final HttpResponse<String> web = http.exec(server.port(), "insert into web values (1, 1)", "");
            assertThat(web.statusCode()).as(web.body()).isEqualTo(500);
            disk.failing = root.resolve("pg").resolve(Wal.FILE);
            assertThatThrownBy(() -> statement.execute("insert into pg values (1, 1)")).isInstanceOfSatisfying(
                    SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("40003"));

            assertThat(disk.failing).as("a force still to fail").isNull();
            for (final String table : tables) {
                assertThat(cdb.run("select x from " + table).rowCount()).as(table).isZero();
            }
        }
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String table : tables) {
                cdb.run("insert into " + table + " values (2, 2)");
                assertThat(cdb.run("select x from " + table).rowCount()).as(table).isEqualTo(1);
            }
        }
    }

    // fails the next force of one log
    private static final class FailingLogForce extends SilentRecorder {

        // written by the test, read and cleared by the thread that forces the log
        private volatile Path failing;

        @Override
        public void forcing(final Path file) throws IOException {
            if (file.equals(failing)) {
                failing = null;
                throw new IOException("refuse log force [file=" + file + ']');
            }
        }
    }

    // fails the force of the named table's folder that follows a rename of its _txn
    private static final class FailingFolderForce extends SilentRecorder {

        // written by the test, read by the session's thread
        private volatile String table;
        // the session's thread writes and reads it
        private volatile boolean moved;

        @Override
        public void folderForcing(final Path folder) throws IOException {
            if (moved && folder.getFileName().toString().equals(table)) {
                moved = false;
                throw new IOException("refuse folder force [folder=" + folder + ']');
            }
        }

        @Override
        public void moved(final Path from, final Path to) {
            if (to.endsWith(TableFiles.TXN) && to.getParent().getFileName().toString().equals(table)) {
                moved = true;
            }
        }
    }
}
