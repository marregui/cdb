package dev.marregui.cdb.internal.planner;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// The planner gives a scan the terms of its filter's top-level AND comparisons of a column with a plan-time constant,
/// in the filter's domain, leaves out what it cannot coerce exactly, reads a LATEST ON's scan newest first behind its
/// switch, and tells an ORDER BY's sort how many rows a LIMIT reads.
class ScanTermsTest {

    private static final long NOW = Times.parse("2026-11-14T12:00:00", 0);
    private static final long AT = Times.parse("2026-11-14T00:00:00", 0);

    private static final Map<String, TableDef> TABLES = Map.of("t", new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("x", CdbType.LONG),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("s", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("b", CdbType.BOOLEAN),
            new ColumnDef("at", CdbType.TIMESTAMP)), 0, PartitionBy.DAY, List.of(), 0));

    private static Plan plan(final String sql, final boolean scanShortcuts) {
        return Planner.plan(Parser.parse(sql), name -> TABLES.get(name.toLowerCase(Locale.ROOT)), NOW,
                PlannerTest::sourceFields, scanShortcuts);
    }

    /// The first plan of `type` on the way down from `plan` through single-child plans.
    static <T extends Plan> T find(final Plan plan, final Class<T> type) {
        Plan p = plan;
        while (!type.isInstance(p)) {
            p = switch (p) {
                case Plan.Filter(final Plan child, final Bound _) -> child;
                case Plan.Project(final Plan child, final List<Bound> _, final List<?> _) -> child;
                case Plan.LatestOn(final Plan child, final int _, final int[] _, final boolean _) -> child;
                case Plan.Sort(final Plan child, final List<Plan.SortKey> _, final long _) -> child;
                case Plan.Limit(final Plan child, final long _, final long _) -> child;
                case Plan.Shared(final String _, final Plan child) -> child;
                case Plan.Window(final Plan child, final List<Bound.WindowCall> _, final List<?> _) -> child;
                case Plan.Aggregate(final Plan child, final List<Bound> _, final List<Bound.Agg> _, final List<?> _) ->
                        child;
                case Plan.Scan _, Plan.Source _, Plan.SampleBy _, Plan.Distinct _, Plan.SetOp _,
                     Plan.Join _, Plan.AsOfJoin _, Plan.JsonEach _, Plan.CreateTable _, Plan.Update _, Plan.Insert _,
                     Plan.AddColumns _,
                     Plan.SetTtl _, Plan.SetCompression _, Plan.SetJsonSchema _, Plan.Explain _, Plan.DropTable _,
                     Plan.Truncate _,
                     Plan.DropPartitions _,
                     Plan.Delete _, Plan.DropColumn _, Plan.RenameColumn _, Plan.Backup _,
                     Plan.FileScan _, Plan.ViewScan _, Plan.CreateView _, Plan.DropView _, Plan.SetRefresh _,
                     Plan.RefreshView _ ->
                        throw new AssertionError("cannot find " + type.getSimpleName() + " in " + plan);
            };
        }
        return type.cast(p);
    }

    private static List<Plan.ScanTerm> terms(final String where) {
        return find(plan("SELECT * FROM t WHERE " + where, true), Plan.Scan.class).terms();
    }

    private static List<Plan.ScanTerm> termsOf(final String function, final Bound... args) {
        return ScanTerms.of(new Bound.Call(function, List.of(args), CdbType.BOOLEAN),
                Planner.scan(TABLES.get("t")).fields(), 0, NOW);
    }

    private static Plan filtered(final String function, final Bound... args) {
        return Pushdown.filter(Planner.of(TABLES::get, NOW, true), Planner.scan(TABLES.get("t")),
                new Bound.Call(function, List.of(args), CdbType.BOOLEAN), 0);
    }

    private static Bound predicate(final String where) {
        return find(plan("SELECT * FROM t WHERE " + where, true), Plan.Filter.class).predicate();
    }

    private static Plan.ScanTerm longTerm(final int column, final Compare op, final long value) {
        return new Plan.ScanTerm(column, op, value, Double.NaN, null);
    }

    private static Plan.ScanTerm doubleTerm(final Compare op, final double value) {
        return new Plan.ScanTerm(2, op, Long.MIN_VALUE, value, null);
    }

    private static Plan.ScanTerm textTerm(final int column, final Compare op, final String value) {
        return new Plan.ScanTerm(column, op, Long.MIN_VALUE, Double.NaN, value);
    }

    /// Each operator on a LONG, DOUBLE and non-designated TIMESTAMP column, `=` and `!=` on SYMBOL and VARCHAR, each
    /// AND term in order.
    @Test
    void comparisonsWithConstantsBecomeTerms() {
        assertThat(terms("x = 1 AND x != 2 AND x < 3 AND x <= 4 AND x > 5 AND x >= 6")).containsExactly(
                longTerm(1, Compare.EQ, 1), longTerm(1, Compare.NE, 2), longTerm(1, Compare.LT, 3),
                longTerm(1, Compare.LE, 4), longTerm(1, Compare.GT, 5), longTerm(1, Compare.GE, 6));
        assertThat(terms("d = 1.5 AND d != -2.5 AND d < 3.5 AND d <= 4.5 AND d > 5.5 AND d >= 6.5")).containsExactly(
                doubleTerm(Compare.EQ, 1.5), doubleTerm(Compare.NE, -2.5), doubleTerm(Compare.LT, 3.5),
                doubleTerm(Compare.LE, 4.5), doubleTerm(Compare.GT, 5.5), doubleTerm(Compare.GE, 6.5));
        assertThat(terms("s = 'a' AND v != 'q' AND at >= '2026-11-14T00:00:00.000000Z'")).containsExactly(
                textTerm(3, Compare.EQ, "a"), textTerm(4, Compare.NE, "q"), longTerm(6, Compare.GE, AT));
    }

    /// A constant on the left flips the operator; BETWEEN is two terms, its bounds as written, so that
    /// reversed ones keep no value; SYMMETRIC puts them in order.
    @Test
    void constantsOnTheLeftAndBetween() {
        assertThat(terms("5 < x AND 2.5 >= d")).containsExactly(longTerm(1, Compare.GT, 5),
                doubleTerm(Compare.LE, 2.5));
        assertThat(terms("x BETWEEN 9 AND 3")).containsExactly(longTerm(1, Compare.GE, 9), longTerm(1, Compare.LE, 3));
        assertThat(terms("d BETWEEN 1.5 AND -1.5")).containsExactly(doubleTerm(Compare.GE, 1.5),
                doubleTerm(Compare.LE, -1.5));
        final Bound x = new Bound.Column(1, CdbType.LONG);
        final Bound d = new Bound.Column(2, CdbType.DOUBLE);
        for (final long[] bounds : new long[][] {{9L, 3L}, {3L, 9L}}) {
            final Bound low = new Bound.Constant(bounds[0], CdbType.LONG);
            final Bound high = new Bound.Constant(bounds[1], CdbType.LONG);
            assertThat(termsOf("between_symmetric", x, low, high))
                    .containsExactly(longTerm(1, Compare.GE, 3), longTerm(1, Compare.LE, 9));
            assertThat(termsOf("between_symmetric", d, low, high))
                    .containsExactly(doubleTerm(Compare.GE, 3.0), doubleTerm(Compare.LE, 9.0));
        }
    }

    /// Constants are coerced as the comparison coerces them: an integer against DOUBLE is that double, `now()` and an
    /// ISO string against TIMESTAMP are their micros; a fraction against LONG is compared as DOUBLE, so it is left out.
    @Test
    void constantsAreCoercedAsTheComparisonCoercesThem() {
        assertThat(terms("d = 2")).containsExactly(doubleTerm(Compare.EQ, 2.0));
        assertThat(terms("at < now()")).containsExactly(longTerm(6, Compare.LT, NOW));
        assertThat(terms("at != '2026-11-14T00:00:00.000000Z'")).containsExactly(longTerm(6, Compare.NE, AT));
        assertThat(terms("x = 2.5")).isEmpty();
    }

    /// Left out: NULL, OR, NOT, an expression of a column, a column against a column, a DOUBLE zero of either sign,
    /// a SYMBOL or VARCHAR range, a BOOLEAN, and the designated timestamp's bounds (the range holds them); its `!=` is
    /// a term.
    @Test
    void whatCannotBeCoercedExactlyIsLeftOut() {
        for (final String where : List.of("x = NULL", "x != NULL", "d = NULL", "s = NULL", "x > 1 OR d < 2",
                "NOT (x > 1)", "x + 1 > 1", "x = x", "d = 0.0", "d != -0.0", "d BETWEEN -0.0 AND 1.5", "d < 0",
                "s > 'a'", "v <= 'q'", "b = true", "ts >= '2026-11-14T00:00:00.000000Z'",
                "ts BETWEEN '2026-11-14T00:00:00.000000Z' AND '2026-11-15T00:00:00.000000Z'")) {
            assertThat(terms(where)).as(where).isEmpty();
        }
        assertThat(terms("ts != '2026-11-14T00:00:00.000000Z' AND (x > 1 OR x < 0) AND x < 9"))
                .containsExactly(longTerm(0, Compare.NE, AT), longTerm(1, Compare.LT, 9));
    }

    /// IS DISTINCT FROM and its negation keep or drop a NULL by themselves, which no scan term does: they give none, on
    /// any type, and do not count as the exact text comparison that lets the filter go.
    @Test
    void distinctFromGivesNoTerm() {
        final Map<Integer, Object> values = Map.of(0, AT, 1, 5L, 2, 1.5, 3, "a", 4, "q", 6, AT);
        final List<Field> fields = Planner.scan(TABLES.get("t")).fields();
        for (final String function : List.of("distinct_from", "not_distinct_from")) {
            values.forEach((column, value) -> {
                final CdbType type = fields.get(column).type();
                final Bound[] args = {new Bound.Column(column, type), new Bound.Constant(value, type)};
                assertThat(termsOf(function, args)).as("%s %s", function, type).isEmpty();
                final Bound term = new Bound.Call(function, List.of(args), CdbType.BOOLEAN);
                assertThat(ScanTerms.comparison(term, fields)).as("%s %s", function, type).isSameAs(term);
                assertThat(ScanTerms.exact(term, termsOf(function, args), fields))
                        .as("%s %s", function, type).isFalse();
                assertThat(ScanTerms.textRanges(List.of(term), fields)).as("%s %s", function, type).isEmpty();
            });
        }
    }

    /// BETWEEN over a computed value gives no term, as the scan compares stored values only.
    @Test
    void betweenOverAComputedValueGivesNoTerm() {
        final Bound one = new Bound.Constant(1L, CdbType.LONG);
        final Bound next = new Bound.Call("+", List.of(new Bound.Column(1, CdbType.LONG), one), CdbType.LONG);
        for (final String function : List.of("between", "between_symmetric")) {
            assertThat(termsOf(function, next, one, new Bound.Constant(9L, CdbType.LONG))).as(function).isEmpty();
        }
    }

    /// BETWEEN on the designated timestamp bounds the scan from its first bound to just after its second; reversed
    /// bounds leave it no row. The scan alone answers both.
    @Test
    void betweenOnTheTimestampBoundsTheRange() {
        final long day = Times.parse("2026-11-15T00:00:00", 0);
        final Bound ts = new Bound.Column(0, CdbType.TIMESTAMP);
        final Bound low = new Bound.Constant(AT, CdbType.TIMESTAMP);
        final Bound high = new Bound.Constant(day, CdbType.TIMESTAMP);
        assertThat(filtered("between", ts, low, high)).isInstanceOfSatisfying(Plan.Scan.class, scan -> {
            assertThat(scan.fromColumnUnit()).isEqualTo(AT);
            assertThat(scan.toColumnUnit()).isEqualTo(day + 1);
        });
        assertThat(filtered("between", ts, high, low)).isInstanceOfSatisfying(Plan.Scan.class, scan -> {
            assertThat(scan.fromColumnUnit()).isZero();
            assertThat(scan.toColumnUnit()).isZero();
        });
    }

    /// A filter made only of comparisons with constants is planned as the scan alone, as its terms are exact; a NULL
    /// constant, a zero against a DOUBLE, a constant that does not survive UTF-8 (a lone surrogate) or an OR keep the
    /// filter, and such a constant gives no term.
    @Test
    void aFilterOfExactTermsIsTheScanAlone() {
        for (final String where : List.of("s = 'a'", "v != 'x'", "s = 'a' AND v != 'x'", "'a' = s", "s = 'a' AND x > 1",
                "x != 1 AND d <= 2.5 AND x BETWEEN 1 AND 5", "x < 2.5", "at != '2026-11-14T00:00:00.000000Z'")) {
            assertThat(plan("SELECT * FROM t WHERE " + where, true)).as(where).isInstanceOf(Plan.Scan.class);
        }
        for (final String where : List.of("s = 'a' AND d > 0", "s = NULL", "s = 'a' OR v = 'x'", "s = '\uD800'")) {
            assertThat(plan("SELECT * FROM t WHERE " + where, true)).as(where).isInstanceOf(Plan.Filter.class);
        }
        assertThat(terms("s = '\uD800'")).isEmpty();
        assertThat(plan("SELECT * FROM t WHERE s = 'a'", false)).isInstanceOf(Plan.Filter.class);
        assertThat(find(plan("SELECT * FROM t WHERE s = 'a'", false), Plan.Scan.class).terms()).isEmpty();
    }

    /// A bound on the designated timestamp by a constant leaves the filter, as the scan's range holds it, on either
    /// side of the operator and in BETWEEN; the terms the scan does not decide stay, in their order.
    @Test
    void theFilterKeepsOnlyWhatTheScanDoesNotDecide() {
        final String from = "'2026-11-14T00:00:00.000000Z'";
        final String to = "'2026-11-15T00:00:00.000000Z'";
        final long day = Times.parse("2026-11-15T00:00:00", 0);
        for (final String where : List.of("ts >= " + from + " AND ts < " + to, from + " <= ts AND " + to + " > ts",
                "ts >= " + from + " AND s = 'a' AND ts < " + to)) {
            final Plan plan = plan("SELECT * FROM t WHERE " + where, true);
            assertThat(plan).as(where).isInstanceOf(Plan.Scan.class);
            assertThat(((Plan.Scan) plan).fromColumnUnit()).as(where).isEqualTo(AT);
            assertThat(((Plan.Scan) plan).toColumnUnit()).as(where).isEqualTo(day);
        }
        for (final String where : List.of("ts BETWEEN " + to + " AND " + from, "ts = " + from, "ts > " + from,
                "ts <= " + from)) {
            assertThat(plan("SELECT * FROM t WHERE " + where, true)).as(where).isInstanceOf(Plan.Scan.class);
        }
        assertThat(predicate("ts >= " + from + " AND x + 1 > 1 AND s = 'a' AND ts < " + to
                + " AND d < 2.5 AND d != 0")).isEqualTo(predicate("x + 1 > 1 AND d != 0"));
    }

    /// The filter keeps a time bound that the range may not hold exactly: one at the last instant or just before it,
    /// where the range's end is open, NULL, and a value that is not a constant. With a term that can fail, and
    /// with the shortcuts off, it keeps every term.
    @Test
    void aTimeBoundTheRangeMayNotHoldStaysInTheFilter() {
        final String at = "'2026-11-14T00:00:00.000000Z'";
        for (final String where : List.of("ts = NULL", "ts BETWEEN NULL AND " + at, "ts < now()", "at < now()")) {
            assertThat(plan("SELECT * FROM t WHERE " + where, true)).as(where).isInstanceOf(Plan.Filter.class);
        }
        final Bound ts = new Bound.Column(0, CdbType.TIMESTAMP);
        for (final long value : new long[] {Long.MIN_VALUE, Long.MAX_VALUE - 1, Long.MAX_VALUE}) {
            final Bound edge = new Bound.Constant(value, CdbType.TIMESTAMP);
            for (final String op : List.of("=", "<", "<=", ">", ">=")) {
                assertThat(filtered(op, ts, edge)).as("ts %s %d", op, value).isInstanceOf(Plan.Filter.class);
                assertThat(filtered(op, edge, ts)).as("%d %s ts", value, op).isInstanceOf(Plan.Filter.class);
            }
            assertThat(filtered("between", ts, new Bound.Constant(1L, CdbType.TIMESTAMP), edge))
                    .as("ts between 1 and %d", value).isInstanceOf(Plan.Filter.class);
        }
        assertThat(filtered("<=", ts, new Bound.Constant(Long.MAX_VALUE - 2, CdbType.TIMESTAMP)))
                .isInstanceOf(Plan.Scan.class);
        final String unsafe = "ts >= " + at + " AND s IN ('a') AND x > 90.5 AND substring(v, 1, x) = 'p'";
        assertThat(predicate(unsafe)).isEqualTo(
                find(plan("SELECT * FROM t WHERE " + unsafe, false), Plan.Filter.class).predicate());
        assertThat(terms(unsafe)).isEmpty();
        assertThat(plan("SELECT * FROM t WHERE ts >= " + at, false)).isInstanceOf(Plan.Filter.class);
    }

    /// A SYMBOL's IN of one text is its equality: the scan alone answers it. IN of more values, of NULL or of a text
    /// that does not survive UTF-8, NOT IN, and IN over a VARCHAR stay a filter without a term.
    @Test
    void aSymbolInOneTextIsAnEquality() {
        final Plan plan = plan("SELECT * FROM t WHERE s IN ('a')", true);
        assertThat(plan).isInstanceOf(Plan.Scan.class);
        assertThat(((Plan.Scan) plan).terms()).containsExactly(textTerm(3, Compare.EQ, "a"));
        for (final String where : List.of("s IN ('a', 'b')", "s IN (NULL)", "s IN ('\uD800')", "s NOT IN ('a')",
                "v IN ('p')")) {
            assertThat(plan("SELECT * FROM t WHERE " + where, true)).as(where).isInstanceOf(Plan.Filter.class);
            assertThat(terms(where)).as(where).isEmpty();
        }
    }

    /// A LONG column ordered against a fraction gives a term with the whole number next to it, which keeps the same
    /// rows, so the scan alone answers it; none from 2^53 on, where doubles skip whole numbers, nor for `=` and `!=`.
    @Test
    void aLongAgainstAFractionGivesAWholeTerm() {
        assertThat(terms("x > 90.5 AND x <= 90.5 AND x < 90.5 AND x >= 90.5")).containsExactly(
                longTerm(1, Compare.GT, 90), longTerm(1, Compare.LE, 90), longTerm(1, Compare.LT, 91),
                longTerm(1, Compare.GE, 91));
        assertThat(terms("-90.5 < x AND -90.5 >= x AND -90.5 > x AND -90.5 <= x")).containsExactly(
                longTerm(1, Compare.GT, -91), longTerm(1, Compare.LE, -91), longTerm(1, Compare.LT, -90),
                longTerm(1, Compare.GE, -90));
        assertThat(terms("x > 90.0 AND x < 9007199254740991.0")).containsExactly(longTerm(1, Compare.GT, 90),
                longTerm(1, Compare.LT, 9_007_199_254_740_991L));
        assertThat(plan("SELECT * FROM t WHERE x > 90.5", true)).isInstanceOf(Plan.Scan.class);
        for (final String where : List.of("x < 9007199254740992.0", "x > -9007199254740992.0", "x > 1e300",
                "x = 90.5", "x != 90.5")) {
            assertThat(terms(where)).as(where).isEmpty();
        }
    }

    /// `ORDER BY … LIMIT n` and `LIMIT lo, hi` tell the sort the first n or the larger bound's rows are read (bounds
    /// given high to low are swapped by the limit); a LIMIT from the end leaves it unbounded.
    @Test
    void limitTellsTheSortHowManyRowsAreRead() {
        assertThat(find(plan("SELECT * FROM t ORDER BY x LIMIT 5", true), Plan.Sort.class).limit()).isEqualTo(5);
        assertThat(find(plan("SELECT * FROM t ORDER BY x DESC LIMIT 2, 7", true), Plan.Sort.class).limit())
                .isEqualTo(7);
        assertThat(find(plan("SELECT * FROM t ORDER BY x LIMIT 7, 0", true), Plan.Sort.class).limit()).isEqualTo(7);
        assertThat(find(plan("SELECT * FROM t ORDER BY x LIMIT -3", true), Plan.Sort.class).limit()).isEqualTo(-1);
        assertThat(find(plan("SELECT * FROM t ORDER BY x", true), Plan.Sort.class).limit()).isEqualTo(-1);
    }

    /// LATEST ON the designated timestamp over a scan or a filtered scan reads it newest first when the switch is on,
    /// in time order when it is off; LATEST ON another timestamp column keeps time order.
    @Test
    void latestOnReadsNewestFirstBehindTheSwitch() {
        for (final String sql : List.of("SELECT * FROM t LATEST ON ts PARTITION BY s",
                "SELECT * FROM t WHERE x > 1 LATEST ON ts PARTITION BY s")) {
            final Plan on = plan(sql, true);
            assertThat(find(on, Plan.LatestOn.class).newestFirst()).as(sql).isTrue();
            assertThat(find(on, Plan.Scan.class).newestFirst()).as(sql).isTrue();
            final Plan off = plan(sql, false);
            assertThat(find(off, Plan.LatestOn.class).newestFirst()).as(sql).isFalse();
            assertThat(find(off, Plan.Scan.class).newestFirst()).as(sql).isFalse();
        }
        final Plan other = plan("SELECT * FROM t LATEST ON at PARTITION BY s", true);
        assertThat(find(other, Plan.LatestOn.class).newestFirst()).isFalse();
        assertThat(find(other, Plan.Scan.class).newestFirst()).isFalse();
    }
}
