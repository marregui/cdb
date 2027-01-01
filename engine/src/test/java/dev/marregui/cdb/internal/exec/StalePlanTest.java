package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A change whose plan does not fit its table, as one planned before the table changed or built by hand, is refused
/// with the reason, and the table keeps its rows and definition.
class StalePlanTest {

    private static final List<String> ROWS = List.of("1|{\"a\":1}|x", "2|null|y");

    @TempDir
    private Path root;

    private Db db;

    @BeforeEach
    void open() {
        db = new Db(root);
        db.run("CREATE TABLE t (ts TIMESTAMP, n LONG, doc JSON, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO t VALUES ('2026-11-10', 1, '{\"a\":1}', 'x'), ('2026-11-11', 2, NULL, 'y')");
    }

    @AfterEach
    void close() {
        db.close();
    }

    /// A drop of partitions has an end for each start.
    @Test
    void aDropOfRangesWithoutAnEndIsRefused() {
        assertRefused(new Plan.DropPartitions("t", new long[] {0L, 1L}, new long[] {Long.MAX_VALUE}),
                "cannot drop partitions with unpaired range bounds [table=t, from=2, to=1]");
    }

    /// A schema planned for a column of another type, or for one that is gone, is not set.
    @Test
    void aSchemaForAnotherColumnIsRefused() {
        assertRefused(new Plan.SetJsonSchema("t", new ColumnDef("doc", CdbType.VARCHAR), null, false),
                "refuse schema change planned against another column definition [table=t, column=doc]");
        assertRefused(new Plan.SetJsonSchema("t", new ColumnDef("gone", CdbType.JSON), null, false),
                "refuse schema change planned against another column definition [table=t, column=gone]");
    }

    /// An assignment to a column before the first, and one of a text to a number, are refused.
    @Test
    void anAssignmentThatDoesNotFitIsRefused() {
        assertRefused(new Plan.Update("t", new int[] {-1}, List.of(new Bound.Constant(1L, CdbType.LONG)), null),
                "cannot UPDATE a column the table lacks [table=t, column=-1]");
        assertRefused(new Plan.Update("t", new int[] {1}, List.of(new Bound.Constant("1", CdbType.VARCHAR)), null),
                "cannot UPDATE a column with a value of another type [table=t, column=n, type=LONG, value=VARCHAR]");
    }

    /// A condition that gives a number selects no rows: it is refused.
    @Test
    void aConditionThatIsNotBooleanIsRefused() {
        assertRefused(new Plan.Delete("t", new Bound.Constant(1L, CdbType.LONG)),
                "cannot DELETE where a condition is not BOOLEAN [table=t, type=LONG]");
    }

    private void assertRefused(final Plan.Change change, final String message) {
        final TableDef before = db.store.def("t");
        assertThatThrownBy(() -> Executor.execute(change, db.store, Db.NOW_MICROS)).isInstanceOf(CdbException.class)
                .hasMessage(message);
        assertThat(db.store.def("t")).isEqualTo(before);
        assertThat(db.query("SELECT n, doc::VARCHAR, s FROM t")).isEqualTo(ROWS);
    }
}
