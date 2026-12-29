package dev.marregui.cdb.internal.catalog;

import java.util.List;
import java.util.Locale;
import java.util.function.BiFunction;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;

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

    private Catalog() {
    }

    /** The output fields of {@code function}, for the planner. */
    public static List<Field> fields(final String function, final List<String> args) {
        return fields(function, args, true);
    }

    /** The output fields and arity of {@code function}, without converting its arguments. */
    public static List<Field> describeFields(final String function, final List<String> args) {
        return fields(function, args, false);
    }

    private static List<Field> fields(final String function, final List<String> args, final boolean validateValues) {
        return switch (function.toLowerCase(Locale.ROOT)) {
            case "tables" -> {
                requireArgs(function, args, 0);
                yield Listings.TABLES;
            }
            case "wal_tables" -> {
                requireArgs(function, args, 0);
                yield Listings.WAL_TABLES;
            }
            case "wal_apply_stats" -> {
                requireArgs(function, args, 0);
                yield Listings.WAL_APPLY_STATS;
            }
            case MATERIALIZED_VIEWS -> {
                requireArgs(function, args, 0);
                yield Listings.MATERIALIZED_VIEWS;
            }
            case "materialized_view_inputs" -> {
                requireArgs(function, args, 0);
                yield Listings.MATERIALIZED_VIEW_INPUTS;
            }
            case "materialized_view_stats" -> {
                requireArgs(function, args, 0);
                yield Listings.MATERIALIZED_VIEW_STATS;
            }
            case "table_columns", "show_columns" -> {
                requireArgs(function, args, 1);
                yield Listings.COLUMNS;
            }
            case "show_tables" -> {
                requireArgs(function, args, 0);
                yield Listings.SHOW_TABLES;
            }
            case "storage" -> {
                requireArgs(function, args, 0);
                yield Listings.STORAGE;
            }
            case "show_create_table" -> {
                requireArgs(function, args, 1);
                yield Listings.SHOW_CREATE_TABLE;
            }
            case "table_partitions" -> {
                requireArgs(function, args, 1);
                yield Listings.TABLE_PARTITIONS;
            }
            case "show_wal" -> {
                requireWalArgs(function, args);
                yield Listings.SHOW_WAL;
            }
            case INFORMATION_SCHEMA_COLUMNS -> {
                requireArgs(function, args, 0);
                yield Listings.INFORMATION_SCHEMA_COLUMNS;
            }
            case "long_sequence" -> {
                requireArgs("long_sequence", args, 1);
                if (validateValues) {
                    sequenceLength(args);
                }
                yield SequenceCursor.FIELDS;
            }
            case "one_row" -> {
                requireArgs(function, args, 0);
                yield List.of();
            }
            default -> throw new CdbException("unknown table function [function=" + function + "]", -1);
        };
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
        final String function = source.function();
        final List<String> args = source.args();
        fields(function, args);
        return switch (function.toLowerCase(Locale.ROOT)) {
            case "tables" -> Listings.tables(store);
            case "wal_tables" -> Listings.walTables(store);
            case "wal_apply_stats" -> Listings.walApplyStats(store);
            case MATERIALIZED_VIEWS -> Listings.materializedViews(store, viewState);
            case "materialized_view_inputs" -> Listings.materializedViewInputs(store);
            case "materialized_view_stats" -> Listings.materializedViewStats(store);
            case "table_columns", "show_columns" -> Listings.columns(store, args.get(0));
            case "show_tables" -> Listings.showTables(store);
            case "storage" -> Listings.storage(store);
            case "show_create_table" -> Listings.showCreateTable(store, args.get(0));
            case "table_partitions" -> Listings.tablePartitions(store, args.get(0));
            case "show_wal" -> Listings.showWal(store, args.isEmpty() ? null : args.get(0));
            case INFORMATION_SCHEMA_COLUMNS -> Listings.informationSchemaColumns(store);
            case "long_sequence" -> new SequenceCursor(sequenceLength(args), ctx);
            default -> Listings.oneRow();
        };
    }

    private static void requireArgs(final String function, final List<String> args, final int expected) {
        if (args.size() != expected) {
            throw new CdbException(
                    "wrong argument count [function=" + function + ", expected=" + expected + ", got=" + args.size()
                            + "]",
                    -1
            );
        }
    }

    private static void requireWalArgs(final String function, final List<String> args) {
        if (args.size() > 1) {
            throw new CdbException(
                    "wrong argument count [function=" + function + ", expected=0 or 1, got=" + args.size() + "]",
                    -1
            );
        }
    }

    /** The count of {@code long_sequence(n)}; a negative count gives no rows, as in QuestDB. */
    private static long sequenceLength(final List<String> args) {
        try {
            return Long.parseLong(args.get(0).trim());
        } catch (final NumberFormatException e) {
            throw new CdbException("count is not a number [function=long_sequence, count=" + args.get(0) + "]", e);
        }
    }
}
