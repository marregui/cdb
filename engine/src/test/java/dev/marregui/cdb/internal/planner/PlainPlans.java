package dev.marregui.cdb.internal.planner;

import java.util.function.Function;

import dev.marregui.cdb.internal.catalog.Catalog;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.schema.TableDef;

/// Test helper: the plan of a query with every scan plain, for the tests of other packages. It is the reference that
/// a plan with the scans' shortcuts is compared with.
public final class PlainPlans {

    private PlainPlans() {
    }

    /// The plan of the query `sql` over `tables`, at `nowMicros`, its scans without shortcuts.
    public static Plan of(final String sql, final Function<String, TableDef> tables, final long nowMicros) {
        return Planner.plan(Parser.parse(sql), tables, nowMicros, Catalog::fields, false);
    }
}
