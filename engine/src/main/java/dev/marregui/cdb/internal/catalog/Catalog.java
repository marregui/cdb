package dev.marregui.cdb.internal.catalog;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;

import static java.util.Map.entry;

/**
 * The table functions and listings include {@code tables()} (table metadata and counters),
 * {@code wal_tables()} (eight fields about the write-ahead log) and {@code wal_apply_stats()} (log and apply counters).
 * Column listings are {@code table_columns(t)} and {@code SHOW COLUMNS FROM t} (11 fields, from {@code column}
 * to {@code indexInclude}). Partition listings are {@code table_partitions(t)} and {@code SHOW PARTITIONS FROM t}.
 * Other listings include {@code SHOW CREATE TABLE t} (column {@code ddl}), {@code SHOW TABLES},
 * {@code show_wal([t])} and
 * {@code SHOW WAL [FROM t]} (the columns of {@code wal_tables()} and the pending rows and transactions),
 * {@code materialized_views()}, {@code materialized_view_inputs()} and {@code materialized_view_stats()} (each view's
 * state, its inputs' transactions, and what its last minutes computed),
 * {@code storage()} and {@code SHOW STORAGE} (each table's bytes on disk, then the root's),
 * {@code long_sequence(n)} (column {@code x}, 1 to n) and {@code one_row}. PostgreSQL's
 * {@code information_schema.columns}, the one qualified name a FROM reads, lists every table's columns.
 */
public final class Catalog {

    /**
     * The source the planner makes of the unquoted {@code FROM information_schema.columns}; no call can name it, as a
     * table function's name is one word.
     */
    public static final String INFORMATION_SCHEMA_COLUMNS = "information_schema.columns";
    /** The function that lists the views, whose states the executor brings up to date before it opens it. */
    public static final String MATERIALIZED_VIEWS = "materialized_views";

    private static final Map<String, Definition> DEFINITIONS = Map.ofEntries(
            entry("tables", listing(Listings.TABLES, Listings::tables)),
            entry("wal_tables", listing(Listings.WAL_TABLES, Listings::walTables)),
            entry("wal_apply_stats", listing(Listings.WAL_APPLY_STATS, Listings::walApplyStats)),
            entry(MATERIALIZED_VIEWS, new Definition(0, 0, Listings.MATERIALIZED_VIEWS,
                    _ -> (store, _, viewState) -> Listings.materializedViews(store, viewState))),
            entry("materialized_view_inputs",
                    listing(Listings.MATERIALIZED_VIEW_INPUTS, Listings::materializedViewInputs)),
            entry("materialized_view_stats",
                    listing(Listings.MATERIALIZED_VIEW_STATS, Listings::materializedViewStats)),
            entry("table_columns", ofTable(Listings.COLUMNS, Listings::columns)),
            entry("show_columns", ofTable(Listings.COLUMNS, Listings::columns)),
            entry("show_tables", listing(Listings.SHOW_TABLES, Listings::showTables)),
            entry("storage", listing(Listings.STORAGE, Listings::storage)),
            entry("show_create_table", ofTable(Listings.SHOW_CREATE_TABLE, Listings::showCreateTable)),
            entry("table_partitions", ofTable(Listings.TABLE_PARTITIONS, Listings::tablePartitions)),
            entry("show_wal", new Definition(0, 1, Listings.SHOW_WAL,
                    args -> (store, _, _) -> Listings.showWal(store, args.isEmpty() ? null : args.getFirst()))),
            entry(INFORMATION_SCHEMA_COLUMNS,
                    listing(Listings.INFORMATION_SCHEMA_COLUMNS, Listings::informationSchemaColumns)),
            entry("long_sequence", new Definition(1, 1, SequenceCursor.FIELDS, args -> {
                final long length = sequenceLength(args.getFirst());
                return (_, ctx, _) -> new SequenceCursor(length, ctx);
            })),
            entry("one_row", listing(List.of(), _ -> Listings.oneRow()))
    );

    private Catalog() {
    }

    /** The output fields and arity of {@code function}, without converting its arguments. */
    public static List<Field> describeFields(final String function, final List<String> args) {
        return definition(function, args).fields;
    }

    /** The output fields of {@code function}, for the planner. */
    public static List<Field> fields(final String function, final List<String> args) {
        final Definition definition = definition(function, args);
        definition.binder.bind(args);
        return definition.fields;
    }

    /** The rows of {@code source}, which no cancel stops. */
    @TestOnly
    public static Cursor open(final Plan.Source source, final Store store) {
        return open(source, store, QueryContext.uncancellable(), (status, _) -> status.state());
    }

    /**
     * The rows of {@code source}; {@code long_sequence}, the one source whose length the query names, checks
     * {@code ctx} at each page, so a cancel stops an operator that drains it on the calling thread. {@code viewState}
     * gives the state shown of a materialised view, which depends on what a refresh of it could still store.
     */
    public static Cursor open(
            final Plan.Source source,
            final Store store,
            final QueryContext ctx,
            final BiFunction<Views.Status, Store, String> viewState
    ) {
        final List<String> args = source.args();
        return definition(source.function(), args).binder.bind(args).open(store, ctx, viewState);
    }

    /** The names a source may have, in lower case. */
    @TestOnly
    static Set<String> names() {
        return DEFINITIONS.keySet();
    }

    // the definition of function, which takes as many arguments as args has
    private static Definition definition(final String function, final List<String> args) {
        final Definition definition = DEFINITIONS.get(function.toLowerCase(Locale.ROOT));
        if (definition == null) {
            throw new CdbException("unknown table function [function=" + function + "]", -1);
        }
        final int min = definition.minArgs;
        final int max = definition.maxArgs;
        if (args.size() < min || args.size() > max) {
            throw new CdbException("wrong argument count [function=" + function + ", expected="
                    + (min == max ? min : min + " or " + max) + ", got=" + args.size() + "]", -1);
        }
        return definition;
    }

    private static Definition listing(final List<Field> fields, final Function<Store, Cursor> rows) {
        return new Definition(0, 0, fields, _ -> (store, _, _) -> rows.apply(store));
    }

    private static Definition ofTable(final List<Field> fields, final BiFunction<Store, String, Cursor> rows) {
        return new Definition(1, 1, fields, args -> (store, _, _) -> rows.apply(store, args.getFirst()));
    }

    /** The count of {@code long_sequence(n)}; a negative count gives no rows, as in QuestDB. */
    private static long sequenceLength(final String count) {
        try {
            return Long.parseLong(count.trim());
        } catch (final NumberFormatException e) {
            throw new CdbException("count is not a number [function=long_sequence, count=" + count + "]", e);
        }
    }

    /** Converts the arguments of a call, as many as its definition allows; a value it cannot take is refused here. */
    @FunctionalInterface
    private interface Binder {

        Opener bind(List<String> args);
    }

    /** Opens the rows of a call whose arguments are bound. */
    @FunctionalInterface
    private interface Opener {

        Cursor open(Store store, QueryContext ctx, BiFunction<Views.Status, Store, String> viewState);
    }

    /** All there is to know of one name: the arguments it takes, its output fields and what opens its rows. */
    private record Definition(int minArgs, int maxArgs, List<Field> fields, Binder binder) {

        private Definition {
            Objects.requireNonNull(fields, "fields");
            Objects.requireNonNull(binder, "binder");
        }
    }
}
