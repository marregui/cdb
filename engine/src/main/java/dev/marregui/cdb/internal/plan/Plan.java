package dev.marregui.cdb.internal.plan;

import java.util.Arrays;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.vector.Field;

/**
 * A query as a tree of operators, every name resolved and every type checked; the executor builds one cursor per node.
 * Each node's {@link #fields()} is its output; a {@link Bound.Column} index in a node refers to its child's output
 * ({@link Join}: the left's fields, then the right's).
 */
public sealed interface Plan {

    List<Field> fields();

    /** A sort key gives the input column, its direction and where its NULLs go, before or after every value. */
    record SortKey(int column, boolean descending, boolean nullsFirst) {

        /** A key whose NULLs take their place as the largest value: last ascending, first descending. */
        public SortKey(final int column, final boolean descending) {
            this(column, descending, descending);
        }

        /** True when a NULL is larger than every value in the ascending order that {@code descending} reverses. */
        public boolean nullsLargest() {
            return descending == nullsFirst;
        }
    }

    /**
     * A table scan in designated-timestamp order over {@code [fromColumnUnit, toColumnUnit)}, both in the designated
     * column's unit: nanoseconds when {@code nanosecondBounds}, else microseconds.
     * With no time filter, the bounds are {@link Long#MIN_VALUE} and {@link Long#MAX_VALUE}.
     * Numeric {@code terms} keep NULL and NaN rows for the {@link Filter} above to decide.
     * Text terms are exact, so a filter made entirely of them is elided.
     * {@code newestFirst} reads in descending timestamp order, starting with the newest partition.
     * {@code spans} not null leaves out the rows of that range that lie in none of them; the filter above still decides
     * every row in them, so a plan without them reads more and answers the same. An empty list is a scan of no row.
     */
    record Scan(
            String table,
            int[] columns,
            long fromColumnUnit,
            long toColumnUnit,
            List<ScanTerm> terms,
            boolean newestFirst,
            List<Field> fields,
            boolean nanosecondBounds,
            TimeRanges spans
    ) implements Plan {

        /** A scan of every row in its range. */
        public Scan(
                final String table,
                final int[] columns,
                final long fromColumnUnit,
                final long toColumnUnit,
                final List<ScanTerm> terms,
                final boolean newestFirst,
                final List<Field> fields,
                final boolean nanosecondBounds
        ) {
            this(table, columns, fromColumnUnit, toColumnUnit, terms, newestFirst, fields, nanosecondBounds, null);
        }

        /** A scan with microsecond bounds. */
        @TestOnly
        public Scan(
                final String table,
                final int[] columns,
                final long fromMicros,
                final long toMicros,
                final List<ScanTerm> terms,
                final boolean newestFirst,
                final List<Field> fields
        ) {
            this(table, columns, fromMicros, toMicros, terms, newestFirst, fields, false);
        }
    }

    /**
     * A top-level AND term of a scan's filter: output column {@code column} (an index into the scan's fields) compared
     * by {@code op} with a constant of its type: {@code longValue} for LONG and TIMESTAMP, {@code doubleValue} for
     * DOUBLE, {@code textValue} for SYMBOL and VARCHAR ({@link Compare#EQ} and {@link Compare#NE} only), and the high
     * half {@code longValue} with the low half {@code lowValue} for UUID ({@link Compare#EQ} only).
     */
    record ScanTerm(int column, Compare op, long longValue, double doubleValue, String textValue, long lowValue) {

        /** A term of a type of one value. */
        public ScanTerm(
                final int column,
                final Compare op,
                final long longValue,
                final double doubleValue,
                final String textValue
        ) {
            this(column, op, longValue, doubleValue, textValue, 0L);
        }
    }

    /**
     * A table function or a catalog listing: {@code tables}, {@code table_columns} (args: the table),
     * {@code show_tables}, {@code show_columns} (args: the table), {@code long_sequence} (args: the count, as text),
     * {@code one_row} (a single row with no column, for a SELECT without FROM).
     */
    record Source(String function, List<String> args, List<Field> fields) implements Plan {
    }

    /**
     * The rows of {@code files} one after the other, read by {@code function}, {@code read_parquet} or
     * {@code read_csv}. {@code fields} are every column cdb can read; the executor
     * decodes those the plan above reads. The rows are in
     * ascending order of the field {@code timestamp}, -1 when no such order is known. {@code terms} only let the reader
     * leave out a part of a file no row of which can match: the {@link Filter} above still decides each row.
     */
    record FileScan(
            String function,
            List<ExternalFile> files,
            int timestamp,
            List<ScanTerm> terms,
            List<Field> fields
    ) implements Plan {
    }

    /**
     * A read of materialised view {@code view}: {@code stored} scans the rows it keeps, and {@code query}, its own
     * query, computes those of the time ranges its {@code inputs}' changes touched. Both give the same fields;
     * {@code timestamp} is the designated timestamp's index in them.
     */
    record ViewScan(String view, Scan stored, Plan query, int timestamp, List<ViewInput> inputs) implements Plan {
        @Override
        public List<Field> fields() {
            return stored.fields();
        }
    }

    record Filter(Plan child, Bound predicate) implements Plan {
        @Override
        public List<Field> fields() {
            return child.fields();
        }
    }

    record Project(Plan child, List<Bound> exprs, List<Field> fields) implements Plan {
    }

    /**
     * Output: the keys, then the aggregates; one row with only aggregates when there are no keys, even with no input.
     */
    record Aggregate(Plan child, List<Bound> keys, List<Bound.Agg> aggs, List<Field> fields) implements Plan {
    }

    /**
     * {@code SAMPLE BY}: buckets of {@code count} {@code unit}s (calendar months and years for units {@code M} and
     * {@code y}) of column {@code timestampColumn}, aligned to calendar (UTC); output the bucket's start, the keys,
     * then the aggregates; {@code fill} as written, empty for none. A positive {@code latestBuckets} allows the
     * executor to read only enough input for that many newest buckets when it can keep their results and every SQL
     * expression and aggregate error. An older partition may stay unread, so an I/O error there may not surface.
     */
    record SampleBy(
            Plan child,
            int timestampColumn,
            long count,
            String unit,
            List<Bound> keys,
            List<Bound.Agg> aggs,
            List<String> fill,
            List<Field> fields,
            long latestBuckets
    ) implements Plan {

        public SampleBy(
                final Plan child,
                final int timestampColumn,
                final long count,
                final String unit,
                final List<Bound> keys,
                final List<Bound.Agg> aggs,
                final List<String> fill,
                final List<Field> fields
        ) {
            this(child, timestampColumn, count, unit, keys, aggs, fill, fields, 0);
        }

        /** The same sampling over a rewritten input, retaining the caller's bucket limit. */
        public SampleBy withChild(final Plan input) {
            return input == child ? this : new SampleBy(input, timestampColumn, count, unit, keys, aggs, fill,
                    fields, latestBuckets);
        }
    }

    /**
     * For each distinct value of the partition columns, the row with the largest {@code timestampColumn}. {@code
     * newestFirst}: the child yields rows in descending timestamp order (a {@link Scan} with {@code newestFirst}, maybe
     * under a {@link Filter}), so the first row of each key is its latest.
     */
    record LatestOn(Plan child, int timestampColumn, int[] partitionColumns, boolean newestFirst) implements Plan {
        @Override
        public List<Field> fields() {
            return child.fields();
        }
    }

    record Distinct(Plan child) implements Plan {
        @Override
        public List<Field> fields() {
            return child.fields();
        }
    }

    /** Rows ordered by {@code keys}, stable; {@code limit} at least 0: only the first {@code limit} rows are needed. */
    record Sort(Plan child, List<SortKey> keys, long limit) implements Plan {
        @Override
        public List<Field> fields() {
            return child.fields();
        }
    }

    /** Rows {@code [lo, hi)} of the input. Negative bounds count from the end. */
    record Limit(Plan child, long lo, long hi) implements Plan {
        @Override
        public List<Field> fields() {
            return child.fields();
        }
    }

    /** {@code op}: {@code union}, {@code union all}, {@code except}, {@code intersect}; fields are the left's. */
    record SetOp(String op, Plan left, Plan right) implements Plan {
        @Override
        public List<Field> fields() {
            return left.fields();
        }
    }

    /**
     * {@code kind}: {@code inner}, {@code left}, {@code cross}; {@code on} null for cross. {@code rightTimestamp} is
     * the right's designated timestamp, by which its rows ascend, counted from its first column; -1 when it has none.
     */
    record Join(Plan left, Plan right, String kind, Bound on, int rightTimestamp, List<Field> fields) implements Plan {
    }

    /** Column indices local to each side of an ASOF join. */
    record AsOfKey(int left, int right) {
    }

    /** An ascending timestamp merge, preserving the left side with at most one right match per row. */
    record AsOfJoin(
            Plan left,
            Plan right,
            int leftTimestamp,
            int rightTimestamp,
            List<AsOfKey> keys,
            long toleranceMicros,
            List<Field> fields
    ) implements Plan {
    }

    /**
     * {@code json_each}: the child's rows, each once per child of its JSON value {@code array}; output the child's
     * columns, then {@code pos}, {@code key} and {@code value}. {@code outer} keeps a row without any, those NULL.
     */
    record JsonEach(Plan child, Bound array, boolean outer, List<Field> fields) implements Plan {
    }

    /**
     * A query of a WITH, called {@code name}, that the statement reads more than once: every use is this one instance,
     * so the executor finds them by identity, runs {@code child} for the first and keeps its rows for the others.
     */
    record Shared(String name, Plan child) implements Plan {
        @Override
        public List<Field> fields() {
            return child.fields();
        }
    }

    /** The input's columns, then one per window call. */
    record Window(Plan child, List<Bound.WindowCall> calls, List<Field> fields) implements Plan {
    }

    /**
     * {@code EXPLAIN}: one VARCHAR row per line of {@code plan}'s text, the executor's choices included; {@code fields}
     * is the one column {@code QUERY PLAN}.
     */
    record Explain(Plan plan, List<Field> fields) implements Plan {
    }

    /** A statement that changes the store and returns no rows: DDL and DML. */
    sealed interface Change extends Plan {
        @Override
        default List<Field> fields() {
            return List.of();
        }
    }

    /** DDL: no output rows. */
    record CreateTable(TableDef def, boolean ifNotExists) implements Change {
    }

    /** {@code CREATE MATERIALIZED VIEW}: {@code def} holds the view, {@code query} is its query planned. */
    record CreateView(TableDef def, boolean ifNotExists, Plan query) implements Change {
    }

    /** {@code DROP MATERIALIZED VIEW}, its fields as {@link DropTable}'s. */
    record DropView(String view, boolean ifExists, int pos) implements Change {
    }

    /** {@code ALTER MATERIALIZED VIEW SET REFRESH}. */
    record SetRefresh(String view, RefreshPolicy refresh) implements Change {
    }

    /**
     * {@code REFRESH MATERIALIZED VIEW}: computes and stores the output of {@code range}, or, when it is null, of what
     * the inputs' changes touched; {@code full} computes all of it.
     */
    record RefreshView(String view, TimeSpans range, boolean full) implements Change {
    }

    /** {@code UPDATE}: {@code values[i]} for column {@code columns[i]} where {@code where} holds (null: every row). */
    record Update(String table, int[] columns, List<Bound> values, Bound where) implements Change {
    }

    /**
     * {@code INSERT}: every row of each source, in order, its field {@code i} written to column {@code columns[i]};
     * each field already has its column's type. A VALUES list is one source per row, over {@code one_row}.
     * {@code replaced} not null is {@code REPLACE WHERE}: the table's rows in those ranges leave in the same commit,
     * and every row inserted lies in them.
     */
    record Insert(String table, int[] columns, TimeRanges replaced, List<Plan> sources) implements Change {
    }

    /**
     * The ranges of a designated timestamp from {@code from[k]} to {@code to[k]}, both in them, in its column's unit
     * (nanoseconds when {@code nanos}): in time order, apart from each other, none empty. {@link Long#MIN_VALUE} is
     * the open start; the open end is {@link Long#MAX_VALUE}, an instant a table can hold.
     */
    record TimeRanges(long[] from, long[] to, boolean nanos) {

        /**
         * The most ranges a scan gets. Chosen, not measured: every partition a range meets costs two binary searches on
         * its timestamps and a frame of its own, so a long list of instants would cut a scan into frames of a few rows.
         */
        public static final int MOST = 64;

        /** Whether {@code timestamp}, not NULL, lies in one of the ranges. */
        public boolean holds(final long timestamp) {
            final int found = Arrays.binarySearch(from, timestamp);
            final int at = found >= 0 ? found : -found - 2;
            return at >= 0 && timestamp <= to[at];
        }
    }

    /** {@code ALTER TABLE ADD COLUMN}: the columns the table lacks, added last in order. */
    record AddColumns(String table, List<ColumnDef> columns) implements Change {
    }

    /** {@code ALTER TABLE SET TTL}: {@code ttlMicrosOrMonths} as {@link TableDef#ttlMicrosOrMonths} holds it. */
    record SetTtl(String table, long ttlMicrosOrMonths) implements Change {
    }

    /** {@code ALTER TABLE SET COMPRESSION}: {@code on} as {@link TableDef#compressed} holds it. */
    record SetCompression(String table, boolean on) implements Change {
    }

    /**
     * Applies against the planned {@code column} definition. A null schema drops it, a pending schema checks new
     * writes, and VALIDATE reuses the current schema with the pending flag cleared so the commit checks history.
     */
    record SetJsonSchema(String table, ColumnDef column, JsonSchema schema, boolean pending) implements Change {
    }

    /** {@code DROP TABLE}: {@code ifExists} makes an absent table no error; {@code pos} locates the SQL statement. */
    record DropTable(String table, boolean ifExists, int pos) implements Change {

        /** A DROP constructed directly has no SQL position. */
        public DropTable(final String table, final boolean ifExists) {
            this(table, ifExists, -1);
        }
    }

    /** {@code TRUNCATE TABLE}: every row dropped in one transaction; the definition stays. */
    record Truncate(String table) implements Change {
    }

    /**
     * Changes a table's partitions in one transaction. An attached drop can cover ranges; membership changes and
     * detached drops take exact partition starts in {@code fromMicros}.
     */
    record DropPartitions(String table, long[] fromMicros, long[] toMicros, PartitionAction action) implements Change {

        public DropPartitions(final String table, final long[] fromMicros, final long[] toMicros) {
            this(table, fromMicros, toMicros, PartitionAction.DROP);
        }
    }

    /** {@code DELETE}: the rows where {@code where} holds (null: every row), removed in one transaction. */
    record Delete(String table, Bound where) implements Change {
    }

    /** {@code ALTER TABLE DROP COLUMN}: {@code column} as the table names it, removed in one transaction. */
    record DropColumn(String table, String column) implements Change {
    }

    /** {@code ALTER TABLE RENAME COLUMN}: {@code from} as the table names it becomes {@code to}, in one transaction. */
    record RenameColumn(String table, String from, String to) implements Change {
    }

    /** {@code BACKUP TO}: every table's committed state copied into {@code folder}, which must not exist. */
    record Backup(String folder) implements Change {
    }
}
