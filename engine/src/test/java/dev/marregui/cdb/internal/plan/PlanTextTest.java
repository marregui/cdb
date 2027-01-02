package dev.marregui.cdb.internal.plan;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// The text of a plan's nodes, for the nodes built by hand here.
class PlanTextTest {

    /// A term on a UUID column of a file shows the whole value, that of the smallest high half too.
    @Test
    void aFileScansUuidTermIsTheValue() {
        final List<Field> fields = List.of(new Field("n", CdbType.LONG), new Field("id", CdbType.UUID));
        for (final String id : List.of("11111111-2222-3333-4444-555555555555",
                "80000000-0000-0000-0000-000000000001")) {
            final UUID value = UUID.fromString(id);
            final Plan.ScanTerm term = new Plan.ScanTerm(1, Compare.EQ, value.getMostSignificantBits(), Double.NaN,
                    null, value.getLeastSignificantBits());
            assertThat(PlanText.of(new Plan.FileScan("read_parquet", List.of(), -1, List.of(term), fields)))
                    .contains("terms [$1 = '" + id + "']");
        }
    }

    /// A bucket an old release stored without its unit shows `?` for it, and an input without a bucket `none`.
    @Test
    void aBucketWithoutItsUnitIsShownSo() {
        final List<Field> fields = List.of(new Field("ts", CdbType.TIMESTAMP));
        final Plan.Scan stored = new Plan.Scan("v", new int[] {0}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                fields);
        assertThat(PlanText.of(new Plan.ViewScan("v", stored, stored, 0, List.of(
                new ViewInput("a", ViewMapping.EXACT, 5, null, 0, 0),
                new ViewInput("b", ViewMapping.EXACT, 0, null, 1, 2)))))
                .contains("Input a EXACT bucket=5? before=0us after=0us\n")
                .contains("Input b EXACT bucket=none before=1us after=2us\n");
    }

    /// A sort and a window say where a key's NULLs go when that is not the place of the largest value.
    @Test
    void aKeySaysWhereItsNullsGo() {
        final List<Field> fields = List.of(new Field("x", CdbType.LONG));
        final Plan source = new Plan.Source("some", List.of(), fields);
        final List<Plan.SortKey> keys = List.of(new Plan.SortKey(0, false), new Plan.SortKey(0, true),
                new Plan.SortKey(0, false, true), new Plan.SortKey(0, true, false));
        final String text = "$0, $0 desc, $0 NULLS FIRST, $0 desc NULLS LAST";
        assertThat(PlanText.of(new Plan.Sort(source, keys, -1))).contains(text);
        assertThat(PlanText.of(new Plan.Window(source, List.of(new Bound.WindowCall("row_number", List.of(),
                List.of(), keys, CdbType.LONG)), List.of(fields.getFirst(), new Field("r", CdbType.LONG)))))
                .contains(text);
    }

    /// A limit without an end says so, and an aggregate over distinct values names them so.
    @Test
    void anOpenLimitAndADistinctAggregateSaySo() {
        final List<Field> fields = List.of(new Field("x", CdbType.DOUBLE), new Field("y", CdbType.DOUBLE));
        final Plan source = new Plan.Source("some", List.of(), fields);
        assertThat(PlanText.of(new Plan.Limit(source, 2, Long.MAX_VALUE))).startsWith("Limit 2, +inf\n");
        assertThat(PlanText.of(new Plan.Limit(source, 2, 7))).startsWith("Limit 2, 7\n");
        final List<Bound> x = List.of(new Bound.Column(0, CdbType.DOUBLE));
        assertThat(PlanText.of(new Plan.Aggregate(source, List.of(), List.of(
                new Bound.Agg("sum", x, true, CdbType.DOUBLE), new Bound.Agg("sum", x, false, CdbType.DOUBLE)),
                fields))).contains("sum(distinct $0)").contains("sum($0)");
    }

    /// A join shows its condition with the operator it was written with, by which a NULL key matches or not.
    @Test
    void aJoinShowsTheOperatorOfItsKeys() {
        final List<Field> fields = List.of(new Field("x", CdbType.LONG), new Field("y", CdbType.LONG));
        final Plan left = new Plan.Source("a", List.of(), fields.subList(0, 1));
        final Plan right = new Plan.Source("b", List.of(), fields.subList(1, 2));
        final List<Bound> keys = List.of(new Bound.Column(0, CdbType.LONG), new Bound.Column(1, CdbType.LONG));
        assertThat(PlanText.of(new Plan.Join(left, right, "left",
                new Bound.Call("not_distinct_from", keys, CdbType.BOOLEAN), -1, fields)))
                .startsWith("Join left on not_distinct_from($0, $1)\n");
    }

    /// A constant TIMESTAMP is shown as its instant, and any other value as it is.
    @Test
    void aConstantIsShownByItsType() {
        final List<Field> fields = List.of(new Field("ts", CdbType.TIMESTAMP));
        final Plan source = new Plan.Source("some", List.of(), fields);
        assertThat(PlanText.of(new Plan.Project(source, List.of(new Bound.Constant(0L, CdbType.TIMESTAMP)), fields)))
                .contains("1970-01-01T00:00:00");
        assertThat(PlanText.of(new Plan.Project(source, List.of(new Bound.Constant("noon", CdbType.TIMESTAMP)),
                fields))).contains("'noon'");
    }

    /// A statement that changes the store returns no column.
    @Test
    void aChangeHasNoFields() {
        assertThat(new Plan.Truncate("t").fields()).isEmpty();
    }
}
