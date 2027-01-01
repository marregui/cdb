package dev.marregui.cdb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `CdbServe --restore`: a backup made by `BACKUP TO` restored into a data root that is absent or empty, the tables
/// and rows the same as the backup's, and every other root refused untouched; every folder under a temporary one,
/// never the machine's store.
class CdbServeRestoreTest {

    @TempDir
    private Path root;

    private Path backup;

    /// A backup of two tables, one with a TTL and dedup keys, one without a designated timestamp.
    @BeforeEach
    void backUp() {
        backup = root.resolve("backup");
        try (final Cdb cdb = Cdb.open(root.resolve("source"))) {
            cdb.run("CREATE TABLE metrics (ts TIMESTAMP, host SYMBOL, v DOUBLE) TIMESTAMP(ts) PARTITION BY DAY"
                    + " TTL 2 DAYS DEDUP UPSERT KEYS(ts, host)");
            cdb.run("INSERT INTO metrics VALUES ('2026-11-14T10:00:00.000000Z', 'a', 1.5),"
                    + " ('2026-11-15T10:00:00.000000Z', NULL, NULL)");
            cdb.run("CREATE TABLE loose (x LONG, s VARCHAR, ok BOOLEAN)");
            cdb.run("INSERT INTO loose VALUES (2, 'b', true), (1, NULL, NULL), (3, 'c', false)");
            cdb.run("BACKUP TO '" + backup + "'");
        }
    }

    /// A root that does not exist is restored: the same tables and rows as the backup, the tables answered.
    @Test
    void restoresIntoAnAbsentRoot() {
        final Path data = root.resolve("data");
        assertThat(CdbServe.restore(backup, data)).containsExactly("loose", "metrics");
        assertSameData(data);
        assertThat(siblings()).containsExactlyInAnyOrder("backup", "data", "source");
    }

    /// An empty folder as the root is restored into the same way.
    @Test
    void restoresIntoAnEmptyRoot() throws IOException {
        final Path data = Files.createDirectory(root.resolve("data"));
        assertThat(CdbServe.restore(backup, data)).containsExactly("loose", "metrics");
        assertSameData(data);
        assertThat(siblings()).containsExactlyInAnyOrder("backup", "data", "source");
    }

    /// A root that holds anything, or is a file, is refused and left as it was.
    @Test
    void refusesARootThatIsNotEmpty() throws IOException {
        final Path data = Files.createDirectory(root.resolve("data"));
        Files.writeString(data.resolve("kept"), "kept");
        final Path file = Files.writeString(root.resolve("file"), "kept");
        for (final Path refused : List.of(data, file)) {
            assertThatThrownBy(() -> CdbServe.restore(backup, refused))
                    .isInstanceOf(CdbException.class)
                    .hasMessage("refuse to restore into a data root that is not empty [root=" + refused + ']');
        }
        assertThat(names(data)).containsExactly("kept");
        assertThat(Files.size(file)).isEqualTo(4L);
        assertThat(siblings()).containsExactlyInAnyOrder("backup", "data", "file", "source");
    }

    /// Restore checks every JSON value of a detached Parquet file it did not write: a backup whose file holds a
    /// document the column's schema refuses is refused.
    @Test
    void refusesABackupWhoseParquetBreaksItsSchema() throws IOException {
        final Path plain = root.resolve("plain");
        final Path strict = root.resolve("strict");
        try (final Cdb cdb = Cdb.open(plain)) {
            cdb.run("CREATE TABLE docs (ts TIMESTAMP, doc JSON) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO docs VALUES ('2026-11-14T10:00:00.000000Z', '{\"id\":\"x\"}')");
            cdb.run("ALTER TABLE docs DETACH PARTITION LIST '2026-11-14' TO PARQUET");
        }
        try (final Cdb cdb = Cdb.open(strict)) {
            cdb.run("CREATE TABLE docs (ts TIMESTAMP,"
                    + " doc JSON SCHEMA ({\"properties\":{\"id\":{\"type\":\"integer\"}}}))"
                    + " TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO docs VALUES ('2026-11-14T10:00:00.000000Z', '{\"id\":1}')");
            cdb.run("ALTER TABLE docs DETACH PARTITION LIST '2026-11-14' TO PARQUET");
        }
        Files.copy(parquetFile(plain), parquetFile(strict), StandardCopyOption.REPLACE_EXISTING);
        assertThatThrownBy(() -> CdbServe.restore(strict, root.resolve("data")))
                .isInstanceOf(CdbException.class).hasMessageContaining("column=doc, violation=");
    }

    /// A data root the process may not list is refused, naming it, rather than taken for an empty one.
    @Test
    void refusesARootItMayNotList() throws IOException {
        final Path closed = Files.createDirectory(root.resolve("closed"));
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"));
        try {
            assertThatThrownBy(() -> CdbServe.restore(backup, closed)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("cannot list data root").hasMessageContaining(closed.toString());
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /// A backup that is not a folder is refused, and no root is made.
    @Test
    void refusesAMissingBackup() {
        final Path missing = root.resolve("missing");
        final Path data = root.resolve("data");
        assertThatThrownBy(() -> CdbServe.restore(missing, data))
                .isInstanceOf(CdbException.class)
                .hasMessage("cannot restore from a backup that is not a folder [backup=" + missing + ']');
        assertThat(siblings()).containsExactlyInAnyOrder("backup", "source");
    }

    /// A root inside the backup is refused, and the backup stays as it was.
    @Test
    void refusesARootInsideTheBackup() {
        final List<String> before = names(backup);
        final Path inside = backup.resolve("data");
        assertThatThrownBy(() -> CdbServe.restore(backup, inside))
                .isInstanceOf(CdbException.class)
                .hasMessage("refuse to restore into a folder inside the backup [backup=" + backup + ", root=" + inside
                        + ']');
        assertThat(names(backup)).isEqualTo(before);
    }

    /// A backup a store holds open cannot be opened as a store, so it is refused, and no root is made.
    @Test
    void refusesABackupAStoreHolds() {
        final Path data = root.resolve("data");
        try (final Cdb _ = Cdb.open(backup)) {
            assertThatThrownBy(() -> CdbServe.restore(backup, data)).isInstanceOf(CdbException.class);
        }
        assertThat(siblings()).containsExactlyInAnyOrder("backup", "source");
    }

    /// `main` with `--restore` restores, prints one line naming the tables and returns, so no server is started;
    /// without both folders it is refused.
    @Test
    void mainRestoresAndReturns() throws Exception {
        final Path data = root.resolve("data");
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final PrintStream was = System.out;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            CdbServe.main(new String[] {"--restore", backup.toString(), data.toString()});
        } finally {
            System.setOut(was);
        }
        assertThat(out.toString(StandardCharsets.UTF_8).lines().toList()).containsExactly("cdb restored [backup="
                + backup + ", root=" + data + ", tables=[loose, metrics]]");
        assertSameData(data);
        assertThatThrownBy(() -> CdbServe.main(new String[] {"--restore", backup.toString()}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CdbServe.main(new String[] {"--restore", backup.toString(), data.toString(), "x"}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /// Backup and restore preserve native and Parquet detaches, including a table with no attached rows.
    @Test
    void restoresMixedAndParquetOnlyTables() {
        final Path archiveBackup = root.resolve("archive-backup");
        final Path archiveSource = root.resolve("archive-source");
        final Path restored = root.resolve("archive-restored");
        final String attach = "ALTER TABLE events ATTACH PARTITION LIST '2026-11-14', '2026-11-15'";
        try (final Cdb cdb = Cdb.open(archiveSource)) {
            cdb.run("CREATE TABLE events (ts TIMESTAMP, host SYMBOL, text VARCHAR, v DOUBLE)"
                    + " TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO events VALUES ('2026-11-14T01:00:00.123456Z', 'a', 'café', 1.25),"
                    + " ('2026-11-14T02:00:00Z', NULL, '', NULL),"
                    + " ('2026-11-15T00:00:00Z', 'b', NULL, 2.5), ('2026-11-16T00:00:00Z', 'c', 'hot', 3.75)");
            cdb.run("ALTER TABLE events DETACH PARTITION LIST '2026-11-14' TO PARQUET");
            cdb.run("ALTER TABLE events DETACH PARTITION LIST '2026-11-15'");
            cdb.run("ALTER TABLE events ADD COLUMN later LONG");
            cdb.run("ALTER TABLE events SET TTL 2 DAYS");
            cdb.run("CREATE TABLE cold (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO cold VALUES ('2026-11-14T00:00:00Z', 42)");
            cdb.run("ALTER TABLE cold DETACH PARTITION LIST '2026-11-14' TO PARQUET");
            cdb.run("BACKUP TO '" + archiveBackup + "'");
        }
        assertThat(CdbServe.restore(archiveBackup, restored)).containsExactly("cold", "events");
        try (final Cdb from = Cdb.open(archiveSource); final Cdb to = Cdb.open(restored)) {
            assertThat(text(to.run("SHOW CREATE TABLE events"))).isEqualTo(text(from.run("SHOW CREATE TABLE events")));
            assertThat(text(to.run(
                    "SELECT name, state, format, numRows FROM table_partitions('events') ORDER BY name")))
                    .containsExactly("2026-11-14", "detached", "parquet", "2",
                            "2026-11-15", "detached", "native", "1", "2026-11-16", "attached", "native", "1");
            assertThat(text(to.run("SELECT host FROM events"))).containsExactly("c");
            assertThat(to.run("SELECT * FROM cold").rowCount()).isZero();
            assertThat(to.run(attach).updateCount()).isEqualTo(2);
            assertThat(from.run(attach).updateCount()).isEqualTo(2);
            final CdbResult rows = to.run("SELECT * FROM events ORDER BY ts");
            assertThat(text(rows)).isEqualTo(text(from.run("SELECT * FROM events ORDER BY ts")));
            assertThat(rows.rowCount()).isEqualTo(4);
            assertThat(rows.getText(0, 2)).isEqualTo("café");
            assertThat(rows.getText(1, 2)).isEmpty();
            assertThat(rows.isNull(1, 1)).isTrue();
            assertThat(rows.isNull(1, 3)).isTrue();
            assertThat(rows.isNull(0, 4)).isTrue();
            assertThat(to.run("ALTER TABLE cold ATTACH PARTITION LIST '2026-11-14'").updateCount()).isEqualTo(1);
            assertThat(to.run("SELECT n FROM cold").getLong(0, 0)).isEqualTo(42L);
        }
    }

    /// A truncated archive cannot be copied or restored and neither operation publishes a partial target.
    @Test
    void refusesToCopyTruncatedParquet() throws IOException {
        final Path source = root.resolve("archive-source");
        final Path backupTarget = root.resolve("archive-backup");
        final Path restoreTarget = root.resolve("archive-restored");
        try (final Cdb cdb = Cdb.open(source)) {
            cdb.run("CREATE TABLE cold (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO cold VALUES ('2026-11-14T00:00:00Z', 42), ('2026-11-15T00:00:00Z', 43)");
            cdb.run("ALTER TABLE cold DETACH PARTITION LIST '2026-11-14' TO PARQUET");
            try (final Stream<Path> entries = Files.walk(source)) {
                final Path archive = entries.filter(path -> path.getFileName().toString().equals("data.parquet"))
                        .findFirst().orElseThrow();
                Files.write(archive, new byte[] {'P', 'A', 'R', '1'});
            }
            assertThatThrownBy(() -> cdb.run("BACKUP TO '" + backupTarget + "'")).isInstanceOf(CdbException.class);
            assertThat(text(cdb.run("SELECT n FROM cold"))).containsExactly("43");
            assertThat(text(cdb.run("SELECT format FROM table_partitions('cold') WHERE state = 'detached'")))
                    .containsExactly("parquet");
        }
        assertThat(backupTarget).doesNotExist();
        assertThatThrownBy(() -> CdbServe.restore(source, restoreTarget)).isInstanceOf(CdbException.class);
        assertThat(restoreTarget).doesNotExist();
        assertThat(siblings()).containsExactlyInAnyOrder("archive-source", "backup", "source");
    }

    private void assertSameData(final Path data) {
        try (final Cdb from = Cdb.open(backup); final Cdb to = Cdb.open(data)) {
            assertThat(to.tables()).isEqualTo(from.tables());
            assertThat(text(to.run("SELECT x FROM loose WHERE ok IS NULL"))).containsExactly("1");
            assertThat(text(to.run("SELECT x FROM loose WHERE ok = false"))).containsExactly("3");
            for (final String table : from.tables()) {
                assertThat(text(to.run("SHOW CREATE TABLE " + table))).as(table)
                        .isEqualTo(text(from.run("SHOW CREATE TABLE " + table)));
                assertThat(text(to.run("SELECT * FROM " + table))).as(table)
                        .isEqualTo(text(from.run("SELECT * FROM " + table)))
                        .isNotEmpty();
            }
        }
    }

    // every cell of the result as text, row after row; what the two stores answer is compared, not its form
    private static List<String> text(final CdbResult result) {
        final List<String> cells = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            for (int column = 0; column < result.columnCount(); column++) {
                cells.add(result.isNull(row, column) ? "null" : switch (result.type(column)) {
                    case BOOLEAN -> String.valueOf(result.getBoolean(row, column));
                    case DOUBLE -> String.valueOf(result.getDouble(row, column));
                    case LONG, TIMESTAMP, TIMESTAMP_NS -> String.valueOf(result.getLong(row, column));
                    case SYMBOL, VARCHAR, JSON -> result.getText(row, column);
                    case UUID -> String.valueOf(result.getUuid(row, column));
                    case DOUBLE_ARRAY, LONG_ARRAY -> ArraySamples.at(result, row, column);
                    case BINARY -> HexFormat.of().formatHex(result.getBinary(row, column));
                });
            }
        }
        return cells;
    }

    private List<String> siblings() {
        return names(root);
    }

    private static List<String> names(final Path folder) {
        try (final Stream<Path> entries = Files.list(folder)) {
            return entries.map(p -> p.getFileName().toString()).sorted().toList();
        } catch (final IOException e) {
            throw new AssertionError("cannot list folder [folder=" + folder + ']', e);
        }
    }

    private static Path parquetFile(final Path store) throws IOException {
        try (final Stream<Path> files = Files.walk(store)) {
            return files.filter(file -> file.getFileName().toString().equals("data.parquet")).findFirst().orElseThrow();
        }
    }
}
