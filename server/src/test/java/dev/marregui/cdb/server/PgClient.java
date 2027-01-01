package dev.marregui.cdb.server;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/// The PostgreSQL driver's connection to a server of a test.
public final class PgClient {

    private PgClient() {
    }

    /// A connection to the loopback `port` in the driver's query mode `mode`, `simple` or `extended`.
    public static Connection connect(final int port, final String mode) throws SQLException {
        // loopback answers in milliseconds; ten seconds only bounds a hung server
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port
                + "/qdb?user=admin&password=quest&sslmode=disable&socketTimeout=10&preferQueryMode=" + mode);
    }
}
