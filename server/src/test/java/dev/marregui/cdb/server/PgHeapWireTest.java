package dev.marregui.cdb.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;

import static dev.marregui.cdb.server.PgRefusalsTest.bind;
import static dev.marregui.cdb.server.PgRefusalsTest.conversation;
import static dev.marregui.cdb.server.PgRefusalsTest.describe;
import static dev.marregui.cdb.server.PgRefusalsTest.execute;
import static dev.marregui.cdb.server.PgRefusalsTest.message;
import static dev.marregui.cdb.server.PgRefusalsTest.parse;
import static dev.marregui.cdb.server.PgRefusalsTest.query;
import static dev.marregui.cdb.server.PgRefusalsTest.startup;
import static org.assertj.core.api.Assertions.assertThat;

/// What a session of the PostgreSQL wire is left with when the heap runs out under one of its messages. Each test runs
/// the server in a process of its own, whose heap is small.
class PgHeapWireTest {

    private static final int PROTOCOL_3 = 196_608;

    @TempDir
    private Path root;

    /// A portal whose row cannot be held is gone after the error, though its transaction, which would keep it, is not
    /// ended.
    @Test
    void aPortalWhoseRowsCannotBeSentIsDropped() throws Exception {
        // 48 MiB, which a query may hold in a heap of 256 MiB; as text some 110 MiB, which the buffer cannot grow to
        // beside it
        final double[] thirds = new double[6 << 20];
        for (int i = 0; i < thirds.length; i++) {
            thirds[i] = (i + 1) / 3.0;
        }
        try (final Cdb cdb = Cdb.open(root); final CdbAppender out = cdb.appender()) {
            out.table("t").doubleArrayColumn("a", thirds).at(1L);
        }

        try (final Child child = Child.serve("-Xmx256m", root)) {
            final List<String> answers = conversation(child.port(), startup(PROTOCOL_3), query("begin"),
                    parse("all", "select a from t"), bind("p", "all"), execute("p", 0), message('S'),
                    describe('P', "p"), message('S'), message('X'));

            assertThat(answers.subList(answers.indexOf("C"), answers.size()))
                    .containsExactly("C", "Z", "1", "2", "E 54000", "Z", "E 34000", "Z");
        }
    }

    /// A message the heap cannot hold the text of ends its session with an out-of-memory error, as the session may be
    /// left half made; the server serves the next one.
    @Test
    void aHeapThatRunsOutUnderAMessageEndsItsSession() throws Exception {
        // 14 MiB on the wire, within what a message may take; one character past Latin-1 makes its text twice that
        final String sql = "select '\u20ac" + "x".repeat(14 << 20) + '\'';

        try (final Child child = Child.serve("-Xmx40m", root)) {
            final List<String> answers = conversation(child.port(), startup(PROTOCOL_3), parse("huge", sql),
                    message('S'));

            assertThat(answers.subList(answers.indexOf("Z") + 1, answers.size())).containsExactly("E 53200");
            assertThat(conversation(child.port(), startup(PROTOCOL_3), query("select 1"), message('X')))
                    .endsWith("T", "D", "C", "Z");
        }
    }

    /// A [PgHeapServer] on the store of a folder, with the agents of this JVM: closing its input ends it by itself, so
    /// what it ran is in the coverage record.
    private record Child(Process process, int port) implements AutoCloseable {

        static Child serve(final String heap, final Path root) throws IOException {
            final List<String> command = ChildJvm.java();
            command.addAll(List.of(heap, "--enable-native-access=ALL-UNNAMED", "-cp",
                    System.getProperty("java.class.path"), PgHeapServer.class.getName(), root.toString()));
            final Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            final BufferedReader out = process.inputReader();
            // a child starts in about a second; the limit only bounds one that hangs before it prints its port
            final long startNanos = System.nanoTime();
            while (!out.ready()) {
                if (!process.isAlive() || System.nanoTime() - startNanos > TimeUnit.SECONDS.toNanos(10L)) {
                    process.destroyForcibly();
                    throw new IOException("child server printed no port [heap=" + heap + ']');
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10L));
            }
            return new Child(process, Integer.parseInt(out.readLine()));
        }

        @Override
        public void close() throws IOException {
            process.getOutputStream().close();
            try {
                // it ends in milliseconds: the limit only bounds a hung child
                if (!process.waitFor(10L, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new IOException("child server did not end [pid=" + process.pid() + ']');
                }
            } catch (final InterruptedException _) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }
}
