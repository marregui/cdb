package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.GeneratedSamples;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Generated columns through every door that writes: each fills them, and each refuses a value for one by name.
class GeneratedColumnWireTest {

    private static final InetSocketAddress BIND = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    private static final long SEED = Long.getLong("cdb.generated.seed", System.nanoTime());
    // The limit only bounds a hung local HTTP connection.
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String BY_DAY = "TIMESTAMP(ts) PARTITION BY DAY";

    @TempDir
    private Path root;

    /// The same random documents written by a statement with parameters over HTTP and over the PostgreSQL wire, line
    /// protocol, JSON lines, JSON lines kept whole in one column and the embedded appender: in every row each generated
    /// column is the cast of its lookup, and the doors agree.
    @Test
    void everyDoorFills() throws Exception {
        final String context = "-Dcdb.generated.seed=" + SEED;
        System.out.println("GeneratedColumnWireTest seed: " + context);
        final List<String> documents = GeneratedSamples.documents(new Random(SEED), 200);
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final PgServer pg = PgServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient();
             final Connection connection = connect(pg)) {
            final List<String> tables = List.of("by_query", "by_pg", "by_write", "by_ingest", "by_body", "by_embedded");
            for (final String table : tables) {
                GeneratedSamples.create(cdb, table, BY_DAY);
            }
            final StringBuilder lines = new StringBuilder();
            final StringBuilder members = new StringBuilder();
            final StringBuilder bodies = new StringBuilder();
            try (final CdbAppender appender = cdb.appender();
                 final PreparedStatement insert = connection.prepareStatement(
                         "INSERT INTO by_pg (ts, n, doc) VALUES (?, ?, ?)")) {
                for (int i = 0; i < documents.size(); i++) {
                    final String document = documents.get(i);
                    assertStatus(200, post(client, server, "/query", "{\"sql\":\"INSERT INTO by_query (ts, n, doc)"
                            + " VALUES ($1,$2,$3)\",\"params\":[" + i + ',' + i + ',' + document + "]}"));
                    insert.setLong(1, i);
                    insert.setLong(2, i);
                    insert.setString(3, document);
                    assertThat(insert.executeUpdate()).isOne();
                    lines.append("by_write n=").append(i).append("i,doc=\"")
                            .append(document.replace("\\", "\\\\").replace("\"", "\\\"")).append("\" ")
                            .append(i * 1_000L).append('\n');
                    members.append("{\"ts\":").append(i).append(",\"n\":").append(i).append(",\"doc\":")
                            .append(document).append("}\n");
                    // a line that names a member twice is refused, and a lookup reads the first of the two
                    final String once = document.contains("\"v\": ") ? document.replace("\"v\":7,", "") : document;
                    bodies.append("{\"ts\":").append(i).append(',').append(once.substring(1)).append('\n');
                    appender.table("by_embedded").longColumn("n", i).stringColumn("doc", document).at(i);
                }
            }
            assertStatus(204, post(client, server, "/write", lines.toString()));
            assertStatus(204, post(client, server, "/ingest/by_ingest", members.toString()));
            assertStatus(204, post(client, server, "/ingest/by_body?doc=doc", bodies.toString()));
            for (final String table : tables) {
                assertThat(cdb.run("SELECT ts FROM " + table).rowCount()).as(table).isEqualTo(documents.size());
                GeneratedSamples.assertFilled(cdb, table, "doc", context);
                for (final GeneratedSamples.Column column : GeneratedSamples.COLUMNS) {
                    assertThat(GeneratedSamples.values(cdb.run("SELECT " + column.name() + " FROM " + table)))
                            .as("%s %s [%s]", table, column.name(), context).isEqualTo(GeneratedSamples.values(
                                    cdb.run("SELECT " + column.name() + " FROM by_embedded")));
                }
            }
        }
    }

    /// A value for a generated column is refused by its name through every door, and writes nothing; a JSON lines
    /// member that is null gives no value, so its row is taken.
    @Test
    void everyDoorRefusesAValue() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final PgServer pg = PgServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient();
             final Connection connection = connect(pg)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, doc JSON, device SYMBOL GENERATED ALWAYS AS (doc ->> 'device') "
                    + "STORED, v LONG GENERATED ALWAYS AS (doc ->> 'v') STORED) " + BY_DAY);
            for (final HttpResponse<String> refused : List.of(
                    post(client, server, "/write", "t,device=a doc=\"{}\" 1000"),
                    post(client, server, "/write", "t device=\"a\",doc=\"{}\" 1000"),
                    post(client, server, "/ingest/t", "{\"ts\":1,\"doc\":{},\"device\":\"a\"}"),
                    post(client, server, "/query", "INSERT INTO t (ts, device) VALUES (1, 'a')"),
                    post(client, server, "/query", "UPDATE t SET device = 'a'"))) {
                assertStatus(400, refused);
                assertThat(refused.body()).contains("generated column [table=t, column=device]");
            }
            for (final HttpResponse<String> refused : List.of(
                    post(client, server, "/write", "t v=1i 1000"),
                    post(client, server, "/ingest/t", "{\"ts\":1,\"v\":1}"))) {
                assertStatus(400, refused);
                assertThat(refused.body()).contains("generated column [table=t, column=v]");
            }
            for (final String sql : List.of("INSERT INTO t (ts, device) VALUES (1, ?)", "UPDATE t SET device = ?")) {
                assertThatThrownBy(() -> {
                    try (final PreparedStatement statement = connection.prepareStatement(sql)) {
                        statement.setString(1, "a");
                        statement.executeUpdate();
                    }
                }).as(sql).isInstanceOf(SQLException.class)
                        .hasMessageContaining("generated column [table=t, column=device]");
            }
            try (final CdbAppender appender = cdb.appender()) {
                for (final Runnable field : List.<Runnable>of(() -> appender.symbol("device", "a"),
                        () -> appender.stringColumn("device", "a"))) {
                    assertThatThrownBy(() -> {
                        appender.table("t");
                        field.run();
                        appender.at(1L);
                        appender.flush();
                    }).isInstanceOf(CdbException.class)
                            .hasMessageContaining("refuse field of a generated column [table=t, column=device]");
                    appender.discard();
                }
            }
            assertThat(cdb.run("SELECT * FROM t").rowCount()).isZero();
            final String line = "{\"ts\":1,\"doc\":{\"device\":\"b\"},\"device\":null}";
            assertStatus(204, post(client, server, "/ingest/t", line));
            assertThat(cdb.run("SELECT device FROM t").getText(0, 0)).isEqualTo("b");
        }
    }

    private static Connection connect(final PgServer server) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?connectTimeout=5&socketTimeout=30", "admin", "quest");
    }

    private static HttpResponse<String> post(
            final HttpClient client,
            final CdbServer server,
            final String path,
            final String body
    ) throws Exception {
        final HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(TIMEOUT).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertStatus(final int status, final HttpResponse<String> response) {
        assertThat(response.statusCode()).as("%s", response.body()).isEqualTo(status);
    }
}
