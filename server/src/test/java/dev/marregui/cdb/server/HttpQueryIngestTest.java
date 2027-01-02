package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;

/// `POST /query` and `POST /ingest/<table>` on a real store over loopback HTTP: bodies, parameters bound as literals,
/// JSON columns answered as JSON, JSON lines out and in, refusals naming their line with nothing written, and the
/// secrets' roles.
class HttpQueryIngestTest {

    /// Loopback answers in milliseconds; ten seconds only bounds a hung server.
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final long DAY_MICROS = 86_400_000_000L;
    /// 2026-06-01T00:00:00Z.
    private static final long JUNE_MILLIS = 1_780_272_000_000L;

    @TempDir
    private Path root;

    private Cdb cdb;
    private CdbServer server;
    private HttpClient client;
    private String owner;
    private String readOnly;

    /// A fresh store served with secrets on a free loopback port.
    @BeforeEach
    void start() throws IOException {
        final Path auth = root.resolve("auth");
        final Secrets secrets = Secrets.load(auth);
        owner = Files.readString(auth.resolve(Secrets.OWNER_FILE), StandardCharsets.US_ASCII).strip();
        readOnly = Files.readString(auth.resolve(Secrets.READ_ONLY_FILE), StandardCharsets.US_ASCII).strip();
        cdb = Cdb.open(root.resolve("data"));
        server = CdbServer.start(cdb, new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), secrets);
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build();
    }

    /// Stops the server, then the store.
    @AfterEach
    void stop() {
        client.close();
        server.close();
        cdb.close();
    }

    /// A plain-text body runs as it is; a JSON column comes back as the JSON it holds, not as a string of it.
    @Test
    void aPlainBodyRunsAndJsonColumnsAreJson() throws Exception {
        cdb.run("CREATE TABLE d (doc JSON, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO d VALUES ('{\"a\": [1, 2]}', 0)");

        final HttpResponse<String> answer = post("/query", "select doc from d", owner);

        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.body()).isEqualTo("{\"query\":\"select doc from d\",\"columns\":[{\"name\":\"doc\",\"type\":"
                + "\"JSON\"}],\"timestamp\":-1,\"dataset\":[[{\"a\": [1, 2]}]],\"count\":1}");
        assertThat(get("/exec?query=select+doc+from+d").body()).contains("\"dataset\":[[\"{\\\"a\\\": [1, 2]}\"]]");
    }

    /// Each JSON parameter binds as a literal of its kind: a string stays text even when it reads as a date, a
    /// quote inside it is no SQL, numbers keep their type, null is SQL NULL and an object is inline JSON.
    @Test
    void parametersBindAsLiterals() throws Exception {
        final String body = "{\"sql\": \"select $1 s, $2 d, $3 n, $4 m, $5 f, $6 b, $7 z, $8 -> 'k' j\", \"params\": "
                + "[\"it's; --\", \"2026-06-01\", 42, -7, 1.5, true, null, {\"k\": \"v\"}]}";

        final HttpResponse<String> answer = post("/query", body, owner);

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).contains("\"dataset\":[[\"it's; --\",\"2026-06-01\",42,-7,1.5,true,null,");
        assertThat(answer.body()).contains("{\"name\":\"d\",\"type\":\"VARCHAR\"}",
                "{\"name\":\"n\",\"type\":\"LONG\"}", "{\"name\":\"f\",\"type\":\"DOUBLE\"}");
        assertThat(answer.body()).endsWith(",\"count\":1}");
        assertThat(answer.body()).doesNotContain("error");
    }

    /// A malformed body, an unknown or repeated member, a wrong member type, too many or too few params and an empty
    /// statement are each refused 400 before anything runs.
    @Test
    void malformedBodiesAreRefused() throws Exception {
        final String[][] cases = {
                {"{\"sql\": \"select 1\"", "invalid JSON body"},
                {"{\"sql\": \"select 1\", \"limit\": 2}", "refuse body member, unknown or repeated [member=limit]"},
                {"{\"sql\": \"select 1\", \"sql\": \"select 2\"}",
                        "refuse body member, unknown or repeated [member=sql]"},
                {"{\"sql\": 1}", "expected sql to be a string"},
                {"{\"sql\": \"select 1\", \"params\": {}}", "expected params to be an array"},
                {"{\"params\": []}", "missing sql member"},
                {"{\"sql\": \"select $1\", \"params\": [1, 2]}", "refuse more params than placeholders [params=2, "
                        + "placeholders=1]"},
                {"{\"sql\": \"select $2\", \"params\": [1]}", "unbound parameter [parameter=$2, bound=1]"},
                {"{\"sql\": \"select $1\", \"params\": [99999999999999999999]}", "number out of range [parameter=$1"},
                {"   ", "empty query"},
        };
        for (final String[] c : cases) {
            final HttpResponse<String> answer = post("/query", c[0], owner);
            assertThat(answer.statusCode()).as(c[0]).isEqualTo(400);
            assertThat(answer.body()).as(c[0]).contains(c[1]);
        }
    }

    /// An engine error's position counts characters of the statement the client sent, not of the bound text.
    @Test
    void anErrorPositionIsInTheSentStatement() throws Exception {
        final String sql = "select $1, nosuch from long_sequence(1)";
        final HttpResponse<String> answer = post("/query",
                "{\"sql\": \"" + sql + "\", \"params\": [\"a much longer bound value\"]}", owner);

        assertThat(answer.statusCode()).isEqualTo(400);
        assertThat(answer.body()).contains("\"query\":\"" + sql + "\"")
                .endsWith("\"position\":" + sql.indexOf("nosuch") + '}');
    }

    /// `format=ndjson` answers a header line and one array per row, each ended by a newline; DDL answers one line.
    @Test
    void ndjsonAnswersALinePerRow() throws Exception {
        final HttpResponse<String> ddl = post("/query?format=ndjson",
                "CREATE TABLE d (doc JSON, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY", owner);
        assertThat(ddl.body()).isEqualTo("{\"ddl\":\"OK\"}\n");
        cdb.run("INSERT INTO d VALUES ('{\"a\":1}', 0), ('[2]', 1)");

        final HttpResponse<String> answer = post("/query?format=ndjson", "select doc, ts from d", owner);

        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.headers().firstValue("Content-Type")).hasValue("application/x-ndjson; charset=utf-8");
        assertThat(answer.body()).isEqualTo("{\"query\":\"select doc, ts from d\",\"columns\":[{\"name\":\"doc\","
                + "\"type\":\"JSON\"},{\"name\":\"ts\",\"type\":\"TIMESTAMP\"}],\"timestamp\":1}\n"
                + "[{\"a\":1},\"1970-01-01T00:00:00.000000Z\"]\n"
                + "[[2],\"1970-01-01T00:00:00.000001Z\"]\n");
        assertThat(post("/query?format=xml", "select 1", owner).statusCode()).isEqualTo(400);
    }

    /// `/query` takes POST only, at its own path, and refuses a body over its limit with 413.
    @Test
    void methodPathAndSizeAreChecked() throws Exception {
        assertThat(get("/query?query=select+1").statusCode()).isEqualTo(405);
        assertThat(post("/query/x", "select 1", owner).statusCode()).isEqualTo(404);
        final HttpResponse<String> big = post("/query", "select '" + "x".repeat(CdbServer.MAX_QUERY_BYTES) + "'",
                owner);
        assertThat(big.statusCode()).isEqualTo(413);
    }

    /// The read-only secret queries through `/query` but neither changes the store there nor ingests; no secret is
    /// 401 on both, each in its endpoint's error shape.
    @Test
    void rolesHoldOnBothEndpoints() throws Exception {
        assertThat(post("/query", "select 1", readOnly).statusCode()).isEqualTo(200);
        assertThat(post("/query", "{\"sql\": \"create table t (x long)\"}", readOnly).statusCode()).isEqualTo(403);
        assertThat(post("/query", "{\"sql\": \"insert into t replace where ts > $1 select * from t\", \"params\": [0]}",
                readOnly).statusCode()).isEqualTo(403);
        final HttpResponse<String> ingest = post("/ingest/t", "{\"x\": 1}", readOnly);
        assertThat(ingest.statusCode()).isEqualTo(403);
        assertThat(ingest.body()).startsWith("{\"code\":\"invalid\"");
        assertThat(post("/query", "select 1", null).statusCode()).isEqualTo(401);
        final HttpResponse<String> anonymous = post("/ingest/t", "{\"x\": 1}", null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(anonymous.body()).startsWith("{\"code\":\"invalid\"");
        assertThat(cdb.tables()).isEmpty();
    }

    /// Each member becomes a column of its kind, the timestamp member the designated timestamp in milliseconds by
    /// default; CRLF and blank lines are taken, null leaves a column unset.
    @Test
    void ingestMakesTheTableAndColumns() throws Exception {
        final String body = "{\"ts\": " + JUNE_MILLIS + ", \"host\": \"a\\u00e9\", \"n\": 3, \"x\": 1.5, \"ok\": true,"
                + " \"tags\": {\"k\": [1]}}\r\n\n{\"ts\": \"2026-06-02T00:00:00Z\", \"host\": \"b\", \"n\": null}\n";

        final HttpResponse<String> answer = post("/ingest/m", body, owner);

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(204);
        final CdbResult rows = cdb.run("select timestamp, host, n, x, ok, tags from m order by timestamp");
        assertThat(rows.rowCount()).isEqualTo(2);
        assertThat(rows.getLong(0, 0)).isEqualTo(JUNE_MILLIS * 1_000L);
        assertThat(rows.getLong(1, 0)).isEqualTo(JUNE_MILLIS * 1_000L + DAY_MICROS);
        assertThat(rows.getText(0, 1)).isEqualTo("a\u00e9");
        assertThat(rows.type(2)).isEqualTo(CdbType.LONG);
        assertThat(rows.getLong(0, 2)).isEqualTo(3L);
        assertThat(rows.isNull(1, 2)).isTrue();
        assertThat(rows.type(3)).isEqualTo(CdbType.DOUBLE);
        assertThat(rows.getBoolean(0, 4)).isTrue();
        assertThat(rows.getText(0, 5)).isEqualTo("{\"k\": [1]}");
        assertThat(server.madeBodies()).as("ingest reads into an array the budget counts, not pooled buffers").isZero();
    }

    /// `ts` names another member and `precision` its unit; a row without it is stamped on arrival.
    @Test
    void theTimestampMemberAndUnitAreChosen() throws Exception {
        final long before = System.currentTimeMillis() * 1_000L;

        assertThat(post("/ingest/m?ts=at&precision=s", "{\"at\": 1780272000, \"v\": 1}\n{\"v\": 2}", owner)
                .statusCode()).isEqualTo(204);

        final CdbResult rows = cdb.run("select timestamp, v from m order by v");
        assertThat(rows.getLong(0, 0)).isEqualTo(JUNE_MILLIS * 1_000L);
        assertThat(rows.getLong(1, 0)).isGreaterThanOrEqualTo(before);
        assertThat(post("/ingest/m?precision=y", "{\"v\": 3}", owner).statusCode()).isEqualTo(400);
        assertThat(post("/ingest/m?precision=&ts=", "{\"ts\": " + JUNE_MILLIS + ", \"v\": 4}", owner).statusCode())
                .as("an empty precision or ts is the default").isEqualTo(204);
        assertThat(cdb.run("select timestamp from m where v = 4").getLong(0, 0)).isEqualTo(JUNE_MILLIS * 1_000L);
    }

    /// A malformed line, a repeated member, a bad timestamp, a number out of range and a value of another type than
    /// its column each refuse the whole body with their line: nothing of the body is written.
    @Test
    void aRefusedLineWritesNothing() throws Exception {
        assertThat(post("/ingest/m", "{\"ts\": 1, \"n\": 1}", owner).statusCode()).isEqualTo(204);
        final String[][] cases = {
                {"{\"n\": 2}\n{\"n\": 3}\n{\"n\": ", "\"line\":3"},
                {"{\"n\": 2}\n[1]", "\"line\":2"},
                {"{\"n\": 2, \"n\": 3}", "repeated member [member=n]"},
                {"{\"n\": 2}\n{\"ts\": \"June\"}",
                        "invalid timestamp [member=ts, value=\\\"June\\\"] [line=2, offset=7]\",\"line\":2"},
                {"{\"n\": 99999999999999999999}", "number out of range"},
                {"{\"n\": 2}\n{\"n\": \"text\"}", "\"line\":2"},
                {"{\"n\": 2}\n  {\"n\": 1, \"n\": 2}", "repeated member [member=n] [line=2, offset=11]"},
        };
        for (final String[] c : cases) {
            final HttpResponse<String> answer = post("/ingest/m", c[0], owner);
            assertThat(answer.statusCode()).as(c[0]).isEqualTo(400);
            assertThat(answer.body()).as(c[0]).contains(c[1]);
        }
        assertThat(cdb.run("select count() from m").getLong(0, 0)).isEqualTo(1L);
    }

    /// Invalid UTF-8 in a line refuses the body, naming the line, as `/write` refuses it.
    @Test
    void invalidUtf8IsRefused() throws Exception {
        final byte[] body = "{\"v\": 1}\n{\"s\": \"a\u00ff\"}".getBytes(StandardCharsets.ISO_8859_1);

        final HttpResponse<String> answer = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                + server.port() + "/ingest/u")).timeout(TIMEOUT).header("Authorization", "Bearer " + owner)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertThat(answer.statusCode()).isEqualTo(400);
        assertThat(answer.body()).contains("invalid UTF-8 [line=2, offset=8]");
        assertThat(cdb.tables()).isEmpty();
    }

    /// `doc=<column>` with `create=false` still makes the document column JSON on a table that exists without it.
    @Test
    void documentModeWithoutCreateMakesAJsonColumn() throws Exception {
        assertThat(post("/ingest/e", "{\"a\": 1}", owner).statusCode()).isEqualTo(204);

        assertThat(post("/ingest/e?doc=doc&create=false", "{\"a\": 2}", owner).statusCode()).isEqualTo(204);

        final CdbResult rows = cdb.run("select doc from e where a = 2");
        assertThat(rows.type(0)).isEqualTo(CdbType.JSON);
    }

    /// A JSON value holding a line break still answers one line per row in `format=ndjson`.
    @Test
    void ndjsonKeepsOneRowPerLine() throws Exception {
        cdb.run("CREATE TABLE d (doc JSON, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO d VALUES ('{\"a\":\n1}', 0), ('[2]\r\n', 1)");

        final HttpResponse<String> answer = post("/query?format=ndjson", "select doc from d", owner);

        assertThat(answer.body().split("\n", -1)).hasSize(4);
        assertThat(answer.body()).endsWith("\n[{\"a\": 1}]\n[[2]  ]\n");
    }

    /// A number with a fraction or exponent binds as a DOUBLE, its zero's sign kept, and rounds as one; one past a
    /// double is refused;
    /// an unbound placeholder's position is its place in the sent statement.
    @Test
    void numbersAndPlaceholdersBindExactly() throws Exception {
        final HttpResponse<String> answer = post("/query",
                "{\"sql\": \"select $1 a, $2 b\", \"params\": [1e0, -0.0]}", owner);
        assertThat(answer.body()).contains("{\"name\":\"a\",\"type\":\"DOUBLE\"}", "\"dataset\":[[1.0,-0.0]]");
        final HttpResponse<String> rounded = post("/query",
                "{\"sql\": \"select $1::long, round($2), 2.5::long\", \"params\": [2.5, -2.5]}", owner);
        assertThat(rounded.body()).contains("\"dataset\":[[2,-2.0,3]]");
        final HttpResponse<String> huge = post("/query", "{\"sql\": \"select $1\", \"params\": [1e400]}", owner);
        assertThat(huge.statusCode()).isEqualTo(400);
        assertThat(huge.body()).contains("number out of range [parameter=$1, number=1e400]");
        final HttpResponse<String> unbound = post("/query", "{\"sql\": \"select $1, $2\", \"params\": [1]}", owner);
        assertThat(unbound.body()).endsWith("\"position\":11}");
    }

    /// An array parameter binds as JSON where a function takes one, a scalar parameter inside the lambda's body.
    @Test
    void anArrayParameterFeedsALambda() throws Exception {
        final HttpResponse<String> answer = post("/query",
                "{\"sql\": \"select json_any($1, x => x = $2) hit\", \"params\": [[1, 5], 5]}", owner);

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        assertThat(answer.body()).contains("\"dataset\":[[true]]");
    }

    /// `doc=<column>` makes the table with a JSON column and stores each line whole; `/query` answers it as JSON.
    @Test
    void documentModeStoresEachLineWhole() throws Exception {
        final String first = "{\"ts\": " + JUNE_MILLIS + ", \"site\": \"s1\", \"v\": [1, 2]}";

        assertThat(post("/ingest/events?doc=doc", first + "\n{\"site\": \"s2\"}\n", owner).statusCode())
                .isEqualTo(204);

        final CdbResult rows = cdb.run("select doc, timestamp from events order by timestamp");
        assertThat(rows.type(0)).isEqualTo(CdbType.JSON);
        assertThat(rows.getText(0, 0)).isEqualTo(first);
        assertThat(rows.getLong(0, 1)).isEqualTo(JUNE_MILLIS * 1_000L);
        assertThat(post("/query", "select doc -> 'site' from events order by timestamp", owner).body())
                .contains("\"dataset\":[[\"s1\"],[\"s2\"]]");
        final HttpResponse<String> clash = post("/ingest/events?doc=doc", "{\"doc\": 1}", owner);
        assertThat(clash.statusCode()).isEqualTo(400);
        assertThat(clash.body()).contains("refuse a member named as the document column");
        assertThat(post("/ingest/e2?doc=a%22b", "{}", owner).statusCode()).isEqualTo(400);
    }

    /// `create=false` refuses rows for a missing table; a path with no table or a nested one is 404, a GET 405.
    @Test
    void ingestPathsAndCreateAreChecked() throws Exception {
        assertThat(post("/ingest/nope?create=false", "{\"v\": 1}", owner).statusCode()).isEqualTo(404);
        assertThat(post("/ingest/", "{\"v\": 1}", owner).statusCode()).isEqualTo(404);
        assertThat(post("/ingest/a/b", "{\"v\": 1}", owner).statusCode()).isEqualTo(404);
        assertThat(post("/ingest/t?durable=maybe", "{\"v\": 1}", owner).statusCode()).isEqualTo(400);
        assertThat(get("/ingest/t").statusCode()).isEqualTo(405);
        assertThat(cdb.tables()).isEmpty();
    }

    private HttpResponse<String> post(final String path, final String body, final String secret)
            throws IOException, InterruptedException {
        final HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                + path)).timeout(TIMEOUT).POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (secret != null) {
            request.header("Authorization", "Bearer " + secret);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(final String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(TIMEOUT).header("Authorization", "Bearer " + owner).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
