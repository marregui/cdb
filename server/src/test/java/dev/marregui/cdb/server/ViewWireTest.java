package dev.marregui.cdb.server;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.server.wire.ArrowReader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/// Materialised views through every door: their statements, a read, `EXPLAIN` and the three listings over `/exec`,
/// `/query`, `/arrow` and the PostgreSQL wire; what a client gets wrong refused as any other statement is, with nothing
/// made; and the read-only secret, which reads a view and makes none.
class ViewWireTest {

    private static final InetSocketAddress BIND = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    private static final String CREATE = "CREATE MATERIALIZED VIEW v REFRESH ON READ AS SELECT ts, sum(n) AS n FROM t"
            + " SAMPLE BY 1h";
    private static final String EXPLAIN_CREATE = "EXPLAIN CREATE MATERIALIZED VIEW w AS SELECT ts, max(n) AS n FROM t"
            + " SAMPLE BY 1d";
    private static final String INPUTS = "SELECT view_name, table_name FROM materialized_view_inputs()";
    private static final String INSERT = "INSERT INTO t VALUES ('2026-06-20T07:20:00Z', 8)";
    private static final String STATS = "SELECT view_name, sum(refreshes) > 0 AS refreshed FROM"
            + " materialized_view_stats() GROUP BY view_name";
    // loopback answers in milliseconds; this only bounds a hung server
    private static final int TIMEOUT_MILLIS = 20_000;
    private static final String VIEWS = "SELECT view_name, state FROM materialized_views()";
    /// Statements a view refuses, each with the words of its refusal.
    private static final Map<String, String> REFUSED = Map.of(
            "INSERT INTO v VALUES ('2026-06-20T07:20:00Z', 8)", "cannot insert into a materialized view [view=v]",
            "CREATE MATERIALIZED VIEW w AS SELECT x.ts AS ts, x.n AS n, y.n AS m FROM t x ASOF JOIN t y",
            "cannot create a materialized view over ASOF JOIN without TOLERANCE",
            "REFRESH MATERIALIZED VIEW nope", "cannot find materialized view [view=nope]",
            "DROP MATERIALIZED VIEW t", "cannot use a table as a materialized view [table=t]",
            "DROP TABLE t", "refuse to drop table that materialized views read [table=t"
    );

    @TempDir
    private Path root;

    private Cdb cdb;

    /// A fresh store with `t`: two rows in one hour and one in the next.
    @BeforeEach
    void seed() {
        cdb = Cdb.open(root.resolve("store"));
        cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO t VALUES ('2026-06-20T06:10:00Z', 1), ('2026-06-20T06:40:00Z', 2),"
                + " ('2026-06-20T07:10:00Z', 4)");
    }

    /// Closes the store.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// `/exec` and `/query` make a view, read it before and after a write, refresh it, explain and list it, and drop
    /// it; a read of the dropped view is a 400.
    @ParameterizedTest
    @ValueSource(strings = {"/exec", "/query"})
    void overHttp(final String path) throws Exception {
        try (final CdbServer server = CdbServer.start(cdb, BIND); final Http http = new Http()) {
            assertThat(ok(http, server, path, CREATE)).contains("\"dml\":\"OK\"");
            assertThat(ok(http, server, path, "SELECT * FROM v"))
                    .contains("[[\"2026-06-20T06:00:00.000000Z\",3],[\"2026-06-20T07:00:00.000000Z\",4]]");
            cdb.run(INSERT);
            assertThat(ok(http, server, path, "SELECT n FROM v")).contains("[[3],[12]]");
            ok(http, server, path, "REFRESH MATERIALIZED VIEW v");
            assertThat(ok(http, server, path, "EXPLAIN SELECT * FROM v")).contains("ViewScan v");
            assertThat(ok(http, server, path, EXPLAIN_CREATE)).contains("CreateView w").contains("Input t EXACT");
            assertThat(ok(http, server, path, VIEWS)).contains("[[\"v\",\"valid\"]]");
            assertThat(ok(http, server, path, INPUTS)).contains("[[\"v\",\"t\"]]");
            assertThat(ok(http, server, path, STATS)).contains("[[\"v\",true]]");
            assertThat(ok(http, server, path, "DROP MATERIALIZED VIEW v")).contains("\"dml\":\"OK\"");
            assertThat(answer(http, server, path, "SELECT * FROM v").statusCode()).isEqualTo(400);
        }
    }

    /// `/arrow` answers a view's rows, its plan and the listings as columns, and refuses the statements that make and
    /// drop a view as it refuses every change.
    @Test
    void overArrow() throws Exception {
        cdb.run(CREATE);
        cdb.run("REFRESH MATERIALIZED VIEW v");
        try (final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            assertThat(arrow(client, server, "SELECT n FROM v")).containsExactly(List.of(3L), List.of(4L));
            cdb.run(INSERT);
            assertThat(arrow(client, server, "SELECT n FROM v")).containsExactly(List.of(3L), List.of(12L));
            assertThat(arrow(client, server, "EXPLAIN SELECT * FROM v").toString()).contains("ViewScan v");
            assertThat(arrow(client, server, EXPLAIN_CREATE).toString()).contains("CreateView w");
            assertThat(arrow(client, server, VIEWS)).containsExactly(List.of("v", "valid"));
            assertThat(arrow(client, server, INPUTS)).containsExactly(List.of("v", "t"));
            assertThat(arrow(client, server, STATS)).containsExactly(List.of("v", true));
            for (final String sql : List.of(CREATE.replace(" v ", " w "), "REFRESH MATERIALIZED VIEW v",
                    "ALTER MATERIALIZED VIEW v SET REFRESH ON COMMIT", "DROP MATERIALIZED VIEW v")) {
                final HttpResponse<byte[]> refused = get(client, server, sql);
                assertThat(refused.statusCode()).as(sql).isEqualTo(400);
                assertThat(new String(refused.body(), StandardCharsets.UTF_8)).as(sql)
                        .contains("refuse a statement that changes the store [path=/arrow]");
            }
        }
        assertOnlyViewIsV();
    }

    /// pgjdbc does what `/exec` does, in its extended and its simple query mode.
    @ParameterizedTest
    @ValueSource(strings = {"", "&preferQueryMode=simple"})
    void overThePostgresWire(final String mode) throws Exception {
        try (final PgServer server = PgServer.start(cdb, BIND);
             final Connection connection = connect(server, mode);
             final Statement statement = connection.createStatement()) {
            statement.execute(CREATE);
            assertThat(rows(statement, "SELECT n FROM v")).containsExactly("3", "4");
            cdb.run(INSERT);
            assertThat(rows(statement, "SELECT n FROM v")).containsExactly("3", "12");
            statement.execute("REFRESH MATERIALIZED VIEW v");
            try (final PreparedStatement bounded = connection.prepareStatement("SELECT n FROM v WHERE n > ?")) {
                bounded.setLong(1, 3L);
                try (final ResultSet result = bounded.executeQuery()) {
                    assertThat(rows(result)).containsExactly("12");
                }
            }
            assertThat(String.join("\n", rows(statement, "EXPLAIN SELECT * FROM v"))).contains("ViewScan v");
            assertThat(String.join("\n", rows(statement, EXPLAIN_CREATE))).contains("CreateView w")
                    .contains("Input t EXACT");
            assertThat(rows(statement, VIEWS)).containsExactly("v|valid");
            assertThat(rows(statement, INPUTS)).containsExactly("v|t");
            assertThat(rows(statement, STATS)).containsExactly("v|t");
            statement.execute("DROP MATERIALIZED VIEW v");
            assertThatThrownBy(() -> statement.execute("SELECT * FROM v")).isInstanceOf(SQLException.class);
        }
    }

    /// The refresh clause of a view changes through each door, and the view's listing tells the new one.
    @ParameterizedTest
    @ValueSource(strings = {"/exec", "/query", "postgres"})
    void aRefreshClauseChanges(final String door) throws Exception {
        cdb.run(CREATE);
        final String before = cdb.run("SELECT refresh FROM materialized_views()").getText(0, 0);
        final String sql = "ALTER MATERIALIZED VIEW v SET REFRESH ON COMMIT";
        if ("postgres".equals(door)) {
            try (final PgServer server = PgServer.start(cdb, BIND);
                 final Connection connection = connect(server, "");
                 final Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        } else {
            try (final CdbServer server = CdbServer.start(cdb, BIND); final Http http = new Http()) {
                ok(http, server, door, sql);
            }
        }
        assertThat(cdb.run("SELECT refresh FROM materialized_views()").getText(0, 0)).isNotEqualTo(before)
                .containsIgnoringCase("commit");
    }

    /// A refusal over HTTP is a 400 whose body names it; it makes no view and changes no row.
    @Test
    void refusalsOverHttp() throws Exception {
        cdb.run(CREATE);
        try (final CdbServer server = CdbServer.start(cdb, BIND); final Http http = new Http()) {
            for (final Map.Entry<String, String> refusal : REFUSED.entrySet()) {
                for (final String path : List.of("/exec", "/query")) {
                    final HttpResponse<String> refused = answer(http, server, path, refusal.getKey());
                    assertThat(refused.statusCode()).as(refusal.getKey()).isEqualTo(400);
                    assertThat(refused.body()).as(refusal.getKey()).contains(refusal.getValue())
                            .contains("\"position\":");
                }
            }
        }
        assertOnlyViewIsV();
    }

    /// A refusal over the PostgreSQL wire has the SQLSTATE of any refused statement, and the connection runs the next
    /// one.
    @ParameterizedTest
    @ValueSource(strings = {"", "&preferQueryMode=simple"})
    void refusalsOverThePostgresWire(final String mode) throws Exception {
        cdb.run(CREATE);
        try (final PgServer server = PgServer.start(cdb, BIND);
             final Connection connection = connect(server, mode);
             final Statement statement = connection.createStatement()) {
            final String state = catchThrowableOfType(SQLException.class,
                    () -> statement.execute("INSERT INTO nope VALUES (1)")).getSQLState();
            for (final Map.Entry<String, String> refusal : REFUSED.entrySet()) {
                assertThatThrownBy(() -> statement.execute(refusal.getKey())).as(refusal.getKey())
                        .hasMessageContaining(refusal.getValue())
                        .isInstanceOfSatisfying(SQLException.class,
                                refused -> assertThat(refused.getSQLState()).isEqualTo(state));
                assertThat(rows(statement, "SELECT n FROM v")).containsExactly("3", "4");
            }
        }
        assertOnlyViewIsV();
    }

    /// The line protocol and `/ingest` write no row of a view, whose rows its query gives, and add it no column.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "/write; v n=9i 1781935200000000000",
            "/ingest/v; {\"ts\":\"2026-06-20T06:00:00Z\",\"n\":9}"
    })
    void ingestIntoAViewIsRefused(final String path, final String body) throws Exception {
        cdb.run(CREATE);
        try (final CdbServer server = CdbServer.start(cdb, BIND); final Http http = new Http()) {
            final HttpResponse<String> refused = http.post(server.port(), path, body);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
            assertThat(refused.body())
                    .contains("refuse to write rows of a materialized view, its query gives them [view=v]");
        }
        assertOnlyViewIsV();
    }

    /// A parameter in a view's statement is refused: the view would keep a value its statement does not show.
    @Test
    void aParameterIsRefusedOverThePostgresWire() throws Exception {
        try (final PgServer server = PgServer.start(cdb, BIND);
             final Connection connection = connect(server, "");
             final PreparedStatement create = connection.prepareStatement("CREATE MATERIALIZED VIEW w AS SELECT ts,"
                     + " sum(n) AS n FROM t WHERE n > ? SAMPLE BY 1h")) {
            create.setLong(1, 1L);
            assertThatThrownBy(create::execute).isInstanceOf(SQLException.class)
                    .hasMessageContaining("cannot create a materialized view with a parameter");
        }
        assertThat(cdb.run(VIEWS).rowCount()).isZero();
    }

    /// A parameter of `/query` in a view's statement is refused, a number as a text.
    @ParameterizedTest
    @ValueSource(strings = {"1", "\"1\""})
    void aParameterIsRefusedOverHttp(final String value) throws Exception {
        try (final CdbServer server = CdbServer.start(cdb, BIND); final Http http = new Http()) {
            final HttpResponse<String> refused = http.post(server.port(), "/query", "{\"sql\":\"CREATE MATERIALIZED"
                    + " VIEW w AS SELECT ts, sum(n) AS n FROM t WHERE n > $1 SAMPLE BY 1h\",\"params\":[" + value
                    + "]}");
            assertThat(texts("SELECT query FROM materialized_views()")).isEmpty();
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
            assertThat(refused.body()).contains("cannot create a materialized view with a parameter");
        }
    }

    /// A `$1` that no value came for is refused as one, over each route that takes a statement; that of a query is not
    /// a view's to refuse.
    @Test
    void aParameterWithoutAValueIsRefusedOverHttp() throws Exception {
        final String create = "CREATE MATERIALIZED VIEW w AS SELECT ts, sum(n) AS n FROM t WHERE n > $1 SAMPLE BY 1h";
        try (final CdbServer server = CdbServer.start(cdb, BIND); final Http http = new Http()) {
            final int port = server.port();
            for (final String sql : List.of(create, "EXPLAIN " + create)) {
                for (final HttpResponse<String> refused : List.of(http.exec(port, sql, ""),
                        http.get(port, "/arrow?query=" + URLEncoder.encode(sql, StandardCharsets.UTF_8)),
                        http.post(port, "/query", sql),
                        http.post(port, "/query", "{\"sql\":\"" + sql + "\"}"),
                        http.post(port, "/query", "{\"sql\":\"" + sql + "\",\"params\":[]}"))) {
                    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
                    assertThat(refused.body()).contains("cannot create a materialized view with a parameter: write its"
                            + " value [view=w, position=" + sql.indexOf('$') + ']');
                }
            }
            assertThat(texts("SELECT query FROM materialized_views()")).isEmpty();
            assertThat(http.post(port, "/query", "{\"sql\":\"SELECT n FROM t WHERE n > $1\"}").body())
                    .contains("unbound parameter [parameter=$1, bound=0]");
        }
    }

    /// A `$1` of any other statement is told of at its place, whatever error the text has after it: as a parameter no
    /// value came for where a body can bring values, else as a character no token starts with.
    @Test
    void aStatementsFirstErrorIsToldOverHttp() throws Exception {
        try (final CdbServer server = CdbServer.start(cdb, BIND); final Http http = new Http()) {
            final int port = server.port();
            for (final String sql : List.of("SELECT $1 'abc", "SELECT $1 # 2", "SELECT $1 /* open")) {
                for (final HttpResponse<String> refused : List.of(http.exec(port, sql, ""),
                        http.post(port, "/query", sql))) {
                    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
                    assertThat(refused.body()).contains("unexpected character [char=$, position=7]");
                }
                final HttpResponse<String> unbound = http.post(port, "/query", "{\"sql\":\"" + sql + "\"}");
                assertThat(unbound.statusCode()).as(unbound.body()).isEqualTo(400);
                assertThat(unbound.body()).contains("unbound parameter [parameter=$1, bound=0]");
            }
            assertThat(http.post(port, "/query", "{\"sql\":\"SELECT ~ $1\"}").body())
                    .contains("unbound parameter [parameter=$1, bound=0]");
        }
    }

    /// The same from a client that parses, binds and executes without asking for a description in between.
    @ParameterizedTest
    @ValueSource(strings = {"1", "-1"})
    void aParameterIsRefusedWithoutADescribe(final String value) throws Exception {
        final String answer;
        try (final PgServer server = PgServer.start(cdb, BIND)) {
            answer = undescribed(server.port(), "CREATE MATERIALIZED VIEW w AS SELECT ts, sum(n) AS n FROM t"
                    + " WHERE n > $1 SAMPLE BY 1h", value);
        }
        assertThat(texts("SELECT query FROM materialized_views()")).isEmpty();
        assertThat(answer).contains("cannot create a materialized view with a parameter");
    }

    /// The read-only secret reads a view, its plan and the listings; the statements of a view are 403 with it, and the
    /// owner's makes one.
    @Test
    void theReadOnlySecretReadsAViewAndMakesNone() throws Exception {
        final Path auth = root.resolve("auth");
        final Secrets secrets = Secrets.load(auth);
        final Map<String, String> owner = bearer(auth.resolve(Secrets.OWNER_FILE));
        final Map<String, String> reader = bearer(auth.resolve(Secrets.READ_ONLY_FILE));
        try (final CdbServer server = CdbServer.start(cdb, BIND, secrets)) {
            final int port = server.port();
            final String host = "127.0.0.1:" + port;
            assertRefusedToReader(port, host, CREATE, reader);
            assertThat(cdb.run(VIEWS).rowCount()).isZero();
            assertThat(CdbServerAccessTest.Raw.exec(port, host, CREATE, owner).status()).isEqualTo(200);
            for (final String sql : List.of("SELECT * FROM v", "EXPLAIN SELECT * FROM v", EXPLAIN_CREATE, VIEWS, INPUTS,
                    STATS)) {
                assertThat(CdbServerAccessTest.Raw.exec(port, host, sql, reader).status()).as(sql).isEqualTo(200);
            }
            assertThat(CdbServerAccessTest.Raw.exec(port, host, "SELECT n FROM v", reader).body())
                    .contains("[[3],[4]]");
            for (final String sql : List.of("REFRESH MATERIALIZED VIEW v",
                    "ALTER MATERIALIZED VIEW v SET REFRESH ON COMMIT", "DROP MATERIALIZED VIEW v")) {
                assertRefusedToReader(port, host, sql, reader);
            }
        }
        assertOnlyViewIsV();
    }

    private static HttpResponse<String> answer(
            final Http http,
            final CdbServer server,
            final String path,
            final String sql
    ) throws Exception {
        return "/exec".equals(path) ? http.exec(server.port(), sql, "")
                : http.post(server.port(), path, "{\"sql\":\"" + sql + "\"}");
    }

    private static List<List<Object>> arrow(final HttpClient client, final CdbServer server, final String sql)
            throws Exception {
        final HttpResponse<byte[]> answer = get(client, server, sql);
        assertThat(answer.statusCode()).as(sql).isEqualTo(200);
        return ArrowReader.read(answer.body()).rows();
    }

    private void assertOnlyViewIsV() {
        assertThat(texts(VIEWS)).containsExactly("v");
        assertThat(cdb.run("SELECT sum(n) FROM v").getLong(0, 0)).isEqualTo(cdb.run("SELECT sum(n) FROM t")
                .getLong(0, 0));
    }

    private static void assertRefusedToReader(
            final int port,
            final String host,
            final String sql,
            final Map<String, String> reader
    ) throws IOException {
        final CdbServerAccessTest.Answer refused = CdbServerAccessTest.Raw.exec(port, host, sql, reader);
        assertThat(refused.status()).as(sql).isEqualTo(403);
        assertThat(refused.body()).as(sql)
                .contains("refuse a statement that changes the store with the read-only secret");
    }

    private static Map<String, String> bearer(final Path file) throws IOException {
        return Map.of("Authorization", "Bearer " + Files.readString(file, StandardCharsets.US_ASCII).strip());
    }

    private static Connection connect(final PgServer server, final String mode) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?connectTimeout=5&socketTimeout=30" + mode, "admin", "quest");
    }

    private static HttpResponse<byte[]> get(final HttpClient client, final CdbServer server, final String sql)
            throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/arrow?query="
                        + URLEncoder.encode(sql, StandardCharsets.UTF_8))).timeout(Duration.ofMillis(TIMEOUT_MILLIS))
                .build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    // one message: its type, its length and what it holds
    private static void message(final DataOutputStream out, final char type, final byte[] body) throws IOException {
        out.writeByte(type);
        out.writeInt(body.length + Integer.BYTES);
        out.write(body);
    }

    private static String ok(final Http http, final CdbServer server, final String path, final String sql)
            throws Exception {
        final HttpResponse<String> answer = answer(http, server, path, sql);
        assertThat(answer.statusCode()).as("%s: %s", sql, answer.body()).isEqualTo(200);
        return answer.body();
    }

    // everything the server says up to the next ReadyForQuery, as text
    private static String read(final DataInputStream in) throws IOException {
        final StringBuilder text = new StringBuilder();
        int type;
        do {
            type = in.readUnsignedByte();
            text.append((char) type).append(' ')
                    .append(new String(in.readNBytes(in.readInt() - Integer.BYTES), StandardCharsets.UTF_8))
                    .append('\n');
        } while (type != 'Z');
        return text.toString();
    }

    private static List<String> rows(final Statement statement, final String sql) throws SQLException {
        try (final ResultSet result = statement.executeQuery(sql)) {
            return rows(result);
        }
    }

    // each row's values as text, with a bar between them
    private static List<String> rows(final ResultSet result) throws SQLException {
        final List<String> rows = new ArrayList<>();
        while (result.next()) {
            final List<String> values = new ArrayList<>();
            for (int column = 1; column <= result.getMetaData().getColumnCount(); column++) {
                values.add(result.getString(column));
            }
            rows.add(String.join("|", values));
        }
        return rows;
    }

    private static byte[] terminated(final String text) {
        return (text + (char) 0).getBytes(StandardCharsets.UTF_8);
    }

    // the first column of the store's own answer to sql
    private List<String> texts(final String sql) {
        final CdbResult result = cdb.run(sql);
        return IntStream.range(0, result.rowCount()).mapToObj(row -> result.getText(row, 0)).toList();
    }

    // the server's answer to Parse, Bind, Execute and Sync of sql with one parameter, declared a BIGINT
    private static String undescribed(final int port, final String sql, final String value) throws IOException {
        try (final Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(TIMEOUT_MILLIS);
            final DataInputStream in = new DataInputStream(socket.getInputStream());
            final ByteArrayOutputStream sent = new ByteArrayOutputStream();
            final DataOutputStream out = new DataOutputStream(sent);
            final byte[] user = terminated("user" + (char) 0 + "admin" + (char) 0);
            out.writeInt(2 * Integer.BYTES + user.length);
            // protocol 3.0
            out.writeInt(3 << Short.SIZE);
            out.write(user);
            socket.getOutputStream().write(sent.toByteArray());
            read(in);

            sent.reset();
            final ByteArrayOutputStream body = new ByteArrayOutputStream();
            final DataOutputStream fields = new DataOutputStream(body);
            fields.write(terminated(""));
            fields.write(terminated(sql));
            fields.writeShort(1);
            // the type of a BIGINT
            fields.writeInt(20);
            message(out, 'P', body.toByteArray());
            body.reset();
            fields.write(terminated(""));
            fields.write(terminated(""));
            fields.writeShort(0);
            fields.writeShort(1);
            fields.writeInt(value.length());
            fields.writeBytes(value);
            fields.writeShort(0);
            message(out, 'B', body.toByteArray());
            body.reset();
            fields.write(terminated(""));
            fields.writeInt(0);
            message(out, 'E', body.toByteArray());
            message(out, 'S', new byte[0]);
            socket.getOutputStream().write(sent.toByteArray());
            return read(in);
        }
    }
}
