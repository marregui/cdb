package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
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
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.PGResultSetMetaData;
import org.postgresql.util.PGobject;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.server.wire.ArrowReader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `BINARY` through every door, in and out: line protocol, JSON lines, query parameters, the JSON and Arrow answers,
/// and the parameters and answers of the PostgreSQL wire in text, in binary and in its simple query mode. What a door
/// refuses is refused by name and stores nothing. The large value comes from a seed printed and replayed through
/// `cdb.binary_wire.seed`.
class BinaryWireTest {

    private static final InetSocketAddress BIND = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    private static final long SEED = Long.getLong("cdb.binary_wire.seed", System.nanoTime());
    // over 1 MiB, and no multiple of three, so that its base64 is padded
    private static final int LARGE = (1 << 20) + 12_346;
    // Loopback answers in milliseconds; this only bounds a hung server.
    private static final Duration TIMEOUT = Duration.ofSeconds(20L);
    private static final Pattern CELL = Pattern.compile("\\[(?:null|\"([A-Za-z0-9+/=]*+)\")]");
    private static final String NOT_BASE64 = "refuse text that is not padded base64 for BINARY column [table=probe,"
            + " column=";

    @TempDir
    private Path root;

    /// The line protocol takes base64 in a quoted field of a declared column, whose name it matches in any case.
    @Test
    void lineProtocolTakesBase64() throws Exception {
        final List<byte[]> values = values();
        final StringBuilder body = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            final byte[] value = values.get(i);
            body.append("probe n=1i");
            // a field left out is the line protocol's NULL
            if (value != null) {
                body.append(i % 2 == 0 ? ",b=\"" : ",B=\"").append(base64(value)).append('"');
            }
            body.append(' ').append(i * 1_000L).append('\n');
        }
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            assertStatus(204, http.post(server.port(), "/write", body.toString()));
            assertStored(cdb, values);
        }
    }

    /// JSON lines take base64 in a string of a declared column; `null` and a member left out are NULL.
    @Test
    void jsonLinesTakeBase64() throws Exception {
        final List<byte[]> values = values();
        final StringBuilder body = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            final byte[] value = values.get(i);
            body.append("{\"ts\":").append(i).append(",\"b\":")
                    .append(value == null ? "null" : '"' + base64(value) + '"').append("}\n");
        }
        body.append("{\"ts\":").append(values.size()).append(",\"n\":1}\n");
        values.add(null);
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            assertStatus(204, http.post(server.port(), "/ingest/probe", body.toString()));
            assertStored(cdb, values);
        }
    }

    /// Text that is not padded base64, in the alphabet of RFC 4648 section 4, refuses the whole body by its column and
    /// line at both write doors, as does a value that is no text; neither stores a row.
    @Test
    void writeDoorsRefuseWhatIsNotBase64() throws Exception {
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            for (final String text : List.of("3q0", "3q0=\\n", "3q0 ", "3-0_", "=", "====", "3q=0", "\\\\xdead", "é+/=",
                    "3q0=3q0=")) {
                final HttpResponse<String> lines = http.post(server.port(), "/ingest/probe",
                        "{\"ts\":1,\"b\":\"3q0=\"}\n{\"ts\":2,\"b\":\"" + text + "\"}\n");
                assertThat(lines.statusCode()).as("%s: %s", text, lines.body()).isEqualTo(400);
                assertThat(lines.body()).as(text).contains(NOT_BASE64 + "b, chars=").contains("\"line\":2");
            }
            for (final String text : List.of("3q0", "3q0 ", "3-0_", "=", "3q=0")) {
                final HttpResponse<String> write = http.post(server.port(), "/write",
                        "probe b=\"3q0=\" 1000\nprobe b=\"" + text + "\" 2000\n");
                assertThat(write.statusCode()).as("%s: %s", text, write.body()).isEqualTo(400);
                assertThat(write.body()).as(text).contains(NOT_BASE64 + "b, chars=").contains("\"line\":2");
            }
            for (final String value : List.of("1", "1.5", "true", "[1]", "{}")) {
                final HttpResponse<String> lines = http.post(server.port(), "/ingest/probe",
                        "{\"ts\":1,\"b\":\"3q0=\"}\n{\"ts\":2,\"b\":" + value + "}\n");
                assertThat(lines.statusCode()).as("%s: %s", value, lines.body()).isEqualTo(400);
                assertThat(lines.body()).as(value).contains("column=b").contains("\"line\":2");
            }
            assertThat(cdb.run("SELECT count() FROM probe").getLong(0, 0)).isZero();
            assertStatus(204, http.post(server.port(), "/write", "probe b=\"3q0=\" 1000\n"));
            assertStored(cdb, List.of(new byte[] {(byte) 0xde, (byte) 0xad}));
        }
    }

    /// A `BINARY` column that is dropped and made again as text, or the other way, takes the next text as its type
    /// says, with nothing kept from before.
    @Test
    void aChangedColumnReadsTextByItsType() throws Exception {
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            assertStatus(204, http.post(server.port(), "/write", "probe b=\"3q0=\" 1000\n"));
            cdb.run("ALTER TABLE probe DROP COLUMN b");
            assertStatus(204, http.post(server.port(), "/write", "probe b=\"3q0=\" 2000\n"));
            assertThat(cdb.run("SELECT b FROM probe").type(0)).isEqualTo(CdbType.VARCHAR);
            cdb.run("ALTER TABLE probe DROP COLUMN b");
            cdb.run("ALTER TABLE probe ADD COLUMN b BINARY");
            assertStatus(204, http.post(server.port(), "/write", "probe b=\"3q0=\" 3000\n"));
            assertThat(cdb.run("SELECT b FROM probe ORDER BY ts DESC LIMIT 1").getBinary(0, 0))
                    .containsExactly(0xde, 0xad);
        }
    }

    /// A text for a column the table lacks makes a `VARCHAR`, base64 or not, and so does one for a table nobody made.
    @Test
    void aMissingColumnBecomesText() throws Exception {
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            assertStatus(204, http.post(server.port(), "/ingest/probe", "{\"ts\":1,\"b\":\"3q0=\",\"j\":\"3q0=\"}\n"));
            assertStatus(204, http.post(server.port(), "/write", "probe b=\"3q0=\",w=\"3q0=\" 2000\n"));
            assertStatus(204, http.post(server.port(), "/write", "fresh b=\"3q0=\" 2000\n"));
            final CdbResult bytes = cdb.run("SELECT b FROM probe WHERE b = decode('3q0=', 'base64')");
            assertThat(bytes.type(0)).isEqualTo(CdbType.BINARY);
            assertThat(bytes.rowCount()).isEqualTo(2);
            final CdbResult texts = cdb.run("SELECT max(j), max(w) FROM probe");
            assertThat(List.of(texts.type(0), texts.type(1))).containsExactly(CdbType.VARCHAR, CdbType.VARCHAR);
            assertThat(texts.getText(0, 0)).isEqualTo("3q0=");
            assertThat(texts.getText(0, 1)).isEqualTo("3q0=");
            assertThat(cdb.run("SELECT b FROM fresh").type(0)).isEqualTo(CdbType.VARCHAR);
        }
    }

    /// `/exec`, `/query` and its JSON lines answer base64 with its padding under the type's name, a value over a
    /// mebibyte included.
    @Test
    void jsonAnswersAreBase64() throws Exception {
        final List<byte[]> values = values();
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            append(cdb, values);
            final String sql = "SELECT b FROM probe ORDER BY ts";
            final String body = "{\"sql\":\"" + sql + "\"}";
            for (final HttpResponse<String> answer : List.of(http.exec(server.port(), sql, ""),
                    http.post(server.port(), "/query", body),
                    http.post(server.port(), "/query?format=ndjson", body))) {
                assertStatus(200, answer);
                assertThat(answer.body()).contains("{\"name\":\"b\",\"type\":\"BINARY\"}");
                assertSame(cells(answer.body()), values);
            }
        }
    }

    /// A text parameter of `/query` becomes bytes through a cast from hex or through `decode`; the limit of the body
    /// counts the base64, not the bytes.
    @Test
    void aQueryParameterIsCastOrDecoded() throws Exception {
        final byte[] large = Arrays.copyOf(values().getLast(), CdbServer.MAX_QUERY_BYTES / 4 * 3 - 1_000);
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http()) {
            assertStatus(200, http.post(server.port(), "/query", "{\"sql\":\"INSERT INTO probe (ts, b) VALUES"
                    + " (0, $1::BINARY), (1, decode($2, 'base64')), (2, decode($3, 'hex')), (3, $4::BINARY)\","
                    + "\"params\":[\"\\\\xDEad\",\"" + base64(large) + "\",\"00ff\",null]}"));
            assertStored(cdb, Arrays.asList(new byte[] {(byte) 0xde, (byte) 0xad}, large, new byte[] {0, -1}, null));
            final HttpResponse<String> found = http.post(server.port(), "/query",
                    "{\"sql\":\"SELECT b FROM probe WHERE b = decode($1, 'base64')\",\"params\":[\"3q0=\"]}");
            assertStatus(200, found);
            assertThat(cells(found.body())).hasSize(1);
            final HttpResponse<String> over = http.post(server.port(), "/query",
                    "{\"sql\":\"SELECT length(decode($1, 'base64'))\",\"params\":[\""
                            + base64(Arrays.copyOf(large, CdbServer.MAX_QUERY_BYTES / 4 * 3)) + "\"]}");
            assertThat(over.statusCode()).isEqualTo(413);
            assertThat(over.body()).contains("refuse body over the limit");
        }
    }

    /// `/arrow` answers the type `Binary`, NULL and the empty value apart.
    @Test
    void arrowAnswersBinary() throws Exception {
        final List<byte[]> values = values();
        try (final Cdb cdb = probe();
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            append(cdb, values);
            final HttpResponse<byte[]> answer = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                    + server.port() + "/arrow?query="
                    + URLEncoder.encode("SELECT b FROM probe ORDER BY ts", StandardCharsets.UTF_8)))
                    .timeout(TIMEOUT).build(), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(answer.statusCode()).isEqualTo(200);
            final ArrowReader.Stream read = ArrowReader.read(answer.body());
            assertThat(read.columns()).containsExactly(new ArrowReader.Column("b", CdbType.BINARY));
            assertSame(read.rows().stream().map(row -> (byte[]) row.getFirst()).toList(), values);
        }
    }

    /// Every value goes in as a parameter, in binary through `setBytes` and in the text form, and comes back through
    /// `getBytes`; the answer names the type `bytea` and has the form the mode asks for.
    @ParameterizedTest
    @EnumSource(Mode.class)
    void postgresTakesAndAnswersBytes(final Mode mode) throws Exception {
        final List<byte[]> values = values();
        try (final Cdb cdb = probe();
             final PgServer pg = PgServer.start(cdb, BIND);
             final Connection connection = connect(pg, mode)) {
            for (final boolean isText : new boolean[] {false, true}) {
                cdb.run("TRUNCATE TABLE probe");
                try (final PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO probe (ts, b) VALUES (?, ?)")) {
                    for (int i = 0; i < values.size(); i++) {
                        insert.setLong(1, i);
                        bind(insert, 2, values.get(i), isText);
                        assertThat(insert.executeUpdate()).isOne();
                    }
                }
                assertStored(cdb, values);
            }
            final List<byte[]> read = new ArrayList<>();
            try (final PreparedStatement select = connection.prepareStatement("SELECT b FROM probe ORDER BY ts");
                 final ResultSet rows = select.executeQuery()) {
                assertThat(rows.getMetaData().getColumnType(1)).isEqualTo(Types.BINARY);
                assertThat(rows.getMetaData().getColumnTypeName(1)).isEqualTo("bytea");
                assertThat(rows.getMetaData().unwrap(PGResultSetMetaData.class).getFormat(1))
                        .isEqualTo(mode == Mode.BINARY ? 1 : 0);
                while (rows.next()) {
                    read.add(rows.getBytes(1));
                }
            }
            assertSame(read, values);
            try (final PreparedStatement select = connection.prepareStatement(
                    "SELECT count() FROM probe WHERE b = ?")) {
                for (final boolean isText : new boolean[] {false, true}) {
                    bind(select, 1, values.getLast(), isText);
                    try (final ResultSet rows = select.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getLong(1)).isOne();
                    }
                }
            }
        }
    }

    /// The text form is a backslash, an x and two lowercase digits a byte, and Describe names the type of a statement's
    /// answer before it runs.
    @Test
    void postgresTextIsHex() throws Exception {
        try (final Cdb cdb = probe();
             final PgServer pg = PgServer.start(cdb, BIND);
             final Connection connection = connect(pg, Mode.TEXT)) {
            append(cdb, List.of(new byte[] {0, (byte) 0xab, -1}, new byte[0]));
            try (final PreparedStatement select = connection.prepareStatement("SELECT b FROM probe ORDER BY ts")) {
                assertThat(select.getMetaData().getColumnTypeName(1)).isEqualTo("bytea");
                try (final ResultSet rows = select.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("\\x00abff");
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("\\x");
                }
            }
        }
    }

    /// A text parameter that is the hex form is a `BINARY` where one goes, with a cast or without, as the text of an
    /// array is an array; any other text is refused.
    @ParameterizedTest
    @EnumSource(Mode.class)
    void postgresTakesATextParameter(final Mode mode) throws Exception {
        try (final Cdb cdb = probe();
             final PgServer pg = PgServer.start(cdb, BIND);
             final Connection connection = connect(pg, mode)) {
            for (final String parameter : List.of("?", "?::BYTEA")) {
                try (final PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO probe (ts, b) VALUES (1, " + parameter + ')')) {
                    insert.setString(1, "\\xdead");
                    assertThat(insert.executeUpdate()).isOne();
                    insert.setString(1, "dead");
                    assertThatThrownBy(insert::executeUpdate).isInstanceOf(SQLException.class)
                            .hasMessageContaining("refuse bytea text without the \\x of its hex form");
                }
            }
            try (final PreparedStatement select = connection.prepareStatement(
                    "SELECT count() FROM probe WHERE b = ?")) {
                select.setString(1, "\\xDEAD");
                try (final ResultSet rows = select.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(2L);
                }
            }
            final byte[] dead = {(byte) 0xde, (byte) 0xad};
            assertStored(cdb, List.of(dead, dead));
        }
    }

    /// A text parameter that is not the hex form is refused by name with nothing stored, and the connection then
    /// answers.
    @Test
    void postgresRefusesTextThatIsNotHex() throws Exception {
        final List<List<String>> refused = List.of(
                List.of("dead", "refuse bytea text without the \\x of its hex form [chars=4]"),
                List.of("", "refuse bytea text without the \\x of its hex form [chars=0]"),
                List.of("\\000\\377", "refuse bytea text without the \\x of its hex form [chars=8]"),
                List.of("\\xde'd", "invalid hex digit in bytea text [offset=4]"),
                List.of("\\xde ad", "invalid hex digit in bytea text [offset=4]"),
                List.of("\\xdea", "refuse bytea text of an odd number of hex digits [digits=3]"));
        try (final Cdb cdb = probe();
             final PgServer pg = PgServer.start(cdb, BIND);
             final Connection connection = connect(pg, Mode.TEXT)) {
            for (final List<String> each : refused) {
                assertThatThrownBy(() -> {
                    try (final PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO probe (ts, b) VALUES (1, ?)")) {
                        insert.setObject(1, bytea(each.getFirst()));
                        insert.execute();
                    }
                }).as(each.getFirst()).isInstanceOf(SQLException.class).hasMessageContaining(each.getLast());
                try (final Statement count = connection.createStatement();
                     final ResultSet rows = count.executeQuery("SELECT count() FROM probe")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isZero();
                }
            }
        }
    }

    // NULL, the empty value, one to three bytes about the padding of base64, every byte, and one over a mebibyte that
    // starts and ends with 0x00 and 0xFF
    private static List<byte[]> values() {
        System.out.println("BinaryWireTest seed=" + SEED);
        final byte[] every = new byte[256];
        for (int i = 0; i < every.length; i++) {
            every[i] = (byte) i;
        }
        final byte[] large = new byte[LARGE];
        new Random(SEED).nextBytes(large);
        large[0] = 0;
        large[1] = -1;
        large[LARGE - 2] = -1;
        large[LARGE - 1] = 0;
        return new ArrayList<>(Arrays.asList(null, new byte[0], new byte[] {0}, new byte[] {-1, 0},
                new byte[] {0, -1, 0}, every, null, large));
    }

    // a store whose table probe is empty
    private Cdb probe() {
        final Cdb cdb = Cdb.open(root);
        cdb.run("CREATE TABLE probe (ts TIMESTAMP, n LONG, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        return cdb;
    }

    private static void append(final Cdb cdb, final List<byte[]> values) {
        try (final CdbAppender appender = cdb.appender()) {
            for (int i = 0; i < values.size(); i++) {
                appender.table("probe").binaryColumn("b", values.get(i)).at(i);
            }
        }
    }

    // the text form is sent as a parameter of the type bytea, setBytes always in binary outside the simple mode
    private static void bind(final PreparedStatement statement, final int index, final byte[] value,
            final boolean isText) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.BINARY);
        } else if (isText) {
            statement.setObject(index, bytea("\\x" + HexFormat.of().formatHex(value)));
        } else {
            statement.setBytes(index, value);
        }
    }

    private static PGobject bytea(final String text) throws SQLException {
        final PGobject value = new PGobject();
        value.setType("bytea");
        value.setValue(text);
        return value;
    }

    private static String base64(final byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }

    // the rows of one column in a JSON answer, in either form
    private static List<byte[]> cells(final String json) {
        final List<byte[]> cells = new ArrayList<>();
        final Matcher cell = CELL.matcher(json);
        while (cell.find()) {
            final String text = cell.group(1);
            if (text != null) {
                assertThat(text.length() % 4).as("padded").isZero();
            }
            cells.add(text == null ? null : Base64.getDecoder().decode(text));
        }
        return cells;
    }

    private static void assertStored(final Cdb cdb, final List<byte[]> values) {
        final CdbResult rows = cdb.run("SELECT b FROM probe ORDER BY ts");
        final List<byte[]> stored = new ArrayList<>();
        for (int row = 0; row < rows.rowCount(); row++) {
            stored.add(rows.getBinary(row, 0));
        }
        assertSame(stored, values);
    }

    private static void assertSame(final List<byte[]> actual, final List<byte[]> expected) {
        assertThat(actual).hasSameSizeAs(expected);
        for (int i = 0; i < expected.size(); i++) {
            // a failure prints the value's number, not a mebibyte
            assertThat(Arrays.equals(actual.get(i), expected.get(i))).as("value %d", i).isTrue();
        }
    }

    private static Connection connect(final PgServer pg, final Mode mode) throws SQLException {
        // Loopback answers in milliseconds: the limits only bound a hung server.
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pg.port()
                + "/qdb?connectTimeout=5&socketTimeout=30&" + mode.option, "admin", "quest");
    }

    private static void assertStatus(final int expected, final HttpResponse<String> answer) {
        assertThat(answer.statusCode()).as("%.300s", answer.body()).isEqualTo(expected);
    }

    /// How a PostgreSQL client sends its parameters and asks for its answers; a negative threshold asks for binary
    /// from the first run on.
    private enum Mode {
        TEXT("binaryTransfer=false"),
        BINARY("prepareThreshold=-1"),
        SIMPLE("preferQueryMode=simple");

        private final String option;

        Mode(final String option) {
            this.option = option;
        }
    }
}
