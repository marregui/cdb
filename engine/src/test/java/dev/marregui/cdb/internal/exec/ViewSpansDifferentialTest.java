package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.planner.ViewPlanner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

import static org.assertj.core.api.Assertions.assertThat;

/// The span arithmetic of a view against brute force: the whole query is run before and after one row comes, and every
/// output row that differs must lie in what [ViewSpans#touched] says of that row's time. The query restricted to a span
/// must give the rows of the whole query in that span.
class ViewSpansDifferentialTest {

    private static final long NOW = 1_794_830_400_000_000L;
    private static final long SEED = Long.getLong("cdb.viewspans.seed", System.nanoTime());
    private static final String[] BUCKETS = {"SAMPLE 1U", "SAMPLE 7U", "SAMPLE 1T", "SAMPLE 13T", "SAMPLE 1s",
            "SAMPLE 7s", "SAMPLE 1m", "SAMPLE 7m", "SAMPLE 1h", "SAMPLE 5h", "SAMPLE 1d", "SAMPLE 7d", "SAMPLE 13d",
            "SAMPLE 1M", "SAMPLE 5M", "SAMPLE 7M", "SAMPLE 1y", "SAMPLE 3y", "FLOOR 1w", "FLOOR 2w", "FLOOR 5w",
            "FLOOR w", "FLOOR 7M", "FLOOR 3y", "FLOOR 90m", "FLOOR 7d", "FLOOR 1U", "FLOOR 3T",
            "TRUNC microsecond", "TRUNC millisecond", "TRUNC second", "TRUNC minute", "TRUNC hour", "TRUNC day",
            "TRUNC week", "TRUNC month", "TRUNC quarter", "TRUNC year"};
    private static final String[] NANOS = {"SAMPLE 1n", "SAMPLE 7n", "SAMPLE 1500n", "SAMPLE 999999937n", "FLOOR 1n",
            "FLOOR 1500n", "FLOOR 1000003n", "TRUNC nanosecond"};
    private static final String[] TOLERANCES = {"0s", "1U", "999U", "1s", "7m", "36h", "400d", "500n", "1500n", "1w"};

    @TempDir
    private Path root;

    /// One bucketed table, and an ASOF JOIN with and without a bucket over it, of both timestamp types.
    @Test
    void whatAChangeMovesLiesInWhatItTouches() {
        System.out.println("ViewSpansDifferentialTest seed=" + SEED);
        final Random random = new Random(SEED);
        final List<String> wrong = new ArrayList<>();
        final List<String> refused = new ArrayList<>();
        int cases = 0;
        try (final Store store = Store.open(root)) {
            for (final boolean nanos : new boolean[] {false, true}) {
                final List<String> specs = new ArrayList<>(List.of(BUCKETS));
                if (nanos) {
                    specs.addAll(List.of(NANOS));
                }
                for (final String spec : specs) {
                    cases += table(store, random, nanos, exact(spec), spec, "0s", wrong, refused);
                }
                for (final String tolerance : TOLERANCES) {
                    cases += table(store, random, nanos, "SELECT t.ts AS b, t.id AS i, q.id AS r FROM t"
                            + " ASOF JOIN q ON (k) TOLERANCE " + tolerance, "", tolerance, wrong, refused);
                    final String spec = BUCKETS[random.nextInt(BUCKETS.length)];
                    cases += table(store, random, nanos, "SELECT " + call(spec, "t.ts") + " AS b, sum(t.id) AS i,"
                            + " sum(q.id) AS r FROM t ASOF JOIN q ON (k) TOLERANCE " + tolerance + " GROUP BY b",
                            spec, tolerance, wrong, refused);
                }
            }
        }
        System.out.println("ViewSpansDifferentialTest cases=" + cases + " refused=" + refused);
        assertThat(wrong).as("seed " + SEED + ", cases " + cases).isEmpty();
    }

    /// At the ends of time and at random: a time touches at least itself, whole buckets touch themselves, and what an
    /// output covers touches nothing outside of it.
    @Test
    void theArithmeticHoldsAtTheEndsOfTime() {
        final Random random = new Random(SEED);
        final long[] edges = {Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MIN_VALUE + 86_400_000_000L,
                Long.MIN_VALUE / 1000, Long.MIN_VALUE / 1000 - 1, -1L, 0L, 1L, Long.MAX_VALUE / 1000,
                Long.MAX_VALUE / 1000 + 1, Long.MAX_VALUE - 86_400_000_000L, Long.MAX_VALUE - 1, Long.MAX_VALUE};
        final long[] reaches = {0L, 1L, 999L, 86_400_000_000L, 31_557_600_000_000_000L};
        final List<String> wrong = new ArrayList<>();
        int cases = 0;
        for (final String unit : List.of("n", "U", "T", "s", "m", "h", "d", "w", "M", "y")) {
            for (final long count : new long[] {0L, 1L, 3L, 7L, 90L, Integer.MAX_VALUE}) {
                for (final long after : reaches) {
                    for (int i = 0; i < 60; i++) {
                        final long a = i < edges.length ? edges[i] : random.nextLong() >> random.nextInt(40);
                        final long b = i % 3 == 0 ? edges[random.nextInt(edges.length)] : a;
                        final long from = Math.min(a, b);
                        final long to = Math.max(a, b);
                        final ViewInput in = new ViewInput("t", ViewMapping.BOUNDED, count, unit, 0L, after);
                        final ViewInput own = new ViewInput("t", ViewMapping.EXACT, count, unit, 0L, 0L);
                        final String at = count + unit + " after=" + after + " [" + from + ", " + to + ']';
                        cases++;
                        final TimeSpans asked = TimeSpans.of(from, to);
                        final TimeSpans touched = ViewSpans.touched(in, asked);
                        if (!asked.minus(touched).isEmpty()) {
                            wrong.add("touched leaves out the time itself " + at);
                        }
                        final TimeSpans whole = ViewSpans.touched(own, asked);
                        if (!"n".equals(unit) && !ViewSpans.touched(own, whole).minus(whole).isEmpty()) {
                            wrong.add("whole buckets touch others " + at);
                        }
                        final TimeSpans covered = ViewSpans.covered(in, whole);
                        // the first time there is stands for NULL: no row has it
                        if (!ViewSpans.touched(in, covered.minus(TimeSpans.of(Long.MIN_VALUE, Long.MIN_VALUE)))
                                .minus(whole).isEmpty()) {
                            wrong.add("covered touches the outside " + at);
                        }
                        final TimeSpans needed = ViewSpans.needed(in, from, to);
                        if (!asked.minus(needed).isEmpty()) {
                            wrong.add("needed leaves out the time itself " + at);
                        }
                    }
                }
            }
        }
        System.out.println("arithmetic cases " + cases);
        assertThat(wrong).as("seed " + SEED).isEmpty();
    }

    private static List<String> answer(final Store store, final Plan plan, final int time, final boolean nanos,
            final TimeSpans within) {
        final ParallelRows.Answer a = ParallelRows.drain(Executor.open(plan, store, NOW));
        final List<String> rows = new ArrayList<>();
        for (int r = 0; r < a.rows(); r++) {
            final long at = a.bits()[time][r];
            final long micros = nanos ? Math.floorDiv(at, 1000L) : at;
            if (!within.intersect(TimeSpans.of(micros, micros)).isEmpty()) {
                final StringBuilder row = new StringBuilder().append(micros);
                for (int c = 0; c < a.fields().size(); c++) {
                    row.append('|').append(a.bits()[c][r]);
                }
                rows.add(row.toString());
            }
        }
        rows.sort(null);
        return rows;
    }

    private static String call(final String spec, final String column) {
        final String[] words = spec.split(" ");
        return "TRUNC".equals(words[0]) ? "date_trunc('" + words[1] + "', " + column + ")"
                : "timestamp_floor('" + words[1] + "', " + column + ")";
    }

    private static String exact(final String spec) {
        return spec.startsWith("SAMPLE ") ? "SELECT ts AS b, sum(id) AS i, count(*) AS r FROM t SAMPLE BY "
                + spec.substring(7)
                : "SELECT " + call(spec, "ts") + " AS b, sum(id) AS i, count(*) AS r FROM t GROUP BY b";
    }

    private static List<String> less(final List<String> from, final List<String> other) {
        final List<String> left = new ArrayList<>(from);
        other.forEach(left::remove);
        return left;
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    // the length a spec stands for, roughly, in microseconds
    private static long scale(final String spec, final String tolerance, final Random random) {
        final String s = spec.isEmpty() || random.nextInt(3) == 0 && !"0s".equals(tolerance) ? tolerance : spec;
        final String word = s.substring(s.indexOf(' ') + 1);
        final int digits = word.replaceAll("[^0-9]", "").length();
        final long count = digits == 0 ? 1L : Math.max(1L, Long.parseLong(word.substring(0, digits)));
        final String unit = word.substring(digits);
        final long one = switch (unit) {
            case "n", "nanosecond", "U", "microsecond" -> 1L;
            case "T", "millisecond" -> 1_000L;
            case "s", "second" -> 1_000_000L;
            case "m", "minute" -> 60_000_000L;
            case "h", "hour" -> 3_600_000_000L;
            case "d", "day" -> 86_400_000_000L;
            case "w", "week" -> 604_800_000_000L;
            case "M", "month" -> 2_629_800_000_000L;
            case "quarter" -> 7_889_400_000_000L;
            default -> 31_557_600_000_000L;
        };
        return "n".equals(unit) ? Math.max(1L, count / 1000L) : count * one;
    }

    // one query over fresh rows: how many changes were tried
    private int table(final Store store, final Random random, final boolean nanos, final String query,
            final String spec, final String tolerance, final List<String> wrong, final List<String> refused) {
        final String type = nanos ? "TIMESTAMP_NS" : "TIMESTAMP";
        for (final String table : List.of("t", "q")) {
            run(store, "DROP TABLE IF EXISTS " + table);
            run(store, "CREATE TABLE " + table + " (ts " + type + ", k LONG, id LONG) TIMESTAMP(ts)"
                    + " PARTITION BY YEAR");
        }
        final TableDef def;
        final Plan.ViewScan view;
        try {
            def = ((Plan.CreateView) Planner.plan(Parser.parse("CREATE MATERIALIZED VIEW v AS " + query), store::def,
                    NOW)).def();
            view = ViewPlanner.scan(def, store::def, NOW);
        } catch (final CdbException e) {
            refused.add(type + ' ' + query + ": " + e.getMessage());
            return 0;
        }
        final boolean outNanos = def.columns().get(def.timestampIndex()).type() == CdbType.TIMESTAMP_NS;
        final int time = def.timestampIndex();
        final long scale = scale(spec, tolerance, random);
        // 1968 to 2100, so that some buckets hold 1970 and some lie before it
        final long base = random.nextInt(3) == 0 ? 0L
                : -63_072_000_000_000L + (long) (random.nextDouble() * 4_000_000_000_000_000L);
        final long[] times = new long[14];
        for (int i = 0; i < times.length; i++) {
            final long near = base + (random.nextInt(7) - 3) * scale;
            final TimeSpans bucket = ViewSpans.touched(new ViewInput("t", ViewMapping.EXACT,
                    def.view().inputs().getFirst().bucketCount(), def.view().inputs().getFirst().bucketUnit(), 0L, 0L),
                    TimeSpans.of(near, near));
            times[i] = switch (random.nextInt(5)) {
                case 0 -> bucket.fromMicros()[0];
                case 1 -> bucket.toMicros()[0];
                case 2 -> i > 0 ? times[i - 1] + scale(tolerance, tolerance, random) : near;
                case 3 -> i > 0 ? times[i - 1] + 1 : near;
                default -> near + (long) (random.nextDouble() * scale);
            };
        }
        for (int i = 0; i < 8; i++) {
            run(store, "INSERT INTO " + (i % 2 == 0 || !tolerance(def) ? "t" : "q") + " VALUES ("
                    + literal(times[i], nanos, random) + ", " + i % 3 % 2 + ", " + (1L << i) + ")");
        }
        List<String> before = answer(store, view.query(), time, outNanos, TimeSpans.ALL);
        for (int i = 8; i < times.length; i++) {
            final String table = i % 2 == 0 || !tolerance(def) ? "t" : "q";
            run(store, "INSERT INTO " + table + " VALUES (" + literal(times[i], nanos, random) + ", " + i % 3 % 2 + ", "
                    + (1L << i) + ")");
            final List<String> after = answer(store, view.query(), time, outNanos, TimeSpans.ALL);
            final List<String> changed = less(after, before);
            changed.addAll(less(before, after));
            TimeSpans touched = TimeSpans.NONE;
            for (final ViewInput in : def.view().inputs()) {
                if (in.table().equals(table)) {
                    touched = touched.union(ViewSpans.touched(in, TimeSpans.of(times[i], times[i])));
                }
            }
            for (final String row : changed) {
                final long at = Long.parseLong(row.substring(0, row.indexOf('|')));
                if (touched.intersect(TimeSpans.of(at, at)).isEmpty()) {
                    wrong.add("untouched row changed: " + type + ' ' + query + ", " + table + " at " + times[i]
                            + " moved " + row + ", touched " + touched);
                }
            }
            before = after;
            final long a = times[random.nextInt(times.length)];
            final long b = times[random.nextInt(times.length)];
            final TimeSpans asked = ViewRunner.aligned(def.view(), TimeSpans.of(Math.min(a, b), Math.max(a, b)));
            final List<String> part = answer(store, ViewReads.restricted(view, asked), time, outNanos, TimeSpans.ALL);
            final List<String> expected = answer(store, view.query(), time, outNanos, asked);
            if (!part.equals(expected)) {
                wrong.add("restricted differs: " + type + ' ' + query + ", asked " + asked + ", expected " + expected
                        + ", got " + part);
            }
        }
        return times.length - 8;
    }

    // a nanosecond time anywhere in its microsecond
    private static String literal(final long micros, final boolean nanos, final Random random) {
        return nanos ? "(" + (micros * 1000L + random.nextInt(1000)) + ")::TIMESTAMP_NS"
                : "(" + micros + ")::TIMESTAMP";
    }

    private static boolean tolerance(final TableDef def) {
        return def.view().inputs().size() > 1;
    }
}
