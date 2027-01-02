package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.DoubleBinaryOperator;
import java.util.function.Function;
import java.util.function.LongBinaryOperator;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// Every function, operator, slice, cast and aggregate over arrays answers what a plain loop over the same `double[]`
/// and `long[]` answers, bit for bit, on the serial cursors and on a parallel pool. The arrays are NULL, empty, of 1
/// to 8 elements and, in two rows, of 100,000; the elements are NULL, infinite, at the edges of their type or any
/// number. The rows sit in three day partitions, so a parallel query has three frames. The seed is printed; replay
/// with `-Dcdb.exec.seed=<seed>`.
class ArrayDifferentialTest {

    private static final long BASE_MICROS = 1_780_272_000_000_000L; // 2026-06-01T00:00:00Z
    private static final long HOUR_MICROS = 3_600_000_000L;
    private static final long NULL_LONG = Long.MIN_VALUE;
    private static final int LONG_ARRAY_ELEMENTS = 100_000;
    // more than a page of 1,024 rows in the first and the last day
    private static final int[] DAY_ROWS = {1_500, 7, 1_200};
    private static final int WORKERS = 3;

    private static final List<Case> CASES = List.of(
            new Case("ARRAY[q, 2.5, NULL, i]", r -> new double[] {r.q, 2.5, Double.NaN, real(r.i)}),
            new Case("ARRAY[i, n + 1, NULL]", r -> new long[] {r.i, r.n + 1, NULL_LONG}),
            new Case("ARRAY[1.5, -2.0]", _ -> new double[] {1.5, -2.0}),
            new Case("ARRAY[]::LONG[]", _ -> new long[0]),
            new Case("x[1]", r -> element(r.x, 1)),
            new Case("x[i]", r -> element(r.x, r.i)),
            new Case("k[i]", r -> element(r.k, r.i)),
            new Case("k[100000]", r -> element(r.k, 100_000)),
            new Case("x[n + 1 - n]", r -> element(r.x, 1)),
            new Case("x[lo:hi]", r -> slice(r.x, r.lo, r.hi)),
            new Case("k[lo:hi]", r -> slice(r.k, r.lo, r.hi)),
            new Case("x[lo:]", r -> slice(r.x, r.lo, Long.MAX_VALUE)),
            new Case("k[2:]", r -> slice(r.k, 2, Long.MAX_VALUE)),
            new Case("x[2:5][2]", r -> element((double[]) slice(r.x, 2, 5), 2)),
            new Case("k[2:][1:3]", r -> slice((long[]) slice(r.k, 2, Long.MAX_VALUE), 1, 3)),
            new Case("(x + y)[2:4]", r -> slice(each(r.x, r.y, Double::sum), 2, 4)),
            new Case("dim_length(x, 1)", r -> r.x == null ? null : (Object) (long) r.x.length),
            new Case("dim_length(k, 1)", r -> r.k == null ? null : (Object) (long) r.k.length),
            new Case("array_count(x)", r -> r.x == null ? null : (Object) values(r.x).count),
            new Case("array_count(k)", r -> r.k == null ? null : (Object) values(r.k).count),
            new Case("array_sum(x)", r -> r.x == null ? null : (Object) values(r.x).sum),
            new Case("array_sum(k / 1000000000)", r -> r.k == null ? null : (Object) sum(cut(r.k))),
            new Case("array_avg(x)", r -> r.x == null ? null : (Object) values(r.x).average()),
            new Case("array_avg(k)", r -> r.k == null ? null : (Object) values(r.k).average()),
            new Case("array_min(x)", r -> best(r.x, false)),
            new Case("array_max(x)", r -> best(r.x, true)),
            new Case("array_min(k)", r -> best(r.k, false)),
            new Case("array_max(k)", r -> best(r.k, true)),
            new Case("array_cum_sum(x)", r -> running(r.x)),
            new Case("array_cum_sum(k / 1000000000)", r -> running(cut(r.k))),
            new Case("array_position(x, x[2])", r -> position(r.x, r.x == null ? Double.NaN
                    : r.x.length < 2 ? Double.NaN : r.x[1])),
            new Case("array_position(x, 0.0)", r -> position(r.x, 0.0)),
            new Case("array_position(x, NULL)", r -> position(r.x, Double.NaN)),
            new Case("array_position(k, i)", r -> position(r.k, r.i)),
            new Case("array_position(k, 1)", r -> position(r.k, 1L)),
            new Case("dot_product(x, y)", r -> dot(r.x, r.y)),
            new Case("dot_product(k / 1000000000, m)", r -> dot(cut(r.k), r.m)),
            new Case("dot_product(x, x)", r -> dot(r.x, r.x)),
            new Case("x + y", r -> each(r.x, r.y, Double::sum)),
            new Case("x - y", r -> each(r.x, r.y, (a, b) -> a - b)),
            new Case("x * y", r -> each(r.x, r.y, (a, b) -> a * b)),
            new Case("x / y", r -> each(r.x, r.y, ArrayDifferentialTest::divided)),
            new Case("k / 1000000000 + m", r -> each(cut(r.k), r.m, Long::sum)),
            new Case("k / 1000000000 - m", r -> each(cut(r.k), r.m, (a, b) -> a - b)),
            new Case("k / 1000000000 * m", r -> each(cut(r.k), r.m, (a, b) -> a * b)),
            new Case("k / m", r -> each(r.k, r.m, ArrayDifferentialTest::divided)),
            new Case("k + m::DOUBLE[]", r -> each(reals(r.k), reals(r.m), Double::sum)),
            new Case("k * (m + 0.5)", r -> each(reals(r.k), each(reals(r.m), 0.5, Double::sum), (a, b) -> a * b)),
            new Case("x + q", r -> each(r.x, r.q, Double::sum)),
            new Case("x / q", r -> each(r.x, r.q, ArrayDifferentialTest::divided)),
            new Case("q - x", r -> each(r.x, r.q, (a, b) -> b - a)),
            new Case("q / x", r -> each(r.x, r.q, (a, b) -> divided(b, a))),
            new Case("x * i", r -> each(r.x, real(r.i), (a, b) -> a * b)),
            new Case("m + i % 1000", r -> each(r.m, rest(r.i), Long::sum)),
            new Case("m * (i % 1000)", r -> each(r.m, rest(r.i), (a, b) -> a * b)),
            new Case("i % 1000 - m", r -> each(r.m, rest(r.i), (a, b) -> b - a)),
            new Case("i / k", r -> each(r.k, r.i, (a, b) -> divided(b, a))),
            new Case("k * q", r -> each(reals(r.k), r.q, (a, b) -> a * b)),
            new Case("x = y", r -> equal(r.x, r.y)),
            new Case("x <> y", r -> r.x == null || r.y == null ? null : !same(r.x, r.y)),
            new Case("x IS DISTINCT FROM y", r -> !same(r.x, r.y)),
            new Case("k = m", r -> r.k == null || r.m == null ? null : (Object) Arrays.equals(r.k, r.m)),
            new Case("k = k::DOUBLE[]", r -> r.k == null ? null : true),
            new Case("x = x[1:]", r -> equal(r.x, r.x)),
            new Case("x IS NULL", r -> r.x == null),
            new Case("k IS NOT NULL", r -> r.k != null),
            new Case("coalesce(x, y)", r -> r.x == null ? r.y : r.x),
            new Case("coalesce(k, x)", r -> r.k == null ? r.x : reals(r.k)),
            new Case("CASE WHEN n > 9 THEN k ELSE m END", r -> r.n > 9 ? r.k : r.m),
            new Case("CASE WHEN n > 9 THEN k ELSE x END", r -> r.n > 9 ? reals(r.k) : r.x),
            new Case("k::DOUBLE[]", r -> reals(r.k)),
            new Case("x::LONG[]", r -> wholes(r.x)),
            new Case("k::VARCHAR", r -> text(r.k)),
            new Case("x::VARCHAR", r -> text(r.x)),
            new Case("k::VARCHAR::LONG[]", r -> r.k),
            new Case("x::VARCHAR::DOUBLE[]", r -> r.x),
            new Case("k::JSON::LONG[]", r -> r.k),
            new Case("x::JSON::DOUBLE[]", r -> finite(r.x)));

    // z and m hold values whose sums are the same bits in any order, so the frames' partial sums change nothing
    private static final List<Fold> FOLDS = List.of(
            new Fold("array_elem_sum(z)", rows -> byPosition(rows, r -> r.z, v -> v.count == 0 ? Double.NaN : v.sum)),
            new Fold("array_elem_avg(z)", rows -> byPosition(rows, r -> r.z, Values::average)),
            new Fold("array_elem_min(z)", rows -> byPosition(rows, r -> r.z, v -> v.min)),
            new Fold("array_elem_max(z)", rows -> byPosition(rows, r -> r.z, v -> v.max)),
            new Fold("array_elem_sum(m)", rows -> wholes(
                    byPosition(rows, r -> reals(r.m), v -> v.count == 0 ? Double.NaN : v.sum))),
            new Fold("array_elem_avg(m)", rows -> byPosition(rows, r -> reals(r.m), Values::average)),
            new Fold("array_elem_min(m)", rows -> wholes(byPosition(rows, r -> reals(r.m), v -> v.min))),
            new Fold("array_elem_max(m)", rows -> wholes(byPosition(rows, r -> reals(r.m), v -> v.max))),
            new Fold("first(x)", rows -> rows.getFirst().x),
            new Fold("last(k)", rows -> rows.getLast().k),
            new Fold("count(x)", rows -> rows.stream().filter(r -> r.x != null).count()),
            new Fold("sum(array_sum(m))", rows -> rows.stream().filter(r -> r.m != null).mapToLong(r -> sum(r.m))
                    .sum()));

    private static final List<Row> ROWS = new ArrayList<>();

    @TempDir
    private static Path root;
    private static Store store;

    @BeforeAll
    static void fill() {
        final Random random = ReferenceCursors.random("ArrayDifferentialTest");
        store = Store.open(root);
        final String create = "CREATE TABLE a (ts TIMESTAMP, n LONG, g LONG, s SYMBOL, x DOUBLE[], y DOUBLE[], "
                + "z DOUBLE[], k LONG[], m LONG[], q DOUBLE, i LONG, lo LONG, hi LONG) TIMESTAMP(ts) PARTITION BY DAY";
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(create), store::def, 0L), store, 0L);
        try (final CdbAppender appender = store.appender()) {
            for (int day = 0; day < DAY_ROWS.length; day++) {
                for (int j = 0; j < DAY_ROWS[day]; j++) {
                    final Row row = Row.next(random, ROWS.size(), j == 700);
                    ROWS.add(row);
                    row.append(appender, BASE_MICROS + 24 * day * HOUR_MICROS + j * 40_000_000L);
                }
            }
            appender.flush();
        }
    }

    @AfterAll
    static void close() {
        if (store != null) {
            store.close();
        }
    }

    /// Each expression over every row, in a `SELECT`.
    @Test
    void expressionsAnswerAsAPlainLoop() {
        for (final Case c : CASES) {
            check("SELECT " + c.sql + " FROM a", ROWS.stream().map(r -> List.of(text(c.model.apply(r)))).toList());
        }
    }

    /// Each expression as a filter's operand: the rows whose value is there, and those equal to it.
    @Test
    void filtersAnswerAsAPlainLoop() {
        for (final Case c : CASES) {
            check("SELECT n FROM a WHERE (" + c.sql + ") IS NOT NULL",
                    numbers(r -> !"null".equals(text(c.model.apply(r)))));
        }
        check("SELECT n FROM a WHERE x = y", numbers(r -> r.x != null && same(r.x, r.y)));
        check("SELECT n FROM a WHERE x <> z", numbers(r -> r.x != null && r.z != null && !same(r.x, r.z)));
        check("SELECT n FROM a WHERE k = ARRAY[1]", numbers(r -> r.k != null && r.k.length == 1 && r.k[0] == 1));
        check("SELECT n FROM a WHERE x IS NULL AND k IS NOT NULL", numbers(r -> r.x == null && r.k != null));
        check("SELECT n FROM a WHERE m[1] > 3 OR z[2] < 0", numbers(r -> r.m != null && r.m.length > 0 && r.m[0] > 3
                || r.z != null && r.z.length > 1 && r.z[1] < 0));
    }

    /// Each aggregate over the whole table, by a key, and by hour.
    @Test
    void aggregatesAnswerAsAPlainLoop() {
        for (final Fold f : FOLDS) {
            check("SELECT " + f.sql + " FROM a", List.of(List.of(text(f.model.apply(ROWS)))));
            check("SELECT g, " + f.sql + " FROM a GROUP BY g ORDER BY g", folded(f, r -> r.g));
            check("SELECT ts, " + f.sql + " FROM a SAMPLE BY 1h", folded(f, r -> r.hour() * HOUR_MICROS + BASE_MICROS));
        }
    }

    /// `LATEST ON` answers the arrays of each key's newest row, read in time order and, by the SYMBOL, newest first,
    /// and so does a query that names none.
    @Test
    void latestOnAnswersTheNewestArrays() {
        for (final String key : List.of("g", "s")) {
            check("SELECT n, x, k FROM a LATEST ON ts PARTITION BY " + key, newest(_ -> true,
                    r -> List.of(String.valueOf(r.n), text((Object) r.x), text((Object) r.k))));
            check("SELECT n, m FROM a WHERE x IS NOT NULL LATEST ON ts PARTITION BY " + key, newest(r -> r.x != null,
                    r -> List.of(String.valueOf(r.n), text((Object) r.m))));
            check("SELECT n FROM a LATEST ON ts PARTITION BY " + key, newest(_ -> true,
                    r -> List.of(String.valueOf(r.n))));
        }
    }

    // the answer's rows on the serial cursors and on a pool, each cell as its text
    private static void check(final String sql, final List<List<String>> expected) {
        final Plan plan = Planner.planned(Parser.parse(sql), store::def, 0L).plan();
        assertRows("serial: " + sql, ParallelRows.drain(SerialPlans.open(plan, store, 0L)), expected);
        try (final QueryPool pool = QueryPool.of(WORKERS)) {
            assertRows("parallel: " + sql,
                    ParallelRows.drain(Executor.open(plan, store, 0L, new QueryContext(null, pool))), expected);
        }
    }

    private static void assertRows(
            final String what, final ParallelRows.Answer answer, final List<List<String>> expected) {
        assertThat(answer.rows()).as(what).isEqualTo(expected.size());
        for (int r = 0; r < answer.rows(); r++) {
            for (int c = 0; c < answer.fields().size(); c++) {
                final String wanted = expected.get(r).get(c);
                final String got = cell(answer, c, r);
                if (!got.equals(wanted)) {
                    throw new AssertionError("wrong cell [query=" + what + ", row=" + r + ", column=" + c
                            + ", expected=" + shortened(wanted) + ", actual=" + shortened(got) + ']');
                }
            }
        }
    }

    private static String cell(final ParallelRows.Answer answer, final int c, final int r) {
        final CdbType type = answer.fields().get(c).type();
        return switch (type) {
            case BOOLEAN -> answer.bits()[c][r] == Vector.NULL_BOOLEAN ? "null"
                    : String.valueOf(answer.bits()[c][r] == 1);
            case DOUBLE -> text(Double.longBitsToDouble(answer.bits()[c][r]));
            case LONG, TIMESTAMP, TIMESTAMP_NS -> text(answer.bits()[c][r]);
            case SYMBOL, VARCHAR, JSON, UUID, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> String.valueOf(answer.texts()[c][r]);
        };
    }

    private static String shortened(final String text) {
        return text.length() > 300 ? text.substring(0, 300) + "..." : text;
    }

    private static List<List<String>> numbers(final Function<Row, Boolean> kept) {
        return ROWS.stream().filter(kept::apply).map(r -> List.of(String.valueOf(r.n))).toList();
    }

    // the last of the kept rows of each g, in the order of the table
    private static List<List<String>> newest(
            final Predicate<Row> kept, final Function<Row, List<String>> cells) {
        final Map<Long, Row> last = new TreeMap<>();
        ROWS.stream().filter(kept).forEach(r -> last.put(r.g, r));
        return last.values().stream().sorted(Comparator.comparingLong(Row::n)).map(cells).toList();
    }

    private static List<List<String>> folded(final Fold fold, final Function<Row, Long> key) {
        final Map<Long, List<Row>> groups =
                ROWS.stream().collect(Collectors.groupingBy(key, TreeMap::new, Collectors.toList()));
        return groups.entrySet().stream()
                .map(e -> List.of(String.valueOf(e.getKey()), text(fold.model.apply(e.getValue())))).toList();
    }

    // a value's text, "null" for a NULL of any type
    private static String text(final Object value) {
        return switch (value) {
            case null -> "null";
            case final Double d -> d.isNaN() ? "null" : d.toString();
            case final Long l -> l == NULL_LONG ? "null" : l.toString();
            case final double[] a -> ArraySamples.text(a);
            case final long[] a -> ArraySamples.text(a);
            default -> value.toString();
        };
    }

    private static String text(final double[] a) {
        return a == null ? null : Arrays.stream(a).mapToObj(e -> text((Object) e))
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String text(final long[] a) {
        return a == null ? null : Arrays.stream(a).mapToObj(e -> text((Object) e))
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static double real(final long value) {
        return value == NULL_LONG ? Double.NaN : value;
    }

    private static double[] reals(final long[] a) {
        return a == null ? null : Arrays.stream(a).mapToDouble(ArrayDifferentialTest::real).toArray();
    }

    // small enough that no sum and no product of a row's values leaves the range of a LONG, which is an error
    private static long[] cut(final long[] a) {
        return each(a, 1_000_000_000L, ArrayDifferentialTest::divided);
    }

    private static long rest(final long value) {
        return value == NULL_LONG ? NULL_LONG : value % 1_000;
    }

    // "a cast to LONG gives the nearest whole number, a tie the even one, and one a LONG cannot hold is NULL"
    private static long[] wholes(final double[] a) {
        return a == null ? null : Arrays.stream(a).mapToLong(e -> Double.isNaN(e) || e >= 0x1p63 || e < -0x1p63
                ? NULL_LONG : (long) Math.rint(e)).toArray();
    }

    private static double[] finite(final double[] a) {
        return a == null ? null : Arrays.stream(a).map(e -> Double.isInfinite(e) ? Double.NaN : e).toArray();
    }

    private static Object element(final double[] a, final long index) {
        return a == null || index < 1 || index > a.length ? null : (Object) a[(int) index - 1];
    }

    private static Object element(final long[] a, final long index) {
        return a == null || index < 1 || index > a.length ? null : (Object) a[(int) index - 1];
    }

    private static Object equal(final double[] a, final double[] b) {
        return a == null || b == null ? null : (Object) same(a, b);
    }

    private static Object slice(final double[] a, final long low, final long high) {
        if (a == null || low == NULL_LONG || high == NULL_LONG) {
            return null;
        }
        final List<Double> kept = new ArrayList<>();
        for (int k = 0; k < a.length; k++) {
            if (k + 1 >= low && k + 1 < high) {
                kept.add(a[k]);
            }
        }
        return kept.stream().mapToDouble(e -> e).toArray();
    }

    private static Object slice(final long[] a, final long low, final long high) {
        if (a == null || low == NULL_LONG || high == NULL_LONG) {
            return null;
        }
        final List<Long> kept = new ArrayList<>();
        for (int k = 0; k < a.length; k++) {
            if (k + 1 >= low && k + 1 < high) {
                kept.add(a[k]);
            }
        }
        return kept.stream().mapToLong(e -> e).toArray();
    }

    private static Values values(final double[] a) {
        final Values values = new Values();
        for (final double e : a) {
            values.add(e);
        }
        return values;
    }

    private static Values values(final long[] a) {
        return values(reals(a));
    }

    private static long sum(final long[] a) {
        long sum = 0;
        for (final long e : a) {
            sum += e == NULL_LONG ? 0 : e;
        }
        return sum;
    }

    private static Object best(final double[] a, final boolean max) {
        return a == null ? null : max ? values(a).max : (Object) values(a).min;
    }

    private static Object best(final long[] a, final boolean max) {
        if (a == null) {
            return null;
        }
        long best = NULL_LONG;
        for (final long e : a) {
            if (e != NULL_LONG && (best == NULL_LONG || (max ? e > best : e < best))) {
                best = e;
            }
        }
        return best;
    }

    private static double[] running(final double[] a) {
        if (a == null) {
            return null;
        }
        final double[] sums = new double[a.length];
        double sum = 0;
        for (int k = 0; k < a.length; k++) {
            sum += Double.isNaN(a[k]) ? 0 : a[k];
            sums[k] = sum;
        }
        return sums;
    }

    private static long[] running(final long[] a) {
        if (a == null) {
            return null;
        }
        final long[] sums = new long[a.length];
        long sum = 0;
        for (int k = 0; k < a.length; k++) {
            sum += a[k] == NULL_LONG ? 0 : a[k];
            sums[k] = sum;
        }
        return sums;
    }

    private static Object position(final double[] a, final double wanted) {
        for (int k = 0; a != null && k < a.length; k++) {
            if (a[k] == wanted || Double.isNaN(a[k]) && Double.isNaN(wanted)) {
                return k + 1L;
            }
        }
        return null;
    }

    private static Object position(final long[] a, final long wanted) {
        for (int k = 0; a != null && k < a.length; k++) {
            if (a[k] == wanted) {
                return k + 1L;
            }
        }
        return null;
    }

    private static Object dot(final double[] a, final double[] b) {
        if (a == null || b == null) {
            return null;
        }
        double sum = 0;
        for (int k = 0; k < a.length; k++) {
            final double product = a[k] * b[k];
            sum += Double.isNaN(product) ? 0 : product;
        }
        return sum;
    }

    private static Object dot(final long[] a, final long[] b) {
        return a == null || b == null ? null : (Object) sum(each(a, b, (p, q) -> p * q));
    }

    private static double divided(final double a, final double b) {
        return b == 0 ? Double.NaN : a / b;
    }

    private static long divided(final long a, final long b) {
        return b == 0 ? NULL_LONG : a / b;
    }

    private static double[] each(final double[] a, final double[] b, final DoubleBinaryOperator f) {
        if (a == null || b == null) {
            return null;
        }
        final double[] out = new double[a.length];
        for (int k = 0; k < a.length; k++) {
            out[k] = f.applyAsDouble(a[k], b[k]);
        }
        return out;
    }

    private static double[] each(final double[] a, final double b, final DoubleBinaryOperator f) {
        return a == null ? null : Arrays.stream(a).map(e -> f.applyAsDouble(e, b)).toArray();
    }

    private static long[] each(final long[] a, final long[] b, final LongBinaryOperator f) {
        if (a == null || b == null) {
            return null;
        }
        final long[] out = new long[a.length];
        for (int k = 0; k < a.length; k++) {
            out[k] = a[k] == NULL_LONG || b[k] == NULL_LONG ? NULL_LONG : f.applyAsLong(a[k], b[k]);
        }
        return out;
    }

    private static long[] each(final long[] a, final long b, final LongBinaryOperator f) {
        return a == null ? null : Arrays.stream(a)
                .map(e -> e == NULL_LONG || b == NULL_LONG ? NULL_LONG : f.applyAsLong(e, b)).toArray();
    }

    // "two arrays are equal with the same length and equal elements, NULL equal to NULL and 0.0 to -0.0"
    private static boolean same(final double[] a, final double[] b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.length != b.length) {
            return false;
        }
        for (int k = 0; k < a.length; k++) {
            if (a[k] != b[k] && !(Double.isNaN(a[k]) && Double.isNaN(b[k]))) {
                return false;
            }
        }
        return true;
    }

    // the answer at each position of the longest array, null without an array
    private static double[] byPosition(
            final List<Row> rows, final Function<Row, double[]> column, final Function<Values, Double> answer) {
        final List<Values> positions = new ArrayList<>();
        boolean any = false;
        for (final Row row : rows) {
            final double[] a = column.apply(row);
            any |= a != null;
            for (int k = 0; a != null && k < a.length; k++) {
                if (k == positions.size()) {
                    positions.add(new Values());
                }
                positions.get(k).add(a[k]);
            }
        }
        return any ? positions.stream().mapToDouble(answer::apply).toArray() : null;
    }

    /// An expression and its answer for one row.
    private record Case(String sql, Function<Row, Object> model) {
    }

    /// An aggregate and its answer for a group's rows.
    private record Fold(String sql, Function<List<Row>, Object> model) {
    }

    /// One row of the table: `y` is as long as `x` and `m` as `k`, a NULL aside.
    private record Row(long n, long g, double[] x, double[] y, double[] z, long[] k, long[] m, double q, long i,
                       long lo, long hi) {

        static Row next(final Random random, final int n, final boolean huge) {
            final int reals = huge ? LONG_ARRAY_ELEMENTS : random.nextInt(9);
            final int wholes = huge ? LONG_ARRAY_ELEMENTS : random.nextInt(9);
            return new Row(n, random.nextInt(6),
                    (double[]) drawn(random, CdbType.DOUBLE_ARRAY, reals), (double[]) drawn(random,
                            CdbType.DOUBLE_ARRAY, reals),
                    random.nextInt(6) == 0 ? null : exact(random, huge ? LONG_ARRAY_ELEMENTS : random.nextInt(9)),
                    (long[]) drawn(random, CdbType.LONG_ARRAY, wholes),
                    random.nextInt(6) == 0 ? null : small(random, wholes),
                    switch (random.nextInt(8)) {
                        case 0 -> Double.NaN;
                        case 1 -> 0.0;
                        case 2 -> Double.POSITIVE_INFINITY;
                        default -> random.nextGaussian() * 100;
                    }, bound(random), bound(random), bound(random));
        }

        long hour() {
            int first = 0;
            int day = 0;
            while (n >= first + DAY_ROWS[day]) {
                first += DAY_ROWS[day++];
            }
            return 24L * day + (n - first) * 40_000_000L / HOUR_MICROS;
        }

        void append(final CdbAppender appender, final long micros) {
            appender.table("a").longColumn("n", n).longColumn("g", g).stringColumn("s", "s" + g);
            if (x != null) {
                appender.doubleArrayColumn("x", x);
            }
            if (y != null) {
                appender.doubleArrayColumn("y", y);
            }
            if (z != null) {
                appender.doubleArrayColumn("z", z);
            }
            if (k != null) {
                appender.longArrayColumn("k", k);
            }
            if (m != null) {
                appender.longArrayColumn("m", m);
            }
            if (!Double.isNaN(q)) {
                appender.doubleColumn("q", q);
            }
            put(appender, "i", i);
            put(appender, "lo", lo);
            put(appender, "hi", hi);
            appender.at(micros);
        }

        private static void put(final CdbAppender appender, final String column, final long value) {
            if (value != NULL_LONG) {
                appender.longColumn(column, value);
            }
        }

        // an index or a bound: NULL, inside a short array, just outside it or far away
        private static long bound(final Random random) {
            return switch (random.nextInt(12)) {
                case 0 -> NULL_LONG;
                case 1 -> 99_999L + random.nextInt(4);
                case 2 -> Long.MAX_VALUE;
                case 3 -> -5_000_000_000L;
                default -> random.nextInt(12) - 1;
            };
        }

        private static Object drawn(final Random random, final CdbType type, final int length) {
            return length < LONG_ARRAY_ELEMENTS && random.nextInt(6) == 0 ? null
                    : ArraySamples.of(random, type, length);
        }

        private static double[] exact(final Random random, final int length) {
            final double[] a = new double[length];
            for (int k = 0; k < length; k++) {
                final int kind = random.nextInt(40);
                a[k] = kind == 0 ? Double.POSITIVE_INFINITY : kind == 1 ? Double.NEGATIVE_INFINITY
                        : kind < 8 ? Double.NaN : (random.nextInt(8_001) - 4_000) / 8.0;
            }
            return a;
        }

        private static long[] small(final Random random, final int length) {
            final long[] a = new long[length];
            for (int k = 0; k < length; k++) {
                a[k] = random.nextInt(6) == 0 ? NULL_LONG : random.nextInt(2_001) - 1_000;
            }
            return a;
        }
    }

    /// What a loop over some values keeps of them, a NULL adding nothing.
    private static final class Values {

        private long count;
        private double max = Double.NaN;
        private double min = Double.NaN;
        private double sum;

        void add(final double value) {
            if (Double.isNaN(value)) {
                return;
            }
            count++;
            sum += value;
            if (count == 1 || value > max) {
                max = value;
            }
            if (count == 1 || value < min) {
                min = value;
            }
        }

        double average() {
            return count == 0 ? Double.NaN : sum / count;
        }
    }
}
