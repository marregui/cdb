package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import dev.marregui.cdb.CdbType;

/// Test helper: draws whole random queries over the tables of [SqlTables], in both dialects.
final class SqlStatements {

    private static final int LIMIT_BOUND = 20;
    // more rows than any generated join answers, so the bound of a count is known
    private static final double ROWS_BOUND = 1e6;
    // An addition rounds by half a unit in the last place of the running total, 2^-53 of it, and a running variance
    // takes some four such steps a row: twice that is allowed, for each row and in units of the values' magnitude.
    private static final double ROUNDING = 0x1.0p-50;
    private static final List<String> SET_OPERATORS = List.of("UNION", "UNION ALL", "EXCEPT", "INTERSECT");
    private static final List<CdbType> SET_TYPES = List.of(
            CdbType.LONG, CdbType.LONG, CdbType.DOUBLE, CdbType.VARCHAR, CdbType.VARCHAR, CdbType.TIMESTAMP,
            CdbType.BOOLEAN, CdbType.UUID);
    // joined on no equal column, each pair of rows is an answer: the largest table stays out
    private static final List<String> SMALL_TABLES = List.of("q", "n", "n", "e");
    private static final List<String> TABLES = List.of("r", "r", "r", "r", "q", "q", "q", "n", "n", "e");
    private static final List<String> TIMED_TABLES = List.of("r", "r", "r", "q", "q", "e");
    private static final List<String> TOLERANCES = List.of("30m", "1h", "90m", "12h", "1d", "1w", "1800s");

    private final TwoSeedRandom random;
    private final SqlExpressions expressions;
    // the named queries of the statement being drawn, each `name AS (query)`
    private final List<String> cdbNamed = new ArrayList<>();
    private int derived;

    SqlStatements(final TwoSeedRandom random) {
        this.random = random;
        expressions = new SqlExpressions(random);
    }

    SqlStatement next(final SqlStatement.Kind kind) {
        cdbNamed.clear();
        derived = 0;
        return finish(kind, switch (kind) {
            case SCAN -> random.percent(20)
                    ? star(source(random.nextBoolean() ? "" : "a"))
                    : rows(anySource(), null, false);
            case INNER_JOIN, LEFT_JOIN -> joined(join(kind == SqlStatement.Kind.LEFT_JOIN));
            case ASOF_JOIN -> joined(asofJoin());
            case GROUP_BY -> grouped(random.percent(80) ? anySource() : join(random.nextBoolean()), null);
            case DISTINCT -> distinct(random.percent(80) ? anySource() : join(random.nextBoolean()));
            case SET_OP -> setOperation();
            case WINDOW -> window(random.percent(85) ? anySource() : join(random.nextBoolean()));
            case JSON -> json();
            case IN_SUBQUERY -> withSubquery();
        });
    }

    /// Draws from here on over `tables`.
    void over(final SqlTables tables) {
        expressions.baseMicros(tables.baseMicros());
    }

    private static List<String> aliases(final int count) {
        return IntStream.range(0, count).mapToObj(i -> "c" + i).toList();
    }

    private static List<SqlExpr> columns(final String alias, final List<SqlTables.Column> columns) {
        final String prefix = alias.isEmpty() ? "" : alias + '.';
        return columns.stream().map(column -> {
            final String name = prefix + column.name();
            return switch (column.type()) {
                case LONG -> SqlExpr.number(column.type(), name, name, SqlTables.LONG_BOUND, 0);
                case DOUBLE -> SqlExpr.number(column.type(), name, name, SqlTables.LONG_BOUND, SqlTables.DOUBLE_BITS);
                case DOUBLE_ARRAY -> SqlExpr.number(column.type(), name, name, SqlTables.ELEMENT_BOUND,
                        SqlTables.DOUBLE_BITS);
                case LONG_ARRAY -> SqlExpr.number(column.type(), name, name, SqlTables.ELEMENT_BOUND, 0);
                default -> SqlExpr.of(column.type(), name, name);
            };
        }).toList();
    }

    private static List<SqlExpr> concat(final List<SqlExpr> a, final List<SqlExpr> b) {
        return Stream.concat(a.stream(), b.stream()).toList();
    }

    private static String orderBy(final List<String> keys, final boolean reversed) {
        return " ORDER BY "
                + keys.stream().map(key -> reversed ? key + " DESC" : key).collect(Collectors.joining(", "));
    }

    // the outputs of a query as the columns `c0`, `c1`, … of the query around it
    private static List<SqlExpr> renamed(final String prefix, final List<SqlExpr> outputs) {
        return IntStream.range(0, outputs.size()).mapToObj(i -> {
            final SqlExpr x = outputs.get(i);
            final String name = prefix + 'c' + i;
            return new SqlExpr(x.type(), name, name, x.bound(), x.bits(), null);
        }).toList();
    }

    // how far apart two engines' folds of `count` values may end, `magnitude` the size of what they add up
    private static String rounding(final String count, final String magnitude) {
        return "(" + ROUNDING + " * " + count + " * " + magnitude + ')';
    }

    // the reference answers the tolerance of an inexact output `c0` beside it, as `t0`
    private static String selectList(final List<SqlExpr> outputs, final boolean reference, final boolean named) {
        return IntStream.range(0, outputs.size()).mapToObj(i -> {
            final SqlExpr x = outputs.get(i);
            return (reference ? x.ref() : x.cdb()) + (named ? " AS c" + i : "")
                    + (reference && !x.exact() ? ", " + x.tolerance() + " AS t" + i : "");
        }).collect(Collectors.joining(", "));
    }

    private static long toleranceMicros(final String tolerance) {
        final long count = Long.parseLong(tolerance.substring(0, tolerance.length() - 1));
        return count * switch (tolerance.charAt(tolerance.length() - 1)) {
            case 's' -> SqlTables.MINUTE_MICROS / 60;
            case 'm' -> SqlTables.MINUTE_MICROS;
            case 'h' -> SqlTables.HOUR_MICROS;
            case 'd' -> SqlTables.DAY_MICROS;
            default -> 7 * SqlTables.DAY_MICROS;
        };
    }

    // a column that is a LONG in one part and a DOUBLE in another is a DOUBLE; it holds the values of both parts, so
    // it is as large as the larger and as fine as the finer
    private static List<SqlExpr> unified(final List<SqlExpr> a, final List<SqlExpr> b) {
        return IntStream.range(0, a.size()).mapToObj(i -> {
            final SqlExpr x = a.get(i);
            final SqlExpr y = b.get(i);
            if (!x.exact() || !y.exact()) {
                // a tolerance is written over the rows of its own part
                throw new IllegalStateException("cannot unite a part with a tolerance [a=" + x.cdb() + ", b="
                        + y.cdb() + ']');
            }
            final SqlExpr kept = x.type() == CdbType.LONG ? y : x;
            final int bits = x.bits() == SqlExpr.ANY_BITS || y.bits() == SqlExpr.ANY_BITS ? SqlExpr.ANY_BITS
                    : Math.max(x.bits(), y.bits());
            if (!kept.isNumber() && !kept.type().isArray()) {
                return kept;
            }
            return SqlExpr.number(kept.type(), kept.cdb(), kept.ref(), Math.max(x.bound(), y.bound()), bits);
        }).toList();
    }

    private static String where(final SqlExpr test, final boolean reference) {
        return test == null ? "" : " WHERE " + (reference ? test.ref() : test.cdb());
    }

    // an aggregate over values of `source`, null when the drawn one does not take the drawn value
    private SqlExpr aggregate(final Source source) {
        final int roll = random.nextInt(20);
        if (roll < 2) {
            return SqlDialects.whole(random.nextBoolean() ? "count()" : "count(*)", "count(*)", ROWS_BOUND);
        }
        if (roll == 2) {
            final SqlExpr test = expressions.test(source.columns, 1);
            return SqlDialects.whole("count_if(" + test.cdb() + ')',
                    "count(*) FILTER (WHERE " + test.ref() + ')', ROWS_BOUND);
        }
        final SqlExpr x = expressions.value(source.columns, 1);
        if (x.type() == CdbType.JSON) {
            return null;
        }
        if (roll == 3 || x.type().isArray() && roll < 6) {
            return SqlDialects.whole("count(" + x.cdb() + ')', "count(" + x.ref() + ')', ROWS_BOUND);
        }
        if (roll < 6) {
            final SqlExpr counted = SqlDialects.oneZero(x);
            return SqlDialects.whole(
                    (random.nextBoolean() ? "count(DISTINCT " : "count_distinct(") + counted.cdb() + ')',
                    "count(DISTINCT " + counted.ref() + ')', ROWS_BOUND);
        }
        if (roll < 8) {
            // "first and last do not skip it: they answer the first and last row in time, whatever it holds"
            return source.order.isEmpty() ? null : inOrder(roll == 6 ? "first" : "last", x, source);
        }
        if (roll < 12) {
            return x.type() == CdbType.BOOLEAN || x.type().isArray() ? null : call(roll < 10 ? "min" : "max", x);
        }
        return x.isNumber() ? statistic(x, roll) : null;
    }

    private Source anySource() {
        return random.percent(75) ? source(random.nextBoolean() ? "" : "a") : derived("a", random.percent(60));
    }

    private Source asofJoin() {
        final Source left = table("a", TIMED_TABLES);
        final String name = TIMED_TABLES.get(random.nextInt(TIMED_TABLES.size()));
        final SqlExpr filter = random.percent(30) ? expressions.test(columns("", SqlTables.COLUMNS), 1) : null;
        final String cdbRight = filter == null ? name : "(SELECT * FROM " + name + where(filter, false) + ')';
        final String refRight = filter == null ? name : "(SELECT * FROM " + name + where(filter, true) + ')';
        final StringBuilder cdb = new StringBuilder(left.cdb).append(" ASOF JOIN ").append(cdbRight).append(" b");
        final StringBuilder match = new StringBuilder("z.ts <= a.ts");
        if (random.percent(85)) {
            final List<String> keys = random.percent(70) ? List.of("s") : random.nextBoolean() ? List.of("v", "b")
                    : List.of("l");
            if (random.percent(60)) {
                cdb.append(keys.size() == 1 ? " ON " + keys.getFirst() : " ON (" + String.join(", ", keys) + ')');
                keys.forEach(key -> match.append(" AND z.").append(key).append(" IS NOT DISTINCT FROM a.").append(key));
            } else {
                // "a SYMBOL matches a VARCHAR of the same value"
                cdb.append(" ON a.s = b.v");
                match.append(" AND z.v IS NOT DISTINCT FROM a.s");
                if (random.nextBoolean()) {
                    cdb.append(" AND a.l = b.l");
                    match.append(" AND z.l IS NOT DISTINCT FROM a.l");
                }
            }
        }
        if (random.percent(35)) {
            final String tolerance = TOLERANCES.get(random.nextInt(TOLERANCES.size()));
            cdb.append(" TOLERANCE ").append(tolerance);
            // "A row exactly that old still matches"
            match.append(" AND z.ts >= a.ts - ").append(toleranceMicros(tolerance));
        }
        // "Of several right rows at the same time, the last one stored wins"
        final String ref = left.ref + " LEFT JOIN LATERAL (SELECT * FROM " + refRight + " z WHERE " + match
                + " ORDER BY z.rn DESC LIMIT 1) b ON true";
        return new Source(cdb.toString(), ref,
                concat(left.columns, columns("b", SqlTables.COLUMNS)), left.order, false);
    }

    private SqlExpr call(final String name, final SqlExpr x) {
        return new SqlExpr(x.type(), name + '(' + x.cdb() + ')', name + '(' + x.ref() + ')', x.bound(), x.bits(),
                null);
    }

    /// A query in brackets, or a named one, in place of a table: `rows` and expressions of a table, maybe cut by a
    /// `LIMIT`, else its groups or a set operation. A filter over it must not reach the rows below it too early.
    private Source derived(final String alias, final boolean rows) {
        final List<SqlExpr> outputs = new ArrayList<>();
        final String cdb;
        final String ref;
        if (!rows && random.percent(25)) {
            final Body body = setTerms(setTypes(), 1);
            outputs.addAll(body.outputs);
            cdb = body.cdb;
            ref = body.ref;
        } else {
            final Source inner = rows && random.percent(15) ? derived("i", true) : source("");
            final SqlExpr test = maybeTest(inner.columns);
            final String cdbTail;
            final String refTail;
            if (rows) {
                for (int i = random.between(3, 5); i > 0; i--) {
                    outputs.add(expressions.value(inner.columns, 1));
                }
                if (outputs.stream().noneMatch(SqlExpr::isKey)) {
                    // the query around it needs a column it can group by and compare
                    outputs.add(expressions.column(inner.columns, SqlExpr::isKey));
                }
                final String rn = inner.order.getFirst();
                final Limit limit = random.percent(25) ? limit() : Limit.NONE;
                cdbTail = limit.cdb;
                refTail = limit == Limit.NONE ? "" : limit.of("", orderBy(List.of(rn), limit.reversed));
            } else {
                outputs.add(key(inner.columns));
                for (int i = random.between(1, 3); i > 0; i--) {
                    final SqlExpr aggregate = aggregate(inner);
                    if (aggregate != null && aggregate.exact()) {
                        outputs.add(aggregate);
                    }
                }
                cdbTail = " GROUP BY " + outputs.getFirst().cdb();
                refTail = " GROUP BY " + outputs.getFirst().ref();
            }
            cdb = "SELECT " + selectList(outputs, false, true) + " FROM " + inner.cdb + where(test, false) + cdbTail;
            ref = "SELECT " + selectList(outputs, true, true) + (rows ? ", " + inner.order.getFirst() + " AS rn" : "")
                    + " FROM " + inner.ref + where(test, true) + refTail;
        }
        final String from;
        if (random.percent(35)) {
            final String name = "w" + derived++;
            cdbNamed.add(name + " AS (" + cdb + ')');
            from = name + ' ' + alias;
        } else {
            from = '(' + cdb + ") " + alias;
        }
        return new Source(from, '(' + ref + ") " + alias, renamed(alias + '.', outputs),
                rows ? List.of(alias + ".rn") : List.of(), rows);
    }

    /// Distinct rows, or distinct groups: the groups of two keys may answer one row twice.
    private Body distinct(final Source source) {
        if (random.percent(75)) {
            return rows(source, null, true);
        }
        final Body body = grouped(source, null);
        final List<SqlExpr> outputs = body.outputs;
        if (outputs.stream().anyMatch(x -> !x.exact() || x.type().isArray())) {
            // an inexact output brings its tolerance, which would tell two equal rows apart; no array is told apart
            return body;
        }
        final int from = random.nextInt(outputs.size());
        final List<SqlExpr> kept = renamed("", outputs).subList(from, outputs.size()).stream()
                .map(SqlDialects::oneZero).toList();
        return new Body("SELECT DISTINCT " + selectList(kept, false, true) + " FROM (" + body.cdb + ')',
                "SELECT DISTINCT " + selectList(kept, true, true) + " FROM (" + body.ref + ')', kept, false, List.of(),
                0, Names.ALIASES);
    }

    private SqlStatement finish(final SqlStatement.Kind kind, final Body body) {
        final int columns = body.outputs.size();
        final List<Integer> sortable = new ArrayList<>(
                IntStream.range(0, columns).filter(i -> body.outputs.get(i).ordersRows()).boxed().toList());
        for (int i = sortable.size() - 1; i > 0; i--) {
            Collections.swap(sortable, i, random.nextInt(i + 1));
        }
        final boolean total = sortable.size() == columns || body.unique && sortable.containsAll(body.keys);
        final String tolerances = IntStream.range(0, columns).filter(i -> !body.outputs.get(i).exact())
                .mapToObj(i -> ", t" + i).collect(Collectors.joining());
        final String refSelect =
                "SELECT " + String.join(", ", aliases(columns)) + tolerances + " FROM (" + body.ref + ") x";
        final int roll = random.nextInt(100);
        if (roll < 35 || sortable.isEmpty()) {
            if (body.stored == 0) {
                return statement(kind, body, "", refSelect, SqlStatement.Order.ROWS, List.of(), false, null);
            }
            // "Without ORDER BY, a table answers in time order", and rows of one instant in the order they came
            final List<String> stored = IntStream.range(0, body.stored).mapToObj(i -> "o" + i).toList();
            final Limit limit = random.percent(60) ? limit() : Limit.NONE;
            return statement(kind, body, limit.cdb, limit.of(refSelect, orderBy(stored, limit.reversed)),
                    SqlStatement.Order.LIST, List.of(), limit.reversed, null);
        }
        final boolean whole = total && random.percent(75);
        final List<Integer> keys = whole ? sortable
                : new ArrayList<>(sortable.subList(0, random.between(1, Math.min(2, sortable.size()))));
        final Limit limit = random.percent(whole ? 65 : 40) ? limit() : Limit.NONE;
        final List<String> cdbKeys = new ArrayList<>();
        final List<String> refKeys = new ArrayList<>();
        for (final int key : keys) {
            final boolean descending = random.nextBoolean();
            final Nulls nulls = nulls(descending);
            cdbKeys.add(orderItem(body, key) + (descending ? " DESC" : random.percent(30) ? " ASC" : "") + nulls.cdb);
            refKeys.add(SqlDialects.orderKey("c" + key, descending != limit.reversed, nulls.first != limit.reversed));
        }
        final SqlStatement.Order order = whole ? SqlStatement.Order.LIST
                : limit == Limit.NONE ? SqlStatement.Order.ROWS_AND_KEYS : SqlStatement.Order.KEYS;
        return statement(kind, body, " ORDER BY " + String.join(", ", cdbKeys) + limit.cdb,
                limit.of(refSelect, " ORDER BY " + String.join(", ", refKeys)), order, keys, limit.reversed,
                order == SqlStatement.Order.KEYS ? refSelect : null);
    }

    /// `GROUP BY` with its aggregates and maybe `HAVING`; `first` is a key to start with, or null.
    private Body grouped(final Source source, final SqlExpr first) {
        final List<SqlExpr> keys = new ArrayList<>();
        if (first != null) {
            keys.add(SqlDialects.oneZero(first));
        }
        for (int i = random.nextInt(3); i > 0; i--) {
            keys.add(key(source.columns));
        }
        // `HAVING` may repeat a key: the reference reads `(a OR b) OR c` as one list of three and no longer finds the
        // key `(a OR b)` in it, but it finds a call
        keys.replaceAll(key -> key.type() == CdbType.BOOLEAN ? SqlDialects.asCall(key) : key);
        final List<SqlExpr> aggregates = new ArrayList<>();
        for (int i = random.between(1, 4); i > 0; i--) {
            final SqlExpr aggregate = aggregate(source);
            if (aggregate != null) {
                aggregates.add(aggregate);
            }
        }
        if (keys.isEmpty() && aggregates.isEmpty()) {
            aggregates.add(SqlDialects.whole("count()", "count(*)", ROWS_BOUND));
        }
        final List<SqlExpr> folded = concat(keys, aggregates.stream().filter(SqlExpr::exact).toList());
        final List<SqlExpr> outputs = new ArrayList<>(keys);
        for (final SqlExpr aggregate : aggregates) {
            outputs.add(aggregate.exact() && random.percent(20)
                    ? expressions.value(List.of(aggregate), 1) : aggregate);
        }
        final SqlExpr test = maybeTest(source.columns);
        final SqlExpr having = random.percent(25) && !folded.isEmpty() ? expressions.test(folded, 1) : null;
        final boolean omitted = !aggregates.isEmpty() && random.percent(30);
        final List<String> cdbKeys = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            cdbKeys.add(switch (random.nextInt(4)) {
                case 0 -> String.valueOf(i + 1);
                case 1 -> "c" + i;
                default -> keys.get(i).cdb();
            });
        }
        final String cdb = "SELECT " + selectList(outputs, false, true) + " FROM " + source.cdb + where(test, false)
                + (keys.isEmpty() || omitted ? "" : " GROUP BY " + String.join(", ", cdbKeys))
                + (having == null ? "" : " HAVING " + having.cdb());
        final String ref = "SELECT " + selectList(outputs, true, true) + " FROM " + source.ref + where(test, true)
                + (keys.isEmpty() ? "" : " GROUP BY "
                        + keys.stream().map(SqlExpr::ref).collect(Collectors.joining(", ")))
                + (having == null ? "" : " HAVING " + having.ref());
        return new Body(cdb, ref, outputs, true, IntStream.range(0, keys.size()).boxed().toList(), 0,
                Names.ALIASES_AND_EXPRESSIONS);
    }

    // the value of the first or last row in the stored order, a NULL included
    private SqlExpr inOrder(final String name, final SqlExpr x, final Source source) {
        return new SqlExpr(x.type(), name + '(' + x.cdb() + ')',
                name + '(' + x.ref() + " ORDER BY " + String.join(", ", source.order) + ')', x.bound(), x.bits(),
                null);
    }

    private Source join(final boolean outer) {
        final boolean equal = random.percent(88);
        final Source left = equal ? joinSide("a") : table("a", SMALL_TABLES);
        final Source right = equal ? joinSide("b") : table("b", SMALL_TABLES);
        final Source pair = joined(left, right, outer, equal);
        if (equal && random.percent(15)) {
            return joined(pair, table("c", SMALL_TABLES), random.nextBoolean(), true);
        }
        return pair;
    }

    private Source joinSide(final String alias) {
        return random.percent(80) ? source(alias) : derived(alias, random.percent(70));
    }

    private Body joined(final Source source) {
        if (random.percent(35)) {
            return grouped(source, null);
        }
        final SqlExpr test = maybeTest(source.columns);
        final SqlExpr span = random.percent(25) ? span(source.columns) : null;
        return rows(source, span == null ? test : test == null ? span : SqlDialects.and(test, span, true), false);
    }

    /// The time of `b` within some minutes of `a`'s, as one `BETWEEN` or as two comparisons, or from one end on; null
    /// when a side has no time.
    private SqlExpr span(final List<SqlExpr> columns) {
        final List<SqlExpr> times = columns.stream().filter(x -> x.type() == CdbType.TIMESTAMP).toList();
        final SqlExpr a = times.stream().filter(x -> x.cdb().startsWith("a.")).findFirst().orElse(null);
        final SqlExpr b = times.stream().filter(x -> x.cdb().startsWith("b.")).findFirst().orElse(null);
        if (a == null || b == null) {
            return null;
        }
        final SqlExpr one = SqlDialects.minutesLater(a, 30 * random.between(-20, 20));
        final SqlExpr other = random.nextBoolean() ? a : SqlDialects.minutesLater(a, 30 * random.between(-20, 20));
        return switch (random.nextInt(4)) {
            case 0, 1 -> SqlDialects.between(b, one, other, random.nextBoolean(), false);
            case 2 -> SqlDialects.and(SqlDialects.compare(random.nextBoolean() ? ">" : ">=", b, one),
                    SqlDialects.compare(random.nextBoolean() ? "<" : "<=", b, other), true);
            default -> SqlDialects.compare(random.nextBoolean() ? "<=" : "=", one, b);
        };
    }

    private Source joined(final Source left, final Source right, final boolean outer, final boolean equal) {
        final List<SqlExpr> both = concat(left.columns, right.columns);
        final SqlExpr key = expressions.column(left.columns, x -> x.isKey()
                && x.type() != CdbType.BOOLEAN && right.columns.stream().anyMatch(x::pairsWith));
        SqlExpr on = null;
        if (equal && key != null) {
            on = SqlDialects.compare("=", key, expressions.column(right.columns, key::pairsWith));
        }
        if (on == null || random.percent(30)) {
            // "an array is no join key": ON takes no array column, as a drawn equality of two is refused there
            final SqlExpr more = expressions.test(both.stream().filter(x -> !x.type().isArray()).toList(), 1);
            on = on == null ? more : SqlDialects.and(on, more, random.percent(90));
        }
        if (random.percent(40)) {
            final SqlExpr span = span(both);
            on = span == null ? on : SqlDialects.and(on, span, true);
        }
        final boolean bare = !outer && random.percent(5) && !equal;
        final String word = bare ? " CROSS JOIN " : outer ? random.nextBoolean() ? " LEFT JOIN " : " LEFT OUTER JOIN "
                : random.nextBoolean() ? " JOIN " : " INNER JOIN ";
        final List<String> order = left.order.isEmpty() || right.order.isEmpty() ? List.of()
                : Stream.concat(left.order.stream(), right.order.stream()).toList();
        return new Source(left.cdb + word + right.cdb + (bare ? "" : " ON " + on.cdb()),
                left.ref + word + right.ref + (bare ? "" : " ON " + on.ref()),
                both, order, false);
    }

    private Body json() {
        final Source source = random.percent(80) ? source(random.nextBoolean() ? "" : "a")
                : join(random.nextBoolean());
        final SqlExpr read = expressions.jsonRead(source.columns);
        if (read == null) {
            // a join of two derived tables may hold no document
            return rows(source, null, false);
        }
        final SqlExpr filter = random.percent(60)
                ? expressions.testOf(expressions.jsonRead(source.columns), source.columns) : null;
        if (read.isKey() && random.percent(30)) {
            return grouped(source, read);
        }
        final List<SqlExpr> outputs = new ArrayList<>(List.of(read));
        for (int i = random.nextInt(4); i > 0; i--) {
            final SqlExpr more = random.percent(60) ? expressions.jsonRead(source.columns)
                    : expressions.value(source.columns, 0);
            outputs.add(random.nextInt(outputs.size() + 1), more);
        }
        return select(source, outputs, filter, false);
    }

    // a group key: a column, or an expression over one
    private SqlExpr key(final List<SqlExpr> scope) {
        final SqlExpr x = expressions.value(scope, random.percent(30) ? 1 : 0);
        return SqlDialects.oneZero(x.isKey() ? x : expressions.column(scope, SqlExpr::isKey));
    }

    private Limit limit() {
        final int count = random.nextInt(LIMIT_BOUND);
        if (random.percent(20)) {
            final int from = random.nextInt(LIMIT_BOUND);
            return new Limit(" LIMIT " + from + ", " + (from + count), from, from + count, false);
        }
        return count > 0 && random.percent(25) ? new Limit(" LIMIT -" + count, 0, count, true)
                : new Limit(" LIMIT " + count, 0, count, false);
    }

    private SqlExpr maybeTest(final List<SqlExpr> scope) {
        return !scope.isEmpty() && random.percent(55) ? expressions.test(scope, 2) : null;
    }

    // where the NULLs of a sort key go: a NULL is the largest value unless the key says otherwise
    private Nulls nulls(final boolean descending) {
        final boolean said = random.percent(40);
        final boolean first = said ? random.nextBoolean() : descending;
        return new Nulls(said ? first ? " NULLS FIRST" : " NULLS LAST" : "", first);
    }

    private String orderItem(final Body body, final int key) {
        final int roll = random.nextInt(3);
        return switch (body.names) {
            case EXPRESSIONS -> body.outputs.get(key).cdb();
            case ALIASES -> roll == 0 ? String.valueOf(key + 1) : "c" + key;
            case ALIASES_AND_EXPRESSIONS -> roll == 0 ? String.valueOf(key + 1)
                    : roll == 1 ? "c" + key : body.outputs.get(key).cdb();
        };
    }

    private Body rows(final Source source, final SqlExpr test, final boolean distinct) {
        final List<SqlExpr> outputs = new ArrayList<>();
        for (int i = random.between(1, distinct ? 3 : 5); i > 0; i--) {
            final SqlExpr x = expressions.value(source.columns, random.nextInt(3));
            outputs.add(!distinct ? x : SqlDialects.oneZero(
                    x.type().isArray() ? expressions.column(source.columns, SqlExpr::isKey) : x));
        }
        final SqlExpr filter = test == null ? maybeTest(source.columns) : test;
        return select(source, outputs, filter, distinct);
    }

    private Body select(
            final Source source, final List<SqlExpr> outputs, final SqlExpr test, final boolean distinct) {
        final boolean stored = source.stored && !distinct;
        final String word = distinct ? "SELECT DISTINCT " : "SELECT ";
        return new Body(word + selectList(outputs, false, true) + " FROM " + source.cdb + where(test, false),
                word + selectList(outputs, true, true) + (stored ? ", " + source.order.getFirst() + " AS o0" : "")
                        + " FROM " + source.ref + where(test, true),
                outputs, false, List.of(), stored ? 1 : 0,
                distinct ? Names.ALIASES : Names.ALIASES_AND_EXPRESSIONS);
    }

    private Body setOperation() {
        final Body body = setTerms(setTypes(), 1);
        return new Body(body.cdb, "SELECT * FROM (" + body.ref + ')', body.outputs, false, List.of(), 0,
                Names.ALIASES);
    }

    // `unique` marks a term that goes in brackets
    private Body setTerm(final List<CdbType> types) {
        final Source source = source("");
        final List<SqlExpr> outputs = new ArrayList<>();
        for (final CdbType type : types) {
            final SqlExpr like = SqlExpr.of(type, "", "");
            SqlExpr x = expressions.value(source.columns, 1);
            // an expression of another type is drawn again, and a plain column always exists
            for (int i = 0; i < 4 && !like.pairsWith(x); i++) {
                x = expressions.value(source.columns, 1);
            }
            outputs.add(SqlDialects.oneZero(
                    like.pairsWith(x) ? x : expressions.column(source.columns, like::pairsWith)));
        }
        final Body body = select(source, outputs, maybeTest(source.columns), random.percent(15));
        final String ref = "SELECT " + String.join(", ", aliases(outputs.size())) + " FROM (" + body.ref + ')';
        if (random.percent(85)) {
            return new Body(body.cdb, ref, outputs, false, List.of(), 0, Names.ALIASES);
        }
        // "Put a part in brackets to sort or cut it alone"
        final Limit limit = limit();
        final List<String> cdbKeys = new ArrayList<>();
        final List<String> refKeys = new ArrayList<>();
        for (int i = 0; i < outputs.size(); i++) {
            cdbKeys.add(String.valueOf(i + 1));
            refKeys.add(SqlDialects.orderKey("c" + i, limit.reversed, limit.reversed));
        }
        return new Body(body.cdb + " ORDER BY " + String.join(", ", cdbKeys) + limit.cdb,
                limit.of(ref, " ORDER BY " + String.join(", ", refKeys)), outputs, true, List.of(), 0,
                Names.ALIASES);
    }

    // "INTERSECT binds tighter than UNION and EXCEPT" on both engines, so the terms are written alike
    private Body setTerms(final List<CdbType> types, final int depth) {
        final StringBuilder cdb = new StringBuilder();
        final StringBuilder ref = new StringBuilder();
        List<SqlExpr> outputs = null;
        for (int i = random.between(2, 3); i > 0; i--) {
            final Body term = depth > 0 && random.percent(15) ? setTerms(types, depth - 1) : setTerm(types);
            if (outputs != null) {
                final String operator = ' ' + SET_OPERATORS.get(random.nextInt(SET_OPERATORS.size())) + ' ';
                cdb.append(operator);
                ref.append(operator);
            }
            final boolean nested = term.unique;
            cdb.append(nested ? "(" + term.cdb + ')' : term.cdb);
            ref.append(nested ? "(" + term.ref + ')' : term.ref);
            outputs = outputs == null ? term.outputs : unified(outputs, term.outputs);
        }
        return new Body(cdb.toString(), ref.toString(), outputs, true, List.of(), 0, Names.ALIASES);
    }

    private List<CdbType> setTypes() {
        final List<CdbType> types = new ArrayList<>();
        for (int i = random.between(1, 3); i > 0; i--) {
            types.add(SET_TYPES.get(random.nextInt(SET_TYPES.size())));
        }
        return types;
    }

    private Source source(final String alias) {
        return table(alias, TABLES);
    }

    /// `*`, or `a.*` for the one table `a`, alone or among expressions.
    private Body star(final Source source) {
        final SqlExpr test = maybeTest(source.columns);
        final String alias = source.cdb.endsWith(" a") ? "a.*" : "*";
        final List<SqlExpr> before = random.percent(40) ? List.of(expressions.value(source.columns, 1)) : List.of();
        final List<SqlExpr> after = random.percent(40) ? List.of(expressions.value(source.columns, 1)) : List.of();
        final List<SqlExpr> outputs = concat(concat(before, source.columns), after);
        final Body body = select(source, outputs, test, false);
        final String cdb = Stream.of(selectList(before, false, false), alias, selectList(after, false, false))
                .filter(list -> !list.isEmpty()).collect(Collectors.joining(", "));
        return new Body("SELECT " + cdb + " FROM " + source.cdb + where(test, false), body.ref, outputs, false,
                List.of(), body.stored, Names.EXPRESSIONS);
    }

    private SqlStatement statement(
            final SqlStatement.Kind kind, final Body body, final String cdbTail, final String ref,
            final SqlStatement.Order order, final List<Integer> keys, final boolean reversed,
            final String unlimited) {
        final String named = cdbNamed.isEmpty() ? "" : "WITH " + String.join(", ", cdbNamed) + ' ';
        return new SqlStatement(
                kind, named + body.cdb + cdbTail, ref, body.outputs, order, keys, reversed, unlimited);
    }

    // sums, means and the statistics a reference computes in another order of additions
    private SqlExpr statistic(final SqlExpr x, final int roll) {
        final String cdb = '(' + x.cdb() + ')';
        final String ref = '(' + x.ref() + "::DOUBLE)";
        final String count = "count" + ref;
        final String size = "max(abs" + ref + ')';
        final String total = rounding(count, "sum(abs" + ref + ')');
        final String square = rounding(count, size + " * " + size);
        return switch (roll) {
            case 12, 13, 14 -> {
                if (x.type() == CdbType.LONG) {
                    // "the total (in the type of x)"
                    yield SqlDialects.whole("sum" + cdb, "sum(" + x.ref() + ")::BIGINT", x.bound() * ROWS_BOUND);
                }
                yield x.sumsExactly(ROWS_BOUND)
                        ? SqlExpr.number(CdbType.DOUBLE, "sum" + cdb, "sum" + ref, x.bound() * ROWS_BOUND, x.bits())
                        : SqlExpr.approximate("sum" + cdb, "sum" + ref, total);
            }
            case 15, 16 -> SqlExpr.approximate(
                    "avg" + cdb, "(sum" + ref + " / nullif(count" + ref + ", 0))", total);
            case 17 -> {
                final String name = random.nextBoolean() ? "stddev_pop"
                        : random.nextBoolean() ? "stddev" : "stddev_samp";
                // roots of two variances `square` apart: closer the larger the root is
                yield SqlExpr.approximate(name + cdb, name + ref,
                        '(' + square + " / greatest(" + name + ref + ", sqrt" + square + "))");
            }
            case 18 -> {
                final String name = random.nextBoolean() ? "var_pop" : random.nextBoolean() ? "variance" : "var_samp";
                yield SqlExpr.approximate(name + cdb, name + ref, square);
            }
            default -> {
                final double share = random.nextInt(9) / 8.0;
                if (random.nextBoolean()) {
                    // "the same, answered with a value that occurs"
                    yield new SqlExpr(x.type(), "percentile_disc(" + x.cdb() + ", " + share + ')',
                            "quantile_disc(" + x.ref() + ", " + share + ')', x.bound(), x.bits(), null);
                }
                yield SqlExpr.approximate("percentile_cont(" + x.cdb() + ", " + share + ')',
                        "quantile_cont(" + x.ref() + "::DOUBLE, " + share + ')', rounding("1", size));
            }
        };
    }

    private Source table(final String alias, final List<String> names) {
        final String name = names.get(random.nextInt(names.size()));
        final String from = alias.isEmpty() ? name : name + ' ' + alias;
        return new Source(from, from, columns(alias, SqlTables.COLUMNS),
                List.of(alias.isEmpty() ? "rn" : alias + ".rn"), true);
    }

    private Body window(final Source source) {
        final List<SqlExpr> outputs = new ArrayList<>();
        for (int i = random.nextInt(4); i > 0; i--) {
            outputs.add(expressions.value(source.columns, 1));
        }
        final int plain = outputs.size();
        for (int i = random.between(1, 3); i > 0; i--) {
            final SqlExpr function = windowFunction(source);
            if (function != null) {
                outputs.add(function);
            }
        }
        final boolean numbered = outputs.size() == plain || random.percent(20);
        if (numbered) {
            // rows without a known order have no fixed numbers
            outputs.add(source.order.isEmpty()
                    ? windowCall(source, "count()", "count(*)", CdbType.LONG, ROWS_BOUND, 0, null, true)
                    : windowCall(source, "row_number()", "row_number()", CdbType.LONG, ROWS_BOUND, 0, null, false));
        }
        final Body body = select(source, outputs, maybeTest(source.columns), false);
        if (random.percent(65)) {
            return new Body(body.cdb, body.ref, outputs, false, List.of(), 0, Names.ALIASES);
        }
        // the first rows of each window, or any test over the windows' answers: neither may drop a row before them
        final List<SqlExpr> named = renamed("", outputs).stream()
                .filter(x -> outputs.get(Integer.parseInt(x.cdb().substring(1))).exact()).toList();
        final SqlExpr test = numbered && random.nextBoolean() || named.isEmpty()
                ? SqlDialects.compare(
                        "<=", renamed("", outputs).getLast(), SqlDialects.number((long) random.between(1, 3)))
                : expressions.test(named, 1);
        return new Body("SELECT * FROM (" + body.cdb + ')' + where(test, false),
                "SELECT * FROM (" + body.ref + ')' + where(test, true), outputs, false, List.of(), 0, Names.ALIASES);
    }

    // "With ORDER BY, an aggregate runs along the window. Without ORDER BY every row gets the total of its window";
    // rows that tie are taken together, and the last of them is the last of the input, which no frame of the
    // reference says: a last value has no order here. `summed` is the reference's value that a sum or mean adds
    // up, else null
    private SqlExpr windowCall(
            final Source source, final String cdb, final String ref, final CdbType type, final double bound,
            final int bits, final String summed, final boolean framed) {
        final List<SqlExpr> partitions = new ArrayList<>();
        for (int i = random.nextInt(3); i > 0; i--) {
            partitions.add(SqlDialects.oneZero(expressions.column(source.columns, SqlExpr::isKey)));
        }
        final List<String> cdbKeys = new ArrayList<>();
        final List<String> refKeys = new ArrayList<>();
        final boolean ordered = !source.order.isEmpty();
        for (int i = ordered && !cdb.startsWith("last") ? random.nextInt(3) : 0; i > 0; i--) {
            final SqlExpr key = expressions.column(source.columns, SqlExpr::ordersRows);
            final boolean descending = random.nextBoolean();
            final Nulls nulls = nulls(descending);
            cdbKeys.add(key.cdb() + (descending ? " DESC" : "") + nulls.cdb);
            refKeys.add(SqlDialects.orderKey(key.ref(), descending, nulls.first));
        }
        // the first value is that of one row, for which the order of the input decides a tie
        final boolean together = framed && !cdbKeys.isEmpty() && !cdb.startsWith("first");
        final String frame = !framed ? "" : cdbKeys.isEmpty()
                ? " ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING"
                : together ? " RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW"
                : " ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW";
        if (!together) {
            refKeys.addAll(source.order);
        }
        final String by = partitions.isEmpty() ? "" : "PARTITION BY ";
        final String cdbOver = by + partitions.stream().map(SqlExpr::cdb).collect(Collectors.joining(", "))
                + (cdbKeys.isEmpty() ? "" : " ORDER BY " + String.join(", ", cdbKeys));
        final String refOver = by + partitions.stream().map(SqlExpr::ref).collect(Collectors.joining(", "))
                + (ordered ? " ORDER BY " + String.join(", ", refKeys) : "") + frame;
        final String window = " OVER (" + refOver + ')';
        final String tolerance = summed == null ? null
                : rounding("count(" + summed + ')' + window, "sum(abs(" + summed + "))" + window);
        return new SqlExpr(type, cdb + " OVER (" + cdbOver.strip() + ')', ref + window, bound, bits, tolerance);
    }

    private SqlExpr windowFunction(final Source source) {
        final SqlExpr x = expressions.value(source.columns, 1);
        if (x.type() == CdbType.JSON) {
            return null;
        }
        final String cdb = '(' + x.cdb() + ')';
        final String ref = '(' + x.ref() + ')';
        // the total of a window needs no order of its rows, the first six do
        final int roll = source.order.isEmpty() ? random.between(6, 11) : random.nextInt(12);
        if (x.type().isArray() && roll > 3 && roll != 6 && roll != 9) {
            // a window keeps no array of its own
            return null;
        }
        return switch (roll) {
            case 0, 1, 2, 3 -> {
                final String name = roll < 2 ? "lag" : "lead";
                final int places = random.between(1, 3);
                final SqlExpr other = x.type() == CdbType.BOOLEAN || x.type().isArray() ? null
                        : expressions.constant(x);
                final String tail = random.nextBoolean() ? "" : ", " + places;
                final boolean defaulted = !tail.isEmpty() && other != null && other.type() == x.type()
                        && random.nextBoolean();
                yield windowCall(source, name + '(' + x.cdb() + tail + (defaulted ? ", " + other.cdb() : "") + ')',
                        name + '(' + x.ref() + tail + (defaulted ? ", " + other.ref() : "") + ')', x.type(), x.bound(),
                        x.bits(), null, false);
            }
            case 4, 5 -> {
                final boolean first = roll == 4;
                final String name = (first ? "first" : "last") + (random.nextBoolean() ? "_value" : "");
                yield windowCall(source, name + cdb, (first ? "first_value" : "last_value") + ref, x.type(), x.bound(),
                        x.bits(), null, true);
            }
            case 6 -> windowCall(source, "count" + cdb, "count" + ref, CdbType.LONG, ROWS_BOUND, 0, null, true);
            case 7, 8 -> x.type() == CdbType.BOOLEAN ? null : windowCall(source, (roll == 7 ? "min" : "max") + cdb,
                    (roll == 7 ? "min" : "max") + ref, x.type(), x.bound(), x.bits(), null, true);
            case 9 -> windowCall(source, "count()", "count(*)", CdbType.LONG, ROWS_BOUND, 0, null, true);
            default -> x.isNumber() ? windowCall(source, (roll == 10 ? "sum" : "avg") + cdb,
                    (roll == 10 ? "sum" : "avg") + '(' + x.ref() + "::DOUBLE)", CdbType.DOUBLE, 0, SqlExpr.ANY_BITS,
                    x.ref() + "::DOUBLE", true) : null;
        };
    }

    private Body withSubquery() {
        final Source source = random.percent(85) ? anySource() : join(random.nextBoolean());
        final Source inner = source("z");
        final SqlExpr x = expressions.column(source.columns, SqlExpr::isKey);
        final SqlExpr y = expressions.column(inner.columns, x::pairsWith);
        final SqlExpr test = maybeTest(inner.columns);
        final int form = random.nextInt(10);
        final String word = form == 0 ? "SELECT DISTINCT " : "SELECT ";
        final String tail = form == 1 ? " GROUP BY " : "";
        String cdb = word + y.cdb() + " FROM " + inner.cdb + where(test, false) + (form == 1 ? tail + y.cdb() : "");
        String ref = word + y.ref() + " FROM " + inner.ref + where(test, true) + (form == 1 ? tail + y.ref() : "");
        if (form == 2) {
            final String operator = ' ' + SET_OPERATORS.get(random.nextInt(SET_OPERATORS.size())) + ' ';
            final Source other = source("y");
            final SqlExpr z = expressions.column(other.columns, y::pairsWith);
            cdb += operator + "SELECT " + z.cdb() + " FROM " + other.cdb;
            ref += operator + "SELECT " + z.ref() + " FROM " + other.ref;
        } else if (form == 3) {
            final Limit limit = limit();
            cdb += limit.cdb;
            ref = limit.of(ref, orderBy(inner.order, limit.reversed));
        }
        SqlExpr in = SqlDialects.inQuery(x, cdb, ref, random.percent(40));
        if (random.percent(40)) {
            in = SqlDialects.and(in, expressions.test(source.columns, 1), random.percent(60));
        }
        return rows(source, random.percent(15) ? SqlDialects.not(in) : in, false);
    }

    /// A query without its `ORDER BY`: the outputs are named `c0`, `c1`, …, `keys` tell its rows apart when `unique`,
    /// `stored` counts the reference's extra columns `o0`, … of cdb's row order.
    private record Body(
            String cdb, String ref, List<SqlExpr> outputs, boolean unique, List<Integer> keys, int stored,
            Names names) {
    }

    /// A `LIMIT`: rows `from` to `to`, `to` not among them. "`LIMIT -3`: the last 3 rows" is the reference's first 3 of
    /// the reverse order. The reference numbers its rows instead of a `LIMIT` of its own: DuckDB 2.0.1 was seen to
    /// answer 4 rows to a `LIMIT 3` over a `LEFT JOIN` with an empty table.
    private record Limit(String cdb, int from, int to, boolean reversed) {
        private static final Limit NONE = new Limit("", 0, 0, false);

        private String of(final String select, final String orderBy) {
            return this == NONE ? select + orderBy : select + " QUALIFY row_number() OVER (" + orderBy.strip()
                    + ") BETWEEN " + (from + 1) + " AND " + to + orderBy;
        }
    }

    /// What an `ORDER BY` may call an output.
    private enum Names {
        EXPRESSIONS, ALIASES, ALIASES_AND_EXPRESSIONS
    }

    /// What a sort key says of its NULLs, and whether they come first.
    private record Nulls(String cdb, boolean first) {
    }

    /// The `FROM` part of a query: its text, the columns it brings into scope, the reference's sort keys for cdb's row
    /// order (none when it has no such order), and whether cdb's documentation fixes that order.
    private record Source(String cdb, String ref, List<SqlExpr> columns, List<String> order, boolean stored) {
    }
}
