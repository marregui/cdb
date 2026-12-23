package dev.marregui.cdb.internal.expr;

import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;

/** A scalar subquery over the row around it, given the query it runs in: the constant first argument of its call. */
public interface RowQuery {

    /** The subquery's value per row, of {@code type}, its captures computed by {@code captures}. */
    VectorFn compile(List<Bound> captures, CdbType type, long nowMicros);
}
