package dev.marregui.cdb.server;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.PGResultSetMetaData;
import org.postgresql.core.BaseConnection;
import org.postgresql.jdbc.PgArray;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Arrays through every door, in and out: SQL, line protocol, JSON lines, and bound parameters and answers of the
/// PostgreSQL wire in text, in binary and in its simple query mode. What a door refuses is refused by name, stores
/// nothing, and leaves the connection answering. Random arrays come from a seed printed and replayed through
/// `cdb.array_wire.seed`.
class ArrayWireTest {

    private static final InetSocketAddress BIND = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    private static final long SEED = Long.getLong("cdb.array_wire.seed", System.nanoTime());
    private static final int RANDOM_ROWS = 40;
    private static final int LONG_ARRAY = 100_000;
    private static final int FLOAT8_ARRAY_OID = 1022;
    private static final int INT8_ARRAY_OID = 1016;
    private static final Pattern CELL = Pattern.compile("\\[(null|\\[[^\\[\\]]*])]");
    private static final Pattern LINE = Pattern.compile("probe n=1i,a=\\[([^]]*)],c=\\[([^]]*)] 2000\n"
            + "probe n=2i,a=\\[],c=\\[null] 3000\n");
    private static final Pattern DOCUMENT = Pattern.compile("\\{\"ts\":2,\"n\":1,\"a\":\\[([^]]*)],\"c\":\\[([^]]*)]}\n"
            + "\\{\"ts\":3,\"n\":2,\"a\":\\[],\"c\":\\[null]}\n");

    @TempDir
    private Path root;

    /// NULL, empty, one element, 100,000 elements, NULL elements, the infinities, the largest and smallest numbers of
    /// both types and random arrays go in through each door and come out of each door equal. JSON has no infinity: an
    /// answer over HTTP holds null for one, and `/ingest` is sent none.
    @Test
    void everyArrayCrossesEveryDoor() throws Exception {
        System.out.println("ArrayWireTest.everyArrayCrossesEveryDoor seed=" + SEED);
        final List<double[]> doubles = doubles();
        final List<long[]> longs = longs(doubles.size());
        final List<double[]> finite = doubles.stream().map(ArrayWireTest::withoutInfinities).toList();
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final PgServer pg = PgServer.start(cdb, BIND);
             final Http http = new Http()) {
            final List<String> tables = List.of("by_sql", "by_write", "by_ingest", "by_text", "by_binary", "by_simple");
            for (final String table : tables) {
                cdb.run("CREATE TABLE " + table
                        + " (ts TIMESTAMP, n LONG, d DOUBLE[], l LONG[]) TIMESTAMP(ts) PARTITION BY DAY");
            }
            final StringBuilder lines = new StringBuilder();
            final StringBuilder documents = new StringBuilder();
            for (int i = 0; i < doubles.size(); i++) {
                cdb.run("INSERT INTO by_sql VALUES (" + i + ", 1, "
                        + sql(ArraySamples.text(doubles.get(i)), "DOUBLE[]") + ", "
                        + sql(ArraySamples.text(longs.get(i)), "LONG[]") + ')');
                lines.append("by_write n=1i");
                if (doubles.get(i) != null) {
                    lines.append(",d=").append(line(doubles.get(i)));
                }
                if (longs.get(i) != null) {
                    lines.append(",l=").append(line(longs.get(i)));
                }
                lines.append(' ').append(i * 1_000L).append('\n');
                documents.append("{\"ts\":").append(i).append(",\"d\":").append(json(finite.get(i))).append(",\"l\":")
                        .append(json(longs.get(i))).append("}\n");
            }
            assertStatus(204, http.post(server.port(), "/write", lines.toString()));
            assertStatus(204, http.post(server.port(), "/ingest/by_ingest", documents.toString()));
            for (final Mode mode : Mode.values()) {
                try (final Connection connection = connect(pg, mode)) {
                    insert(connection, "by_" + mode.name().toLowerCase(Locale.ROOT), mode, doubles, longs);
                }
            }
            for (final String table : tables) {
                final List<String> d = texts(table.equals("by_ingest") ? finite : doubles);
                final List<String> l = texts(longs);
                assertThat(embedded(cdb, table, "d")).as("%s [seed=%d]", table, SEED).isEqualTo(d);
                assertThat(embedded(cdb, table, "l")).as("%s [seed=%d]", table, SEED).isEqualTo(l);
                assertThat(answers(http, server, table, "d")).as("%s [seed=%d]", table, SEED)
                        .allMatch(texts(finite)::equals);
                assertThat(answers(http, server, table, "l")).as("%s [seed=%d]", table, SEED).allMatch(l::equals);
                for (final Mode mode : Mode.values()) {
                    try (final Connection connection = connect(pg, mode)) {
                        assertThat(select(connection, table, "d", mode)).as("%s %s [seed=%d]", table, mode, SEED)
                                .isEqualTo(d);
                        assertThat(select(connection, table, "l", mode)).as("%s %s [seed=%d]", table, mode, SEED)
                                .isEqualTo(l);
                    }
                }
            }
        }
    }

    /// Line protocol makes a missing column of the array's type, a `DOUBLE[]` for one with no number in it, which then
    /// goes to a `LONG[]` column as well. A `LONG[]` goes to a `DOUBLE[]` column as `1i` goes to a `DOUBLE` one.
    @Test
    void lineProtocolMakesTheColumnAndConverts() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            assertStatus(204, http.post(server.port(), "/write",
                    "made d=[1.5,null],l=[1i,null],e=[],n=[null] 1000\nmade d=[2i,null],l=[],e=[null],n=[] 2000\n"
                            + "made l=[null] 3000\n"));
            final CdbResult rows = cdb.run("SELECT d, l, e, n FROM made ORDER BY timestamp");
            assertThat(IntStream.range(0, 4).mapToObj(rows::type)).containsExactly(CdbType.DOUBLE_ARRAY,
                    CdbType.LONG_ARRAY, CdbType.DOUBLE_ARRAY, CdbType.DOUBLE_ARRAY);
            assertThat(row(rows, 0)).containsExactly("[1.5, NaN]", "[1, " + Long.MIN_VALUE + ']', "[]", "[NaN]");
            assertThat(row(rows, 1)).containsExactly("[2.0, NaN]", "[]", "[NaN]", "[]");
            assertThat(row(rows, 2)).containsExactly(null, "[" + Long.MIN_VALUE + ']', null, null);
        }
    }

    /// Each value line protocol refuses, by its message and its line; the request's other row is not stored either, and
    /// the next request is taken.
    @Test
    void lineProtocolRefusesByName() throws Exception {
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            for (final String[] refused : new String[][] {
                    {"a=[1.5,2i]", "refuse array of both integer and float elements [field=a, index=1]"},
                    {"c=[1i,2.5]", "refuse array of both integer and float elements [field=c, index=1]"},
                    {"a=[1.5, 2.5]", "refuse space in array"},
                    {"a=[1.5\nprobe n=1i", "unclosed array"},
                    {"a=[1.5,]", "missing array element [field=a, index=1]"},
                    {"a=[,1.5]", "missing array element [field=a, index=0]"},
                    {"a=[[1.5],[2.5]]", "refuse array of more than one dimension [field=a, index=0]"},
                    {"a=[1.5,x]", "could not parse array element [field=a, index=1]"},
                    {"a=[1.5,\"2\"]", "could not parse array element [field=a, index=1]"},
                    {"c=[9223372036854775808i]", "could not parse integer array element [field=c, index=0]"},
                    {"a==\u000e\n\u0001", "refuse binary field value, write its text such as 1.5 or [1.5,2.5]"},
                    {"c=[1.5]", "column=c"},
                    {"a=1.5", "column=a"},
                    {"a=\"[1.5]\"", "column=a"},
                    {"n=[1i]", "column=n"},
                    {"n=[]", "column=n"}}) {
                final HttpResponse<String> answer = http.post(server.port(), "/write",
                        "probe n=1i 1000\nprobe " + refused[0] + " 2000\n");
                assertThat(answer.statusCode()).as("%s: %s", refused[0], answer.body()).isEqualTo(400);
                assertThat(answer.body()).as(refused[0]).contains(refused[1]).contains("\"line\":2");
            }
            assertThat(cdb.run("SELECT n FROM probe").rowCount()).isZero();
            assertStatus(204, http.post(server.port(), "/write", "probe a=[1.5],c=[1i] 1000\n"));
            assertThat(cdb.run("SELECT n FROM probe").rowCount()).isOne();
        }
    }

    /// Each value `/ingest` refuses, by its message, line and member; the request's other row is not stored either, and
    /// the next request is taken.
    @Test
    void jsonLinesRefuseByName() throws Exception {
        final String element = "refuse array element of another type than its column's [table=probe, column=";
        final String range = "array element out of range [table=probe, column=";
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            for (final String[] refused : new String[][] {
                    {"\"a\":[1.5,\"2\"]", element + "a, columnType=DOUBLE[], index=1"},
                    {"\"a\":[true]", element + "a, columnType=DOUBLE[], index=0"},
                    {"\"a\":[[1.5]]", element + "a, columnType=DOUBLE[], index=0"},
                    {"\"a\":[{}]", element + "a, columnType=DOUBLE[], index=0"},
                    {"\"c\":[1,null,1.5]", element + "c, columnType=LONG[], index=2"},
                    {"\"c\":[9223372036854775808]", range + "c, columnType=LONG[], index=0"},
                    {"\"a\":[1e999]", range + "a, columnType=DOUBLE[], index=0"},
                    {"\"a\":1.5", "column=a"},
                    {"\"a\":\"[1.5]\"", "column=a"},
                    {"\"a\":{}", "column=a"},
                    {"\"n\":[1]", "column=n"}}) {
                final HttpResponse<String> answer = http.post(server.port(), "/ingest/probe",
                        "{\"ts\":1,\"n\":1}\n{\"ts\":2," + refused[0] + "}\n");
                assertThat(answer.statusCode()).as("%s: %s", refused[0], answer.body()).isEqualTo(400);
                assertThat(answer.body()).as(refused[0]).contains(refused[1]).contains("\"line\":2");
            }
            assertThat(cdb.run("SELECT n FROM probe").rowCount()).isZero();
            assertStatus(204, http.post(server.port(), "/ingest/probe",
                    "{\"ts\":1,\"a\":[1.5, 2, -0, 0],\"c\":[ 1, -0 ]}"));
            assertThat(row(cdb.run("SELECT a, c FROM probe"), 0)).containsExactly("[1.5, 2.0, -0.0, 0.0]",
                    "[1, 0]");
        }
    }

    /// A body of each write door cut at every byte, then with one byte changed at random: refused with nothing stored,
    /// or taken with the numbers its text spells; never an internal error. A changed byte keeps the name of the table
    /// in line protocol, where each table of a body commits by itself.
    @Test
    void malformedArraysAreRefusedOrRight() throws Exception {
        System.out.println("ArrayWireTest.malformedArraysAreRefusedOrRight seed=" + SEED);
        final Random random = new Random(SEED);
        final byte[] line = ascii("probe n=1i,a=[1.5,-2e3,null],c=[12i,-3i,null] 2000\n"
                + "probe n=2i,a=[],c=[null] 3000\n");
        final int second = new String(line, StandardCharsets.US_ASCII).lastIndexOf("probe ");
        final BitSet names = new BitSet();
        names.set(0, "probe ".length());
        names.set(second, second + "probe ".length());
        final byte[] document = ascii("{\"ts\":2,\"n\":1,\"a\":[1.5,-2e3,null],\"c\":[12,-3,null]}\n"
                + "{\"ts\":3,\"n\":2,\"a\":[],\"c\":[null]}\n");
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            int refused = 0;
            int taken = 0;
            for (final byte[] whole : List.of(line, document)) {
                final boolean isLine = whole == line;
                for (int i = 0; i < whole.length * 6; i++) {
                    final byte[] body = i < whole.length ? Arrays.copyOf(whole, i) : whole.clone();
                    if (i >= whole.length) {
                        // printable ASCII and a line break: what a client's own mistake puts there
                        final int to = random.nextInt(96);
                        int at = random.nextInt(body.length);
                        while (isLine && names.get(at)) {
                            at = random.nextInt(body.length);
                        }
                        body[at] = (byte) (to == 95 ? '\n' : ' ' + to);
                    }
                    final String sent = new String(body, StandardCharsets.US_ASCII);
                    final HttpResponse<String> answer = http.post(server.port(), isLine ? "/write" : "/ingest/probe",
                            body);
                    assertThat(answer.statusCode()).as("%s: %s [seed=%d]", sent, answer.body(), SEED).isIn(204, 400);
                    final CdbResult rows = cdb.run("SELECT a, c FROM probe ORDER BY ts");
                    if (answer.statusCode() == 400) {
                        refused++;
                        assertThat(rows.rowCount()).as("%s [seed=%d]", sent, SEED).isZero();
                        continue;
                    }
                    taken++;
                    final Matcher shape = (isLine ? LINE : DOCUMENT).matcher(sent);
                    if (shape.matches()) {
                        assertThat(rows.rowCount()).isEqualTo(2);
                        assertThat(row(rows, 0)).as("%s [seed=%d]", sent, SEED).containsExactly(
                                spelledDoubles(shape.group(1)), spelledLongs(shape.group(2), isLine ? "i" : ""));
                    }
                    cdb.run("TRUNCATE TABLE probe");
                }
            }
            assertThat(refused).isPositive();
            assertThat(taken).isPositive();
        }
    }

    /// An array of two dimensions, one whose lower bound is not 1, an element of another type and a broken text are
    /// refused by name in each mode; the connection then answers.
    @ParameterizedTest
    @EnumSource(Mode.class)
    void postgresRefusesByName(final Mode mode) throws Exception {
        try (final Cdb cdb = probe();
             final PgServer pg = PgServer.start(cdb, BIND);
             final Connection connection = connect(pg, mode)) {
            final BaseConnection base = connection.unwrap(BaseConnection.class);
            final List<Array> refused = new ArrayList<>(List.of(
                    connection.createArrayOf("float8", new double[][] {{1.5}, {2.5}}),
                    new PgArray(base, FLOAT8_ARRAY_OID, "{{1.5},{2.5}}"),
                    new PgArray(base, FLOAT8_ARRAY_OID, "[0:1]={1.5,2.5}"),
                    new PgArray(base, FLOAT8_ARRAY_OID, "[2:3]={1.5,2.5}"),
                    new PgArray(base, FLOAT8_ARRAY_OID, "[1:-1]={1.5}"),
                    new PgArray(base, FLOAT8_ARRAY_OID, "[1:-1]={}"),
                    new PgArray(base, FLOAT8_ARRAY_OID, "[1:3]={1.5}"),
                    new PgArray(base, FLOAT8_ARRAY_OID, "{1.5,x}"),
                    new PgArray(base, FLOAT8_ARRAY_OID, "{1.5,1e999}")));
            final List<String> messages = List.of(
                    "refuse array of more than one dimension [type=DOUBLE[]]",
                    "refuse array of more than one dimension [type=DOUBLE[]]",
                    "refuse array whose lower bound is not 1 [type=DOUBLE[], lowerBound=0]",
                    "refuse array whose lower bound is not 1 [type=DOUBLE[], lowerBound=2]",
                    "invalid array parameter [type=DOUBLE[], offset=12]",
                    "invalid array parameter [type=DOUBLE[], offset=9]",
                    "invalid array parameter [type=DOUBLE[], offset=11]",
                    "invalid array element [type=DOUBLE[], index=1, value=x]",
                    "invalid array element [type=DOUBLE[], index=1, value=1e999]");
            for (int i = 0; i < refused.size(); i++) {
                final Array array = refused.get(i);
                assertThatThrownBy(() -> {
                    try (final PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO probe (ts, a) VALUES (1, ?)")) {
                        insert.setArray(1, array);
                        insert.execute();
                    }
                }).as("%s %s", mode, array).isInstanceOf(SQLException.class).hasMessageContaining(messages.get(i))
                        // a simple query holds the parameter as its text: the client has no number to be told
                        .satisfies(e -> assertThat(e.getMessage().contains("[parameter=1, "))
                                .isEqualTo(mode != Mode.SIMPLE));
                try (final ResultSet rows = connection.createStatement().executeQuery("SELECT count() FROM probe")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isZero();
                }
            }
        }
    }

    /// An array parameter in an `INSERT`, an `UPDATE` and a condition, each mode: it is an array wherever one is
    /// wanted, and a text column still takes the text that looks like one.
    @ParameterizedTest
    @EnumSource(Mode.class)
    void postgresParametersGoWhereAnArrayIsWanted(final Mode mode) throws Exception {
        try (final Cdb cdb = probe();
             final PgServer pg = PgServer.start(cdb, BIND);
             final Connection connection = connect(pg, mode)) {
            cdb.run("ALTER TABLE probe ADD COLUMN s VARCHAR");
            try (final PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO probe (ts, a, c, s) VALUES (1, ?, ?, ?)")) {
                insert.setArray(1, connection.createArrayOf("float8", new Double[] {1.5, null}));
                insert.setArray(2, connection.createArrayOf("int8", new Long[] {1L, null}));
                insert.setString(3, "{1.5,NULL}");
                assertThat(insert.executeUpdate()).isOne();
            }
            final CdbResult inserted = cdb.run("SELECT a, c, s FROM probe");
            assertThat(row(inserted, 0).subList(0, 2)).containsExactly("[1.5, NaN]", "[1, " + Long.MIN_VALUE + ']');
            assertThat(inserted.getText(0, 2)).isEqualTo("{1.5,NULL}");
            try (final PreparedStatement update = connection.prepareStatement("UPDATE probe SET a = ? WHERE s = ?")) {
                update.setArray(1, connection.createArrayOf("float8", new Double[] {2.5}));
                update.setString(2, "{1.5,NULL}");
                assertThat(update.executeUpdate()).isOne();
            }
            assertThat(row(cdb.run("SELECT a FROM probe"), 0)).containsExactly("[2.5]");
            try (final PreparedStatement update = connection.prepareStatement("UPDATE probe SET a = ?")) {
                update.setNull(1, Types.ARRAY);
                assertThat(update.executeUpdate()).isOne();
            }
            assertThat(row(cdb.run("SELECT a FROM probe"), 0)).containsExactly((String) null);
            try (final PreparedStatement select = connection.prepareStatement(
                    "SELECT array_sum(?::DOUBLE[]) FROM long_sequence(1)")) {
                select.setArray(1, connection.createArrayOf("float8", new Double[] {1.5, null, 2.5}));
                try (final ResultSet rows = select.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getDouble(1)).isEqualTo(4.0);
                }
            }
        }
    }

    /// `/query` binds a JSON array where a JSON value goes; the cast in the statement makes it an array.
    @Test
    void aQueryParameterIsCastToAnArray() throws Exception {
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            assertStatus(200, http.post(server.port(), "/query", "{\"sql\":\"INSERT INTO probe (ts, a, c) VALUES"
                    + " (1, $1::DOUBLE[], $2::LONG[])\",\"params\":[[1.5,null,2],[1,null]]}"));
            assertThat(row(cdb.run("SELECT a, c FROM probe"), 0)).containsExactly("[1.5, NaN, 2.0]",
                    "[1, " + Long.MIN_VALUE + ']');
        }
    }

    /// A parameter of `/query` that is no array of numbers fails the cast, so a DELETE does not take it for NULL and
    /// remove the rows without a value.
    @Test
    void aQueryParameterThatIsNoArrayDeletesNothing() throws Exception {
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            cdb.run("INSERT INTO probe (ts, a, c) VALUES (1, NULL, NULL)");
            for (final String value : List.of("[1,\"2\"]", "{\"a\":1}", "[[1,2]]", "\"typo\"")) {
                for (final String test : List.of("a = $1::DOUBLE[]", "c = $1::LONG[]")) {
                    final HttpResponse<String> answer = http.post(server.port(), "/query",
                            "{\"sql\":\"DELETE FROM probe WHERE " + test + "\",\"params\":[" + value + "]}");
                    assertStatus(400, answer);
                    assertThat(answer.body()).contains("cannot read text as");
                }
            }
            assertThat(cdb.run("SELECT * FROM probe").rowCount()).isEqualTo(1);
        }
    }

    // the edges, one of LONG_ARRAY elements, then random ones
    private static List<double[]> doubles() {
        final Random random = new Random(SEED);
        final List<double[]> arrays = new ArrayList<>(Arrays.asList(null, new double[0], new double[] {1.5},
                new double[] {Double.NaN}, new double[] {Double.NaN, Double.NaN, 1.5},
                new double[] {Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY},
                new double[] {Double.MAX_VALUE, -Double.MAX_VALUE, Double.MIN_VALUE, -Double.MIN_VALUE, -0.0, 0.0},
                (double[]) ArraySamples.of(random, CdbType.DOUBLE_ARRAY, LONG_ARRAY)));
        for (int i = 0; i < RANDOM_ROWS; i++) {
            arrays.add((double[]) ArraySamples.next(random, CdbType.DOUBLE_ARRAY));
        }
        return arrays;
    }

    // in another order than the double ones, so that a row holds a NULL array beside one that is not
    private static List<long[]> longs(final int count) {
        final Random random = new Random(~SEED);
        final List<long[]> arrays = new ArrayList<>(Arrays.asList(new long[] {1L}, null, new long[0],
                new long[] {Long.MIN_VALUE}, new long[] {Long.MIN_VALUE, Long.MIN_VALUE, 1L},
                new long[] {Long.MAX_VALUE, Long.MIN_VALUE + 1L, -1L, 0L},
                (long[]) ArraySamples.of(random, CdbType.LONG_ARRAY, LONG_ARRAY)));
        while (arrays.size() < count) {
            arrays.add((long[]) ArraySamples.next(random, CdbType.LONG_ARRAY));
        }
        return arrays;
    }

    private static double[] withoutInfinities(final double[] values) {
        return values == null ? null
                : Arrays.stream(values).map(value -> Double.isInfinite(value) ? Double.NaN : value).toArray();
    }

    private static List<String> texts(final List<?> arrays) {
        return arrays.stream().map(ArraySamples::text).collect(Collectors.toCollection(ArrayList::new));
    }

    private static String sql(final String text, final String type) {
        return text == null ? "NULL"
                : "'" + text.replace(" ", "").replace(Long.toString(Long.MIN_VALUE), "null") + "'::" + type;
    }

    private static String line(final double[] values) {
        return Arrays.stream(values).mapToObj(value -> Double.isNaN(value) ? "null"
                : Double.isInfinite(value) ? value > 0 ? "1e999" : "-1e999" : Double.toString(value))
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String line(final long[] values) {
        return Arrays.stream(values).mapToObj(value -> value == Long.MIN_VALUE ? "null" : value + "i")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String json(final double[] values) {
        return values == null ? "null" : line(values);
    }

    private static String json(final long[] values) {
        return values == null ? "null" : line(values).replace("i", "");
    }

    private static String spelledDoubles(final String elements) {
        return ArraySamples.text(elements.isEmpty() ? new double[0] : Arrays.stream(elements.split(",", -1))
                .map(String::strip).mapToDouble(element -> element.equals("null") ? Double.NaN
                        : spelledDouble(element)).toArray());
    }

    // BigDecimal takes no more spellings than a decimal number has; it has no negative zero
    private static double spelledDouble(final String element) {
        final double value = new BigDecimal(element).doubleValue();
        return value == 0.0 && element.startsWith("-") ? -0.0 : value;
    }

    private static String spelledLongs(final String elements, final String suffix) {
        return ArraySamples.text(elements.isEmpty() ? new long[0] : Arrays.stream(elements.split(",", -1))
                .map(String::strip).mapToLong(element -> {
                    if (element.equals("null")) {
                        return Long.MIN_VALUE;
                    }
                    assertThat(element).endsWith(suffix);
                    return Long.parseLong(element.substring(0, element.length() - suffix.length()));
                }).toArray());
    }

    // the array columns of a row as text, null for NULL
    private static List<String> row(final CdbResult rows, final int row) {
        final List<String> texts = new ArrayList<>();
        for (int column = 0; column < rows.columnCount(); column++) {
            texts.add(rows.type(column).isArray() ? ArraySamples.at(rows, row, column) : null);
        }
        return texts;
    }

    private static List<String> embedded(final Cdb cdb, final String table, final String column) {
        final CdbResult rows = cdb.run("SELECT " + column + " FROM " + table + " ORDER BY ts");
        return IntStream.range(0, rows.rowCount()).mapToObj(row -> ArraySamples.at(rows, row, 0))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    // the column as /exec, /query and /query as JSON lines answer it, its type checked in the first two
    private static List<List<String>> answers(final Http http, final CdbServer server, final String table,
            final String column) throws Exception {
        final String select = "SELECT " + column + " FROM " + table + " ORDER BY ts";
        final String type = column.equals("d") ? "DOUBLE[]" : "LONG[]";
        final List<List<String>> answers = new ArrayList<>();
        for (final HttpResponse<String> answer : List.of(http.exec(server.port(), select, ""),
                http.post(server.port(), "/query", select))) {
            assertStatus(200, answer);
            assertThat(answer.body()).contains("\"columns\":[{\"name\":\"" + column + "\",\"type\":\"" + type + "\"}]");
            final String dataset = answer.body().substring(answer.body().indexOf("\"dataset\":[") + 11);
            answers.add(CELL.matcher(dataset).results().map(cell -> parsed(cell.group(1), type))
                    .collect(Collectors.toCollection(ArrayList::new)));
        }
        final HttpResponse<String> lines = http.post(server.port(), "/query?format=ndjson", select);
        assertStatus(200, lines);
        assertThat(lines.body().lines().findFirst().orElseThrow()).contains("\"type\":\"" + type + "\"");
        answers.add(lines.body().lines().skip(1).map(CELL::matcher).filter(Matcher::matches)
                .map(cell -> parsed(cell.group(1), type)).collect(Collectors.toCollection(ArrayList::new)));
        return answers;
    }

    private static String parsed(final String json, final String type) {
        if (json.equals("null")) {
            return null;
        }
        final String elements = json.substring(1, json.length() - 1);
        return type.equals("DOUBLE[]") ? spelledDoubles(elements) : spelledLongs(elements, "");
    }

    private static void insert(final Connection connection, final String table, final Mode mode,
            final List<double[]> doubles, final List<long[]> longs) throws SQLException {
        try (final PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + table + " VALUES (?, 1, ?, ?)")) {
            for (int i = 0; i < doubles.size(); i++) {
                insert.setLong(1, i);
                bind(insert, 2, mode, FLOAT8_ARRAY_OID, "float8", boxed(doubles.get(i)));
                bind(insert, 3, mode, INT8_ARRAY_OID, "int8", boxed(longs.get(i)));
                assertThat(insert.executeUpdate()).isOne();
            }
        }
    }

    // createArrayOf makes a binary value outside the simple mode; one read as text is bound as text
    private static void bind(final PreparedStatement insert, final int index, final Mode mode, final int oid,
            final String element, final Object[] values) throws SQLException {
        if (values == null) {
            insert.setNull(index, Types.ARRAY);
        } else if (mode == Mode.TEXT) {
            insert.setArray(index, new PgArray(insert.getConnection().unwrap(BaseConnection.class), oid,
                    Arrays.stream(values).map(value -> value == null ? "NULL" : value.toString())
                            .collect(Collectors.joining(",", "{", "}"))));
        } else {
            insert.setArray(index, insert.getConnection().createArrayOf(element, values));
        }
    }

    private static Double[] boxed(final double[] values) {
        return values == null ? null : Arrays.stream(values)
                .mapToObj(value -> Double.isNaN(value) ? null : value).toArray(Double[]::new);
    }

    private static Long[] boxed(final long[] values) {
        return values == null ? null : Arrays.stream(values)
                .mapToObj(value -> value == Long.MIN_VALUE ? null : value).toArray(Long[]::new);
    }

    // the column through getArray, whose type and form are checked
    private static List<String> select(final Connection connection, final String table, final String column,
            final Mode mode) throws SQLException {
        final boolean isDouble = column.equals("d");
        final List<String> texts = new ArrayList<>();
        try (final PreparedStatement select = connection.prepareStatement(
                "SELECT " + column + " FROM " + table + " ORDER BY ts");
             final ResultSet rows = select.executeQuery()) {
            assertThat(rows.getMetaData().getColumnType(1)).isEqualTo(Types.ARRAY);
            assertThat(rows.getMetaData().getColumnTypeName(1)).isEqualTo(isDouble ? "_float8" : "_int8");
            assertThat(rows.getMetaData().unwrap(PGResultSetMetaData.class).getFormat(1))
                    .isEqualTo(mode == Mode.BINARY ? 1 : 0);
            while (rows.next()) {
                final Array array = rows.getArray(1);
                if (array == null) {
                    texts.add(null);
                } else if (isDouble) {
                    texts.add(ArraySamples.text(Arrays.stream((Double[]) array.getArray())
                            .mapToDouble(value -> value == null ? Double.NaN : value).toArray()));
                } else {
                    texts.add(ArraySamples.text(Arrays.stream((Long[]) array.getArray())
                            .mapToLong(value -> value == null ? Long.MIN_VALUE : value).toArray()));
                }
            }
        }
        return texts;
    }

    // a store whose table probe is empty
    private Cdb probe() {
        final Cdb cdb = Cdb.open(root);
        cdb.run("CREATE TABLE probe (ts TIMESTAMP, n LONG, a DOUBLE[], c LONG[]) TIMESTAMP(ts) PARTITION BY DAY");
        return cdb;
    }

    private static Connection connect(final PgServer pg, final Mode mode) throws SQLException {
        // Loopback answers in milliseconds: the limits only bound a hung server.
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pg.port()
                + "/qdb?connectTimeout=5&socketTimeout=30&" + mode.option, "admin", "quest");
    }

    private static void assertStatus(final int expected, final HttpResponse<String> answer) {
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(expected);
    }

    private static byte[] ascii(final String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    /// How a PostgreSQL client sends its parameters and asks for its answers; a negative threshold asks for binary
    /// from the first run on.
    enum Mode {
        TEXT("binaryTransfer=false"),
        BINARY("prepareThreshold=-1"),
        SIMPLE("preferQueryMode=simple");

        private final String option;

        Mode(final String option) {
            this.option = option;
        }
    }
}
