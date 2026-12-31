package dev.marregui.cdb.internal.store;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.ViewColumnPowerCutTest.append;
import static dev.marregui.cdb.internal.store.ViewColumnPowerCutTest.createTable;
import static dev.marregui.cdb.internal.store.ViewColumnPowerCutTest.rowsOrFailure;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.QUERY;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.createView;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.store;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A column an appender adds with its rows does to the views that read the table what `ALTER TABLE` does.
class ViewAppendedColumnTest {

    // a column w of b makes the name in it one of two tables
    static final String JOINED = "SELECT b.ts, w FROM b ASOF JOIN c";

    /// A column takes a name the query has from another table, added by an appender or a statement: the view says that
    /// its query plans no more, whether or not a refresh is asked for.
    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void aColumnNamedAsOneOfAnotherTableMakesTheViewInvalid(
            final boolean refreshed,
            final boolean byStatement,
            @TempDir final Path dir
    ) {
        try (final Cdb cdb = Cdb.open(dir.resolve("store"))) {
            createJoined(cdb);
            if (byStatement) {
                cdb.run("ALTER TABLE b ADD COLUMN w LONG");
            } else {
                append(cdb, "w");
            }
            if (refreshed) {
                assertThatThrownBy(() -> cdb.run("REFRESH MATERIALIZED VIEW joined")).isInstanceOf(CdbException.class);
            }
            assertEnds(cdb);
        }
    }

    /// The column the query reads is dropped, and an appender adds it again: the view is valid again.
    @Test
    void aColumnThatComesBackMakesTheViewValidAgain(@TempDir final Path dir) {
        try (final Cdb cdb = Cdb.open(dir.resolve("store"))) {
            createTable(cdb);
            createStored(cdb);
            cdb.run("ALTER TABLE b DROP COLUMN v");
            assertEventually(() -> statusOf(cdb, "mv").reason() != null, "the view is invalid");
            append(cdb, "w");
            assertEventually(() -> statusOf(cdb, "mv").reason() == null, "the view is valid again");
            cdb.run("REFRESH MATERIALIZED VIEW mv");
            assertReads(cdb);
        }
    }

    /// A column the query does not read leaves the view valid, and the appended row is in it.
    @Test
    void aColumnTheQueryDoesNotReadLeavesTheViewValid(@TempDir final Path dir) {
        final Path root = dir.resolve("store");
        try (final Cdb cdb = Cdb.open(root)) {
            createJoined(cdb);
            createStored(cdb);
            append(cdb, "w");
            // the views are planned together
            assertEnds(cdb);
            cdb.run("REFRESH MATERIALIZED VIEW mv");
            assertReads(cdb);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertReads(cdb);
        }
    }

    static void createJoined(final Cdb cdb) {
        createTable(cdb);
        cdb.run("CREATE TABLE c (ts TIMESTAMP, w LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO c VALUES ('2026-11-01T00:00:00Z', 7)");
        cdb.run("CREATE MATERIALIZED VIEW joined REFRESH ON READ FULL REFRESH PARTITION BY DAY AS " + JOINED);
        cdb.run("REFRESH MATERIALIZED VIEW joined");
    }

    // the view mv of the table b, with every row stored
    static void createStored(final Cdb cdb) {
        createView(cdb);
        cdb.run("REFRESH MATERIALIZED VIEW mv");
    }

    static Views.Status statusOf(final Cdb cdb, final String view) {
        return store(cdb).views().statuses().stream().filter(status -> status.def().name().equals(view)).findFirst()
                .orElseThrow();
    }

    private static void assertEnds(final Cdb cdb) {
        assertEventually(() -> statusOf(cdb, "joined").invalidityOrNull() == Views.Invalidity.NOT_PLANNED,
                "the view is invalid");
        assertThat(statusOf(cdb, "joined").reason()).startsWith("query no longer plans: ");
    }

    private static void assertReads(final Cdb cdb) {
        assertThat(statusOf(cdb, "mv").reason()).isNull();
        assertThat(rowsOrFailure(cdb, "SELECT * FROM mv")).startsWith("[").isEqualTo(rowsOrFailure(cdb, QUERY));
    }
}
