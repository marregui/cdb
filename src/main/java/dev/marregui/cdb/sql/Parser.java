package dev.marregui.cdb.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.json.JsonNumber;
import dev.marregui.cdb.json.JsonPath;
import dev.marregui.cdb.json.JsonPredicate;
import dev.marregui.cdb.store.PartitionAction;

/**
 * Parses one SQL statement into its {@link Ast}, by recursive descent over the tokens of {@link Lexer}.
 *
 * <p>Keywords match in any case; a double-quoted identifier is never a keyword. A word in {@code RESERVED} is not
 * taken as a column, table or alias unless it is double-quoted, and is taken as a function name only when a
 * parenthesis follows it. Operator precedence, loosest first: {@code OR}, {@code AND}, {@code NOT}, the comparisons
 * with {@code IN}, {@code BETWEEN}, {@code LIKE}, {@code ILIKE} and {@code IS}, {@code ||}, {@code + -},
 * {@code * / %}, unary {@code -}, {@code ::}. The parser also applies these rules:
 * <ul>
 *   <li>An {@code ORDER BY} or {@code LIMIT} after the last operand of {@code UNION}, {@code EXCEPT} or
 *   {@code INTERSECT} orders or limits the whole set operation; an operand that needs its own is parenthesised.
 *   {@code INTERSECT} binds tighter than {@code UNION} and {@code EXCEPT}.</li>
 *   <li>A statement or set operand that is a table name or a table function alone ({@code t LIMIT 5},
 *   {@code tables()}) is {@code SELECT * FROM} it.</li>
 *   <li>{@code x IN 'text'} without parentheses is the interval form: an {@link Ast.In} with that one value.</li>
 *   <li>A minus sign directly before a number is part of the literal ({@code -5} is {@code Literal(-5)}), unless a
 *   {@code ::} follows the number, which binds tighter.</li>
 *   <li>A single-quoted from item, {@code FROM 'trades'}, is a table name.</li>
 *   <li>A from item's designated-timestamp clause, {@code (SELECT …) timestamp(ts)}, is read and dropped: the tree
 *   has no place for it.</li>
 * </ul>
 * {@code SHOW} gives {@link Ast.Show#what()} {@code tables}, {@code columns}, {@code create table}, {@code partitions}
 * or {@code wal}. {@code EXPLAIN} takes any statement after it. A statement starts with {@code BACKUP} only when
 * {@code TO} or {@code DATABASE} follows it: {@code backup} alone is a table's name. {@code CREATE
 * TABLE} gives column types and the partition unit upper case; {@code FILL} values are lower-case words or numbers
 * as written. A failure is a {@link CdbException} whose position is the offending token's offset, or the text's
 * length when the statement ends early.
 */
public final class Parser {

    private static final Set<String> COMPARISONS = Set.of("=", "!=", "<>", "<", "<=", ">", ">=");
    private static final Set<String> NEGATABLE = Set.of("in", "between", "like", "ilike");
    private static final Set<String> RESERVED = Set.of(
            "all", "and", "as", "between", "by", "case", "cross", "distinct", "else", "end", "except", "false",
            "from", "full", "group", "having", "ilike", "in", "inner", "intersect", "is", "join", "latest", "left",
            "like", "limit", "not", "null", "on", "or", "order", "outer", "over", "right", "sample", "select", "then",
            "true", "union", "when", "where", "with");
    private static final Set<String> SAMPLE_UNITS = Set.of("U", "T", "s", "m", "h", "d", "M", "y");
    /**
     * The deepest an expression or query may nest, counting each operator of a chain as one level: the parser and the
     * planner recurse over the tree, and past some depth a thread's stack runs out. Measured 2026-11-19 on a 1 MiB
     * stack, the JVM's default: nested subqueries, the heaviest shape, overflowed it in parse and plan between 450
     * and 475 levels, every expression shape held 475; this is about half of that, left for the executor's recursion.
     */
    static final int MAX_DEPTH = 256;

    private final String sql;
    private final List<Lexer.Token> tokens;
    private int index;
    private int depth;

    private Parser(final String sql) {
        this.sql = sql;
        this.tokens = Lexer.tokenize(sql);
    }

    /**
     * The statement {@code sql} holds, with an optional trailing semicolon.
     *
     * @throws CdbException when the text is not one statement of the grammar
     */
    public static Ast.Statement parse(final String sql) {
        final Parser parser = new Parser(sql);
        final Ast.Statement statement = parser.statement();
        parser.acceptSymbol(";");
        if (parser.peek().kind() != Lexer.Kind.END) {
            throw parser.unexpected("end of statement");
        }
        return statement;
    }

    /** {@code SELECT * FROM (body) ORDER BY … LIMIT …}, for a body that already has its own order or limit. */
    private static Ast.Select wrapped(
            final Ast.QueryBody body,
            final List<Ast.OrderItem> orderBy,
            final Ast.Limit limit,
            final int pos
    ) {
        final List<Ast.SelectItem> star = List.of(new Ast.SelectItem(new Ast.Star(null, pos), null));
        return new Ast.Select(false, star, new Ast.Subquery(body, null, pos), null, null, null, List.of(), null,
                orderBy, limit, pos);
    }

    private static String lower(final String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    private static String upper(final String text) {
        return text.toUpperCase(Locale.ROOT);
    }

    /** {@code text} with every character outside printable ASCII written {@code U+XXXX}. */
    private static String printable(final String text) {
        final StringBuilder shown = new StringBuilder(text.length());
        for (int i = 0, n = text.length(); i < n; i++) {
            shown.append(Lexer.printable(text.charAt(i)));
        }
        return shown.toString();
    }

    private Ast.Statement statement() {
        if (isWord("create")) {
            return createTable();
        }
        if (isWord("update")) {
            return update();
        }
        if (isWord("show")) {
            return show();
        }
        if (isWord("insert")) {
            return insert();
        }
        if (isWord("alter")) {
            return alterTable();
        }
        if (isWord("drop")) {
            return dropTable();
        }
        if (isWord("truncate")) {
            return truncate();
        }
        if (isWord("delete")) {
            return delete();
        }
        if (isWord("backup") && (isWordAt(1, "to") || isWordAt(1, "database"))) {
            return backup();
        }
        if (isWord("explain")) {
            final int pos = next().start();
            return new Ast.Explain(statement(), pos);
        }
        return new Ast.Query(query());
    }

    private Ast.QueryBody query() {
        final int outer = deeper();
        final Ast.QueryBody body = with();
        depth = outer;
        return body;
    }

    private Ast.QueryBody with() {
        if (!acceptWord("with")) {
            return ordered();
        }
        final List<Ast.Cte> ctes = new ArrayList<>();
        do {
            final String name = name();
            expectWord("as");
            expectSymbol("(");
            final Ast.QueryBody body = query();
            expectSymbol(")");
            ctes.add(new Ast.Cte(name, body));
        } while (acceptSymbol(","));
        return new Ast.With(List.copyOf(ctes), ordered());
    }

    /** A set expression and the {@code ORDER BY} and {@code LIMIT} after it, which apply to the whole of it. */
    private Ast.QueryBody ordered() {
        final int pos = peek().start();
        final Ast.QueryBody body = union();
        final List<Ast.OrderItem> orderBy = acceptPair("order", "by") ? orderItems() : List.of();
        final Ast.Limit limit = acceptWord("limit") ? limit() : null;
        if (orderBy.isEmpty() && limit == null) {
            return body;
        }
        return switch (body) {
            case Ast.Select(
                    final boolean distinct,
                    final List<Ast.SelectItem> items,
                    final Ast.From from,
                    final Ast.Expr where,
                    final Ast.LatestOn latestOn,
                    final Ast.SampleBy sampleBy,
                    final List<Ast.Expr> groupBy,
                    final Ast.Expr having,
                    final List<Ast.OrderItem> ownOrder,
                    final Ast.Limit ownLimit,
                    final int selectPos
            ) when ownOrder.isEmpty() && ownLimit == null ->
                    new Ast.Select(distinct, items, from, where, latestOn, sampleBy, groupBy, having,
                            orderBy, limit, selectPos);
            case Ast.SetOp(
                    final String op,
                    final Ast.QueryBody left,
                    final Ast.QueryBody right,
                    final List<Ast.OrderItem> ownOrder,
                    final Ast.Limit ownLimit,
                    final int setPos
            ) when ownOrder.isEmpty() && ownLimit == null -> new Ast.SetOp(op, left, right, orderBy, limit, setPos);
            case Ast.Select _, Ast.SetOp _, Ast.With _ -> wrapped(body, orderBy, limit, pos);
        };
    }

    private Ast.QueryBody union() {
        final int pos = peek().start();
        final int outer = depth;
        Ast.QueryBody left = intersect();
        while (isWord("union") || isWord("except")) {
            deeper();
            final String op = lower(next().text());
            final String kind = op.equals("union") && acceptWord("all") ? "union all" : op;
            left = new Ast.SetOp(kind, left, intersect(), List.of(), null, pos);
        }
        depth = outer;
        return left;
    }

    private Ast.QueryBody intersect() {
        final int pos = peek().start();
        final int outer = depth;
        Ast.QueryBody left = operand();
        while (acceptWord("intersect")) {
            deeper();
            left = new Ast.SetOp("intersect", left, operand(), List.of(), null, pos);
        }
        depth = outer;
        return left;
    }

    private Ast.QueryBody operand() {
        if (acceptSymbol("(")) {
            final Ast.QueryBody body = query();
            expectSymbol(")");
            return body;
        }
        if (isWord("select")) {
            return select();
        }
        if (isName()) {
            final int pos = peek().start();
            final List<Ast.SelectItem> star = List.of(new Ast.SelectItem(new Ast.Star(null, pos), null));
            return selectTail(false, star, from(), pos);
        }
        throw unexpected("SELECT");
    }

    private Ast.Select select() {
        final int pos = expectWord("select").start();
        final boolean distinct = acceptWord("distinct");
        final List<Ast.SelectItem> items = new ArrayList<>();
        do {
            final Ast.Expr expr = expression();
            items.add(new Ast.SelectItem(expr, alias()));
        } while (acceptSymbol(","));
        final Ast.From from = acceptWord("from") ? from() : null;
        return selectTail(distinct, List.copyOf(items), from, pos);
    }

    /** The clauses of a select after its {@code FROM}, up to its {@code HAVING}. */
    private Ast.Select selectTail(
            final boolean distinct,
            final List<Ast.SelectItem> items,
            final Ast.From from,
            final int pos
    ) {
        final Ast.Expr where = acceptWord("where") ? expression() : null;
        final Ast.LatestOn latestOn = acceptWord("latest") ? latestOn() : null;
        final Ast.SampleBy sampleBy = acceptWord("sample") ? sampleBy() : null;
        final List<Ast.Expr> groupBy = acceptPair("group", "by") ? expressions() : List.of();
        final Ast.Expr having = acceptWord("having") ? expression() : null;
        return new Ast.Select(distinct, items, from, where, latestOn, sampleBy, groupBy, having, List.of(), null, pos);
    }

    private Ast.From from() {
        final int pos = peek().start();
        Ast.From left = fromItem();
        String kind = joinKind();
        while (kind != null) {
            final Ast.From right = fromItem();
            final Ast.Expr on = kind.equals("cross") ? null : joinCondition();
            left = new Ast.Join(left, right, kind, on, pos);
            kind = joinKind();
        }
        return left;
    }

    private String joinKind() {
        if (acceptWord("join")) {
            return "inner";
        }
        if (acceptWord("inner")) {
            expectWord("join");
            return "inner";
        }
        if (acceptWord("left")) {
            acceptWord("outer");
            expectWord("join");
            return "left";
        }
        if (acceptWord("cross")) {
            expectWord("join");
            return "cross";
        }
        return null;
    }

    private Ast.Expr joinCondition() {
        expectWord("on");
        return expression();
    }

    private Ast.From fromItem() {
        final Lexer.Token first = peek();
        if (acceptSymbol("(")) {
            final Ast.QueryBody body = query();
            expectSymbol(")");
            return new Ast.Subquery(body, fromSuffix(), first.start());
        }
        if (first.kind() == Lexer.Kind.STRING) {
            return new Ast.TableName(next().text(), fromSuffix(), first.start());
        }
        final String name = name();
        if (acceptSymbol(".")) {
            // a schema-qualified name is a catalogue source, lower case as a table function's name is; the planner
            // knows the one it reads, information_schema.columns. A quoted or string name with a dot stays a table's
            final String qualified = lower(name) + '.' + lower(name());
            return new Ast.TableFunction(qualified, List.of(), fromSuffix(), first.start());
        }
        if (first.kind() == Lexer.Kind.WORD && acceptSymbol("(")) {
            final List<Ast.Expr> args = isSymbol(")") ? List.of() : expressions();
            expectSymbol(")");
            return new Ast.TableFunction(lower(name), args, fromSuffix(), first.start());
        }
        return new Ast.TableName(name, fromSuffix(), first.start());
    }

    /** A from item's alias, with QuestDB's designated-timestamp clause before or after it read and dropped. */
    private String fromSuffix() {
        skipDesignatedTimestamp();
        final String alias = alias();
        skipDesignatedTimestamp();
        return alias;
    }

    private void skipDesignatedTimestamp() {
        if (isWord("timestamp") && isSymbolAt(1, "(")) {
            next();
            parenthesisedName();
        }
    }

    private String alias() {
        if (acceptWord("as")) {
            return anyName();
        }
        return isName() ? next().text() : null;
    }

    private Ast.LatestOn latestOn() {
        expectWord("on");
        final String timestamp = name();
        expectWord("partition");
        expectWord("by");
        return new Ast.LatestOn(timestamp, names());
    }

    private Ast.SampleBy sampleBy() {
        expectWord("by");
        final long count = integer(expect(Lexer.Kind.NUMBER, "sample count"));
        final Lexer.Token unit = peek();
        if (unit.kind() != Lexer.Kind.WORD || !SAMPLE_UNITS.contains(unit.text())) {
            throw unexpected("sample unit");
        }
        next();
        final List<String> fill = new ArrayList<>();
        if (acceptWord("fill")) {
            expectSymbol("(");
            do {
                fill.add(fillValue());
            } while (acceptSymbol(","));
            expectSymbol(")");
        }
        final boolean alignToCalendar = acceptWord("align") && alignment();
        return new Ast.SampleBy(count, unit.text(), List.copyOf(fill), alignToCalendar);
    }

    private String fillValue() {
        if (acceptGroupedNull()) {
            return "null";
        }
        final Lexer.Token token = peek();
        if (token.kind() == Lexer.Kind.WORD) {
            return lower(next().text());
        }
        if (token.kind() == Lexer.Kind.NUMBER) {
            return next().text();
        }
        if (isSymbol("-") && peekAt(1).kind() == Lexer.Kind.NUMBER) {
            next();
            return "-" + next().text();
        }
        throw unexpected("fill value");
    }

    /** {@code TO CALENDAR} is true; {@code TO FIRST OBSERVATION}, which cdb does not run, is refused. */
    private boolean alignment() {
        expectWord("to");
        if (acceptWord("calendar")) {
            return true;
        }
        final int pos = peek().start();
        expectWord("first");
        expectWord("observation");
        throw new CdbException("cannot sample ALIGN TO FIRST OBSERVATION, only ALIGN TO CALENDAR [position=" + pos
                + "]", pos);
    }

    private List<Ast.OrderItem> orderItems() {
        final List<Ast.OrderItem> items = new ArrayList<>();
        do {
            final Ast.Expr expr = expression();
            final boolean descending = acceptWord("desc");
            if (!descending) {
                acceptWord("asc");
            }
            items.add(new Ast.OrderItem(expr, descending));
        } while (acceptSymbol(","));
        return List.copyOf(items);
    }

    private Ast.Limit limit() {
        final Ast.Expr lo = expression();
        final Ast.Expr hi = acceptSymbol(",") ? expression() : null;
        return new Ast.Limit(lo, hi);
    }

    private Ast.CreateTable createTable() {
        final int pos = expectWord("create").start();
        expectWord("table");
        final boolean ifNotExists = acceptWord("if");
        if (ifNotExists) {
            expectWord("not");
            expectWord("exists");
        }
        final String name = peek().kind() == Lexer.Kind.STRING ? next().text() : name();
        expectSymbol("(");
        final List<Ast.ColumnSpec> columns = new ArrayList<>();
        String timestamp = null;
        String partitionBy = null;
        do {
            final Ast.ColumnSpec column = columnSpec();
            columns.add(column);
            if (acceptWord("designated")) {
                if (timestamp != null || !column.type().equals("TIMESTAMP")) {
                    throw unexpected("one designated TIMESTAMP");
                }
                timestamp = column.name();
                if (acceptPair("partition", "by")) {
                    partitionBy = upper(expect(Lexer.Kind.WORD, "partition unit").text());
                }
            }
        } while (acceptSymbol(","));
        expectSymbol(")");
        if (acceptWord("timestamp")) {
            if (timestamp != null) {
                throw unexpected("one designated TIMESTAMP");
            }
            timestamp = parenthesisedName();
        }
        if (acceptPair("partition", "by")) {
            if (partitionBy != null) {
                throw unexpected("one PARTITION BY clause");
            }
            partitionBy = upper(expect(Lexer.Kind.WORD, "partition unit").text());
        }
        final String ttl = acceptWord("ttl") ? ttl() : null;
        if (acceptWord("bypass")) {
            expectWord("wal");
        } else {
            acceptWord("wal");
        }
        final List<String> dedupKeys = acceptWord("dedup") ? dedupKeys() : List.of();
        return new Ast.CreateTable(name, ifNotExists, List.copyOf(columns), timestamp, partitionBy, ttl, dedupKeys,
                pos);
    }

    /**
     * A column's name and type and, after a SYMBOL only, QuestDB's options in its order:
     * {@code [CAPACITY n] [CACHE | NOCACHE] [INDEX [CAPACITY n]]}. Their values are checked when the table is planned.
     */
    private Ast.ColumnSpec columnSpec() {
        final String name = name();
        final String type = typeName("column type");
        if (type.equals("JSON") && acceptWord("schema")) {
            final String schema = schemaObject();
            return new Ast.ColumnSpec(name, type, -1, false, false, -1, schema, forNewWrites());
        }
        if (!type.equals("SYMBOL")) {
            return new Ast.ColumnSpec(name, type);
        }
        final long capacity = acceptWord("capacity") ? integer(expect(Lexer.Kind.NUMBER, "capacity")) : -1;
        final boolean noCache = acceptWord("nocache");
        if (!noCache) {
            acceptWord("cache");
        }
        final boolean index = acceptWord("index");
        final long indexCapacity = index && acceptWord("capacity")
                ? integer(expect(Lexer.Kind.NUMBER, "capacity"))
                : -1;
        return new Ast.ColumnSpec(name, type, capacity, noCache, index, indexCapacity);
    }

    private String schemaObject() {
        expectSymbol("(");
        if (peek().kind() != Lexer.Kind.JSON_LITERAL || sql.charAt(peek().start()) != '{') {
            throw unexpected("JSON schema object");
        }
        final String schema = next().text();
        expectSymbol(")");
        return schema;
    }

    /**
     * Reads the optional {@code FOR NEW WRITES} for a declaration or schema change. CREATE TABLE accepts it so
     * replaying SHOW CREATE TABLE reproduces the pending state.
     */
    private boolean forNewWrites() {
        if (!acceptWord("for")) {
            return false;
        }
        expectWord("new");
        expectWord("writes");
        return true;
    }

    /** The {@code TTL} as written, from its number to the end of its unit ({@code 30 DAYS}, {@code 2w}). */
    private String ttl() {
        final Lexer.Token count = expect(Lexer.Kind.NUMBER, "ttl count");
        final Lexer.Token unit = expect(Lexer.Kind.WORD, "ttl unit");
        return sql.substring(count.start(), unit.end());
    }

    private List<String> dedupKeys() {
        expectWord("upsert");
        expectWord("keys");
        expectSymbol("(");
        final List<String> keys = names();
        expectSymbol(")");
        return keys;
    }

    private String parenthesisedName() {
        expectSymbol("(");
        final String name = name();
        expectSymbol(")");
        return name;
    }

    private Ast.Update update() {
        final int pos = expectWord("update").start();
        final String table = name();
        expectWord("set");
        final List<Ast.Assignment> assignments = new ArrayList<>();
        do {
            final String column = name();
            expectSymbol("=");
            assignments.add(new Ast.Assignment(column, expression()));
        } while (acceptSymbol(","));
        final Ast.Expr where = acceptWord("where") ? expression() : null;
        return new Ast.Update(table, List.copyOf(assignments), where, pos);
    }

    private Ast.Insert insert() {
        final int pos = expectWord("insert").start();
        expectWord("into");
        final String table = name();
        List<String> columns = List.of();
        if (acceptSymbol("(")) {
            columns = names();
            expectSymbol(")");
        }
        if (!acceptWord("values")) {
            return new Ast.Insert(table, columns, List.of(), query(), pos);
        }
        final List<List<Ast.Expr>> rows = new ArrayList<>();
        do {
            expectSymbol("(");
            rows.add(expressions());
            expectSymbol(")");
        } while (acceptSymbol(","));
        return new Ast.Insert(table, columns, List.copyOf(rows), null, pos);
    }

    private Ast.DropPartition partitionNames(final String table, final int pos, final PartitionAction action) {
        expectWord("list");
        final List<String> names = new ArrayList<>();
        do {
            names.add(expect(Lexer.Kind.STRING, "partition name").text());
        } while (acceptSymbol(","));
        final PartitionAction formatAction;
        if (action == PartitionAction.DETACH && acceptWord("to")) {
            expectWord("parquet");
            formatAction = PartitionAction.DETACH_PARQUET;
        } else {
            formatAction = action;
        }
        return new Ast.DropPartition(table, List.copyOf(names), null, pos, formatAction);
    }

    /**
     * ADD accepts one optional {@code COLUMN} and an optional {@code IF NOT EXISTS} per column.
     * Partition changes take {@code LIST} and partition names as strings. DETACH accepts {@code TO PARQUET}.
     * DROP PARTITION also accepts {@code WHERE}.
     * DROP COLUMN and RENAME COLUMN each affect one column and require the {@code COLUMN} keyword.
     */
    private Ast.Statement alterTable() {
        final int pos = expectWord("alter").start();
        expectWord("table");
        final String table = name();
        if (acceptWord("set")) {
            expectWord("ttl");
            return new Ast.AlterTable(table, List.of(), ttl(), pos);
        }
        if (acceptWord("alter")) {
            expectWord("column");
            final String column = name();
            if (acceptPair("drop", "schema")) {
                return new Ast.SetJsonSchema(table, column, Ast.JsonSchemaAction.DROP, null, pos);
            }
            if (acceptPair("validate", "schema")) {
                return new Ast.SetJsonSchema(table, column, Ast.JsonSchemaAction.VALIDATE, null, pos);
            }
            expectWord("set");
            expectWord("schema");
            final String schema = schemaObject();
            final Ast.JsonSchemaAction action = forNewWrites()
                    ? Ast.JsonSchemaAction.SET_PENDING
                    : Ast.JsonSchemaAction.SET;
            return new Ast.SetJsonSchema(table, column, action, schema, pos);
        }
        if (acceptWord("rename")) {
            expectWord("column");
            final String from = name();
            expectWord("to");
            return new Ast.RenameColumn(table, from, name(), pos);
        }
        if (acceptWord("detach")) {
            expectWord("partition");
            return partitionNames(table, pos, PartitionAction.DETACH);
        }
        if (acceptWord("attach")) {
            expectWord("partition");
            return partitionNames(table, pos, PartitionAction.ATTACH);
        }
        if (acceptWord("drop")) {
            if (acceptWord("detached")) {
                expectWord("partition");
                return partitionNames(table, pos, PartitionAction.DROP_DETACHED);
            }
            if (acceptWord("column")) {
                final boolean ifExists = acceptWord("if");
                if (ifExists) {
                    expectWord("exists");
                }
                return new Ast.DropColumn(table, name(), ifExists, pos);
            }
            if (!acceptWord("partition")) {
                throw unexpected("PARTITION or COLUMN");
            }
            if (acceptWord("where")) {
                return new Ast.DropPartition(table, List.of(), expression(), pos);
            }
            return partitionNames(table, pos, PartitionAction.DROP);
        }
        expectWord("add");
        acceptWord("column");
        final List<Ast.AddColumn> columns = new ArrayList<>();
        do {
            final boolean ifNotExists = acceptWord("if");
            if (ifNotExists) {
                expectWord("not");
                expectWord("exists");
            }
            columns.add(new Ast.AddColumn(columnSpec(), ifNotExists));
        } while (acceptSymbol(","));
        return new Ast.AlterTable(table, List.copyOf(columns), null, pos);
    }

    private Ast.Show show() {
        final int pos = expectWord("show").start();
        if (acceptWord("tables")) {
            return new Ast.Show("tables", null, pos);
        }
        if (acceptWord("columns")) {
            expectWord("from");
            return new Ast.Show("columns", name(), pos);
        }
        if (acceptWord("create")) {
            expectWord("table");
            return new Ast.Show("create table", name(), pos);
        }
        if (acceptWord("partitions")) {
            expectWord("from");
            return new Ast.Show("partitions", name(), pos);
        }
        if (acceptWord("wal")) {
            return new Ast.Show("wal", acceptWord("from") ? name() : null, pos);
        }
        throw unexpected("TABLES, COLUMNS, CREATE, PARTITIONS or WAL");
    }

    private Ast.DropTable dropTable() {
        final int pos = expectWord("drop").start();
        expectWord("table");
        final boolean ifExists = acceptWord("if");
        if (ifExists) {
            expectWord("exists");
        }
        return new Ast.DropTable(name(), ifExists, pos);
    }

    /** QuestDB spells it {@code BACKUP DATABASE}; the folder is a string, as written. */
    private Ast.Backup backup() {
        final int pos = expectWord("backup").start();
        acceptWord("database");
        expectWord("to");
        return new Ast.Backup(expect(Lexer.Kind.STRING, "folder").text(), pos);
    }

    private Ast.Truncate truncate() {
        final int pos = expectWord("truncate").start();
        expectWord("table");
        return new Ast.Truncate(name(), pos);
    }

    private Ast.Delete delete() {
        final int pos = expectWord("delete").start();
        expectWord("from");
        final String table = name();
        return new Ast.Delete(table, acceptWord("where") ? expression() : null, pos);
    }

    private Ast.Expr expression() {
        final int outer = deeper();
        Ast.Expr left = and();
        while (acceptWord("or")) {
            deeper();
            left = new Ast.Binary("or", left, and(), left.pos());
        }
        depth = outer;
        return left;
    }

    private Ast.Expr and() {
        final int outer = depth;
        Ast.Expr left = not();
        while (acceptWord("and")) {
            deeper();
            left = new Ast.Binary("and", left, not(), left.pos());
        }
        depth = outer;
        return left;
    }

    private Ast.Expr not() {
        if (isWord("not")) {
            final int outer = deeper();
            final int pos = next().start();
            final Ast.Expr negated = new Ast.Unary("not", not(), pos);
            depth = outer;
            return negated;
        }
        return predicate();
    }

    /** Comparisons, {@code IS [NOT] NULL}, {@code [NOT] IN}, {@code [NOT] BETWEEN}, {@code [NOT] LIKE/ILIKE}. */
    private Ast.Expr predicate() {
        final int outer = depth;
        Ast.Expr left = concat();
        while (true) {
            final int pos = left.pos();
            final Lexer.Token token = peek();
            if (token.kind() == Lexer.Kind.SYMBOL && COMPARISONS.contains(token.text())) {
                deeper();
                next();
                final String op = token.text().equals("<>") ? "!=" : token.text();
                left = new Ast.Binary(op, left, concat(), pos);
            } else if (acceptWord("is")) {
                deeper();
                final boolean not = acceptWord("not");
                if (!acceptGroupedNull()) {
                    expectWord("null");
                }
                left = new Ast.IsNull(left, not, pos);
            } else {
                final boolean not = isWord("not") && isNegatable(1);
                if (!not && !isNegatable(0)) {
                    depth = outer;
                    return left;
                }
                deeper();
                if (not) {
                    next();
                }
                left = negatable(left, not, pos);
            }
        }
    }

    private boolean isNegatable(final int ahead) {
        final Lexer.Token token = peekAt(ahead);
        return token.kind() == Lexer.Kind.WORD && NEGATABLE.contains(lower(token.text()));
    }

    private Ast.Expr negatable(final Ast.Expr operand, final boolean not, final int pos) {
        final String word = lower(next().text());
        if (word.equals("in")) {
            return in(operand, not, pos);
        }
        if (word.equals("between")) {
            final Ast.Expr low = concat();
            expectWord("and");
            return new Ast.Between(operand, low, concat(), not, pos);
        }
        return new Ast.Like(operand, concat(), not, word.equals("ilike"), pos);
    }

    private Ast.In in(final Ast.Expr operand, final boolean not, final int pos) {
        if (!acceptSymbol("(")) {
            return new Ast.In(operand, List.of(concat()), null, not, pos);
        }
        if (isWord("select") || isWord("with")) {
            final Ast.QueryBody query = query();
            expectSymbol(")");
            return new Ast.In(operand, List.of(), query, not, pos);
        }
        final List<Ast.Expr> values = expressions();
        expectSymbol(")");
        return new Ast.In(operand, values, null, not, pos);
    }

    private Ast.Expr concat() {
        final int outer = depth;
        Ast.Expr left = additive();
        // PostgreSQL's JSON operators -> and ->> bind as || does: left to right, between + - and the comparisons
        while (isSymbol("||") || isSymbol("->") || isSymbol("->>")) {
            deeper();
            final String op = next().text();
            left = new Ast.Binary(op, left, additive(), left.pos());
        }
        depth = outer;
        return left;
    }

    private Ast.Expr additive() {
        final int outer = depth;
        Ast.Expr left = multiplicative();
        while (isSymbol("+") || isSymbol("-")) {
            deeper();
            final String op = next().text();
            left = new Ast.Binary(op, left, multiplicative(), left.pos());
        }
        depth = outer;
        return left;
    }

    private Ast.Expr multiplicative() {
        final int outer = depth;
        Ast.Expr left = unary();
        while (isSymbol("*") || isSymbol("/") || isSymbol("%")) {
            deeper();
            final String op = next().text();
            left = new Ast.Binary(op, left, unary(), left.pos());
        }
        depth = outer;
        return left;
    }

    private Ast.Expr unary() {
        if (!isSymbol("-")) {
            return cast();
        }
        final int pos = next().start();
        if (peek().kind() == Lexer.Kind.NUMBER && !isSymbolAt(1, "::")) {
            return number(next(), true, pos);
        }
        final int outer = deeper();
        final Ast.Expr negated = new Ast.Unary("-", unary(), pos);
        depth = outer;
        return negated;
    }

    private Ast.Expr cast() {
        final int outer = depth;
        Ast.Expr expr = primary();
        while (acceptSymbol("::")) {
            deeper();
            expr = new Ast.Cast(expr, typeName(), expr.pos());
        }
        depth = outer;
        return expr;
    }

    private Ast.Expr primary() {
        final Lexer.Token token = peek();
        return switch (token.kind()) {
            case NUMBER -> number(next(), false, token.start());
            case STRING -> new Ast.Literal(next().text(), token.start());
            case QUOTED -> identifier();
            case WORD -> word(token);
            case SYMBOL -> parenthesisedOrStar(token);
            case JSON_LITERAL -> new Ast.Literal(new Ast.JsonLiteral(next().text()), token.start());
            case END -> throw unexpected("expression");
        };
    }

    private Ast.Expr parenthesisedOrStar(final Lexer.Token token) {
        if (acceptSymbol("*")) {
            return new Ast.Star(null, token.start());
        }
        if (!acceptSymbol("(")) {
            throw unexpected("expression");
        }
        if (isWord("select") || isWord("with")) {
            final Ast.QueryBody body = query();
            expectSymbol(")");
            return new Ast.ScalarQuery(body, token.start());
        }
        final Ast.Expr inner = expression();
        expectSymbol(")");
        return inner;
    }

    private Ast.Expr word(final Lexer.Token token) {
        final String word = lower(token.text());
        if (word.equals("null")) {
            next();
            return new Ast.Literal(null, token.start());
        }
        if (word.equals("true") || word.equals("false")) {
            next();
            return new Ast.Literal(word.equals("true"), token.start());
        }
        if (word.equals("case")) {
            return caseExpression();
        }
        if (isSymbolAt(1, "(")) {
            return switch (word) {
                case "cast" -> castCall();
                case "json_any", "json_all" -> jsonArrayCall(word);
                default -> call();
            };
        }
        if (RESERVED.contains(word)) {
            throw unexpected("expression");
        }
        return identifier();
    }

    private Ast.Expr identifier() {
        final int pos = peek().start();
        final List<String> parts = new ArrayList<>();
        parts.add(name());
        while (acceptSymbol(".")) {
            if (acceptSymbol("*")) {
                return new Ast.Star(String.join(".", parts), pos);
            }
            parts.add(anyName());
        }
        return new Ast.Ident(List.copyOf(parts), pos);
    }

    private Ast.Call call() {
        final Lexer.Token name = next();
        expectSymbol("(");
        final boolean star = acceptSymbol("*");
        final boolean distinct = !star && acceptWord("distinct");
        final List<Ast.Expr> args = star || isSymbol(")") ? List.of() : expressions();
        expectSymbol(")");
        final Ast.Over over = acceptWord("over") ? over() : null;
        return new Ast.Call(lower(name.text()), args, distinct, star, over, name.start());
    }

    private Ast.Call jsonArrayCall(final String function) {
        final Lexer.Token name = next();
        expectSymbol("(");
        final Ast.Expr array = expression();
        expectSymbol(",");
        final int start = peek().start();
        final String parameter = expect(Lexer.Kind.WORD, "JSON lambda parameter").text();
        expectSymbol("=>");
        final JsonPredicate test = jsonOr(parameter).named(sql.substring(start, peek().start()).stripTrailing());
        expectSymbol(")");
        return new Ast.Call(function, List.of(array, new Ast.Literal(test, start)), false, false, null, name.start());
    }

    private JsonPredicate jsonOr(final String parameter) {
        final JsonPredicate first = jsonAnd(parameter);
        if (!acceptSymbol("||")) {
            return first;
        }
        final List<JsonPredicate> operands = new ArrayList<>();
        operands.add(first);
        do {
            operands.add(jsonAnd(parameter));
        } while (acceptSymbol("||"));
        return JsonPredicate.connective(operands, false);
    }

    private JsonPredicate jsonAnd(final String parameter) {
        final JsonPredicate first = jsonTest(parameter);
        if (!acceptSymbol("&&")) {
            return first;
        }
        final List<JsonPredicate> operands = new ArrayList<>();
        operands.add(first);
        do {
            operands.add(jsonTest(parameter));
        } while (acceptSymbol("&&"));
        return JsonPredicate.connective(operands, true);
    }

    private JsonPredicate jsonTest(final String parameter) {
        boolean unary = false;
        boolean invert = false;
        while (acceptSymbol("!")) {
            unary = true;
            invert = !invert;
        }
        final JsonPredicate value;
        final boolean grouped = acceptSymbol("(");
        if (grouped) {
            final int outer = deeper();
            value = jsonOr(parameter);
            expectSymbol(")");
            depth = outer;
        } else {
            final List<JsonPredicate.Step> path = jsonOperand(parameter);
            if (!unary) {
                return jsonComparison(path, null, false);
            }
            value = JsonPredicate.truthy(path);
        }
        final JsonPredicate operand = invert ? JsonPredicate.not(value) : value;
        if (peek().kind() == Lexer.Kind.SYMBOL && switch (peek().text()) {
            case "=", "===", "!=", "!==", "<", "<=", ">", ">=" -> true;
            default -> false;
        }) {
            return jsonComparison(null, operand, !grouped);
        }
        return operand;
    }

    private List<JsonPredicate.Step> jsonOperand(final String parameter) {
        if (peek().kind() != Lexer.Kind.WORD || !peek().text().equals(parameter)) {
            throw unexpected("JSON lambda parameter " + parameter);
        }
        next();
        final List<JsonPredicate.Step> path = new ArrayList<>();
        while (isSymbol(".") || isSymbol("?.") || isSymbol("[")) {
            final boolean optional = acceptSymbol("?.");
            if (acceptSymbol("[")) {
                path.add(jsonIndex(optional));
                expectSymbol("]");
            } else {
                if (!optional) {
                    expectSymbol(".");
                }
                final String field = expect(Lexer.Kind.WORD, "JSON member name").text();
                path.add(new JsonPredicate.Step(JsonPath.member(field), optional, field));
            }
        }
        return path;
    }

    private JsonPredicate jsonComparison(
            final List<JsonPredicate.Step> path,
            final JsonPredicate booleanOperand,
            final boolean unaryPath
    ) {
        final Lexer.Token operator = expect(Lexer.Kind.SYMBOL, "JSON comparison operator");
        final JsonPredicate.Operator op = switch (operator.text()) {
            case "=", "===" -> JsonPredicate.Operator.EQ;
            case "!=", "!==" -> JsonPredicate.Operator.NE;
            case "<" -> JsonPredicate.Operator.LT;
            case "<=" -> JsonPredicate.Operator.LE;
            case ">" -> JsonPredicate.Operator.GT;
            case ">=" -> JsonPredicate.Operator.GE;
            default -> throw new CdbException("invalid JSON comparison operator [operator=" + operator.text() + ']',
                    operator.start());
        };
        final Object literal = jsonScalar();
        final boolean ordering = op != JsonPredicate.Operator.EQ && op != JsonPredicate.Operator.NE;
        if (unaryPath && (ordering || !(literal instanceof Boolean) && literal != JsonPredicate.SqlNull.VALUE)) {
            throw new CdbException("use !(...) to negate a comparison [position=" + operator.start() + ']',
                    operator.start());
        }
        if (ordering && !(literal instanceof JsonNumber) && literal != JsonPredicate.SqlNull.VALUE) {
            throw new CdbException("JSON ordering operator requires a numeric literal [operator=" + operator.text()
                    + ']', operator.start());
        }
        return booleanOperand == null ? JsonPredicate.comparison(path, op, literal)
                : booleanOperand.compareBoolean(op, literal);
    }

    private JsonPredicate.Step jsonIndex(final boolean optional) {
        if (peek().kind() == Lexer.Kind.STRING || peek().kind() == Lexer.Kind.QUOTED) {
            final String key = next().text();
            return new JsonPredicate.Step(JsonPath.member(key), optional, key);
        }
        final Lexer.Token index = expect(Lexer.Kind.NUMBER, "JSON array index or quoted member name");
        try {
            return new JsonPredicate.Step(JsonPath.element(Long.parseLong(index.text())), optional, index.text());
        } catch (final NumberFormatException failure) {
            throw new CdbException("invalid JSON array index [index=" + index.text() + ']', index.start(), failure);
        }
    }

    /** A parenthesised number groups the literal, and {@code (null)} marks a bound SQL NULL. */
    private Object jsonScalar() {
        if (acceptSymbol("(")) {
            final Object value = acceptWord("null") ? JsonPredicate.SqlNull.VALUE : jsonNumericScalar();
            expectSymbol(")");
            return value;
        }
        final Lexer.Token token = peek();
        if (isSymbol("-") || token.kind() == Lexer.Kind.NUMBER) {
            return jsonNumericScalar();
        }
        if (token.kind() == Lexer.Kind.STRING) {
            return next().text();
        }
        if (acceptWord("null")) {
            return null;
        }
        if (acceptWord("true")) {
            return true;
        }
        if (acceptWord("false")) {
            return false;
        }
        throw unexpected("JSON scalar literal");
    }

    private JsonNumber jsonNumericScalar() {
        final boolean negative = acceptSymbol("-");
        final Lexer.Token token = expect(Lexer.Kind.NUMBER, "JSON numeric literal");
        try {
            return JsonNumber.parse(negative ? "-" + token.text() : token.text());
        } catch (final NumberFormatException failure) {
            throw new CdbException("invalid JSON numeric literal [number=" + token.text() + ']', token.start(),
                    failure);
        }
    }

    private Ast.Over over() {
        expectSymbol("(");
        final List<Ast.Expr> partitionBy = acceptPair("partition", "by") ? expressions() : List.of();
        final List<Ast.OrderItem> orderBy = acceptPair("order", "by") ? orderItems() : List.of();
        expectSymbol(")");
        return new Ast.Over(partitionBy, orderBy);
    }

    private Ast.Cast castCall() {
        final int pos = next().start();
        expectSymbol("(");
        final Ast.Expr operand = expression();
        expectWord("as");
        final String type = typeName();
        expectSymbol(")");
        return new Ast.Cast(operand, type, pos);
    }

    private Ast.Case caseExpression() {
        final int pos = next().start();
        final Ast.Expr operand = isWord("when") ? null : expression();
        final List<Ast.When> whens = new ArrayList<>();
        while (acceptWord("when")) {
            final Ast.Expr condition = expression();
            expectWord("then");
            whens.add(new Ast.When(condition, expression()));
        }
        if (whens.isEmpty()) {
            throw unexpected("WHEN");
        }
        final Ast.Expr otherwise = acceptWord("else") ? expression() : null;
        expectWord("end");
        return new Ast.Case(operand, List.copyOf(whens), otherwise, pos);
    }

    private String typeName() {
        return typeName("type name");
    }

    private String typeName(final String expected) {
        final String type = upper(expect(Lexer.Kind.WORD, expected).text());
        if (type.equals("DOUBLE")) {
            acceptWord("precision");
        } else if ((type.equals("TIMESTAMP") || type.equals("TIME"))
                && (acceptWord("with") || acceptWord("without"))) {
            expectWord("time");
            expectWord("zone");
        }
        return type;
    }

    private Ast.Literal number(final Lexer.Token token, final boolean negative, final int pos) {
        final String text = negative ? "-" + token.text() : token.text();
        if (token.text().indexOf('.') >= 0 || token.text().indexOf('e') >= 0 || token.text().indexOf('E') >= 0) {
            return new Ast.Literal(Double.parseDouble(text), pos);
        }
        try {
            return new Ast.Literal(Long.parseLong(text), pos);
        } catch (final NumberFormatException failure) {
            throw new CdbException("number out of range [number=" + text + ", position=" + pos + "]", pos, failure);
        }
    }

    private long integer(final Lexer.Token token) {
        if (!(number(token, false, token.start()).value() instanceof final Long value)) {
            throw new CdbException("expected an integer [found=" + token.text() + ", position=" + token.start()
                    + "]", token.start());
        }
        return value;
    }

    private List<Ast.Expr> expressions() {
        final List<Ast.Expr> list = new ArrayList<>();
        do {
            list.add(expression());
        } while (acceptSymbol(","));
        return List.copyOf(list);
    }

    private List<String> names() {
        final List<String> list = new ArrayList<>();
        do {
            list.add(name());
        } while (acceptSymbol(","));
        return List.copyOf(list);
    }

    /** True when the next token can be a column, table or alias name: quoted, or a word that is not reserved. */
    private boolean isName() {
        final Lexer.Token token = peek();
        return token.kind() == Lexer.Kind.QUOTED
                || token.kind() == Lexer.Kind.WORD && !RESERVED.contains(lower(token.text()));
    }

    private String name() {
        if (!isName()) {
            throw unexpected("name");
        }
        return next().text();
    }

    /** A name after {@code AS} or a dot, where a reserved word is a name too. */
    private String anyName() {
        if (acceptGroupedNull()) {
            return "null";
        }
        final Lexer.Kind kind = peek().kind();
        if (kind != Lexer.Kind.WORD && kind != Lexer.Kind.QUOTED) {
            throw unexpected("name");
        }
        return next().text();
    }

    private Lexer.Token peek() {
        return tokens.get(index);
    }

    private Lexer.Token peekAt(final int ahead) {
        return tokens.get(Math.min(index + ahead, tokens.size() - 1));
    }

    private Lexer.Token next() {
        final Lexer.Token token = peek();
        if (token.kind() != Lexer.Kind.END) {
            index++;
        }
        return token;
    }

    private boolean isWord(final String word) {
        return isWordAt(0, word);
    }

    private boolean isWordAt(final int ahead, final String word) {
        final Lexer.Token token = peekAt(ahead);
        return token.kind() == Lexer.Kind.WORD && token.text().equalsIgnoreCase(word);
    }

    private boolean isSymbol(final String symbol) {
        return isSymbolAt(0, symbol);
    }

    private boolean isSymbolAt(final int ahead, final String symbol) {
        final Lexer.Token token = peekAt(ahead);
        return token.kind() == Lexer.Kind.SYMBOL && token.text().equals(symbol);
    }

    private boolean acceptWord(final String word) {
        if (!isWord(word)) {
            return false;
        }
        next();
        return true;
    }

    private boolean acceptSymbol(final String symbol) {
        if (!isSymbol(symbol)) {
            return false;
        }
        next();
        return true;
    }

    /** Accepts the pg bind spelling in a grammar position that previously received the bare NULL word. */
    private boolean acceptGroupedNull() {
        if (isSymbol("(") && isWordAt(1, "null") && isSymbolAt(2, ")")) {
            index += 3;
            return true;
        }
        return false;
    }

    /** Reads {@code first second} when {@code first} is next; {@code first} alone is an error. */
    private boolean acceptPair(final String first, final String second) {
        if (!acceptWord(first)) {
            return false;
        }
        expectWord(second);
        return true;
    }

    private Lexer.Token expectWord(final String word) {
        if (!isWord(word)) {
            throw unexpected(upper(word));
        }
        return next();
    }

    private void expectSymbol(final String symbol) {
        if (!acceptSymbol(symbol)) {
            throw unexpected("'" + symbol + "'");
        }
    }

    private Lexer.Token expect(final Lexer.Kind kind, final String what) {
        if (peek().kind() != kind) {
            throw unexpected(what);
        }
        return next();
    }

    /**
     * One more level of nesting or one more operator of a chain; the depth before it, which the caller restores once
     * its expression is built.
     *
     * @throws CdbException past {@link #MAX_DEPTH}
     */
    private int deeper() {
        final int outer = depth;
        if (++depth > MAX_DEPTH) {
            final int pos = peek().start();
            throw new CdbException("cannot parse an expression nested or chained past the depth limit [limit="
                    + MAX_DEPTH + ", position=" + pos + "]", pos);
        }
        return outer;
    }

    private CdbException unexpected(final String expected) {
        final Lexer.Token token = peek();
        if (token.kind() == Lexer.Kind.END) {
            return new CdbException("unexpected end of statement [expected=" + expected + ", position="
                    + token.start() + "]", token.start());
        }
        return new CdbException("unexpected token [expected=" + expected + ", found=" + printable(token.text())
                + ", position=" + token.start() + "]", token.start());
    }
}
