package dev.marregui.cdb.internal.store;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;

import static org.assertj.core.api.Assertions.assertThat;

/// A table whose symbols the heap cannot hold is left closed, its files as they were, and the store opens the others:
/// a process with a heap smaller than the symbols reads and writes the tables beside it, and one with a larger heap
/// reads every row of it. A store past the bound on symbols refuses new ones and is still backed up whole.
class SymbolHeapTest {

    // the heap the child runs in: about 95 bytes a symbol make some 45 MB
    private static final String HEAP = "-Xmx32m";
    private static final int SYMBOLS = 500_000;
    // a heap that holds the symbols of the store to back up twice, some 65 MB, and what a commit takes beside them,
    // and whose quarter is under those of one of the backup's commits, 262,144 rows and some 31 MB
    private static final String BACKUP_HEAP = "-Xmx112m";
    private static final int BACKUP_SYMBOLS = 270_000;
    private static final int BATCH = 50_000;
    // the child takes a second or two on a laptop, bounded well above
    private static final long CHILD_SECONDS = 120L;

    /// The store opens in the small heap without the large table, says which and that a larger heap may open it, and in
    /// this process's heap reads it whole.
    @Test
    void aTableTheHeapCannotHoldLeavesTheOthersOpen(@TempDir final Path root) throws Exception {
        healthyTables(root);
        fill(root, SYMBOLS);

        final List<String> output = run(HEAP, root.toString());
        assertThat(output).as("child output").contains(SymbolHeapChild.DONE)
                .anyMatch(line -> line.startsWith(SymbolHeapChild.STATE + "degraded ")
                        && line.contains("a larger heap may open it [table=m, maxHeapBytes="))
                .anyMatch(line -> line.startsWith(SymbolHeapChild.READ) && line.contains("table=m"));

        try (final Cdb cdb = Cdb.open(root)) {
            for (final String table : SymbolHeapChild.HEALTHY) {
                assertThat(cdb.run("SELECT count() FROM " + table).getLong(0, 0)).isEqualTo(2L);
            }
            assertThat(cdb.run("SELECT count_distinct(s) FROM " + SymbolHeapChild.LARGE).getLong(0, 0))
                    .isEqualTo(SYMBOLS);
        }
    }

    /// A store whose symbols are past the bound of its heap refuses a new one, and `BACKUP` copies every one it has,
    /// those of the table copied after the one that passes the bound too. One more symbol is in the log alone when that
    /// heap opens the store: its replay is not refused.
    @Test
    void aStorePastTheBoundIsBackedUp(@TempDir final Path scratch) throws Exception {
        final Path root = scratch.resolve("store");
        final Path folder = scratch.resolve("backup");
        healthyTables(root);
        fill(root, BACKUP_SYMBOLS);
        final Path logged = scratch.resolve("logged");
        try (final Store store = Store.open(root)) {
            store.symbolBudget.limitBytes(Long.MAX_VALUE);
            store.applierPaused = true;
            try (final CdbAppender appender = store.appender()) {
                appender.table(SymbolHeapChild.LARGE).symbol("s", "logged").at(BACKUP_SYMBOLS);
                appender.flush();
            }
            SymbolBudgetTest.copyTree(root, logged);
            store.applierPaused = false;
        }

        assertThat(run(BACKUP_HEAP, logged.toString(), folder.toString())).as("child output")
                .contains(SymbolHeapChild.DONE)
                .anyMatch(line -> line.startsWith(SymbolHeapChild.READ + "refuse new SYMBOL value"));

        try (final Cdb cdb = Cdb.open(folder)) {
            assertThat(cdb.run("SELECT count_distinct(s) FROM " + SymbolHeapChild.LARGE).getLong(0, 0))
                    .isEqualTo(BACKUP_SYMBOLS + 1L);
            for (final String table : SymbolHeapChild.HEALTHY) {
                assertThat(cdb.run("SELECT s FROM " + table).getText(0, 0)).as(table).isEqualTo("old");
            }
        }
    }

    private static void healthyTables(final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String table : SymbolHeapChild.HEALTHY) {
                cdb.run("CREATE TABLE " + table + " (s SYMBOL)");
                cdb.run("INSERT INTO " + table + " VALUES ('old')");
            }
        }
    }

    // a store at root whose large table has a row of its own symbol each, whatever this process's bound
    private static void fill(final Path root, final int symbols) {
        try (final Store store = Store.open(root)) {
            store.symbolBudget.limitBytes(Long.MAX_VALUE);
            try (final CdbAppender appender = store.appender()) {
                for (int i = 0; i < symbols; i++) {
                    appender.table(SymbolHeapChild.LARGE).symbol("s", new UUID(i, ~i).toString()).at(i);
                    if ((i + 1) % BATCH == 0) {
                        appender.flush();
                    }
                }
                appender.flush();
            }
        }
    }

    // runs the child with arguments in a heap; its output once it exited 0
    private static List<String> run(final String heap, final String... arguments) throws Exception {
        final List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                heap,
                "--enable-native-access=ALL-UNNAMED",
                "-cp", System.getProperty("java.class.path"),
                SymbolHeapChild.class.getName()));
        command.addAll(List.of(arguments));
        final Process child = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();
        final List<String> output = new CopyOnWriteArrayList<>();
        final CountDownLatch ended = new CountDownLatch(1);
        final Thread reader = Thread.ofVirtual().name("symbol-heap-test-output").start(() -> {
            try (final BufferedReader in = new BufferedReader(
                    new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    output.add(line);
                }
            } catch (final IOException _) {
                // the stream closes when the child is destroyed
            } finally {
                ended.countDown();
            }
        });
        try {
            assertThat(ended.await(CHILD_SECONDS, TimeUnit.SECONDS)).as("child output %s", output).isTrue();
            assertThat(child.waitFor(30L, TimeUnit.SECONDS)).as("child output %s", output).isTrue();
        } finally {
            child.destroyForcibly();
        }
        assertThat(reader.join(Duration.ofSeconds(10L))).isTrue();
        assertThat(child.exitValue()).as("child output %s", output).isZero();
        return output;
    }
}
