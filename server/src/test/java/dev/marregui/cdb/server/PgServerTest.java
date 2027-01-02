package dev.marregui.cdb.server;

import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.PGConnection;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.QueryHooks;
import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.server.wire.PgSql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// pgjdbc 42.7.13, the driver Cosa runs, against a cdb under a temporary folder served by [PgServer]: the startup in
/// both query modes, every cdb type read back, prepared statements bound in each form pgjdbc sends, errors, portals
/// paged by the fetch size, transaction status, two connections at once and Cosa's own query shapes.
class PgServerTest {

    private static final Instant T0 = Instant.parse("2026-11-14T10:00:00Z");
    private static final String CREATE = "CREATE TABLE probe (ts TIMESTAMP, host SYMBOL, n LONG, x DOUBLE,"
            + " ok BOOLEAN, note VARCHAR, at TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY";
    // 2e11 rows: minutes of work at the ~1.4 G rows/s measured on an M-series Mac, so only a cancel ends it in time
    private static final String LONG_QUERY = "select max(x) from long_sequence(200000000000)";
    // the cancel tests' bound on any one read of pgjdbc, in seconds: a cancelled statement answers within one, but the
    // wrong-key test's 33 requests may each take up to their one-second deadline before the statement's answer, so a
    // response missing for 120 fails the test instead of hanging it
    private static final String CANCEL_TEST_OPTIONS = "?socketTimeout=120";
    // the raw CancelRequest socket's connect and read bound: the server closes it as soon as it has read the packet
    private static final int CANCEL_SOCKET_TIMEOUT_MILLIS = 10_000;

    @TempDir
    private Path root;

    private Cdb cdb;
    private PgServer server;

    @BeforeEach
    void start() {
        cdb = Cdb.open(root);
        server = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
        cdb.close();
    }

    /// A statement of more columns than cdb plans, and the protocol counts, is refused, and the session goes on.
    @Test
    void aResultOverTheColumnLimitIsRefused() throws SQLException {
        try (final Connection connection = connect("?preferQueryMode=simple");
             final Statement statement = connection.createStatement()) {
            final String columns = "1,".repeat(Short.MAX_VALUE) + '1';
            assertThatThrownBy(() -> statement.executeQuery("select " + columns)).isInstanceOf(SQLException.class)
                    .hasMessageContaining("over the column limit");
            try (final ResultSet rows = statement.executeQuery("select 1")) {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    /// Quotes, statement delimiters and comment markers inside an inline JSON schema belong to the schema.
    @Test
    void simpleQueryTreatsInlineSchemaAsJson() throws SQLException {
        final String sql = "CREATE TABLE probe (payload JSON SCHEMA ({\"description\":\"a\\\"; -- /* π\"}))";
        assertThat(PgSql.split(sql + "; SELECT 1")).containsExactly(sql, "SELECT 1");
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=simple"), credentials());
             final Statement statement = connection.createStatement()) {
            statement.setEscapeProcessing(false);
            assertThat(statement.executeUpdate(sql)).isZero();
        }
        assertThat(cdb.tables()).contains("probe");
    }

    /// The extended-query scanner counts and replaces placeholders outside inline schemas only.
    @Test
    void placeholdersInsideInlineSchemasStayLiteral() {
        final String sql = "CREATE TABLE probe (payload JSON SCHEMA ({\"description\":\"a\\\" $1 ; --\"}))";
        assertThat(PgSql.parameterCount(sql)).isZero();
        assertThat(PgSql.bind(sql, new String[0])).isEqualTo(sql);
        assertThat(PgSql.bind(sql + "; SELECT $1", new String[] {"7"})).isEqualTo(sql + "; SELECT 7");
    }

    /// The server binds arguments next to an inline JSON literal and preserves placeholders inside its strings.
    @Test
    void preparedJsonExpressionsKeepBoundAndLiteralValuesSeparate() throws SQLException {
        final String sql = "select json_array([\"\\u0022; -- $1\"], ?, ?::JSON, json_type(JSON: null))";
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=extended"), credentials());
             final PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, "a\"b");
            query.setString(2, "{\"k\":true}");
            try (final ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("[[\"\\u0022; -- $1\"],\"a\\\"b\",{\"k\":true},\"null\"]");
            }
        }
        final String escaped = "select [\"a\\\"; $9\"], JSON: \"b\\\"; $8\", $1";
        assertThat(PgSql.parameterCount(escaped)).isEqualTo(1);
        assertThat(PgSql.bind(escaped, new String[] {"7"}))
                .isEqualTo("select [\"a\\\"; $9\"], JSON: \"b\\\"; $8\", 7");
    }

    /// Binding preserves the distinction between an SQL expression and a raw JSON document.
    @Test
    void preparedJsonExpressionsKeepSqlSyntax() throws SQLException {
        final String brackets = "select json_any([{ \"a\":[1] }], x => x.a[$1] === $2)";
        assertThat(PgSql.parameterCount(brackets)).isEqualTo(2);
        assertThat(PgSql.bind(brackets, new String[] {"0", "1"}))
                .isEqualTo("select json_any([{ \"a\":[1] }], x => x.a[0] === 1)");
        final String malformed = "select [$1, 2]";
        assertThat(PgSql.bind(malformed, new String[] {"5"})).isEqualTo(malformed);
        // a malformed literal counts its placeholders, keeps them unbound and lets the statements after it split
        final String later = "select [$1, 'x'], $2; select {\"a\": $3}; select $4";
        assertThat(PgSql.parameterCount(later)).isEqualTo(4);
        assertThat(PgSql.bind(later, new String[] {"1", "2", "3", "4"}))
                .isEqualTo("select [$1, 'x'], 2; select {\"a\": $3}; select 4");
        assertThat(PgSql.split(later)).containsExactly("select [$1, 'x'], $2", "select {\"a\": $3}", "select $4");
        final String unclosed = "select [[[[$1";
        assertThat(PgSql.parameterCount(unclosed)).isEqualTo(1);
        assertThat(PgSql.bind(unclosed, new String[] {"1"})).isEqualTo(unclosed);
        final String alias = "select doc::json \"a\\\", $1 from t";
        assertThat(PgSql.split(alias + "; select 2")).containsExactly(alias, "select 2");
        assertThat(PgSql.parameterCount(alias)).isEqualTo(1);
        for (final String mode : List.of("extended", "simple")) {
            final String jdbcUrl = url("?preferQueryMode=" + mode);
            try (final Connection connection = DriverManager.getConnection(jdbcUrl, credentials());
                 final PreparedStatement query = connection.prepareStatement("select json_array(?, true)")) {
                query.setNull(1, Types.BOOLEAN);
                try (final ResultSet row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).isEqualTo("[null,true]");
                }
            }
        }
    }

    /// Binding a numeric NULL keeps the SQL NULL marker in an arrow predicate.
    @Test
    void serverPreparedArrowReadsNumericNullAsSqlNull() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?prepareThreshold=-1"), credentials());
             final PreparedStatement query = connection.prepareStatement("select json_any([null, 7], x => x = ?)")) {
            query.setNull(1, Types.BIGINT);
            try (final ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getBoolean(1)).isFalse();
            }
            query.setLong(1, 7);
            try (final ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getBoolean(1)).isTrue();
            }
        }
    }

    /// Describing an unbound string cast yields metadata without attempting to convert the placeholder.
    @Test
    void serverPreparedTimestampCast() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?prepareThreshold=-1"), credentials());
             final PreparedStatement query = connection.prepareStatement("SELECT (?)::TIMESTAMP AS instant")) {
            query.setString(1, "invalid");
            assertThat(query.getMetaData().getColumnTypeName(1)).isEqualTo("timestamp");
            assertThatThrownBy(query::executeQuery).isInstanceOf(SQLException.class)
                    .hasMessageContaining("cannot parse timestamp [value=invalid]");
            query.setString(1, "2026-06-01T06:00:00Z");
            try (final ResultSet rows = query.executeQuery()) {
                assertThat(rows.getMetaData().getColumnLabel(1)).isEqualTo("instant");
                assertThat(rows.next()).isTrue();
                assertThat(rows.getObject(1, LocalDateTime.class)).isEqualTo("2026-06-01T06:00:00");
                assertThat(rows.next()).isFalse();
            }
        }
    }

    /// Statement Describe keeps derived labels and contextual typing of text parameters.
    @Test
    void serverPreparedMetadataKeepsNamesAndNumericContext() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?prepareThreshold=-1"), credentials());
             final PreparedStatement bare = connection.prepareStatement("SELECT ?");
             final PreparedStatement subquery = connection.prepareStatement("SELECT s.\"''\" FROM (SELECT ?) s");
             final PreparedStatement comparison = connection.prepareStatement("SELECT 42 = ?")) {
            bare.setString(1, "");
            subquery.setString(1, "");
            comparison.setString(1, "42");
            assertThat(bare.getMetaData().getColumnLabel(1)).isEqualTo("''");
            assertThat(subquery.getMetaData().getColumnType(1)).isEqualTo(Types.VARCHAR);
            assertThat(comparison.getMetaData().getColumnTypeName(1)).isEqualTo("bool");
            try (final ResultSet rows = comparison.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBoolean(1)).isTrue();
            }
        }
    }

    /// String parameters are converted only with bound values, including inside calls and timestamp IN lists.
    @Test
    void serverPreparedStringConversions() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?prepareThreshold=-1"), credentials());
             final PreparedStatement query = connection.prepareStatement("""
                     SELECT (?)::TIMESTAMP, (?)::TIMESTAMP_NS::VARCHAR, (?)::DATE, (?)::LONG, (?)::DOUBLE,
                         (?)::BOOLEAN, (?)::JSON, (?)::SYMBOL, (?)::VARCHAR, hour(?),
                         '2026-06-01T06:00:00Z'::TIMESTAMP IN (?),
                         datediff('s', ?, '2026-06-01T06:00:02.000000001Z'::TIMESTAMP_NS)
                     """)) {
            final String timestamp = "2026-06-01T06:00:00Z";
            final List<String> values = List.of(timestamp, "2026-06-01T06:00:00.123456789Z", "2026-06-01",
                    "21", "1.25", "true", "{\"a\":1}", "symbol", "text", timestamp, timestamp, timestamp);
            for (int i = 0; i < values.size(); i++) {
                query.setString(i + 1, values.get(i));
            }
            try (final ResultSet rows = query.executeQuery()) {
                assertThat(rows.getMetaData().getColumnTypeName(1)).isEqualTo("timestamp");
                assertThat(rows.getMetaData().getColumnTypeName(3)).isEqualTo("timestamp");
                assertThat(rows.next()).isTrue();
                assertThat(rows.getObject(1, LocalDateTime.class)).isEqualTo("2026-06-01T06:00:00");
                assertThat(Instant.parse(rows.getString(2))).isEqualTo(Instant.parse(values.get(1)));
                assertThat(rows.getObject(3, LocalDateTime.class)).isEqualTo("2026-06-01T00:00:00");
                assertThat(rows.getLong(4)).isEqualTo(21);
                assertThat(rows.getDouble(5)).isEqualTo(1.25);
                assertThat(rows.getBoolean(6)).isTrue();
                assertThat(rows.getString(7)).isEqualTo(values.get(6));
                assertThat(rows.getString(8)).isEqualTo(values.get(7));
                assertThat(rows.getString(9)).isEqualTo(values.get(8));
                assertThat(rows.getLong(10)).isEqualTo(6);
                assertThat(rows.getBoolean(11)).isTrue();
                assertThat(rows.getLong(12)).isEqualTo(2);
                assertThat(rows.next()).isFalse();
            }
        }
    }

    /// A named INSERT describes no rows and applies each supplied value on its own execution.
    @Test
    void serverPreparedInsertValues() throws SQLException {
        cdb.run("CREATE TABLE probe (note VARCHAR)");
        try (final Connection connection = DriverManager.getConnection(url("?prepareThreshold=-1"), credentials());
             final PreparedStatement insert = connection.prepareStatement("INSERT INTO probe VALUES (?)")) {
            for (final String value : List.of("first", "second")) {
                insert.setString(1, value);
                assertThat(insert.executeUpdate()).isEqualTo(1);
            }
        }
        final CdbResult rows = cdb.run("SELECT note FROM probe ORDER BY note");
        assertThat(rows.rowCount()).isEqualTo(2);
        assertThat(rows.getText(0, 0)).isEqualTo("first");
        assertThat(rows.getText(1, 0)).isEqualTo("second");
    }

    /// Arrow predicates accept bound negative numbers and distinguish SQL NULL from JSON null.
    @Test
    void arrowPredicateBindsNegativeAndNullParameters() throws SQLException {
        final String sql = "select json_any('[-5,null]', x => x === ?)";
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=extended"), credentials());
             final PreparedStatement query = connection.prepareStatement(sql)) {
            query.setLong(1, -5L);
            try (final ResultSet rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBoolean(1)).isTrue();
            }
            query.setNull(1, Types.BIGINT);
            try (final ResultSet rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBoolean(1)).isFalse();
            }
            query.setDouble(1, Double.NaN);
            try (final ResultSet rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBoolean(1)).isFalse();
            }
        }
    }

    /// The bound SQL NULL spelling still inserts SQL NULL in ordinary VARCHAR and LONG columns.
    @Test
    void insertBindsSqlNullIntoTextAndLongColumns() throws SQLException {
        cdb.run("create table probe (v varchar, n long)");
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=extended"), credentials());
             final PreparedStatement insert = connection.prepareStatement("insert into probe values (?, ?)")) {
            insert.setNull(1, Types.VARCHAR);
            insert.setNull(2, Types.BIGINT);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
        final CdbResult result = cdb.run("select v, n from probe");
        assertThat(result.rowCount()).isEqualTo(1);
        assertThat(result.isNull(0, 0)).isTrue();
        assertThat(result.isNull(0, 1)).isTrue();
    }

    /// Binding NULL preserves the bare NULL result in expressions and in grammar positions with a NULL keyword.
    @Test
    void boundNullMatchesBareNullOutsideJsonPredicates() throws SQLException {
        cdb.run("create table nulls (ts timestamp designated partition by day, n long)");
        cdb.run("insert into nulls values ('2026-06-01T10:00:00Z', 1), ('2026-06-01T12:00:00Z', 3)");
        final List<String> queries = List.of(
                "select cast(? as long) v, coalesce(?, 2) c, ? = 1 eq, 1 in (?) member, ? is null absent",
                "select null is ? yes, 1 is not ? no",
                "select 1 as ?",
                "select ts, sum(n) from nulls sample by 1h fill(?)");
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=extended"), credentials());
             final Statement statement = connection.createStatement()) {
            for (final String sql : queries) {
                try (final ResultSet bare = statement.executeQuery(sql.replace("?", "null"));
                     final PreparedStatement query = connection.prepareStatement(sql)) {
                    final long parameters = sql.chars().filter(c -> c == '?').count();
                    for (int i = 1; i <= parameters; i++) {
                        query.setNull(i, Types.NULL);
                    }
                    try (final ResultSet bound = query.executeQuery()) {
                        assertThat(table(bound)).as(sql).isEqualTo(table(bare));
                    }
                }
            }
        }
    }

    /// A bind preserves refusal where the grammar requires a partition name; a NULL limit, bound or written, is none.
    @Test
    void boundNullIsNoPartitionNameAndNoLimit() throws SQLException {
        cdb.run("create table nulls (ts timestamp designated partition by day)");
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=extended"), credentials());
             final Statement statement = connection.createStatement()) {
            final String drop = "alter table nulls drop partition list ?";
            assertThatThrownBy(() -> statement.execute(drop.replace("?", "null")))
                    .isInstanceOf(SQLException.class).hasMessageContaining("expected=partition name");
            try (final PreparedStatement query = connection.prepareStatement(drop)) {
                query.setNull(1, Types.NULL);
                assertThatThrownBy(query::execute).isInstanceOf(SQLException.class)
                        .hasMessageContaining("expected=partition name");
            }
            assertThat(single(statement, "select 1 limit null")).isEqualTo("1");
            try (final PreparedStatement query = connection.prepareStatement("select 1 limit ?")) {
                query.setNull(1, Types.NULL);
                try (final ResultSet row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isEqualTo(1L);
                }
            }
        }
    }

    /// Simple-query prepared statements preserve the supported scalar bindings rendered as PostgreSQL casts.
    @Test
    void simpleQueryBindsSupportedScalarTypes() throws SQLException {
        cdb.run("create table bindings (s long, i long, l long, f double, d double, b boolean, v varchar)");
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=simple"), credentials());
             final PreparedStatement insert = connection.prepareStatement(
                     "insert into bindings values (?, ?, ?, ?, ?, ?, ?)")) {
            insert.setShort(1, Short.MIN_VALUE);
            insert.setInt(2, Integer.MIN_VALUE);
            insert.setLong(3, Long.MAX_VALUE);
            insert.setFloat(4, -1.25f);
            insert.setDouble(5, 2.5);
            insert.setBoolean(6, true);
            insert.setString(7, "ñ's");
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
        final CdbResult row = cdb.run("select * from bindings");
        assertThat(row.rowCount()).isEqualTo(1);
        assertThat(row.getLong(0, 0)).isEqualTo(Short.MIN_VALUE);
        assertThat(row.getLong(0, 1)).isEqualTo(Integer.MIN_VALUE);
        assertThat(row.getLong(0, 2)).isEqualTo(Long.MAX_VALUE);
        assertThat(row.getDouble(0, 3)).isEqualTo(-1.25);
        assertThat(row.getDouble(0, 4)).isEqualTo(2.5);
        assertThat(row.getBoolean(0, 5)).isTrue();
        assertThat(row.getText(0, 6)).isEqualTo("ñ's");
    }

    /// BOOLEAN casts read the words PostgreSQL reads, any other text is NULL, and simple-mode pgjdbc bindings retain
    /// both boolean values.
    @Test
    void booleanTextCastsAndSimpleBindings() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=simple"), credentials());
             final Statement statement = connection.createStatement();
             final PreparedStatement query = connection.prepareStatement("select ?")) {
            for (final String text : new String[] {"TrUe", "t", "yes", "1", "on"}) {
                assertThat(single(statement, "select '" + text + "'::BOOL")).as(text).isEqualTo("t");
            }
            for (final String text : new String[] {"false", "F", "no", "0", "off"}) {
                assertThat(single(statement, "select '" + text + "'::BOOL")).as(text).isEqualTo("f");
            }
            assertThat(single(statement, "select 'maybe'::BOOL")).isNull();
            for (final boolean value : new boolean[] {true, false}) {
                query.setBoolean(1, value);
                try (final ResultSet row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getBoolean(1)).isEqualTo(value);
                }
            }
        }
    }

    /// A value past what its type holds has PostgreSQL's SQLSTATE for it in either query mode, and the session goes on.
    @Test
    void aValueOutOfRangeHasItsOwnState() throws SQLException {
        for (final String mode : new String[] {"simple", "extended"}) {
            try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=" + mode),
                    credentials()); final Statement statement = connection.createStatement()) {
                for (final Map.Entry<String, String> one : Map.of("x + 9223372036854775807", "22003",
                        "sum(x * 9000000000000000000)", "22003", "99999999999999999999::LONG", "22003",
                        "dateadd('y', x * 300000, now())", "22008",
                        "'3000-01-01'::TIMESTAMP::TIMESTAMP_NS", "22008",
                        "'3000-01-01'::TIMESTAMP_NS", "22008").entrySet()) {
                    assertThatThrownBy(() -> {
                        try (final ResultSet rows = statement.executeQuery(
                                "select " + one.getKey() + " from long_sequence(2)")) {
                            while (rows.next()) {
                                assertThat(rows.getString(1)).isNotNull();
                            }
                        }
                    }).as(one.getKey()).isInstanceOfSatisfying(SQLException.class,
                            e -> assertThat(e.getSQLState()).isEqualTo(one.getValue()));
                }
                assertThat(single(statement, "select 1")).isEqualTo("1");
            }
        }
    }

    /// Simple-query Java timestamp bindings accept local date-time and a zone whose offset moves the value to UTC.
    @Test
    void simpleQueryBindsTimestamps() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=simple"), credentials());
             final PreparedStatement query = connection.prepareStatement("select ?")) {
            final LocalDateTime local = LocalDateTime.parse("2026-06-01T10:00:00");
            query.setObject(1, local);
            try (final ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getObject(1, LocalDateTime.class)).isEqualTo(local);
            }
            query.setObject(1, OffsetDateTime.parse("2026-06-01T10:00:00+02:00"));
            try (final ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getObject(1, LocalDateTime.class)).isEqualTo(local.minusHours(2));
            }
        }
    }

    /// A date bound by `setDate` comes with the client's zone and no time. Cast to `DATE` it is the day it names, east
    /// of Greenwich too, where its first instant is on the day before, and so it is beside such a cast.
    @ParameterizedTest
    @ValueSource(strings = {"?prepareThreshold=-1", "?preferQueryMode=simple"})
    void aBoundDateIsItsDay(final String mode) throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url(mode), credentials());
             final PreparedStatement query = connection.prepareStatement("select (?)::date, (?)::date, "
                     + "'2026-06-01T07:00:00Z'::date = ?, '2026-06-01T07:00:00Z'::date between ? and ?, "
                     + "'2026-06-01T07:00:00Z'::date in (?)")) {
            for (final String zone : List.of("GMT+12:00", "GMT-11:00", "GMT")) {
                final Calendar calendar = Calendar.getInstance(TimeZone.getTimeZone(zone));
                calendar.clear();
                calendar.set(2026, Calendar.JUNE, 1);
                query.setDate(1, new Date(calendar.getTimeInMillis()), calendar);
                query.setString(2, "2026-06-01T22:30:00Z");
                for (int i = 3; i <= 6; i++) {
                    query.setDate(i, new Date(calendar.getTimeInMillis()), calendar);
                }
                try (final ResultSet row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getObject(1, LocalDateTime.class)).as(zone).isEqualTo("2026-06-01T00:00:00");
                    assertThat(row.getObject(2, LocalDateTime.class)).as(zone).isEqualTo("2026-06-01T00:00:00");
                    assertThat(row.getBoolean(3)).as(zone).isTrue();
                    assertThat(row.getBoolean(4)).as(zone).isTrue();
                    assertThat(row.getBoolean(5)).as(zone).isTrue();
                }
            }
        }
    }

    /// A parameter sent as a double rounds as a DOUBLE of a row does, one sent as a decimal, which comes as text only,
    /// as a number written in the statement does.
    @ParameterizedTest
    @ValueSource(strings = {"?prepareThreshold=-1", "?prepareThreshold=-1&binaryTransfer=false"})
    void aBoundDoubleRoundsToTheEvenNumber(final String mode) throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url(mode), credentials());
             final PreparedStatement query = connection.prepareStatement(
                     "select (?)::bigint, round(?), (?)::bigint, 2.5::bigint, round(-?), (- ?)::bigint");
             final PreparedStatement decimal = connection.prepareStatement("select (?)::bigint")) {
            query.setDouble(1, 2.5);
            query.setDouble(2, -2.5);
            query.setFloat(3, 4.5f);
            query.setDouble(4, 2.5);
            query.setDouble(5, 2.5);
            try (final ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getLong(1)).isEqualTo(2L);
                assertThat(row.getDouble(2)).isEqualTo(-2.0);
                assertThat(row.getLong(3)).isEqualTo(4L);
                assertThat(row.getLong(4)).isEqualTo(3L);
                assertThat(row.getDouble(5)).isEqualTo(-2.0);
                assertThat(row.getLong(6)).isEqualTo(-2L);
            }
            if (mode.endsWith("binaryTransfer=false")) {
                decimal.setBigDecimal(1, new BigDecimal("2.5"));
                try (final ResultSet row = decimal.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isEqualTo(3L);
                }
            }
        }
    }

    /// A UUID bound in simple query mode arrives as a cast in the SQL text and comes back as a UUID.
    @Test
    void simpleQueryBindsUuids() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=simple"), credentials());
             final PreparedStatement query = connection.prepareStatement("select ?")) {
            final UUID value = new UUID(-2L, 1L);
            query.setObject(1, value);
            try (final ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getObject(1)).isEqualTo(value);
            }
        }
    }

    /// Unsupported simple-query input types name their supported SQL alternatives.
    @Test
    void simpleQueryExplainsUnsupportedCasts() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=simple"), credentials());
             final PreparedStatement query = connection.prepareStatement("select ?");
             final Statement statement = connection.createStatement();
             final PreparedStatement interval = connection.prepareStatement("select ?::interval")) {
            query.setBigDecimal(1, new BigDecimal("1.5"));
            assertThatThrownBy(query::executeQuery).isInstanceOf(SQLException.class)
                    .hasMessageContaining("cannot map unsupported type [type=NUMERIC, use=DOUBLE or LONG]");
            query.setObject(1, LocalTime.parse("10:00:00"));
            assertThatThrownBy(query::executeQuery).isInstanceOf(SQLException.class)
                    .hasMessageContaining("cannot map unsupported type [type=TIME, use=VARCHAR]");
            assertThatThrownBy(() -> statement.executeQuery("select '10:00:00+02:00'::timetz"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("cannot map unsupported type [type=TIMETZ, use=VARCHAR]");
            // A PGInterval instance needs a pg_catalog type lookup before the driver can render its cast.
            interval.setString(1, "1 day");
            assertThatThrownBy(interval::executeQuery).isInstanceOf(SQLException.class)
                    .hasMessageContaining("cannot map unsupported type [type=INTERVAL, use=VARCHAR]");
        }
    }

    /// DDL uses the same SQL-type diagnostic as a cast.
    @Test
    void createTableExplainsUnsupportedColumnType() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=simple"), credentials());
             final Statement statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.execute("create table u (id interval)"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("cannot map unsupported type [type=INTERVAL, use=VARCHAR]");
        }
    }

    /// Each PostgreSQL spelling also works as an explicit cast in SQL text.
    @Test
    void postgresScalarCastsUseCdbTypes() throws SQLException {
        try (final Connection connection = DriverManager.getConnection(url("?preferQueryMode=simple"), credentials());
             final Statement statement = connection.createStatement();
             final ResultSet row = statement.executeQuery(
                     "select 2::int2, 4::int4, 8::int8, 4.5::float4, 8.5::float8, true::bool, 's'::varchar")) {
            assertThat(row.next()).isTrue();
            assertThat(row.getLong(1)).isEqualTo(2L);
            assertThat(row.getLong(2)).isEqualTo(4L);
            assertThat(row.getLong(3)).isEqualTo(8L);
            assertThat(row.getDouble(4)).isEqualTo(4.5);
            assertThat(row.getDouble(5)).isEqualTo(8.5);
            assertThat(row.getBoolean(6)).isTrue();
            assertThat(row.getString(7)).isEqualTo("s");
            assertThat(row.next()).isFalse();
        }
    }

    /// The default `sslmode` asks for SSL first; the server declines and the startup goes on in plain text, with
    /// the parameters pgjdbc reads (the client's `application_name` echoed, `is_superuser` off).
    @Test
    void connectsWithTheDefaultSslMode() throws SQLException {
        final Properties properties = credentials();
        properties.setProperty("ApplicationName", "probe-app");
        try (final Connection connection = DriverManager.getConnection(url(""), properties);
             final Statement statement = connection.createStatement();
             final ResultSet rows = statement.executeQuery("select 1 x from long_sequence(1)")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong(1)).isEqualTo(1);
            final PGConnection pg = connection.unwrap(PGConnection.class);
            assertThat(pg.getParameterStatus("application_name")).isEqualTo("probe-app");
            assertThat(pg.getParameterStatus("is_superuser")).isEqualTo("off");
            assertThat(pg.getParameterStatus("integer_datetimes")).isEqualTo("on");
            assertThat(pg.getBackendPID()).isPositive();
        }
    }

    /// `preferQueryMode=simple` sends every statement as one Query message: DDL, a query, two statements in one.
    @Test
    void servesTheSimpleQueryMode() throws SQLException {
        try (final Connection connection = connect("?preferQueryMode=simple")) {
            assertThat(create(connection)).isFalse();
            writeRows();
            try (final Statement statement = connection.createStatement()) {
                try (final ResultSet rows =
                        statement.executeQuery("select host, n from probe where n > 0 order by n")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("a");
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("c");
                    assertThat(rows.next()).isFalse();
                }
                assertThat(statement.execute("select 1 x from long_sequence(1); select 2 y from long_sequence(1)"))
                        .isTrue();
                assertThat(statement.getMoreResults()).isTrue();
                try (final ResultSet second = statement.getResultSet()) {
                    assertThat(second.next()).isTrue();
                    assertThat(second.getLong("y")).isEqualTo(2);
                }
            }
        }
    }

    /// Partition changes submitted through HTTP and pgwire share one store and agree on the visible rows.
    @Test
    void parquetPartitionLifecycleAcrossProtocols() throws Exception {
        final InetSocketAddress bind = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        final String detach = "ALTER TABLE probe DETACH PARTITION LIST '2026-11-14' TO PARQUET";
        try (final CdbServer rest = CdbServer.start(cdb, bind);
                final Http http = new Http();
                final Connection connection = connect("");
                final Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE probe (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            statement.executeUpdate("INSERT INTO probe VALUES ('2026-11-14T01:00:00Z', 14),"
                    + " ('2026-11-15T01:00:00Z', 15)");
            final HttpResponse<String> archived = http.exec(rest.port(), detach, "");
            assertThat(archived.statusCode()).isEqualTo(200);
            assertThat(new JsonValues(archived.body()).value()).isEqualTo(Map.of("dml", "OK", "updated", 1L));
            final List<List<Object>> listing = exec(http.exec(rest.port(), "SHOW PARTITIONS FROM probe", "").body());
            assertThat(listing.getFirst()).endsWith("state", "format");
            assertThat(listing.get(1)).endsWith("detached", "parquet");
            assertThat(listing.get(2)).endsWith("attached", "native");
            try (final ResultSet rows = statement.executeQuery("SELECT n FROM probe ORDER BY ts")) {
                assertThat(table(rows)).containsExactly(List.of("n"), List.of(15L));
            }
            assertThat(statement.execute("ALTER TABLE probe ATTACH PARTITION LIST '2026-11-14'")).isFalse();
            try (final ResultSet rows = statement.executeQuery("SELECT n FROM probe ORDER BY ts")) {
                assertThat(table(rows)).containsExactly(List.of("n"), List.of(14L), List.of(15L));
            }
            assertThat(statement.execute(detach)).isFalse();
            final HttpResponse<String> dropped = http.exec(rest.port(),
                    "ALTER TABLE probe DROP DETACHED PARTITION LIST '2026-11-14'", "");
            assertThat(dropped.statusCode()).isEqualTo(200);
            assertThat(new JsonValues(dropped.body()).value()).isEqualTo(Map.of("dml", "OK", "updated", 1L));
            try (final ResultSet rows = statement.executeQuery("SHOW PARTITIONS FROM probe")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("name")).isEqualTo("2026-11-15");
                assertThat(rows.getString("format")).isEqualTo("native");
                assertThat(rows.next()).isFalse();
            }
        }
    }

    /// A table created over `Statement.execute`, rows written through the appender, every cdb type read back with
    /// its PostgreSQL type, in text and, once pgjdbc prepares on the server, in binary.
    @Test
    void readsEveryType() throws SQLException {
        try (final Connection connection = connect("")) {
            assertThat(create(connection)).isFalse();
            writeRows();
            for (int run = 0; run < 7; run++) {
                try (final PreparedStatement statement = connection.prepareStatement(
                        "select ts, host, n, x, ok, note, at from probe order by ts");
                     final ResultSet rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getObject(1, LocalDateTime.class)).isEqualTo(LocalDateTime.of(2026, 11, 14, 10, 0));
                    assertThat(rows.getString(2)).isEqualTo("a");
                    assertThat(rows.getLong(3)).isEqualTo(1);
                    assertThat(rows.getDouble(4)).isEqualTo(1.5);
                    assertThat(rows.getBoolean(5)).isTrue();
                    assertThat(rows.getString(6)).isEqualTo("hi 'quoted'");
                    assertThat(rows.getObject(7, LocalDateTime.class))
                            .isEqualTo(LocalDateTime.of(2026, 11, 14, 10, 0, 0, 123_456_000));
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(3)).isEqualTo(-2);
                    assertThat(rows.getDouble(4)).isEqualTo(Double.POSITIVE_INFINITY);
                    assertThat(rows.getBoolean(5)).isFalse();
                    assertThat(rows.getString(6)).isNull();
                    assertThat(rows.wasNull()).isTrue();
                    assertThat(rows.getObject(7)).isNull();
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(3)).isEqualTo(3);
                    assertThat(rows.next()).isFalse();
                }
            }
        }
    }

    /// A TIMESTAMP is `timestamp` (1114), without a zone, read as a `LocalDateTime` in UTC, as Cosa's `SqlTime`
    /// reads it; the text form carries six fraction digits.
    @Test
    void servesTimestampsWithoutAZone() throws SQLException {
        try (final Connection connection = connect("")) {
            create(connection);
            writeRows();
            try (final Statement statement = connection.createStatement();
                 final ResultSet rows = statement.executeQuery("select at from probe where host = 'a'")) {
                assertThat(rows.getMetaData().getColumnTypeName(1)).isEqualTo("timestamp");
                assertThat(rows.getMetaData().getColumnType(1)).isEqualTo(Types.TIMESTAMP);
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("2026-11-14 10:00:00.123456");
                assertThat(rows.getObject(1, LocalDateTime.class))
                        .isEqualTo(LocalDateTime.of(2026, 11, 14, 10, 0, 0, 123_456_000));
            }
        }
    }

    /// Column names and types as `ResultSetMetaData` reports them, aliases included.
    @Test
    void describesColumns() throws SQLException {
        try (final Connection connection = connect("")) {
            create(connection);
            writeRows();
            try (final PreparedStatement statement = connection.prepareStatement(
                    "select ts, host h, n, x, ok, note from probe where host = ?")) {
                statement.setString(1, "a");
                try (final ResultSet rows = statement.executeQuery()) {
                    final ResultSetMetaData meta = rows.getMetaData();
                    assertThat(meta.getColumnCount()).isEqualTo(6);
                    final List<String> names = new ArrayList<>();
                    final List<String> types = new ArrayList<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        names.add(meta.getColumnLabel(i));
                        types.add(meta.getColumnTypeName(i));
                    }
                    assertThat(names).containsExactly("ts", "h", "n", "x", "ok", "note");
                    assertThat(types).containsExactly("timestamp", "varchar", "int8", "float8", "bool", "varchar");
                }
            }
        }
    }

    /// Every parameter form pgjdbc sends (varchar, binary int8 and float8, a zoneless timestamp in text with an
    /// offset, timestamptz, null), ten runs so the statement moves to a named server-side one, the same answer each.
    @Test
    void bindsEveryParameterFormTheSameEachRun() throws SQLException {
        try (final Connection connection = connect("")) {
            create(connection);
            writeRows();
            try (final PreparedStatement statement = connection.prepareStatement("select host, n from probe"
                    + " where host <> ? and n >= ? and x < ? and ts >= ? and ts <= ? order by n")) {
                for (int run = 0; run < 10; run++) {
                    statement.setString(1, "zz");
                    statement.setLong(2, -10);
                    statement.setDouble(3, 1e300);
                    statement.setTimestamp(4, Timestamp.from(T0));
                    statement.setObject(5, OffsetDateTime.ofInstant(T0.plusSeconds(10), ZoneOffset.UTC));
                    try (final ResultSet rows = statement.executeQuery()) {
                        final List<String> hosts = new ArrayList<>();
                        while (rows.next()) {
                            hosts.add(rows.getString(1) + '=' + rows.getLong(2));
                        }
                        assertThat(hosts).as("run %d", run).containsExactly("a=1", "c=3");
                    }
                }
            }
            try (final PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO probe (ts, host, n, note) VALUES (?, ?, ?, ?)")) {
                for (int run = 0; run < 10; run++) {
                    insert.setTimestamp(1, Timestamp.from(T0.plusSeconds(100 + run)));
                    insert.setString(2, "null-note");
                    insert.setLong(3, run);
                    insert.setNull(4, Types.VARCHAR);
                    assertThat(insert.executeUpdate()).as("run %d", run).isEqualTo(1);
                }
            }
            try (final Statement statement = connection.createStatement();
                 final ResultSet rows = statement.executeQuery(
                         "select count(), count(note) from probe where host = 'null-note'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(10);
                assertThat(rows.getLong(2)).isZero();
            }
        }
    }

    /// The parameters of a statement described before any Bind, as `getParameterMetaData` asks for them: an INSERT
    /// described that way writes nothing.
    @Test
    void describesAStatementWithoutRunningIt() throws SQLException {
        try (final Connection connection = connect("")) {
            create(connection);
            try (final PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO probe (ts, host, n) VALUES (?, ?, ?)")) {
                final ParameterMetaData parameters = insert.getParameterMetaData();
                assertThat(parameters.getParameterCount()).isEqualTo(3);
            }
            assertThat(count(connection)).isZero();
            try (final PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO probe (ts, host, n) VALUES (?, ?, ?)")) {
                insert.setObject(1, OffsetDateTime.ofInstant(T0, ZoneOffset.UTC));
                insert.setString(2, "d");
                insert.setLong(3, 4);
                assertThat(insert.executeUpdate()).isEqualTo(1);
            }
            assertThat(count(connection)).isEqualTo(1);
        }
    }

    /// A failed statement is an `SQLException` with cdb's message; the same connection serves the next one.
    @Test
    void reportsAnErrorAndKeepsTheConnection() throws SQLException {
        try (final Connection connection = connect("")) {
            create(connection);
            try (final Statement statement = connection.createStatement()) {
                assertThatThrownBy(() -> statement.executeQuery("select nosuch from probe"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("nosuch");
                try (final ResultSet rows = statement.executeQuery("select count() from probe")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isZero();
                }
            }
            try (final PreparedStatement statement =
                    connection.prepareStatement("select nosuch from probe where n = ?")) {
                statement.setLong(1, 1);
                assertThatThrownBy(statement::executeQuery).isInstanceOf(SQLException.class);
            }
            assertThat(count(connection)).isZero();
        }
    }

    /// A batch pipelines its statements before one Sync: once the first fails, the server skips the rest up to the
    /// Sync, so the good statement after it never runs; the connection then serves the next statement.
    @Test
    void skipsAPipelineToItsSyncAfterAFailure() throws SQLException {
        try (final Connection connection = connect("")) {
            create(connection);
            try (final Statement batch = connection.createStatement()) {
                batch.addBatch("INSERT INTO nosuch (ts) VALUES ('2026-11-14T10:00:00.000000Z')");
                batch.addBatch("INSERT INTO probe (ts, host, n) VALUES ('2026-11-14T10:00:00.000000Z', 'p', 1)");
                assertThatThrownBy(batch::executeBatch).isInstanceOf(BatchUpdateException.class);
            }
            assertThat(count(connection)).isZero();
            try (final Statement statement = connection.createStatement()) {
                assertThat(statement.executeUpdate(
                        "INSERT INTO probe (ts, host, n) VALUES ('2026-11-14T10:00:00.000000Z', 'p', 1)"))
                        .isEqualTo(1);
            }
            assertThat(count(connection)).isEqualTo(1);
        }
    }

    /// With autocommit off, ReadyForQuery reports the transaction: open after a query, idle after commit, failed
    /// after an error until rollback, then open again.
    @Test
    void reportsTheTransactionStatus() throws SQLException {
        try (final Connection connection = connect("")) {
            create(connection);
            connection.setAutoCommit(false);
            final BaseConnection base = connection.unwrap(BaseConnection.class);
            assertThat(count(connection)).isZero();
            assertThat(base.getTransactionState()).isEqualTo(TransactionState.OPEN);
            connection.commit();
            assertThat(base.getTransactionState()).isEqualTo(TransactionState.IDLE);
            try (final Statement statement = connection.createStatement()) {
                assertThatThrownBy(() -> statement.executeQuery("select nosuch from probe"))
                        .isInstanceOf(SQLException.class);
            }
            assertThat(base.getTransactionState()).isEqualTo(TransactionState.FAILED);
            connection.rollback();
            assertThat(base.getTransactionState()).isEqualTo(TransactionState.IDLE);
            assertThat(count(connection)).isZero();
            assertThat(base.getTransactionState()).isEqualTo(TransactionState.OPEN);
            connection.rollback();
        }
    }

    /// A fetch size with autocommit off reads a result through one portal in pages; a row limit stops it early.
    @Test
    void pagesAPortalByTheFetchSize() throws SQLException {
        try (final Connection connection = connect("")) {
            create(connection);
            try (final CdbAppender appender = cdb.appender()) {
                for (int i = 0; i < 5; i++) {
                    appender.table("probe").symbol("host", "h" + i).longColumn("n", i).at(micros(T0) + i);
                }
            }
            connection.setAutoCommit(false);
            try (final PreparedStatement statement = connection.prepareStatement("select n from probe order by n")) {
                statement.setFetchSize(2);
                final List<Long> read = new ArrayList<>();
                try (final ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        read.add(rows.getLong(1));
                    }
                }
                assertThat(read).containsExactly(0L, 1L, 2L, 3L, 4L);
                statement.setMaxRows(3);
                read.clear();
                try (final ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        read.add(rows.getLong(1));
                    }
                }
                assertThat(read).containsExactly(0L, 1L, 2L);
            }
            connection.commit();
        }
    }

    /// Two connections hold open sessions at once, each with its own statements, on their own threads.
    @Test
    void servesTwoConnectionsAtOnce() throws Exception {
        try (final Connection setup = connect("")) {
            create(setup);
            writeRows();
        }
        final CountDownLatch bothOpen = new CountDownLatch(2);
        try (final ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            final List<Future<Long>> sums = new ArrayList<>();
            for (int c = 0; c < 2; c++) {
                sums.add(clients.submit(() -> {
                    try (final Connection connection = connect("")) {
                        bothOpen.countDown();
                        // the outcome reaches the main thread through the future, asserted there
                        if (!bothOpen.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("other connection did not open [waitedSeconds=10]");
                        }
                        long sum = 0;
                        for (int i = 0; i < 20; i++) {
                            try (final PreparedStatement statement = connection.prepareStatement(
                                    "select sum(n) from probe where n > ?")) {
                                statement.setLong(1, -100);
                                try (final ResultSet rows = statement.executeQuery()) {
                                    rows.next();
                                    sum += rows.getLong(1);
                                }
                            }
                        }
                        return sum;
                    }
                }));
            }
            for (final Future<Long> sum : sums) {
                assertThat(sum.get(30, TimeUnit.SECONDS)).isEqualTo(40L);
            }
        }
    }

    /// The session queries pgjdbc and Grafana send, answered without cdb's parser.
    @Test
    void answersSessionQueries() throws SQLException {
        try (final Connection connection = connect("");
             final Statement statement = connection.createStatement()) {
            assertThat(single(statement, "select version()")).startsWith("PostgreSQL 12.3");
            assertThat(single(statement, "SELECT current_schema()")).isEqualTo("public");
            assertThat(single(statement, "show server_version")).isEqualTo(PgSql.SERVER_VERSION);
            assertThat(single(statement, "SHOW TimeZone")).isEqualTo("UTC");
            assertThat(statement.execute("DEALLOCATE ALL")).isFalse();
            assertThat(statement.execute("SET extra_float_digits = 3")).isFalse();
            assertThat(connection.getMetaData().getDatabaseProductVersion()).isEqualTo(PgSql.SERVER_VERSION);
        }
    }

    /// A `SHOW` that is not a session parameter is cdb's: `SHOW TABLES`, `SHOW COLUMNS` and `SHOW CREATE TABLE`
    /// read over pgjdbc, in both query modes, the same columns and values `/exec` answers.
    @Test
    void passesCatalogShowsToCdb() throws Exception {
        try (final Connection connection = connect("")) {
            create(connection);
        }
        writeRows();
        try (final CdbServer http = CdbServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Http client = new Http()) {
            for (final String mode : List.of("", "?preferQueryMode=simple")) {
                try (final Connection connection = connect(mode);
                     final Statement statement = connection.createStatement()) {
                    for (final String sql : List.of("SHOW TABLES", "SHOW COLUMNS FROM probe",
                            "SHOW CREATE TABLE probe")) {
                        final HttpResponse<String> response = client.exec(http.port(), sql, "");
                        assertThat(response.statusCode()).as(sql).isEqualTo(200);
                        try (final ResultSet rows = statement.executeQuery(sql)) {
                            assertThat(table(rows)).as(sql + mode).isEqualTo(exec(response.body()));
                        }
                    }
                }
            }
        }
    }

    /// Cosa's statements against QuestDB, replayed with its bindings: the registry lookup and the progress and
    /// cursor state (`LATEST ON`), the progress write with `setTimestamp`, the seq-paged read and the row at a time.
    @Test
    void replaysCosasQueries() throws SQLException {
        try (final Connection connection = connect("");
             final Statement ddl = connection.createStatement()) {
            ddl.execute("CREATE TABLE poc_tables (ts TIMESTAMP, topic SYMBOL, table_name VARCHAR,"
                    + " schema_json VARCHAR, time_property VARCHAR, retention VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
            ddl.execute("CREATE TABLE poc_computation_state (ts TIMESTAMP, name SYMBOL, done_until TIMESTAMP)"
                    + " TIMESTAMP(ts) PARTITION BY DAY");
            ddl.execute("CREATE TABLE poc_publication_state (ts TIMESTAMP, name SYMBOL, last_seq LONG)"
                    + " TIMESTAMP(ts) PARTITION BY DAY");
            ddl.execute("CREATE TABLE \"sensor\" (time TIMESTAMP, seq LONG, \"value\" DOUBLE)"
                    + " TIMESTAMP(time) PARTITION BY DAY");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("poc_tables").symbol("topic", "plant/a").stringColumn("table_name", "sensor")
                        .stringColumn("schema_json", "{}").stringColumn("time_property", "time").at(micros(T0));
                appender.table("poc_publication_state").symbol("name", "pub").longColumn("last_seq", 7)
                        .at(micros(T0));
                for (int seq = 1; seq <= 4; seq++) {
                    appender.table("sensor").longColumn("seq", seq).doubleColumn("value", seq * 0.5)
                            .at(micros(T0.plusSeconds(seq)));
                }
            }
            try (final PreparedStatement statement = connection.prepareStatement("SELECT table_name, schema_json,"
                    + " time_property FROM poc_tables WHERE topic = ? LATEST ON ts PARTITION BY topic")) {
                statement.setString(1, "plant/a");
                assertThat(column(statement)).containsExactly("sensor");
            }
            try (final PreparedStatement statement = connection.prepareStatement("SELECT topic FROM"
                    + " (poc_tables LATEST ON ts PARTITION BY topic) WHERE table_name = ? AND topic <> ?")) {
                statement.setString(1, "sensor");
                statement.setString(2, "plant/b");
                assertThat(column(statement)).containsExactly("plant/a");
            }
            final Instant doneUntil = T0.plusSeconds(3);
            try (final PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO poc_computation_state (ts, name, done_until) VALUES (now(), ?, ?)")) {
                statement.setString(1, "job");
                statement.setTimestamp(2, Timestamp.from(doneUntil));
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            try (final PreparedStatement statement = connection.prepareStatement(
                    "SELECT done_until FROM poc_computation_state WHERE name = ? LATEST ON ts PARTITION BY name")) {
                statement.setString(1, "job");
                try (final ResultSet rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getMetaData().getColumnTypeName(1)).isEqualTo("timestamp");
                    assertThat(rows.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC)).isEqualTo(doneUntil);
                }
            }
            try (final PreparedStatement statement = connection.prepareStatement(
                    "SELECT last_seq FROM poc_publication_state WHERE name = ? LATEST ON ts PARTITION BY name")) {
                statement.setString(1, "pub");
                try (final ResultSet rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(7);
                }
            }
            try (final PreparedStatement statement = connection.prepareStatement(
                    "SELECT time, seq, \"value\" FROM \"sensor\" WHERE seq > ? ORDER BY seq LIMIT 500")) {
                statement.setLong(1, 2);
                assertThat(column(statement)).hasSize(2);
            }
            try (final PreparedStatement statement = connection.prepareStatement(
                    "SELECT time, \"value\" FROM \"sensor\" WHERE time = ? ORDER BY seq DESC LIMIT 1")) {
                statement.setObject(1, OffsetDateTime.ofInstant(T0.plusSeconds(2), ZoneOffset.UTC));
                try (final ResultSet rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getDouble(2)).isEqualTo(1.0);
                }
            }
            try (final ResultSet rows = ddl.executeQuery("SELECT coalesce(max(seq), 0) FROM \"sensor\"")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(4);
            }
        }
    }

    /// `Statement.cancel()`, which comando's stop and pgjdbc's query timeout both send as a CancelRequest carrying the
    /// session's process id and secret key, stops a statement that would run for minutes: it fails with
    /// `query_canceled` (57014) within a second of the cancel that reached it, and the connection runs the next one.
    @Test
    void aCancelRequestStopsTheRunningStatement() throws Exception {
        try (final Connection connection = connect(CANCEL_TEST_OPTIONS);
             final Statement statement = connection.createStatement()) {
            final CountDownLatch started = new CountDownLatch(1);
            QueryHooks.beforeEachQuery(cdb, _ -> started.countDown());
            withRunner(runner -> {
                final Future<?> running = runner.submit(() -> {
                    try (final ResultSet rows = statement.executeQuery(LONG_QUERY)) {
                        return rows.next();
                    }
                });
                final long cancelledAt = cancelOnceStarted(statement, running, started);
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelledAt)).isLessThan(1_000L);
                assertThatThrownBy(running::get).hasCauseInstanceOf(SQLException.class)
                        .cause().extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("57014");
            });
            try (final ResultSet rows = statement.executeQuery("select 1 x from long_sequence(1)")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(1);
            }
        }
    }

    /// A CancelRequest with the session's process id and a wrong secret key, sent while the statement runs on the
    /// server, cancels nothing, as in PostgreSQL: the statement's cancel token stays clear after each one, and the
    /// right key then sets it and stops the statement. The server's statement deadline, which sets the same token, is
    /// an hour here, so only a cancel request can set it while the test runs.
    @Test
    void aCancelRequestWithTheWrongKeyCancelsNothing() throws Exception {
        final PgServer fixture = server;
        server = null;
        fixture.close();
        server = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null,
                PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS, TimeUnit.HOURS.toMillis(1),
                Limits.MAX_ROWS);
        try (final Connection connection = connect(CANCEL_TEST_OPTIONS);
             final Statement statement = connection.createStatement()) {
            final int processId = connection.unwrap(PGConnection.class).getBackendPID();
            final int secretKey = secretKey(connection);
            final AtomicReference<CdbCancel> token = new AtomicReference<>();
            final CountDownLatch started = new CountDownLatch(1);
            QueryHooks.beforeEachQuery(cdb, cancel -> {
                token.set(cancel);
                started.countDown();
            });
            withRunner(runner -> {
                final Future<?> running = runner.submit(() -> {
                    try (final ResultSet rows = statement.executeQuery(LONG_QUERY)) {
                        return rows.next();
                    }
                });
                assertThat(started.await(10, TimeUnit.SECONDS)).as("statement started on the server").isTrue();
                // a key differing from the session's in each one bit, so a comparison of fewer than 32 bits fails
                for (int bit = 0; bit < Integer.SIZE; bit++) {
                    sendDispatchedCancel(processId, secretKey ^ (1 << bit));
                    assertThat(token.get().cancelled()).as("cancelled after wrong key [bit=" + bit + ']').isFalse();
                }
                // the key's negation too, which differs in several bits, unless it is the key itself
                if (-secretKey != secretKey) {
                    sendDispatchedCancel(processId, -secretKey);
                    assertThat(token.get().cancelled()).as("cancelled after the negated key").isFalse();
                }
                assertThat(running).isNotDone();
                sendDispatchedCancel(processId, secretKey);
                assertThat(token.get().cancelled()).as("cancelled after the right key").isTrue();
                assertThatThrownBy(() -> running.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(SQLException.class)
                        .cause().extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("57014");
            });
        }
    }

    // pgjdbc sends a CancelRequest for the first Statement.cancel() of an execution only, and a cancel that reaches the
    // server before the statement starts there reaches nothing, as in PostgreSQL; so the one cancel goes out once the
    // server runs the statement. Returns when it was sent.
    private long cancelOnceStarted(final Statement statement, final Future<?> running, final CountDownLatch started)
            throws Exception {
        assertThat(started.await(10, TimeUnit.SECONDS)).as("statement started on the server").isTrue();
        final long sentAt = System.nanoTime();
        statement.cancel();
        try {
            running.get(10, TimeUnit.SECONDS);
        } catch (final ExecutionException _) {
            return sentAt;
        } catch (final TimeoutException _) {
            throw new AssertionError("statement still running after its cancel [waitSeconds=10, threads=\n"
                    + threadDump() + ']');
        }
        return sentAt;
    }

    // runs body with a runner thread for the statement; the runner's shutdown after it never hides body's own failure,
    // and a runner still blocked 10 s after the shutdown (its statement never stopped) fails with every thread's stack
    private void withRunner(final RunnerBody body) throws Exception {
        final ExecutorService runner = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().name("pg-server-test-statement-runner").factory());
        Throwable primary = null;
        try {
            body.run(runner);
        } catch (final Exception | Error e) {
            primary = e;
            throw e;
        } finally {
            runner.shutdownNow();
            try {
                if (!runner.awaitTermination(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("statement runner blocked after shutdown [waitedSeconds=10, threads=\n"
                            + threadDump() + ']');
                }
            } catch (final Exception | Error stuck) {
                if (primary == null) {
                    throw stuck;
                }
                if (stuck instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                primary.addSuppressed(stuck);
            }
        }
    }

    // every thread's stack, virtual threads included, so a cancel that never lands names the thread that holds it
    private String threadDump() {
        final Path dump = root.resolve("threads-" + System.nanoTime() + ".txt");
        try {
            ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                    .dumpThreads(dump.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
            return Files.readString(dump);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // the session's secret key from the BackendKeyData pgjdbc keeps: pgjdbc has no accessor for it, and a key known to
    // differ from it is what the wrong-key test needs. The class is named, not imported: its annotations' classes are
    // not on the test classpath, which fails the compile under -Werror.
    private static int secretKey(final Connection connection) throws Exception {
        final Field field = Class.forName("org.postgresql.core.QueryExecutorBase").getDeclaredField("cancelKey");
        field.setAccessible(true);
        final byte[] key = (byte[]) field.get(connection.unwrap(BaseConnection.class).getQueryExecutor());
        assertThat(key).hasSize(Integer.BYTES);
        return ByteBuffer.wrap(key).getInt();
    }

    // a CancelRequest the server has dispatched on return: it closes the request's connection after dispatching it,
    // unless its startup deadline closed it first, which cannot have happened when the request ended within that
    // deadline, so a slower one is sent again
    private void sendDispatchedCancel(final int processId, final int secretKey) throws IOException {
        for (int attempt = 1; ; attempt++) {
            final long sentAt = System.nanoTime();
            sendCancel(processId, secretKey);
            if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sentAt) < PgServer.CANCEL_STARTUP_TIMEOUT_MILLIS) {
                return;
            }
            assertThat(attempt).as("cancel requests slower than the startup deadline").isLessThan(5);
        }
    }

    // a CancelRequest packet (length 16, code 80877102, process id, secret key) on a connection of its own
    private void sendCancel(final int processId, final int secretKey) throws IOException {
        try (final Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()),
                    CANCEL_SOCKET_TIMEOUT_MILLIS);
            socket.setSoTimeout(CANCEL_SOCKET_TIMEOUT_MILLIS);
            final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeInt(16);
            out.writeInt(80_877_102);
            out.writeInt(processId);
            out.writeInt(secretKey);
            out.flush();
            assertThat(socket.getInputStream().read()).isEqualTo(-1);
        }
    }

    private Connection connect(final String options) throws SQLException {
        return DriverManager.getConnection(url(options), credentials());
    }

    private String url(final String options) {
        // a server that stops answering fails the test instead of hanging it
        final String bounded = options.contains("socketTimeout") ? options
                : options + (options.isEmpty() ? '?' : '&') + "connectTimeout=5&socketTimeout=30";
        return "jdbc:postgresql://127.0.0.1:" + server.port() + "/qdb" + bounded;
    }

    // three rows a few seconds apart: every type set in the first, nulls and an infinity in the second
    private void writeRows() {
        try (final CdbAppender appender = cdb.appender()) {
            appender.table("probe").symbol("host", "a").longColumn("n", 1).doubleColumn("x", 1.5)
                    .booleanColumn("ok", true).stringColumn("note", "hi 'quoted'")
                    .timestampColumn("at", micros(T0) + 123_456).at(micros(T0));
            appender.table("probe").symbol("host", "b").longColumn("n", -2)
                    .doubleColumn("x", Double.POSITIVE_INFINITY).booleanColumn("ok", false)
                    .at(micros(T0.plusSeconds(1)));
            appender.table("probe").symbol("host", "c").longColumn("n", 3).doubleColumn("x", 2.5)
                    .booleanColumn("ok", true).stringColumn("note", "c").at(micros(T0.plusSeconds(2)));
        }
    }

    private static boolean create(final Connection connection) throws SQLException {
        try (final Statement statement = connection.createStatement()) {
            return statement.execute(CREATE);
        }
    }

    private static long count(final Connection connection) throws SQLException {
        try (final Statement statement = connection.createStatement();
             final ResultSet rows = statement.executeQuery("select count() from probe")) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static String single(final Statement statement, final String sql) throws SQLException {
        try (final ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            final String value = rows.getString(1);
            assertThat(rows.next()).isFalse();
            return value;
        }
    }

    private static List<String> column(final PreparedStatement statement) throws SQLException {
        final List<String> values = new ArrayList<>();
        try (final ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    // column names, then each row's values as pgjdbc's getObject reads them
    private static List<List<Object>> table(final ResultSet rows) throws SQLException {
        final ResultSetMetaData meta = rows.getMetaData();
        final List<List<Object>> table = new ArrayList<>();
        final List<Object> names = new ArrayList<>();
        for (int column = 1; column <= meta.getColumnCount(); column++) {
            names.add(meta.getColumnLabel(column));
        }
        table.add(names);
        while (rows.next()) {
            final List<Object> row = new ArrayList<>();
            for (int column = 1; column <= meta.getColumnCount(); column++) {
                row.add(rows.getObject(column));
            }
            table.add(row);
        }
        return table;
    }

    // an /exec answer in the shape of table(): its column names, then its dataset rows
    @SuppressWarnings("unchecked") // a JSON array is read as a list of values, an object as a map of them
    private static List<List<Object>> exec(final String json) {
        final Map<String, Object> answer = (Map<String, Object>) new JsonValues(json).value();
        final List<List<Object>> table = new ArrayList<>();
        final List<Object> names = new ArrayList<>();
        for (final Object column : (List<Object>) answer.get("columns")) {
            names.add(((Map<String, Object>) column).get("name"));
        }
        table.add(names);
        for (final Object row : (List<Object>) answer.get("dataset")) {
            table.add((List<Object>) row);
        }
        return table;
    }

    private static Properties credentials() {
        final Properties properties = new Properties();
        properties.setProperty("user", "admin");
        properties.setProperty("password", "quest");
        return properties;
    }

    private static long micros(final Instant instant) {
        return TimeUnit.SECONDS.toMicros(instant.getEpochSecond()) + TimeUnit.NANOSECONDS.toMicros(instant.getNano());
    }

    /// A JSON reader for `/exec`'s answers: objects as ordered maps, arrays as lists, integers as `Long`, other
    /// numbers as `Double`; only the two-character escapes are decoded, the answers read here carry no other.
    private static final class JsonValues {

        private final String text;
        private int at;

        JsonValues(final String text) {
            this.text = text;
        }

        Object value() {
            blanks();
            final char c = text.charAt(at);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> word("true", Boolean.TRUE);
                case 'f' -> word("false", Boolean.FALSE);
                case 'n' -> word("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object() {
            final Map<String, Object> map = new LinkedHashMap<>();
            at++;
            blanks();
            if (text.charAt(at) == '}') {
                at++;
                return map;
            }
            while (true) {
                blanks();
                final String key = string();
                blanks();
                at++;
                map.put(key, value());
                blanks();
                if (text.charAt(at++) == '}') {
                    return map;
                }
            }
        }

        private List<Object> array() {
            final List<Object> list = new ArrayList<>();
            at++;
            blanks();
            if (text.charAt(at) == ']') {
                at++;
                return list;
            }
            while (true) {
                list.add(value());
                blanks();
                if (text.charAt(at++) == ']') {
                    return list;
                }
            }
        }

        private String string() {
            final StringBuilder out = new StringBuilder();
            at++;
            while (text.charAt(at) != '"') {
                final char c = text.charAt(at++);
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                final char escaped = text.charAt(at++);
                out.append(switch (escaped) {
                    case 'n' -> '\n';
                    case 't' -> '\t';
                    case 'r' -> '\r';
                    case 'b' -> '\b';
                    case 'f' -> '\f';
                    default -> escaped;
                });
            }
            at++;
            return out.toString();
        }

        private Object word(final String word, final Object value) {
            assertThat(text.startsWith(word, at)).as("JSON word at " + at).isTrue();
            at += word.length();
            return value;
        }

        private Object number() {
            final int start = at;
            while (at < text.length() && "+-0123456789.eE".indexOf(text.charAt(at)) >= 0) {
                at++;
            }
            final String number = text.substring(start, at);
            // two returns, not a conditional expression, which would promote the Long to a Double
            if (number.contains(".") || number.contains("e") || number.contains("E")) {
                return Double.parseDouble(number);
            }
            return Long.parseLong(number);
        }

        private void blanks() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
        }
    }

    @FunctionalInterface
    private interface RunnerBody {
        void run(ExecutorService runner) throws Exception;
    }
}
