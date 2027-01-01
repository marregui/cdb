package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `read_csv` over a file whose read fails, and over records so long that a read ends before its page is full.
class CsvReadStoppedTest {

    @TempDir
    private Path dir;
    private Path files;
    private Cdb cdb;

    /// Opens a store with an empty files folder beside it.
    @BeforeEach
    void open() throws IOException {
        files = Files.createDirectory(dir.resolve("files"));
        cdb = Cdb.open(dir.resolve("root"), new CdbOptions(0L, 0L, files));
    }

    /// Closes the store.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// An interrupt closes the file under its reader: the statement fails with the file's name, and the next one
    /// reads the file.
    @Test
    void interruptedReadFailsTheStatement() throws IOException {
        Files.writeString(files.resolve("a.csv"), "id,n\n1,2\n");
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> cdb.run("SELECT * FROM read_csv('a.csv')")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("a.csv");
        } finally {
            Thread.interrupted();
        }
        assertThat(cdb.run("SELECT * FROM read_csv('a.csv')").rowCount()).isEqualTo(1);
    }

    /// A file that fails after its first batch fails the statement too, which has handed over what came before.
    @Test
    void readInterruptedBetweenBatches() throws IOException {
        final String line = "1," + "x".repeat(1_000) + '\n';
        Files.writeString(files.resolve("a.csv"), "id,t\n" + line.repeat(20_000));
        final int[] rows = new int[1];
        try {
            assertThatThrownBy(() -> cdb.stream("SELECT id FROM read_csv('a.csv')", 0L, 0, null, batch -> {
                rows[0] += batch.rowCount();
                Thread.currentThread().interrupt();
            })).isInstanceOf(CdbException.class).hasMessageContaining("cannot read file [file=a.csv]");
        } finally {
            Thread.interrupted();
        }
        assertThat(rows[0]).isPositive().isLessThan(20_000);
    }

    /// Records of most of a megabyte come whole and in order, though few of them fill what one read passes.
    @Test
    void longRecords() throws IOException {
        final String text = "x".repeat(1_000_000);
        final StringBuilder csv = new StringBuilder("id,t\n");
        for (int i = 0; i < 12; i++) {
            csv.append(i).append(',').append(text).append('\n');
        }
        Files.writeString(files.resolve("long.csv"), csv);
        final CdbResult result = cdb.run("SELECT id, length(t) FROM read_csv('long.csv')");
        assertThat(result.rowCount()).isEqualTo(12);
        for (int i = 0; i < 12; i++) {
            assertThat(result.getText(i, 0)).isEqualTo(Integer.toString(i));
            assertThat(result.getLong(i, 1)).isEqualTo(text.length());
        }
        // without the long column a page has room for all of them, and still ends by the bytes read
        final List<Integer> batches = new ArrayList<>();
        cdb.stream("SELECT id FROM read_csv('long.csv')", 0L, 0, null, batch -> batches.add(batch.rowCount()));
        assertThat(batches).hasSizeGreaterThan(1);
        assertThat(batches.stream().mapToInt(Integer::intValue).sum()).isEqualTo(12);
    }
}
