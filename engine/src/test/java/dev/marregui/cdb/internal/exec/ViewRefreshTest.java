package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.planner.ViewPlanner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.files.ViewFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A refresh of a materialised view on the caller's thread: after it the stored rows are those its query gives on the
/// base tables, whatever changed in them, but for the buckets whose base rows are gone, which keep what was stored.
class ViewRefreshTest {

    static final String HOURLY = "SELECT ts, k, sum(v) AS total, count() AS n FROM t SAMPLE BY 1h";
    // a state file of a release after this one
    private static final String LATER = "format=9\n";
    // the file beside a state that could not be read: the state lacks changes
    private static final String MISSED = "_view.missed";

    @TempDir
    private Path root;

    /// Each shape of query stores what it answers, at first and again after late rows, an `UPDATE` and a `DELETE`.
    @ParameterizedTest
    @ValueSource(strings = {
            "PARTITION BY DAY AS " + HOURLY,
            "PARTITION BY HOUR AS " + HOURLY,
            "PARTITION BY NONE AS " + HOURLY,
            "PARTITION BY MONTH AS SELECT timestamp_floor('1d', ts) AS day, k, max(v) AS top FROM t GROUP BY day, k",
            "PARTITION BY DAY AS SELECT ts, k, sum(v) AS total FROM t WHERE v > 3 SAMPLE BY 1h",
            "FULL REFRESH PARTITION BY DAY AS SELECT ts, k, v * 2 AS twice FROM t WHERE k = 'a'",
            "PARTITION BY DAY AS SELECT timestamp_floor('1h', t.ts) AS hour, sum(q.p) AS p FROM t ASOF JOIN q ON (k)"
                    + " TOLERANCE 30m GROUP BY hour",
            "FULL REFRESH PARTITION BY DAY AS SELECT * FROM t LATEST ON ts PARTITION BY k"
    })
    void storesWhatItsQueryAnswers(final String view) {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE TABLE q (ts TIMESTAMP, k SYMBOL, p LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO q VALUES ('2026-11-10T00:50:00Z', 'a', 5), ('2026-11-11T07:59:00Z', 'b', 9)");
            final String query = view.substring(view.indexOf("AS ") + 3);
            db.run("CREATE MATERIALIZED VIEW w " + view);
            assertThat(db.stored("w")).isEmpty();
            for (final String change : List.of(
                    "INSERT INTO t VALUES ('2026-11-12T03:00:00Z', 'c', 40)",
                    "INSERT INTO t VALUES ('2026-11-10T01:10:00Z', 'a', 100), ('2026-11-09T23:59:59Z', 'b', 1)",
                    "INSERT INTO q VALUES ('2026-11-10T00:55:00Z', 'a', 70)",
                    "UPDATE t SET v = v + 1 WHERE k = 'b'",
                    "DELETE FROM t WHERE ts >= '2026-11-11T08:00:00Z' AND ts < '2026-11-11T09:00:00Z'",
                    "TRUNCATE TABLE t")) {
                db.run("REFRESH MATERIALIZED VIEW w");
                assertThat(db.stored("w")).as("before %s", change).isEqualTo(db.query(query));
                assertThat(db.dirty("w")).as("before %s", change).isEqualTo(TimeSpans.NONE);
                db.run(change);
            }
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEmpty();
        }
    }

    /// A base with nanosecond times is cut to the output the same way.
    @Test
    void readsANanosecondBase() {
        try (final Db db = new Db(root)) {
            db.run("CREATE TABLE t (ts TIMESTAMP_NS, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO t VALUES ('2026-11-10T00:59:59.999999999Z', 'a', 1), ('2026-11-10T01:00:00Z', 'a', 2)");
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w RANGE '2026-11-10T01:00:00Z' TO '2026-11-10T02:00:00Z'");
            assertThat(db.stored("w")).hasSize(1).allMatch(row -> row.endsWith("|2|1"));
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY)).hasSize(2);
        }
    }

    /// `RANGE` computes the buckets of its range alone, that of its end too; the others stay to be computed.
    @Test
    void aRangeComputesItsBucketsAlone() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w RANGE '2026-11-10T00:00:00Z' TO '2026-11-11T00:00:00Z'");
            assertThat(db.stored("w")).isEqualTo(db.query("SELECT ts, k, sum(v) AS total, count() AS n FROM t"
                    + " WHERE ts < '2026-11-11T01' SAMPLE BY 1h"));
            final TimeSpans rest = span("2026-11-11T01:00:00Z", "2026-11-12T00:00:00Z");
            assertThat(db.dirty("w").intersect(span("2026-11-10T00:00:00Z", "2026-11-12T00:00:00Z"))).isEqualTo(rest);
        }
    }

    /// A refresh with nothing to compute stores nothing, `FULL` computes all of it again, and each refresh adds the
    /// rows it stored to the view's record.
    @Test
    void fullComputesWhatIsCleanAgain() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final long rows = db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(rows).isEqualTo(db.query(HOURLY).size());
            assertThat(db.run("REFRESH MATERIALIZED VIEW w")).isZero();
            assertThat(db.run("REFRESH MATERIALIZED VIEW w FULL")).isEqualTo(rows);
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            assertThat(db.status("w").samples()).allSatisfy(sample -> {
                assertThat(sample.read()).isFalse();
                assertThat(sample.buckets()).isPositive();
            });
            assertThat(db.status("w").samples().stream().mapToLong(Views.Sample::rows).sum()).isEqualTo(2L * rows);
        }
    }

    /// Buckets whose base rows were dropped, detached or expired keep their stored rows, whatever refresh runs, and
    /// `EXPLAIN` of a drop of theirs names them.
    @ParameterizedTest
    @ValueSource(strings = {
            "ALTER TABLE t DROP PARTITION LIST '2026-11-10'",
            "ALTER TABLE t DETACH PARTITION LIST '2026-11-10'",
            "ALTER TABLE t SET TTL 1 DAY"
    })
    void keepsTheBucketsOfRowsThatAreGone(final String removal) {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("INSERT INTO t VALUES ('2026-11-13T00:00:00Z', 'a', 1)");
            db.run("REFRESH MATERIALIZED VIEW w");
            final List<String> before = db.stored("w");
            db.run(removal);
            assertThat(db.query(HOURLY).size()).isLessThan(before.size());
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("REFRESH MATERIALIZED VIEW w FULL");
            assertThat(db.stored("w")).isEqualTo(before);
            assertThat(db.frozenNote("ALTER TABLE w DROP PARTITION LIST '2026-11-10'"))
                    .contains("2026-11-10T00:00:00Z..");
            assertThat(db.frozenNote("ALTER TABLE w DROP PARTITION LIST '2026-11-13'")).isNull();
            assertThat(db.frozenNote("ALTER TABLE t DROP PARTITION LIST '2026-11-13'")).isNull();
            db.run("ALTER TABLE w DROP PARTITION LIST '2026-11-10'");
            db.run("REFRESH MATERIALIZED VIEW w FULL");
            assertThat(db.stored("w")).hasSizeLessThan(before.size()).isSubsetOf(before);
        }
    }

    /// A row written where rows were dropped makes its base partition live: the view shows what the query answers, a
    /// bucket of more than that partition computed from the rows there are.
    @Test
    void aRowWrittenWhereRowsWereDroppedIsComputed() {
        try (final Db db = new Db(root)) {
            db.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY HOUR");
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1), ('2026-11-10T02:00:00Z', 'a', 2),"
                    + " ('2026-11-11T01:00:00Z', 'a', 4)");
            final String daily = "SELECT ts, k, sum(v) AS total FROM t SAMPLE BY 1d";
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("CREATE MATERIALIZED VIEW d PARTITION BY DAY AS " + daily);
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("REFRESH MATERIALIZED VIEW d");
            final List<String> before = db.stored("d");
            db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10T01'");
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("REFRESH MATERIALIZED VIEW d");
            assertThat(db.stored("w")).isNotEqualTo(db.query(HOURLY));
            assertThat(db.stored("d")).isEqualTo(before).isNotEqualTo(db.query(daily));
            db.run("INSERT INTO t VALUES ('2026-11-10T01:30:00Z', 'a', 1000)");
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("REFRESH MATERIALIZED VIEW d");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY)).hasSize(3);
            assertThat(db.stored("d")).isEqualTo(db.query(daily)).hasSize(2);
        }
    }

    /// A changed policy keeps the stored rows and what is to be computed, and is there after a reopen.
    @Test
    void aChangedPolicyIsKept() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON READ PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("ALTER MATERIALIZED VIEW w SET REFRESH EVERY 5m");
            assertThat(db.status("w").def().view().refresh().micros()).isEqualTo(TimeUnit.MINUTES.toMicros(5L));
            assertThat(db.dirty("w")).isEqualTo(TimeSpans.NONE);
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").def().view().refresh().micros()).isEqualTo(TimeUnit.MINUTES.toMicros(5L));
            assertThat(db.dirty("w")).isEqualTo(TimeSpans.NONE);
        }
    }

    /// `FULL` alone repairs a view whose stored state cannot be read: what its base still has is computed, the stored
    /// rows with no base rows left are kept, and the state it writes is read at the next open.
    @Test
    void fullRepairsAViewWhoseStateCannotBeRead() throws IOException {
        final List<String> gone;
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            final List<String> before = db.stored("w");
            db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10'");
            final List<String> left = db.query(HOURLY);
            gone = before.stream().filter(row -> !left.contains(row)).toList();
            assertThat(gone).isNotEmpty();
        }
        try (final Stream<Path> files = Files.walk(root)) {
            final Path state = files.filter(file -> file.endsWith(ViewFiles.VIEW)).findFirst().orElseThrow();
            Files.writeString(state, "format=9\n");
        }
        final List<String> repaired;
        try (final Db db = new Db(root)) {
            db.run("INSERT INTO t VALUES ('2026-11-11T07:30:00Z', 'a', 1000)");
            assertThatThrownBy(() -> db.run("REFRESH MATERIALIZED VIEW w")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("w");
            assertThat(db.status("w").invalidityOrNull()).isEqualTo(Views.Invalidity.STATE_UNREADABLE);
            db.run("REFRESH MATERIALIZED VIEW w FULL");
            repaired = Stream.concat(gone.stream(), db.query(HOURLY).stream()).sorted().toList();
            assertThat(db.stored("w")).isEqualTo(repaired);
            assertThat(db.status("w").invalidityOrNull()).isNull();
        }
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").state()).isEqualTo("valid");
            assertThat(db.dirty("w")).isEqualTo(TimeSpans.NONE);
            db.run("REFRESH MATERIALIZED VIEW w FULL");
            assertThat(db.stored("w")).isEqualTo(repaired);
        }
    }

    /// A state one open cannot read, and a later one can, lacks what was committed in between: the view does not
    /// answer the rows it stored before as if nothing had changed, and `FULL` alone makes it whole, for good.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStateReadAgainMissesNoCommit(final boolean unread) throws IOException {
        fillAndClose();
        final Path state = stateFile();
        final String text = Files.readString(state);
        if (unread) {
            Files.writeString(state, "format=9\n");
        }
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").invalidityOrNull())
                    .isEqualTo(unread ? Views.Invalidity.STATE_UNREADABLE : null);
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
        }
        if (unread) {
            assertThat(Files.readString(state)).isEqualTo("format=9\n");
            Files.writeString(state, text);
        }
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").invalidityOrNull())
                    .isEqualTo(unread ? Views.Invalidity.STATE_UNREADABLE : null);
            db.run("REFRESH MATERIALIZED VIEW w" + (unread ? " FULL" : ""));
            assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
        }
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").state()).isEqualTo(Views.VALID);
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A state one open cannot read is whole for a later one when nothing was committed in between.
    @Test
    void aStateReadAgainWithNoCommitBetweenIsValid() throws IOException {
        fillAndClose();
        final Path state = stateFile();
        final String text = Files.readString(state);
        Files.writeString(state, "format=9\n");
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").invalidityOrNull()).isEqualTo(Views.Invalidity.STATE_UNREADABLE);
        }
        assertThat(Files.readString(state)).isEqualTo("format=9\n");
        Files.writeString(state, text);
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").state()).isEqualTo(Views.VALID);
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// Whatever changes the rows of a view, or the rows or columns of its table, while the view's state cannot be read
    /// is known to every later open, though the file can be read again and the query planned: the view is invalid, not
    /// one that answers the rows of before as if they were whole.
    @ParameterizedTest
    @MethodSource("changesOfAnUnreadState")
    void aChangeOfAnUnreadStateIsKnownToLaterOpens(final List<String> changes, final String fault) throws IOException {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("ALTER TABLE t ADD COLUMN u LONG");
            db.run("INSERT INTO t VALUES ('2026-11-08T01:00:00Z', 'a', 5, 1)");
            if (changes.getFirst().contains("ATTACH PARTITION LIST '2026-11-08'")) {
                db.run("ALTER TABLE t DETACH PARTITION LIST '2026-11-08'");
            }
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
        }
        final Path state = stateFile();
        final String text = Files.readString(state);
        final String spoilt = switch (fault) {
            case "later" -> LATER;
            case "cut" -> text.replace("end=\n", "");
            default -> "";
        };
        assertThat(spoilt).isNotEqualTo(text);
        Files.writeString(state, spoilt);
        try (final Db db = new Db(root)) {
            ViewRunner.revalidateAll(db.store);
            assertThat(db.status("w").invalidityOrNull()).isEqualTo(Views.Invalidity.STATE_UNREADABLE);
            changes.forEach(db::run);
        }
        assertThat(Files.readString(state)).as("the file is left as it was").isEqualTo(spoilt);
        // one more open that cannot read it, then two that could
        for (final String now : List.of(spoilt, text, text)) {
            Files.writeString(state, now);
            try (final Db db = new Db(root)) {
                ViewRunner.revalidateAll(db.store);
                assertThat(db.status("w").invalidityOrNull()).isEqualTo(Views.Invalidity.STATE_UNREADABLE);
            }
        }
    }

    /// A column change of a table is known to the open after a crash too: the view's folder says so before the table's
    /// names the new columns.
    @ParameterizedTest
    @ValueSource(strings = {"ALTER TABLE t DROP COLUMN v", "ALTER TABLE t RENAME COLUMN v TO x"})
    void aColumnChangeOfAnUnreadStateIsKnownAfterACrash(final String change) throws IOException {
        fillAndClose();
        final Path state = stateFile();
        final String text = Files.readString(state);
        Files.writeString(state, LATER);
        final List<Boolean> told = new ArrayList<>();
        try (final Db db = new Db(root)) {
            StoreFiles.recorder = new SilentRecorder() {

                @Override
                public void moved(final Path from, final Path to) {
                    if (to.equals(root.resolve("t").resolve(TableFiles.META))
                            || to.equals(root.resolve("t").resolve(TableFiles.TXN))) {
                        told.add(Files.exists(state.resolveSibling(MISSED)));
                    }
                }
            };
            try {
                db.run(change);
            } finally {
                StoreFiles.recorder = null;
            }
        }
        assertThat(told).as("the mark is there as the table takes its new columns").containsExactly(true, true);
        Files.writeString(state, text);
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").invalidityOrNull()).isEqualTo(Views.Invalidity.STATE_UNREADABLE);
        }
    }

    /// A table that views read is not dropped, whether their state can be read or not. One lost from the disk and made
    /// again is another table: a view whose state could not be read then is invalid at every later open.
    @Test
    void aTableMadeAgainUnderAnUnreadStateIsKnownToLaterOpens() throws IOException {
        fillAndClose();
        final Path state = stateFile();
        final String text = Files.readString(state);
        Files.writeString(state, LATER);
        try (final Db db = new Db(root)) {
            assertThatThrownBy(() -> db.store.dropTable("t", TimeUnit.SECONDS.toMillis(10L)))
                    .isInstanceOf(CdbException.class).hasMessageContaining("views=w");
        }
        try (final Stream<Path> files = Files.walk(root.resolve("t"))) {
            for (final Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
        try (final Db db = new Db(root)) {
            db.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        }
        Files.writeString(state, text);
        for (int open = 0; open < 2; open++) {
            try (final Db db = new Db(root)) {
                ViewRunner.revalidateAll(db.store);
                assertThat(db.status("w").invalidityOrNull()).isEqualTo(Views.Invalidity.STATE_UNREADABLE);
            }
        }
    }

    /// A folder that does not take the mark of a change its unread state lacks: the change is refused, or the next
    /// open computes it from the log.
    @ParameterizedTest
    @ValueSource(strings = {
            "INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)",
            "TRUNCATE TABLE t",
            "UPDATE t SET v = 100 WHERE k = 'a'",
            "DELETE FROM t WHERE k = 'a'",
            "ALTER TABLE t DROP COLUMN v",
            "ALTER TABLE t DROP PARTITION LIST '2026-11-10'",
            "ALTER TABLE w DROP PARTITION LIST '2026-11-10'"
    })
    void aChangeThatCannotBeMarkedIsRefusedOrComputed(final String change) throws IOException {
        fillAndClose();
        final Path state = stateFile();
        final String text = Files.readString(state);
        final List<String> before;
        Files.writeString(state, LATER);
        final Path missed = state.resolveSibling(MISSED);
        boolean refused = false;
        try (final Db db = new Db(root)) {
            before = db.query("SELECT * FROM t");
            occupy(missed);
            try {
                db.run(change);
            } catch (final CdbException _) {
                refused = true;
            }
        }
        free(missed);
        Files.writeString(state, text);
        try (final Db db = new Db(root)) {
            ViewRunner.revalidateAll(db.store);
            if (refused) {
                assertThat(db.query("SELECT * FROM t")).isEqualTo(before);
            }
            if (db.status("w").invalidityOrNull() == null) {
                assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
            }
        }
    }

    /// A repair that cannot take back the mark of missed changes, once the new state is written, says so, and a power
    /// cut then leaves the view to be repaired again. The next repair takes it back.
    @Test
    void aRepairThatCannotTakeBackTheMarkIsRunAgain(@TempDir final Path cut) throws IOException {
        fillAndClose();
        final Path state = stateFile();
        final Path missed = state.resolveSibling(MISSED);
        Files.writeString(state, LATER);
        try (final Db db = new Db(root)) {
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
        }
        assertThat(missed).isEmptyFile();
        try (final Db db = new Db(root)) {
            Files.delete(missed);
            occupy(missed);
            assertThatThrownBy(() -> db.run("REFRESH MATERIALIZED VIEW w FULL")).isInstanceOf(CdbException.class)
                    .hasStackTraceContaining(MISSED);
            assertThat(Files.readString(state)).as("the state is written first").isNotEqualTo(LATER);
            free(missed);
            Files.createFile(missed);
            try (final Stream<Path> files = Files.walk(root)) {
                for (final Path file : files.filter(f -> !f.equals(root) && !f.endsWith("_lock")).toList()) {
                    Files.copy(file, cut.resolve(root.relativize(file)));
                }
            }
            db.run("REFRESH MATERIALIZED VIEW w FULL");
            assertThat(missed).doesNotExist();
            assertThat(db.status("w").state()).isEqualTo(Views.VALID);
        }
        try (final Db db = new Db(cut)) {
            assertThat(db.status("w").invalidityOrNull()).isEqualTo(Views.Invalidity.STATE_UNREADABLE);
        }
        try (final Db db = new Db(root)) {
            assertThat(db.status("w").state()).isEqualTo(Views.VALID);
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A late row of a day whose partition is gone, answered before a `FULL` that repairs the view, is in the view
    /// after it, whatever lag the statement reads with.
    @ParameterizedTest
    @ValueSource(longs = {0L, 3_600_000L})
    void aRepairSeesARowAnsweredBefore(final long lagMillis) throws IOException {
        fillAndClose();
        try (final Db db = new Db(root)) {
            db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10'");
        }
        Files.writeString(stateFile(), "cut");
        try (final Db db = new Db(root)) {
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
            ScopedValue.where(Store.READ_MAX_LAG_MILLIS, lagMillis).run(() -> db.run(
                    "REFRESH MATERIALIZED VIEW w FULL"));
            assertThat(db.query("SELECT * FROM t")).anyMatch(row -> row.endsWith("|1000"));
            assertThat(db.query("SELECT * FROM w")).anyMatch(row -> row.contains("|1000|"));
        }
    }

    /// A read that takes rows of a while ago answers a dropped day as it was before a late row reached it, or with
    /// that row: not without the day.
    @ParameterizedTest
    @ValueSource(longs = {0L, 3_600_000L})
    void aReadOfAWhileAgoKeepsADroppedDay(final long lagMillis) {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10'");
            final int before = db.query("SELECT * FROM w WHERE ts < '2026-11-11'").size();
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
            final int read = ScopedValue.where(Store.READ_MAX_LAG_MILLIS, lagMillis).call(() -> db.query(
                    "SELECT * FROM w WHERE ts < '2026-11-11'").size());
            assertThat(before).isGreaterThan(1);
            assertThat(read).isIn(before, 1);
        }
    }

    /// A failure as the newest day is stored leaves the older days to be stored all the same, is told once, and keeps
    /// its own day to be computed.
    @Test
    void aDayThatCannotBeStoredHoldsBackNoOlder() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final AtomicInteger plans = new AtomicInteger();
            final Runnable failFirst = () -> {
                if (plans.incrementAndGet() == 1) {
                    throw new CdbException("cannot read partition", -1);
                }
            };
            assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_PLAN, failFirst).run(() -> db.run(
                    "REFRESH MATERIALIZED VIEW w"))).hasMessage("cannot read partition").hasNoSuppressedExceptions();
            assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
            assertThat(db.stored("w")).isEqualTo(db.query("SELECT ts, k, sum(v) AS total, count() AS n FROM t"
                    + " WHERE ts < '2026-11-11' SAMPLE BY 1h"));
            assertThat(db.dirty("w").intersect(span("2026-11-11T00:00:00Z", "2026-11-12T00:00:00Z")).isEmpty())
                    .isFalse();
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A day whose rows were dropped before it was stored can never be: it does not hold the view at `filling`, and a
    /// row that reaches it does until it is stored.
    @Test
    void aDayDroppedBeforeItWasStoredLeavesTheViewValid() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10'");
            assertThat(state(db)).isEqualTo("filling");
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY)).isNotEmpty();
            assertThat(state(db)).isEqualTo(Views.VALID);
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            assertThat(state(db)).isEqualTo(Views.VALID);
        }
    }

    /// The day of a detached partition of the view cannot be stored until the partition is back: the view is valid
    /// meanwhile, and has the day to fill once it is attached.
    @Test
    void aDetachedPartitionLeavesTheViewValid() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("ALTER TABLE w DETACH PARTITION LIST '2026-11-10'");
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(state(db)).isEqualTo(Views.VALID);
            db.run("ALTER TABLE w ATTACH PARTITION LIST '2026-11-10'");
            assertThat(state(db)).isEqualTo("filling");
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(state(db)).isEqualTo(Views.VALID);
        }
    }

    /// What the view's TTL drops as it is stored cannot be kept: a view that stored the rest is valid, and one whose
    /// TTL is lifted has the older days to fill.
    @Test
    void aTtlShorterThanItsRowsLeavesTheViewValid() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("INSERT INTO t VALUES ('2026-11-14T05:00:00Z', 'a', 1)");
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("ALTER TABLE w SET TTL 2 DAYS");
            assertThat(state(db)).isEqualTo("filling");
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).hasSize(1);
            assertThat(state(db)).isEqualTo(Views.VALID);
            db.run("ALTER TABLE w SET TTL 0 DAYS");
            assertThat(state(db)).isEqualTo("filling");
        }
    }

    /// A partition of the view dropped while its base rows exist is to be computed again, and is.
    @Test
    void aDroppedPartitionOfItsOwnIsComputedAgain() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("ALTER TABLE w DROP PARTITION LIST '2026-11-10'");
            assertThat(db.stored("w")).hasSizeLessThan(db.query(HOURLY).size());
            assertThat(db.dirty("w")).isEqualTo(span("2026-11-10T00:00:00Z", "2026-11-11T00:00:00Z"));
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// What the view's own TTL drops, from an earlier commit or from the commit that stores it, is to be computed
    /// again while its base rows exist; a refresh in the background leaves it alone.
    @Test
    void whatItsOwnTtlDropsStaysToBeComputed() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("INSERT INTO t VALUES ('2026-11-14T05:00:00Z', 'a', 1)");
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("ALTER TABLE w SET TTL 2 DAYS");
            final TimeSpans old = span("2026-11-10T00:00:00Z", "2026-11-11T00:00:00Z");
            for (int i = 0; i < 2; i++) {
                db.run("REFRESH MATERIALIZED VIEW w");
                assertThat(db.stored("w")).hasSize(1);
                assertThat(db.dirty("w").intersect(old)).isEqualTo(old);
            }
            assertThat(db.refresh("w", old, true)).isZero();
            assertThat(db.dirty("w").intersect(old)).isEqualTo(old);
            db.run("INSERT INTO t VALUES ('2026-11-20T05:00:00Z', 'a', 1)");
            db.run("REFRESH MATERIALIZED VIEW w RANGE '2026-11-20T00:00:00Z' TO '2026-11-21T00:00:00Z'");
            final TimeSpans expired = span("2026-11-14T00:00:00Z", "2026-11-15T00:00:00Z");
            assertThat(db.stored("w")).hasSize(1);
            assertThat(db.dirty("w").intersect(expired)).isEqualTo(expired);
        }
    }

    /// The time of a detached partition of the view stays to be computed until the partition is back or gone; attached
    /// again it is computed, as its base rows can have changed meanwhile.
    @Test
    void aDetachedPartitionOfItsOwnComesBack() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            final TimeSpans day = span("2026-11-10T00:00:00Z", "2026-11-11T00:00:00Z");
            db.run("ALTER TABLE w DETACH PARTITION LIST '2026-11-10'");
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.dirty("w").intersect(day)).isEqualTo(day);
            db.run("ALTER TABLE w ATTACH PARTITION LIST '2026-11-10'");
            assertThat(db.dirty("w").intersect(day)).isEqualTo(day);
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            assertThat(db.dirty("w")).isEqualTo(TimeSpans.NONE);
        }
    }

    /// Only a partition the view's own table detached is attached to it: another is refused, one it has included, and
    /// changes nothing.
    @Test
    void attachesNoOtherPartition() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            final List<String> before = db.stored("w");
            for (final String day : List.of("2026-11-09", "2026-11-10")) {
                assertThatThrownBy(() -> db.run("ALTER TABLE w ATTACH PARTITION LIST '" + day + '\''))
                        .isInstanceOf(CdbException.class)
                        .hasMessageStartingWith("refuse to attach a partition the materialized view did not detach"
                                + " [view=w, partition=" + day);
            }
            assertThat(db.stored("w")).isEqualTo(before);
        }
    }

    /// Rows committed while a refresh reads are not lost: what they change is still to be computed after it.
    @Test
    void aCommitDuringARefreshStaysToBeComputed() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final Plan.ViewScan scan = db.scan("w");
            final Plan.Insert insert = new Plan.Insert("w", scan.stored().columns(), null, List.of(scan.query()));
            ScopedValue.where(Store.VIEW_WRITE, "w").run(() -> InsertRunner.run(insert, db.store, Db.NOW_MICROS,
                    Db.context(null), true, UpdateRunner.WAIT_MILLIS, new InsertRunner.Steps() {

                        @Override
                        public void read() {
                            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 7)");
                        }

                        @Override
                        public void stored() {
                        }

                        @Override
                        public void taken() {
                        }
                    }));
            assertThat(db.dirty("w").intersect(span("2026-11-10T01:00:00Z", "2026-11-10T02:00:00Z")).isEmpty())
                    .isFalse();
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A cancelled refresh stores nothing more, and what it did not store stays to be computed.
    @Test
    void aCancelledRefreshStaysToBeComputed() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final CdbCancel cancel = new CdbCancel();
            cancel.cancel();
            assertThatThrownBy(() -> ViewRunner.refresh("w", TimeSpans.ALL, db.store, Db.NOW_MICROS,
                    Db.context(cancel))).isInstanceOfSatisfying(CdbException.class,
                            e -> assertThat(e.isCancellation()).isTrue());
            assertThat(db.stored("w")).isEmpty();
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// What a refresh stores is marked until its rows are written: one whose files cannot be made leaves all of it to
    /// the next.
    @Test
    void aRefreshThatCannotWriteStaysToBeComputed() {
        final TimeSpans held = span("2026-11-10T00:00:00Z", "2026-11-11T21:00:00Z");
        final AtomicReference<TimeSpans> dirtyAsWritten = new AtomicReference<>(TimeSpans.NONE);
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            StoreFiles.recorder = new SilentRecorder() {

                @Override
                public void created(final Path path) {
                    if (path.startsWith(root.resolve("w"))) {
                        dirtyAsWritten.compareAndSet(TimeSpans.NONE, db.dirty("w"));
                        throw new IllegalStateException("injected");
                    }
                }
            };
            try {
                assertThatThrownBy(() -> db.run("REFRESH MATERIALIZED VIEW w")).hasStackTraceContaining("injected");
            } finally {
                StoreFiles.recorder = null;
            }
            assertThat(dirtyAsWritten.get().intersect(held)).isEqualTo(held);
            assertThat(db.dirty("w").intersect(held)).isEqualTo(held);
            assertThat(db.stored("w")).isEmpty();
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// What the store knows of a refreshed view is there after the store is opened again, and only what changed since
    /// is computed.
    @Test
    void theStateOutlivesTheStore() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10'");
        }
        try (final Db db = new Db(root)) {
            final List<String> before = db.stored("w");
            assertThat(db.run("REFRESH MATERIALIZED VIEW w")).isZero();
            db.run("REFRESH MATERIALIZED VIEW w FULL");
            assertThat(db.stored("w")).isEqualTo(before).hasSizeGreaterThan(db.query(HOURLY).size());
        }
    }

    /// A view that is not there is refused by name, but for a drop that says so; one dropped is gone.
    @Test
    void refusesAViewThatIsNotThere() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            assertThat(db.run("CREATE MATERIALIZED VIEW IF NOT EXISTS w PARTITION BY DAY AS " + HOURLY)).isZero();
            db.run("DROP MATERIALIZED VIEW w");
            assertThat(db.store.def("w")).isNull();
            assertThat(ViewRunner.drop(new Plan.DropView("w", true, 0), db.store)).isZero();
            assertThatThrownBy(() -> ViewRunner.drop(new Plan.DropView("w", false, 0), db.store))
                    .hasMessage("cannot find materialized view [view=w]");
            for (final String name : List.of("w", "t")) {
                assertThatThrownBy(() -> db.refresh(name, TimeSpans.ALL, false))
                        .hasMessage("cannot find materialized view [view=" + name + ']');
            }
        }
    }

    /// The buckets from `from` to `to`, whose own is not among them.
    static TimeSpans span(final String from, final String to) {
        return TimeSpans.of(micros(from), micros(to) - 1L);
    }

    static long micros(final String instant) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, Instant.parse(instant));
    }

    // what each kind of statement does to a view's table, or to the view's own, under each way its state is not read
    private static List<Arguments> changesOfAnUnreadState() {
        final List<List<String>> changes = List.of(
                List.of("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000, 1)"),
                List.of("UPDATE t SET v = 100 WHERE k = 'a'"),
                List.of("DELETE FROM t WHERE k = 'a'"),
                List.of("TRUNCATE TABLE t"),
                List.of("ALTER TABLE t DROP COLUMN v", "ALTER TABLE t ADD COLUMN v LONG"),
                List.of("ALTER TABLE t DROP COLUMN v"),
                List.of("ALTER TABLE t ADD COLUMN y LONG"),
                List.of("ALTER TABLE t RENAME COLUMN v TO x", "ALTER TABLE t RENAME COLUMN u TO v"),
                List.of("ALTER TABLE t RENAME COLUMN k TO x", "ALTER TABLE t ADD COLUMN k SYMBOL"),
                List.of("ALTER TABLE t RENAME COLUMN v TO x", "ALTER TABLE t RENAME COLUMN x TO v"),
                List.of("ALTER TABLE t DROP PARTITION LIST '2026-11-10'"),
                List.of("ALTER TABLE t DETACH PARTITION LIST '2026-11-10'"),
                List.of("ALTER TABLE t DETACH PARTITION LIST '2026-11-10'",
                        "ALTER TABLE t ATTACH PARTITION LIST '2026-11-10'"),
                List.of("ALTER TABLE t ATTACH PARTITION LIST '2026-11-08'"),
                List.of("ALTER TABLE t SET TTL 1 DAYS", "INSERT INTO t VALUES ('2026-11-14T01:00:00Z', 'a', 1, 1)"),
                List.of("ALTER TABLE w DROP PARTITION LIST '2026-11-10'"),
                List.of("ALTER TABLE w DETACH PARTITION LIST '2026-11-10'"));
        return changes.stream().flatMap(change -> Stream.of("later", "cut", "empty")
                .map(fault -> Arguments.of(change, fault))).toList();
    }

    // makes a file that cannot be written, read or deleted where file is to be: a folder that is not empty
    private static void occupy(final Path file) throws IOException {
        Files.createDirectory(file);
        Files.createFile(file.resolve("x"));
    }

    private static void free(final Path file) throws IOException {
        Files.delete(file.resolve("x"));
        Files.delete(file);
    }

    // a store with t and its view w, all of it stored
    private void fillAndClose() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
        }
    }

    // what the listing answers for the one view
    private static String state(final Db db) {
        return db.query("SELECT state FROM materialized_views()").getFirst();
    }

    // the file of the one view's state
    private Path stateFile() throws IOException {
        try (final Stream<Path> files = Files.walk(root)) {
            return files.filter(file -> file.endsWith(ViewFiles.VIEW)).findFirst().orElseThrow();
        }
    }

    /// A store whose statements run as the database runs them, those of views by [ViewRunner] itself, with no thread
    /// that refreshes.
    static final class Db implements AutoCloseable {

        static final long NOW_MICROS = micros("2026-12-01T00:00:00Z");

        final Store store;

        Db(final Path root) {
            store = Store.open(root, CdbOptions.DEFAULT);
        }

        @Override
        public void close() {
            store.close();
        }

        /// A context of the shared threads, `cancel` null for a statement that cannot be cancelled.
        static QueryContext context(final CdbCancel cancel) {
            return new QueryContext(cancel, QueryPool.shared());
        }

        /// The table `t` of the views: two days of rows of two keys, eleven minutes apart.
        void createBase() {
            run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            run("INSERT INTO t SELECT timestamp_sequence('2026-11-10', " + TimeUnit.MINUTES.toMicros(11L)
                    + "), CASE WHEN x % 3 = 0 THEN 'b' ELSE 'a' END, x % 7 FROM long_sequence(250)");
        }

        TimeSpans dirty(final String view) {
            return ViewSpans.dirty(store.def(view).view(), store.views().dirty(view));
        }

        String frozenNote(final String sql) {
            return ViewRunner.frozenNote((Plan.DropPartitions) plan(sql), store);
        }

        Plan plan(final String sql) {
            return Planner.plan(Parser.parse(sql), store.plannedDefs(), NOW_MICROS);
        }

        /// The rows of `sql`, sorted.
        List<String> query(final String sql) {
            return drain(plan(sql));
        }

        long refresh(final String view, final TimeSpans output, final boolean inBackground) {
            return ViewRunner.refresh(view, output, store, NOW_MICROS, context(null), inBackground);
        }

        long run(final String sql) {
            return switch (plan(sql)) {
                case final Plan.CreateView p -> ViewRunner.create(p, store);
                case final Plan.DropView p -> ViewRunner.drop(p, store);
                case final Plan.SetRefresh p -> ViewRunner.setRefresh(p, store);
                case final Plan.RefreshView p -> ViewRunner.refresh(p, store, NOW_MICROS, context(null));
                case final Plan.Change p -> Executor.execute(p, store, NOW_MICROS, context(null));
                default -> throw new AssertionError("a query, not a change: " + sql);
            };
        }

        Plan.ViewScan scan(final String view) {
            return ViewPlanner.scan(store.def(view), store::def, NOW_MICROS);
        }

        Views.Status status(final String view) {
            return store.views().statuses().stream().filter(s -> s.def().name().equals(view)).findFirst().orElseThrow();
        }

        /// The rows the table of `view` holds, sorted.
        List<String> stored(final String view) {
            // an invalid view's plan is the scan of its rows itself
            return drain(plan("SELECT * FROM " + view) instanceof final Plan.ViewScan scan ? scan.stored()
                    : plan("SELECT * FROM " + view));
        }

        private List<String> drain(final Plan plan) {
            final ParallelRows.Answer rows = ParallelRows.drain(Executor.open(plan, store, NOW_MICROS, context(null)));
            return IntStream.range(0, rows.rows()).mapToObj(r -> IntStream.range(0, rows.fields().size())
                    .mapToObj(c -> rows.bits()[c] == null ? rows.texts()[c][r] : String.valueOf(rows.bits()[c][r]))
                    .collect(Collectors.joining("|"))).sorted().toList();
        }
    }
}
