package dev.marregui.cdb.server;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.server.wire.PgTypes;

import static org.assertj.core.api.Assertions.assertThat;

/// The PostgreSQL wire byte by byte, as no driver sends it: a malformed or unknown message answered and the session
/// ready again, counts and lengths larger than their message refused before anything is sized by them, and a
/// connection silent before or after its startup closed with its place freed.
class PgProtocolTest {

    /// Loopback answers in milliseconds; five seconds only bounds a read from a hung server.
    private static final int READ_TIMEOUT_MILLIS = 5_000;
    /// Short enough that a test waits a fraction of a second for the server to close a silent connection.
    private static final int SHORT_TIMEOUT_MILLIS = 200;
    /// The longest pause between two attempts while freed places are still being released.
    private static final long MAX_BACKOFF_MILLIS = 200;
    private static final int PROTOCOL_3 = 196_608;
    private static final String SELECT = "select 1 x from long_sequence(1)";

    @TempDir
    private Path root;

    private Cdb cdb;

    /// A fresh cdb per test.
    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
    }

    /// Closes the cdb.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// A simple query whose text has no terminator is answered with an error and ReadyForQuery, and the next query
    /// on the same connection runs.
    @Test
    void answersAnUnterminatedQueryAndStaysReady() throws IOException {
        try (PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             Client client = new Client(server.port())) {
            client.startup();
            client.send('Q', "select 1".getBytes(StandardCharsets.UTF_8));
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            client.query(SELECT);
            assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'Z');
        }
    }

    /// Simple-query delimiters inside JSON strings stay in the value, including after an escaped quote.
    @Test
    void simpleQueryKeepsInlineJsonTogether() throws IOException {
        final String sql = "select [\"a\\\"; -- $1\", {\"x\":[1]}], JSON: \"b\\\"; /* $2\"; select 7";
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.query(sql);
            assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'T', 'D', 'C', 'Z');
        }
    }

    /// Portal Describe reports the cast type even when Execute will reject the bound text.
    @Test
    void describesTimestampCastBeforeExecutingIt() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("select ($1)::TIMESTAMP", PgTypes.VARCHAR);
            client.bind("invalid");
            client.describe('P', "");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.TIMESTAMP);

            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            assertThat(client.errorMessage()).contains("cannot parse timestamp [value=invalid]");
            assertThat(client.errorPosition()).isPositive();
        }
    }

    /// A declared BIGINT gives the same column type and accepts a SQL NULL and a non-NULL Bind on one statement.
    @Test
    void preservesDeclaredTypeOfBoundNull() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("select $1 as n union all select 42", PgTypes.INT8);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.INT8);

            for (final String value : new String[] {null, "7"}) {
                client.bind(value);
                client.describe('P', "");
                client.execute();
                client.sync();
                assertThat(client.untilReady()).containsExactly('2', 'T', 'D', 'D', 'C', 'Z');
                assertThat(client.columnOids()).containsExactly(PgTypes.INT8);
                assertThat(client.rows).containsExactlyInAnyOrder(value, "42");
            }
        }
    }

    /// An empty text parameter and an empty string have the same expression key during Describe.
    @Test
    void describesDistinctEmptyTextParameter() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("select distinct $1 as v order by ''", PgTypes.VARCHAR);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.VARCHAR);

            client.bind("");
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'T', 'D', 'C', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.VARCHAR);
            assertThat(client.rows).containsExactly("");
        }
    }

    /// An explicit cast makes a declared NULL and an ordinary NULL the same selected expression.
    @ParameterizedTest
    @ValueSource(strings = {
        "select distinct null::double as v order by $1::double",
        """
        select distinct (select first((null)::double) from json_each('[1]')) as v
        order by (select first($1::double) from json_each('[1]'))
        """,
        """
        select distinct (select first(cast((null) as double)) from json_each('[1]')) as v
        order by (select first(cast($1 as double)) from json_each('[1]'))
        """
    })
    void ordersDistinctCastOfDeclaredNull(final String sql) throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse(sql, PgTypes.INT8);
            client.bind(null);
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'T', 'D', 'C', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.FLOAT8);
            assertThat(client.rows).hasSize(1).containsNull();
        }
    }

    /// Arrow predicates treat a bound SQL NULL like a written SQL NULL when matching subqueries.
    @Test
    void ordersDistinctSubqueryWithArrowNull() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("""
                    select distinct (select count() from json_each('[1]')
                                     where json_any([null,7], x => x = (null))) as v
                    order by (select count() from json_each('[1]')
                              where json_any([null,7], x => x = $1))
                    """, PgTypes.INT8);
            client.bind(null);
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'T', 'D', 'C', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.INT8);
            assertThat(client.rows).containsExactly("0");
        }
    }

    /// Null predicates match their selected expression even when the operand carries a Bind type.
    @ParameterizedTest
    @ValueSource(strings = {"is null", "is not null"})
    void ordersDistinctSubqueryWithNullPredicate(final String predicate) throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("""
                    select distinct (select count() from json_each('[1]') where (null) %1$s) as v
                    order by (select count() from json_each('[1]') where $1 %1$s)
                    """.formatted(predicate), PgTypes.INT8);
            client.bind(null);
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'T', 'D', 'C', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.INT8);
            assertThat(client.rows).containsExactly("is null".equals(predicate) ? "1" : "0");
        }
    }

    /// Binding resolves the declared and ordinary NULLs to the same type in a comparison and a grouping key.
    @Test
    void matchesExpressionsWithTheSameResolvedNullType() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("select distinct 42 = (null) as v order by 42 = $1", PgTypes.INT8);
            client.bind(null);
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'T', 'D', 'C', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.BOOL);
            assertThat(client.rows).containsExactly("f");

            client.parse("select x + (null), count() from (select 42 as x) group by x + $1", PgTypes.INT8);
            client.bind(null);
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'T', 'D', 'C', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.INT8, PgTypes.INT8);
        }
    }

    /// Describing a prepared time filter never evaluates its timestamp bounds using a placeholder value.
    @Test
    void describesUnboundNumericCastWithoutPruning() throws IOException {
        cdb.run("create table readings (ts timestamp) timestamp(ts) partition by day");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("""
                    select ts from readings
                    where ts >= dateadd('y', 999998030, ($1)::timestamp_ns::timestamp)
                    """, PgTypes.INT8);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.TIMESTAMP);

            client.bind("-31536000000000000");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'C', 'Z');
        }
    }

    /// EXPLAIN describes its text column before the partition bound is evaluated.
    @Test
    void describesExplainWithUnboundPartitionCutoff() throws IOException {
        cdb.run("create table readings (ts timestamp) timestamp(ts) partition by day");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("explain alter table readings drop partition where ts < $1::timestamp", PgTypes.VARCHAR);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.VARCHAR);

            client.bind("2026-06-01");
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).startsWith('2', 'T', 'D').endsWith('C', 'Z').doesNotContain('E');
            assertThat(client.columnOids()).containsExactly(PgTypes.VARCHAR);
        }
    }

    /// The sequence's column is known before its length can be converted.
    @Test
    void describesSequenceBeforeConvertingItsLength() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("select x from long_sequence($1)", PgTypes.VARCHAR);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.INT8);

            client.bind("2");
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'T', 'D', 'D', 'C', 'Z');
            assertThat(client.rows).containsExactly("1", "2");

            client.bind(null);
            client.describe('P', "");
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.INT8);

            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('E', 'Z');
        }
    }

    /// BACKUP has no rows to describe, even when its bound destination will be refused at Execute.
    @Test
    void describesBackupBeforeValidatingDestination() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("backup to $1", PgTypes.VARCHAR);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'n', 'Z');

            client.bind("");
            client.describe('P', "");
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'n', 'Z');

            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('E', 'Z');
        }
    }

    /// Describe checks a write's syntax without planning or executing the write.
    @Test
    void rejectsMalformedWriteDuringPortalDescribe() throws IOException {
        cdb.run("create table readings (note varchar)");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            final String sql = "insert into readings values ($1,)";
            client.parse(sql, PgTypes.VARCHAR);
            client.bind("value");
            client.describe('P', "");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'E', 'Z');
            assertThat(client.errorPosition()).isEqualTo(sql.lastIndexOf(')') + 1);
        }
    }

    /// An INSERT can describe a parameter in a NULL predicate before the client binds SQL NULL.
    @Test
    void describesWriteWithParameterInNullPredicate() throws IOException {
        cdb.run("create table readings (missing boolean)");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("insert into readings values (null is $1)", PgTypes.VARCHAR);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'n', 'Z');

            client.bind(null);
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'n', 'C', 'Z');

            client.bind("invalid");
            client.describe('P', "");
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'n', 'Z');

            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('E', 'Z');

            client.query("select missing from readings");
            assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'Z');
            assertThat(client.rows).containsExactly("t");
        }
    }

    /// Describe rejects SQL that extends the parameter token and positions the error at the suffix.
    @ParameterizedTest
    @ValueSource(strings = {".0", ".0L"})
    void refusesNullPredicateParameterWithSqlSuffix(final String suffix) throws IOException {
        cdb.run("create table readings (missing boolean)");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            final String sql = "insert into readings values (null is $1" + suffix + ')';
            final int position = sql.indexOf('.') + 1;
            client.parse(sql, PgTypes.INT8);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'E', 'Z');
            assertThat(client.errorPosition()).isEqualTo(position);

            for (final String value : new String[] {"7", "-7", null}) {
                client.bind(value);
                client.describe('P', "");
                client.sync();
                assertThat(client.untilReady()).containsExactly('2', 'E', 'Z');
                assertThat(client.errorPosition()).isEqualTo(position);
            }
        }
    }

    /// The row limit never changes the result fields, even when Execute would reject its value.
    @Test
    void describesPortalBeforeEvaluatingLimit() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("select x from long_sequence(3) limit $1", PgTypes.INT8);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.INT8);

            client.bind(null);
            client.describe('P', "");
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.INT8);

            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('E', 'Z');
        }
    }

    /// An ordinary NULL and a declared BIGINT NULL remain different arguments through aggregate planning.
    @ParameterizedTest
    @ValueSource(strings = {
        "select first(null) as ordinary, first($1) as parameter",
        """
        select first((select first((null)) from json_each('[1]'))) as ordinary,
               first((select first($1) from json_each('[1]'))) as parameter
        """
    })
    void distinguishesDeclaredNullFromOrdinaryNullInAggregates(final String sql) throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse(sql, PgTypes.INT8);
            client.describe('S', "prepared");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 't', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.VARCHAR, PgTypes.INT8);
            for (final String value : new String[] {null, "7"}) {
                client.bind(value);
                client.describe('P', "");
                client.execute();
                client.sync();
                assertThat(client.untilReady()).containsExactly('2', 'T', 'D', 'C', 'Z');
                assertThat(client.columnOids()).containsExactly(PgTypes.VARCHAR, PgTypes.INT8);

                client.describe('P', "");
                client.sync();
                assertThat(client.untilReady()).containsExactly('T', 'Z');
                assertThat(client.columnOids()).containsExactly(PgTypes.VARCHAR, PgTypes.INT8);
            }
        }
    }

    /// Simple queries and extended parameters reject a surrogate encoded as UTF-8 rather than silently replacing it.
    @ParameterizedTest
    @ValueSource(strings = {"json", "varchar", "symbol"})
    void refusesInvalidUtf8OnBothTextWritePaths(final String type) throws IOException {
        cdb.run("create table probe (doc " + type + ")");
        final byte[] surrogate = {(byte) 0xed, (byte) 0xa0, (byte) 0x80};
        final String quote = type.equals("json") ? "\"" : "";
        final String prefix = "insert into probe values ('" + quote;
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.send('Q', body(out -> {
                out.writeBytes(prefix);
                out.write(surrogate);
                cstring(out, quote + "')");
            }));
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            assertThat(client.errorMessage()).contains("invalid UTF-8 in PostgreSQL text [offset="
                    + prefix.length() + ']');
            client.send('P', body(out -> {
                cstring(out, "");
                cstring(out, "insert into probe values ($1)");
                out.writeShort(1);
                out.writeInt(PgTypes.TEXT);
            }));
            client.send('B', body(out -> {
                cstring(out, "");
                cstring(out, "");
                out.writeShort(0);
                out.writeShort(1);
                out.writeInt(surrogate.length + 2 * quote.length());
                out.writeBytes(quote);
                out.write(surrogate);
                out.writeBytes(quote);
                out.writeShort(0);
            }));
            client.send('S', new byte[0]);
            assertThat(client.untilReady()).containsExactly('1', 'E', 'Z');
            assertThat(client.errorMessage()).contains("invalid UTF-8 in PostgreSQL text [offset="
                    + quote.length() + ']');
            client.query(SELECT);
            assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'Z');
        }
        assertThat(cdb.run("select doc from probe").rowCount()).isZero();
    }

    /// A message type the server does not take (`F`, a function call) is answered with an error and ReadyForQuery
    /// instead of waiting for a Sync that a simple-mode client never sends.
    @Test
    void answersAnUnknownMessageAndStaysReady() throws IOException {
        try (PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             Client client = new Client(server.port())) {
            client.startup();
            client.send('F', new byte[] {0, 0, 0, 1});
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            client.query(SELECT);
            assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'Z');
        }
    }

    /// A placeholder past the protocol's 65535 parameters (`$70000`) is refused at Parse, the pipeline skipped to its
    /// Sync, and the connection usable after it.
    @Test
    void refusesAPlaceholderOverTheLimit() throws IOException {
        try (PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             Client client = new Client(server.port())) {
            client.startup();
            client.send('P', body(out -> {
                cstring(out, "");
                cstring(out, "select $70000 x from long_sequence(1)");
                out.writeShort(0);
            }));
            client.send('S', new byte[0]);
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            assertThat(client.errorCode()).isEqualTo("42000");
            client.query(SELECT);
            assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'Z');
        }
    }

    /// A Bind whose parameter claims 1e9 bytes, or whose count claims 65535 parameters, in a message that holds a
    /// few is refused as malformed before anything is allocated for it; the connection is usable after its Sync.
    @Test
    void refusesABindLongerThanItsMessage() throws IOException {
        try (PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             Client client = new Client(server.port())) {
            client.startup();
            client.send('P', body(out -> {
                cstring(out, "");
                cstring(out, "select $1 x from long_sequence(1)");
                out.writeShort(0);
            }));
            client.send('B', body(out -> {
                cstring(out, "");
                cstring(out, "");
                out.writeShort(0);
                out.writeShort(1);
                out.writeInt(1_000_000_000);
                out.writeShort(0);
            }));
            client.send('S', new byte[0]);
            assertThat(client.untilReady()).containsExactly('1', 'E', 'Z');
            assertThat(client.errorCode()).isEqualTo("08P01");
            client.send('B', body(out -> {
                cstring(out, "");
                cstring(out, "");
                out.writeShort(0);
                out.writeShort(0xFFFF);
                out.writeInt(-1);
            }));
            client.send('S', new byte[0]);
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            assertThat(client.errorCode()).isEqualTo("08P01");
            client.query(SELECT);
            assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'Z');
        }
    }

    /// Every place taken by a connection that never sends its startup packet is freed at the startup timeout: the
    /// server closes each, and a connection after them is served.
    @Test
    void closesConnectionsSilentBeforeTheirStartup() throws IOException, InterruptedException {
        try (PgServer server = start(SHORT_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS)) {
            final List<Client> silent = new ArrayList<>();
            try {
                for (int i = 0; i < PgServer.MAX_CONNECTIONS; i++) {
                    silent.add(new Client(server.port()));
                }
                for (final Client client : silent) {
                    assertThat(client.read()).isEqualTo(-1);
                }
            } finally {
                closeAll(silent);
            }
            assertServedEventually(server.port());
        }
    }

    /// Every started connection that then sends nothing is closed at the idle timeout and its place freed: a
    /// connection after them is served.
    @Test
    void closesStartedConnectionsIdleTooLong() throws IOException, InterruptedException {
        try (PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, SHORT_TIMEOUT_MILLIS)) {
            final List<Client> idle = new ArrayList<>();
            try {
                for (int i = 0; i < PgServer.MAX_CONNECTIONS; i++) {
                    final Client client = new Client(server.port());
                    idle.add(client);
                    client.startup();
                }
                for (final Client client : idle) {
                    assertThat(client.read()).isEqualTo(-1);
                }
            } finally {
                closeAll(idle);
            }
            assertServedEventually(server.port());
        }
    }

    private PgServer start(final int startupTimeoutMillis, final int idleTimeoutMillis) {
        return PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null,
                startupTimeoutMillis, idleTimeoutMillis, Limits.QUERY_DEADLINE_MILLIS, Limits.MAX_ROWS);
    }

    // a connection served end to end; the server closes a connection before it releases its place, so a client
    // that saw the close may be early, and tries again with backoff until the read timeout
    private static void assertServedEventually(final int port) throws IOException, InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READ_TIMEOUT_MILLIS);
        long backoffMillis = 10;
        while (true) {
            try (Client client = new Client(port)) {
                if (client.started()) {
                    client.query(SELECT);
                    assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'Z');
                    return;
                }
            }
            assertThat(System.nanoTime() - deadline).as("served before the deadline").isNegative();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(backoffMillis));
            backoffMillis = Math.min(backoffMillis * 2, MAX_BACKOFF_MILLIS);
        }
    }

    // every client closed, the first failure thrown with the others suppressed on it
    private static void closeAll(final List<Client> clients) throws IOException {
        IOException failure = null;
        for (final Client client : clients) {
            try {
                client.close();
            } catch (final IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static byte[] body(final Body body) throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            body.write(out);
        }
        return bytes.toByteArray();
    }

    private static void cstring(final DataOutputStream out, final String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.writeByte(0);
    }

    /// Writes a message body.
    @FunctionalInterface
    private interface Body {

        void write(DataOutputStream out) throws IOException;
    }

    /// One connection that writes messages as given and reads the server's back by type, keeping the fields of the
    /// last ErrorResponse.
    private static final class Client implements AutoCloseable {

        private final DataInputStream in;
        private final DataOutputStream out;
        private final Socket socket;
        private final List<String> rows = new ArrayList<>();
        private Map<Character, String> error = Map.of();
        private byte[] description;

        Client(final int port) throws IOException {
            socket = new Socket(InetAddress.getLoopbackAddress(), port);
            try {
                socket.setSoTimeout(READ_TIMEOUT_MILLIS);
                in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            } catch (final IOException | RuntimeException e) {
                socket.close();
                throw e;
            }
        }

        void startup() throws IOException {
            assertThat(started()).as("served").isTrue();
        }

        // protocol 3.0 with a user, then the greeting read up to its ReadyForQuery; false when the server closed
        // the connection unanswered
        boolean started() throws IOException {
            final byte[] parameters = body(body -> {
                cstring(body, "user");
                cstring(body, "admin");
                body.writeByte(0);
            });
            out.writeInt(8 + parameters.length);
            out.writeInt(PROTOCOL_3);
            out.write(parameters);
            out.flush();
            final int first = in.read();
            if (first < 0) {
                return false;
            }
            assertThat(messages(first)).startsWith('R').endsWith('Z');
            return true;
        }

        void query(final String sql) throws IOException {
            send('Q', body(body -> cstring(body, sql)));
        }

        void parse(final String sql, final int oid) throws IOException {
            send('P', body(body -> {
                cstring(body, "prepared");
                cstring(body, sql);
                body.writeShort(1);
                body.writeInt(oid);
            }));
        }

        void bind(final String text) throws IOException {
            send('B', body(body -> {
                cstring(body, "");
                cstring(body, "prepared");
                body.writeShort(0);
                body.writeShort(1);
                if (text == null) {
                    body.writeInt(-1);
                } else {
                    final byte[] value = text.getBytes(StandardCharsets.UTF_8);
                    body.writeInt(value.length);
                    body.write(value);
                }
                body.writeShort(0);
            }));
        }

        void describe(final char kind, final String name) throws IOException {
            send('D', body(body -> {
                body.writeByte(kind);
                cstring(body, name);
            }));
        }

        void execute() throws IOException {
            send('E', body(body -> {
                cstring(body, "");
                body.writeInt(0);
            }));
        }

        void sync() throws IOException {
            send('S', new byte[0]);
        }

        List<Integer> columnOids() throws IOException {
            try (final DataInputStream data = new DataInputStream(new ByteArrayInputStream(description))) {
                final int count = data.readUnsignedShort();
                final List<Integer> oids = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    while (data.readUnsignedByte() != 0) {
                        // The label ends with a zero byte.
                    }
                    data.skipNBytes(Integer.BYTES + Short.BYTES);
                    oids.add(data.readInt());
                    data.skipNBytes(Short.BYTES + Integer.BYTES + Short.BYTES);
                }
                return oids;
            }
        }

        void send(final char type, final byte[] body) throws IOException {
            out.writeByte(type);
            out.writeInt(body.length + 4);
            out.write(body);
            out.flush();
        }

        // the next byte from the server, -1 once it closed the connection
        int read() throws IOException {
            return in.read();
        }

        // the types of the messages up to and including the next ReadyForQuery
        List<Character> untilReady() throws IOException {
            return messages(in.read());
        }

        String errorCode() {
            return error.get('C');
        }

        String errorMessage() {
            return error.get('M');
        }

        int errorPosition() {
            return Integer.parseInt(error.get('P'));
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }

        // the messages from the one whose type byte was read as `first` up to and including the next ReadyForQuery
        private List<Character> messages(final int first) throws IOException {
            final List<Character> types = new ArrayList<>();
            rows.clear();
            description = null;
            int type = first;
            while (true) {
                assertThat(type).as("message type").isNotNegative();
                final byte[] body = in.readNBytes(in.readInt() - 4);
                types.add((char) type);
                if (type == 'E') {
                    error = fields(body);
                } else if (type == 'T') {
                    description = body;
                } else if (type == 'D') {
                    try (final DataInputStream data = new DataInputStream(new ByteArrayInputStream(body))) {
                        if (data.readUnsignedShort() == 1) {
                            final int size = data.readInt();
                            rows.add(size < 0 ? null : new String(data.readNBytes(size), StandardCharsets.UTF_8));
                        }
                    }
                }
                if (type == 'Z') {
                    return types;
                }
                type = in.read();
            }
        }

        private static Map<Character, String> fields(final byte[] body) {
            final Map<Character, String> fields = new HashMap<>();
            int at = 0;
            while (at < body.length && body[at] != 0) {
                final char code = (char) body[at++];
                int end = at;
                while (body[end] != 0) {
                    end++;
                }
                fields.put(code, new String(body, at, end - at, StandardCharsets.UTF_8));
                at = end + 1;
            }
            return fields;
        }
    }
}
