package dev.marregui.cdb.internal.planner;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;

/// How the query of a view made by an earlier release is written in the terms of today: each expression whose meaning
/// has changed, and only where a NULL can reach it, so the view keeps the plan that reads little.
class NullAsFalseTest {

    private static final TableDef G = new TableDef("g", List.of(new ColumnDef("at", CdbType.TIMESTAMP),
            new ColumnDef("n", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L);
    private static final TableDef T = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("host", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.LONG),
            new ColumnDef("w", CdbType.LONG),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("s", CdbType.VARCHAR),
            new ColumnDef("p", CdbType.VARCHAR),
            new ColumnDef("seen", CdbType.TIMESTAMP),
            new ColumnDef("nanos", CdbType.TIMESTAMP_NS),
            new ColumnDef("doc", CdbType.JSON)), 0, PartitionBy.DAY, List.of(), 0L);

    /// An expression over a column that can be NULL is one that answers today as it did for the earlier release, and
    /// the rule says that it changed it.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', textBlock = """
            v = w;                     not_distinct_from(v, w)
            v = NULL;                  not_distinct_from(v, null)
            v = 1;                     coalesce(=(v, 1), false)
            1 = v;                     coalesce(=(1, v), false)
            v = -9223372036854775808;  not_distinct_from(v, -9223372036854775808)
            v != w;                    distinct_from(v, w)
            v <> 1;                    distinct_from(v, 1)
            v < w;                     coalesce(<(v, w), false)
            v > 1;                     coalesce(>(v, 1), false)
            v <= 1;                    coalesce(<=(v, 1), false)
            v <= w;                    or(coalesce(<=(v, w), false), and(is_null(v), is_null(w)))
            v >= w;                    or(coalesce(>=(v, w), false), and(is_null(v), is_null(w)))
            v IN (1, 2);               coalesce(in(v, 1, 2), false)
            v IN (1, NULL);            or(coalesce(in(v, 1, null), false), and(is_null(v), is_null(null)))
            v IN (w, d);               or(coalesce(in(v, w, d), false), and(is_null(v), or(is_null(w), is_null(d))))
            1 IN (2, v);               coalesce(in(1, 2, v), false)
            v NOT IN (1, 2);           not(coalesce(in(v, 1, 2), false))
            v BETWEEN 1 AND 2;         coalesce(between(v, 1, 2), false)
            v BETWEEN 2 AND 1;         coalesce(between_symmetric(v, 2, 1), false)
            v BETWEEN w AND 1;         coalesce(between_symmetric(v, w, 1), false)
            v NOT BETWEEN 1 AND 2;     not(coalesce(between(v, 1, 2), false))
            d BETWEEN 1.5 AND 2.5;     coalesce(between(d, 1.5, 2.5), false)
            s BETWEEN 'a' AND 'b';     coalesce(between_symmetric(s, 'a', 'b'), false)
            d BETWEEN 2.5 AND 1.5;     coalesce(between_symmetric(d, 2.5, 1.5), false)
            v BETWEEN 1 AND w;         coalesce(between_symmetric(v, 1, w), false)
            v BETWEEN 1 AND NULL;      coalesce(between_symmetric(v, 1, null), false)
            v BETWEEN -9223372036854775808 AND 1;  coalesce(between_symmetric(v, -9223372036854775808, 1), false)
            1 BETWEEN 2 AND 0;         between_symmetric(1, 2, 0)
            s LIKE 'a%';               coalesce(like(s, 'a%'), false)
            s NOT ILIKE 'a%';          not(coalesce(ilike(s, 'a%'), false))
            s LIKE '';                 false
            s NOT LIKE '';             not(false)
            s LIKE p;                  and(coalesce(like(s, p), false), distinct_from(p, ''))
            s || 'x';                  concat(s, 'x')
            length(s);                 coalesce(length(s), -1)
            v + 1;                     wrapping_add(v, 1)
            v - w;                     wrapping_sub(v, w)
            v * 2;                     wrapping_mul(v, 2)
            -v;                        wrapping_neg(v)
            ts - 1;                    wrapping_sub(ts, 1)
            d::LONG;                   truncating_cast(d)
            d::TIMESTAMP;              truncating_cast(d)
            d::TIMESTAMP_NS;           truncating_cast(d)
            dateadd('d', v, ts);       wrapping_dateadd('d', v, ts)
            dateadd('d', 1, seen);     wrapping_dateadd('d', 1, seen)
            dateadd('y', 300000, ts);  wrapping_dateadd('y', 300000, ts)
            dateadd('y', 300000, 0::TIMESTAMP);  wrapping_dateadd('y', 300000, cast(0))
            array_sum(ARRAY[v, w]);    wrapping_array_sum(array literal(v, w))
            array_cum_sum(ARRAY[v]);   wrapping_array_cum_sum(array literal(v))
            dot_product(ARRAY[v], ARRAY[w]);  wrapping_dot_product(array literal(v), array literal(w))
            ARRAY[v] + ARRAY[w];       wrapping_add(array literal(v), array literal(w))
            s::BOOLEAN;                coalesce(truncating_cast(s), false)
            s::LONG;                   truncating_cast(s)
            s::DOUBLE;                 truncating_cast(s)
            seen::DATE;                seen
            d = '1f';                  coalesce(=(d, 1.0), false)
            round(2.5::DOUBLE);        round_half_up(cast(2.5))
            round(d);                  round_half_up(d)
            CASE v WHEN w THEN 1 END;  case(not_distinct_from(v, w), 1)
            seen < '2026-11-14';       coalesce(<(seen, 1794614400000000), false)
            coalesce(v, w) = 1;        coalesce(=(coalesce(v, w), 1), false)
            CASE WHEN ts > 0 THEN 1 END = 1;  coalesce(=(case(>(ts, 0), 1), 1), false)
            """)
    void anExpressionThatCanMeetANullIsWrittenAnew(final String expression, final String written) {
        final NullAsFalse rule = new NullAsFalse();

        assertThat(selected(rule, "SELECT " + expression + " FROM t")).isEqualTo(written);
        assertThat(rule.applied()).isTrue();
    }

    /// An expression that no NULL can reach keeps its plain form, and the rule does not claim to have changed it: over
    /// constants, the designated timestamp, also of a subquery, and what has a value whatever its input.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', textBlock = """
            ts > '2026-11-14';                         >(ts, 1794614400000000)
            ts BETWEEN 1 AND 2;                        between(ts, 1, 2)
            ts IN (1, 2);                              in(ts, 1, 2)
            ts NOT IN (1, 2);                          not_in(ts, 1, 2)
            date_trunc('hour', ts) = 1;                =(date_trunc('hour', ts), 1)
            ts < now();                                <(ts, now())
            coalesce(v, 0) != 1;                       !=(coalesce(v, 0), 1)
            CASE WHEN ts > 0 THEN 1 ELSE 2 END <= 1;   <=(case(>(ts, 0), 1, 2), 1)
            'a' LIKE 'b';                              like('a', 'b')
            'a' || 'b';                                ||('a', 'b')
            length('a');                               length('a')
            d + 1;                                     +(d, 1)
            -d;                                        neg(d)
            v::DOUBLE;                                 cast(v)
            v IS NULL;                                 is_null(v)
            round(d, 1);                               round(d, 1)
            dateadd('d', -1, now());                   dateadd('d', -1, now())
            array_sum(ARRAY[d]);                       array_sum(array literal(d))
            v / 2;                                     /(v, 2)
            """)
    void anExpressionWithoutNullStays(final String expression, final String plain) {
        final NullAsFalse rule = new NullAsFalse();

        assertThat(selected(rule, "SELECT " + expression + " FROM t")).isEqualTo(plain);
        assertThat(rule.applied()).isFalse();
    }

    /// The designated timestamp stays known as one that holds no NULL through a subquery, and no longer on the side of
    /// an outer join that a row can lack.
    @Test
    void theDesignatedTimestampIsNeverNullUntilAnOuterJoin() {
        assertThat(selected(new NullAsFalse(), "SELECT at2 = 1 FROM (SELECT v, ts AS at2 FROM t) q"))
                .isEqualTo("=(#1, 1)");
        assertThat(selected(new NullAsFalse(), "SELECT at = ts FROM t JOIN g ON ts = at")).isEqualTo("=(#10, ts)");
        assertThat(selected(new NullAsFalse(), "SELECT at = ts FROM t LEFT JOIN g ON ts = at"))
                .isEqualTo("coalesce(=(#10, ts), false)");
    }

    /// A timestamp in a list of interval texts is compared with the ends of each, a NULL one is in none.
    @Test
    void anIntervalListIsFalseForANull() {
        assertThat(selected(new NullAsFalse(), "SELECT seen IN ('2026-11-14') FROM t")).isEqualTo("and("
                + "coalesce(>=(seen, 1794614400000000), false), coalesce(<(seen, 1794700800000000), false))");
        assertThat(selected(new NullAsFalse(), "SELECT nanos NOT IN ('2026-11-14') FROM t")).isEqualTo("not(and("
                + "coalesce(>=(nanos, 1794614400000000000), false), "
                + "coalesce(<=(nanos, 1794700799999999999), false)))");
    }

    /// A condition drops the false put for NULL at its top and below `AND` and `OR`, where both drop the row, and keeps
    /// it below `NOT`, which would keep the one and drop the other.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', textBlock = """
            v > w;                                  >(v, w)
            v > w AND (s LIKE 'a%' OR w = 2);       and(>(v, w), or(like(s, 'a%'), =(w, 2)))
            NOT v > 1;                              not(coalesce(>(v, 1), false))
            v > w AND NOT w > 1;                    and(>(v, w), not(coalesce(>(w, 1), false)))
            v <= w;                                 or(<=(v, w), and(is_null(v), is_null(w)))
            s::BOOLEAN;                             truncating_cast(s)
            coalesce(v > 1, w > 1, false);          coalesce(coalesce(>(v, 1), false), coalesce(>(w, 1), false), false)
            coalesce(v > 1, true);                  coalesce(coalesce(>(v, 1), false), true)
            """)
    void aConditionKeepsNoFalseThatDropsTheSameRow(final String condition, final String written) {
        final Plan where = planned(new NullAsFalse(), "SELECT v FROM t WHERE " + condition);

        assertThat(text(((Plan.Filter) ((Plan.Project) where).child()).predicate())).isEqualTo(written);
    }

    /// The conditions of a `HAVING`, of a join and of a subquery over the elements of a value lose it too.
    @Test
    void everyKindOfConditionIsBare() {
        final Plan having = planned(new NullAsFalse(), "SELECT v, count() FROM t GROUP BY v HAVING count() > 1");
        assertThat(text(((Plan.Filter) having).predicate())).isEqualTo(">(#1, 1)");

        final Plan join = planned(new NullAsFalse(), "SELECT v FROM t JOIN g ON v = n AND w > 1");
        assertThat(text(((Plan.Join) ((Plan.Project) join).child()).on()))
                .isEqualTo("and(not_distinct_from(v, #11), >(w, 1))");

        final Plan each = planned(new NullAsFalse(), "SELECT v FROM t JOIN json_each(doc) e ON e.pos > 1");
        assertThat(((Plan.Project) each).child().toString()).contains(">").doesNotContain("coalesce");
        final Plan elements = planned(new NullAsFalse(),
                "SELECT (SELECT sum(pos) FROM json_each(doc) WHERE pos > 1) FROM t");
        assertThat(elements.toString()).contains(">").doesNotContain("coalesce");
    }

    /// Without the rule nothing changes: the very expression comes back.
    @Test
    void nothingChangesWithoutTheRule() {
        final Bound condition = new Bound.Call("coalesce", List.of(new Bound.Column(0, CdbType.BOOLEAN),
                new Bound.Constant(false, CdbType.BOOLEAN)), CdbType.BOOLEAN);

        assertThat(NullAsFalse.condition(condition)).isSameAs(condition);
        assertThat(NullAsFalse.present(condition)).isSameAs(condition);
        assertThat(NullAsFalse.isPresent(new Bound.Constant(1L, CdbType.LONG))).isFalse();
    }

    /// An older view keeps the bounds of its scan, the terms that skip row groups, and its filter.
    @ParameterizedTest
    @ValueSource(strings = {"host = 'a' AND ts >= '2026-11-13' AND v > 1", "ts BETWEEN '2026-11-13' AND '2026-11-14'",
            "ts IN ('2026-11-13') AND d <= 2.5", "host = 'a'", "ts > dateadd('d', -1, '2026-11-13'::TIMESTAMP)"})
    void anOlderViewKeepsItsPruning(final String condition) {
        final String sql = "SELECT v FROM t WHERE " + condition;
        final Plan today = Planner.of(ViewPlans.tables(T, G), ViewPlans.NOW, true)
                .query(ViewPlans.body(sql), Map.of()).plan();
        final Plan older = planned(new NullAsFalse(), sql);

        final Plan.Scan expected = scan(today);
        final Plan.Scan scan = scan(older);
        assertThat(expected.fromColumnUnit() != Long.MIN_VALUE || !expected.terms().isEmpty()).isTrue();
        assertThat(scan.fromColumnUnit()).isEqualTo(expected.fromColumnUnit());
        assertThat(scan.toColumnUnit()).isEqualTo(expected.toColumnUnit());
        assertThat(scan.terms()).isEqualTo(expected.terms());
        assertThat(predicate(older)).isEqualTo(predicate(today));
    }

    /// Its scan keeps a bound that is a sum or a difference too, though its filter names the operator that comes round.
    @ParameterizedTest
    @CsvSource({"ts >= '2026-11-13'::TIMESTAMP - 86400000000, 1794441600000000, 9223372036854775807",
            "ts < '2026-11-13'::TIMESTAMP + 86400000000, -9223372036854775808, 1794614400000000"})
    void anOlderViewIsPrunedByASum(final String condition, final long from, final long to) {
        final Plan.Scan scan = scan(planned(new NullAsFalse(), "SELECT v FROM t WHERE " + condition));

        assertThat(scan.fromColumnUnit()).isEqualTo(from);
        assertThat(scan.toColumnUnit()).isEqualTo(to);
    }

    /// A bound of an older view that comes round past the range is no bound of its scan: the view is planned, and its
    /// filter decides.
    @ParameterizedTest
    @ValueSource(strings = {"ts < dateadd('y', 300000, '2026-01-01'::TIMESTAMP)",
            "ts < dateadd('d', 300000000000, '2026-01-01'::TIMESTAMP)",
            "ts < '2026-01-01'::TIMESTAMP + 9223372036854775807"})
    void aBoundThatComesRoundIsNone(final String condition) {
        final Plan older = planned(new NullAsFalse(), "SELECT v FROM t WHERE " + condition);

        assertThat(scan(older).fromColumnUnit()).isEqualTo(Long.MIN_VALUE);
        assertThat(scan(older).toColumnUnit()).isEqualTo(Long.MAX_VALUE);
        assertThat(predicate(older)).contains("wrapping_");
    }

    private static Plan planned(final NullAsFalse rule, final String sql) {
        return ScopedValue.where(NullAsFalse.RULE, rule).call(() -> Planner.of(ViewPlans.tables(T, G), ViewPlans.NOW,
                true).query(ViewPlans.body(sql), Map.of()).plan());
    }

    /// The condition of the filter over the scan, as text; empty when the scan's terms are all of it.
    private static String predicate(final Plan plan) {
        return ((Plan.Project) plan).child() instanceof final Plan.Filter filter ? text(filter.predicate()) : "";
    }

    private static Plan.Scan scan(final Plan plan) {
        final Plan child = ((Plan.Project) plan).child();
        return (Plan.Scan) (child instanceof final Plan.Filter filter ? filter.child() : child);
    }

    /// The first column that `sql` selects, planned under `rule`.
    private static String selected(final NullAsFalse rule, final String sql) {
        return text(((Plan.Project) planned(rule, sql)).exprs().getFirst());
    }

    /// `b` as a call in every place, a column by its name in `t` where its type is that column's.
    private static String text(final Bound b) {
        return switch (b) {
            case Bound.Call(final String function, final List<Bound> args, final CdbType _) ->
                    args.stream().map(NullAsFalseTest::text).collect(Collectors.joining(", ", function + '(', ")"));
            case Bound.Constant(final String value, final CdbType _) -> '\'' + value + '\'';
            case Bound.Constant(final Object value, final CdbType _) -> String.valueOf(value);
            case Bound.Column(final int index, final CdbType type) -> index < T.columns().size()
                    && T.columns().get(index).type() == type ? T.columns().get(index).name() : "#" + index;
            case Bound.Agg _, Bound.WindowCall _ -> throw new AssertionError("no expression of a row: " + b);
        };
    }
}
