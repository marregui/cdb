package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// The order of a table's rows in a query without `ORDER BY`.
class RowOrderTest {

    private static final List<Long> HOURS = List.of(50L, 2L, 26L, 1L, 49L, 25L, 3L);

    @TempDir
    private Path root;
    private Cdb cdb;

    /// An empty store.
    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
    }

    /// Closes the store.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// A table with a designated timestamp answers by time, whatever order its rows were added in: across partitions,
    /// inside one, and for a filter and a query that does not read the time.
    @Test
    void aDesignatedTimestampOrdersTheRows() {
        fill("TIMESTAMP(ts) PARTITION BY DAY");

        assertThat(hours("SELECT h FROM t")).containsExactly(1L, 2L, 3L, 25L, 26L, 49L, 50L);
        assertThat(hours("SELECT h, ts FROM t WHERE h > 2")).containsExactly(3L, 25L, 26L, 49L, 50L);
    }

    /// A table without one promises no order, so only the set of its rows is asserted: a query that needs an order
    /// asks for it.
    @Test
    void withoutADesignatedTimestampOnlyTheSetIsPromised() {
        fill("");

        assertThat(hours("SELECT h FROM t")).containsExactlyInAnyOrderElementsOf(HOURS);
        assertThat(hours("SELECT h FROM t ORDER BY ts")).containsExactly(1L, 2L, 3L, 25L, 26L, 49L, 50L);
    }

    // one commit per row, so that no statement sorts the rows before they are stored
    private void fill(final String options) {
        cdb.run("CREATE TABLE t (ts TIMESTAMP, h LONG) " + options);
        for (final long hour : HOURS) {
            cdb.run("INSERT INTO t VALUES (" + hour * 3_600_000_000L + ", " + hour + ')');
        }
    }

    private List<Long> hours(final String sql) {
        final CdbResult result = cdb.run(sql);
        final List<Long> hours = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            hours.add(result.getLong(row, 0));
        }
        return hours;
    }
}
