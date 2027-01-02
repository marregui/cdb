package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;

/**
 * A plan with what name resolution needs: each output column's qualifier (the table name or alias it came from, null
 * when it has none) and name, the index of the designated timestamp among them, -1 when there is none, and the columns
 * {@code json_each(x COLUMNS(…))} names, which are expressions over the plan's columns and none of them themselves.
 * {@link #find} numbers these after the plan's columns, so a name's index is only good for {@link #bound} of the same
 * Rel. {@code unreadable} are the columns of external files that cdb has no type for: they are in no plan, and naming
 * one, or {@code *} over one, is refused with its name.
 */
record Rel(Plan plan, List<Col> cols, int timestamp, List<Typed> typed, List<Unreadable> unreadable) {

    Rel {
        cols = List.copyOf(cols);
        typed = List.copyOf(typed);
        unreadable = List.copyOf(unreadable);
    }

    Rel(final Plan plan, final List<Col> cols, final int timestamp) {
        this(plan, cols, timestamp, List.of(), List.of());
    }

    Rel(final Plan plan, final List<Col> cols, final int timestamp, final List<Typed> typed) {
        this(plan, cols, timestamp, typed, List.of());
    }

    /** The plan's fields, all qualified by {@code qualifier}. */
    static Rel of(final Plan plan, final String qualifier, final int timestamp) {
        final List<Col> cols = new ArrayList<>();
        for (final Field f : plan.fields()) {
            cols.add(new Col(qualifier, f.name(), f.type()));
        }
        return new Rel(plan, cols, timestamp);
    }

    /** The columns of table {@code def}, all that {@code scan} reads, qualified by {@code qualifier}. */
    static Rel of(final Plan.Scan scan, final String qualifier, final TableDef def) {
        final List<Col> cols = new ArrayList<>(def.columns().size());
        for (final ColumnDef c : def.columns()) {
            cols.add(new Col(qualifier, c.name(), c.type(),
                    c.type() == CdbType.BOOLEAN && !c.nullAsFalse(), cols.size() == def.timestampIndex()));
        }
        return new Rel(scan, cols, def.timestampIndex());
    }

    /** {@code cols} as the side of an outer join that a row may lack: each of them can then be NULL. */
    static List<Col> outer(final List<Col> cols) {
        return cols.stream().map(c -> new Col(c.qualifier(), c.name(), c.type(), c.type() == CdbType.BOOLEAN, false))
                .toList();
    }

    /**
     * This, or while {@link NullAsFalse#RULE} is bound and column {@code i} may hold NULL, this under a projection of
     * the rule: for an operator that reads the column itself and takes no expression.
     */
    Rel nullAsFalse(final int i) {
        if (i >= cols.size() || !cols.get(i).nullable() || !NullAsFalse.RULE.isBound()) {
            return this;
        }
        final List<Bound> exprs = new ArrayList<>(cols.size());
        final List<Col> out = new ArrayList<>(cols.size());
        for (int c = 0; c < cols.size(); c++) {
            exprs.add(bound(c));
            out.add(new Col(cols.get(c).qualifier(), cols.get(c).name(), cols.get(c).type(), false,
                    cols.get(c).present()));
        }
        return new Rel(new Plan.Project(plan, List.copyOf(exprs), plan.fields()), out, timestamp, typed, unreadable);
    }

    /** The same names over {@code other}, a plan with the same columns. */
    Rel with(final Plan other) {
        return new Rel(other, cols, timestamp, typed, unreadable);
    }

    /** A query's columns under {@code qualifier}, when it is not null. */
    Rel qualified(final String qualifier) {
        if (qualifier == null) {
            return this;
        }
        final List<Col> out = new ArrayList<>();
        for (final Col c : cols) {
            out.add(new Col(qualifier, c.name(), c.type(), c.nullable(), c.present()));
        }
        return new Rel(plan, out, timestamp);
    }

    int width() {
        return cols.size();
    }

    /** The unreadable columns of this and of {@code right}, for a join of the two. */
    List<Unreadable> unreadableWith(final Rel right) {
        final List<Unreadable> both = new ArrayList<>(unreadable);
        both.addAll(right.unreadable);
        return both;
    }

    /** Refuses {@code *}, or {@code qualifier.*} when that is not null, over an unreadable column. */
    void checkStar(final String qualifier, final int pos) {
        for (final Unreadable u : unreadable) {
            if (qualifier == null || qualifier.equalsIgnoreCase(u.qualifier())) {
                throw new CdbException("cannot select * over a column of unsupported type; name the columns"
                        + " instead [column=" + u.name() + ", type=" + u.type() + ']', pos);
            }
        }
    }

    /** What {@code *} covers: the columns in order, the typed ones of a {@code json_each} in place of its own. */
    List<Col> starred() {
        if (typed.isEmpty()) {
            return cols;
        }
        final List<Col> out = new ArrayList<>();
        int i = 0;
        while (i < cols.size()) {
            final int before = out.size();
            for (final Typed t : typed) {
                if (t.each() == i) {
                    out.add(t.col());
                }
            }
            if (out.size() > before) {
                i += Planner.EACH_COLUMNS;
            } else {
                out.add(cols.get(i));
                i++;
            }
        }
        return out;
    }

    /** The value of the column {@link #find} numbered {@code i}. */
    Bound bound(final int i) {
        if (i >= cols.size()) {
            return typed.get(i - cols.size()).value();
        }
        final Bound column = new Bound.Column(i, cols.get(i).type());
        if (cols.get(i).present()) {
            return NullAsFalse.present(column);
        }
        return cols.get(i).nullable() ? NullAsFalse.column(column) : column;
    }

    /**
     * The index of the column {@code parts} names ({@code a} or {@code t.a}), matched without regard to case; -1 when
     * none does; an error when an unqualified name matches columns of two qualifiers. A typed column hides the
     * {@code pos}, {@code key} or {@code value} of its own {@code json_each}.
     */
    int find(final List<String> parts, final int pos) {
        final String name = parts.getLast();
        final String qualifier = parts.size() > 1 ? parts.get(parts.size() - 2) : null;
        int found = -1;
        for (int i = 0; i < cols.size() + typed.size(); i++) {
            final Col c = i < cols.size() ? cols.get(i) : typed.get(i - cols.size()).col();
            final boolean match = c.name().equalsIgnoreCase(name)
                    && (qualifier == null || qualifier.equalsIgnoreCase(c.qualifier()));
            if (!match || i < cols.size() && hidden(i)) {
                continue;
            }
            if (found >= 0) {
                throw new CdbException("cannot resolve ambiguous column [column=" + String.join(".", parts) + ']', pos);
            }
            found = i;
        }
        if (found >= 0 && findUnreadable(parts) != null) {
            throw new CdbException("cannot resolve ambiguous column [column=" + String.join(".", parts) + ']', pos);
        }
        return found;
    }

    /** {@link #find}, an error when no column matches. */
    int resolve(final List<String> parts, final int pos) {
        final int i = find(parts, pos);
        if (i < 0) {
            final Unreadable u = findUnreadable(parts);
            if (u != null) {
                throw new CdbException("cannot read column of unsupported type [column=" + u.name()
                        + ", type=" + u.type() + ']', pos);
            }
            throw new CdbException("cannot find column [column=" + String.join(".", parts) + ']', pos);
        }
        return i;
    }

    private Unreadable findUnreadable(final List<String> parts) {
        final String qualifier = parts.size() > 1 ? parts.get(parts.size() - 2) : null;
        for (final Unreadable u : unreadable) {
            if (u.name().equalsIgnoreCase(parts.getLast())
                    && (qualifier == null || qualifier.equalsIgnoreCase(u.qualifier()))) {
                return u;
            }
        }
        return null;
    }

    private boolean hidden(final int i) {
        for (final Typed t : typed) {
            if (t.each() <= i && i < t.each() + Planner.EACH_COLUMNS
                    && t.col().name().equalsIgnoreCase(cols.get(i).name())) {
                return true;
            }
        }
        return false;
    }

    /**
     * One output column of a {@link Rel}. {@code nullable} is true for a BOOLEAN that its table stores as one that can
     * be NULL, or that an outer join gives a row without a match. It is false for any other type, and for a column a
     * query computes, whose expression {@link NullAsFalse} has seen. {@code present} is true for a column known to
     * hold no NULL, of any type: the designated timestamp of a table, and what a query computes of it. Only
     * {@link NullAsFalse} asks, so it is false for a computed column while that rule is not in use.
     */
    record Col(String qualifier, String name, CdbType type, boolean nullable, boolean present) {

        Col(final String qualifier, final String name, final CdbType type) {
            this(qualifier, name, type, false, false);
        }
    }

    /** A column of a {@code json_each}'s COLUMNS: its value, and the index of that {@code json_each}'s {@code pos}. */
    record Typed(Col col, Bound value, int each) {
    }

    /** A column of an external file cdb does not read, with its type as the file states it. */
    record Unreadable(String qualifier, String name, String type) {
    }
}
