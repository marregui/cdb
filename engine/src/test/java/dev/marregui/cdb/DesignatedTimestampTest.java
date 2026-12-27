package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// A result names its designated timestamp as QuestDB's `/exec` does in `"timestamp"`: the table's designated column
/// where the query keeps it, not the first TIMESTAMP column, and -1 where the query has none.
class DesignatedTimestampTest {

    @TempDir
    private Path root;

    /// A table whose first TIMESTAMP column is not its designated one: `select *` and a projection that keeps `ts`
    /// name `ts`; a projection without it and an aggregate name none.
    @Test
    void theDesignatedColumnIsNamedNotTheFirstTimestamp() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE x (a TIMESTAMP, ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO x VALUES ('2026-11-15T00:00:00Z', '2026-11-15T01:00:00Z', 1)");

            assertThat(cdb.run("SELECT * FROM x").timestampIndex()).isEqualTo(1);
            assertThat(cdb.run("SELECT v, ts FROM x").timestampIndex()).isEqualTo(1);
            assertThat(cdb.run("SELECT a, v FROM x").timestampIndex()).isEqualTo(-1);
            assertThat(cdb.run("SELECT count() FROM x").timestampIndex()).isEqualTo(-1);
        }
    }

    /// Ordering and projecting a nanosecond timestamp keeps its designation and type.
    @Test
    void designatesNanoseconds() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE x (a TIMESTAMP, ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO x VALUES (0, 999), (0, 1000)");
            final CdbResult result = cdb.run("SELECT a, ts FROM x ORDER BY ts DESC LIMIT 1");
            assertThat(result.timestampIndex()).isEqualTo(1);
            assertThat(result.type(1)).isEqualTo(CdbType.TIMESTAMP_NS);
            assertThat(result.getLong(0, 1)).isEqualTo(1000);
            assertThat(cdb.run("SELECT ts FROM x ORDER BY ts").timestampIndex()).isZero();
            cdb.run("CREATE TABLE y (ts TIMESTAMP_NS DESIGNATED PARTITION BY DAY)");
            cdb.run("INSERT INTO y VALUES (-1)");
            final CdbResult inline = cdb.run("SELECT * FROM y");
            assertThat(inline.timestampIndex()).isZero();
            assertThat(inline.type(0)).isEqualTo(CdbType.TIMESTAMP_NS);
            assertThat(inline.getLong(0, 0)).isEqualTo(-1);
        }
    }

    /// ORDER BY as QuestDB's: the designated column stays named when it is the first key, in either direction; a
    /// first key that is another selected TIMESTAMP column becomes the named one; any other first key names none.
    @Test
    void orderByNamesTheFirstKeyWhenItIsATimestamp() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE x (a TIMESTAMP, ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO x VALUES ('2026-11-15T00:00:00Z', '2026-11-15T01:00:00Z', 1)");

            assertThat(cdb.run("SELECT * FROM x ORDER BY ts DESC").timestampIndex()).isEqualTo(1);
            assertThat(cdb.run("SELECT * FROM x ORDER BY ts, v").timestampIndex()).isEqualTo(1);
            assertThat(cdb.run("SELECT * FROM x ORDER BY a").timestampIndex()).isEqualTo(0);
            assertThat(cdb.run("SELECT * FROM x ORDER BY v").timestampIndex()).isEqualTo(-1);
            assertThat(cdb.run("SELECT * FROM x ORDER BY v, ts").timestampIndex()).isEqualTo(-1);
            assertThat(cdb.run("SELECT a, v FROM x ORDER BY a").timestampIndex()).isEqualTo(0);
            assertThat(cdb.run("SELECT a FROM x UNION ALL SELECT a FROM x ORDER BY a").timestampIndex()).isEqualTo(0);
        }
    }
}
