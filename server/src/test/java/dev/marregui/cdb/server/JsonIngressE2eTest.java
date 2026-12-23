package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.util.PSQLException;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonPath;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/// Real HTTP and pgwire listeners share schema validation and preserve the original document text.
class JsonIngressE2eTest {

    private static final long FIRST_MICROS = 1_780_307_200_000_000L;
    private static final String VALID = "{ \"rpm\": 2.00, \"note\": \"a\\\"; -- $1\" }";
    private static final String INVALID = "{ \"rpm\": -1, \"note\": \"a\\\"; -- $1\" }";

    /// One accepted and one rejected document per transport, with identical path errors and exact stored text.
    @Test
    void everyTransportWritesTheSameTextAndReturnsTheSameViolation(@TempDir final Path root) throws Exception {
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback);
             final PgServer pg = PgServer.start(cdb, loopback);
             final Http http = new Http()) {
            final HttpResponse<String> created = http.exec(server.port(), """
                    CREATE TABLE reading (
                        ts TIMESTAMP DESIGNATED PARTITION BY DAY,
                        doc JSON SCHEMA ({"type":"object","required":["rpm"],
                            "properties":{"rpm":{"type":"number","minimum":0}}})
                    )
                    """, "");
            assertThat(created.statusCode()).isEqualTo(200);
            assertThat(http.exec(server.port(), insert(FIRST_MICROS, VALID), "").statusCode()).isEqualTo(200);
            final HttpResponse<String> httpRefused = http.exec(server.port(), insert(FIRST_MICROS, INVALID), "");
            assertThat(httpRefused.statusCode()).isEqualTo(400);
            final String violation = textField(httpRefused.body(), "error");
            assertThat(violation).contains("$/rpm", "fails minimum");

            assertThat(pgWrite(pg.port(), "simple", FIRST_MICROS + 1L)).isEqualTo(violation);
            assertThat(pgWrite(pg.port(), "extended", FIRST_MICROS + 2L)).isEqualTo(violation);

            final String write = "/write?precision=u&durable=true";
            assertThat(http.post(server.port(), write, line(FIRST_MICROS + 3L, VALID)).statusCode())
                    .isEqualTo(204);
            final HttpResponse<String> ilpRefused = http.post(server.port(), write, line(FIRST_MICROS + 3L, INVALID));
            assertThat(ilpRefused.statusCode()).isEqualTo(400);
            assertThat(textField(ilpRefused.body(), "message")).isEqualTo(violation);

            final CdbResult rows = cdb.run("SELECT ts, doc FROM reading ORDER BY ts");
            assertThat(rows.rowCount()).isEqualTo(4);
            for (int i = 0; i < rows.rowCount(); i++) {
                assertThat(rows.getLong(i, 0)).isEqualTo(FIRST_MICROS + i);
                assertThat(rows.getText(i, 1)).isEqualTo(VALID);
            }
        }
    }

    private static String pgWrite(final int port, final String mode, final long micros) throws SQLException {
        // Loopback requests answer in milliseconds. These deadlines bound a stalled listener.
        final String url = "jdbc:postgresql://127.0.0.1:" + port + "/cdb"
                + "?sslmode=disable&connectTimeout=5&socketTimeout=10&preferQueryMode=" + mode;
        try (final Connection db = DriverManager.getConnection(url, "admin", "");
             final PreparedStatement insert = db.prepareStatement("INSERT INTO reading VALUES (" + micros + ", ?)")) {
            insert.setString(1, VALID);
            assertThat(insert.executeUpdate()).isEqualTo(1);
            insert.setString(1, INVALID);
            final PSQLException failure = catchThrowableOfType(PSQLException.class, insert::executeUpdate);
            assertThat((Throwable) failure).as("schema refusal [mode=%s]", mode).isNotNull();
            assertThat(failure.getServerErrorMessage()).isNotNull();
            return failure.getServerErrorMessage().getMessage();
        }
    }

    private static String insert(final long micros, final String doc) {
        return "INSERT INTO reading VALUES (" + micros + ", '" + doc.replace("'", "''") + "')";
    }

    private static String line(final long micros, final String doc) {
        return "reading doc=\"" + doc.replace("\\", "\\\\").replace("\"", "\\\"") + "\" " + micros;
    }

    private static String textField(final String body, final String name) {
        final Json json = new Json();
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        final long field = json.find(bytes, 0, bytes.length, JsonPath.member(name));
        assertThat(field).as("field %s in %s", name, body).isNotEqualTo(Json.ABSENT);
        final int from = Json.start(field) + 1;
        final int length = json.unescape(bytes, from, Json.end(field) - 1);
        return length == Json.RAW
                ? new String(bytes, from, Json.end(field) - 1 - from, StandardCharsets.UTF_8)
                : new String(json.buffer(), 0, length, StandardCharsets.UTF_8);
    }
}
