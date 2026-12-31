package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.wal.Wal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the log says of the format of the tables' definitions, which decides the releases that can open a data root,
/// and what an open does to a root of a format it does not know.
class StoreFormatTest {

    private static final String NANOS = "(ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY";
    private static final String PLAIN = "(ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY";

    /// A backup's copy is no data root yet, so the tables made in it are not logged as new to one.
    @Test
    void aBackupLogsNoNewFormat(@TempDir final Path scratch) {
        try (final Cdb cdb = Cdb.open(scratch.resolve("root"))) {
            cdb.run("CREATE TABLE backed_up " + NANOS);
            try (final Capture log = new Capture(Store.class, "table=backed_up")) {
                cdb.run("BACKUP TO '" + scratch.resolve("copy") + "'");
                assertThat(log.lines).isEmpty();
            }
        }
        assertThat(scratch.resolve("copy").resolve("backed_up").resolve(TableFiles.META)).exists();
    }

    /// A column that needs a higher format is logged once with the format before and after; a column that needs no
    /// higher one, a dropped column and a reopen are not.
    @Test
    void aRaisedFormatIsLoggedOnce(@TempDir final Path root) {
        try (final Capture log = new Capture(Checkpoint.class, "table=raised_once")) {
            try (final Cdb cdb = Cdb.open(root)) {
                cdb.run("CREATE TABLE raised_once " + PLAIN);
                cdb.run("ALTER TABLE raised_once ADD COLUMN w DOUBLE");
                assertThat(log.lines).isEmpty();
                cdb.run("ALTER TABLE raised_once ADD COLUMN u UUID");
                cdb.run("ALTER TABLE raised_once ADD COLUMN u2 UUID");
                cdb.run("ALTER TABLE raised_once DROP COLUMN u2");
                cdb.run("ALTER TABLE raised_once DROP COLUMN u");
            }
            Cdb.open(root).close();
            assertThat(log.lines).containsExactly("raised table format, cdb releases without it refuse the data root "
                    + "[table=raised_once, from=2, to=5]");
        }
    }

    /// A root with one table of a format this build does not know is refused whole, and every file of every table
    /// stays as it was, so the release that wrote it still opens it. Each table has a commit to replay and a folder no
    /// checkpoint names, which an open that went on would change. Either table is the unknown one in turn, so in one of
    /// the two cases the folder's listing names the known table first.
    @ParameterizedTest
    @CsvSource({"a,99", "b,99", "a,12", "b,12"})
    void aRefusedRootIsLeftAsItWas(final String newer, final int format, @TempDir final Path scratch)
            throws IOException {
        final Path live = scratch.resolve("live");
        final Path root = scratch.resolve("root");
        try (final Cdb cdb = Cdb.open(live)) {
            for (final String table : List.of("a", "b")) {
                cdb.run("CREATE TABLE " + table + ' ' + PLAIN);
                cdb.run("INSERT INTO " + table + " VALUES (0, 7)");
            }
            // copied while open, as a kill leaves it: a close would empty the logs
            copy(live, root);
        }
        for (final String table : List.of("a", "b")) {
            assertThat(root.resolve(table).resolve(Wal.FILE)).satisfies(
                    log -> assertThat(Files.size(log)).isGreaterThan(Wal.HEADER));
            final Path orphan = Files.createDirectory(root.resolve(table).resolve("1970-01-01.77"));
            Files.writeString(orphan.resolve("v.d"), "left by a crash");
        }
        final Path meta = root.resolve(newer).resolve(TableFiles.META);
        final String known = Files.readString(meta);
        Files.writeString(meta, known.replace("format=2", "format=" + format));
        final Map<String, String> before = contents(root);
        assertThatThrownBy(() -> Cdb.open(root)).isInstanceOf(CdbException.class)
                .hasMessageContaining("refuse table of unknown format").hasMessageContaining("format=" + format);
        assertThat(contents(root)).isEqualTo(before);
        Files.writeString(meta, known);
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT v FROM a").getLong(0, 0)).isEqualTo(7L);
            assertThat(cdb.run("SELECT v FROM b").getLong(0, 0)).isEqualTo(7L);
        }
    }

    /// A new table is logged when its format is above every other table's, as from then on fewer releases open the
    /// root; a second table of that format, and one of a lower format, change nothing.
    @Test
    void aTableOfANewFormatIsLogged(@TempDir final Path root) {
        try (final Capture log = new Capture(Store.class, "table=created_"); final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE created_plain " + PLAIN);
            cdb.run("CREATE TABLE created_first " + NANOS);
            cdb.run("CREATE TABLE created_second " + NANOS);
            cdb.run("CREATE TABLE created_low " + PLAIN);
            assertThat(log.lines).containsExactly("created table in a format new to the data root, cdb releases "
                    + "without it refuse the data root [table=created_first, format=4]");
        }
    }

    /// An open names the lowest and the highest format of the root's tables, and none for a root without tables.
    @Test
    void anOpenNamesTheFormatsItFound(@TempDir final Path scratch) {
        final Path root = scratch.resolve("opened");
        try (final Capture log = new Capture(Store.class, root.toString())) {
            try (final Cdb cdb = Cdb.open(root)) {
                cdb.run("CREATE TABLE plain " + PLAIN);
            }
            try (final Cdb cdb = Cdb.open(root)) {
                cdb.run("CREATE TABLE nanos " + NANOS);
            }
            Cdb.open(root).close();
            // the version is the jar's, or dev when the classes run from a folder
            assertThat(log.lines).extracting(line -> line.replaceFirst("version=[^,]+", "version=x")).containsExactly(
                    "opened data root [root=" + root + ", version=x, tables=0, unavailable=0, formats=none]",
                    "opened data root [root=" + root + ", version=x, tables=1, unavailable=0, formats=2..2]",
                    "opened data root [root=" + root + ", version=x, tables=2, unavailable=0, formats=2..4]");
        }
    }

    /// A definition that cannot be put back, as on a full disk, does not keep its table from opening: here a folder
    /// stands where the new text is written first. The next open puts it back.
    @Test
    void anUndoThatFailsLeavesTheTableOpen(@TempDir final Path root) throws IOException {
        final Path folder = root.resolve("t");
        final String plain = cutShort(root);
        Files.writeString(Files.createDirectory(folder.resolve(TableFiles.META + ".tmp")).resolve("x"), "");
        try (final Capture log = new Capture(Store.class, folder.toString()); final Cdb cdb = Cdb.open(root)) {
            assertThat(log.lines).anyMatch(line -> line.startsWith("cannot rewrite definition of an unfinished "));
            assertThat(cdb.run("SELECT v FROM t").getLong(0, 0)).isEqualTo(7L);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(folder.resolve(TableFiles.META)).hasContent(plain);
            assertThat(cdb.run("SELECT v FROM t").getLong(0, 0)).isEqualTo(7L);
        }
    }

    /// A crash between the new definition and the checkpoint that names its column leaves a higher format on disk. The
    /// next open puts the definition back, so the format it logs is the one an older release finds.
    @Test
    void anUnfinishedRaiseIsUndone(@TempDir final Path root) throws IOException {
        final String plain = cutShort(root);
        try (final Capture log = new Capture(Store.class, "opened data root [root=" + root);
             final Cdb cdb = Cdb.open(root)) {
            assertThat(log.lines).singleElement().asString().contains("formats=2..2");
            assertThat(root.resolve("t").resolve(TableFiles.META)).hasContent(plain);
            assertThat(cdb.run("SELECT v FROM t").getLong(0, 0)).isEqualTo(7L);
        }
    }

    private static Map<String, String> contents(final Path root) throws IOException {
        final Map<String, String> out = new TreeMap<>();
        try (final Stream<Path> files = Files.walk(root)) {
            for (final Path file : files.toList()) {
                out.put(root.relativize(file).toString(),
                        Files.isDirectory(file) ? "folder" : HexFormat.of().formatHex(Files.readAllBytes(file)));
            }
        }
        return out;
    }

    private static void copy(final Path from, final Path to) throws IOException {
        try (final Stream<Path> files = Files.walk(from)) {
            for (final Path file : files.toList()) {
                Files.copy(file, to.resolve(from.relativize(file).toString()));
            }
        }
    }

    // table t with one row, as a crash leaves it between a new column's definition and the checkpoint that names the
    // column; answers the definition before the change
    private static String cutShort(final Path root) throws IOException {
        final Path folder = root.resolve("t");
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t " + PLAIN);
            cdb.run("INSERT INTO t VALUES (0, 7)");
        }
        final byte[] checkpoint = Files.readAllBytes(folder.resolve(TableFiles.TXN));
        final String plain = Files.readString(folder.resolve(TableFiles.META));
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("ALTER TABLE t ADD COLUMN u UUID");
        }
        assertThat(folder.resolve(TableFiles.META)).content().startsWith("format=5\n");
        Files.write(folder.resolve(TableFiles.TXN), checkpoint);
        return plain;
    }

    // the lines of one class that hold a text of this test's own, as other tests may log beside it
    private static final class Capture extends Handler implements AutoCloseable {

        private final List<String> lines = new CopyOnWriteArrayList<>();
        private final Logger logger;
        private final String marker;

        private Capture(final Class<?> owner, final String marker) {
            this.marker = marker;
            logger = Logger.getLogger(owner.getName());
            logger.addHandler(this);
        }

        @Override
        public void close() {
            logger.removeHandler(this);
        }

        @Override
        public void flush() {
        }

        @Override
        public void publish(final LogRecord record) {
            if (record.getMessage().contains(marker)) {
                lines.add(record.getMessage());
            }
        }
    }
}
