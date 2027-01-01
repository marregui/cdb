package dev.marregui.cdb;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.server.CdbServer;
import dev.marregui.cdb.server.PgClient;
import dev.marregui.cdb.server.PgServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A failure nobody foresaw inside a statement: each door answers with the code of an internal error, not with that of
/// a statement at fault, and serves the next statement.
class UnexpectedFailureTest {

    /// Loopback answers in milliseconds; ten seconds only bounds a hung server.
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    /// HTTP answers 500, the wire XX000 to a simple and to a prepared statement, whose session goes on.
    @Test
    void eachDoorAnswersAnInternalErrorAndGoesOn(@TempDir final Path root) throws Exception {
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback);
             final PgServer pg = PgServer.start(cdb, loopback);
             final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
             final Connection simple = PgClient.connect(pg.port(), "simple");
             final Connection extended = PgClient.connect(pg.port(), "extended");
             final Statement statement = simple.createStatement();
             final PreparedStatement prepared = extended.prepareStatement("select 1")) {
            cdb.beforeQuery = _ -> {
                throw new IllegalStateException("broken");
            };
            assertThat(status(client, server.port())).isEqualTo(500);
            assertThatThrownBy(() -> statement.executeQuery("select 1")).isInstanceOfSatisfying(SQLException.class,
                    e -> assertThat(e.getSQLState()).isEqualTo("XX000"));
            assertThatThrownBy(prepared::executeQuery).isInstanceOfSatisfying(SQLException.class,
                    e -> assertThat(e.getSQLState()).isEqualTo("XX000"));

            cdb.beforeQuery = _ -> {
            };
            assertThat(status(client, server.port())).isEqualTo(200);
            assertThat(statement.execute("select 1")).isTrue();
            assertThat(prepared.execute()).isTrue();
        }
    }

    private static int status(final HttpClient client, final int port) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/exec?query=select%201"))
                .timeout(TIMEOUT).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }
}
