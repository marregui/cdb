package dev.marregui.cdb.internal.store;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbAppender;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// An appender's fields reach the columns of their names whatever order a row names them in.
class IlpColumnOrderTest {

    /// The table's order, the reverse, another case, a gap, a new column between known ones, and the columns past the
    /// designated timestamp, which no field names.
    @Test
    void fieldsReachTheirColumnsInAnyOrder(@TempDir final Path root) {
        final long t = micros("2026-11-01T10:00:00Z");
        try (final Store store = Store.open(root)) {
            try (final CdbAppender appender = store.appender()) {
                appender.table("m").longColumn("a", 1L).longColumn("b", 2L).longColumn("c", 3L).at(t);
                appender.table("m").longColumn("c", 6L).longColumn("b", 5L).longColumn("a", 4L).at(t + 1L);
                appender.table("m").longColumn("A", 7L).longColumn("C", 9L).at(t + 2L);
                appender.table("m").longColumn("a", 10L).longColumn("d", 13L).longColumn("b", 11L).at(t + 3L);
                appender.table("m").longColumn("c", 16L).longColumn("d", 17L).longColumn("e", 18L).at(t + 4L);
                appender.table("m").longColumn("d", 21L).longColumn("e", 22L).longColumn("a", 19L).at(t + 5L);
            }
            try (final TableReader r = store.reader("m")) {
                assertThat(rows(r)).containsExactly(
                        "1|2|3|" + t + "|null|null",
                        "4|5|6|" + (t + 1L) + "|null|null",
                        "7|null|9|" + (t + 2L) + "|null|null",
                        "10|11|null|" + (t + 3L) + "|13|null",
                        "null|null|16|" + (t + 4L) + "|17|18",
                        "19|null|null|" + (t + 5L) + "|21|22");
            }
        }
    }
}
