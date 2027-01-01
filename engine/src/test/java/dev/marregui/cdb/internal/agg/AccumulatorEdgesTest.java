package dev.marregui.cdb.internal.agg;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.assertj.core.data.Percentage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.NumberedDictionary;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// States of an accumulator that few rows or one frame do not reach: lists merged twice, results left to the write,
/// and the first and last value written as another type.
class AccumulatorEdgesTest {

    private static final int ROWS = 3_000;

    /// A percentile merged from an accumulator that was itself merged into has the rows of all three, and the heap it
    /// counts while it settles covers the lists it shares.
    @Test
    void mergeOfAMergedPercentile() {
        for (final CdbType type : List.of(CdbType.LONG, CdbType.DOUBLE)) {
            final Bound.Agg agg = percentile("percentile_disc", 1.0, type);
            final Accumulator first = filled(agg, 0);
            final Accumulator second = filled(agg, ROWS);
            final Accumulator third = filled(agg, 2 * ROWS);
            second.merge(0, third, 0);
            first.merge(0, second, 0);
            assertThat(first.openSettle(1, 1)).as("%s", type).isGreaterThanOrEqualTo(3L * ROWS * Long.BYTES);
            first.settle(0);
            first.closeSettle();
            assertThat(number(first, type)).as("%s", type).isEqualTo(3.0 * ROWS - 1);
        }
    }

    /// A settled group gives its settled value and a group whose percentile cannot be fails when written, while the
    /// others still answer.
    @Test
    void settledAndFailingGroups() {
        for (final String function : List.of("percentile_cont", "percentile_disc")) {
            final Accumulator acc = settled(function, CdbType.DOUBLE);
            assertThat(number(acc, CdbType.DOUBLE)).as(function).isEqualTo(4.0);
            final Vector out = Vector.of(CdbType.DOUBLE, 1);
            acc.write(1, out, 0);
            assertThat(out.getDouble(0)).as(function).isEqualTo(-4.0);
            acc.write(2, out, 0);
            assertThat(out.isNull(0)).as(function).isTrue();
        }
        final Accumulator approximate = settled("approx_percentile", CdbType.LONG);
        assertThat(number(approximate, CdbType.LONG)).isEqualTo(4.0);
        final Vector out = Vector.of(CdbType.LONG, 1);
        assertThatThrownBy(() -> approximate.write(1, out, 0)).isInstanceOf(CdbException.class);
        approximate.write(2, out, 0);
        assertThat(out.isNull(0)).isTrue();
    }

    /// The heap counted after a settle that left a group out still has the lists that group shares.
    @Test
    void heapOfAGroupNotSettled() {
        for (final CdbType type : List.of(CdbType.LONG, CdbType.DOUBLE)) {
            final Bound.Agg agg = percentile("percentile_disc", 1.0, type);
            final Accumulator into = filled(agg, 0);
            into.ensure(2);
            into.merge(1, filled(agg, ROWS), 0);
            into.openSettle(1, 1);
            into.settle(0);
            into.closeSettle();
            final long before = into.heapBytes();
            assertThat(before).as("%s", type).isGreaterThan((long) Long.BYTES * ROWS);
            into.openSettle(2, 1);
            into.settle(1);
            into.closeSettle();
            assertThat(into.heapBytes()).as("%s", type).isLessThan(before - (long) Long.BYTES * ROWS / 2);
        }
    }

    /// A precision is a whole number of digits up to five, and the fewer, the further from the exact percentile.
    @Test
    void precisionOfAnApproximatePercentile() {
        assertThat(precision(5.0)).isEqualTo(ROWS - 1);
        assertThat(precision(1.0)).isNotEqualTo(ROWS - 1).isBetween(ROWS * 0.9, ROWS * 1.1);
        for (final double refused : new double[] {1.5, -1, 6}) {
            assertThatThrownBy(() -> precision(refused)).as("%s", refused).isInstanceOf(CdbException.class);
        }
    }

    /// Settling one group of a frame leaves the other's own values, which the heap still counts and the write reads.
    @Test
    void groupThatKeepsItsOwnValues() {
        for (final CdbType type : List.of(CdbType.LONG, CdbType.DOUBLE)) {
            for (final String function : List.of("percentile_cont", "percentile_disc")) {
                final Accumulator acc = Aggregates.create(percentile(function, 1.0, type));
                acc.ensure(2);
                final Vector in = Vector.of(type, 1);
                for (int i = 0; i < ROWS; i++) {
                    if (type == CdbType.DOUBLE) {
                        in.setDouble(0, i);
                    } else {
                        in.setLong(0, i);
                    }
                    acc.add(0, in, 0);
                    acc.add(1, in, 0);
                }
                acc.openSettle(2, 1);
                acc.settle(0);
                acc.closeSettle();
                assertThat(acc.heapBytes()).as("%s %s", function, type).isGreaterThan((long) Long.BYTES * ROWS);
                final CdbType result = "percentile_cont".equals(function) ? CdbType.DOUBLE : type;
                final Vector out = Vector.of(result, 2);
                acc.write(0, out, 0);
                acc.write(1, out, 1);
                for (int group = 0; group < 2; group++) {
                    assertThat(result == CdbType.DOUBLE ? out.getDouble(group) : out.getLong(group))
                            .as("%s %s %s", function, type, group).isEqualTo(ROWS - 1.0);
                }
            }
        }
    }

    /// The distance between the smallest and the largest LONG is past a LONG, and the deviation is half of it.
    @Test
    void deviationAcrossTheWholeRange() {
        final Accumulator acc = Aggregates.create(agg("stddev_pop", CdbType.LONG, CdbType.DOUBLE));
        acc.ensure(1);
        final Vector in = Vector.of(CdbType.LONG, 2);
        in.setLong(0, -Long.MAX_VALUE);
        in.setLong(1, Long.MAX_VALUE);
        acc.addRange(0, in, 0, 2);
        assertThat(number(acc, CdbType.DOUBLE)).isCloseTo(Long.MAX_VALUE, Percentage.withPercentage(1e-10));
    }

    /// A frame without a row of the group adds nothing to its JSON, and a character past Latin-1 is kept after others.
    @Test
    void jsonOfAnEmptyFrame() {
        final Bound.Agg agg = agg("json_array_agg", CdbType.VARCHAR, CdbType.JSON);
        final Accumulator full = Aggregates.create(agg);
        final Accumulator empty = Aggregates.create(agg);
        full.ensure(1);
        empty.ensure(1);
        final Vector in = Vector.of(CdbType.VARCHAR, 2);
        in.setText(0, "a");
        in.setText(1, "\u03c9");
        full.add(0, in, 0);
        full.add(0, in, 1);
        full.merge(0, empty, 0);
        final Vector out = Vector.of(CdbType.JSON, 1);
        full.write(0, out, 0);
        assertThat(out.textAt(0)).isEqualTo("[\"a\",\"\u03c9\"]");
        empty.write(0, out, 0);
        assertThat(out.isNull(0)).isTrue();
    }

    /// A group that holds a character past Latin-1 takes another.
    @Test
    void jsonOfTextsPastLatin() {
        final Accumulator acc = Aggregates.create(agg("json_array_agg", CdbType.VARCHAR, CdbType.JSON));
        acc.ensure(1);
        final Vector in = Vector.of(CdbType.VARCHAR, 1);
        in.setText(0, "\u03c9");
        acc.add(0, in, 0);
        acc.add(0, in, 0);
        final Vector out = Vector.of(CdbType.JSON, 1);
        acc.write(0, out, 0);
        assertThat(out.textAt(0)).isEqualTo("[\"\u03c9\",\"\u03c9\"]");
    }

    /// Merged tables count a text once, whether each knows it by the key of one dictionary, of another or of none.
    @Test
    void distinctTextsMergedAcrossDictionaries() {
        final SymbolDictionary first = new NumberedDictionary("v", 3);
        final SymbolDictionary second = new ReversedDictionary(first);
        for (final List<SymbolDictionary> order : List.of(Arrays.asList(first, second), Arrays.asList(first, null),
                Arrays.asList(null, first), Arrays.asList(first, first))) {
            final Accumulator to = distinct(order.getFirst(), 0, 2);
            to.merge(0, distinct(order.getLast(), 1, 3), 0);
            assertThat(number(to, CdbType.LONG)).as("%s", order).isEqualTo(3.0);
            to.merge(0, distinct(first, 0, 3), 0);
            assertThat(number(to, CdbType.LONG)).as("%s", order).isEqualTo(3.0);
        }
    }

    /// The same texts from SYMBOL columns of two dictionaries are counted once, whichever column comes first.
    @Test
    void distinctTextsOfTwoDictionaries(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (s SYMBOL)");
            cdb.run("CREATE TABLE b (s SYMBOL)");
            cdb.run("INSERT INTO a VALUES ('x'), ('y')");
            cdb.run("INSERT INTO b VALUES ('y'), ('z'), ('x')");
            assertThat(cdb.run("SELECT count_distinct(s) FROM (SELECT s FROM a WHERE s = 'x' UNION ALL SELECT s FROM b "
                    + "UNION ALL SELECT s FROM a)").getLong(0, 0)).isEqualTo(3);
            assertThat(cdb.run("SELECT count_distinct(s) FROM (SELECT s FROM b UNION ALL SELECT s FROM a "
                    + "UNION ALL SELECT s FROM b)").getLong(0, 0)).isEqualTo(3);
        }
    }

    /// An aggregate whose result is quick to work out leaves it to the write, and settling it changes nothing.
    @Test
    void sumIsNotSettled() {
        final Accumulator sum = filled(agg("sum", CdbType.LONG, CdbType.LONG), 0);
        assertThat(sum.openSettle(1, 1)).isEqualTo(Accumulator.NOT_SETTLED);
        sum.settle(0);
        sum.closeSettle();
        assertThat(number(sum, CdbType.LONG)).isEqualTo((ROWS - 1) * ROWS / 2.0);
    }

    /// `first` and `last` write a number as the other numeric type, and a text as another text type.
    @Test
    void firstAndLastWrittenAsAnotherType() {
        assertThat(number(filled(agg("first", CdbType.LONG, CdbType.DOUBLE), 7), CdbType.DOUBLE)).isEqualTo(7.0);
        assertThat(number(filled(agg("last", CdbType.DOUBLE, CdbType.LONG), 7), CdbType.LONG)).isEqualTo(ROWS + 6.0);
        final Accumulator text = Aggregates.create(agg("last", CdbType.SYMBOL, CdbType.VARCHAR));
        text.ensure(1);
        final Vector in = Vector.of(CdbType.SYMBOL, 2);
        in.setText(0, "a");
        in.setText(1, "b");
        text.addRange(0, in, 0, 2);
        final Vector out = Vector.of(CdbType.VARCHAR, 1);
        text.write(0, out, 0);
        assertThat(out.textAt(0)).isEqualTo("b");
    }

    /// An empty range leaves the group without a value, and a range counts the values of any type that are not NULL.
    @Test
    void ranges() {
        final Vector in = Vector.of(CdbType.VARCHAR, 3);
        in.setText(0, "a");
        in.setNull(1);
        in.setText(2, "b");
        for (final String function : List.of("first", "last")) {
            final Accumulator kept = Aggregates.create(agg(function, CdbType.VARCHAR, CdbType.VARCHAR));
            kept.ensure(1);
            kept.addRange(0, in, 1, 1);
            final Vector out = Vector.of(CdbType.VARCHAR, 1);
            kept.write(0, out, 0);
            assertThat(out.isNull(0)).as(function).isTrue();
        }
        final Accumulator count = Aggregates.create(agg("count", CdbType.VARCHAR, CdbType.LONG));
        count.ensure(1);
        count.addRange(0, in, 0, 3);
        assertThat(number(count, CdbType.LONG)).isEqualTo(2.0);
    }

    /// A variance of values whose sizes are far apart is scaled to the largest, whichever frame it is in.
    @Test
    void varianceScalesToTheLargestValue() {
        final Vector in = Vector.of(CdbType.DOUBLE, 4);
        in.setDouble(0, 1.0);
        in.setDouble(1, 3.0);
        in.setDouble(2, 1e200);
        in.setDouble(3, 3e200);
        for (final boolean largeFirst : new boolean[] {false, true}) {
            final Accumulator small = frame(in, 0);
            final Accumulator large = frame(in, 2);
            final Accumulator into = largeFirst ? large : small;
            into.merge(0, largeFirst ? small : large, 0);
            // the mean is 1e200 and the squares of the distances add up to 6e400, past a DOUBLE, whose root is not
            assertThat(number(into, CdbType.DOUBLE)).as("large first %s", largeFirst)
                    .isCloseTo(Math.sqrt(1.5) * 1e200, Percentage.withPercentage(1e-10));
        }
    }

    private static Accumulator frame(final Vector in, final int from) {
        final Accumulator acc = Aggregates.create(agg("stddev_pop", CdbType.DOUBLE, CdbType.DOUBLE));
        acc.ensure(1);
        acc.addRange(0, in, from, from + 2);
        return acc;
    }

    private static Bound.Agg agg(final String function, final CdbType in, final CdbType out) {
        return new Bound.Agg(function, List.of(new Bound.Column(0, in)), false, out);
    }

    /// The `count_distinct` of `v<from>` up to `v<to - 1>`, each twice: as keys of `dictionary`, or as texts when null.
    private static Accumulator distinct(final SymbolDictionary dictionary, final int from, final int to) {
        final Accumulator acc = Aggregates.create(agg("count_distinct", CdbType.SYMBOL, CdbType.LONG));
        acc.ensure(1);
        final Vector in = Vector.of(CdbType.SYMBOL, to - from);
        for (int i = from; i < to; i++) {
            final String text = "v" + i;
            if (dictionary == null) {
                in.setText(i - from, text);
            } else {
                in.setSymbol(i - from, dictionary, dictionary.keyOf(text));
            }
        }
        acc.addRange(0, in, 0, to - from);
        acc.addRange(0, in, 0, to - from);
        return acc;
    }

    /// One group of the values from `start` up, `ROWS` of them.
    private static Accumulator filled(final Bound.Agg agg, final int start) {
        final CdbType type = agg.args().getFirst().type();
        final Accumulator acc = Aggregates.create(agg);
        acc.ensure(1);
        final Vector in = Vector.of(type, ROWS);
        for (int i = 0; i < ROWS; i++) {
            if (type == CdbType.DOUBLE) {
                in.setDouble(i, start + i);
            } else {
                in.setLong(i, start + i);
            }
        }
        acc.addRange(0, in, 0, ROWS);
        return acc;
    }

    private static double number(final Accumulator acc, final CdbType type) {
        final Vector out = Vector.of(type, 1);
        acc.write(0, out, 0);
        return type == CdbType.DOUBLE ? out.getDouble(0) : out.getLong(0);
    }

    private static Bound.Agg percentile(final String function, final double fraction, final CdbType type) {
        return new Bound.Agg(function, Arrays.asList(new Bound.Column(0, type),
                new Bound.Constant(fraction, CdbType.DOUBLE)), false, type);
    }

    private static double precision(final double digits) {
        final Bound.Agg agg = percentile("approx_percentile", 1.0, CdbType.LONG);
        return number(filled(new Bound.Agg(agg.function(), List.of(agg.args().getFirst(), agg.args().getLast(),
                new Bound.Constant(digits, CdbType.DOUBLE)), false, CdbType.LONG), 0), CdbType.LONG);
    }

    /// The median of three settled groups: one of 4, one of -4 and one of no rows.
    private static Accumulator settled(final String function, final CdbType type) {
        final Accumulator acc = Aggregates.create(percentile(function, 0.5, type));
        acc.ensure(3);
        final Vector in = Vector.of(type, 2);
        if (type == CdbType.DOUBLE) {
            in.setDouble(0, 4.0);
            in.setDouble(1, -4.0);
        } else {
            in.setLong(0, 4);
            in.setLong(1, -4);
        }
        acc.add(0, in, 0);
        acc.add(1, in, 1);
        acc.openSettle(3, 1);
        for (int group = 0; group < 3; group++) {
            acc.settle(group);
        }
        acc.closeSettle();
        return acc;
    }

    /// The values of another dictionary under other keys.
    private record ReversedDictionary(SymbolDictionary values) implements SymbolDictionary {

        @Override
        public int keyOf(final String value) {
            return values.size() - 1 - values.keyOf(value);
        }

        @Override
        public int size() {
            return values.size();
        }

        @Override
        public String valueOf(final int key) {
            return values.valueOf(values.size() - 1 - key);
        }
    }
}
