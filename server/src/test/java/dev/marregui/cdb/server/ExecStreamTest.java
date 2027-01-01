package dev.marregui.cdb.server;

import java.io.IOException;
import java.io.Writer;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Results;
import dev.marregui.cdb.internal.entry.Answer;
import dev.marregui.cdb.internal.entry.RowPage;
import dev.marregui.cdb.internal.entry.StatementKind;
import dev.marregui.cdb.internal.request.StatementOptions;
import dev.marregui.cdb.internal.server.wire.JsonWriter;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/// A large `/exec` result streamed: the same characters as the whole-answer form, written in chunks with no copy of
/// the answer held whole, and answered 200 over HTTP with the same bytes, chunked; a failure once it streams drops the
/// connection, so its client sees an error rather than an answer that ends cleanly.
class ExecStreamTest {

    private static final int ROWS = 200_000;
    private static final String QUERY = "select name, n from big";
    // the client's own timeout ends once the status is in, so a body left open would be read for ever
    private static final Duration DROP_WAIT = Duration.ofSeconds(10);
    private static Http http;
    private static Answer rows;

    private CdbServer server;
    private volatile Answer answer;
    private volatile Error failure;

    /// One client and one 200,000-row result of a 40-odd character text column, some of it escaped or non-ASCII, and
    /// a long column, for the class.
    @BeforeAll
    static void setUp() {
        http = new Http();
        final List<List<Object>> cells = new ArrayList<>(ROWS);
        for (int row = 0; row < ROWS; row++) {
            final String name = switch (row % 4) {
                case 0 -> "sensor-" + row + "-temperature-reading-of-the-hall";
                case 1 -> "Gerät \"" + row + "\" mit Ümlaut, über den Wert";
                case 2 -> "tab\tand newline\n and backslash \\ " + row;
                default -> "plain ascii text of about forty chars " + row;
            };
            cells.add(List.of(name, (long) row * 1_000_003L));
        }
        rows = FakeRows.query(-1, List.of("name", CdbType.VARCHAR, "n", CdbType.LONG), cells);
    }

    /// Closes the client.
    @AfterAll
    static void tearDown() {
        http.close();
    }

    /// A fresh server per test, on a free loopback port, answering every query with `answer`.
    @BeforeEach
    void startServer() {
        server = CdbServer.start(new Backend(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    }

    /// Stops the server.
    @AfterEach
    void stopServer() {
        server.close();
    }

    /// The streamed answer is the whole-answer form character for character, in writes of at most one chunk.
    @Test
    void streamsTheSameCharactersInChunks() throws IOException {
        final String whole = JsonWriter.result(QUERY, rows, 0L);
        final Recording out = new Recording(true);

        JsonWriter.result(QUERY, rows, 0L, out);

        assertThat(out.text.toString()).isEqualTo(whole);
        assertThat(out.chars).isEqualTo(whole.length());
        assertThat(out.longestWrite).isPositive().isLessThanOrEqualTo(JsonWriter.CHUNK_CHARS);
        assertThat(out.writes).isGreaterThan(whole.length() / JsonWriter.CHUNK_CHARS);
    }

    /// Streaming the answer allocates a small fraction of its size on the writing thread beside the values read: no
    /// String, builder or array of the answer's size is made. Measured after one warm-up run, so class loading does not
    /// count.
    @Test
    void streamingAllocatesFarLessThanTheAnswer() throws IOException {
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assumeThat(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled()).isTrue();
        final Recording warmUp = new Recording(false);
        JsonWriter.result(QUERY, rows, 0L, warmUp);
        final Recording out = new Recording(false);
        final long threadId = Thread.currentThread().threadId();

        final long before = threads.getThreadAllocatedBytes(threadId);
        JsonWriter.result(QUERY, rows, 0L, out);
        final long written = threads.getThreadAllocatedBytes(threadId);
        readAll(rows);
        final long read = threads.getThreadAllocatedBytes(threadId) - written;
        final long allocated = written - before - read;

        assertThat(out.chars).isGreaterThan(10_000_000L);
        assertThat(allocated).as("bytes allocated for %d characters", out.chars).isLessThan(out.chars / 8);
    }

    /// One row of large arrays, or of many texts, is written a chunk at a time as rows are: the same characters, and
    /// nothing of the row's size is allocated beside the values read.
    @Test
    void streamsInsideARow() throws IOException {
        final double[] doubles = new double[400_000];
        final long[] longs = new long[400_000];
        final List<Object> columns = new ArrayList<>(List.of("d", CdbType.DOUBLE_ARRAY, "l", CdbType.LONG_ARRAY));
        final List<Object> cells = new ArrayList<>(List.of(doubles, longs));
        for (int i = 0; i < doubles.length; i++) {
            doubles[i] = 1.0 / (i + 3);
            longs[i] = Long.MAX_VALUE - i;
        }
        for (int i = 0; i < 200; i++) {
            columns.addAll(List.of("t" + i, CdbType.VARCHAR));
            cells.add("x".repeat(20_000));
        }
        final Answer row = FakeRows.query(-1, columns, List.of(cells));
        final StringBuilder expected = new StringBuilder("[[");
        for (final double value : doubles) {
            expected.append(value).append(',');
        }
        expected.setCharAt(expected.length() - 1, ']');
        expected.append(",[");
        for (final long value : longs) {
            expected.append(value).append(',');
        }
        expected.setCharAt(expected.length() - 1, ']');
        cells.stream().skip(2).forEach(text -> expected.append(",\"").append(text).append('"'));
        expected.append(']');
        final Recording text = new Recording(true);
        JsonWriter.result(QUERY, row, 0L, text);
        assertThat(text.text.indexOf("\"dataset\":[" + expected + "],\"count\":1}")).isPositive();
        final Recording lines = new Recording(true);
        JsonWriter.lines(QUERY, row, lines);
        assertThat(lines.text.indexOf("}\n" + expected + '\n')).isPositive();
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assumeThat(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled()).isTrue();
        final Recording out = new Recording(false);
        final long threadId = Thread.currentThread().threadId();

        final long before = threads.getThreadAllocatedBytes(threadId);
        JsonWriter.result(QUERY, row, 0L, out);
        final long written = threads.getThreadAllocatedBytes(threadId);
        readAll(row);
        final long read = threads.getThreadAllocatedBytes(threadId) - written;
        final long allocated = written - before - read;

        assertThat(out.longestWrite).isLessThanOrEqualTo(JsonWriter.CHUNK_CHARS);
        assertThat(allocated).as("bytes allocated for %d characters", out.chars).isLessThan(out.chars / 8);
    }

    /// Over HTTP the result answers 200, chunked rather than with a length, its body the whole-answer form's bytes.
    @Test
    void execAnswersTheSameBytesChunked() throws IOException, InterruptedException {
        answer = rows;

        final HttpResponse<String> response = http.exec(server.port(), QUERY, "");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json; charset=utf-8");
        assertThat(response.headers().firstValue("Content-Length")).isEmpty();
        assertThat(response.body()).isEqualTo(JsonWriter.result(QUERY, rows, 0L));
    }

    /// A row that throws an exception once the answer is streaming: its status is already sent, so the server drops
    /// the connection before the body's end, the client's read fails, and the server answers the next request.
    @Test
    void anExceptionMidStreamDropsTheConnection() throws IOException, InterruptedException {
        assertDropped(failing(new IllegalStateException("fail row")));
    }

    /// A row that throws an `Error` once the answer is streaming: the connection is dropped as for an exception, not
    /// left open with the client waiting.
    @Test
    void anErrorMidStreamDropsTheConnection() throws IOException, InterruptedException {
        assertDropped(failing(new AssertionError("fail row")));
    }

    /// An `Error` before the answer starts is answered 500, as an exception is, and the next request is answered.
    @Test
    void anErrorBeforeTheAnswerIsAnswered() throws IOException, InterruptedException {
        failure = new OutOfMemoryError("injected");
        final HttpResponse<String> failed = http.exec(server.port(), "select x", "");
        assertThat(failed.statusCode()).isEqualTo(500);
        assertThat(failed.body()).contains("OutOfMemoryError");
        failure = null;
        answer = FakeRows.query(-1, List.of("x", CdbType.LONG), List.of(List.of(1L)));
        assertThat(http.exec(server.port(), "select x", "").statusCode()).isEqualTo(200);
    }

    // `ROWS` rows whose symbols are keys: looking the one of the middle row up throws `thrown`
    private static Answer failing(final Throwable thrown) {
        final SymbolDictionary names = new SymbolDictionary() {
            @Override
            public String valueOf(final int key) {
                if (key < ROWS / 2) {
                    return "plain ascii text of about forty chars " + key;
                }
                if (thrown instanceof final Error error) {
                    throw error;
                }
                throw (RuntimeException) thrown;
            }

            @Override
            public int size() {
                return ROWS;
            }

            @Override
            public int keyOf(final String value) {
                return -1;
            }
        };
        final Vector name = Vector.of(CdbType.SYMBOL, ROWS);
        for (int row = 0; row < ROWS; row++) {
            name.setSymbol(row, names, row);
        }
        final RowPage page =
                new RowPage(List.of(new Field("name", CdbType.SYMBOL)), new Page(new Vector[] {name}, ROWS), -1);
        return new Answer(Results.of(page), StatementKind.READ);
    }

    // reads each value once, as the writer does, and drops it
    private static void readAll(final Answer answered) {
        final CdbResult.Reader reader = answered.result().reader();
        long present = 0L;
        for (int row = 0; row < answered.result().rowCount(); row++) {
            reader.moveTo(row);
            for (int column = 0; column < answered.result().columnCount(); column++) {
                switch (reader.type(column)) {
                    case VARCHAR -> present += reader.getTextQuick(column) == null ? 0 : 1;
                    case DOUBLE_ARRAY -> present += reader.getDoubleArrayQuick(column) == null ? 0 : 1;
                    case LONG_ARRAY -> present += reader.getLongArrayQuick(column) == null ? 0 : 1;
                    default -> {
                        // a number takes nothing
                    }
                }
            }
        }
        assertThat(present).isPositive();
    }

    private void assertDropped(final Answer failing) throws IOException, InterruptedException {
        answer = failing;

        final FutureTask<HttpResponse<String>> call = new FutureTask<>(() -> http.exec(server.port(), QUERY, ""));
        Thread.ofVirtual().name("exec-stream-client").start(call);
        try {
            assertThat(call).failsWithin(DROP_WAIT).withThrowableOfType(ExecutionException.class)
                    .withCauseInstanceOf(IOException.class);
        } finally {
            call.cancel(true);
        }

        answer = FakeRows.query(-1, List.of("x", CdbType.LONG), List.of(List.of(1L)));
        final HttpResponse<String> next = http.exec(server.port(), "select x", "");
        assertThat(next.statusCode()).isEqualTo(200);
        assertThat(next.body()).isEqualTo(JsonWriter.result("select x", answer, 0L));
    }

    /// Counts what is written to it, and keeps it when asked.
    private static final class Recording extends Writer {

        final StringBuilder text = new StringBuilder();
        private final boolean keep;
        long chars;
        long writes;
        int longestWrite;

        Recording(final boolean keep) {
            this.keep = keep;
        }

        @Override
        public void write(final char[] buffer, final int offset, final int length) {
            chars += length;
            writes++;
            longestWrite = Math.max(longestWrite, length);
            if (keep) {
                text.append(buffer, offset, length);
            }
        }

        @Override
        public void write(final String string) {
            write(string.toCharArray(), 0, string.length());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    /// Answers every query with the test's `answer`; takes no writes.
    private final class Backend extends FakeEngine {

        @Override
        public Answer run(final String sql, final StatementOptions options) {
            if (failure != null) {
                throw failure;
            }
            return answer;
        }
    }
}
