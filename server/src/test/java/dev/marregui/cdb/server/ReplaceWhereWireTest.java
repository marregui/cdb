package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `INSERT INTO t REPLACE WHERE` over HTTP and over the PostgreSQL wire: the count answered, the range as parameters of
/// a prepared statement, and a refusal that leaves the table and the connection as they were.
class ReplaceWhereWireTest {

    private static final InetSocketAddress BIND = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    private static final String DAY = "INSERT INTO t REPLACE WHERE ts IN '2026-06-01' ";
    private static final String OUTSIDE = "cannot replace rows by a row outside the range";

    @TempDir
    private Path root;

    private Cdb cdb;

    /// A fresh store: `t` with a row on each of two days, `src` with two rows on the first.
    @BeforeEach
    void seed() {
        cdb = Cdb.open(root);
        for (final String table : List.of("t", "src")) {
            cdb.run("CREATE TABLE " + table + " (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        }
        cdb.run("INSERT INTO t VALUES ('2026-06-01T01:00:00.000000Z', 1), ('2026-06-02T01:00:00.000000Z', 2)");
        cdb.run("INSERT INTO src VALUES ('2026-06-01T05:00:00.000000Z', 10), ('2026-06-01T06:00:00.000000Z', 11)");
    }

    /// Closes the store.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// `/exec` answers the rows inserted, and `/query` takes the range as parameters; a refusal is a 400 that names it.
    @Test
    void overHttp() throws Exception {
        try (final CdbServer server = CdbServer.start(cdb, BIND); final Http http = new Http()) {
            assertThat(http.exec(server.port(), DAY + "SELECT * FROM src", "").body()).contains("\"updated\":2");
            assertThat(values()).containsExactly(10L, 11L, 2L);
            final String bound = "{\"sql\":\"INSERT INTO t REPLACE WHERE ts >= $1 AND ts < $2 SELECT ts, n + 5 FROM src"
                    + " WHERE ts >= $1 AND ts < $2\",\"params\":[\"2026-06-01T06:00:00Z\",\"2026-06-02T00:00:00Z\"]}";
            assertThat(http.post(server.port(), "/query", bound).body()).contains("\"updated\":1");
            assertThat(values()).containsExactly(10L, 16L, 2L);
            final HttpResponse<String> refused = http.exec(server.port(), DAY + "SELECT * FROM t", "");
            assertThat(refused.statusCode()).isEqualTo(400);
            assertThat(refused.body()).contains(OUTSIDE);
            assertThat(values()).containsExactly(10L, 16L, 2L);
        }
    }

    /// pgjdbc runs it as text and prepared, in the extended and the simple query mode: the range bound as timestamps
    /// and as strings, more often than the five runs after which the driver keeps the statement on the server. After a
    /// refusal the connection runs the next statement.
    @Test
    void overThePostgresWire() throws Exception {
        try (final PgServer server = PgServer.start(cdb, BIND)) {
            for (final String mode : List.of("", "&preferQueryMode=simple")) {
                try (final Connection connection = connect(server, mode);
                     final Statement statement = connection.createStatement()) {
                    assertThat(statement.executeUpdate(DAY + "SELECT * FROM src")).isEqualTo(2);
                    assertThat(values()).containsExactly(10L, 11L, 2L);
                    assertThatThrownBy(() -> statement.executeUpdate(DAY + "SELECT * FROM t"))
                            .isInstanceOf(SQLException.class).hasMessageContaining(OUTSIDE);
                    assertThat(values()).containsExactly(10L, 11L, 2L);
                    prepared(connection, "ts >= ? AND ts < ?", false);
                    prepared(connection, "ts BETWEEN ? AND ?", false);
                    prepared(connection, "ts >= ? AND ts < ?", true);
                    prepared(connection, "ts IN ?", true);
                    if (mode.isEmpty()) {
                        // the simple query mode has no describe
                        assertThat(parameters(connection, "ts >= ? AND ts < ?")).isEqualTo(3);
                        assertThat(parameters(connection, "ts IN ?")).isEqualTo(2);
                    }
                }
            }
        }
    }

    /// A condition that is no range is refused when the statement runs, also when it or the query has a parameter, and
    /// so is a bound that is NULL; describing the statement before its parameters are bound is not.
    @Test
    void aConditionThatIsNoRangeIsRefusedWithParameters() throws Exception {
        try (final PgServer server = PgServer.start(cdb, BIND); final Connection connection = connect(server, "")) {
            for (final String condition : List.of("n = 1 AND n < ?", "n = ?", "ts IN '2026-06-01' AND n = ?")) {
                try (final PreparedStatement insert =
                        connection.prepareStatement("INSERT INTO t REPLACE WHERE " + condition
                        + " SELECT ts, n FROM src WHERE n > 99")) {
                    insert.setLong(1, 1L);
                    assertThatThrownBy(insert::executeUpdate).as(condition).isInstanceOf(SQLException.class)
                            .hasMessageContaining("cannot replace rows by this condition");
                }
            }
            try (final PreparedStatement insert = connection.prepareStatement("INSERT INTO t REPLACE WHERE n = 1"
                    + " SELECT ts, n FROM src WHERE n > ?")) {
                insert.setLong(1, 99L);
                assertThatThrownBy(insert::executeUpdate).isInstanceOf(SQLException.class)
                        .hasMessageContaining("cannot replace rows by this condition");
            }
            try (final PreparedStatement insert = connection.prepareStatement("INSERT INTO t REPLACE WHERE ts >= ?"
                    + " SELECT ts, n FROM src WHERE n > 99")) {
                insert.setTimestamp(1, null);
                assertThatThrownBy(insert::executeUpdate).isInstanceOf(SQLException.class)
                        .hasMessageContaining("cannot replace rows by this condition");
            }
            assertThat(values()).containsExactly(1L, 2L);
        }
    }

    // the parameters the server describes of the statement before any is bound
    private static int parameters(final Connection connection, final String range) throws SQLException {
        try (final PreparedStatement insert = connection.prepareStatement("INSERT INTO t REPLACE WHERE " + range
                + " SELECT ts, n + ? FROM src")) {
            return insert.getParameterMetaData().getParameterCount();
        }
    }

    // the statement prepared once and run eight times, each run with a value of its own
    private void prepared(final Connection connection, final String range, final boolean text) throws SQLException {
        final Instant from = Instant.parse("2026-06-01T00:00:00Z");
        final Instant to = Instant.parse("2026-06-01T23:00:00Z");
        final boolean two = range.indexOf('?') != range.lastIndexOf('?');
        try (final PreparedStatement insert = connection.prepareStatement("INSERT INTO t REPLACE WHERE " + range
                + " SELECT ts, n + ? FROM src")) {
            for (int run = 1; run <= 8; run++) {
                if (text) {
                    insert.setString(1, two ? from.toString() : "2026-06-01");
                } else {
                    insert.setTimestamp(1, Timestamp.from(from));
                }
                if (two && text) {
                    insert.setString(2, to.toString());
                } else if (two) {
                    insert.setTimestamp(2, Timestamp.from(to));
                }
                insert.setLong(two ? 3 : 2, 100L * run);
                assertThat(insert.executeUpdate()).as(range).isEqualTo(2);
                assertThat(values()).as(range).containsExactly(10L + 100L * run, 11L + 100L * run, 2L);
            }
        }
    }

    // t's values in the order of its timestamps
    private List<Long> values() {
        final CdbResult rows = cdb.run("SELECT n FROM t ORDER BY ts");
        return IntStream.range(0, rows.rowCount()).mapToObj(row -> rows.getLong(row, 0)).toList();
    }

    private static Connection connect(final PgServer server, final String mode) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?connectTimeout=5&socketTimeout=30" + mode, "admin", "quest");
    }
}
