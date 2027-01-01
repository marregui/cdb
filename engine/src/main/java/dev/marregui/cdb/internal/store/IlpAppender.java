package dev.marregui.cdb.internal.store;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.ToLongFunction;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.json.JsonChildren;
import dev.marregui.cdb.internal.request.IngestKind;
import dev.marregui.cdb.internal.store.files.Growth;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

/**
 * The store's line-protocol appender. A row's fields are buffered until {@link #at}, so a row is either written whole
 * or refused whole; the appender keeps each touched table's writer until {@link #close}. A table whose writer the store
 * did not hand over refuses the appender's later rows of it at once, with the same reason, rather than waiting again;
 * a table dropped before its writer is taken is not refused but created again, as for a line to a missing table.
 * {@link #flush} commits each touched table in turn, not atomically across tables: a failed commit leaves the tables
 * before it committed and the ones from it on rolled back. An {@link Error} in a flush closes the appender, its writers
 * released. {@link #awaitDurable} waits until every commit flushed since the last wait that held is durable, those of
 * the flush in {@link #close} included, so it may be called after the close.
 */
final class IlpAppender implements CdbAppender {

    // the designated timestamp of a table the appender creates, and its partitioning, as QuestDB's ILP creates one
    private static final String TIMESTAMP = "timestamp";
    // how long the appender waits for a table's writer held by another
    private static final long WRITER_WAIT_MILLIS = 30_000L;
    // how many drops a line outlasts between creating its table and taking the writer: each must land in that short
    // window, so a few cover racing drops, and more means a loop of drops the line gives way to
    private static final int WRITER_ATTEMPTS = 8;
    private static final int INITIAL_FIELDS = 16;
    // 10000-01-01T00:00:00Z in microseconds since the epoch: QuestDB's ILP refuses a designated timestamp from it on,
    // and one before the epoch (LineUtils.fromDesignatedTimestamp, MicrosTimestampDriver.validateBounds)
    private static final long YEAR_10000_MICROS = 253_402_300_800_000_000L;

    private final Store store;
    private final long writerWaitMillis;
    private final int writerAttempts;
    private final Map<String, DefaultWriter> writers = new LinkedHashMap<>();
    // a table's writer the store refused, by table key: a group commit's later rows of it would each wait as long
    private final Map<String, CdbException> unavailable = new HashMap<>();
    private final List<TableWriter> touched = new ArrayList<>();
    // the tables given a column since the last flush, one only a refused row had included
    private final Set<String> extended = new HashSet<>();
    // by table key, the durability of the last commit not done at its answer of each table flushed since the last wait
    // that held: a later commit's force covers the earlier ones of its log
    private final Map<String, ForceTicket> unforced = new LinkedHashMap<>();
    private String table;
    private int fields;
    private String[] names = new String[INITIAL_FIELDS];
    private CdbType[] types = new CdbType[INITIAL_FIELDS];
    // the high half of a UUID field, its low half in lows
    private long[] longs = new long[INITIAL_FIELDS];
    private long[] lows = new long[INITIAL_FIELDS];
    private double[] doubles = new double[INITIAL_FIELDS];
    private String[] texts = new String[INITIAL_FIELDS];
    // the elements of an array field, a copy: a double[] or a long[], as its type says
    private Object[] arrays = new Object[INITIAL_FIELDS];
    // a VARCHAR field whose text is a JSON array: an array column reads its elements, any other takes the text
    private boolean[] jsonArrays = new boolean[INITIAL_FIELDS];
    // a VARCHAR field from a wire, which has no bytes: a BINARY column reads its base64, any other takes the text
    private boolean[] wireTexts = new boolean[INITIAL_FIELDS];
    private boolean closed;

    IlpAppender(final Store store) {
        this(store, WRITER_WAIT_MILLIS);
    }

    /** As above, waiting at most {@code writerWaitMillis} for a table's writer held by another. */
    IlpAppender(final Store store, final long writerWaitMillis) {
        this(store, writerWaitMillis, WRITER_ATTEMPTS);
    }

    /** As above, refusing a line once its table was dropped before each of {@code writerAttempts} writers. */
    @TestOnly
    IlpAppender(final Store store, final long writerWaitMillis, final int writerAttempts) {
        this.store = store;
        this.writerWaitMillis = writerWaitMillis;
        this.writerAttempts = writerAttempts;
    }

    @Override
    public CdbAppender table(final String name) {
        checkOpen();
        TableFiles.checkName(name, "table");
        table = name;
        fields = 0;
        return this;
    }

    @Override
    public CdbAppender symbol(final String column, final String value) {
        add(column, CdbType.SYMBOL);
        texts[fields - 1] = value;
        return this;
    }

    @Override
    public CdbAppender stringColumn(final String column, final String value) {
        add(column, CdbType.VARCHAR);
        texts[fields - 1] = value;
        return this;
    }

    @Override
    public CdbAppender longColumn(final String column, final long value) {
        add(column, CdbType.LONG);
        longs[fields - 1] = value;
        return this;
    }

    @Override
    public CdbAppender doubleColumn(final String column, final double value) {
        add(column, CdbType.DOUBLE);
        doubles[fields - 1] = value;
        return this;
    }

    @Override
    public CdbAppender booleanColumn(final String column, final boolean value) {
        add(column, CdbType.BOOLEAN);
        longs[fields - 1] = value ? 1L : 0L;
        return this;
    }

    @Override
    public CdbAppender timestampColumn(final String column, final long micros) {
        add(column, CdbType.TIMESTAMP);
        longs[fields - 1] = micros;
        return this;
    }

    @Override
    public CdbAppender timestampNanosColumn(final String column, final long nanos) {
        add(column, CdbType.TIMESTAMP_NS);
        longs[fields - 1] = nanos;
        return this;
    }

    @Override
    public CdbAppender uuidColumn(final String column, final long high, final long low) {
        add(column, CdbType.UUID);
        longs[fields - 1] = high;
        lows[fields - 1] = low;
        return this;
    }

    @Override
    public CdbAppender binaryColumn(final String column, final byte[] value) {
        add(column, CdbType.BINARY);
        arrays[fields - 1] = value == null ? null : value.clone();
        return this;
    }

    @Override
    public CdbAppender doubleArrayColumn(final String column, final double[] value) {
        add(column, CdbType.DOUBLE_ARRAY);
        arrays[fields - 1] = value == null ? null : value.clone();
        return this;
    }

    @Override
    public CdbAppender longArrayColumn(final String column, final long[] value) {
        add(column, CdbType.LONG_ARRAY);
        arrays[fields - 1] = value == null ? null : value.clone();
        return this;
    }

    /** A field of the JSON array {@code text}, valid JSON: its elements in an array column, its text in any other. */
    void jsonArrayColumn(final String column, final String text) {
        add(column, CdbType.VARCHAR);
        texts[fields - 1] = text;
        jsonArrays[fields - 1] = true;
    }

    /** A text field as a wire sends one: the bytes its base64 says in a BINARY column, its text in any other. */
    void wireTextColumn(final String column, final String text) {
        add(column, CdbType.VARCHAR);
        texts[fields - 1] = text;
        wireTexts[fields - 1] = true;
    }

    @Override
    public void at(final long micros) {
        appendRow(micros, Timestamps.nanosOrNull(micros, 0), true, IngestKind.ILP, null);
    }

    @Override
    public void atNanos(final long nanos) {
        appendRow(Timestamps.microsFloor(nanos), nanos, true, IngestKind.ILP_NANOS, null);
    }

    void appendRow(
            final long micros,
            final long nanos,
            final boolean explicitTimestamp,
            final IngestKind kind,
            final ToLongFunction<String> timestampText
    ) {
        checkOpen();
        if (table == null) {
            throw new CdbException("refuse row without table", -1);
        }
        final String name = table;
        table = null;
        final DefaultWriter writer = writer(name, micros, nanos, explicitTimestamp, kind);
        final TableDef previous = writer.def();
        final int designated = previous.timestampIndex();
        int timeField = -1;
        if (designated >= 0) {
            final ColumnDef timeColumn = previous.columns().get(designated);
            timeField = designatedField(name, timeColumn.name(), timeColumn.type(), explicitTimestamp);
        }
        final long timestamp = timeField < 0
                ? designatedValue(name, previous.hasNanosecondTimestamp(), micros, nanos) : longs[timeField];
        try {
            writeRow(writer, timestamp, designated, kind, timestampText);
        } catch (final RuntimeException e) {
            try {
                writer.cancelAppend(previous);
            } catch (final RuntimeException | Error cleanup) {
                e.addSuppressed(cleanup);
                release(e);
            }
            throw e;
        } catch (final Error e) {
            release(e);
            throw e;
        }
        fields = 0;
        if (!touched.contains(writer)) {
            touched.add(writer);
        }
    }

    private void writeRow(
            final TableWriter writer,
            final long timestamp,
            final int designated,
            final IngestKind kind,
            final ToLongFunction<String> timestampText
    ) {
        final int[] columns = new int[fields];
        int next = 0;
        for (int f = 0; f < fields; f++) {
            final int column = column(writer, f, next, kind);
            columns[f] = column;
            next = column + 1;
            final CdbType type = writer.def().columns().get(column).type();
            if (type == CdbType.TIMESTAMP_NS && types[f] == CdbType.TIMESTAMP) {
                longs[f] = Timestamps.nanosExact(longs[f]);
            } else if (type == CdbType.TIMESTAMP_NS && types[f] == CdbType.VARCHAR) {
                longs[f] = timestampText.applyAsLong(texts[f]);
            } else if (type == CdbType.TIMESTAMP && types[f] == CdbType.TIMESTAMP_NS) {
                longs[f] = Timestamps.microsFloor(longs[f]);
            } else if (type.isArray() && jsonArrays[f]) {
                arrays[f] = jsonArray(writer.def().name(), f, type);
            } else if (type == CdbType.BINARY && wireTexts[f]) {
                arrays[f] = base64(writer.def().name(), f);
            } else if (type == CdbType.DOUBLE_ARRAY && types[f] == CdbType.LONG_ARRAY) {
                arrays[f] = doubles((long[]) arrays[f]);
            } else if (type == CdbType.LONG_ARRAY && types[f] == CdbType.DOUBLE_ARRAY) {
                arrays[f] = nulls((double[]) arrays[f]);
            }
        }
        writer.newRow(timestamp);
        for (int f = 0; f < fields; f++) {
            final int c = columns[f];
            if (c == designated) {
                continue;
            }
            switch (writer.def().columns().get(c).type()) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> writer.putLong(c, longs[f]);
                case UUID -> {
                    if (types[f] == CdbType.UUID) {
                        writer.putUuid(c, longs[f], lows[f]);
                    } else {
                        writer.putText(c, texts[f]);
                    }
                }
                case DOUBLE -> writer.putDouble(c, types[f] == CdbType.DOUBLE ? doubles[f] : (double) longs[f]);
                case BOOLEAN -> writer.putBoolean(c, longs[f] != 0L);
                case SYMBOL, VARCHAR, JSON -> writer.putText(c, texts[f]);
                case DOUBLE_ARRAY -> writer.putDoubleArray(c, (double[]) arrays[f]);
                case LONG_ARRAY -> writer.putLongArray(c, (long[]) arrays[f]);
                case BINARY -> writer.putBinary(c, (byte[]) arrays[f]);
            }
        }
        writer.endRow();
    }

    private byte[] base64(final String tableName, final int f) {
        final String text = texts[f];
        if (text == null) {
            return null;
        }
        try {
            // the decoder takes text without its padding
            if (text.length() % 4 == 0) {
                return Base64.getDecoder().decode(text);
            }
        } catch (final IllegalArgumentException _) {
            // refused below: its message quotes a character, which may be anything
        }
        throw new CdbException("refuse text that is not padded base64 for BINARY column [table=" + tableName
                + ", column=" + names[f] + ", chars=" + text.length() + ']', -1);
    }

    private static double[] doubles(final long[] values) {
        if (values == null) {
            return null;
        }
        final double[] doubles = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            doubles[i] = values[i] == Long.MIN_VALUE ? Double.NaN : values[i];
        }
        return doubles;
    }

    // values has NULL elements only, as column() checked
    private static long[] nulls(final double[] values) {
        if (values == null) {
            return null;
        }
        final long[] nulls = new long[values.length];
        Arrays.fill(nulls, Long.MIN_VALUE);
        return nulls;
    }

    // the elements of a JSON array field, each a null or a number a scalar field of the element's type would take
    private Object jsonArray(final String tableName, final int f, final CdbType type) {
        final byte[] text = texts[f].getBytes(StandardCharsets.UTF_8);
        final JsonChildren elements = new JsonChildren();
        int count = 0;
        elements.open(text, 0, text.length);
        while (elements.next()) {
            count++;
        }
        final double[] doubleValues = type == CdbType.DOUBLE_ARRAY ? new double[count] : null;
        final long[] longValues = type == CdbType.LONG_ARRAY ? new long[count] : null;
        elements.open(text, 0, text.length);
        for (int i = 0; elements.next(); i++) {
            final byte first = text[elements.start()];
            final boolean isNull = first == 'n';
            final String element = isNull ? "null" : new String(text, elements.start(),
                    elements.end() - elements.start(), StandardCharsets.UTF_8);
            final boolean number = first == '-' || first >= '0' && first <= '9';
            final boolean whole = element.indexOf('.') < 0 && element.indexOf('e') < 0 && element.indexOf('E') < 0;
            if (!isNull && (!number || !whole && longValues != null)) {
                throw new CdbException("refuse array element of another type than its column's [table=" + tableName
                        + ", column=" + names[f] + ", columnType=" + type + ", index=" + i + ", element=" + element
                        + ']', -1);
            }
            try {
                final long longValue = isNull ? Long.MIN_VALUE : whole ? Long.parseLong(element) : 0L;
                if (longValues != null) {
                    longValues[i] = longValue;
                } else {
                    // the parse keeps the sign of -0, which a LONG has not
                    doubleValues[i] = isNull ? Double.NaN
                            : whole && longValue != 0L ? longValue : Double.parseDouble(element);
                    if (Double.isInfinite(doubleValues[i])) {
                        throw new NumberFormatException("infinite");
                    }
                }
            } catch (final NumberFormatException e) {
                throw new CdbException("array element out of range [table=" + tableName + ", column=" + names[f]
                        + ", columnType=" + type + ", index=" + i + ", element=" + element + ']', e);
            }
        }
        return longValues != null ? longValues : doubleValues;
    }

    @Override
    public void flush() {
        checkOpen();
        Throwable failure = null;
        try {
            commitTouched();
        } catch (final RuntimeException | Error e) {
            failure = e;
        }
        touched.clear();
        failure = tellExtended(failure);
        if (failure instanceof final Error e) {
            throw e;
        }
        if (failure != null) {
            throw (RuntimeException) failure;
        }
    }

    private void commitTouched() {
        int committed = 0;
        try {
            for (final TableWriter writer : touched) {
                final String name = writer.def().name();
                if (extended.contains(name)) {
                    // before reads see the column, so that nothing then goes by a view's state from before it
                    store.views().columnsChanging(name);
                }
                writer.commit();
                committed++;
                // kept before the views are told, as telling can fail: the commit holds, and a wait must cover it
                final ForceTicket ticket = writer.ticket();
                // a done ticket says nothing of the table's earlier commits: their ticket stays until a wait sees a
                // force or a cut of the log cover it; a later ticket replaces it, its record after theirs in one log
                if (ticket != ForceTicket.DONE) {
                    unforced.put(TableState.key(name), ticket);
                }
                if (extended.remove(name)) {
                    // before the next table's commit, as reads see the column from here on
                    store.views().columnsChanged(name);
                }
            }
        } catch (final RuntimeException e) {
            // the failed table's rows and those of the tables after it would otherwise ride on a later flush
            rollBack(touched.subList(committed, touched.size()), e);
            throw e;
        } catch (final Error e) {
            release(e);
            throw e;
        }
    }

    // tells of the columns a commit that failed left, as they can be the table's all the same; returns primary, or the
    // first failure of its own when null, with each later one added
    private Throwable tellExtended(final Throwable primary) {
        Throwable failure = primary;
        for (final String name : extended) {
            try {
                store.views().columnsChanged(name);
            } catch (final RuntimeException | Error e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        extended.clear();
        return failure;
    }

    /** A ticket that held is dropped; on a timeout or a failure the rest are kept for the next wait. */
    @Override
    public boolean awaitDurable(final long timeoutMillis) throws InterruptedException {
        long remainingNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        final Iterator<ForceTicket> tickets = unforced.values().iterator();
        while (tickets.hasNext()) {
            final long startNanos = System.nanoTime();
            if (!tickets.next().await(remainingNanos)) {
                return false;
            }
            tickets.remove();
            remainingNanos = Math.max(0L, remainingNanos - (System.nanoTime() - startNanos));
        }
        return true;
    }

    /** Rolls back every writer the appender holds and keeps them: a column only a refused row added goes too. */
    @Override
    public void discard() {
        checkOpen();
        table = null;
        fields = 0;
        touched.clear();
        extended.clear();
        final RuntimeException failure = rollBack(writers.values(), null);
        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        Throwable failure = null;
        try {
            flush();
        } catch (final RuntimeException | Error e) {
            failure = e;
        }
        failure = release(failure);
        if (failure instanceof final Error e) {
            throw e;
        }
        if (failure != null) {
            throw (RuntimeException) failure;
        }
    }

    // rolls back each of writers; returns primary, or a failure of its own when null, with each rollback failure added
    private static RuntimeException rollBack(
            final Collection<? extends TableWriter> writers,
            final RuntimeException primary
    ) {
        RuntimeException failure = primary;
        for (final TableWriter writer : writers) {
            try {
                writer.rollback();
            } catch (final RuntimeException e) {
                if (failure == null) {
                    failure = new CdbException("cannot roll back appender's writers", e);
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        return failure;
    }

    // closes the appender and every writer it holds; returns primary, or a failure of its own when null, with each
    // close failure added
    private Throwable release(final Throwable primary) {
        closed = true;
        touched.clear();
        final List<TableWriter> open = new ArrayList<>(writers.values());
        writers.clear();
        Throwable failure = primary;
        for (final TableWriter writer : open) {
            try {
                writer.close();
            } catch (final RuntimeException e) {
                if (failure == null) {
                    failure = new CdbException("cannot close appender's writers", e);
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        return failure;
    }

    private void add(final String column, final CdbType type) {
        checkOpen();
        if (table == null) {
            throw new CdbException("refuse field before table [column=" + column + ']', -1);
        }
        TableFiles.checkName(column, "column");
        if (fields == names.length) {
            final int grown = Growth.doubled(fields, "fields of a row");
            names = Arrays.copyOf(names, grown);
            types = Arrays.copyOf(types, grown);
            longs = Arrays.copyOf(longs, grown);
            lows = Arrays.copyOf(lows, grown);
            doubles = Arrays.copyOf(doubles, grown);
            texts = Arrays.copyOf(texts, grown);
            arrays = Arrays.copyOf(arrays, grown);
            jsonArrays = Arrays.copyOf(jsonArrays, grown);
            wireTexts = Arrays.copyOf(wireTexts, grown);
        }
        names[fields] = column;
        types[fields] = type;
        jsonArrays[fields] = false;
        wireTexts[fields] = false;
        fields++;
    }

    private static long designatedValue(
            final String name,
            final boolean nanosType,
            final long micros,
            final long nanos
    ) {
        if (nanosType) {
            if (nanos == Long.MIN_VALUE) {
                throw new CdbException("refuse designated timestamp out of nanosecond range [table=" + name
                        + ", micros=" + micros + ", min=" + Timestamps.NANOS_RANGE_MIN_MICROS
                        + ", max=" + Timestamps.NANOS_RANGE_MAX_MICROS + ']', -1);
            }
            return nanos;
        }
        if (micros < 0L || micros >= YEAR_10000_MICROS) {
            throw new CdbException("refuse designated timestamp out of range [table=" + name + ", micros=" + micros
                    + ", min=0, max=" + (YEAR_10000_MICROS - 1L) + ']', -1);
        }
        return micros;
    }

    private DefaultWriter writer(
            final String name,
            final long micros,
            final long nanos,
            final boolean explicitTimestamp,
            final IngestKind kind
    ) {
        final String key = TableState.key(name);
        final DefaultWriter open = writers.get(key);
        if (open != null) {
            return open;
        }
        final CdbException refused = unavailable.get(key);
        if (refused != null) {
            throw new CdbException(refused.getMessage(), refused);
        }
        // a drop between the create and the writer leaves nothing to write to: the line creates the table again
        for (int attempt = 1; ; attempt++) {
            final TableDef def = store.def(name);
            if (def == null) {
                final boolean createNanos = kind == IngestKind.ILP_NANOS;
                final CdbType type = createNanos ? CdbType.TIMESTAMP_NS : CdbType.TIMESTAMP;
                if (designatedField(name, TIMESTAMP, type, explicitTimestamp) < 0) {
                    designatedValue(name, createNanos, micros, nanos);
                }
                create(name, type);
            } else if (def.view() != null) {
                throw new CdbException("refuse to write rows of a materialized view, its query gives them [view=" + name
                        + ']', -1);
            } else if (explicitTimestamp) {
                designatedValue(name, def.hasNanosecondTimestamp(), micros, nanos);
            }
            final DefaultWriter writer;
            try {
                writer = store.writerUnlessDropped(name, writerWaitMillis);
            } catch (final CdbException e) {
                unavailable.put(key, e);
                throw e;
            }
            if (writer != null) {
                writers.put(key, writer);
                return writer;
            }
            if (attempt == writerAttempts) {
                throw new CdbException("refuse table dropped before each writer [table=" + name + ", attempts="
                        + attempt + ']', -1);
            }
        }
    }

    // The line's fields in order, followed by a designated timestamp if the line did not supply that field.
    private void create(final String name, final CdbType timestampType) {
        final List<ColumnDef> columns = new ArrayList<>(fields + 1);
        for (int f = 0; f < fields; f++) {
            if (indexOf(columns, names[f]) < 0) {
                columns.add(new ColumnDef(names[f], types[f]));
            }
        }
        int ts = indexOf(columns, TIMESTAMP);
        if (ts < 0) {
            ts = columns.size();
            columns.add(new ColumnDef(TIMESTAMP, timestampType));
        }
        store.create(new TableDef(name, columns, ts, PartitionBy.DAY, List.of(), 0L), true);
    }

    private int designatedField(
            final String name,
            final String designated,
            final CdbType timestampType,
            final boolean explicitTimestamp
    ) {
        int last = -1;
        for (int f = 0; f < fields; f++) {
            if (!designated.equalsIgnoreCase(names[f])) {
                continue;
            }
            if (explicitTimestamp) {
                throw new CdbException("refuse field named as the designated timestamp of a row with its own time"
                        + " [table=" + name + ", column=" + names[f] + ']', -1);
            }
            if (types[f] != timestampType) {
                throw new CdbException("refuse field named as the designated timestamp of another type [table=" + name
                        + ", column=" + names[f] + ", type=" + types[f] + ", designatedType=" + timestampType + ']',
                        -1);
            }
            if (longs[f] == Long.MIN_VALUE) {
                throw new CdbException("refuse row without designated timestamp [table=" + name + ']', -1);
            }
            last = f;
        }
        return last;
    }

    /**
     * The column of field {@code f}, added to the table when missing; a field of a type it cannot take fails. Column
     * {@code next} is tried first: a sender names a row's fields in the table's order more often than not, and a search
     * from the first column for each would cost the square of the row's width.
     */
    private int column(final TableWriter writer, final int f, final int next, final IngestKind kind) {
        final List<ColumnDef> known = writer.def().columns();
        final int c = next < known.size() && known.get(next).name().equalsIgnoreCase(names[f])
                ? next : writer.def().columnIndex(names[f]);
        if (c < 0) {
            final int added = writer.addColumn(new ColumnDef(names[f], types[f]));
            extended.add(writer.def().name());
            return added;
        }
        if (writer.def().columns().get(c).generated() != null) {
            throw new CdbException("refuse field of a generated column [table=" + writer.def().name() + ", column="
                    + names[f] + ']', -1);
        }
        final CdbType column = writer.def().columns().get(c).type();
        final CdbType field = types[f];
        // QuestDB's LineWalAppender casts an integer into TIMESTAMP as its microseconds and a boolean into LONG or
        // DOUBLE as 1 or 0, the designated timestamp aside; a boolean field holds 1 or 0 in longs already
        final boolean fits = column == field
                || column == CdbType.DOUBLE && (field == CdbType.LONG || field == CdbType.BOOLEAN)
                || column == CdbType.LONG && field == CdbType.BOOLEAN
                || column.isTimestamp() && (field == CdbType.LONG || field.isTimestamp()
                        || kind == IngestKind.JSON && column == CdbType.TIMESTAMP_NS && field == CdbType.VARCHAR)
                || column == CdbType.VARCHAR && field == CdbType.SYMBOL
                || column == CdbType.SYMBOL && field == CdbType.VARCHAR
                || (column == CdbType.JSON || column == CdbType.UUID)
                        && (field == CdbType.VARCHAR || field == CdbType.SYMBOL)
                || column.isArray() && jsonArrays[f]
                || column == CdbType.BINARY && wireTexts[f]
                || column == CdbType.DOUBLE_ARRAY && field == CdbType.LONG_ARRAY
                || column == CdbType.LONG_ARRAY && field == CdbType.DOUBLE_ARRAY && isAllNull((double[]) arrays[f]);
        if (!fits) {
            throw new CdbException("refuse field of another type than its column [table=" + writer.def().name()
                    + ", column=" + names[f] + ", columnType=" + column + ", fieldType=" + field + ']', -1);
        }
        return c;
    }

    // true for an empty array and for no array too: nothing in it says which type it is
    private static boolean isAllNull(final double[] values) {
        if (values != null) {
            for (final double value : values) {
                if (!Double.isNaN(value)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static int indexOf(final List<ColumnDef> columns, final String name) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    private void checkOpen() {
        if (closed) {
            throw new CdbException("refuse use of closed appender", -1);
        }
    }
}
