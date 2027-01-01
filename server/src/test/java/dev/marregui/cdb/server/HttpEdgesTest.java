package dev.marregui.cdb.server;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;

import static org.assertj.core.api.Assertions.assertThat;

/// The HTTP door over a real cdb where a client sends half of what it should, or parameters that are not what they
/// should be: what is refused, with which status, and what is left in the store.
class HttpEdgesTest {

    @TempDir
    private Path root;

    private Cdb cdb;
    private CdbServer server;
    private Http http;

    /// A fresh cdb per test, served without secrets.
    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        server = CdbServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        http = new Http();
    }

    /// Closes the client, the server, then the cdb.
    @AfterEach
    void close() {
        http.close();
        server.close();
        cdb.close();
    }

    /// A body that ends before its declared length writes none of its rows, the whole ones neither.
    @Test
    void aBodyCutShortWritesNothing() throws Exception {
        final byte[] whole = "t v=1i 1\n".getBytes(StandardCharsets.UTF_8);
        try (final Socket client = CdbServerAccessTest.Raw.open(server.port())) {
            final OutputStream out = client.getOutputStream();
            CdbServerAccessTest.Raw.head(out, "POST", "/write", Map.of("Host", "127.0.0.1:" + server.port()),
                    whole.length * 2L);
            out.write(whole);
            out.flush();
            client.shutdownOutput();
            // the server's close: it is done with the body
            assertThat(new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                    .doesNotStartWith("HTTP/1.1 2");
        }
        assertThat(cdb.tables()).isEmpty();
        assertThat(http.post(server.port(), "/write", whole).statusCode()).isEqualTo(204);
        assertThat(cdb.tables()).containsExactly("t");
    }

    /// A parameter whose bytes are not UTF-8 is refused as one, before the statement is looked at.
    @Test
    void aFormatThatIsNotTextIsRefused() throws Exception {
        final HttpResponse<String> answer = http.post(server.port(), "/query?format=%FF", "select 1");
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(400);
        assertThat(http.post(server.port(), "/query?limit=%FF", "select 1").statusCode()).isEqualTo(400);
        assertThat(http.post(server.port(), "/query?format=json", "select 1").statusCode()).isEqualTo(200);
        assertThat(http.post(server.port(), "/query?format=ndjson", "select 1").statusCode()).isEqualTo(200);
    }

    /// A lower bound that is no number is refused; an upper one that is none is as none, as documented for `limit`.
    @Test
    void aLimitThatIsNoNumberIsReadAsDocumented() throws Exception {
        assertThat(http.exec(server.port(), "select x from long_sequence(3)", "&limit=x,2").statusCode())
                .isEqualTo(400);
        final HttpResponse<String> all = http.exec(server.port(), "select x from long_sequence(3)", "&limit=2,x");
        assertThat(all.statusCode()).isEqualTo(200);
        assertThat(all.body()).contains("\"dataset\":[[2],[3]]");
    }

    /// An upper bound below zero is refused with the limit as it was sent; no row is answered.
    @Test
    void aNegativeUpperBoundIsRefused() throws Exception {
        final HttpResponse<String> refused = http.exec(server.port(), "select x from long_sequence(3)", "&limit=1,-5");
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
        assertThat(refused.body()).contains("invalid limit [limit=1,-5]").doesNotContain("dataset");
    }

    /// Documents for a table that does not exist are refused when the request may not make it, and nothing is made.
    @Test
    void documentsForAMissingTableAreRefusedWhenItMayNotBeMade() throws Exception {
        final HttpResponse<String> refused = http.post(server.port(), "/ingest/absent?doc=body&create=false",
                "{\"a\":1}\n");
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(404);
        assertThat(cdb.tables()).isEmpty();
        final HttpResponse<String> made = http.post(server.port(), "/ingest/present?doc=body", "{\"a\":1}\n");
        assertThat(made.statusCode()).as(made.body()).isEqualTo(204);
        assertThat(cdb.tables()).containsExactly("present");
        // a table that is there does not stand in for another
        assertThat(http.post(server.port(), "/ingest/absent?doc=body&create=false", "{\"a\":1}\n").statusCode())
                .isEqualTo(404);
        assertThat(cdb.tables()).containsExactly("present");
    }

    /// `/ingest` names one table in its path, and a name that holds a quote or a control character, or an empty
    /// document column, is refused before a statement is made of it.
    @Test
    void ingestRefusesAPathOrNameItCannotUse() throws Exception {
        for (final String path : new String[] {"/ingest", "/ingestion", "/ingest/", "/ingest/a/b"}) {
            assertThat(http.post(server.port(), path, "{\"a\":1}\n").statusCode()).as(path).isEqualTo(404);
        }
        for (final String target : new String[] {"t?doc=", "t?doc=a%22b", "t?doc=a%0Ab", "t%22?doc=a"}) {
            assertThat(http.post(server.port(), "/ingest/" + target, "{\"a\":1}\n").statusCode()).as(target)
                    .isEqualTo(400);
        }
        assertThat(cdb.tables()).isEmpty();
    }

    /// A parameter is found past one that has no value, and one sent without a value is empty, not absent.
    @Test
    void aParameterWithoutAValueIsAnEmptyOne() throws Exception {
        final HttpResponse<String> one = http.exec(server.port(), "select x from long_sequence(3)", "&flag&limit=1");
        assertThat(one.statusCode()).as(one.body()).isEqualTo(200);
        assertThat(one.body()).contains("\"dataset\":[[1]]");
        final HttpResponse<String> empty = http.exec(server.port(), "select x from long_sequence(3)", "&limit");
        assertThat(empty.statusCode()).as(empty.body()).isEqualTo(400);
        assertThat(empty.body()).contains("invalid limit [limit=]");
    }

    /// A body sent in chunks, its length not declared, is read whole and answered.
    @Test
    void aStatementSentInChunksIsAnswered() throws Exception {
        final byte[] sql = "select x from long_sequence(2)".getBytes(StandardCharsets.UTF_8);
        try (final HttpClient client = HttpClient.newHttpClient()) {
            final HttpResponse<String> answer = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/query"))
                            .timeout(Duration.ofSeconds(10))
                            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(sql)))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body()).contains("[[1],[2]]");
        }
    }

    /// The metrics are read, not written, and a longer path is not theirs.
    @Test
    void metricsAnswerOnlyAReadOfTheirPath() throws Exception {
        assertThat(http.post(server.port(), "/metrics", "").statusCode()).isEqualTo(405);
        assertThat(http.get(server.port(), "/metricsx").statusCode()).isEqualTo(404);
        assertThat(http.get(server.port(), "/metrics").statusCode()).isEqualTo(200);
    }

    /// A request that names its host twice is malformed: it is refused before its query is looked at, as neither name
    /// can be trusted.
    @Test
    void twoHostsAreRefused() throws Exception {
        final String host = "127.0.0.1:" + server.port();
        try (final Socket client = CdbServerAccessTest.Raw.open(server.port())) {
            CdbServerAccessTest.Raw.head(client.getOutputStream(), "GET", "/exec?query=select%201",
                    Map.of("Host", host, "host", host), 0);
            assertThat(CdbServerAccessTest.Raw.read(client).status()).isEqualTo(400);
        }
    }

    /// An Arrow stream takes the same read lag as the other query endpoints.
    @Test
    void anArrowStreamTakesAReadLag() throws Exception {
        assertThat(http.get(server.port(), "/arrow?query=select%201&max_lag_ms=5000").statusCode()).isEqualTo(200);
        assertThat(http.get(server.port(), "/arrow?query=select%201&max_lag_ms=soon").statusCode()).isEqualTo(400);
    }

    /// A batch the store refuses as it commits is answered with the line of the refused row, whatever the types of the
    /// rows before it, and none of its rows is written.
    @Test
    void aRowRefusedAtTheCommitIsNamedByItsLine() throws Exception {
        assertThat(http.post(server.port(), "/write", "t v=1i 1\n").statusCode()).isEqualTo(204);

        final HttpResponse<String> refused = http.post(server.port(), "/write",
                "t,tag=a v=2i,b=true,d=1.5,s=\"x\" 2\nt v=\"text\" 3\n");

        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
        assertThat(refused.body()).contains("\"line\":2");
        assertThat(http.exec(server.port(), "select count() from t", "").body()).contains("\"dataset\":[[1]]");
    }
}
