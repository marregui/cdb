package dev.marregui.cdb.internal.catalog;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.PartitionInfo;
import dev.marregui.cdb.internal.store.StorageUsage;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.store.wal.WalStatus;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The store-backed listings: their fields, as QuestDB names and types them (QuestDB's INT is LONG here, STRING and CHAR
 * are VARCHAR), and their rows.
 */
final class Listings {

    /** The catalogue and schema {@code information_schema.columns} puts every table in, as PostgreSQL's defaults. */
    private static final String CATALOG_NAME = "cdb";
    private static final String SCHEMA_NAME = "public";

    static final List<Field> TABLES = List.of(
            new Field("id", CdbType.LONG),
            new Field("table_name", CdbType.VARCHAR),
            new Field("designatedTimestamp", CdbType.VARCHAR),
            new Field("partitionBy", CdbType.VARCHAR),
            new Field("walEnabled", CdbType.BOOLEAN),
            new Field("dedup", CdbType.BOOLEAN),
            new Field("ttlValue", CdbType.LONG),
            new Field("ttlUnit", CdbType.VARCHAR),
            new Field("matView", CdbType.BOOLEAN),
            new Field("directoryName", CdbType.VARCHAR),
            new Field("maxUncommittedRows", CdbType.LONG),
            new Field("o3MaxLag", CdbType.LONG),
            new Field("table_suspended", CdbType.BOOLEAN),
            new Field("table_type", CdbType.VARCHAR),
            new Field("table_row_count", CdbType.LONG),
            new Field("table_min_timestamp", CdbType.TIMESTAMP),
            new Field("table_max_timestamp", CdbType.TIMESTAMP),
            new Field("table_last_write_timestamp", CdbType.TIMESTAMP),
            new Field("table_txn", CdbType.LONG),
            new Field("table_memory_pressure_level", CdbType.LONG),
            new Field("table_write_amp_count", CdbType.LONG),
            new Field("table_write_amp_p50", CdbType.DOUBLE),
            new Field("table_write_amp_p90", CdbType.DOUBLE),
            new Field("table_write_amp_p99", CdbType.DOUBLE),
            new Field("table_write_amp_max", CdbType.DOUBLE),
            new Field("table_merge_rate_count", CdbType.LONG),
            new Field("table_merge_rate_p50", CdbType.LONG),
            new Field("table_merge_rate_p90", CdbType.LONG),
            new Field("table_merge_rate_p99", CdbType.LONG),
            new Field("table_merge_rate_max", CdbType.LONG),
            new Field("wal_pending_row_count", CdbType.LONG),
            new Field("wal_dedup_row_count_since_start", CdbType.LONG),
            new Field("wal_txn", CdbType.LONG),
            new Field("wal_max_timestamp", CdbType.TIMESTAMP),
            new Field("wal_tx_count", CdbType.LONG),
            new Field("wal_tx_size_p50", CdbType.LONG),
            new Field("wal_tx_size_p90", CdbType.LONG),
            new Field("wal_tx_size_p99", CdbType.LONG),
            new Field("wal_tx_size_max", CdbType.LONG),
            new Field("replica_batch_count", CdbType.LONG),
            new Field("replica_batch_size_p50", CdbType.LONG),
            new Field("replica_batch_size_p90", CdbType.LONG),
            new Field("replica_batch_size_p99", CdbType.LONG),
            new Field("replica_batch_size_max", CdbType.LONG),
            new Field("replica_more_pending", CdbType.BOOLEAN)
    );

    /** QuestDB's {@code wal_tables()}: eight columns, its INT as LONG and its STRING as VARCHAR. */
    static final List<Field> WAL_TABLES = List.of(
            new Field("name", CdbType.VARCHAR),
            new Field("suspended", CdbType.BOOLEAN),
            new Field("writerTxn", CdbType.LONG),
            new Field("bufferedTxnSize", CdbType.LONG),
            new Field("sequencerTxn", CdbType.LONG),
            new Field("errorTag", CdbType.VARCHAR),
            new Field("errorMessage", CdbType.VARCHAR),
            new Field("memoryPressure", CdbType.LONG)
    );

    /** cdb's own listing: every component of {@link WalStatus}, in snake case. */
    static final List<Field> WAL_APPLY_STATS = List.of(
            new Field("table_name", CdbType.VARCHAR),
            new Field("suspended", CdbType.BOOLEAN),
            new Field("applied_txn", CdbType.LONG),
            new Field("logged_txn", CdbType.LONG),
            new Field("pending_txns", CdbType.LONG),
            new Field("pending_rows", CdbType.LONG),
            new Field("pending_bytes", CdbType.LONG),
            new Field("lag_ms", CdbType.LONG),
            new Field("interval_ms", CdbType.LONG),
            new Field("applies", CdbType.LONG),
            new Field("demanded_applies", CdbType.LONG),
            new Field("applied_txns", CdbType.LONG),
            new Field("applied_rows", CdbType.LONG),
            new Field("last_apply_us", CdbType.LONG),
            new Field("apply_us", CdbType.LONG),
            new Field("checkpoints", CdbType.LONG),
            new Field("checkpoint_txn", CdbType.LONG),
            new Field("log_bytes", CdbType.LONG),
            new Field("memory_pressure", CdbType.LONG),
            new Field("last_error", CdbType.VARCHAR)
    );

    static final List<Field> MATERIALIZED_VIEWS = List.of(
            new Field("view_name", CdbType.VARCHAR),
            new Field("query", CdbType.VARCHAR),
            new Field("refresh", CdbType.VARCHAR),
            new Field("state", CdbType.VARCHAR),
            new Field("reason", CdbType.VARCHAR),
            new Field("inputs", CdbType.VARCHAR),
            new Field("dirty_ranges", CdbType.LONG),
            new Field("dirty_since", CdbType.TIMESTAMP),
            new Field("last_refresh", CdbType.TIMESTAMP),
            new Field("last_refresh_us", CdbType.LONG),
            new Field("stored_rows", CdbType.LONG)
    );

    static final List<Field> MATERIALIZED_VIEW_INPUTS = List.of(
            new Field("view_name", CdbType.VARCHAR),
            new Field("table_name", CdbType.VARCHAR),
            new Field("mapping", CdbType.VARCHAR),
            new Field("input_txn", CdbType.LONG),
            new Field("reflected_txn", CdbType.LONG)
    );

    static final List<Field> MATERIALIZED_VIEW_STATS = List.of(
            new Field("view_name", CdbType.VARCHAR),
            new Field("minute", CdbType.TIMESTAMP),
            new Field("refreshes", CdbType.LONG),
            new Field("refreshed_buckets", CdbType.LONG),
            new Field("replaced_rows", CdbType.LONG),
            new Field("refresh_us", CdbType.LONG),
            new Field("reads", CdbType.LONG),
            new Field("read_buckets", CdbType.LONG),
            new Field("read_rows", CdbType.LONG),
            new Field("read_us", CdbType.LONG)
    );

    static final List<Field> COLUMNS = List.of(
            new Field("column", CdbType.VARCHAR),
            new Field("type", CdbType.VARCHAR),
            new Field("indexed", CdbType.BOOLEAN),
            new Field("indexBlockCapacity", CdbType.LONG),
            new Field("symbolCached", CdbType.BOOLEAN),
            new Field("symbolCapacity", CdbType.LONG),
            new Field("symbolTableSize", CdbType.LONG),
            new Field("designated", CdbType.BOOLEAN),
            new Field("upsertKey", CdbType.BOOLEAN),
            new Field("indexType", CdbType.VARCHAR),
            new Field("indexInclude", CdbType.VARCHAR)
    );

    /**
     * {@code information_schema.columns}: the columns PostgreSQL's view has that a client reads to learn a schema, its
     * {@code ordinal_position} as LONG; every table is in the catalogue {@code cdb} and the schema {@code public}.
     */
    static final List<Field> INFORMATION_SCHEMA_COLUMNS = List.of(
            new Field("table_catalog", CdbType.VARCHAR),
            new Field("table_schema", CdbType.VARCHAR),
            new Field("table_name", CdbType.VARCHAR),
            new Field("column_name", CdbType.VARCHAR),
            new Field("ordinal_position", CdbType.LONG),
            new Field("column_default", CdbType.VARCHAR),
            new Field("is_nullable", CdbType.VARCHAR),
            new Field("data_type", CdbType.VARCHAR)
    );

    /** The columns returned by {@code SHOW PARTITIONS}. */
    static final List<Field> TABLE_PARTITIONS = List.of(
            new Field("index", CdbType.LONG),
            new Field("partitionBy", CdbType.SYMBOL),
            new Field("name", CdbType.VARCHAR),
            new Field("minTimestamp", CdbType.TIMESTAMP),
            new Field("maxTimestamp", CdbType.TIMESTAMP),
            new Field("numRows", CdbType.LONG),
            new Field("diskSize", CdbType.LONG),
            new Field("active", CdbType.BOOLEAN),
            new Field("tableName", CdbType.VARCHAR),
            new Field("state", CdbType.SYMBOL),
            new Field("format", CdbType.SYMBOL)
    );

    /** {@code SHOW WAL}: the columns of {@code wal_tables()}, then the commits and rows its table has queued. */
    static final List<Field> SHOW_WAL;

    static {
        final List<Field> fields = new ArrayList<>(WAL_TABLES);
        fields.add(new Field("pendingRows", CdbType.LONG));
        fields.add(new Field("pendingTxns", CdbType.LONG));
        SHOW_WAL = List.copyOf(fields);
    }

    static final List<Field> SHOW_TABLES = List.of(new Field("table_name", CdbType.VARCHAR));

    /** {@code SHOW STORAGE} and {@code storage()}: a table's bytes on disk, and the store's limit and free space. */
    static final List<Field> STORAGE = List.of(
            new Field("table_name", CdbType.VARCHAR),
            new Field("data_bytes", CdbType.LONG),
            new Field("version_bytes", CdbType.LONG),
            new Field("log_bytes", CdbType.LONG),
            new Field("total_bytes", CdbType.LONG),
            new Field("limit_bytes", CdbType.LONG),
            new Field("free_bytes", CdbType.LONG),
            new Field("state", CdbType.VARCHAR),
            new Field("error", CdbType.VARCHAR)
    );

    static final List<Field> SHOW_CREATE_TABLE = List.of(new Field("ddl", CdbType.VARCHAR));

    /** QuestDB's {@code cairo.max.uncommitted.rows} and {@code cairo.o3.max.lag}, its defaults (live server). */
    private static final long MAX_UNCOMMITTED_ROWS = 500_000;
    private static final long O3_MAX_LAG_MICROS = 600_000_000;

    /** What {@code errorTag} says of a failure: QuestDB tags the kind of its error, cdb has one kind. */
    private static final String ERROR_TAG = "ERROR";

    /** The index type QuestDB names for an index created without {@code TYPE}. */
    private static final String BITMAP = "BITMAP";

    /** Microseconds in an hour, a day and a week: the units of a TTL as QuestDB's {@code ttlUnit} names them. */
    private static final long HOUR_MICROS = 3_600_000_000L;
    private static final long DAY_MICROS = 24 * HOUR_MICROS;
    private static final long WEEK_MICROS = 7 * DAY_MICROS;
    private static final long NANOS_PER_MICRO = 1_000L;

    private Listings() {
    }

    /**
     * {@code tables()}: one row per table, in name order; {@code id} is the row's position, from 1. A table is WAL in
     * QuestDB's sense when it is partitioned; the columns of QuestDB's runtime statistics hold what QuestDB reports for
     * a table written once: 0 for the WAL, merge and replica figures, the newest row's timestamp for the last write.
     * A degraded table lists its checkpoint definition and is suspended, with its recovery error and with no row
     * count or write timestamps.
     */
    static Cursor tables(final Store store) {
        final PageBuilder rows = new PageBuilder(TABLES);
        long id = 0;
        for (final String name : store.tables()) {
            final TableDef degraded = store.degradedDefinition(name);
            final TableReader reader = degraded == null ? readerOrNull(store, name) : null;
            if (degraded == null && reader == null) {
                continue;
            }
            try (reader) {
                final TableDef def = reader == null ? degraded : reader.def();
                long minTimestamp = Vector.NULL_LONG;
                long maxTimestamp = Vector.NULL_LONG;
                if (reader != null) {
                    for (final PartitionReader partition : reader.partitions()) {
                        if (partition.rowCount() == 0) {
                            continue;
                        }
                        if (minTimestamp == Vector.NULL_LONG || partition.minTimestamp() < minTimestamp) {
                            minTimestamp = partition.minTimestamp();
                        }
                        if (maxTimestamp == Vector.NULL_LONG || partition.maxTimestamp() > maxTimestamp) {
                            maxTimestamp = partition.maxTimestamp();
                        }
                    }
                }
                final boolean wal = isWal(def);
                rows.integer(0, ++id);
                rows.text(1, def.name());
                rows.text(2, def.timestampIndex() < 0 ? null : def.columns().get(def.timestampIndex()).name());
                rows.text(3, def.partitionBy().name());
                rows.bool(4, wal);
                rows.bool(5, !def.dedupKeys().isEmpty());
                rows.integer(6, ttlValue(def.ttlMicrosOrMonths()));
                rows.text(7, ttlUnit(def.ttlMicrosOrMonths()));
                rows.bool(8, def.view() != null);
                rows.text(9, wal ? def.name() + '~' + id : def.name());
                rows.integer(10, MAX_UNCOMMITTED_ROWS);
                rows.integer(11, O3_MAX_LAG_MICROS);
                rows.bool(12, degraded != null);
                rows.text(13, def.view() == null ? "T" : "M");
                rows.integer(14, reader == null ? Vector.NULL_LONG : reader.rowCount());
                // QuestDB tracks no lower bound for a table it writes without WAL (its own qdb_server).
                rows.integer(15, wal ? def.timestampMicros(minTimestamp) : Vector.NULL_LONG);
                rows.integer(16, def.timestampMicros(maxTimestamp));
                rows.integer(17, def.timestampMicros(maxTimestamp));
                rows.integer(18, Vector.NULL_LONG);
                rows.integer(19, wal ? 0 : Vector.NULL_LONG);
                rows.integer(20, 0);
                for (int i = 21; i <= 24; i++) {
                    rows.real(i, 0.0);
                }
                for (int i = 25; i <= 31; i++) {
                    rows.integer(i, 0);
                }
                rows.integer(32, Vector.NULL_LONG);
                rows.integer(33, wal ? def.timestampMicros(maxTimestamp) : Vector.NULL_LONG);
                for (int i = 34; i <= 43; i++) {
                    rows.integer(i, 0);
                }
                rows.bool(44, false);
                rows.endRow();
            }
        }
        return new PagesCursor(TABLES, rows.finish());
    }

    /**
     * {@code wal_tables()}: QuestDB's columns for the store's log, one row per table in name order: {@code writerTxn}
     * is the last transaction published to readers, {@code sequencerTxn} the last one answered and
     * {@code bufferedTxnSize} the commits logged and not yet applied. No reader of the table is opened.
     */
    static Cursor walTables(final Store store) {
        final PageBuilder rows = new PageBuilder(WAL_TABLES);
        for (final WalStatus status : store.walStatus()) {
            putWalTablesColumns(rows, status);
            rows.endRow();
        }
        return new PagesCursor(WAL_TABLES, rows.finish());
    }

    /**
     * {@code wal_apply_stats()}: one row per table in name order, every component of the table's {@link WalStatus};
     * {@code last_error} is NULL when there is none. No reader of the table is opened.
     */
    static Cursor walApplyStats(final Store store) {
        final PageBuilder rows = new PageBuilder(WAL_APPLY_STATS);
        for (final WalStatus status : store.walStatus()) {
            rows.text(0, status.table());
            rows.bool(1, status.suspended());
            rows.integer(2, status.appliedTxn());
            rows.integer(3, status.loggedTxn());
            rows.integer(4, status.pendingTxns());
            rows.integer(5, status.pendingRows());
            rows.integer(6, status.pendingBytes());
            rows.integer(7, status.lagMillis());
            rows.integer(8, status.intervalMillis());
            rows.integer(9, status.applies());
            rows.integer(10, status.demandedApplies());
            rows.integer(11, status.appliedTxns());
            rows.integer(12, status.appliedRows());
            rows.integer(13, status.lastApplyMicros());
            rows.integer(14, status.applyMicros());
            rows.integer(15, status.checkpoints());
            rows.integer(16, status.checkpointTxn());
            rows.integer(17, status.logBytes());
            rows.integer(18, status.memoryPressure());
            rows.text(19, status.lastError());
            rows.endRow();
        }
        return new PagesCursor(WAL_APPLY_STATS, rows.finish());
    }

    /**
     * {@code materialized_views()}: one row per view, as {@link Views#statuses} orders them. {@code dirty_ranges}
     * counts the spans of time yet to be stored, the view's own and its inputs'; {@code dirty_since} is NULL when there
     * is none, {@code last_refresh} and its duration are NULL before the first refresh. {@code stored_rows} is what the
     * view keeps, which a read completes; NULL for a view that cannot be read. {@code state} gives each view's.
     */
    static Cursor materializedViews(final Store store, final BiFunction<Views.Status, Store, String> state) {
        final PageBuilder rows = new PageBuilder(MATERIALIZED_VIEWS);
        for (final Views.Status status : store.views().statuses()) {
            final TableDef def = status.def();
            final ViewDef view = def.view();
            final long dirtyRanges = dirtyRanges(status.dirty());
            final boolean refreshed = status.lastRefreshMicros() > 0;
            rows.text(0, def.name());
            rows.text(1, view.query());
            rows.text(2, PlanText.of(view.refresh()));
            rows.text(3, state.apply(status, store));
            rows.text(4, status.reason());
            rows.text(5, String.join(", ", view.inputs().stream().map(ViewInput::table).toList()));
            rows.integer(6, dirtyRanges);
            rows.integer(7, dirtyRanges == 0 ? Vector.NULL_LONG : status.oldestDirtyMicros());
            rows.integer(8, refreshed ? status.lastRefreshMicros() : Vector.NULL_LONG);
            rows.integer(9, refreshed ? status.lastRefreshNanos() / NANOS_PER_MICRO : Vector.NULL_LONG);
            rows.integer(10, storedRows(store, def.name()));
            rows.endRow();
        }
        return new PagesCursor(MATERIALIZED_VIEWS, rows.finish());
    }

    private static long dirtyRanges(final Views.Dirty dirty) {
        long ranges = dirty.own().fromMicros().length;
        for (final TimeSpans input : dirty.input().values()) {
            ranges += input.fromMicros().length;
        }
        return ranges;
    }

    private static long storedRows(final Store store, final String view) {
        if (store.degradedDefinition(view) != null) {
            return Vector.NULL_LONG;
        }
        try (final TableReader reader = readerOrNull(store, view)) {
            return reader == null ? Vector.NULL_LONG : reader.rowCount();
        }
    }

    /**
     * {@code materialized_view_inputs()}: one row per view and table it reads, in the view's order. {@code input_txn}
     * is the table's last transaction, 0 for none yet, and {@code reflected_txn} the last one the view's stored rows
     * reflect, NULL for none.
     */
    static Cursor materializedViewInputs(final Store store) {
        final PageBuilder rows = new PageBuilder(MATERIALIZED_VIEW_INPUTS);
        for (final Views.Status status : store.views().statuses()) {
            for (final ViewInput input : status.def().view().inputs()) {
                rows.text(0, status.def().name());
                rows.text(1, input.table());
                rows.text(2, input.mapping().name());
                final long reflectedTxn = status.reflectedTxn().getOrDefault(input.table(), 0L);
                rows.integer(3, status.inputTxn().getOrDefault(input.table(), Vector.NULL_LONG));
                rows.integer(4, reflectedTxn == 0L ? Vector.NULL_LONG : reflectedTxn);
                rows.endRow();
            }
        }
        return new PagesCursor(MATERIALIZED_VIEW_INPUTS, rows.finish());
    }

    /**
     * {@code materialized_view_stats()}: one row per view and minute, oldest first, with how many refreshes ran and
     * what they computed, then how many reads computed what was not stored and what that was, 0 for the side with
     * nothing in that minute. The minutes are those the store keeps in memory: they start empty when it opens.
     */
    static Cursor materializedViewStats(final Store store) {
        final PageBuilder rows = new PageBuilder(MATERIALIZED_VIEW_STATS);
        for (final Views.Status status : store.views().statuses()) {
            for (final Map.Entry<Long, long[]> minute : minutes(status.samples()).entrySet()) {
                rows.text(0, status.def().name());
                rows.integer(1, minute.getKey());
                for (int i = 0; i < minute.getValue().length; i++) {
                    // nanoseconds are summed first, so that many short reads do not round to nothing
                    rows.integer(2 + i, i % 4 == 3 ? minute.getValue()[i] / NANOS_PER_MICRO : minute.getValue()[i]);
                }
                rows.endRow();
            }
        }
        return new PagesCursor(MATERIALIZED_VIEW_STATS, rows.finish());
    }

    /** By minute, the count, buckets, rows and nanoseconds of the refreshes, then those of the reads. */
    private static Map<Long, long[]> minutes(final List<Views.Sample> samples) {
        final Map<Long, long[]> minutes = new TreeMap<>();
        for (final Views.Sample sample : samples) {
            final long[] sums = minutes.computeIfAbsent(sample.atMicros(), _ -> new long[8]);
            final int at = sample.read() ? 4 : 0;
            sums[at] += sample.refreshes() + sample.reads();
            sums[at + 1] += sample.buckets();
            sums[at + 2] += sample.rows();
            sums[at + 3] += sample.nanos();
        }
        return minutes;
    }

    /**
     * {@code SHOW STORAGE}: one row per table in name order, then one row for the whole root with a NULL
     * {@code table_name}, its {@code data_bytes} holding the files outside the tables too (the root's lock, dropped
     * tables' folders not yet deleted). Every row carries the store's limit (0 for none) and the file system's free
     * space. A table row shows whether startup recovery succeeded, with the cause when it failed. Walks the root:
     * every file counted once, so a column file two versions share counts in the newer only.
     */
    static Cursor storage(final Store store) {
        final StorageUsage usage = store.storageUsage();
        final PageBuilder rows = new PageBuilder(STORAGE);
        long versions = 0L;
        long log = 0L;
        boolean classified = true;
        for (final StorageUsage.Table table : usage.tables()) {
            storageRow(rows, table.table(), table.dataBytes(), table.versionBytes(), table.logBytes(),
                    table.totalBytes(), table.error(), usage);
            if (table.totalBytes() != Vector.NULL_LONG) {
                versions += table.versionBytes();
                log += table.logBytes();
            } else {
                classified = false;
            }
        }
        // what the tables do not hold is the root's own: counted as data
        final long total = usage.totalBytes();
        if (!classified || total == Vector.NULL_LONG) {
            storageRow(rows, null, Vector.NULL_LONG, Vector.NULL_LONG, Vector.NULL_LONG, total, null, usage);
        } else {
            storageRow(rows, null, total - versions - log, versions, log, total, null, usage);
        }
        return new PagesCursor(STORAGE, rows.finish());
    }

    private static void storageRow(
            final PageBuilder rows,
            final String table,
            final long data,
            final long versions,
            final long log,
            final long total,
            final String error,
            final StorageUsage usage
    ) {
        rows.text(0, table);
        rows.integer(1, data);
        rows.integer(2, versions);
        rows.integer(3, log);
        rows.integer(4, total);
        rows.integer(5, usage.limitBytes());
        rows.integer(6, usage.freeBytes());
        rows.text(7, table == null ? null : error == null ? "available" : "degraded");
        rows.text(8, error);
        rows.endRow();
    }

    /**
     * {@code SHOW PARTITIONS FROM table}: one row per partition, oldest first, {@code index} its position from 0;
     * {@code active} marks the newest attached partition.
     */
    static Cursor tablePartitions(final Store store, final String table) {
        final Store.PartitionListing listing = store.partitionListing(table);
        final TableDef def = listing.def();
        final PageBuilder rows = new PageBuilder(TABLE_PARTITIONS);
        long index = 0;
        for (final PartitionInfo partition : listing.partitions()) {
            rows.integer(0, index++);
            rows.text(1, def.partitionBy().name());
            rows.text(2, partition.name());
            rows.integer(3, partition.minTimestampMicros());
            rows.integer(4, partition.maxTimestampMicros());
            rows.integer(5, partition.rows());
            rows.integer(6, partition.diskBytes());
            rows.bool(7, partition.active());
            rows.text(8, def.name());
            rows.text(9, partition.detached() ? "detached" : "attached");
            rows.text(10, partition.format());
            rows.endRow();
        }
        return new PagesCursor(TABLE_PARTITIONS, rows.finish());
    }

    /**
     * {@code SHOW WAL [FROM table]}: the rows of {@code wal_tables()} in name order, then {@code pendingRows} and
     * {@code pendingTxns}; {@code table} null lists every table, else only that one (names match without regard to
     * case). No reader of the table is opened.
     */
    static Cursor showWal(final Store store, final String table) {
        final TableDef def = table == null ? null : store.walDefinition(table);
        if (table != null && def == null) {
            throw new CdbException("table does not exist [table=" + table + "]", -1);
        }
        final String name = def == null ? null : def.name();
        final PageBuilder rows = new PageBuilder(SHOW_WAL);
        for (final WalStatus status : store.walStatus()) {
            if (name != null && !name.equals(status.table())) {
                continue;
            }
            putWalTablesColumns(rows, status);
            rows.integer(8, status.pendingRows());
            rows.integer(9, status.pendingTxns());
            rows.endRow();
        }
        return new PagesCursor(SHOW_WAL, rows.finish());
    }

    /**
     * {@code table_columns(table)} and {@code SHOW COLUMNS FROM table}: one row per column, in table order. A SYMBOL's
     * {@code symbolTableSize} counts the distinct values its rows hold, NULL counted once as QuestDB counts it.
     */
    static Cursor columns(final Store store, final String table) {
        final PageBuilder rows = new PageBuilder(COLUMNS);
        try (final TableReader reader = store.reader(existing(store, table).name())) {
            // the snapshot's own definition: a column change since the lookup moves the columns' indexes
            final TableDef def = reader.def();
            final List<ColumnDef> columns = def.columns();
            for (int i = 0; i < columns.size(); i++) {
                final ColumnDef column = columns.get(i);
                rows.text(0, column.name());
                rows.text(1, column.type().sqlName());
                rows.bool(2, column.indexed());
                rows.integer(3, column.indexBlockCapacity());
                rows.bool(4, column.symbolCached());
                rows.integer(5, column.symbolCapacity());
                rows.integer(6, column.type() == CdbType.SYMBOL ? symbolCount(reader, i) : 0);
                rows.bool(7, i == def.timestampIndex());
                rows.bool(8, isUpsertKey(def, column.name()));
                rows.text(9, column.indexed() ? BITMAP : "");
                rows.text(10, "");
                rows.endRow();
            }
        }
        return new PagesCursor(COLUMNS, rows.finish());
    }

    /**
     * {@code information_schema.columns}: one row per column of every table, tables in name order and columns in
     * table order, {@code ordinal_position} from 1. {@code data_type} is the name PostgreSQL gives the type the wire
     * describes the column as ({@code PgTypes.oid}), so a client sees one type for a column in both; every column is
     * nullable, as cdb has no NOT NULL. A table dropped while the listing is made is left out.
     */
    static Cursor informationSchemaColumns(final Store store) {
        final PageBuilder rows = new PageBuilder(INFORMATION_SCHEMA_COLUMNS);
        for (final String name : store.tables()) {
            final TableDef degraded = store.degradedDefinition(name);
            final TableReader reader = degraded == null ? readerOrNull(store, name) : null;
            if (degraded == null && reader == null) {
                continue;
            }
            try (reader) {
                final TableDef def = reader == null ? degraded : reader.def();
                final List<ColumnDef> columns = def.columns();
                for (int i = 0; i < columns.size(); i++) {
                    final ColumnDef column = columns.get(i);
                    rows.text(0, CATALOG_NAME);
                    rows.text(1, SCHEMA_NAME);
                    rows.text(2, def.name());
                    rows.text(3, column.name());
                    rows.integer(4, i + 1);
                    rows.text(5, null);
                    rows.text(6, "YES");
                    rows.text(7, postgresTypeName(column.type()));
                    rows.endRow();
                }
            }
        }
        return new PagesCursor(INFORMATION_SCHEMA_COLUMNS, rows.finish());
    }

    /** PostgreSQL's {@code information_schema} name of the type a column of {@code type} goes on the wire as. */
    static String postgresTypeName(final CdbType type) {
        return switch (type) {
            case BOOLEAN -> "boolean";
            case LONG -> "bigint";
            case DOUBLE -> "double precision";
            case TIMESTAMP, TIMESTAMP_NS -> "timestamp without time zone";
            case SYMBOL, VARCHAR -> "character varying";
            case JSON -> "json";
            case UUID -> "uuid";
            case DOUBLE_ARRAY, LONG_ARRAY -> "ARRAY";
            case BINARY -> "bytea";
        };
    }

    /**
     * {@code SHOW CREATE TABLE table}: the statement as QuestDB writes it, its layout included; a SYMBOL's capacity is
     * left out as QuestDB leaves it out. A column name that does not read as one without quotes has them. For a
     * materialised view it is the {@code CREATE MATERIALIZED VIEW} statement, its query as it was written, and after
     * it an {@code ALTER TABLE} for the TTL and the compression, which that statement has no clause for.
     */
    static Cursor showCreateTable(final Store store, final String table) {
        final TableDef def = existing(store, table);
        final PageBuilder rows = new PageBuilder(SHOW_CREATE_TABLE);
        rows.text(0, def.view() == null ? createTable(def) : createView(def));
        rows.endRow();
        return new PagesCursor(SHOW_CREATE_TABLE, rows.finish());
    }

    private static String createView(final TableDef def) {
        final ViewDef view = def.view();
        final StringBuilder sb = new StringBuilder(128 + view.query().length());
        sb.append("CREATE MATERIALIZED VIEW '").append(def.name().replace("'", "''")).append("' ")
                .append(PlanText.of(view.refresh()));
        // the planner maps an input FULL only where the statement asks for it
        if (view.inputs().stream().anyMatch(input -> input.mapping() == ViewMapping.FULL)) {
            sb.append(" FULL REFRESH");
        }
        sb.append(" PARTITION BY ").append(def.partitionBy().name()).append(" AS\n").append(view.query()).append(';');
        final String alter = "\nALTER TABLE " + Parser.nameText(def.name()) + " SET ";
        if (def.ttlMicrosOrMonths() != 0) {
            putTtl(sb.append(alter), def.ttlMicrosOrMonths());
            sb.append(';');
        }
        if (def.compressed()) {
            sb.append(alter).append("COMPRESSION ON;");
        }
        return sb.toString();
    }

    private static String createTable(final TableDef def) {
        final StringBuilder sb = new StringBuilder(64 + 32 * def.columns().size());
        sb.append("CREATE TABLE '").append(def.name().replace("'", "''")).append("' ( \n");
        final List<ColumnDef> columns = def.columns();
        for (int i = 0; i < columns.size(); i++) {
            final ColumnDef column = columns.get(i);
            if (i > 0) {
                sb.append(",\n");
            }
            sb.append('\t').append(Parser.nameText(column.name())).append(' ').append(column.type().sqlName());
            if (column.type() == CdbType.SYMBOL && !column.symbolCached()) {
                sb.append(" NOCACHE");
            }
            if (column.indexed()) {
                sb.append(" INDEX CAPACITY ").append(column.indexBlockCapacity());
            }
            if (column.schema() != null) {
                sb.append(" SCHEMA (").append(column.schema().text()).append(')');
                if (column.pending()) {
                    sb.append(" FOR NEW WRITES");
                }
            }
            if (column.generated() != null) {
                sb.append(' ').append(column.generated().clause(Parser.nameText(column.generated().source())));
            }
        }
        sb.append("\n)");
        if (def.timestampIndex() >= 0) {
            sb.append(" timestamp(").append(Parser.nameText(columns.get(def.timestampIndex()).name())).append(')');
            sb.append(" PARTITION BY ").append(def.partitionBy().name());
            if (def.ttlMicrosOrMonths() != 0) {
                putTtl(sb.append(' '), def.ttlMicrosOrMonths());
            }
            if (def.compressed()) {
                sb.append(" COMPRESSION ON");
            }
            if (!isWal(def)) {
                sb.append(" BYPASS WAL");
            }
        }
        if (!def.dedupKeys().isEmpty()) {
            sb.append("\nDEDUP UPSERT KEYS(");
            boolean first = true;
            for (final ColumnDef column : columns) {
                if (isUpsertKey(def, column.name())) {
                    sb.append(first ? "" : ",").append(Parser.nameText(column.name()));
                    first = false;
                }
            }
            sb.append(')');
        }
        return sb.append(';').toString();
    }

    /** {@code SHOW TABLES}: the tables' names, sorted. */
    static Cursor showTables(final Store store) {
        final PageBuilder rows = new PageBuilder(SHOW_TABLES);
        for (final String name : store.tables()) {
            rows.text(0, name);
            rows.endRow();
        }
        return new PagesCursor(SHOW_TABLES, rows.finish());
    }

    /** A single row with no column: the source of a SELECT without FROM. */
    static Cursor oneRow() {
        return new PagesCursor(List.of(), List.of(new Page(new Vector[0], 1)));
    }

    // a table dropped between store.tables() and its read is left out, as QuestDB's tables() never fails on one
    private static TableReader readerOrNull(final Store store, final String table) {
        try {
            return store.reader(table);
        } catch (final CdbException e) {
            if (store.def(table) == null) {
                return null;
            }
            throw e;
        }
    }

    /**
     * The unit QuestDB's {@code tables()} names for a TTL kept as {@link TableDef#ttlMicrosOrMonths}: months as YEAR
     * when they make whole years, else MONTH; a span as the largest of WEEK, DAY and HOUR that divides it; HOUR for
     * none (QuestDB reports 0 HOUR then).
     */
    private static String ttlUnit(final long ttlMicrosOrMonths) {
        if (ttlMicrosOrMonths < 0) {
            return ttlMicrosOrMonths % 12 == 0 ? "YEAR" : "MONTH";
        }
        if (ttlMicrosOrMonths > 0 && ttlMicrosOrMonths % WEEK_MICROS == 0) {
            return "WEEK";
        }
        return ttlMicrosOrMonths > 0 && ttlMicrosOrMonths % DAY_MICROS == 0 ? "DAY" : "HOUR";
    }

    /** The TTL counted in the unit {@link #ttlUnit} names. */
    private static long ttlValue(final long ttlMicrosOrMonths) {
        return switch (ttlUnit(ttlMicrosOrMonths)) {
            case "YEAR" -> -ttlMicrosOrMonths / 12;
            case "MONTH" -> -ttlMicrosOrMonths;
            case "WEEK" -> ttlMicrosOrMonths / WEEK_MICROS;
            case "DAY" -> ttlMicrosOrMonths / DAY_MICROS;
            default -> (ttlMicrosOrMonths + HOUR_MICROS - 1) / HOUR_MICROS;
        };
    }

    /** The TTL as its clause: {@code TTL 9 YEARS}. */
    private static void putTtl(final StringBuilder sb, final long ttlMicrosOrMonths) {
        final long count = ttlValue(ttlMicrosOrMonths);
        sb.append("TTL ").append(count).append(' ').append(ttlUnit(ttlMicrosOrMonths));
        if (count > 1) {
            sb.append('S');
        }
    }

    /** The eight columns {@code wal_tables()} and {@code SHOW WAL} share, written into the row being built. */
    private static void putWalTablesColumns(final PageBuilder rows, final WalStatus status) {
        rows.text(0, status.table());
        rows.bool(1, status.suspended());
        rows.integer(2, status.appliedTxn());
        rows.integer(3, status.pendingTxns());
        rows.integer(4, status.loggedTxn());
        rows.text(5, status.lastError() == null ? "" : ERROR_TAG);
        rows.text(6, status.lastError() == null ? "" : status.lastError());
        rows.integer(7, status.memoryPressure());
    }

    private static TableDef existing(final Store store, final String table) {
        final TableDef def = store.def(table);
        if (def == null) {
            throw new CdbException("table does not exist [table=" + table + "]", -1);
        }
        return def;
    }

    /** Every table has a log; a table is reported as QuestDB would have made it: WAL when partitioned. */
    private static boolean isWal(final TableDef def) {
        return def.partitionBy() != PartitionBy.NONE;
    }

    /** The distinct values of SYMBOL column {@code column} over the snapshot, a NULL among them counted once. */
    private static long symbolCount(final TableReader reader, final int column) {
        final Set<String> values = new HashSet<>();
        boolean hasNull = false;
        final Vector chunk = Vector.of(CdbType.SYMBOL, Page.CAPACITY);
        for (final PartitionReader partition : reader.partitions()) {
            for (long from = 0; from < partition.rowCount(); from += Page.CAPACITY) {
                final int n = (int) Math.min(Page.CAPACITY, partition.rowCount() - from);
                partition.read(column, from, n, chunk, 0);
                for (int i = 0; i < n; i++) {
                    if (chunk.isNull(i)) {
                        hasNull = true;
                    } else {
                        values.add(chunk.textAt(i));
                    }
                }
            }
        }
        return values.size() + (hasNull ? 1 : 0);
    }

    private static boolean isUpsertKey(final TableDef def, final String column) {
        for (final String key : def.dedupKeys()) {
            if (key.equalsIgnoreCase(column)) {
                return true;
            }
        }
        return false;
    }
}
