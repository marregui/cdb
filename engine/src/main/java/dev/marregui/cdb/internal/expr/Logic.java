package dev.marregui.cdb.internal.expr;

import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * {@code and}, {@code or}, {@code not}, the NULL tests, {@code case} and {@code coalesce}. The connectives are
 * three-valued, unlike QuestDB's: a NULL operand gives NULL unless the other one decides the answer, and {@code not} of
 * NULL is NULL. A {@code case} branch whose test is NULL is not taken, and {@code case} without {@code else} gives
 * NULL; {@code coalesce} gives the first operand that is not NULL. An operand that fails, as one out of its type's
 * range does, fails only a row whose answer asks for it ({@link LazyRows}).
 */
final class Logic {

    private Logic() {
    }

    static VectorFn connective(final boolean and, final List<Bound> args, final CdbType type, final long nowMicros) {
        final VectorFn[] sides = {Cast.arg(args.get(0), CdbType.BOOLEAN, nowMicros),
                Cast.arg(args.get(1), CdbType.BOOLEAN, nowMicros)};
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        // the value of the left side that settles the answer
        final int settled = and ? 0 : 1;
        return Cast.exact(new LazyRows(args, sides, CdbType.BOOLEAN, (operands, n) -> {
            final Vector x = operands[0];
            final Vector y = operands[1];
            for (int i = 0; i < n; i++) {
                out.setBits(i, connect(and, x.getBits(i), y.getBits(i)));
            }
            return out;
        }, (row, picked, i) -> {
            final int p = row.operand(0).getBits(row.at(0));
            picked.setBits(i, p == settled ? (byte) p : connect(and, p, row.operand(1).getBits(row.at(1))));
        }), CdbType.BOOLEAN, type);
    }

    static VectorFn not(final Bound arg, final CdbType type, final long nowMicros) {
        final VectorFn a = Cast.arg(arg, CdbType.BOOLEAN, nowMicros);
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = a.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                out.setBits(i, (byte) (x.getBits(i) ^ 1 ^ (x.getBits(i) >> 1)));
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    static VectorFn isNull(final Bound arg, final boolean negated, final CdbType type, final long nowMicros) {
        final VectorFn a = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = a.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                out.setBoolean(i, x.isNull(i) != negated);
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    /**
     * {@code case}: arguments {@code cond1, value1, ..., [else]}; every branch is evaluated, one picked per row, unless
     * one fails ({@link LazyRows}).
     */
    static VectorFn choose(final List<Bound> args, final CdbType type, final long nowMicros) {
        final int branches = args.size() / 2;
        final boolean otherwise = args.size() % 2 == 1;
        final VectorFn[] operands = new VectorFn[args.size()];
        for (int b = 0; b < branches; b++) {
            operands[2 * b] = Cast.arg(args.get(2 * b), CdbType.BOOLEAN, nowMicros);
            operands[2 * b + 1] = exactArg(args.get(2 * b + 1), type, nowMicros);
        }
        if (otherwise) {
            operands[2 * branches] = exactArg(args.getLast(), type, nowMicros);
        }
        final Vector out = Vector.of(type, Page.CAPACITY);
        return new LazyRows(args, operands, type, (evaluated, n) -> {
            out.clear();
            for (int i = 0; i < n; i++) {
                int b = 0;
                while (b < branches && !evaluated[2 * b].getBoolean(i)) {
                    b++;
                }
                if (b < branches) {
                    out.copy(evaluated[2 * b + 1], i, i);
                } else if (otherwise) {
                    out.copy(evaluated[2 * branches], i, i);
                } else {
                    out.setNull(i);
                }
            }
            return out;
        }, (row, picked, i) -> {
            int b = 0;
            while (b < branches && !row.operand(2 * b).getBoolean(row.at(2 * b))) {
                b++;
            }
            if (b < branches) {
                picked.copy(row.operand(2 * b + 1), row.at(2 * b + 1), i);
            } else if (otherwise) {
                picked.copy(row.operand(2 * branches), row.at(2 * branches), i);
            } else {
                picked.setNull(i);
            }
        });
    }

    static VectorFn coalesce(final List<Bound> args, final CdbType type, final long nowMicros) {
        final VectorFn[] values = new VectorFn[args.size()];
        for (int j = 0; j < values.length; j++) {
            values[j] = exactArg(args.get(j), type, nowMicros);
        }
        final int last = values.length - 1;
        final Vector out = Vector.of(type, Page.CAPACITY);
        return new LazyRows(args, values, type, (evaluated, n) -> {
            out.clear();
            for (int i = 0; i < n; i++) {
                int j = 0;
                while (j < last && evaluated[j].isNull(i)) {
                    j++;
                }
                out.copy(evaluated[j], i, i);
            }
            return out;
        }, (row, picked, i) -> {
            int j = 0;
            Vector value = row.operand(0);
            while (j < last && value.isNull(row.at(j))) {
                j++;
                value = row.operand(j);
            }
            picked.copy(value, row.at(j), i);
        });
    }

    // the three-valued answer of two BOOLEANs held as 0, 1 and 3 for NULL
    private static byte connect(final boolean and, final int p, final int q) {
        final int t = ((p & ~(p >> 1)) | (q & ~(q >> 1))) & 1;
        return (byte) (and ? (p | q) & -(p & q & 1) : t | (p | q) & (t - 1));
    }

    private static VectorFn exactArg(final Bound arg, final CdbType type, final long nowMicros) {
        return Cast.exact(Functions.compile(arg, nowMicros), arg.type(), type);
    }
}
