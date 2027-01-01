package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Properties;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbServe;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The memory budget as a client of each door meets it: a query too large for it, a query that finds it in use, a small
/// query that runs all the same, and the counts on `/metrics`.
class QueryMemoryServerTest {

    private static final long LIMIT_BYTES = 4L << 20;
    /// Keeps about 3 MiB: within the limit, and past it when another query holds most of it.
    private static final String LARGE = "SELECT count(DISTINCT x) FROM long_sequence(100000)";
    /// Keeps several times the limit.
    private static final String TOO_LARGE = "SELECT count(DISTINCT x) FROM long_sequence(900000)";
    private static final Duration WAIT = Duration.ofSeconds(30);

    @TempDir
    private Path root;
    private long limitBefore;
    private Cdb cdb;
    private CdbServer http;
    private PgServer wire;

    /// A small budget for the process, given back by `stop`, and both servers on free loopback ports.
    @BeforeEach
    void start() {
        limitBefore = QueryMemory.budget().limitBytes();
        QueryMemory.configure(LIMIT_BYTES);
        cdb = Cdb.open(root);
        http = CdbServer.start(cdb, loopback(), null, null);
        wire = PgServer.start(cdb, loopback(), null, null, http);
    }

    @AfterEach
    void stop() {
        wire.close();
        http.close();
        cdb.close();
        QueryMemory.configure(limitBefore);
    }

    /// Over HTTP a query too large is 400, as it fails however often it is sent; one that finds the budget in use is
    /// 503 and runs once the budget is free; a small one runs meanwhile. Each refusal is counted.
    @Test
    void httpTellsTooLargeFromBusy() throws IOException, InterruptedException {
        try (final HttpClient client = HttpClient.newHttpClient()) {
            final HttpResponse<String> tooLarge = query(client, TOO_LARGE);
            assertThat(tooLarge.statusCode()).as(tooLarge.body()).isEqualTo(400);
            assertThat(tooLarge.body()).contains("cannot hold the query's rows in memory [neededBytes=");

            QueryMemory.<Void, Exception>scoped(() -> {
                QueryMemory.current().add(LIMIT_BYTES);
                final HttpResponse<String> busy = query(client, LARGE);
                assertThat(busy.statusCode()).as(busy.body()).isEqualTo(503);
                assertThat(busy.body()).contains("while other queries use it");
                assertThat(busy.headers().firstValue("Cdb-Unavailable")).contains("query-memory");
                assertThat(query(client, "SELECT 1").statusCode()).isEqualTo(200);
                return null;
            });
            assertThat(query(client, LARGE).statusCode()).isEqualTo(200);

            final HttpResponse<String> metrics = client.send(HttpRequest.newBuilder(uri("/metrics")).timeout(WAIT)
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(metrics.body()).contains("cdb_query_memory_limit_bytes " + LIMIT_BYTES + '\n',
                    "cdb_query_memory_refusals_total 2\n", "cdb_query_memory_used_bytes 0\n");
        } catch (final IOException | InterruptedException | RuntimeException e) {
            throw e;
        } catch (final Exception e) {
            throw new AssertionError(e);
        }
    }

    /// Over the PostgreSQL wire the two refusals carry the SQLSTATE a client tells them apart by, in both query modes,
    /// and the session goes on. `/metrics` counts each under its SQLSTATE.
    @Test
    void theWireTellsTooLargeFromBusy() throws IOException, InterruptedException, SQLException {
        for (final String mode : new String[] {"simple", "extended"}) {
            final Properties user = new Properties();
            user.setProperty("user", "cdb");
            user.setProperty("password", "any");
            try (final Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + wire.port()
                    + "/cdb?socketTimeout=30&preferQueryMode=" + mode, user);
                 final Statement statement = connection.createStatement()) {
                assertThatThrownBy(() -> statement.executeQuery(TOO_LARGE)).as(mode)
                        .isInstanceOfSatisfying(SQLException.class, e ->
                                assertThat(e.getSQLState()).isEqualTo("54000"));
                QueryMemory.<Void, SQLException>scoped(() -> {
                    QueryMemory.current().add(LIMIT_BYTES);
                    assertThatThrownBy(() -> statement.executeQuery(LARGE)).as(mode)
                            .isInstanceOfSatisfying(SQLException.class, e ->
                                    assertThat(e.getSQLState()).isEqualTo("53200"));
                    return null;
                });
                try (final ResultSet row = statement.executeQuery(LARGE)) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isEqualTo(100_000L);
                }
            }
        }
        // a statement counts right after its answer: once the sessions have ended every one has
        wire.close();
        try (final HttpClient client = HttpClient.newHttpClient()) {
            assertThat(client.send(HttpRequest.newBuilder(uri("/metrics")).timeout(WAIT).build(),
                    HttpResponse.BodyHandlers.ofString()).body()).contains(
                    "cdb_pg_statements_total{status=\"53200\"} 2\n",
                    "cdb_pg_statements_total{status=\"54000\"} 2\n");
        }
    }

    /// A client that fetches a result in parts, as pgjdbc does with a fetch size and autocommit off, reads all of it;
    /// what is kept for its later fetches counts in the budget until the last is sent, the result is closed, or the
    /// transaction ends. Results that do not fit together are refused, and the end of the transaction frees them.
    @Test
    void theRowsAPortalKeepsAreCounted() throws SQLException {
        final String sql = "SELECT x FROM long_sequence(250000)";
        final Properties user = new Properties();
        user.setProperty("user", "cdb");
        user.setProperty("password", "any");
        final QueryMemory.Budget memory = QueryMemory.budget();
        try (final Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + wire.port()
                + "/cdb?socketTimeout=30", user)) {
            connection.setAutoCommit(false);
            try (final Statement statement = connection.createStatement()) {
                statement.setFetchSize(50_000);
                try (final ResultSet rows = statement.executeQuery(sql)) {
                    long count = 0;
                    long sum = 0;
                    while (rows.next()) {
                        if (count++ == 0) {
                            assertThat(memory.usedBytes()).as("while rows are kept").isPositive();
                        }
                        sum += rows.getLong(1);
                    }
                    assertThat(count).isEqualTo(250_000L);
                    assertThat(sum).isEqualTo(250_000L * 250_001L / 2L);
                    assertThat(memory.usedBytes()).as("all rows sent").isZero();
                }
                try (final ResultSet rows = statement.executeQuery(sql)) {
                    assertThat(rows.next()).isTrue();
                    assertThat(memory.usedBytes()).as("while rows are kept").isPositive();
                    connection.commit();
                    assertThat(memory.usedBytes()).as("transaction ended").isZero();
                }
            }
            assertThatThrownBy(() -> {
                for (int i = 0; i < 4; i++) {
                    final Statement open = connection.createStatement();
                    open.closeOnCompletion();
                    open.setFetchSize(1);
                    open.executeQuery(sql).next();
                }
            }).isInstanceOfSatisfying(SQLException.class, e ->
                    assertThat(e.getSQLState()).isIn("53200", "54000"));
            connection.rollback();
            assertThat(memory.usedBytes()).as("transaction rolled back").isZero();
        }
    }

    /// `--query-memory` takes a size as `--storage-limit` does; without it the options hold 0, the default budget.
    @Test
    void theOptionTakesASize() {
        assertThat(CdbServe.parse(new String[] {"root", "9000"}).queryMemoryBytes()).isZero();
        assertThat(CdbServe.parse(new String[] {"root", "9000", "--query-memory", "2G"}).queryMemoryBytes())
                .isEqualTo(2L << 30);
        assertThatThrownBy(() -> CdbServe.parse(new String[] {"root", "9000", "--query-memory", "0"}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private HttpResponse<String> query(final HttpClient client, final String sql)
            throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(uri("/query")).timeout(WAIT)
                .POST(HttpRequest.BodyPublishers.ofString(sql)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(final String path) {
        return URI.create("http://127.0.0.1:" + http.port() + path);
    }

    private static InetSocketAddress loopback() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    }
}
