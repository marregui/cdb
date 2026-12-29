package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.store.files.StoreFiles;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.ViewBackupTest.state;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY1;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.QUERY;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.store;
import static org.assertj.core.api.Assertions.assertThat;

/// A view whose base changes its columns reads as its query, or says it is invalid: whatever its state was, whoever
/// changes the columns, however the statement ends and wherever the power goes.
class ViewColumnPowerCutTest {

    private static final long DAY_MICROS = 86_400_000_000L;
    // the full run: every statement and end with a view filled in each way, every operation of a statement, and eight
    // rounds of two clients with 200 views; the default run takes one way each, every twelfth operation, and two rounds
    // with 10 views, so the suite runs the full one only when asked (CDB_POWERCUT_FULL=true)
    private static final boolean FULL = Boolean.getBoolean("cdb.powercut.full");
    private static final int ROUNDS = FULL ? 8 : 2;
    private static final String SPOILT = "format=99\n";
    // it plans whatever columns b has, and counts by all of them
    private static final String STAR = "SELECT ts, count() AS n FROM (SELECT DISTINCT * FROM b) SAMPLE BY 1d";
    // a hang shows as a failure before the suite's own limit; what is waited for takes a second or two
    private static final long STOP_SECONDS = 60L;
    private static final int STRIDE = FULL ? 1 : 12;
    private static final int VIEWS = FULL ? 200 : 10;

    /// Every statement on the columns, in every way it can end, for a view that is stored whole, was never stored, has
    /// a part to compute, and is refreshed as the statement is about to hold.
    @ParameterizedTest
    @MethodSource("ends")
    void everyStatementHoweverItEnds(final Statement statement, final End end, @TempDir final Path dir)
            throws Exception {
        final List<String> wrong = new ArrayList<>();
        final ExecutorService pool = pool();
        try {
            for (final Filled filled : ways(statement, end)) {
                final Path root = dir.resolve(filled.name());
                final DiskModel model = new DiskModel(root);
                StoreFiles.recorder = model;
                try (final Cdb cdb = Cdb.open(root)) {
                    create(cdb, filled);
                    if (statement.beforeOrNull != null) {
                        cdb.run(statement.beforeOrNull);
                        if (filled != Filled.NEVER) {
                            refresh(cdb);
                        }
                    }
                    if (filled == Filled.PARTLY) {
                        cdb.run("INSERT INTO b (ts, v, u) VALUES ('2026-11-02T01:00:00Z', 9, 90)");
                    }
                    end(cdb, model, root, statement, end, filled == Filled.REFRESHED_NOW ? pool : null);
                    check(cdb, statement, end, filled + " right after", wrong);
                    model.failForce(_ -> false);
                    model.failFolderForce(_ -> false);
                    check(cdb, statement, end, filled + " with the disk back", wrong);
                } finally {
                    StoreFiles.recorder = null;
                }
                try (final Cdb cdb = Cdb.open(root)) {
                    check(cdb, statement, end, filled + " opened again", wrong);
                    refresh(cdb);
                    check(cdb, statement, end, filled + " opened again and refreshed", wrong);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(wrong).isEmpty();
    }

    /// One client drops the column and another adds one under its name at once: no view keeps the dropped one's totals,
    /// and none stays invalid, as each can be computed again.
    @Test
    void aDropAndAnAddOfTwoClients(@TempDir final Path dir) throws Exception {
        final ExecutorService pool = pool();
        final List<String> wrong = new ArrayList<>();
        try (final Cdb cdb = Cdb.open(dir.resolve("store"))) {
            createTable(cdb);
            for (int i = 0; i < VIEWS; i++) {
                cdb.run("CREATE MATERIALIZED VIEW mv" + i + " REFRESH ON READ PARTITION BY DAY AS " + QUERY);
            }
            for (int round = 0; round < ROUNDS && wrong.isEmpty(); round++) {
                cdb.run("INSERT INTO b (ts, v) VALUES ('2026-11-01T01:00:00Z', " + (round + 5) + ")");
                for (int i = 0; i < VIEWS; i++) {
                    cdb.run("REFRESH MATERIALIZED VIEW mv" + i);
                }
                dropAndAdd(cdb, pool);
                final String truth = rowsOrFailure(cdb, QUERY);
                for (final Views.Status status : store(cdb).views().statuses()) {
                    final String read = rowsOrFailure(cdb, "SELECT * FROM " + status.def().name());
                    if (status.invalidityOrNull() != null || !read.equals(truth)) {
                        wrong.add("round=" + round + ' ' + status.def().name() + ' ' + status.state() + " view=" + read
                                + " query=" + truth);
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(wrong).isEmpty();
    }

    /// The state cannot be read while the base changes, the power goes at a disk operation, and then the state can be
    /// read again.
    @ParameterizedTest
    @EnumSource(Change.class)
    void everyCutWithAStateThatCannotBeRead(final Change change, @TempDir final Path dir) throws IOException {
        final Path root = dir.resolve("store");
        final Path file = root.resolve("mv").resolve("_view");
        final DiskModel model = new DiskModel(root);
        final String kept;
        final int from;
        StoreFiles.recorder = model;
        try {
            try (final Cdb cdb = Cdb.open(root)) {
                createTable(cdb);
                cdb.run("CREATE MATERIALIZED VIEW mv REFRESH ON READ PARTITION BY DAY AS " + QUERY);
                cdb.run("REFRESH MATERIALIZED VIEW mv");
            }
            kept = Files.readString(file);
            StoreFiles.replaceText(file, SPOILT);
            try (final Cdb cdb = Cdb.open(root)) {
                from = model.operations();
                for (final String sql : change.statements) {
                    cdb.run(sql);
                }
            }
        } finally {
            StoreFiles.recorder = null;
        }
        final List<String> wrong = new ArrayList<>();
        // from the last one back, which every run takes
        for (int k = model.operations(); k >= from; k -= STRIDE) {
            for (final boolean strict : new boolean[] {true, false}) {
                final SortedMap<String, byte[]> image = new TreeMap<>(strict ? model.at(k).strictImage()
                        : model.at(k).adversarialImage(k * 31L));
                if (Arrays.equals(image.get("mv/_view"), SPOILT.getBytes(StandardCharsets.UTF_8))) {
                    image.put("mv/_view", kept.getBytes(StandardCharsets.UTF_8));
                }
                final Path at = dir.resolve("image-" + k + '-' + strict);
                DiskModel.write(at, image);
                try (final Cdb cdb = Cdb.open(at)) {
                    compareKept(cdb, "k=" + k + " strict=" + strict + " after " + model.describe(k - 1), wrong);
                }
            }
        }
        assertThat(wrong).isEmpty();
    }

    // no error of the statement is one of the test: what is shown after it is what the test looks at
    private static void attempt(final Cdb cdb, final String sql) {
        try {
            cdb.run(sql);
        } catch (final CdbException _) {
            // refused, or in doubt
        } catch (final OutOfMemoryError e) {
            assertThat(e).hasMessage("injected");
        }
    }

    // each view reads as its query does, or is invalid when its query does not run
    private static void check(final Cdb cdb, final Statement statement, final End end, final String at,
            final List<String> wrong) {
        for (final Views.Status status : store(cdb).views().statuses()) {
            final String view = status.def().name();
            final String truth = rowsOrFailure(cdb, view.equals("mv") ? QUERY : STAR);
            final String read = rowsOrFailure(cdb, "SELECT * FROM " + view);
            final boolean runs = truth.startsWith("[");
            final boolean invalid = status.invalidityOrNull() != null;
            if (invalid && status.reason() == null || invalid == runs || runs && !read.equals(truth)) {
                wrong.add(at + ' ' + view + ' ' + status.state() + " reason=" + status.reason() + " view=" + read
                        + " query=" + truth);
            }
            if (end == End.DONE && runs == (view.equals("mv") && statement.takesV)) {
                wrong.add(at + ' ' + view + " the statement did not do its work, query=" + truth);
            }
        }
    }

    // as check, but for a day whose rows are gone, which keeps what was stored
    private static void compareKept(final Cdb cdb, final String at, final List<String> wrong) {
        final Views.Status status = store(cdb).views().statuses().getFirst();
        if (status.invalidityOrNull() != null) {
            return;
        }
        final Map<Long, String> truth;
        try {
            truth = days(cdb.run(QUERY));
        } catch (final CdbException e) {
            wrong.add(at + " view is " + status.state() + ", its query " + e.getMessage());
            return;
        }
        final Map<Long, String> read = days(cdb.run("SELECT * FROM mv"));
        final Map<Long, String> kept = new TreeMap<>(read);
        kept.keySet().removeAll(truth.keySet());
        read.keySet().removeAll(kept.keySet());
        // the first day has 1, the next one 2 and so on
        final boolean stored = kept.entrySet().stream()
                .allMatch(day -> day.getValue().equals(Long.toString(1L + (day.getKey() - DAY1) / DAY_MICROS)));
        if (!read.equals(truth) || !stored) {
            wrong.add(at + " view=" + read + " query=" + truth + " kept=" + kept);
        }
    }

    // b, whose two rows of the first day are one without v, a view that totals v and one that counts what differs
    private static void create(final Cdb cdb, final Filled filled) {
        createTable(cdb);
        cdb.run("INSERT INTO b (ts, v, u) VALUES ('2026-11-01T01:00:00Z', 5, 10)");
        cdb.run("CREATE MATERIALIZED VIEW mv REFRESH ON READ PARTITION BY DAY AS " + QUERY);
        cdb.run("CREATE MATERIALIZED VIEW star REFRESH ON READ FULL REFRESH PARTITION BY DAY AS " + STAR);
        if (filled != Filled.NEVER) {
            refresh(cdb);
        }
    }

    private static void createTable(final Cdb cdb) {
        cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG, u LONG, doc JSON) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO b (ts, v, u) VALUES ('2026-11-01T01:00:00Z', 1, 10), ('2026-11-02T01:00:00Z', 2, 20), "
                + "('2026-11-03T01:00:00Z', 3, 30), ('2026-11-04T01:00:00Z', 4, 40)");
    }

    private static Map<Long, String> days(final CdbResult result) {
        final Map<Long, String> days = new TreeMap<>();
        for (int r = 0; r < result.rowCount(); r++) {
            days.put(result.getLong(r, 0), result.isNull(r, 1) ? "null" : Long.toString(result.getLong(r, 1)));
        }
        return days;
    }

    // the add comes as soon as the drop lets it
    private static void dropAndAdd(final Cdb cdb, final ExecutorService pool) throws Exception {
        final Future<?> dropped = pool.submit(() -> cdb.run("ALTER TABLE b DROP COLUMN v"));
        final long startNanos = System.nanoTime();
        boolean added = false;
        while (!added && System.nanoTime() - startNanos < TimeUnit.SECONDS.toNanos(STOP_SECONDS)) {
            try {
                cdb.run("ALTER TABLE b ADD COLUMN v LONG");
                added = true;
            } catch (final CdbException _) {
                Thread.onSpinWait();
            }
        }
        dropped.get(STOP_SECONDS, TimeUnit.SECONDS);
        assertThat(added).isTrue();
    }

    // runs the statement to its end; with a pool, a refresh of the views begins between its marks and its hold
    private static void end(final Cdb cdb, final DiskModel model, final Path root, final Statement statement,
            final End end, final ExecutorService poolOrNull)
            throws InterruptedException, ExecutionException, TimeoutException {
        final Store store = store(cdb);
        final TableState base = state(store, "b");
        final Thread client = Thread.currentThread();
        final AtomicReference<Future<?>> refreshed = new AtomicReference<>();
        store.beforeTxnReplace = () -> {
            if (Thread.currentThread() != client) {
                return;
            }
            if (poolOrNull != null && refreshed.get() == null) {
                refreshed.set(poolOrNull.submit(() -> refresh(cdb)));
                assertEventually(() -> refreshed.get().isDone() || base.applyLock.hasQueuedThreads(),
                        "the views are refreshed, or wait for the statement");
            }
            if (end == End.ERROR) {
                throw new OutOfMemoryError("injected");
            }
        };
        if (end == End.REFUSED) {
            model.failForce(ViewFailedWriteTest::isState);
        }
        model.afterMove(moved -> {
            if (moved.equals(root.resolve("b").resolve("_txn"))) {
                if (end == End.IN_DOUBT) {
                    model.failFolderForce(folder -> folder.equals(moved.getParent()));
                }
                if (end == End.ERROR_ONCE_HELD) {
                    throw new OutOfMemoryError("injected");
                }
            }
        });
        attempt(cdb, statement.sql);
        model.afterMove(_ -> {
        });
        store.beforeTxnReplace = () -> {
        };
        if (refreshed.get() != null) {
            refreshed.get().get(STOP_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static Stream<Arguments> ends() {
        return Arrays.stream(Statement.values())
                .flatMap(statement -> Arrays.stream(End.values()).map(end -> Arguments.of(statement, end)));
    }

    private static ExecutorService pool() {
        return Executors.newFixedThreadPool(1,
                Thread.ofPlatform().name("ViewColumnPowerCutTest-", 0L).factory());
    }

    private static void refresh(final Cdb cdb) {
        attempt(cdb, "REFRESH MATERIALIZED VIEW mv");
        attempt(cdb, "REFRESH MATERIALIZED VIEW star");
    }

    // the rows in brackets, or why there are none
    private static String rowsOrFailure(final Cdb cdb, final String sql) {
        try {
            return days(cdb.run(sql)).entrySet().toString();
        } catch (final CdbException e) {
            return e.getMessage();
        }
    }

    // all of them in the full run, else the next one with each end and each statement
    private static List<Filled> ways(final Statement statement, final End end) {
        final Filled[] all = Filled.values();
        return FULL ? List.of(all) : List.of(all[(statement.ordinal() + end.ordinal()) % all.length]);
    }

    private enum Change {
        INSERT("INSERT INTO b (ts, v) VALUES ('2026-11-01T02:00:00Z', 50)"),
        DROP_ADD("ALTER TABLE b DROP COLUMN v", "ALTER TABLE b ADD COLUMN v LONG"),
        RENAMES("ALTER TABLE b RENAME COLUMN v TO x", "ALTER TABLE b RENAME COLUMN u TO v"),
        SCHEMA("ALTER TABLE b ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"})",
                "ALTER TABLE b ALTER COLUMN doc DROP SCHEMA"),
        SCHEMA_STAGED("ALTER TABLE b ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"}) FOR NEW WRITES",
                "ALTER TABLE b ALTER COLUMN doc VALIDATE SCHEMA",
                "INSERT INTO b (ts, v) VALUES ('2026-11-03T02:00:00Z', 7)"),
        UPDATE("UPDATE b SET v = 9 WHERE ts < '2026-11-03'"),
        DETACH_ATTACH("ALTER TABLE b DETACH PARTITION LIST '2026-11-02'",
                "ALTER TABLE b ATTACH PARTITION LIST '2026-11-02'"),
        DROP_PARTITION("ALTER TABLE b DROP PARTITION LIST '2026-11-01'",
                "INSERT INTO b (ts, v) VALUES ('2026-11-02T02:00:00Z', 50)"),
        TTL("ALTER TABLE b SET TTL 2 DAYS", "INSERT INTO b (ts, v) VALUES ('2026-11-06T02:00:00Z', 6)"),
        FULL("REFRESH MATERIALIZED VIEW mv FULL"),
        FULL_AFTER_DROP("ALTER TABLE b DROP COLUMN v", "ALTER TABLE b ADD COLUMN v LONG",
                "REFRESH MATERIALIZED VIEW mv FULL", "INSERT INTO b (ts, v) VALUES ('2026-11-02T02:00:00Z', 5)"),
        TRUNCATE("TRUNCATE TABLE b", "INSERT INTO b (ts, v) VALUES ('2026-11-02T02:00:00Z', 5)");

        private final String[] statements;

        Change(final String... statements) {
            this.statements = statements;
        }
    }

    // how a statement ends: refused as the state of a view cannot be written, in doubt as the folder of the _txn it
    // moved cannot be forced, or with an Error on either side of that move
    private enum End {
        DONE, REFUSED, IN_DOUBT, ERROR, ERROR_ONCE_HELD
    }

    private enum Filled {
        WHOLE, NEVER, PARTLY, REFRESHED_NOW
    }

    private enum Statement {
        ADD(false, null, "ALTER TABLE b ADD COLUMN w LONG"),
        ADD_GENERATED(false, null,
                "ALTER TABLE b ADD COLUMN w SYMBOL GENERATED ALWAYS AS (doc ->> 'w') STORED, x LONG"),
        COMPRESSION(false, null, "ALTER TABLE b SET COMPRESSION ON"),
        DROP(true, null, "ALTER TABLE b DROP COLUMN v"),
        DROP_UNREAD(false, null, "ALTER TABLE b DROP COLUMN u"),
        RENAME(true, null, "ALTER TABLE b RENAME COLUMN v TO w"),
        RENAME_UNREAD(false, null, "ALTER TABLE b RENAME COLUMN u TO w"),
        SCHEMA(false, null, "ALTER TABLE b ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"})"),
        SCHEMA_DROPPED(false, "ALTER TABLE b ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"})",
                "ALTER TABLE b ALTER COLUMN doc DROP SCHEMA"),
        SCHEMA_STAGED(false, null,
                "ALTER TABLE b ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"}) FOR NEW WRITES"),
        SCHEMA_VALIDATED(false, "ALTER TABLE b ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"}) FOR NEW WRITES",
                "ALTER TABLE b ALTER COLUMN doc VALIDATE SCHEMA"),
        TTL(false, null, "ALTER TABLE b SET TTL 5000 DAYS");

        private final String beforeOrNull;
        private final String sql;
        // whether the column v is gone once it is done
        private final boolean takesV;

        Statement(final boolean takesV, final String beforeOrNull, final String sql) {
            this.beforeOrNull = beforeOrNull;
            this.sql = sql;
            this.takesV = takesV;
        }
    }
}
