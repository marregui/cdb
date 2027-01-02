package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.expr.Cast;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonPredicate;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.vector.Civil;
import dev.marregui.cdb.internal.vector.TextValues;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Binds an expression over a {@link Rel}: names to column indexes, types through {@link Signatures}, string literals
 * compared with a TIMESTAMP to TIMESTAMP constants and with a LONG or DOUBLE to numbers as QuestDB reads them, SQL
 * values compared with JSON to JSON values, NULL to the type of what it meets. A {@code hook} binds first, for
 * the expressions an aggregate or a window below already computed; it returns null for the rest. A binder given a
 * {@code planner} plans {@code x IN (SELECT …)} into an {@code in_query} call; one given none refuses it.
 */
final class Binder {

    private static final Bound DAY = new Bound.Constant("day", CdbType.VARCHAR);
    private static final Set<String> LAMBDA_FUNCTIONS = Set.of("json_any", "json_all", "json_filter");
    private static final Pattern ZONED_DAY =
            Pattern.compile("\\s*(\\d{4}-\\d{2}-\\d{2})\\s*[+-](?:0\\d|1[0-5])(?::?[0-5]\\d){0,2}\\s*");
    // a refused constant may be megabytes; this much of it, a UUID's 36 characters and more, finds it in a statement
    private static final int MAX_MESSAGE_CHARS = 64;
    /**
     * The inputs of the binders whose IN subqueries are being planned, the innermost last: a name inside a subquery
     * that its own input lacks and one of these has makes the subquery correlated.
     */
    private static final ScopedValue<List<Rel>> OUTER = ScopedValue.newInstance();

    private final Rel rel;
    private final Function<Ast.Expr, Bound> hook;
    private final Planner planner;
    private final Map<String, Planner.Cte> ctes;

    Binder(final Rel rel, final Function<Ast.Expr, Bound> hook) {
        this(rel, hook, null, Map.of());
    }

    /** A binder that plans IN subqueries with {@code planner}, the common table expressions {@code ctes} in scope. */
    Binder(
            final Rel rel,
            final Function<Ast.Expr, Bound> hook,
            final Planner planner,
            final Map<String, Planner.Cte> ctes
    ) {
        this.rel = rel;
        this.hook = hook;
        this.planner = planner;
        this.ctes = ctes;
    }

    /** {@code expr} bound; a NULL alone is VARCHAR. */
    Bound bindValue(final Ast.Expr expr) {
        return NullAsFalse.constant(typed(bind(expr), CdbType.VARCHAR));
    }

    /** {@code expr} bound as a condition; a NULL alone is BOOLEAN. */
    Bound bindCondition(final Ast.Expr expr) {
        return NullAsFalse.constant(typed(bind(expr), CdbType.BOOLEAN));
    }

    /** {@code expr} bound; a bare NULL is a constant of no type yet, which its caller types. */
    Bound bind(final Ast.Expr expr) {
        return NullAsFalse.computed(bound(expr));
    }

    private Bound bound(final Ast.Expr expr) {
        if (hook != null) {
            final Bound hooked = hook.apply(expr);
            if (hooked != null) {
                return hooked;
            }
        }
        return switch (expr) {
            case Ast.Literal(final Object value, final int pos) -> literal(value, pos);
            case Ast.Ident(final List<String> parts, final int pos) -> {
                if (rel.find(parts, pos) < 0 && outer(parts, pos)) {
                    throw new CdbException("cannot plan a correlated IN subquery [column=" + String.join(".", parts)
                            + ']', pos);
                }
                yield rel.bound(rel.resolve(parts, pos));
            }
            case Ast.Star(final String _, final int pos) ->
                    throw new CdbException("cannot use * in an expression", pos);
            case Ast.Unary(final String op, final Ast.Expr operand, final int pos) -> unary(op, operand, pos);
            case Ast.Binary(final String op, final Ast.Expr left, final Ast.Expr right, final int pos) ->
                    call(op, Signatures.isComparison(op) || Signatures.isDistinctness(op)
                            ? bindTogether(List.of(left, right)) : List.of(bind(left), bind(right)), pos);
            case Ast.Call c -> function(c);
            case Ast.Cast(final Ast.Expr operand, final String type, final int pos) ->
                    "DATE".equalsIgnoreCase(type) ? day(operand, pos) : cast(operand, Ddl.type(type, pos), pos);
            case Ast.Case(final Ast.Expr operand, final List<Ast.When> whens, final Ast.Expr otherwise,
                          final int pos) -> caseOf(operand, whens, otherwise, pos);
            case Ast.In in -> in(in);
            case Ast.Between(final Ast.Expr operand, final Ast.Expr low, final Ast.Expr high, final boolean not,
                             final int pos) ->
                    negate(call("between", bindTogether(List.of(operand, low, high)), pos), not);
            case Ast.IsNull(final Ast.Expr operand, final boolean not, final int pos) ->
                    call(not ? "is_not_null" : "is_null", List.of(typed(bind(operand), CdbType.VARCHAR)), pos);
            case Ast.Like(final Ast.Expr operand, final Ast.Expr pattern, final boolean not,
                          final boolean caseInsensitive, final int pos) ->
                    negate(call(caseInsensitive ? "ilike" : "like", List.of(bind(operand), bind(pattern)), pos), not);
            case Ast.ScalarQuery query -> EachQueryBinder.bind(query, this);
        };
    }

    /** {@code b} with type {@code t} when it is an untyped NULL. */
    static Bound typed(final Bound b, final CdbType t) {
        if (b instanceof Bound.Constant(final Object value, final CdbType type) && value == null && type == null) {
            return new Bound.Constant(null, t);
        }
        return b;
    }

    /**
     * Refuses {@code operation} over {@code type} where that is an array or BINARY: it has no order, and an engine that
     * kept one as a key would hold every byte of every distinct value.
     */
    static void refuseArray(final String operation, final CdbType type, final int pos) {
        if (!Vector.isKeyType(type)) {
            throw Vector.arrayRefused(operation, type, pos);
        }
    }

    /** Types the bare NULLs among {@code args} of an array function by their place in it. */
    private static void arrayNulls(final String function, final List<Bound> args) {
        switch (function) {
            case Parser.ARRAY_LITERAL -> {
                CdbType element = CdbType.DOUBLE;
                for (final Bound a : args) {
                    element = a.type() == null ? element : a.type();
                }
                final CdbType type = element;
                args.replaceAll(a -> typed(a, type));
            }
            case Parser.ARRAY_ELEMENT, Parser.ARRAY_SLICE, "dim_length" -> {
                for (int i = 0; i < args.size(); i++) {
                    args.set(i, typed(args.get(i), i == 0 ? CdbType.DOUBLE_ARRAY : CdbType.LONG));
                }
            }
            case "array_position" -> {
                for (int i = 0; i < args.size(); i++) {
                    args.set(i, typed(args.get(i), i == 0 ? CdbType.DOUBLE_ARRAY
                            : Signatures.elementOf(args.getFirst().type())));
                }
            }
            case "array_avg", "array_count", "array_cum_sum", "array_max", "array_min", "array_sum", "dot_product" -> {
                CdbType array = null;
                for (final Bound a : args) {
                    array = array == null ? a.type() : array;
                }
                final CdbType type = array == null ? CdbType.DOUBLE_ARRAY : array;
                args.replaceAll(a -> typed(a, type));
            }
            default -> {
            }
        }
    }

    private Bound cast(final Ast.Expr operand, final CdbType to, final int pos) {
        // the only place an empty array has a type
        if (to.isArray() && operand instanceof final Ast.Call c && c.name().equals(Parser.ARRAY_LITERAL)
                && c.args().isEmpty()) {
            return new Bound.Call(Parser.ARRAY_LITERAL, List.of(), to);
        }
        final Bound value = bind(operand);
        return explicitCast(to == CdbType.DOUBLE || !isDouble(operand) ? value : asDouble(value), to, pos);
    }

    /** {@code operand} as the day it falls on in UTC, at midnight; by the rule of older views, with its time. */
    private Bound day(final Ast.Expr operand, final int pos) {
        final String named = namedDay(operand);
        if (named != null) {
            return new Bound.Constant(Times.parse(named, pos), CdbType.TIMESTAMP);
        }
        final Bound time = cast(operand, CdbType.TIMESTAMP, pos);
        if (NullAsFalse.keeps()) {
            return time;
        }
        // a constant stays one, for a scan to be pruned by
        return time instanceof Bound.Constant(final Long micros, final CdbType type)
                ? new Bound.Constant(Civil.floorFixed(micros, Civil.DAY_MICROS), type)
                : new Bound.Call("date_trunc", List.of(DAY, time),
                        CdbType.TIMESTAMP);
    }

    /**
     * {@code exprs}, the operands of one operator. Beside a cast to {@code DATE} a date that came with a zone is the
     * day it names, as in that cast.
     */
    private List<Bound> bindTogether(final List<Ast.Expr> exprs) {
        final boolean days = exprs.stream().anyMatch(Binder::isDay);
        final List<Bound> bound = new ArrayList<>(exprs.size());
        for (final Ast.Expr expr : exprs) {
            bound.add(days ? bindBesideDay(expr) : bind(expr));
        }
        return bound;
    }

    private Bound bindBesideDay(final Ast.Expr expr) {
        final String named = namedDay(expr);
        return named == null ? bind(expr)
                : new Bound.Constant(Times.parse(named, ((Ast.Literal) expr).pos()), CdbType.TIMESTAMP);
    }

    private static boolean isDay(final Ast.Expr expr) {
        return expr instanceof Ast.Cast(final Ast.Expr _, final String type, final int _)
                && "DATE".equalsIgnoreCase(type);
    }

    // the day a date with a zone and no time names, a parameter's or a text's, as Java's drivers send one; else null
    private static String namedDay(final Ast.Expr expr) {
        if (!(expr instanceof Ast.Literal(final Object value, final int pos))) {
            return null;
        }
        final String day = Parser.WIRE_TEXTS.isBound() ? Parser.WIRE_TEXTS.get().day(pos) : null;
        if (day != null || !(value instanceof final String text)) {
            return day;
        }
        final Matcher zoned = ZONED_DAY.matcher(text);
        return zoned.matches() ? zoned.group(1) : null;
    }

    /**
     * {@code function}, a comparison of a column's day with the midnight {@code args} holds, as one of the column
     * itself, for a scan to be pruned by; null where it is none. NULL gives NULL in both.
     */
    private static Bound ofDay(final String function, final List<Bound> args) {
        final boolean second = args.getFirst() instanceof Bound.Constant;
        final String comparison = second ? switch (function) {
            case "<" -> ">";
            case "<=" -> ">=";
            case ">" -> "<";
            case ">=" -> "<=";
            default -> function;
        } : function;
        if (NullAsFalse.RULE.isBound()
                || !(args.get(second ? 1 : 0) instanceof Bound.Call(final String floor, final List<Bound> of,
                                                                   final CdbType type))
                || !"date_trunc".equals(floor) || !DAY.equals(of.getFirst()) || type != CdbType.TIMESTAMP
                || !(of.getLast() instanceof final Bound.Column column)
                || !(args.get(second ? 0 : 1) instanceof Bound.Constant(final Long day, final CdbType unit))
                || unit != CdbType.TIMESTAMP || Math.floorMod(day, Civil.DAY_MICROS) != 0
                || day > Long.MAX_VALUE - Civil.DAY_MICROS) {
            return null;
        }
        final Bound from = new Bound.Constant(day, type);
        final Bound next = new Bound.Constant(day + Civil.DAY_MICROS, type);
        return switch (comparison) {
            case "=" -> test("and", test(">=", column, from), test("<", column, next));
            case ">=", "<" -> test(comparison, column, from);
            case ">" -> test(">=", column, next);
            case "<=" -> test("<", column, next);
            default -> null;
        };
    }

    /** {@code args}, a column's day between two midnights, as tests of the column itself; null where it is none. */
    private static Bound betweenDays(final List<Bound> args) {
        final Bound low = ofDay(">=", List.of(args.getFirst(), args.get(1)));
        final Bound high = ofDay("<=", List.of(args.getFirst(), args.get(2)));
        return low == null || high == null ? null : test("and", low, high);
    }

    // value compared with a constant of its type
    private static Bound bound(final String function, final Bound value, final Bound constant) {
        final Bound ofDay = ofDay(function, List.of(value, constant));
        return ofDay == null ? test(function, value, constant) : ofDay;
    }

    private static Bound test(final String function, final Bound left, final Bound right) {
        return new Bound.Call(function, List.of(left, right), CdbType.BOOLEAN);
    }

    /**
     * True when {@code expr}, of numbers the statement writes, has the type DOUBLE all the same, by a cast or by a
     * parameter in it. PostgreSQL rounds such a number as it does a DOUBLE of a row, and one without as a decimal.
     */
    private static boolean isDouble(final Ast.Expr expr) {
        return switch (expr) {
            case Ast.Literal(final Object value, final int pos) -> value instanceof Double
                    && Parser.WIRE_TEXTS.isBound() && Parser.WIRE_TEXTS.get().isDouble(pos);
            case Ast.Cast(final Ast.Expr _, final String type, final int pos) -> {
                final CdbType to = Ddl.type(type, pos);
                yield to == CdbType.DOUBLE || to == CdbType.DOUBLE_ARRAY;
            }
            case Ast.Unary(final String _, final Ast.Expr operand, final int _) -> isDouble(operand);
            case Ast.Binary(final String _, final Ast.Expr left, final Ast.Expr right, final int _) ->
                    isDouble(left) || isDouble(right);
            case final Ast.Call call -> call.args().stream().anyMatch(Binder::isDouble);
            case Ast.Case(final Ast.Expr _, final List<Ast.When> whens, final Ast.Expr otherwise, final int _) ->
                    otherwise != null && isDouble(otherwise) || whens.stream().anyMatch(w -> isDouble(w.value()));
            default -> false;
        };
    }

    // the cast that Arithmetic.isWrittenDouble knows a typed number by; it changes no value
    private static Bound asDouble(final Bound b) {
        return (b.type() == CdbType.DOUBLE || b.type() == CdbType.DOUBLE_ARRAY) && !NullAsFalse.readsColumn(b)
                ? new Bound.Call("cast", List.of(b), b.type()) : b;
    }

    /**
     * The cast a statement writes. A constant that is no UUID, array or BINARY is refused, where a value of a row
     * becomes NULL: as NULL, a mistyped constant would answer NULL for every row, and say nothing of the mistake.
     */
    private static Bound explicitCast(final Bound b, final CdbType to, final int pos) {
        if (b.type() != null && !Signatures.castable(b.type(), to)) {
            throw new CdbException("cannot cast between types [type=" + b.type() + ", target=" + to + ']', pos);
        }
        if (b.type() == to && b instanceof Bound.Constant(final String text, final CdbType _)) {
            // a text by its cast: a copy, which no wire knows as its parameter
            return new Bound.Constant(new String(text), to);
        }
        final Bound value = arrayText(b, to);
        if (to == CdbType.UUID || to == CdbType.BINARY || to.isArray()) {
            final String text = constantText(value);
            if (text != null && !Cast.reads(text, value.type(), to)) {
                throw new CdbException("cannot read text as " + to.sqlName() + " [text="
                        + (text.length() > MAX_MESSAGE_CHARS ? text.substring(0, MAX_MESSAGE_CHARS) + "..." : text)
                        + ']', pos);
            }
        }
        return cast(value, to, pos);
    }

    // the text of a constant, also through casts to text types, as an HTTP array parameter is cast to JSON; else null
    private static String constantText(final Bound b) {
        Bound inner = b;
        while (inner instanceof Bound.Call(final String function, final List<Bound> args, final CdbType type)
                && "cast".equals(function) && type.isText()) {
            inner = args.getFirst();
        }
        return inner instanceof Bound.Constant(final Object value, final CdbType _) && value != null
                ? value.toString() : null;
    }

    /**
     * {@code b}; where it is a text constant that {@link Parser#WIRE_TEXTS} reads as a {@code to}, an array type or
     * BINARY, that value, and NULL where the constant is.
     */
    static Bound arrayText(final Bound b, final CdbType to) {
        if ((to.isArray() || to == CdbType.BINARY) && Parser.WIRE_TEXTS.isBound()
                && b instanceof Bound.Constant(final Object value, final CdbType type) && Signatures.isSqlText(type)) {
            if (value == null) {
                // what Describe makes of a text parameter
                return new Bound.Constant(null, to);
            }
            final String array = Parser.WIRE_TEXTS.get().read((String) value, to);
            if (array != null) {
                return new Bound.Call("cast", List.of(new Bound.Constant(array, CdbType.VARCHAR)), to);
            }
        }
        return b;
    }

    /**
     * {@code b} as a value of {@code to}: the same, a typed NULL, a parsed timestamp, a UUID, NULL when the text is
     * none (which {@link #explicitCast} refuses first), or a cast.
     */
    static Bound cast(final Bound b, final CdbType to, final int pos) {
        if (b instanceof Bound.Constant(final Object value, final CdbType _)) {
            if (value == null) {
                return new Bound.Constant(null, to);
            }
            if (to == CdbType.TIMESTAMP && value instanceof final String s) {
                return new Bound.Constant(Times.parse(s, pos), CdbType.TIMESTAMP);
            }
            if (to == CdbType.TIMESTAMP_NS && value instanceof final String s) {
                return new Bound.Constant(Times.parseNanos(s, pos), CdbType.TIMESTAMP_NS);
            }
            if (to == CdbType.UUID && value instanceof final String s) {
                return uuidConstant(Uuids.parseOrNull(s));
            }
        }
        if (b.type() == to) {
            return b;
        }
        return NullAsFalse.computed(new Bound.Call("cast", List.of(b), to));
    }

    /**
     * {@code function} over {@code args}, after typing NULLs as the first typed argument, or as BOOLEAN where
     * {@code and}, {@code or} or {@code not} has no other, and, where a TIMESTAMP meets a
     * string constant in a comparison or an addition, reading the string as a timestamp; where a LONG or DOUBLE meets
     * one in a comparison or {@code in}, reading it as that number ({@link #number}); where a UUID meets one in a
     * comparison, reading it as a UUID.
     */
    static Bound call(final String function, final List<Bound> args, final int pos) {
        CdbType first = null;
        CdbType timestamp = null;
        boolean hasDouble = false;
        boolean hasJson = false;
        for (final Bound a : args) {
            if (first == null) {
                first = a.type();
            }
            if (a.type() == CdbType.TIMESTAMP_NS || timestamp == null && a.type() == CdbType.TIMESTAMP) {
                timestamp = a.type();
            }
            hasDouble |= a.type() == CdbType.DOUBLE;
            hasJson |= a.type() == CdbType.JSON;
        }
        final boolean mixedJsonTimestamp = timestamp != null && hasJson;
        final boolean compares = Signatures.isComparison(function) || Signatures.isDistinctness(function);
        final boolean ranged = "between".equals(function) || "between_symmetric".equals(function);
        final boolean listed = "in".equals(function) || "not_in".equals(function);
        final boolean coerce = timestamp != null && !mixedJsonTimestamp && (compares || ranged || listed);
        // A constructor preserves each argument's type. A bare NULL must stay nullable even next to BOOLEAN.
        final boolean constructor = "json_array".equals(function) || "json_object".equals(function)
                || Parser.JSON_OBJECT_ABSENT.equals(function);
        final boolean logical = "and".equals(function) || "or".equals(function) || "not".equals(function);
        final CdbType untyped = logical ? CdbType.BOOLEAN : CdbType.VARCHAR;
        final CdbType nullType = first == null || constructor ? untyped : first;
        final List<Bound> out = new ArrayList<>(args.size());
        for (final Bound a : args) {
            final Bound t = typed(a, nullType);
            if (coerce && timestamp == CdbType.TIMESTAMP) {
                out.add(toTimestamp(t, pos));
            } else if (coerce && !hasDouble && t instanceof Bound.Constant(final String s, final CdbType type)
                    && Signatures.isSqlText(type)) {
                out.add(new Bound.Constant(Times.comparisonNanos(s, pos), CdbType.TIMESTAMP_NS));
            } else {
                out.add(t);
            }
        }
        if (compares || listed || "dot_product".equals(function)) {
            textsAsArrays(out);
        } else if ("||".equals(function) || "concat".equals(function) || "coalesce".equals(function)) {
            textsAsBytes(out);
        }
        if (timestamp == null && (compares || listed || ranged)) {
            jsonValues(out, pos);
            textsAsUuids(out, pos);
        }
        if (timestamp != CdbType.TIMESTAMP_NS && !mixedJsonTimestamp && (compares || listed)) {
            textsAsNumbers(function, out, pos);
        }
        out.replaceAll(NullAsFalse::constant);
        final Bound ofDay = compares && out.size() == 2 ? ofDay(function, out)
                : "between".equals(function) ? betweenDays(out) : null;
        return ofDay != null ? ofDay : new Bound.Call(function, List.copyOf(out), type(function, out, pos));
    }

    /** Where one of {@code args} is JSON, the others as JSON values, so that they meet by value. */
    private static void jsonValues(final List<Bound> args, final int pos) {
        boolean json = false;
        for (final Bound a : args) {
            json |= a.type() == CdbType.JSON;
        }
        if (json) {
            args.replaceAll(a -> jsonValue(a, pos));
        }
    }

    /**
     * {@code b} as the JSON value it compares as: a text is a JSON string. A text constant that is itself a JSON object
     * or array is refused: as a string it would equal no document, which is hardly what its writer meant.
     */
    private static Bound jsonValue(final Bound b, final int pos) {
        if (b.type() == CdbType.JSON || b.type() == null) {
            return b;
        }
        if (b.type().isArray()) {
            throw new CdbException("cannot compare an array with JSON; cast one of them [type=" + b.type() + ']', pos);
        }
        if (b.type() == CdbType.BINARY) {
            throw new CdbException("cannot compare a BINARY value with JSON; encode it as text [type=" + b.type() + ']',
                    pos);
        }
        if (b instanceof Bound.Constant(final Object value, final CdbType type)) {
            if (value == null) {
                return new Bound.Constant(null, CdbType.JSON);
            }
            if (value instanceof final String text) {
                final String document = text.strip();
                if (new Json().containerEnd(document, 0) == document.length()) {
                    throw new CdbException("cannot compare JSON with a text that holds a document; write it as JSON: "
                            + text, pos);
                }
                final StringBuilder quoted = new StringBuilder();
                Json.appendQuoted(quoted, text);
                return new Bound.Constant(quoted.toString(), CdbType.JSON);
            }
            if (type == CdbType.LONG || type == CdbType.BOOLEAN) {
                return new Bound.Constant(value.toString(), CdbType.JSON);
            }
        }
        return new Bound.Call("json_scalar", List.of(b), CdbType.JSON);
    }

    /** The string constants of {@code args} read by {@link #arrayText} where one of them is an array or BINARY. */
    private static void textsAsArrays(final List<Bound> args) {
        for (final Bound a : args) {
            if (a.type() != null && (a.type().isArray() || a.type() == CdbType.BINARY)) {
                args.replaceAll(b -> arrayText(b, a.type()));
                return;
            }
        }
    }

    /** The string constants of {@code args} read by {@link #arrayText} where one of them is BINARY. */
    private static void textsAsBytes(final List<Bound> args) {
        for (final Bound a : args) {
            if (a.type() == CdbType.BINARY) {
                args.replaceAll(b -> arrayText(b, CdbType.BINARY));
                return;
            }
        }
    }

    /** The string constants of {@code args} replaced by numbers where the first number among {@code args} asks. */
    private static void textsAsNumbers(final String function, final List<Bound> args, final int pos) {
        CdbType target = null;
        for (int i = 0; i < args.size() && !isNumber(target); i++) {
            target = isNumber(args.get(i).type()) ? args.get(i).type() : null;
        }
        if (target == null) {
            return;
        }
        final boolean ordering = "<".equals(function) || "<=".equals(function) || ">".equals(function)
                || ">=".equals(function);
        final boolean listed = "in".equals(function) || "not_in".equals(function);
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i) instanceof Bound.Constant(final Object value, final CdbType type)) {
                if (value instanceof final String s && Signatures.isSqlText(type)) {
                    args.set(i, number(s, target, ordering || listed && i > 0, listed && i > 0, pos));
                } else if (value == null && Signatures.isSqlText(type)) {
                    args.set(i, new Bound.Constant(null, target));
                }
            }
        }
    }

    /** The string constants of {@code args} read as UUIDs where one of {@code args} is a UUID. */
    private static void textsAsUuids(final List<Bound> args, final int pos) {
        boolean uuid = false;
        for (final Bound a : args) {
            uuid |= a.type() == CdbType.UUID;
        }
        for (int i = 0; uuid && i < args.size(); i++) {
            if (args.get(i) instanceof Bound.Constant(final Object value, final CdbType type)
                    && Signatures.isSqlText(type)) {
                args.set(i, value instanceof final String s ? uuid(s, pos) : new Bound.Constant(null, CdbType.UUID));
            }
        }
    }

    private static Bound uuid(final String text, final int pos) {
        final UUID uuid = Uuids.parseOrNull(text);
        if (uuid == null) {
            throw new CdbException("cannot read text as UUID [text=" + text + ']', pos);
        }
        return uuidConstant(uuid);
    }

    // the UUID whose halves are NULL's is NULL
    private static Bound uuidConstant(final UUID uuid) {
        final boolean isNull = uuid == null
                || Uuids.isNull(uuid.getMostSignificantBits(), uuid.getLeastSignificantBits());
        return new Bound.Constant(isNull ? null : uuid, CdbType.UUID);
    }

    private static boolean isNumber(final CdbType type) {
        return type == CdbType.LONG || type == CdbType.DOUBLE;
    }

    /**
     * {@code text} as a constant of {@code to}, as QuestDB reads a string literal that meets a number. A LONG reads
     * {@code ['-']digits}, single underscores between digits and a trailing {@code L} allowed. {@code ''} is 0 and a
     * one-character literal (a CHAR) its digit, or 0 below {@code '0'} and 9 above {@code '9'}, in an equality; where
     * {@code strict} (an ordering or an {@code in} list) {@code ''} and a CHAR that is no digit fail, and where
     * {@code listed} (an {@code in} list) every CHAR does. A DOUBLE reads decimal digits, and a CHAR only as a
     * digit. Text that is none of these fails. A view of the releases up to 1.16 reads Java's own forms too.
     */
    static Bound number(
            final String text,
            final CdbType to,
            final boolean strict,
            final boolean listed,
            final int pos
    ) {
        final int n = text.length();
        final boolean single = n == 1;
        final boolean digit = single && text.charAt(0) >= '0' && text.charAt(0) <= '9';
        if (listed && n <= 1 || n == 0 && (strict || to == CdbType.DOUBLE)) {
            throw unreadable(text, to, pos);
        }
        if (to == CdbType.LONG) {
            if (n == 0) {
                return new Bound.Constant(0L, to);
            }
            if (single) {
                if (!digit && strict) {
                    throw unreadable(text, to, pos);
                }
                final char c = text.charAt(0);
                return new Bound.Constant((long) (digit ? c - '0' : c < '0' ? 0 : 9), to);
            }
            return new Bound.Constant(parseLong(text, pos), to);
        }
        if (single && !digit) {
            throw unreadable(text, to, pos);
        }
        return new Bound.Constant(parseDouble(text, pos), to);
    }

    private static long parseLong(final String text, final int pos) {
        final int n = text.length();
        final boolean negative = text.charAt(0) == '-';
        final char last = text.charAt(n - 1);
        final int end = last == 'l' || last == 'L' ? n - 1 : n;
        long value = 0;
        boolean afterDigit = false;
        int i = negative ? 1 : 0;
        if (i == end) {
            throw unreadable(text, CdbType.LONG, pos);
        }
        for (; i < end; i++) {
            final char c = text.charAt(i);
            if (c == '_') {
                final boolean beforeDigit = i + 1 < end && text.charAt(i + 1) >= '0' && text.charAt(i + 1) <= '9';
                if (!afterDigit || !beforeDigit) {
                    throw unreadable(text, CdbType.LONG, pos);
                }
                afterDigit = false;
                continue;
            }
            final int digit = c - '0';
            // negative accumulation reaches Long.MIN_VALUE, which QuestDB reads as NULL
            if (digit < 0 || digit > 9 || value < (Long.MIN_VALUE + digit) / 10) {
                throw unreadable(text, CdbType.LONG, pos);
            }
            value = value * 10 - digit;
            afterDigit = true;
        }
        if (!negative && value == Long.MIN_VALUE) {
            throw unreadable(text, CdbType.LONG, pos);
        }
        return negative ? value : -value;
    }

    private static double parseDouble(final String text, final int pos) {
        if (TextValues.isJavaNumber(text) && !NullAsFalse.keeps()) {
            throw unreadable(text, CdbType.DOUBLE, pos);
        }
        try {
            return Double.parseDouble(text);
        } catch (final NumberFormatException _) {
            throw unreadable(text, CdbType.DOUBLE, pos);
        }
    }

    private static CdbException unreadable(final String text, final CdbType to, final int pos) {
        return new CdbException("cannot read text as number [text=" + text + ", type=" + to + ']', pos);
    }

    private static Bound literal(final Object value, final int pos) {
        final CdbType type = parameterNullType(value, pos);
        if (type != null) {
            return new Bound.Constant(null, type);
        }
        return switch (value) {
            case null -> new Bound.Constant(null, null);
            case Long _ -> new Bound.Constant(value, CdbType.LONG);
            case Double _ -> new Bound.Constant(value, CdbType.DOUBLE);
            case Boolean _ -> new Bound.Constant(value, CdbType.BOOLEAN);
            case String _ -> {
                final String parameter = Parser.WIRE_TEXTS.isBound() ? Parser.WIRE_TEXTS.get().bound(pos) : null;
                yield new Bound.Constant(parameter == null ? value : parameter, CdbType.VARCHAR);
            }
            case Ast.JsonLiteral(final String text) -> new Bound.Constant(text, CdbType.JSON);
            default -> throw new CdbException("cannot bind literal [value=" + value + ']', -1);
        };
    }

    static CdbType parameterNullType(final Object value, final int pos) {
        return (value == null || value instanceof String) && Parser.PARAMETER_NULL_TYPES.isBound()
                ? Parser.PARAMETER_NULL_TYPES.get().apply(pos) : null;
    }

    /** A minus on a number literal is folded: {@code -1} is the constant -1. */
    private Bound unary(final String op, final Ast.Expr operand, final int pos) {
        final Bound b = bind(operand);
        if ("-".equals(op)) {
            if (b instanceof Bound.Constant(final Long l, final CdbType _)) {
                return new Bound.Constant(-l, CdbType.LONG);
            }
            if (b instanceof Bound.Constant(final Double d, final CdbType _)) {
                return new Bound.Constant(-d, CdbType.DOUBLE);
            }
            return call("neg", List.of(b), pos);
        }
        return call(op, List.of(b), pos);
    }

    private Bound function(final Ast.Call c) {
        if (c.over() != null) {
            throw new CdbException("cannot use window function here [function=" + c.name() + ']', c.pos());
        }
        if (Signatures.isAggregate(c.name()) || c.star()) {
            throw new CdbException("cannot use aggregate here [function=" + c.name() + ']', c.pos());
        }
        if (Signatures.isWindowOnly(c.name())) {
            throw new CdbException("cannot call window function without OVER [function=" + c.name() + ']', c.pos());
        }
        if (c.distinct()) {
            throw new CdbException("cannot use DISTINCT outside an aggregate [function=" + c.name() + ']', c.pos());
        }
        if (LAMBDA_FUNCTIONS.contains(c.name())) {
            return lambdaCall(c);
        }
        final List<Bound> args = new ArrayList<>(c.args().size());
        for (final Ast.Expr a : c.args()) {
            args.add(bind(a));
        }
        if ("round".equals(c.name()) && args.size() == 1 && isDouble(c.args().getFirst())) {
            args.set(0, asDouble(args.getFirst()));
        }
        final int ts = timestampArg(c.name(), args.size());
        final boolean mixedNanoDiff = "datediff".equals(c.name()) && args.size() == 3
                && (args.get(1).type() == CdbType.TIMESTAMP_NS || args.get(2).type() == CdbType.TIMESTAMP_NS);
        if (ts >= 0 && ts < args.size()) {
            args.set(ts, mixedNanoDiff ? timestampNanosLiteral(args.get(ts), c.pos())
                    : toTimestamp(args.get(ts), c.pos()));
        }
        if ("json_contains".equals(c.name()) && args.size() == 2) {
            args.set(1, jsonValue(args.get(1), c.pos()));
        }
        if ("json_schema_errors".equals(c.name()) && args.size() == 2) {
            checkSchema(args.getLast(), c.args().getLast().pos());
        }
        if ("datediff".equals(c.name()) && args.size() == 3) {
            args.set(1, mixedNanoDiff ? timestampNanosLiteral(args.get(1), c.pos())
                    : toTimestamp(args.get(1), c.pos()));
        }
        arrayNulls(c.name(), args);
        return call(c.name(), args, c.pos());
    }

    /** Refuses here, once for the statement, a schema a declaration would refuse and one that is not a constant. */
    private static void checkSchema(final Bound schema, final int pos) {
        if (!(schema instanceof Bound.Constant(final Object value, final CdbType _))
                || value == null && !Parser.PARAMETER_NULL_TYPES.isBound()) {
            throw new CdbException("the schema must be a constant [function=json_schema_errors]", pos);
        }
        // a parameter not yet bound is a typed NULL: its value is checked when it comes
        if (value != null) {
            JsonSchema.compile(value.toString());
        }
    }

    /** The array, the lambda, then the columns of the row the lambda's body names. */
    private Bound lambdaCall(final Ast.Call c) {
        final List<Ast.Expr> given = c.args();
        if (given.size() < 2
                || !(given.get(1) instanceof Ast.Literal(final JsonPredicate predicate, final int _))) {
            throw new CdbException("cannot bind a JSON array function without a lambda [function=" + c.name() + ']',
                    c.pos());
        }
        final Bound array = typed(bind(given.getFirst()), CdbType.JSON);
        if (!array.type().isText()) {
            throw new CdbException("cannot apply a JSON array function to a non-text value [function=" + c.name()
                    + ", type=" + array.type() + ']', c.pos());
        }
        final List<Bound> args = new ArrayList<>(given.size());
        args.add(array);
        args.add(new Bound.Constant(predicate, CdbType.VARCHAR));
        for (int i = 2; i < given.size(); i++) {
            final Bound column = typed(bind(given.get(i)), CdbType.VARCHAR);
            if (column.type().isTimestamp()) {
                throw new CdbException("cannot use a TIMESTAMP column in a JSON lambda", given.get(i).pos());
            }
            if (column.type() == CdbType.BINARY) {
                throw new CdbException("cannot use a BINARY column in a JSON lambda", given.get(i).pos());
            }
            args.add(column);
        }
        return new Bound.Call(c.name(), List.copyOf(args),
                c.name().equals("json_filter") ? CdbType.JSON : CdbType.BOOLEAN);
    }

    /**
     * The argument of {@code function} that takes a timestamp, -1 when none does. For {@code dateadd}, {@code datediff}
     * and {@code to_str}, whose earlier arguments are a unit or a pattern, also -1 when the call is too short to have
     * it, so that the signature check refuses the short call rather than the conversion of its unit or pattern; for the
     * others the index may lie past a short call's arguments, and the caller skips the conversion then.
     */
    private static int timestampArg(final String function, final int arity) {
        return switch (function) {
            case "dateadd", "datediff" -> arity == 3 ? 2 : -1;
            case "timestamp_floor", "date_trunc" -> 1;
            case "to_str" -> arity == 2 ? 0 : -1;
            case "hour" -> 0;
            default -> -1;
        };
    }

    private static Bound toTimestamp(final Bound b, final int pos) {
        if (b instanceof Bound.Constant(final Object value, final CdbType type)) {
            if (value instanceof final String s && Signatures.isSqlText(type)) {
                return new Bound.Constant(Times.parse(s, pos), CdbType.TIMESTAMP);
            }
            if (value == null && (type == null || Signatures.isSqlText(type))) {
                return new Bound.Constant(null, CdbType.TIMESTAMP);
            }
        }
        return b;
    }

    private static Bound timestampNanosLiteral(final Bound b, final int pos) {
        if (b instanceof Bound.Constant(final Object value, final CdbType type)) {
            if (value instanceof final String text && Signatures.isSqlText(type)) {
                return new Bound.Constant(Times.parseNanos(text, pos), CdbType.TIMESTAMP_NS);
            }
            if (value == null && (type == null || Signatures.isSqlText(type))) {
                return new Bound.Constant(null, CdbType.TIMESTAMP_NS);
            }
        }
        return b;
    }

    /**
     * A CASE with an operand is true for a WHEN that equals it, so never for a NULL; NULL branches take the first typed
     * branch's type.
     */
    private Bound caseOf(final Ast.Expr operand, final List<Ast.When> whens, final Ast.Expr otherwise, final int pos) {
        final List<Bound> args = new ArrayList<>();
        final Bound subject = operand == null || operand instanceof Ast.Literal ? null : bind(operand);
        for (final Ast.When w : whens) {
            // a wire's parameter may be bytes for one WHEN and a text for the next: a constant of its own for each
            final Bound compared = operand instanceof Ast.Literal ? bind(operand) : subject;
            args.add(compared == null ? typed(bind(w.condition()), CdbType.BOOLEAN)
                    : NullAsFalse.computed(call("=", List.of(compared,
                            isDay(operand) ? bindBesideDay(w.condition()) : bind(w.condition())), pos)));
            args.add(bind(w.value()));
        }
        if (otherwise != null) {
            args.add(bind(otherwise));
        }
        CdbType t = null;
        for (int i = 1; i < args.size() && t == null; i += 2) {
            t = args.get(i).type();
        }
        if (t == null && otherwise != null) {
            t = args.getLast().type();
        }
        final CdbType valueType = t == null ? CdbType.VARCHAR : t;
        args.replaceAll(b -> NullAsFalse.constant(typed(b, valueType)));
        textsAsBytes(args);
        return new Bound.Call("case", List.copyOf(args), type("case", args, pos));
    }

    /** A timestamp IN interval texts is one range per text, OR-ed; any other IN is a membership test. */
    private Bound in(final Ast.In in) {
        if (in.query() != null) {
            return inQuery(in);
        }
        final List<Ast.Expr> all = new ArrayList<>(in.values());
        all.addFirst(in.operand());
        final List<Bound> values = bindTogether(all);
        final Bound subject = values.removeFirst();
        final List<String> texts = new ArrayList<>();
        for (final Bound b : values) {
            if (b instanceof Bound.Constant(final String s, final CdbType type) && Signatures.isSqlText(type)) {
                texts.add(s);
            }
        }
        if (subject.type() != null && subject.type().isTimestamp() && !texts.isEmpty()
                && texts.size() == values.size()) {
            Bound any = null;
            final CdbType type = subject.type();
            final boolean nanos = type == CdbType.TIMESTAMP_NS;
            for (final String text : texts) {
                final long[] range = nanos ? Times.intervalNanos(text, in.pos()) : Times.interval(text, in.pos());
                if (nanos && (range[0] == Long.MIN_VALUE || range[0] > range[1])) {
                    continue;
                }
                final Bound one = new Bound.Call("and", List.of(
                        NullAsFalse.computed(bound(">=", subject, new Bound.Constant(range[0], type))),
                        NullAsFalse.computed(bound(nanos ? "<=" : "<", subject, new Bound.Constant(range[1], type)))),
                        CdbType.BOOLEAN);
                any = any == null ? one : new Bound.Call("or", List.of(any, one), CdbType.BOOLEAN);
            }
            return negate(any == null ? noInstant(subject) : any, in.not());
        }
        final List<Bound> args = new ArrayList<>();
        args.add(subject);
        args.addAll(values);
        return call(in.not() ? "not_in" : "in", args, in.pos());
    }

    /**
     * {@code subject}, a TIMESTAMP_NS, in intervals that hold none of its instants: false, and NULL for a NULL, which
     * {@code subject < subject} is. The designated timestamp is never NULL.
     */
    private Bound noInstant(final Bound subject) {
        return Pruning.isColumn(subject, rel.timestamp()) ? new Bound.Constant(false, CdbType.BOOLEAN)
                : new Bound.Call("<", List.of(subject, subject), CdbType.BOOLEAN);
    }

    /**
     * {@code x [NOT] IN (SELECT c …)}: the subquery planned in the binder's scope of common table expressions, refused
     * when it reads a column of the input around it or returns other than one column; typed as {@code x} IN a list
     * holding one value of {@code c}'s type that is not a constant, so its types widen and are refused as that list's
     * are.
     */
    private Bound inQuery(final Ast.In in) {
        if (planner == null) {
            throw new CdbException("cannot plan unsupported IN subquery", in.pos());
        }
        final Bound subject = bind(in.operand());
        final List<Rel> scopes = new ArrayList<>(OUTER.orElse(List.of()));
        scopes.add(rel);
        final Rel query = ScopedValue.where(OUTER, List.copyOf(scopes)).call(() -> planner.query(in.query(), ctes));
        if (query.width() != 1) {
            throw new CdbException("cannot plan an IN subquery of several columns [columns=" + query.width() + ']',
                    in.pos());
        }
        final CdbType valueType = query.cols().getFirst().type();
        if (subject.type() != null && subject.type().isTimestamp() && Signatures.isSqlText(valueType)) {
            // a written-out text reads as an interval at plan time ('2026-11-15' is that day); a subquery's texts are
            // known only when it runs, so the shape is refused rather than given another meaning
            throw new CdbException("cannot compare a timestamp with an IN subquery of text; cast its column to"
                    + " TIMESTAMP", in.pos());
        }
        if (subject.type() == CdbType.TIMESTAMP && valueType == CdbType.LONG
                || subject.type() == CdbType.LONG && valueType == CdbType.TIMESTAMP) {
            // a written-out LONG compares with a TIMESTAMP as microseconds; a subquery's column keeps the refusal it
            // had, which QuestDB's IN over a cursor has not been checked against
            throw new CdbException("cannot compare an IN subquery across TIMESTAMP and LONG; cast its column [operand="
                    + subject.type() + ", column=" + valueType + ']', in.pos());
        }
        final Bound checked = call("in", List.of(subject, new Bound.Column(0, valueType)), in.pos());
        final Bound operand = checked instanceof Bound.Call(final String _, final List<Bound> args, final CdbType _)
                ? args.getFirst()
                : subject;
        final Bound rows = new Bound.Constant(new Bound.Subquery(planner.shared(query.plan()), in.pos()), valueType);
        return negate(new Bound.Call("in_query", List.of(operand, rows), CdbType.BOOLEAN), in.not());
    }

    /** True when a binder around the one planning this subquery has a column {@code parts} names. */
    private static boolean outer(final List<String> parts, final int pos) {
        for (final Rel scope : OUTER.orElse(List.of())) {
            try {
                if (scope.find(parts, pos) >= 0) {
                    return true;
                }
            } catch (final CdbException _) {
                // the name is ambiguous there, so that input has it
                return true;
            }
        }
        return false;
    }

    private static Bound negate(final Bound b, final boolean not) {
        final Bound written = NullAsFalse.computed(b);
        return not ? new Bound.Call("not", List.of(written), CdbType.BOOLEAN) : written;
    }

    private static CdbType type(final String function, final List<Bound> args, final int pos) {
        final List<CdbType> types = new ArrayList<>(args.size());
        for (final Bound a : args) {
            types.add(a.type());
        }
        try {
            return Signatures.returnType(function, types);
        } catch (final CdbException e) {
            throw new CdbException(e.getMessage(), pos, e.getCause());
        }
    }
}
