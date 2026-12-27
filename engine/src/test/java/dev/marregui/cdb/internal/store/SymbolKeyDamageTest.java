package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A SYMBOL key on disk that its dictionary never gave out is refused by name wherever its value is read or compared,
/// and a rewrite of its partition does not carry it on; sound keys survive a rewrite, before and after a rename.
class SymbolKeyDamageTest {

    private static final int DAMAGED_ROW = 4;
    private static final List<String> READS = List.of("SELECT s FROM d", "SELECT s FROM d WHERE a = 4",
            "SELECT s, count() FROM d GROUP BY s", "SELECT a, s FROM d ORDER BY a DESC LIMIT 9",
            "SELECT count_distinct(s) FROM d", "SELECT max(s) FROM d", "SELECT count() FROM d WHERE s = 'v1'",
            "SELECT count() FROM d WHERE s != 'v1'", "SELECT count() FROM d WHERE s = 'none'",
            "SELECT count() FROM d WHERE a > 3 AND s = 'v1'", "SELECT count() FROM d WHERE s IN ('v1', 'v2')",
            "SELECT count() FROM d WHERE s IS NULL");
    private static final int ROWS = 10;
    private static final long START = micros("2026-11-01T10:00:00Z");

    /// The dictionary holds 3 keys: key 3 is the next it would give, 5 lies in the spare room of its array, 65,536 past
    /// it, and only -1 is NULL. Every way to the value answers while the keys are sound and refuses the damaged one: a
    /// scan, a filter on another column or on this one, a sort's late read, a group. It still refuses it once a row of
    /// another day has given the next key a value.
    @ParameterizedTest
    @ValueSource(ints = {3, 5, 65_536, -2, Integer.MIN_VALUE})
    void aKeyTheDictionaryNeverGaveIsRefused(final int key, @TempDir final Path root) throws IOException {
        fill(root);
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String sql : READS) {
                assertThatCode(() -> cdb.run(sql)).as(sql).doesNotThrowAnyException();
            }
        }
        damage(root, key);
        try (final Cdb cdb = Cdb.open(root)) {
            assertRefused(cdb, key);
            assertThat(cdb.run("SELECT a FROM d").rowCount()).isEqualTo(ROWS);
            // a sound row alone, of the last key given
            assertThat(cdb.run("SELECT s FROM d WHERE a = 8").getText(0, 0)).isEqualTo("v2");
            cdb.run("INSERT INTO d (s, a, timestamp) VALUES ('new', 10, '2026-11-02T00:00:00Z')");
            assertThat(cdb.run("SELECT s FROM d WHERE timestamp >= '2026-11-02'").getText(0, 0)).isEqualTo("new");
            assertRefused(cdb, key);
        }
    }

    /// A filter has found the keys sound and rows are then appended in place: one of theirs, damaged, is refused by the
    /// same filter, which looks at the rows it has not seen yet.
    @Test
    void anAppendedRowsDamagedKeyIsRefused(@TempDir final Path root) throws IOException {
        fill(root);
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT count() FROM d WHERE s = 'v1'").getLong(0, 0)).isEqualTo(3L);
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("d").symbol("s", "v1").longColumn("a", ROWS).at(START + ROWS * 10L);
            }
            assertThat(cdb.run("SELECT sum(a) FROM d").getLong(0, 0)).isEqualTo(55L);
            damage(root, ROWS, 77);
            assertThatThrownBy(() -> cdb.run("SELECT count() FROM d WHERE s = 'v1'")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("s.d, row=" + ROWS + ", key=77, keys=3]");
        }
    }

    /// Late rows into a partition whose SYMBOL column has NULLs, before and after the column takes another name: every
    /// row reads as written, after a reopen too.
    @Test
    void aRewriteKeepsTheValuesAcrossARename(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE d (a LONG, s SYMBOL, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO d VALUES (1, 'x', '2026-11-01T01:00:00Z'), (2, NULL, '2026-11-01T02:00:00Z'),"
                    + " (3, 'y', '2026-11-01T03:00:00Z')");
            cdb.run("INSERT INTO d VALUES (4, 'z', '2026-11-01T01:30:00Z')");
            assertThat(symbols(cdb, "s")).containsExactly("x", "z", null, "y");
            cdb.run("ALTER TABLE d RENAME COLUMN s TO r");
            cdb.run("INSERT INTO d VALUES (5, 'y', '2026-11-01T01:15:00Z'), (6, 'w', '2026-11-01T02:30:00Z')");
            assertThat(symbols(cdb, "r")).containsExactly("x", "y", "z", null, "w", "y");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(symbols(cdb, "r")).containsExactly("x", "y", "z", null, "w", "y");
        }
    }

    /// A late row's rewrite reads the damaged key: the table is suspended, its log kept, and the key stays as it was.
    /// So too when the row's own new value has just been given the key that the damage holds.
    @ParameterizedTest
    @CsvSource({"5, v1", "-2, v1", "3, new"})
    void aRewriteRefusesADamagedKey(final int key, final String late, @TempDir final Path root) throws IOException {
        fill(root);
        final Path file = damage(root, key);
        final byte[] before = Files.readAllBytes(file);
        try (final Cdb cdb = Cdb.open(root)) {
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("d").symbol("s", late).longColumn("a", 99L).at(START + 5L);
            }
            assertThatThrownBy(() -> cdb.run("SELECT count() FROM d")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("suspended=true");
        }
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }

    private static void assertRefused(final Cdb cdb, final int key) {
        for (final String sql : READS) {
            assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse corrupt SYMBOL key")
                    .hasMessageContaining("s.d, row=" + DAMAGED_ROW + ", key=" + key + ", keys=3]");
        }
    }

    private static Path damage(final Path root, final int key) throws IOException {
        return damage(root, DAMAGED_ROW, key);
    }

    private static Path damage(final Path root, final int row, final int key) throws IOException {
        final Path file;
        try (final Stream<Path> files = Files.walk(root)) {
            file = files.filter(p -> p.endsWith("s.d")).findFirst().orElseThrow();
        }
        final ByteBuffer bytes = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(0, key);
        try (final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            assertThat(channel.write(bytes, (long) row * Integer.BYTES)).isEqualTo(Integer.BYTES);
        }
        return file;
    }

    // ten rows of one partition, their symbols v0, v1, v2 in turn, in its files once the store is closed
    private static void fill(final Path root) {
        try (final Cdb cdb = Cdb.open(root); final CdbAppender appender = cdb.appender()) {
            for (int i = 0; i < ROWS; i++) {
                appender.table("d").symbol("s", "v" + i % 3).longColumn("a", i).at(START + i * 10L);
            }
        }
    }

    private static List<String> symbols(final Cdb cdb, final String column) {
        final CdbResult result = cdb.run("SELECT " + column + " FROM d ORDER BY ts");
        final String[] values = new String[result.rowCount()];
        for (int row = 0; row < values.length; row++) {
            values[row] = result.getText(row, 0);
        }
        return Arrays.asList(values);
    }
}
