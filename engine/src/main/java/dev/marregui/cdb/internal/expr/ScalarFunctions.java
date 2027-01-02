package dev.marregui.cdb.internal.expr;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.sql.Parser;

import static dev.marregui.cdb.CdbType.BINARY;
import static dev.marregui.cdb.CdbType.BOOLEAN;
import static dev.marregui.cdb.CdbType.DOUBLE;
import static dev.marregui.cdb.CdbType.DOUBLE_ARRAY;
import static dev.marregui.cdb.CdbType.JSON;
import static dev.marregui.cdb.CdbType.LONG;
import static dev.marregui.cdb.CdbType.LONG_ARRAY;
import static dev.marregui.cdb.CdbType.SYMBOL;
import static dev.marregui.cdb.CdbType.TIMESTAMP;
import static dev.marregui.cdb.CdbType.UUID;
import static dev.marregui.cdb.CdbType.VARCHAR;
import static java.util.Map.entry;

/** Built-in scalar calls, with the type rules the binder uses and the factories the executor uses. */
public final class ScalarFunctions {

    private static final Definition CEIL = new Definition(1, 1, ScalarFunctions::toDouble,
            (call, now) -> Arithmetic.floorOrCeil(call.args().getFirst(), true, call.type(), now), true, true);
    private static final Argument ARRAY = CdbType::isArray;
    private static final Argument BYTES = type -> type == BINARY;
    private static final Argument DOCUMENT = type -> type == JSON;
    private static final Argument INTEGER = type -> type == LONG;
    // what has a JSON form
    private static final Argument JSON_VALUE = type -> type != BINARY;
    private static final Argument NUMBER = Signatures::isNumeric;
    private static final Argument TEXT = CdbType::isText;
    private static final Argument TEXT_OR_BYTES = type -> type.isText() || type == BINARY;
    private static final Argument TIME = CdbType::isTimestamp;
    // of a function no statement names: a plan is given one in place of an operator, to keep the operator's old answer
    private static final TypeRule UNNAMED = (_, _) -> null;
    private static final Map<String, Definition> DEFINITIONS = Map.ofEntries(
            entry("abs", new Definition(1, 1, ScalarFunctions::numeric,
                    (call, now) -> Arithmetic.abs(call.args().getFirst(), call.type(), now), true, true)),
            entry("round", new Definition(1, 2, ScalarFunctions::round,
                    (call, now) -> Arithmetic.round(call.args(), call.type(), now), true, true)),
            entry("ceil", CEIL),
            entry("ceiling", CEIL),
            entry("floor", new Definition(1, 1, ScalarFunctions::toDouble,
                    (call, now) -> Arithmetic.floorOrCeil(call.args().getFirst(), false, call.type(), now), true,
                    true)),
            // SQL requires two arguments, but the vector factory also accepts a single pre-bound argument.
            entry("coalesce", new Definition(1, Integer.MAX_VALUE, ScalarFunctions::coalesce,
                    (call, now) -> Logic.coalesce(call.args(), call.type(), now), true, true)),
            entry("concat", concat(false)),
            entry("||", concat(true)),
            entry("substring", fixedRowLocal(VARCHAR,
                    (call, now) -> TextFns.substring(call.args(), call.type(), now), false, TEXT, INTEGER, INTEGER)),
            entry("replace", fixedRowLocal(VARCHAR,
                    (call, now) -> TextFns.replace(call.args(), call.type(), now), true, TEXT, TEXT, TEXT)),
            entry("split_part", fixedRowLocal(VARCHAR,
                    (call, now) -> TextFns.splitPart(call.args(), call.type(), now), false, TEXT, TEXT, INTEGER)),
            entry("length", fixedRowLocal(LONG,
                    (call, now) -> TextFns.length(call.args().getFirst(), call.type(), now), true, TEXT_OR_BYTES)),
            // the four fail for an encoding they do not know
            entry("encode", fixedRowLocal(VARCHAR,
                    (call, now) -> BinaryFns.encode(call.args(), call.type(), now), false, BYTES, TEXT)),
            entry("decode", fixedRowLocal(BINARY,
                    (call, now) -> BinaryFns.decode(call.args(), now), false, TEXT, TEXT)),
            entry("convert_from", fixedRowLocal(VARCHAR,
                    (call, now) -> BinaryFns.convertFrom(call.args(), call.type(), now), false, BYTES, TEXT)),
            entry("convert_to", fixedRowLocal(BINARY,
                    (call, now) -> BinaryFns.convertTo(call.args(), now), false, TEXT, TEXT)),
            entry("upper", fixedRowLocal(VARCHAR,
                    (call, now) -> TextFns.changeCase(call.args().getFirst(), true, call.type(), now), true, TEXT)),
            entry("lower", fixedRowLocal(VARCHAR,
                    (call, now) -> TextFns.changeCase(call.args().getFirst(), false, call.type(), now), true, TEXT)),
            entry("to_str", fixedRowLocal(VARCHAR,
                    (call, now) -> TextFns.toStr(call.args(), call.type(), now), false, TIME, TEXT)),
            entry("json_extract", fixedRowLocal(VARCHAR, ScalarFunctions::extract, false, TEXT, TEXT)),
            entry("json_extract_json", fixedRowLocal(JSON, ScalarFunctions::extract, false, TEXT, TEXT)),
            entry("json_type", fixedRowLocal(VARCHAR, ScalarFunctions::inspect, true, TEXT)),
            entry("json_array_length", fixedRowLocal(LONG, ScalarFunctions::inspect, true, TEXT)),
            entry("json_array", new Definition(0, Integer.MAX_VALUE, ScalarFunctions::jsonArray,
                    (call, now) -> JsonFns.construct(call.args(), false, false, now), true, false)),
            entry("json_object", new Definition(0, Integer.MAX_VALUE, ScalarFunctions::jsonObject,
                    (call, now) -> JsonFns.construct(call.args(), true, false, now), true, false)),
            entry(Parser.JSON_OBJECT_ABSENT, new Definition(0, Integer.MAX_VALUE, ScalarFunctions::jsonObject,
                    (call, now) -> JsonFns.construct(call.args(), true, true, now), true, false)),
            entry("json_exists", fixedRowLocal(BOOLEAN,
                    (call, now) -> JsonFns.exists(call.args(), call.type(), now), false, TEXT, TEXT)),
            entry("json_contains", fixedRowLocal(BOOLEAN,
                    (call, now) -> JsonFns.contains(call.args(), now), false, TEXT, DOCUMENT)),
            entry("json_remove", fixedRowLocal(JSON,
                    (call, now) -> JsonFns.edit(call.args(), call.function(), now), false, TEXT, TEXT)),
            // The binder has checked the schema.
            entry("json_schema_errors", fixedRowLocal(JSON,
                    (call, now) -> JsonFns.schemaErrors(call.args(), now), false, TEXT, TEXT)),
            // What the binder wraps a SQL value in where it meets JSON.
            entry("json_scalar", fixedRowLocal(JSON,
                    (call, now) -> JsonFns.scalar(call.args().getFirst(), now), false, JSON_VALUE)),
            entry("json_set", fixedRowLocal(JSON,
                    (call, now) -> JsonFns.edit(call.args(), call.function(), now), false, TEXT, TEXT, JSON_VALUE)),
            entry("json_project", new Definition(2, 3, ScalarFunctions::jsonProject,
                    (call, now) -> JsonFns.project(call.args(), now), true, false)),
            // SQL requires zero arguments. The vector factory reads the statement time independently of its arguments.
            entry("now", new Definition(0, Integer.MAX_VALUE, (name, args) -> {
                if (!args.isEmpty()) {
                    throw Signatures.mismatch(name, args);
                }
                return TIMESTAMP;
            }, (call, now) -> TimeFns.now(call.type(), now), true, true)),
            // Whether dateadd can fail depends on its unit expression, which Functions.cannotFail inspects.
            entry("dateadd", fixedRowLocal(null,
                    (call, now) -> TimeFns.dateAdd(call.args(), false, call.type(), now), false, TEXT, INTEGER,
                    TIME)),
            entry("datediff", fixedRowLocal(LONG,
                    (call, now) -> TimeFns.dateDiff(call.args(), call.type(), now), false, TEXT, TIME, TIME)),
            entry("timestamp_floor", fixedRowLocal(null,
                    (call, now) -> TimeFns.timestampFloor(call.args(), call.type(), now), false, TEXT, TIME)),
            entry("date_trunc", fixedRowLocal(null,
                    (call, now) -> TimeFns.dateTrunc(call.args(), call.type(), now), false, TEXT, TIME)),
            entry("hour", fixedRowLocal(LONG,
                    (call, now) -> TimeFns.hour(call.args().getFirst(), call.type(), now), true, TIME)),
            entry("rnd_symbol", new Definition(1, Integer.MAX_VALUE, ScalarFunctions::rndSymbol,
                    (call, _) -> GeneratorFns.rndSymbol(call.args(), call.type()), false, false)),
            entry("rnd_double", new Definition(0, 0, (_, _) -> DOUBLE,
                    (call, _) -> GeneratorFns.rndDouble(call.type()), false, false)),
            entry("rnd_uuid4", new Definition(0, 0, (_, _) -> UUID,
                    (call, _) -> GeneratorFns.rndUuid4(call.type()), false, false)),
            entry("timestamp_sequence", new Definition(2, 2, ScalarFunctions::timestampSequence,
                    (call, now) -> GeneratorFns.timestampSequence(call.args(), call.type(), now), false, false)),
            entry(Parser.ARRAY_LITERAL, new Definition(0, Integer.MAX_VALUE, ScalarFunctions::arrayLiteral,
                    (call, now) -> ArrayFns.literal(call.args(), call.type(), now), true, true)),
            entry(Parser.ARRAY_ELEMENT, ofElement(
                    (call, now) -> ArrayFns.element(call.args(), call.type(), now), ARRAY, INTEGER)),
            entry(Parser.ARRAY_SLICE, new Definition(2, 3, ScalarFunctions::arraySlice,
                    (call, now) -> ArrayFns.slice(call.args(), call.type(), now), true, true)),
            entry("array_avg", fixedRowLocal(DOUBLE,
                    (call, now) -> ArrayFns.average(call.args().getFirst(), now), true, ARRAY)),
            entry("array_count", fixedRowLocal(LONG,
                    (call, now) -> ArrayFns.count(call.args().getFirst(), now), true, ARRAY)),
            entry("array_cum_sum", fixedRowLocal(null,
                    (call, now) -> ArrayFns.cumulativeSum(call.args().getFirst(), false, now), true, ARRAY)),
            entry("array_max", ofElement(
                    (call, now) -> ArrayFns.minMax(call.args().getFirst(), true, call.type(), now), ARRAY)),
            entry("array_min", ofElement(
                    (call, now) -> ArrayFns.minMax(call.args().getFirst(), false, call.type(), now), ARRAY)),
            entry("array_position", fixedRowLocal(LONG,
                    (call, now) -> ArrayFns.position(call.args(), now), true, ARRAY, NUMBER)),
            entry("array_sum", ofElement(
                    (call, now) -> ArrayFns.sum(call.args().getFirst(), false, call.type(), now), ARRAY)),
            // fails for a dimension other than 1
            entry("dim_length", fixedRowLocal(LONG,
                    (call, now) -> ArrayFns.dimensionLength(call.args(), now), false, ARRAY, INTEGER)),
            // fails for arrays of different lengths
            entry("dot_product", new Definition(2, 2, ScalarFunctions::dotProduct,
                    (call, now) -> ArrayFns.dotProduct(call.args(), false, call.type(), now), true, false)),
            // whether the first three, the shift and the cast can fail, Functions.cannotFail tells from their arguments
            entry("wrapping_add", wrapping(Arithmetic.ADD)),
            entry("wrapping_sub", wrapping(Arithmetic.SUB)),
            entry("wrapping_mul", wrapping(Arithmetic.MUL)),
            // no LONG but NULL leaves the range by its sign
            entry("wrapping_neg", new Definition(1, 1, UNNAMED,
                    (call, now) -> Arithmetic.negate(call.args().getFirst(), call.type(), now), true, true)),
            entry("wrapping_dateadd", new Definition(3, 3, UNNAMED,
                    (call, now) -> TimeFns.dateAdd(call.args(), true, call.type(), now), true, false)),
            entry("wrapping_array_sum", new Definition(1, 1, UNNAMED,
                    (call, now) -> ArrayFns.sum(call.args().getFirst(), true, call.type(), now), true, true)),
            entry("wrapping_array_cum_sum", new Definition(1, 1, UNNAMED,
                    (call, now) -> ArrayFns.cumulativeSum(call.args().getFirst(), true, now), true, true)),
            entry("wrapping_dot_product", new Definition(2, 2, UNNAMED,
                    (call, now) -> ArrayFns.dotProduct(call.args(), true, call.type(), now), true, false)),
            entry("round_half_up", new Definition(1, 1, UNNAMED,
                    (call, now) -> Arithmetic.roundHalfUp(call.args().getFirst(), call.type(), now), true, true)),
            entry("truncating_cast", new Definition(1, 1, UNNAMED,
                    (call, now) -> Cast.truncatingCast(call.args().getFirst(), call.type(), now), true, false))
    );

    private ScalarFunctions() {
    }

    /** Returns null for a name a statement cannot call, and rejects invalid arguments for a registered name. */
    public static CdbType returnType(final String name, final List<CdbType> args) {
        final Definition definition = get(name);
        if (definition == null || definition.type() == UNNAMED) {
            return null;
        }
        if (args.size() < definition.min() || args.size() > definition.max()) {
            throw Signatures.mismatch(name, args);
        }
        return definition.type().resolve(name, args);
    }

    static Definition get(final String name) {
        return DEFINITIONS.get(name);
    }

    @TestOnly
    static Set<String> names() {
        return DEFINITIONS.keySet();
    }

    /** {@code result} null: the last argument's type. */
    private static Definition fixedRowLocal(
            final CdbType result,
            final Compiler compiler,
            final boolean cannotFail,
            final Argument... parameters
    ) {
        return new Definition(parameters.length, parameters.length, (name, args) -> {
            for (int i = 0; i < parameters.length; i++) {
                if (!parameters[i].accepts(args.get(i))) {
                    throw Signatures.mismatch(name, args);
                }
            }
            return result == null ? args.getLast() : result;
        }, compiler, true, cannotFail);
    }

    private static CdbType arrayLiteral(final String name, final List<CdbType> args) {
        if (args.isEmpty()) {
            throw new CdbException("cannot type an empty array; write ARRAY[]::DOUBLE[] or ARRAY[]::LONG[]", -1);
        }
        boolean doubles = false;
        for (final CdbType type : args) {
            if (!Signatures.isNumeric(type)) {
                throw Signatures.mismatch(name, args);
            }
            doubles |= type == DOUBLE;
        }
        return doubles ? DOUBLE_ARRAY : LONG_ARRAY;
    }

    private static CdbType arraySlice(final String name, final List<CdbType> args) {
        if (!args.getFirst().isArray() || args.get(1) != LONG || args.getLast() != LONG) {
            throw Signatures.mismatch(name, args);
        }
        return args.getFirst();
    }

    /** {@code ||} when {@code strict}, NULL for a NULL operand; else {@code concat}, which skips one. */
    private static Definition concat(final boolean strict) {
        return new Definition(1, Integer.MAX_VALUE, ScalarFunctions::concat,
                (call, now) -> call.type() == BINARY ? BinaryFns.concat(call.args(), strict, now)
                        : TextFns.concat(call.args(), strict, call.type(), now), true, true);
    }

    /** BINARY values join as bytes, and with nothing else: their text form joined to a text is no text form. */
    private static CdbType concat(final String name, final List<CdbType> args) {
        if (!args.contains(BINARY)) {
            return VARCHAR;
        }
        if (args.stream().anyMatch(type -> type != BINARY)) {
            throw Signatures.mismatch(name, args);
        }
        return BINARY;
    }

    private static CdbType dotProduct(final String name, final List<CdbType> args) {
        if (!args.getFirst().isArray() || !args.getLast().isArray()) {
            throw Signatures.mismatch(name, args);
        }
        return args.contains(DOUBLE_ARRAY) ? DOUBLE : LONG;
    }

    /** A function of an array, its first argument, whose value is one of its elements or of their type. */
    private static Definition ofElement(final Compiler compiler, final Argument... parameters) {
        final Definition fixed = fixedRowLocal(null, compiler, true, parameters);
        return new Definition(fixed.min(), fixed.max(), (name, args) -> {
            fixed.type().resolve(name, args);
            return Signatures.elementOf(args.getFirst());
        }, compiler, true, true);
    }

    /**
     * Unifies arguments in one type family. Text produces VARCHAR in the mixed-text and SYMBOL-only cases, while
     * all-JSON arguments keep JSON. A timestamp requires other timestamps.
     */
    private static CdbType coalesce(final String name, final List<CdbType> args) {
        if (args.size() < 2) {
            throw Signatures.mismatch(name, args);
        }
        CdbType out = args.getFirst();
        for (int i = 1; i < args.size() && out != null; i++) {
            out = Signatures.unify(out, args.get(i));
        }
        if (out == null) {
            throw Signatures.mismatch(name, args);
        }
        return out.isText() && out != JSON ? VARCHAR : out;
    }

    private static VectorFn extract(final Bound.Call call, final long nowMicros) {
        return JsonFns.extract(call.args(), call.function(), call.type(), nowMicros);
    }

    private static VectorFn inspect(final Bound.Call call, final long nowMicros) {
        return JsonFns.inspect(call.args().getFirst(), call.type(), nowMicros);
    }

    private static CdbType jsonArray(final String name, final List<CdbType> args) {
        if (args.contains(BINARY)) {
            throw Signatures.mismatch(name, args);
        }
        return JSON;
    }

    private static CdbType jsonObject(final String name, final List<CdbType> args) {
        if ((args.size() & 1) != 0 || args.contains(BINARY)) {
            throw Signatures.mismatch(name, args);
        }
        for (int i = 0; i < args.size(); i += 2) {
            final CdbType key = args.get(i);
            if (!key.isText() || key == JSON) {
                throw Signatures.mismatch(name, args);
            }
        }
        return JSON;
    }

    private static CdbType jsonProject(final String name, final List<CdbType> args) {
        for (final CdbType type : args) {
            if (!type.isText()) {
                throw Signatures.mismatch(name, args);
            }
        }
        return JSON;
    }

    private static CdbType numeric(final String name, final List<CdbType> args) {
        final CdbType type = args.getFirst();
        if (!Signatures.isNumeric(type)) {
            throw Signatures.mismatch(name, args);
        }
        return type;
    }

    private static CdbType rndSymbol(final String name, final List<CdbType> args) {
        for (final CdbType type : args) {
            if (!type.isText()) {
                throw Signatures.mismatch(name, args);
            }
        }
        return SYMBOL;
    }

    private static CdbType round(final String name, final List<CdbType> args) {
        if (args.size() == 2 && args.getLast() != LONG) {
            throw Signatures.mismatch(name, args);
        }
        return toDouble(name, args);
    }

    private static CdbType timestampSequence(final String name, final List<CdbType> args) {
        final CdbType start = args.getFirst();
        if (start != TIMESTAMP && start != LONG && !start.isText() || args.getLast() != LONG) {
            throw Signatures.mismatch(name, args);
        }
        return TIMESTAMP;
    }

    /** Checks the first argument; returns DOUBLE even for a LONG input, as in QuestDB. */
    private static CdbType toDouble(final String name, final List<CdbType> args) {
        numeric(name, args);
        return DOUBLE;
    }

    /** The arithmetic operator {@code op} with the result it gave before it failed out of range. */
    private static Definition wrapping(final int op) {
        return new Definition(2, 2, UNNAMED, (call, now) -> Arithmetic.binary(op | Arithmetic.WRAPS, call.args(),
                call.type(), now), true, false);
    }

    /**
     * A function's arity bounds, type rule and vector factory, and two flags the planner trusts without checking.
     * {@code rowLocal}: the value at a row depends only on that row and the statement, so the rows may be computed
     * in any split and order ({@link Functions#rowLocal}). A random value, a row number or state kept across pages is
     * not. Marked true by mistake, the planner splits a scan's rows into frames run apart and evaluates the function
     * in each, so a {@code timestamp_sequence} counts its rows per frame instead of per result; false by mistake
     * costs only speed. {@code cannotFail}: neither the call's compilation nor any row can make it fail where its
     * arguments do not ({@link Functions#cannotFail}). Marked true by mistake, a filter term with it is moved below
     * a join ({@code Pushdown}), and a statement that succeeds fails on a row it would never have evaluated, or a scan
     * drops a row whose error the statement should give ({@code RuntimeBound}); false by mistake costs only speed.
     * Every name is classified for both in {@code ScalarFunctionsFlagsTest} and {@code FunctionsCannotFailTest}, so a
     * new entry or a swapped pair fails there.
     */
    record Definition(int min, int max, TypeRule type, Compiler compiler, boolean rowLocal, boolean cannotFail) {
    }

    private interface Argument {
        boolean accepts(CdbType type);
    }

    interface Compiler {
        VectorFn compile(Bound.Call call, long nowMicros);
    }

    interface TypeRule {
        CdbType resolve(String name, List<CdbType> args);
    }
}
