package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;

/// Test helper: a cdb under a temporary directory and the reference engine, DuckDB in memory, holding the same tables.
/// Answers how a statement's two answers differ, and shrinks the tables behind a difference.
final class SqlEngines implements AutoCloseable {

    // a commit is answered before its log is forced: the test data need not survive a power cut
    private static final long LOG_FORCE_MILLIS = 1_000L;
    // enough to reach a handful of rows from a few hundred, and bounded where each load costs milliseconds
    private static final int REDUCTIONS = 400;
    private static final int SHOWN_ROWS = 40;
    // an hourly table of 40 rows is up to 40 partitions of 14 files, each forced to disk: 23 s at 40 ms a file
    private static final long APPLY_SECONDS = 120L;
    private static final long APPLY_POLL_MILLIS = 5L;

    private final Cdb cdb;
    private final Connection reference;
    private SqlTables loaded;

    private SqlEngines(final Cdb cdb, final Connection reference) {
        this.cdb = cdb;
        this.reference = reference;
    }

    @Override
    public void close() throws SQLException {
        try (cdb; reference) {
            loaded = null;
        }
    }

    static SqlEngines open(final Path root) throws SQLException {
        final Connection reference = DriverManager.getConnection("jdbc:duckdb:");
        try (final Statement statement = reference.createStatement()) {
            // the tables are small: one thread answers sooner than several that start and stop
            statement.execute("SET threads = 1");
            // DuckDB 2.0.1.0 sums a group of one row wrongly with it: sum(x) of -814628 grouped by a text is -36
            statement.execute("SET disabled_optimizers = 'compressed_materialization'");
            return new SqlEngines(Cdb.open(root, new CdbOptions(LOG_FORCE_MILLIS)), reference);
        } catch (final SQLException | RuntimeException e) {
            try {
                reference.close();
            } catch (final SQLException closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
    }

    /// The rows cdb answers to `sql`: a LONG or timestamp as a Long, a text as a String, NULL as null.
    List<List<Object>> cdbRows(final String sql) {
        return rows(cdb.run(sql));
    }

    /// Null when both engines answer alike, else what differs. A refusal by cdb is a `CdbException`.
    String difference(final SqlStatement statement) {
        final CdbResult result = cdb.run(statement.cdb());
        final String types = typeDifference(result, statement.columns());
        if (types != null) {
            return types;
        }
        final List<List<Object>> actual = rows(result);
        final List<List<Object>> expected = referenceRows(statement, statement.ref());
        if (statement.order() == SqlStatement.Order.LIST) {
            return listDifference(actual, expected);
        }
        final String keys = listDifference(project(actual, statement.keys()), project(expected, statement.keys()));
        if (keys != null) {
            return keys;
        }
        return statement.order() == SqlStatement.Order.KEYS
                ? strayRow(actual, referenceRows(statement, statement.unlimited()))
                : listDifference(sorted(actual, statement), sorted(expected, statement));
    }

    /// Fills both engines with `tables`, replacing what they held. A failure names the tables.
    void load(final SqlTables tables) {
        final SqlTables before = loaded;
        // a load that fails half way leaves neither set
        loaded = null;
        try {
            for (final SqlTables.Table table : tables.tables()) {
                if (before == null || !before.table(table.name()).equals(table)) {
                    cdb.run("DROP TABLE IF EXISTS " + table.name());
                    table.cdbStatements().forEach(cdb::run);
                    awaitApplied(table.name());
                    execute("DROP TABLE IF EXISTS " + table.name());
                    table.referenceStatements().forEach(this::execute);
                }
            }
        } catch (final RuntimeException | Error e) {
            throw new IllegalStateException("cannot load the tables [sql=" + tables.tables().stream()
                    .flatMap(table -> table.cdbStatements().stream()).collect(Collectors.joining(";\n")) + ']', e);
        }
        loaded = tables;
    }

    /// The statement in both dialects, the smallest tables found that still show the difference, and both answers.
    /// The engines hold any tables after it: the caller loads its own again.
    String reproduction(final SqlStatement statement, final String difference) {
        SqlTables small = loaded;
        String reduction = "";
        try {
            small = reduced(statement);
            load(small);
        } catch (final RuntimeException | Error e) {
            // the statement and its tables are shown whatever state the failure left the engines in
            reduction = "\n  the reduction of the tables stopped: " + e;
        }
        final StringBuilder text = new StringBuilder(difference).append(reduction)
                .append("\n  cdb: ").append(statement.cdb())
                .append("\n  reference: ").append(statement.ref())
                .append(statement.unlimited() == null ? "" : "\n  reference without LIMIT: " + statement.unlimited())
                .append("\n  tables, as written to cdb:\n");
        for (final SqlTables.Table table : small.tables()) {
            // a table the statement does not name has no part in it
            if (statement.cdb().matches("(?s).*\\b(FROM|JOIN) " + table.name() + "\\b.*")) {
                table.cdbStatements().forEach(sql -> text.append("    ").append(sql).append(";\n"));
            }
        }
        text.append("  cdb answers: ").append(answer(() -> cdbRows(statement.cdb())))
                .append("\n  reference answers").append(statement.reversed() ? ", last row first turned round: " : ": ")
                .append(answer(() -> referenceRows(statement, statement.ref())));
        return text.toString();
    }

    private static String answer(final Supplier<List<List<Object>>> rows) {
        try {
            final List<List<Object>> all = rows.get();
            return all.size() + " rows " + all.subList(0, Math.min(SHOWN_ROWS, all.size()));
        } catch (final RuntimeException | Error e) {
            return "failed: " + e;
        }
    }

    private static Object cell(final CdbResult result, final int row, final int column) {
        final CdbType type = result.type(column);
        if (type == CdbType.BOOLEAN) {
            return result.getBoolean(row, column);
        }
        if (result.isNull(row, column)) {
            return null;
        }
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> result.getLong(row, column);
            case DOUBLE -> result.getDouble(row, column);
            case UUID -> result.getUuid(row, column).toString();
            case DOUBLE_ARRAY -> elements(result.getDoubleArray(row, column));
            case LONG_ARRAY -> ArraySamples.text(result.getLongArray(row, column));
            default -> result.getText(row, column);
        };
    }

    // a read waits 10 s for the rows committed before it, too few for a table of many partitions on a busy disk
    private void awaitApplied(final String table) {
        final long startNanos = System.nanoTime();
        while (cdb.run("SELECT name FROM wal_tables() WHERE name = '" + table + "' AND writerTxn < sequencerTxn")
                .rowCount() > 0) {
            if (System.nanoTime() - startNanos > TimeUnit.SECONDS.toNanos(APPLY_SECONDS)) {
                throw new AssertionError("cannot see the rows applied [table=" + table + ']');
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(APPLY_POLL_MILLIS));
        }
    }

    private static boolean close(final Object actual, final Object expected) {
        return switch (expected) {
            case null -> actual == null;
            case Approximate(final double value, final double tolerance) ->
                    actual instanceof Double a && (a == value || Math.abs(a - value) <= tolerance);
            // "1 = 1.0": -0.0 and 0.0 are one number here, as they are to `=`
            case Double value -> actual instanceof Double a && a.doubleValue() == value.doubleValue();
            default -> expected.equals(actual);
        };
    }

    private static boolean close(final List<Object> actual, final List<Object> expected) {
        return IntStream.range(0, actual.size()).allMatch(c -> close(actual.get(c), expected.get(c)));
    }

    private static int compare(final Object a, final Object b) {
        if (a == null || b == null) {
            return Boolean.compare(a != null, b != null);
        }
        return switch (a) {
            // -0.0 + 0.0 is 0.0
            case Double x when b instanceof Double y -> Double.compare(x + 0.0, y + 0.0);
            case Approximate x when b instanceof Approximate y -> Double.compare(x.value + 0.0, y.value + 0.0);
            case Long x when b instanceof Long y -> Long.compare(x, y);
            default -> a.toString().compareTo(b.toString());
        };
    }

    // "1 = 1.0": -0.0 and 0.0 are one number here, as they are to `=`
    private static String elements(final double[] values) {
        final double[] texts = values.clone();
        for (int i = 0; i < texts.length; i++) {
            texts[i] += 0.0;
        }
        return ArraySamples.text(texts);
    }

    // a list of the reference as cdb's array of `type`: "a NULL element is NaN in a DOUBLE[]" and the LONG that is NULL
    private static String elements(final Array list, final CdbType type) throws SQLException {
        if (list == null) {
            return null;
        }
        final Object[] values = (Object[]) list.getArray();
        if (type == CdbType.DOUBLE_ARRAY) {
            return elements(Arrays.stream(values)
                    .mapToDouble(value -> value == null ? Double.NaN : ((Number) value).doubleValue()).toArray());
        }
        return ArraySamples.text(Arrays.stream(values)
                .mapToLong(value -> value == null ? Long.MIN_VALUE : ((Number) value).longValue()).toArray());
    }

    private static String listDifference(final List<List<Object>> actual, final List<List<Object>> expected) {
        final int rows = Math.min(actual.size(), expected.size());
        for (int row = 0; row < rows; row++) {
            for (int c = 0; c < actual.get(row).size(); c++) {
                final Object a = actual.get(row).get(c);
                final Object b = expected.get(row).get(c);
                if (!close(a, b)) {
                    return "row " + row + " column " + c + " is " + a + " in cdb and " + b + " in the reference";
                }
            }
        }
        return actual.size() == expected.size() ? null
                : "cdb answers " + actual.size() + " rows and the reference " + expected.size();
    }

    private static <T> List<T> pick(final List<T> values, final List<Integer> positions) {
        final List<T> picked = new ArrayList<>(positions.size());
        for (final int position : positions) {
            picked.add(values.get(position));
        }
        return picked;
    }

    private static List<List<Object>> project(final List<List<Object>> rows, final List<Integer> columns) {
        return rows.stream().map(row -> pick(row, columns)).toList();
    }

    // drops ever smaller runs of rows while the rest still fails
    private static List<List<Object>> reducedRows(
            final List<List<Object>> rows, final Predicate<List<List<Object>>> stillFails) {
        List<List<Object>> current = rows;
        for (int run = Math.max(1, rows.size()); run > 0; run /= 2) {
            for (int from = 0; from < current.size(); ) {
                final List<List<Object>> without = new ArrayList<>(current);
                without.subList(from, Math.min(from + run, current.size())).clear();
                if (stillFails.test(without)) {
                    current = without;
                } else {
                    from += run;
                }
            }
        }
        return current;
    }

    private static IllegalStateException refused(final String sql, final SQLException e) {
        return new IllegalStateException(
                "cannot run on the reference [error=" + e.getMessage() + ", sql=" + sql + ']', e);
    }

    private static List<List<Object>> rows(final CdbResult result) {
        final List<List<Object>> rows = new ArrayList<>(result.rowCount());
        for (int row = 0; row < result.rowCount(); row++) {
            final List<Object> cells = new ArrayList<>(result.columnCount());
            for (int c = 0; c < result.columnCount(); c++) {
                cells.add(cell(result, row, c));
            }
            rows.add(cells);
        }
        return rows;
    }

    // by the exact columns first, so a difference in the last digits of the others does not reorder the rows
    private static List<List<Object>> sorted(final List<List<Object>> rows, final SqlStatement statement) {
        final List<Integer> order = new ArrayList<>();
        for (final boolean exact : new boolean[] {true, false}) {
            for (int c = 0; c < statement.columns().size(); c++) {
                if (statement.columns().get(c).exact() == exact) {
                    order.add(c);
                }
            }
        }
        final List<List<Object>> copy = new ArrayList<>(rows);
        copy.sort((a, b) -> {
            int result = 0;
            for (int i = 0; i < order.size() && result == 0; i++) {
                result = compare(a.get(order.get(i)), b.get(order.get(i)));
            }
            return result;
        });
        return copy;
    }

    // the first of `actual` that `all` does not hold: which of the rows that tie a LIMIT keeps is open, not their cells
    private static String strayRow(final List<List<Object>> actual, final List<List<Object>> all) {
        final List<List<Object>> left = new ArrayList<>(all);
        for (int row = 0; row < actual.size(); row++) {
            int found = 0;
            while (found < left.size() && !close(actual.get(row), left.get(found))) {
                found++;
            }
            if (found == left.size()) {
                return "row " + row + " is " + actual.get(row) + " in cdb, no row of the reference without the LIMIT";
            }
            left.remove(found);
        }
        return null;
    }

    private static String typeDifference(final CdbResult result, final List<SqlExpr> columns) {
        if (result.columnCount() != columns.size()) {
            return "cdb answers " + result.columnCount() + " columns, not " + columns.size();
        }
        for (int c = 0; c < columns.size(); c++) {
            final CdbType expected = columns.get(c).type();
            final CdbType actual = result.type(c);
            // a SYMBOL and a VARCHAR hold the same texts: which of the two an expression answers is not compared
            if (actual != expected && !(actual.isText() && expected.isText())) {
                return "column " + c + " is of type " + actual + " in cdb, not " + expected;
            }
        }
        return null;
    }

    private void execute(final String sql) {
        // one Statement each: DuckDB closes the one whose query failed
        try (final Statement statement = reference.createStatement()) {
            statement.execute(sql);
        } catch (final SQLException e) {
            throw refused(sql, e);
        }
    }

    // null when the engines answer alike, else the kind of the failure
    private String failure(final SqlStatement statement) {
        try {
            return difference(statement) == null ? null : "different";
        } catch (final RuntimeException | Error e) {
            return e.getClass().getName();
        }
    }

    private SqlTables reduced(final SqlStatement statement) {
        final SqlTables original = loaded;
        final String kind = failure(statement);
        final int[] attempts = {REDUCTIONS};
        SqlTables current = original;
        for (final SqlTables.Table table : original.tables()) {
            final SqlTables before = current;
            // the kind of the failure is kept: tables that turn a wrong answer into a refusal are no smaller case of it
            final Predicate<List<List<Object>>> stillFails = rows -> {
                if (attempts[0]-- <= 0) {
                    return false;
                }
                load(before.withRows(table.name(), rows));
                return Objects.equals(failure(statement), kind);
            };
            current = before.withRows(table.name(), reducedRows(table.rows(), stillFails));
        }
        return current;
    }

    // the rows of `sql`, the statement's reference query or that query without its LIMIT
    private List<List<Object>> referenceRows(final SqlStatement statement, final String sql) {
        final List<List<Object>> rows = new ArrayList<>();
        try (final Statement query = reference.createStatement(); final ResultSet result = query.executeQuery(sql)) {
            while (result.next()) {
                final List<Object> cells = new ArrayList<>(statement.columns().size());
                for (int c = 0; c < statement.columns().size(); c++) {
                    final SqlExpr column = statement.columns().get(c);
                    final Object value = switch (column.type()) {
                        // "a missing BOOLEAN reads false"
                        case BOOLEAN -> result.getBoolean(c + 1);
                        case LONG, TIMESTAMP, TIMESTAMP_NS -> result.getLong(c + 1);
                        case DOUBLE -> result.getDouble(c + 1);
                        case DOUBLE_ARRAY, LONG_ARRAY -> elements(result.getArray(c + 1), column.type());
                        default -> result.getString(c + 1);
                    };
                    final boolean missing = result.wasNull() && !(value instanceof Boolean);
                    cells.add(missing ? null : column.exact() ? value
                            : new Approximate((Double) value, result.getDouble("t" + c)));
                }
                rows.add(cells);
            }
        } catch (final SQLException e) {
            throw refused(sql, e);
        }
        if (statement.reversed()) {
            Collections.reverse(rows);
        }
        return rows;
    }

    /// The reference's answer of an inexact DOUBLE, and how far cdb's may be from it.
    private record Approximate(double value, double tolerance) {
    }
}
