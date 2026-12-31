package dev.marregui.cdb.internal.store.files;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

/**
 * The text files of a table folder. {@code _meta}: one {@code key=value} per line, {@code format} first (the version
 * of every file layout in the folder), then {@code name}, {@code partitionBy}, {@code timestamp} (the designated
 * column's index, -1 for none), {@code ttl} (microseconds, or calendar months when negative), {@code dedup} (key
 * names, comma-separated) and one {@code col=<name>:<TYPE>} per column; from format 2 a SYMBOL column adds
 * {@code :capacity=<n>}, then {@code :nocache} when its dictionary is not cached and
 * {@code :index=<block capacity>} when it is indexed. A generated column, only in format 7, ends with
 * {@code :generated=<text|json>,<source column>,<Base64 of its path>}. A table whose partitions the store compresses
 * by itself has a line {@code compressed=true}, only in format 9. A materialised view's table, only in format 10, has
 * {@code view=<Base64 of its query>}, {@code refresh=<kind>:<period in microseconds>} and, per table it reads,
 * {@code viewInput=<mapping>,<bucket count>,<bucket unit, - for none>,<before>,<after>,<table>}, the last two times in
 * microseconds, and {@code nullBooleans=true}, only in format 11, for a view with {@link ViewDef#nullBooleans}. A
 * BOOLEAN column that can be NULL adds {@code :nullable}, only in format 11; one without it was made by an earlier
 * release and keeps {@code false} for a missing value. Format 1 is still read, its SYMBOL columns taking
 * cdb's defaults. {@code _txn}: the transaction number, then one {@code <folder>\t<rows>\t<columns>} line per
 * partition. The checkpoint writes attached
 * partitions in time order, then detached partitions in time order. The third field counts the leading columns with
 * files and defaults to -1 when absent. A detached entry has an {@code @detached=} prefix, which older readers
 * refuse. A partition whose column files are compressed has an {@code @packed=} prefix, before the detached one if
 * both, so that a release that cannot read those files refuses the table rather than miss them. A partition that late
 * rows cut into parts has one line per part, in time order, each with an {@code @part=} prefix before any other, which
 * a release that knows one folder per partition refuses. A detached
 * partition kept as Parquet has an {@code @parquet=} prefix and two more fields, its smallest and largest designated
 * timestamps, as its folder holds only {@link #PARQUET_FILE}.
 * A commit that drops or renames a column writes {@code _meta.prev} before it replaces {@code _meta}. It contains
 * {@code txn=<n>}, the commit's transaction, then
 * {@code _meta} as it was; a {@code _txn} older than {@code n} pairs with that definition. Unknown keys, options and
 * other formats are refused, not skipped.
 */
public final class TableFiles {

    public static final String META = "_meta";
    public static final String TXN = "_txn";
    // the definition before a column drop or rename, kept until the change's _txn holds
    public static final String META_PREV = "_meta.prev";
    private static final String PREV_TXN = "txn=";
    // a dropped table's marker: the drop's commit point, so an open deletes the folder holding it
    public static final String DROPPED = "_dropped";
    // the lines a checkpoint adds to _txn, after the partitions
    private static final String COLUMNS = "@columns=";
    private static final String TTL = "@ttl=";
    private static final String SYM = "@sym=";
    private static final String DETACHED = "@detached=";
    private static final String PARQUET = "@parquet=";
    private static final String PACKED = "@packed=";
    private static final String PART = "@part=";
    /** What the compressed file of a column is named after the column, in the place of {@code .d}. */
    public static final String PACKED_SUFFIX = ".z";
    /** The one file of a detached partition kept as Parquet. */
    public static final String PARQUET_FILE = "data.parquet";
    /** The lowest format written: one every release opens. */
    public static final int FORMAT = 2;
    private static final int JSON_SCHEMA_FORMAT = 3;
    private static final int TIMESTAMP_NS_FORMAT = 4;
    private static final int UUID_FORMAT = 5;
    private static final int ARRAY_FORMAT = 6;
    private static final int GENERATED_FORMAT = 7;
    private static final int BINARY_FORMAT = 8;
    private static final int COMPRESSED_FORMAT = 9;
    private static final int VIEW_FORMAT = 10;
    private static final int NULL_BOOLEAN_FORMAT = 11;
    private static final int NEWEST_FORMAT = NULL_BOOLEAN_FORMAT;
    // the option of a BOOLEAN column that can be NULL; one without it keeps false for a missing value
    private static final String NULLABLE = "nullable";
    private static final String NO_UNIT = "-";
    private static final int VIEW_INPUT_FIELDS = 6;
    // the last option of a generated column, then how its lookup gives the value
    private static final String GENERATED = "generated=";
    private static final String AS_TEXT = "text";
    private static final String AS_JSON = "json";

    /** The format before {@link #FORMAT}, still read: its columns carry no options. */
    static final int PREVIOUS_FORMAT = 1;

    private TableFiles() {
    }

    /**
     * One partition named by {@code _txn}: its version folder, row count and the leading columns of the definition
     * with files in it, -1 when the line was written without them. A Parquet entry is detached and carries the range
     * of its designated timestamps, which its folder's file holds but the store does not read at open. A packed one
     * has compressed column files, and is not a Parquet one.
     */
    public record Entry(String folder, long rows, int columns, boolean detached, boolean parquet, long minTimestamp,
            long maxTimestamp, boolean packed) {

        /** An entry in Parquet or plain column files. */
        public Entry(final String folder, final long rows, final int columns, final boolean detached,
                final boolean parquet, final long minTimestamp, final long maxTimestamp) {
            this(folder, rows, columns, detached, parquet, minTimestamp, maxTimestamp, false);
        }

        public Entry(final String folder, final long rows, final int columns) {
            this(folder, rows, columns, false);
        }

        public Entry(final String folder, final long rows, final int columns, final boolean detached) {
            this(folder, rows, columns, detached, false, Long.MIN_VALUE, Long.MIN_VALUE);
        }
    }

    /** The content of {@code _meta.prev}: the transaction of the column change and the {@code _meta} text before it. */
    public record Prev(long txn, String meta) {
    }

    /**
     * The committed transaction recorded in {@code _txn}, as of the last checkpoint: its partitions, the number of
     * columns and the TTL of the definition it was taken at, and per column the byte length of its symbol file then
     * (-1 for a column that is not a SYMBOL). A file written before the log names no definition: {@code columns} is -1
     * and {@code symbolBytes} empty, and the table's {@code _meta} and symbol files are taken as they are.
     */
    public record Txn(long number, List<Entry> partitions, int columns, long ttlMicrosOrMonths, long[] symbolBytes) {

        public Txn {
            partitions = List.copyOf(partitions);
            symbolBytes = symbolBytes.clone();
        }

        /** A transaction in the format written before the log. */
        public Txn(final long number, final List<Entry> partitions) {
            this(number, partitions, -1, 0L, new long[0]);
        }

        /** True when the file named the definition and symbol lengths of its checkpoint. */
        public boolean checkpointed() {
            return columns >= 0;
        }

        @Override
        public long[] symbolBytes() {
            return symbolBytes.clone();
        }
    }

    public static String encodeMeta(final TableDef def) {
        final StringBuilder sb = new StringBuilder(128);
        sb.append("format=").append(format(def)).append('\n');
        sb.append("name=").append(def.name()).append('\n');
        sb.append("partitionBy=").append(def.partitionBy().name()).append('\n');
        sb.append("timestamp=").append(def.timestampIndex()).append('\n');
        sb.append("ttl=").append(def.ttlMicrosOrMonths()).append('\n');
        sb.append("dedup=").append(String.join(",", def.dedupKeys())).append('\n');
        if (def.compressed()) {
            sb.append("compressed=true\n");
        }
        final ViewDef view = def.view();
        if (view != null) {
            sb.append("view=").append(Base64.getEncoder()
                    .encodeToString(view.query().getBytes(StandardCharsets.UTF_8))).append('\n');
            sb.append("refresh=").append(view.refresh().kind().name()).append(':').append(view.refresh().micros())
                    .append('\n');
            for (final ViewInput input : view.inputs()) {
                sb.append("viewInput=").append(input.mapping().name()).append(',').append(input.bucketCount())
                        .append(',').append(input.bucketUnit() == null ? NO_UNIT : input.bucketUnit()).append(',')
                        .append(input.beforeMicros()).append(',').append(input.afterMicros()).append(',')
                        .append(input.table()).append('\n');
            }
            if (view.nullBooleans()) {
                sb.append("nullBooleans=true\n");
            }
        }
        for (final ColumnDef column : def.columns()) {
            sb.append("col=").append(column.name()).append(':').append(column.type().name());
            if (column.type() == CdbType.SYMBOL) {
                sb.append(":capacity=").append(column.symbolCapacity());
                if (!column.symbolCached()) {
                    sb.append(":nocache");
                }
                if (column.indexed()) {
                    sb.append(":index=").append(column.indexBlockCapacity());
                }
            }
            if (canBeNull(column)) {
                sb.append(':').append(NULLABLE);
            }
            if (column.schema() != null) {
                sb.append(column.pending() ? ":stagedSchema=" : ":schema=").append(Base64.getEncoder()
                        .encodeToString(column.schema().text().getBytes(StandardCharsets.UTF_8)));
            }
            final Generated generated = column.generated();
            if (generated != null) {
                sb.append(':').append(GENERATED).append(generated.asText() ? AS_TEXT : AS_JSON).append(',')
                        .append(generated.source()).append(',').append(Base64.getEncoder()
                        .encodeToString(generated.path().text().getBytes(StandardCharsets.UTF_8)));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    public static TableDef decodeMeta(final String text, final String source) {
        String name = null;
        PartitionBy partitionBy = null;
        int timestamp = -1;
        long ttlMicrosOrMonths = 0L;
        List<String> dedup = List.of();
        boolean compressed = false;
        String query = null;
        RefreshPolicy refresh = null;
        boolean nullBooleans = false;
        final List<ViewInput> inputs = new ArrayList<>();
        final List<ColumnDef> columns = new ArrayList<>();
        int format = 0;
        try {
            for (final String line : text.split("\n")) {
                if (line.isEmpty()) {
                    continue;
                }
                final int eq = line.indexOf('=');
                if (eq < 0) {
                    throw corrupt(source, line);
                }
                final String key = line.substring(0, eq);
                final String value = line.substring(eq + 1);
                switch (key) {
                    case "format" -> {
                        format = Integer.parseInt(value);
                        if (format < PREVIOUS_FORMAT || format > NEWEST_FORMAT) {
                            throw new CdbException("refuse table of unknown format [file=" + source + ", format="
                                    + value + ", supported=" + PREVIOUS_FORMAT + ".." + NEWEST_FORMAT + ']', -1);
                        }
                    }
                    case "name" -> name = value;
                    case "partitionBy" -> partitionBy = PartitionBy.valueOf(value);
                    case "timestamp" -> timestamp = Integer.parseInt(value);
                    case "ttl" -> ttlMicrosOrMonths = Long.parseLong(value);
                    case "dedup" -> dedup = value.isEmpty() ? List.of() : List.of(value.split(","));
                    case "compressed" -> {
                        if (format < COMPRESSED_FORMAT || !value.equals("true")) {
                            throw corrupt(source, line);
                        }
                        compressed = true;
                    }
                    case "nullBooleans" -> {
                        if (format < NULL_BOOLEAN_FORMAT || !value.equals("true")) {
                            throw corrupt(source, line);
                        }
                        nullBooleans = true;
                    }
                    case "view", "refresh", "viewInput" -> {
                        if (format < VIEW_FORMAT) {
                            throw corrupt(source, line);
                        }
                        switch (key) {
                            case "view" -> query = new String(Base64.getDecoder().decode(value),
                                    StandardCharsets.UTF_8);
                            case "refresh" -> refresh = refresh(value, source, line);
                            default -> inputs.add(viewInput(value, source, line));
                        }
                    }
                    case "col" -> columns.add(column(value, format, source, line, name));
                    default -> throw corrupt(source, line);
                }
            }
        } catch (final IllegalArgumentException e) {
            throw new CdbException("cannot read table definition [file=" + source + ']', e);
        }
        if (format == 0 || name == null || partitionBy == null) {
            throw new CdbException("cannot read table definition [file=" + source
                    + ", missing=format|name|partitionBy]", -1);
        }
        if ((query == null) != (refresh == null) || (query == null) != inputs.isEmpty()
                || query == null && nullBooleans) {
            throw new CdbException("cannot read materialized view definition [file=" + source
                    + ", missing=view|refresh|viewInput]", -1);
        }
        final TableDef def = new TableDef(name, columns, timestamp, partitionBy, dedup, ttlMicrosOrMonths,
                compressed, query == null ? null : new ViewDef(query, refresh, inputs, nullBooleans));
        for (final ColumnDef column : columns) {
            if (column.generated() != null) {
                checkSource(def, column, source);
            }
        }
        return def;
    }

    private static void checkSource(final TableDef def, final ColumnDef column, final String file) {
        final int c = def.columnIndex(column.generated().source());
        if (c < 0 || def.columns().get(c).type() != CdbType.JSON || def.columns().get(c).generated() != null) {
            throw new CdbException("cannot read generated column without its JSON column [file=" + file + ", column="
                    + column.name() + ", source=" + column.generated().source() + ']', -1);
        }
    }

    private static RefreshPolicy refresh(final String value, final String source, final String line) {
        final int colon = value.indexOf(':');
        if (colon < 0) {
            throw corrupt(source, line);
        }
        return new RefreshPolicy(RefreshPolicy.Kind.valueOf(value.substring(0, colon)),
                Long.parseLong(value.substring(colon + 1)));
    }

    // the table's name last, as it may have a comma
    private static ViewInput viewInput(final String value, final String source, final String line) {
        final String[] fields = value.split(",", VIEW_INPUT_FIELDS);
        if (fields.length != VIEW_INPUT_FIELDS || fields[VIEW_INPUT_FIELDS - 1].isEmpty()) {
            throw corrupt(source, line);
        }
        return new ViewInput(fields[5], ViewMapping.valueOf(fields[0]), Long.parseLong(fields[1]),
                fields[2].equals(NO_UNIT) ? null : fields[2], Long.parseLong(fields[3]), Long.parseLong(fields[4]));
    }

    /** The format {@code _meta} is written in for {@code def}: the lowest that has all it declares. */
    public static int format(final TableDef def) {
        if (def.columns().stream().anyMatch(TableFiles::canBeNull)
                || def.view() != null && def.view().nullBooleans()) {
            return NULL_BOOLEAN_FORMAT;
        }
        if (def.view() != null) {
            return VIEW_FORMAT;
        }
        int format = def.compressed() ? COMPRESSED_FORMAT : FORMAT;
        for (final ColumnDef column : def.columns()) {
            format = Math.max(format, column.generated() != null ? GENERATED_FORMAT
                    : column.schema() != null ? JSON_SCHEMA_FORMAT : leastFormat(column.type()));
        }
        return format;
    }

    public static String encodeTxn(final long number, final List<Entry> partitions) {
        final StringBuilder sb = new StringBuilder(32 + 32 * partitions.size());
        sb.append(number).append('\n');
        final Set<String> names = new HashSet<>();
        final Set<String> parted = new HashSet<>();
        for (final Entry entry : partitions) {
            final String name = partitionName(entry.folder());
            if (!names.add(name)) {
                parted.add(name);
            }
        }
        for (final Entry entry : partitions) {
            if (parted.contains(partitionName(entry.folder()))) {
                sb.append(PART);
            }
            if (entry.parquet()) {
                sb.append(PARQUET).append(entry.folder()).append('\t').append(entry.rows()).append('\t')
                        .append(entry.columns()).append('\t').append(entry.minTimestamp()).append('\t')
                        .append(entry.maxTimestamp()).append('\n');
                continue;
            }
            if (entry.packed()) {
                sb.append(PACKED);
            }
            if (entry.detached()) {
                sb.append(DETACHED);
            }
            sb.append(entry.folder()).append('\t').append(entry.rows());
            if (entry.columns() >= 0) {
                sb.append('\t').append(entry.columns());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * {@code txn} as a checkpoint writes it: its attached and detached partitions, then {@code @columns=},
     * {@code @ttl=} and one
     * {@code @sym=<column>:<bytes>} line per SYMBOL column. The {@code @} lines hold no tab, so an engine from before
     * the log refuses the file rather than open a table whose last commits only its log holds.
     */
    public static String encodeTxn(final Txn txn) {
        final StringBuilder sb = new StringBuilder(encodeTxn(txn.number(), txn.partitions()));
        sb.append(COLUMNS).append(txn.columns()).append('\n');
        sb.append(TTL).append(txn.ttlMicrosOrMonths()).append('\n');
        final long[] symbolBytes = txn.symbolBytes();
        for (int c = 0; c < symbolBytes.length; c++) {
            if (symbolBytes[c] >= 0L) {
                sb.append(SYM).append(c).append(':').append(symbolBytes[c]).append('\n');
            }
        }
        return sb.toString();
    }

    public static Txn decodeTxn(final String text, final String source) {
        final String[] lines = text.split("\n", -1);
        try {
            final long number = Long.parseLong(lines[0]);
            final List<Entry> partitions = new ArrayList<>(lines.length);
            int columns = -1;
            long ttlMicrosOrMonths = 0L;
            final List<long[]> symbols = new ArrayList<>();
            for (int i = 1; i < lines.length; i++) {
                if (lines[i].isEmpty()) {
                    continue;
                }
                if (lines[i].startsWith(COLUMNS)) {
                    columns = Integer.parseInt(lines[i].substring(COLUMNS.length()));
                    if (columns < 0 || columns > TableDef.MAX_COLUMNS) {
                        throw new CdbException("refuse checkpoint column count outside supported range [file="
                                + source + ", columns=" + columns + ", limit=" + TableDef.MAX_COLUMNS + ']', -1);
                    }
                    continue;
                }
                if (lines[i].startsWith(TTL)) {
                    ttlMicrosOrMonths = Long.parseLong(lines[i].substring(TTL.length()));
                    continue;
                }
                if (lines[i].startsWith(SYM)) {
                    final String value = lines[i].substring(SYM.length());
                    final int colon = value.indexOf(':');
                    if (colon <= 0) {
                        throw corrupt(source, lines[i]);
                    }
                    final long column = Integer.parseInt(value.substring(0, colon));
                    final long bytes = Long.parseLong(value.substring(colon + 1));
                    if (column < 0L || bytes < 0L) {
                        throw corrupt(source, lines[i]);
                    }
                    symbols.add(new long[] {column, bytes});
                    continue;
                }
                // the folders tell the parts of one partition; the mark only has an older engine refuse the file
                lines[i] = lines[i].startsWith(PART) ? lines[i].substring(PART.length()) : lines[i];
                if (lines[i].startsWith(PARQUET)) {
                    partitions.add(parquetEntry(lines[i], source));
                    continue;
                }
                final boolean packed = lines[i].startsWith(PACKED);
                final int name = packed ? PACKED.length() : 0;
                final boolean detached = lines[i].startsWith(DETACHED, name);
                final int start = detached ? name + DETACHED.length() : name;
                if (lines[i].startsWith("@", start)) {
                    throw corrupt(source, lines[i]);
                }
                final int tab = lines[i].indexOf('\t');
                if (tab <= start) {
                    throw corrupt(source, lines[i]);
                }
                final int second = lines[i].indexOf('\t', tab + 1);
                final long rows = Long.parseLong(second < 0 ? lines[i].substring(tab + 1)
                        : lines[i].substring(tab + 1, second));
                final int columnCount = second < 0 ? -1 : Integer.parseInt(lines[i].substring(second + 1));
                if (rows <= 0L || second >= 0 && columnCount < 0) {
                    throw corrupt(source, lines[i]);
                }
                partitions.add(new Entry(lines[i].substring(start, tab), rows, columnCount, detached, false,
                        Long.MIN_VALUE, Long.MIN_VALUE, packed));
            }
            if (columns < 0) {
                if (!symbols.isEmpty()) {
                    throw corrupt(source, "@sym without @columns");
                }
                return new Txn(number, partitions);
            }
            final long[] symbolBytes = new long[columns];
            Arrays.fill(symbolBytes, -1L);
            for (final long[] symbol : symbols) {
                if (symbol[0] >= columns) {
                    throw corrupt(source, SYM + symbol[0] + ':' + symbol[1]);
                }
                symbolBytes[(int) symbol[0]] = symbol[1];
            }
            return new Txn(number, partitions, columns, ttlMicrosOrMonths, symbolBytes);
        } catch (final NumberFormatException e) {
            throw new CdbException("cannot read transaction [file=" + source + ']', e);
        }
    }

    // @parquet=<folder>\t<rows>\t<columns>\t<min>\t<max>: every field present, rows and columns positive, min <= max
    private static Entry parquetEntry(final String line, final String source) {
        final String[] fields = line.substring(PARQUET.length()).split("\t", -1);
        if (fields.length != 5 || fields[0].isEmpty()) {
            throw corrupt(source, line);
        }
        final long rows = Long.parseLong(fields[1]);
        final int columns = Integer.parseInt(fields[2]);
        final long min = Long.parseLong(fields[3]);
        final long max = Long.parseLong(fields[4]);
        if (rows <= 0L || columns <= 0 || min > max) {
            throw corrupt(source, line);
        }
        return new Entry(fields[0], rows, columns, true, true, min, max);
    }

    public static String encodePrev(final Prev prev) {
        return PREV_TXN + prev.txn() + '\n' + prev.meta();
    }

    public static Prev decodePrev(final String text, final String source) {
        final int nl = text.indexOf('\n');
        if (!text.startsWith(PREV_TXN) || nl < 0) {
            throw corrupt(source, nl < 0 ? text : text.substring(0, nl));
        }
        try {
            final long txn = Long.parseLong(text.substring(PREV_TXN.length(), nl));
            if (txn <= 0L) {
                throw corrupt(source, text.substring(0, nl));
            }
            return new Prev(txn, text.substring(nl + 1));
        } catch (final NumberFormatException e) {
            throw new CdbException("cannot read previous table definition [file=" + source + ']', e);
        }
    }

    private static boolean canBeNull(final ColumnDef column) {
        return column.type() == CdbType.BOOLEAN && !column.nullAsFalse();
    }

    // the first format whose readers know type: a table is written in the lowest, from FORMAT on, its columns allow
    private static int leastFormat(final CdbType type) {
        return switch (type) {
            case TIMESTAMP_NS -> TIMESTAMP_NS_FORMAT;
            case UUID -> UUID_FORMAT;
            case DOUBLE_ARRAY, LONG_ARRAY -> ARRAY_FORMAT;
            case BINARY -> BINARY_FORMAT;
            case BOOLEAN, DOUBLE, JSON, LONG, SYMBOL, TIMESTAMP, VARCHAR -> PREVIOUS_FORMAT;
        };
    }

    /** The bytes a row takes in a column's {@code .d} file of {@code type}; -1 for a type whose values vary. */
    public static int width(final CdbType type) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE -> Long.BYTES;
            case UUID -> Uuids.BYTES;
            case BOOLEAN -> 1;
            case SYMBOL -> Integer.BYTES;
            case VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> -1;
        };
    }

    /** The bytes the length of each value of a variable-length {@code type} is a multiple of. */
    public static int unit(final CdbType type) {
        return type.isArray() ? Long.BYTES : 1;
    }

    /** What a message calls the values of a variable-length {@code type}. */
    public static String valueName(final CdbType type) {
        return type.isArray() ? "array" : type == CdbType.BINARY ? "binary" : "text";
    }

    /** The fixed byte count in a native column's data file or, for variable-width data, its index file. */
    public static long fixedBytes(final CdbType type, final long rows) {
        return Math.multiplyExact(rows, type.isVariable() ? Long.BYTES : width(type));
    }

    /** The folder of the partition starting at {@code lowerBound}, version {@code txn}, named as QuestDB names it. */
    public static String folder(final long lowerBound, final PartitionBy partitionBy, final long txn) {
        return partitionName(lowerBound, partitionBy) + '.' + txn;
    }

    /**
     * The folder of part {@code part} of those one transaction writes of a partition: {@link #folder(long, PartitionBy,
     * long)} for the first, 0, then that with a second number.
     */
    public static String folder(final long lowerBound, final PartitionBy partitionBy, final long txn,
            final int part) {
        final String first = folder(lowerBound, partitionBy, txn);
        return part == 0 ? first : first + '.' + part;
    }

    // the partition a folder is a version of: no partition's name has a dot
    private static String partitionName(final String folder) {
        final int dot = folder.indexOf('.');
        return dot < 0 ? folder : folder.substring(0, dot);
    }

    /** The name of the partition starting at {@code lowerBound}, as QuestDB names it: its folder without the txn. */
    public static String partitionName(final long lowerBound, final PartitionBy partitionBy) {
        if (partitionBy == PartitionBy.NONE) {
            return "default";
        }
        final ZonedDateTime t = Instant.ofEpochSecond(Math.floorDiv(lowerBound, 1_000_000L)).atZone(ZoneOffset.UTC);
        return switch (partitionBy) {
            case HOUR -> String.format(Locale.ROOT, "%04d-%02d-%02dT%02d", t.getYear(), t.getMonthValue(),
                    t.getDayOfMonth(), t.getHour());
            case DAY -> String.format(Locale.ROOT, "%04d-%02d-%02d", t.getYear(), t.getMonthValue(), t.getDayOfMonth());
            case WEEK -> String.format(Locale.ROOT, "%04d-W%02d", t.get(IsoFields.WEEK_BASED_YEAR),
                    t.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
            case MONTH -> String.format(Locale.ROOT, "%04d-%02d", t.getYear(), t.getMonthValue());
            case YEAR -> String.format(Locale.ROOT, "%04d", t.getYear());
            case NONE -> "default";
        };
    }

    /**
     * Refuses a table or column name that cannot be a file name or a {@code _meta} value: empty, with a path separator,
     * a control character, {@code :} or {@code ,}, or starting with {@code .}.
     */
    public static void checkName(final String name, final String what) {
        boolean ok = name != null && !name.isEmpty() && name.charAt(0) != '.';
        for (int i = 0; ok && i < name.length(); i++) {
            final char c = name.charAt(i);
            ok = c >= ' ' && c != '/' && c != '\\' && c != ':' && c != ',' && c != 0x7f;
        }
        if (!ok) {
            throw new CdbException("refuse " + what + " name [name=" + name + ']', -1);
        }
    }

    /**
     * One {@code col} value: the name ends at the first {@code :} ({@link #checkName} refuses one in a name), then the
     * type, then, from format 2 and only on a SYMBOL, its options; one left out keeps QuestDB's default. A generated
     * column's last option says how it is computed.
     */
    private static ColumnDef column(
            final String value,
            final int format,
            final String source,
            final String line,
            final String table
    ) {
        final int last = value.lastIndexOf(':');
        if (format < GENERATED_FORMAT || last < 0 || !value.startsWith(GENERATED, last + 1)) {
            return plainColumn(value, format, source, line, table);
        }
        final String[] parts = value.substring(last + 1 + GENERATED.length()).split(",", -1);
        if (parts.length != 3 || !parts[0].equals(AS_TEXT) && !parts[0].equals(AS_JSON)) {
            throw corrupt(source, line);
        }
        final JsonPath path;
        try {
            path = JsonPath.parse(new String(Base64.getDecoder().decode(parts[2]), StandardCharsets.UTF_8));
        } catch (final IllegalArgumentException | CdbException failure) {
            throw new CdbException("cannot read path of generated column [file=" + source + ", table=" + table
                    + ", line=" + line + ']', failure);
        }
        return plainColumn(value.substring(0, last), format, source, line, table).withGenerated(
                new Generated(parts[1], path, parts[0].equals(AS_TEXT)));
    }

    private static ColumnDef plainColumn(
            final String value,
            final int format,
            final String source,
            final String line,
            final String table
    ) {
        final String[] parts = value.split(":", -1);
        if (parts.length < 2 || parts[0].isEmpty()) {
            throw corrupt(source, line);
        }
        final CdbType type = CdbType.valueOf(parts[1]);
        if (format < leastFormat(type)) {
            throw corrupt(source, line);
        }
        if (parts.length == 2) {
            final ColumnDef column = new ColumnDef(parts[0], type);
            return type == CdbType.BOOLEAN ? column.asNullAsFalse() : column;
        }
        if (format >= NULL_BOOLEAN_FORMAT && type == CdbType.BOOLEAN && parts.length == 3
                && parts[2].equals(NULLABLE)) {
            return new ColumnDef(parts[0], type);
        }
        if (format >= JSON_SCHEMA_FORMAT && type == CdbType.JSON && parts.length == 3) {
            final String option = parts[2];
            final boolean pending = option.startsWith("stagedSchema=");
            if (pending || option.startsWith("schema=")) {
                try {
                    final byte[] schema = Base64.getDecoder().decode(option.substring(option.indexOf('=') + 1));
                    return new ColumnDef(parts[0], type).withSchema(JsonSchema.compile(
                            new String(schema, StandardCharsets.UTF_8)), pending);
                } catch (final IllegalArgumentException | CdbException failure) {
                    throw new CdbException("cannot read table JSON schema [file=" + source + ", table=" + table
                            + ", column=" + parts[0] + ']', failure);
                }
            }
        }
        if (format < FORMAT || type != CdbType.SYMBOL) {
            throw corrupt(source, line);
        }
        int capacity = ColumnDef.DEFAULT_SYMBOL_CAPACITY;
        boolean cached = true;
        boolean indexed = false;
        int indexCapacity = ColumnDef.DEFAULT_INDEX_BLOCK_CAPACITY;
        for (int i = 2; i < parts.length; i++) {
            final String option = parts[i];
            if (option.startsWith("capacity=")) {
                capacity = Integer.parseInt(option.substring("capacity=".length()));
            } else if (option.equals("nocache")) {
                cached = false;
            } else if (option.startsWith("index=")) {
                indexed = true;
                indexCapacity = Integer.parseInt(option.substring("index=".length()));
            } else {
                throw corrupt(source, line);
            }
        }
        return new ColumnDef(parts[0], type, capacity, cached, indexed, indexCapacity);
    }

    private static CdbException corrupt(final String source, final String line) {
        return new CdbException("cannot read table file line [file=" + source + ", line=" + line + ']', -1);
    }
}
