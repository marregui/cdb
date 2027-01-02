package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import dev.marregui.cdb.CdbType;

/// Test helper: draws random expressions and tests over the columns in scope, in both dialects.
final class SqlExpressions {

    private static final List<String> ADD_UNITS = List.of("s", "m", "h", "d", "w", "M", "y");
    private static final List<String> COMPARISONS = List.of("=", "=", "!=", "<>", "<", "<=", ">", ">=",
            "IS DISTINCT FROM", "IS NOT DISTINCT FROM");
    private static final List<String> FIXED_UNITS = List.of("s", "m", "h", "d", "w");
    private static final List<String> FLOOR_UNITS = List.of("s", "m", "h", "d", "w", "M", "y");
    private static final List<String> PATHS = List.of(".k", ".m", ".o", ".o.x", ".a", ".a[0]", ".a[2]", ".zz", ".zz.y");
    private static final List<String> PATTERNS = List.of("a%", "%b%", "_", "%", "c_", "%'%", "É", "B", "");
    private static final List<String> STEPS = List.of("k", "m", "o", "a", "zz", "0", "1");
    private static final List<String> TEXTS = List.of("a", "b", "B", "cc", "", "it's", "é", "zz");
    // a LONG may grow this far before an expression over it stops, so neither engine overflows, not even in a sum of
    // every pair of rows of three tables
    private static final double WHOLE_LIMIT = 1e12;

    private final TwoSeedRandom random;
    private long baseMicros;

    SqlExpressions(final TwoSeedRandom random) {
        this.random = random;
    }

    /// Instants are drawn from the days of the tables that start at `micros`.
    void baseMicros(final long micros) {
        baseMicros = micros;
    }

    /// A value read out of the array `x`: an element, a length, a fold or the text; or an array made of its elements.
    SqlExpr array(final SqlExpr x, final List<SqlExpr> scope) {
        if (random.nextBoolean()) {
            return arrayRead(x, scope);
        }
        final int roll = random.nextInt(6);
        if (roll < 2) {
            final int low = random.between(1, 4);
            return SqlDialects.slice(x, low, roll == 0 ? -1 : low + random.nextInt(4));
        }
        if (roll == 2) {
            return x.bits() == SqlExpr.ANY_BITS ? x : SqlDialects.runningSum(x);
        }
        if (roll == 3) {
            return SqlDialects.arrayCast(x);
        }
        final char operator = "+-*/".charAt(random.nextInt(4));
        // a plain column: the reference fails with an internal error on a lambda that reads an aggregate of the query
        final SqlExpr number = random.nextBoolean()
                ? column(scope, s -> s.isNumber() && s.ref().indexOf('(') < 0)
                : null;
        final SqlExpr scalar = number == null ? SqlDialects.number((long) random.between(-3, 4)) : number;
        final SqlExpr result = roll == 4 ? SqlDialects.arrayArithmetic(operator, x, scalar, random.nextBoolean())
                : SqlDialects.arrayArithmetic(operator, x);
        // a divisor with any fraction can be near zero
        final boolean unbounded = operator == '/'
                && (scalar.bits() == SqlExpr.ANY_BITS || x.bits() == SqlExpr.ANY_BITS);
        return result.bound() > WHOLE_LIMIT || unbounded ? x : result;
    }

    /// A scalar read out of the array `x`, at an index `scope` may give.
    SqlExpr arrayRead(final SqlExpr x, final List<SqlExpr> scope) {
        final boolean folds = x.bits() != SqlExpr.ANY_BITS;
        return switch (random.nextInt(10)) {
            case 0, 1 -> SqlDialects.element(x, SqlDialects.number((long) random.between(-1, SqlTables.ELEMENTS + 1)));
            case 2 -> {
                final SqlExpr index = column(scope, i -> i.type() == CdbType.LONG);
                yield SqlDialects.element(x, index == null ? SqlDialects.number(1L) : index);
            }
            case 3 -> SqlDialects.arrayLength(x, random.nextBoolean());
            case 4 -> SqlDialects.arrayBest(x, random.nextBoolean());
            case 5 -> SqlDialects.position(x, SqlDialects.number((long) random.between(-1, 3)));
            case 6 -> folds ? SqlDialects.arraySum(x) : SqlDialects.arrayLength(x, true);
            case 7 -> folds ? SqlDialects.arrayAverage(x) : SqlDialects.arrayLength(x, false);
            case 8 -> folds ? SqlDialects.dotProduct(x) : SqlDialects.arrayBest(x, true);
            // beyond these the engines write a number in different forms
            default -> folds && x.bits() <= SqlTables.DOUBLE_BITS && x.bound() < SqlTables.LONG_BOUND
                    ? SqlDialects.arrayText(x) : SqlDialects.arrayBest(x, false);
        };
    }

    /// A column of `scope` that passes `test`, or null when none does.
    SqlExpr column(final List<SqlExpr> scope, final Predicate<SqlExpr> test) {
        final List<SqlExpr> matching = scope.stream().filter(test).toList();
        return matching.isEmpty() ? null : matching.get(random.nextInt(matching.size()));
    }

    /// A constant of the type of `x` that rows of the tables hold.
    SqlExpr constant(final SqlExpr x) {
        return switch (x.type()) {
            case LONG -> SqlDialects.number((long) random.between(-3, 10));
            case DOUBLE -> random.percent(30) ? SqlDialects.number((long) random.between(-2, 5))
                    : SqlDialects.number(random.between(-20, 40) / 8.0);
            case TIMESTAMP -> {
                final long micros = baseMicros
                        + random.between(-2, SqlTables.DAYS * 48 + 2) * 30 * SqlTables.MINUTE_MICROS;
                yield SqlDialects.time(SqlTables.instant(micros) + "::TIMESTAMP", micros + "::BIGINT");
            }
            case BOOLEAN -> {
                final String word = random.percent(20) ? "NULL::BOOLEAN" : String.valueOf(random.nextBoolean());
                yield SqlDialects.bool(word, word);
            }
            case UUID -> SqlDialects.uuid(SqlTables.uuid(random), true);
            case DOUBLE_ARRAY, LONG_ARRAY -> SqlDialects.array(x.type(), SqlTables.array(random, x.type()));
            default -> {
                final String quoted = SqlTables.quoted(TEXTS.get(random.nextInt(TEXTS.size())));
                yield SqlDialects.text(quoted, quoted);
            }
        };
    }

    /// A value read out of a document of `scope`, of any type; null when there is no document.
    SqlExpr jsonRead(final List<SqlExpr> scope) {
        final SqlExpr document = column(scope, x -> x.type() == CdbType.JSON);
        if (document == null) {
            return null;
        }
        final String path = PATHS.get(random.nextInt(PATHS.size()));
        return switch (random.nextInt(10)) {
            case 0, 1 -> SqlDialects.jsonStep(document, step(), true);
            case 2 -> SqlDialects.jsonStep(SqlDialects.jsonStep(document, step(), false), step(), true);
            case 3 -> SqlDialects.jsonStep(document, step(), false);
            case 4 -> SqlDialects.jsonValue(document, path, true);
            case 5 -> SqlDialects.jsonType(random.nextBoolean() ? document
                    : SqlDialects.jsonValue(document, path, false));
            case 6 -> SqlDialects.jsonLength(random.nextBoolean() ? document
                    : SqlDialects.jsonValue(document, path, false));
            case 7 -> SqlDialects.jsonExists(document, path);
            default -> SqlDialects.parsed(SqlDialects.jsonValue(document, path, true), random.nextBoolean());
        };
    }

    /// A test over `scope`, at most `depth` operators deep.
    SqlExpr test(final List<SqlExpr> scope, final int depth) {
        if (depth > 0 && random.percent(45)) {
            return switch (random.nextInt(5)) {
                case 0 -> SqlDialects.not(test(scope, depth - 1));
                case 1, 2 -> SqlDialects.and(test(scope, depth - 1), test(scope, depth - 1), true);
                default -> SqlDialects.and(test(scope, depth - 1), test(scope, depth - 1), false);
            };
        }
        final SqlExpr x = random.percent(70) ? pick(scope) : value(scope, 1);
        if (x == null || x.type() == CdbType.JSON) {
            final SqlExpr read = jsonRead(scope);
            return read == null ? SqlDialects.compare("=", SqlDialects.number(1L), SqlDialects.number(1L))
                    : testOf(read, scope);
        }
        return testOf(x.type().isArray() && random.nextBoolean() ? arrayRead(x, scope) : x, scope);
    }

    /// A test of `x` against constants, or against another value of `scope`.
    SqlExpr testOf(final SqlExpr x, final List<SqlExpr> scope) {
        final boolean negated = random.percent(35);
        if (random.percent(12)) {
            return SqlDialects.isNull(x, negated);
        }
        if (x.type() == CdbType.JSON) {
            return SqlDialects.isNull(x, negated);
        }
        if (x.type() == CdbType.BOOLEAN) {
            final SqlExpr other = random.nextBoolean() ? column(scope, x::pairsWith) : null;
            return switch (random.nextInt(6)) {
                case 0, 1 -> SqlDialects.not(x);
                case 2 -> SqlDialects.compare(negated ? "!=" : "=", x, other == null ? constant(x) : other);
                case 3 -> SqlDialects.inList(x, List.of(constant(x), constant(x)), negated);
                default -> x;
            };
        }
        if (x.type().isArray()) {
            final SqlExpr other = random.nextBoolean() ? column(scope, x::pairsWith) : null;
            return SqlDialects.compare(negated ? "<>" : "=", x, other == null ? constant(x) : other);
        }
        final int roll = random.nextInt(100);
        if (roll < 15) {
            final List<SqlExpr> list = new ArrayList<>();
            for (int i = random.between(1, 4); i > 0; i--) {
                list.add(compared(x));
            }
            return SqlDialects.inList(x, list, negated);
        }
        if (roll < 27) {
            return SqlDialects.between(x, compared(x), compared(x), random.percent(30), negated);
        }
        if (roll < 45 && x.isText()) {
            return SqlDialects.like(x, PATTERNS.get(random.nextInt(PATTERNS.size())), random.percent(40), negated);
        }
        if (roll < 45 && x.type() == CdbType.TIMESTAMP) {
            return interval(x);
        }
        final SqlExpr other = random.percent(25) ? column(scope, x::pairsWith) : null;
        return SqlDialects.compare(COMPARISONS.get(random.nextInt(COMPARISONS.size())), x,
                other == null ? compared(x) : other);
    }

    /// Any value over `scope`, at most `depth` operators deep; a plain column when `depth` is 0.
    SqlExpr value(final List<SqlExpr> scope, final int depth) {
        final SqlExpr x = pick(scope);
        if (depth == 0 || random.percent(45)) {
            return x;
        }
        if (x.type() == CdbType.JSON || random.percent(4)) {
            final SqlExpr read = jsonRead(scope);
            return read == null ? x : read;
        }
        if (random.percent(8)) {
            final SqlExpr other = random.percent(30) ? null : sameKind(x, scope);
            return SqlDialects.caseWhen(test(scope, 0), x, other);
        }
        if (random.percent(8)) {
            return SqlDialects.coalesce(x, sameKind(x, scope));
        }
        return switch (x.type()) {
            case LONG, DOUBLE -> number(x, scope, depth);
            case SYMBOL, VARCHAR -> text(x, scope);
            case TIMESTAMP -> time(x, scope);
            case UUID -> SqlDialects.toText(x);
            case DOUBLE_ARRAY, LONG_ARRAY -> array(x, scope);
            default -> test(scope, 0);
        };
    }

    // a constant `x` is compared with: beside a UUID, a plain text reads as one
    private SqlExpr compared(final SqlExpr x) {
        return x.type() == CdbType.UUID && random.nextBoolean() ? SqlDialects.uuid(SqlTables.uuid(random), false)
                : constant(x);
    }

    private SqlExpr interval(final SqlExpr x) {
        final long day = Math.floorDiv(baseMicros, SqlTables.DAY_MICROS) + random.between(-1, SqlTables.DAYS);
        final String date = SqlTables.instant(day * SqlTables.DAY_MICROS).substring(1, 11);
        if (random.nextBoolean()) {
            return SqlDialects.inInterval(x, date, day * SqlTables.DAY_MICROS, (day + 1) * SqlTables.DAY_MICROS);
        }
        final int hour = random.nextInt(24);
        final long from = day * SqlTables.DAY_MICROS + hour * SqlTables.HOUR_MICROS;
        return SqlDialects.inInterval(x, date + (hour < 10 ? "T0" : "T") + hour, from, from + SqlTables.HOUR_MICROS);
    }

    private SqlExpr number(final SqlExpr x, final List<SqlExpr> scope, final int depth) {
        final int roll = random.nextInt(12);
        if (roll < 5) {
            final SqlExpr other = random.nextBoolean() ? constant(x) : depth > 1 && random.nextBoolean()
                    ? sameKind(x, scope) : column(scope, SqlExpr::isNumber);
            final char operator = "+-*/%".charAt(random.nextInt(5));
            final SqlExpr result = SqlDialects.arithmetic(operator, x, other);
            // a divisor with any fraction can be near zero
            final boolean unbounded = operator == '/' && other.bits() == SqlExpr.ANY_BITS;
            return result.bound() > WHOLE_LIMIT || unbounded ? x : result;
        }
        return switch (roll) {
            case 5 -> SqlDialects.abs(x);
            case 6 -> SqlDialects.minus(x);
            case 7 -> SqlDialects.floor(x, random.nextBoolean());
            case 8 -> x.bits() == SqlExpr.ANY_BITS ? x : SqlDialects.round(x);
            case 9 -> x.bits() < 0 || x.bits() > SqlTables.DOUBLE_BITS ? x
                    : SqlDialects.round(x, random.between(-1, 3));
            case 10 -> x.type() == CdbType.LONG ? SqlDialects.toText(x) : SqlDialects.toLong(x);
            default -> x.type() == CdbType.LONG ? SqlDialects.toDouble(x) : x;
        };
    }

    private SqlExpr pick(final List<SqlExpr> scope) {
        return scope.get(random.nextInt(scope.size()));
    }

    private SqlExpr sameKind(final SqlExpr x, final List<SqlExpr> scope) {
        final SqlExpr other = random.nextBoolean() ? column(scope, x::pairsWith) : null;
        return other != null || x.type() == CdbType.JSON ? other : constant(x);
    }

    private String step() {
        return STEPS.get(random.nextInt(STEPS.size()));
    }

    private SqlExpr text(final SqlExpr x, final List<SqlExpr> scope) {
        return switch (random.nextInt(7)) {
            case 0 -> SqlDialects.changeCase(x, random.nextBoolean());
            case 1 -> SqlDialects.substring(x, random.between(1, 3), random.nextInt(4));
            case 2 -> SqlDialects.replace(x, random.nextBoolean() ? "a" : "c", random.nextBoolean() ? "" : "bb");
            case 3 -> SqlDialects.splitPart(x, random.nextBoolean() ? "," : " ",
                    random.nextBoolean() ? random.between(1, 3) : random.between(-3, -1));
            case 4 -> SqlDialects.length(x);
            default -> SqlDialects.concat(x, sameKind(x, scope), random.percent(25));
        };
    }

    private SqlExpr time(final SqlExpr x, final List<SqlExpr> scope) {
        return switch (random.nextInt(8)) {
            case 0 -> SqlDialects.hour(x);
            case 1 -> SqlDialects.dateTrunc(random.nextInt(8), x);
            case 2, 3 -> {
                final String unit = FLOOR_UNITS.get(random.nextInt(FLOOR_UNITS.size()));
                yield SqlDialects.timestampFloor("smhd".contains(unit) ? random.between(1, 15) : 1, unit, x);
            }
            case 4 -> SqlDialects.dateAdd(ADD_UNITS.get(random.nextInt(ADD_UNITS.size())), random.between(-3, 3), x);
            case 5 -> SqlDialects.dateDiff(FIXED_UNITS.get(random.nextInt(FIXED_UNITS.size())), x,
                    sameKind(x, scope));
            case 6 -> SqlDialects.toMinuteText(x);
            default -> SqlDialects.since(x, sameKind(x, scope));
        };
    }
}
