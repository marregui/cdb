package dev.marregui.cdb.server;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.internal.server.wire.Metrics;
import dev.marregui.cdb.internal.server.wire.PgOutput;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What clients of the PostgreSQL wire meet shows in the `GET /metrics` of the HTTP server beside it: each statement
/// once by its status, however many messages it took, and the connections open and refused.
class PgMetricsTest {

    private static final InetSocketAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0);
    // PostgreSQL 3.0 packet code.
    private static final int PROTOCOL_3 = 196_608;
    /// A statement is counted right after its answer: a scrape sees it within milliseconds, ten seconds bound a hang.
    private static final long COUNTED_SECONDS = 10L;
    private static final String STATEMENTS = "cdb_pg_statements_total{status=\"";
    private static final String OPEN = "cdb_pg_connections";
    // the bodies of a Bind of the unnamed statement to the unnamed portal, and of an Execute of all its rows
    private static final String BIND = "\0\0\0\0\0\0\0\0";
    private static final String EXECUTE = "\0\0\0\0\0";
    // some 20 MB of answer, more than the sockets' buffers hold
    private static final String LARGE = "select x from long_sequence(1000000)";

    /// Good statements, a session statement, an error and a cancelled statement count by status; a prepared one whose
    /// rows are fetched in three parts counts once; and the histogram holds as many as the statuses together.
    @Test
    void statementsCountOnceByStatus(@TempDir final Path root) throws IOException, InterruptedException, SQLException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http()) {
            assertThat(statuses(metrics(http, server))).isEqualTo(
                    Map.of("53200", 0L, "54000", 0L, "55P03", 0L, "57014", 0L));

            // the driver's SET on connecting, BEGIN, the query and COMMIT
            try (final Connection connection = connect(pg, "extended")) {
                connection.setAutoCommit(false);
                try (final PreparedStatement statement =
                        connection.prepareStatement("select x from long_sequence(5)")) {
                    statement.setFetchSize(2);
                    int rows = 0;
                    try (final ResultSet result = statement.executeQuery()) {
                        while (result.next()) {
                            rows++;
                        }
                    }
                    assertThat(rows).isEqualTo(5);
                }
                connection.commit();
            }
            // the driver's SET, two statements in one message, SHOW, the cancelled one and the error
            try (final Connection connection = connect(pg, "simple");
                 final Statement statement = connection.createStatement()) {
                statement.execute("create table t (x long); insert into t values (1)");
                statement.execute("show transaction isolation level");
                statement.setQueryTimeout(1);
                assertThatThrownBy(() -> statement.execute("select max(x) from long_sequence(200000000000)"))
                        .isInstanceOfSatisfying(SQLException.class,
                                e -> assertThat(e.getSQLState()).isEqualTo("57014"));
                statement.setQueryTimeout(0);
                assertThatThrownBy(() -> statement.execute("select nope")).isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo("42000"));
            }

            final Map<String, Long> expected = Map.of("42000", 1L, "53200", 0L, "54000", 0L, "55P03", 0L,
                    "57014", 1L, "ok", 8L);
            final String text = await(http, server, metrics -> statuses(metrics).equals(expected));
            assertThat(statuses(text)).isEqualTo(expected);
            assertThat(text).contains("cdb_pg_statement_duration_seconds_count 10\n",
                    "cdb_pg_statement_duration_seconds_bucket{le=\"+Inf\"} 10\n");
            // the cancelled statement ran for its second
            assertThat(value(text, "cdb_pg_statement_duration_seconds_sum")).isGreaterThan(0.9);
        }
    }

    /// A client gone while its rows are being sent, and one gone before the answer it never asked to be sent, each
    /// leave one statement cut, not one answered.
    @Test
    void anAnswerNotSentWholeIsCut(@TempDir final Path root) throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http();
             final Clients clients = new Clients(pg.port())) {
            final Client reader = clients.open();
            reader.startup();
            reader.send('Q', LARGE + '\0');
            assertThat(reader.in.readUnsignedByte()).isEqualTo('T');
            reader.reset();
            final String first = await(http, server, metrics -> statuses(metrics).containsKey("cut"));
            assertThat(statuses(first)).containsEntry("cut", 1L).doesNotContainKey("ok");

            final Client silent = clients.open();
            silent.startup();
            silent.send('P', "\0select 1\0\0\0");
            silent.send('B', "\0\0\0\0\0\0\0\0");
            silent.send('E', "\0\0\0\0\0");
            silent.socket.close();
            final String second = await(http, server, metrics -> statuses(metrics).get("cut") == 2L);
            assertThat(statuses(second)).containsEntry("cut", 2L).doesNotContainKey("ok");
            assertThat(second).contains("cdb_pg_statement_duration_seconds_count 2\n");
        }
    }

    /// A statement refused by its Parse, its Bind or its Describe counts once with the SQLSTATE sent, the Execute after
    /// it passed over; one that passes all three counts at its Execute alone. A driver's syntax error is the third.
    @Test
    void aStatementRefusedBeforeItRunsCounts(@TempDir final Path root)
            throws IOException, InterruptedException, SQLException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http();
             final Clients clients = new Clients(pg.port())) {
            final Client client = clients.open();
            client.startup();
            // a Parse without its parameter count, then a Bind of an unknown statement
            client.send('P', "\0select 1\0");
            client.executeAndSync();
            client.send('B', "\0nope\0\0\0\0\0\0\0");
            client.executeAndSync();
            for (final String sql : List.of("select nope", "select 1")) {
                client.prepare(sql);
                client.send('D', "P\0");
                client.executeAndSync();
            }
            final Map<String, Long> raw = Map.of("08P01", 1L, "26000", 1L, "42000", 1L, "53200", 0L, "54000", 0L,
                    "55P03", 0L, "57014", 0L, "ok", 1L);
            final String text = await(http, server, metrics -> statuses(metrics).equals(raw));
            assertThat(statuses(text)).isEqualTo(raw);
            assertThat(text).contains("cdb_pg_statement_duration_seconds_count 4\n");

            try (final Connection connection = connect(pg, "extended");
                 final Statement statement = connection.createStatement()) {
                assertThatThrownBy(() -> statement.execute("select nope")).isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo("42000"));
            }
            assertThat(statuses(await(http, server, metrics -> statuses(metrics).get("42000") == 2L)))
                    .containsEntry("42000", 2L);
        }
    }

    /// A simple query whose text cannot be read, and an Execute that is malformed or names no portal, are answered with
    /// an error, and each counts once with its SQLSTATE.
    @Test
    void aStatementThatCannotBeReadCounts(@TempDir final Path root) throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http();
             final Clients clients = new Clients(pg.port())) {
            assertThat(counted(http, server, clients, client -> {
                client.send('Q', "select 1");
                assertThat(client.untilReady()).isEqualTo("EZ");
            })).as("no terminator").isEqualTo(Map.of("42000", 1L));
            assertThat(counted(http, server, clients, client -> {
                client.send('Q', new byte[] {'s', (byte) 0xFF, 0});
                assertThat(client.untilReady()).isEqualTo("EZ");
            })).as("not UTF-8").isEqualTo(Map.of("42000", 1L));
            assertThat(counted(http, server, clients, client -> {
                client.send('E', "nope\0\0\0\0\0");
                client.send('S', "");
                assertThat(client.untilReady()).isEqualTo("EZ");
            })).as("unknown portal").isEqualTo(Map.of("34000", 1L));
            assertThat(counted(http, server, clients, client -> {
                client.prepare("select 1");
                client.send('E', "\0");
                client.send('S', "");
                assertThat(client.untilReady()).isEqualTo("12EZ");
            })).as("no row count").isEqualTo(Map.of("08P01", 1L));
        }
    }

    /// In a message of several statements, and in several Executes before one Sync, each statement up to the first
    /// error counts, and what is passed over after it does not. A portal of a query counts at its first Execute alone,
    /// one of a session statement at each, as it runs at each.
    @Test
    void whatIsPassedOverDoesNotCount(@TempDir final Path root) throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http();
             final Clients clients = new Clients(pg.port())) {
            assertThat(counted(http, server, clients, client -> {
                client.send('Q', "select 1; select nope; select 2\0");
                client.untilReady();
            })).as("simple").isEqualTo(Map.of("ok", 1L, "42000", 1L));
            assertThat(counted(http, server, clients, client -> {
                for (final String sql : List.of("select 1", "select nope", "select 2")) {
                    client.prepare(sql);
                    client.send('E', EXECUTE);
                }
                client.send('S', "");
                client.untilReady();
            })).as("extended").isEqualTo(Map.of("ok", 1L, "42000", 1L));
            for (final Map.Entry<String, Long> each : Map.of("select 1", 1L, "begin", 2L).entrySet()) {
                assertThat(counted(http, server, clients, client -> {
                    client.prepare(each.getKey());
                    client.send('E', EXECUTE);
                    client.executeAndSync();
                })).as("%s executed twice", each.getKey()).isEqualTo(Map.of("ok", each.getValue()));
            }
        }
    }

    /// A statement whose answer the client was sent whole is `ok` though the connection drops during the answer after
    /// it: only that one is cut, over both protocols.
    @Test
    void anAnswerSentBeforeTheDropIsNotCut(@TempDir final Path root) throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http();
             final Clients clients = new Clients(pg.port())) {
            assertThat(counted(http, server, clients, client -> {
                client.send('Q', "create table t (x long); " + LARGE + '\0');
                assertThat(client.next()).isEqualTo('C');
                client.reset();
            })).as("simple").isEqualTo(Map.of("ok", 1L, "cut", 1L));
            assertThat(counted(http, server, clients, client -> {
                client.prepare("begin");
                client.send('E', EXECUTE);
                client.prepare(LARGE);
                client.send('E', EXECUTE);
                for (final char type : new char[] {'1', '2', 'C'}) {
                    assertThat(client.next()).isEqualTo(type);
                }
                client.reset();
            })).as("extended").isEqualTo(Map.of("ok", 1L, "cut", 1L));
        }
    }

    /// A portal's statement counts when its first Execute is answered: a connection lost among its later rows counts
    /// nothing more. The portal outlives its Sync inside a transaction, whose BEGIN is the other statement counted.
    @Test
    void aDropAmongLaterRowsDoesNotCount(@TempDir final Path root) throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http();
             final Clients clients = new Clients(pg.port())) {
            assertThat(counted(http, server, clients, client -> {
                client.send('Q', "begin\0");
                assertThat(client.untilReady()).isEqualTo("CZ");
                client.prepare(LARGE);
                client.send('E', "\0\0\0\0\2");
                client.send('S', "");
                assertThat(client.untilReady()).isEqualTo("12DDsZ");
                client.send('E', EXECUTE);
                assertThat(client.next()).isEqualTo('D');
                client.reset();
            })).isEqualTo(Map.of("ok", 2L));
        }
    }

    /// A text without a statement is answered with EmptyQueryResponse over both protocols, described as without rows,
    /// and counts nothing.
    @Test
    void anEmptyStatementIsAnsweredAndDoesNotCount(@TempDir final Path root) throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http();
             final Clients clients = new Clients(pg.port())) {
            for (final String sql : List.of("", " ; ", "-- a note")) {
                assertThat(counted(http, server, clients, client -> {
                    client.send('Q', sql + '\0');
                    assertThat(client.untilReady()).isEqualTo("IZ");
                    client.prepare(sql);
                    client.send('D', "S\0");
                    client.send('D', "P\0");
                    client.send('E', EXECUTE);
                    client.send('S', "");
                    assertThat(client.untilReady()).isEqualTo("12tnnIZ");
                })).as("text '%s'", sql).isEmpty();
            }
        }
    }

    /// The time to send an answer is in its statement's when the send carries that answer alone; a send that carries
    /// the answers of several is in none of theirs, so one slow client does not make a whole batch look slow.
    @Test
    void aSendCountsInTheTimeOfAStatementSentAlone(@TempDir final Path root) throws IOException, InterruptedException {
        // far more than two statements answered without the store take
        final long sendMillis = 500L;
        try (final Cdb cdb = Cdb.open(root); final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final Http http = new Http()) {
            final Metrics metrics = server.metrics();
            metrics.servePg();
            final String sum = "cdb_pg_statement_duration_seconds_sum";
            answerSlowly(metrics, "begin; begin", sendMillis);
            final String several = metrics(http, server);
            assertThat(statuses(several)).containsEntry("ok", 2L);
            assertThat(value(several, sum)).isLessThan(sendMillis / 1e3);

            answerSlowly(metrics, "begin", sendMillis);
            final String alone = metrics(http, server);
            assertThat(statuses(alone)).containsEntry("ok", 3L);
            assertThat(value(alone, sum) - value(several, sum)).isGreaterThanOrEqualTo(sendMillis / 1e3);
        }
    }

    /// A client that never sends Sync gets its answers, and has its statements counted, once as many wait as the
    /// session holds; the rest wait for its Sync.
    @Test
    void answersAreSentAndCountedWithoutASync(@TempDir final Path root) throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http();
             final Clients clients = new Clients(pg.port())) {
            final Client client = clients.open();
            client.startup();
            // answers of a few bytes each, so all of them together do not fill the buffer that is sent when full
            client.send('P', "\0begin\0\0\0");
            client.send('B', "\0\0\0\0\0\0\0\0");
            final int beyond = 10;
            for (int i = 0; i < PgSession.MAX_UNSENT + beyond; i++) {
                client.send('E', "\0\0\0\0\0");
            }
            assertThat(client.next()).isEqualTo('1');
            assertThat(client.next()).isEqualTo('2');
            for (int i = 0; i < PgSession.MAX_UNSENT; i++) {
                assertThat(client.next()).isEqualTo('C');
            }
            final long sent = PgSession.MAX_UNSENT;
            final String unasked = await(http, server, metrics -> statuses(metrics).getOrDefault("ok", 0L) == sent);
            assertThat(statuses(unasked)).containsEntry("ok", sent).doesNotContainKey("cut");

            client.send('S', "");
            final String asked = await(http, server, metrics -> statuses(metrics).get("ok") == sent + beyond);
            assertThat(statuses(asked)).containsEntry("ok", sent + beyond).doesNotContainKey("cut");
        }
    }

    /// The gauge follows the open connections, and a connection over the bound counts once as refused, whether it asks
    /// for a session in a place kept for cancel requests, finds none of those free, or is closed there for its slow
    /// startup, silent or a byte at a time.
    @Test
    void connectionsCountOpenAndRefused(@TempDir final Path root) throws IOException, InterruptedException {
        final String refused = "cdb_pg_connections_refused_total";
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer pg = PgServer.start(cdb, LOOPBACK, null, null, server);
             final Http http = new Http()) {
            try (final Clients clients = new Clients(pg.port())) {
                for (int i = 0; i < PgServer.MAX_CONNECTIONS; i++) {
                    clients.open().startup();
                }
                final String full = metrics(http, server);
                assertThat(value(full, OPEN)).isEqualTo(PgServer.MAX_CONNECTIONS);
                assertThat(value(full, refused)).isZero();

                clients.open().login();
                final String over = await(http, server, metrics -> value(metrics, refused) == 1
                        && value(metrics, OPEN) == PgServer.MAX_CONNECTIONS);
                assertThat(value(over, refused)).isEqualTo(1);
                assertThat(value(over, OPEN)).isEqualTo(PgServer.MAX_CONNECTIONS);

                // four silent ones hold the places for cancel requests for a second each, and one more finds none
                final int silent = 5;
                for (int i = 0; i < silent; i++) {
                    clients.open();
                }
                final String slow = await(http, server, metrics -> value(metrics, refused) == 1 + silent
                        && value(metrics, OPEN) == PgServer.MAX_CONNECTIONS);
                assertThat(value(slow, refused)).isEqualTo(1 + silent);
                assertThat(value(slow, OPEN)).isEqualTo(PgServer.MAX_CONNECTIONS);

                // a cancel request at a byte each 150 ms: no read waits for a second, the whole of it takes over two
                final byte[] cancel = ByteBuffer.allocate(16).putInt(16).putInt(80_877_102).array();
                final Client trickling = clients.open();
                for (int i = 0; i < cancel.length - 1 && value(metrics(http, server), refused) == 1 + silent; i++) {
                    trickling.out.writeByte(cancel[i]);
                    trickling.out.flush();
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(150L));
                }
                final String trickled = await(http, server, metrics -> value(metrics, refused) == 2 + silent);
                assertThat(value(trickled, refused)).isEqualTo(2 + silent);
            }
            assertThat(value(await(http, server, metrics -> value(metrics, OPEN) == 0), OPEN)).isZero();
        }
    }

    /// Without a PostgreSQL wire counting in it, the HTTP server shows none of the wire's families: no false zeros.
    @Test
    void aServerWithoutTheWireDoesNotShowIt(@TempDir final Path root) throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, LOOPBACK);
             final PgServer _ = PgServer.start(cdb, LOOPBACK);
             final Http http = new Http()) {
            assertThat(metrics(http, server)).contains("cdb_http_overload_total").doesNotContain("cdb_pg_");
        }
    }

    // runs a session of one simple query over an output whose every write takes `sendMillis`
    private static void answerSlowly(final Metrics metrics, final String sql, final long sendMillis)
            throws IOException {
        final byte[] text = (sql + '\0').getBytes(StandardCharsets.UTF_8);
        final byte[] query = ByteBuffer.allocate(1 + Integer.BYTES + text.length).put((byte) 'Q')
                .putInt(Integer.BYTES + text.length).put(text).array();
        final PgOutput out = new PgOutput(new OutputStream() {
            @Override
            public void write(final int value) {
                final long startNanos = System.nanoTime();
                final long sendNanos = TimeUnit.MILLISECONDS.toNanos(sendMillis);
                long leftNanos = sendNanos;
                while (leftNanos > 0L) {
                    LockSupport.parkNanos(leftNanos);
                    leftNanos = sendNanos - (System.nanoTime() - startNanos);
                }
            }

            @Override
            public void write(final byte[] bytes, final int offset, final int length) {
                write(0);
            }
        });
        new PgSession(null, new DataInputStream(new ByteArrayInputStream(query)), out, 0, 0,
                new PgSession.Policy(null, 0L, 0, metrics), null, null, null).run();
    }

    // the metrics once they satisfy `done`, or as they are at the deadline, for the caller to assert on
    private static String await(final Http http, final CdbServer server, final Predicate<String> done)
            throws IOException, InterruptedException {
        final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(COUNTED_SECONDS);
        String metrics = metrics(http, server);
        while (!done.test(metrics) && System.nanoTime() - deadlineNanos < 0L) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5L));
            metrics = metrics(http, server);
        }
        return metrics;
    }

    // a driver told the server's version sends one statement of its own when it connects
    private static Connection connect(final PgServer pg, final String queryMode) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pg.port()
                + "/cdb?user=probe&sslmode=disable&socketTimeout=10&assumeMinServerVersion=9.0&preferQueryMode="
                + queryMode);
    }

    // what one session counts, by status: all of it is counted before the session leaves the gauge
    private static Map<String, Long> counted(
            final Http http,
            final CdbServer server,
            final Clients clients,
            final Exchange exchange) throws IOException, InterruptedException {
        final Map<String, Long> before = statuses(metrics(http, server));
        final Client client = clients.open();
        client.startup();
        exchange.with(client);
        client.socket.close();
        final String ended = await(http, server, metrics -> value(metrics, OPEN) == 0);
        assertThat(value(ended, OPEN)).isZero();
        final Map<String, Long> counted = statuses(ended);
        before.forEach((status, count) -> counted.merge(status, -count, Long::sum));
        counted.values().removeIf(count -> count == 0L);
        return counted;
    }

    private static String metrics(final Http http, final CdbServer server) throws IOException, InterruptedException {
        return http.get(server.port(), "/metrics").body();
    }

    private static Map<String, Long> statuses(final String metrics) {
        final Map<String, Long> statuses = new TreeMap<>();
        metrics.lines().filter(line -> line.startsWith(STATEMENTS)).forEach(line -> statuses.put(
                line.substring(STATEMENTS.length(), line.indexOf("\"}")),
                Long.parseLong(line.substring(line.indexOf(' ') + 1))));
        return statuses;
    }

    private static double value(final String metrics, final String name) {
        final String line = metrics.lines().filter(each -> each.startsWith(name + ' ')).findFirst().orElseThrow();
        return Double.parseDouble(line.substring(name.length() + 1));
    }

    /// What a client does in its session.
    @FunctionalInterface
    private interface Exchange {

        void with(Client client) throws IOException;
    }

    private record Client(Socket socket, DataInputStream in, DataOutputStream out) {

        // runs the unnamed portal, and reads up to the ReadyForQuery that answers the Sync
        private void executeAndSync() throws IOException {
            send('E', "\0\0\0\0\0");
            send('S', "");
            untilReady();
        }

        private void login() throws IOException {
            final byte[] parameters = "user\0probe\0\0".getBytes(StandardCharsets.UTF_8);
            out.writeInt(2 * Integer.BYTES + parameters.length);
            out.writeInt(PROTOCOL_3);
            out.write(parameters);
            out.flush();
        }

        // the type of the next message, its body passed over
        private int next() throws IOException {
            final int type = in.readUnsignedByte();
            in.skipNBytes(in.readInt() - Integer.BYTES);
            return type;
        }

        // parses `sql` and binds it, both unnamed
        private void prepare(final String sql) throws IOException {
            send('P', '\0' + sql + "\0\0\0");
            send('B', BIND);
        }

        // drops the connection at once, what was received and not read included
        private void reset() throws IOException {
            socket.setSoLinger(true, 0);
            socket.close();
        }

        private void send(final char type, final String body) throws IOException {
            send(type, body.getBytes(StandardCharsets.UTF_8));
        }

        private void send(final char type, final byte[] bytes) throws IOException {
            out.writeByte(type);
            out.writeInt(Integer.BYTES + bytes.length);
            out.write(bytes);
            out.flush();
        }

        // logs in and reads up to the first ReadyForQuery
        private void startup() throws IOException {
            login();
            untilReady();
        }

        // reads up to the next ReadyForQuery and returns the types of the messages read
        private String untilReady() throws IOException {
            final StringBuilder types = new StringBuilder();
            int type;
            do {
                type = next();
                types.append((char) type);
            } while (type != 'Z');
            return types.toString();
        }
    }

    private static final class Clients implements AutoCloseable {

        private final int port;
        private final List<Socket> sockets = new ArrayList<>();

        private Clients(final int port) {
            this.port = port;
        }

        private Client open() throws IOException {
            final Socket socket = new Socket();
            sockets.add(socket);
            // enough for a loaded CI runner
            socket.setSoTimeout(3_000);
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(LOOPBACK.getAddress(), port), 3_000);
            return new Client(socket, new DataInputStream(socket.getInputStream()),
                    new DataOutputStream(new BufferedOutputStream(socket.getOutputStream())));
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            for (final Socket socket : sockets) {
                try {
                    socket.close();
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
    }
}
