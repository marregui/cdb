package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/// `read_csv` and `read_parquet` open nothing outside the files folder, never answer from two versions of a file, and
/// leave no file open however a statement ends.
class FileAccessTest {

    private static final long NOW_MICROS = 1_780_272_000_000_000L;
    private static final int ROWS = 50_000;
    private static final String CSV = "SELECT n FROM read_csv('n.csv', 'n LONG')";
    private static final String PARQUET = "SELECT n FROM read_parquet('n.parquet')";

    @TempDir
    private Path dir;
    private Path files;
    private Store store;

    /// Writes the same rows as CSV and Parquet to a files folder and opens a store over it.
    @BeforeEach
    void open() throws IOException {
        files = Files.createDirectory(dir.resolve("files"));
        final StringBuilder text = new StringBuilder("n\n");
        for (int i = 0; i < ROWS; i++) {
            text.append(i).append('\n');
        }
        Files.writeString(files.resolve("n.csv"), text);
        FileFixture.parquet(files.resolve("n.parquet"), "message t { required int64 n; }", ROWS,
                (group, i) -> group.append("n", (long) i));
        store = Store.open(dir.resolve("root"), new CdbOptions(0L, 0L, files));
    }

    /// Closes the store.
    @AfterEach
    void close() {
        store.close();
    }

    /// Without a files folder both functions are refused, and the message names the option.
    @Test
    void withoutAFolderBothAreRefused() {
        try (final Cdb cdb = Cdb.open(dir.resolve("other"))) {
            for (final String sql : List.of(CSV, PARQUET)) {
                assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class)
                        .hasMessageContaining("--files-dir");
            }
        }
    }

    /// A path out of the folder is refused with the same words whether or not it leads to a file.
    @Test
    void aPathOutOfTheFolderIsRefusedWithoutSayingWhatIsThere() throws IOException {
        Files.writeString(dir.resolve("secret.csv"), "s\nhidden\n");
        Files.createSymbolicLink(files.resolve("there.csv"), dir.resolve("secret.csv"));
        Files.createSymbolicLink(files.resolve("nowhere.csv"), dir.resolve("absent.csv"));
        Files.createSymbolicLink(files.resolve("up"), dir);
        for (final String path : List.of("../secret.csv", "../absent.csv", "/etc/passwd", "/absent", "there.csv",
                "nowhere.csv", "up/secret.csv", "sub/../../secret.csv", "sub/../n.csv", "..", "",
                dir.resolve("secret.csv").toString())) {
            assertThatThrownBy(() -> plan("SELECT * FROM read_csv('" + path + "')")).as(path)
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse path outside the files folder [path=" + path + ']')
                    .hasMessageNotContaining("hidden");
        }
        for (final String pattern : List.of("*.csv", "there*", "no*")) {
            assertThatThrownBy(() -> plan("SELECT * FROM read_csv('" + pattern + "')")).as(pattern)
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse path outside the files folder");
        }
    }

    /// Links that stay inside the folder are followed; folders below it are reached by name.
    @Test
    void aLinkInsideTheFolderReads() throws IOException {
        final Path sub = Files.createDirectory(files.resolve("sub"));
        Files.writeString(sub.resolve("one.csv"), "s\ninside\n");
        Files.createSymbolicLink(files.resolve("link.csv"), Path.of("sub", "one.csv"));
        Files.createSymbolicLink(files.resolve("again"), sub);
        for (final String path : List.of("sub/one.csv", "link.csv", "again/one.csv", "sub/*.csv", "again/o*")) {
            try (final Cursor rows = cursor("SELECT * FROM read_csv('" + path + "')", null)) {
                assertThat(rows.next().columns[0].textAt(0)).as(path).isEqualTo("inside");
            }
        }
        for (final String path : List.of("absent.csv", "x*.csv", "sub", "absent/one.csv", "s*/one.csv")) {
            assertThatThrownBy(() -> plan("SELECT * FROM read_csv('" + path + "')")).as(path)
                    .isInstanceOf(CdbException.class).hasMessageContaining("path=" + path);
        }
    }

    /// An error names the file a pattern matched by a path that reads it, however the pattern was written.
    @Test
    void anErrorNamesTheMatchedFile() throws IOException {
        Files.writeString(Files.createDirectory(files.resolve("d")).resolve("bad.txt"), "a,b\n1\n");
        for (final String path : List.of("d/*.txt", "d/*.txt/", "d//*.txt")) {
            try (final Cursor rows = cursor("SELECT * FROM read_csv('" + path + "')", null)) {
                assertThatThrownBy(rows::next).as(path).hasMessageContaining("file=d/bad.txt,");
            }
        }
    }

    /// A link put in a file's place after the statement was planned is not followed: the check holds on what is opened.
    @Test
    void aLinkPutInAFilesPlaceIsNotFollowed() throws IOException {
        Files.writeString(dir.resolve("secret.csv"), "n\n1\n");
        try (final Cursor rows = cursor(CSV, null)) {
            Files.delete(files.resolve("n.csv"));
            Files.createSymbolicLink(files.resolve("n.csv"), dir.resolve("secret.csv"));
            assertThatThrownBy(rows::next).isInstanceOf(CdbException.class).hasMessageContaining("file=n.csv");
        }
        assertThat(store.externalFiles().openFiles()).isZero();
    }

    /// A pipe put in a file's place after the statement was planned is refused: opening it would wait for a writer.
    @Test
    void aPipePutInAFilesPlaceIsNotOpened() throws IOException, InterruptedException {
        try (final Cursor rows = cursor(CSV, null)) {
            Files.delete(files.resolve("n.csv"));
            final Process made = new ProcessBuilder("mkfifo", files.resolve("n.csv").toString()).start();
            assertThat(made.waitFor(30L, TimeUnit.SECONDS)).isTrue();
            assertThat(made.exitValue()).isZero();
            assertTimeoutPreemptively(Duration.ofSeconds(30L), () -> assertThatThrownBy(rows::next)
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("changed during the statement [file=n.csv]"));
        }
        assertThat(store.externalFiles().openFiles()).isZero();
    }

    /// A cancel ends the planning of a pattern before its next file is opened, so the file that does not fit the
    /// others is never reached.
    @Test
    void aCancelEndsThePlanningOfAPattern() throws IOException {
        Files.writeString(files.resolve("o.csv"), "other\n1\n");
        final String sql = "SELECT * FROM read_csv('*.csv')";
        final CdbCancel cancel = new CdbCancel();
        cancel.cancel();
        assertThatThrownBy(() -> plan(sql)).hasMessageContaining("different columns");
        assertThatThrownBy(() -> ScopedValue.where(Store.READ_CANCEL, cancel).call(() -> plan(sql)))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isCancellation()).isTrue());
        store.close();
        try (final Cdb cdb = Cdb.open(dir.resolve("other"), new CdbOptions(0L, 0L, files))) {
            assertThatThrownBy(() -> cdb.run(sql, 0L, 0, cancel))
                    .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isCancellation()).isTrue());
        }
    }

    /// The files folder may not be the data root, hold it or sit in it, by any spelling, and has to be a folder.
    @Test
    void theFolderIsApartFromTheRoot() throws IOException {
        store.close();
        final Path root = dir.resolve("root");
        final Path inside = Files.createDirectories(root.resolve("inside"));
        final Path link = Files.createSymbolicLink(dir.resolve("link"), root);
        for (final Path folder : List.of(root, dir, inside, link, link.resolve("inside"))) {
            assertThatThrownBy(() -> Store.open(root, new CdbOptions(0L, 0L, folder))).as(folder.toString())
                    .isInstanceOf(CdbException.class).hasMessageContaining("shares files with the data root");
        }
        for (final Path folder : List.of(dir.resolve("absent"), files.resolve("n.csv"))) {
            assertThatThrownBy(() -> Store.open(dir.resolve("new"), new CdbOptions(0L, 0L, folder)))
                    .as(folder.toString()).isInstanceOf(CdbException.class).hasMessageContaining("files folder");
        }
    }

    /// One file is open while rows are read, none after the last row.
    @ParameterizedTest
    @ValueSource(strings = {CSV, PARQUET})
    void theFileIsClosedAtTheEnd(final String sql) {
        try (final Cursor rows = cursor(sql, null)) {
            assertThat(rows.next()).isNotNull();
            assertThat(store.externalFiles().openFiles()).isOne();
            while (rows.next() != null) {
                assertThat(store.externalFiles().openFiles()).isLessThanOrEqualTo(1);
            }
            assertThat(store.externalFiles().openFiles()).isZero();
        }
    }

    /// `LIMIT 1` and a reader that stops early leave nothing open.
    @ParameterizedTest
    @ValueSource(strings = {CSV, PARQUET})
    void theFileIsClosedWhenTheReaderStopsEarly(final String sql) {
        try (final Cursor rows = cursor(sql + " LIMIT 1", null)) {
            assertThat(rows.next().size).isOne();
        }
        assertThat(store.externalFiles().openFiles()).isZero();
        final Cursor rows = cursor(sql, null);
        rows.next();
        assertThat(store.externalFiles().openFiles()).isOne();
        rows.close();
        rows.close();
        assertThat(store.externalFiles().openFiles()).isZero();
    }

    /// A cancel ends the reading at the next page and closes the file.
    @ParameterizedTest
    @ValueSource(strings = {CSV, PARQUET})
    void theFileIsClosedOnCancel(final String sql) {
        final CdbCancel cancel = new CdbCancel();
        try (final Cursor rows = cursor(sql, cancel)) {
            rows.next();
            assertThat(store.externalFiles().openFiles()).isOne();
            cancel.cancel();
            assertThatThrownBy(() -> drain(rows)).isInstanceOf(CdbException.class);
            assertThat(store.externalFiles().openFiles()).isZero();
        }
    }

    /// An error in the file or in an expression over its rows closes it.
    @Test
    void theFileIsClosedOnAnError() throws IOException {
        Files.writeString(files.resolve("n.csv"), "wrong\n", StandardOpenOption.APPEND);
        for (final String sql : List.of(CSV, "SELECT sum(n) FROM read_csv('n.csv', 'n LONG')")) {
            try (final Cursor rows = cursor(sql, null)) {
                assertThatThrownBy(() -> drain(rows)).isInstanceOf(CdbException.class)
                        .hasMessageContaining("line=" + (ROWS + 2));
                assertThat(store.externalFiles().openFiles()).isZero();
            }
        }
    }

    /// A file written, replaced or deleted while a statement reads it ends the statement with its name.
    @ParameterizedTest
    @ValueSource(strings = {CSV, PARQUET})
    void aFileThatChangesEndsTheStatement(final String sql) throws IOException {
        final Path file = files.resolve(sql.equals(CSV) ? "n.csv" : "n.parquet");
        final byte[] whole = Files.readAllBytes(file);
        assertChanged(sql, "changed during the statement [file=" + file.getFileName() + ']', path ->
                Files.writeString(path, "9\n", StandardOpenOption.APPEND));
        Files.write(file, whole);
        assertChanged(sql, "changed during the statement", path ->
                Files.setLastModifiedTime(path, FileTime.fromMillis(1_000L)));
        assertChanged(sql, "changed during the statement", path -> {
            final FileTime modified = Files.getLastModifiedTime(path);
            Files.delete(path);
            Files.write(path, whole);
            Files.setLastModifiedTime(path, modified);
        });
        assertChanged(sql, "disappeared during the statement [file=" + file.getFileName() + ']', Files::delete);
    }

    private static void drain(final Cursor rows) {
        while (rows.next() != null) {
            // the rows are not the point: only how the reading ends
        }
    }

    private void assertChanged(final String sql, final String message, final Change change) {
        final Path file = files.resolve(sql.equals(CSV) ? "n.csv" : "n.parquet");
        try (final Cursor rows = cursor(sql, null)) {
            assertThat(rows.next()).isNotNull();
            change.apply(file);
            assertThatThrownBy(() -> drain(rows)).isInstanceOf(CdbException.class).hasMessageContaining(message);
        } catch (final IOException failure) {
            throw new AssertionError(failure);
        }
        assertThat(store.externalFiles().openFiles()).isZero();
    }

    private Cursor cursor(final String sql, final CdbCancel cancel) {
        return Executor.open(plan(sql).plan(), store, NOW_MICROS, new QueryContext(cancel, QueryPool.shared()));
    }

    private Planner.Planned plan(final String sql) {
        return Planner.planned(Parser.parse(sql), store.plannedDefs(), NOW_MICROS);
    }

    private interface Change {
        void apply(Path file) throws IOException;
    }
}
