package dev.marregui.cdb.server;

import java.io.IOException;
import java.io.OutputStream;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.server.wire.PgSql;
import dev.marregui.cdb.internal.server.wire.Rows;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;

record CdbBackend(Cdb cdb) implements CdbServer.Backend {

    @Override
    public CdbAppender appender() {
        return cdb.appender();
    }

    @Override
    public boolean exists(final String table) {
        for (final String name : cdb.tables()) {
            if (name.equalsIgnoreCase(table)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public CdbHealth health() {
        return cdb.health();
    }

    // a statement that changed the store is DDL when it parses as CREATE TABLE. It is parsed for that before it
    // runs, and only when its first word is CREATE: a failure after the commit would report a change as failed
    @Override
    public Rows run(final String sql, final int maxRows, final Long maxLagMillis) {
        return run(sql, 0L, maxRows, maxLagMillis, null);
    }

    @Override
    public Rows run(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
            final CdbCancel cancel) {
        final boolean createsTable = createsTable(sql);
        final CdbResult result = maxLagMillis == null ? cdb.run(sql, offset, maxRows, cancel)
                : ScopedValue.where(Store.READ_MAX_LAG_MILLIS, maxLagMillis)
                        .call(() -> cdb.run(sql, offset, maxRows, cancel));
        return new CdbRows(result, createsTable && result.updateCount() >= 0, result.timestampIndex());
    }

    @Override
    public void stream(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
            final CdbCancel cancel, final CdbServer.Batches batches) throws IOException {
        final CdbResult.Batches<IOException> rows =
                batch -> batches.accept(new CdbRows(batch, false, batch.timestampIndex()));
        if (maxLagMillis == null) {
            cdb.stream(sql, offset, maxRows, cancel, rows);
            return;
        }
        ScopedValue.where(Store.READ_MAX_LAG_MILLIS, maxLagMillis).<Void, IOException>call(() -> {
            cdb.stream(sql, offset, maxRows, cancel, rows);
            return null;
        });
    }

    // false for a text that does not parse, which the run then refuses with its position
    private static boolean createsTable(final String sql) {
        if (!"CREATE".equals(PgSql.keyword(sql))) {
            return false;
        }
        try {
            return Parser.parse(sql) instanceof Ast.CreateTable;
        } catch (final CdbException _) {
            return false;
        }
    }

    private record CdbRows(CdbResult result, boolean isDdl, int timestampIndex) implements Rows {

        @Override
        public int columnCount() {
            return result.columnCount();
        }

        @Override
        public String columnName(final int column) {
            return result.columnName(column);
        }

        @Override
        public CdbType type(final int column) {
            return result.type(column);
        }

        @Override
        public int rowCount() {
            return result.rowCount();
        }

        @Override
        public long updateCount() {
            return result.updateCount();
        }

        @Override
        public boolean isNull(final int row, final int column) {
            return result.isNull(row, column);
        }

        @Override
        public long getLong(final int row, final int column) {
            return result.getLong(row, column);
        }

        @Override
        public double getDouble(final int row, final int column) {
            return result.getDouble(row, column);
        }

        @Override
        public boolean getBoolean(final int row, final int column) {
            return result.getBoolean(row, column);
        }

        @Override
        public String getText(final int row, final int column) {
            return result.getText(row, column);
        }

        @Override
        public double[] getDoubleArray(final int row, final int column) {
            return result.getDoubleArray(row, column);
        }

        @Override
        public long[] getLongArray(final int row, final int column) {
            return result.getLongArray(row, column);
        }

        @Override
        public byte[] getBinary(final int row, final int column) {
            return result.getBinary(row, column);
        }

        @Override
        public long getUuidHigh(final int row, final int column) {
            return result.getUuidHigh(row, column);
        }

        @Override
        public long getUuidLow(final int row, final int column) {
            return result.getUuidLow(row, column);
        }

        @Override
        public void writeText(final int row, final int column, final OutputStream out) throws IOException {
            result.writeText(row, column, out);
        }
    }
}
