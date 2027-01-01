package dev.marregui.cdb.internal.agg;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Aggregate;
import dev.marregui.cdb.internal.expr.ScalarFunctions;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.plan.Bound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/// Every [Aggregate] is complete: the binder types it, [Aggregates] runs it, SQL answers its value, and what can make
/// it fail is the answer written here. An entry added, removed or renamed without its row here fails.
class AggregateEntriesTest {

    private static final Map<String, Expected> EXPECTED = Map.ofEntries(
            entry("count", "x", CdbType.LONG, Aggregate.Failure.NEVER, "7"),
            entry("count_distinct", "x", CdbType.LONG, Aggregate.Failure.ANY, "6"),
            entry("sum", "x", CdbType.LONG, Aggregate.Failure.ON_TOTAL, "46"),
            entry("avg", "x", CdbType.DOUBLE, Aggregate.Failure.NEVER, "6.571428571428571"),
            entry("min", "x", CdbType.LONG, Aggregate.Failure.NEVER, "3"),
            entry("max", "x", CdbType.LONG, Aggregate.Failure.NEVER, "14"),
            entry("first", "x", CdbType.LONG, Aggregate.Failure.NEVER, "6"),
            entry("last", "x", CdbType.LONG, Aggregate.Failure.NEVER, "4"),
            entry("approx_percentile", "x, 0.5", CdbType.DOUBLE, Aggregate.Failure.ANY, "5.0"),
            entry("approx_median", "x", CdbType.DOUBLE, Aggregate.Failure.ANY, "5.0"),
            entry("percentile_disc", "x, 0.7", CdbType.LONG, Aggregate.Failure.ANY, "6"),
            entry("percentile_cont", "x, 0.3", CdbType.DOUBLE, Aggregate.Failure.ANY, "4.8"),
            entry("stddev", "x", CdbType.DOUBLE, Aggregate.Failure.ANY, "3.779644730092272"),
            entry("stddev_samp", "x", CdbType.DOUBLE, Aggregate.Failure.ANY, "3.779644730092272"),
            entry("stddev_pop", "x", CdbType.DOUBLE, Aggregate.Failure.ANY, "3.499271061118826"),
            entry("variance", "x", CdbType.DOUBLE, Aggregate.Failure.ANY, "14.285714285714286"),
            entry("var_samp", "x", CdbType.DOUBLE, Aggregate.Failure.ANY, "14.285714285714286"),
            entry("var_pop", "x", CdbType.DOUBLE, Aggregate.Failure.ANY, "12.244897959183673"),
            entry("json_array_agg", "x", CdbType.JSON, Aggregate.Failure.ANY, "[6,3,14,null,5,5,9,4]"),
            entry("json_object_agg", "k, x", CdbType.JSON, Aggregate.Failure.ANY,
                    "{\"a\":6,\"b\":3,\"c\":14,\"d\":null,\"e\":5,\"f\":5,\"g\":9,\"h\":4}"),
            entry("array_elem_sum", "a", CdbType.LONG_ARRAY, Aggregate.Failure.ANY, "[15,1]"),
            entry("array_elem_avg", "a", CdbType.DOUBLE_ARRAY, Aggregate.Failure.ANY, "[5.0,1.0]"),
            entry("array_elem_min", "a", CdbType.LONG_ARRAY, Aggregate.Failure.ANY, "[3,1]"),
            entry("array_elem_max", "a", CdbType.LONG_ARRAY, Aggregate.Failure.ANY, "[7,1]"));

    private static final Map<String, CdbType> COLUMNS =
            Map.of("x", CdbType.LONG, "k", CdbType.VARCHAR, "a", CdbType.LONG_ARRAY);

    @TempDir
    private Path root;

    /// The entries are the names with an expected answer, each found by its own name, and none is also a scalar
    /// function, which would answer for it.
    @Test
    void namesAreKnownInOnePlace() {
        assertThat(Arrays.stream(Aggregate.values()).map(Aggregate::sqlName))
                .containsExactlyInAnyOrderElementsOf(EXPECTED.keySet());
        for (final Aggregate aggregate : Aggregate.values()) {
            final String name = aggregate.sqlName();
            assertThat(Aggregate.of(name)).as(name).isSameAs(aggregate);
            assertThat(Signatures.isAggregate(name)).as(name).isTrue();
            assertThat(ScalarFunctions.returnType(name, List.of(CdbType.LONG))).as(name).isNull();
        }
    }

    /// SQL gives each aggregate's type and value over the rows 6, 3, 14, NULL, 5, 5, 9 and 4, which each gives another
    /// answer of where it can.
    @Test
    void sqlAnswersEveryAggregate() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (x LONG, k VARCHAR, a LONG[])");
            cdb.run("INSERT INTO t VALUES (6, 'a', ARRAY[5, 1]), (3, 'b', ARRAY[3]), (14, 'c', ARRAY[7]),"
                    + " (NULL, 'd', NULL), (5, 'e', NULL), (5, 'f', NULL), (9, 'g', NULL), (4, 'h', NULL)");
            EXPECTED.forEach((name, expected) -> {
                final String call = name + '(' + expected.args + ')';
                final CdbResult typed = cdb.run("SELECT " + call + " FROM t");
                assertThat(typed.type(0)).as(call).isEqualTo(expected.type);
                if (expected.type == CdbType.DOUBLE) {
                    // a running sum may round its last digit otherwise than the textbook formula
                    assertThat(typed.getDouble(0, 0)).as(call)
                            .isCloseTo(Double.parseDouble(expected.value), within(1e-12));
                } else {
                    assertThat(cdb.run("SELECT (" + call + ")::VARCHAR FROM t").getText(0, 0)).as(call)
                            .isEqualTo(expected.value);
                }
            });
        }
    }

    /// Each aggregate, over the same arguments, can fail as expected: never, on its total, or otherwise.
    @Test
    void eachAggregateFailsAsItsEntrySays() {
        EXPECTED.forEach((name, expected) -> {
            final Bound.Agg agg = new Bound.Agg(name, expected.bound(), false, expected.type);
            assertThat(Aggregates.cannotFail(agg)).as(name).isEqualTo(expected.failure == Aggregate.Failure.NEVER);
            assertThat(Aggregates.failsOnlyOnItsTotal(agg)).as(name)
                    .isEqualTo(expected.failure == Aggregate.Failure.ON_TOTAL);
            assertThat(Aggregate.of(name).failure(expected.bound().getFirst().type(), expected.type)).as(name)
                    .isEqualTo(expected.failure);
        });
    }

    /// `count_if` is an aggregate to the binder that no accumulator runs: the planner writes a `sum` in its place.
    @Test
    void countIfIsRewritten() {
        assertThat(Signatures.isAggregate("count_if")).isTrue();
        assertThat(Aggregate.of("count_if")).isNull();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (x LONG)");
            cdb.run("INSERT INTO t VALUES (5), (3), (7), (NULL)");
            final CdbResult result = cdb.run("SELECT count_if(x > 4) FROM t");
            assertThat(result.type(0)).isEqualTo(CdbType.LONG);
            assertThat(result.getLong(0, 0)).isEqualTo(2L);
        }
    }

    /// A name in no entry is no aggregate to the binder, has no accumulator and is never said to be safe.
    @Test
    void unknownNameIsRefusedByBoth() {
        final String name = "no_such_aggregate";
        final Bound.Agg agg = new Bound.Agg(name, List.of(new Bound.Column(0, CdbType.LONG)), false, CdbType.LONG);
        assertThat(Signatures.isAggregate(name)).isFalse();
        assertThatThrownBy(() -> Signatures.returnType(name, List.of(CdbType.LONG))).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> Aggregates.create(agg)).isInstanceOf(CdbException.class);
        assertThat(Aggregates.cannotFail(agg)).isFalse();
        assertThat(Aggregates.failsOnlyOnItsTotal(agg)).isFalse();
    }

    private static Map.Entry<String, Expected> entry(
            final String name,
            final String args,
            final CdbType type,
            final Aggregate.Failure failure,
            final String value
    ) {
        return Map.entry(name, new Expected(args, type, failure, value));
    }

    private record Expected(String args, CdbType type, Aggregate.Failure failure, String value) {

        private List<Bound> bound() {
            return Stream.of(args.split(", ")).<Bound>map(arg -> COLUMNS.containsKey(arg)
                    ? new Bound.Column(0, COLUMNS.get(arg))
                    : new Bound.Constant(Double.valueOf(arg), CdbType.DOUBLE)).toList();
        }
    }
}
