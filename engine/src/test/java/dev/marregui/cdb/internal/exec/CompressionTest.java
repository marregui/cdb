package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Compression from SQL: `COMPRESS` and `DECOMPRESS PARTITION LIST`, the table's `COMPRESSION` setting and its replay
/// by `SHOW CREATE TABLE`, the changes that keep a partition compressed, a backup, and the refusals.
class CompressionTest {

    private static final String FORMATS = "SELECT name, format, state FROM table_partitions('t') ORDER BY name";

    @TempDir
    private Path root;

    /// The named partitions are compressed and plain again, every query answering the same; a name without a partition
    /// changes nothing, and the count is that of the partitions changed.
    @Test
    void compressAndDecompressTheNamedPartitions() {
        try (final Cdb cdb = Cdb.open(root)) {
            fill(cdb);
            final List<List<String>> before = answers(cdb);
            cdb.run("ALTER TABLE t COMPRESS PARTITION LIST '2026-11-01', '2026-11-02', '2026-10-01'");
            assertThat(rows(cdb.run(FORMATS))).containsExactly("2026-11-01|compressed|attached",
                    "2026-11-02|compressed|attached", "2026-11-03|native|attached");
            assertThat(answers(cdb)).isEqualTo(before);
            cdb.run("ALTER TABLE t DECOMPRESS PARTITION LIST '2026-11-01'");
            assertThat(rows(cdb.run(FORMATS))).containsExactly("2026-11-01|native|attached",
                    "2026-11-02|compressed|attached", "2026-11-03|native|attached");
            assertThat(answers(cdb)).isEqualTo(before);
        }
    }

    /// An UPDATE leaves the partitions it writes compressed, the columns it wrote among them; a DELETE and an INSERT
    /// leave theirs plain. Each gives the rows it gives a plain table.
    @Test
    void changesGiveTheRowsOfAPlainTable() {
        try (final Cdb plain = Cdb.open(root.resolve("plain")); final Cdb packed = Cdb.open(root.resolve("packed"))) {
            fill(plain);
            fill(packed);
            packed.run("ALTER TABLE t COMPRESS PARTITION LIST '2026-11-01', '2026-11-02'");
            for (final String change : new String[] {
                "UPDATE t SET x = x * 2, s = 'new' WHERE x % 3 = 0",
                "UPDATE t SET d = NULL WHERE ts < '2026-11-02'",
                "DELETE FROM t WHERE ts < '2026-11-02' AND x % 5 = 0",
                "INSERT INTO t VALUES ('2026-11-02T00:00:00.500000Z', -1, 0.5, 'late', 'text')"}) {
                plain.run(change);
                packed.run(change);
                assertThat(answers(packed)).as(change).isEqualTo(answers(plain));
                if (change.startsWith("UPDATE")) {
                    assertThat(rows(packed.run(FORMATS))).as(change).containsExactly("2026-11-01|compressed|attached",
                            "2026-11-02|compressed|attached", "2026-11-03|native|attached");
                }
            }
            assertThat(rows(packed.run(FORMATS))).contains("2026-11-02|native|attached");
        }
    }

    /// `SHOW CREATE TABLE` replays the setting, which `ALTER TABLE` turns off and on again and a restart keeps.
    @Test
    void theSettingIsShownReplayedAndChanged() {
        final String created;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY TTL 30 DAYS COMPRESSION ON");
            created = rows(cdb.run("SHOW CREATE TABLE t")).getFirst();
            assertThat(created).contains("PARTITION BY DAY TTL 30 DAYS COMPRESSION ON;");
            cdb.run("ALTER TABLE t SET COMPRESSION OFF");
            assertThat(rows(cdb.run("SHOW CREATE TABLE t")).getFirst()).doesNotContain("COMPRESSION");
            cdb.run("ALTER TABLE t SET COMPRESSION ON");
            cdb.run("ALTER TABLE t ADD COLUMN y LONG");
            cdb.run("ALTER TABLE t DROP COLUMN y");
            cdb.run("ALTER TABLE t SET TTL 30 DAYS");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb.run("SHOW CREATE TABLE t"))).containsExactly(created);
            cdb.run("DROP TABLE t");
            cdb.run(created);
            assertThat(rows(cdb.run("SHOW CREATE TABLE t"))).containsExactly(created);
            cdb.run("CREATE TABLE u (ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY COMPRESSION OFF");
            assertThat(rows(cdb.run("SHOW CREATE TABLE u")).getFirst()).doesNotContain("COMPRESSION");
        }
    }

    /// A backup holds the rows of compressed partitions, attached and detached, plain, and the table's setting.
    @Test
    void aBackupHoldsTheRowsAndTheSetting() {
        final Path copy = root.resolve("copy");
        final List<List<String>> before;
        try (final Cdb cdb = Cdb.open(root.resolve("live"))) {
            fill(cdb);
            cdb.run("ALTER TABLE t SET COMPRESSION ON");
            before = answers(cdb);
            cdb.run("ALTER TABLE t COMPRESS PARTITION LIST '2026-11-01', '2026-11-02'");
            cdb.run("ALTER TABLE t DETACH PARTITION LIST '2026-11-02'");
            cdb.run("BACKUP TO '" + copy + '\'');
        }
        try (final Cdb cdb = Cdb.open(copy)) {
            cdb.run("ALTER TABLE t ATTACH PARTITION LIST '2026-11-02'");
            assertThat(answers(cdb)).isEqualTo(before);
            assertThat(rows(cdb.run("SHOW CREATE TABLE t")).getFirst()).contains("COMPRESSION ON");
        }
    }

    /// EXPLAIN names each statement, and changes nothing.
    @Test
    void explainNamesTheStatements() {
        try (final Cdb cdb = Cdb.open(root)) {
            fill(cdb);
            final String range = " t [2026-11-01T00:00:00Z, 2026-11-02T00:00:00Z)";
            assertThat(rows(cdb.run("EXPLAIN ALTER TABLE t COMPRESS PARTITION LIST '2026-11-01'")))
                    .containsExactly("CompressPartitions" + range);
            assertThat(rows(cdb.run("EXPLAIN ALTER TABLE t DECOMPRESS PARTITION LIST '2026-11-01'")))
                    .containsExactly("DecompressPartitions" + range);
            assertThat(rows(cdb.run("EXPLAIN ALTER TABLE t SET COMPRESSION ON")))
                    .containsExactly("SetCompression t on");
            assertThat(rows(cdb.run(FORMATS))).allMatch(r -> r.contains("native"));
        }
    }

    /// A table without partitions has none to compress, and the statements say what they expect.
    @Test
    void refusalsNameTheOperation() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE u (ts TIMESTAMP, x LONG) TIMESTAMP(ts)");
            refused(cdb, "ALTER TABLE u COMPRESS PARTITION LIST '2026-11-01'", "cannot compress partitions");
            refused(cdb, "ALTER TABLE u DECOMPRESS PARTITION LIST '2026-11-01'", "cannot decompress partitions");
            refused(cdb, "ALTER TABLE u SET COMPRESSION ON", "cannot set compression on a non-partitioned table");
            refused(cdb, "CREATE TABLE v (ts TIMESTAMP) TIMESTAMP(ts) COMPRESSION ON",
                    "cannot set compression on a non-partitioned table");
            refused(cdb, "ALTER TABLE missing SET COMPRESSION ON", "cannot find table");
            refused(cdb, "ALTER TABLE u SET COMPRESSION", "ON or OFF");
            refused(cdb, "ALTER TABLE u SET SPEED ON", "TTL or COMPRESSION");
            cdb.run("ALTER TABLE u SET COMPRESSION OFF");
        }
    }

    private static void refused(final Cdb cdb, final String sql, final String message) {
        assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOf(CdbException.class)
                .hasMessageContaining(message);
    }

    // three days of 5,000 rows: more than a block each
    private static void fill(final Cdb cdb) {
        cdb.run("CREATE TABLE t (ts TIMESTAMP, x LONG, d DOUBLE, s SYMBOL, v VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        for (int day = 0; day < 3; day++) {
            cdb.run("INSERT INTO t SELECT dateadd('s', x * 10 + " + day * 86_400 + ", '2026-11-01T00:00:00.000000Z'), "
                    + "x, CASE WHEN x % 11 = 0 THEN NULL ELSE x / 8.0 END, CASE WHEN x % 7 = 0 THEN NULL ELSE "
                    + "concat('s', x % 9) END, concat('v', x % 1000) FROM long_sequence(5000)");
        }
    }

    // queries that scan, filter each packed type, group, read late, look back and join
    private static List<List<String>> answers(final Cdb cdb) {
        return Stream.of(
                "SELECT * FROM t ORDER BY ts, x",
                "SELECT count(*), sum(x), min(d), max(d), count(d), count(s) FROM t",
                "SELECT count(*) FROM t WHERE x > 1234 AND d < 500.5",
                "SELECT count(*) FROM t WHERE d IS NULL",
                "SELECT x FROM t WHERE s = 's3' AND x < 300 ORDER BY x, ts",
                "SELECT count(*) FROM t WHERE s <> 's3'",
                "SELECT count(*) FROM t WHERE s IS NULL",
                "SELECT s, count(*), sum(x) FROM t GROUP BY s ORDER BY s",
                "SELECT ts, avg(d) FROM t WHERE ts >= '2026-11-01T12:00:00' SAMPLE BY 1h ORDER BY ts",
                "SELECT * FROM t WHERE ts < '2026-11-03' LATEST ON ts PARTITION BY s ORDER BY s",
                "SELECT v, x FROM t ORDER BY d DESC, ts LIMIT 20",
                "SELECT count(*) FROM t a JOIN t b ON a.x = b.x WHERE a.s = 's1'")
                .map(sql -> rows(cdb.run(sql))).toList();
    }
}
