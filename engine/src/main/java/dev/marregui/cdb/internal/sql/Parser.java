package dev.marregui.cdb.internal.sql;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;
import java.util.stream.Collectors;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonNumber;
import dev.marregui.cdb.internal.json.JsonOperand;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.json.JsonPredicate;
import dev.marregui.cdb.internal.json.TextPattern;
import dev.marregui.cdb.internal.request.WireTexts;
import dev.marregui.cdb.internal.store.schema.PartitionAction;

/**
 * Parses one SQL statement into its {@link Ast}, by recursive descent over the tokens of {@link Lexer}.
 *
 * <p>Keywords match in any case; a double-quoted identifier is never a keyword. A word in {@code RESERVED} is not
 * taken as a column, table or alias unless it is double-quoted, and is taken as a function name only when a
 * parenthesis follows it. Operator precedence, loosest first: {@code OR}, {@code AND}, {@code NOT}, the comparisons
 * with {@code IN}, {@code BETWEEN}, {@code LIKE}, {@code ILIKE} and {@code IS}, {@code ||}, {@code + -},
 * {@code * / %}, unary {@code -}, {@code ::}. The parser also applies these rules:
 * <ul>
 *   <li>{@code NULLS}, {@code OFFSET}, {@code SYMMETRIC} and {@code UNKNOWN} are keywords only where what follows or
 *   precedes them makes them one, so a column, table or alias may have such a name: {@code NULLS} before
 *   {@code FIRST} or {@code LAST}, {@code OFFSET} before the start of a constant, {@code SYMMETRIC} before the start
 *   of an operand, {@code UNKNOWN} after {@code IS}.</li>
 *   <li>{@code BETWEEN SYMMETRIC} is a call of {@code between_symmetric}, under a {@code not} when negated.</li>
 *   <li>The right side of {@code IS DISTINCT FROM} takes a comparison, {@code IN}, {@code BETWEEN} or {@code LIKE}
 *   after it, which bind tighter in PostgreSQL.</li>
 *   <li>An {@code ORDER BY}, {@code LIMIT} or {@code OFFSET} after the last operand of {@code UNION}, {@code EXCEPT} or
 *   {@code INTERSECT} orders or limits the whole set operation; an operand that needs its own is parenthesised.
 *   {@code INTERSECT} binds tighter than {@code UNION} and {@code EXCEPT}.</li>
 *   <li>A statement or set operand that is a table name or a table function alone ({@code t LIMIT 5},
 *   {@code tables()}) is {@code SELECT * FROM} it.</li>
 *   <li>{@code x IN 'text'} without parentheses is the interval form: an {@link Ast.In} with that one value.</li>
 *   <li>A minus sign directly before a number is part of the literal ({@code -5} is {@code Literal(-5)}), unless a
 *   {@code ::} follows the number, which binds tighter.</li>
 *   <li>{@code ARRAY[…]}, an element {@code a[i]} and a slice {@code a[low:high]} or {@code a[low:]} are calls of
 *   {@link #ARRAY_LITERAL}, {@link #ARRAY_ELEMENT} and {@link #ARRAY_SLICE}. A subscript binds as {@code ::} does,
 *   from left to right.</li>
 *   <li>A single-quoted from item, {@code FROM 'trades'}, is a table name.</li>
 *   <li>A from item's designated-timestamp clause, {@code (SELECT …) timestamp(ts)}, is kept for ASOF inputs.</li>
 * </ul>
 * {@code SHOW} gives {@link Ast.Show#what()} {@code tables}, {@code columns}, {@code create table}, {@code partitions},
 * {@code storage} or {@code wal}. {@code EXPLAIN} takes any statement after it. A statement starts with {@code BACKUP}
 * only when {@code TO} or {@code DATABASE} follows it: {@code backup} alone is a table's name. In the same way
 * {@code MATERIALIZED} is a keyword only after {@code CREATE}, {@code ALTER}, {@code DROP} and {@code REFRESH}, and
 * {@code REFRESH} starts a statement only before {@code MATERIALIZED VIEW}: elsewhere they and {@code VIEW} are names.
 * {@code CREATE TABLE} gives column types and the partition unit upper case, {@code CREATE MATERIALIZED VIEW} its
 * partition unit too; {@code FILL} values are lower-case words or numbers as written.
 * A failure is a {@link CdbException} whose position is the offending token's offset, or the text's length when the
 * statement ends early.
 */
public final class Parser {

    /** The function of {@code a[i]}: the array and the index. Its space keeps a statement from calling it by name. */
    public static final String ARRAY_ELEMENT = "array element";

    /** The function of {@code ARRAY[…]}, whose arguments are the elements; as {@link #ARRAY_ELEMENT}. */
    public static final String ARRAY_LITERAL = "array literal";

    /** The function of {@code a[low:high]}: the array and one or two bounds; as {@link #ARRAY_ELEMENT}. */
    public static final String ARRAY_SLICE = "array slice";

    /**
     * The name the parser gives {@code json_object(… ABSENT ON NULL)}; its spaces keep a statement from calling it by
     * that name.
     */
    public static final String JSON_OBJECT_ABSENT = "json_object absent on null";

    /** What the wire that runs a statement knows about its texts. Unbound, a text constant is a text. */
    public static final ScopedValue<WireTexts> WIRE_TEXTS = ScopedValue.newInstance();

    /**
     * Wire parameters represented by SQL literals. The function gives the type of a parameter to bind as NULL,
     * keyed by its literal token's offset. A null result keeps the literal's ordinary meaning.
     */
    public static final ScopedValue<IntFunction<CdbType>> PARAMETER_NULL_TYPES = ScopedValue.newInstance();

    /** During Describe, the end of the substituted parameter at a token offset, or -1. */
    public static final ScopedValue<IntUnaryOperator> DESCRIBE_PARAMETER_END = ScopedValue.newInstance();

    // what follows the element's type in the name of an array type
    private static final String ARRAY = "[]";
    private static final Set<String> COMPARISONS = Set.of("=", "!=", "<>", "<", "<=", ">", ">=");
    private static final Set<String> JSON_COMPARISONS = Set.of("=", "===", "!=", "!==", "<>", "<", "<=", ">", ">=");
    private static final Set<String> JSON_TEST_SYMBOLS =
            Set.of("=", "===", "!=", "!==", "<>", "<", "<=", ">", ">=", "!", "&&", "||");
    private static final Set<String> JSON_TEST_WORDS =
            Set.of("and", "or", "not", "in", "like", "ilike", "json_any", "json_all");
    // the operators the tree names by a word that no statement calls
    private static final Set<String> UNNAMED = Set.of("distinct_from", "not_distinct_from", "between_symmetric");
    private static final Set<String> NEGATABLE = Set.of("in", "between", "like", "ilike");
    private static final Set<String> RESERVED = Set.of(
            "all", "and", "as", "between", "by", "case", "cross", "distinct", "else", "end", "except", "false",
            "from", "full", "group", "having", "ilike", "in", "inner", "intersect", "is", "join", "latest", "left",
            "like", "limit", "not", "null", "on", "or", "order", "outer", "over", "right", "sample", "select", "then",
            "true", "union", "when", "where", "with");
    private static final Set<String> SAMPLE_UNITS = Set.of("n", "U", "T", "s", "m", "h", "d", "M", "y");
    /**
     * The deepest an expression or query may nest, each operator of a chain a level above what the chain has so far:
     * the parser and the planner recurse over the tree, and past some depth a thread's stack runs out. Measured
     * 2026-11-19 on a 1 MiB stack, the JVM's default: nested subqueries, the heaviest shape, overflowed it in parse
     * and plan between 450 and 475 levels, every expression shape held 475; this is about half of that, left for the
     * executor's recursion.
     */
    static final int MAX_DEPTH = 256;

    private final String sql;
    private final List<Lexer.Token> tokens;
    private Map<Integer, CdbType> parameterNulls;
    private int index;
    private int depth;
    // the deepest level of the chain being read, its operators so far included; of the whole text outside of one
    private int deepest;
    // the levels of each WITH query in scope, by its name in lower case, as the planner looks it up
    private Map<String, Integer> withLevels = Map.of();

    private Parser(final String sql) {
        this.sql = sql;
        this.tokens = Lexer.tokenize(sql);
    }

    /**
     * Whether {@code sql} starts as a statement that creates a materialised view, or explains one that does. Its first
     * words tell: no error of the text after them is thrown here.
     */
    public static boolean createsView(final String sql) {
        return Lexer.createsView(sql);
    }

    /** True when {@code word}, in any case of letters, is a keyword that names no column or table unquoted. */
    static boolean isReserved(final String word) {
        return RESERVED.contains(lower(word));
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

    /** {@code name} as a statement writes it: as it is where that reads as a name, else in double quotes. */
    public static String nameText(final String name) {
        final boolean word = Lexer.isWord(name) && !RESERVED.contains(lower(name));
        return word ? name : '"' + name.replace("\"", "\"\"") + '"';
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
            return isWordAt(1, "materialized") ? createView() : createTable();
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
            return isWordAt(1, "materialized") ? alterView() : alterTable();
        }
        if (isWord("drop")) {
            return isWordAt(1, "materialized") ? dropView() : dropTable();
        }
        if (isWord("refresh") && isWordAt(1, "materialized") && isWordAt(2, "view")) {
            return refreshView();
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
            final int outer = deeper();
            final Ast.Statement explained = statement();
            depth = outer;
            return new Ast.Explain(explained, pos);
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
        if (withLevels.isEmpty()) {
            withLevels = new HashMap<>();
        }
        final List<Ast.Cte> ctes = new ArrayList<>();
        // what each name of the list stood for before it, null for a table
        final List<Integer> shadowed = new ArrayList<>();
        do {
            final String name = name();
            expectWord("as");
            expectSymbol("(");
            final int before = startChain();
            final Ast.QueryBody body = query();
            final int levels = deepest - depth;
            endChain(depth, before);
            expectSymbol(")");
            ctes.add(new Ast.Cte(name, body));
            shadowed.add(withLevels.put(lower(name), levels));
        } while (acceptSymbol(","));
        final Ast.QueryBody body = ordered();
        for (int i = ctes.size() - 1; i >= 0; i--) {
            final String name = lower(ctes.get(i).name());
            if (shadowed.get(i) == null) {
                withLevels.remove(name);
            } else {
                withLevels.put(name, shadowed.get(i));
            }
        }
        return new Ast.With(List.copyOf(ctes), body);
    }

    /** A set expression and the {@code ORDER BY}, {@code LIMIT} and {@code OFFSET} after it, which apply to it all. */
    private Ast.QueryBody ordered() {
        final int pos = peek().start();
        final Ast.QueryBody body = union();
        final List<Ast.OrderItem> orderBy = acceptPair("order", "by") ? orderItems() : List.of();
        final Ast.Limit limit = isWord("limit") || isWord("offset") ? limit() : null;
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
        final int before = startChain();
        Ast.QueryBody left = intersect();
        while (isWord("union") || isWord("except")) {
            addOperator(outer);
            final String op = lower(next().text());
            final String kind = op.equals("union") && acceptWord("all") ? "union all" : op;
            left = new Ast.SetOp(kind, left, intersect(), List.of(), null, pos);
        }
        endChain(outer, before);
        return left;
    }

    private Ast.QueryBody intersect() {
        final int pos = peek().start();
        final int outer = depth;
        final int before = startChain();
        Ast.QueryBody left = operand();
        while (acceptWord("intersect")) {
            addOperator(outer);
            left = new Ast.SetOp("intersect", left, operand(), List.of(), null, pos);
        }
        endChain(outer, before);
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
        final boolean distinct = !acceptWord("all") && acceptWord("distinct");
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
        final int outer = depth;
        final int before = startChain();
        Ast.AsOfInput left = fromItem(false);
        String kind = joinKind();
        while (kind != null) {
            addOperator(outer);
            final boolean asof = "asof".equals(kind);
            final Ast.AsOfInput right = fromItem(asof);
            final Ast.From joined = asof ? asOfJoin(left, right, pos) : new Ast.Join(left.from(), right.from(), kind,
                    kind.equals("cross") ? null : joinCondition(), pos);
            left = new Ast.AsOfInput(joined, null);
            kind = joinKind();
        }
        endChain(outer, before);
        return left.from();
    }

    private String joinKind() {
        if (acceptPair("asof", "join")) {
            return "asof";
        }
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

    private Ast.AsOfInput fromItem(final boolean asOfRight) {
        final Lexer.Token first = peek();
        if (acceptSymbol("(")) {
            final Ast.QueryBody body = query();
            expectSymbol(")");
            final FromSuffix suffix = fromSuffix(asOfRight);
            return new Ast.AsOfInput(new Ast.Subquery(body, suffix.alias(), first.start()), suffix.timestamp());
        }
        if (first.kind() == Lexer.Kind.STRING) {
            final String name = next().text();
            readTable(name);
            final FromSuffix suffix = fromSuffix(asOfRight);
            return new Ast.AsOfInput(new Ast.TableName(name, suffix.alias(), first.start()), suffix.timestamp());
        }
        final String name = name();
        if (acceptSymbol(".")) {
            // a schema-qualified name is a catalogue source, lower case as a table function's name is; the planner
            // knows the one it reads, information_schema.columns. A quoted or string name with a dot stays a table's
            final String qualified = lower(name) + '.' + lower(name());
            final FromSuffix suffix = fromSuffix(asOfRight);
            return new Ast.AsOfInput(new Ast.TableFunction(qualified, List.of(), List.of(), suffix.alias(),
                    first.start()), suffix.timestamp());
        }
        if (first.kind() == Lexer.Kind.WORD && acceptSymbol("(")) {
            final List<Ast.Expr> args = isSymbol(")") ? List.of() : expressions();
            final List<Ast.EachColumn> columns = "json_each".equals(lower(name)) && !args.isEmpty()
                    && acceptWord("columns") ? eachColumns() : List.of();
            expectSymbol(")");
            final FromSuffix suffix = fromSuffix(asOfRight);
            return new Ast.AsOfInput(new Ast.TableFunction(lower(name), args, columns, suffix.alias(), first.start()),
                    suffix.timestamp());
        }
        readTable(name);
        final FromSuffix suffix = fromSuffix(asOfRight);
        return new Ast.AsOfInput(new Ast.TableName(name, suffix.alias(), first.start()), suffix.timestamp());
    }

    private Ast.AsOfJoin asOfJoin(final Ast.AsOfInput left, final Ast.AsOfInput right, final int pos) {
        List<String> names = List.of();
        Ast.Expr on = null;
        if (acceptWord("on")) {
            if (isSymbol("(") && isSymbolAt(2, ",")) {
                next();
                names = names();
                expectSymbol(")");
            } else {
                final Ast.Expr condition = expression();
                if (condition instanceof Ast.Ident(final List<String> parts, _) && parts.size() == 1) {
                    names = parts;
                } else {
                    on = condition;
                }
            }
        }
        return new Ast.AsOfJoin(left, right, names, on, acceptWord("tolerance") ? toleranceMicros() : -1L, pos);
    }

    private long toleranceMicros() {
        return fixedMicros("tolerance", "ASOF tolerance");
    }

    /**
     * A count and a unit of fixed length, {@code 5s}, in microseconds: {@code what} names the two in a refusal of
     * either, {@code setting} the whole in a refusal of its value.
     */
    private long fixedMicros(final String what, final String setting) {
        final Lexer.Token count = expect(Lexer.Kind.NUMBER, what + " count");
        final long value = integer(count);
        final Lexer.Token unit = peek();
        final long scale = switch (unit.text()) {
            case "n", "U" -> 1L;
            case "T" -> 1_000L;
            case "s" -> 1_000_000L;
            case "m" -> 60_000_000L;
            case "h" -> 3_600_000_000L;
            case "d" -> 86_400_000_000L;
            case "w" -> 604_800_000_000L;
            default -> 0L;
        };
        if (unit.kind() != Lexer.Kind.WORD || scale == 0) {
            throw unexpected("fixed " + what + " unit");
        }
        next();
        if (value <= 0 || value > Long.MAX_VALUE / scale) {
            throw new CdbException("invalid " + setting + " [count=" + value + ", unit=" + unit.text() + ']',
                    count.start());
        }
        // Timestamps are compared in microseconds, so any sub-microsecond remainder cannot change an answer.
        return "n".equals(unit.text()) ? value / 1_000L : value * scale;
    }

    /** {@code (name TYPE, …)} after {@code COLUMNS}, one column at least. */
    private List<Ast.EachColumn> eachColumns() {
        expectSymbol("(");
        final List<Ast.EachColumn> columns = new ArrayList<>();
        do {
            final int pos = peek().start();
            final String name = name();
            columns.add(new Ast.EachColumn(name, typeName("column type"), pos));
        } while (acceptSymbol(","));
        expectSymbol(")");
        return List.copyOf(columns);
    }

    /** A from item's alias, with the designated-timestamp clause before or after it. */
    private FromSuffix fromSuffix(final boolean asOfRight) {
        final String before = designatedTimestamp();
        refuseAsOfNow();
        final String alias = isWord("asof") && isWordAt(1, "join") || asOfRight && isWord("tolerance")
                && (peekAt(1).kind() == Lexer.Kind.NUMBER || isSymbolAt(1, "-")) ? null : alias();
        final String after = designatedTimestamp();
        refuseAsOfNow();
        return new FromSuffix(alias, after == null ? before : after);
    }

    /** {@code AS of} alone gives a from item the alias {@code of}. */
    private void refuseAsOfNow() {
        if (isWord("as") && isWordAt(1, "of") && isWordAt(2, "now")) {
            throw notSupportedYet("AS OF NOW");
        }
    }

    private String designatedTimestamp() {
        if (isWord("timestamp") && isSymbolAt(1, "(")) {
            next();
            return parenthesisedName();
        }
        return null;
    }

    private record FromSuffix(String alias, String timestamp) {
    }

    private String alias() {
        if (acceptWord("as")) {
            return anyName();
        }
        return isName() && !isOffset() ? next().text() : null;
    }

    /** True at an {@code OFFSET} that the start of a constant follows, where an alias may stand too. */
    private boolean isOffset() {
        if (!isWord("offset")) {
            return false;
        }
        final Lexer.Token after = peekAt(1);
        return switch (after.kind()) {
            case NUMBER, STRING, PARAMETER -> true;
            case SYMBOL -> after.text().equals("(") || after.text().equals("-");
            // a call, but not the clause after a name or an alias, nor the designated timestamp of such a from item
            case WORD -> isWordAt(1, "null")
                    || isSymbolAt(2, "(") && !isReserved(after.text()) && !isWordAt(1, "timestamp");
            case QUOTED, JSON_LITERAL, END -> false;
        };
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
        final boolean alignToCalendar = acceptWord("align");
        if (alignToCalendar) {
            toCalendar();
        }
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

    /** Reads {@code TO CALENDAR}; {@code TO FIRST OBSERVATION}, which cdb does not run, is refused. */
    private void toCalendar() {
        expectWord("to");
        if (acceptWord("calendar")) {
            return;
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
            boolean nullsFirst = descending;
            if (isWord("nulls") && (isWordAt(1, "first") || isWordAt(1, "last"))) {
                next();
                nullsFirst = lower(next().text()).equals("first");
            }
            items.add(new Ast.OrderItem(expr, descending, nullsFirst));
        } while (acceptSymbol(","));
        return List.copyOf(items);
    }

    /** {@code LIMIT} and {@code OFFSET}, either of them or both in either order. */
    private Ast.Limit limit() {
        Ast.Expr offset = acceptWord("offset") ? expression() : null;
        Ast.Expr lo = null;
        Ast.Expr hi = null;
        final int pos = peek().start();
        if (acceptWord("limit") && !acceptWord("all")) {
            lo = expression();
            hi = acceptSymbol(",") ? expression() : null;
        }
        if (offset == null && acceptWord("offset")) {
            offset = expression();
        }
        if (hi != null && offset != null) {
            throw new CdbException("cannot use OFFSET with a LIMIT of two bounds, which skips rows itself [position="
                    + pos + ']', pos);
        }
        return new Ast.Limit(lo, hi, offset);
    }

    private Ast.CreateTable createTable() {
        final int pos = expectWord("create").start();
        expectWord("table");
        final boolean ifNotExists = acceptIfNotExists();
        final String name = createdName();
        expectSymbol("(");
        final List<Ast.ColumnSpec> columns = new ArrayList<>();
        String timestamp = null;
        String partitionBy = null;
        do {
            final Ast.ColumnSpec column = columnSpec();
            columns.add(column);
            if (acceptWord("designated")) {
                if (timestamp != null || !(column.type().equals("TIMESTAMP") || column.type().equals("TIMESTAMP_NS"))) {
                    throw unexpected("one designated TIMESTAMP or TIMESTAMP_NS");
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
                throw unexpected("one designated TIMESTAMP or TIMESTAMP_NS");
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
        final boolean compression = acceptWord("compression") && onOrOff();
        if (acceptWord("bypass")) {
            expectWord("wal");
        } else {
            acceptWord("wal");
        }
        final List<String> dedupKeys = acceptWord("dedup") ? dedupKeys() : List.of();
        return new Ast.CreateTable(name, ifNotExists, List.copyOf(columns), timestamp, partitionBy, ttl, compression,
                dedupKeys, pos);
    }

    private boolean acceptIfNotExists() {
        if (!acceptWord("if")) {
            return false;
        }
        expectWord("not");
        expectWord("exists");
        return true;
    }

    /** The name of what is created, also in single quotes, as {@code SHOW CREATE TABLE} writes it. */
    private String createdName() {
        return peek().kind() == Lexer.Kind.STRING ? next().text() : name();
    }

    private Ast.CreateView createView() {
        final int pos = expectWord("create").start();
        expectWord("materialized");
        expectWord("view");
        final boolean ifNotExists = acceptIfNotExists();
        final String name = createdName();
        refuseParameters(name);
        final Ast.Refresh refresh = isWord("refresh") ? refresh() : null;
        final boolean fullRefresh = acceptPair("full", "refresh");
        final String partitionBy = acceptPair("partition", "by")
                ? upper(expect(Lexer.Kind.WORD, "partition unit").text())
                : null;
        if (isWord("schema")) {
            throw notSupportedYet("SCHEMA of a materialized view");
        }
        expectWord("as");
        final int first = index;
        final Ast.QueryBody query = query();
        final String text = sql.substring(tokens.get(first).start(), tokens.get(index - 1).end());
        return new Ast.CreateView(name, ifNotExists, refresh, fullRefresh, partitionBy, query, text, pos);
    }

    /**
     * A view keeps its query's text and runs it again later, when the values of a wire's parameters are gone, or when
     * no wire gave any.
     */
    private void refuseParameters(final String view) {
        for (final Lexer.Token token : tokens.subList(index, tokens.size())) {
            final int pos = token.start();
            if (token.kind() == Lexer.Kind.PARAMETER
                    || DESCRIBE_PARAMETER_END.isBound() && DESCRIBE_PARAMETER_END.get().applyAsInt(pos) >= 0
                    || WIRE_TEXTS.isBound() && WIRE_TEXTS.get().parameter(pos)) {
                throw new CdbException("cannot create a materialized view with a parameter: write its value [view="
                        + view + ", position=" + pos + ']', pos);
            }
        }
    }

    /** {@code REFRESH ON READ}, {@code ON COMMIT}, {@code ON CLOSE [DELAY <interval>]} or {@code EVERY <interval>}. */
    private Ast.Refresh refresh() {
        final int pos = expectWord("refresh").start();
        if (acceptWord("every")) {
            return new Ast.Refresh("every", refreshMicros(), pos);
        }
        if (!acceptWord("on")) {
            throw unexpected("ON or EVERY");
        }
        if (acceptWord("read")) {
            return new Ast.Refresh("on read", 0L, pos);
        }
        if (acceptWord("commit")) {
            return new Ast.Refresh("on commit", 0L, pos);
        }
        if (acceptWord("close")) {
            return new Ast.Refresh("on close", acceptWord("delay") ? refreshMicros() : 0L, pos);
        }
        throw unexpected("READ, COMMIT or CLOSE");
    }

    private long refreshMicros() {
        final int pos = peek().start();
        final long micros = fixedMicros("interval", "refresh interval");
        if (micros == 0L) {
            throw new CdbException("cannot refresh at an interval under a microsecond [interval="
                    + sql.substring(pos, tokens.get(index - 1).end()) + ", position=" + pos + ']', pos);
        }
        return micros;
    }

    /** A column's name, type and options, then an optional {@code GENERATED ALWAYS AS (expression) STORED}. */
    private Ast.ColumnSpec columnSpec() {
        final Ast.ColumnSpec column = plainColumnSpec();
        if (!acceptWord("generated")) {
            return column;
        }
        if (column.schema() != null) {
            throw new CdbException("cannot give a generated column a JSON schema [column=" + column.name() + ']',
                    peek().start());
        }
        expectWord("always");
        expectWord("as");
        expectSymbol("(");
        final Ast.Expr expression = expression();
        expectSymbol(")");
        expectWord("stored");
        return column.withGenerated(expression);
    }

    /**
     * A column's name and type and, after a SYMBOL only, QuestDB's options in its order:
     * {@code [CAPACITY n] [CACHE | NOCACHE] [INDEX [CAPACITY n]]}. Their values are checked when the table is planned.
     */
    private Ast.ColumnSpec plainColumnSpec() {
        final String name = name();
        final String type = typeName("column type");
        if (type.equals("JSON") && acceptWord("schema")) {
            final String schema = schemaObject();
            return new Ast.ColumnSpec(name, type, -1, false, false, -1, schema, forNewWrites(), null);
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
        if (peek().kind() != Lexer.Kind.JSON_LITERAL || peek().text().charAt(0) != '{') {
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

    private boolean onOrOff() {
        if (acceptWord("on")) {
            return true;
        }
        if (!acceptWord("off")) {
            throw unexpected("ON or OFF");
        }
        return false;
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
        final Ast.Expr replaced = acceptWord("replace") ? replaced() : null;
        if (!acceptWord("values")) {
            return new Ast.Insert(table, columns, replaced, List.of(), query(), pos);
        }
        final List<List<Ast.Expr>> rows = new ArrayList<>();
        do {
            expectSymbol("(");
            rows.add(expressions());
            expectSymbol(")");
        } while (acceptSymbol(","));
        return new Ast.Insert(table, columns, replaced, List.copyOf(rows), null, pos);
    }

    private Ast.Expr replaced() {
        expectWord("where");
        return expression();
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
            if (acceptWord("compression")) {
                return new Ast.SetCompression(table, onOrOff(), pos);
            }
            if (!acceptWord("ttl")) {
                throw unexpected("TTL or COMPRESSION");
            }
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
        if (acceptWord("compress")) {
            expectWord("partition");
            return partitionNames(table, pos, PartitionAction.COMPRESS);
        }
        if (acceptWord("decompress")) {
            expectWord("partition");
            return partitionNames(table, pos, PartitionAction.DECOMPRESS);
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
            final boolean ifNotExists = acceptIfNotExists();
            columns.add(new Ast.AddColumn(columnSpec(), ifNotExists));
        } while (acceptSymbol(","));
        return new Ast.AlterTable(table, List.copyOf(columns), null, pos);
    }

    private Ast.AlterView alterView() {
        final int pos = expectWord("alter").start();
        expectWord("materialized");
        expectWord("view");
        final String name = name();
        expectWord("set");
        return new Ast.AlterView(name, refresh(), pos);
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
        if (acceptWord("storage")) {
            return new Ast.Show("storage", null, pos);
        }
        throw unexpected("TABLES, COLUMNS, CREATE, PARTITIONS, WAL or STORAGE");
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

    private Ast.DropView dropView() {
        final int pos = expectWord("drop").start();
        expectWord("materialized");
        expectWord("view");
        final boolean ifExists = acceptPair("if", "exists");
        return new Ast.DropView(name(), ifExists, pos);
    }

    private Ast.RefreshView refreshView() {
        final int pos = expectWord("refresh").start();
        expectWord("materialized");
        expectWord("view");
        final String name = name();
        if (acceptWord("range")) {
            final Ast.Expr from = expression();
            expectWord("to");
            return new Ast.RefreshView(name, from, expression(), false, pos);
        }
        return new Ast.RefreshView(name, null, null, acceptWord("full"), pos);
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
        final int level = depth;
        final int before = startChain();
        Ast.Expr left = and();
        while (acceptWord("or")) {
            addOperator(level);
            left = new Ast.Binary("or", left, and(), left.pos());
        }
        endChain(outer, before);
        return left;
    }

    private Ast.Expr and() {
        final int outer = depth;
        final int before = startChain();
        Ast.Expr left = not();
        while (acceptWord("and")) {
            addOperator(outer);
            left = new Ast.Binary("and", left, not(), left.pos());
        }
        endChain(outer, before);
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
        return predicate(true);
    }

    /**
     * Comparisons, {@code [NOT] IN}, {@code [NOT] BETWEEN}, {@code [NOT] LIKE/ILIKE} and, with {@code is}, the tests
     * of {@link #is}.
     */
    private Ast.Expr predicate(final boolean is) {
        final int outer = depth;
        final int before = startChain();
        Ast.Expr left = concat();
        while (true) {
            final int pos = left.pos();
            final Lexer.Token token = peek();
            if (token.kind() == Lexer.Kind.SYMBOL && COMPARISONS.contains(token.text())) {
                addOperator(outer);
                next();
                final String op = token.text().equals("<>") ? "!=" : token.text();
                left = new Ast.Binary(op, left, concat(), pos);
            } else if (is && acceptWord("is")) {
                addOperator(outer);
                left = is(left, pos);
            } else {
                final boolean not = isWord("not") && isNegatable(1);
                if (!not && !isNegatable(0)) {
                    endChain(outer, before);
                    return left;
                }
                addOperator(outer);
                if (not) {
                    next();
                }
                left = negatable(left, not, pos);
            }
        }
    }

    /** What follows {@code IS}: {@code [NOT]} and {@code NULL}, {@code TRUE}, {@code FALSE}, … or {@code DISTINCT}. */
    private Ast.Expr is(final Ast.Expr left, final int pos) {
        final boolean not = acceptWord("not");
        if (acceptWord("distinct")) {
            expectWord("from");
            return new Ast.Binary(not ? "not_distinct_from" : "distinct_from", left, predicate(false), pos);
        }
        final int start = peek().start();
        final Ast.Expr truth;
        if (isWord("true") || isWord("false")) {
            truth = new Ast.Literal(lower(next().text()).equals("true"), start);
        } else if (acceptWord("unknown")) {
            truth = new Ast.Cast(new Ast.Literal(null, start), "BOOLEAN", start);
        } else {
            if (!acceptDescribeParameter() && !acceptGroupedNull()) {
                expectWord("null");
            }
            omitNullType(left);
            return new Ast.IsNull(left, not, pos);
        }
        return new Ast.Binary(not ? "distinct_from" : "not_distinct_from", left, truth, pos);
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
            final boolean symmetric = isSymmetric() && acceptWord("symmetric");
            final Ast.Expr low = concat();
            expectWord("and");
            final Ast.Expr high = concat();
            if (!symmetric) {
                return new Ast.Between(operand, low, high, not, pos);
            }
            final Ast.Expr within = call("between_symmetric", List.of(operand, low, high), pos);
            if (!not) {
                return within;
            }
            // the `not` is a node of its own above the call
            refusePastLimit(++deepest);
            return new Ast.Unary("not", within, pos);
        }
        return new Ast.Like(operand, concat(), not, word.equals("ilike"), pos);
    }

    /** True unless {@code AND} or an operator follows the next word, which is then an operand of that name. */
    private boolean isSymmetric() {
        return !isWordAt(1, "and")
                && (peekAt(1).kind() != Lexer.Kind.SYMBOL || isSymbolAt(1, "(") || isSymbolAt(1, "-"));
    }

    private Ast.In in(final Ast.Expr operand, final boolean not, final int pos) {
        if (!acceptSymbol("(")) {
            return new Ast.In(operand, List.of(concat()), not, pos);
        }
        if (isWord("select") || isWord("with")) {
            final int from = index;
            final Ast.QueryBody query = query();
            final String text = text(from);
            expectSymbol(")");
            return new Ast.In(operand, List.of(), query, text, not, pos);
        }
        final List<Ast.Expr> values = expressions();
        expectSymbol(")");
        return new Ast.In(operand, values, not, pos);
    }

    private Ast.Expr concat() {
        final int outer = depth;
        final int before = startChain();
        Ast.Expr left = additive();
        // PostgreSQL's JSON operators -> and ->> bind as || does: left to right, between + - and the comparisons
        while (isSymbol("||") || isSymbol("->") || isSymbol("->>")) {
            addOperator(outer);
            final String op = next().text();
            left = new Ast.Binary(op, left, additive(), left.pos());
        }
        endChain(outer, before);
        return left;
    }

    private Ast.Expr additive() {
        final int outer = depth;
        final int before = startChain();
        Ast.Expr left = multiplicative();
        while (isSymbol("+") || isSymbol("-")) {
            addOperator(outer);
            final String op = next().text();
            left = new Ast.Binary(op, left, multiplicative(), left.pos());
        }
        endChain(outer, before);
        return left;
    }

    private Ast.Expr multiplicative() {
        final int outer = depth;
        final int before = startChain();
        Ast.Expr left = unary();
        while (isSymbol("*") || isSymbol("/") || isSymbol("%")) {
            addOperator(outer);
            final String op = next().text();
            left = new Ast.Binary(op, left, unary(), left.pos());
        }
        endChain(outer, before);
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
        final int before = startChain();
        Ast.Expr expr = primary();
        while (isSymbol("::") || isSymbol("[")) {
            addOperator(outer);
            expr = acceptSymbol("::") ? cast(expr, typeName(), expr.pos()) : subscript(expr);
        }
        endChain(outer, before);
        return expr;
    }

    private Ast.Expr subscript(final Ast.Expr array) {
        expectSymbol("[");
        final Ast.Expr first = expression();
        if (acceptSymbol("]")) {
            return call(ARRAY_ELEMENT, List.of(array, first), array.pos());
        }
        expectSymbol(":");
        final List<Ast.Expr> args = isSymbol("]") ? List.of(array, first) : List.of(array, first, expression());
        expectSymbol("]");
        return call(ARRAY_SLICE, args, array.pos());
    }

    private Ast.Expr arrayLiteral() {
        final int pos = next().start();
        expectSymbol("[");
        final List<Ast.Expr> elements = isSymbol("]") ? List.of() : expressions();
        expectSymbol("]");
        return call(ARRAY_LITERAL, elements, pos);
    }

    private static Ast.Call call(final String function, final List<Ast.Expr> args, final int pos) {
        return new Ast.Call(function, args, false, false, null, pos);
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
            case END, PARAMETER -> throw unexpected("expression");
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
            final int from = index;
            final Ast.QueryBody body = query();
            final String text = text(from);
            expectSymbol(")");
            return new Ast.ScalarQuery(body, text, token.start());
        }
        final Ast.Expr inner = expression();
        expectSymbol(")");
        return inner;
    }

    private Ast.Expr word(final Lexer.Token token) {
        final String word = lower(token.text());
        if (word.equals("null")) {
            next();
            final int start = token.start();
            final CdbType type = PARAMETER_NULL_TYPES.isBound() ? PARAMETER_NULL_TYPES.get().apply(start) : null;
            if (type != null) {
                if (parameterNulls == null) {
                    parameterNulls = new HashMap<>();
                }
                parameterNulls.put(start, type);
            }
            return new Ast.Literal(null, start);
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
                case "json_any", "json_all", "json_filter" -> jsonArrayCall(word);
                default -> call();
            };
        }
        if (word.equals("array") && isSymbolAt(1, "[")) {
            return arrayLiteral();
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
        if (UNNAMED.contains(lower(name.text()))) {
            throw new CdbException("cannot call unknown function [function=" + name.text() + ", position="
                    + name.start() + ']', name.start());
        }
        expectSymbol("(");
        final boolean star = acceptSymbol("*");
        final boolean distinct = !star && acceptWord("distinct");
        final List<Ast.Expr> args = star || isSymbol(")") || isAbsentClause(name) ? List.of() : expressions();
        String function = lower(name.text());
        if (isAbsentClause(name)) {
            next();
            next();
            expectWord("null");
            function = JSON_OBJECT_ABSENT;
        }
        expectSymbol(")");
        final Ast.Over over = acceptWord("over") ? over() : null;
        return new Ast.Call(function, args, distinct, star, over, name.start());
    }

    /** True at the {@code ABSENT ON NULL} of a call of {@code function}, which only {@code json_object} takes. */
    private boolean isAbsentClause(final Lexer.Token function) {
        return function.text().equalsIgnoreCase("json_object") && isWord("absent") && isWordAt(1, "on");
    }

    private Ast.Call jsonArrayCall(final String function) {
        final Lexer.Token name = next();
        expectSymbol("(");
        final Ast.Expr array = expression();
        expectSymbol(",");
        final int start = peek().start();
        final Lambda lambda = new Lambda();
        final JsonPredicate test = jsonLambda(lambda).named(sql.substring(start, peek().start()).stripTrailing());
        expectSymbol(")");
        final List<Ast.Expr> args = new ArrayList<>(2 + lambda.columns.size());
        args.add(array);
        args.add(new Ast.Literal(test, start));
        args.addAll(lambda.columns);
        return new Ast.Call(function, List.copyOf(args), false, false, null, name.start());
    }

    private JsonPredicate jsonLambda(final Lambda lambda) {
        lambda.parameters.add(expect(Lexer.Kind.WORD, "JSON lambda parameter").text());
        expectSymbol("=>");
        final JsonPredicate body = jsonOr(lambda);
        lambda.parameters.removeLast();
        return body;
    }

    private JsonPredicate jsonOr(final Lambda lambda) {
        final JsonPredicate first = jsonAnd(lambda);
        if (!isSymbol("||") && !isWord("or")) {
            return first;
        }
        final List<JsonPredicate> operands = new ArrayList<>();
        operands.add(first);
        while (acceptSymbol("||") || acceptWord("or")) {
            operands.add(jsonAnd(lambda));
        }
        return JsonPredicate.connective(operands, false);
    }

    private JsonPredicate jsonAnd(final Lambda lambda) {
        final JsonPredicate first = jsonNot(lambda);
        if (!isSymbol("&&") && !isWord("and")) {
            return first;
        }
        final List<JsonPredicate> operands = new ArrayList<>();
        operands.add(first);
        while (acceptSymbol("&&") || acceptWord("and")) {
            operands.add(jsonNot(lambda));
        }
        return JsonPredicate.connective(operands, true);
    }

    /** {@code not} negates the comparison after it, as in SQL; {@code !} binds to the operand, as in JavaScript. */
    private JsonPredicate jsonNot(final Lambda lambda) {
        boolean invert = false;
        while (acceptWord("not")) {
            invert = !invert;
        }
        final JsonPredicate test = jsonTest(lambda);
        return invert ? JsonPredicate.not(test) : test;
    }

    private JsonPredicate jsonTest(final Lambda lambda) {
        boolean unary = false;
        boolean invert = false;
        while (acceptSymbol("!")) {
            unary = true;
            invert = !invert;
        }
        final JsonPredicate value;
        boolean unaryOperand = false;
        if (isJsonTestGroup()) {
            next();
            final int outer = deeper();
            value = jsonOr(lambda);
            expectSymbol(")");
            depth = outer;
        } else if (isSymbolAt(1, "(") && (isWord("json_any") || isWord("json_all"))) {
            value = jsonQuantifier(lambda);
        } else if (unary) {
            value = jsonTruthy(jsonAtom(lambda));
            unaryOperand = true;
        } else {
            return jsonRelation(lambda);
        }
        final JsonPredicate operand = invert ? JsonPredicate.not(value) : value;
        return isJsonComparison() ? jsonBooleanComparison(operand, unaryOperand) : operand;
    }

    /** True at a parenthesis around a test, which holds an operator of its own, not around a value. */
    private boolean isJsonTestGroup() {
        if (!isSymbol("(")) {
            return false;
        }
        int open = 1;
        for (int i = 1; open > 0; i++) {
            final Lexer.Token token = peekAt(i);
            switch (token.kind()) {
                case END -> {
                    return false;
                }
                case SYMBOL -> {
                    if (JSON_TEST_SYMBOLS.contains(token.text())) {
                        return true;
                    }
                    open += token.text().equals("(") ? 1 : token.text().equals(")") ? -1 : 0;
                }
                case WORD -> {
                    final boolean member = isSymbolAt(i - 1, ".") || isSymbolAt(i - 1, "?.");
                    if (!member && JSON_TEST_WORDS.contains(lower(token.text()))) {
                        return true;
                    }
                }
                default -> {
                }
            }
        }
        return false;
    }

    private JsonPredicate jsonQuantifier(final Lambda lambda) {
        final boolean all = lower(next().text()).equals("json_all");
        expectSymbol("(");
        final int outer = deeper();
        final int pos = peek().start();
        final JsonOperand array = jsonAtom(lambda);
        if (!array.isReference()) {
            throw new CdbException("cannot test a JSON lambda array that is no path or column [position=" + pos + ']',
                    pos);
        }
        expectSymbol(",");
        final int level = lambda.parameters.size();
        final JsonPredicate body = jsonLambda(lambda);
        expectSymbol(")");
        depth = outer;
        return JsonPredicate.quantified(array, body, all, level);
    }

    /** A value alone, compared, listed or matched against a pattern. */
    private JsonPredicate jsonRelation(final Lambda lambda) {
        final JsonOperand left = jsonSum(lambda);
        if (isJsonComparison()) {
            final Lexer.Token operator = next();
            final JsonPredicate.Operator op = jsonOperator(operator);
            final JsonOperand right = jsonSum(lambda);
            if (op != JsonPredicate.Operator.EQ && op != JsonPredicate.Operator.NE
                    && !(left.isOrderable() && right.isOrderable())) {
                throw unordered(operator);
            }
            return JsonPredicate.comparison(left, op, right);
        }
        final boolean not = isWord("not") && (isWordAt(1, "in") || isWordAt(1, "like") || isWordAt(1, "ilike"));
        if (not) {
            next();
        }
        final JsonPredicate test;
        if (acceptWord("in")) {
            expectSymbol("(");
            final List<JsonPredicate> listed = new ArrayList<>();
            do {
                listed.add(JsonPredicate.comparison(left, JsonPredicate.Operator.EQ, jsonSum(lambda)));
            } while (acceptSymbol(","));
            expectSymbol(")");
            test = JsonPredicate.connective(listed, false);
        } else if (isWord("like") || isWord("ilike")) {
            test = jsonLike(left);
        } else {
            return jsonTruthy(left);
        }
        return not ? JsonPredicate.not(test) : test;
    }

    private JsonPredicate jsonLike(final JsonOperand operand) {
        final boolean ignoreCase = lower(next().text()).equals("ilike");
        if (acceptGroupedNull()) {
            return JsonPredicate.comparison(operand, JsonPredicate.Operator.EQ,
                    JsonOperand.literal(JsonOperand.SqlNull.VALUE));
        }
        final Lexer.Token text = expect(Lexer.Kind.STRING, "LIKE pattern");
        final TextPattern pattern = new TextPattern();
        if (!pattern.of(text.text(), ignoreCase)) {
            throw new CdbException("LIKE pattern must not end with escape character [pattern=" + text.text() + ']',
                    text.start());
        }
        return JsonPredicate.like(operand, text.text(), pattern, ignoreCase);
    }

    private JsonPredicate jsonTruthy(final JsonOperand operand) {
        if (!operand.isReference()) {
            throw unexpected("JSON comparison operator");
        }
        return JsonPredicate.truthy(operand);
    }

    private JsonOperand jsonSum(final Lambda lambda) {
        final int outer = depth;
        final int before = startChain();
        JsonOperand left = jsonProduct(lambda);
        while (isSymbol("+") || isSymbol("-")) {
            addOperator(outer);
            final char operator = next().text().charAt(0);
            left = JsonOperand.arithmetic(operator, left, jsonProduct(lambda));
        }
        endChain(outer, before);
        return left;
    }

    private JsonOperand jsonProduct(final Lambda lambda) {
        final int outer = depth;
        final int before = startChain();
        JsonOperand left = jsonAtom(lambda);
        while (acceptSymbol("*")) {
            addOperator(outer);
            left = JsonOperand.arithmetic('*', left, jsonAtom(lambda));
        }
        endChain(outer, before);
        return left;
    }

    /** A path from a lambda's parameter, a literal, a value in parentheses, or else a column of the row. */
    private JsonOperand jsonAtom(final Lambda lambda) {
        final Lexer.Token token = peek();
        if (token.kind() == Lexer.Kind.WORD) {
            final int level = lambda.parameters.lastIndexOf(token.text());
            if (level >= 0) {
                next();
                return JsonOperand.path(level, jsonSteps());
            }
        }
        if (token.kind() == Lexer.Kind.NUMBER || token.kind() == Lexer.Kind.STRING || isSymbol("-")
                && peekAt(1).kind() == Lexer.Kind.NUMBER || isWord("null") || isWord("true") || isWord("false")) {
            return JsonOperand.literal(jsonScalar());
        }
        if (acceptGroupedNull()) {
            return JsonOperand.literal(JsonOperand.SqlNull.VALUE);
        }
        final int outer = deeper();
        final JsonOperand operand;
        if (acceptSymbol("-")) {
            operand = JsonOperand.arithmetic('-', JsonOperand.literal(JsonNumber.parse("0")), jsonAtom(lambda));
        } else if (acceptSymbol("(")) {
            operand = jsonSum(lambda);
            expectSymbol(")");
        } else if (isName() && !isSymbolAt(1, "(")) {
            operand = JsonOperand.column(lambda.column(identifier()));
        } else {
            throw unexpected("JSON lambda value");
        }
        depth = outer;
        return operand;
    }

    private List<JsonOperand.Step> jsonSteps() {
        final List<JsonOperand.Step> path = new ArrayList<>();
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
                path.add(new JsonOperand.Step(JsonPath.member(field), optional, field));
            }
        }
        return path;
    }

    private boolean isJsonComparison() {
        return peek().kind() == Lexer.Kind.SYMBOL && JSON_COMPARISONS.contains(peek().text());
    }

    private static JsonPredicate.Operator jsonOperator(final Lexer.Token operator) {
        return switch (operator.text()) {
            case "=", "===" -> JsonPredicate.Operator.EQ;
            case "!=", "!==", "<>" -> JsonPredicate.Operator.NE;
            case "<" -> JsonPredicate.Operator.LT;
            case "<=" -> JsonPredicate.Operator.LE;
            case ">" -> JsonPredicate.Operator.GT;
            case ">=" -> JsonPredicate.Operator.GE;
            default -> throw new CdbException("invalid JSON comparison operator [operator=" + operator.text() + ']',
                    operator.start());
        };
    }

    private static CdbException unordered(final Lexer.Token operator) {
        return new CdbException("JSON ordering operator requires a number or string [operator=" + operator.text() + ']',
                operator.start());
    }

    private JsonPredicate jsonBooleanComparison(final JsonPredicate operand, final boolean unaryOperand) {
        final Lexer.Token operator = next();
        final JsonPredicate.Operator op = jsonOperator(operator);
        final Object literal = jsonScalar();
        final boolean ordering = op != JsonPredicate.Operator.EQ && op != JsonPredicate.Operator.NE;
        final boolean sqlNull = literal == JsonOperand.SqlNull.VALUE;
        if (unaryOperand && (ordering || !(literal instanceof Boolean) && !sqlNull)) {
            throw new CdbException("use !(...) to negate a comparison [position=" + operator.start() + ']',
                    operator.start());
        }
        if (ordering && !(literal instanceof JsonNumber) && !sqlNull) {
            throw unordered(operator);
        }
        return operand.compareBoolean(op, literal);
    }

    private JsonOperand.Step jsonIndex(final boolean optional) {
        if (peek().kind() == Lexer.Kind.STRING || peek().kind() == Lexer.Kind.QUOTED) {
            final String key = next().text();
            return new JsonOperand.Step(JsonPath.member(key), optional, key);
        }
        final Lexer.Token index = expect(Lexer.Kind.NUMBER, "JSON array index or quoted member name");
        try {
            return new JsonOperand.Step(JsonPath.element(Long.parseLong(index.text())), optional, index.text());
        } catch (final NumberFormatException failure) {
            throw new CdbException("invalid JSON array index [index=" + index.text() + ']', index.start(), failure);
        }
    }

    /** A parenthesised number groups the literal, and {@code (null)} marks a bound SQL NULL. */
    private Object jsonScalar() {
        if (acceptSymbol("(")) {
            final Object value = acceptWord("null") ? JsonOperand.SqlNull.VALUE : jsonNumericScalar();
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
        // every number the lexer gives is one JsonNumber reads
        return JsonNumber.parse(negative ? "-" + token.text() : token.text());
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
        return cast(operand, type, pos);
    }

    private Ast.Cast cast(final Ast.Expr operand, final String type, final int pos) {
        omitNullType(operand);
        return new Ast.Cast(operand, type, pos);
    }

    // At Describe the presence of the parameter suffices; Execute checks that its value is SQL NULL.
    private boolean acceptDescribeParameter() {
        if (!DESCRIBE_PARAMETER_END.isBound()) {
            return false;
        }
        final int end = DESCRIBE_PARAMETER_END.get().applyAsInt(peek().start());
        if (end < 0) {
            return false;
        }
        while (peek().start() < end) {
            if (peek().end() > end) {
                throw new CdbException("unexpected suffix after parameter [position=" + end + ']', end);
            }
            next();
        }
        return true;
    }

    /** A cast or null predicate has the same result for a NULL literal of any source type. */
    private void omitNullType(final Ast.Expr operand) {
        if (parameterNulls != null && operand instanceof Ast.Literal(final Object _, final int start)) {
            parameterNulls.remove(start);
        }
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
        final String word = upper(expect(Lexer.Kind.WORD, expected).text());
        final String type = word.equals("CHARACTER") && acceptWord("varying") ? "VARCHAR" : word;
        if (type.equals("DOUBLE")) {
            acceptWord("precision");
        } else if (type.equals("VARCHAR") && isSymbol("(")) {
            final int pos = peek().start();
            throw new CdbException("cannot limit the length of a VARCHAR; leave the length out [position=" + pos + ']',
                    pos);
        } else if ((type.equals("TIMESTAMP") || type.equals("TIME"))
                && (acceptWord("with") || acceptWord("without"))) {
            expectWord("time");
            expectWord("zone");
        }
        if (acceptSymbol("[")) {
            expectSymbol("]");
            return type + ARRAY;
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
            // the lexer gives digits alone, so the number is too large
            final CdbException refused = CdbException.numberOutOfRange(
                    "number out of range [number=" + text + ", position=" + pos + "]", pos);
            refused.initCause(failure);
            throw refused;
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

    /**
     * Canonical subquery text for identifying equal expressions. Include a NULL parameter's type where binding uses
     * it, omitting it for direct casts and null predicates, and the key of a parameter without a type.
     */
    private String text(final int from) {
        final StringBuilder text = new StringBuilder();
        for (final Lexer.Token token : tokens.subList(from, index)) {
            text.append(text.isEmpty() ? "" : " ");
            final CdbType type = parameterNulls == null ? null : parameterNulls.get(token.start());
            if (type != null) {
                text.append("NULL::").append(type.sqlName());
                continue;
            }
            final String parameter = WIRE_TEXTS.isBound() ? WIRE_TEXTS.get().key(token.start()) : null;
            if (parameter != null) {
                text.append(parameter);
                continue;
            }
            switch (token.kind()) {
                case STRING -> text.append('\'').append(token.text().replace("'", "''")).append('\'');
                case QUOTED -> text.append('"').append(token.text().replace("\"", "\"\"")).append('"');
                case JSON_LITERAL -> text.append("JSON: ").append(token.text());
                case WORD, NUMBER, SYMBOL, END -> text.append(token.text());
            }
        }
        return text.toString();
    }

    private Lexer.Token peek() {
        return tokens.get(index);
    }

    private Lexer.Token peekAt(final int ahead) {
        return tokens.get(Math.min(index + ahead, tokens.size() - 1));
    }

    private Lexer.Token next() {
        // every caller has seen which token stands here, so never the end, which is the last
        return tokens.get(index++);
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
     * One more level of nesting; the depth before it, which the caller restores once its expression is built.
     *
     * @throws CdbException past {@link #MAX_DEPTH}
     */
    private int deeper() {
        final int outer = depth;
        refusePastLimit(++depth);
        deepest = Math.max(deepest, depth);
        return outer;
    }

    /** Starts a chain of operators at this level; the deepest level before it, for {@link #endChain}. */
    private int startChain() {
        final int before = deepest;
        deepest = depth;
        return before;
    }

    /**
     * One more operator of the chain at {@code level}. Its node stands above all that the chain has so far, which is
     * then a level deeper; its right operand starts a level below it.
     *
     * @throws CdbException past {@link #MAX_DEPTH}
     */
    private void addOperator(final int level) {
        refusePastLimit(++deepest);
        depth = level + 1;
    }

    private void endChain(final int outer, final int before) {
        depth = outer;
        deepest = Math.max(deepest, before);
    }

    /**
     * Counts the levels of the WITH query that {@code name} stands for, if it does: the planner goes from the name into
     * the query, as it goes into one in brackets there.
     *
     * @throws CdbException past {@link #MAX_DEPTH}
     */
    private void readTable(final String name) {
        final Integer levels = withLevels.get(lower(name));
        if (levels != null) {
            refusePastLimit(depth + levels);
            deepest = Math.max(deepest, depth + levels);
        }
    }

    private void refusePastLimit(final int level) {
        if (level > MAX_DEPTH) {
            final int pos = peek().start();
            throw new CdbException("cannot parse an expression nested or chained past the depth limit [limit="
                    + MAX_DEPTH + ", position=" + pos + "]", pos);
        }
    }

    /** The refusal of the clause at the next token, which the grammar knows and cdb does not run. */
    private CdbException notSupportedYet(final String clause) {
        final int pos = peek().start();
        return new CdbException(clause + " is not supported yet [position=" + pos + ']', pos);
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

    /** The names in scope in a JSON lambda: its parameters, the outermost first, and the row's columns it reads. */
    private static final class Lambda {

        private final List<Ast.Expr> columns = new ArrayList<>();
        // the place in `columns` of each, by its name as a statement writes it, which tells "a.b" from a.b
        private final Map<String, Integer> places = new HashMap<>();
        private final List<String> parameters = new ArrayList<>();

        private int column(final Ast.Expr column) {
            if (!(column instanceof Ast.Ident(final List<String> parts, final int _))) {
                throw new CdbException("cannot use * in a JSON lambda", column.pos());
            }
            final String name = parts.stream().map(Parser::nameText).collect(Collectors.joining("."));
            final Integer place = places.putIfAbsent(name, columns.size());
            if (place != null) {
                return place;
            }
            columns.add(column);
            return columns.size() - 1;
        }
    }
}
