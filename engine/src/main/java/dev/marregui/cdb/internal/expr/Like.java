package dev.marregui.cdb.internal.expr;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.TextPattern;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * {@code like} and {@code ilike} over {@link TextPattern}, NULL for a NULL text or pattern. An empty pattern matches
 * the empty text, as in PostgreSQL. A constant pattern that ends with {@code \} is refused; a per-row one matches
 * nothing. A cancel of the query ends the work within a page.
 */
final class Like {

    private Like() {
    }

    static VectorFn compile(final List<Bound> args, final boolean ignoreCase, final CdbType type,
            final long nowMicros) {
        final VectorFn text = Cast.arg(args.get(0), CdbType.VARCHAR, nowMicros);
        final TextPattern pattern = new TextPattern();
        final TextPattern.Work work = new TextPattern.Work(QueryMemory::checkCancelled);
        final VectorFn patterns;
        final String constant;
        if (args.get(1) instanceof Bound.Constant(Object value, CdbType _)) {
            patterns = null;
            constant = value == null ? null : value.toString();
            if (!pattern.of(constant, ignoreCase)) {
                throw new CdbException("LIKE pattern must not end with escape character [pattern=" + constant + ']',
                        -1);
            }
        } else {
            constant = null;
            patterns = Cast.arg(args.get(1), CdbType.VARCHAR, nowMicros);
        }
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector texts = text.eval(page);
            final Vector rowPatterns = patterns == null ? null : patterns.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final String rowPattern = rowPatterns == null ? constant : rowPatterns.textAt(i);
                if (rowPattern == null || texts.isNull(i)) {
                    out.setBits(i, Vector.NULL_BOOLEAN);
                    continue;
                }
                if (rowPatterns != null) {
                    pattern.of(rowPattern, ignoreCase);
                }
                final String value = texts.textAt(i);
                out.setBoolean(i, rowPattern.isEmpty() ? value.isEmpty() : pattern.matches(value, ignoreCase, work));
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    /** True when {@code pattern}, as a constant pattern, compiles: {@link #compile} refuses one that does not. */
    static boolean compiles(final String pattern) {
        return new TextPattern().of(pattern, false);
    }
}
