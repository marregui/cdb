package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * UPDATE: changes the assigned columns where the filter holds, computing them for no other row, in one transaction.
 * On a partitioned table only the partitions where a row matches change, and in them only the assigned columns: the
 * others keep their files, shared with the version before. A generated column that reads an assigned one is computed
 * again as its row is written, and changes with it. A table without partitions is rewritten whole. The planner
 * refuses an assignment to a dedup key, which could make two rows one. The column indexes of the update and of its
 * expressions are the table's. A value of LONG or TIMESTAMP is assigned to a DOUBLE column as a number and the
 * other way round truncated, NULL staying NULL. The designated timestamp cannot be assigned. An update that matches no
 * row commits nothing.
 */
final class UpdateRunner {

    /**
     * How long an UPDATE, INSERT or ALTER waits for another writer of its table to close before it fails. Not
     * measured: long enough for an append batch to commit, short enough that a stuck writer surfaces as an error.
     */
    static final long WAIT_MILLIS = 30_000;

    private UpdateRunner() {
    }

    /** A rewrite or definition change checkpoints inside commit. Read its ticket before answering. */
    static void commitCheckpoint(final TableWriter writer) {
        writer.commit();
        try {
            if (!writer.ticket().await(0L)) {
                throw new CommitInDoubtException("cannot confirm checkpoint [table=" + writer.def().name() + ']', null);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CommitInDoubtException("cannot confirm checkpoint, wait interrupted [table="
                    + writer.def().name() + ']', e);
        }
    }

    /**
     * Rewrites every row of {@code reader}'s snapshot, so that {@code writer} computes the generated columns added to
     * it, and commits; a partitioned table's other columns keep their files. False, with nothing written, when there
     * are no rows. Closes {@code reader}.
     */
    static boolean fillGenerated(final TableReader reader, final TableWriter writer) {
        final TableDef before = reader.def();
        final TableDef after = writer.def();
        final int known = before.columns().size();
        final boolean partitioned = isPartitioned(before);
        final boolean[] reads = new boolean[known];
        Arrays.fill(reads, !partitioned);
        final int[] added = IntStream.range(known, after.columns().size())
                .filter(c -> after.columns().get(c).generated() != null).toArray();
        for (final int c : added) {
            final int source = after.columnIndex(after.columns().get(c).generated().source());
            if (source < known) {
                reads[source] = true;
            }
        }
        if (reader.rowCount() == 0) {
            reader.close();
            return false;
        }
        rewritePartitions("ALTER TABLE", before.name(), null, reader, writer, 0L,
                (fields, timestamp) -> (page, _) -> {
                    for (int r = 0; r < page.size; r++) {
                        append(writer, fields, timestamp, page, r, null, 0, reads);
                    }
                }, partitioned ? added : null, reads);
        return true;
    }

    /** The number of rows changed. */
    static long run(final Plan.Update update, final Store store, final long nowMicros) {
        // the writer first: no commit can land between the snapshot read and the rewrite
        try (final TableWriter writer = store.writer(update.table(), WAIT_MILLIS)) {
            return rewrite(update, store.freshReader(update.table()), writer, nowMicros);
        }
    }

    /** Runs {@code update} on {@code reader}'s snapshot through {@code writer}; closes {@code reader}. */
    static long rewrite(
            final Plan.Update update,
            final TableReader reader,
            final TableWriter writer,
            final long nowMicros
    ) {
        final TableDef def = reader.def();
        final int[] columns = update.columns();
        // a table without partitions is rewritten whole, every column copied; the planner refuses a dedup key, which
        // could make two rows one
        final int[] inPlace = isPartitioned(def) ? withGenerated(def, columns) : null;
        // in place, the rows carry their timestamp, the assigned columns and what the values read; else every column
        final boolean[] copied = new boolean[def.columns().size()];
        if (inPlace == null) {
            Arrays.fill(copied, true);
        } else {
            for (final int c : columns) {
                if (c >= 0 && c < copied.length) {
                    copied[c] = true;
                }
            }
        }
        final boolean[] reads = copied.clone();
        for (final Bound value : update.values()) {
            ColumnUse.mark(value, reads);
        }
        final PageEdits edits = (fields, timestamp) -> {
            final VectorFn[] assigned = assignments(update, fields, timestamp, nowMicros);
            final Vector[] values = new Vector[fields.size()];
            final RowsPacker packer = new RowsPacker(fields);
            return (page, hit) -> {
                // a value is computed for the rows the condition hit only: it may fail on the others
                final Page changed = hits(packer, page, hit);
                for (int c = 0; changed != null && c < values.length; c++) {
                    values[c] = assigned[c] == null ? null : assigned[c].eval(changed);
                }
                int next = 0;
                for (int r = 0; r < page.size; r++) {
                    append(writer, fields, timestamp, page, r, hit[r] ? values : null, hit[r] ? next++ : 0, copied);
                }
                if (changed != null && changed != page) {
                    packer.giveBack(changed);
                }
            };
        };
        return rewritePartitions("UPDATE", update.table(), update.where(), reader, writer, nowMicros, edits, inPlace,
                reads);
    }

    /**
     * The partitions of {@code reader}'s snapshot where {@code where} holds for a row (every partition when it is null)
     * rewritten through {@code edits}, then one commit, or a rollback when no row was hit; closes {@code reader}.
     * {@code inPlace} null: each such partition is dropped and its rows appended again as the edit makes them. Else
     * the edit appends each such partition's every row, in order, and only columns {@code inPlace} are replaced. The
     * pages read hold the columns {@code reads} marks, and those {@code where} reads. A table without partitions is
     * rewritten whole. Returns the rows hit; {@code statement} names the statement in its errors.
     */
    static long rewritePartitions(
            final String statement,
            final String table,
            final Bound where,
            final TableReader reader,
            final TableWriter writer,
            final long nowMicros,
            final PageEdits edits,
            final int[] inPlace,
            final boolean[] reads
    ) {
        final TableDef def = reader.def();
        if (!isPartitioned(def)) {
            return rewrite(statement, table, where, reader, writer, nowMicros, edits);
        }
        try (reader) {
            final Plan.Scan all = scanOf(table, def);
            final int timestamp = def.timestampIndex();
            final boolean[] probed = new boolean[def.columns().size()];
            final boolean[] read = reads.clone();
            read[timestamp] = true;
            if (where != null) {
                ColumnUse.mark(where, probed);
                ColumnUse.mark(where, read);
            }
            final VectorFn condition = where == null ? null : Functions.compile(where, nowMicros);
            final PageEdit edit = edits.of(all.fields(), timestamp);
            final boolean[] hit = new boolean[Page.CAPACITY];
            final List<PartitionReader> partitions = reader.partitions();
            // a generator in the condition keeps state across rows: evaluated once a row, it skips no partition
            final boolean probe = condition != null && Functions.rowLocal(where);
            long hits = 0;
            int end;
            for (int i = 0; i < partitions.size(); i = end) {
                final PartitionReader p = partitions.get(i);
                // a drop takes every part of the partition, so their rows are appended again together
                end = inPlace == null ? PartitionReader.partsEnd(partitions, i) : i + 1;
                boolean matched = !probe;
                for (int part = i; !matched && part < end; part++) {
                    matched = matches(all, reader, probed, whole(partitions, part), condition, hit, statement, table);
                }
                if (!matched) {
                    continue;
                }
                if (inPlace == null) {
                    writer.dropPartition(p.lowerBound());
                }
                for (int part = i; part < end; part++) {
                    try (final Cursor scan = new ScanCursor(all, reader, read, whole(partitions, part))) {
                        Page page;
                        while ((page = scan.next()) != null) {
                            hits += mark(condition, page, hit, statement, table);
                            edit.apply(page, hit);
                        }
                    }
                }
                if (inPlace != null) {
                    writer.replaceColumns(p.lowerBound(), inPlace);
                }
            }
            if (hits == 0) {
                writer.rollback();
            } else {
                commitCheckpoint(writer);
            }
            return hits;
        }
    }

    private static Frames.Frame whole(final List<PartitionReader> partitions, final int i) {
        return new Frames.Frame(i, 0L, partitions.get(i).rowCount());
    }

    // true when condition holds for a row of frame, reading only the columns it reads
    private static boolean matches(
            final Plan.Scan all,
            final TableReader reader,
            final boolean[] probed,
            final Frames.Frame frame,
            final VectorFn condition,
            final boolean[] hit,
            final String statement,
            final String table
    ) {
        try (final Cursor scan = new ScanCursor(all, reader, probed, frame)) {
            Page page;
            while ((page = scan.next()) != null) {
                if (mark(condition, page, hit, statement, table) > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    // hit[r] for each row of page where condition is TRUE, every row when it is null; returns the rows hit
    private static long mark(
            final VectorFn condition,
            final Page page,
            final boolean[] hit,
            final String statement,
            final String table
    ) {
        final int size = page.size;
        if (condition == null) {
            Arrays.fill(hit, 0, size, true);
            return size;
        }
        final Vector mask = condition.eval(page);
        if (mask.type != CdbType.BOOLEAN) {
            throw new CdbException("cannot " + statement + " where a condition is not BOOLEAN [table=" + table
                    + ", type=" + mask.type + "]", -1);
        }
        long hits = 0;
        for (int r = 0; r < size; r++) {
            hit[r] = mask.getBoolean(r);
            hits += hit[r] ? 1 : 0;
        }
        return hits;
    }

    /**
     * Truncates {@code writer} and re-appends {@code reader}'s snapshot through the page edit {@code edits} makes,
     * {@code hit} marking the rows where {@code where} is TRUE (every row when it is null); then commits, or rolls back
     * when no row was hit. Closes {@code reader}. Returns the rows hit. {@code statement} names the statement in its
     * errors.
     */
    static long rewrite(
            final String statement,
            final String table,
            final Bound where,
            final TableReader reader,
            final TableWriter writer,
            final long nowMicros,
            final PageEdits edits
    ) {
        final Plan.Scan all;
        try {
            all = scanOf(table, reader.def());
        } catch (final RuntimeException | Error e) {
            try {
                reader.close();
            } catch (final RuntimeException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        try (final Cursor scan = new ScanCursor(all, reader)) {
            final PageEdit edit = edits.of(all.fields(), reader.def().timestampIndex());
            final VectorFn condition = where == null ? null : Functions.compile(where, nowMicros);
            final boolean[] hit = new boolean[Page.CAPACITY];
            writer.truncate();
            long hits = 0;
            Page page;
            while ((page = scan.next()) != null) {
                hits += mark(condition, page, hit, statement, table);
                edit.apply(page, hit);
            }
            if (hits == 0) {
                writer.rollback();
            } else {
                commitCheckpoint(writer);
            }
            return hits;
        }
    }

    /**
     * Appends row {@code r} of {@code page}, each column from value {@code valueRow} of {@code values} where that holds
     * a vector, else as it is; {@code values} null keeps the whole row. The writer computes the generated columns.
     */
    static void append(
            final TableWriter writer,
            final List<Field> fields,
            final int timestamp,
            final Page page,
            final int r,
            final Vector[] values,
            final int valueRow
    ) {
        append(writer, fields, timestamp, page, r, values, valueRow, null);
    }

    // append, the columns copied limited to those copied marks (null: all)
    private static void append(
            final TableWriter writer,
            final List<Field> fields,
            final int timestamp,
            final Page page,
            final int r,
            final Vector[] values,
            final int valueRow,
            final boolean[] copied
    ) {
        final List<ColumnDef> columns = writer.def().columns();
        writer.newRow(timestamp < 0 ? Vector.NULL_LONG : page.columns[timestamp].getLong(r));
        for (int c = 0; c < fields.size(); c++) {
            if (c != timestamp && (copied == null || copied[c]) && columns.get(c).generated() == null) {
                final CdbType type = fields.get(c).type();
                if (values != null && values[c] != null) {
                    put(writer, c, type, values[c], valueRow);
                } else {
                    copy(writer, c, type, page.columns[c], r);
                }
            }
        }
        writer.endRow();
    }

    /** The rows of {@code page} that {@code hit} marks, {@code page} itself when it marks all, null when none. */
    private static Page hits(final RowsPacker packer, final Page page, final boolean[] hit) {
        int count = 0;
        for (int r = 0; r < page.size; r++) {
            count += hit[r] ? 1 : 0;
        }
        if (count == page.size) {
            return page;
        }
        for (int r = 0; r < page.size; r++) {
            final int from = r;
            while (r < page.size && hit[r]) {
                r++;
            }
            if (r > from) {
                packer.appendAll(page, from, r - from);
            }
        }
        return packer.flush();
    }

    /** Every column and row of the table {@code def} defines. */
    static Plan.Scan scanOf(final String table, final TableDef def) {
        final List<ColumnDef> columns = def.columns();
        final int[] indexes = new int[columns.size()];
        final List<Field> fields = new ArrayList<>(columns.size());
        for (int c = 0; c < indexes.length; c++) {
            indexes[c] = c;
            fields.add(new Field(columns.get(c).name(), columns.get(c).type()));
        }
        return new Plan.Scan(table, indexes, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false, fields,
                def.hasNanosecondTimestamp());
    }

    /** One compiled value per column of the table, null for a column the update leaves as it is. */
    private static VectorFn[] assignments(
            final Plan.Update update,
            final List<Field> fields,
            final int timestamp,
            final long nowMicros
    ) {
        final int[] columns = update.columns();
        final List<Bound> values = update.values();
        if (columns.length != values.size()) {
            throw new CdbException("cannot UPDATE with a value count unlike the column count [table=" + update.table()
                    + ", columns=" + columns.length + ", values=" + values.size() + "]", -1);
        }
        final VectorFn[] assigned = new VectorFn[fields.size()];
        for (int i = 0; i < columns.length; i++) {
            final int c = columns[i];
            if (c < 0 || c >= fields.size()) {
                throw new CdbException("cannot UPDATE a column the table lacks [table=" + update.table() + ", column="
                        + c + "]", -1);
            }
            final Field field = fields.get(c);
            if (c == timestamp) {
                throw new CdbException("cannot UPDATE the designated timestamp [table=" + update.table() + ", column="
                        + field.name() + "]", -1);
            }
            if (assigned[c] != null) {
                throw new CdbException("cannot UPDATE a column twice [table=" + update.table() + ", column="
                        + field.name() + "]", -1);
            }
            final CdbType type = values.get(i).type();
            if (!Rows.sameStorage(type, field.type()) && !(numeric(type) && numeric(field.type()))
                    && !(type.isText() && field.type() == CdbType.UUID)) {
                throw new CdbException("cannot UPDATE a column with a value of another type [table=" + update.table()
                        + ", column=" + field.name() + ", type=" + field.type() + ", value=" + type + "]", -1);
            }
            assigned[c] = Functions.compile(values.get(i), nowMicros);
        }
        return assigned;
    }

    static boolean isPartitioned(final TableDef def) {
        return def.timestampIndex() >= 0 && def.partitionBy() != null && def.partitionBy() != PartitionBy.NONE;
    }

    // columns, then the generated columns that read one of them
    private static int[] withGenerated(final TableDef def, final int[] columns) {
        final IntStream generated = IntStream.range(0, def.columns().size()).filter(g -> {
            final Generated by = def.columns().get(g).generated();
            return by != null && Arrays.stream(columns).anyMatch(c -> c == def.columnIndex(by.source()));
        });
        return IntStream.concat(Arrays.stream(columns), generated).toArray();
    }

    private static boolean numeric(final CdbType type) {
        return type == CdbType.LONG || type.isTimestamp() || type == CdbType.DOUBLE;
    }

    /** Copies an unchanged row value. JSON already in the snapshot may predate a schema pending for new writes. */
    static void copy(final TableWriter writer, final int column, final CdbType type, final Vector v, final int row) {
        if (type == CdbType.JSON) {
            if (!v.isNull(row)) {
                writer.copyJson(column, v.textAt(row));
            }
        } else {
            put(writer, column, type, v, row);
        }
    }

    /**
     * Writes value {@code row} of {@code v} to {@code column}; NULL is left unset, which reads as NULL. A text for a
     * UUID column is read by the writer, which names the column when it refuses it.
     */
    static void put(
            final TableWriter writer,
            final int column,
            final CdbType type,
            final Vector v,
            final int row
    ) {
        if (v.isNull(row)) {
            return;
        }
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS ->
                    writer.putLong(column, v.type == CdbType.DOUBLE ? (long) v.getDouble(row)
                    : v.getLong(row));
            case DOUBLE -> writer.putDouble(column, v.type == CdbType.DOUBLE ? v.getDouble(row)
                    : (double) v.getLong(row));
            case BOOLEAN -> writer.putBoolean(column, v.getBoolean(row));
            case DOUBLE_ARRAY -> writer.putDoubleArray(column, v.doubleArrayAt(row));
            case LONG_ARRAY -> writer.putLongArray(column, v.longArrayAt(row));
            case BINARY -> writer.putBinary(column, v.arrayBytes(row));
            case SYMBOL, VARCHAR, JSON -> writer.putText(column, v.textAt(row));
            case UUID -> {
                if (v.type == CdbType.UUID) {
                    writer.putUuid(column, v.uuidHigh(row), v.uuidLow(row));
                } else {
                    writer.putText(column, v.textAt(row));
                }
            }
        }
    }

    /** Makes a rewrite's page edit once the table's fields and designated timestamp index are known. */
    @FunctionalInterface
    interface PageEdits {
        PageEdit of(List<Field> fields, int timestamp);
    }

    /** Appends the rows of {@code page} the statement keeps, {@code hit[r]} true for each row its condition hit. */
    @FunctionalInterface
    interface PageEdit {
        void apply(Page page, boolean[] hit);
    }
}
