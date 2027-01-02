package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.IntStream;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.catalog.Catalog;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Turns a parsed statement into a {@link Plan}: names resolved against the store's tables (without regard to case),
 * types checked through {@link Signatures}, table functions' fields from
 * {@link dev.marregui.cdb.internal.catalog.Catalog#fields}, the designated-timestamp filter turned into the
 * scan's partition bounds, and output names inferred for expressions without an alias,
 * such as {@code count()}, {@code sum(x)} and {@code x + 1}.
 */
public final class Planner {

    /** The single output column of EXPLAIN. */
    private static final List<Field> EXPLAIN_FIELDS = List.of(new Field("QUERY PLAN", CdbType.VARCHAR));
    static final String JSON_EACH = "json_each";
    /** The columns a {@code json_each} adds: {@code pos}, {@code key} and {@code value}. */
    static final int EACH_COLUMNS = 3;
    // sixteen tables of the most columns; each column takes a page of memory before the first row, so without a limit
    // a statement of 100 KB takes gigabytes. Below the 32,767 columns the PostgreSQL wire can count
    static final int MAX_COLUMNS = 16 * TableDef.MAX_COLUMNS;

    private final Function<String, TableDef> tables;
    private final long nowMicros;
    private final BiFunction<String, List<String>, List<Field>> sourceFields;
    private final Mode mode;
    // the queries of a WITH that a reference has planned, by identity: every later reference reads the same plan
    private final Map<Cte, PlannedCte> planned = new IdentityHashMap<>();
    // the planning thread's: what the statement's selects compute so far
    private int columns;

    private enum Mode {EXECUTE, PLAIN, DESCRIBE}

    private Planner(
            final Function<String, TableDef> tables,
            final long nowMicros,
            final BiFunction<String, List<String>, List<Field>> sourceFields,
            final Mode mode
    ) {
        this.tables = tables;
        this.nowMicros = nowMicros;
        this.sourceFields = sourceFields;
        this.mode = mode;
    }

    /**
     * The plan of {@code statement}; {@code tables} gives a table's definition by name, null when there is none;
     * {@code nowMicros} is {@code now()} for the whole statement.
     */
    public static Plan plan(final Ast.Statement statement, final Function<String, TableDef> tables,
            final long nowMicros) {
        return plan(statement, tables, nowMicros, Catalog::fields);
    }

    /** Result fields without planning writes or evaluating bound parameter values. */
    public static List<Field> describe(
            final Ast.Statement statement,
            final Function<String, TableDef> tables,
            final long nowMicros
    ) {
        final boolean parameters = Parser.DESCRIBE_PARAMETER_END.isBound();
        return switch (statement) {
            case Ast.CreateTable _, Ast.Update _, Ast.Insert _, Ast.AlterTable _, Ast.SetCompression _,
                 Ast.SetJsonSchema _,
                 Ast.DropTable _, Ast.Truncate _, Ast.DropPartition _, Ast.Delete _, Ast.DropColumn _,
                 Ast.RenameColumn _, Ast.Backup _, Ast.CreateView _, Ast.DropView _, Ast.AlterView _,
                 Ast.RefreshView _ -> List.of();
            case Ast.Explain _ when parameters -> EXPLAIN_FIELDS;
            case Ast.Query _, Ast.Show _, Ast.Explain _ -> parameters
                    ? plan(statement, tables, nowMicros, Catalog::describeFields, Mode.DESCRIBE).fields()
                    : plan(statement, tables, nowMicros).fields();
        };
    }

    /** A planner of one query, table functions' fields from the catalog; {@code scanShortcuts} as in {@link #plan}. */
    static Planner of(final Function<String, TableDef> tables, final long nowMicros, final boolean scanShortcuts) {
        return new Planner(tables, nowMicros, Catalog::fields, scanShortcuts ? Mode.EXECUTE : Mode.PLAIN);
    }

    /** {@link #plan(Ast.Statement, Function, long)} with the table functions' fields from {@code sourceFields}. */
    static Plan plan(
            final Ast.Statement statement,
            final Function<String, TableDef> tables,
            final long nowMicros,
            final BiFunction<String, List<String>, List<Field>> sourceFields
    ) {
        return plan(statement, tables, nowMicros, sourceFields, true);
    }

    /**
     * {@link #plan(Ast.Statement, Function, long, BiFunction)}; {@code scanShortcuts} false plans every scan plainly,
     * as plans were before scans took shortcuts: no pre-filter terms (so every filter stays) and a LATEST ON's scan in
     * time order. The plain plan is the reference the shortcuts are tested against.
     */
    static Plan plan(
            final Ast.Statement statement,
            final Function<String, TableDef> tables,
            final long nowMicros,
            final BiFunction<String, List<String>, List<Field>> sourceFields,
            final boolean scanShortcuts
    ) {
        return plan(statement, tables, nowMicros, sourceFields, scanShortcuts ? Mode.EXECUTE : Mode.PLAIN);
    }

    private static Plan plan(
            final Ast.Statement statement,
            final Function<String, TableDef> tables,
            final long nowMicros,
            final BiFunction<String, List<String>, List<Field>> sourceFields,
            final Mode mode
    ) {
        final Planner planner = new Planner(tables, nowMicros, sourceFields, mode);
        final Plan plan = switch (statement) {
            case Ast.Query(final Ast.QueryBody body) -> planner.shared(planner.query(body, Map.of()).plan());
            case Ast.CreateTable create -> Ddl.createTable(create, tables);
            case Ast.Update update -> planner.update(update);
            case Ast.Show show -> planner.show(show);
            case Ast.Insert insert -> planner.insert(insert);
            case Ast.AlterTable alter -> Ddl.alterTable(alter, tables);
            case Ast.SetCompression set -> Ddl.setCompression(set, tables);
            case Ast.SetJsonSchema set -> Ddl.setJsonSchema(set, tables);
            case Ast.DropTable drop -> Ddl.dropTable(drop, tables, false);
            case Ast.Truncate truncate -> Ddl.truncate(truncate, tables);
            case Ast.DropPartition drop -> Ddl.dropPartition(drop, tables, nowMicros);
            case Ast.Delete delete -> planner.delete(delete);
            case Ast.DropColumn drop -> Ddl.dropColumn(drop, tables);
            case Ast.RenameColumn rename -> Ddl.renameColumn(rename, tables);
            case Ast.Backup backup -> Ddl.backup(backup);
            case Ast.CreateView create -> ViewPlanner.create(create, tables, nowMicros);
            case Ast.DropView drop -> ViewPlanner.dropView(drop, tables);
            case Ast.AlterView alter -> ViewPlanner.setRefresh(alter, tables);
            case Ast.RefreshView refresh -> ViewPlanner.refreshView(refresh, tables, nowMicros);
            case Ast.Explain(final Ast.DropTable drop, final int _) -> new Plan.Explain(
                    Ddl.dropTable(drop, tables, true), EXPLAIN_FIELDS);
            case Ast.Explain(final Ast.Statement inner, final int _) -> new Plan.Explain(
                    plan(inner, tables, nowMicros, sourceFields, mode), EXPLAIN_FIELDS);
        };
        wirePlanned();
        return plan;
    }

    private static void wirePlanned() {
        if (Parser.WIRE_TEXTS.isBound()) {
            Parser.WIRE_TEXTS.get().planned();
        }
    }

    /**
     * A statement's plan and its result's designated timestamp column. The index is returned as
     * {@code "timestamp"} by {@code /exec}, and is -1 when the query's top relation has no designated timestamp
     * or the statement is not a query.
     */
    public record Planned(Plan plan, int timestamp) {
    }

    /** {@link #plan(Ast.Statement, Function, long)} with the designated timestamp of the result. */
    public static Planned planned(
            final Ast.Statement statement,
            final Function<String, TableDef> tables,
            final long nowMicros
    ) {
        if (statement instanceof Ast.Query(final Ast.QueryBody body)) {
            final Planner planner = new Planner(tables, nowMicros, Catalog::fields, Mode.EXECUTE);
            final Rel rel = planner.query(body, Map.of());
            wirePlanned();
            return new Planned(planner.shared(rel.plan()), rel.timestamp());
        }
        return new Planned(plan(statement, tables, nowMicros), -1);
    }

    /**
     * Counts {@code more} columns of the statement: a select's, its keys, sort expressions, aggregates and window
     * functions among them, and those a join adds to its left side; refuses the statement past {@link #MAX_COLUMNS},
     * before their pages are allocated.
     */
    void count(final int more, final int pos) {
        columns += more;
        if (columns > MAX_COLUMNS) {
            throw new CdbException("refuse statement over the column limit [columns=" + columns + ", limit="
                    + MAX_COLUMNS + ']', pos);
        }
    }

    /** A common table expression's body and the CTEs in scope where it is defined, the ones it may read. */
    record Cte(Ast.QueryBody body, Map<String, Cte> scope) {
    }

    /** A CTE as its first reference planned it, and the columns that counted ({@link #count}). */
    private record PlannedCte(String name, Rel rel, int columns) {
    }

    Rel query(final Ast.QueryBody body, final Map<String, Cte> ctes) {
        return switch (body) {
            case Ast.Select select -> new SelectPlanner(this, select, ctes).plan();
            case Ast.SetOp setOp -> setOp(setOp, ctes);
            case Ast.With(final List<Ast.Cte> list, final Ast.QueryBody inner) -> {
                // each CTE sees the scope around the WITH and the CTEs before it, never itself or a later one, which
                // a reference then reads as a table
                // a name given twice in one list is refused, as QuestDB refuses it; one from an outer WITH is shadowed
                Map<String, Cte> scope = ctes;
                final Set<String> named = new HashSet<>();
                for (final Ast.Cte cte : list) {
                    final String name = cte.name().toLowerCase(Locale.ROOT);
                    if (!named.add(name)) {
                        throw new CdbException("cannot name CTE twice [name=" + cte.name() + ']', -1);
                    }
                    final Map<String, Cte> next = new HashMap<>(scope);
                    next.put(name, new Cte(cte.body(), scope));
                    scope = next;
                }
                yield query(inner, scope);
            }
        };
    }

    /** What a FROM clause reads, each column qualified by its table's name or alias. */
    Rel from(final Ast.From from, final Map<String, Cte> ctes) {
        return switch (from) {
            case Ast.TableName(final String name, final String alias, final int pos) -> {
                final Cte cte = ctes.get(name.toLowerCase(Locale.ROOT));
                if (cte != null) {
                    yield cte(cte, name, pos).qualified(alias == null ? name : alias);
                }
                final TableDef def = tables.apply(name);
                if (def == null) {
                    throw new CdbException("cannot find table [table=" + name + ']', pos);
                }
                final String qualifier = alias == null ? def.name() : alias;
                yield def.view() == null ? Rel.of(scan(def), qualifier, def)
                        : ViewPlanner.read(this, def).qualified(qualifier);
            }
            case Ast.TableFunction(final String name, final List<Ast.Expr> _, final List<Ast.EachColumn> _,
                                   final String alias, final int pos) when name.indexOf('.') >= 0 -> {
                // a schema-qualified name: information_schema.columns is the one cdb reads
                if (!Catalog.INFORMATION_SCHEMA_COLUMNS.equals(name)) {
                    throw new CdbException("cannot find table [table=" + name + ']', pos);
                }
                // qualified by the view's own name, as PostgreSQL qualifies information_schema.columns
                yield Rel.of(new Plan.Source(name, List.of(), sourceFields.apply(name, List.of())),
                        alias == null ? "columns" : alias, -1);
            }
            case Ast.TableFunction each when JSON_EACH.equals(each.name()) ->
                    jsonEach(new Rel(new Plan.Source("one_row", List.of(), List.of()), List.of(), -1), each, "cross",
                            null, each.pos());
            case Ast.TableFunction file when FileSources.isReader(file.name()) -> {
                if (tables instanceof final ViewPlanner.Bases view) {
                    // before the file is looked for: no view reads one, whatever the folder of files holds
                    throw view.refusedFunction(file.name());
                }
                yield FileSources.from(file, tables instanceof final Store.PlannedDefs defs
                        ? defs.store().externalFiles() : null);
            }
            case Ast.TableFunction(final String name, final List<Ast.Expr> args, final List<Ast.EachColumn> _,
                                   final String alias, final int pos) -> {
                final List<String> texts = new ArrayList<>(args.size());
                for (final Ast.Expr a : args) {
                    if (!(a instanceof Ast.Literal(final Object value, final int _))
                            || (value == null && !describing())) {
                        throw new CdbException("cannot call table function with non-constant argument [function="
                                + name + ']', pos);
                    }
                    texts.add(String.valueOf(value));
                }
                final List<Field> fields = sourceFields.apply(name, texts);
                yield Rel.of(new Plan.Source(name, List.copyOf(texts), fields), alias == null ? name : alias, -1);
            }
            case Ast.Subquery(final Ast.QueryBody body, final String alias, final int _) ->
                    query(body, ctes).qualified(alias);
            case Ast.AsOfJoin join -> asOfJoin(join, asOfInput(join.left(), ctes, "left", join.pos()),
                    asOfInput(join.right(), ctes, "right", join.pos()));
            case Ast.Join(final Ast.From left, final Ast.TableFunction each, final String kind, final Ast.Expr on,
                          final int pos) when JSON_EACH.equals(each.name()) ->
                    jsonEach(from(left, ctes), each, kind, on, pos);
            case Ast.Join(final Ast.From left, final Ast.From right, final String kind, final Ast.Expr on,
                          final int pos) -> join(from(left, ctes), from(right, ctes), kind, on, pos);
        };
    }

    /**
     * {@code plan}, a whole query's, with each query of a WITH that it holds more than once under a
     * {@link Plan.Shared}. A use whose own filter went into the query is a plan of its own by now and stays one: it
     * reads fewer rows. Without shortcuts nothing is shared, as that plan is the reference the others are tested
     * against.
     */
    Plan shared(final Plan plan) {
        if (!scanShortcuts() || planned.isEmpty()) {
            return plan;
        }
        final Map<Plan, String> names = new IdentityHashMap<>();
        for (final PlannedCte cte : planned.values()) {
            // two names may stand for one plan, as when the second query only selects all of the first
            names.merge(cte.rel().plan(), cte.name(), (a, b) -> a.compareTo(b) <= 0 ? a : b);
        }
        return new Sharing(names).of(plan);
    }

    // cte's query, planned once; each reference counts its columns, as each may run it
    private Rel cte(final Cte cte, final String name, final int pos) {
        final PlannedCte seen = planned.get(cte);
        if (seen != null) {
            count(seen.columns(), pos);
            return seen.rel();
        }
        final int before = columns;
        final Rel rel = query(cte.body(), cte.scope());
        planned.put(cte, new PlannedCte(name.toLowerCase(Locale.ROOT), rel, columns - before));
        return rel;
    }

    /** {@code t}'s rows, every column. */
    static Plan.Scan scan(final TableDef def) {
        final int[] columns = new int[def.columns().size()];
        final List<Field> fields = new ArrayList<>(columns.length);
        for (int i = 0; i < columns.length; i++) {
            columns[i] = i;
            final ColumnDef c = def.columns().get(i);
            fields.add(new Field(c.name(), c.type()));
        }
        return new Plan.Scan(def.name(), columns, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                List.copyOf(fields), def.hasNanosecondTimestamp());
    }

    /** The columns counted so far ({@link #count}). */
    int columns() {
        return columns;
    }

    long nowMicros() {
        return nowMicros;
    }

    boolean scanShortcuts() {
        return mode == Mode.EXECUTE;
    }

    boolean describing() {
        return mode == Mode.DESCRIBE;
    }

    Function<String, TableDef> tables() {
        return tables;
    }

    /** The index among {@code scan}'s fields of its table's designated timestamp; -1 when it reads none. */
    int timestamp(final Plan.Scan scan) {
        final TableDef def = tables.apply(scan.table());
        if (def == null) {
            return -1;
        }
        final int[] columns = scan.columns();
        for (int i = 0; i < columns.length; i++) {
            if (columns[i] == def.timestampIndex()) {
                return i;
            }
        }
        return -1;
    }

    /**
     * {@code left}'s rows joined with the children of a JSON value of each: {@code json_each}'s argument reads the
     * columns of {@code left}. An inner join's condition filters the pairs; a left join takes only {@code ON true}.
     */
    private static Rel jsonEach(
            final Rel left,
            final Ast.TableFunction each,
            final String kind,
            final Ast.Expr on,
            final int pos
    ) {
        final Bound array = eachArray(new Binder(left, null), each);
        final boolean outer = eachKeepsEmpty(kind, on, pos);
        final List<Rel.Col> cols = eachColumns(left.cols(), each);
        final Plan plan = new Plan.JsonEach(left.plan(), array, outer, joinedFields(cols, pos));
        final List<Rel.Typed> typed = new ArrayList<>(left.typed());
        typed.addAll(eachTyped(left.width(), each));
        final Rel rel = new Rel(plan, cols, left.timestamp(), typed, left.unreadable());
        if (on == null || outer) {
            return rel;
        }
        return rel.with(new Plan.Filter(plan, eachCondition(new Binder(rel, null), kind, on, pos)));
    }

    /** The argument of {@code each}, a JSON value or text, bound by {@code binder}. */
    static Bound eachArray(final Binder binder, final Ast.TableFunction each) {
        if (each.args().size() != 1) {
            throw new CdbException("cannot call json_each with other than one argument [args=" + each.args().size()
                    + ']', each.pos());
        }
        final Bound array = Binder.typed(binder.bind(each.args().getFirst()), CdbType.JSON);
        if (!array.type().isText()) {
            throw new CdbException("cannot apply json_each to a non-text value [type=" + array.type() + ']',
                    each.pos());
        }
        return array;
    }

    /** True for a left join, which keeps a row without elements and takes only {@code ON true}. */
    static boolean eachKeepsEmpty(final String kind, final Ast.Expr on, final int pos) {
        if (!"left".equals(kind)) {
            return false;
        }
        if (!(on instanceof Ast.Literal(final Object value, final int _) && Boolean.TRUE.equals(value))) {
            throw new CdbException("cannot left join json_each on a condition other than true", pos);
        }
        return true;
    }

    /** {@code left}, then the {@link #EACH_COLUMNS} columns of {@code each} under its alias. */
    static List<Rel.Col> eachColumns(final List<Rel.Col> left, final Ast.TableFunction each) {
        final String qualifier = eachQualifier(each);
        final List<Rel.Col> cols = new ArrayList<>(left);
        cols.add(new Rel.Col(qualifier, "pos", CdbType.LONG));
        cols.add(new Rel.Col(qualifier, "key", CdbType.VARCHAR));
        cols.add(new Rel.Col(qualifier, "value", CdbType.JSON));
        return cols;
    }

    private static String eachQualifier(final Ast.TableFunction each) {
        return each.alias() == null ? JSON_EACH : each.alias();
    }

    /**
     * The columns {@code each}'s COLUMNS names, as expressions over its {@code value}; {@code at} is the index of its
     * {@code pos}. Each is bound as the same expression written out is, so it plans, runs and fails as that one does.
     */
    static List<Rel.Typed> eachTyped(final int at, final Ast.TableFunction each) {
        final Bound element = new Bound.Column(at + EACH_COLUMNS - 1, CdbType.JSON);
        final boolean alone = each.columns().size() == 1;
        final List<Rel.Typed> typed = new ArrayList<>(each.columns().size());
        for (final Ast.EachColumn c : each.columns()) {
            for (final Rel.Typed t : typed) {
                // compared as Rel.find compares, so that every column accepted can be named
                if (t.col().name().equalsIgnoreCase(c.name())) {
                    throw new CdbException("cannot repeat column name [name=" + c.name() + ']', c.pos());
                }
            }
            final CdbType type = Ddl.type(c.type(), c.pos());
            if (type == CdbType.BINARY) {
                throw new CdbException("cannot read a BINARY value from JSON; name the column VARCHAR and decode it"
                        + " [column=" + c.name() + ']', c.pos());
            }
            typed.add(new Rel.Typed(new Rel.Col(eachQualifier(each), c.name(), type),
                    eachValue(element, c, type, alone), at));
        }
        return typed;
    }

    /**
     * {@code element -> 'name'} for JSON, {@code (element ->> 'name')::type} for the rest. A column {@code alone} in
     * its COLUMNS takes an element that is no object itself, so that it reads an array of plain values:
     * {@code case when json_type(element) = 'object' then … else element end}.
     */
    private static Bound eachValue(
            final Bound element,
            final Ast.EachColumn column,
            final CdbType type,
            final boolean alone
    ) {
        final int pos = column.pos();
        final boolean json = type == CdbType.JSON;
        final Bound name = new Bound.Constant(column.name(), CdbType.VARCHAR);
        final Bound member = Binder.cast(Binder.call(json ? "->" : "->>", List.of(element, name), pos), type, pos);
        if (!alone) {
            return member;
        }
        final Bound whole = json ? element : Binder.cast(Binder.call("json_extract",
                List.of(element, new Bound.Constant("$", CdbType.VARCHAR)), pos), type, pos);
        final Bound object = Binder.call("=", List.of(Binder.call("json_type", List.of(element), pos),
                new Bound.Constant("object", CdbType.VARCHAR)), pos);
        return new Bound.Call("case", List.of(object, member, whole), type);
    }

    /** The condition of a join with {@code json_each}, bound by {@code binder}. */
    static Bound eachCondition(final Binder binder, final String kind, final Ast.Expr on, final int pos) {
        final Bound predicate = NullAsFalse.condition(binder.bindCondition(on));
        if (predicate.type() != CdbType.BOOLEAN) {
            throw new CdbException("cannot join on non-boolean condition [kind=" + kind + ']', pos);
        }
        return predicate;
    }

    /** A join's output fields: its columns, a repeated name made unique. */
    private static List<Field> joinedFields(final List<Rel.Col> cols, final int pos) {
        final List<String> names = new ArrayList<>(cols.size());
        for (final Rel.Col c : cols) {
            names.add(c.name());
        }
        final List<String> unique = Names.unique(names, new boolean[names.size()], pos);
        final List<Field> fields = new ArrayList<>(cols.size());
        for (int i = 0; i < cols.size(); i++) {
            fields.add(new Field(unique.get(i), cols.get(i).type()));
        }
        return List.copyOf(fields);
    }

    /**
     * Refuses a term {@code =} or {@code not_distinct_from} of {@code on} between an array or BINARY of the left side
     * and one of the right.
     */
    private static void refuseArrayKeys(final Bound on, final int leftWidth, final int pos) {
        final List<Bound> terms = new ArrayList<>();
        Bound.conjuncts(on, terms);
        for (final Bound term : terms) {
            if (term instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _)
                    && ("=".equals(function) || "not_distinct_from".equals(function))
                    && !Vector.isKeyType(args.getFirst().type())
                    && side(args.getFirst(), leftWidth) * side(args.getLast(), leftWidth) < 0) {
                Binder.refuseArray("join on", args.getFirst().type(), pos);
            }
        }
    }

    /** -1 when {@code value} reads columns of a join's left side only, 1 when of its right side only, else 0. */
    private static int side(final Bound value, final int leftWidth) {
        final int[] span = {Integer.MAX_VALUE, -1};
        Bound.columns(value, span);
        if (span[1] < 0) {
            return 0;
        }
        return span[1] < leftWidth ? -1 : span[0] >= leftWidth ? 1 : 0;
    }

    private Rel join(final Rel left, final Rel right, final String kind, final Ast.Expr on, final int pos) {
        count(right.width(), pos);
        final List<Rel.Col> cols = new ArrayList<>(left.cols());
        cols.addAll("left".equals(kind) ? Rel.outer(right.cols()) : right.cols());
        final List<Field> fields = joinedFields(cols, pos);
        // only the left side has typed columns, over its own: a json_each on the right is a step of its own
        final List<Rel.Unreadable> unreadable = left.unreadableWith(right);
        final Rel both = new Rel(left.plan(), cols, -1, left.typed(), unreadable);
        final Bound predicate = on == null ? null
                : NullAsFalse.condition(new Binder(both, null).bindCondition(on));
        if (predicate != null && predicate.type() != CdbType.BOOLEAN) {
            throw new CdbException("cannot join on non-boolean condition [kind=" + kind + ']', pos);
        }
        if (predicate != null) {
            refuseArrayKeys(predicate, left.width(), pos);
        }
        final Plan.Join join = new Plan.Join(left.plan(), right.plan(), kind, predicate,
                right.timestamp() >= 0 && ascending(right.plan(), right.timestamp()) ? right.timestamp() : -1, fields);
        return new Rel(join, cols, left.timestamp(), left.typed(), unreadable);
    }

    private Rel asOfJoin(final Ast.AsOfJoin join, final Rel left, final Rel right) {
        count(right.width(), join.pos());
        final List<Rel.Col> cols = new ArrayList<>(left.cols());
        cols.addAll(Rel.outer(right.cols()));
        final List<Plan.AsOfKey> keys = new ArrayList<>();
        for (final String name : join.names()) {
            final List<String> column = List.of(name);
            final int l = asOfColumn(left, column, join.pos());
            final int r = asOfColumn(right, column, join.pos());
            keys.add(asOfKey(left, right, l, r, name, join.pos()));
        }
        if (join.on() != null) {
            asOfKeys(join.on(), left, right,
                    new Rel(left.plan(), cols, -1, left.typed(), left.unreadableWith(right)), keys);
        }
        Rel l = left;
        Rel r = right;
        for (final Plan.AsOfKey key : keys) {
            l = l.nullAsFalse(key.left());
            r = r.nullAsFalse(key.right());
        }
        final Plan plan = new Plan.AsOfJoin(l.plan(), r.plan(), left.timestamp(), right.timestamp(),
                List.copyOf(keys), join.toleranceMicros(), joinedFields(cols, join.pos()));
        return new Rel(plan, cols, left.timestamp(), left.typed(), left.unreadableWith(right));
    }

    private static void asOfKeys(
            final Ast.Expr on,
            final Rel left,
            final Rel right,
            final Rel both,
            final List<Plan.AsOfKey> keys
    ) {
        if (on instanceof Ast.Binary(final String op, final Ast.Expr a, final Ast.Expr b, final int pos)) {
            if ("and".equals(op)) {
                asOfKeys(a, left, right, both, keys);
                asOfKeys(b, left, right, both, keys);
                return;
            }
            if ("=".equals(op) && a instanceof Ast.Ident(final List<String> ap, final int at)
                    && b instanceof Ast.Ident(final List<String> bp, final int bt)) {
                final int ai = asOfColumn(both, ap, at);
                final int bi = asOfColumn(both, bp, bt);
                if ((ai < left.width()) != (bi < left.width())) {
                    keys.add(asOfKey(left, right, Math.min(ai, bi), Math.max(ai, bi) - left.width(),
                            String.join(".", ap) + " = " + String.join(".", bp), pos));
                    return;
                }
            }
        }
        throw new CdbException("ASOF ON requires equality between columns from opposite sides", on.pos());
    }

    private static int asOfColumn(final Rel rel, final List<String> path, final int pos) {
        final int index = rel.resolve(path, pos);
        if (index >= rel.width()) {
            throw new CdbException("cannot join ASOF on a column of json_each's COLUMNS; select it in a subquery"
                    + " first [column=" + String.join(".", path) + ']', pos);
        }
        return index;
    }

    private static Plan.AsOfKey asOfKey(
            final Rel left,
            final Rel right,
            final int l,
            final int r,
            final String key,
            final int pos
    ) {
        final CdbType a = left.cols().get(l).type();
        final CdbType b = right.cols().get(r).type();
        if (a == b) {
            Binder.refuseArray("join on", a, pos);
        }
        if (a == CdbType.JSON || b == CdbType.JSON || !Vector.isKeyType(a)
                || a != b && !(a.isText() && b.isText())) {
            throw new CdbException("incompatible ASOF key [key=" + key + ", left=" + a + ", right=" + b + ']', pos);
        }
        return new Plan.AsOfKey(l, r);
    }

    private Rel asOfInput(final Ast.AsOfInput input, final Map<String, Cte> ctes, final String name, final int pos) {
        final Rel side = from(input.from(), ctes);
        final int ts = input.timestamp() == null ? side.timestamp() : side.find(List.of(input.timestamp()), pos);
        if (ts < 0 || ts >= side.width() || !side.cols().get(ts).type().isTimestamp()
                || !ascending(side.plan(), ts)) {
            throw new CdbException("ASOF input requires an ascending designated timestamp [side=" + name + ']', pos);
        }
        return ts == side.timestamp() ? side
                : new Rel(side.plan(), side.cols(), ts, side.typed(), side.unreadable());
    }

    private boolean ascending(final Plan plan, final int column) {
        return switch (plan) {
            case Plan.Scan scan -> !scan.newestFirst() && timestamp(scan) == column;
            case Plan.Project project -> project.exprs().get(column) instanceof Bound.Column(final int c, _)
                    && ascending(project.child(), c);
            case Plan.Filter filter -> ascending(filter.child(), column);
            case Plan.Limit limit -> ascending(limit.child(), column);
            case Plan.Sort sort -> sort.keys().getFirst().column() == column
                    && !sort.keys().getFirst().descending();
            case Plan.AsOfJoin asof -> asof.leftTimestamp() == column;
            case Plan.Join join -> column < join.left().fields().size() && ascending(join.left(), column);
            case Plan.JsonEach each -> column < each.child().fields().size() && ascending(each.child(), column);
            case Plan.FileScan scan -> scan.timestamp() == column;
            case Plan.ViewScan view -> view.timestamp() == column;
            case Plan.Source _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _, Plan.Distinct _, Plan.SetOp _,
                 Plan.Window _, Plan.Shared _, Plan.Explain _, Plan.Change _ -> false;
        };
    }

    /** Both sides' columns widened to a common type, the right cast where it differs; then ORDER BY and LIMIT. */
    private Rel setOp(final Ast.SetOp setOp, final Map<String, Cte> ctes) {
        final Rel left = query(setOp.left(), ctes);
        final Rel right = query(setOp.right(), ctes);
        if (left.width() != right.width()) {
            throw new CdbException("cannot combine queries of different widths [left=" + left.width() + ", right="
                    + right.width() + ']', setOp.pos());
        }
        final List<CdbType> types = new ArrayList<>(left.width());
        for (int i = 0; i < left.width(); i++) {
            final CdbType l = left.cols().get(i).type();
            final CdbType r = right.cols().get(i).type();
            final CdbType t = Signatures.unify(l, r);
            if (t == null) {
                throw new CdbException("cannot combine column types [column=" + left.cols().get(i).name() + ", left="
                        + l + ", right=" + r + ']', setOp.pos());
            }
            if (!"union all".equals(setOp.op())) {
                Binder.refuseArray("combine distinct rows of", t, setOp.pos());
            }
            types.add(t);
        }
        final List<String> names = new ArrayList<>(left.width());
        for (final Field f : left.plan().fields()) {
            names.add(f.name());
        }
        final Plan combined = new Plan.SetOp(setOp.op(), widen(left.plan(), types, names),
                widen(right.plan(), types, names));
        Plan out = combined;
        if (!setOp.orderBy().isEmpty()) {
            final List<Plan.SortKey> keys = new ArrayList<>();
            for (final Ast.OrderItem o : setOp.orderBy()) {
                final int at = outputIndex(o.expr(), names);
                Binder.refuseArray("order by", types.get(at), setOp.pos());
                keys.add(sortKey(at, types.get(at), null, o));
            }
            out = new Plan.Sort(out, List.copyOf(keys), -1);
        }
        out = limit(out, setOp.limit());
        final int timestamp = setOp.orderBy().isEmpty() ? -1
                : orderedTimestamp(-1, outputIndex(setOp.orderBy().getFirst().expr(), names), combined.fields(),
                        names.size());
        return Rel.of(out, null, timestamp);
    }

    /**
     * The designated timestamp of rows sorted with {@code first} as their first key, as QuestDB's ORDER BY sets it:
     * kept when the first key is the designated column ({@code timestamp}), else the first key when it is a selected
     * timestamp column, else -1.
     */
    static int orderedTimestamp(final int timestamp, final int first, final List<Field> fields, final int width) {
        if (first == timestamp) {
            return timestamp;
        }
        return first < width && fields.get(first).type().isTimestamp() ? first : -1;
    }

    /** {@code plan} under a projection casting each column to {@code types} and naming it, when any differs. */
    private static Plan widen(final Plan plan, final List<CdbType> types, final List<String> names) {
        boolean same = true;
        for (int i = 0; i < types.size(); i++) {
            final Field f = plan.fields().get(i);
            same &= f.type() == types.get(i);
        }
        if (same) {
            return plan;
        }
        final List<Bound> exprs = new ArrayList<>(types.size());
        final List<Field> fields = new ArrayList<>(types.size());
        for (int i = 0; i < types.size(); i++) {
            final Field f = plan.fields().get(i);
            exprs.add(Binder.cast(new Bound.Column(i, f.type()), types.get(i), -1));
            fields.add(new Field(names.get(i), types.get(i)));
        }
        return new Plan.Project(plan, List.copyOf(exprs), List.copyOf(fields));
    }

    /** The output column an ORDER BY item names: a 1-based position or an output name. */
    private static int outputIndex(final Ast.Expr expr, final List<String> names) {
        if (expr instanceof Ast.Literal(final Long n, final int pos)) {
            if (n < 1 || n > names.size()) {
                throw new CdbException("cannot order by position out of range [position=" + n + ']', pos);
            }
            return (int) (n - 1);
        }
        if (expr instanceof Ast.Ident(final List<String> parts, final int pos)) {
            // the rows of a set operation are of neither table
            final boolean reads = parts.size() == 1 || NullAsFalse.keeps();
            for (int i = 0; reads && i < names.size(); i++) {
                if (names.get(i).equalsIgnoreCase(parts.getLast())) {
                    return i;
                }
            }
            throw new CdbException("cannot find order column [column=" + String.join(".", parts) + ']', pos);
        }
        throw new CdbException("cannot order a set operation by an expression", -1);
    }

    /**
     * The key of input column {@code column}, of type {@code type}, that {@code item} asks for; {@code value} is what
     * the column holds, null when that is not one expression. A view of a release that ordered NULL as the smallest
     * value, or a DOUBLE's as the largest, keeps that order.
     */
    static Plan.SortKey sortKey(final int column, final CdbType type, final Bound value, final Ast.OrderItem item) {
        return NullAsFalse.sortsNull(value)
                ? new Plan.SortKey(column, item.descending(), item.descending() == (type == CdbType.DOUBLE))
                : new Plan.SortKey(column, item.descending(), item.nullsFirst());
    }

    /**
     * {@code LIMIT n} rows {@code [0, n)}, {@code LIMIT -n} the last n, {@code LIMIT a, b} rows {@code [a, b)},
     * {@code LIMIT n OFFSET m} rows {@code [m, m + n)}; a limit of ALL or NULL is none, and an offset of NULL is 0.
     */
    Plan limit(final Plan plan, final Ast.Limit limit) {
        if (limit == null || describing()) {
            return plan;
        }
        if (limit.offset() != null) {
            return offset(plan, limit);
        }
        if (limit.hi() == null && rows(limit.lo(), Long.MAX_VALUE) == Long.MAX_VALUE) {
            return plan;
        }
        final long lo = constantLong(limit.lo());
        if (limit.hi() == null) {
            // the last n rows are (-n, 0): the bounds LimitCursor reads as counted from the end
            return lo < 0 ? new Plan.Limit(plan, lo, 0) : new Plan.Limit(sorted(plan, lo), 0, lo);
        }
        final long hi = constantLong(limit.hi());
        // LimitCursor swaps bounds given high to low, so the sort keeps rows up to the larger one
        return new Plan.Limit(lo >= 0 && hi >= 0 ? sorted(plan, Math.max(lo, hi)) : plan, lo, hi);
    }

    private static Plan offset(final Plan plan, final Ast.Limit limit) {
        final long skipped = rows(limit.offset(), 0L);
        if (skipped < 0) {
            throw new CdbException("cannot skip a negative number of rows [offset=" + skipped + ']',
                    limit.offset().pos());
        }
        final long kept = rows(limit.lo(), Long.MAX_VALUE);
        if (kept < 0) {
            throw new CdbException("cannot use OFFSET with a LIMIT that counts from the end [limit=" + kept + ']',
                    limit.lo().pos());
        }
        if (kept >= Long.MAX_VALUE - skipped) {
            return new Plan.Limit(plan, skipped, Long.MAX_VALUE);
        }
        return new Plan.Limit(sorted(plan, skipped + kept), skipped, skipped + kept);
    }

    /** {@code plan}, a sort that has no limit yet told that only its first {@code rows} rows are read. */
    private static Plan sorted(final Plan plan, final long rows) {
        if (plan instanceof Plan.Sort(final Plan child, final List<Plan.SortKey> keys, final long limit) && limit < 0) {
            return new Plan.Sort(child, keys, rows);
        }
        return plan;
    }

    /** The rows {@code expr} counts, or {@code otherwise} when it is absent or NULL. */
    private static long rows(final Ast.Expr expr, final long otherwise) {
        return expr == null || constant(expr) instanceof Bound.Constant(final Object value, final CdbType _)
                && value == null ? otherwise : constantLong(expr);
    }

    private static long constantLong(final Ast.Expr expr) {
        if (constant(expr) instanceof Bound.Constant(final Long n, final CdbType _)) {
            return n;
        }
        throw new CdbException("cannot limit by non-constant value", -1);
    }

    private static Bound constant(final Ast.Expr expr) {
        return new Binder(new Rel(new Plan.Source("one_row", List.of(), List.of()), List.of(), -1), null).bind(expr);
    }

    /**
     * Each value cast to its column's type, a cast written in the statement taken as written; the designated
     * timestamp, a deduplication key, a generated column, the column a generated deduplication key reads, a column set
     * twice and a condition other than BOOLEAN are refused.
     */
    private Plan update(final Ast.Update update) {
        final TableDef def = tables.apply(update.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + update.table() + ']', update.pos());
        }
        Ddl.refuseView(def, "update", update.pos());
        final Rel rel = Rel.of(scan(def), def.name(), def.timestampIndex());
        final Binder binder = new Binder(rel, null, this, Map.of());
        final int[] columns = new int[update.assignments().size()];
        final List<Bound> values = new ArrayList<>(columns.length);
        for (int i = 0; i < columns.length; i++) {
            final Ast.Assignment a = update.assignments().get(i);
            final int c = def.columnIndex(a.column());
            if (c < 0) {
                throw new CdbException("cannot find column [column=" + a.column() + ']', update.pos());
            }
            if (c == def.timestampIndex()) {
                throw new CdbException("cannot update designated timestamp [column=" + a.column() + ']',
                        update.pos());
            }
            // the rewrite commits through the log and the applier's deduplication, which would merge the rows the
            // new key values make equal; QuestDB keeps them, so the column is refused rather than rows lost
            if (def.dedupKeys().contains(def.columns().get(c).name())) {
                throw new CdbException("cannot update deduplication key [table=" + def.name() + ", column="
                        + a.column() + ']', update.pos());
            }
            if (def.columns().get(c).generated() != null) {
                throw new CdbException("cannot update generated column [table=" + def.name() + ", column="
                        + a.column() + ']', update.pos());
            }
            for (final String key : def.dedupKeys()) {
                final Generated generated = def.columns().get(def.columnIndex(key)).generated();
                if (generated != null && def.columnIndex(generated.source()) == c) {
                    throw new CdbException("cannot update column a deduplication key is generated from [table="
                            + def.name() + ", column=" + a.column() + ", key=" + key + ']', update.pos());
                }
            }
            for (int j = 0; j < i; j++) {
                if (columns[j] == c) {
                    throw new CdbException("cannot assign column twice [table=" + def.name() + ", column="
                            + a.column() + ']', update.pos());
                }
            }
            final CdbType to = def.columns().get(c).type();
            final Bound bound = Binder.arrayText(binder.bind(a.value()), to);
            // a cast here would check every row the rewrite reads, the writer only those the condition hits
            final Bound value = checkedByWriter(bound, to) ? bound : stored(bound, a.column(), to, update.pos());
            if (implicitCast(bound, value) && !castable(bound.type(), to)) {
                throw new CdbException("cannot assign value of other type [column=" + a.column() + ", type="
                        + bound.type() + ", target=" + to + ']', update.pos());
            }
            columns[i] = c;
            values.add(value);
        }
        final Bound where = update.where() == null ? null
                : NullAsFalse.condition(binder.bindCondition(update.where()));
        if (where != null && where.type() != CdbType.BOOLEAN) {
            throw new CdbException("cannot update by non-boolean condition [table=" + def.name() + ", type="
                    + where.type() + ']', update.pos());
        }
        return new Plan.Update(def.name(), columns, List.copyOf(values), where);
    }

    /** The condition over the table's columns, which must be BOOLEAN; a table without designated timestamp too. */
    private Plan delete(final Ast.Delete delete) {
        final TableDef def = tables.apply(delete.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + delete.table() + ']', delete.pos());
        }
        Ddl.refuseView(def, "delete from", delete.pos());
        if (delete.where() == null) {
            return new Plan.Delete(def.name(), null);
        }
        final Rel rel = Rel.of(scan(def), def.name(), def.timestampIndex());
        final Bound where = NullAsFalse.condition(
                new Binder(rel, null, this, Map.of()).bindCondition(delete.where()));
        if (where.type() != CdbType.BOOLEAN) {
            throw new CdbException("cannot delete by non-boolean condition [table=" + def.name() + ", type="
                    + where.type() + ']', delete.pos());
        }
        return new Plan.Delete(def.name(), where);
    }

    /**
     * Every row of the VALUES list or of the query, its values cast to the column types; the designated timestamp must
     * be among the columns, as QuestDB requires. The condition of REPLACE WHERE is read into ranges of that timestamp.
     */
    private Plan insert(final Ast.Insert insert) {
        final int pos = insert.pos();
        final TableDef def = tables.apply(insert.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + insert.table() + ']', pos);
        }
        Ddl.refuseView(def, "insert into", pos);
        final int[] columns = insertColumns(def, insert.columns(), pos);
        final int timestamp = def.timestampIndex();
        if (timestamp >= 0 && !Arrays.stream(columns).anyMatch(c -> c == timestamp)) {
            throw new CdbException("cannot insert without designated timestamp [table=" + def.name() + ", column="
                    + def.columns().get(timestamp).name() + ']', pos);
        }
        final Plan.TimeRanges replaced = insert.replaced() == null ? null : replaced(def, insert.replaced(), pos);
        final List<Plan> sources = new ArrayList<>();
        if (insert.query() != null) {
            final Plan query = query(insert.query(), Map.of()).plan();
            final List<Field> fields = query.fields();
            if (fields.size() != columns.length) {
                throw new CdbException("cannot insert query of other column count [table=" + def.name()
                        + ", expected=" + columns.length + ", actual=" + fields.size() + ']', pos);
            }
            final List<Bound> values = new ArrayList<>(fields.size());
            for (int i = 0; i < fields.size(); i++) {
                values.add(new Bound.Column(i, fields.get(i).type()));
            }
            sources.add(shared(insertSource(def, columns, query, values, pos)));
        } else {
            final Rel one = new Rel(new Plan.Source("one_row", List.of(), List.of()), List.of(), -1);
            final Binder binder = new Binder(one, null);
            for (final List<Ast.Expr> row : insert.rows()) {
                if (row.size() != columns.length) {
                    throw new CdbException("cannot insert row of other value count [table=" + def.name()
                            + ", expected=" + columns.length + ", actual=" + row.size() + ']', pos);
                }
                final List<Bound> values = new ArrayList<>(row.size());
                for (final Ast.Expr value : row) {
                    values.add(binder.bind(value));
                }
                sources.add(insertSource(def, columns, one.plan(), values, pos));
            }
        }
        return new Plan.Insert(def.name(), columns, replaced, List.copyOf(sources));
    }

    private Plan.TimeRanges replaced(final TableDef def, final Ast.Expr condition, final int pos) {
        final int timestamp = def.timestampIndex();
        if (timestamp < 0) {
            throw new CdbException("cannot replace rows of a table without designated timestamp [table=" + def.name()
                    + ']', pos);
        }
        final ColumnDef column = def.columns().get(timestamp);
        final Binder binder = new Binder(Rel.of(scan(def), def.name(), timestamp), null);
        final Bound where = binder.bindValue(condition);
        final Plan.TimeRanges ranges = hasOtherConstant(binder, condition, timestamp) ? null
                : Pruning.ranges(where, timestamp, column.type(), nowMicros);
        if (ranges != null) {
            return ranges;
        }
        if (Parser.DESCRIBE_PARAMETER_END.isBound()) {
            // a statement described before its parameters are bound: the ranges are known when it runs
            return new Plan.TimeRanges(new long[0], new long[0], column.type() == CdbType.TIMESTAMP_NS);
        }
        throw new CdbException("cannot replace rows by this condition: only IN with intervals, BETWEEN, =, <, <=, >"
                + " and >= between the designated timestamp and constants or now(), joined by AND and OR [table="
                + def.name() + ", column=" + column.name() + ']', pos);
    }

    // whether a term of the condition is a constant other than an IN of the designated timestamp, which binds to false
    // when its intervals hold no instant of the type: one of another column, or a plain false, must not pass for it
    private static boolean hasOtherConstant(final Binder binder, final Ast.Expr condition, final int timestamp) {
        if (condition instanceof Ast.Binary(final String op, final Ast.Expr left, final Ast.Expr right, final int _)
                && ("and".equals(op) || "or".equals(op))) {
            return hasOtherConstant(binder, left, timestamp) || hasOtherConstant(binder, right, timestamp);
        }
        return binder.bindValue(condition) instanceof Bound.Constant && !(condition instanceof final Ast.In in
                && Pruning.isColumn(binder.bindValue(in.operand()), timestamp));
    }

    /** The indexes of the columns an INSERT lists, every column not generated in table order when it lists none. */
    private static int[] insertColumns(final TableDef def, final List<String> names, final int pos) {
        if (names.isEmpty()) {
            return IntStream.range(0, def.columns().size()).filter(c -> def.columns().get(c).generated() == null)
                    .toArray();
        }
        final int[] columns = new int[names.size()];
        for (int i = 0; i < columns.length; i++) {
            final int c = def.columnIndex(names.get(i));
            if (c < 0) {
                throw new CdbException("cannot find column [column=" + names.get(i) + ']', pos);
            }
            if (def.columns().get(c).generated() != null) {
                throw new CdbException("cannot insert into generated column [table=" + def.name() + ", column="
                        + names.get(i) + ']', pos);
            }
            for (int j = 0; j < i; j++) {
                if (columns[j] == c) {
                    throw new CdbException("cannot insert column twice [column=" + names.get(i) + ']', pos);
                }
            }
            columns[i] = c;
        }
        return columns;
    }

    /** {@code values} over {@code input}, each cast to the type of its column; a NULL designated timestamp refused. */
    private static Plan insertSource(
            final TableDef def,
            final int[] columns,
            final Plan input,
            final List<Bound> values,
            final int pos
    ) {
        final List<Bound> cast = new ArrayList<>(values.size());
        final List<Field> fields = new ArrayList<>(values.size());
        for (int i = 0; i < columns.length; i++) {
            final ColumnDef column = def.columns().get(columns[i]);
            final CdbType to = column.type();
            final Bound bound = Binder.arrayText(values.get(i), to);
            final CdbType from = bound.type();
            final boolean checkedByWriter = checkedByWriter(bound, to);
            final Bound value = checkedByWriter ? bound : stored(bound, column.name(), to, pos);
            if (implicitCast(bound, value) && !insertable(from, to)) {
                throw new CdbException("cannot insert value of other type [column=" + column.name() + ", type="
                        + from + ", target=" + to + ']', pos);
            }
            if (columns[i] == def.timestampIndex() && value instanceof Bound.Constant(final Object v, final CdbType _)
                    && v == null) {
                throw new CdbException("cannot insert NULL designated timestamp [column=" + column.name() + ']', pos);
            }
            cast.add(value);
            // a projection keeps text as text: a UUID column's is read by the writer
            fields.add(new Field(column.name(), checkedByWriter && to == CdbType.UUID ? from : to));
        }
        return new Plan.Project(input, List.copyOf(cast), List.copyOf(fields));
    }

    /**
     * Whether {@code value} is a text the writer of a {@code to} column checks, once, naming the table and the column:
     * any for a JSON column, one that is no constant for a UUID column.
     */
    private static boolean checkedByWriter(final Bound value, final CdbType to) {
        if (value.type() == null || !value.type().isText()) {
            return false;
        }
        return to == CdbType.JSON || to == CdbType.UUID && value.type() != CdbType.JSON
                && !(value instanceof Bound.Constant);
    }

    /** {@code value} as a value of {@code column}; a text constant that is no UUID is refused by a UUID column. */
    private static Bound stored(final Bound value, final String column, final CdbType to, final int pos) {
        if (to == CdbType.UUID && value instanceof Bound.Constant(final String text, final CdbType _)
                && !Uuids.isText(text)) {
            throw new CdbException("cannot read text as UUID [column=" + column + ", text=" + text + ']', pos);
        }
        return Binder.cast(value, to, pos);
    }

    /**
     * Whether {@code cast} is a conversion the column's type added to {@code value}; a cast written in the statement,
     * {@code x::LONG} or {@code cast(x AS LONG)}, already has the column's type and is taken as written.
     */
    private static boolean implicitCast(final Bound value, final Bound cast) {
        return cast != value && cast instanceof Bound.Call(final String function, final List<Bound> _,
                final CdbType _) && "cast".equals(function);
    }

    /** What UPDATE assigns, and text read as a timestamp, as QuestDB's INSERT parses a string into one. */
    private static boolean insertable(final CdbType from, final CdbType to) {
        return castable(from, to) || from.isText() && to.isTimestamp();
    }

    private static boolean castable(final CdbType from, final CdbType to) {
        return from.isText() && to.isText() || from == CdbType.LONG && to == CdbType.DOUBLE
                || from == CdbType.LONG && to.isTimestamp() || from.isTimestamp() && to.isTimestamp()
                || from == CdbType.LONG_ARRAY && to == CdbType.DOUBLE_ARRAY;
    }

    /**
     * {@code SHOW TABLES}, {@code SHOW COLUMNS FROM t}, {@code SHOW CREATE TABLE t}, {@code SHOW PARTITIONS FROM t} and
     * {@code SHOW WAL [FROM t]} and {@code SHOW STORAGE}; others are not supported.
     */
    private Plan show(final Ast.Show show) {
        return switch (show.what().toLowerCase(Locale.ROOT)) {
            case "tables" -> new Plan.Source("show_tables", List.of(), sourceFields.apply("show_tables", List.of()));
            case "storage" -> new Plan.Source("storage", List.of(), sourceFields.apply("storage", List.of()));
            case "columns" -> tableListing(show, "show_columns");
            case "create table" -> tableListing(show, "show_create_table");
            case "partitions" -> tableListing(show, "table_partitions");
            case "wal" -> show.table() == null
                    ? new Plan.Source("show_wal", List.of(), sourceFields.apply("show_wal", List.of()))
                    : tableListing(show, "show_wal");
            default -> throw new CdbException("cannot show unsupported listing [what=" + show.what() + ']', show.pos());
        };
    }

    /** The listing {@code function} of the table {@code show} names, which must exist. */
    private Plan tableListing(final Ast.Show show, final String function) {
        final TableDef def = function.equals("show_wal") && tables instanceof Store.PlannedDefs defs
                ? defs.store().walDefinition(show.table()) : tables.apply(show.table());
        if (def == null) {
            throw new CdbException("cannot find table [table=" + show.table() + ']', show.pos());
        }
        final List<String> args = List.of(def.name());
        return new Plan.Source(function, args, sourceFields.apply(function, args));
    }
}
