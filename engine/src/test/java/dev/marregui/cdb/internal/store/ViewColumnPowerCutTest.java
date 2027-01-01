package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.ViewAppendedColumnTest.JOINED;
import static dev.marregui.cdb.internal.store.ViewAppendedColumnTest.createJoined;
import static dev.marregui.cdb.internal.store.ViewAppendedColumnTest.createStored;
import static dev.marregui.cdb.internal.store.ViewAppendedColumnTest.statusOf;
import static dev.marregui.cdb.internal.store.ViewBackupTest.state;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY1;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.QUERY;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.createView;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.pool;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.stop;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.store;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A view whose base changes its columns reads as its query, or says it is invalid: whatever its state was, whoever
/// changes the columns, however the statement ends and wherever the power goes.
class ViewColumnPowerCutTest {

    // the cuts opened at once: as many as the other test of cuts
    private static final int CUT_THREADS = 8;
    private static final long DAY_MICROS = 86_400_000_000L;
    // the full run: every statement and end with a view filled in each way, every operation of a statement, and eight
    // rounds of two clients with 200 views; the default run takes each statement with one end, filled in one way, every
    // 200th operation and the first on each file a statement moves into place, and two rounds with 3 views, so the
    // suite runs the full one only when asked (CDB_POWERCUT_FULL=true)
    private static final boolean FULL = Boolean.getBoolean("cdb.powercut.full");
    // the files a statement on a column writes one after another, by their path in the store
    private static final List<String> PHASES = List.of("mv/_view", "b/_meta.prev", "b/_meta", "b/_txn");
    private static final int ROUNDS = FULL ? 8 : 2;
    private static final String SPOILT = "format=99\n";
    // it plans whatever columns b has, and counts by all of them
    private static final String STAR = "SELECT ts, count() AS n FROM (SELECT DISTINCT * FROM b) SAMPLE BY 1d";
    // a hang shows as a failure before the suite's own limit; what is waited for takes a second or two
    private static final long STOP_SECONDS = 60L;
    private static final int STRIDE = FULL ? 1 : 200;
    private static final int VIEWS = FULL ? 200 : 3;

    /// One client drops the column and another adds one under its name at once: no view keeps the dropped one's totals,
    /// and none stays invalid, as each can be computed again.
    @Test
    void aColumnDroppedAndAddedByTwoClientsLeavesTheViewsRight(@TempDir final Path dir) throws Exception {
        final ExecutorService pool = pool("ViewColumnPowerCutTest-dropper", 1);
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
                for (int i = 0; i < VIEWS; i++) {
                    final String view = "mv" + i;
                    // first, as the client whose change met the other's plan of a view leaves it to the next read
                    final String read = rowsOrFailure(cdb, "SELECT * FROM " + view);
                    final Views.Status status = statusOf(cdb, view);
                    if (status.invalidityOrNull() != null || !read.equals(truth)) {
                        wrong.add("round=" + round + ' ' + view + ' ' + status.state() + " view=" + read + " query="
                                + truth);
                    }
                }
            }
        } finally {
            stop(pool);
        }
        assertThat(wrong).isEmpty();
    }

    /// The first force of `_meta` in a drop is refused and the next one, which puts the old definition back, is not:
    /// the drop fails, the table has its old columns and the view is right, then and once the store is opened again.
    /// The table refuses commits until then, as after any failed force, and takes them after.
    @ParameterizedTest
    @CsvSource({"u,false", "u,true", "v,false", "v,true"})
    void aDropWhoseUndoHolds(final String column, final boolean commits, @TempDir final Path dir) throws Exception {
        final Path root = dir.resolve("store");
        final Path meta = root.resolve("b").resolve("_meta");
        final Path written = root.resolve("b").resolve("_meta.tmp");
        final DiskModel model = new DiskModel(root);
        final String insert = "INSERT INTO b (ts, v, u) VALUES ('2026-11-02T02:00:00Z', 9, 90)";
        // what each force of the file was to make durable
        final List<String> forced = new ArrayList<>();
        final String before;
        final String stored;
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            createTable(cdb);
            createStored(cdb);
            before = Files.readString(meta);
            stored = columnRows(cdb);
            model.failForce(file -> {
                if (!file.equals(written)) {
                    return false;
                }
                forced.add(text(file));
                return forced.size() == 1;
            });
            assertThatThrownBy(() -> cdb.run("ALTER TABLE b DROP COLUMN " + column))
                    .isInstanceOf(CdbException.class).hasNoSuppressedExceptions();
            model.failForce(_ -> false);
            assertThat(before).contains("col=" + column + ":LONG\n");
            assertThat(forced).as("the new definition, then the old one")
                    .containsExactly(before.replace("col=" + column + ":LONG\n", ""), before);
            assertThat(meta).hasContent(before);
            assertThat(root.resolve("b").resolve("_meta.prev")).doesNotExist();
            assertThat(columnRows(cdb)).isEqualTo(stored);
            assertThat(difference(cdb)).isEmpty();
            if (commits) {
                assertThatThrownBy(() -> cdb.run(insert)).isInstanceOf(CdbException.class);
                assertThat(columnRows(cdb)).as("after a refused commit").isEqualTo(stored);
                assertThat(difference(cdb)).as("after a refused commit").isEmpty();
            }
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(meta).hasContent(before);
            assertThat(columnRows(cdb)).as("opened again").isEqualTo(stored);
            assertThat(difference(cdb)).as("opened again").isEmpty();
            if (commits) {
                cdb.run(insert);
                assertThat(columnRows(cdb)).as("after a commit").isNotEqualTo(stored);
                assertThat(difference(cdb)).as("after a commit").isEmpty();
            }
            cdb.run("REFRESH MATERIALIZED VIEW mv");
            assertThat(difference(cdb)).as("opened again and refreshed").isEmpty();
            assertThat(isStoredOrInvalid(cdb)).isTrue();
        }
    }

    /// An appender adds a column under a name the query has from another table, and its commit ends in each way: once
    /// it is answered the view reads as its query or comes to say it is invalid, and it does when it is opened again.
    @ParameterizedTest
    @EnumSource(End.class)
    void anAppendedColumnHoweverItEnds(final End end, @TempDir final Path dir) throws Exception {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            createJoined(cdb);
            end(cdb, model, root, () -> append(cdb, "w"), end, null);
            assertEventually(() -> isJoinedRight(cdb), "the view is right, or invalid");
            if (end == End.DONE) {
                assertThat(statusOf(cdb, "joined").invalidityOrNull()).isEqualTo(Views.Invalidity.NOT_PLANNED);
            }
            model.failForce(_ -> false);
            model.failFolderForce(_ -> false);
            assertThat(isJoinedRight(cdb)).as("with the disk back").isTrue();
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(isJoinedRight(cdb)).as("opened again").isTrue();
        }
    }

    /// A file of the table or of the view cannot be forced once the views are marked, or its folder cannot: the view is
    /// right then, once the disk is back and once it is opened again, with nothing left to compute after one refresh.
    /// Each statement is refused as often as it forces the file: a drop forces `_meta` again to put the old one back.
    /// The first change of a table's definition fails at the `_txn` that names the old one, before `_meta`.
    @ParameterizedTest
    @CsvSource({"b/_meta,file,2,false", "b/_txn,file,1,false", "b/_meta,folder,2,false", "b/_txn,folder,1,false",
            "mv/_view,file,1,false", "b/_meta.prev,file,1,false", "b/_txn,folder,2,true"})
    void aStatementThatFailsAfterTheMark(
            final String name,
            final String kind,
            final int refusedInDrop,
            final boolean firstChange,
            @TempDir final Path dir
    ) {
        final List<String> drops = List.of("ALTER TABLE b DROP COLUMN u", "ALTER TABLE b DROP COLUMN v");
        final List<String> statements = new ArrayList<>(drops);
        if (!"b/_meta.prev".equals(name)) {
            // an added column writes no _meta.prev
            statements.add("ALTER TABLE b ADD COLUMN w LONG");
        }
        for (int i = 0; i < statements.size(); i++) {
            final String sql = statements.get(i);
            final Path root = dir.resolve("store-" + i);
            final Path target = root.resolve(name);
            final Path written = root.resolve(name + ".tmp");
            final DiskModel model = new DiskModel(root);
            final AtomicInteger refused = new AtomicInteger();
            StoreFiles.recorder = model;
            try (final Cdb cdb = Cdb.open(root)) {
                createTable(cdb);
                createStored(cdb);
                if (!firstChange) {
                    // its _txn names the definition from here on, so the statement replaces it once
                    cdb.run("ALTER TABLE b SET TTL 5000 DAYS");
                }
                if ("file".equals(kind)) {
                    model.failForce(file -> isCounted(file.equals(written), refused));
                } else {
                    model.afterMove(moved -> {
                        if (moved.equals(target)) {
                            model.failFolderForce(folder -> isCounted(folder.equals(target.getParent()), refused));
                        }
                    });
                }
                attempt(cdb, sql);
                model.afterMove(_ -> {
                });
                model.failForce(_ -> false);
                model.failFolderForce(_ -> false);
                assertThat(refused.get()).as(sql + " forces refused")
                        .isEqualTo(drops.contains(sql) ? refusedInDrop : 1);
                assertThat(difference(cdb)).as(sql).isEmpty();
                attempt(cdb, "REFRESH MATERIALIZED VIEW mv");
                assertThat(difference(cdb)).as(sql + " refreshed").isEmpty();
            } finally {
                StoreFiles.recorder = null;
            }
            for (int open = 1; open <= 2; open++) {
                try (final Cdb cdb = Cdb.open(root)) {
                    assertThat(difference(cdb)).as(sql + " open " + open).isEmpty();
                    if (open == 1) {
                        attempt(cdb, "REFRESH MATERIALIZED VIEW mv");
                        assertThat(difference(cdb)).as(sql + " opened and refreshed").isEmpty();
                    }
                    assertThat(isStoredOrInvalid(cdb)).as(sql + " stored, open " + open).isTrue();
                }
            }
        }
    }

    /// The state cannot be read while the base changes, the power goes at a disk operation, and then the state can be
    /// read again.
    @ParameterizedTest
    @EnumSource(Change.class)
    void everyCutWithAStateThatCannotBeRead(final Change change, @TempDir final Path dir)
            throws Exception {
        final Path root = dir.resolve("store");
        final Path file = root.resolve("mv").resolve("_view");
        final DiskModel model = new DiskModel(root);
        final String kept;
        final int from;
        StoreFiles.recorder = model;
        try {
            try (final Cdb cdb = Cdb.open(root)) {
                createTable(cdb);
                createStored(cdb);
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
        final List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        cutAll(cuts(model, from), (k, strict) -> cut(dir, model, k, strict, kept, wrong));
        assertThat(wrong).isEmpty();
    }

    /// The power goes at a disk operation of the statements, and the state of the view can be read: the view is right
    /// then, and has nothing left to compute after one refresh.
    @ParameterizedTest
    @ValueSource(strings = {
            "ALTER TABLE b ADD COLUMN w LONG",
            "ALTER TABLE b DROP COLUMN u",
            "ALTER TABLE b DROP COLUMN v;ALTER TABLE b ADD COLUMN v LONG;REFRESH MATERIALIZED VIEW mv",
            "ALTER TABLE b RENAME COLUMN v TO x;ALTER TABLE b RENAME COLUMN u TO v;REFRESH MATERIALIZED VIEW mv",
            "ALTER TABLE b ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"});"
                    + "ALTER TABLE b ALTER COLUMN doc DROP SCHEMA"
    })
    void everyCutWithAStateThatIsRead(final String statements, @TempDir final Path dir) throws Exception {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            createTable(cdb);
            createStored(cdb);
            from = model.operations();
            for (final String sql : statements.split(";")) {
                cdb.run(sql);
            }
        } finally {
            StoreFiles.recorder = null;
        }
        final List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        cutAll(cuts(model, from), (k, strict) -> cutRead(dir, model, k, strict, wrong));
        assertThat(wrong).isEmpty();
    }

    /// Every statement on the columns, in every way it can end, for a view that is stored whole, was never stored, has
    /// a part to compute, and is refreshed as the statement is about to hold.
    @ParameterizedTest
    @MethodSource("ends")
    void everyStatementHoweverItEnds(final Statement statement, final End end, @TempDir final Path dir)
            throws Exception {
        final List<String> wrong = new ArrayList<>();
        final ExecutorService pool = pool("ViewColumnPowerCutTest-refresher", 1);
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
                    end(cdb, model, root, () -> attempt(cdb, statement.sql), end,
                            filled == Filled.REFRESHED_NOW ? pool : null);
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
            stop(pool);
        }
        assertThat(wrong).isEmpty();
    }

    // a row of the second day with a value of the column, which is added; no error of it is one of the test
    static void append(final Cdb cdb, final String column) {
        attempt(() -> {
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("b").longColumn("v", 1L).longColumn(column, 1L).at(DAY2);
                appender.flush();
            }
        });
    }

    static void createTable(final Cdb cdb) {
        cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG, u LONG, doc JSON) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO b (ts, v, u) VALUES ('2026-11-01T01:00:00Z', 1, 10), ('2026-11-02T01:00:00Z', 2, 20), "
                + "('2026-11-03T01:00:00Z', 3, 30), ('2026-11-04T01:00:00Z', 4, 40)");
    }

    // the rows in brackets, or why there are none
    static String rowsOrFailure(final Cdb cdb, final String sql) {
        try {
            return days(cdb.run(sql)).entrySet().toString();
        } catch (final CdbException e) {
            return e.getMessage();
        }
    }

    private static void attempt(final Cdb cdb, final String sql) {
        attempt(() -> cdb.run(sql));
    }

    // no error of the statement is one of the test: what is shown after it is what the test looks at
    private static void attempt(final Runnable statement) {
        try {
            statement.run();
        } catch (final CdbException _) {
            // refused, or in doubt
        } catch (final OutOfMemoryError e) {
            assertThat(e).hasMessage("injected");
        }
    }

    // each view reads as its query does, or is invalid when its query does not run
    private static void check(
            final Cdb cdb,
            final Statement statement,
            final End end,
            final String at,
            final List<String> wrong
    ) {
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

    // the rows of b by each of the two columns a drop takes, which fails when b lacks one
    private static String columnRows(final Cdb cdb) {
        return days(cdb.run("SELECT ts, v FROM b")) + " " + days(cdb.run("SELECT ts, u FROM b"));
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
        createView(cdb);
        cdb.run("CREATE MATERIALIZED VIEW star REFRESH ON READ FULL REFRESH PARTITION BY DAY AS " + STAR);
        if (filled != Filled.NEVER) {
            refresh(cdb);
        }
    }

    // one cut of the statements: the disk after k operations, with the view's state one that can be read
    private static void cut(
            final Path dir,
            final DiskModel model,
            final int k,
            final boolean strict,
            final String kept,
            final List<String> wrong
    ) {
        final SortedMap<String, byte[]> image = new TreeMap<>(strict ? model.at(k).strictImage()
                : model.at(k).adversarialImage(k * 31L));
        if (Arrays.equals(image.get("mv/_view"), SPOILT.getBytes(StandardCharsets.UTF_8))) {
            image.put("mv/_view", kept.getBytes(StandardCharsets.UTF_8));
        }
        final Path at = dir.resolve("image-" + k + '-' + strict);
        try {
            DiskModel.write(at, image);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        try (final Cdb cdb = Cdb.open(at)) {
            compareKept(cdb, "k=" + k + " strict=" + strict + " after " + model.describe(k - 1), wrong);
        }
    }

    // each cut with either image of the disk, several at once
    private static void cutAll(final SortedSet<Integer> cuts, final Cut cut) throws Exception {
        final ExecutorService pool = pool("ViewColumnPowerCutTest-cut", CUT_THREADS);
        try {
            final List<Future<?>> opened = new ArrayList<>();
            for (final int k : cuts) {
                for (final boolean strict : new boolean[] {true, false}) {
                    opened.add(pool.submit(() -> cut.open(k, strict)));
                }
            }
            for (final Future<?> one : opened) {
                one.get(STOP_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            stop(pool);
        }
    }

    // one cut of the statements: the disk after k operations as it is
    private static void cutRead(
            final Path dir,
            final DiskModel model,
            final int k,
            final boolean strict,
            final List<String> wrong
    ) {
        final Path at = dir.resolve("image-" + k + '-' + strict);
        try {
            DiskModel.write(at, strict ? model.at(k).strictImage() : model.at(k).adversarialImage(k * 31L));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        try (final Cdb cdb = Cdb.open(at)) {
            final String cut = "k=" + k + " strict=" + strict + " after " + model.describe(k - 1);
            final String found = difference(cdb);
            attempt(cdb, "REFRESH MATERIALIZED VIEW mv");
            final String later = difference(cdb);
            if (!found.isEmpty() || !later.isEmpty() || !isStoredOrInvalid(cdb)) {
                wrong.add(cut + " opened: " + found + " refreshed: " + later);
            }
        }
    }

    // how many operations each cut leaves: from the last one back, which every run takes, and right after the first on
    // the file of each phase and after every move of it into place: each statement moves its own, and the first change
    // of a table's definition another _txn before it
    private static SortedSet<Integer> cuts(final DiskModel model, final int from) {
        final SortedSet<Integer> cuts = new TreeSet<>();
        for (int k = model.operations(); k >= from; k -= STRIDE) {
            cuts.add(k);
        }
        for (final String phase : PHASES) {
            boolean first = true;
            for (int k = from; k < model.operations(); k++) {
                final String operation = model.describe(k);
                if (first && List.of(operation.split(" ")).contains(phase)) {
                    cuts.add(k + 1);
                    first = false;
                }
                if (operation.startsWith("moved ") && operation.endsWith(" to " + phase)) {
                    cuts.add(k + 1);
                }
            }
        }
        return cuts;
    }

    private static Map<Long, String> days(final CdbResult result) {
        final Map<Long, String> days = new TreeMap<>();
        for (int r = 0; r < result.rowCount(); r++) {
            days.put(result.getLong(r, 0), result.isNull(r, 1) ? "null" : Long.toString(result.getLong(r, 1)));
        }
        return days;
    }

    // empty when mv reads as its query, or is invalid with a reason while its query does not run
    private static String difference(final Cdb cdb) {
        final Views.Status status = statusOf(cdb, "mv");
        final String truth = rowsOrFailure(cdb, QUERY);
        final String read = rowsOrFailure(cdb, "SELECT * FROM mv");
        final boolean right = status.invalidityOrNull() == null ? read.equals(truth)
                : status.reason() != null && !truth.startsWith("[");
        return right ? "" : status.state() + " reason=" + status.reason() + " view=" + read + " query=" + truth;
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

    // runs the change to its end; with a pool, a refresh of the views begins between its marks and its hold
    private static void end(
            final Cdb cdb,
            final DiskModel model,
            final Path root,
            final Runnable change,
            final End end,
            final ExecutorService poolOrNull
    ) throws InterruptedException, ExecutionException, TimeoutException {
        final Store store = store(cdb);
        final TableState base = state(store, "b");
        final Thread client = Thread.currentThread();
        final AtomicReference<Future<?>> refreshed = new AtomicReference<>();
        // a table's first change of its definition moves another _txn before the statement's own
        final AtomicBoolean replacing = new AtomicBoolean();
        store.beforeTxnReplace = () -> {
            if (Thread.currentThread() != client) {
                return;
            }
            replacing.set(true);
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
            if (replacing.get() && moved.equals(root.resolve("b").resolve("_txn"))) {
                if (end == End.IN_DOUBT) {
                    model.failFolderForce(folder -> folder.equals(moved.getParent()));
                }
                if (end == End.ERROR_ONCE_HELD) {
                    throw new OutOfMemoryError("injected");
                }
            }
        });
        change.run();
        model.afterMove(_ -> {
        });
        store.beforeTxnReplace = () -> {
        };
        if (refreshed.get() != null) {
            refreshed.get().get(STOP_SECONDS, TimeUnit.SECONDS);
        }
    }

    // all of them in the full run, else each statement with one end, and so each end with two or three statements
    private static Stream<Arguments> ends() {
        return Arrays.stream(Statement.values())
                .flatMap(statement -> Arrays.stream(End.values())
                        .filter(end -> FULL || statement.ordinal() % End.values().length == end.ordinal())
                        .map(end -> Arguments.of(statement, end)));
    }

    // whether a force is one to refuse, which is counted
    private static boolean isCounted(final boolean refuses, final AtomicInteger refused) {
        if (refuses) {
            refused.incrementAndGet();
        }
        return refuses;
    }

    // whether the view is invalid, or reads as its query
    private static boolean isJoinedRight(final Cdb cdb) {
        return statusOf(cdb, "joined").invalidityOrNull() != null
                || rowsOrFailure(cdb, "SELECT * FROM joined").equals(rowsOrFailure(cdb, JOINED));
    }

    // whether mv has nothing left to compute, or cannot be computed
    private static boolean isStoredOrInvalid(final Cdb cdb) {
        final Views.Status status = statusOf(cdb, "mv");
        return status.invalidityOrNull() != null || status.dirty().own().isEmpty()
                && status.dirty().input().values().stream().allMatch(TimeSpans::isEmpty);
    }

    private static void refresh(final Cdb cdb) {
        attempt(cdb, "REFRESH MATERIALIZED VIEW mv");
        attempt(cdb, "REFRESH MATERIALIZED VIEW star");
    }

    private static String text(final Path file) {
        try {
            return Files.readString(file);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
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

    // opens the disk as it is after k operations, with all that was not forced lost when strict
    private interface Cut {
        void open(int k, boolean strict);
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
