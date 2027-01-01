package dev.marregui.cdb.internal.expr;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The aggregates. An entry is named as SQL names it, in capitals, and holds the type rule the binder uses and what can
 * make the aggregate fail. Its accumulator is its case in {@code Aggregates.create}, a package above this one: that
 * switch has no default, so an entry without an accumulator does not compile.
 */
public enum Aggregate {
    COUNT(Signatures::count, (_, out) -> isNumberOrTime(out) ? Failure.NEVER : Failure.ANY),
    COUNT_DISTINCT(Signatures::count),
    SUM((name, args) -> Signatures.numeric(name, args, 1), Aggregate::sumFailure),
    AVG(Aggregate::toDouble,
            (in, out) -> isNumberOrTime(in) && isNumberOrTime(out) ? Failure.NEVER : Failure.ANY),
    MIN(Aggregate::minMax, Aggregate::minMaxFailure),
    MAX(Aggregate::minMax, Aggregate::minMaxFailure),
    FIRST(Aggregate::same, Aggregate::keptFailure),
    LAST(Aggregate::same, Aggregate::keptFailure),
    APPROX_PERCENTILE(Aggregate::approxPercentile),
    APPROX_MEDIAN(Aggregate::toDouble),
    PERCENTILE_DISC(Aggregate::percentileDisc),
    PERCENTILE_CONT(Aggregate::percentileCont),
    STDDEV(Aggregate::toDouble),
    STDDEV_SAMP(Aggregate::toDouble),
    STDDEV_POP(Aggregate::toDouble),
    VARIANCE(Aggregate::toDouble),
    VAR_SAMP(Aggregate::toDouble),
    VAR_POP(Aggregate::toDouble),
    JSON_ARRAY_AGG(Aggregate::jsonArray),
    JSON_OBJECT_AGG(Aggregate::jsonObject),
    ARRAY_ELEM_SUM(Aggregate::array),
    ARRAY_ELEM_AVG((name, args) -> {
        array(name, args);
        return CdbType.DOUBLE_ARRAY;
    }),
    ARRAY_ELEM_MIN(Aggregate::array),
    ARRAY_ELEM_MAX(Aggregate::array);

    private static final Map<String, Aggregate> BY_NAME = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(Aggregate::sqlName, Function.identity()));

    private final FailureRule failure;
    private final String sqlName = name().toLowerCase(Locale.ROOT);
    private final ScalarFunctions.TypeRule type;

    /** An aggregate that may fail on its constants, its distinct values or its type. */
    Aggregate(final ScalarFunctions.TypeRule type) {
        this(type, (_, _) -> Failure.ANY);
    }

    Aggregate(final ScalarFunctions.TypeRule type, final FailureRule failure) {
        this.type = type;
        this.failure = failure;
    }

    /** The aggregate SQL calls {@code name}, or null. */
    public static Aggregate of(final String name) {
        return BY_NAME.get(name);
    }

    /**
     * What can make this aggregate fail, not DISTINCT and its argument aside, over one argument of {@code in}, null
     * for none, when its result is written as {@code out}.
     */
    public Failure failure(final CdbType in, final CdbType out) {
        return failure.of(in, out);
    }

    public String sqlName() {
        return sqlName;
    }

    CdbType returnType(final List<CdbType> args) {
        return type.resolve(sqlName, args);
    }

    private static CdbType approxPercentile(final String name, final List<CdbType> args) {
        if (args.size() < 2 || args.size() > 3) {
            throw Signatures.mismatch(name, args);
        }
        Signatures.numeric(name, args, args.size());
        return CdbType.DOUBLE;
    }

    private static CdbType array(final String name, final List<CdbType> args) {
        final CdbType in = same(name, args);
        if (!in.isArray()) {
            throw Signatures.mismatch(name, args);
        }
        return in;
    }

    private static boolean isNumberOrTime(final CdbType type) {
        return type != null && (Signatures.isNumeric(type) || type.isTimestamp());
    }

    /** Any value JSON has a form for, which BINARY has none of: {@code encode} chooses one. */
    private static CdbType jsonArray(final String name, final List<CdbType> args) {
        if (same(name, args) == CdbType.BINARY) {
            throw Signatures.mismatch(name, args);
        }
        return CdbType.JSON;
    }

    /** A member's name, a text as {@code json_object} takes it, and its value, as {@link #jsonArray} takes it. */
    private static CdbType jsonObject(final String name, final List<CdbType> args) {
        Signatures.expect(name, args, 2);
        if (!Signatures.isSqlText(args.getFirst()) || args.getLast() == CdbType.BINARY) {
            throw Signatures.mismatch(name, args);
        }
        return CdbType.JSON;
    }

    /** A value of the argument is written as its own type, or a text as a text, without a conversion that can fail. */
    private static Failure keptFailure(final CdbType in, final CdbType out) {
        return in != null && (in == out || in.isText() && out.isText()) ? Failure.NEVER : Failure.ANY;
    }

    /** QuestDB's {@code min} and {@code max} of text are STRING, of SYMBOL too. */
    private static CdbType minMax(final String name, final List<CdbType> args) {
        final CdbType in = same(name, args);
        if (!isOrdered(in)) {
            throw Signatures.mismatch(name, args);
        }
        return in.isText() ? CdbType.VARCHAR : in;
    }

    private static Failure minMaxFailure(final CdbType in, final CdbType out) {
        return in != null && isOrdered(in) ? keptFailure(in, out) : Failure.ANY;
    }

    private static boolean isOrdered(final CdbType type) {
        return type != CdbType.BOOLEAN && Vector.isKeyType(type);
    }

    /** QuestDB's {@code percentile_cont(x, p)} is DOUBLE over a LONG, DOUBLE or TIMESTAMP {@code x}. */
    private static CdbType percentileCont(final String name, final List<CdbType> args) {
        Signatures.expect(name, args, 2);
        if (!isNumberOrTime(args.getFirst()) || !Signatures.isNumeric(args.getLast())) {
            throw Signatures.mismatch(name, args);
        }
        return CdbType.DOUBLE;
    }

    /** The corpus writes {@code percentile_disc(x, p)}: the type of {@code x}. */
    private static CdbType percentileDisc(final String name, final List<CdbType> args) {
        Signatures.numeric(name, args, 2);
        return args.getFirst();
    }

    private static CdbType same(final String name, final List<CdbType> args) {
        return Signatures.unary(name, args, null);
    }

    /** A sum of LONGs or times is exact, and fails when it leaves the range of a LONG. */
    private static Failure sumFailure(final CdbType in, final CdbType out) {
        if (!isNumberOrTime(in) || !isNumberOrTime(out)) {
            return Failure.ANY;
        }
        return in == CdbType.DOUBLE ? Failure.NEVER : Failure.ON_TOTAL;
    }

    private static CdbType toDouble(final String name, final List<CdbType> args) {
        return Signatures.numericTo(name, args, CdbType.DOUBLE);
    }

    /** What can make an aggregate fail. */
    public enum Failure {
        /** Nothing: it is created, adds any row and writes its value. */
        NEVER,
        /** Its total alone: over the same rows it fails or answers alike. */
        ON_TOTAL,
        /** Its constants, its distinct values, its type or a value. */
        ANY
    }

    private interface FailureRule {
        Failure of(CdbType in, CdbType out);
    }
}
