package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;

/// pgjdbc renders a setLong binding as an INT8 cast when it uses the simple wire protocol.
class PgSimpleModeLongBindE2eTest {

    /// Binding microseconds and a long value lands the same numbers in the corresponding columns.
    @Test
    void simpleModeBindsLongValuesToTimestampAndLong(@TempDir final Path root) throws Exception {
        final long micros = 1_780_307_200_000_000L;
        final long reading = Long.MAX_VALUE;
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        try (final Cdb cdb = Cdb.open(root);
             final PgServer pg = PgServer.start(cdb, loopback)) {
            cdb.run("CREATE TABLE readings (ts TIMESTAMP DESIGNATED PARTITION BY DAY, value LONG)");
            // Loopback requests answer in milliseconds. These deadlines bound a stalled listener.
            final String url = "jdbc:postgresql://127.0.0.1:" + pg.port() + "/cdb"
                    + "?sslmode=disable&connectTimeout=5&socketTimeout=10&preferQueryMode=simple";
            try (final Connection db = DriverManager.getConnection(url, "admin", "");
                 final PreparedStatement insert = db.prepareStatement("INSERT INTO readings VALUES (?, ?)")) {
                insert.setLong(1, micros);
                insert.setLong(2, reading);
                assertThat(insert.executeUpdate()).isEqualTo(1);
            }
            final CdbResult rows = cdb.run("SELECT ts, value FROM readings");
            assertThat(rows.rowCount()).isEqualTo(1);
            assertThat(rows.getLong(0, 0)).isEqualTo(micros);
            assertThat(rows.getLong(0, 1)).isEqualTo(reading);
        }
    }
}
