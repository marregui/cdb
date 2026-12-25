package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.stream.Collectors;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;

/// Test helper: every SQL form the generated statements use, written for cdb and for the reference engine. Where
/// the two differ by design, the one method here that writes the form quotes the sentence of `docs/cdb-sql.md` that
/// states cdb's rule and translates it. Every test it answers is true or false on the reference too, never NULL.
final class SqlDialects {

    /// cdb writes the shorter unit names, the reference the whole ones.
    private static final List<String> TRUNC_UNITS =
            List.of("second", "minute", "hour", "day", "week", "month", "quarter", "year");
    private static final long DAY_MICROS = SqlTables.DAY_MICROS;
    // 1970-01-01 was a Thursday; the week it is in started three days before
    private static final long MONDAY_SHIFT_MICROS = 3 * DAY_MICROS;

    private SqlDialects() {
    }

    /// "the distance from zero, in the type of `x`"
    static SqlExpr abs(final SqlExpr x) {
        return SqlExpr.number(x.type(), "abs(" + x.cdb() + ')', "abs(" + x.ref() + ')', x.bound(), x.bits());
    }

    static SqlExpr and(final SqlExpr a, final SqlExpr b, final boolean both) {
        final String word = both ? " AND " : " OR ";
        return bool('(' + a.cdb() + word + b.cdb() + ')', '(' + a.ref() + word + b.ref() + ')');
    }

    /// `+`, `-`, `*`, `/` or `%` of two numbers. "`LONG` with `LONG` stays `LONG`: `7 / 2` is `3`" is the reference's
    /// `//`, and "Division by zero gives `NULL`" needs `nullif`.
    static SqlExpr arithmetic(final char operator, final SqlExpr a, final SqlExpr b) {
        final boolean whole = a.type() == CdbType.LONG && b.type() == CdbType.LONG;
        final boolean divides = operator == '/' || operator == '%';
        final String right = divides ? "nullif(" + b.ref() + ", 0)" : b.ref();
        final String symbol = operator == '/' && whole ? "//" : String.valueOf(operator);
        final int widest = Math.max(a.bits(), b.bits());
        final boolean lossy = a.bits() == SqlExpr.ANY_BITS || b.bits() == SqlExpr.ANY_BITS;
        final double bound = switch (operator) {
            case '+', '-' -> a.bound() + b.bound();
            case '*' -> a.bound() * b.bound();
            // a divisor is at least the smallest fraction it can hold
            case '/' -> whole ? a.bound() : a.bound() * Math.scalb(1.0, Math.max(0, b.bits()));
            default -> a.bound();
        };
        final int bits = whole ? 0 : lossy || operator == '/' ? SqlExpr.ANY_BITS
                : operator == '*' ? a.bits() + b.bits() : widest;
        return SqlExpr.number(whole ? CdbType.LONG : CdbType.DOUBLE,
                '(' + a.cdb() + ' ' + operator + ' ' + b.cdb() + ')',
                '(' + a.ref() + ' ' + symbol + ' ' + right + ')', bound, bits);
    }

    /// The array `text` writes, `[1.5,null]`: a LONG[] as the constructor, a DOUBLE[] as the cast of its text.
    static SqlExpr array(final CdbType type, final String text) {
        final boolean whole = type == CdbType.LONG_ARRAY;
        return SqlExpr.number(type, whole ? "ARRAY" + text + "::LONG[]" : quotedArray(text),
                '(' + text + (whole ? "::BIGINT[])" : "::DOUBLE[])"), SqlTables.ELEMENT_BOUND,
                whole ? 0 : SqlTables.DOUBLE_BITS);
    }

    /// `+`, `-`, `*` or `/` of `x` with itself turned round one operator: two arrays of one length.
    static SqlExpr arrayArithmetic(final char operator, final SqlExpr x) {
        final SqlExpr element = element(x, "e");
        final SqlExpr result = arithmetic(operator, element, arithmetic('+', element, number(1L)));
        return arrayOf(result, '(' + x.cdb() + ' ' + operator + " (" + x.cdb() + " + 1))", x);
    }

    /// `+`, `-`, `*` or `/` of every element of `x` with `y`, or of `y` with every element.
    static SqlExpr arrayArithmetic(final char operator, final SqlExpr x, final SqlExpr y, final boolean turned) {
        final SqlExpr element = element(x, "e");
        return turned
                ? arrayOf(arithmetic(operator, y, element), '(' + y.cdb() + ' ' + operator + ' ' + x.cdb() + ')', x)
                : arrayOf(arithmetic(operator, element, y), '(' + x.cdb() + ' ' + operator + ' ' + y.cdb() + ')', x);
    }

    /// `array_avg`, over the elements that are not NULL.
    static SqlExpr arrayAverage(final SqlExpr x) {
        return SqlExpr.number(CdbType.DOUBLE, "array_avg(" + x.cdb() + ')', "(list_sum(" + x.ref()
                + ")::DOUBLE / nullif(" + countOf(x) + ", 0))", x.bound(), SqlExpr.ANY_BITS);
    }

    /// `array_min` or `array_max`.
    static SqlExpr arrayBest(final SqlExpr x, final boolean max) {
        final String name = max ? "max(" : "min(";
        return SqlExpr.number(elementType(x), "array_" + name + x.cdb() + ')', "list_" + name + x.ref() + ')',
                x.bound(), x.bits());
    }

    /// A LONG[] as a DOUBLE[], or a DOUBLE[] as a LONG[]: "the fraction is cut, not rounded".
    static SqlExpr arrayCast(final SqlExpr x) {
        return x.type() == CdbType.LONG_ARRAY
                ? SqlExpr.number(CdbType.DOUBLE_ARRAY, x.cdb() + "::DOUBLE[]", '(' + x.ref() + "::DOUBLE[])",
                        x.bound(), 0)
                : SqlExpr.number(CdbType.LONG_ARRAY, x.cdb() + "::LONG[]",
                        "list_transform(" + x.ref() + ", lambda e: trunc(e)::BIGINT)", x.bound(), 0);
    }

    /// `array_count`, the elements that are not NULL, or `dim_length`, all of them.
    static SqlExpr arrayLength(final SqlExpr x, final boolean counted) {
        return counted ? whole("array_count(" + x.cdb() + ')', countOf(x), SqlTables.ELEMENTS)
                : whole("dim_length(" + x.cdb() + ", 1)", "len(" + x.ref() + ")::BIGINT", SqlTables.ELEMENTS);
    }

    /// `array_sum`: 0 for an array without a value, NULL for NULL.
    static SqlExpr arraySum(final SqlExpr x) {
        return SqlExpr.number(elementType(x), "array_sum(" + x.cdb() + ')', sumOf(x, x.ref()),
                x.bound() * SqlTables.ELEMENTS, x.bits());
    }

    /// `x::VARCHAR`: `[1.5,null]`.
    static SqlExpr arrayText(final SqlExpr x) {
        return text(x.cdb() + "::VARCHAR", "(CASE WHEN " + x.ref() + " IS NOT NULL THEN '[' || array_to_string("
                + "list_transform(" + x.ref() + ", lambda e: coalesce(e::VARCHAR, 'null')), ',') || ']' END)");
    }

    /// "`BETWEEN` accepts its bounds in either order".
    static SqlExpr between(final SqlExpr x, final SqlExpr a, final SqlExpr b, final boolean negated) {
        final String range = "coalesce(" + x.ref() + " BETWEEN least(" + a.ref() + ", " + b.ref() + ") AND greatest("
                + a.ref() + ", " + b.ref() + ") AND " + a.ref() + " IS NOT NULL AND " + b.ref()
                + " IS NOT NULL, false)";
        return negatable('(' + x.cdb() + (negated ? " NOT BETWEEN " : " BETWEEN ") + a.cdb() + " AND " + b.cdb() + ')',
                range, negated);
    }

    static SqlExpr bool(final String cdb, final String ref) {
        return SqlExpr.of(CdbType.BOOLEAN, cdb, ref);
    }

    /// `CASE WHEN test THEN a ELSE b END`, or without `ELSE` for a null `b`: "A `BOOLEAN` has no `NULL`", so a BOOLEAN
    /// that no branch answers is false.
    static SqlExpr caseWhen(final SqlExpr test, final SqlExpr a, final SqlExpr b) {
        final String cdbElse = b == null ? "" : " ELSE " + b.cdb();
        final String refElse = b == null ? "" : " ELSE " + b.ref();
        final String ref = "(CASE WHEN " + test.ref() + " THEN " + a.ref() + refElse + " END)";
        return unify(a, b == null ? a : b, "(CASE WHEN " + test.cdb() + " THEN " + a.cdb() + cdbElse + " END)",
                a.type() == CdbType.BOOLEAN ? missingIsFalse(ref) : ref);
    }

    /// `upper` or `lower`.
    static SqlExpr changeCase(final SqlExpr x, final boolean up) {
        final String name = up ? "upper(" : "lower(";
        return text(name + x.cdb() + ')', name + x.ref() + ')');
    }

    static SqlExpr coalesce(final SqlExpr a, final SqlExpr b) {
        return unify(a, b, "coalesce(" + a.cdb() + ", " + b.cdb() + ')', "coalesce(" + a.ref() + ", " + b.ref() + ')');
    }

    /// "A test is always true or false, never `NULL`", "So the opposite test is true there" and "`NULL` equals `NULL`":
    /// `=` and `!=` are the reference's `IS [NOT] DISTINCT FROM`, and an ordering test of a NULL is false, or true for
    /// `<=` and `>=` of two of them.
    static SqlExpr compare(final String operator, final SqlExpr a, final SqlExpr b) {
        final String ref = switch (operator) {
            case "=" -> a.ref() + " IS NOT DISTINCT FROM " + b.ref();
            case "!=", "<>" -> a.ref() + " IS DISTINCT FROM " + b.ref();
            case "<", ">" -> "coalesce(" + a.ref() + ' ' + operator + ' ' + b.ref() + ", false)";
            default -> "coalesce(" + a.ref() + ' ' + operator + ' ' + b.ref() + ", " + a.ref() + " IS NULL AND "
                    + b.ref() + " IS NULL)";
        };
        return bool('(' + a.cdb() + ' ' + operator + ' ' + b.cdb() + ')', '(' + ref + ')');
    }

    /// "`||` reads `NULL` as an empty text", as the reference's `concat` does.
    static SqlExpr concat(final SqlExpr a, final SqlExpr b) {
        return text('(' + a.cdb() + " || " + b.cdb() + ')', "concat(" + a.ref() + ", " + b.ref() + ')');
    }

    /// `dateadd`: "a month added never spills over" on either engine.
    static SqlExpr dateAdd(final String unit, final long count, final SqlExpr ts) {
        final String ref = switch (unit) {
            case "M" -> epoch("make_timestamp(" + ts.ref() + ") + to_months(" + count + ')');
            case "y" -> epoch("make_timestamp(" + ts.ref() + ") + to_years(" + count + ')');
            default -> '(' + ts.ref() + " + " + count * unitMicros(unit) + ')';
        };
        return time("dateadd('" + unit + "', " + count + ", " + ts.cdb() + ')', ref);
    }

    /// `datediff` answers "the whole units between two instants", never a negative number.
    static SqlExpr dateDiff(final String unit, final SqlExpr a, final SqlExpr b) {
        return whole("datediff('" + unit + "', " + a.cdb() + ", " + b.cdb() + ')',
                "(abs(" + b.ref() + " - " + a.ref() + ") // " + unitMicros(unit) + ')', 1e13);
    }

    static SqlExpr dateTrunc(final int unit, final SqlExpr ts) {
        final String name = '\'' + TRUNC_UNITS.get(unit % TRUNC_UNITS.size()) + '\'';
        return time("date_trunc(" + name + ", " + ts.cdb() + ')',
                epoch("date_trunc(" + name + ", make_timestamp(" + ts.ref() + "))::TIMESTAMP"));
    }

    /// `dot_product` of `x` with itself: "a pair with a NULL adds nothing".
    static SqlExpr dotProduct(final SqlExpr x) {
        final String squares = "list_transform(" + x.ref() + ", lambda e: e * e)";
        return SqlExpr.number(elementType(x), "dot_product(" + x.cdb() + ", " + x.cdb() + ')', sumOf(x, squares),
                x.bound() * x.bound() * SqlTables.ELEMENTS, 2 * x.bits());
    }

    /// `x[index]`, counted from 1, NULL out of range: the reference counts a negative index from the end.
    static SqlExpr element(final SqlExpr x, final SqlExpr index) {
        return SqlExpr.number(elementType(x), x.cdb() + '[' + index.cdb() + ']', "(CASE WHEN " + index.ref()
                + " >= 1 THEN " + x.ref() + '[' + index.ref() + "] END)", x.bound(), x.bits());
    }

    static SqlExpr floor(final SqlExpr x, final boolean down) {
        final String name = down ? "floor(" : "ceil(";
        return SqlExpr.number(CdbType.DOUBLE, name + x.cdb() + ')', name + x.ref() + "::DOUBLE)", x.bound() + 1, 0);
    }

    static SqlExpr hour(final SqlExpr ts) {
        return whole("hour(" + ts.cdb() + ')', '(' + floorMod(ts.ref(), DAY_MICROS) + " // "
                + SqlTables.HOUR_MICROS + ')', 23);
    }

    /// "`ts IN '<a date or part of one>'` means the whole interval".
    static SqlExpr inInterval(final SqlExpr ts, final String part, final long fromMicros, final long toMicros) {
        return bool('(' + ts.cdb() + " IN '" + part + "')",
                "coalesce(" + ts.ref() + " >= " + fromMicros + " AND " + ts.ref() + " < " + toMicros + ", false)");
    }

    /// `x IN (a, b, …)`, a NULL in the list equal to a NULL `x`: "`NULL` equals `NULL`".
    static SqlExpr inList(final SqlExpr x, final List<SqlExpr> list, final boolean negated) {
        return negatable('(' + x.cdb() + (negated ? " NOT IN (" : " IN (")
                        + list.stream().map(SqlExpr::cdb).collect(Collectors.joining(", ")) + "))",
                '(' + list.stream().map(item -> x.ref() + " IS NOT DISTINCT FROM " + item.ref())
                        .collect(Collectors.joining(" OR ")) + ')', negated);
    }

    /// `x IN (SELECT …)`, a NULL the subquery answers equal to a NULL `x`: "`NULL` equals `NULL`".
    static SqlExpr inQuery(final SqlExpr x, final String cdbQuery, final String refQuery, final boolean negated) {
        return negatable('(' + x.cdb() + (negated ? " NOT IN (" : " IN (") + cdbQuery + "))",
                "(coalesce(" + x.ref() + " IN (" + refQuery + "), false) OR (" + x.ref()
                        + " IS NULL AND EXISTS (SELECT 1 FROM (" + refQuery + ") AS z(k) WHERE z.k IS NULL)))",
                negated);
    }

    /// "A `BOOLEAN` has no `NULL`", so `IS NULL` of one is false.
    static SqlExpr isNull(final SqlExpr x, final boolean negated) {
        return bool('(' + x.cdb() + (negated ? " IS NOT NULL)" : " IS NULL)"),
                '(' + x.ref() + (negated ? " IS NOT NULL)" : " IS NULL)"));
    }

    static SqlExpr jsonExists(final SqlExpr x, final String path) {
        return bool("json_exists(" + x.cdb() + ", '" + path + "')",
                "coalesce(json_exists(" + x.ref() + ", '$" + path + "'), false)");
    }

    /// `json_array_length`, NULL for a value that is no array; the reference answers 0 there.
    static SqlExpr jsonLength(final SqlExpr x) {
        return whole("json_array_length(" + x.cdb() + ')',
                "(CASE WHEN json_type(" + x.ref() + ") = 'ARRAY' THEN json_array_length(" + x.ref()
                        + ")::BIGINT END)", 10);
    }

    /// One step, `->` or `->>`: `step` is a member's name or a position in an array.
    static SqlExpr jsonStep(final SqlExpr x, final String step, final boolean asText) {
        final boolean position = Character.isDigit(step.charAt(0));
        final String key = position ? step : '\'' + step + '\'';
        final String cdb = '(' + x.cdb() + (asText ? " ->> " : " -> ") + key + ')';
        final String path = position ? "$[" + step + ']' : "$." + step;
        return asText ? text(cdb, "json_extract_string(" + x.ref() + ", '" + path + "')")
                : SqlExpr.of(CdbType.JSON, cdb, "json_extract(" + x.ref() + ", '" + path + "')");
    }

    /// The type of the root of `x`, by cdb's six names; the reference names each number type.
    static SqlExpr jsonType(final SqlExpr x) {
        return text("json_type(" + x.cdb() + ')', "(CASE json_type(" + x.ref() + ") WHEN 'OBJECT' THEN 'object'"
                + " WHEN 'ARRAY' THEN 'array' WHEN 'VARCHAR' THEN 'string' WHEN 'BOOLEAN' THEN 'boolean'"
                + " WHEN 'NULL' THEN 'null' WHEN 'UBIGINT' THEN 'number' WHEN 'BIGINT' THEN 'number'"
                + " WHEN 'DOUBLE' THEN 'number' END)");
    }

    /// The value at `path` as JSON, or as text, `path` without the leading `$`.
    static SqlExpr jsonValue(final SqlExpr x, final String path, final boolean asText) {
        return asText
                ? text("json_extract(" + x.cdb() + ", '" + path + "')",
                        "json_extract_string(" + x.ref() + ", '$" + path + "')")
                : SqlExpr.of(CdbType.JSON, "json_extract_json(" + x.cdb() + ", '" + path + "')",
                        "json_extract(" + x.ref() + ", '$" + path + "')");
    }

    /// "the number of characters; `-1` for `NULL`"
    static SqlExpr length(final SqlExpr x) {
        return whole("length(" + x.cdb() + ')', "coalesce(length(" + x.ref() + ")::BIGINT, -1)", 1_000);
    }

    /// `ILIKE` and `LIKE`, false on a NULL as every test.
    static SqlExpr like(final SqlExpr x, final String pattern, final boolean ignoreCase, final boolean negated) {
        final String word = ignoreCase ? " ILIKE " : " LIKE ";
        return negatable('(' + x.cdb() + (negated ? " NOT" : "") + word + SqlTables.quoted(pattern) + ')',
                "coalesce(" + x.ref() + word + SqlTables.quoted(pattern) + ", false)", negated);
    }

    static SqlExpr minus(final SqlExpr x) {
        return SqlExpr.number(x.type(), "(-" + x.cdb() + ')', "(-" + x.ref() + ')', x.bound(), x.bits());
    }

    /// A BOOLEAN of the reference that may be NULL, as cdb reads it: "A `BOOLEAN` has no `NULL`".
    static String missingIsFalse(final String ref) {
        return "coalesce(" + ref + ", false)";
    }

    /// `x`, its NULL read as false when it is a BOOLEAN; any other type stays as it is.
    static SqlExpr missingIsFalse(final SqlExpr x) {
        return x.type() == CdbType.BOOLEAN ? bool(x.cdb(), missingIsFalse(x.ref())) : x;
    }

    static SqlExpr not(final SqlExpr x) {
        return bool("(NOT " + x.cdb() + ')', "(NOT " + x.ref() + ')');
    }

    static SqlExpr number(final long value) {
        final String cdb = value < 0 ? "(" + value + ')' : String.valueOf(value);
        return SqlExpr.number(CdbType.LONG, cdb, "(" + value + ")::BIGINT", Math.abs((double) value), 0);
    }

    static SqlExpr number(final double value) {
        final String cdb = value < 0 ? "(" + value + ')' : String.valueOf(value);
        return SqlExpr.number(CdbType.DOUBLE, cdb, "(" + value + ")::DOUBLE", Math.abs(value),
                SqlTables.DOUBLE_BITS);
    }

    /// `x`, never -0.0 when it is a DOUBLE: cdb groups -0.0 and 0.0 apart, though `=` finds them equal, and
    /// [SqlQuestDbRulesTest] keeps that case. No stored DOUBLE is -0.0, so a plain column stays as it is.
    static SqlExpr oneZero(final SqlExpr x) {
        return x.type() != CdbType.DOUBLE || x.cdb().equals("d") || x.cdb().endsWith(".d") ? x
                : SqlExpr.number(x.type(), '(' + x.cdb() + " + 0.0)", '(' + x.ref() + " + 0.0)", x.bound(), x.bits());
    }

    /// One `ORDER BY` key. "A `NULL` in a `DOUBLE` column sorts last ascending and first descending"; every other type
    /// sorts it first ascending and last descending, as the reference is told.
    static String orderKey(final String ref, final CdbType type, final boolean descending) {
        final boolean nullsLast = type == CdbType.DOUBLE != descending;
        return ref + (descending ? " DESC" : " ASC") + (nullsLast ? " NULLS LAST" : " NULLS FIRST");
    }

    /// `text::LONG` or `text::DOUBLE`: "`NULL`: a text that is no number".
    static SqlExpr parsed(final SqlExpr x, final boolean whole) {
        final String digits = whole ? "'-?[0-9]+'" : "'-?[0-9]+([.][0-9]+)?'";
        final String type = whole ? "LONG" : "DOUBLE";
        final String ref = "(CASE WHEN regexp_full_match(" + x.ref() + ", " + digits + ") THEN TRY_CAST(" + x.ref()
                + " AS " + (whole ? "BIGINT" : "DOUBLE") + ") END)";
        return SqlExpr.number(whole ? CdbType.LONG : CdbType.DOUBLE, x.cdb() + "::" + type, ref, 100,
                whole ? 0 : SqlTables.DOUBLE_BITS);
    }

    /// `array_position`, NULL when no element is equal.
    static SqlExpr position(final SqlExpr x, final SqlExpr value) {
        return whole("array_position(" + x.cdb() + ", " + value.cdb() + ')',
                "nullif(list_position(" + x.ref() + ", " + value.ref() + "), 0)::BIGINT", SqlTables.ELEMENTS);
    }

    static SqlExpr replace(final SqlExpr x, final String from, final String to) {
        final String tail = ", " + SqlTables.quoted(from) + ", " + SqlTables.quoted(to) + ')';
        return text("replace(" + x.cdb() + tail, "replace(" + x.ref() + tail);
    }

    /// `round(x)` takes a tie up, as `Math.round`, and answers a DOUBLE; the reference would take a tie away from zero.
    static SqlExpr round(final SqlExpr x) {
        return SqlExpr.number(CdbType.DOUBLE, "round(" + x.cdb() + ')', "(floor(" + x.ref() + "::DOUBLE + 0.5) + 0.0)",
                x.bound() + 1, 0);
    }

    static SqlExpr round(final SqlExpr x, final int decimals) {
        final String tail = ", " + (decimals < 0 ? "(" + decimals + ')' : decimals) + ')';
        return SqlExpr.number(CdbType.DOUBLE, "round(" + x.cdb() + tail, "round(" + x.ref() + "::DOUBLE" + tail,
                x.bound() + 10, SqlExpr.ANY_BITS);
    }

    /// `array_cum_sum`: "a NULL element adds nothing". The lambda reads nothing but its parameters: the reference fails
    /// with an internal error on one that reads an aggregate of the query.
    static SqlExpr runningSum(final SqlExpr x) {
        final String type = x.type() == CdbType.LONG_ARRAY ? "BIGINT[]" : "DOUBLE[]";
        return SqlExpr.number(x.type(), "array_cum_sum(" + x.cdb() + ')', "(list_reduce(list_transform(" + x.ref()
                + ", lambda e: [coalesce(e, 0)]::" + type + "), lambda a, e: a || [coalesce(a[-1], 0) + e[1]]::" + type
                + ", []::" + type + "))",
                x.bound() * SqlTables.ELEMENTS, x.bits());
    }

    /// `a - b` of two instants, "a `LONG` of microseconds".
    static SqlExpr since(final SqlExpr a, final SqlExpr b) {
        return whole('(' + a.cdb() + " - " + b.cdb() + ')', '(' + a.ref() + " - " + b.ref() + ')', 1e13);
    }

    /// `x[low:high]`, `high` excluded, or `x[low:]` for a negative `high`: the reference's upper bound is included.
    static SqlExpr slice(final SqlExpr x, final int low, final int high) {
        return SqlExpr.number(x.type(), x.cdb() + '[' + low + ':' + (high < 0 ? "" : high) + ']',
                x.ref() + '[' + low + ':' + (high < 0 ? "" : high - 1) + ']', x.bound(), x.bits());
    }

    static SqlExpr splitPart(final SqlExpr x, final String separator, final int part) {
        final String tail = ", " + SqlTables.quoted(separator) + ", " + (part < 0 ? "(" + part + ')' : part) + ')';
        return text("split_part(" + x.cdb() + tail, "split_part(" + x.ref() + tail);
    }

    static SqlExpr substring(final SqlExpr x, final int start, final int count) {
        final String tail = ", " + start + ", " + count + ')';
        return text("substring(" + x.cdb() + tail, "substring(" + x.ref() + tail);
    }

    static SqlExpr text(final String cdb, final String ref) {
        return SqlExpr.of(CdbType.VARCHAR, cdb, ref);
    }

    static SqlExpr time(final String cdb, final String ref) {
        return SqlExpr.of(CdbType.TIMESTAMP, cdb, ref);
    }

    /// `timestamp_floor`: "A week starts on Monday", every other unit is counted from 1970.
    static SqlExpr timestampFloor(final int count, final String unit, final SqlExpr ts) {
        final String cdb = "timestamp_floor('" + (count == 1 ? "" : count) + unit + "', " + ts.cdb() + ')';
        return switch (unit) {
            case "M" -> time(cdb, epoch("date_trunc('month', make_timestamp(" + ts.ref() + "))::TIMESTAMP"));
            case "y" -> time(cdb, epoch("date_trunc('year', make_timestamp(" + ts.ref() + "))::TIMESTAMP"));
            case "w" -> time(cdb, '(' + ts.ref() + " - "
                    + floorMod('(' + ts.ref() + " + " + MONDAY_SHIFT_MICROS + ')', 7 * DAY_MICROS) + ')');
            default -> time(cdb, '(' + ts.ref() + " - " + floorMod(ts.ref(), count * unitMicros(unit)) + ')');
        };
    }

    /// `x::DOUBLE` of a LONG.
    static SqlExpr toDouble(final SqlExpr x) {
        return SqlExpr.number(CdbType.DOUBLE, x.cdb() + "::DOUBLE", x.ref() + "::DOUBLE", x.bound(), 0);
    }

    /// `x::LONG` of a DOUBLE: "the fraction is cut, not rounded".
    static SqlExpr toLong(final SqlExpr x) {
        return whole(x.cdb() + "::LONG", "trunc(" + x.ref() + ")::BIGINT", x.bound());
    }

    /// `to_str` by a minute pattern.
    static SqlExpr toMinuteText(final SqlExpr ts) {
        return text("to_str(" + ts.cdb() + ", 'yyyy-MM-dd HH:mm')",
                "strftime(make_timestamp(" + ts.ref() + "), '%Y-%m-%d %H:%M')");
    }

    static SqlExpr toText(final SqlExpr x) {
        return text(x.cdb() + "::VARCHAR", x.ref() + "::VARCHAR");
    }

    static SqlExpr whole(final String cdb, final String ref, final double bound) {
        return SqlExpr.number(CdbType.LONG, cdb, ref, bound, 0);
    }

    // the array of `element`, an expression over the element `e` of `x`
    private static SqlExpr arrayOf(final SqlExpr element, final String cdb, final SqlExpr x) {
        return SqlExpr.number(element.type() == CdbType.LONG ? CdbType.LONG_ARRAY : CdbType.DOUBLE_ARRAY, cdb,
                "list_transform(" + x.ref() + ", lambda e: " + element.ref() + ')', element.bound(), element.bits());
    }

    private static String countOf(final SqlExpr x) {
        return "len(list_filter(" + x.ref() + ", lambda e: e IS NOT NULL))::BIGINT";
    }

    private static SqlExpr element(final SqlExpr x, final String name) {
        return SqlExpr.number(elementType(x), name, name, x.bound(), x.bits());
    }

    private static CdbType elementType(final SqlExpr x) {
        return x.type() == CdbType.LONG_ARRAY ? CdbType.LONG : CdbType.DOUBLE;
    }

    private static String epoch(final String timestamp) {
        return "epoch_us(" + timestamp + ')';
    }

    private static String floorMod(final String ref, final long modulus) {
        return "(((" + ref + " % " + modulus + ") + " + modulus + ") % " + modulus + ')';
    }

    /// A UUID constant, as the text cdb reads as a UUID or as a cast. The pattern of NULL is NULL.
    static SqlExpr uuid(final String text, final boolean cast) {
        final String quoted = SqlTables.quoted(text);
        return SqlExpr.of(CdbType.UUID, cast ? quoted + "::UUID" : quoted,
                "nullif(" + quoted + "::UUID, " + SqlTables.quoted(UuidSamples.NULL.toString()) + "::UUID)");
    }

    private static SqlExpr negatable(final String cdb, final String ref, final boolean negated) {
        return bool(cdb, negated ? "(NOT " + ref + ')' : ref);
    }

    private static String quotedArray(final String text) {
        return SqlTables.quoted(text) + "::DOUBLE[]";
    }

    // the sum of `list`, made of the elements of `x`: 0 without a value, NULL for a NULL `x`
    private static String sumOf(final SqlExpr x, final String list) {
        return "(CASE WHEN " + x.ref() + " IS NOT NULL THEN coalesce(list_sum(" + list + "), 0) END)::"
                + (x.type() == CdbType.LONG_ARRAY ? "BIGINT" : "DOUBLE");
    }

    private static SqlExpr unify(final SqlExpr a, final SqlExpr b, final String cdb, final String ref) {
        if (!a.isNumber() && !a.type().isArray()) {
            return SqlExpr.of(a.type() == b.type() ? a.type() : CdbType.VARCHAR, cdb, ref);
        }
        final boolean lossy = a.bits() == SqlExpr.ANY_BITS || b.bits() == SqlExpr.ANY_BITS;
        return SqlExpr.number(a.type() == b.type() ? a.type()
                        : a.type().isArray() ? CdbType.DOUBLE_ARRAY : CdbType.DOUBLE, cdb, ref,
                Math.max(a.bound(), b.bound()), lossy ? SqlExpr.ANY_BITS : Math.max(a.bits(), b.bits()));
    }

    private static long unitMicros(final String unit) {
        return switch (unit) {
            case "s" -> SqlTables.MINUTE_MICROS / 60;
            case "m" -> SqlTables.MINUTE_MICROS;
            case "h" -> SqlTables.HOUR_MICROS;
            case "d" -> DAY_MICROS;
            case "w" -> 7 * DAY_MICROS;
            default -> throw new IllegalArgumentException("no fixed length [unit=" + unit + ']');
        };
    }
}
