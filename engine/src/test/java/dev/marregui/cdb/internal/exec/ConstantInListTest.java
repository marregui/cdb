package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// `x IN (constants)` over texts and DOUBLEs looks a row up in a set from some length of the list on; these tests hold
/// lists on both sides of that length to the per-value path, which a list of columns holding the same constants on
/// every row takes. Seeds in the output; `-Dcdb.hash.seed` replays the hashes.
class ConstantInListTest {

    private static final Double[] DOUBLES = {null, 0.0, -0.0, Double.NaN, Double.NEGATIVE_INFINITY,
            Double.POSITIVE_INFINITY, Double.MIN_VALUE, Double.MAX_VALUE, 0.1, 1.0, -1.0, 2.5, 3.0, 1e300};
    // one hash code, case, the empty text, texts past ASCII, an unpaired surrogate, one and more words of bytes
    private static final String[] TEXTS = {null, "", "a", "A", "Aa", "BB", "AaBB", "BBAa", "aa", "abcdefgh",
            "abcdefghi", "Abcdefgh", "abcdefghijklmnopq", "\u00e9", "\u00c9", "\u20ac", "\ud83d\ude00", "\ud83d",
            "?", "null"};
    private static final long NOW_MICROS = 1_794_000_000_000_000L;
    private static final int LONGEST_LIST = 20;
    private static final int ROUNDS = 400;

    /// For random pages and lists, `in` and `not_in` with constants give the booleans the per-value path gives with the
    /// same values in columns: VARCHAR rows, SYMBOL rows by key and by text, a dictionary that grows between two pages
    /// and one that changes, and DOUBLE rows.
    @Test
    void constantsMatchThePerValuePath() {
        final TwoSeedRandom rnd = TwoSeedRandom.of("cdb.inlist", "constantsMatchThePerValuePath");
        System.out.println("hash seed=" + Hashing.seed());
        final CdbType[] types = {CdbType.VARCHAR, CdbType.SYMBOL, CdbType.DOUBLE};
        for (int round = 0; round < ROUNDS; round++) {
            final CdbType type = types[round % types.length];
            final CdbType listType = type == CdbType.DOUBLE ? type : CdbType.VARCHAR;
            final Object[] pool = type == CdbType.DOUBLE ? DOUBLES : TEXTS;
            final Object[] list = new Object[rnd.between(1, LONGEST_LIST)];
            final List<Bound> constants = new ArrayList<>(List.of(new Bound.Column(0, type)));
            final List<Bound> columns = new ArrayList<>(List.of(new Bound.Column(0, type)));
            for (int j = 0; j < list.length; j++) {
                list[j] = pool[rnd.nextInt(pool.length)];
                constants.add(new Bound.Constant(list[j], listType));
                columns.add(new Bound.Column(1 + j, listType));
            }
            final String function = rnd.percent(50) ? "not_in" : "in";
            final VectorFn fast = Functions.compile(new Bound.Call(function, constants, CdbType.BOOLEAN), NOW_MICROS);
            final VectorFn slow = Functions.compile(new Bound.Call(function, columns, CdbType.BOOLEAN), NOW_MICROS);
            Words words = new Words();
            for (int p = 0; p < 4; p++) {
                if (p == 3) {
                    words = new Words();
                }
                final Page page = page(rnd, type, listType, pool, list, words);
                assertThat(rows(fast, page)).as("round %d page %d %s %s %s", round, p, type, function, constants)
                        .containsExactlyElementsOf(rows(slow, page));
            }
        }
    }

    private static Page page(
            final TwoSeedRandom rnd,
            final CdbType type,
            final CdbType listType,
            final Object[] pool,
            final Object[] list,
            final Words words
    ) {
        final int size = rnd.between(1, 64);
        final Vector[] columns = new Vector[1 + list.length];
        columns[0] = Vector.of(type, Page.CAPACITY);
        for (int i = 0; i < size; i++) {
            final Object value = pool[rnd.nextInt(pool.length)];
            if (type == CdbType.SYMBOL && value != null && rnd.percent(80)) {
                columns[0].setSymbol(i, words, words.add((String) value));
            } else {
                set(columns[0], i, value);
            }
        }
        for (int j = 0; j < list.length; j++) {
            columns[1 + j] = Vector.of(listType, Page.CAPACITY);
            for (int i = 0; i < size; i++) {
                set(columns[1 + j], i, list[j]);
            }
        }
        return new Page(columns, size);
    }

    private static List<Boolean> rows(final VectorFn fn, final Page page) {
        final Vector out = fn.eval(page);
        final List<Boolean> rows = new ArrayList<>();
        for (int i = 0; i < page.size; i++) {
            rows.add(out.getBoolean(i));
        }
        return rows;
    }

    private static void set(final Vector v, final int i, final Object value) {
        if (value == null) {
            v.setNull(i);
        } else if (value instanceof final Double d) {
            v.setDouble(i, d);
        } else {
            v.setText(i, (String) value);
        }
    }

    /// A dictionary that takes a word when a row first holds it.
    private static final class Words implements SymbolDictionary {

        private final List<String> words = new ArrayList<>();

        @Override
        public int keyOf(final String value) {
            return words.indexOf(value);
        }

        @Override
        public int size() {
            return words.size();
        }

        @Override
        public String valueOf(final int key) {
            return words.get(key);
        }

        private int add(final String word) {
            if (!words.contains(word)) {
                words.add(word);
            }
            return words.indexOf(word);
        }
    }
}
