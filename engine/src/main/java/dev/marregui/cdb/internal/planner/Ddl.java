package dev.marregui.cdb.internal.planner;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Maps SQL type names and table definitions to the store's types, and plans schema changes and backups.
 */
final class Ddl {

    // partition names as QuestDB writes them, one shape per unit: 2026-11-14T10, 2026-11-14, 2026-W46, 2026-11, 2026
    private static final Pattern HOUR_NAME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}");
    private static final Pattern DAY_NAME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern WEEK_NAME = Pattern.compile("(\\d{4})-W(\\d{2})");
    private static final Pattern MONTH_NAME = Pattern.compile("\\d{4}-\\d{2}");
    private static final Pattern YEAR_NAME = Pattern.compile("\\d{4}");

    /** QuestDB's {@code MIN_SYMBOL_CAPACITY}. */
    private static final long MIN_SYMBOL_CAPACITY = 2;

    /** QuestDB's {@code MAX_SYMBOL_CAPACITY}, {@code ceilPow2(Integer.MAX_VALUE)}: 2^30. */
    private static final long MAX_SYMBOL_CAPACITY = 1L << 30;

    /** QuestDB's {@code MAX_SYMBOL_CAPACITY_CACHED}, {@code ceilPow2(30_000_000)}. */
    private static final long MAX_SYMBOL_CAPACITY_CACHED = 1L << 25;

    /** QuestDB's {@code MIN_INDEX_VALUE_BLOCK_SIZE}. */
    private static final long MIN_INDEX_BLOCK_CAPACITY = 2;

    /** QuestDB's {@code MAX_INDEX_VALUE_BLOCK_SIZE}, {@code ceilPow2(8 * 1024 * 1024)}. */
    private static final long MAX_INDEX_BLOCK_CAPACITY = 1L << 23;

    private Ddl() {
    }

    /** Maps cdb types and compatible aliases, including the casts pgjdbc emits in simple-query mode. */
    static CdbType type(final String name, final int pos) {
        return switch (name.toUpperCase(Locale.ROOT)) {
            case "LONG", "BIGINT", "INT", "INTEGER", "SMALLINT", "SHORT", "BYTE", "INT8", "INT4", "INT2" ->
                    CdbType.LONG;
            case "DOUBLE", "FLOAT", "FLOAT8", "FLOAT4", "REAL" -> CdbType.DOUBLE;
            case "BOOLEAN", "BOOL" -> CdbType.BOOLEAN;
            case "TIMESTAMP", "TIMESTAMPTZ", "DATE" -> CdbType.TIMESTAMP;
            case "TIMESTAMP_NS" -> CdbType.TIMESTAMP_NS;
            case "SYMBOL" -> CdbType.SYMBOL;
            case "VARCHAR", "TEXT", "STRING", "CHAR" -> CdbType.VARCHAR;
            case "JSON" -> CdbType.JSON;
            case "UUID" -> CdbType.UUID;
            case "BINARY", "BYTEA", "BLOB", "VARBINARY" -> CdbType.BINARY;
            case "DOUBLE[]", "FLOAT8[]" -> CdbType.DOUBLE_ARRAY;
            case "LONG[]", "INT8[]" -> CdbType.LONG_ARRAY;
            case "NUMERIC", "DECIMAL" -> throw unsupportedType(name, "DOUBLE or LONG", pos);
            case "TIME", "TIMETZ", "INTERVAL" -> throw unsupportedType(name, "VARCHAR", pos);
            default -> throw unsupportedType(name, null, pos);
        };
    }

    private static CdbException unsupportedType(final String name, final String alternative, final int pos) {
        final String hint = alternative == null ? "" : ", use=" + alternative;
        return new CdbException("cannot map unsupported type [type=" + name + hint + ']', pos);
    }

    /**
     * The definition {@code create} declares: the designated timestamp must be a timestamp column, a partitioned table
     * must have one, and the dedup keys must name columns and include it.
     */
    static Plan.CreateTable createTable(final Ast.CreateTable create, final Function<String, TableDef> tables) {
        final int pos = create.pos();
        if (!create.ifNotExists() && tables.apply(create.name()) != null) {
            throw new CdbException("cannot create existing table [table=" + create.name() + ']', pos);
        }
        final List<ColumnDef> columns = new ArrayList<>(create.columns().size());
        final Set<String> names = new HashSet<>();
        for (final Ast.ColumnSpec c : create.columns()) {
            if (!names.add(c.name().toLowerCase(Locale.ROOT))) {
                throw new CdbException("cannot repeat column name [name=" + c.name() + ']', pos);
            }
            columns.add(column(c, type(c.type(), pos), pos));
        }
        // the sources are read as written, so one that is generated itself is refused wherever it stands
        final List<ColumnDef> sources = create.columns().stream().filter(c -> c.generated() == null)
                .map(c -> new ColumnDef(c.name(), type(c.type(), pos))).toList();
        for (int i = 0; i < columns.size(); i++) {
            final Ast.Expr generated = create.columns().get(i).generated();
            if (generated != null) {
                columns.set(i, GeneratedColumn.bind(columns.get(i), generated, sources, pos));
            }
        }
        final TableDef draft = new TableDef(create.name(), columns, -1, PartitionBy.NONE, List.of(), 0);
        int timestamp = -1;
        if (create.timestamp() != null) {
            timestamp = draft.columnIndex(create.timestamp());
            if (timestamp < 0 || !columns.get(timestamp).type().isTimestamp()) {
                throw new CdbException("cannot designate non-timestamp column [column=" + create.timestamp()
                        + (timestamp < 0 ? "" : ", type=" + columns.get(timestamp).type().sqlName()) + ']', pos);
            }
            if (columns.get(timestamp).generated() != null) {
                throw new CdbException("cannot designate a generated column [column=" + create.timestamp() + ']', pos);
            }
        }
        final PartitionBy partitionBy = partitionBy(create.partitionBy(), pos);
        if (partitionBy != PartitionBy.NONE && timestamp < 0) {
            throw new CdbException("cannot partition table without designated timestamp [table=" + create.name() + ']',
                    pos);
        }
        final List<String> keys = new ArrayList<>(create.dedupKeys().size());
        for (final String k : create.dedupKeys()) {
            final int i = draft.columnIndex(k);
            if (i < 0) {
                throw new CdbException("cannot find dedup key [column=" + k + ']', pos);
            }
            final CdbType type = columns.get(i).type();
            if (!Vector.isKeyType(type)) {
                throw new CdbException("cannot dedup by " + (type.isArray() ? "array" : "BINARY") + " column [column="
                        + k + ", type=" + type.sqlName() + ']', pos);
            }
            if (keys.contains(columns.get(i).name())) {
                throw new CdbException("cannot repeat dedup key [column=" + k + ']', pos);
            }
            keys.add(columns.get(i).name());
        }
        if (!keys.isEmpty() && (timestamp < 0 || !keys.contains(columns.get(timestamp).name()))) {
            throw new CdbException("cannot dedup without designated timestamp key [table=" + create.name() + ']', pos);
        }
        final long ttlMicrosOrMonths = create.ttl() == null ? 0
                : ttlMicrosOrMonths(create.ttl(), create.name(), partitionBy, pos);
        if (create.compression()) {
            checkCompression(create.name(), partitionBy, pos);
        }
        return new Plan.CreateTable(new TableDef(create.name(), columns, timestamp, partitionBy, keys,
                ttlMicrosOrMonths, create.compression()), create.ifNotExists());
    }

    /** {@code ALTER TABLE SET COMPRESSION}: only a partitioned table has partitions the store can compress. */
    static Plan.SetCompression setCompression(final Ast.SetCompression set, final Function<String, TableDef> tables) {
        final TableDef def = tables.apply(set.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + set.table() + ']', set.pos());
        }
        if (set.on()) {
            checkCompression(def.name(), def.partitionBy(), set.pos());
        }
        return new Plan.SetCompression(def.name(), set.on());
    }

    private static void checkCompression(final String table, final PartitionBy partitionBy, final int pos) {
        if (partitionBy == PartitionBy.NONE) {
            throw new CdbException("cannot set compression on a non-partitioned table [table=" + table + ']', pos);
        }
    }

    /**
     * {@code ALTER TABLE}: SET TTL as a CREATE reads it; ADD COLUMN refuses a column the table has, except under
     * {@code IF NOT EXISTS} with the same type, which QuestDB skips. A supplied schema must also match the existing
     * declaration structurally and have the same pending state, and a supplied {@code GENERATED} clause its lookup.
     * A generated column reads a column of the table or one added before it.
     */
    static Plan alterTable(final Ast.AlterTable alter, final Function<String, TableDef> tables) {
        final int pos = alter.pos();
        final TableDef def = tables.apply(alter.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + alter.table() + ']', pos);
        }
        if (alter.ttl() != null) {
            return new Plan.SetTtl(def.name(), ttlMicrosOrMonths(alter.ttl(), def.name(), def.partitionBy(), pos));
        }
        refuseView(def, "alter the columns of", pos);
        final List<ColumnDef> added = new ArrayList<>(alter.addColumns().size());
        final Set<String> names = new HashSet<>();
        for (final Ast.AddColumn add : alter.addColumns()) {
            final Ast.ColumnSpec spec = add.column();
            final CdbType type = type(spec.type(), pos);
            final int existing = def.columnIndex(spec.name());
            if (existing >= 0) {
                final ColumnDef current = def.columns().get(existing);
                if (!add.ifNotExists()) {
                    throw new CdbException("cannot add existing column [table=" + def.name() + ", column="
                            + spec.name() + ']', pos);
                }
                if (current.type() != type) {
                    throw new CdbException("cannot add existing column of other type [table=" + def.name()
                            + ", column=" + spec.name() + ", type=" + current.type() + ", requested=" + type + ']',
                            pos);
                }
                if (spec.schema() != null && (current.schema() == null
                        || spec.pending() != current.pending()
                        || !current.schema().equivalentDefinition(JsonSchema.compile(spec.schema())))) {
                    throw new CdbException("refuse schema mismatch for existing column [table=" + def.name()
                            + ", column=" + spec.name() + ']', pos);
                }
                if (spec.generated() != null && !GeneratedColumn.bind(new ColumnDef(current.name(), type),
                        spec.generated(), def.columns(), pos).generated().equals(current.generated())) {
                    throw new CdbException("cannot add existing column generated another way [table=" + def.name()
                            + ", column=" + spec.name() + ']', pos);
                }
                continue;
            }
            if (!names.add(spec.name().toLowerCase(Locale.ROOT))) {
                throw new CdbException("cannot repeat column name [name=" + spec.name() + ']', pos);
            }
            final ColumnDef column = column(spec, type, pos);
            if (spec.generated() == null) {
                added.add(column);
            } else {
                final List<ColumnDef> known = new ArrayList<>(def.columns());
                known.addAll(added);
                added.add(GeneratedColumn.bind(column, spec.generated(), known, pos));
            }
        }
        return new Plan.AddColumns(def.name(), List.copyOf(added));
    }

    /** Refuses {@code operation} on a view: only its query gives it rows and columns, and only its refresh writes. */
    static void refuseView(final TableDef def, final String operation, final int pos) {
        if (def.view() != null) {
            throw new CdbException("cannot " + operation + " a materialized view [view=" + def.name() + ']', pos);
        }
    }

    static Plan.SetJsonSchema setJsonSchema(final Ast.SetJsonSchema set, final Function<String, TableDef> tables) {
        final TableDef def = tables.apply(set.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + set.table() + ']', set.pos());
        }
        refuseView(def, "alter the columns of", set.pos());
        final int column = def.columnIndex(set.column());
        if (column < 0) {
            throw new CdbException("cannot find column [table=" + def.name() + ", column=" + set.column() + ']',
                    set.pos());
        }
        final ColumnDef current = def.columns().get(column);
        if (current.type() != CdbType.JSON) {
            throw new CdbException("cannot change schema of a column other than JSON [table=" + def.name()
                    + ", column=" + set.column() + ']', set.pos());
        }
        if (current.generated() != null) {
            throw new CdbException("cannot change schema of a generated column [table=" + def.name() + ", column="
                    + current.name() + ']', set.pos());
        }
        final JsonSchema schema = switch (set.action()) {
            case SET, SET_PENDING -> JsonSchema.compile(set.schema());
            case DROP -> null;
            case VALIDATE -> {
                if (current.schema() == null) {
                    throw new CdbException("cannot validate absent JSON schema [table=" + def.name() + ", column="
                            + current.name() + ']', set.pos());
                }
                yield current.schema();
            }
        };
        return new Plan.SetJsonSchema(def.name(), current, schema, set.action() == Ast.JsonSchemaAction.SET_PENDING);
    }

    /**
     * A TTL clause as the store keeps it, refused where QuestDB's {@code validateTtlGranularity} refuses it: on a table
     * with no partitions to drop, or when it is not a whole number of partitions (a month TTL on DAY or WEEK partitions
     * is whole, an hour or day TTL on MONTH partitions is not).
     */
    private static long ttlMicrosOrMonths(
            final String text,
            final String table,
            final PartitionBy partitionBy,
            final int pos
    ) {
        final long ttlMicrosOrMonths = Times.ttlMicrosOrMonths(text, pos);
        final boolean whole = switch (partitionBy) {
            case NONE -> throw new CdbException("cannot set TTL on a non-partitioned table [table=" + table + ']', pos);
            case HOUR -> true;
            case DAY -> ttlMicrosOrMonths <= 0 || ttlMicrosOrMonths % TimeUnit.DAYS.toMicros(1) == 0;
            case WEEK -> ttlMicrosOrMonths <= 0 || ttlMicrosOrMonths % TimeUnit.DAYS.toMicros(7) == 0;
            case MONTH -> ttlMicrosOrMonths <= 0;
            case YEAR -> ttlMicrosOrMonths <= 0 && ttlMicrosOrMonths % 12 == 0;
        };
        if (!whole) {
            throw new CdbException("cannot set TTL that is not a multiple of the partition size [table=" + table
                    + ", ttl=" + text + ", partitionBy=" + partitionBy + ']', pos);
        }
        return ttlMicrosOrMonths;
    }

    /** A catalog miss uses the given name so execution can distinguish an absent table from an uncertain drop. */
    static Plan dropTable(final Ast.DropTable drop, final Function<String, TableDef> tables, final boolean explain) {
        final TableDef def = tables.apply(drop.table());
        if (explain && def == null && !drop.ifExists()) {
            throw new CdbException("cannot find table [table=" + drop.table() + ']', drop.pos());
        }
        if (def != null) {
            refuseView(def, "drop as a table", drop.pos());
        }
        return new Plan.DropTable(def == null ? drop.table() : def.name(), drop.ifExists(), drop.pos());
    }

    static Plan truncate(final Ast.Truncate truncate, final Function<String, TableDef> tables) {
        final TableDef def = tables.apply(truncate.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + truncate.table() + ']', truncate.pos());
        }
        refuseView(def, "truncate", truncate.pos());
        return new Plan.Truncate(def.name());
    }

    /**
     * {@code ALTER TABLE DROP COLUMN}: a missing column is refused, except under {@code IF EXISTS}, which keeps the
     * name given for the runner to find absent. The designated timestamp, a dedup key, a column a generated one reads
     * and the last column stay.
     */
    static Plan dropColumn(final Ast.DropColumn drop, final Function<String, TableDef> tables) {
        final int pos = drop.pos();
        final TableDef def = tables.apply(drop.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + drop.table() + ']', pos);
        }
        refuseView(def, "alter the columns of", pos);
        final int c = def.columnIndex(drop.column());
        if (c < 0) {
            if (!drop.ifExists()) {
                throw new CdbException("cannot find column [table=" + def.name() + ", column=" + drop.column() + ']',
                        pos);
            }
            return new Plan.DropColumn(def.name(), drop.column());
        }
        final String column = def.columns().get(c).name();
        if (c == def.timestampIndex()) {
            throw new CdbException("cannot drop the designated timestamp [table=" + def.name() + ", column=" + column
                    + ']', pos);
        }
        for (final String key : def.dedupKeys()) {
            if (def.columnIndex(key) == c) {
                throw new CdbException("cannot drop a dedup key [table=" + def.name() + ", column=" + column + ']',
                        pos);
            }
        }
        final ColumnDef reader = def.generatedFrom(c);
        if (reader != null) {
            throw new CdbException("cannot drop a column a generated column reads [table=" + def.name() + ", column="
                    + column + ", generated=" + reader.name() + ']', pos);
        }
        if (def.columns().size() == 1) {
            throw new CdbException("cannot drop the last column [table=" + def.name() + ", column=" + column + ']',
                    pos);
        }
        return new Plan.DropColumn(def.name(), column);
    }

    /**
     * {@code ALTER TABLE RENAME COLUMN}: the column must exist and not be the designated timestamp; the new name must
     * be one no column has, in any case (the column's own in another case included), and fit
     * {@link TableDef#MAX_NAME_LENGTH}. A dedup key may be renamed: the store renames the key with it.
     */
    static Plan renameColumn(final Ast.RenameColumn rename, final Function<String, TableDef> tables) {
        final int pos = rename.pos();
        final TableDef def = tables.apply(rename.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + rename.table() + ']', pos);
        }
        refuseView(def, "alter the columns of", pos);
        final int c = def.columnIndex(rename.from());
        if (c < 0) {
            throw new CdbException("cannot find column [table=" + def.name() + ", column=" + rename.from() + ']', pos);
        }
        final String from = def.columns().get(c).name();
        final String to = rename.to();
        if (c == def.timestampIndex()) {
            throw new CdbException("cannot rename the designated timestamp [table=" + def.name() + ", column=" + from
                    + ']', pos);
        }
        if (to.length() > TableDef.MAX_NAME_LENGTH) {
            throw new CdbException("cannot rename column: name too long [table=" + def.name() + ", column=" + from
                    + ", length=" + to.length() + ", limit=" + TableDef.MAX_NAME_LENGTH + ']', pos);
        }
        // the column's own name in another case too: names are matched in any case, and its files would collide on a
        // file system that folds case
        if (def.columnIndex(to) >= 0) {
            throw new CdbException("cannot rename to an existing column [table=" + def.name() + ", column=" + from
                    + ", to=" + to + ']', pos);
        }
        return new Plan.RenameColumn(def.name(), from, to);
    }

    /** {@code BACKUP TO}: the folder as written, which must name something; the runner refuses one that exists. */
    static Plan backup(final Ast.Backup backup) {
        if (backup.folder().isBlank()) {
            throw new CdbException("cannot back up into a folder without a name [folder=" + backup.folder() + ']',
                    backup.pos());
        }
        return new Plan.Backup(backup.folder());
    }

    /**
     * Plans partition changes on a table partitioned by its designated timestamp. A LIST name is read at the table's
     * unit ({@code 2026-11-14T10}, {@code 2026-11-14}, {@code 2026-W46}, {@code 2026-11}, {@code 2026}) to its
     * partition's range. DROP PARTITION also accepts a WHERE time range of top-level AND terms, each comparing the
     * timestamp with a value known at plan time, or a BETWEEN of two such values. OR, NOT, IN a list and {@code !=}
     * would read as a wider range than they say and are refused. A materialised view takes them all: the store
     * attaches only a partition the table itself detached, whose rows its query computed.
     */
    static Plan dropPartition(
            final Ast.DropPartition drop,
            final Function<String, TableDef> tables,
            final long nowMicros
    ) {
        final int pos = drop.pos();
        final TableDef def = tables.apply(drop.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + drop.table() + ']', pos);
        }
        final int ts = def.timestampIndex();
        if (ts < 0 || def.partitionBy() == PartitionBy.NONE) {
            final String operation = switch (drop.action()) {
                case DROP -> "drop partitions";
                case DETACH, DETACH_PARQUET -> "detach partitions";
                case ATTACH -> "attach partitions";
                case DROP_DETACHED -> "drop detached partitions";
                case COMPRESS -> "compress partitions";
                case DECOMPRESS -> "decompress partitions";
            };
            final String reason = ts < 0 ? "without designated timestamp" : "not partitioned";
            throw new CdbException("cannot " + operation + " of a table " + reason + " [table=" + def.name() + ']',
                    pos);
        }
        if (drop.where() == null) {
            final long[] from = new long[drop.names().size()];
            final long[] to = new long[from.length];
            for (int i = 0; i < from.length; i++) {
                final long[] range = partitionRange(drop.names().get(i), def, pos);
                from[i] = range[0];
                to[i] = range[1];
            }
            return new Plan.DropPartitions(def.name(), from, to, drop.action());
        }
        final Bound where = new Binder(Rel.of(Planner.scan(def), def.name(), ts), null).bindCondition(drop.where());
        if (where.type() != CdbType.BOOLEAN) {
            throw new CdbException("cannot drop partitions by non-boolean condition [table=" + def.name() + ", type="
                    + where.type() + ']', pos);
        }
        if (readsOtherColumn(where, ts)) {
            throw new CdbException("cannot drop partitions by a condition on other columns [table=" + def.name() + ']',
                    pos);
        }
        final long[] range = {Long.MIN_VALUE, Long.MAX_VALUE};
        final CdbType type = def.columns().get(ts).type();
        if (!Pruning.exact(where, ts, type, nowMicros, range)) {
            throw new CdbException("cannot drop partitions by a condition other than a time range [table="
                    + def.name() + ']', pos);
        }
        if (type == CdbType.TIMESTAMP_NS) {
            // DROP requires containment of the whole partition, including its exclusive upper edge.
            range[0] = range[0] == Long.MIN_VALUE ? Long.MIN_VALUE
                    : Math.ceilDiv(range[0], Timestamps.NANOS_PER_MICRO);
            range[1] = range[1] == Long.MAX_VALUE ? Long.MAX_VALUE
                    : Timestamps.microsFloor(range[1]);
        }
        return new Plan.DropPartitions(def.name(), new long[] {range[0]}, new long[] {range[1]});
    }

    /** {@code [start, nextStart)} of the partition {@code name} names under the table's unit. */
    private static long[] partitionRange(final String name, final TableDef def, final int pos) {
        final PartitionBy unit = def.partitionBy();
        final Matcher m = partitionName(unit).matcher(name);
        if (m.matches()) {
            if (unit != PartitionBy.WEEK) {
                try {
                    return Times.interval(name, pos);
                } catch (final CdbException _) {
                    // a field out of range, as 2026-13: the name of no partition
                }
            } else {
                final LocalDate fourthOfJanuary = LocalDate.of(Integer.parseInt(m.group(1)), 1, 4);
                final int week = Integer.parseInt(m.group(2));
                if (IsoFields.WEEK_OF_WEEK_BASED_YEAR.rangeRefinedBy(fourthOfJanuary).isValidValue(week)) {
                    final LocalDate monday = fourthOfJanuary.with(IsoFields.WEEK_OF_WEEK_BASED_YEAR, week)
                            .with(DayOfWeek.MONDAY);
                    final long start = TimeUnit.DAYS.toMicros(monday.toEpochDay());
                    return new long[] {start, start + TimeUnit.DAYS.toMicros(7)};
                }
            }
        }
        throw new CdbException("cannot parse partition name [table=" + def.name() + ", name=" + name
                + ", partitionBy=" + unit + ']', pos);
    }

    /** The shape of a partition's name under {@code unit}, as QuestDB names partition folders. */
    private static Pattern partitionName(final PartitionBy unit) {
        return switch (unit) {
            case HOUR -> HOUR_NAME;
            case DAY -> DAY_NAME;
            case WEEK -> WEEK_NAME;
            case MONTH -> MONTH_NAME;
            case YEAR -> YEAR_NAME;
            case NONE -> throw new IllegalArgumentException("cannot name partitions of a table not partitioned");
        };
    }

    /** True when {@code b} reads a column other than {@code ts}. */
    private static boolean readsOtherColumn(final Bound b, final int ts) {
        return switch (b) {
            case Bound.Column(final int index, final CdbType _) -> index != ts;
            case Bound.Call(final String _, final List<Bound> args, final CdbType _) -> anyReadsOther(args, ts);
            case Bound.Agg agg -> anyReadsOther(agg.args(), ts);
            case Bound.WindowCall _ -> true;
            case Bound.Constant _ -> false;
        };
    }

    private static boolean anyReadsOther(final List<Bound> args, final int ts) {
        for (final Bound a : args) {
            if (readsOtherColumn(a, ts)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The column {@code spec} declares, its SYMBOL options checked and rounded as QuestDB does: each capacity within
     * its range and raised to a power of two, a cached dictionary's capacity at most
     * {@link #MAX_SYMBOL_CAPACITY_CACHED}.
     */
    private static ColumnDef column(final Ast.ColumnSpec spec, final CdbType type, final int pos) {
        if (spec.schema() != null) {
            return new ColumnDef(spec.name(), type).withSchema(JsonSchema.compile(spec.schema()), spec.pending());
        }
        if (type != CdbType.SYMBOL) {
            return new ColumnDef(spec.name(), type);
        }
        int capacity = ColumnDef.DEFAULT_SYMBOL_CAPACITY;
        if (spec.capacity() >= 0) {
            if (spec.capacity() < MIN_SYMBOL_CAPACITY || spec.capacity() > MAX_SYMBOL_CAPACITY) {
                throw new CdbException("symbol capacity out of range [column=" + spec.name() + ", capacity="
                        + spec.capacity() + ", min=" + MIN_SYMBOL_CAPACITY + ", max=" + MAX_SYMBOL_CAPACITY + ']', pos);
            }
            capacity = ceilPow2(spec.capacity());
            if (!spec.noCache() && capacity > MAX_SYMBOL_CAPACITY_CACHED) {
                throw new CdbException("cached symbol capacity out of range [column=" + spec.name() + ", capacity="
                        + capacity + ", max=" + MAX_SYMBOL_CAPACITY_CACHED + ']', pos);
            }
        }
        int indexCapacity = ColumnDef.DEFAULT_INDEX_BLOCK_CAPACITY;
        if (spec.indexCapacity() >= 0) {
            if (spec.indexCapacity() < MIN_INDEX_BLOCK_CAPACITY || spec.indexCapacity() > MAX_INDEX_BLOCK_CAPACITY) {
                throw new CdbException("index block capacity out of range [column=" + spec.name() + ", capacity="
                        + spec.indexCapacity() + ", min=" + MIN_INDEX_BLOCK_CAPACITY + ", max="
                        + MAX_INDEX_BLOCK_CAPACITY + ']', pos);
            }
            indexCapacity = ceilPow2(spec.indexCapacity());
        }
        return new ColumnDef(spec.name(), type, capacity, !spec.noCache(), spec.index(), indexCapacity);
    }

    /** The least power of two at least {@code value}; {@code value} is in [2, 2^30]. */
    private static int ceilPow2(final long value) {
        return (int) (Long.highestOneBit(value - 1) << 1);
    }

    static PartitionBy partitionBy(final String name, final int pos) {
        if (name == null) {
            return PartitionBy.NONE;
        }
        try {
            return PartitionBy.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException _) {
            throw new CdbException("cannot partition by unknown unit [unit=" + name + ']', pos);
        }
    }
}
