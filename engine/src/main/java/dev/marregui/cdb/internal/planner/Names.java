package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonPredicate;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;

/**
 * Output column names as QuestDB derives them from the expression text (read live from {@code /exec}, 2026-11-14):
 * {@code count()}, {@code sum(x)}, {@code x + 1}, {@code round(sum(x), 2)}, {@code x::DOUBLE}, {@code -(x)},
 * {@code not(x > 1)}, {@code concat('a', x, 'b')} for {@code ||}, {@code x = NULL} for {@code IS NULL},
 * {@code switch(x, 1, 'a', 'b')} for a CASE with an operand; a lone column keeps its name as written, without its
 * qualifier. Numbers print as Java prints them ({@code 1.6e6} as {@code 1600000.0}), where QuestDB keeps the text.
 */
final class Names {

    private Names() {
    }

    /** The name QuestDB gives an unaliased select item. */
    static String of(final Ast.Expr expr) {
        if (expr instanceof Ast.Ident(final List<String> parts, final int _)) {
            return parts.getLast();
        }
        if (expr instanceof Ast.ScalarQuery(final Ast.QueryBody body, final String _, final int _)
                && body instanceof final Ast.Select select) {
            // as PostgreSQL names it: by the subquery's one column
            final Ast.SelectItem item = select.items().getFirst();
            return item.alias() == null ? of(item.expr()) : item.alias();
        }
        return text(expr, false);
    }

    /**
     * The expression's text. When {@code canonical}, equal texts are the same expression: each part of an identifier
     * is lower-cased and quoted, so no column's name reads as another expression, and an operand that is a test of its
     * own stands in parentheses. A subquery's canonical text is its tokens as written, so the same subquery in another
     * case of letters differs.
     */
    static String text(final Ast.Expr expr, final boolean canonical) {
        final StringBuilder sink = new StringBuilder();
        put(sink, expr, canonical);
        return sink.toString();
    }

    /**
     * {@code names} made unique as QuestDB makes them: a repeated derived name gets {@code _2}, {@code _3}; a repeated
     * alias is an error. {@code aliased[i]} says whether name {@code i} was written as an alias.
     */
    static List<String> unique(final List<String> names, final boolean[] aliased, final int pos) {
        final Set<String> seen = new HashSet<>();
        // where a repeated name's next search starts: the suffixes below are taken, and stay so
        final Map<String, Integer> next = new HashMap<>();
        final List<String> out = new ArrayList<>(names.size());
        for (int i = 0; i < names.size(); i++) {
            final String name = names.get(i);
            final String key = name.toLowerCase(Locale.ROOT);
            if (seen.add(key)) {
                out.add(name);
                continue;
            }
            if (aliased[i]) {
                throw new CdbException("cannot repeat column name [name=" + name + ']', pos);
            }
            int n = next.getOrDefault(key, 2);
            while (!seen.add(key + '_' + n)) {
                n++;
            }
            next.put(key, n + 1);
            out.add(name + '_' + n);
        }
        return out;
    }

    private static void put(final StringBuilder sink, final Ast.Expr expr, final boolean canonical) {
        switch (expr) {
            case Ast.Literal(final Object value, final int pos) -> {
                final CdbType type = canonical && value == null ? Binder.parameterNullType(value, pos) : null;
                if (type != null) {
                    sink.append("NULL::").append(type.sqlName());
                } else if (canonical && value instanceof String && wireKey(pos) != null) {
                    sink.append(wireKey(pos));
                    Parser.WIRE_TEXTS.get().compared(pos);
                } else if (value instanceof final Ast.JsonLiteral json) {
                    sink.append(json.sql());
                } else {
                    literal(sink, value);
                }
            }
            case Ast.Ident(final List<String> parts, final int _) -> {
                for (int i = 0; i < parts.size(); i++) {
                    sink.append(i == 0 ? "" : ".");
                    identifier(sink, parts.get(i), canonical);
                }
            }
            case Ast.Star(final String qualifier, final int _) -> {
                if (qualifier != null) {
                    identifier(sink, qualifier, canonical);
                    sink.append('.');
                }
                sink.append('*');
            }
            case Ast.Unary(final String op, final Ast.Expr operand, final int _) -> {
                sink.append(op).append('(');
                put(sink, operand, canonical);
                sink.append(')');
            }
            case Ast.Binary(final String op, final Ast.Expr left, final Ast.Expr right, final int _) ->
                    binary(sink, op, left, right, canonical);
            case Ast.Call(final String name, final List<Ast.Expr> args, final boolean _, final boolean _,
                          final Ast.Over _, final int _) when Parser.ARRAY_LITERAL.equals(name) -> {
                sink.append("ARRAY[");
                list(sink, args, canonical);
                sink.append(']');
            }
            case Ast.Call(final String name, final List<Ast.Expr> args, final boolean _, final boolean _,
                          final Ast.Over _, final int _)
                    when Parser.ARRAY_ELEMENT.equals(name) || Parser.ARRAY_SLICE.equals(name) -> {
                operand(sink, args.getFirst(), Integer.MAX_VALUE, canonical);
                sink.append('[');
                put(sink, args.get(1), canonical);
                sink.append(Parser.ARRAY_SLICE.equals(name) ? ":" : "");
                if (args.size() > 2) {
                    put(sink, args.get(2), canonical);
                }
                sink.append(']');
            }
            case Ast.Call(final String name, final List<Ast.Expr> args, final boolean distinct,
                          final boolean star, final Ast.Over over, final int _) -> {
                final boolean counted = distinct && "count".equals(name);
                final boolean absent = Parser.JSON_OBJECT_ABSENT.equals(name);
                sink.append(counted ? "count_distinct" : absent ? "json_object" : name).append('(');
                // the name QuestDB derives drops DISTINCT and OVER; the canonical text keeps them, so that calls
                // which differ only there stay apart
                if (canonical && distinct && !counted) {
                    sink.append("distinct ");
                }
                if (!star) {
                    // the columns a JSON lambda reads follow it as arguments nobody wrote
                    final boolean lambda = args.size() > 2
                            && args.get(1) instanceof Ast.Literal(final Object body, final int _)
                            && body instanceof JsonPredicate;
                    list(sink, lambda && !canonical ? args.subList(0, 2) : args, canonical);
                }
                sink.append(absent ? " absent on null" : "");
                sink.append(')');
                if (canonical && over != null) {
                    over(sink, over);
                }
            }
            case Ast.Cast(final Ast.Expr operand, final String type, final int _) -> {
                operandWithoutNullType(sink, operand, Integer.MAX_VALUE, canonical);
                sink.append("::").append(type);
            }
            case Ast.Case(final Ast.Expr operand, final List<Ast.When> whens, final Ast.Expr otherwise, final int _) ->
                    caseOf(sink, operand, whens, otherwise, canonical);
            case Ast.In(final Ast.Expr operand, final List<Ast.Expr> values, final Ast.QueryBody query,
                        final String text, final boolean not, final int _) -> {
                negated(sink, not);
                operand(sink, operand, precedence("="), canonical);
                sink.append(" in (");
                list(sink, values, canonical);
                if (canonical && query != null) {
                    sink.append(text);
                }
                sink.append(')');
                closeNegated(sink, not);
            }
            case Ast.Between(final Ast.Expr operand, final Ast.Expr low, final Ast.Expr high, final boolean not,
                             final int _) -> {
                negated(sink, not);
                operand(sink, operand, precedence("="), canonical);
                sink.append(" between (");
                put(sink, low, canonical);
                sink.append(", ");
                put(sink, high, canonical);
                sink.append(')');
                closeNegated(sink, not);
            }
            case Ast.IsNull(final Ast.Expr operand, final boolean not, final int _) -> {
                operandWithoutNullType(sink, operand, precedence("="), canonical);
                sink.append(not ? " != NULL" : " = NULL");
            }
            case Ast.Like(final Ast.Expr operand, final Ast.Expr pattern, final boolean not,
                          final boolean caseInsensitive, final int _) -> {
                negated(sink, not);
                operand(sink, operand, precedence("="), canonical);
                sink.append(caseInsensitive ? " ilike " : " like ");
                operand(sink, pattern, precedence("="), canonical);
                closeNegated(sink, not);
            }
            case Ast.ScalarQuery(final Ast.QueryBody _, final String text, final int _) ->
                    sink.append('(').append(canonical ? text : "select").append(')');
        }
    }

    /** What tells a wire's parameter at {@code pos} from a constant that says the same; null where nothing has to. */
    private static String wireKey(final int pos) {
        return Parser.WIRE_TEXTS.isBound() ? Parser.WIRE_TEXTS.get().key(pos) : null;
    }

    /** A cast or null predicate has the same result for a NULL literal of any source type. */
    private static void operandWithoutNullType(
            final StringBuilder sink, final Ast.Expr expr, final int min, final boolean canonical
    ) {
        if (expr instanceof Ast.Literal(final Object value, final int _) && value == null) {
            sink.append("NULL");
        } else {
            operand(sink, expr, min, canonical);
        }
    }

    private static void identifier(final StringBuilder sink, final String part, final boolean canonical) {
        if (canonical) {
            sink.append('"').append(part.toLowerCase(Locale.ROOT).replace("\"", "\"\"")).append('"');
        } else {
            sink.append(part);
        }
    }

    private static void literal(final StringBuilder sink, final Object value) {
        switch (value) {
            case null -> sink.append("NULL");
            case String s -> sink.append('\'').append(s.replace("'", "''")).append('\'');
            case Long l when l < 0 -> sink.append("-(").append(-l).append(')');
            case Double d when d < 0 -> sink.append("-(").append(-d).append(')');
            default -> sink.append(value);
        }
    }

    /** {@code ||} chains print as one {@code concat(…)}, as QuestDB prints them. */
    private static void binary(
            final StringBuilder sink,
            final String op,
            final Ast.Expr left,
            final Ast.Expr right,
            final boolean canonical
    ) {
        if ("||".equals(op)) {
            final List<Ast.Expr> parts = new ArrayList<>();
            flattenConcat(left, parts);
            flattenConcat(right, parts);
            sink.append("concat(");
            list(sink, parts, canonical);
            sink.append(')');
            return;
        }
        final int p = precedence(op);
        operand(sink, left, p, canonical);
        sink.append(' ').append(op).append(' ');
        operand(sink, right, p + 1, canonical);
    }

    private static void flattenConcat(final Ast.Expr expr, final List<Ast.Expr> parts) {
        if (expr instanceof Ast.Binary(final String op, final Ast.Expr l, final Ast.Expr r, final int _)
                && "||".equals(op)) {
            flattenConcat(l, parts);
            flattenConcat(r, parts);
        } else {
            parts.add(expr);
        }
    }

    /**
     * {@code expr} in parentheses when it binds looser than {@code min}, and when {@code canonical} also when it is a
     * test, whose text does not say where it ends: {@code (a = b) is null} and {@code a = (b is null)} read alike.
     */
    private static void operand(final StringBuilder sink, final Ast.Expr expr, final int min, final boolean canonical) {
        final boolean parens = switch (expr) {
            case Ast.Binary(final String op, final Ast.Expr _, final Ast.Expr _, final int _) ->
                    !"||".equals(op) && precedence(op) < min;
            case Ast.In _, Ast.Between _, Ast.IsNull _, Ast.Like _ -> canonical;
            case Ast.Literal _, Ast.Ident _, Ast.Star _, Ast.Unary _, Ast.Call _, Ast.Cast _, Ast.Case _,
                 Ast.ScalarQuery _ -> false;
        };
        if (parens) {
            sink.append('(');
        }
        put(sink, expr, canonical);
        if (parens) {
            sink.append(')');
        }
    }

    private static void caseOf(
            final StringBuilder sink,
            final Ast.Expr operand,
            final List<Ast.When> whens,
            final Ast.Expr otherwise,
            final boolean canonical
    ) {
        // the name QuestDB derives reads as a call of a function switch; the canonical text keeps the two apart
        if (operand != null && !canonical) {
            sink.append("switch(");
            put(sink, operand, false);
            for (final Ast.When w : whens) {
                sink.append(", ");
                put(sink, w.condition(), false);
                sink.append(", ");
                put(sink, w.value(), false);
            }
            if (otherwise != null) {
                sink.append(", ");
                put(sink, otherwise, false);
            }
            sink.append(')');
            return;
        }
        sink.append("case");
        if (operand != null) {
            sink.append(' ');
            put(sink, operand, true);
        }
        for (final Ast.When w : whens) {
            sink.append(" when ");
            put(sink, w.condition(), canonical);
            sink.append(" then ");
            put(sink, w.value(), canonical);
        }
        if (otherwise != null) {
            sink.append(" else ");
            put(sink, otherwise, canonical);
        }
        sink.append(" end");
    }

    private static void list(final StringBuilder sink, final List<Ast.Expr> exprs, final boolean canonical) {
        for (int i = 0; i < exprs.size(); i++) {
            if (i > 0) {
                sink.append(", ");
            }
            put(sink, exprs.get(i), canonical);
        }
    }

    // canonical only: a window's partition and order, each order item with its direction
    private static void over(final StringBuilder sink, final Ast.Over over) {
        sink.append(" over(partition by ");
        list(sink, over.partitionBy(), true);
        sink.append(" order by ");
        for (int i = 0; i < over.orderBy().size(); i++) {
            if (i > 0) {
                sink.append(", ");
            }
            put(sink, over.orderBy().get(i).expr(), true);
            sink.append(over.orderBy().get(i).descending() ? " desc" : " asc");
        }
        sink.append(')');
    }

    private static void negated(final StringBuilder sink, final boolean not) {
        if (not) {
            sink.append("not(");
        }
    }

    private static void closeNegated(final StringBuilder sink, final boolean not) {
        if (not) {
            sink.append(')');
        }
    }

    /** The parser's precedence, loosest first: OR, AND, comparison, {@code + -}, {@code * / %}. */
    private static int precedence(final String op) {
        return switch (op) {
            case "or" -> 1;
            case "and" -> 2;
            case "=", "!=", "<", "<=", ">", ">=" -> 4;
            case "+", "-" -> 6;
            case "*", "/", "%" -> 7;
            default -> 5;
        };
    }
}
