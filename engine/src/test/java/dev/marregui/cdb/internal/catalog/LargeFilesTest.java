package dev.marregui.cdb.internal.catalog;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.apache.parquet.column.ParquetProperties.WriterVersion;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbOptions;

import static org.assertj.core.api.Assertions.assertThat;

/// Files larger than the heap answer an aggregate over all their rows, in a child process whose heap is smaller than
/// either file.
class LargeFilesTest {

    private static final int HEAP_MIB = 64;
    // the numbers from ROWS to twice ROWS all have six digits, so the largest text ends in the largest number
    private static final int ROWS = 450_000;
    // the child takes seconds; the bound only ends a hung one
    private static final long CHILD_SECONDS = 180L;

    @TempDir
    private Path dir;

    /// The child process: `root` and `files` folders in, one line per file out.
    public static void main(final String[] args) {
        try (final Cdb cdb = Cdb.open(Path.of(args[0]), new CdbOptions(0L, 0L, Path.of(args[1])))) {
            for (final String source : new String[] {
                    "read_csv('large.csv', 'n LONG')", "read_parquet('large.parquet')"}) {
                System.out.println("answer " + FileFixture.rows(
                        cdb.run("SELECT count(), sum(n), max(s) FROM " + source)).getFirst());
            }
        }
    }

    /// Reads the CSV and the Parquet file in the small heap and compares both answers with the rows written.
    @Test
    void filesLargerThanTheHeapAnswerAnAggregate() throws IOException, InterruptedException {
        final Path files = Files.createDirectory(dir.resolve("files"));
        final Path csv = files.resolve("large.csv");
        final Path parquet = files.resolve("large.parquet");
        final String padding = "p".repeat(200);
        try (final BufferedWriter out = Files.newBufferedWriter(csv)) {
            out.write("n,s\n");
            for (int i = 0; i < ROWS; i++) {
                out.write(i + "," + padding + (ROWS + i) + '\n');
            }
        }
        FileFixture.parquet(parquet, "message t { required int64 n; required binary s (STRING); }",
                CompressionCodecName.UNCOMPRESSED, WriterVersion.PARQUET_1_0, 4L << 20, ROWS,
                (group, i) -> group.append("n", (long) i).append("s", padding + (ROWS + i)));
        assertThat(Files.size(csv)).isGreaterThan((long) HEAP_MIB << 20);
        assertThat(Files.size(parquet)).isGreaterThan((long) HEAP_MIB << 20);
        final Path output = dir.resolve("output");
        final Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx" + HEAP_MIB + 'm',
                "--enable-native-access=ALL-UNNAMED",
                "-cp", System.getProperty("java.class.path"),
                LargeFilesTest.class.getName(),
                dir.resolve("root").toString(),
                files.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertThat(child.waitFor(CHILD_SECONDS, TimeUnit.SECONDS)).as("the child ended").isTrue();
        } finally {
            child.destroyForcibly();
        }
        final String printed = Files.readString(output);
        assertThat(child.exitValue()).as(printed).isZero();
        // the child prints the count, the sum and the largest text
        final String answer = ROWS + "|" + (ROWS - 1L) * ROWS / 2 + '|' + padding + (2 * ROWS - 1);
        assertThat(printed.lines().filter(line -> line.startsWith("answer "))).containsExactly(
                "answer " + answer, "answer " + answer);
    }
}
