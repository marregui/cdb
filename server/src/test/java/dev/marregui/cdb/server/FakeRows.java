package dev.marregui.cdb.server;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Results;
import dev.marregui.cdb.internal.entry.Answer;
import dev.marregui.cdb.internal.entry.RowPage;
import dev.marregui.cdb.internal.entry.StatementKind;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/// An answer built by hand in the engine's own vectors: a cell is a `Long` (LONG, TIMESTAMP), a `Double`, a `Boolean`,
/// a `String`, a `UUID`, a `double[]`, a `long[]`, a `byte[]` or null for NULL. All rows are one page, however many.
public final class FakeRows {

    private FakeRows() {
    }

    /// A DDL statement's answer.
    public static Answer ddl() {
        return new Answer(Results.updated(0L), StatementKind.CREATE_TABLE);
    }

    /// A page of a query's rows: `columns` alternates a name and its type, each row lists one cell per column. The
    /// symbols are held as their texts, not as keys.
    public static RowPage page(final int timestampIndex, final List<Object> columns, final List<List<Object>> rows) {
        final List<Field> fields = new ArrayList<>();
        final Vector[] vectors = new Vector[columns.size() / 2];
        for (int c = 0; c < vectors.length; c++) {
            final CdbType type = (CdbType) columns.get(2 * c + 1);
            fields.add(new Field((String) columns.get(2 * c), type));
            vectors[c] = Vector.of(type, rows.size());
            for (int row = 0; row < rows.size(); row++) {
                set(vectors[c], row, rows.get(row).get(c));
            }
        }
        return new RowPage(fields, new Page(vectors, rows.size()), timestampIndex);
    }

    /// The answer of a query with the rows of `page`.
    public static Answer query(final int timestampIndex, final List<Object> columns, final List<List<Object>> rows) {
        final CdbResult result = Results.of(page(timestampIndex, columns, rows));
        return new Answer(result, StatementKind.READ);
    }

    /// A statement that changed `count` rows.
    public static Answer updated(final long count) {
        return new Answer(Results.updated(count), StatementKind.CHANGE);
    }

    private static void set(final Vector values, final int row, final Object cell) {
        switch (values.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> values.setLong(row, cell == null ? Vector.NULL_LONG : (Long) cell);
            case DOUBLE -> values.setDouble(row, cell == null ? Double.NaN : (Double) cell);
            case BOOLEAN -> {
                if (cell == null) {
                    values.setNull(row);
                } else {
                    values.setBoolean(row, (Boolean) cell);
                }
            }
            case SYMBOL, VARCHAR, JSON -> values.setText(row, (String) cell);
            case UUID -> {
                if (cell == null) {
                    values.setNull(row);
                } else {
                    final UUID uuid = (UUID) cell;
                    values.setUuid(row, uuid.getMostSignificantBits(), uuid.getLeastSignificantBits());
                }
            }
            case DOUBLE_ARRAY -> values.setDoubleArray(row, (double[]) cell);
            case LONG_ARRAY -> values.setLongArray(row, (long[]) cell);
            case BINARY -> values.setBinary(row, (byte[]) cell);
        }
    }
}
