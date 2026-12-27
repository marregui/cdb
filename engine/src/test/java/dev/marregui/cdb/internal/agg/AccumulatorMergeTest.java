package dev.marregui.cdb.internal.agg;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [Accumulator#merge] of every accumulator over every value type it takes: the rows cut into frames, one accumulator
/// per frame with its groups numbered in the frame's first-seen order, merged in frame order into an empty
/// accumulator or into the first frame's, answer as one accumulator fed every row, bit for bit. `sum` and `avg` of
/// DOUBLE answer as the frames' sums added in frame order instead, the order a parallel query adds them in. Values
/// hold NULLs, NaN, -0.0 and infinities; frames may be empty; groups are first seen in later frames. Seed in the
/// output; replay with `-Dcdb.agg.seed=<seed>`.
class AccumulatorMergeTest {

    private static final long SEED = Long.getLong("cdb.agg.seed", System.nanoTime());
    // short enough that every cut into 3 frames runs for every case
    private static final int SHORT_ROWS = 30;
    private static final int SHORT_GROUPS = 5;
    private static final int LONG_ROWS = 20_000;
    private static final int LONG_GROUPS = 300;
    private static final int TRIALS = 3;
    private static final double[] FRACTIONS = {0.0, 1.0, 0.5, 0.95};

    private Random random;

    /// A generator per test, from the run's seed and the test's name, so one test replays alone.
    @BeforeEach
    void seed(final TestInfo info) {
        System.out.println(info.getDisplayName() + " seed=" + SEED);
        random = new Random(SEED ^ info.getDisplayName().hashCode());
    }

    /// Every cut of a short input into 2 frames and into 3, empty frames included, for every case.
    @Test
    void everyCutIntoTwoOrThreeFramesMergesToTheSerialResult() {
        for (final Case c : cases()) {
            final Input input = input(c, SHORT_ROWS, SHORT_GROUPS, false);
            final List<Object> serial = serial(c, input);
            for (int a = 0; a <= input.rows; a++) {
                check(c, input, serial, new int[] {0, a, input.rows});
                for (int b = a; b <= input.rows; b++) {
                    check(c, input, serial, new int[] {0, a, b, input.rows});
                }
            }
        }
    }

    /// Seeded random cuts of a long input into 2 to 9 frames, some of them empty, for every case; each frame's
    /// accumulator answers after the merge as it did before it.
    @Test
    void randomCutsMergeToTheSerialResult() {
        for (final Case c : cases()) {
            final Input input = input(c, LONG_ROWS, LONG_GROUPS, false);
            final List<Object> serial = serial(c, input);
            for (int t = 0; t < TRIALS; t++) {
                final int frames = 2 + random.nextInt(8);
                final int[] cuts = new int[frames + 1];
                for (int f = 1; f < frames; f++) {
                    // a few cuts repeat a neighbour's, which leaves a frame empty
                    cuts[f] = random.nextInt(8) == 0 ? 0 : random.nextInt(input.rows + 1);
                }
                cuts[frames] = input.rows;
                Arrays.sort(cuts);
                check(c, input, serial, cuts);
            }
        }
    }

    /// An input of NULLs only (BOOLEAN, which has none, of random values) merges to the serial result: counts 0, the
    /// rest NULL, `first` and `last` the NULL of their row.
    @Test
    void nullsOnlyMergeToTheSerialResult() {
        for (final Case c : cases()) {
            final Input input = input(c, SHORT_ROWS, SHORT_GROUPS, true);
            final List<Object> serial = serial(c, input);
            for (int a = 0; a <= input.rows; a++) {
                check(c, input, serial, new int[] {0, a, input.rows});
            }
        }
    }

    /// An accumulator merged from, then fed the rest of the rows, merges all of them the next time: what a merge
    /// builds on its source to read it is not kept past the source's next row.
    @Test
    void aSourceFedAfterAMergeMergesItsNewRows() {
        for (final Case c : cases()) {
            final Input input = input(c, LONG_ROWS, LONG_GROUPS, false);
            final List<Object> serial = serial(c, input);
            final int cut = random.nextInt(input.rows + 1);
            // the first rows' groups are numbered as the whole input's
            final Frame head = frame(c, input, 0, cut);
            final Accumulator source = head.accumulator;
            final Accumulator first = c.create.get();
            first.ensure(head.groups);
            for (int g = 0; g < head.groups; g++) {
                first.merge(g, source, g);
            }
            feed(source, c.kind == Kind.ROWS ? null : input.values, cut,
                    Arrays.copyOfRange(input.groupOfRow, cut, input.rows), input.groups);
            final Accumulator second = c.create.get();
            second.ensure(input.groups);
            for (int g = 0; g < input.groups; g++) {
                second.merge(g, source, g);
            }
            // the source added every row in row order, so even a double sum is the serial one
            final List<Object> got = written(second, c.out, input.groups);
            for (int g = 0; g < input.groups; g++) {
                assertThat(got.get(g)).as("group %d of %s over %s, cut %d", g, c.name, c.in, cut)
                        .isEqualTo(serial.get(g));
            }
        }
    }

    /// The heap an accumulator reports, which its query is charged, grows by the elements of the array it keeps, and
    /// `last` gives them back when a NULL array takes its place.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"DOUBLE_ARRAY", "LONG_ARRAY"})
    void keptElementsCountInTheHeap(final CdbType type) {
        final int length = 10_000;
        final long elementBytes = (long) Long.BYTES * length;
        final Vector values = Vector.of(type, 2);
        values.startArray(0);
        for (int k = 0; k < length; k++) {
            if (type == CdbType.DOUBLE_ARRAY) {
                values.appendDouble(0, k);
            } else {
                values.appendLong(0, k);
            }
        }
        values.setNull(1);
        for (final String name : new String[] {"first", "last", "array_elem_sum", "array_elem_avg", "array_elem_min",
                "array_elem_max"}) {
            final Accumulator accumulator = byElement(name, type);
            accumulator.ensure(1);
            final long empty = accumulator.heapBytes();
            accumulator.add(0, values, 0);
            assertThat(accumulator.heapBytes() - empty).as(name).isGreaterThanOrEqualTo(elementBytes);
            accumulator.add(0, values, 1);
            if (name.equals("last")) {
                assertThat(accumulator.heapBytes()).isEqualTo(empty);
            }
        }
    }

    private static Accumulator byElement(final String function, final CdbType type) {
        return Aggregates.create(new Bound.Agg(function, List.of(new Bound.Column(0, type)), false, type));
    }

    // every accumulator of Aggregates, over every value type it takes
    private List<Case> cases() {
        final List<Case> cases = new ArrayList<>();
        cases.add(new Case("count()", () -> new CountAccumulator(true), CdbType.LONG, CdbType.LONG, Kind.ROWS));
        for (final CdbType type : CdbType.values()) {
            cases.add(new Case("count", () -> new CountAccumulator(false), type, CdbType.LONG, Kind.EXACT));
            for (final boolean last : new boolean[] {false, true}) {
                cases.add(new Case(last ? "last" : "first", () -> new FirstLastAccumulator(type, last), type, type,
                        Kind.EXACT));
            }
        }
        // the sums of DOUBLE elements depend on the order the frames merge in, those of LONG ones do not
        cases.add(new Case("array_elem_sum", () -> byElement("array_elem_sum", CdbType.LONG_ARRAY),
                CdbType.LONG_ARRAY, CdbType.LONG_ARRAY, Kind.EXACT));
        for (final CdbType type : new CdbType[] {CdbType.LONG_ARRAY, CdbType.DOUBLE_ARRAY}) {
            for (final String name : new String[] {"array_elem_min", "array_elem_max"}) {
                cases.add(new Case(name, () -> byElement(name, type), type, type, Kind.EXACT));
            }
        }
        for (final CdbType type : new CdbType[] {CdbType.LONG, CdbType.TIMESTAMP}) {
            cases.add(new Case("sum", LongSumAccumulator::new, type, CdbType.LONG, Kind.EXACT));
            cases.add(new Case("avg", AvgAccumulator::new, type, CdbType.DOUBLE, Kind.AVG));
            for (final boolean max : new boolean[] {false, true}) {
                cases.add(new Case(max ? "max" : "min", () -> new LongMinMaxAccumulator(max), type, type, Kind.EXACT));
            }
        }
        cases.add(new Case("sum", DoubleSumAccumulator::new, CdbType.DOUBLE, CdbType.DOUBLE, Kind.SUM));
        cases.add(new Case("avg", AvgAccumulator::new, CdbType.DOUBLE, CdbType.DOUBLE, Kind.AVG));
        for (final boolean max : new boolean[] {false, true}) {
            final String name = max ? "max" : "min";
            cases.add(new Case(name, () -> new DoubleMinMaxAccumulator(max), CdbType.DOUBLE, CdbType.DOUBLE,
                    Kind.EXACT));
            for (final CdbType type : new CdbType[] {CdbType.SYMBOL, CdbType.VARCHAR}) {
                cases.add(new Case(name, () -> new TextMinMaxAccumulator(max), type, type, Kind.EXACT));
            }
            cases.add(new Case(name, () -> new UuidMinMaxAccumulator(max), CdbType.UUID, CdbType.UUID, Kind.EXACT));
        }
        for (final CdbType type : new CdbType[] {CdbType.LONG, CdbType.TIMESTAMP, CdbType.DOUBLE, CdbType.BOOLEAN}) {
            cases.add(new Case("count_distinct", () -> new LongCountDistinctAccumulator(false), type, CdbType.LONG,
                    Kind.EXACT));
        }
        cases.add(new Case("count_distinct", () -> new LongCountDistinctAccumulator(true), CdbType.UUID, CdbType.LONG,
                Kind.EXACT));
        for (final CdbType type : new CdbType[] {CdbType.SYMBOL, CdbType.VARCHAR}) {
            cases.add(new Case("count_distinct", TextCountDistinctAccumulator::new, type, CdbType.LONG, Kind.EXACT));
        }
        for (final double p : FRACTIONS) {
            for (final CdbType type : new CdbType[] {CdbType.LONG, CdbType.TIMESTAMP, CdbType.DOUBLE}) {
                cases.add(new Case("percentile_cont " + p, () -> new ContinuousPercentileAccumulator(p), type,
                        CdbType.DOUBLE, Kind.EXACT));
            }
            cases.add(new Case("percentile_disc " + p, () -> new DoublePercentileAccumulator(p), CdbType.DOUBLE,
                    CdbType.DOUBLE, Kind.EXACT));
            for (final CdbType type : new CdbType[] {CdbType.LONG, CdbType.TIMESTAMP}) {
                cases.add(new Case("percentile_disc " + p, () -> new LongPercentileAccumulator(p, -1), type,
                        CdbType.LONG, Kind.EXACT));
            }
            for (int precision = 0; precision <= 5; precision++) {
                final int digits = precision;
                cases.add(new Case("approx_percentile " + p + " " + digits,
                        () -> new LongPercentileAccumulator(p, digits), CdbType.LONG, CdbType.LONG, Kind.NON_NEGATIVE));
            }
        }
        return cases;
    }

    // the frames [cuts[f], cuts[f + 1]) merged in frame order, against `serial` or, for a double sum, its recomputation
    private void check(final Case c, final Input input, final List<Object> serial, final int[] cuts) {
        final List<Frame> frames = new ArrayList<>();
        for (int f = 0; f + 1 < cuts.length; f++) {
            frames.add(frame(c, input, cuts[f], cuts[f + 1]));
        }
        // the first frame's groups are numbered as the whole input's, so it can be the merge's target
        final boolean intoFirst = random.nextBoolean();
        final Accumulator merged = intoFirst ? frames.getFirst().accumulator : c.create.get();
        final List<List<Object>> before = new ArrayList<>();
        for (final Frame frame : frames) {
            before.add(written(frame.accumulator, c.out, frame.groups));
        }
        merged.ensure(input.groups);
        for (int f = intoFirst ? 1 : 0; f < frames.size(); f++) {
            final Frame frame = frames.get(f);
            for (int g = 0; g < frame.groups; g++) {
                merged.merge(frame.globalOf[g], frame.accumulator, g);
            }
        }
        final List<Object> got = written(merged, c.out, input.groups);
        final List<Object> want = switch (c.kind) {
            case SUM, AVG -> recomputed(c, input, cuts);
            case EXACT, NON_NEGATIVE, ROWS -> serial;
        };
        for (int g = 0; g < input.groups; g++) {
            assertThat(got.get(g)).as("group %d of %s over %s, cuts %s, into the first %s", g, c.name, c.in,
                    Arrays.toString(cuts), intoFirst).isEqualTo(want.get(g));
        }
        for (int f = intoFirst ? 1 : 0; f < frames.size(); f++) {
            final Frame frame = frames.get(f);
            final List<Object> after = written(frame.accumulator, c.out, frame.groups);
            for (int g = 0; g < frame.groups; g++) {
                assertThat(after.get(g)).as("frame %d group %d of %s over %s kept", f, g, c.name, c.in)
                        .isEqualTo(before.get(f).get(g));
            }
        }
    }

    /// Percentiles of three groups over 20,000 rows, so a merge keeps the frames' lists, settled on several threads
    /// and then written twice: the serial answers, a refused negative value left to the write of its own group.
    @Test
    void settledPercentilesAnswerAsSerial() throws Exception {
        for (final Case c : cases()) {
            if (!c.name.contains("percentile")) {
                continue;
            }
            final Input input = input(c, LONG_ROWS, 3, false);
            final List<Object> serial = serial(c, input);
            final Accumulator merged = c.create.get();
            merged.ensure(input.groups);
            for (int from = 0; from < input.rows; from += 5_000) {
                final Frame frame = frame(c, input, from, from + 5_000);
                for (int g = 0; g < frame.groups; g++) {
                    merged.merge(frame.globalOf[g], frame.accumulator, g);
                }
            }
            final long before = merged.heapBytes();
            // the lists of all three groups are joined at once, and no thread past the third adds to that
            final long together = merged.openSettle(input.groups, 3);
            assertThat(together).as(c.name).isGreaterThan(Long.BYTES * LONG_ROWS / 4);
            assertThat(merged.openSettle(input.groups, 100)).as(c.name).isEqualTo(together);
            assertThat(merged.openSettle(input.groups, 1)).as(c.name).isLessThan(together);
            try (final ExecutorService threads = Executors.newFixedThreadPool(3)) {
                final List<Future<?>> done = new ArrayList<>();
                for (int g = 0; g < input.groups; g++) {
                    final int group = g;
                    done.add(threads.submit(() -> merged.settle(group)));
                }
                for (final Future<?> settled : done) {
                    settled.get(30L, TimeUnit.SECONDS);
                }
            }
            merged.closeSettle();
            assertThat(merged.heapBytes()).as("%s lets go of its values", c.name).isLessThan(before / 10);
            for (int time = 0; time < 2; time++) {
                final List<Object> got = written(merged, c.out, input.groups);
                for (int g = 0; g < input.groups; g++) {
                    assertThat(got.get(g)).as("group %d of %s over %s", g, c.name, c.in).isEqualTo(serial.get(g));
                }
            }
        }
    }

    /// A group whose values lie in one list of one frame is settled without joining, so it takes no more bytes; a
    /// second list makes it take the bytes of all its values. Either way the answer is the serial one.
    @Test
    void aSingleListIsNotJoined() {
        for (final Case c : cases()) {
            if (!c.name.contains("percentile")) {
                continue;
            }
            final Input input = input(c, 8_000, 1, false);
            final List<Object> serial = serial(c, input);
            for (final int frameRows : new int[] {8_000, 4_000}) {
                final Accumulator merged = c.create.get();
                merged.ensure(1);
                for (int from = 0; from < input.rows; from += frameRows) {
                    merged.merge(0, frame(c, input, from, from + frameRows).accumulator, 0);
                }
                final long joinedBytes = merged.openSettle(1, 3);
                if (frameRows == input.rows) {
                    assertThat(joinedBytes).as(c.name).isZero();
                } else {
                    assertThat(joinedBytes).as(c.name).isGreaterThan(Long.BYTES * 4_000L);
                }
                merged.settle(0);
                merged.closeSettle();
                assertThat(written(merged, c.out, 1).getFirst()).as("%s over %s, frames of %d", c.name, c.in, frameRows)
                        .isEqualTo(serial.getFirst());
            }
        }
    }

    /// Settling a group with a value its percentile refuses does not fail; writing it does, and only it.
    @Test
    void aRefusedValueFailsTheWriteOfItsGroup() {
        final Vector in = Vector.of(CdbType.LONG, 2);
        in.setLong(0, 5L);
        in.setLong(1, -5L);
        final Accumulator percentile = new LongPercentileAccumulator(0.5, 2);
        percentile.ensure(2);
        percentile.add(0, in, 0);
        percentile.add(1, in, 1);
        percentile.openSettle(2, 1);
        percentile.settle(0);
        percentile.settle(1);
        percentile.closeSettle();
        final Vector out = Vector.of(CdbType.LONG, 1);
        percentile.write(0, out, 0);
        assertThat(out.getLong(0)).isEqualTo(5L);
        assertThatThrownBy(() -> percentile.write(1, out, 0)).isInstanceOf(CdbException.class);
    }

    private List<Object> serial(final Case c, final Input input) {
        return written(frame(c, input, 0, input.rows).accumulator, c.out, input.groups);
    }

    // rows [from, to) fed to a new accumulator, its groups numbered in their first-seen order among those rows
    private Frame frame(final Case c, final Input input, final int from, final int to) {
        final int[] localOf = new int[input.groups];
        Arrays.fill(localOf, -1);
        final int[] globalOf = new int[input.groups];
        final int[] rowGroups = new int[to - from];
        int groups = 0;
        for (int r = from; r < to; r++) {
            final int g = input.groupOfRow[r];
            if (localOf[g] < 0) {
                localOf[g] = groups;
                globalOf[groups++] = g;
            }
            rowGroups[r - from] = localOf[g];
        }
        final Accumulator accumulator = c.create.get();
        feed(accumulator, c.kind == Kind.ROWS ? null : input.values, from, rowGroups, groups);
        return new Frame(accumulator, globalOf, groups);
    }

    // pages of 1 to 1,024 rows, each fed whole, by runs of one group, or a row at a time, as AggTable feeds them
    private void feed(
            final Accumulator accumulator,
            final Vector values,
            final int from,
            final int[] rowGroups,
            final int groups
    ) {
        accumulator.ensure(groups);
        int start = 0;
        while (start < rowGroups.length) {
            final int size = Math.min(rowGroups.length - start, 1 + random.nextInt(Page.CAPACITY));
            final Vector page = values == null ? null : Vector.of(values.type, size);
            final int[] pageGroups = Arrays.copyOfRange(rowGroups, start, start + size);
            for (int i = 0; page != null && i < size; i++) {
                page.copy(values, from + start + i, i);
            }
            switch (random.nextInt(3)) {
                case 0 -> accumulator.addAll(pageGroups, page, size);
                case 1 -> {
                    int run = 0;
                    while (run < size) {
                        int end = run + 1;
                        while (end < size && pageGroups[end] == pageGroups[run]) {
                            end++;
                        }
                        accumulator.addRange(pageGroups[run], page, run, end);
                        run = end;
                    }
                }
                default -> {
                    for (int i = 0; i < size; i++) {
                        accumulator.add(pageGroups[i], page, i);
                    }
                }
            }
            start += size;
        }
    }

    // a double sum or avg as a parallel query computes it: each frame's values added in row order, the frames' sums
    // added in frame order
    private static List<Object> recomputed(final Case c, final Input input, final int[] cuts) {
        final double[] totals = new double[input.groups];
        final long[] counts = new long[input.groups];
        for (int f = 0; f + 1 < cuts.length; f++) {
            final double[] sums = new double[input.groups];
            for (int r = cuts[f]; r < cuts[f + 1]; r++) {
                if (!input.values.isNull(r)) {
                    final int g = input.groupOfRow[r];
                    sums[g] += input.values.type == CdbType.DOUBLE
                            ? input.values.getDouble(r)
                            : input.values.getLong(r);
                    counts[g]++;
                }
            }
            for (int g = 0; g < input.groups; g++) {
                totals[g] += sums[g];
            }
        }
        final List<Object> out = new ArrayList<>(input.groups);
        for (int g = 0; g < input.groups; g++) {
            out.add(Double.doubleToRawLongBits(counts[g] == 0 ? Double.NaN
                    : c.kind == Kind.AVG ? totals[g] / counts[g] : totals[g]));
        }
        return out;
    }

    private static Object cell(final Vector v, final int row) {
        return switch (v.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> v.getLong(row);
            case DOUBLE -> Double.doubleToRawLongBits(v.getDouble(row));
            case BOOLEAN -> v.getBoolean(row);
            case SYMBOL, VARCHAR, JSON -> String.valueOf(v.textAt(row));
            case UUID -> Uuids.text(v.uuidHigh(row), v.uuidLow(row));
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.at(v, row);
        };
    }

    // the value each group writes, or the message it refuses with: a sum of the largest LONGs may not fit one
    private static List<Object> written(final Accumulator accumulator, final CdbType type, final int groups) {
        final Vector out = Vector.of(type, groups);
        final List<Object> cells = new ArrayList<>(groups);
        for (int g = 0; g < groups; g++) {
            try {
                accumulator.write(g, out, g);
                cells.add(cell(out, g));
            } catch (final CdbException e) {
                cells.add(e.getMessage());
            }
        }
        return cells;
    }

    // runs of 1 to 4 rows of one group, skewed so the high groups are rare and first seen late, numbered in their
    // first-seen order; values of the case's type
    private Input input(final Case c, final int rows, final int groupLabels, final boolean nullsOnly) {
        final int[] labels = new int[rows];
        for (int r = 0; r < rows;) {
            final double x = random.nextDouble();
            final int label = (int) (groupLabels * x * x);
            for (int run = 1 + random.nextInt(4); run > 0 && r < rows; run--) {
                labels[r++] = label;
            }
        }
        final int[] numberOf = new int[groupLabels];
        Arrays.fill(numberOf, -1);
        final Input input = new Input(rows, Vector.of(c.in, rows));
        for (int r = 0; r < rows; r++) {
            if (numberOf[labels[r]] < 0) {
                numberOf[labels[r]] = input.groups++;
            }
            input.groupOfRow[r] = numberOf[labels[r]];
            set(input.values, r, nullsOnly, c.kind == Kind.NON_NEGATIVE);
        }
        return input;
    }

    private void set(final Vector v, final int i, final boolean nullsOnly, final boolean nonNegative) {
        if (nullsOnly) {
            if (v.type == CdbType.BOOLEAN) {
                v.setBoolean(i, random.nextBoolean());
            } else {
                v.setNull(i);
            }
            return;
        }
        final int pick = random.nextInt(100);
        switch (v.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> v.setLong(i, pick < 10
                    ? Vector.NULL_LONG
                    : pick < 50 ? random.nextInt(20) : nonNegative ? random.nextLong(1L << 40) : random.nextLong());
            case DOUBLE -> v.setDouble(i, switch (pick) {
                case 0, 1, 2, 3, 4, 5, 6, 7, 8, 9 -> Double.NaN;
                case 10, 11, 12, 13, 14 -> -0.0;
                case 15, 16, 17, 18, 19 -> 0.0;
                case 20 -> Double.POSITIVE_INFINITY;
                case 21 -> Double.NEGATIVE_INFINITY;
                case 22 -> Double.MIN_VALUE;
                default -> pick < 60 ? random.nextInt(20) / 4.0 : random.nextGaussian() * 1e6;
            });
            case BOOLEAN -> v.setBoolean(i, random.nextBoolean());
            case SYMBOL, VARCHAR, JSON -> v.setText(i, pick < 10 ? null : "s" + random.nextInt(12));
            case UUID -> UuidSamples.set(v, i, UuidSamples.next(random));
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.set(v, i, ArraySamples.next(random, v.type));
        }
    }

    /// What a case's merged result is compared with, and the values it is fed.
    private enum Kind {
        // the serial result, bit for bit
        EXACT,
        // as EXACT, over values of 0 or more (the histogram percentiles refuse a negative one)
        NON_NEGATIVE,
        // as EXACT, fed no value: count()
        ROWS,
        // the frames' double sums added in frame order
        SUM,
        // that sum over the count
        AVG
    }

    /// One aggregate over one value type.
    private record Case(String name, Supplier<Accumulator> create, CdbType in, CdbType out, Kind kind) {
    }

    /// The accumulator of one frame, and the whole input's group of each of its groups.
    private record Frame(Accumulator accumulator, int[] globalOf, int groups) {
    }

    /// The rows: a value and a group each, groups numbered in their first-seen order.
    private static final class Input {

        private final int[] groupOfRow;
        private final int rows;
        private final Vector values;
        private int groups;

        private Input(final int rows, final Vector values) {
            this.rows = rows;
            this.values = values;
            this.groupOfRow = new int[rows];
        }
    }
}
