package dev.marregui.cdb.internal.store.schema;

import java.util.ArrayList;
import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;

/**
 * A table's definition: its columns in order, the index of its designated TIMESTAMP or TIMESTAMP_NS, its partitioning,
 * the upsert keys of its dedup (empty when it has none; the designated timestamp is always one of them when present)
 * and its retention ({@code ttlMicrosOrMonths}: 0 for none, a positive span in microseconds, or a negative count of
 * calendar months). An attached partition expires when its end falls before the TTL cutoff. A newest timestamp
 * in the future makes the cutoff count back from the current time. A {@code columnUnitTimestamp} is in the designated
 * column's unit: microseconds, or nanoseconds for a TIMESTAMP_NS column. {@code compressed} has the store compress
 * each partition by itself once newer ones follow it; it says nothing of the partitions there are. {@code view} is
 * what makes the table a materialised view, null for any other table.
 */
public record TableDef(
        String name,
        List<ColumnDef> columns,
        int timestampIndex,
        PartitionBy partitionBy,
        List<String> dedupKeys,
        long ttlMicrosOrMonths,
        boolean compressed,
        ViewDef view
) {

    /** The most columns a table has: 1,024. Not measured; set so a client cannot grow one row without end. */
    public static final int MAX_COLUMNS = 1_024;

    /** The inherited SQL compatibility limit for table and column names, in characters. */
    public static final int MAX_NAME_LENGTH = 127;

    /** A copy of the lists; a negative {@code timestampIndex} only for a table without a designated timestamp. */
    public TableDef {
        columns = List.copyOf(columns);
        dedupKeys = List.copyOf(dedupKeys);
    }

    /** A table whose partitions the store does not compress by itself. */
    public TableDef(final String name, final List<ColumnDef> columns, final int timestampIndex,
            final PartitionBy partitionBy, final List<String> dedupKeys, final long ttlMicrosOrMonths) {
        this(name, columns, timestampIndex, partitionBy, dedupKeys, ttlMicrosOrMonths, false);
    }

    /** A table that is no materialised view. */
    public TableDef(final String name, final List<ColumnDef> columns, final int timestampIndex,
            final PartitionBy partitionBy, final List<String> dedupKeys, final long ttlMicrosOrMonths,
            final boolean compressed) {
        this(name, columns, timestampIndex, partitionBy, dedupKeys, ttlMicrosOrMonths, compressed, null);
    }

    /** The index of the column named {@code column}, matched without regard to case. Returns -1 if absent. */
    public int columnIndex(final String column) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equalsIgnoreCase(column)) {
                return i;
            }
        }
        return -1;
    }

    /** The first generated column that reads column {@code c}; null when none does. */
    public ColumnDef generatedFrom(final int c) {
        final String source = columns.get(c).name();
        for (final ColumnDef column : columns) {
            if (column.generated() != null && column.generated().source().equalsIgnoreCase(source)) {
                return column;
            }
        }
        return null;
    }

    public boolean hasNanosecondTimestamp() {
        return timestampIndex >= 0 && columns.get(timestampIndex).type() == CdbType.TIMESTAMP_NS;
    }

    /** Converts a designated timestamp to the microseconds that partition and retention arithmetic use. */
    public long timestampMicros(final long columnUnitTimestamp) {
        return hasNanosecondTimestamp() ? Timestamps.microsFloor(columnUnitTimestamp) : columnUnitTimestamp;
    }

    /** The same table with {@code column} added last. */
    public TableDef withColumn(final ColumnDef column) {
        final List<ColumnDef> more = new ArrayList<>(columns);
        more.add(column);
        return new TableDef(name, more, timestampIndex, partitionBy, dedupKeys, ttlMicrosOrMonths, compressed, view);
    }

    /**
     * The same table without column {@code c}, not the designated timestamp nor a dedup key: the designated
     * timestamp's index moves down when it came after {@code c}.
     */
    public TableDef withoutColumn(final int c) {
        final List<ColumnDef> fewer = new ArrayList<>(columns);
        fewer.remove(c);
        return new TableDef(name, fewer, timestampIndex > c ? timestampIndex - 1 : timestampIndex, partitionBy,
                dedupKeys, ttlMicrosOrMonths, compressed, view);
    }

    /**
     * The same table with column {@code c} named {@code to}; a dedup key of its name is renamed with it, and the
     * generated columns that read it read it by its new name.
     */
    public TableDef withColumnRenamed(final int c, final String to) {
        final ColumnDef old = columns.get(c);
        final List<ColumnDef> renamed = new ArrayList<>(columns);
        renamed.set(c, old.withName(to));
        for (int i = 0; i < renamed.size(); i++) {
            final Generated generated = renamed.get(i).generated();
            if (generated != null && generated.source().equalsIgnoreCase(old.name())) {
                renamed.set(i, renamed.get(i).withGenerated(new Generated(to, generated.path(), generated.asText())));
            }
        }
        final List<String> keys = new ArrayList<>(dedupKeys.size());
        for (final String key : dedupKeys) {
            keys.add(key.equalsIgnoreCase(old.name()) ? to : key);
        }
        return new TableDef(name, renamed, timestampIndex, partitionBy, keys, ttlMicrosOrMonths, compressed, view);
    }

    public TableDef withColumnSchema(final int c, final ColumnDef column) {
        final List<ColumnDef> changed = new ArrayList<>(columns);
        changed.set(c, column);
        return new TableDef(name, changed, timestampIndex, partitionBy, dedupKeys, ttlMicrosOrMonths, compressed,
                view);
    }

    /** The same table, its partitions compressed by the store itself or not. */
    public TableDef withCompressed(final boolean compressed) {
        return new TableDef(name, columns, timestampIndex, partitionBy, dedupKeys, ttlMicrosOrMonths, compressed,
                view);
    }

    /** The same table with its TTL set to {@code ttlMicrosOrMonths}, as {@link #ttlMicrosOrMonths} holds it. */
    public TableDef withTtlMicrosOrMonths(final long ttlMicrosOrMonths) {
        return new TableDef(name, columns, timestampIndex, partitionBy, dedupKeys, ttlMicrosOrMonths, compressed,
                view);
    }

    /** The same table as the materialised view {@code view}, or as no view when it is null. */
    public TableDef withView(final ViewDef view) {
        return new TableDef(name, columns, timestampIndex, partitionBy, dedupKeys, ttlMicrosOrMonths, compressed,
                view);
    }
}
