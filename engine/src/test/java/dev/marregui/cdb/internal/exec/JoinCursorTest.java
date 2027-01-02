package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.RowsFakes.SIZES;
import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.RowsFakes.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [JoinCursor] joins the left's rows to the right's: by hash for one `=` between a column of each side, else by a
/// nested loop over the condition; a left join pads NULLs, and a NULL key matches nothing under
/// `=` and NULL under `not_distinct_from`.
class JoinCursorTest {

    private static final List<Field> LEFT = List.of(field("k", CdbType.LONG), field("i", CdbType.LONG));
    private static final List<Field> RIGHT = List.of(field("k", CdbType.LONG), field("s", CdbType.VARCHAR));
    private static final List<Field> BOTH = List.of(LEFT.get(0), LEFT.get(1), field("k1", CdbType.LONG),
            RIGHT.get(1));
    private static final QueryContext NO_CANCEL = QueryContext.uncancellable();

    /// `n` left rows `(i % 50, i)`, NULL key for `i % 17 == 0`.
    private static RowsFakes.ListCursor left(final int n) {
        return RowsFakes.cursor(LEFT, n, 700, r -> new Object[] {r % 17 == 0 ? null : (long) (r % 50), (long) r});
    }

    /// `n` right rows `(j % 40, "r" + j)`, NULL key for `j % 13 == 0`.
    private static RowsFakes.ListCursor right(final int n) {
        return RowsFakes.cursor(RIGHT, n, 900, r -> new Object[] {r % 13 == 0 ? null : (long) (r % 40), "r" + r});
    }

    /// The join by definition: left order, then right order, NULL keys equal or not, a left join padding NULLs.
    private static List<List<Object>> expected(
            final int n,
            final int m,
            final boolean leftJoin,
            final boolean nullMatches
    ) {
        final List<List<Object>> l = drain(left(n)).rows();
        final List<List<Object>> r = drain(right(m)).rows();
        final List<List<Object>> out = new ArrayList<>();
        for (final List<Object> a : l) {
            boolean matched = false;
            for (final List<Object> b : r) {
                if (Objects.equals(a.get(0), b.get(0)) && (nullMatches || a.get(0) != null)) {
                    final List<Object> row = new ArrayList<>(a);
                    row.addAll(b);
                    out.add(row);
                    matched = true;
                }
            }
            if (!matched && leftJoin) {
                final List<Object> row = new ArrayList<>(a);
                row.add(null);
                row.add(null);
                out.add(row);
            }
        }
        return out;
    }

    /// `left.k = right.k` as a nested-loop condition, NULL equal to NULL or not, in one vector reused on every call.
    private static VectorFn keysEqual(final boolean nullMatches) {
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return page -> {
            for (int i = 0; i < page.size; i++) {
                out.setBoolean(i, page.columns[0].getLong(i) == page.columns[2].getLong(i)
                        && (nullMatches || !page.columns[0].isNull(i)));
            }
            return out;
        };
    }

    private static Bound equal(final int a, final int b) {
        return keys("=", a, b);
    }

    private static Bound keys(final String function, final int a, final int b) {
        return new Bound.Call(function, List.of(new Bound.Column(a, CdbType.LONG), new Bound.Column(b, CdbType.LONG)),
                CdbType.BOOLEAN);
    }

    /// The hash join, either way round, and the nested loop give the join's definition, inner and left, at every
    /// size of either side, in packed pages, both inputs closed; NULL keys match only under `not_distinct_from`.
    @ParameterizedTest
    @ValueSource(strings = {"=", "not_distinct_from"})
    void joinsByHashAndByLoopAtEverySize(final String function) {
        final boolean nullMatches = "not_distinct_from".equals(function);
        for (final int n : SIZES) {
            for (final int m : new int[] {0, 1, 1025}) {
                for (final String kind : List.of("inner", "left")) {
                    final List<List<Object>> expected = expected(n, m, "left".equals(kind), nullMatches);
                    final String at = kind + " n=" + n + " m=" + m;
                    check(JoinCursor.open(left(n), right(m), kind, keys(function, 0, 2), 0, BOTH, NO_CANCEL),
                            expected, at + " hash");
                    check(JoinCursor.open(left(n), right(m), kind, keys(function, 2, 0), 0, BOTH, NO_CANCEL),
                            expected, at + " swapped");
                    check(new JoinCursor(left(n), right(m), kind, keysEqual(nullMatches), BOTH, NO_CANCEL),
                            expected, at + " loop");
                }
            }
        }
    }

    /// A right with NULL keys only: under `=` no left row has a pair, one with a NULL key included, and a left join
    /// gives each alone; under `not_distinct_from` the left's NULL key has every right row.
    @Test
    void aRightOfNullKeys() {
        final Object[] one = {null, 0L, null, "r0"};
        final Object[] two = {null, 0L, null, "r1"};
        final Object[] alone = {1L, 1L, null, null};
        assertThat(onNullKeys("=", "inner")).isEmpty();
        assertThat(onNullKeys("=", "left")).isEqualTo(rows(new Object[] {null, 0L, null, null}, alone));
        assertThat(onNullKeys("not_distinct_from", "inner")).isEqualTo(rows(one, two));
        assertThat(onNullKeys("not_distinct_from", "left")).isEqualTo(rows(one, two, alone));
    }

    /// NULL keys before, between and after the rows of a key: under `=` the key has its rows, in order, and a left
    /// row with a NULL key none, for keys enough that some share the chain of NULL.
    @Test
    void nullKeysAmongOthers() {
        for (long k = 0; k < 200; k++) {
            final Object[] keys = {null, k, null, k, null};
            final Object[] leftKeys = {null, k, null};
            assertThat(drain(JoinCursor.open(
                    RowsFakes.cursor(LEFT, 3, 2, r -> new Object[] {leftKeys[r], (long) r}),
                    RowsFakes.cursor(RIGHT, 5, 2, r -> new Object[] {keys[r], "r" + r}), "inner", equal(0, 2), 0, BOTH,
                    NO_CANCEL)).rows()).as("k=%d", k)
                    .isEqualTo(rows(new Object[] {k, 1L, k, "r1"}, new Object[] {k, 1L, k, "r3"}));
        }
    }

    private static List<List<Object>> onNullKeys(final String function, final String kind) {
        return drain(JoinCursor.open(left(2), RowsFakes.cursor(RIGHT, 2, 2, r -> new Object[] {null, "r" + r}), kind,
                keys(function, 0, 2), 0, BOTH, NO_CANCEL)).rows();
    }

    private static void check(final JoinCursor cursor, final List<List<Object>> expected, final String at) {
        final RowsFakes.Drained out = drain(cursor);
        assertThat(out.rows()).as(at).isEqualTo(expected);
        assertThat(out.packed()).as(at).isTrue();
    }

    /// A cross join gives every pair, left order then right order, over page ends; an empty side gives nothing.
    @Test
    void crossJoinsEveryPair() {
        for (final int[] sizes : new int[][] {{1025, 3}, {3, 1025}, {0, 5}, {5, 0}}) {
            final RowsFakes.ListCursor l = left(sizes[0]);
            final RowsFakes.ListCursor r = right(sizes[1]);
            final List<List<Object>> out = drain(new JoinCursor(l, r, "cross", null, BOTH, NO_CANCEL)).rows();
            assertThat(out).hasSize(sizes[0] * sizes[1]);
            if (!out.isEmpty()) {
                assertThat(out.get(sizes[1] + 1)).isEqualTo(rows(new Object[] {1L, 1L, 1L, "r1"}).getFirst());
            }
            assertThat(l.closed() && r.closed()).isTrue();
        }
    }

    /// A left join pads the right's columns with NULL for every type.
    @Test
    void padsNullsInALeftJoin() {
        final List<Field> right = List.of(field("k", CdbType.LONG), field("d", CdbType.DOUBLE),
                field("s", CdbType.SYMBOL), field("t", CdbType.TIMESTAMP));
        final List<Field> fields = List.of(LEFT.get(0), LEFT.get(1), field("k1", CdbType.LONG),
                field("d", CdbType.DOUBLE), field("s", CdbType.SYMBOL), field("t", CdbType.TIMESTAMP));
        final RowsFakes.ListCursor l = RowsFakes.cursor(LEFT, 2, 2, r -> new Object[] {(long) r, (long) r});
        final RowsFakes.ListCursor r = RowsFakes.cursor(right, 1, 1, _ -> new Object[] {1L, 0.5, "a", 7L});
        assertThat(drain(JoinCursor.open(l, r, "left", equal(0, 2), 0, fields, NO_CANCEL)).rows()).isEqualTo(rows(
                new Object[] {0L, 0L, null, null, null, null}, new Object[] {1L, 1L, 1L, 0.5, "a", 7L}));
    }

    /// An inner join with an empty right reads no left page.
    @Test
    void anEmptyRightEndsAnInnerJoinAtOnce() {
        final RowsFakes.ListCursor l = left(3000);
        assertThat(drain(JoinCursor.open(l, right(0), "inner", equal(0, 2), 0, BOTH, NO_CANCEL)).pages()).isEmpty();
        assertThat(l.pulled()).isZero();
        assertThat(l.closed()).isTrue();
    }

    /// A nested loop whose condition holds for no pair gives no page a caller could check at: cancelled while it reads
    /// the third page of the right, it fails before the fourth.
    @Test
    void aCancelEndsANestedLoopWithoutAMatch() {
        final CdbCancel cancel = new CdbCancel();
        final AtomicInteger pages = new AtomicInteger();
        final Vector none = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        final VectorFn on = page -> {
            for (int i = 0; i < page.size; i++) {
                none.setBoolean(i, false);
            }
            if (pages.incrementAndGet() == 3) {
                cancel.cancel();
            }
            return none;
        };
        try (final JoinCursor join = new JoinCursor(left(20), right(10 * Page.CAPACITY), "inner", on, BOTH,
                new QueryContext(cancel, QueryPool.shared()))) {
            assertThatThrownBy(join::next).isInstanceOf(CdbException.class).hasMessage(
                    CdbException.queryCancelled().getMessage());
        }
        assertThat(pages).hasValue(3);
    }

    /// One left row whose bucket holds a page of right rows with other keys: the join looks at each and matches none,
    /// and a cancel ends it on the way.
    @Test
    void aCancelEndsAHashChainWithoutAMatch() {
        final int rows = Page.CAPACITY;
        // the table the join builds: twice the rows, a power of two
        final int mask = 2 * rows - 1;
        final Vector key = Vector.of(CdbType.LONG, 1);
        final long[] keys = new long[rows];
        key.setLong(0, 0L);
        final int bucket = (int) Rows.hash(key, 0) & mask;
        long next = 0L;
        for (int i = 0; i < rows; i++) {
            do {
                key.setLong(0, ++next);
            } while (((int) Rows.hash(key, 0) & mask) != bucket);
            keys[i] = next;
        }
        final CdbCancel cancel = new CdbCancel();
        cancel.cancel();
        try (final JoinCursor join = JoinCursor.open(RowsFakes.cursor(LEFT, 1, 1, _ -> new Object[] {0L, 0L}),
                RowsFakes.cursor(RIGHT, rows, rows, r -> new Object[] {keys[r], "r"}), "inner", equal(0, 2), 0, BOTH,
                new QueryContext(cancel, QueryPool.shared()))) {
            assertThatThrownBy(join::next).as("hash seed=%d", Hashing.seed()).isInstanceOf(CdbException.class)
                    .hasMessage(CdbException.queryCancelled().getMessage());
        }
    }

    /// An unknown kind, or fields that are not the left's then the right's, are refused and both inputs closed.
    @Test
    void refusesWhatDoesNotLineUp() {
        final RowsFakes.ListCursor l = left(3);
        final RowsFakes.ListCursor r = right(3);
        assertThatThrownBy(() -> new JoinCursor(l, r, "full", null, BOTH, NO_CANCEL)).isInstanceOf(CdbException.class)
                .hasMessageContaining("kind=full");
        assertThat(l.closed() && r.closed()).isTrue();
        assertThatThrownBy(() -> new JoinCursor(left(3), right(3), "inner", null, LEFT, NO_CANCEL))
                .isInstanceOf(CdbException.class).hasMessageContaining("fields=2");
    }
}
