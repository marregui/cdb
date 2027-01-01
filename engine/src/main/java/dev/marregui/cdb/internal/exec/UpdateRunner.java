package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.TableDef;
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

    private UpdateRunner() {
    }

    /** The number of rows changed. */
    static long run(final Plan.Update update, final Store store, final long nowMicros) {
        // the writer first: no commit can land between the snapshot read and the rewrite
        try (final TableWriter writer = store.writer(update.table(), TableChange.WAIT_MILLIS)) {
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
        final int[] inPlace = TableChange.isPartitioned(def) ? withGenerated(def, columns) : null;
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
        final TableChange.PageEdits edits = (fields, timestamp) -> {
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
                    TableChange.append(writer, fields, timestamp, page, r, hit[r] ? values : null,
                            hit[r] ? next++ : 0, copied);
                }
                if (changed != null && changed != page) {
                    packer.giveBack(changed);
                }
            };
        };
        return TableChange.rewritePartitions("UPDATE", update.table(), update.where(), reader, writer, nowMicros, edits,
                inPlace, reads);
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
}
