package dev.marregui.cdb.internal.plan;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.vector.Field;

/**
 * A plan as an indented tree, one node per line, children two spaces in: what {@code EXPLAIN} shows and the tests
 * assert. Columns print as {@code $i}, TIMESTAMP constants as ISO instants, scan bounds {@code -inf} and {@code +inf}
 * when open; a scan's and a join's fields are left out, a projection's and an aggregate's shown beside each
 * expression. An IN subquery prints as {@code subquery} in its expression, its plan under a {@code Subquery} line
 * below the node that holds it, before the node's child. A scalar subquery over the row's JSON prints in its
 * expression: its value, {@code from} and its rows, each {@code json_each} and filter in the order they run. A
 * materialised view prints one {@code Input} line per table it reads, what a change of that table makes it compute
 * again, before its query.
 */
public final class PlanText {

    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    // the files of a scan written out, so the line stays readable; not measured
    private static final int MAX_FILES = 8;
    private static final DateTimeFormatter NANO_INSTANT = new DateTimeFormatterBuilder().appendInstant(9).toFormatter();
    // the grammar's units of fixed length over a microsecond, the longest first, and their lengths
    private static final String[] UNITS = {"w", "d", "h", "m", "s", "T"};
    private static final long[] UNIT_MICROS = {604_800_000_000L, 86_400_000_000L, 3_600_000_000L, 60_000_000L,
            1_000_000L, 1_000L};

    private PlanText() {
    }

    public static String of(final Plan plan) {
        return of(plan, _ -> null);
    }

    /**
     * As {@link #of(Plan)}, each node's own line followed by {@code " -- "} and the note {@code notes} gives the node,
     * when it gives one (null for none): how the executor runs it, for {@code EXPLAIN}.
     */
    public static String of(final Plan plan, final Function<Plan, String> notes) {
        final StringBuilder sink = new StringBuilder();
        put(sink, plan, 0, notes);
        return sink.toString();
    }

    public static String of(final Bound b) {
        final StringBuilder sink = new StringBuilder();
        put(sink, b);
        return sink.toString();
    }

    /** {@code policy} as the statement writes it: {@code REFRESH ON CLOSE DELAY 5s}. */
    public static String of(final RefreshPolicy policy) {
        return switch (policy.kind()) {
            case ON_READ -> "REFRESH ON READ";
            case ON_COMMIT -> "REFRESH ON COMMIT";
            case ON_CLOSE -> "REFRESH ON CLOSE" + (policy.micros() == 0L ? "" : " DELAY " + interval(policy.micros()));
            case EVERY -> "REFRESH EVERY " + interval(policy.micros());
        };
    }

    /** {@code micros} in the largest unit of the grammar that divides it. */
    private static String interval(final long micros) {
        for (int i = 0; i < UNIT_MICROS.length; i++) {
            if (micros % UNIT_MICROS[i] == 0L) {
                return micros / UNIT_MICROS[i] + UNITS[i];
            }
        }
        return micros + "U";
    }

    /** A scan's terms, {@code terms [$1 = 'a', $2 >= 5]}; nothing when it has none. */
    private static void terms(final StringBuilder sink, final List<Plan.ScanTerm> terms, final List<Field> fields) {
        if (terms.isEmpty()) {
            return;
        }
        sink.append(" terms [");
        for (int i = 0; i < terms.size(); i++) {
            final Plan.ScanTerm t = terms.get(i);
            sink.append(i == 0 ? "" : ", ").append('$').append(t.column()).append(' ').append(switch (t.op()) {
                case EQ -> "=";
                case NE -> "!=";
                case LT -> "<";
                case LE -> "<=";
                case GT -> ">";
                case GE -> ">=";
            }).append(' ');
            if (t.textValue() != null) {
                sink.append('\'').append(t.textValue()).append('\'');
            } else if (fields.get(t.column()).type() == CdbType.UUID) {
                Uuids.append(sink.append('\''), t.longValue(), t.lowValue()).append('\'');
            } else if (t.longValue() != Long.MIN_VALUE) {
                sink.append(t.longValue());
            } else {
                sink.append(t.doubleValue());
            }
        }
        sink.append(']');
    }

    private static void put(
            final StringBuilder sink,
            final Plan plan,
            final int depth,
            final Function<Plan, String> notes
    ) {
        sink.repeat(' ', depth * 2);
        switch (plan) {
            case Plan.Scan(final String table, final int[] columns, final long from, final long to,
                           final List<Plan.ScanTerm> terms, final boolean newestFirst, final List<Field> fields,
                           final boolean nanos, final Plan.TimeRanges spans) -> {
                sink.append("Scan ").append(table).append(' ').append(Arrays.toString(columns));
                sink.append(' ');
                range(sink, from, to == Long.MAX_VALUE ? null : Long.valueOf(to), nanos);
                if (spans != null) {
                    sink.append(" spans");
                    ranges(sink, spans.from(), spans.to(), spans.nanos());
                }
                terms(sink, terms, fields);
                if (newestFirst) {
                    sink.append(" newest first");
                }
                end(sink, plan, notes);
            }
            case Plan.Source(final String function, final List<String> args, final List<Field> _) -> {
                sink.append("Source ").append(function).append(args);
                end(sink, plan, notes);
            }
            case Plan.FileScan(final String function, final List<ExternalFile> files, final int _,
                               final List<Plan.ScanTerm> terms, final List<Field> fields) -> {
                final int shown = Math.min(files.size(), MAX_FILES);
                sink.append("FileScan ").append(function).append(files.subList(0, shown));
                if (shown < files.size()) {
                    sink.append(" and ").append(files.size() - shown).append(" more");
                }
                terms(sink, terms, fields);
                end(sink, plan, notes);
            }
            case Plan.ViewScan(final String view, final Plan.Scan stored, final Plan query, final int ts,
                               final List<ViewInput> inputs) -> {
                sink.append("ViewScan ").append(view).append(" ts=$").append(ts);
                end(sink, plan, notes);
                inputs(sink, inputs, depth + 1);
                put(sink, stored, depth + 1, notes);
                put(sink, query, depth + 1, notes);
            }
            case Plan.Filter(final Plan child, final Bound predicate) -> {
                sink.append("Filter ");
                put(sink, predicate);
                end(sink, plan, notes);
                subqueries(sink, predicate, depth + 1, notes);
                put(sink, child, depth + 1, notes);
            }
            case Plan.Project(final Plan child, final List<Bound> exprs, final List<Field> fields) -> {
                sink.append("Project ");
                named(sink, exprs, fields, 0);
                child(sink, plan, child, depth, notes);
            }
            case Plan.Aggregate(final Plan child, final List<Bound> keys, final List<Bound.Agg> aggs,
                                final List<Field> fields) -> {
                sink.append("Aggregate keys=");
                named(sink, keys, fields, 0);
                sink.append(" aggs=");
                named(sink, List.copyOf(aggs), fields, keys.size());
                child(sink, plan, child, depth, notes);
            }
            case Plan.SampleBy(final Plan child, final int ts, final long count, final String unit,
                               final List<Bound> keys, final List<Bound.Agg> aggs, final List<String> fill,
                               final List<Field> fields, final long latest) -> {
                sink.append("SampleBy ").append(count).append(unit).append(" ts=$").append(ts).append(" keys=");
                named(sink, keys, fields, 1);
                sink.append(" aggs=");
                named(sink, List.copyOf(aggs), fields, 1 + keys.size());
                if (!fill.isEmpty()) {
                    sink.append(" fill=").append(fill);
                }
                if (latest > 0) {
                    sink.append(" latest=").append(latest);
                }
                child(sink, plan, child, depth, notes);
            }
            case Plan.LatestOn(final Plan child, final int ts, final int[] partition, final boolean _) -> {
                sink.append("LatestOn ts=$").append(ts).append(" partition=").append(Arrays.toString(partition));
                child(sink, plan, child, depth, notes);
            }
            case Plan.Distinct(final Plan child) -> {
                sink.append("Distinct");
                child(sink, plan, child, depth, notes);
            }
            case Plan.Sort(final Plan child, final List<Plan.SortKey> keys, final long _) -> {
                sink.append("Sort ");
                sortKeys(sink, keys);
                child(sink, plan, child, depth, notes);
            }
            case Plan.Limit(final Plan child, final long lo, final long hi) -> {
                sink.append("Limit ").append(lo).append(", ").append(hi == Long.MAX_VALUE ? "+inf" : hi);
                child(sink, plan, child, depth, notes);
            }
            case Plan.SetOp(final String op, final Plan left, final Plan right) -> {
                sink.append("SetOp ").append(op);
                end(sink, plan, notes);
                put(sink, left, depth + 1, notes);
                put(sink, right, depth + 1, notes);
            }
            case Plan.Join(final Plan left, final Plan right, final String kind, final Bound on,
                           final int _, final List<Field> _) -> {
                sink.append("Join ").append(kind);
                if (on != null) {
                    sink.append(" on ");
                    put(sink, on);
                }
                end(sink, plan, notes);
                put(sink, left, depth + 1, notes);
                put(sink, right, depth + 1, notes);
            }
            case Plan.AsOfJoin(final Plan left, final Plan right, final int leftTimestamp, final int rightTimestamp,
                               final List<Plan.AsOfKey> keys, final long toleranceMicros, final List<Field> _) -> {
                sink.append("AsOfJoin left ts=$").append(leftTimestamp).append(" right ts=$").append(rightTimestamp);
                for (final Plan.AsOfKey key : keys) {
                    sink.append(" key=$").append(key.left()).append("=$").append(key.right());
                }
                if (toleranceMicros >= 0) {
                    sink.append(" tolerance=").append(toleranceMicros).append("us");
                }
                end(sink, plan, notes);
                put(sink, left, depth + 1, notes);
                put(sink, right, depth + 1, notes);
            }
            case Plan.JsonEach(final Plan child, final Bound array, final boolean outer, final List<Field> _) -> {
                sink.append(outer ? "JsonEach left " : "JsonEach ");
                put(sink, array);
                child(sink, plan, child, depth, notes);
            }
            case Plan.Shared(final String name, final Plan child) -> {
                sink.append("Shared ").append(name);
                child(sink, plan, child, depth, notes);
            }
            case Plan.Window(final Plan child, final List<Bound.WindowCall> calls, final List<Field> fields) -> {
                sink.append("Window ");
                named(sink, List.copyOf(calls), fields, fields.size() - calls.size());
                child(sink, plan, child, depth, notes);
            }
            case Plan.CreateTable(final TableDef def, final boolean ifNotExists) -> {
                sink.append("CreateTable ").append(def.name()).append(ifNotExists ? " if not exists" : "");
                definition(sink, def);
                end(sink, plan, notes);
            }
            case Plan.CreateView(final TableDef def, final boolean ifNotExists, final Plan query) -> {
                sink.append("CreateView ").append(def.name()).append(ifNotExists ? " if not exists" : "");
                definition(sink, def);
                sink.append(' ').append(of(def.view().refresh()));
                end(sink, plan, notes);
                inputs(sink, def.view().inputs(), depth + 1);
                put(sink, query, depth + 1, notes);
            }
            case Plan.DropView(final String view, final boolean ifExists, final int _) -> {
                sink.append("DropView ").append(view).append(ifExists ? " ifExists" : "");
                end(sink, plan, notes);
            }
            case Plan.SetRefresh(final String view, final RefreshPolicy refresh) -> {
                sink.append("SetRefresh ").append(view).append(' ').append(of(refresh));
                end(sink, plan, notes);
            }
            case Plan.RefreshView(final String view, final TimeSpans range, final boolean full) -> {
                sink.append("RefreshView ").append(view).append(full ? " full" : range == null ? " changed" : "");
                if (range != null) {
                    ranges(sink, range.fromMicros(), range.toMicros(), false);
                }
                end(sink, plan, notes);
            }
            case Plan.Update(final String table, final int[] columns, final List<Bound> values, final Bound where) -> {
                sink.append("Update ").append(table).append(" set ");
                for (int i = 0; i < columns.length; i++) {
                    sink.append(i > 0 ? ", " : "").append('$').append(columns[i]).append('=');
                    put(sink, values.get(i));
                }
                if (where != null) {
                    sink.append(" where ");
                    put(sink, where);
                }
                end(sink, plan, notes);
                for (final Bound v : values) {
                    subqueries(sink, v, depth + 1, notes);
                }
                if (where != null) {
                    subqueries(sink, where, depth + 1, notes);
                }
            }
            case Plan.Insert(final String table, final int[] columns, final Plan.TimeRanges replaced,
                             final List<Plan> sources) -> {
                sink.append("Insert ").append(table).append(' ').append(Arrays.toString(columns));
                if (replaced != null) {
                    ranges(sink.append(" replacing"), replaced.from(), replaced.to(), replaced.nanos());
                }
                end(sink, plan, notes);
                for (final Plan source : sources) {
                    put(sink, source, depth + 1, notes);
                }
            }
            case Plan.AddColumns(final String table, final List<ColumnDef> columns) -> {
                sink.append("AddColumns ").append(table).append(" (");
                for (int i = 0; i < columns.size(); i++) {
                    column(sink.append(i > 0 ? ", " : ""), columns.get(i));
                }
                sink.append(')');
                end(sink, plan, notes);
            }
            case Plan.SetTtl(final String table, final long ttlMicrosOrMonths) -> {
                sink.append("SetTtl ").append(table).append(ttlMicrosOrMonths < 0 ? " ttlMonths=" : " ttlMicros=")
                        .append(Math.abs(ttlMicrosOrMonths));
                end(sink, plan, notes);
            }
            case Plan.SetCompression(final String table, final boolean on) -> {
                sink.append("SetCompression ").append(table).append(on ? " on" : " off");
                end(sink, plan, notes);
            }
            case Plan.SetJsonSchema(final String table, final ColumnDef column, final JsonSchema schema,
                                    final boolean pending) -> {
                sink.append(schema == null ? "DropJsonSchema " : "SetJsonSchema ").append(table).append('.')
                        .append(column.name());
                if (pending) {
                    sink.append(" for new writes");
                }
                end(sink, plan, notes);
            }
            case Plan.DropTable(final String table, final boolean ifExists, final int _) -> {
                sink.append("DropTable ").append(table).append(ifExists ? " ifExists" : "");
                end(sink, plan, notes);
            }
            case Plan.Truncate(final String table) -> {
                sink.append("Truncate ").append(table);
                end(sink, plan, notes);
            }
            case Plan.DropColumn(final String table, final String column) -> {
                sink.append("DropColumn ").append(table).append(' ').append(column);
                end(sink, plan, notes);
            }
            case Plan.RenameColumn(final String table, final String from, final String to) -> {
                sink.append("RenameColumn ").append(table).append(' ').append(from).append(" to ").append(to);
                end(sink, plan, notes);
            }
            case Plan.Backup(final String folder) -> {
                sink.append("Backup to ").append(folder);
                end(sink, plan, notes);
            }
            case Plan.DropPartitions(
                    final String table, final long[] fromMicros, final long[] toMicros, final PartitionAction action
            ) -> {
                sink.append(switch (action) {
                    case DROP -> "DropPartitions ";
                    case DETACH -> "DetachPartitions ";
                    case DETACH_PARQUET -> "DetachPartitionsToParquet ";
                    case ATTACH -> "AttachPartitions ";
                    case DROP_DETACHED -> "DropDetachedPartitions ";
                    case COMPRESS -> "CompressPartitions ";
                    case DECOMPRESS -> "DecompressPartitions ";
                }).append(table);
                for (int i = 0; i < fromMicros.length; i++) {
                    sink.append(i > 0 ? ", " : " ");
                    range(sink, fromMicros[i], toMicros[i] == Long.MAX_VALUE ? null : Long.valueOf(toMicros[i]), false);
                }
                end(sink, plan, notes);
            }
            case Plan.Delete(final String table, final Bound where) -> {
                sink.append("Delete ").append(table);
                if (where != null) {
                    sink.append(" where ");
                    put(sink, where);
                }
                end(sink, plan, notes);
                if (where != null) {
                    subqueries(sink, where, depth + 1, notes);
                }
            }
            case Plan.Explain(final Plan inner, final List<Field> _) -> {
                sink.append("Explain");
                end(sink, plan, notes);
                put(sink, inner, depth + 1, notes);
            }
        }
    }

    /** The columns and the layout of the table {@code def} is, after its name. */
    private static void definition(final StringBuilder sink, final TableDef def) {
        sink.append(" (");
        for (int i = 0; i < def.columns().size(); i++) {
            column(sink.append(i > 0 ? ", " : ""), def.columns().get(i));
        }
        sink.append(") timestamp=").append(def.timestampIndex()).append(" partition=")
                .append(def.partitionBy()).append(" dedup=").append(def.dedupKeys())
                .append(def.ttlMicrosOrMonths() < 0 ? " ttlMonths=" : " ttlMicros=")
                .append(Math.abs(def.ttlMicrosOrMonths())).append(def.compressed() ? " compressed" : "");
    }

    /** One line per input of a view: {@code Input t BOUNDED bucket=1m before=0us after=10000000us}. */
    private static void inputs(final StringBuilder sink, final List<ViewInput> inputs, final int depth) {
        for (final ViewInput input : inputs) {
            sink.repeat(' ', depth * 2).append("Input ").append(input.table()).append(' ').append(input.mapping())
                    .append(" bucket=");
            if (input.bucketCount() == 0) {
                sink.append("none");
            } else {
                // release 1.16.0 stored some buckets without their unit
                sink.append(input.bucketCount()).append(input.bucketUnit() == null ? "?" : input.bucketUnit());
            }
            sink.append(" before=").append(input.beforeMicros()).append("us after=").append(input.afterMicros())
                    .append("us\n");
        }
    }

    private static void column(final StringBuilder sink, final ColumnDef column) {
        sink.append(column.name()).append(':').append(column.type());
        if (column.generated() != null) {
            sink.append(' ').append(column.generated().clause(column.generated().source()));
        }
    }

    /** Ends {@code plan}'s own line, its note first when {@code notes} has one. */
    private static void end(final StringBuilder sink, final Plan plan, final Function<Plan, String> notes) {
        final String note = notes.apply(plan);
        if (note != null) {
            sink.append(" -- ").append(note);
        }
        sink.append('\n');
    }

    /** Each IN subquery of {@code b}: a {@code Subquery} line at {@code depth}, its plan one level in. */
    private static void subqueries(
            final StringBuilder sink,
            final Bound b,
            final int depth,
            final Function<Plan, String> notes
    ) {
        for (final Bound.Subquery s : Bound.Subquery.of(b)) {
            sink.repeat(' ', depth * 2).append("Subquery\n");
            put(sink, s.plan(), depth + 1, notes);
        }
    }

    /** {@code [from, to)} as instants, the open bounds {@code -inf} and, for {@code to} null, {@code +inf}. */
    private static void range(final StringBuilder sink, final long from, final Long to, final boolean nanos) {
        sink.append('[').append(from == Long.MIN_VALUE ? "-inf" : instant(from, nanos)).append(", ");
        sink.append(to == null ? "+inf" : instant(to, nanos)).append(')');
    }

    /** Ranges whose ends {@code to} are included, each printed as {@link #range} does. */
    private static void ranges(final StringBuilder sink, final long[] from, final long[] to, final boolean nanos) {
        for (int i = 0; i < from.length; i++) {
            sink.append(i > 0 ? ", " : " ");
            range(sink, from[i], to[i] == Long.MAX_VALUE ? null : Long.valueOf(to[i] + 1), nanos);
        }
    }

    private static void child(
            final StringBuilder sink,
            final Plan parent,
            final Plan child,
            final int depth,
            final Function<Plan, String> notes
    ) {
        end(sink, parent, notes);
        put(sink, child, depth + 1, notes);
    }

    private static void named(
            final StringBuilder sink,
            final List<Bound> exprs,
            final List<Field> fields,
            final int at
    ) {
        sink.append('[');
        for (int i = 0; i < exprs.size(); i++) {
            final Field f = fields.get(at + i);
            sink.append(i > 0 ? ", " : "").append(f.name()).append(':').append(f.type()).append('=');
            put(sink, exprs.get(i));
        }
        sink.append(']');
    }

    private static void sortKeys(final StringBuilder sink, final List<Plan.SortKey> keys) {
        sink.append('[');
        for (int i = 0; i < keys.size(); i++) {
            final Plan.SortKey key = keys.get(i);
            sink.append(i > 0 ? ", " : "").append('$').append(key.column());
            sink.append(key.descending() ? " desc" : "");
            if (!key.nullsLargest()) {
                sink.append(key.nullsFirst() ? " NULLS FIRST" : " NULLS LAST");
            }
        }
        sink.append(']');
    }

    private static void put(final StringBuilder sink, final Bound b) {
        switch (b) {
            case Bound.Column(final int index, final CdbType _) -> sink.append('$').append(index);
            case Bound.Constant(final Object value, final CdbType type) -> constant(sink, value, type);
            case Bound.Call(final String function, final List<Bound> args, final CdbType type) -> {
                sink.append(function).append('(');
                list(sink, args);
                sink.append(')');
                if ("cast".equals(function)) {
                    sink.append("::").append(type);
                }
            }
            case Bound.Agg(final String function, final List<Bound> args, final boolean distinct,
                           final CdbType _) -> {
                sink.append(function).append('(').append(distinct ? "distinct " : "");
                list(sink, args);
                sink.append(')');
            }
            case Bound.WindowCall(final String function, final List<Bound> args, final List<Bound> partitionBy,
                                  final List<Plan.SortKey> orderBy, final CdbType _) -> {
                sink.append(function).append('(');
                list(sink, args);
                sink.append(") over(partition=[");
                list(sink, partitionBy);
                sink.append("] order=");
                sortKeys(sink, orderBy);
                sink.append(')');
            }
        }
    }

    private static void constant(final StringBuilder sink, final Object value, final CdbType type) {
        if (value == null) {
            sink.append("NULL:").append(type);
        } else if (value instanceof Bound.Subquery) {
            sink.append("subquery");
        } else if (value instanceof Bound.EachQuery(final Plan rows, final List<Bound.Agg> aggs, final Bound result)) {
            put(sink, result);
            sink.append(" of [");
            list(sink, List.copyOf(aggs));
            sink.append("] from");
            eachRows(sink, rows);
        } else if (type == CdbType.TIMESTAMP && value instanceof final Long micros) {
            sink.append(instant(micros));
        } else if (value instanceof final String s) {
            sink.append('\'').append(s).append('\'');
        } else {
            sink.append(value);
        }
    }

    private static void eachRows(final StringBuilder sink, final Plan rows) {
        if (rows instanceof Plan.Filter(final Plan child, final Bound predicate)) {
            eachRows(sink, child);
            sink.append(" filter ");
            put(sink, predicate);
        } else if (rows instanceof Plan.JsonEach(final Plan child, final Bound array, final boolean outer,
                                                 final List<Field> _)) {
            eachRows(sink, child);
            sink.append(outer ? " left json_each(" : " json_each(");
            put(sink, array);
            sink.append(')');
        }
    }

    private static void list(final StringBuilder sink, final List<Bound> args) {
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) {
                sink.append(", ");
            }
            put(sink, args.get(i));
        }
    }

    private static String instant(final long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, MICROS_PER_SECOND),
                Math.floorMod(micros, MICROS_PER_SECOND) * 1_000L).toString();
    }

    /** {@code timestamp}, in nanoseconds when {@code nanos} and else in microseconds, as an ISO instant. */
    public static String instant(final long timestamp, final boolean nanos) {
        return nanos ? NANO_INSTANT.format(Instant.ofEpochSecond(Math.floorDiv(timestamp, NANOS_PER_SECOND),
                Math.floorMod(timestamp, NANOS_PER_SECOND))) : instant(timestamp);
    }
}
