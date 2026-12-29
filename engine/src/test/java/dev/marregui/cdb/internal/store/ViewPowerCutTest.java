package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.store.files.StoreFiles;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.ViewBackupTest.state;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY1;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY3;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A view read by SQL on the disk a power cut leaves, whatever the statement it cut: it reads as its query does, but
/// for the days whose rows were taken away, whose output it keeps.
class ViewPowerCutTest {

    static final String QUERY = "SELECT ts, sum(v) AS total FROM b SAMPLE BY 1d";
    // not measured: the work of a test that passes has ended by then, so this only bounds work that hangs
    private static final long END_SECONDS = 20L;
    // the full run: the strict image of every operation of a statement and an adversarial one of every third, and 60
    // cuts of a run of threads; the default run takes every sixth operation, every eighteenth and 20 cuts, so the
    // suite runs the full one only when asked (CDB_POWERCUT_FULL=true)
    private static final boolean FULL = Boolean.getBoolean("cdb.powercut.full");
    private static final int CUTS = FULL ? 60 : 20;
    private static final long HOUR_MICROS = 3_600_000_000L;
    private static final int ROUNDS = 25;
    private static final long SEED = Long.getLong("cdb.powercut.seed", System.nanoTime());
    // a hang shows as a failure before the suite's own limit; the images of a statement take a few seconds
    private static final long STOP_SECONDS = 120L;
    private static final int STRIDE = FULL ? 1 : 6;
    // no force of the log comes by itself within a test
    private static final CdbOptions TIMED = new CdbOptions(TimeUnit.HOURS.toMillis(1L));

    /// A refresh stores two days that a commit changed, one commit of the view each; the power goes at any point of it
    /// before the log's timed force. The table comes back without the commit, so what the view stored of it is marked.
    @Test
    void aCommitThatARefreshReadIsLost(@TempDir final Path dir) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        final int to;
        StoreFiles.recorder = model;
        try {
            try (final Cdb cdb = Cdb.open(root, TIMED)) {
                create(cdb);
                cdb.run("REFRESH MATERIALIZED VIEW mv");
            }
            try (final Cdb cdb = Cdb.open(root, TIMED)) {
                from = model.operations();
                cdb.run("INSERT INTO b VALUES ('2026-11-01T02:00:00Z', 10), ('2026-11-02T02:00:00Z', 20)");
                cdb.run("REFRESH MATERIALIZED VIEW mv");
                to = model.operations();
            }
        } finally {
            StoreFiles.recorder = null;
        }
        assertThat(wrongImages(dir, model, from, to)).isEmpty();
    }

    /// A statement in doubt is shown and a refresh stores it; the power goes and the table comes back without it.
    @Test
    void aStatementInDoubtThatARefreshReadIsLost(@TempDir final Path dir) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        final int to;
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            cdb.run("REFRESH MATERIALIZED VIEW mv");
            // the rename of _txn is visible and the force of its folder fails
            model.afterMove(moved -> {
                if (moved.equals(root.resolve("b").resolve("_txn"))) {
                    model.failFolderForce(folder -> folder.equals(moved.getParent()));
                }
            });
            assertThatThrownBy(() -> cdb.run("UPDATE b SET v = v + 10")).isInstanceOf(CdbException.class);
            model.afterMove(_ -> {
            });
            from = model.operations();
            cdb.run("REFRESH MATERIALIZED VIEW mv");
            to = model.operations();
        } finally {
            StoreFiles.recorder = null;
        }
        assertThat(wrongImages(dir, model, from, to)).isEmpty();
    }

    /// A view is made and filled, or asked for, between a statement's marks and the rename that makes it hold; the
    /// power goes at any point from the statement to the end of the view's refresh.
    @Test
    void aViewMadeAsAStatementHoldsReadsAsItsQuery(@TempDir final Path dir) throws Exception {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        final int to;
        final ExecutorService pool = pool("ViewPowerCutTest-maker", 1);
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            createTable(cdb);
            cdb.run("SELECT * FROM b");
            final Store store = store(cdb);
            final TableState base = state(store, "b");
            final AtomicReference<Future<?>> made = new AtomicReference<>();
            final AtomicBoolean asked = new AtomicBoolean();
            store.beforeTxnReplace = () -> {
                if (asked.compareAndSet(false, true)) {
                    made.set(pool.submit(() -> {
                        createView(cdb);
                        cdb.run("REFRESH MATERIALIZED VIEW mv");
                    }));
                    assertEventually(() -> made.get().isDone() || base.applyLock.hasQueuedThreads(),
                            "the view is filled, or waits for the statement");
                }
            };
            from = model.operations();
            cdb.run("UPDATE b SET v = v + 10");
            made.get().get(STOP_SECONDS, TimeUnit.SECONDS);
            to = model.operations();
        } finally {
            StoreFiles.recorder = null;
            stop(pool);
        }
        assertThat(model.at(to).strictImage()).containsKey("mv/_meta");
        assertThat(wrongImages(dir, model, from, to)).isEmpty();
    }

    /// Each way a table's rows change, cut at the disk operations from its statement to the close, with a refresh and
    /// a commit after it: at every sixth, the last among them, and at each one in the full run.
    @ParameterizedTest
    @EnumSource(Write.class)
    void everyCutLeavesTheViewItsQuery(final Write write, @TempDir final Path dir)
            throws IOException, InterruptedException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        StoreFiles.recorder = model;
        try {
            try (final Cdb cdb = Cdb.open(root)) {
                create(cdb);
                cdb.run("INSERT INTO b VALUES ('2026-11-03T01:00:00Z', 3), ('2026-11-04T01:00:00Z', 4)");
                cdb.run("REFRESH MATERIALIZED VIEW mv");
            }
            try (final Cdb cdb = Cdb.open(root)) {
                from = model.operations();
                run(cdb, write);
                cdb.run("INSERT INTO b VALUES ('2026-11-03T02:00:00Z', 30)");
                cdb.run("REFRESH MATERIALIZED VIEW mv");
                cdb.run("INSERT INTO b VALUES ('2026-11-03T03:00:00Z', 300), ('2026-11-04T03:00:00Z', 400)");
            }
        } finally {
            StoreFiles.recorder = null;
        }
        final List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        final Set<String> seen = Collections.synchronizedSet(new HashSet<>());
        final ExecutorService pool = pool("ViewPowerCutTest-cut", 8);
        try {
            for (int k = model.operations(); k >= from; k -= STRIDE) {
                final int cut = k;
                pool.execute(() -> check(dir, "strict-" + cut, model.at(cut).strictImage(), write, seen, wrong));
                if ((model.operations() - k) % (3 * STRIDE) == 0) {
                    pool.execute(() -> check(dir, "adversarial-" + cut, model.at(cut).adversarialImage(cut * 31L),
                            write, seen, wrong));
                }
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(STOP_SECONDS, TimeUnit.SECONDS)).isTrue();
        } finally {
            stop(pool);
        }
        assertThat(seen).isNotEmpty();
        assertThat(wrong).isEmpty();
    }

    /// Two writers, one that updates and deletes, and a refresher run at once; the view reads as its query at the end,
    /// and on the disk of cuts of the run, before and after a refresh there.
    @Test
    void writersAtOnceWithRefreshes(@TempDir final Path dir) throws Exception {
        System.out.println("ViewPowerCutTest seed=" + SEED);
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        final ExecutorService pool = pool("ViewPowerCutTest-client", 4);
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            from = model.operations();
            final List<Future<?>> runs = new ArrayList<>();
            for (int w = 0; w < 2; w++) {
                final Random random = new Random(SEED + w);
                runs.add(pool.submit(() -> repeat(() -> cdb.run("INSERT INTO b VALUES ('2026-11-0"
                        + (1 + random.nextInt(5)) + "T0" + random.nextInt(10) + ":00:00Z', " + random.nextInt(100)
                        + ")"))));
            }
            final Random random = new Random(SEED + 2);
            runs.add(pool.submit(() -> repeat(() -> cdb.run(random.nextBoolean()
                    ? "UPDATE b SET v = v + 1 WHERE ts < '2026-11-0" + (2 + random.nextInt(4)) + "'"
                    : "DELETE FROM b WHERE v = " + random.nextInt(100)))));
            runs.add(pool.submit(() -> repeat(() -> cdb.run("REFRESH MATERIALIZED VIEW mv"))));
            for (final Future<?> run : runs) {
                run.get(STOP_SECONDS, TimeUnit.SECONDS);
            }
            assertThat(text(cdb.run("SELECT * FROM mv ORDER BY ts"))).isEqualTo(text(cdb.run(QUERY + " ORDER BY ts")));
        } finally {
            StoreFiles.recorder = null;
            stop(pool);
        }
        final List<String> wrong = new ArrayList<>();
        final int to = model.operations();
        for (int c = 0; c <= CUTS; c++) {
            final int k = from + (int) ((long) (to - from) * c / CUTS);
            final Path image = dir.resolve("image-" + c);
            DiskModel.write(image, c % 2 == 0 ? model.at(k).strictImage() : model.at(k).adversarialImage(SEED + c));
            try (final Cdb cdb = Cdb.open(image)) {
                for (final String step : new String[] {"read", "refreshed"}) {
                    compare(cdb, step + " k=" + k, wrong);
                    cdb.run("REFRESH MATERIALIZED VIEW mv");
                }
            }
        }
        assertThat(wrong).as("seed=" + SEED).isEmpty();
    }

    // the view mv of the table b, with nothing stored yet
    static void createView(final Cdb cdb) {
        cdb.run("CREATE MATERIALIZED VIEW mv REFRESH ON READ PARTITION BY DAY AS " + QUERY);
    }

    // `name` says which test class owns the threads, and what they are for
    static ExecutorService pool(final String name, final int threads) {
        return Executors.newFixedThreadPool(threads, Thread.ofPlatform().name(name + '-', 0L).factory());
    }

    // interrupts what still runs, and fails the test when that does not end
    static void stop(final ExecutorService pool) throws InterruptedException {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(END_SECONDS, TimeUnit.SECONDS))
                .as("threads ended [waitSeconds=%d]", END_SECONDS).isTrue();
    }

    /// The store below the public API, for its hooks.
    static Store store(final Cdb cdb) {
        try {
            final Field field = Cdb.class.getDeclaredField("store");
            field.setAccessible(true);
            return (Store) field.get(cdb);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError("no store [class=" + Cdb.class.getName() + ']', e);
        }
    }

    // each row's two columns, in the order of the result
    static String text(final CdbResult result) {
        final StringBuilder text = new StringBuilder();
        for (int r = 0; r < result.rowCount(); r++) {
            text.append(result.getLong(r, 0)).append('=').append(result.getLong(r, 1)).append(' ');
        }
        return text.toString();
    }

    private static void check(
            final Path dir,
            final String name,
            final SortedMap<String, byte[]> image,
            final Write write,
            final Set<String> seen,
            final List<String> wrong
    ) {
        if (!seen.add(PowerCuts.fingerprint(image))) {
            return;
        }
        final Path root = dir.resolve(name);
        try {
            DiskModel.write(root, image);
            for (int open = 0; open < 2; open++) {
                try (final Cdb cdb = Cdb.open(root)) {
                    compareDays(cdb, name + " open=" + open + " read", write, wrong);
                    cdb.run("REFRESH MATERIALIZED VIEW mv");
                    compareDays(cdb, name + " open=" + open + " refreshed", write, wrong);
                }
            }
        } catch (final IOException | RuntimeException | Error e) {
            wrong.add(name + " " + e);
        }
    }

    private static void compare(final Cdb cdb, final String at, final List<String> wrong) {
        final String truth = text(cdb.run(QUERY + " ORDER BY ts"));
        final String read = text(cdb.run("SELECT * FROM mv ORDER BY ts"));
        if (!read.equals(truth)) {
            wrong.add(at + " view=" + read + " query=" + truth);
        }
    }

    private static void compareDays(final Cdb cdb, final String at, final Write write, final List<String> wrong) {
        final Map<Long, Long> truth = days(cdb.run(QUERY));
        final Map<Long, Long> read = days(cdb.run("SELECT * FROM mv"));
        final Map<Long, Long> expected = new TreeMap<>(truth);
        if (!write.live) {
            // a day taken away keeps what the view had of it
            if (!truth.containsKey(DAY1) && write != Write.DETACH && write != Write.DETACH_ATTACH) {
                expected.put(DAY1, 1L);
            }
            if (!truth.containsKey(DAY2)) {
                expected.put(DAY2, 2L);
            }
            if (write == Write.TTL && !truth.containsKey(DAY3)) {
                expected.put(DAY3, 3L);
            }
        }
        if (!read.equals(expected)) {
            wrong.add(at + " view=" + read + " expected=" + expected);
        }
    }

    // a table with a row on each of two days, and its view
    private static void create(final Cdb cdb) {
        createTable(cdb);
        createView(cdb);
    }

    private static void createTable(final Cdb cdb) {
        cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO b VALUES ('2026-11-01T01:00:00Z', 1), ('2026-11-02T01:00:00Z', 2)");
    }

    private static Map<Long, Long> days(final CdbResult result) {
        final Map<Long, Long> days = new TreeMap<>();
        for (int r = 0; r < result.rowCount(); r++) {
            assertThat(days.put(result.getLong(r, 0), result.getLong(r, 1))).isNull();
        }
        return days;
    }

    private static void repeat(final Runnable statement) {
        for (int i = 0; i < ROUNDS; i++) {
            statement.run();
        }
    }

    private static void run(final Cdb cdb, final Write write) {
        if (write == Write.LINE) {
            try (final CdbAppender line = cdb.appender()) {
                line.table("b").longColumn("v", 70L).at(DAY1 + 2L * HOUR_MICROS);
                line.table("b").longColumn("v", 80L).at(DAY2 + 2L * HOUR_MICROS);
                line.flush();
            }
        }
        for (final String sql : write.statements) {
            cdb.run(sql);
        }
    }

    // the images from one operation to another, with nothing that was not forced, whose view does not read as its
    // query; one from before the view was made has none to read
    private static List<String> wrongImages(final Path dir, final DiskModel model, final int from, final int to)
            throws IOException {
        assertThat(to).isGreaterThan(from);
        final List<String> wrong = new ArrayList<>();
        for (int k = from; k <= to; k++) {
            final Path image = dir.resolve("image-" + k);
            DiskModel.write(image, model.at(k).strictImage());
            try (final Cdb cdb = Cdb.open(image, TIMED)) {
                if (store(cdb).def("mv") != null) {
                    compare(cdb, "k=" + k, wrong);
                }
            }
        }
        return wrong;
    }

    private enum Write {
        INSERT(true, "INSERT INTO b VALUES ('2026-11-04T02:00:00Z', 50), ('2026-11-05T02:00:00Z', 60)"),
        LATE(true, "INSERT INTO b VALUES ('2026-11-01T00:30:00Z', 50), ('2026-11-02T00:30:00Z', 60)"),
        LINE(true),
        UPDATE(true, "UPDATE b SET v = v + 5 WHERE ts < '2026-11-03'"),
        DELETE(true, "DELETE FROM b WHERE ts < '2026-11-02'"),
        REPLACE(true, "INSERT INTO b REPLACE WHERE ts IN '2026-11-02' VALUES ('2026-11-02T05:00:00Z', 9)"),
        REPLACE_NONE(true, "INSERT INTO b REPLACE WHERE ts IN '2026-11-02' SELECT * FROM b WHERE v = 0 AND v = 1"),
        TRUNCATE(true, "TRUNCATE TABLE b"),
        DROP(false, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'"),
        DETACH(false, "ALTER TABLE b DETACH PARTITION LIST '2026-11-02'"),
        DETACH_ATTACH(false, "ALTER TABLE b DETACH PARTITION LIST '2026-11-02'",
                "INSERT INTO b VALUES ('2026-11-04T02:00:00Z', 50)", "REFRESH MATERIALIZED VIEW mv",
                "ALTER TABLE b ATTACH PARTITION LIST '2026-11-02'"),
        DROP_LATE(false, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'",
                "INSERT INTO b VALUES ('2026-11-01T02:00:00Z', 50)"),
        TTL(false, "ALTER TABLE b SET TTL 2 DAYS", "INSERT INTO b VALUES ('2026-11-06T02:00:00Z', 50)"),
        COMPRESS(true, "INSERT INTO b VALUES ('2026-11-01T02:00:00Z', 50)",
                "ALTER TABLE b COMPRESS PARTITION LIST '2026-11-01'",
                "INSERT INTO b VALUES ('2026-11-01T03:00:00Z', 5)");

        private final boolean live;
        private final String[] statements;

        // live: no day's rows are taken away, so the view has no day its query has not
        Write(final boolean live, final String... statements) {
            this.live = live;
            this.statements = statements;
        }
    }
}
