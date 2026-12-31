package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The part of a filter that its scan decides, so that the scan copies the columns of the rows kept and no others. Each
 * top-level AND term that reads one SYMBOL column is computed once per value of the column's dictionary, whatever the
 * term is, and the rows are then chosen by their keys. The other terms are computed on their own columns alone, for the
 * rows the first ones kept. A term over a VARCHAR, JSON, array or BINARY column stays {@link #above} the scan, which
 * bounds the bytes of such values a page takes.
 *
 * <p>The rows kept are the filter's, NULLs included, as the same compiled expressions decide. Only a filter no row can
 * fail is split ({@link Functions#neverFails}): one that can fail reads every row it read. One instance serves every
 * frame of a source, on any thread; each frame's cursor takes a {@link Selector} of its own.
 */
final class ScanFilter {

    // a dictionary value's verdict: not computed yet, or whether the rows that hold it are kept
    private static final byte DROPPED = 2;
    private static final byte KEPT = 1;
    private static final byte UNKNOWN = 0;

    private final Bound above;
    private final long nowMicros;
    // the terms computed row by row, joined by AND; null for none
    private final Bound rowTerm;
    private final Plan.Scan scan;
    private final List<SymbolTerm> symbolTerms;

    private ScanFilter(
            final Plan.Scan scan,
            final long nowMicros,
            final List<SymbolTerm> symbolTerms,
            final Bound rowTerm,
            final Bound above
    ) {
        this.scan = scan;
        this.nowMicros = nowMicros;
        this.symbolTerms = List.copyOf(symbolTerms);
        this.rowTerm = rowTerm;
        this.above = above;
    }

    /** What is left for a filter above the scan; null for nothing. */
    Bound above() {
        return above;
    }

    /** The split of {@code predicate} over {@code scan}; null when the scan can decide none of it. */
    static ScanFilter of(final Bound predicate, final Plan.Scan scan, final long nowMicros) {
        if (!Functions.neverFails(predicate) || !Functions.rowLocal(predicate)) {
            return null;
        }
        final List<Bound> terms = new ArrayList<>();
        conjuncts(predicate, terms);
        final List<SymbolTerm> symbols = new ArrayList<>();
        Bound row = null;
        Bound above = null;
        for (final Bound term : terms) {
            final boolean[] read = new boolean[scan.fields().size()];
            final int count = columns(term, read);
            final int only = count == 1 ? first(read) : -1;
            if (only >= 0 && scan.fields().get(only).type() == CdbType.SYMBOL) {
                symbols.add(new SymbolTerm(only, term, new ConcurrentHashMap<>()));
            } else if (count > 0 && isNarrow(read, scan)) {
                row = and(row, term);
            } else {
                above = and(above, term);
            }
        }
        return symbols.isEmpty() && row == null ? null : new ScanFilter(scan, nowMicros, symbols, row, above);
    }

    /** The filter compiled for one cursor, as a compiled expression reuses its vectors. */
    Selector open() {
        return new Selector();
    }

    private static Bound and(final Bound left, final Bound right) {
        return left == null ? right : new Bound.Call("and", List.of(left, right), CdbType.BOOLEAN);
    }

    // marks the columns b, a row-local expression, reads; returns how many are marked
    private static int columns(final Bound b, final boolean[] read) {
        mark(b, read);
        int count = 0;
        for (final boolean one : read) {
            count += one ? 1 : 0;
        }
        return count;
    }

    private static void conjuncts(final Bound b, final List<Bound> out) {
        if (b instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _)
                && "and".equals(function)) {
            for (final Bound a : args) {
                conjuncts(a, out);
            }
            return;
        }
        out.add(b);
    }

    private static int first(final boolean[] read) {
        int i = 0;
        while (!read[i]) {
            i++;
        }
        return i;
    }

    // whether every column read has values of a fixed size, a SYMBOL's being its key
    private static boolean isNarrow(final boolean[] read, final Plan.Scan scan) {
        for (int i = 0; i < read.length; i++) {
            if (read[i] && switch (scan.fields().get(i).type()) {
                case VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> true;
                case LONG, DOUBLE, BOOLEAN, SYMBOL, UUID, TIMESTAMP, TIMESTAMP_NS -> false;
            }) {
                return false;
            }
        }
        return true;
    }

    private static void mark(final Bound b, final boolean[] read) {
        switch (b) {
            case Bound.Column c -> read[c.index()] = true;
            case Bound.Constant _ -> {
            }
            case Bound.Call c -> {
                for (final Bound a : c.args()) {
                    mark(a, read);
                }
            }
            case Bound.Agg _, Bound.WindowCall _ -> throw new IllegalStateException("not row-local [expr=" + b + ']');
        }
    }

    /** Chooses the rows of one cursor's chunks. */
    final class Selector {

        // per row the last select kept, its place in rowPage
        private final int[] places;
        private final VectorFn rowFn = rowTerm == null ? null : Functions.compile(rowTerm, nowMicros);
        private final Page rowPage;
        // the positions rowTerm reads
        private final boolean[] rowReads = new boolean[scan.fields().size()];
        private final long[] rows;
        private final SymbolSelector[] symbols = new SymbolSelector[symbolTerms.size()];

        private Selector() {
            for (int i = 0; i < symbols.length; i++) {
                symbols[i] = new SymbolSelector(symbolTerms.get(i));
            }
            if (rowTerm != null) {
                mark(rowTerm, rowReads);
            }
            rowPage = rowTerm == null ? null : Page.allocateFull(scan.fields(), rowReads);
            rows = rowTerm == null ? null : new long[Page.CAPACITY];
            places = rowTerm == null ? null : new int[Page.CAPACITY];
        }

        /**
         * The values at scan position {@code c}, which it {@link #holds}, of {@code n} of the rows the last
         * {@link #select} kept, from the {@code first} on, into {@code dst} from 0: no column is read twice.
         */
        void copy(final int c, final int first, final int n, final Vector dst) {
            final Vector src = rowPage.columns[c];
            int i = 0;
            while (i < n) {
                final int from = i++;
                while (i < n && places[first + i] == places[first + i - 1] + 1) {
                    i++;
                }
                Rows.copyRange(src, places[first + from], dst, from, i - from);
            }
        }

        /** Whether the last {@link #select} read scan position {@code c}, so that {@link #copy} gives its values. */
        boolean holds(final int c) {
            return rowReads[c];
        }

        /**
         * Keeps in {@code sel}, in their order, those of its first {@code count} offsets from row {@code from} of
         * {@code p} whose rows the terms keep, all below {@code n}; returns their count.
         */
        int select(final PartitionReader p, final long from, final int n, final int[] sel, final int count) {
            int kept = count;
            for (int i = 0; i < symbols.length && kept > 0; i++) {
                kept = symbols[i].select(p, from, n, sel, kept);
            }
            return rowFn == null || kept == 0 ? kept : selectRows(p, from, sel, kept);
        }

        private int selectRows(final PartitionReader p, final long from, final int[] sel, final int count) {
            // a chunk kept whole is read in sequence
            final boolean dense = sel[count - 1] - sel[0] == count - 1;
            for (int i = 0; i < count; i++) {
                rows[i] = from + sel[i];
            }
            rowPage.clear();
            for (int c = 0; c < rowReads.length; c++) {
                if (rowReads[c] && dense) {
                    p.read(scan.columns()[c], rows[0], count, rowPage.columns[c], 0);
                } else if (rowReads[c]) {
                    p.fetch(scan.columns()[c], rows, 0, count, rowPage.columns[c], 0);
                }
            }
            rowPage.size = count;
            final Vector mask = rowFn.eval(rowPage);
            int kept = 0;
            for (int i = 0; i < count; i++) {
                sel[kept] = sel[i];
                places[kept] = i;
                kept += mask.getBoolean(i) ? 1 : 0;
            }
            return kept;
        }
    }

    /** One {@link SymbolTerm} for one cursor. */
    private final class SymbolSelector {

        private final VectorFn fn;
        private final int[] keys = new int[Page.CAPACITY];
        private final boolean nullKept;
        private final SymbolTerm term;
        // the values the term is computed on: a page of the scan's fields whose other columns stay unset
        private final Page values;
        // whether all of verdicts are computed
        private boolean complete;
        // the dictionary of the last chunk
        private SymbolDictionary dictionary;
        // the verdicts of dictionary, by key
        private byte[] verdicts;

        private SymbolSelector(final SymbolTerm term) {
            this.term = term;
            fn = Functions.compile(term.term(), nowMicros);
            final boolean[] read = new boolean[scan.fields().size()];
            read[term.column()] = true;
            values = Page.allocateFull(scan.fields(), read);
            values.columns[term.column()].setNull(0);
            values.size = 1;
            nullKept = fn.eval(values).getBoolean(0);
        }

        // the verdicts of the keys sel's rows hold that have none yet
        private void compute(final int[] sel, final int count) {
            int[] some = null;
            int unknown = 0;
            for (int i = 0; i < count; i++) {
                final int key = keys[sel[i]];
                if (key >= 0 && verdicts[key] == UNKNOWN) {
                    if (some == null) {
                        some = new int[count - i];
                    }
                    // a key met twice is computed twice, in one page
                    some[unknown++] = key;
                }
            }
            if (some != null) {
                compute(some, unknown, verdicts);
            }
        }

        private void compute(final int[] some, final int count, final byte[] of) {
            if (count == 0) {
                return;
            }
            values.clear();
            final Vector texts = values.columns[term.column()];
            for (int i = 0; i < count; i++) {
                texts.setSymbol(i, dictionary, some[i]);
            }
            values.size = count;
            final Vector mask = fn.eval(values);
            for (int i = 0; i < count; i++) {
                of[some[i]] = mask.getBoolean(i) ? KEPT : DROPPED;
            }
        }

        private int select(final PartitionReader p, final long from, final int n, final int[] sel, final int count) {
            final SymbolDictionary found = p.symbolKeys(scan.columns()[term.column()], from, n, keys);
            if (found == null) {
                return nullKept ? count : 0;
            }
            if (found != dictionary) {
                use(found);
            }
            if (!complete) {
                compute(sel, count);
            }
            final byte[] of = verdicts;
            int kept = 0;
            for (int i = 0; i < count; i++) {
                final int offset = sel[i];
                final int key = keys[offset];
                sel[kept] = offset;
                kept += (key < 0 ? nullKept : of[key] == KEPT) ? 1 : 0;
            }
            return kept;
        }

        // a dictionary of a page's values at most is computed whole, so that its chunks are not looked through first
        private void use(final SymbolDictionary found) {
            dictionary = found;
            // every key of the snapshot is below the size, which only grows
            final byte[] of = term.verdicts().computeIfAbsent(found, d -> new byte[d.size()]);
            verdicts = of;
            complete = of.length <= Page.CAPACITY;
            if (complete) {
                int unknown = 0;
                final int[] some = new int[of.length];
                for (int key = 0; key < of.length; key++) {
                    if (of[key] == UNKNOWN) {
                        some[unknown++] = key;
                    }
                }
                compute(some, unknown, of);
            }
        }
    }

    /**
     * A term over the scan's SYMBOL column {@code column} alone, and per dictionary its verdict by key. The verdicts
     * are written and read by any frame's thread without order: one that misses another's computes it again, to the
     * same byte.
     */
    private record SymbolTerm(int column, Bound term, Map<SymbolDictionary, byte[]> verdicts) {
    }
}
