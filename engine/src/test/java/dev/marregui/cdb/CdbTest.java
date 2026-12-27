package dev.marregui.cdb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The facade end to end, parser to store: the conventions the planner and the operators must share, checked where
/// they meet rather than on each side alone.
class CdbTest {

    @TempDir
    private Path root;

    /// `LIMIT -n` keeps the last n rows, as QuestDB's `select x from long_sequence(5) limit -2` gives 4 and 5.
    @Test
    void negativeLimitKeepsTheLastRows() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult result = cdb.run("SELECT x FROM long_sequence(5) LIMIT -2");
            assertThat(result.rowCount()).isEqualTo(2);
            assertThat(result.getLong(0, 0)).isEqualTo(4);
            assertThat(result.getLong(1, 0)).isEqualTo(5);
        }
    }

    /// `floor` cuts a column into bands that group, and `ceil` answers beside it; a NULL stays NULL.
    @Test
    void floorCutsAColumnIntoBands() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE r (ts TIMESTAMP, wind DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO r VALUES (1, 7.2), (2, 7.9), (3, 8.0), (4, NULL), (5, -0.4)");
            final CdbResult bands = cdb.run("SELECT floor(wind) AS band, count() AS n, max(ceil(wind)) AS top FROM r"
                    + " WHERE wind IS NOT NULL GROUP BY band ORDER BY band");
            assertThat(bands.rowCount()).isEqualTo(3);
            assertThat(new double[] {bands.getDouble(0, 0), bands.getDouble(1, 0), bands.getDouble(2, 0)})
                    .containsExactly(-1.0, 7.0, 8.0);
            assertThat(new long[] {bands.getLong(0, 1), bands.getLong(1, 1), bands.getLong(2, 1)})
                    .containsExactly(1L, 2L, 1L);
            assertThat(bands.getDouble(1, 2)).isEqualTo(8.0);
            assertThat(cdb.run("SELECT floor(wind) FROM r WHERE wind IS NULL").isNull(0, 0)).isTrue();
        }
    }

    /// A query over a table whose expression fails to compile leaves no reader open: the table's writer can still
    /// rewrite it, and the old version folder goes.
    @Test
    void aQueryThatFailsToBuildReleasesItsReader() throws IOException {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("t").longColumn("n", 1).at(1_700_000_000_000_000L);
                appender.flush();
            }
            assertThatThrownBy(() -> cdb.run("SELECT date_trunc('fortnight', ts) FROM t"))
                    .isInstanceOf(CdbException.class);
            assertThat(cdb.run("UPDATE t SET n = 2").updateCount()).isEqualTo(1);
            // a version folder no reader holds goes once the checkpointed _txn does not name it: no checkpoint ran,
            // so _txn names no folder and the first one goes as the UPDATE commits; one folder remains
            assertThat(partitionFolders()).containsExactly("2023-11-14.2");
        }
    }

    private List<String> partitionFolders() throws IOException {
        try (final Stream<Path> entries = Files.list(root.resolve("t"))) {
            return entries.filter(Files::isDirectory).map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
}
