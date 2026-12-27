package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.parquet.column.ParquetProperties.WriterVersion;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;

/// Pages of long texts from files and listings end at `Page.TEXT_BYTES`, passed by the last row at most, and lose no
/// row.
class FilePageBytesTest {

    private static final long NOW_MICROS = 1_780_272_000_000_000L;
    private static final int ROWS = 200;
    private static final String PADDING = "p".repeat(32_000);

    @TempDir
    private Path dir;
    private Store store;

    /// Writes the same rows as CSV and as Parquet, and a Parquet file whose rows all hold one text of its dictionary.
    @BeforeEach
    void open() throws IOException {
        final Path files = Files.createDirectory(dir.resolve("files"));
        final StringBuilder csv = new StringBuilder("n,s\n");
        for (int i = 0; i < ROWS; i++) {
            csv.append(i).append(',').append(i).append(PADDING).append('\n');
        }
        Files.writeString(files.resolve("long.csv"), csv);
        final String schema = "message t { required int64 n; required binary s (STRING); }";
        FileFixture.parquet(files.resolve("long.parquet"), schema, ROWS,
                (group, i) -> group.append("n", (long) i).append("s", i + PADDING));
        FileFixture.parquet(files.resolve("same.parquet"), schema, ROWS,
                (group, i) -> group.append("n", (long) i).append("s", PADDING));
        store = Store.open(dir.resolve("root"), new CdbOptions(0L, 0L, files));
    }

    /// Closes the store.
    @AfterEach
    void close() {
        store.close();
    }

    /// The pages a row group's reader unpacks count in the query's memory while it reads them.
    @Test
    void unpackedPagesCountInTheQuerysMemory() throws IOException {
        final String text = "a".repeat(2_000_000);
        FileFixture.parquet(dir.resolve("files/packed.parquet"), "message t { required binary s (STRING); }",
                CompressionCodecName.ZSTD, WriterVersion.PARQUET_1_0, FileFixture.DEFAULT_ROW_GROUP_BYTES, 2,
                (group, i) -> group.append("s", i + text));
        final QueryMemory.Budget budget = new QueryMemory.Budget(64L << 20);
        try (final QueryPool pool = QueryPool.of(0)) {
            final Plan plan = Planner.planned(Parser.parse("SELECT s FROM read_parquet('packed.parquet')"),
                    store.plannedDefs(), NOW_MICROS).plan();
            QueryMemory.scoped(budget, () -> {
                try (final Cursor rows = Executor.open(plan, store, NOW_MICROS, new QueryContext(null, pool))) {
                    assertThat(rows.next()).isNotNull();
                    assertThat(budget.usedBytes()).isGreaterThan(1_900_000L);
                }
                return null;
            });
        }
    }

    /// Every row comes once and in order, read whole and through a filter, which packs the reader's pages again.
    @ParameterizedTest
    @ValueSource(strings = {
        "read_csv('long.csv', 'n LONG, s VARCHAR')",
        "read_parquet('long.parquet')",
        "read_parquet('same.parquet')"
    })
    void aFilesPagesEndAtTheirBytes(final String source) {
        for (final String where : List.of("", " WHERE n % 100 < 99", " WHERE length(s) > 10 AND n % 2 = 0")) {
            final String sql = "SELECT n, s FROM " + source + where;
            final List<Long> expected = new ArrayList<>();
            for (long n = 0; n < ROWS; n++) {
                if (where.isEmpty() || (where.contains("100") ? n % 100 < 99 : n % 2 == 0)) {
                    expected.add(n);
                }
            }
            final List<Long> read = new ArrayList<>();
            int pages = 0;
            final Plan plan = Planner.planned(Parser.parse(sql), store.plannedDefs(), NOW_MICROS).plan();
            try (final Cursor rows =
                    Executor.open(plan, store, NOW_MICROS, new QueryContext(null, QueryPool.shared()))) {
                for (Page page = rows.next(); page != null; page = rows.next()) {
                    assertThat(bytesBeforeTheLastRow(page, 1)).as(sql).isLessThan(Page.TEXT_BYTES);
                    pages++;
                    for (int r = 0; r < page.size; r++) {
                        final long n = page.columns[0].getLong(r);
                        read.add(n);
                        final String text = page.columns[1].textAt(r);
                        assertThat(text.equals(source.contains("same") ? PADDING : n + PADDING)).as("the text of %d", n)
                                .isTrue();
                    }
                }
            }
            assertThat(read).as(sql).isEqualTo(expected);
            assertThat(pages).as("more rows than fit one page: %s", sql).isGreaterThan(1);
        }
    }

    /// A listing of long texts ends its pages the same way.
    @Test
    void aListingsPagesEndAtTheirBytes() {
        final PageBuilder builder = new PageBuilder(List.of(new Field("s", CdbType.VARCHAR)));
        for (int i = 0; i < ROWS; i++) {
            builder.text(0, i + PADDING);
            builder.endRow();
        }
        final List<Page> pages = builder.finish();
        assertThat(pages).hasSizeGreaterThan(1);
        int rows = 0;
        for (final Page page : pages) {
            assertThat(bytesBeforeTheLastRow(page, 0)).isLessThan(Page.TEXT_BYTES);
            for (int r = 0; r < page.size; r++) {
                assertThat(page.columns[0].textAt(r)).startsWith(rows + "p");
                rows++;
            }
        }
        assertThat(rows).isEqualTo(ROWS);
    }

    // every text here is one byte a character
    private static long bytesBeforeTheLastRow(final Page page, final int column) {
        long bytes = 0L;
        for (int r = 0; r < page.size - 1; r++) {
            bytes += page.columns[column].textAt(r).length();
        }
        return bytes;
    }
}
