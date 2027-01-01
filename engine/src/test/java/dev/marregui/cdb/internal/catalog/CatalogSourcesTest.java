package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The rows of `long_sequence(n)` and `one_row`, which read no table: their pages, their end and their close; and the
/// BOOLEAN columns of the listings, which always say true or false.
class CatalogSourcesTest {

    private static Cursor open(final String function, final String... args) {
        final List<String> argList = List.of(args);
        return Catalog.open(new Plan.Source(function, argList, Catalog.fields(function, argList)), null);
    }

    // a store refuses a partition that is a link, and the table with it
    private static void replacePartitionByLink(final Path table) throws IOException {
        final Path partition;
        try (final Stream<Path> entries = Files.list(table)) {
            partition = entries.filter(Files::isDirectory).findFirst().orElseThrow();
        }
        Files.createSymbolicLink(partition, Files.move(partition, table.resolve("moved")).getFileName());
    }

    /// 2500 values come as pages of 1024, 1024 and 452 holding 1 to 2500 in order.
    @Test
    void longSequenceOf2500IsThreePagesFromOneTo2500() {
        final List<List<Object>> rows = Rows.drain(open("long_sequence", "2500"));
        assertThat(rows).hasSize(2500);
        for (int i = 0; i < rows.size(); i++) {
            assertThat(rows.get(i)).containsExactly((long) i + 1);
        }
        assertThat(Rows.pageSizes(open("long_sequence", "2500"))).containsExactly(1024, 1024, 452);
    }

    /// A count that fills pages exactly ends with a full page, and one more row starts another.
    @Test
    void longSequencePagesBreakAtThePageCapacity() {
        assertThat(Rows.pageSizes(open("long_sequence", "1024"))).containsExactly(1024);
        assertThat(Rows.pageSizes(open("long_sequence", "1025"))).containsExactly(1024, 1);
        assertThat(Rows.pageSizes(open("long_sequence", "1"))).containsExactly(1);
    }

    /// A zero or negative count has no page, as QuestDB returns no rows.
    @Test
    void longSequenceOfZeroOrNegativeHasNoRows() {
        assertThat(open("long_sequence", "0").next()).isNull();
        assertThat(open("long_sequence", "-5").next()).isNull();
    }

    /// A table without a designated timestamp is listed with none.
    @Test
    void aTableWithoutADesignatedTimestampIsListedWithNone(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE bare (n LONG)");
            cdb.run("CREATE TABLE timed (ts TIMESTAMP) TIMESTAMP(ts)");

            assertThat(FileFixture.rows(cdb.run("SELECT table_name, designatedTimestamp FROM tables() ORDER BY 1")))
                    .containsExactly("bare|null", "timed|ts");
        }
    }

    /// A table or view whose files cannot be read is listed as it is defined, its stored rows unknown, and hides none
    /// of the others.
    @Test
    void whatCannotBeReadIsStillListed(@TempDir final Path root) throws IOException {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE damaged (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO healthy VALUES (1, 1)");
            cdb.run("INSERT INTO damaged VALUES (1, 1)");
            cdb.run("CREATE MATERIALIZED VIEW hourly REFRESH EVERY 1d PARTITION BY DAY AS"
                    + " SELECT ts, count() c FROM healthy SAMPLE BY 1h");
            cdb.run("REFRESH MATERIALIZED VIEW hourly");
            assertThat(FileFixture.rows(cdb.run("SELECT stored_rows FROM materialized_views()"))).containsExactly("1");
        }
        replacePartitionByLink(root.resolve("damaged"));
        replacePartitionByLink(root.resolve("hourly"));

        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(FileFixture.rows(cdb.run("SELECT table_name, designatedTimestamp FROM tables() ORDER BY 1")))
                    .containsExactly("damaged|ts", "healthy|ts", "hourly|ts");
            assertThat(FileFixture.rows(cdb.run("SELECT table_name, column_name FROM information_schema.columns"
                    + " ORDER BY table_name, ordinal_position"))).containsExactly("damaged|ts", "damaged|n",
                            "healthy|ts", "healthy|n", "hourly|ts", "hourly|c");
            assertThat(FileFixture.rows(cdb.run("SELECT stored_rows FROM materialized_views()")))
                    .containsExactly("null");
        }
    }

    /// The cursor reports its field and, once closed, no more pages.
    @Test
    void closedLongSequenceReturnsNoMorePages() {
        final Cursor cursor = open("long_sequence", "5000");
        assertThat(cursor.fields()).hasSize(1);
        assertThat(cursor.next()).isNotNull();
        cursor.close();
        cursor.close();
        assertThat(cursor.next()).isNull();
    }

    /// A page the cursor returned is not written again by the next.
    @Test
    void longSequencePagesAreNotReused() {
        final Cursor cursor = open("long_sequence", "2048");
        final Page first = cursor.next();
        final Page second = cursor.next();
        assertThat(first).isNotSameAs(second);
        assertThat(first.columns[0].getLong(0)).isEqualTo(1);
        assertThat(second.columns[0].getLong(0)).isEqualTo(1025);
    }

    /// A count that is not a number fails when the source is opened, not when its first page is read.
    @Test
    void longSequenceWithABadCountFailsAtOpen() {
        assertThatThrownBy(() -> Catalog.open(new Plan.Source("long_sequence", List.of("x"), List.of()), null))
                .isInstanceOf(CdbException.class);
    }

    /// `one_row` is one page of one row and no column, then the end.
    @Test
    void oneRowIsASingleRowWithNoColumn() {
        final Cursor cursor = open("one_row");
        assertThat(cursor.fields()).isEmpty();
        final Page page = cursor.next();
        assertThat(page.size).isEqualTo(1);
        assertThat(page.columns).isEmpty();
        assertThat(cursor.next()).isNull();
    }

    /// No listing answers NULL in a BOOLEAN column, also about a table whose own BOOLEAN is NULL.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM tables()", "SELECT * FROM wal_tables()", "SELECT * FROM wal_apply_stats()",
            "SELECT * FROM table_columns('flags')", "SELECT * FROM table_partitions('flags')",
            "SHOW COLUMNS FROM flags", "SHOW PARTITIONS FROM flags",
    })
    void aListingsBooleanIsTrueOrFalse(final String listing, @TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE flags (ts TIMESTAMP, b BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO flags VALUES (1, NULL), (2, true)");
            final CdbResult result = cdb.run(listing);
            assertThat(result.rowCount()).isPositive();
            int flags = 0;
            for (int c = 0; c < result.columnCount(); c++) {
                if (result.type(c) == CdbType.BOOLEAN) {
                    flags++;
                    for (int r = 0; r < result.rowCount(); r++) {
                        assertThat(result.isNull(r, c)).as("%s in row %d", result.columnName(c), r).isFalse();
                    }
                }
            }
            assertThat(flags).isPositive();
        }
    }
}
