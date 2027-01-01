package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

import static dev.marregui.cdb.internal.exec.RowsFakes.cursor;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/// What is left, and what is said, when a statement cannot do its work: a backup whose folder cannot be made or
/// removed or whose tables go while it runs, an INSERT stopped while its rows become durable, a change that does not
/// fit its table, and a change asked for as a query.
class RunnerEdgesTest {

    /// A name a file system takes, and one it refuses once the suffix of the copy is added: at most 255 bytes.
    private static final int LONGEST_NAME = 250;
    /// Longer than the test: only a wait for durable rows asks for a force.
    private static final long FORCE_MILLIS = 60_000L;
    /// A force that ends before its wait begins leaves nothing to interrupt: the INSERT is then done again.
    private static final int MOST_TRIES = 100;

    @TempDir
    private Path root;

    private Db db;

    @BeforeEach
    void open() {
        db = new Db(root.resolve("store"));
        db.createBase();
    }

    @AfterEach
    void close() {
        db.close();
    }

    /// The copy's folder cannot be made: the backup fails, and the folder it had taken is given back.
    @Test
    void aBackupThatCannotStartGivesItsFolderBack() {
        final Path folder = root.resolve("b".repeat(LONGEST_NAME));

        assertThatThrownBy(() -> backup(folder, () -> { }))
                .isInstanceOf(CdbException.class)
                .hasMessageStartingWith("cannot back up into folder [folder=" + folder + ", temp=")
                .hasCauseInstanceOf(IOException.class)
                .satisfies(e -> assertThat(e.getSuppressed()).isEmpty());
        assertThat(folder).doesNotExist();
    }

    /// A backup that fails and may not remove what it made throws its own failure, with one for each folder left.
    @Test
    void aBackupThatCannotCleanUpSaysWhatItLeft() throws IOException {
        final Path parent = Files.createDirectory(root.resolve("out"));
        final Path folder = parent.resolve("b");
        final IllegalStateException stopped = new IllegalStateException("stopped");
        try {
            assertThatThrownBy(() -> backup(folder, () -> {
                permit(parent, "r-xr-xr-x");
                // root writes there all the same
                assumeFalse(Files.isWritable(parent));
                throw stopped;
            })).isSameAs(stopped);
        } finally {
            permit(parent, "rwxr-xr-x");
        }

        assertThat(stopped.getSuppressed()).extracting(Throwable::getMessage)
                .anySatisfy(m -> assertThat(m).startsWith("cannot remove backup's temporary folder [temp=" + folder))
                .anySatisfy(m -> assertThat(m).isEqualTo("cannot remove backup's folder [folder=" + folder + ']'))
                .hasSize(2);
    }

    /// A table and a view dropped while the backup runs are left out of it; the rest is in it.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "DROP TABLE z; t,w",
            "DROP MATERIALIZED VIEW w; t,z",
            "DROP MATERIALIZED VIEW w, DROP TABLE t; z"
    })
    void whatIsDroppedDuringABackupIsLeftOut(final String drops, final String kept) {
        db.run("CREATE TABLE z (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
        final Path folder = root.resolve("b");
        final boolean[] dropped = {false};
        backup(folder, () -> {
            if (!dropped[0]) {
                dropped[0] = true;
                for (final String drop : drops.split(", ")) {
                    db.run(drop);
                }
            }
        });

        try (final Db copy = new Db(folder)) {
            for (final String name : List.of("t", "z", "w")) {
                if (!List.of(kept.split(",")).contains(name)) {
                    assertThat(copy.store.def(name)).as(name).isNull();
                }
            }
            for (final String name : kept.split(",")) {
                assertThat(copy.query("SELECT count(*) FROM " + name))
                        .isEqualTo(db.query("SELECT count(*) FROM " + name));
            }
        }
    }

    /// An INSERT interrupted before its rows are durable, in a store that forces its log once a minute, has written
    /// them, says that it is in doubt whether they are durable, and keeps the interrupt.
    @Test
    void anInsertInterruptedInItsWaitIsInDoubt() {
        try (final Store timed = Store.open(root.resolve("timed"), new CdbOptions(FORCE_MILLIS))) {
            Executor.execute((Plan.Change) plan("CREATE TABLE m (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY",
                    timed), timed, Db.NOW_MICROS);
            final Plan.Insert insert = (Plan.Insert) plan("INSERT INTO m VALUES ('2026-11-20', 5)", timed);
            CommitInDoubtException doubt = null;
            long inserted = 0L;
            while (doubt == null && inserted < MOST_TRIES) {
                inserted++;
                try {
                    ScopedValue.where(InsertRunner.DURABLE, true).run(() -> InsertRunner.run(insert, timed,
                            Db.NOW_MICROS, Db.context(null), false, TableChange.WAIT_MILLIS, interruptWhenStored()));
                } catch (final CommitInDoubtException e) {
                    doubt = e;
                } finally {
                    assertThat(Thread.interrupted()).as("the interrupt is kept").isTrue();
                }
            }

            assertThat(doubt).hasMessage("wrote rows, not yet durable, wait interrupted [table=m]")
                    .hasCauseInstanceOf(InterruptedException.class);
            try (final Cursor rows = Executor.open(plan("SELECT count(*) FROM m", timed), timed, Db.NOW_MICROS)) {
                assertThat(rows.next().columns[0].getLong(0)).isEqualTo(inserted);
            }
        }
    }

    /// An assignment past the last column and one of a BOOLEAN to a number are refused.
    @Test
    void anAssignmentThatDoesNotFitIsRefused() {
        db.run("CREATE TABLE u (ts TIMESTAMP, n LONG, id UUID, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO u VALUES ('2026-11-10', 1, NULL, 'x')");
        final List<String> before = db.query("SELECT * FROM u");

        for (final var refused : Map.of(
                new Plan.Update("u", new int[] {9}, List.of(new Bound.Constant(1L, CdbType.LONG)), null),
                "cannot UPDATE a column the table lacks [table=u, column=9]",
                new Plan.Update("u", new int[] {1}, List.of(new Bound.Constant(true, CdbType.BOOLEAN)), null),
                "cannot UPDATE a column with a value of another type [table=u, column=n, type=LONG, value=BOOLEAN]")
                .entrySet()) {
            assertThatThrownBy(() -> UpdateRunner.run(refused.getKey(), db.store, Db.NOW_MICROS))
                    .isInstanceOf(CdbException.class)
                    .hasMessage(refused.getValue());
        }
        assertThat(db.query("SELECT * FROM u")).isEqualTo(before);
    }

    /// A text assigned to a UUID column is read as one; a text that is none fails the statement and changes nothing.
    @Test
    void aTextAssignedToAUuidIsReadAsOne() {
        final String id = "00000000-0000-0001-0000-000000000002";
        db.run("CREATE TABLE u (ts TIMESTAMP, n LONG, id UUID, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO u VALUES ('2026-11-10', 1, NULL, '" + id + "')");
        final Plan.Update update = new Plan.Update("u", new int[] {2},
                List.of(new Bound.Column(3, CdbType.VARCHAR)), null);

        assertThat(UpdateRunner.run(update, db.store, Db.NOW_MICROS)).isOne();
        assertThat(db.query("SELECT count(*) FROM u WHERE id = CAST('" + id + "' AS UUID)")).containsExactly("1");

        db.run("UPDATE u SET s = 'x'");
        assertThatThrownBy(() -> UpdateRunner.run(update, db.store, Db.NOW_MICROS)).isInstanceOf(CdbException.class);
        assertThat(db.query("SELECT count(*) FROM u WHERE id = CAST('" + id + "' AS UUID) AND s = 'x'"))
                .containsExactly("1");
    }

    /// A whole number assigned to a DOUBLE column is that number.
    @Test
    void aLongAssignedToADoubleIsWidened() {
        db.run("CREATE TABLE d (ts TIMESTAMP, x DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO d VALUES ('2026-11-10', 1.5)");

        assertThat(UpdateRunner.run(new Plan.Update("d", new int[] {1}, List.of(new Bound.Constant(3L, CdbType.LONG)),
                null), db.store, Db.NOW_MICROS)).isOne();
        assertThat(db.query("SELECT count(*) FROM d WHERE x = 3.0")).containsExactly("1");
    }

    /// An UPDATE of a partition of several pages changes the rows its condition holds for, whether a page has none of
    /// them, some or only them.
    @Test
    void anUpdateChangesItsRowsInEveryPage() {
        db.run("CREATE TABLE p (ts TIMESTAMP, x LONG, y LONG) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO p SELECT timestamp_sequence('2026-11-10', 1000), x, 0 FROM long_sequence(20000)");

        db.run("UPDATE p SET y = x WHERE x <= 9000 OR x = 19999");
        assertThat(db.query("SELECT count(*) FROM p WHERE y = x")).containsExactly("9001");
        assertThat(db.query("SELECT count(*) FROM p WHERE y = 0")).containsExactly("10999");
        db.run("UPDATE p SET y = y + 1");
        assertThat(db.query("SELECT count(*) FROM p WHERE y = x + 1")).containsExactly("9001");
        assertThat(db.query("SELECT count(*) FROM p WHERE y = 1")).containsExactly("10999");
    }

    /// A join on DOUBLE keys finds the rows of the keys it knows, in pages whose keys are all below them, above them
    /// or among them.
    @Test
    void aJoinOnDoublesSkipsNoMatch() {
        db.run("CREATE TABLE p (ts TIMESTAMP, d DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO p SELECT timestamp_sequence('2026-11-10', 1000), CASE WHEN x <= 9000 THEN 0.5"
                + " WHEN x <= 18000 THEN 99.5 WHEN x = 18500 THEN 50.5 ELSE 70.5 END FROM long_sequence(20000)");
        db.run("CREATE TABLE q (ts TIMESTAMP, d DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO q VALUES ('2026-11-10', 50.5), ('2026-11-10', 60.5)");

        assertThat(db.query("SELECT count(*) FROM p JOIN q ON p.d = q.d")).containsExactly("1");
    }

    /// An IN subquery answers as the list of its values in either input of an operator, and below one of any kind.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT count(*) FROM t a JOIN (SELECT * FROM t WHERE %s) b ON a.v = b.v",
            "SELECT count(*) FROM (SELECT * FROM t WHERE %s) a JOIN t b ON a.v = b.v",
            "SELECT a.ts, b.v FROM t a ASOF JOIN (SELECT * FROM t WHERE %s) b ON (k)",
            "SELECT a.ts, b.v FROM (SELECT * FROM t WHERE %s) a ASOF JOIN t b ON (k)",
            "SELECT v FROM t WHERE %s UNION ALL SELECT v FROM t",
            "SELECT v FROM t UNION ALL SELECT v FROM t WHERE %s",
            "SELECT count(*) FROM (SELECT * FROM t WHERE %s ORDER BY ts LIMIT 9)",
            "SELECT k, v FROM (SELECT * FROM t WHERE %s) LATEST ON ts PARTITION BY k",
            "SELECT DISTINCT v FROM t WHERE %s"
    })
    void aSubqueryAnswersAsItsValues(final String shape) {
        assertThat(db.query(shape.replace("%s", "v IN (SELECT v FROM t WHERE v < 3)"))).isNotEmpty()
                .isEqualTo(db.query(shape.replace("%s", "v IN (0, 1, 2)")));
    }

    /// The last rows of a query, whatever operator it ends in, are the last of all its rows.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT ts, v FROM t",
            "SELECT ts, v + 1 AS v FROM t WHERE v > 2",
            "SELECT ts, CAST(CAST(v AS VARCHAR) AS LONG) AS v FROM t",
            "SELECT ts, v FROM t WHERE CAST(CAST(v AS VARCHAR) AS LONG) > 2",
            "SELECT ts, sum(v) AS v FROM t SAMPLE BY 1h",
            "SELECT a.ts, b.v FROM t a ASOF JOIN t b ON (k)",
            "SELECT ts, count(*) OVER (ORDER BY ts) AS v FROM t",
            "SELECT ts, v FROM t UNION ALL SELECT ts, v FROM t",
            "SELECT x AS ts, x AS v FROM long_sequence(40)"
    })
    void theLastRowsAreTheLastOfAll(final String query) {
        final List<String> all = rows("SELECT * FROM (" + query + ')');

        assertThat(rows("SELECT * FROM (" + query + ") LIMIT -7"))
                .isEqualTo(all.subList(all.size() - 7, all.size()));
    }

    /// A change, or a statement on a view, opened as a query is refused by what it is.
    @Test
    void aChangeIsNoQuery() {
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
        assertNoQuery(new Plan.SetJsonSchema("t", new ColumnDef("doc", CdbType.JSON), null, false),
                "cannot query an ALTER TABLE");
        for (final String sql : List.of("DROP MATERIALIZED VIEW w", "REFRESH MATERIALIZED VIEW w",
                "ALTER MATERIALIZED VIEW w SET REFRESH ON COMMIT")) {
            assertNoQuery(db.plan(sql), "cannot query a statement on a materialized view");
        }
    }

    /// Two rows are the same only where every value is, to the last bit: a DOUBLE of another value and a UUID that
    /// differs in its low half are others.
    @Test
    void rowsAreTheSameOnlyWhereEveryValueIs() {
        final Page doubles = page(CdbType.DOUBLE, 1.5, 2.5, 1.5);
        final Page uuids = page(CdbType.UUID, new UUID(1L, 2L), new UUID(1L, 3L), new UUID(1L, 2L));
        for (final Page page : List.of(doubles, uuids)) {
            assertThat(Rows.same(page, 0, page, 1)).isFalse();
            assertThat(Rows.same(page, 0, page, 2)).isTrue();
        }
    }

    /// Of a segment's columns only one read from its table is known to hold no NULL or to rise by row.
    @Test
    void aComputedColumnHasNoBounds() {
        final Plan segment = db.plan("SELECT ts, v + 1 AS next, v FROM t");
        try (final FrameSource source = frames(segment)) {
            assertThat(source.mayHoldNull(1)).isTrue();
            assertThat(source.risesByRow(1)).isFalse();
            assertThat(source.risesByRow(2)).isFalse();
            assertThat(source.risesByRow(0)).isTrue();
        }
        assertThat(frames(db.plan("SELECT v, count(*) FROM t GROUP BY v"))).isNull();
        db.run("CREATE TABLE timeless (v LONG)");
        try (final FrameSource source = frames(db.plan("SELECT v FROM timeless"))) {
            assertThat(source.risesByRow(0)).isFalse();
        }
    }

    private FrameSource frames(final Plan plan) {
        return FrameSource.of(plan, db.store, Db.NOW_MICROS, Map.of(), QueryContext.uncancellable());
    }

    // the rows in the order the query gives them
    private List<String> rows(final String sql) {
        final List<String> rows = new ArrayList<>();
        try (final Cursor cursor = Executor.open(db.plan(sql), db.store, Db.NOW_MICROS)) {
            for (Page page = cursor.next(); page != null; page = cursor.next()) {
                for (int r = 0; r < page.size; r++) {
                    rows.add(page.columns[0].getLong(r) + "|" + page.columns[1].getLong(r));
                }
            }
        }
        return rows;
    }

    private void assertNoQuery(final Plan plan, final String refusal) {
        assertThatThrownBy(() -> Executor.open(plan, db.store, Db.NOW_MICROS)).isInstanceOf(CdbException.class)
                .hasMessage(refusal);
    }

    private void backup(final Path folder, final Runnable during) {
        BackupRunner.run(new Plan.Backup(folder.toString()), db.store, ParquetPartition.Origin.CDB, during);
    }

    private static Plan plan(final String sql, final Store store) {
        return Planner.plan(Parser.parse(sql), store.plannedDefs(), Db.NOW_MICROS);
    }

    private static InsertRunner.Steps interruptWhenStored() {
        return new InsertRunner.Steps() {
            @Override
            public void read() {
                // only the end of the writing is of interest
            }

            @Override
            public void stored() {
                Thread.currentThread().interrupt();
            }

            @Override
            public void taken() {
                // only the end of the writing is of interest
            }
        };
    }

    private static Page page(final CdbType type, final Object... values) {
        final List<Field> fields = List.of(field("x", type));
        return cursor(fields, values.length, values.length, r -> new Object[] {values[r]}).pages().getFirst();
    }

    private static void permit(final Path folder, final String permissions) {
        try {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(permissions));
        } catch (final IOException e) {
            throw new AssertionError("permissions not set [folder=" + folder + ']', e);
        }
    }
}
