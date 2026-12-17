package dev.marregui.cdb.store;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbServe;
import dev.marregui.cdb.serve.CdbServer;

import static org.assertj.core.api.Assertions.assertThat;

/// Schema changes through a real HTTP server under process loss, an exhausted volume and a constrained heap.
class JsonFailureE2eTest {

    private static final int BATCH_ROWS = 10_000;
    private static final String INSERT_INVALID = "INSERT INTO reading VALUES ('{ \"rpm\": -1 }')";
    private static final String INSERT_VALID = "INSERT INTO reading VALUES ('{ \"rpm\": 2.00 }')";
    // Poll a child's log for a marker. Timing never selects the crash point.
    private static final Duration LOG_POLL = Duration.ofMillis(10L);
    // Only the disposable RAM volume may be filled. Reject a path that would put the host's data at risk.
    private static final long MAX_RAM_VOLUME_BYTES = 128L << 20;
    // A stopped child exits when killed. This bound gives a slow CI parent time to collect the stop marker.
    private static final long ORPHAN_SECONDS = 60L;
    private static final String PORT = "json-http-port=";
    private static final String RAM_VOLUME = "CDB_JSON_RAM_DISK";
    private static final String READY = "json-checkpoint-ready";
    private static final String SCHEMA = """
            ALTER TABLE reading ALTER COLUMN doc SET SCHEMA ({"type":"object","required":["rpm"],
                "properties":{"rpm":{"type":"number","minimum":0}}})
            """;
    private static final String SHOW = "SHOW CREATE TABLE reading";
    private static final int TOTAL_ROWS = 1_000_000;
    private static final String VALIDATE = "ALTER TABLE reading ALTER COLUMN doc VALIDATE SCHEMA";
    // A localhost request normally takes milliseconds, including the measured sub-second validation scan.
    private static final long WAIT_SECONDS = 30L;

    /// Serves the real store and pauses only at the requested rename. Closing stdin stops it cleanly.
    public static void main(final String[] args) throws IOException {
        final Path root = Path.of(args[0]);
        final String cut = args[1];
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback)) {
            if (!cut.isEmpty()) {
                StoreFiles.recorder = new CrashPause(root.resolve("reading").resolve(cut));
            }
            try {
                System.out.println(PORT + server.port());
                System.in.read();
            } finally {
                StoreFiles.recorder = null;
            }
        }
    }

    /// The schema and its pending flag come back as one definition, before or after the publishing rename.
    @ParameterizedTest
    @CsvSource({"false,_meta", "false,_txn", "true,_meta", "true,_txn"})
    void aKilledSchemaChangeRecoversAWholeDefinition(
            final boolean staged,
            final String cut,
            @TempDir final Path work
    ) throws Exception {
        final Path root = work.resolve("store");
        seed(root, staged);
        final String oldDefinition;
        try (final Child child = Child.start(root, work.resolve("crash.log"), cut);
             final HttpClient http = HttpClient.newHttpClient()) {
            final int port = child.port();
            final HttpResponse<String> before = sql(http, port, SHOW);
            assertThat(before.statusCode()).isEqualTo(200);
            oldDefinition = before.body();
            final CompletableFuture<HttpResponse<String>> change = sqlAsync(http, port, staged ? VALIDATE : SCHEMA);
            child.awaitLine(READY);
            assertThat(change.isDone()).as("schema statement is still in flight at %s", cut).isFalse();
            child.crash();
            assertThat(change.handle((_, failure) -> failure != null).get(WAIT_SECONDS, TimeUnit.SECONDS))
                    .isTrue();
        }
        try (final Child restarted = Child.start(root, work.resolve("restarted.log"), "");
             final HttpClient http = HttpClient.newHttpClient()) {
            final int port = restarted.port();
            final HttpResponse<String> show = sql(http, port, SHOW);
            assertThat(show.statusCode()).isEqualTo(200);
            assertThat(sql(http, port, "SELECT doc FROM reading").body()).contains("2.00");
            if (cut.equals(TableFiles.META)) {
                assertThat(show.body()).isEqualTo(oldDefinition);
                assertThat(sql(http, port, staged ? VALIDATE : SCHEMA).statusCode()).isEqualTo(200);
            } else {
                assertThat(show.body()).isNotEqualTo(oldDefinition).contains("SCHEMA (")
                        .doesNotContain("FOR NEW WRITES");
            }
            assertThat(sql(http, port, INSERT_INVALID).statusCode()).isEqualTo(400);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run(SHOW).getText(0, 0)).contains("SCHEMA (").doesNotContain("FOR NEW WRITES");
            assertThat(cdb.run("SELECT count() FROM reading").getLong(0, 0)).isEqualTo(1L);
            assertThat(cdb.run("SELECT doc FROM reading").getText(0, 0)).isEqualTo("{ \"rpm\": 2.00 }");
        }
    }

    /// A constrained child scans a million rows twice through the normal SQL path.
    @Test
    void aMillionRowsValidateUnderA256MiBHeap(@TempDir final Path work) throws Exception {
        final Path root = work.resolve("store");
        try (final Child child = Child.start(root, work.resolve("heap.log"), "");
             final HttpClient http = HttpClient.newHttpClient()) {
            final int port = child.port();
            assertThat(sql(http, port, "CREATE TABLE reading (doc JSON)").statusCode()).isEqualTo(200);
            for (int rows = 0; rows < TOTAL_ROWS; rows += BATCH_ROWS) {
                final HttpResponse<String> batch = sql(http, port, """
                        INSERT INTO reading SELECT '{"rpm":1800,"device":"motor-7","samples":[1,2,3]}'
                        FROM long_sequence(%d)
                        """.formatted(BATCH_ROWS));
                assertThat(batch.statusCode()).as(batch.body()).isEqualTo(200);
            }
            assertThat(sql(http, port, SCHEMA).statusCode()).isEqualTo(200);
            assertThat(sql(http, port, SCHEMA + " FOR NEW WRITES").statusCode()).isEqualTo(200);
            assertThat(sql(http, port, VALIDATE).statusCode()).isEqualTo(200);
            assertThat(sql(http, port, INSERT_INVALID).statusCode()).isEqualTo(400);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT count() FROM reading").getLong(0, 0)).isEqualTo(TOTAL_ROWS);
            assertThat(cdb.run(SHOW).getText(0, 0)).contains("SCHEMA (").doesNotContain("FOR NEW WRITES");
        }
    }

    /// On an explicitly supplied small RAM disk, an OS-level failed write leaves a usable table and permits a retry.
    @Test
    @EnabledIfEnvironmentVariable(named = RAM_VOLUME, matches = ".+")
    void aFullRamDiskRefusesTheChangeAndKeepsTheTableUsable(@TempDir final Path work) throws Exception {
        final Path volume = Path.of(System.getenv(RAM_VOLUME)).toRealPath();
        final FileStore disk = Files.getFileStore(volume);
        assertThat(disk.getTotalSpace()).isPositive().isLessThanOrEqualTo(MAX_RAM_VOLUME_BYTES);
        assertThat(disk).isNotEqualTo(Files.getFileStore(volume.getParent()));
        final Path fixture = Files.createTempDirectory(volume, "cdb-json-");
        final Path root = fixture.resolve("store");
        seed(root, false);
        try (final Child child = Child.start(root, work.resolve("enospc.log"), "");
             final HttpClient http = HttpClient.newHttpClient()) {
            final int port = child.port();
            final String oldDefinition = sql(http, port, SHOW).body();
            final Path filler = fixture.resolve("filler");
            try {
                fill(filler, disk);
                final HttpResponse<String> refused = sql(http, port, SCHEMA);
                assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
                assertThat(sql(http, port, SHOW).body()).isEqualTo(oldDefinition);
                assertThat(sql(http, port, "SELECT doc FROM reading").body()).contains("2.00");
            } finally {
                Files.deleteIfExists(filler);
            }
            assertThat(sql(http, port, INSERT_VALID).statusCode()).isEqualTo(200);
            assertThat(sql(http, port, SCHEMA).statusCode()).isEqualTo(200);
            assertThat(sql(http, port, INSERT_INVALID).statusCode()).isEqualTo(400);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT count() FROM reading").getLong(0, 0)).isEqualTo(2L);
        }
    }


    private static void seed(final Path root, final boolean staged) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE reading (doc JSON)");
            cdb.run(INSERT_VALID);
            if (staged) {
                cdb.run(SCHEMA + " FOR NEW WRITES");
            }
        }
    }

    private static void fill(final Path filler, final FileStore disk) throws IOException {
        final byte[] block = new byte[4096];
        try (final OutputStream file = Files.newOutputStream(filler)) {
            final long total = disk.getTotalSpace();
            for (long written = 0; written < total; written += block.length) {
                try {
                    file.write(block);
                } catch (final IOException full) {
                    final long freeBytes = disk.getUsableSpace();
                    if (freeBytes >= block.length) {
                        throw new AssertionError("cannot fill RAM volume [file=" + filler + ", freeBytes="
                                + freeBytes + ']', full);
                    }
                    return;
                }
            }
        }
        throw new AssertionError("RAM volume accepted writes beyond capacity [file=" + filler + ", totalBytes="
                + disk.getTotalSpace() + ']');
    }

    private static CompletableFuture<HttpResponse<String>> sqlAsync(
            final HttpClient http,
            final int port,
            final String statement
    ) {
        final URI uri = URI.create("http://127.0.0.1:" + port + "/exec?query="
                + URLEncoder.encode(statement, StandardCharsets.UTF_8));
        return http.sendAsync(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(WAIT_SECONDS)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> sql(final HttpClient http, final int port, final String statement)
            throws Exception {
        return sqlAsync(http, port, statement).get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    /// The only process these tests can signal is the JVM this fixture starts.
    private record Child(Process process, Path log) implements AutoCloseable {

        static Child start(final Path root, final Path log, final String cut) throws Exception {
            final String classpath = Path.of(JsonFailureE2eTest.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI()) + File.pathSeparator
                    + Path.of(CdbServe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            final Process process = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx256m", "--enable-native-access=ALL-UNNAMED", "-cp", classpath,
                    JsonFailureE2eTest.class.getName(), root.toString(), cut)
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            return new Child(process, log);
        }

        int port() throws IOException {
            return Integer.parseInt(awaitLine(PORT).substring(PORT.length()));
        }

        String awaitLine(final String prefix) throws IOException {
            final long startNanos = System.nanoTime();
            String output;
            do {
                output = Files.readString(log);
                for (final String line : output.lines().toList()) {
                    if (line.startsWith(prefix)) {
                        return line;
                    }
                }
                if (!process.isAlive() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                LockSupport.parkNanos(LOG_POLL.toNanos());
            } while (System.nanoTime() - startNanos < TimeUnit.SECONDS.toNanos(WAIT_SECONDS));
            throw new AssertionError("child did not reach marker [prefix=" + prefix + ", log=" + log
                    + ", waitSeconds=" + WAIT_SECONDS + ']' + System.lineSeparator() + output);
        }

        void crash() throws InterruptedException {
            assertThat(process.pid()).isPositive();
            assertThat(process.isAlive()).isTrue();
            process.destroyForcibly();
            assertThat(process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        }

        @Override
        public void close() throws IOException {
            final boolean running = process.isAlive();
            try {
                process.getOutputStream().close();
                if (!process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IOException("child did not stop [log=" + log + ']');
                }
                if (running && process.exitValue() != 0) {
                    throw new IOException("child failed during shutdown [log=" + log + ", exit="
                            + process.exitValue() + ']');
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted closing child [log=" + log + ']', e);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        }
    }

    /// Blocks on the real rename. The parent waits for this marker before it kills the child.
    private record CrashPause(Path file) implements StoreFiles.Recorder {

        @Override
        public void created(final Path path) {
        }

        @Override
        public void wrote(final Path path, final long position, final ByteBuffer bytes) {
        }

        @Override
        public void truncated(final Path path, final long size) {
        }

        @Override
        public void forcing(final Path path) {
        }

        @Override
        public void folderForcing(final Path path) {
        }

        @Override
        public void moved(final Path from, final Path to) {
            if (to.equals(file)) {
                System.out.println(READY);
                try {
                    new CountDownLatch(1).await(ORPHAN_SECONDS, TimeUnit.SECONDS);
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                throw new AssertionError("child survived its checkpoint stop point [file=" + file + ", waitSeconds="
                        + ORPHAN_SECONDS + ']');
            }
        }

        @Override
        public void deleted(final Path path) {
        }
    }
}
