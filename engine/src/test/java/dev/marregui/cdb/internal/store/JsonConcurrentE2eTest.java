package dev.marregui.cdb.internal.store;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.server.CdbServer;

import static org.assertj.core.api.Assertions.assertThat;

/// Real SQL and line-protocol clients submit writes while a schema change holds a table at its checkpoint.
class JsonConcurrentE2eTest {

    private static final long FIRST_MICROS = 1_780_307_200_000_000L;
    private static final String SCHEMA = """
            ALTER TABLE reading ALTER COLUMN doc SET SCHEMA ({"type":"object","required":["rpm"],
                "properties":{"rpm":{"type":"number","minimum":0}}})
            """;
    // The local checkpoint and responses usually take milliseconds. Bound a stalled server and its blocked writes.
    private static final long WAIT_SECONDS = 10L;

    /// Old readers see the old definition and whole rows until the checkpoint. New writes obey the completed schema.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void writersAndReadersCrossAWholeSchemaChange(final boolean staged, @TempDir final Path root) throws Exception {
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback);
             final HttpClient http = HttpClient.newHttpClient()) {
            cdb.run("CREATE TABLE reading (ts TIMESTAMP DESIGNATED PARTITION BY DAY, doc JSON)");
            cdb.run("CREATE TABLE other (n LONG)");
            cdb.run(insert(0, 0));
            if (staged) {
                cdb.run(SCHEMA + " FOR NEW WRITES");
            }
            final String before = definition(cdb);
            assertThat(before.contains("FOR NEW WRITES")).isEqualTo(staged);
            final String change = staged ? "ALTER TABLE reading ALTER COLUMN doc VALIDATE SCHEMA" : SCHEMA;
            final CountDownLatch release = new CountDownLatch(1);
            final CountDownLatch checkpoint = new CountDownLatch(1);
            final CompletableFuture<HttpResponse<String>> changed;
            final CompletableFuture<HttpResponse<String>> sqlValid;
            final CompletableFuture<HttpResponse<String>> sqlInvalid;
            final CompletableFuture<HttpResponse<String>> ilpValid;
            final CompletableFuture<HttpResponse<String>> ilpInvalid;
            try {
                StoreFiles.recorder = new DefinitionPause(root.resolve("reading").resolve(TableFiles.META),
                        checkpoint, release);
                changed = sql(http, server.port(), change);
                assertThat(checkpoint.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                final String valid = insert(1, 1);
                final String invalid = insert(2, -1);
                try (final RequestArrivals arrivals = new RequestArrivals(Set.of(
                        "GET " + sqlPath(valid), "GET " + sqlPath(invalid),
                        "POST " + ilpPath(3), "POST " + ilpPath(4)))) {
                    sqlValid = sql(http, server.port(), valid);
                    sqlInvalid = sql(http, server.port(), invalid);
                    ilpValid = ilp(http, server.port(), 3, 3);
                    ilpInvalid = ilp(http, server.port(), 4, -1);
                    arrivals.await();
                    assertThat(changed.isDone()).isFalse();
                    assertThat(sqlValid.isDone()).isFalse();
                    assertThat(sqlInvalid.isDone()).isFalse();
                    assertThat(ilpValid.isDone()).isFalse();
                    assertThat(ilpInvalid.isDone()).isFalse();
                }
                assertThat(result(sql(http, server.port(), "INSERT INTO other VALUES (7)")).statusCode())
                        .isEqualTo(200);
                assertThat(definition(cdb)).isEqualTo(before);
                assertThat(cdb.run("SELECT count() FROM reading").getLong(0, 0)).isEqualTo(1L);
            } finally {
                release.countDown();
                StoreFiles.recorder = null;
            }
            assertThat(result(changed).statusCode()).isEqualTo(200);
            assertThat(result(sqlValid).statusCode()).isEqualTo(200);
            assertThat(result(ilpValid).statusCode()).isEqualTo(204);
            final HttpResponse<String> sqlRefusal = result(sqlInvalid);
            final HttpResponse<String> ilpRefusal = result(ilpInvalid);
            assertThat(sqlRefusal.statusCode()).isEqualTo(400);
            assertThat(ilpRefusal.statusCode()).isEqualTo(400);
            assertThat(sqlRefusal.body()).contains("$/rpm", "fails minimum");
            assertThat(ilpRefusal.body()).contains("$/rpm", "fails minimum");
            assertThat(definition(cdb)).contains("SCHEMA (").doesNotContain("FOR NEW WRITES");
            final CdbResult rows = cdb.run("SELECT doc FROM reading ORDER BY ts");
            assertThat(rows.rowCount()).isEqualTo(3);
            assertThat(rows.getText(0, 0)).isEqualTo("{\"rpm\":0}");
            assertThat(rows.getText(1, 0)).isEqualTo("{\"rpm\":1}");
            assertThat(rows.getText(2, 0)).isEqualTo("{\"rpm\":3}");
            assertThat(cdb.run("SELECT n FROM other").getLong(0, 0)).isEqualTo(7L);
        }
    }

    private static String definition(final Cdb cdb) {
        return cdb.run("SHOW CREATE TABLE reading").getText(0, 0);
    }

    private static String insert(final int offset, final int rpm) {
        return "INSERT INTO reading VALUES (" + (FIRST_MICROS + offset) + ", '{\"rpm\":" + rpm + "}')";
    }

    private static CompletableFuture<HttpResponse<String>> sql(
            final HttpClient http,
            final int port,
            final String statement
    ) {
        final URI uri = URI.create("http://127.0.0.1:" + port + sqlPath(statement));
        return http.sendAsync(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(WAIT_SECONDS)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static CompletableFuture<HttpResponse<String>> ilp(
            final HttpClient http,
            final int port,
            final int offset,
            final int rpm
    ) {
        final URI uri = URI.create("http://127.0.0.1:" + port + ilpPath(offset));
        final String body = "reading doc=\"{\\\"rpm\\\":" + rpm + "}\" " + (FIRST_MICROS + offset);
        return http.sendAsync(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(WAIT_SECONDS))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> result(final CompletableFuture<HttpResponse<String>> response)
            throws Exception {
        return response.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static String sqlPath(final String statement) {
        return "/exec?query=" + URLEncoder.encode(statement, StandardCharsets.UTF_8);
    }

    private static String ilpPath(final int offset) {
        // The extra query parameter distinguishes the two requests in the server's request-line log.
        return "/write?precision=u&durable=true&request=" + offset;
    }

    /// JDK HTTP server exchanges log the received request line before handing it to the request handler.
    private static final class RequestArrivals extends Handler implements AutoCloseable {

        private final CountDownLatch arrived;
        private final Set<String> pending = ConcurrentHashMap.newKeySet();
        private final Logger serverLogger = Logger.getLogger("com.sun.net.httpserver");
        private final Level previousLevel = serverLogger.getLevel();

        private RequestArrivals(final Set<String> requests) {
            pending.addAll(requests);
            arrived = new CountDownLatch(requests.size());
            serverLogger.addHandler(this);
            serverLogger.setLevel(Level.FINE);
        }

        @Override
        public void close() {
            serverLogger.removeHandler(this);
            serverLogger.setLevel(previousLevel);
        }

        @Override
        public void flush() {
        }

        @Override
        public void publish(final LogRecord record) {
            if ("Exchange request line: {0}".equals(record.getMessage())
                    && record.getParameters() != null
                    && record.getParameters().length == 1
                    && record.getParameters()[0] instanceof String line) {
                final int version = line.lastIndexOf(" HTTP/");
                if (version >= 0 && pending.remove(line.substring(0, version))) {
                    arrived.countDown();
                }
            }
        }

        private void await() throws InterruptedException {
            assertThat(arrived.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("wait for server request lines [missing=%s]", pending).isTrue();
        }
    }

    /// Stops after the new definition is renamed and before the transaction that publishes it.
    private record DefinitionPause(Path definition, CountDownLatch checkpoint, CountDownLatch release)
            implements StoreFiles.Recorder {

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
            if (to.equals(definition)) {
                checkpoint.countDown();
                try {
                    if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                        throw new AssertionError("schema checkpoint did not resume [file=" + definition
                                + ", waitSeconds=" + WAIT_SECONDS + ']');
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
        }

        @Override
        public void deleted(final Path path) {
        }
    }
}
