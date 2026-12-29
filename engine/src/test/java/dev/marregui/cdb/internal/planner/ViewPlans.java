package dev.marregui.cdb.internal.planner;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.assertj.core.api.AbstractThrowableAssert;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The tables, views and statements that the tests of planning a materialised view share.
final class ViewPlans {

    static final String HOURLY = "SELECT ts, sum(qty) AS total FROM trades SAMPLE BY 1h";
    static final long NOW = Times.parse("2026-11-14T12:00:00", 0);
    /// The position of every statement made here, which no word of its query has.
    static final int POS = 7;

    private ViewPlans() {
    }

    /// Asserts a refusal at the position of the statement, and returns it for what else is to hold.
    static AbstractThrowableAssert<?, ? extends Throwable> assertRefusedAtPos(final ThrowingCallable planned) {
        return assertThatThrownBy(planned).isInstanceOfSatisfying(CdbException.class,
                e -> assertThat(e.position()).isEqualTo(POS));
    }

    static Ast.QueryBody body(final String query) {
        return ((Ast.Query) Parser.parse(query)).body();
    }

    /// `CREATE MATERIALIZED VIEW w` over `query`; no refresh and no partitioning when they are null.
    static Ast.CreateView create(
            final String query,
            final Ast.Refresh refresh,
            final boolean fullRefresh,
            final String partitionBy
    ) {
        return new Ast.CreateView("w", false, refresh, fullRefresh, partitionBy, body(query), query, POS);
    }

    /// A table of trades or quotes; its time is column `timestamp`, -1 for none.
    static TableDef table(final String name, final int timestamp, final PartitionBy partitionBy) {
        return new TableDef(name, List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("sym", CdbType.SYMBOL),
                new ColumnDef("price", CdbType.DOUBLE),
                new ColumnDef("qty", CdbType.LONG)), timestamp, partitionBy, List.of(), 0L);
    }

    /// Finds one of `tables` by its name in any case, as a store does.
    static Function<String, TableDef> tables(final TableDef... tables) {
        final Map<String, TableDef> byName = Stream.of(tables)
                .collect(Collectors.toMap(t -> t.name().toLowerCase(Locale.ROOT), Function.identity()));
        return name -> byName.get(name.toLowerCase(Locale.ROOT));
    }

    /// The view `v` of `query`: an hour and a LONG named `total`.
    static TableDef view(final String query) {
        return new TableDef("v", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("total", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L)
                .withView(new ViewDef(query, new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0L),
                        List.of(new ViewInput("trades", ViewMapping.EXACT, 1L, "h", 0L, 0L))));
    }
}
