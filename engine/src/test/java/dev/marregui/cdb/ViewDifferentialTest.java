package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static dev.marregui.cdb.ViewSequences.rows;
import static dev.marregui.cdb.ViewSequences.table;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A read of a materialised view against its query on the tables, after a few statements chosen for one case each, or
/// after one random sequence that once failed. The long random runs are in [ViewChangesDifferentialTest],
/// [ViewClausesDifferentialTest] and [ViewRemovalsDifferentialTest].
class ViewDifferentialTest {

    /// Reads of a new view, one after the other: they go on while its first refresh in the background runs and ends.
    private static final int READS = 500;

    @TempDir
    private Path root;

    /// A sequence where a TTL of one month takes a month of the view's, stored from rows that left its table.
    @Test
    void aMonthTheViewsTtlTookIsNotExpected(@TempDir final Path folder) {
        final ViewSequences.Sequence sequence = new ViewSequences.Sequence(folder,
                new Random(2_685_967_115_204_541L * 31L + 4L), ViewSequences.Steps.CLAUSES);
        assertThat(sequence.run()).as(() -> String.join(";\n", sequence.log)).isNull();
    }

    /// A row written into a dropped range makes the range live again: its buckets show what the query shows, and those
    /// of another dropped range keep what they held.
    @ParameterizedTest
    @EnumSource(value = ViewSequences.Shape.class, names = {"SAMPLED", "JOINED", "AS_OF_BUCKETS", "AS_OF_ROWS"})
    void aRowWrittenIntoADroppedRangeIsShown(final ViewSequences.Shape shape) {
        try (final Cdb cdb = Cdb.open(root)) {
            final String query = small(cdb, shape);
            cdb.run("REFRESH MATERIALIZED VIEW v");
            final List<ViewSequences.Row> first = rows(cdb, "SELECT * FROM v WHERE ts < '2026-06-21'");
            cdb.run("ALTER TABLE t DROP PARTITION LIST '2026-06-20', '2026-06-21'");
            for (final String table : List.of("t", "u")) {
                cdb.run("INSERT INTO " + table + " VALUES ('2026-06-21T06:00:01Z', 'a', 40, 4.5)");
            }
            assertThat(rows(cdb, "SELECT * FROM v WHERE ts < '2026-06-21'")).isNotEmpty().isEqualTo(first);
            final String live = " WHERE ts >= '2026-06-21T06:00:00Z' AND ts < '2026-06-21T07:00:00Z'";
            assertThat(rows(cdb, "SELECT * FROM v" + live)).isNotEmpty()
                    .isEqualTo(rows(cdb, "SELECT * FROM (" + query + ")" + live));
        }
    }

    /// One commit with a row before and a row after a dropped range wrote nothing into it: the range keeps its rows.
    @ParameterizedTest
    @EnumSource(value = ViewSequences.Shape.class, names = {"SAMPLED", "JOINED", "AS_OF_BUCKETS", "AS_OF_ROWS"})
    void aCommitAroundADroppedRangeKeepsIt(final ViewSequences.Shape shape) {
        try (final Cdb cdb = Cdb.open(root)) {
            small(cdb, shape);
            cdb.run("REFRESH MATERIALIZED VIEW v");
            final String second = "SELECT * FROM v WHERE ts >= '2026-06-21' AND ts < '2026-06-22'";
            final List<ViewSequences.Row> held = rows(cdb, second);
            cdb.run("ALTER TABLE t DROP PARTITION LIST '2026-06-21'");
            cdb.run("INSERT INTO t VALUES ('2026-06-20T06:00:01Z', 'a', 40, 4.5), ('2026-06-22T06:00:01Z', 'a', 41,"
                    + " 4.5)");
            assertThat(rows(cdb, second)).isNotEmpty().isEqualTo(held);
            cdb.run("REFRESH MATERIALIZED VIEW v FULL");
            assertThat(rows(cdb, second)).isEqualTo(held);
        }
    }

    /// A partition the view detached comes back to it, and the view answers its query with it out and with it back; a
    /// partition it never detached is refused.
    @Test
    void aViewAttachesOnlyWhatItDetached() {
        try (final Cdb cdb = Cdb.open(root)) {
            final String query = small(cdb, ViewSequences.Shape.SAMPLED) + " ORDER BY ts";
            cdb.run("REFRESH MATERIALIZED VIEW v");
            cdb.run("ALTER TABLE v DETACH PARTITION LIST '2026-06-20'");
            assertThat(rows(cdb, "SELECT * FROM v")).isEqualTo(rows(cdb, query));
            assertThatThrownBy(() -> cdb.run("ALTER TABLE v ATTACH PARTITION LIST '2026-06-21'"))
                    .isInstanceOf(CdbException.class);
            cdb.run("ALTER TABLE v ATTACH PARTITION LIST '2026-06-20'");
            assertThat(rows(cdb, "SELECT * FROM v")).isEqualTo(rows(cdb, query));
        }
    }

    /// A view without a mapping answers its query from the moment it is made, under every refresh clause.
    @ParameterizedTest
    @MethodSource("refreshes")
    void aNewViewWithoutAMappingAnswersItsQuery(final String clause) {
        try (final Cdb cdb = Cdb.open(root)) {
            small(cdb, ViewSequences.Shape.SAMPLED);
            final String query = ViewSequences.Shape.AS_OF_FULL.query(new ViewSequences.Bucket(1, "h"), "", 0);
            cdb.run("CREATE MATERIALIZED VIEW w " + clause + " FULL REFRESH AS " + query);
            final List<ViewSequences.Row> expected = rows(cdb, query + " ORDER BY ts");
            assertThat(expected).hasSize(3);
            // expected: three rows at every read; came, under both ON CLOSE clauses: none, once the first refresh
            // in the background had run
            for (int read = 0; read < READS; read++) {
                assertThat(rows(cdb, "SELECT * FROM w")).as("read %d", read).isEqualTo(expected);
            }
        }
    }

    /// A view without a mapping keeps nothing: once a partition leaves a table, by any statement, it answers from the
    /// rows that are left.
    @ParameterizedTest
    @ValueSource(strings = {"DROP", "DETACH"})
    void aViewWithoutAMappingFollowsADroppedPartition(final String verb) {
        try (final Cdb cdb = Cdb.open(root)) {
            table(cdb, "t", false, "DAY");
            table(cdb, "u", false, "DAY");
            cdb.run("INSERT INTO u VALUES ('2026-06-20T06:00:00Z', 'a', 1, 0.5), ('2026-06-21T06:00:00Z', 'a', 2, 1.5),"
                    + " ('2026-06-22T06:00:00Z', 'a', 3, 2.5)");
            cdb.run("INSERT INTO t VALUES ('2026-06-21T07:00:00Z', 'a', 1, 0.5)");
            final String query = ViewSequences.Shape.AS_OF_FULL.query(new ViewSequences.Bucket(1, "h"), "", 0);
            cdb.run("CREATE MATERIALIZED VIEW w FULL REFRESH AS " + query);
            cdb.run("REFRESH MATERIALIZED VIEW w");
            cdb.run("ALTER TABLE u " + verb + " PARTITION LIST '2026-06-21'");
            // expected: p=0.5, of the row of the first day; came: p=1.5, of the row that is gone
            assertThat(rows(cdb, "SELECT * FROM w")).hasSize(1).isEqualTo(rows(cdb, query));
        }
    }

    /// What a TTL takes from a view is computed again at the next read, for the tables still hold its rows: of a view
    /// with a mapping and of one without, with the TTL and after it.
    @ParameterizedTest
    @EnumSource(value = ViewSequences.Shape.class, names = {"AS_OF_BUCKETS", "AS_OF_FULL"})
    void aTimeToLiveOfTheViewLosesNothingItsTablesHold(final ViewSequences.Shape shape) {
        try (final Cdb cdb = Cdb.open(root)) {
            small(cdb, ViewSequences.Shape.SAMPLED);
            final String query = shape.query(new ViewSequences.Bucket(1, "h"), "10s", 0);
            cdb.run("CREATE MATERIALIZED VIEW w REFRESH EVERY 50T FULL REFRESH AS " + query);
            cdb.run("REFRESH MATERIALIZED VIEW w");
            final List<ViewSequences.Row> expected = rows(cdb, query + " ORDER BY ts");
            assertThat(expected).hasSize(3);
            // expected: three rows at every read; came, without a mapping, soon after the last statement: two, without
            // the first day's, though its rows are still in t and u
            for (final String statement : List.of("ALTER TABLE w SET TTL 1 DAYS", "REFRESH MATERIALIZED VIEW w FULL",
                    "ALTER TABLE w SET TTL 0 DAYS")) {
                cdb.run(statement);
                for (int read = 0; read < READS; read++) {
                    assertThat(rows(cdb, "SELECT * FROM w")).as("read %d after %s", read, statement)
                            .isEqualTo(expected);
                }
            }
        }
    }

    /// A bucket that starts in one day and ends in the next lost no row when the next day's partition, with rows only
    /// after the bucket, was dropped: dropped from the view, it is computed again.
    @Test
    void aBucketNextToADroppedPartitionIsComputedAgain() {
        try (final Cdb cdb = Cdb.open(root)) {
            table(cdb, "t", false, "DAY");
            cdb.run("INSERT INTO t VALUES ('2026-06-20T23:00:00Z', 'a', 1, 0.5), ('2026-06-21T12:00:00Z', 'a', 2, 0.5),"
                    + " ('2026-06-22T12:00:00Z', 'a', 3, 0.5)");
            cdb.run("CREATE MATERIALIZED VIEW v AS SELECT ts, sum(qty) AS q FROM t SAMPLE BY 7h");
            cdb.run("REFRESH MATERIALIZED VIEW v");
            final List<ViewSequences.Row> all = rows(cdb, "SELECT * FROM v");
            cdb.run("ALTER TABLE t DROP PARTITION LIST '2026-06-21'");
            assertThat(rows(cdb, "SELECT * FROM v")).hasSize(3).isEqualTo(all);
            cdb.run("ALTER TABLE v DROP PARTITION LIST '2026-06-20'");
            // expected: q=1, 2, 3; came: q=2, 3, without the bucket that starts on 2026-06-20T22:00:00Z, though
            // its only row is still in t
            assertThat(rows(cdb, "SELECT * FROM v")).isEqualTo(all);
        }
    }

    /// A time finer than the column in a condition means to a view what it means to a table.
    @Test
    void aTimeFinerThanTheColumnComparesAsOnTheQuery() {
        try (final Cdb cdb = Cdb.open(root)) {
            table(cdb, "t", false, "DAY");
            cdb.run("INSERT INTO t VALUES ('2026-06-20T06:00:00.000001Z', 'a', 1, 0.5)");
            final String query = "SELECT ts, sum(qty) AS q FROM t SAMPLE BY 1U";
            cdb.run("CREATE MATERIALIZED VIEW v AS " + query);
            final String after = " WHERE ts >= '2026-06-20T06:00:00.000001999Z'";
            assertThat(rows(cdb, "SELECT * FROM v" + after))
                    .isEqualTo(rows(cdb, "SELECT * FROM (" + query + ")" + after))
                    .hasSameSizeAs(rows(cdb, "SELECT ts FROM t" + after));
        }
    }

    /// Each refresh clause can take the place of each other one, and the view answers its query after a change.
    @ParameterizedTest
    @MethodSource("clauses")
    void aChangedRefreshClauseKeepsTheAnswer(final String from, final String to) {
        try (final Cdb cdb = Cdb.open(root)) {
            table(cdb, "t", false, "DAY");
            cdb.run("INSERT INTO t VALUES ('2026-06-20T06:00:00Z', 'a', 1, 0.5)");
            cdb.run("CREATE MATERIALIZED VIEW v " + from + " AS SELECT ts, sum(qty) AS q FROM t SAMPLE BY 1h");
            cdb.run("ALTER MATERIALIZED VIEW v SET " + to);
            cdb.run("INSERT INTO t VALUES ('2026-06-20T06:30:00Z', 'a', 2, 0.5)");
            assertThat(rows(cdb, "SELECT * FROM v"))
                    .isEqualTo(rows(cdb, "SELECT ts, sum(qty) AS q FROM t SAMPLE BY 1h ORDER BY ts"));
        }
    }

    private static List<String> refreshes() {
        return ViewSequences.REFRESHES;
    }

    private static Stream<Arguments> clauses() {
        return Stream.of(
                Arguments.of("REFRESH ON READ", "REFRESH ON COMMIT"),
                Arguments.of("REFRESH ON COMMIT", "REFRESH ON CLOSE DELAY 1s"),
                Arguments.of("REFRESH ON CLOSE", "REFRESH EVERY 1s"),
                Arguments.of("REFRESH EVERY 1s", "REFRESH ON READ")
        );
    }

    // t and u with a row in each of three days, and v over them in hours; the view's query
    private static String small(final Cdb cdb, final ViewSequences.Shape shape) {
        table(cdb, "t", false, "DAY");
        table(cdb, "u", false, "DAY");
        for (int day = 20; day < 23; day++) {
            cdb.run("INSERT INTO t VALUES ('2026-06-" + day + "T06:00:00Z', 'a', " + day + ", 0.5)");
            cdb.run("INSERT INTO u VALUES ('2026-06-" + day + "T06:00:00Z', 'a', " + day + ", 1.5)");
        }
        final String query = shape.query(new ViewSequences.Bucket(1, "h"), "10s", 0);
        cdb.run("CREATE MATERIALIZED VIEW v AS " + query);
        return query;
    }
}
