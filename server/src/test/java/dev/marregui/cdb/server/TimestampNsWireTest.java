package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.PGResultSetMetaData;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonPath;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// TIMESTAMP_NS through loopback HTTP and pgwire, the appender API and a detached Parquet partition.
class TimestampNsWireTest {

    private static final InetSocketAddress BIND = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    // The limit only bounds a hung local HTTP connection.
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @TempDir
    private Path root;

    /// ILP rejects a designated field colliding with the row time, even on first write.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lineProtocolRejectsTwoDesignatedTimestamps(final boolean nanos) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            final String route = nanos ? "/write?precision=n" : "/write";
            final String suffix = nanos ? "n" : "t";
            final HttpResponse<String> refused = post(client, server, route,
                    "collision timestamp=123456789" + suffix + ",v=1i 86400987654321");
            assertStatus(400, refused);
            assertThat(refused.body()).contains("designated timestamp", "column=timestamp");
            assertThatThrownBy(() -> cdb.run("SELECT * FROM collision")).isInstanceOf(CdbException.class);
            assertStatus(204, post(client, server, route, "collision v=1i 86400987654321"));
            assertStatus(400, post(client, server, route,
                    "collision TIMESTAMP=123456789" + suffix + ",v=2i 86400987654322"));
            assertThat(cdb.run("SELECT v FROM collision").rowCount()).isOne();
        }
    }

    /// With no trailing time, a matching timestamp field supplies the row time.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lineProtocolUsesDesignatedFieldWithoutTrailingTime(final boolean nanos) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            final CdbType type = nanos ? CdbType.TIMESTAMP_NS : CdbType.TIMESTAMP;
            final String route = nanos ? "/write?precision=n" : "/write";
            final String suffix = nanos ? "n" : "t";
            assertStatus(204, post(client, server, route, "fresh v=1i,timestamp=123456789" + suffix));
            final CdbResult fresh = cdb.run("SELECT timestamp, v FROM fresh");
            assertThat(fresh.type(0)).isEqualTo(type);
            assertThat(longs(fresh, 0)).containsExactly(123456789L);
            assertThat(longs(fresh, 1)).containsExactly(1L);
            cdb.run("CREATE TABLE probe (ts " + type + ", v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            assertStatus(204, post(client, server, route, """
                    probe Ts=86400987654321%s,v=2i
                    probe Ts=-1%s,v=3i
                    probe v=4i 1000000000
                    """.formatted(suffix, suffix)));
            final CdbResult existing = cdb.run("SELECT ts, v FROM probe");
            assertThat(longs(existing, 0)).containsExactly(-1L, nanos ? 1000000000L : 1000000L, 86400987654321L);
            assertThat(longs(existing, 1)).containsExactly(3L, 4L, 2L);
        }
    }

    /// A non-timestamp field cannot supply the designation when ILP creates a table.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lineProtocolRefusesNonTimestampDesignationOnCreate(final boolean nanos) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            final String route = nanos ? "/write?precision=n" : "/write";
            assertStatus(400, post(client, server, route, "collision timestamp=123i,v=1i"));
            assertThatThrownBy(() -> cdb.run("SELECT * FROM collision")).isInstanceOf(CdbException.class);
            final CdbType type = nanos ? CdbType.TIMESTAMP_NS : CdbType.TIMESTAMP;
            cdb.run("CREATE TABLE probe (ts " + type + ") TIMESTAMP(ts) PARTITION BY DAY");
            assertStatus(400, post(client, server, route, "probe ts=123i"));
            assertThat(cdb.run("SELECT ts FROM probe").rowCount()).isZero();
        }
    }

    /// The embedded appender also refuses a second row time on an existing table with a custom designation.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void appenderRejectsTwoDesignatedTimestamps(final boolean nanos) {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbType type = nanos ? CdbType.TIMESTAMP_NS : CdbType.TIMESTAMP;
            cdb.run("CREATE TABLE probe (ts " + type + ") TIMESTAMP(ts) PARTITION BY DAY");
            try (final CdbAppender appender = cdb.appender()) {
                assertThatThrownBy(() -> {
                    if (nanos) {
                        appender.table("probe").timestampNanosColumn("ts", 1).atNanos(2);
                    } else {
                        appender.table("probe").timestampColumn("ts", 1).at(2);
                    }
                }).isInstanceOf(CdbException.class).hasMessageContaining("designated timestamp");
            }
            assertThat(cdb.run("SELECT * FROM probe").rowCount()).isZero();
        }
    }

    /// A refused embedded row keeps earlier rows and columns, including after a reopen.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusedAppenderRowKeepsSchema(final boolean nanos) {
        final CdbType type = nanos ? CdbType.TIMESTAMP_NS : CdbType.TIMESTAMP;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE probe (ts " + type + ", doc JSON) TIMESTAMP(ts) PARTITION BY DAY");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("probe").longColumn("kept", 7).at(0);
                appender.flush();
                appender.table("probe").longColumn("same_batch", 8).at(1);
                assertThatThrownBy(() -> appender.table("probe").symbol("new_col", "unused")
                        .stringColumn("doc", "[").at(2)).isInstanceOf(CdbException.class);
            }
            assertSchema(cdb, "ts", "doc", "kept", "same_batch");
            assertThat(longs(cdb.run("SELECT same_batch FROM probe"), 0)).containsExactly(null, 8L);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertSchema(cdb, "ts", "doc", "kept", "same_batch");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("probe").longColumn("new_col", 9).at(3);
            }
            assertSchema(cdb, "ts", "doc", "kept", "same_batch", "new_col");
            assertThat(longs(cdb.run("SELECT new_col FROM probe"), 0)).containsExactly(null, null, 9L);
        }
    }

    /// A refused HTTP row leaves the schema intact and its field can create a column on a later write.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusedHttpRowKeepsSchema(final boolean nanos) throws Exception {
        final CdbType type = nanos ? CdbType.TIMESTAMP_NS : CdbType.TIMESTAMP;
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            cdb.run("CREATE TABLE probe (ts " + type + ", value LONG) TIMESTAMP(ts) PARTITION BY DAY");
            assertStatus(204, post(client, server, "/write", "probe value=7i 1000"));
            assertSchema(cdb, "ts", "value");
            assertStatus(400, post(client, server, "/write", "probe new_col=8i,value=\"bad\" 2000"));
            assertSchema(cdb, "ts", "value");
            assertThat(longs(cdb.run("SELECT value FROM probe"), 0)).containsExactly(7L);
        }
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            assertSchema(cdb, "ts", "value");
            assertStatus(204, post(client, server, "/write", "probe new_col=9i 3000"));
            assertSchema(cdb, "ts", "value", "new_col");
            assertThat(longs(cdb.run("SELECT new_col FROM probe"), 0)).containsExactly(null, 9L);
        }
    }

    /// Explicit nanosecond precision designates each new table in the body and keeps nine digits over HTTP.
    @Test
    void lineProtocolUsesExplicitPrecisionToDesignateNewTables() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            assertStatus(204, post(client, server, "/write?precision=n", """
                    first v=1i 123456789
                    second v=2i 123456790
                    """));
            assertStatus(204, post(client, server, "/write", "implicit v=3i 123456789"));
            assertStatus(204, post(client, server, "/write?precision=u", "micros v=4i 123456"));
            assertStatus(204, post(client, server, "/write?precision=n", "micros v=5i 123457789"));
            for (final String table : List.of("first", "second", "implicit", "micros")) {
                final String expected = table.equals("first") || table.equals("second") ? "TIMESTAMP_NS" : "TIMESTAMP";
                final CdbResult columns = cdb.run("SELECT type FROM table_columns('" + table
                        + "') WHERE \"column\" = 'timestamp'");
                assertThat(columns.rowCount()).isOne();
                assertThat(columns.getText(0, 0)).as("%s", table).isEqualTo(expected);
            }
            final HttpResponse<String> exact = post(client, server, "/query", "SELECT timestamp FROM first");
            assertStatus(200, exact);
            assertThat(member(exact, "$.dataset[0][0]")).isEqualTo("\"1970-01-01T00:00:00.123456789Z\"");
            assertThat(longs(cdb.run("SELECT timestamp FROM micros"), 0)).containsExactly(123456L, 123457L);
        }
    }

    /// All ILP precisions and both suffixes reach a nanosecond table. Autocreate defaults to microseconds.
    @Test
    void lineProtocolKeepsRawNanoseconds() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            assertStatus(204, post(client, server, "/write?precision=n", "new_ns sensor=-1n,legacy=1t -1"));
            cdb.run("ALTER TABLE new_ns ADD COLUMN extra TIMESTAMP_NS");
            assertStatus(204, post(client, server, "/write?precision=n",
                    "new_ns sensor=123456789n,extra=7t 123456789"));
            assertStatus(204, post(client, server, "/write?precision=u", "new_ns sensor=-7n 123457"));
            assertStatus(204, post(client, server, "/write?precision=ms", "new_ns sensor=3n 124"));
            assertStatus(204, post(client, server, "/write?precision=s", "new_ns sensor=4n 1"));
            assertStatus(204, post(client, server, "/write", "legacy sensor=1005n 1005"));
            assertStatus(204, post(client, server, "/write?precision=n", "legacy sensor=1006n 2006"));
            assertStatus(400, post(client, server, "/write?precision=s", "new_ns sensor=5n 10000000000"));
            final CdbResult rows = cdb.run("SELECT timestamp, sensor, legacy, extra FROM new_ns");
            assertThat(rows.type(0)).isEqualTo(CdbType.TIMESTAMP_NS);
            assertThat(rows.type(1)).isEqualTo(CdbType.TIMESTAMP_NS);
            assertThat(rows.type(2)).isEqualTo(CdbType.TIMESTAMP);
            assertThat(longs(rows, 0)).containsExactly(-1L, 123456789L, 123457000L, 124000000L, 1000000000L);
            assertThat(longs(rows, 1)).containsExactly(-1L, 123456789L, -7L, 3L, 4L);
            assertThat(rows.getLong(0, 2)).isOne();
            assertThat(rows.getLong(1, 3)).isEqualTo(7000);
            final CdbResult legacy = cdb.run("SELECT timestamp, sensor FROM legacy");
            assertThat(legacy.type(0)).isEqualTo(CdbType.TIMESTAMP);
            assertThat(legacy.type(1)).isEqualTo(CdbType.TIMESTAMP_NS);
            assertThat(longs(legacy, 0)).containsExactly(1L, 2L);
        }
    }

    /// Invalid options and out-of-range row times are refused, with no partial batch commit.
    @Test
    void lineProtocolRefusesInvalidNanosecondBatches() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            assertStatus(204, post(client, server, "/write?precision=n", "ticks field=1n 1"));
            assertStatus(400, post(client, server, "/write?precision=wat", "ticks field=2n 2"));
            assertStatus(400, post(client, server, "/write?precision=ms", """
                    ticks field=2n 2
                    ticks field=3n -9223372036855
                    """));
            final CdbResult rows = cdb.run("SELECT timestamp, field FROM ticks");
            assertThat(longs(rows, 0)).containsExactly(1L);
            assertThat(longs(rows, 1)).containsExactly(1L);
            assertStatus(204, post(client, server, "/write", "legacy field=5t 1000"));
            assertStatus(204, post(client, server, "/write", "legacy field=-1n 2000"));
            final CdbResult legacy = cdb.run("SELECT field FROM legacy");
            assertThat(legacy.type(0)).isEqualTo(CdbType.TIMESTAMP);
            assertThat(longs(legacy, 0)).containsExactly(5L, -1L);
        }
    }

    /// The embedded writer creates a nanosecond table, and the interface defaults floor for legacy writers.
    @Test
    void appenderCreatesNanosecondTableAndKeepsLegacyDefaults() {
        try (final Cdb cdb = Cdb.open(root)) {
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("fresh").timestampNanosColumn("event", -1).atNanos(-1001);
            }
            final CdbResult rows = cdb.run("SELECT timestamp, event FROM fresh");
            assertThat(rows.type(0)).isEqualTo(CdbType.TIMESTAMP_NS);
            assertThat(rows.type(1)).isEqualTo(CdbType.TIMESTAMP_NS);
            assertThat(longs(rows, 0)).containsExactly(-1001L);
            assertThat(longs(rows, 1)).containsExactly(-1L);
        }
        try (final LegacyAppender legacy = new LegacyAppender()) {
            legacy.timestampNanosColumn("event", -1).atNanos(-1001);
            assertThat(legacy.column).isEqualTo("event");
            assertThat(legacy.fieldMicros).isEqualTo(-1);
            assertThat(legacy.rowMicros).isEqualTo(-2);
        }
    }

    /// Embedded writes and both JSON input routes retain every digit in designated and ordinary columns.
    @Test
    void appenderAndJsonKeepNineDigits() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            cdb.run("CREATE TABLE probe (ts TIMESTAMP_NS, event TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("probe").timestampNanosColumn("event", -1).atNanos(-1);
                appender.table("probe").timestampColumn("event", 7).at(1);
            }
            assertStatus(204, post(client, server, "/ingest/probe", """
                    {"ts":"1970-01-01T00:00:00.123456789Z","event":"1969-12-31T23:59:59.999999999Z"}
                    {"ts":123456790,"event":123456791}
                    """));
            assertStatus(200, post(client, server, "/query", """
                    {"sql":"INSERT INTO probe VALUES ($1,$2)","params":["1970-01-01T00:00:00.123456792Z",123456793]}
                    """));
            final CdbResult rows = cdb.run("SELECT ts, event FROM probe");
            assertThat(longs(rows, 0)).containsExactly(-1L, 1000L, 123456789L, 123456790L, 123456792L);
            assertThat(longs(rows, 1)).containsExactly(-1L, 7000L, -1L, 123456791L, 123456793L);
            final HttpResponse<String> answer = post(client, server, "/query", "SELECT ts, event FROM probe");
            assertStatus(200, answer);
            assertThat(member(answer, "$.columns[0].name")).isEqualTo("\"ts\"");
            assertThat(member(answer, "$.columns[0].type")).isEqualTo("\"TIMESTAMP_NS\"");
            assertThat(member(answer, "$.columns[1].type")).isEqualTo("\"TIMESTAMP_NS\"");
            assertThat(member(answer, "$.timestamp")).isEqualTo("0");
            assertThat(member(answer, "$.dataset[0][0]")).isEqualTo("\"1969-12-31T23:59:59.999999999Z\"");
            assertThat(member(answer, "$.dataset[0][1]")).isEqualTo("\"1969-12-31T23:59:59.999999999Z\"");
            assertThat(member(answer, "$.dataset[2][0]")).isEqualTo("\"1970-01-01T00:00:00.123456789Z\"");
            assertThat(member(answer, "$.dataset[4][1]")).isEqualTo("\"1970-01-01T00:00:00.123456793Z\"");
            final CdbResult columns = cdb.run("SELECT type FROM table_columns('probe')");
            assertThat(columns.getText(0, 0)).isEqualTo("TIMESTAMP_NS");
            assertThat(columns.getText(1, 0)).isEqualTo("TIMESTAMP_NS");
            assertStatus(400, post(client, server, "/ingest/probe", """
                    {"ts":123456794,"event":1}
                    {"ts":"1970-01-01T00:00:00.1234567890Z","event":2}
                    """));
            assertStatus(400, post(client, server, "/query",
                    "SELECT '1970-01-01T00:00:00.1234567890Z'::TIMESTAMP_NS"));
            assertThat(longs(cdb.run("SELECT ts FROM probe"), 0)).containsExactlyElementsOf(longs(rows, 0));
        }
    }

    /// pgwire describes the column as timestamp, sends nine digits in text, and binds timestamps in microseconds.
    @Test
    void postgresTextAndBoundTimestampRoundTrip() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, BIND)) {
            cdb.run("CREATE TABLE probe (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO probe VALUES (-1), (123456789)");
            final String url = "jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?connectTimeout=5&socketTimeout=30";
            try (final Connection text = DriverManager.getConnection(url + "&preferQueryMode=simple", "admin", "quest");
                 final Statement query = text.createStatement();
                 final ResultSet rows = query.executeQuery("SELECT ts FROM probe")) {
                assertThat(rows.getMetaData().getColumnTypeName(1)).isEqualTo("timestamp");
                assertThat(rows.getMetaData().unwrap(PGResultSetMetaData.class).getFormat(1)).isZero();
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("1969-12-31 23:59:59.999999999");
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("1970-01-01 00:00:00.123456789");
                assertThat(rows.next()).isFalse();
            }
            try (final Connection binary = DriverManager.getConnection(
                         url + "&prepareThreshold=-1&binaryTransferEnable=1114", "admin", "quest");
                 final PreparedStatement query = binary.prepareStatement("SELECT ts FROM probe");
                 final ResultSet rows = query.executeQuery();
                 final PreparedStatement insert = binary.prepareStatement("INSERT INTO probe VALUES (?)")) {
                assertThat(rows.getMetaData().unwrap(PGResultSetMetaData.class).getFormat(1)).isOne();
                assertThat(rows.next()).isTrue();
                assertThat(rows.getObject(1, LocalDateTime.class)).isEqualTo(
                        LocalDateTime.parse("1969-12-31T23:59:59.999999"));
                assertThat(rows.next()).isTrue();
                assertThat(rows.getObject(1, LocalDateTime.class)).isEqualTo(
                        LocalDateTime.parse("1970-01-01T00:00:00.123456"));
                insert.setObject(1, LocalDateTime.parse("1970-01-01T00:00:00.654321"));
                assertThat(insert.executeUpdate()).isEqualTo(1);
            }
            assertThat(longs(cdb.run("SELECT ts FROM probe"), 0)).containsExactly(-1L, 123456789L, 654321000L);
        }
    }

    /// An extended-protocol timestamp parameter compares at the closest nanosecond endpoint.
    @Test
    void postgresComparesBoundTimestampAtTheEndpoints() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, BIND)) {
            cdb.run("CREATE TABLE probe (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO probe VALUES (-9223372036854775807), (9223372036854775807)");
            final String url = "jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?connectTimeout=5&socketTimeout=30";
            try (final Connection connection = DriverManager.getConnection(
                         url + "&prepareThreshold=-1&binaryTransferEnable=1114", "admin", "quest");
                 final PreparedStatement query = connection.prepareStatement(
                         "SELECT ts::LONG FROM probe WHERE ts = ?")) {
                query.setObject(1, LocalDateTime.parse("2262-04-12T00:00:00"));
                try (final ResultSet rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(Long.MAX_VALUE);
                    assertThat(rows.next()).isFalse();
                }
                query.setObject(1, LocalDateTime.parse("1677-09-20T00:00:00"));
                try (final ResultSet rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(Long.MIN_VALUE + 1);
                    assertThat(rows.next()).isFalse();
                }
            }
        }
    }

    /// An untyped text parameter keeps nine digits as TIMESTAMP_NS and still reads six as TIMESTAMP.
    @Test
    void postgresUntypedTextParameterKeepsNanoseconds() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, BIND)) {
            cdb.run("CREATE TABLE probe (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO probe VALUES (123456788), (123456789), (123456790)");
            final String url = "jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?stringtype=unspecified&connectTimeout=5&socketTimeout=30";
            try (final Connection connection = DriverManager.getConnection(url, "admin", "quest");
                 final PreparedStatement nanos = connection.prepareStatement("SELECT (?)::TIMESTAMP_NS::VARCHAR");
                 final PreparedStatement micros = connection.prepareStatement("SELECT (?)::TIMESTAMP::VARCHAR");
                 final PreparedStatement match = connection.prepareStatement(
                         "SELECT ts::LONG FROM probe WHERE ts = ?")) {
                nanos.setString(1, "2026-06-01T06:00:00.123456789Z");
                micros.setString(1, "2026-06-01T06:00:00.123456789Z");
                match.setString(1, "1970-01-01 00:00:00.123456789");
                assertThat(single(nanos)).isEqualTo("2026-06-01T06:00:00.123456789Z");
                assertThat(single(micros)).isEqualTo("2026-06-01T06:00:00.123456Z");
                assertThat(single(match)).isEqualTo("123456789");
            }
        }
    }

    /// An untyped parameter sent with nine digits keeps them when they end in zeros, and past the nanosecond range it
    /// is refused as the same SQL literal is.
    @Test
    void postgresUntypedTextParameterKeepsTheDigitsItWasSent() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, BIND)) {
            cdb.run("CREATE TABLE probe (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO probe VALUES (123456000), (123456001), (123456999)");
            final String url = "jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?stringtype=unspecified&connectTimeout=5&socketTimeout=30";
            try (final Connection connection = DriverManager.getConnection(url, "admin", "quest");
                 final PreparedStatement match = connection.prepareStatement(
                         "SELECT ts::LONG FROM probe WHERE ts IN (?)");
                 final PreparedStatement edge = connection.prepareStatement("SELECT (?)::TIMESTAMP_NS::VARCHAR")) {
                match.setString(1, "1970-01-01 00:00:00.123456000");
                edge.setString(1, "2262-04-11T23:47:16.854775808Z");
                assertThat(single(match)).isEqualTo("123456000");
                assertThatThrownBy(() -> single(edge)).isInstanceOf(SQLException.class);
            }
        }
    }

    /// Detach, backup, reopen and attach preserve a partition and its raw nanosecond fields.
    @Test
    void parquetSurvivesDetachBackupAndAttach() {
        final Path backup = root.resolve("backup");
        try (final Cdb cdb = Cdb.open(root.resolve("live"))) {
            cdb.run("CREATE TABLE probe (ts TIMESTAMP_NS, event TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO probe VALUES (-1001, 17), (-1000, NULL), (-999, 19), (0, 20)");
            assertThat(cdb.run("ALTER TABLE probe DETACH PARTITION LIST '1969-12-31' TO PARQUET").updateCount())
                    .isOne();
            assertThat(longs(cdb.run("SELECT ts FROM probe"), 0)).containsExactly(0L);
            cdb.run("BACKUP TO '" + backup + "'");
        }
        try (final Cdb cdb = Cdb.open(backup)) {
            assertThat(cdb.run("ALTER TABLE probe ATTACH PARTITION LIST '1969-12-31'").updateCount()).isOne();
            final CdbResult rows = cdb.run("SELECT ts, event FROM probe");
            assertThat(longs(rows, 0)).containsExactly(-1001L, -1000L, -999L, 0L);
            assertThat(longs(rows, 1)).containsExactly(17L, null, 19L, 20L);
        }
    }

    private static void assertSchema(final Cdb cdb, final String... expected) {
        final CdbResult columns = cdb.run("SELECT \"column\" FROM table_columns('probe')");
        final List<String> names = new ArrayList<>();
        for (int row = 0; row < columns.rowCount(); row++) {
            names.add(columns.getText(row, 0));
        }
        assertThat(names).containsExactly(expected);
    }

    /// The text of the only row and column `query` answers.
    private static String single(final PreparedStatement query) throws Exception {
        try (final ResultSet rows = query.executeQuery()) {
            assertThat(rows.next()).isTrue();
            final String value = rows.getString(1);
            assertThat(rows.next()).isFalse();
            return value;
        }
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

    /// The JSON text of the value `path` names in the body of `response`, read by the server's own JSON reader.
    private static String member(final HttpResponse<String> response, final String path) {
        final byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
        final long span = new Json().find(body, 0, body.length, JsonPath.parse(path));
        assertThat(span).as("%s in %s", path, response.body()).isNotEqualTo(Json.ABSENT);
        return new String(body, Json.start(span), Json.end(span) - Json.start(span), StandardCharsets.UTF_8);
    }

    private static List<Long> longs(final CdbResult result, final int column) {
        final List<Long> values = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            values.add(result.isNull(row, column) ? null : result.getLong(row, column));
        }
        return values;
    }

    private static final class LegacyAppender implements CdbAppender {

        private String column;
        private long fieldMicros;
        private long rowMicros;

        @Override
        public CdbAppender table(final String table) {
            return this;
        }

        @Override
        public CdbAppender symbol(final String column, final String value) {
            return this;
        }

        @Override
        public CdbAppender stringColumn(final String column, final String value) {
            return this;
        }

        @Override
        public CdbAppender longColumn(final String column, final long value) {
            return this;
        }

        @Override
        public CdbAppender doubleColumn(final String column, final double value) {
            return this;
        }

        @Override
        public CdbAppender booleanColumn(final String column, final boolean value) {
            return this;
        }

        @Override
        public CdbAppender timestampColumn(final String column, final long micros) {
            this.column = column;
            fieldMicros = micros;
            return this;
        }

        @Override
        public void at(final long micros) {
            rowMicros = micros;
        }

        @Override
        public void flush() {
        }

        @Override
        public void discard() {
        }

        @Override
        public boolean awaitDurable(final long timeoutMillis) {
            return true;
        }

        @Override
        public void close() {
        }
    }
}
