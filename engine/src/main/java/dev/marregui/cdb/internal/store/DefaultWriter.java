package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.files.Growth;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.ColumnPacker;
import dev.marregui.cdb.internal.store.partition.Dedup;
import dev.marregui.cdb.internal.store.partition.ParquetFormat;
import dev.marregui.cdb.internal.store.partition.ParquetFormats;
import dev.marregui.cdb.internal.store.partition.ParquetInflate;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.PartitionRewrite;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.partition.SymbolBudget;
import dev.marregui.cdb.internal.store.partition.SymbolKeys;
import dev.marregui.cdb.internal.store.partition.SymbolTable;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.partition.WriteFrames;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.store.wal.Wal;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The writer of one table. Pending rows are held by column in a {@link RowBlock}. A commit appends them to the table's
 * log and forces it, queues them and is answered: the store's {@link Applier} later writes many queued commits at once
 * into the column files and publishes them. In a store with a {@link LogForcer} the record is written unforced and
 * the commit answered before its force, which {@link #ticket()} waits for. A bulk commit, a definition change or a
 * truncate is direct instead: the queue is applied first, then the commit is written and named by a
 * {@link Checkpoint}, as every commit was before the log. Writing a batch (the applier's writer, in replay mode, also
 * the recovery's) orders and deduplicates the rows of each partition they fall in, then appends them in place to the
 * partition's column files when they all come after its committed rows, else rewrites the partition as a new version
 * folder, a large one in part ({@link PartsWrite}), its committed rows merged with the new and streamed by
 * {@link PartitionRewrite} in memory bounded whatever the partition's size. All is unforced, its symbols interned in
 * memory. A failed commit deletes the folders it wrote. A
 * crash leaves the last checkpoint and the log: the store's next open cuts the bytes appended past the committed ends,
 * deletes the orphan folders and replays the log.
 */
final class DefaultWriter implements TableWriter {

    private static final VarHandle BYTE_WORD =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());
    private static final long BYTE_ONES = 0x0101_0101_0101_0101L;
    private static final long BYTE_HIGH_BITS = 0x8080_8080_8080_8080L;
    private static final long BYTE_BIT_SIX = 0x4040_4040_4040_4040L;
    private static final long QUESTION_MARKS = '?' * BYTE_ONES;
    private static final System.Logger LOG = System.getLogger(DefaultWriter.class.getName());
    private static final int INITIAL_ROWS = 1024;
    // 0001-01-01: the partition starts of Retention are exact from year 0 on
    private static final long YEAR_ONE_MICROS = -62_135_596_800_000_000L;
    private static final long[] NO_DETACHED_STARTS = new long[0];

    private final Store store;
    private final TableState state;
    // the applier's and the recovery's writer: writes and publishes logged commits, never logs nor checkpoints, holds
    // no lease
    private final boolean replay;
    private long[] detachedStarts;
    // whether the symbol budget was full when the transaction's first row, or the change of partitions, began: read
    // once, so its cost is one read per commit, and so a row is refused, never the commit it shares with others
    private boolean symbolsFull;
    // replay mode: the transaction the next commit publishes as
    private long replayTxn;
    private TableDef def;
    private TableDef committedDef;
    // the generated columns of the definition the last row ended under
    private GeneratedColumns generated;
    private RowBlock pending;
    private int capacity;
    private boolean truncated;
    // the truncate or the partition drops since the last commit, and the rows after them, are a DELETE
    private boolean deleting;
    // the ranges of the partition drops since the last commit, as from and to pairs: drops[0..dropCount)
    private long[] drops = new long[4];
    private int dropCount;
    private boolean inRow;
    // a column drop or rename since the last commit: for each column of def, its index in committedDef; else null
    private int[] sources;
    // the column replacements since the last commit, in call order; each owns its rows until the commit or a discard
    private final List<Replacement> replacements = new ArrayList<>();
    // column to scan after draining the WAL, or -1 when no schema needs validation
    private int schemaCheck = -1;
    private boolean closed;
    // the durability of the last answered commit: a logged commit's under the timed force, else done
    private ForceTicket ticket = ForceTicket.DONE;

    DefaultWriter(final Store store, final TableState state) {
        this(store, state, false);
    }

    DefaultWriter(final Store store, final TableState state, final boolean replay) {
        this.store = store;
        this.state = state;
        this.replay = replay;
        final TableState.Snapshot snapshot = state.current();
        this.detachedStarts = partitionStarts(snapshot.detached());
        this.committedDef = snapshot.def();
        this.def = committedDef;
        this.generated = new GeneratedColumns(def);
        this.pending = new RowBlock(def.name(), def.columns(), INITIAL_ROWS);
        this.capacity = INITIAL_ROWS;
    }

    /** The rows not yet committed; a test closes them to fail the encoding of their log record. */
    @TestOnly
    RowBlock pending() {
        return pending;
    }

    @Override
    public TableDef def() {
        return def;
    }

    @Override
    public int addColumn(final ColumnDef column) {
        checkOpen();
        if (sources != null) {
            throw new CdbException("refuse second definition change in one transaction [table=" + def.name()
                    + ", column=" + column.name() + ']', -1);
        }
        TableFiles.checkName(column.name(), "column");
        if (column.name().length() > TableDef.MAX_NAME_LENGTH) {
            throw new CdbException("cannot add column: name too long [table=" + def.name() + ", column="
                    + column.name() + ", length=" + column.name().length() + ", limit=" + TableDef.MAX_NAME_LENGTH
                            + ']',
                    -1);
        }
        if (def.columns().size() >= TableDef.MAX_COLUMNS) {
            throw new CdbException("cannot add column: too many columns [table=" + def.name() + ", column="
                    + column.name() + ", limit=" + TableDef.MAX_COLUMNS + ']', -1);
        }
        if (def.columnIndex(column.name()) >= 0) {
            throw new CdbException("refuse duplicate column [table=" + def.name() + ", column=" + column.name() + ']',
                    -1);
        }
        if (column.generated() != null && !replay) {
            checkGenerated(column);
        }
        def = def.withColumn(column);
        replacePending(capacity);
        final int c = def.columns().size() - 1;
        fillNull(pending, c, 0, inRow ? pending.size + 1 : pending.size);
        if (column.nullAsFalse()) {
            for (final Version version : state.current().orderedVersions()) {
                version.addNullAsFalse(c);
            }
        }
        // the applier reads the dictionaries of the columns before it
        state.applyLock.lock();
        try {
            state.addSymbols(column);
        } finally {
            state.applyLock.unlock();
        }
        return c;
    }

    // the rows already there are the caller's to fill, by the rewrite of an UPDATE, so its refusal applies here too
    private void checkGenerated(final ColumnDef column) {
        final String source = column.generated().source();
        final int c = def.columnIndex(source);
        if (c < 0 || def.columns().get(c).type() != CdbType.JSON || def.columns().get(c).generated() != null) {
            throw new CdbException("refuse generated column that does not read a JSON column of its table [table="
                    + def.name() + ", column=" + column.name() + ", source=" + source + ']', -1);
        }
        if (detachedStarts.length > 0) {
            throw new CdbException("cannot add generated column with detached partitions [table=" + def.name()
                    + ", column=" + column.name() + ']', -1);
        }
        if (pending.size > 0 || inRow) {
            throw new CdbException("cannot add generated column with rows pending [table=" + def.name() + ", column="
                    + column.name() + ']', -1);
        }
    }

    @Override
    public void setTtl(final long ttlMicrosOrMonths) {
        checkOpen();
        def = def.withTtlMicrosOrMonths(ttlMicrosOrMonths);
    }

    @Override
    public void setCompressed(final boolean compressed) {
        checkOpen();
        def = def.withCompressed(compressed);
    }

    @Override
    public void setRefresh(final RefreshPolicy refresh) {
        checkOpen();
        final ViewDef view = def.view();
        def = def.withView(new ViewDef(view.query(), refresh, view.inputs(), view.nullBooleans()));
    }

    /**
     * Refused with rows pending, after another column change in the transaction, for the designated timestamp, a dedup
     * key, a column a generated one reads or the last column. The commit writes no rows: each partition gets a version
     * of the kept columns' files, shared, unless the caller truncates and appends every row again.
     */
    @Override
    public void dropColumn(final String name) {
        final int c = changeable(name);
        final String column = def.columns().get(c).name();
        if (c == def.timestampIndex()) {
            throw new CdbException("cannot drop the designated timestamp [table=" + def.name() + ", column=" + column
                    + ']', -1);
        }
        for (final String key : def.dedupKeys()) {
            if (key.equalsIgnoreCase(column)) {
                throw new CdbException("cannot drop a dedup key [table=" + def.name() + ", column=" + column + ']',
                        -1);
            }
        }
        final ColumnDef reader = def.generatedFrom(c);
        if (reader != null) {
            throw new CdbException("cannot drop a column a generated column reads [table=" + def.name() + ", column="
                    + column + ", generated=" + reader.name() + ']', -1);
        }
        if (def.columns().size() == 1) {
            throw new CdbException("cannot drop the last column [table=" + def.name() + ", column=" + column + ']',
                    -1);
        }
        final int[] from = new int[def.columns().size() - 1];
        for (int n = 0; n < from.length; n++) {
            from[n] = n < c ? n : n + 1;
        }
        changeColumns(def.withoutColumn(c), from);
    }

    /**
     * Refused with rows pending, after another column change in the transaction, or for a name {@code to} another
     * column has in any case, the column's own included. The commit writes no rows: each partition gets a version of
     * the same files under the new name, shared, a SYMBOL column's dictionary copied under its new name with its keys;
     * unless the caller truncates and appends every row again, the values interned anew in an empty dictionary.
     */
    @Override
    public void renameColumn(final String from, final String to) {
        final int c = changeable(from);
        TableFiles.checkName(to, "column");
        if (to.length() > TableDef.MAX_NAME_LENGTH) {
            throw new CdbException("cannot rename column: name too long [table=" + def.name() + ", column=" + from
                    + ", length=" + to.length() + ", limit=" + TableDef.MAX_NAME_LENGTH + ']', -1);
        }
        if (def.columnIndex(to) >= 0) {
            throw new CdbException("cannot rename to an existing column [table=" + def.name() + ", column=" + from
                    + ", to=" + to + ']', -1);
        }
        changeColumns(def.withColumnRenamed(c, to), sameSources());
    }

    @Override
    public void setJsonSchema(final String name, final JsonSchema schema, final boolean pending) {
        final int c = changeable(name);
        final ColumnDef column = def.columns().get(c);
        if (column.type() != CdbType.JSON) {
            throw new CdbException("cannot change schema of a column other than JSON [table=" + def.name()
                    + ", column=" + name + ']', -1);
        }
        if (column.generated() != null) {
            throw new CdbException("cannot change schema of a generated column [table=" + def.name() + ", column="
                    + name + ']', -1);
        }
        final ColumnDef next = column.withSchema(schema, pending);
        if (!column.equals(next)) {
            changeColumns(def.withColumnSchema(c, next), sameSources());
            schemaCheck = schema == null || pending ? -1 : c;
        }
    }

    private int[] sameSources() {
        final int[] same = new int[def.columns().size()];
        for (int c = 0; c < same.length; c++) {
            same[c] = c;
        }
        return same;
    }

    // Drop, rename and schema changes share the writer's checks for detached partitions, rows and column changes.
    private int changeable(final String name) {
        checkOpen();
        if (detachedStarts.length > 0) {
            throw new CdbException("refuse column change with detached partitions [table=" + def.name() + ']', -1);
        }
        if (pending.size > 0 || inRow || !replacements.isEmpty()) {
            throw new CdbException("refuse column change with rows pending [table=" + def.name() + ']', -1);
        }
        if (sources != null || !def.columns().equals(committedDef.columns())) {
            throw new CdbException("refuse second definition change in one transaction [table=" + def.name()
                    + ", column=" + name + ']', -1);
        }
        final int c = def.columnIndex(name);
        if (c < 0) {
            throw new CdbException("cannot find column [table=" + def.name() + ", column=" + name + ']', -1);
        }
        return c;
    }

    // def becomes next, whose column n was column from[n] of the committed definition; pending rows are none
    private void changeColumns(final TableDef next, final int[] from) {
        final RowBlock rows = new RowBlock(next.name(), next.columns(), capacity);
        final RowBlock old = pending;
        pending = rows;
        def = next;
        sources = from;
        old.close();
    }

    @Override
    public void newRow(final long columnUnitTimestamp) {
        checkOpen();
        if (inRow) {
            throw new CdbException("refuse new row before the current one ended [table=" + def.name() + ']', -1);
        }
        final int ts = def.timestampIndex();
        if (ts >= 0) {
            checkTimestamp(columnUnitTimestamp);
        }
        final int row = pending.size;
        if (row == 0) {
            // a logged row was answered: its replay is never refused
            symbolsFull = !replay && store.symbolBudget.full();
        }
        if (row == capacity) {
            if (row >= Integer.MAX_VALUE / 2) {
                throw new CdbException("refuse pending rows over capacity [table=" + def.name() + ", rows=" + row + ']',
                        -1);
            }
            replacePending(row * 2);
        }
        for (int c = 0; c < pending.types.length; c++) {
            fillNull(pending, c, row, row + 1);
        }
        if (ts >= 0) {
            pending.setLong(ts, row, columnUnitTimestamp);
        }
        inRow = true;
    }

    @Override
    public void putLong(final int column, final long value) {
        check(column, CdbType.LONG, CdbType.TIMESTAMP);
        if (column == def.timestampIndex()) {
            checkTimestamp(value);
        }
        pending.setLong(column, pending.size, value);
    }

    @Override
    public void putUuid(final int column, final long high, final long low) {
        check(column, CdbType.UUID, CdbType.UUID);
        pending.setUuid(column, pending.size, high, low);
    }

    // a refused text drops the row whole, as a refused JSON does
    private void putUuidText(final int column, final String text) {
        check(column, CdbType.UUID, CdbType.UUID);
        final boolean isNull = text == null;
        if (!isNull && !Uuids.isText(text)) {
            inRow = false;
            throw new CdbException("refuse malformed UUID [table=" + def.name() + ", column="
                    + def.columns().get(column).name() + ", value=" + text + ']', -1);
        }
        putUuid(column, isNull ? Uuids.NULL_HALF : Uuids.high(text), isNull ? Uuids.NULL_HALF : Uuids.low(text));
    }

    private void checkTimestamp(final long columnUnitTimestamp) {
        if (columnUnitTimestamp == Long.MIN_VALUE) {
            throw new CdbException("refuse row without designated timestamp [table=" + def.name() + ']', -1);
        }
        if (detachedStarts.length > 0
                && Arrays.binarySearch(detachedStarts, partitionFloor(columnUnitTimestamp)) >= 0) {
            throw new CdbException("refuse row in detached partition [table=" + def.name() + ", timestamp="
                    + columnUnitTimestamp + ']', -1);
        }
    }

    private long partitionFloor(final long columnUnitTimestamp) {
        return Retention.floor(def.timestampMicros(columnUnitTimestamp), def.partitionBy());
    }

    @Override
    public void putDouble(final int column, final double value) {
        check(column, CdbType.DOUBLE, CdbType.DOUBLE);
        pending.setDouble(column, pending.size, value);
    }

    @Override
    public void putBoolean(final int column, final boolean value) {
        check(column, CdbType.BOOLEAN, CdbType.BOOLEAN);
        pending.setBoolean(column, pending.size, value);
    }

    @Override
    public void putBinary(final int column, final byte[] value) {
        check(column, CdbType.BINARY, CdbType.BINARY);
        pending.setArray(column, pending.size, value);
    }

    @Override
    public void putDoubleArray(final int column, final double[] value) {
        check(column, CdbType.DOUBLE_ARRAY, CdbType.DOUBLE_ARRAY);
        pending.setDoubleArray(column, pending.size, value);
    }

    @Override
    public void putLongArray(final int column, final long[] value) {
        check(column, CdbType.LONG_ARRAY, CdbType.LONG_ARRAY);
        pending.setLongArray(column, pending.size, value);
    }

    @Override
    public void putText(final int column, final String value) {
        putText(column, value, false);
    }

    @Override
    public boolean putUtf8(final int column, final byte[] utf8, final int from, final int length) {
        if (column < 0 || column >= pending.types.length
                || pending.types[column] != CdbType.SYMBOL && pending.types[column] != CdbType.VARCHAR) {
            return false;
        }
        for (int i = from; i < from + length; i++) {
            // the first byte of a surrogate, which a vector holds in three bytes and putText refuses, among others
            if (utf8[i] == (byte) 0xED) {
                return false;
            }
        }
        check(column, CdbType.SYMBOL, CdbType.VARCHAR);
        pending.setText(column, pending.size, utf8, from, length);
        return true;
    }

    @Override
    public void copyJson(final int column, final String value) {
        putText(column, value, true);
    }

    private void putText(final int column, final String value, final boolean copy) {
        if (column >= 0 && column < pending.types.length && pending.types[column] == CdbType.UUID) {
            putUuidText(column, value);
            return;
        }
        check(column, CdbType.SYMBOL, CdbType.VARCHAR);
        final byte[] utf8 = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
        final int chars = value == null ? 0 : value.length();
        if (utf8 != null && hasQuestionMark(utf8)) {
            final int invalid = Json.invalidUtf16(value);
            if (invalid != Json.VALID) {
                inRow = false;
                throw new CdbException("refuse unpaired surrogate in text [table=" + def.name() + ", column="
                        + def.columns().get(column).name() + ", character=" + invalid + ']', -1);
            }
        }
        if (pending.types[column] != CdbType.JSON) {
            pending.setText(column, pending.size, utf8, chars);
            return;
        }
        final ColumnDef definition = def.columns().get(column);
        final JsonSchema schema = definition.schema();
        if (schema != null && value != null && !replay && !(copy && definition.pending())) {
            final String violation = pending.setCheckedJson(column, pending.size, utf8, chars, schema);
            if (violation != null) {
                inRow = false;
                throw new CdbException("refuse JSON schema violation [table=" + def.name() + ", column="
                        + def.columns().get(column).name() + ", violation=" + violation + ']', -1);
            }
            return;
        }
        final int invalidAt = pending.setJson(column, pending.size, utf8, chars);
        if (invalidAt != Json.VALID) {
            // the row is dropped whole: a refused value leaves the writer as it was before the row began
            inRow = false;
            throw new CdbException("refuse invalid JSON [table=" + def.name() + ", column="
                    + def.columns().get(column).name() + ", at=" + invalidAt + ']', -1);
        }
    }

    // The JDK UTF-8 encoder replaces an unpaired surrogate with '?'. Look for that byte eight at a time.
    private static boolean hasQuestionMark(final byte[] utf8) {
        long hits = 0L;
        int i = 0;
        // ASCII letters have bit six set, while '?' does not. Such a block needs no exact comparisons.
        for (; i <= utf8.length - 4 * Long.BYTES; i += 4 * Long.BYTES) {
            final long a = (long) BYTE_WORD.get(utf8, i);
            final long b = (long) BYTE_WORD.get(utf8, i + Long.BYTES);
            final long c = (long) BYTE_WORD.get(utf8, i + 2 * Long.BYTES);
            final long d = (long) BYTE_WORD.get(utf8, i + 3 * Long.BYTES);
            if ((a & b & c & d & BYTE_BIT_SIX) != BYTE_BIT_SIX) {
                hits |= questionBits(a) | questionBits(b) | questionBits(c) | questionBits(d);
            }
        }
        for (; i <= utf8.length - Long.BYTES; i += Long.BYTES) {
            hits |= questionBits((long) BYTE_WORD.get(utf8, i));
        }
        if ((hits & BYTE_HIGH_BITS) != 0L) {
            return true;
        }
        for (; i < utf8.length; i++) {
            if (utf8[i] == '?') {
                return true;
            }
        }
        return false;
    }

    private static long questionBits(final long bytes) {
        final long word = bytes ^ QUESTION_MARKS;
        // Subtracting one per byte sets a high bit where the original byte was zero.
        return (word - BYTE_ONES) & ~word;
    }

    @Override
    public void endRow() {
        checkOpen();
        if (!inRow) {
            throw new CdbException("refuse end of row not started [table=" + def.name() + ']', -1);
        }
        // a logged row holds its generated values, and the log is what the table must equal
        if (!replay) {
            if (generated.def() != def) {
                generated = new GeneratedColumns(def);
            }
            generated.fill(pending, pending.size);
        }
        if (symbolsFull) {
            checkSymbols(pending.size);
        }
        pending.size++;
        inRow = false;
    }

    @Override
    public boolean putPage(final Page page, final int[] columns) {
        checkOpen();
        final int n = page.size;
        if (inRow || replay || !takes(page, columns)) {
            return false;
        }
        if (n == 0) {
            return true;
        }
        final int row = pending.size;
        if (row == 0) {
            symbolsFull = store.symbolBudget.full();
        }
        if (symbolsFull || !makeRoom(row + (long) n)) {
            return false;
        }
        final boolean[] given = new boolean[pending.types.length];
        for (int i = 0; i < columns.length; i++) {
            final int c = columns[i];
            given[c] = true;
            if (pending.types[c].isText() && !pending.takesTexts(c, page.columns[i], n)) {
                return false;
            }
        }
        for (int i = 0; i < columns.length; i++) {
            pending.setColumn(columns[i], row, page.columns[i], n);
        }
        for (int c = 0; c < given.length; c++) {
            if (!given[c]) {
                fillNull(pending, c, row, row + n);
            }
        }
        // last: a throw before this leaves the rows as they were
        pending.size = row + n;
        return true;
    }

    // whether page holds, in the columns columns, only values a put per value keeps as they are, its texts aside
    private boolean takes(final Page page, final int[] columns) {
        if (page.columns.length < columns.length) {
            return false;
        }
        final boolean[] given = new boolean[pending.types.length];
        for (int i = 0; i < columns.length; i++) {
            final int c = columns[i];
            if (c < 0 || c >= given.length || given[c] || !takes(page.columns[i].type, pending.types[c])) {
                return false;
            }
            given[c] = true;
        }
        for (final ColumnDef column : def.columns()) {
            if (column.generated() != null) {
                return false;
            }
        }
        final int ts = def.timestampIndex();
        if (ts < 0) {
            return true;
        }
        if (!given[ts]) {
            return false;
        }
        int at = 0;
        while (columns[at] != ts) {
            at++;
        }
        final Vector timestamps = page.columns[at];
        for (int r = 0; r < page.size; r++) {
            final long timestamp = timestamps.getLong(r);
            if (timestamp == Vector.NULL_LONG || detachedStarts.length > 0
                    && Arrays.binarySearch(detachedStarts, partitionFloor(timestamp)) >= 0) {
                return false;
            }
        }
        return true;
    }

    // a column takes its own type unchanged, a SYMBOL and a VARCHAR column each other's; JSON is checked per value
    private static boolean takes(final CdbType given, final CdbType column) {
        return switch (column) {
            case SYMBOL, VARCHAR -> given == CdbType.SYMBOL || given == CdbType.VARCHAR;
            case JSON -> false;
            case LONG, DOUBLE, TIMESTAMP, TIMESTAMP_NS, BOOLEAN, UUID, DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                    given == column;
        };
    }

    // grows the block as newRow does, by doubling; false when newRow refuses the row that does not fit
    private boolean makeRoom(final long rows) {
        int grown = capacity;
        while (grown < rows) {
            if (grown >= Integer.MAX_VALUE / 2) {
                return false;
            }
            grown *= 2;
        }
        if (grown > capacity) {
            replacePending(grown);
        }
        return true;
    }

    // refuses the row that ends, dropping it whole, when it brings a value its column's dictionary does not hold
    private void checkSymbols(final int row) {
        for (int c = 0; c < pending.types.length; c++) {
            if (pending.types[c] != CdbType.SYMBOL || pending.valueLength(c, row) < 0) {
                continue;
            }
            final String value = pending.textAt(c, row);
            // a column change keeps the values of the column it came from
            final SymbolTable symbols = state.symbols().get(sources == null ? c : sources[c]);
            if (symbols.keyOf(value) >= 0) {
                continue;
            }
            // from here a throw refuses the row, the wait's included
            inRow = false;
            // the value may be one of a commit answered but not yet applied, whose keys the apply adds
            state.awaitSymbols(store);
            if (symbols.keyOf(value) < 0) {
                throw store.symbolBudget.refusal(def.name(), def.columns().get(c).name());
            }
            inRow = true;
        }
    }

    /** Discards a refused appender row and any columns it added, keeping the earlier pending rows and columns. */
    void cancelAppend(final TableDef previous) {
        inRow = false;
        if (def == previous) {
            return;
        }
        final RowBlock old = pending;
        final int columns = previous.columns().size();
        final RowBlock kept = new RowBlock(previous.name(), previous.columns(), capacity);
        try {
            kept.copyRows(old, 0, 0, old.size, columns);
        } catch (final RuntimeException | Error e) {
            kept.close();
            throw e;
        }
        kept.size = old.size;
        pending = kept;
        def = previous;
        old.close();
        trimSymbols();
    }

    @Override
    public void truncate() {
        checkOpen();
        pending.clear();
        inRow = false;
        truncated = true;
    }

    @Override
    public void markDelete() {
        checkOpen();
        deleting = true;
    }

    // a call that is a transaction of its own ends a DELETE mark, whatever its outcome, when nothing is pending; with
    // anything pending it is refused, and the transaction, mark included, stays to be committed
    private void endDeleteMark() {
        if (nothingPending()) {
            deleting = false;
        }
    }

    // the one test of an open transaction: a new kind of pending change is added here, so a commit writes it, a
    // partition membership change or an import refuses it, and a DELETE mark stays with it
    private boolean nothingPending() {
        return !inRow && pending.size == 0 && def == committedDef && !truncated && dropCount == 0
                && replacements.isEmpty();
    }

    @Override
    public void dropPartitions(final long fromMicros, final long toMicros) {
        checkOpen();
        if (inRow) {
            throw new CdbException("refuse partition drop inside a row [table=" + def.name() + ']', -1);
        }
        if (def.partitionBy() == PartitionBy.NONE || def.timestampIndex() < 0) {
            throw new CdbException("refuse partition drop of a table not partitioned [table=" + def.name() + ']', -1);
        }
        if (dropCount + 2 > drops.length) {
            drops = Arrays.copyOf(drops, Growth.doubled(drops.length, "dropped ranges"));
        }
        drops[dropCount++] = fromMicros;
        drops[dropCount++] = toMicros;
        // the pending rows against this call's range alone: a row appended after an earlier call stays
        final int ts = def.timestampIndex();
        int kept = 0;
        for (int r = 0; r < pending.size; r++) {
            if (!covered(partitionFloor(pending.getLong(ts, r)), fromMicros, toMicros)) {
                kept++;
            }
        }
        if (kept == pending.size) {
            return;
        }
        final int[] left = new int[kept];
        int w = 0;
        for (int r = 0; r < pending.size; r++) {
            if (!covered(partitionFloor(pending.getLong(ts, r)), fromMicros, toMicros)) {
                left[w++] = r;
            }
        }
        final RowBlock rows = new RowBlock(def.name(), def.columns(), capacity);
        try {
            rows.copyRows(pending, left, kept);
        } catch (final RuntimeException | Error e) {
            rows.close();
            throw e;
        }
        rows.size = kept;
        final RowBlock old = pending;
        pending = rows;
        old.close();
    }

    @Override
    public void dropPartition(final long lowerBound) {
        dropPartitions(lowerBound, Retention.next(lowerBound, def.partitionBy()));
    }

    @Override
    public void refuseDetached(final long fromMicros, final long toMicros) {
        for (final long start : detachedStarts) {
            if (start < toMicros && fromMicros < Retention.next(start, def.partitionBy())) {
                throw new CdbException("refuse change of rows in detached partition [table=" + def.name()
                        + ", partition=" + TableFiles.partitionName(start, def.partitionBy()) + ']', -1);
            }
        }
    }

    @Override
    public void replaceColumns(final long lowerBound, final int[] columns) {
        checkOpen();
        if (inRow || replay || def.timestampIndex() < 0) {
            throw new CdbException("refuse column replacement inside a row, a replay or without a designated timestamp"
                    + " [table=" + def.name() + ']', -1);
        }
        // columns only added keep the committed ones in their places, so the rest of the partition's files still fit
        if (truncated || dropCount > 0 || sources != null) {
            throw new CdbException("refuse column replacement with another change pending [table=" + def.name()
                    + ']', -1);
        }
        final int ts = def.timestampIndex();
        final List<Version> partitions = committed().partitions();
        // the rows tell which part of the partition they are
        final int at = partAt(partitions, lowerBound, pending.size == 0 ? Long.MIN_VALUE : pending.getLong(ts, 0));
        Version old = at < 0 ? null : partitions.get(at);
        for (final Replacement replacement : replacements) {
            if (old != null && replacement.isOf(old)) {
                old = null;
            }
        }
        if (old == null) {
            throw new CdbException("cannot replace columns of a partition the table lacks or replaces already [table="
                    + def.name() + ", lowerBound=" + lowerBound + ']', -1);
        }
        if (pending.size != old.rowCount() || pending.size == 0 || pending.getLong(ts, 0) != old.minTimestamp()
                || pending.getLong(ts, pending.size - 1) != old.maxTimestamp()) {
            throw new CdbException("refuse column replacement whose rows are not the partition's [table=" + def.name()
                    + ", partition=" + old.folder + ", rows=" + pending.size + ", expected=" + old.rowCount() + ']',
                    -1);
        }
        final int[] keys = keyColumns();
        for (final int c : columns) {
            boolean key = false;
            for (final int k : keys) {
                key |= k == c;
            }
            if (c < 0 || c >= def.columns().size() || c == ts || key) {
                throw new CdbException("refuse column replacement of the designated timestamp, a dedup key or an"
                        + " unknown column [table=" + def.name() + ", column=" + c + ']', -1);
            }
        }
        // only what the commit writes stays in memory for every partition of the statement: the other columns, whole
        // documents among them, go with the block; a failed allocation leaves pending as it was, owned once
        final RowBlock fresh = new RowBlock(def.name(), def.columns(), INITIAL_ROWS);
        RowBlock kept = null;
        try {
            kept = pending.copyOf(written(columns, old.fileColumns, def.columns().size()),
                    replacements.isEmpty() ? null : replacements.getLast().rows());
            replacements.add(new Replacement(lowerBound, old.minTimestamp(), columns.clone(), kept));
        } catch (final Throwable t) {
            fresh.close();
            if (kept != null) {
                kept.close();
            }
            throw t;
        }
        final RowBlock rows = pending;
        pending = fresh;
        capacity = INITIAL_ROWS;
        rows.close();
    }

    // true when the partition starting at lowerBound lies wholly in one of the ranges dropped since the last commit
    private boolean dropped(final long lowerBound) {
        for (int i = 0; i < dropCount; i += 2) {
            if (covered(lowerBound, drops[i], drops[i + 1])) {
                return true;
            }
        }
        return false;
    }

    // true when the partition starting at lowerBound lies wholly in [fromMicros, toMicros)
    private boolean covered(final long lowerBound, final long fromMicros, final long toMicros) {
        return lowerBound >= fromMicros && Retention.next(lowerBound, def.partitionBy()) <= toMicros;
    }

    @Override
    public long changePartitionMembership(final PartitionAction action, final long[] startsMicros) {
        checkOpen();
        endDeleteMark();
        if (replay || action == null || action == PartitionAction.DROP || startsMicros == null) {
            throw new CdbException("refuse invalid partition membership request [table=" + def.name() + ", action="
                    + action + ", replay=" + replay + ", hasBounds=" + (startsMicros != null) + ']', -1);
        }
        if (def.partitionBy() == PartitionBy.NONE) {
            throw new CdbException("refuse partition membership change on an unpartitioned table [table="
                    + def.name() + ", action=" + action + ']', -1);
        }
        if (!nothingPending()) {
            throw new CdbException("finish or roll back pending changes before changing partition membership [table="
                    + def.name() + ", action=" + action + ']', -1);
        }
        if (state.poisoned() || state.suspended()) {
            throw state.failedCommit();
        }
        if (action == PartitionAction.DETACH_PARQUET) {
            // refuses here, before any folder is written, when the program carries no Parquet support
            ParquetFormats.installed();
        }
        final long[] starts = startsMicros.clone();
        Arrays.sort(starts);
        final boolean interrupted = Thread.interrupted();
        state.applyLock.lock();
        try {
            applyBeforeCheckpoint();
            return changePartitionMembershipHeld(action, starts);
        } finally {
            state.applyLock.unlock();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public long importDetachedParquet(final ParquetPartition source, final ParquetPartition.Origin origin) {
        checkOpen();
        endDeleteMark();
        if (replay || source == null) {
            throw new CdbException("refuse invalid Parquet partition import [table=" + def.name() + ", replay=" + replay
                    + ", hasSource=" + (source != null) + ']', -1);
        }
        if (def.view() != null && !isViewWrite()) {
            throw new CdbException("refuse to import rows of a materialized view, its query gives them [view="
                    + def.name() + ']', -1);
        }
        ParquetFormats.installed();
        if (def.partitionBy() == PartitionBy.NONE) {
            throw new CdbException("refuse Parquet partition import into an unpartitioned table [table=" + def.name()
                    + ']', -1);
        }
        if (!nothingPending()) {
            throw new CdbException("finish or roll back pending changes before importing a Parquet partition [table="
                    + def.name() + ']', -1);
        }
        if (state.poisoned() || state.suspended()) {
            throw state.failedCommit();
        }
        if (source.rows() <= 0L || source.columns() <= 0 || source.columns() > def.columns().size()
                || source.minTimestamp() > source.maxTimestamp()
                || partitionFloor(source.minTimestamp()) != source.lowerBoundMicros()
                || partitionFloor(source.maxTimestamp()) != source.lowerBoundMicros()) {
            throw new CdbException("refuse Parquet partition that does not fit the table [table=" + def.name()
                    + ", file=" + source.file() + ", rows=" + source.rows() + ", columns=" + source.columns()
                    + ", lowerBound=" + source.lowerBoundMicros() + ", min=" + source.minTimestamp() + ", max="
                    + source.maxTimestamp() + ']', -1);
        }
        final boolean interrupted = Thread.interrupted();
        state.applyLock.lock();
        try {
            applyBeforeCheckpoint();
            return importHeld(source, origin);
        } finally {
            state.applyLock.unlock();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private long importHeld(final ParquetPartition source, final ParquetPartition.Origin origin) {
        final TableState.Snapshot current = committed();
        for (final Version v : current.orderedVersions()) {
            if (v.lowerBound() == source.lowerBoundMicros()) {
                throw new CdbException("refuse Parquet partition import over an existing partition [table="
                        + def.name() + ", partition="
                        + TableFiles.partitionName(source.lowerBoundMicros(), def.partitionBy()) + ']', -1);
            }
        }
        final long txn = current.txn() + 1L;
        // the copy writes the file's bytes, as a direct commit writes its own
        final long copyBytes = fileBytes(source.file());
        store.admitGrowth(def.name(), 0L, copyBytes);
        final List<Path> written = new ArrayList<>(1);
        final String folder;
        try {
            final Path dir = newFolder(source.lowerBoundMicros(), txn, written);
            final Path file = dir.resolve(TableFiles.PARQUET_FILE);
            StoreFiles.copyNew(source.file(), file);
            StoreFiles.force(file);
            try (final ParquetFormat.Rows rows = ParquetFormats.installed().open(file, def, source.lowerBoundMicros(),
                    source.rows(), source.minTimestamp(), source.maxTimestamp(), origin)) {
                if (rows.columnCount() != source.columns()) {
                    throw new CdbException("refuse Parquet partition whose columns differ from its record [table="
                            + def.name() + ", file=" + source.file() + ", columns=" + rows.columnCount()
                            + ", expected=" + source.columns() + ']', -1);
                }
                long count = 0L;
                while (rows.next()) {
                    count++;
                }
                if (count != source.rows()) {
                    throw new CdbException("refuse Parquet partition whose rows differ from its record [table="
                            + def.name() + ", file=" + source.file() + ", rows=" + count + ", expected="
                            + source.rows() + ']', -1);
                }
            }
            final Version imported = Version.parquet(dir, def, source.rows(), source.minTimestamp(),
                    source.maxTimestamp(), source.columns(), state.mappings);
            folder = imported.folder;
            stage(written);
            final List<Version> detached = new ArrayList<>(current.detached());
            detached.add(imported);
            detached.sort(Comparator.comparingLong(Version::lowerBound));
            commitMembership(new TableState.Snapshot(txn, def, current.partitions(), detached),
                    "Parquet partition import");
        } catch (final IOException e) {
            final CdbException failure = new CdbException("cannot import Parquet partition [table=" + def.name()
                    + ", file=" + source.file() + ", error=" + e.getMessage() + ']', e);
            unstage(txn, written, failure);
            logFailure("Parquet partition import", txn, failure);
            throw failure;
        } catch (final RuntimeException | Error e) {
            unstage(txn, written, e);
            logFailure("Parquet partition import", txn, e);
            throw e;
        } finally {
            store.landed(copyBytes);
            store.applyQueued(copyBytes);
        }
        LOG.log(System.Logger.Level.INFO, "imported Parquet partition [table=" + def.name() + ", folder=" + folder
                + ", rows=" + source.rows() + ", txn=" + txn + ']');
        return source.rows();
    }

    // what an import admits before it copies: the file's own size, as the copy lands it byte for byte
    private long fileBytes(final Path file) {
        try {
            return Files.size(file);
        } catch (final IOException e) {
            throw new CdbException("cannot import Parquet partition [table=" + def.name() + ", file=" + file
                    + ", error=" + e.getMessage() + ']', e);
        }
    }

    private long changePartitionMembershipHeld(final PartitionAction action, final long[] starts) {
        final TableState.Snapshot current = committed();
        final List<Version> attached = new ArrayList<>(current.partitions());
        final List<Version> detached = new ArrayList<>(current.detached());
        final long txn = current.txn() + 1L;
        final long registrations = store.views().registrations();
        final List<Version> moved = new ArrayList<>();
        if (action == PartitionAction.COMPRESS || action == PartitionAction.DECOMPRESS) {
            return changeFormatHeld(action, starts, current);
        }
        if (action == PartitionAction.ATTACH && def.view() != null) {
            checkDetached(starts, partitionStarts(detached));
        }
        if (action == PartitionAction.DETACH_PARQUET) {
            // attached ones move; native detached ones are converted where they are
            take(attached, starts, moved, false);
            take(detached, starts, moved, true);
        } else {
            take(action == PartitionAction.DETACH ? attached : detached, starts, moved, false);
        }
        if (moved.isEmpty()) {
            return 0L;
        }
        final List<Version> target = action == PartitionAction.ATTACH ? attached : detached;
        // an ATTACH of Parquet partitions writes their column files; a native attach writes none and is not checked
        final long attachBytes = action == PartitionAction.ATTACH ? Store.attachBytes(def, moved) : 0L;
        if (attachBytes > 0L) {
            store.admitGrowth(def.name(), 0L, attachBytes);
        }
        // read once, before the first partition: a statement that began under the bound is not refused half way, its
        // new values already in the dictionary
        symbolsFull = store.symbolBudget.full();
        final List<Path> written = new ArrayList<>(moved.size());
        try {
            if (action != PartitionAction.DROP_DETACHED) {
                target.addAll(action == PartitionAction.DETACH ? moved : convert(action, moved, txn, written));
            }
            stage(written);
            target.sort(Comparator.comparingLong(Version::lowerBound));
            markMoved(action, moved, current.partitions(), txn);
            commitMembership(new TableState.Snapshot(txn, def, attached, detached), "partition change");
            store.views().published(state);
            tellOwnChange();
            markAddedViews(registrations, txn);
        } catch (final IOException e) {
            final CdbException failure = new CdbException("cannot convert partitions [table=" + def.name()
                    + ", action=" + action + ", txn=" + txn + ", error=" + e.getMessage() + ']', e);
            unstage(txn, written, failure);
            logFailure("partition " + action, txn, failure);
            throw failure;
        } catch (final RuntimeException e) {
            unstage(txn, written, e);
            logFailure("partition " + action, txn, e);
            throw e;
        } catch (final Error e) {
            if (action == PartitionAction.ATTACH) {
                // Attach can leave a symbol dictionary half-written, even if cleanup also runs out of memory.
                state.poison();
            }
            unstage(txn, written, e);
            logFailure("partition " + action, txn, e);
            throw e;
        } finally {
            // as a direct commit's write: counted as admitted once written, or failed
            store.landed(attachBytes);
            store.applyQueued(attachBytes);
        }
        final int count = PartitionReader.countPartitions(moved);
        LOG.log(System.Logger.Level.INFO, "changed partition membership [table=" + def.name() + ", action=" + action
                + ", count=" + count + ", txn=" + txn + ']');
        return count;
    }

    // a view's rows come from its query alone: only a partition it detached itself holds such rows
    private void checkDetached(final long[] starts, final long[] detached) {
        for (final long start : starts) {
            if (Arrays.binarySearch(detached, start) < 0) {
                throw new CdbException("refuse to attach a partition the materialized view did not detach [view="
                        + def.name() + ", partition=" + TableFiles.partitionName(start, def.partitionBy()) + ']', -1);
            }
        }
    }

    // the partitions a view lost or got back were marked before the commit held: its listener is told again now
    private void tellOwnChange() {
        if (def.view() != null && !isViewWrite()) {
            store.views().markOwn(def.name(), TimeSpans.NONE);
        }
    }

    // tells the views of the partitions whose rows a membership change takes from the table's readers or gives back
    private void markMoved(
            final PartitionAction action,
            final List<Version> moved,
            final List<Version> attached,
            final long txn
    ) {
        final Views views = store.views();
        final boolean read = views.areReading(state);
        if (!read && def.view() == null) {
            return;
        }
        final boolean back = action == PartitionAction.ATTACH;
        for (final Version v : moved) {
            if (!back && !attached.contains(v)) {
                // detached before: no reader had its rows
                continue;
            }
            final TimeSpans spans = timeOf(v.lowerBound());
            if (read && back) {
                views.broughtBack(state, spans, txn);
            } else if (read) {
                views.removed(state, timeOfRows(v), txn);
            }
            if (def.view() != null) {
                views.markOwn(def.name(), spans);
            }
        }
    }

    /**
     * Commits the partitions at {@code starts} compressed, or as plain column files again, each where it was; those
     * that are so already, or are kept as Parquet, are left out. Returns the number changed.
     */
    private long changeFormatHeld(final PartitionAction action, final long[] starts,
            final TableState.Snapshot current) {
        final boolean compress = action == PartitionAction.COMPRESS;
        final long txn = current.txn() + 1L;
        final List<Version> attached = new ArrayList<>(current.partitions());
        final List<Version> detached = new ArrayList<>(current.detached());
        long bytes = 0L;
        final List<Version> changing = new ArrayList<>();
        for (final Version v : current.orderedVersions()) {
            if (changesFormat(v, compress, starts)) {
                changing.add(v);
                bytes += v.plainBytes();
            }
        }
        if (changing.isEmpty()) {
            return 0L;
        }
        final int count = PartitionReader.countPartitions(changing);
        // plain files take more than those they replace; compressed ones less, so writing them is not refused for want
        // of the room it makes
        final long growth = compress ? 0L : bytes;
        if (growth > 0L) {
            store.admitGrowth(def.name(), 0L, growth);
        }
        final List<Path> written = new ArrayList<>(changing.size());
        try {
            for (final List<Version> versions : List.of(attached, detached)) {
                for (int i = 0; i < versions.size(); i++) {
                    final Version v = versions.get(i);
                    if (changesFormat(v, compress, starts)) {
                        final Path dir = newFolder(v.lowerBound(), txn, written);
                        if (compress) {
                            ColumnPacker.compress(dir, def, v);
                        } else {
                            ColumnPacker.decompress(dir, def, v);
                        }
                        versions.set(i, open(dir, v, compress));
                    }
                }
            }
            stage(written);
            commitMembership(new TableState.Snapshot(txn, def, attached, detached), "partition change");
        } catch (final IOException e) {
            final CdbException failure = new CdbException("cannot convert partitions [table=" + def.name()
                    + ", action=" + action + ", txn=" + txn + ", error=" + e.getMessage() + ']', e);
            unstage(txn, written, failure);
            logFailure("partition " + action, txn, failure);
            throw failure;
        } catch (final RuntimeException | Error e) {
            unstage(txn, written, e);
            logFailure("partition " + action, txn, e);
            throw e;
        } finally {
            store.landed(growth);
            store.applyQueued(growth);
        }
        LOG.log(System.Logger.Level.INFO, "changed partition format [table=" + def.name() + ", action=" + action
                + ", count=" + count + ", plainBytes=" + bytes + ", txn=" + txn + ']');
        return count;
    }

    /**
     * Commits the partition {@code v}, attached and not the newest, as the compressed files in {@code prepared}, made
     * from it and forced, which the new version shares; false, nothing changed, when the table no longer has {@code v}
     * there, or is no longer defined with compression. A {@code _txn} that cannot be written leaves the table as it
     * was, taking commits: no statement asked for this one. The writer has nothing pending.
     */
    boolean adoptCompressed(final Version v, final Path prepared) throws IOException {
        checkOpen();
        if (state.poisoned() || state.suspended()) {
            throw state.failedCommit();
        }
        if (!def.compressed()) {
            return false;
        }
        state.applyLock.lock();
        try {
            applyBeforeCheckpoint();
            final TableState.Snapshot current = committed();
            final List<Version> attached = new ArrayList<>(current.partitions());
            final int at = attached.indexOf(v);
            if (at < 0 || v.lowerBound() == attached.getLast().lowerBound()) {
                return false;
            }
            final long txn = current.txn() + 1L;
            final List<Path> written = new ArrayList<>(1);
            try {
                final Path dir = newFolder(v.lowerBound(), txn, written);
                try (final DirectoryStream<Path> files = Files.newDirectoryStream(prepared)) {
                    for (final Path file : files) {
                        StoreFiles.link(file, dir.resolve(file.getFileName()));
                    }
                }
                attached.set(at, open(dir, v, true));
                stage(written);
                commitMembership(new TableState.Snapshot(txn, def, attached, current.detached()),
                        "partition compression", true);
            } catch (final IOException | RuntimeException | Error e) {
                unstage(txn, written, e);
                throw e;
            }
            LOG.log(System.Logger.Level.INFO, "compressed partition [table=" + def.name() + ", folder="
                    + attached.get(at).folder + ", rows=" + v.rowCount() + ", plainBytes=" + v.plainBytes()
                    + ", bytes=" + attached.get(at).mappedBytes() + ", txn=" + txn + ']');
            return true;
        } finally {
            state.applyLock.unlock();
        }
    }

    private static boolean changesFormat(final Version v, final boolean compress, final long[] starts) {
        return !v.isParquet() && v.packed != compress && Arrays.binarySearch(starts, v.lowerBound()) >= 0;
    }

    // the version in dir that holds old's rows, compressed or not. dir may share old's files, so what keeps old from
    // being appended to keeps dir too
    private Version open(final Path dir, final Version old, final boolean packed) {
        if (state.torn().contains(old.folder)) {
            state.torn().add(dir.getFileName().toString());
        }
        return packed
                ? Version.openPacked(dir, def, old.rowCount(), state.symbols(), -1, state.mappings)
                : Version.open(dir, def, old.rowCount(), state.symbols(), state.mappings);
    }

    private void commitMembership(final TableState.Snapshot next, final String operation) {
        commitMembership(next, operation, false);
    }

    // checkpoints next, a change of partition membership, and publishes it; the detached ranges follow the rename.
    // background: no statement asked for it, as directCheckpoint takes it
    private void commitMembership(final TableState.Snapshot next, final String operation, final boolean background) {
        final long txn = next.txn();
        final long[] nextDetachedStarts = partitionStarts(next.detached());
        final IOException failedForce;
        try {
            failedForce = directCheckpoint(next, operation, WriteFrames.SERIAL, background);
        } catch (final IOException e) {
            throw commitFailure("cannot commit partition membership", txn, e);
        } catch (final Error e) {
            // the table's state may be half-written: refused until the store is opened again; the caller logs it
            state.poison();
            throw e;
        } finally {
            if (state.checkpointMoved(txn)) {
                detachedStarts = nextDetachedStarts;
            }
        }
        if (failedForce != null) {
            throw new CommitInDoubtException(
                    commitFailureMessage("partition membership commit in doubt", txn, failedForce), failedForce);
        }
    }

    /**
     * Moves the versions of {@code from} whose lower bound is in {@code starts} into {@code moved}; with
     * {@code nativeOnly}, only those kept in column files.
     */
    private static void take(final List<Version> from, final long[] starts, final List<Version> moved,
            final boolean nativeOnly) {
        from.removeIf(v -> {
            if (Arrays.binarySearch(starts, v.lowerBound()) < 0 || nativeOnly && v.isParquet()) {
                return false;
            }
            moved.add(v);
            return true;
        });
    }

    /**
     * The new versions, at transaction {@code txn}, of the partitions {@code moved} changes into: for
     * {@link PartitionAction#DETACH_PARQUET} each as one Parquet file, for {@link PartitionAction#ATTACH} each kept
     * as Parquet back in column files, the others as they are. Each new folder is added to {@code written} as soon as
     * it exists, written whole before the checkpoint; the caller deletes them if the change fails before its rename.
     */
    private List<Version> convert(final PartitionAction action, final List<Version> moved, final long txn,
            final List<Path> written) throws IOException {
        final List<Version> out = new ArrayList<>(moved.size());
        if (action == PartitionAction.DETACH_PARQUET) {
            int end;
            for (int i = 0; i < moved.size(); i = end) {
                end = PartitionReader.partsEnd(moved, i);
                out.add(end == i + 1 ? toParquet(moved.get(i), txn, written)
                        : joinedToParquet(moved.subList(i, end), txn, written));
            }
            return out;
        }
        for (final Version v : moved) {
            out.add(v.isParquet() ? toNative(v, txn, written) : v);
        }
        return out;
    }

    // a membership change that failed: the table is left as it was unless the log says it was poisoned, an error then
    private void logFailure(final String operation, final long txn, final Throwable failure) {
        final System.Logger.Level level = state.poisoned() ? System.Logger.Level.ERROR : System.Logger.Level.WARNING;
        StoreDiagnostics.log(LOG, level, "failed " + operation + " [table="
                + StoreDiagnostics.printable(def.name()) + ", txn=" + txn
                + ", movedTxn=" + state.checkpointMoved(txn) + ", poisoned=" + state.poisoned() + ']', failure);
    }

    // the folders a change wrote, named to the checkpoint, which forces their files and entries
    private void stage(final List<Path> written) {
        for (final Path dir : written) {
            final String folder = dir.getFileName().toString();
            state.created().add(folder);
            state.written().add(folder);
        }
    }

    /**
     * Deletes the folders a failed change wrote, unless its {@code _txn} rename succeeded and names them; each
     * failure to delete is added to {@code failure}, and the next open deletes any left.
     */
    private void unstage(final long txn, final List<Path> written, final Throwable failure) {
        if (state.checkpointMoved(txn)) {
            return;
        }
        store.views().retract(state, txn);
        for (final Path dir : written) {
            final String folder = dir.getFileName().toString();
            state.created().remove(folder);
            state.written().remove(folder);
            try {
                StoreFiles.deleteFolder(dir);
            } catch (final IOException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
        }
    }

    // the parts of one partition as one Parquet file, joined first in a folder that is gone when this returns, or is
    // left in written for the caller to delete
    private Version joinedToParquet(final List<Version> parts, final long txn, final List<Path> written)
            throws IOException {
        final Path dir = newFolder(parts.getFirst().lowerBound(), txn, written);
        final int[] none = new int[0];
        Version joined = null;
        final Version parquet;
        try {
            for (final Version part : parts) {
                // the pending block has no rows here, only the columns' types
                final PartitionRewrite plan =
                        PartitionRewrite.of(def, state.symbols(), part, 0L, pending, none, none);
                if (joined == null) {
                    plan.writeSlice(dir, def, 0L, plan.rowCount());
                    joined = Version.open(dir, def, plan.rowCount(), state.symbols(), state.mappings);
                } else {
                    plan.appendSlice(joined, def, 0L, plan.rowCount());
                    final Version longer = Version.appended(joined, def, joined.rowCount() + plan.rowCount(),
                            state.symbols(), state.mappings);
                    joined.unmap();
                    joined = longer;
                }
            }
            parquet = toParquet(joined, txn, written);
        } finally {
            if (joined != null) {
                joined.unmap();
            }
        }
        StoreFiles.deleteFolder(dir);
        written.remove(dir);
        return parquet;
    }

    // v, a native version, written as one Parquet file in a new folder, which joins written once it exists
    private Version toParquet(final Version v, final long txn, final List<Path> written) throws IOException {
        final Path dir = newFolder(v.lowerBound(), txn, written);
        final Path file = dir.resolve(TableFiles.PARQUET_FILE);
        ParquetFormats.installed().write(file, def, v);
        StoreFiles.adopt(file);
        StoreFiles.force(file);
        LOG.log(System.Logger.Level.INFO, "wrote Parquet partition [table=" + def.name() + ", folder="
                + dir.getFileName() + ", rows=" + v.rowCount() + ", txn=" + txn + ']');
        return Version.parquet(dir, def, v.rowCount(), v.minTimestamp(), v.maxTimestamp(), def.columns().size(),
                state.mappings);
    }

    // p, a Parquet version, written back as column files in a new folder, which joins written once it exists
    private Version toNative(final Version p, final long txn, final List<Path> written) throws IOException {
        final Path dir = newFolder(p.lowerBound(), txn, written);
        try (final ParquetFormat.Rows rows = ParquetFormats.installed().open(p.parquetFile, def, p.lowerBound(),
                p.rowCount(), p.minTimestamp(), p.maxTimestamp(), ParquetPartition.Origin.CDB)) {
            if (rows.columnCount() != p.fileColumns) {
                throw new CdbException("refuse Parquet partition whose columns differ from its record [table="
                        + def.name() + ", folder=" + p.folder + ", columns=" + rows.columnCount() + ", expected="
                        + p.fileColumns + ']', -1);
            }
            ParquetInflate.write(dir, def, state.symbols(), rows, p.rowCount(), store.textLimitBytes,
                    symbolsFull ? store.symbolBudget : null);
        }
        final Version v = Version.open(dir, def, p.rowCount(), state.symbols(), def.columns().size(),
                state.mappings);
        if (v.minTimestamp() != p.minTimestamp() || v.maxTimestamp() != p.maxTimestamp()) {
            v.unmap();
            throw new CdbException("refuse Parquet partition whose rows leave its recorded range [table=" + def.name()
                    + ", folder=" + p.folder + ", min=" + v.minTimestamp() + ", max=" + v.maxTimestamp() + ']', -1);
        }
        LOG.log(System.Logger.Level.INFO, "restored Parquet partition to column files [table=" + def.name()
                + ", folder=" + dir.getFileName() + ", rows=" + p.rowCount() + ", txn=" + txn + ']');
        return v;
    }

    // a new, empty version folder of the partition at lowerBound for transaction txn, added to written
    private Path newFolder(final long lowerBound, final long txn, final List<Path> written) throws IOException {
        int part = 0;
        Path dir = state.dir.resolve(TableFiles.folder(lowerBound, def.partitionBy(), txn));
        while (written.contains(dir)) {
            part++;
            dir = state.dir.resolve(TableFiles.folder(lowerBound, def.partitionBy(), txn, part));
        }
        // a folder of this name is an orphan of a change that crashed before naming it in _txn
        StoreFiles.deleteFolder(dir);
        StoreFiles.createFolder(dir);
        written.add(dir);
        return dir;
    }

    private static long[] partitionStarts(final List<Version> partitions) {
        if (partitions.isEmpty()) {
            return NO_DETACHED_STARTS;
        }
        final long[] starts = new long[partitions.size()];
        for (int i = 0; i < starts.length; i++) {
            starts[i] = partitions.get(i).lowerBound();
        }
        return starts;
    }

    @Override
    public void commit() {
        commit(WriteFrames.SERIAL);
    }

    @Override
    public void commit(final WriteFrames frames) {
        checkOpen();
        if (inRow) {
            throw new CdbException("refuse commit inside a row [table=" + def.name() + ']', -1);
        }
        final boolean defChanged = def != committedDef;
        if (nothingPending()) {
            deleting = false;
            return;
        }
        if (!replacements.isEmpty() && pending.size > 0) {
            throw new CdbException("refuse rows appended after a column replacement [table=" + def.name() + ']', -1);
        }
        if (relinks() && pending.size > 0 && !truncated) {
            throw new CdbException("refuse rows with a column drop or rename that keeps the rows [table=" + def.name()
                    + ']', -1);
        }
        if (replay) {
            // the applier publishes the commits a poisoned table answered before its poison: they are in the log
            write(replayTxn, false, WriteFrames.SERIAL);
            return;
        }
        checkViewWrite(defChanged);
        if (state.poisoned() || state.suspended()) {
            throw state.failedCommit();
        }
        // definition changes stay off the log: rare, and a checkpoint writes _meta before the _txn that needs it; a
        // truncate and a partition drop are checkpoints too, so no record left in the log can bring a dropped row back;
        // a view's rows too: what they reflect is held by no log, so they are durable before it is taken as stored
        final boolean logged = pending.size < store.directRows && !defChanged && !truncated && dropCount == 0
                && replacements.isEmpty() && def.view() == null && !logBytesAtLeast(store.checkpointBytes);
        final long applyBytes = admit(logged);
        if (logged) {
            try {
                logged(applyBytes);
            } finally {
                // queued by now, or never to be: the queue counts them from here
                store.applyQueued(applyBytes);
            }
            deleting = false;
            return;
        }
        // as in log: an interrupt would close a channel mid-write or mid-force
        final boolean interrupted = Thread.interrupted();
        state.applyLock.lock();
        try {
            applyBeforeCheckpoint();
            final long txn = committed().txn() + 1L;
            if (sources != null) {
                if (schemaCheck >= 0 && !truncated) {
                    checkCommittedJson(committed().partitions(), schemaCheck);
                }
                ticket = writeColumnChange(txn);
                schemaCheck = -1;
            } else {
                // a checkpoint that held made it durable; one whose folder force failed left it in doubt
                ticket = directTicket(txn, write(txn, true, frames));
            }
        } finally {
            state.applyLock.unlock();
            // written, or never to be: counted as admitted from here, so a walk that began before the files landed
            // takes nothing off for them; a failed write's files count until the next walk
            store.landed(applyBytes);
            store.applyQueued(applyBytes);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Refuses any change of a materialised view's rows but by the view itself, and any of its columns. Dropping its
     * partitions and its other options are left to who asks: what is dropped is computed again.
     */
    private void checkViewWrite(final boolean defChanged) {
        if (def.view() == null || isViewWrite()) {
            return;
        }
        if (pending.size > 0 || truncated || deleting || !replacements.isEmpty()) {
            throw new CdbException("refuse to write rows of a materialized view, its query gives them [view="
                    + def.name() + ']', -1);
        }
        if (defChanged && !def.columns().equals(committedDef.columns())) {
            throw new CdbException("refuse to change columns of a materialized view, its query gives them [view="
                    + def.name() + ']', -1);
        }
    }

    // true when the caller stores the rows of the view this table is of
    private boolean isViewWrite() {
        return Store.VIEW_WRITE.isBound() && TableState.key(Store.VIEW_WRITE.get()).equals(state.key);
    }

    /**
     * Tells the views that read the table what transaction {@code txn} changes, before it can be read: the time of its
     * rows and of each partition it replaces, and apart from them the partitions it only drops.
     */
    private void markViews(final long txn) {
        final Views views = store.views();
        final boolean drops = !truncated && dropCount > 0;
        if (drops && def.view() != null && !isViewWrite()) {
            for (final Version v : committed().partitions()) {
                if (dropped(v.lowerBound())) {
                    views.markOwn(def.name(), timeOf(v.lowerBound()));
                }
            }
        }
        if (!views.areReading(state)) {
            return;
        }
        if (truncated || pending.size > 0 && def.timestampIndex() < 0) {
            views.committed(state, TimeSpans.ALL, txn);
            markBroughtBack(txn);
            return;
        }
        if (pending.size > 0) {
            final int ts = def.timestampIndex();
            long min = Long.MAX_VALUE;
            long max = Long.MIN_VALUE;
            for (int r = 0; r < pending.size; r++) {
                final long t = pending.getLong(ts, r);
                min = Math.min(min, t);
                max = Math.max(max, t);
            }
            // a time between two microseconds touches both
            views.committed(state, TimeSpans.of(def.timestampMicros(min),
                    def.timestampMicros(max) + (def.hasNanosecondTimestamp() ? 1L : 0L)), txn);
            markBroughtBack(txn);
        }
        for (final Replacement replacement : replacements) {
            views.committed(state, timeOf(replacement.lowerBound()), txn);
        }
        if (drops) {
            // a DELETE, or rows given in place of others, leaves the time to be computed again; a drop alone does not
            final boolean gone = !deleting && pending.size == 0;
            for (final Version v : committed().partitions()) {
                if (dropped(v.lowerBound())) {
                    if (gone) {
                        views.removed(state, timeOfRows(v), txn);
                    } else {
                        views.committed(state, timeOf(v.lowerBound()), txn);
                    }
                }
            }
        }
    }

    /**
     * Tells the views of the partitions taken away before that transaction {@code txn} writes rows into: their time is
     * computed again, from the rows there are now. Told as the commit is logged, not as it is applied: a refresh in
     * between must not take that time as gone. A row the table's TTL lets expire in its own commit brings nothing back.
     */
    private void markBroughtBack(final long txn) {
        final Views views = store.views();
        final TimeSpans removed = views.removed(state);
        if (removed.isEmpty() || pending.size == 0) {
            return;
        }
        final int ts = def.timestampIndex();
        if (ts < 0 || def.partitionBy() == PartitionBy.NONE) {
            views.broughtBack(state, TimeSpans.ALL, txn);
            return;
        }
        // the start of each run of rows of one partition: one a run for rows in time order
        long[] starts = new long[8];
        int runs = 0;
        long from = 0L;
        long to = Long.MIN_VALUE;
        long newest = Long.MIN_VALUE;
        for (int r = 0; r < pending.size; r++) {
            final long t = pending.getLong(ts, r);
            newest = Math.max(newest, t);
            final long micros = def.timestampMicros(t);
            if (micros < from || micros >= to) {
                from = Retention.floor(micros, def.partitionBy());
                to = Retention.next(from, def.partitionBy());
                if (runs == starts.length) {
                    starts = Arrays.copyOf(starts, Math.max(runs + 1, (int) Math.min(pending.size, runs * 2L)));
                }
                starts[runs++] = from;
            }
        }
        if (!truncated) {
            for (final Version v : committed().partitions()) {
                newest = dropped(v.lowerBound()) ? newest : Math.max(newest, v.maxTimestamp());
            }
        }
        final long referenceMicros = Retention.referenceMicros(def.timestampMicros(newest));
        Arrays.sort(starts, 0, runs);
        for (int i = 0; i < runs; i++) {
            if (i > 0 && starts[i] == starts[i - 1]
                    || Retention.expired(starts[i], def.partitionBy(), def.ttlMicrosOrMonths(), referenceMicros)) {
                continue;
            }
            final TimeSpans spans = timeOf(starts[i]);
            if (!removed.intersect(spans).isEmpty()) {
                views.broughtBack(state, spans, txn);
            }
        }
    }

    /** The time a partition covers, both ends included. */
    private TimeSpans timeOf(final long lowerBound) {
        return def.partitionBy() == PartitionBy.NONE ? TimeSpans.ALL
                : TimeSpans.of(lowerBound, Retention.next(lowerBound, def.partitionBy()) - 1L);
    }

    /**
     * The time from a partition's first row to its last: a bucket that reaches into the partition and holds none of its
     * rows loses nothing with it.
     */
    private TimeSpans timeOfRows(final Version v) {
        return def.timestampIndex() < 0 ? TimeSpans.ALL
                : TimeSpans.of(def.timestampMicros(v.minTimestamp()), def.timestampMicros(v.maxTimestamp()));
    }

    /**
     * Marks all of the table's time when a view was added since {@code registrations} was read: it may have begun its
     * first refresh before transaction {@code txn} could be read, which was not marked for it.
     */
    private void markAddedViews(final long registrations, final long txn) {
        final Views views = store.views();
        if (views.registrations() != registrations && views.areReading(state)) {
            views.committed(state, TimeSpans.ALL, txn);
        }
    }

    // The writer holds the apply lock. A force can fail while it waits for that lock. An apply-only suspension
    // can still be drained here, but retrying a failed force could take it for good and cut the WAL.
    private void applyBeforeCheckpoint() {
        committed();
        if (state.poisoned()) {
            throw state.failedCommit();
        }
        store.applier().applyAllHeld(state, false);
    }

    // Runs under the writer lease and apply lock, after all earlier WAL transactions become visible.
    private void checkCommittedJson(final List<Version> partitions, final int c) {
        final ColumnDef column = def.columns().get(c);
        final Json scanner = new Json();
        final Vector values = Vector.of(CdbType.JSON, INITIAL_ROWS);
        for (final Version partition : partitions) {
            if (dropped(partition.lowerBound())) {
                continue;
            }
            for (long from = 0L; from < partition.rowCount(); from += values.capacity()) {
                final int count = (int) Math.min(values.capacity(), partition.rowCount() - from);
                values.clear();
                partition.read(c, from, count, values, 0);
                for (int r = 0; r < count; r++) {
                    final byte[] bytes = values.utf8(r);
                    if (bytes == null) {
                        continue;
                    }
                    final int start = values.utf8Start(r);
                    final String violation = column.schema().violation(scanner, bytes, start,
                            start + values.utf8Length(r));
                    if (violation != null) {
                        throw new CdbException("refuse existing JSON schema violation [table=" + def.name()
                                + ", column=" + column.name() + ", partition=" + partition.folder + ", row="
                                + (from + r) + ", violation=" + violation + ']', -1);
                    }
                }
            }
        }
    }

    /**
     * Writes a column drop, rename or schema change as direct commit {@code txn}, the apply lock held and the queue
     * applied. The checkpoint writes {@code _meta} before {@code _txn}. Column counts alone cannot recover the old
     * definition after any of these changes. The writer forces {@code _meta.prev} first so an open that finds
     * {@code _txn} short of {@code txn} can restore the old definition. The dictionaries follow the
     * columns' names: a kept column keeps its own, a renamed one gets a file of its new name, holding the old one's
     * values under the same keys when the rows keep their files, else empty; those the
     * change leaves behind are deleted once its {@code _txn} holds. A failure moves the old definition back, in memory
     * and on disk. A failed force of the checkpoint refuses further commits until the store is opened again, even when
     * the old definition is back; so does a failure to move it back.
     */
    private ForceTicket writeColumnChange(final long txn) {
        final Path metaFile = state.dir.resolve(TableFiles.META);
        final Path prevFile = state.dir.resolve(TableFiles.META_PREV);
        final String before;
        final List<SymbolTable> next = new ArrayList<>(def.columns().size());
        try {
            before = StoreFiles.readText(metaFile);
            final IOException failedForce = StoreFiles.replaceText(prevFile,
                    TableFiles.encodePrev(new TableFiles.Prev(txn, before)));
            if (failedForce != null) {
                throw failedForce;
            }
            final List<SymbolTable> committedSymbols = state.symbols();
            for (int n = 0; n < sources.length; n++) {
                final ColumnDef column = def.columns().get(n);
                if (column.type() != CdbType.SYMBOL) {
                    next.add(null);
                } else if (committedDef.columns().get(sources[n]).name().equals(column.name())) {
                    next.add(committedSymbols.get(sources[n]));
                } else {
                    // a file of that name is an orphan: a failed change's, or a dropped column's of another case
                    final Path file = state.dir.resolve(column.name() + ".sym");
                    StoreFiles.delete(file);
                    // it shares its values with the one it replaces, and counts in the store's budget once that one
                    // does not (settle)
                    final SymbolTable renamed = SymbolTable.open(file, -1L, new SymbolBudget());
                    next.add(renamed);
                    if (!truncated) {
                        // the rows keep their files, so their keys: the values go to the new name in key order,
                        // the checkpoint's sync writing them
                        final SymbolTable kept = committedSymbols.get(sources[n]);
                        final String[] values = kept.values();
                        for (int key = 0; key < kept.size(); key++) {
                            renamed.intern(values[key]);
                        }
                    }
                }
            }
        } catch (final IOException e) {
            closeOthers(next, state.symbols());
            throw logCommitFailure(commitFailure(txn, e));
        } catch (final RuntimeException | Error e) {
            closeOthers(next, state.symbols());
            throw e;
        }
        final List<SymbolTable> replaced = state.replaceSymbols(next);
        final IOException failedForce;
        try {
            failedForce = write(txn, true, WriteFrames.SERIAL);
        } catch (final RuntimeException e) {
            if (!state.checkpointMoved(txn)) {
                state.replaceSymbols(replaced);
                closeOthers(next, replaced);
                undoColumnChange(metaFile, before, prevFile, next, replaced, e);
            } else {
                settle(replaced, next);
            }
            if (e instanceof CdbException failure) {
                throw logCommitFailure(failure);
            }
            throw e;
        } catch (final Error e) {
            // the table takes no more commits; what it holds is the new dictionaries
            settle(replaced, next);
            throw e;
        }
        sources = null;
        settle(replaced, next);
        if (failedForce != null) {
            // _txn may hold either transaction after a power cut: the next open decides with _meta.prev, and both
            // definitions' dictionaries stay
            return directTicket(txn, failedForce);
        }
        for (final SymbolTable symbols : replaced) {
            if (symbols != null && !next.contains(symbols)) {
                deleteLeftover(symbols.file());
            }
        }
        deleteLeftover(prevFile);
        return ForceTicket.DONE;
    }

    // the dictionaries of next are the table's now: those it replaced stop counting, and each of them counts
    private void settle(final List<SymbolTable> replaced, final List<SymbolTable> next) {
        closeOthers(replaced, next);
        for (final SymbolTable dictionary : next) {
            if (dictionary != null) {
                dictionary.countIn(store.symbolBudget);
            }
        }
    }

    // closes the dictionaries that kept does not hold, so their values stop counting
    private static void closeOthers(final List<SymbolTable> symbols, final List<SymbolTable> kept) {
        for (final SymbolTable dictionary : symbols) {
            if (dictionary != null && !kept.contains(dictionary)) {
                dictionary.close();
            }
        }
    }

    // a failed column change: _meta back to before, _meta.prev and the new dictionaries' files deleted
    private void undoColumnChange(final Path metaFile, final String before, final Path prevFile,
            final List<SymbolTable> next, final List<SymbolTable> replaced, final RuntimeException failure) {
        try {
            final IOException failedForce = StoreFiles.replaceText(metaFile, before);
            if (failedForce != null) {
                throw failedForce;
            }
            StoreFiles.delete(prevFile);
        } catch (final IOException | RuntimeException e) {
            // the next open still moves _meta.prev back; this process cannot checkpoint the old definition again
            state.poison();
            failure.addSuppressed(new CdbException("refuse further commits, a failed column change left its definition"
                    + " [table=" + StoreDiagnostics.printable(def.name()) + ']', e));
        }
        for (final SymbolTable symbols : next) {
            if (symbols != null && !replaced.contains(symbols)) {
                try {
                    StoreFiles.delete(symbols.file());
                } catch (final IOException | RuntimeException e) {
                    if (e != failure) {
                        failure.addSuppressed(e);
                    }
                }
            }
        }
    }

    // a file a held column change left: the next open deletes it when this cannot
    private void deleteLeftover(final Path file) {
        try {
            StoreFiles.delete(file);
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot delete file a column change left [table=" + def.name()
                    + ", file=" + file + ", cause=" + StoreDiagnostics.cause(e) + ']');
        }
    }

    /**
     * Commits the pending rows as transaction {@code txn}, in replay mode, the caller holding the table's apply lock:
     * the applier's batch of queued commits.
     */
    void commitAs(final long txn) {
        replayTxn = txn;
        commit();
    }

    /**
     * Adds {@code rows}, in this writer's columns, after the pending rows: a queued commit of the applier's batch. The
     * rows are copied: {@code rows} stays its caller's to close.
     */
    void addRows(final RowBlock rows) {
        checkOpen();
        final int n = pending.size + rows.size;
        if (n > capacity) {
            if (capacity > Integer.MAX_VALUE / 2) {
                throw new CdbException("refuse pending rows over capacity [table=" + def.name() + ", rows=" + n + ']',
                        -1);
            }
            replacePending(Math.max(n, capacity * 2));
        }
        pending.copyRows(rows, 0, pending.size, rows.size);
        pending.size = n;
    }

    /**
     * A logged commit: appends the pending rows to the log as the next transaction, then queues them for the applier;
     * answered once this returns, visible once applied. Durable by then under the force per commit; under the timed
     * force the record is written unforced, the forcer told, and {@link #ticket()} waits for its force.
     */
    private void logged(final long applyBytes) {
        checkApplicable();
        store.views().storeRecovered(state);
        final long txn = state.loggedTxn() + 1L;
        final long registrations = store.views().registrations();
        final LogForcer forcer = store.forcer();
        final long bytes = heapBytes();
        // copied before the record is written, so memory running out here leaves no record; the queue owns the copy
        // once enqueued: the applier closes it once its batch is published
        final RowBlock queued = resize(pending, def.columns(), capacity, pending.size);
        final ForceTicket answered;
        try {
            answered = log(txn, forcer);
        } catch (final IOException e) {
            queued.close();
            throw logCommitFailure(commitFailure(txn, e));
        } catch (final RuntimeException | Error e) {
            queued.close();
            throw e;
        }
        final TableState.Queued commit;
        try {
            store.beforeEnqueue.run();
            if (forcer != null) {
                forcer.dirty(state);
            }
            // before the queue takes it, which is when a refresh can count on it
            markViews(txn);
            commit = new TableState.Queued(txn, queued, System.nanoTime(), bytes, applyBytes);
        } catch (final RuntimeException | Error e) {
            queued.close();
            retract(txn, e);
            throw e;
        }
        final boolean onBudget;
        try {
            onBudget = state.enqueue(commit);
        } catch (final RuntimeException e) {
            queued.close();
            retract(txn, e);
            throw e;
        } catch (final Error e) {
            // the queue may hold the commit or not: nothing more is accepted on top of it, and the copy is left to it
            state.poison();
            retract(txn, e);
            throw e;
        }
        markAddedViews(registrations, txn);
        pending.clear();
        ticket = answered;
        // a suspend that came between the writer's check and the queue already took the table off the budget
        store.applier().committed(state, onBudget ? bytes : 0L);
        // the commit is logged and queued from here: a failure of this hook leaves it to the applier
        store.afterWalForce.run();
        if (store.applyOnCommit) {
            store.applyNow(state);
        }
    }

    /**
     * Refuses, before it is logged and answered, a commit the applier could refuse: rows over an {@code int}, or text,
     * arrays or BINARY values over 2 GB in one partition. Conservative: the largest partition's committed rows and
     * values, plus every queued commit's (text at 3 UTF-8 bytes a char, bounded by 1.5 times their heap estimate), plus
     * this commit's, as if all fell in one partition.
     */
    private void checkApplicable() {
        // a close racing past this check is refused when the commit queues
        final TableState.Snapshot current = committed();
        final List<ColumnDef> columns = def.columns();
        final int committedColumns = current.def().columns().size();
        long rows = 0L;
        final long[] values = new long[columns.size()];
        final List<Version> partitions = current.partitions();
        int end;
        for (int i = 0; i < partitions.size(); i = end) {
            end = PartitionReader.partsEnd(partitions, i);
            final List<Version> parts = partitions.subList(i, end);
            rows = Math.max(rows, rowCount(parts));
            for (int c = 0; c < committedColumns; c++) {
                if (columns.get(c).type().isVariable()) {
                    values[c] = Math.max(values[c], dataBytes(parts, c));
                }
            }
        }
        final long queuedValues = state.queuedBytes() * 3L / 2L;
        rows += state.queuedRows() + pending.size;
        if (rows > Integer.MAX_VALUE) {
            throw new CdbException("refuse commit over a partition's row capacity [table=" + def.name() + ", rows="
                    + rows + ", limit=" + Integer.MAX_VALUE + ']', -1);
        }
        for (int c = 0; c < columns.size(); c++) {
            final CdbType type = columns.get(c).type();
            if (!type.isVariable()) {
                continue;
            }
            long bytes = values[c] + queuedValues;
            for (int r = 0; r < pending.size; r++) {
                bytes += pending.valueBytesAtMost(c, r);
            }
            if (bytes >= store.textLimitBytes) {
                throw new CdbException("refuse commit over a partition's " + TableFiles.valueName(type)
                        + " capacity [table=" + def.name() + ", column=" + columns.get(c).name() + ", bytes=" + bytes
                        + ", limit=" + store.textLimitBytes + ']', -1);
            }
        }
    }

    private static long rowCount(final List<Version> parts) {
        long rows = 0L;
        for (final Version part : parts) {
            rows += part.rowCount();
        }
        return rows;
    }

    private static long dataBytes(final List<Version> parts, final int column) {
        long bytes = 0L;
        for (final Version part : parts) {
            bytes += part.dataBytes(column);
        }
        return bytes;
    }

    // called with the apply lock held, or by the recovery: writes the pending rows as transaction txn and publishes it,
    // named by a checkpoint when direct; returns the folder force failure if that checkpoint left the commit in doubt
    private IOException write(final long txn, final boolean direct, final WriteFrames frames) {
        final TableState.Snapshot current = committed();
        final long registrations = store.views().registrations();
        // the applier's commits were marked as they were logged; the recovery's are past what the table knows of
        if (direct || txn > state.loggedTxn()) {
            markViews(txn);
        }
        // versions in new folders, and versions of a committed folder its rows were appended to
        final List<Version> written = new ArrayList<>();
        final List<Version> appended = new ArrayList<>();
        final List<Version> next = new ArrayList<>(truncated ? List.of() : current.partitions());
        if (dropCount > 0) {
            // before the pending rows are written: a row appended after the drop starts its partition again
            next.removeIf(v -> dropped(v.lowerBound()));
        }
        final TableState.Snapshot snapshot;
        final IOException failedForce;
        try {
            if (!truncated && relinks()) {
                relink(txn, next, written);
            }
            replace(txn, next, written);
            if (pending.size > 0) {
                writePartitions(txn, next, written, appended, frames);
            }
            expire(txn, next, written, appended);
            state.wrote(written, true);
            state.wrote(appended, false);
            snapshot = new TableState.Snapshot(txn, def, next, current.detached());
            failedForce = direct ? directCheckpoint(snapshot, "commit", frames, false) : null;
        } catch (final IOException | RuntimeException e) {
            final CdbException failure = commitFailure(txn, e);
            if (!direct || !state.checkpointMoved(txn)) {
                drop(written, appended, failure);
                store.views().retract(state, txn);
            }
            // The column change still needs to restore its definition before it can log the failure.
            throw sources == null ? logCommitFailure(failure) : failure;
        } catch (final Error e) {
            poisonAfterWriteError("commit", txn, e);
            if (!direct || !state.checkpointMoved(txn)) {
                drop(written, appended, e);
                store.views().retract(state, txn);
            }
            throw e;
        }
        if (direct) {
            store.views().published(state);
            if (dropCount > 0) {
                tellOwnChange();
            }
        } else {
            state.publish(snapshot);
            committedDef = def;
        }
        markAddedViews(registrations, txn);
        pending.clear();
        truncated = false;
        deleting = false;
        dropCount = 0;
        freeReplacements();
        return failedForce;
    }

    private CdbException commitFailure(final long txn, final Exception cause) {
        return commitFailure("cannot commit", txn, cause);
    }

    private CdbException commitFailure(final String description, final long txn, final Exception cause) {
        return new CdbException(commitFailureMessage(description, txn, cause), cause);
    }

    private String commitFailureMessage(final String description, final long txn, final Exception cause) {
        final String detail = cause.getMessage();
        return description + " [table=" + StoreDiagnostics.printable(def.name()) + ", txn=" + txn
                + ", cause=" + cause.getClass().getSimpleName()
                + (detail == null ? "" : ": " + StoreDiagnostics.printable(detail)) + ']';
    }

    private static CdbException logCommitFailure(final CdbException failure) {
        StoreDiagnostics.log(LOG, System.Logger.Level.ERROR, failure.getMessage(), failure);
        return failure;
    }

    // true when a column drop or rename is pending: the committed files keep their old names until relinked
    private boolean relinks() {
        if (sources == null) {
            return false;
        }
        final List<ColumnDef> before = committedDef.columns();
        final List<ColumnDef> after = def.columns();
        if (before.size() != after.size()) {
            return true;
        }
        for (int n = 0; n < after.size(); n++) {
            if (sources[n] != n || !before.get(n).name().equals(after.get(n).name())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gives each partition of {@code next} a version {@code txn} under the changed definition whose files are those of
     * its committed version under their new names, shared: a column drop or rename writes no row. A failure deletes
     * the folder being made before it leaves; those made before are in {@code written}, for the caller to drop.
     */
    private void relink(final long txn, final List<Version> next, final List<Version> written) throws IOException {
        final List<ColumnDef> after = def.columns();
        for (int i = 0; i < next.size(); i++) {
            final Version old = next.get(i);
            final Path dir = versionFolder(old.lowerBound(), txn, written);
            final Version v;
            try {
                // a folder of this name is an orphan of a commit that crashed before naming it in _txn
                StoreFiles.deleteFolder(dir);
                StoreFiles.createFolder(dir);
                for (int n = 0; n < after.size(); n++) {
                    if (sources[n] < old.fileColumns) {
                        old.linkColumn(sources[n], dir, after.get(n).name());
                    }
                }
                v = open(dir, old, old.packed);
            } catch (final IOException | RuntimeException | Error e) {
                deleteFailed(dir, e);
                throw e;
            }
            written.add(v);
            next.set(i, v);
        }
    }

    /**
     * Gives each partition a column replacement names a version {@code txn}: the replaced columns written from the
     * replacement's rows, the other columns' files those of the committed version, shared. A column with no file there
     * that comes before a replaced one is written too, as the NULLs the rows hold, so the files stay a leading run of
     * the definition's columns. A failure deletes the folder being made, as {@link #relink} does.
     */
    private void replace(final long txn, final List<Version> next, final List<Version> written) throws IOException {
        final List<ColumnDef> columns = def.columns();
        for (final Replacement replacement : replacements) {
            int at = -1;
            for (int i = 0; i < next.size(); i++) {
                if (replacement.isOf(next.get(i))) {
                    at = i;
                }
            }
            if (at < 0) {
                throw new CdbException("cannot replace columns of a partition the commit drops [table=" + def.name()
                        + ", lowerBound=" + replacement.lowerBound() + ']', -1);
            }
            final Version old = next.get(at);
            final int[] writes = written(replacement.columns(), old.fileColumns, columns.size());
            final boolean[] write = new boolean[columns.size()];
            for (final int c : writes) {
                write[c] = true;
            }
            final Path dir = versionFolder(old.lowerBound(), txn, written);
            final Version v;
            try {
                StoreFiles.deleteFolder(dir);
                StoreFiles.createFolder(dir);
                for (int c = 0; c < old.fileColumns; c++) {
                    if (!write[c]) {
                        old.linkColumn(c, dir, columns.get(c).name());
                    }
                }
                PartitionRewrite.writeColumns(dir, def, state.symbols(), replacement.rows(), writes);
                if (old.packed) {
                    ColumnPacker.compressInPlace(def, open(dir, old, true), writes);
                }
                v = open(dir, old, old.packed);
            } catch (final IOException | RuntimeException | Error e) {
                deleteFailed(dir, e);
                throw e;
            }
            written.add(v);
            next.set(at, v);
        }
    }

    // a version folder a failure left half made: deleted, a failure to delete added to failure
    private static void deleteFailed(final Path dir, final Throwable failure) {
        try {
            StoreFiles.deleteFolder(dir);
        } catch (final IOException | RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    private void freeReplacements() {
        for (final Replacement replacement : replacements) {
            replacement.rows().close();
        }
        replacements.clear();
    }

    /**
     * The columns of a partition, or of the part of it that starts at {@code minTimestamp}, replaced at the next commit
     * by the values of {@code rows}, its rows in its order.
     */
    private record Replacement(long lowerBound, long minTimestamp, int[] columns, RowBlock rows) {

        boolean isOf(final Version v) {
            return v.lowerBound() == lowerBound && v.minTimestamp() == minTimestamp;
        }
    }

    // a failed write's versions: unmapped, the new folders deleted; each cleanup failure added to failure
    private void drop(final List<Version> written, final List<Version> appended, final Throwable failure) {
        // the appended bytes stay past the committed ends, where no reader looks; the next commit rewrites these
        for (final Version v : appended) {
            state.torn().add(v.folder);
            try {
                v.unmap();
            } catch (final RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
        }
        for (final Version v : written) {
            try {
                v.unmap();
                StoreFiles.deleteFolder(v.dir);
            } catch (final IOException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
        }
    }

    // the table's committed snapshot; refused once the store closed under the writer
    private TableState.Snapshot committed() {
        final TableState.Snapshot current = state.current();
        if (current == null) {
            throw new CdbException("refuse commit to closed table [table=" + def.name() + ']', -1);
        }
        return current;
    }

    @Override
    public ForceTicket ticket() {
        return ticket;
    }

    @Override
    public void rollback() {
        checkOpen();
        discard();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        // no checkpoint here: a writer per group commit or statement would pay one per commit; the log keeps them
        try {
            discard();
        } finally {
            pending.close();
            if (!replay) {
                state.unlease();
            }
        }
    }

    /**
     * Appends the pending rows to the log as commit {@code txn}, forced when {@code forcer} is null, else written
     * unforced for {@code forcer} to force; returns the durability of the record. A failure before the first byte, or
     * a failed write the log cut back, refuses this commit only; any other poisons the table: the log is in doubt, or
     * after a failed force the page cache cannot be trusted.
     */
    private ForceTicket log(final long txn, final LogForcer forcer) throws IOException {
        store.beforeWalAppend.run();
        if (state.poisoned()) {
            throw state.failedCommit();
        }
        // an interrupt would close the log's channel mid-write or mid-force and fail a commit nobody cancelled
        final boolean interrupted = Thread.interrupted();
        try {
            if (forcer == null) {
                state.wal.append(txn, false, null, pending);
                return ForceTicket.DONE;
            }
            return new Ticket(forcer, state, state.wal.write(txn, false, null, pending));
        } catch (final Wal.Undone e) {
            throw (IOException) e.getCause();
        } catch (final IOException e) {
            state.poison();
            throw e;
        } catch (final RuntimeException | Error e) {
            if (state.wal.inDoubt()) {
                state.poison();
            } else {
                // no record, or one whose ticket found no memory
                retract(txn, e);
            }
            throw e;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * The force covering record {@code seq} of {@code state}'s log, written unforced by a commit under the timed force:
     * a wait asks {@code forcer} to force the log now rather than at its deadline. Safe to wait on from any thread.
     */
    private record Ticket(LogForcer forcer, TableState state, long seq) implements ForceTicket {

        @Override
        public boolean await(final long timeoutNanos) throws InterruptedException {
            // a record a force already covered costs the forcer no force of its own
            if (state.wal.forcedSeq() >= seq) {
                return true;
            }
            forcer.urgent(state);
            return state.wal.awaitForced(seq, timeoutNanos);
        }
    }

    // the checkpoint already ran; if its folder force failed, a later force cannot settle the uncertainty
    private ForceTicket directTicket(final long txn, final IOException failedForce) {
        if (failedForce == null) {
            return ForceTicket.DONE;
        }
        final CommitInDoubtException failure = new CommitInDoubtException(commitFailureMessage(
                "refuse durable commit, commit in doubt after failed checkpoint", txn, failedForce), failedForce);
        return _ -> {
            throw failure;
        };
    }

    /**
     * Cuts the record of commit {@code txn}, refused after it was logged, so the next open will not replay it.
     * Only this writer can append, and the applier never publishes a record the writer did not enqueue.
     * A failed cut leaves the commit in doubt.
     */
    private void retract(final long txn, final Throwable refused) {
        // an interrupt would close the cut's channel and leave the refused record to a replay: cleared, then restored
        final boolean interrupted = Thread.interrupted();
        store.views().retract(state, txn);
        try {
            state.wal.retract(txn);
        } catch (final IOException | RuntimeException | Error e) {
            state.poison();
            refused.addSuppressed(e);
            LOG.log(System.Logger.Level.ERROR, "cannot cut refused commit from log, commit in doubt [table="
                    + def.name() + ", txn=" + txn + ']', e);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * True when the pending rows' log record would take at least {@code limit} bytes, counting each text char as 3
     * UTF-8 bytes (the most a UTF-16 char encodes to): such a commit is written as a checkpoint, so its text is not
     * copied twice more into a record.
     */
    private boolean logBytesAtLeast(final long limit) {
        final int n = pending.size;
        long bytes = 0L;
        for (int c = 0; c < pending.types.length; c++) {
            if (pending.isVariable(c)) {
                for (int r = 0; r < n; r++) {
                    bytes += Integer.BYTES + pending.valueBytesAtMost(c, r);
                }
            } else {
                bytes += (long) n * TableFiles.width(pending.types[c]);
            }
            if (bytes >= limit) {
                return true;
            }
        }
        return false;
    }

    /**
     * The most bytes of the committed partitions the apply of the pending rows writes anew beside the versions it
     * replaces: each part of a partition that the rows fall in and {@link #appendable} refuses, by the earliest of its
     * rows, as if written whole, and the tail of several parts, whose rows may move, as {@link #writePartitions}
     * decides. Read from the published snapshot: a queued commit not yet applied may change a partition's end.
     */
    private long rewriteBytes() {
        final List<Version> partitions = committed().partitions();
        if (partitions.isEmpty() || pending.size == 0) {
            return 0L;
        }
        final int ts = def.timestampIndex();
        final int keyCount = keyColumns().length;
        // per committed part, by position, whether a pending row falls in it, and the earliest that does
        final boolean[] hit = new boolean[partitions.size()];
        final long[] earliest = new long[partitions.size()];
        // a row in [from, until) and before its partition's end falls in the part searched last: rows mostly come in
        // order, and a search for each of a million took a quarter of their INSERT in a JFR profile
        final boolean nanos = def.hasNanosecondTimestamp();
        long from = Long.MAX_VALUE;
        long until = Long.MIN_VALUE;
        long endMicros = Long.MIN_VALUE;
        final int count = ts < 0 ? 1 : pending.size;
        for (int r = 0; r < count; r++) {
            final long t = ts < 0 ? Long.MIN_VALUE : pending.getLong(ts, r);
            final long micros = nanos ? Timestamps.microsFloor(t) : t;
            if (t >= from && t < until && micros < endMicros) {
                continue;
            }
            final long floor = ts < 0 ? Long.MIN_VALUE : partitionFloor(t);
            final int at = partAt(partitions, floor, t);
            from = t;
            // each row before year 1 of a table with partitions is searched: near the start of the range a partition's
            // start or end wraps, and the start of a month or year before year 0 is not exact
            endMicros = floor == Long.MIN_VALUE || floor >= YEAR_ONE_MICROS && floor <= micros
                    ? Retention.next(floor, def.partitionBy()) : Long.MIN_VALUE;
            until = at >= 0 && at + 1 < partitions.size() && partitions.get(at + 1).lowerBound() == floor
                    ? partitions.get(at + 1).minTimestamp() : Long.MAX_VALUE;
            if (at >= 0 && (!hit[at] || t < earliest[at])) {
                hit[at] = true;
                earliest[at] = t;
            }
        }
        long bytes = 0L;
        for (int i = 0; i < hit.length; i++) {
            // a dropped partition is not written anew: the rows in its range start a new one
            if (hit[i] && !dropped(partitions.get(i).lowerBound())
                    && (tail(partitions, i) || !appendable(partitions.get(i), earliest[i], ts, keyCount))) {
                // rows after a part that takes none are written with the next part of the partition, or alone
                final boolean next = i + 1 < PartitionReader.partsEnd(partitions, i)
                        && earliest[i] > partitions.get(i).maxTimestamp();
                final Version anew = partitions.get(next ? i + 1 : i);
                bytes += anew.plainBytes() + missingBytes(anew);
            }
        }
        return bytes;
    }

    // the bytes a rewrite of v writes for the columns added since v was written, NULL in every row: 8 a row of index
    // for a text column, its width for the others
    private long missingBytes(final Version v) {
        final List<ColumnDef> columns = def.columns();
        long bytes = 0L;
        for (int c = v.fileColumns; c < columns.size(); c++) {
            final int width = TableFiles.width(columns.get(c).type());
            bytes += v.rowCount() * (width < 0 ? Long.BYTES : width);
        }
        return bytes;
    }

    // the position, in partitions in the order of their starts, of the part of the partition starting at floor that a
    // row at t falls in: the last that starts at or before it, else the partition's first; -1 when the partition has no
    // rows
    private static int partAt(final List<Version> partitions, final long floor, final long t) {
        int lo = 0;
        int hi = partitions.size() - 1;
        while (lo <= hi) {
            final int mid = (lo + hi) >>> 1;
            final Version part = partitions.get(mid);
            if (part.lowerBound() < floor || part.lowerBound() == floor && part.minTimestamp() <= t) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (hi >= 0 && partitions.get(hi).lowerBound() == floor) {
            return hi;
        }
        return lo < partitions.size() && partitions.get(lo).lowerBound() == floor ? lo : -1;
    }

    // whether the part at i is the last of a partition in several
    private static boolean tail(final List<Version> partitions, final int i) {
        return i > 0 && partitions.get(i - 1).lowerBound() == partitions.get(i).lowerBound()
                && PartitionReader.partsEnd(partitions, i) == i + 1;
    }

    /**
     * Refuses, before anything is written, a commit that grows the disk past the free space or the storage limit: rows
     * added, which a logged commit holds twice until its checkpoint (the record, then the columns), with the committed
     * partitions their apply writes anew; the columns an UPDATE writes, all its partitions at once; and the rows
     * appended after a truncate or a partition drop, the new version beside the old. A commit that only drops, or a
     * DELETE ({@link #markDelete}), frees space and is never refused. Returns the bytes written after the check, which
     * count as applying until they land: a logged commit's apply, or all a direct commit writes.
     */
    private long admit(final boolean logged) {
        final boolean freeing = deleting && (truncated || dropCount > 0);
        final long rowBytes = pending.size == 0 || freeing ? 0L : diskBytes(pending, null);
        final long rewrite = rowBytes == 0L || truncated ? 0L : rewriteBytes();
        if (logged) {
            // the record now; the apply, the rows again and the partitions written anew, once the applier writes them
            store.admitGrowth(def.name(), rowBytes, rowBytes + rewrite);
            return rowBytes + rewrite;
        }
        long bytes = rowBytes + rewrite;
        if (!replacements.isEmpty()) {
            final List<Version> partitions = committed().partitions();
            for (final Replacement replacement : replacements) {
                final int at = partAt(partitions, replacement.lowerBound(), replacement.minTimestamp());
                // a partition the snapshot lacks is refused by replace before it writes
                if (at >= 0) {
                    final int[] writes = written(replacement.columns(), partitions.get(at).fileColumns,
                            def.columns().size());
                    bytes += diskBytes(replacement.rows(), writes);
                }
            }
        }
        if (bytes > 0L) {
            store.admitGrowth(def.name(), 0L, bytes);
        }
        return bytes;
    }

    /**
     * The disk the values of {@code columns} of {@code rows} take once written: a fixed value its width in the column
     * file; a VARCHAR, JSON, BINARY or array value its bytes plus its 8-byte end offset; a SYMBOL its 4-byte key, plus
     * its UTF-8 bytes and their 4-byte length, as a value new to the dictionary adds them there (an upper bound: a
     * known value adds neither). {@code columns} null: every column.
     */
    private static long diskBytes(final RowBlock rows, final int[] columns) {
        final int n = rows.size;
        final int count = columns == null ? rows.types.length : columns.length;
        long bytes = 0L;
        for (int i = 0; i < count; i++) {
            final int c = columns == null ? i : columns[i];
            final int width = TableFiles.width(rows.types[c]);
            if (rows.isVariable(c)) {
                final int fixed = width < 0 ? Long.BYTES : width + Integer.BYTES;
                for (int r = 0; r < n; r++) {
                    bytes += fixed + Math.max(0, rows.valueLength(c, r));
                }
            } else {
                bytes += (long) n * width;
            }
        }
        return bytes;
    }

    /**
     * The columns a replacement of {@code replaced} writes in a partition whose files hold the first
     * {@code fileColumns} of {@code columnCount}: the replaced ones, and every column added since up to the last of
     * them, written NULL, as a partition's files cover a prefix of the definition. Ascending.
     */
    private static int[] written(final int[] replaced, final int fileColumns, final int columnCount) {
        final boolean[] write = new boolean[columnCount];
        int last = -1;
        for (final int c : replaced) {
            write[c] = true;
            last = Math.max(last, c);
        }
        int count = 0;
        for (int c = 0; c < columnCount; c++) {
            write[c] |= c >= fileColumns && c <= last;
            count += write[c] ? 1 : 0;
        }
        final int[] writes = new int[count];
        for (int c = 0, w = 0; c < columnCount; c++) {
            if (write[c]) {
                writes[w++] = c;
            }
        }
        return writes;
    }

    /** The heap the pending rows take, estimated: a fixed value's width in a file, 48 plus 2 a char a text, 48 plus its
     * bytes an array or BINARY value. */
    private long heapBytes() {
        final int n = pending.size;
        long bytes = 0L;
        for (int c = 0; c < pending.types.length; c++) {
            final CdbType type = pending.types[c];
            if (pending.isVariable(c)) {
                for (int r = 0; r < n; r++) {
                    final int length = pending.valueLength(c, r);
                    final long value = type.isText() ? 2L * pending.textChars(c, r) : length;
                    bytes += Integer.BYTES + (length < 0 ? 0L : 48L + value);
                }
            } else {
                bytes += (long) n * TableFiles.width(type);
            }
        }
        return bytes;
    }

    /**
     * The checkpoint of a direct commit: a failed disk operation refuses the table's further commits, as one after a
     * logged commit does (a later checkpoint would force again the files of the commits still in the log), and is
     * thrown for the commit's cleanup. Once the rename has succeeded, publish the snapshot even if checkpoint
     * completion fails. Returns the folder force failure after the rename, or null once the rename is durable. One in
     * the {@code background}, which no statement asked for, refuses no commit when only {@code _txn} was not written.
     * Nor does any when the state of a view was not: this commit fails alone, as no file of the table did.
     */
    private IOException directCheckpoint(
            final TableState.Snapshot snapshot,
            final String operation,
            final WriteFrames frames,
            final boolean background
    ) throws IOException {
        final IOException failedForce;
        try {
            failedForce = runCheckpoint(snapshot, frames);
            if (failedForce != null) {
                // Without a log record, this transaction is lost if the rename of _txn does not survive a cut.
                state.poison(failedForce.toString(), failedForce);
            }
        } catch (final Views.UnwrittenException e) {
            throw e;
        } catch (final IOException e) {
            if (!background || !state.checkpointForced()) {
                state.poison(e.toString(), e);
            }
            throw e;
        } catch (final RuntimeException | Error e) {
            if (state.checkpointMoved(snapshot.txn())) {
                state.poison(e.toString(), e);
                try {
                    publishDirect(snapshot);
                } catch (final RuntimeException | Error publication) {
                    if (publication != e) {
                        e.addSuppressed(publication);
                    }
                }
            }
            throw e;
        }
        publishDirect(snapshot);
        if (failedForce != null) {
            StoreDiagnostics.log(LOG, System.Logger.Level.ERROR, "refuse further commits, a folder force left a "
                    + operation + " in doubt [table=" + StoreDiagnostics.printable(def.name()) + ", txn="
                    + snapshot.txn() + ']', failedForce);
        }
        return failedForce;
    }

    private void publishDirect(final TableState.Snapshot snapshot) {
        // The writer's rollback must keep the definition and dictionaries the renamed _txn uses.
        committedDef = snapshot.def();
        try {
            state.publish(snapshot);
        } catch (final RuntimeException | Error e) {
            state.poison(e.toString(), e);
            throw e;
        }
    }

    private void poisonAfterWriteError(final String operation, final long txn, final Error failure) {
        // the table's state may be half-written: refused until the store is opened again
        state.poison();
        LOG.log(System.Logger.Level.ERROR, "refuse further commits, an error stopped a " + operation + " [table="
                + def.name() + ", txn=" + txn + ']', failure);
    }

    private IOException runCheckpoint(final TableState.Snapshot snapshot, final WriteFrames frames)
            throws IOException {
        // as in log: an interrupt would close a channel mid-force
        final boolean interrupted = Thread.interrupted();
        try {
            return Checkpoint.run(store, state, snapshot, frames);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Writes every partition the pending rows fall in, replacing its parts in {@code next}: appended in place when the
     * rows come after its committed ones, else as {@link PartsWrite} decides, a small partition rewritten whole.
     * Partitions without committed rows are written last, their columns shared out by {@code frames}. A write that
     * fails deletes its folders before the failure leaves, once no part of it runs.
     */
    private void writePartitions(final long txn, final List<Version> next, final List<Version> written,
            final List<Version> appended, final WriteFrames frames) throws IOException {
        final int n = pending.size;
        final int ts = def.timestampIndex();
        final long[] floors = floors();
        final int[] byFloor = Dedup.stableOrder(floors, n);
        final int[] keys = keyColumns();
        final List<NewPartition> fresh = new ArrayList<>();
        final SymbolKeys[] interners = new SymbolKeys[pending.types.length];
        final int[][] symbolKeys = new int[pending.types.length][];
        int opened = 0;
        try {
            int from = 0;
            while (from < n) {
                final long floor = floors[byFloor[from]];
                int to = from + 1;
                while (to < n && floors[byFloor[to]] == floor) {
                    to++;
                }
                final int[] order = Dedup.order(pending, ts, keys, Arrays.copyOfRange(byFloor, from, to));
                from = to;
                final List<Version> old = new ArrayList<>();
                for (final Version v : next) {
                    if (v.lowerBound() == floor) {
                        old.add(v);
                    }
                }
                if (!old.isEmpty()) {
                    final List<Version> parts = old.size() == 1 && !cuts(old.getFirst(), order)
                            ? List.of(writeOver(txn, old.getFirst(), order, written, appended))
                            : new PartsWrite(txn, old, order, written, appended).run();
                    next.removeAll(old);
                    next.addAll(parts);
                    continue;
                }
                final Path dir = state.dir.resolve(TableFiles.folder(floor, def.partitionBy(), txn));
                fresh.add(new NewPartition(dir, order));
                PartitionRewrite.createFolder(dir);
                intern(order, interners, symbolKeys);
            }
            // from here the parts read the block and the keys, and nothing writes them
            final int columns = pending.types.length;
            frames.run(Math.multiplyExact(fresh.size(), columns), part -> {
                final NewPartition partition = fresh.get(part / columns);
                final int c = part % columns;
                PartitionRewrite.writeColumn(partition.dir(), def, pending, partition.order(), c, symbolKeys[c]);
            });
            for (final NewPartition partition : fresh) {
                final Version v = Version.open(partition.dir(), def, partition.order().length, state.symbols(),
                        state.mappings);
                written.add(v);
                opened++;
                next.add(v);
            }
        } catch (final IOException | RuntimeException | Error e) {
            // these folders are not in written, whose folders drop deletes
            for (final NewPartition partition : fresh.subList(opened, fresh.size())) {
                deleteFailed(partition.dir(), e);
            }
            throw e;
        }
        next.sort(Comparator.comparingLong(Version::lowerBound).thenComparingLong(Version::minTimestamp));
    }

    // whether v, a partition in one part, with the rows of order, is to be cut into parts: a long one of a time unit is
    // when the rows cannot go after its own
    private boolean cuts(final Version v, final int[] order) {
        final int ts = def.timestampIndex();
        return ts >= 0 && def.partitionBy() != PartitionBy.NONE
                && v.rowCount() + order.length > store.partLimits.pieceRows(v.rowCount())
                && !appendable(v, pending.getLong(ts, order[0]), ts, keyColumns().length);
    }

    // the start of the partition each pending row falls in
    private long[] floors() {
        final int ts = def.timestampIndex();
        final long[] floors = new long[pending.size];
        if (ts < 0) {
            Arrays.fill(floors, Long.MIN_VALUE);
            return floors;
        }
        for (int r = 0; r < floors.length; r++) {
            final long t = pending.getLong(ts, r);
            // rows of one timestamp mostly come together
            floors[r] = r > 0 && t == pending.getLong(ts, r - 1) ? floors[r - 1] : partitionFloor(t);
        }
        return floors;
    }

    /** A partition without committed rows: its new folder, and its rows of the pending ones in their order. */
    private record NewPartition(Path dir, int[] order) {
    }

    // the pending rows order written with old's committed ones: appended in place, or as a new version
    private Version writeOver(final long txn, final Version old, final int[] order, final List<Version> written,
            final List<Version> appended) throws IOException {
        final int ts = def.timestampIndex();
        final int[] keys = keyColumns();
        if (appendable(old, ts < 0 ? Long.MIN_VALUE : pending.getLong(ts, order[0]), ts, keys.length)) {
            return appendTo(old, order, appended);
        }
        final Version v;
        final Path dir = versionFolder(old.lowerBound(), txn, written);
        try {
            final int merged = PartitionRewrite.write(dir, def, state.symbols(), old, pending, order, keys);
            v = Version.open(dir, def, merged, state.symbols(), state.mappings);
        } catch (final IOException | RuntimeException | Error e) {
            // the folder is not yet in written, whose folders drop deletes, and no later commit reuses its name: left
            // here, it would stay on the disk until the store reopens
            deleteFailed(dir, e);
            throw e;
        }
        written.add(v);
        return v;
    }

    private Version appendTo(final Version old, final int[] order, final List<Version> appended) throws IOException {
        append(old, pending, order);
        final Version v = Version.appended(old, def, old.rowCount() + order.length, state.symbols(), state.mappings);
        appended.add(v);
        return v;
    }

    // the folder of the next version transaction txn writes of the partition at lowerBound, those before in written
    private Path versionFolder(final long lowerBound, final long txn, final List<Version> written) {
        int part = 0;
        for (final Version v : written) {
            part += v.lowerBound() == lowerBound ? 1 : 0;
        }
        return state.dir.resolve(TableFiles.folder(lowerBound, def.partitionBy(), txn, part));
    }

    // the dictionary keys of the pending rows order, in symbolKeys by column and row: new values join the dictionaries
    // here, on the one thread that may add them
    private void intern(final int[] order, final SymbolKeys[] interners, final int[][] symbolKeys) {
        for (int c = 0; c < interners.length; c++) {
            if (pending.types[c] != CdbType.SYMBOL) {
                continue;
            }
            if (interners[c] == null) {
                interners[c] = new SymbolKeys(state.symbols().get(c), pending, c);
                symbolKeys[c] = new int[pending.size];
            }
            final int[] keys = symbolKeys[c];
            for (final int r : order) {
                keys[r] = interners[c].key(r);
            }
        }
    }

    /**
     * Drops from {@code next} the partitions the table's TTL expires; a version written by this commit is freed, its
     * folder deleted when it is new. The views that read the table, or are this one, are told of the committed ones.
     */
    private void expire(
            final long txn,
            final List<Version> next,
            final List<Version> written,
            final List<Version> appended
    ) throws IOException {
        if (def.ttlMicrosOrMonths() == 0L || next.isEmpty()) {
            return;
        }
        long newest = Long.MIN_VALUE;
        for (final Version v : next) {
            newest = Math.max(newest, v.maxTimestamp());
        }
        final long referenceMicros = Retention.referenceMicros(def.timestampMicros(newest));
        final List<Version> kept = new ArrayList<>(next.size());
        for (final Version v : next) {
            if (Retention.expired(v.lowerBound(), def.partitionBy(), def.ttlMicrosOrMonths(), referenceMicros)) {
                if (written.remove(v)) {
                    v.unmap();
                    StoreFiles.deleteFolder(v.dir);
                } else if (appended.remove(v)) {
                    v.unmap();
                }
            } else {
                kept.add(v);
            }
        }
        if (kept.size() < next.size()) {
            markExpired(txn, next, kept);
        }
        next.clear();
        next.addAll(kept);
    }

    private void markExpired(final long txn, final List<Version> next, final List<Version> kept) {
        final Views views = store.views();
        final boolean read = views.areReading(state);
        if (!read && def.view() == null) {
            return;
        }
        final long[] keptStarts = partitionStarts(kept);
        if (read) {
            final long[] committedStarts = partitionStarts(committed().partitions());
            for (final Version v : next) {
                // written by this transaction or batch, and gone before a reader could have it
                if (Arrays.binarySearch(keptStarts, v.lowerBound()) < 0
                        && Arrays.binarySearch(committedStarts, v.lowerBound()) < 0) {
                    views.removeAgain(state, timeOf(v.lowerBound()), txn);
                }
            }
        }
        for (final Version v : committed().partitions()) {
            // one this transaction drops or empties too was marked with it
            if (truncated || dropped(v.lowerBound()) || Arrays.binarySearch(keptStarts, v.lowerBound()) >= 0) {
                continue;
            }
            final TimeSpans spans = timeOf(v.lowerBound());
            if (read) {
                views.removed(state, timeOfRows(v), txn);
            }
            if (def.view() != null) {
                views.markOwn(def.name(), spans);
            }
        }
    }

    /**
     * True when rows whose earliest designated timestamp is {@code min} can go after the committed rows of {@code old}
     * unchanged: every column has its files there, with no bytes past their committed ends, and every row comes
     * after the committed ones, or at the same timestamp when no dedup key can make it replace one. Without a
     * designated timestamp rows keep their written order, so they always can. Else the partition is written anew.
     */
    private boolean appendable(final Version old, final long min, final int ts, final int keyCount) {
        if (!store.appendInPlace) {
            return false;
        }
        final List<ColumnDef> columns = def.columns();
        for (int c = 0; c < columns.size(); c++) {
            final String name = columns.get(c).name();
            if (!Files.exists(old.dir.resolve(name + ".d"))
                    || columns.get(c).type().isVariable() && !Files.exists(old.dir.resolve(name + ".i"))) {
                return false;
            }
        }
        if (state.torn().contains(old.folder)) {
            return false;
        }
        if (ts < 0) {
            return true;
        }
        return min > old.maxTimestamp() || min == old.maxTimestamp() && keyCount == 0;
    }

    /**
     * Writes the rows {@code order} of {@code rows} into {@code old}'s column files from its committed ends, unforced:
     * the commit's log record, or its checkpoint, makes them durable.
     */
    private void append(final Version old, final RowBlock rows, final int[] order) throws IOException {
        final long committed = old.rowCount();
        if (committed > Integer.MAX_VALUE - order.length) {
            throw new CdbException("refuse partition over capacity [table=" + def.name() + ", rows="
                    + (committed + order.length) + ']', -1);
        }
        final List<ColumnDef> columns = def.columns();
        for (int c = 0; c < columns.size(); c++) {
            final Path data = old.dir.resolve(columns.get(c).name() + ".d");
            if (rows.types[c].isVariable()) {
                final Path indexFile = old.dir.resolve(columns.get(c).name() + ".i");
                final long end = Version.decodeEnd(StoreFiles.readLong(indexFile, (committed - 1L) * Long.BYTES));
                final Values values = variable(data, rows, c, order, end);
                StoreFiles.writeAt(data, end, values.bytes(), false);
                StoreFiles.writeAt(indexFile, committed * Long.BYTES, values.ends(), false);
            } else {
                StoreFiles.writeAt(data, committed * TableFiles.width(rows.types[c]), fixed(rows, c, order), false);
            }
        }
    }

    /** The rows {@code order} of fixed-width column {@code c} of {@code block}, as its file holds them. */
    private ByteBuffer fixed(final RowBlock block, final int c, final int[] order) {
        final int m = order.length;
        final ByteBuffer buffer = ByteBuffer.allocate(columnBytes(m, TableFiles.width(block.types[c])))
                .order(ByteOrder.LITTLE_ENDIAN);
        switch (block.types[c]) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                for (final int r : order) {
                    buffer.putLong(block.getLong(c, r));
                }
            }
            case UUID -> {
                for (final int r : order) {
                    buffer.putLong(block.uuidHigh(c, r)).putLong(block.uuidLow(c, r));
                }
            }
            case DOUBLE -> {
                for (final int r : order) {
                    buffer.putDouble(block.getDouble(c, r));
                }
            }
            case BOOLEAN -> {
                for (final int r : order) {
                    buffer.put(block.getBits(c, r));
                }
            }
            case SYMBOL -> {
                final SymbolKeys keys = new SymbolKeys(state.symbols().get(c), block, c);
                for (final int r : order) {
                    buffer.putInt(keys.key(r));
                }
            }
            case VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw new IllegalArgumentException(
                    "refuse variable-length value as fixed width [column=" + c + ']');
        }
        return buffer.flip();
    }

    // the size of the buffer one commit's rows of a column are appended from
    private static int columnBytes(final int rows, final int width) {
        final long bytes = (long) rows * width;
        if (bytes > Integer.MAX_VALUE) {
            throw new CdbException("refuse commit over 2 GB of one column in one partition [rows=" + rows + ", bytes="
                    + bytes + ']', -1);
        }
        return (int) bytes;
    }

    /** A variable-length column's rows as its files hold them: the {@code .i} end offsets and the {@code .d} bytes. */
    private record Values(ByteBuffer ends, ByteBuffer bytes) {
    }

    /**
     * The rows {@code order} of variable-length column {@code c} of {@code block}, their end offsets counted from
     * {@code base}, where they will start; the bytes copied as the block holds them.
     */
    private static Values variable(final Path dataFile, final RowBlock block, final int c, final int[] order,
            final long base) {
        final ByteBuffer ends = ByteBuffer.allocate(columnBytes(order.length, Long.BYTES))
                .order(ByteOrder.LITTLE_ENDIAN);
        long end = base;
        for (final int r : order) {
            final int length = block.valueLength(c, r);
            if (length < 0) {
                ends.putLong(~end);
            } else {
                end += length;
                ends.putLong(end);
            }
        }
        if (end > Integer.MAX_VALUE) {
            throw new CdbException("refuse " + TableFiles.valueName(block.types[c])
                    + " column over 2 GB in one partition [file=" + dataFile + ", bytes=" + end + ']', -1);
        }
        final byte[] bytes = new byte[(int) (end - base)];
        int at = 0;
        for (final int r : order) {
            final int length = block.valueLength(c, r);
            if (length > 0) {
                block.copyValue(c, r, bytes, at);
                at += length;
            }
        }
        return new Values(ends.flip(), ByteBuffer.wrap(bytes));
    }

    private int[] keyColumns() {
        final List<String> names = def.dedupKeys();
        final int[] keys = new int[names.size()];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = def.columnIndex(names.get(i));
        }
        return keys;
    }

    private void discard() {
        freeReplacements();
        sources = null;
        schemaCheck = -1;
        pending.clear();
        inRow = false;
        truncated = false;
        deleting = false;
        dropCount = 0;
        if (def != committedDef) {
            def = committedDef;
            final RowBlock old = pending;
            pending = new RowBlock(def.name(), def.columns(), INITIAL_ROWS);
            capacity = INITIAL_ROWS;
            old.close();
            trimSymbols();
        }
    }

    private void trimSymbols() {
        state.applyLock.lock();
        try {
            state.trimSymbols(def.columns().size());
        } finally {
            state.applyLock.unlock();
        }
    }

    private void check(final int column, final CdbType a, final CdbType b) {
        checkOpen();
        if (!inRow) {
            throw new CdbException("refuse value outside a row [table=" + def.name() + ", column=" + column + ']', -1);
        }
        if (column < 0 || column >= pending.types.length) {
            throw new CdbException("refuse unknown column index [table=" + def.name() + ", column=" + column + ']', -1);
        }
        if (!replay && def.columns().get(column).generated() != null) {
            throw new CdbException("refuse value for generated column [table=" + def.name() + ", column="
                    + def.columns().get(column).name() + ']', -1);
        }
        // a JSON column takes text as a VARCHAR column does; putText checks the text
        final CdbType type = pending.types[column] == CdbType.JSON ? CdbType.VARCHAR : pending.types[column];
        if (type != a && type != b && !(type == CdbType.TIMESTAMP_NS && b == CdbType.TIMESTAMP)) {
            throw new CdbException("refuse value of another type [table=" + def.name() + ", column="
                    + def.columns().get(column).name() + ", type=" + type + ", value=" + a + ']', -1);
        }
    }

    private void checkOpen() {
        if (closed) {
            throw new CdbException("refuse use of closed writer [table=" + def.name() + ']', -1);
        }
    }

    /**
     * A block of {@code columns} and {@code rows} capacity holding the rows of {@code block}, of {@code oldRows}
     * capacity, the row being written included; columns added are left for the caller to fill.
     */
    private static RowBlock resize(final RowBlock block, final List<ColumnDef> columns, final int oldRows,
            final int rows) {
        final RowBlock out = new RowBlock(block.tag(), columns, rows);
        final int keep = Math.min(block.size + 1, Math.min(oldRows, rows));
        try {
            out.copyRows(block, 0, 0, keep);
        } catch (final RuntimeException | Error e) {
            out.close();
            throw e;
        }
        out.size = block.size;
        return out;
    }

    // the pending rows moved to a new block of rows capacity in the current columns, the old block closed after
    private void replacePending(final int rows) {
        final RowBlock old = pending;
        pending = resize(old, def.columns(), capacity, rows);
        pending.takeStored(old);
        capacity = rows;
        old.close();
    }

    private static void fillNull(final RowBlock block, final int c, final int from, final int to) {
        for (int r = from; r < to; r++) {
            block.setNull(c, r);
        }
    }

    /**
     * The write of one commit's rows into a partition long enough to be cut into parts, each a version folder, in time
     * order, no two with a row of one timestamp. A row goes to the last part that starts at or before it, else to the
     * first. Rows after a part are appended to it; late ones have it cut before them, the rows before the cut kept in
     * their files and the rest written anew with them, in pieces. Rows between a part that takes none and a short one
     * are written with the short one. The last of several parts is the tail while it is short: written anew with its
     * late rows, and once it is too long its oldest rows move to the end of the part before it, all of them when none
     * was late since the last move.
     */
    private final class PartsWrite {

        private final long txn;
        private final List<Version> parts;
        private final int[] order;
        private final List<Version> written;
        private final List<Version> appended;
        // the parts after the write, in time order
        private final List<Version> out;
        private final LateTail.Limits limits = store.partLimits;
        private final LateTail tail = state.lateTail();
        private final int ts = def.timestampIndex();
        private final int[] keys = keyColumns();
        private final long pieceRows;
        private final long[] one = new long[1];

        PartsWrite(final long txn, final List<Version> parts, final int[] order, final List<Version> written,
                final List<Version> appended) {
            this.txn = txn;
            this.parts = parts;
            this.order = order;
            this.written = written;
            this.appended = appended;
            this.out = new ArrayList<>(parts.size() + 2);
            this.pieceRows = limits.pieceRows(rowCount(parts) + order.length);
        }

        List<Version> run() throws IOException {
            checkPartition();
            int from = 0;
            final Version first = parts.getFirst();
            final int early = before(0, first.minTimestamp());
            if (early > 0 && first.rowCount() + early > pieceRows) {
                // the first part stays as it is
                writeAlone(Arrays.copyOf(order, early));
                from = early;
            }
            long later = rowCount(parts);
            for (int i = 0; i < parts.size(); i++) {
                final Version part = parts.get(i);
                final boolean last = i == parts.size() - 1;
                final int to = last ? order.length : before(from, parts.get(i + 1).minTimestamp());
                later -= part.rowCount();
                if (from == to || !last && joinsNext(part, parts.get(i + 1), from, to)) {
                    // rows left for the next part keep their place in order
                    out.add(part);
                } else {
                    write(part, last, from == 0 && to == order.length ? order : Arrays.copyOfRange(order, from, to),
                            later);
                    from = to;
                }
            }
            return out;
        }

        // whether the rows [from, to) of order, all after part, go to the part after it: part takes no more rows, and
        // next is short. Rows that fill a gap newest first would else be a part of their own per commit
        private boolean joinsNext(final Version part, final Version next, final int from, final int to) {
            final long first = pending.getLong(ts, order[from]);
            return first > part.maxTimestamp() && next.rowCount() + (to - from) <= pieceRows
                    && !appendable(part, first, ts, keys.length);
        }

        // refuses what one folder could not hold: a backup, a DELETE or a detach as Parquet writes the parts as one
        private void checkPartition() {
            final long rows = rowCount(parts) + order.length;
            if (rows > Integer.MAX_VALUE) {
                throw new CdbException("refuse partition over capacity [table=" + def.name() + ", rows=" + rows
                        + ", limit=" + Integer.MAX_VALUE + ']', -1);
            }
            for (int c = 0; c < pending.types.length; c++) {
                if (!pending.types[c].isVariable()) {
                    continue;
                }
                long bytes = dataBytes(parts, c);
                for (final int r : order) {
                    bytes += Math.max(0, pending.valueLength(c, r));
                }
                if (bytes > Integer.MAX_VALUE) {
                    throw new CdbException("refuse " + TableFiles.valueName(pending.types[c])
                            + " column over 2 GB in one partition [table=" + def.name() + ", column="
                            + def.columns().get(c).name() + ", bytes=" + bytes + ']', -1);
                }
            }
        }

        // the end of the rows of order, from from on, that come before t
        private int before(final int from, final long t) {
            int lo = from;
            int hi = order.length;
            while (lo < hi) {
                final int mid = (lo + hi) >>> 1;
                if (pending.getLong(ts, order[mid]) < t) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo;
        }

        // the rows added, which fall in part, with it; later committed rows come after it in the partition
        private void write(final Version part, final boolean last, final int[] added, final long later)
                throws IOException {
            final long first = pending.getLong(ts, added[0]);
            final boolean after = first > part.maxTimestamp();
            final boolean isTail = last && parts.size() > 1 && part.rowCount() <= 2L * tail.rows(limits, pieceRows);
            if (later > 0L || !after) {
                tail.reached(later + part.rowCount() - part.rowAtOrAfter(ts, first), !isTail, limits, pieceRows);
            }
            final boolean full = isTail && part.rowCount() + added.length > 2L * tail.rows(limits, pieceRows);
            if (appendable(part, first, ts, keys.length) && !(full && moves(part))) {
                out.add(appendTo(part, added, appended));
            } else if (full) {
                move(part, added);
            } else if (isTail || part.rowCount() + added.length <= pieceRows) {
                final PartitionRewrite plan = plan(part, 0L, added);
                writePart(plan, 0L, plan.rowCount());
            } else if (after) {
                out.add(part);
                writeAlone(added);
            } else {
                cut(part, last, first, added);
            }
        }

        // whether the rows of the tail part can go to the end of the part before it
        private boolean moves(final Version part) {
            return !out.isEmpty() && appendable(out.getLast(), part.minTimestamp(), ts, keys.length);
        }

        // the tail part and the rows added: the oldest to the end of the part before, or as a part of their own, and
        // those a tail keeps as the new one
        private void move(final Version part, final int[] added) throws IOException {
            final PartitionRewrite plan = plan(part, 0L, added);
            final long rows = plan.rowCount();
            final long kept = plan.boundary(rows - Math.min(rows, tail.move(limits, pieceRows)));
            if (kept > 0L) {
                if (moves(part)) {
                    appendPart(plan, kept);
                } else {
                    writePart(plan, 0L, kept);
                }
            }
            if (kept < rows) {
                writePart(plan, kept, rows);
            }
        }

        // the part and the rows added, one of them late, at first: its rows before that kept in their files, when they
        // are worth a part, and the rest in pieces, enough of them that the next late rows find them short
        private void cut(final Version part, final boolean last, final long first, final int[] added)
                throws IOException {
            long at = 0L;
            final long rest = last ? tail.rows(limits, pieceRows) : pieceRows / 2L;
            if (!part.packed && (last || part.rowCount() > 2L * pieceRows) && part.rowCount() > rest) {
                part.longs(ts, part.rowCount() - rest, 1, one);
                at = part.rowAtOrAfter(ts, Math.min(first, one[0]));
                at = at < pieceRows / 2L ? 0L : at;
            }
            final PartitionRewrite plan = plan(part, at, added);
            if (at > 0L) {
                // no commit writes there again: snapshots before this one read the rows past the cut
                state.torn().add(part.folder);
                final Version kept = Version.open(part.dir, def, at, state.symbols(), part.fileColumns,
                        state.mappings);
                appended.add(kept);
                out.add(kept);
            }
            final long rows = plan.rowCount();
            final long pieces = Math.max(1L, rows / pieceRows);
            long from = 0L;
            for (long piece = 1L; piece <= pieces; piece++) {
                final long to = plan.boundary(rows * piece / pieces);
                if (to > from) {
                    writePart(plan, from, to);
                    from = to;
                }
            }
        }

        private PartitionRewrite plan(final Version part, final long from, final int[] added) {
            return PartitionRewrite.of(def, state.symbols(), part, from, pending, added, keys);
        }

        // rows no part has to be written with, as a part of their own
        private void writeAlone(final int[] added) throws IOException {
            final PartitionRewrite plan = plan(null, 0L, added);
            writePart(plan, 0L, plan.rowCount());
        }

        private void writePart(final PartitionRewrite plan, final long from, final long to) throws IOException {
            final Path dir = versionFolder(parts.getFirst().lowerBound(), txn, written);
            final Version v;
            try {
                plan.writeSlice(dir, def, from, to);
                v = Version.open(dir, def, to - from, state.symbols(), state.mappings);
            } catch (final IOException | RuntimeException | Error e) {
                deleteFailed(dir, e);
                throw e;
            }
            written.add(v);
            out.add(v);
        }

        // the first to rows of plan at the end of the last part out, which this commit may have written or appended to
        private void appendPart(final PartitionRewrite plan, final long to) throws IOException {
            final Version part = out.removeLast();
            // while its files may run past its rows
            state.torn().add(part.folder);
            plan.appendSlice(part, def, 0L, to);
            final Version v = Version.appended(part, def, part.rowCount() + to, state.symbols(), state.mappings);
            state.torn().remove(part.folder);
            if (written.remove(part)) {
                written.add(v);
                part.unmap();
            } else {
                if (appended.remove(part)) {
                    part.unmap();
                }
                appended.add(v);
            }
            out.add(v);
        }
    }
}
