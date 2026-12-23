package dev.marregui.cdb.internal.server.wire;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.util.PSQLException;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.server.PgServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/// An error's position (the `P` field, from 1) points into the text the client sent, not the text cdb ran after the
/// wire split a simple query into statements, stripped them, or bound an extended query's parameters.
class PgErrorPositionTest {

    // what pgjdbc sends for `select ?, hour()`: its `?` numbered as PostgreSQL's placeholder
    private static final String PARSED = "select $1, hour()";

    @TempDir
    private Path root;

    /// A positioned error in a later statement of a simple query, or after leading spaces, points at its call in the
    /// whole query text.
    @Test
    void simpleQueryPositionsCountFromTheQueryText() throws SQLException {
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Connection connection = DriverManager.getConnection(url(server, "simple"), credentials());
             final Statement statement = connection.createStatement()) {
            for (final String sql : new String[] {"select hour()", "select 1; select hour()", "  select hour()",
                "select 1;\n\n  select 2; select hour()"}) {
                final PSQLException e = catchThrowableOfType(PSQLException.class, () -> statement.execute(sql));
                assertThat(e.getServerErrorMessage().getPosition()).as(sql).isEqualTo(sql.lastIndexOf("hour") + 1);
            }
        }
    }

    /// A positioned error of a bound statement points at its call in the parsed text, whatever the length of the
    /// values bound before it, when the portal runs and when the statement alone is described.
    @Test
    void extendedQueryPositionsCountFromTheParsedText() throws SQLException {
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Connection connection = DriverManager.getConnection(url(server, "extended"), credentials());
             final PreparedStatement query = connection.prepareStatement("select ?, hour()")) {
            query.setString(1, "a long bound parameter value of many characters");
            final PSQLException run = catchThrowableOfType(PSQLException.class, query::executeQuery);
            assertThat(run.getServerErrorMessage().getPosition()).isEqualTo(PARSED.indexOf("hour") + 1);
            final PSQLException described = catchThrowableOfType(PSQLException.class, query::getMetaData);
            assertThat(described.getServerErrorMessage().getPosition()).isEqualTo(PARSED.indexOf("hour") + 1);
        }
    }

    /// A character outside the BMP before the error counts once, as PostgreSQL counts characters, in a simple query
    /// and in a bound statement whose value holds one too.
    @Test
    void positionsCountCharactersNotChars() throws SQLException {
        final String emoji = new String(Character.toChars(0x1F600));
        try (final Cdb cdb = Cdb.open(root);
             final PgServer server = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Connection simple = DriverManager.getConnection(url(server, "simple"), credentials());
             final Statement statement = simple.createStatement();
             final Connection extended = DriverManager.getConnection(url(server, "extended"), credentials());
             final PreparedStatement query = extended.prepareStatement("select ?, '" + emoji + "', hour()")) {
            for (final String sql : new String[] {"select '" + emoji + "', hour()",
                "select 1;\tselect '" + emoji + emoji + "' x, hour()"}) {
                final PSQLException e = catchThrowableOfType(PSQLException.class, () -> statement.execute(sql));
                assertThat(e.getServerErrorMessage().getPosition()).as(sql).isEqualTo(characterPosition(sql));
            }
            query.setString(1, emoji + emoji);
            final String parsed = "select $1, '" + emoji + "', hour()";
            final PSQLException run = catchThrowableOfType(PSQLException.class, query::executeQuery);
            assertThat(run.getServerErrorMessage().getPosition()).isEqualTo(characterPosition(parsed));
            final PSQLException described = catchThrowableOfType(PSQLException.class, query::getMetaData);
            assertThat(described.getServerErrorMessage().getPosition()).isEqualTo(characterPosition(parsed));
        }
    }

    /// An offset inside a bound literal is its placeholder's, an offset after it moves by the length the binding
    /// added, and one past the statement's end has no position.
    @Test
    void boundOffsetsMapToTheParsedText() {
        final PgSql.Located bound = PgSql.bound("select $1, $2", new String[] {"'abcdef'", "7"});
        assertThat(bound.sql()).isEqualTo("select 'abcdef', 7");
        assertThat(bound.offset(0)).isZero();
        assertThat(bound.offset(7)).isEqualTo(7);
        assertThat(bound.offset(10)).isEqualTo(7);
        assertThat(bound.offset(15)).isEqualTo(9);
        assertThat(bound.offset(17)).isEqualTo(11);
        assertThat(bound.offset(18)).isEqualTo(13);
        assertThat(bound.offset(19)).isEqualTo(-1);
        assertThat(bound.offset(-1)).isEqualTo(-1);
        final PgSql.Located later = PgSql.statements(" select 1 ;\n select x").getLast();
        assertThat(later.sql()).isEqualTo("select x");
        assertThat(later.offset(7)).isEqualTo(20);
    }

    // the P field PostgreSQL sends for an error at the last `hour` of `sql`: its characters before it, plus one
    private static int characterPosition(final String sql) {
        return sql.codePointCount(0, sql.lastIndexOf("hour")) + 1;
    }

    private static String url(final PgServer server, final String mode) {
        return "jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?connectTimeout=5&socketTimeout=30&preferQueryMode=" + mode;
    }

    private static Properties credentials() {
        final Properties credentials = new Properties();
        credentials.setProperty("user", "admin");
        credentials.setProperty("password", "quest");
        return credentials;
    }
}
