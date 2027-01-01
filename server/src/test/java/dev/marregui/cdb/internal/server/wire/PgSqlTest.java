package dev.marregui.cdb.internal.server.wire;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.server.PgServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the PostgreSQL wire reads in a statement's text before cdb does: where a statement ends, which are comments
/// only, which the session answers itself, and where a parameter stands.
class PgSqlTest {

    @TempDir
    private Path root;

    /// A client reads each session parameter a driver asks for, with a comment before the statement or capitals in the
    /// name too; a name cdb does not have is its parser's to refuse.
    @Test
    void showAnswersTheSessionParameters() throws SQLException {
        final Map<String, String> values = Map.ofEntries(Map.entry("server_version", PgSql.SERVER_VERSION),
                Map.entry("server_version_num", PgSql.SERVER_VERSION_NUM), Map.entry("server_encoding", "UTF8"),
                Map.entry("client_encoding", "UTF8"), Map.entry("DateStyle", "ISO, MDY"),
                Map.entry("integer_datetimes", "on"), Map.entry("standard_conforming_strings", "on"),
                Map.entry("TimeZone", "UTC"), Map.entry("time zone", "UTC"),
                Map.entry("TRANSACTION ISOLATION LEVEL", "read committed"),
                Map.entry("transaction_isolation", "read committed"), Map.entry("search_path", "\"$user\", public"),
                Map.entry("max_identifier_length", "63"), Map.entry("is_superuser", "off"));
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                     + "/qdb?connectTimeout=5&socketTimeout=30&preferQueryMode=simple", credentials());
             final Statement statement = connection.createStatement()) {
            for (final Map.Entry<String, String> value : values.entrySet()) {
                try (final ResultSet rows = statement.executeQuery("SHOW " + value.getKey())) {
                    assertThat(rows.next()).as(value.getKey()).isTrue();
                    assertThat(rows.getString(1)).as(value.getKey()).isEqualTo(value.getValue());
                    assertThat(rows.next()).as(value.getKey()).isFalse();
                }
            }
            try (final ResultSet rows = statement.executeQuery("-- a comment\n/* and another */ SELECT 7")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(7L);
            }
        }
        assertThat(PgSql.local("SHOW no_such_parameter")).isNull();
    }

    /// A semicolon in a quoted text, a quoted name or a comment ends no statement, a doubled quote does not close its
    /// text, and a text of comments and spaces alone is no statement.
    @Test
    void aStatementEndsAtItsOwnSemicolon() {
        assertThat(PgSql.split("select ';''; '; select \";\" ; select 1 -- a; b\n + 2; select /* ; */ 3"))
                .containsExactly("select ';''; '", "select \";\"", "select 1 -- a; b\n + 2", "select /* ; */ 3");
        assertThat(PgSql.split("-- a\n ; /* b */ /* c */ ; ;")).isEmpty();
        assertThat(PgSql.split("/ 2; - 1")).containsExactly("/ 2", "- 1");
        // what would start a comment, cut off after its first character
        assertThat(PgSql.split("select 1 -")).containsExactly("select 1 -");
        assertThat(PgSql.split("select 1 /")).containsExactly("select 1 /");
    }

    /// A text, a name or a comment left open runs to the end of what was sent, its semicolons with it, so that cdb's
    /// parser sees the whole of it and reports it.
    @Test
    void whatIsLeftOpenRunsToTheEnd() {
        for (final String open : new String[] {"select 'a; b", "select \"a; b", "select 1 /* a; b", "select 1 -- a; b",
            "select 'a; b''"}) {
            assertThat(PgSql.split(open)).as(open).containsExactly(open);
        }
    }

    /// The statements a driver or a pool sends for a PostgreSQL session answer their own tags, and a DEALLOCATE names
    /// the statement it drops as PostgreSQL folds it, or none.
    @Test
    void sessionStatementsAnswerTheirTags() {
        assertThat(PgSql.local("LISTEN jobs").tag()).isEqualTo("LISTEN");
        assertThat(PgSql.local("unlisten *").tag()).isEqualTo("UNLISTEN");
        assertThat(PgSql.local("DISCARD PLANS").tag()).isEqualTo("DISCARD");
        assertThat(PgSql.local("discard /* every */ all").tag()).isEqualTo("DISCARD ALL");
        assertThat(PgSql.local("DEALLOCATE \"S \"\"1\"").column()).isNull();
        assertThat(PgSql.local("DEALLOCATE \"S \"\"1\"").value()).isEqualTo("S \"1");
        assertThat(PgSql.local("deallocate prepare S_1;").value()).isEqualTo("s_1");
        assertThat(PgSql.local("RESET ALL")).isEqualTo(PgSql.Local.command("RESET"));
        assertThat(PgSql.local("RESET cdb.max_lag_ms")).isEqualTo(PgSql.Local.lag("RESET", null));
        assertThat(PgSql.local("DEALLOCATE")).isEqualTo(PgSql.Local.command("DEALLOCATE"));
    }

    /// The first word is found behind comments, spaces and parentheses.
    @Test
    void theKeywordIsTheFirstWord() {
        assertThat(PgSql.keyword(" -- select\n /* insert */ ((Update t")).isEqualTo("UPDATE");
        assertThat(PgSql.keyword("-1")).isEmpty();
        assertThat(PgSql.keyword("/* select")).isEmpty();
    }

    /// `$n` is a parameter outside quotes and comments and not inside a name; `$` alone is none.
    @Test
    void parametersStandOutsideTextsAndNames() {
        assertThat(PgSql.parameterCount("select $2, '$9', \"$8\", a$7, a_$6, $$5, $ /* $4 */ -- $3")).isEqualTo(2);
        assertThat(PgSql.parameterCount("select $")).isZero();
        assertThat(PgSql.parameterCount("select $x")).isZero();
        assertThat(PgSql.bind("select $2, $1, '$1'", new String[] {"1", "'b'"})).isEqualTo("select 'b', 1, '$1'");
    }

    /// A parameter with no value bound, and one past what the protocol can count, are refused by name.
    @Test
    void parametersOutOfRangeAreRefused() {
        final String[] one = {"1"};
        assertThatThrownBy(() -> PgSql.bind("select $2", one)).isInstanceOf(CdbException.class)
                .hasMessageContaining("unbound parameter [parameter=$2, bound=1]");
        assertThatThrownBy(() -> PgSql.bind("select $0", one)).isInstanceOf(CdbException.class)
                .hasMessageContaining("unbound parameter [parameter=$0, bound=1]");
        assertThatThrownBy(() -> PgSql.parameterCount("select $65536")).isInstanceOf(CdbException.class)
                .hasMessageContaining("refuse parameter over the limit [parameter=$65536, limit=65535]");
        assertThatThrownBy(() -> PgSql.parameterCount("select $99999999999")).isInstanceOf(CdbException.class)
                .hasMessageContaining("refuse parameter over the limit [parameter=$99999999999, limit=65535]");
    }

    private static Properties credentials() {
        final Properties credentials = new Properties();
        credentials.setProperty("user", "admin");
        credentials.setProperty("password", "quest");
        return credentials;
    }
}
