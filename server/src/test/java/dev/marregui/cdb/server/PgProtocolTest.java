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
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.entry.Engine;
import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.server.wire.Metrics;
import dev.marregui.cdb.internal.server.wire.PgOutput;
import dev.marregui.cdb.internal.server.wire.PgTypes;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The PostgreSQL wire byte by byte, as no driver sends it: a malformed or unknown message answered and the session
/// ready again, counts and lengths larger than their message refused before anything is sized by them, and a
/// connection silent before or after its startup closed with its place freed.
class PgProtocolTest {

    /// Loopback answers in milliseconds; five seconds only bounds a read from a hung server.
    private static final int READ_TIMEOUT_MILLIS = 5_000;
    /// 40,000 parameters planned once took more than 5 s on a slow machine, and over 20 s with a plan for each.
    private static final int MANY_PARAMETERS_TIMEOUT_MILLIS = 15_000;
    /// Short enough that a test waits a fraction of a second for the server to close a silent connection.
    private static final int SHORT_TIMEOUT_MILLIS = 200;
    /// The longest pause between two attempts while freed places are still being released.
    private static final long MAX_BACKOFF_MILLIS = 200;
    private static final int PROTOCOL_3 = 196_608;
    private static final String SELECT = "select 1 x from long_sequence(1)";
    /// About 50 MB of answer, more than the sockets' buffers take, from rows that hold about 16 MB.
    private static final String LONG_ANSWER = "select x, x a, x b from long_sequence(900000)";
    /// The body of an Execute of the unnamed portal for two rows.
    private static final byte[] FETCH_TWO = {0, 0, 0, 0, 2};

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
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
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

    /// Portal Describe reports the cast type even when Execute will reject the bound text; the portal lives past the
    /// Sync between them inside a transaction.
    @Test
    void describesTimestampCastBeforeExecutingIt() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.query("begin");
            client.untilReady();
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
            assertThat(client.rows).hasSize(1).containsOnlyNulls();

            client.parse("select x + (null), count() from (select 42 as x) group by x + $1", PgTypes.INT8);
            client.bind(null);
            client.describe('P', "");
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'T', 'D', 'C', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.INT8, PgTypes.INT8);
        }
    }

    /// Describing a prepared time filter never evaluates its timestamp bounds using a placeholder value: the bound is
    /// in the last year a TIMESTAMP holds, one year later it is out of range.
    @Test
    void describesUnboundNumericCastWithoutPruning() throws IOException {
        cdb.run("create table readings (ts timestamp) timestamp(ts) partition by day");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("""
                    select ts from readings
                    where ts >= dateadd('y', 292278, ($1)::timestamp_ns::timestamp)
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

    /// An ordinary NULL and a declared BIGINT NULL remain different arguments through aggregate planning, also when the
    /// portal is described again after a Sync inside a transaction.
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
            client.query("begin");
            client.untilReady();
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
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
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
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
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

    /// A parameter in the binary format whose type the client leaves open is bytes where the statement takes a
    /// BINARY, whatever they are.
    @ParameterizedTest
    @ValueSource(strings = {"$1", "$1::BYTEA"})
    void anUntypedBinaryParameterIsBytesWhereOneGoes(final String parameter) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        final List<byte[]> values = List.of(new byte[] {65, 66}, new byte[0], new byte[] {(byte) 0xde, 0, -1},
                "\\xde00ad".getBytes(StandardCharsets.UTF_8));
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("INSERT INTO raw (ts, b) VALUES (now(), " + parameter + ')', 0);
            for (final byte[] value : values) {
                client.bindBinary(value);
                client.execute();
            }
            client.sync();
            final List<Character> answer = client.untilReady();
            assertThat(answer).as(() -> client.error.toString())
                    .containsExactly('1', '2', 'C', '2', 'C', '2', 'C', '2', 'C', 'Z');
        }
        final CdbResult rows = cdb.run("SELECT b FROM raw ORDER BY ts");
        for (int i = 0; i < values.size(); i++) {
            assertThat(rows.getBinary(i, 0)).containsExactly(values.get(i));
        }
    }

    /// A statement kept across changes of its table reads each value by the column's type at that Bind.
    @Test
    void anUntypedBinaryParameterFollowsItsColumn() throws IOException {
        final byte[] value = "\\x41".getBytes(StandardCharsets.UTF_8);
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("INSERT INTO raw (ts, b) VALUES (now(), $1)", 0);
            client.bindBinary(value);
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as("no table yet").contains('E');

            for (final String type : List.of("BINARY", "VARCHAR", "BINARY")) {
                cdb.run("DROP TABLE IF EXISTS raw");
                cdb.run("CREATE TABLE raw (ts TIMESTAMP, b " + type + ") TIMESTAMP(ts) PARTITION BY DAY");
                client.bindBinary(value);
                client.execute();
                client.sync();
                assertThat(client.untilReady()).as(type).containsExactly('2', 'C', 'Z');
                final CdbResult rows = cdb.run("SELECT b FROM raw");
                assertThat(type.equals("BINARY") ? rows.getBinary(0, 0)
                        : rows.getText(0, 0).getBytes(StandardCharsets.UTF_8)).as(type).containsExactly(value);
            }
        }
    }

    /// Each of several parameters without a type is read by its own place, whatever the others are, and a value that
    /// looks like the hex form keeps its own bytes.
    @ParameterizedTest
    @ValueSource(strings = {"$2", "$2::BYTEA"})
    void untypedParametersAreReadEachByItsPlace(final String parameter) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        final byte[] ts = "2026-01-01T00:00:00Z".getBytes(StandardCharsets.UTF_8);
        final List<byte[]> values = List.of(new byte[] {(byte) 0xde, -83, -1}, new byte[] {65, 66}, new byte[0],
                new byte[] {0}, "it's $1".getBytes(StandardCharsets.UTF_8),
                "\\x4142".getBytes(StandardCharsets.UTF_8), ts);
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            for (final byte[] value : values) {
                client.query("DELETE FROM raw");
                client.untilReady();
                client.parse("INSERT INTO raw (ts, b, s) VALUES ($1, " + parameter + ", $3)", 0);
                client.bindBinary(ts, value, ts);
                client.execute();
                client.sync();
                assertThat(client.untilReady()).as(() -> client.error.toString()).containsExactly('1', '2', 'C', 'Z');
                final CdbResult row = cdb.run("SELECT b, s FROM raw");
                assertThat(row.getBinary(0, 0)).containsExactly(value);
                assertThat(row.getText(0, 1)).isEqualTo("2026-01-01T00:00:00Z");

                client.parse("SELECT count() FROM raw WHERE b = $1 AND s = $2 LIMIT 5", 0);
                client.bindBinary(value, ts);
                client.describe('P', "");
                client.execute();
                client.sync();
                assertThat(client.untilReady()).as(() -> client.error.toString())
                        .containsExactly('1', '2', 'T', 'D', 'C', 'Z');
                assertThat(client.rows).last().isEqualTo("1");
            }
        }
    }

    /// Wherever an expression takes a BINARY, a parameter without a type is its own bytes.
    @ParameterizedTest
    @ValueSource(strings = {"coalesce(b, decode('', 'hex')) || $1", "coalesce(NULL::BINARY, $1)",
            "CASE WHEN ts IS NULL THEN b ELSE $1 END", "concat($1, b)", "CASE ts WHEN NULL THEN b ELSE $1 END",
            "lag(b, 1, $1) OVER (ORDER BY ts)", "CAST($1 AS BINARY)"})
    void anUntypedParameterIsBytesInAnExpression(final String expression) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO raw VALUES ('2026-01-01T00:00:00Z', NULL), "
                + "('2026-01-01T00:00:01Z', decode('', 'hex'))");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            for (final String value : List.of("AB", "\\x4142")) {
                client.parse("SELECT encode(" + expression + ", 'hex') FROM raw ORDER BY ts LIMIT 1", 0);
                client.bindBinary(value.getBytes(StandardCharsets.UTF_8));
                client.execute();
                client.sync();
                assertThat(client.untilReady()).as(() -> client.error.toString())
                        .containsExactly('1', '2', 'D', 'C', 'Z');
                assertThat(client.rows).last()
                        .isEqualTo(HexFormat.of().formatHex(value.getBytes(StandardCharsets.UTF_8)));
            }
        }
    }

    /// Bytes that spell the hex form of another value are told from it by their position, whether that value is a
    /// constant, a typed parameter or no text at all.
    @Test
    void anUntypedParameterIsKnownByItsPosition() throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        final byte[] spelled = "\\xff".getBytes(StandardCharsets.UTF_8);
        final byte[] one = {-1};
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("INSERT INTO raw VALUES (0, $1), (1, '\\xff'), (2, $2), (3, '\\xff'::BYTEA), (4, $1),"
                    + " (5, $3)", 0);
            client.bindBinary(spelled, one, new byte[0]);
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as(() -> client.error.toString()).containsExactly('1', '2', 'C', 'Z');

            // no other text is taken for a parameter that says the same
            client.parse("INSERT INTO raw VALUES (6, $1), (7, 'on')", 0);
            client.bindBinary("on".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'E', 'Z');
            assertThat(client.error.get('M')).contains("without the \\x");
        }
        final CdbResult rows = cdb.run("SELECT b FROM raw ORDER BY ts");
        final List<byte[]> expected = List.of(spelled, one, one, one, spelled, new byte[0]);
        assertThat(rows.rowCount()).isEqualTo(expected.size());
        for (int i = 0; i < expected.size(); i++) {
            assertThat(rows.getBinary(i, 0)).as("row %d", i).containsExactly(expected.get(i));
        }
    }

    /// A text the statement makes of the parameter is that text from there on, so a cast of it reads the hex form.
    @ParameterizedTest
    @ValueSource(strings = {"$1::VARCHAR", "$1::SYMBOL", "lower($1)", "coalesce($1, '')", "($1 || '')",
            "concat($1, '')", "CASE WHEN true THEN $1 ELSE '' END"})
    void aTextMadeOfAParameterIsNoLongerItsBytes(final String made) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("INSERT INTO raw VALUES (now(), " + made + "::BYTEA)", 0);
            client.bindBinary("\\x4142".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as(() -> client.error.toString()).containsExactly('1', '2', 'C', 'Z');
        }
        assertThat(cdb.run("SELECT b FROM raw").getBinary(0, 0)).containsExactly(65, 66);
    }

    /// In a JSON lambda, a table's name, a partition's and a generated column's path, a parameter without a type is
    /// its text, and bytes that are no text are refused before anything changes.
    @Test
    void aParameterOutsideTheExpressionsIsItsText() throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, j JSON) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO raw VALUES (0, '[\"keep\"]'), (1, '[\"other\"]')");
        final byte[] noText = {'c', 'a', 'f', (byte) 0xe9};
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            for (final String sql : List.of("DELETE FROM raw WHERE json_all(j, x => x != $1)",
                    "CREATE TABLE g (ts TIMESTAMP, j JSON, k VARCHAR GENERATED ALWAYS AS (j ->> $1) STORED)"
                            + " TIMESTAMP(ts) PARTITION BY DAY",
                    "SELECT count() FROM $1", "CREATE TABLE $1 (ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY")) {
                client.parse(sql, 0);
                client.bindBinary(noText);
                client.execute();
                client.sync();
                assertThat(client.untilReady()).as(sql).containsExactly('1', '2', 'E', 'Z');
            }
            assertThat(cdb.tables()).containsExactly("raw");
            assertThat(cdb.run("SELECT * FROM raw").rowCount()).isEqualTo(2);

            client.parse("DELETE FROM raw WHERE json_all(j, x => x != $1)", 0);
            client.bindBinary("keep".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.parse("CREATE TABLE $1 (ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY", 0);
            client.bindBinary("made".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.parse("SELECT count() FROM $1", 0);
            client.bindBinary("raw".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as(() -> client.error.toString())
                    .containsExactly('1', '2', 'C', '1', '2', 'C', '1', '2', 'D', 'C', 'Z');
            assertThat(client.rows).containsExactly("1");
        }
        assertThat(cdb.run("SELECT j FROM raw").getText(0, 0)).contains("keep");
        assertThat(cdb.tables()).containsExactly("made", "raw");
    }

    /// Two calls that differ only in a parameter and a constant that says the same are two calls.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT encode(first(coalesce(b, $1)), 'hex') || encode(first(coalesce(b, '\\x4142')), 'hex') FROM raw",
            "SELECT encode(x, 'hex') || encode(y, 'hex') FROM (SELECT lag(b, 1, $1) OVER (ORDER BY ts) AS x,"
                    + " lag(b, 1, '\\x4142') OVER (ORDER BY ts) AS y FROM raw)"})
    void aParameterAndAConstantThatSaysTheSameStayApart(final String sql) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO raw VALUES (0, NULL)");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse(sql, 0);
            client.bindBinary("\\x4142".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as(() -> client.error.toString()).containsExactly('1', '2', 'D', 'C', 'Z');
            assertThat(client.rows).last().isEqualTo("5c7834313432" + "4142");
        }
    }

    /// Two expressions of different parameters stay two, whatever the values hold.
    @Test
    void aParametersValueDoesNotRunIntoTheExpression() throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, s VARCHAR, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO raw VALUES (0, 'x', 1), (1, 'x', 2)");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("SELECT max(concat($1)) || '|' || max(concat($2, s)) FROM raw", 0);
            client.bindBinary("a, s".getBytes(StandardCharsets.UTF_8), "a".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.parse("SELECT count_if(s = $1) || '|' || count_if(s = $2 OR n > 0) FROM raw", 0);
            client.bindBinary("a or n > 0".getBytes(StandardCharsets.UTF_8), "a".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.parse("SELECT max(concat($1)) || '|' || max(concat($2, s)) FROM raw", 0);
            client.bindBinary("a', s, '".getBytes(StandardCharsets.UTF_8), "a".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as(() -> client.error.toString())
                    .containsExactly('1', '2', 'D', 'C', '1', '2', 'D', 'C', '1', '2', 'D', 'C', 'Z');
            assertThat(client.rows).containsExactly("a, s|ax", "0|2", "a', s, '|ax");
        }
    }

    /// An expression of a parameter and the same one of a constant that says the same are one, as they are for a
    /// parameter in the text format; a text that only starts as a hex form does is such a text.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT concat(s, '%s') FROM raw GROUP BY concat(s, $1)",
            "SELECT concat(s, $1) FROM raw GROUP BY concat(s, '%s')",
            "SELECT concat(s, $1) FROM raw GROUP BY concat(s, $1) ORDER BY concat(s, '%s')",
            "SELECT concat(s, $1) FROM raw GROUP BY 1 HAVING concat(s, '%s') != 'q'",
            "SELECT DISTINCT concat(s, $1) FROM raw ORDER BY concat(s, '%s')",
            "SELECT concat(s, (SELECT max(concat('%s')) FROM json_each('[1]'::JSON) e)) FROM raw"
                    + " GROUP BY concat(s, (SELECT max(concat($1)) FROM json_each('[1]'::JSON) e))"})
    void aParameterIsTheConstantThatSaysTheSame(final String sql) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO raw VALUES (0, 'a'), (1, 'a')");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            for (final String value : List.of("x", "\\xyz", "\\x414")) {
                client.rows.clear();
                client.parse(sql.formatted(value), 0);
                client.bindBinary(value.getBytes(StandardCharsets.UTF_8));
                // Describe is what refused two texts for one expression
                client.describe('P', "");
                client.execute();
                client.sync();
                assertThat(client.untilReady()).as(() -> client.error.toString())
                        .containsExactly('1', '2', 'T', 'D', 'C', 'Z');
                assertThat(client.rows).containsExactly('a' + value);
            }
        }
    }

    /// The operand of a CASE is a text or bytes for each WHEN on its own, so bytes that are no text are refused
    /// beside a text also where another WHEN took them.
    @Test
    void aCaseOperandIsReadForEachWhen() throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO raw VALUES (0, NULL, '\\x636166e9'), (1, NULL, 'AB'), (2, decode('4142', 'hex'), 'q')");
        final String sql = "DELETE FROM raw WHERE CASE $1 WHEN b THEN false WHEN s THEN true ELSE false END";
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse(sql, 0);
            client.bindBinary(new byte[] {'c', 'a', 'f', (byte) 0xe9});
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'E', 'Z');
            assertThat(client.error.get('M')).contains("could not read parameter [parameter=1");
            assertThat(cdb.run("SELECT * FROM raw").rowCount()).isEqualTo(3);

            client.parse(sql, 0);
            client.bindBinary("AB".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as(() -> client.error.toString()).containsExactly('1', '2', 'C', 'Z');
        }
        final CdbResult left = cdb.run("SELECT s FROM raw ORDER BY ts");
        assertThat(left.rowCount()).isEqualTo(2);
        assertThat(left.getText(1, 0)).isEqualTo("q");
    }

    /// A parameter used twice is one expression, in a group key and in the select list, and a plan made again
    /// after a refused one is not refused for it.
    @Test
    void aParameterUsedTwiceIsOneExpression() throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO raw VALUES (0, NULL), (1, NULL)");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            for (final byte[] value : List.of("AB".getBytes(StandardCharsets.UTF_8), new byte[] {-1, 1})) {
                client.parse("SELECT encode(coalesce(b, $1), 'hex') || '=' || count()::VARCHAR FROM raw"
                        + " GROUP BY encode(coalesce(b, $1), 'hex')", 0);
                client.bindBinary(value);
                client.describe('P', "");
                client.execute();
                client.sync();
                assertThat(client.untilReady()).as(() -> client.error.toString())
                        .containsExactly('1', '2', 'T', 'D', 'C', 'Z');
                assertThat(client.rows).last().isEqualTo(HexFormat.of().formatHex(value) + "=2");
            }
        }
    }

    /// A JSON or a text that starts as an array's text does is not read as one where it is cast on to a text.
    @ParameterizedTest
    @ValueSource(strings = {"'{\"a\":1}'::JSON::VARCHAR", "'{\"a\":1}'::VARCHAR::SYMBOL"})
    void aTextCastTwiceIsNoArray(final String value) throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.query("SELECT " + value);
            assertThat(client.untilReady()).as(() -> client.error.toString()).containsExactly('T', 'D', 'C', 'Z');
            assertThat(client.rows).last().isEqualTo("{\"a\":1}");
        }
    }

    /// A zero byte in a parameter, whose text names the column, does not cut the name: the type after it is right.
    @Test
    void aZeroByteDoesNotCutAColumnsName() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("SELECT $1::BYTEA", 0);
            client.bindBinary(new byte[] {8, 0, 1});
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as(() -> client.error.toString()).containsExactly('1', '2', 'D', 'C', 'Z');
            assertThat(client.rows).last().isEqualTo("\\x080001");

            client.bindBinary(new byte[] {8, 0, 1});
            client.describe('P', "");
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'T', 'Z');
            assertThat(client.columnOids()).containsExactly(PgTypes.BYTEA);
        }
    }

    /// A view keeps its query's text, so a parameter in it is refused by its place, also by a client that runs the
    /// statement without a Describe; no view is made.
    @ParameterizedTest
    @ValueSource(strings = {"5", "-5"})
    void aViewWithAParameterIsRefusedWithoutADescribe(final String value) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        final String sql = "CREATE MATERIALIZED VIEW v AS SELECT ts, count() c FROM raw WHERE n > $1 SAMPLE BY 1h";
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse(sql, 20);
            client.bind(value);
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'E', 'Z');
            assertThat(client.errorMessage()).startsWith("cannot create a materialized view with a parameter: write its"
                    + " value [view=v, position=");
            assertThat(client.errorPosition()).isEqualTo(sql.indexOf("$1") + 1);
        }
        assertThatThrownBy(() -> cdb.run("SELECT * FROM v")).isInstanceOf(CdbException.class);
    }

    /// A failure that is not a parameter's says nothing of one that is no text.
    @Test
    void anotherFailureDoesNotBlameTheParameter() throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("INSERT INTO raw (ts, b, nosuch) VALUES (0, $1, 1)", 0);
            client.bindBinary(new byte[] {-1});
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'E', 'Z');
            assertThat(client.error.get('M')).contains("nosuch").doesNotContain("parameter");
        }
    }

    /// Bytes that are no UTF-8 are refused where a text goes, by the parameter's number, and nothing is stored.
    @ParameterizedTest
    @ValueSource(strings = {"$1", "$1::VARCHAR", "CAST($1 AS SYMBOL)", "coalesce($1, 'x')", "($1 || $1)::VARCHAR",
            "concat($1, 'x')", "(CASE WHEN true THEN $1 END)::VARCHAR", "lower($1)", "$1::VARCHAR::VARCHAR"})
    void bytesThatAreNoTextAreRefusedAsOne(final String value) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("INSERT INTO raw VALUES (now(), " + value + ')', 0);
            client.bindBinary(new byte[] {'c', 'a', 'f', (byte) 0xe9});
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'E', 'Z');
            assertThat(client.error.get('M'))
                    .contains("could not read parameter [parameter=1, error=refuse invalid UTF-8");
        }
        assertThat(cdb.run("SELECT * FROM raw").rowCount()).isZero();
    }

    /// The statement is planned once however many parameters it has: 40,000 of them pass well inside the read timeout,
    /// where a plan for each took over 20 s, and so do values that spell a hex form.
    @ParameterizedTest
    @CsvSource({"BINARY,value ", "BINARY,\\x", "VARCHAR,value "})
    void manyUntypedParametersArePlannedOnce(final String type, final String start) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b " + type + ") TIMESTAMP(ts) PARTITION BY DAY");
        final byte[][] values = new byte[40_000][];
        final StringBuilder sql = new StringBuilder("INSERT INTO raw VALUES ");
        for (int i = 0; i < values.length; i++) {
            values[i] = (start + i).getBytes(StandardCharsets.UTF_8);
            sql.append(i == 0 ? "" : ", ").append("(now(), $").append(i + 1).append(')');
        }
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.socket.setSoTimeout(MANY_PARAMETERS_TIMEOUT_MILLIS);
            client.parse(sql.toString(), 0);
            client.bindBinary(values);
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as(() -> client.error.toString()).containsExactly('1', '2', 'C', 'Z');
        }
        assertThat(cdb.run("SELECT * FROM raw", values.length + 1).rowCount()).isEqualTo(values.length);
    }

    /// A constant or a parameter that is no UUID, array or BINARY fails the statement that casts it to one, so a
    /// DELETE does not take it for NULL and remove the rows without a value.
    @ParameterizedTest
    @CsvSource({"UUID, typo", "BINARY, typo", "LONG[], typo", "DOUBLE[], '[1.0, x]'"})
    void anUnreadableConstantDeletesNothing(final String type, final String text) throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, v " + type + ") TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO raw VALUES (0, NULL)");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.query("DELETE FROM raw WHERE v = '" + text + "'::" + type);
            assertThat(client.untilReady()).containsExactly('E', 'Z');

            client.parse("DELETE FROM raw WHERE v = $1::" + type, 0);
            client.bindBinary(text.getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.sync();
            // any bytes are a BINARY, so the parameter is a value there and matches no row
            assertThat(client.untilReady()).containsExactly('1', '2', "BINARY".equals(type) ? 'C' : 'E', 'Z');
        }
        assertThat(cdb.run("SELECT * FROM raw").rowCount()).isEqualTo(1);
    }

    /// A parameter declared as JSON whose value is `null` is NULL as an array.
    @Test
    void aJsonNullParameterIsANullArray() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            // the OID of json
            client.parse("SELECT $1::DOUBLE[] IS NULL", 114);
            client.bindBinary("null".getBytes(StandardCharsets.UTF_8));
            client.execute();
            client.sync();
            assertThat(client.untilReady()).as(() -> client.error.toString()).containsExactly('1', '2', 'D', 'C', 'Z');
            assertThat(client.rows).last().isEqualTo("t");
        }
    }

    /// The same parameter in a VARCHAR's place stays a text.
    @Test
    void anUntypedBinaryParameterIsTextElsewhere() throws IOException {
        cdb.run("CREATE TABLE raw (ts TIMESTAMP, b BINARY, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.parse("INSERT INTO raw (ts, s) VALUES (now(), $1)", 0);
            client.bindBinary(new byte[] {65, 66});
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'C', 'Z');
        }
        assertThat(cdb.run("SELECT s FROM raw").getText(0, 0)).isEqualTo("AB");
    }

    /// A Bind whose parameter claims 1e9 bytes, or whose count claims 65535 parameters, in a message that holds a
    /// few is refused as malformed before anything is allocated for it; the connection is usable after its Sync.
    @Test
    void refusesABindLongerThanItsMessage() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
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
        try (final PgServer server = start(SHORT_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS)) {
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
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, SHORT_TIMEOUT_MILLIS)) {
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

    /// A statement whose text would pass the size of a message once its parameters are in it is refused with that
    /// length and the limit, over both protocols, and the PostgreSQL session goes on.
    @Test
    void refusesABoundStatementOverTheMessageLimit() throws IOException, InterruptedException {
        final int copies = 170;
        final String value = "x".repeat(100_000);
        final String sql = "select 1 where 'y' in (" + "$1,".repeat(copies) + "'z')";
        final long length = sql.length() + copies * ((long) value.length() + 2 - 2);
        final String refusal = "refuse bound statement over the limit [length=" + length + ", limit="
                + Limits.MAX_BODY_BYTES + ']';
        try (final CdbServer http = CdbServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port());
             final Http web = new Http()) {
            client.startup();
            client.parse(sql, PgTypes.VARCHAR);
            client.bind(value);
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 'E', 'Z');
            assertThat(client.errorMessage()).isEqualTo(refusal);
            client.query(SELECT);
            assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'Z');

            final HttpResponse<String> answer = web.post(http.port(), "/query",
                    "{\"sql\":\"" + sql + "\",\"params\":[\"" + value + "\"]}");
            assertThat(answer.statusCode()).isEqualTo(400);
            assertThat(answer.body()).contains(refusal);
        }
    }

    /// The application name is matched without recursion: a million characters are set, and quotes in it are kept.
    @Test
    void setsALongApplicationName() throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.query("SET application_name = '" + "a".repeat(1_000_000) + "'");
            assertThat(client.untilReady()).containsExactly('S', 'C', 'Z');
            client.query("SET application_name = '" + "''".repeat(500_000) + "'");
            assertThat(client.untilReady()).containsExactly('S', 'C', 'Z');
            client.query(SELECT);
            assertThat(client.untilReady()).containsExactly('T', 'D', 'C', 'Z');
        }
    }

    /// An `Error` of one statement is answered with a FATAL ErrorResponse and logged once; the session then ends, and
    /// the message after it is not read.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void answersAnErrorThenEndsTheSession(final boolean outOfMemory) throws IOException {
        final byte[] query = body(body -> {
            for (int i = 0; i < 2; i++) {
                final byte[] sql = (SELECT + '\0').getBytes(StandardCharsets.UTF_8);
                body.writeByte('Q');
                body.writeInt(Integer.BYTES + sql.length);
                body.write(sql);
            }
        });
        final ByteArrayOutputStream answer = new ByteArrayOutputStream();
        final List<LogRecord> logged = new CopyOnWriteArrayList<>();
        final Logger logger = Logger.getLogger(PgSession.class.getName());
        final Handler handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                logged.add(record);
            }

            @Override
            public void flush() {
                // nothing is buffered
            }

            @Override
            public void close() {
                // nothing is held
            }
        };
        final Metrics metrics = new Metrics();
        logger.addHandler(handler);
        try {
            new PgSession(Engine.of(cdb), new DataInputStream(new ByteArrayInputStream(query)), new PgOutput(answer), 1,
                    1, new PgSession.Policy(null, 0L, Limits.MAX_ROWS, metrics), null, (_, _) -> {
                        throw outOfMemory ? new OutOfMemoryError("test") : new StackOverflowError("test");
                    }, null).run();
        } finally {
            logger.removeHandler(handler);
        }
        final byte[] bytes = answer.toByteArray();
        assertThat((char) bytes[0]).isEqualTo('E');
        assertThat(ByteBuffer.wrap(bytes).getInt(1)).as("one message").isEqualTo(bytes.length - 1);
        final Map<Character, String> fields =
                Client.fields(Arrays.copyOfRange(bytes, 1 + Integer.BYTES, bytes.length));
        assertThat(fields).containsEntry('S', "FATAL").containsEntry('C', outOfMemory ? "53200" : "XX000");
        assertThat(logged.stream().filter(record -> record.getLevel().equals(Level.WARNING))).hasSize(1);
    }

    /// A client that sends a query and reads nothing of its answer has its connection closed once the time to read is
    /// over, seen by its next writes failing, and the memory of its rows is given back.
    @Test
    void closesTheConnectionOfAClientThatReadsNothing() throws IOException {
        final QueryMemory.Budget memory = QueryMemory.budget();
        try (final PgServer server = startReading(500L);
             final Client client = new Client(server.port())) {
            client.startup();
            client.query(LONG_ANSWER);
            final long startNanos = System.nanoTime();
            boolean open = true;
            while (open && elapsedMillis(startNanos) < READ_TIMEOUT_MILLIS) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(MAX_BACKOFF_MILLIS));
                try {
                    client.send('H', new byte[0]);
                } catch (final IOException _) {
                    open = false;
                }
            }
            assertThat(open).as("connection open").isFalse();
            while (memory.usedBytes() != 0L && elapsedMillis(startNanos) < READ_TIMEOUT_MILLIS) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(MAX_BACKOFF_MILLIS));
            }
            assertThat(memory.usedBytes()).as("memory of queries in use").isZero();
        }
    }

    /// A client that reads a part at a time, for several times the limit in all, gets the whole answer: the time starts
    /// again whenever the socket takes more, which it does once the client has read what the buffers hold.
    @Test
    void servesAClientThatReadsSlowly() throws IOException {
        final long limitMillis = 500L;
        try (final PgServer server = startReading(limitMillis);
             final Client client = new Client(server.port())) {
            client.startup();
            client.query(LONG_ANSWER);
            final long startNanos = System.nanoTime();
            int type = client.read();
            long sinceRest = 0L;
            while (type != 'Z') {
                assertThat(type).as("message type").isIn((int) 'T', (int) 'D', (int) 'C');
                final int length = client.in.readInt() - Integer.BYTES;
                client.in.skipNBytes(length);
                sinceRest += length;
                if (sinceRest > 256 << 10) {
                    sinceRest = 0L;
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20L));
                }
                type = client.read();
            }
            assertThat(elapsedMillis(startNanos)).as("milliseconds read").isGreaterThan(3 * limitMillis);
        }
    }

    /// A large message that finds the bytes for messages in use is refused once its wait is over; the messages after
    /// it are read from where it ends, and a small one needs no share. One that finds its share holds it while its
    /// statement runs and gives it back then.
    @ParameterizedTest
    @ValueSource(chars = {'Q', 'P'})
    void refusesALargeMessageWhileBodiesHoldTheBudget(final char type) throws IOException {
        final String padded = SELECT + " ".repeat(PgSession.UNCOUNTED_BODY_BYTES);
        final byte[] messages = body(out -> {
            final byte[] large = body(body -> {
                if (type == 'P') {
                    cstring(body, "");
                }
                cstring(body, padded);
                if (type == 'P') {
                    body.writeShort(0);
                }
            });
            message(out, type, large);
            if (type == 'P') {
                message(out, 'S', new byte[0]);
            }
            message(out, 'Q', body(body -> cstring(body, SELECT)));
        });
        final Semaphore none = new Semaphore(0, true);
        final List<Character> refused = answers(messages, none, new ArrayList<>());
        assertThat(refused).containsExactly('E', 'Z', 'T', 'D', 'C', 'Z');

        final int bytes = 1 << 20;
        final Semaphore enough = new Semaphore(bytes, true);
        final List<Integer> left = new ArrayList<>();
        assertThat(answers(messages, enough, left)).doesNotContain('E');
        assertThat(left.getLast()).as("bytes left as the small query runs").isEqualTo(bytes);
        if (type == 'Q') {
            assertThat(left.getFirst()).as("bytes left as the large query runs")
                    .isLessThanOrEqualTo(bytes - 2 * PgSession.UNCOUNTED_BODY_BYTES);
        }
        assertThat(enough.availablePermits()).isEqualTo(bytes);
    }

    /// The texts of a session's statements and portals are bounded together: past the limit a Parse and a Bind are
    /// refused, and closing a statement or ending the transaction makes room. A portal that runs its statement's text
    /// as it is counts it once.
    @Test
    void refusesStatementsOverTheTextASessionMayKeep() throws IOException {
        final String half = "x".repeat(Limits.MAX_BODY_BYTES / 2 + 1);
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            // half of what may be kept, so the texts below fill the other half
            parseNamed(client, "half", "select 0 where 'y' = '" + "x".repeat(Limits.MAX_BODY_BYTES - 40) + "'");
            client.query("begin");
            client.untilReady();
            parseNamed(client, "one", "select 1 where 'y' = '" + half + "'");
            bindNamed(client, "of one", "one", null);
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'Z');
            parseNamed(client, "two", "select 2 where 'y' = '" + half + "'");
            client.sync();
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            assertThat(client.errorCode()).isEqualTo("54000");
            assertThat(client.errorMessage()).contains("close some statements or portals");

            // the statement's text stays with its portal until that goes too
            client.send('C', body(body -> {
                body.writeByte('S');
                cstring(body, "one");
            }));
            client.sync();
            client.untilReady();
            client.query("rollback; begin");
            client.untilReady();
            parseNamed(client, "two", "select 2 where 'y' = $1");
            bindNamed(client, "p1", "two", half);
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'Z');
            bindNamed(client, "p2", "two", half);
            client.sync();
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            assertThat(client.errorCode()).isEqualTo("54000");
            client.query("rollback");
            client.untilReady();
            bindNamed(client, "p2", "two", half);
            client.sync();
            assertThat(client.untilReady()).containsExactly('2', 'Z');
        }
    }

    /// A portal ends with its transaction: at the Sync outside one, and at COMMIT or ROLLBACK inside one, but not at a
    /// Sync there.
    @ParameterizedTest
    @ValueSource(strings = {"", "commit", "rollback"})
    void endsPortalsWithTheirTransaction(final String end) throws IOException {
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            if (!end.isEmpty()) {
                client.query("begin");
                client.untilReady();
            }
            parseNamed(client, "rows", "select x from long_sequence(5)");
            bindNamed(client, "", "rows", null);
            client.send('E', FETCH_TWO);
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '2', 'D', 'D', 's', 'Z');
            if (!end.isEmpty()) {
                client.send('E', FETCH_TWO);
                client.execute();
                client.execute();
                client.sync();
                assertThat(client.untilReady()).containsExactly('D', 'D', 's', 'D', 'C', 'C', 'Z');
                client.query(end);
                client.untilReady();
            }
            client.execute();
            client.sync();
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            assertThat(client.errorMessage()).contains("unknown portal");
        }
    }

    /// A client that announces a large message and does not send it is closed once its time is over.
    @Test
    void closesTheConnectionOfALargeMessageThatDoesNotArrive() throws IOException {
        try (final PgServer server = startReading(500L);
             final Client client = new Client(server.port())) {
            client.startup();
            client.out.writeByte('Q');
            client.out.writeInt(2 * PgSession.UNCOUNTED_BODY_BYTES);
            client.out.flush();
            assertThat(client.read()).as("end of the connection").isEqualTo(-1);
        }
    }

    /// `DEALLOCATE` and `DISCARD ALL` drop the statements they name, so their texts make room for others.
    @ParameterizedTest
    @ValueSource(strings = {"deallocate one", "DEALLOCATE PREPARE \"one\";", "deallocate ONE", "deallocate all",
            "discard all", "/* pool */ discard /* it */ all -- now", "/* pool */ deallocate/**/one",
            "deallocate\"one\""})
    void aStatementDeallocatedMakesRoom(final String command) throws IOException {
        final String text = "x".repeat(Limits.MAX_BODY_BYTES * 3 / 4);
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            parseNamed(client, "zero", "select 0 where 'y' = '" + text + "'");
            parseNamed(client, "one", "select 1 where 'y' = '" + text + "'");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', '1', 'Z');
            for (final String none : new String[] {"deallocate other", "discard plans"}) {
                client.query(none);
                client.untilReady();
                parseNamed(client, "two", "select 2 where 'y' = '" + text + "'");
                client.sync();
                assertThat(client.untilReady()).as(none).containsExactly('E', 'Z');
            }
            client.query(command);
            assertThat(client.untilReady()).containsExactly('C', 'Z');
            parseNamed(client, "two", "select 2 where 'y' = '" + text + "'");
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 'Z');
        }
    }

    /// What all sessions keep is bounded together: a Parse that finds it past the limit is refused, and a session that
    /// ends gives back what it kept, its statements included.
    @Test
    void whatAllSessionsKeepIsBounded() throws IOException {
        final byte[] messages = body(out -> {
            message(out, 'P', body(body -> {
                cstring(body, "one");
                cstring(body, SELECT);
                body.writeShort(0);
            }));
            message(out, 'S', new byte[0]);
        });
        final Semaphore any = new Semaphore(1, true);
        final AtomicLong none = new AtomicLong();
        assertThat(answers(messages, any, new ArrayList<>(), none)).containsExactly('1', 'Z');
        assertThat(none).hasValue(0L);
        final AtomicLong full = new AtomicLong(PgSession.Policy.MAX_KEPT_TOGETHER);
        assertThat(answers(messages, any, new ArrayList<>(), full)).containsExactly('E', 'Z');
        assertThat(full).hasValue(PgSession.Policy.MAX_KEPT_TOGETHER);
    }

    /// Values sent without a type count with what stands for each, however short: portals of many empty ones are
    /// refused before their number is, and a Bind of more values than the statement has parameters is refused.
    @Test
    void untypedValuesCount() throws IOException {
        final int count = 10_000;
        final StringBuilder sql = new StringBuilder("select $1");
        for (int i = 2; i <= count; i++) {
            sql.append(",$").append(i);
        }
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            client.query("begin");
            client.untilReady();
            parseNamed(client, "many", sql.toString());
            client.sync();
            assertThat(client.untilReady()).containsExactly('1', 'Z');
            bindEmpty(client, "more", "many", count + 1);
            client.sync();
            assertThat(client.untilReady()).containsExactly('E', 'Z');
            assertThat(client.errorMessage()).contains("more parameters than the statement has");
            client.query("rollback; begin");
            client.untilReady();
            int bound = 0;
            char answer = '2';
            while (answer == '2') {
                bindEmpty(client, "p" + bound++, "many", count);
                client.sync();
                answer = client.untilReady().getFirst();
            }
            assertThat(client.errorCode()).isEqualTo("54000");
            assertThat(bound).as("portals tried").isLessThan(PgSession.MAX_KEPT_LENGTH / (128 * count) + 2);
        }
    }

    // `count` values of no bytes in the binary format, without a type
    private static void bindEmpty(final Client client, final String portal, final String statement, final int count)
            throws IOException {
        client.send('B', body(body -> {
            cstring(body, portal);
            cstring(body, statement);
            body.writeShort(1);
            body.writeShort(1);
            body.writeShort(count);
            body.write(new byte[Integer.BYTES * count]);
            body.writeShort(0);
        }));
    }

    /// The types of a statement's parameters count in what a session keeps: many short statements that declare as many
    /// as the protocol allows are refused long before the statements a session may name run out.
    @Test
    void theTypesOfParametersCount() throws IOException {
        final int declared = 65_535;
        final String sql = "select 1";
        final int fit = PgSession.MAX_KEPT_LENGTH / (Integer.BYTES * declared + sql.length());
        try (final PgServer server = start(PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS);
             final Client client = new Client(server.port())) {
            client.startup();
            for (int i = 0; i <= fit; i++) {
                final String name = "s" + i;
                client.send('P', body(body -> {
                    cstring(body, name);
                    cstring(body, sql);
                    body.writeShort(declared);
                    body.write(new byte[Integer.BYTES * declared]);
                }));
                client.sync();
                assertThat(client.untilReady().getFirst()).as(name).isEqualTo(i < fit ? '1' : 'E');
            }
            assertThat(client.errorCode()).isEqualTo("54000");
        }
    }

    // what a session with `bodies` left for large messages answers to `messages`, by type; `left` takes the bytes left
    // as each statement starts to run
    private List<Character> answers(final byte[] messages, final Semaphore bodies, final List<Integer> left)
            throws IOException {
        return answers(messages, bodies, left, new AtomicLong());
    }

    // the same with `kept`, what all sessions keep of their statements
    private List<Character> answers(final byte[] messages, final Semaphore bodies, final List<Integer> left,
            final AtomicLong kept) throws IOException {
        final ByteArrayOutputStream answer = new ByteArrayOutputStream();
        new PgSession(Engine.of(cdb), new DataInputStream(new ByteArrayInputStream(messages)), new PgOutput(answer), 1,
                1, new PgSession.Policy(null, Limits.QUERY_DEADLINE_MILLIS, Limits.MAX_ROWS, new Metrics(), bodies,
                        kept), null,
                (_, _) -> {
                    left.add(bodies.availablePermits());
                    return () -> { };
                }, null).run();
        final List<Character> types = new ArrayList<>();
        final ByteBuffer read = ByteBuffer.wrap(answer.toByteArray());
        while (read.hasRemaining()) {
            types.add((char) read.get());
            read.position(read.position() + read.getInt(read.position()));
        }
        return types;
    }

    private static void message(final DataOutputStream out, final char type, final byte[] body) throws IOException {
        out.writeByte(type);
        out.writeInt(Integer.BYTES + body.length);
        out.write(body);
    }

    private static void parseNamed(final Client client, final String name, final String sql) throws IOException {
        client.send('P', body(body -> {
            cstring(body, name);
            cstring(body, sql);
            body.writeShort(0);
        }));
    }

    // with one text parameter, none when null
    private static void bindNamed(final Client client, final String portal, final String statement, final String text)
            throws IOException {
        client.send('B', body(body -> {
            cstring(body, portal);
            cstring(body, statement);
            body.writeShort(0);
            body.writeShort(text == null ? 0 : 1);
            if (text != null) {
                body.writeInt(text.length());
                body.writeBytes(text);
            }
            body.writeShort(0);
        }));
    }

    private static long elapsedMillis(final long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    // a server whose clients may take nothing of an answer for `responseWriteMillis`
    private PgServer startReading(final long responseWriteMillis) {
        return PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null,
                PgServer.STARTUP_TIMEOUT_MILLIS, PgServer.IDLE_TIMEOUT_MILLIS, responseWriteMillis,
                Limits.QUERY_DEADLINE_MILLIS, Limits.MAX_ROWS);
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
            try (final Client client = new Client(port)) {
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
        try (final DataOutputStream out = new DataOutputStream(bytes)) {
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

        // every parameter in the binary format
        void bindBinary(final byte[]... values) throws IOException {
            send('B', body(body -> {
                cstring(body, "");
                cstring(body, "prepared");
                body.writeShort(1);
                body.writeShort(1);
                body.writeShort(values.length);
                for (final byte[] value : values) {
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
