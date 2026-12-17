package dev.marregui.cdb.json;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;

/** An immutable predicate compiled from the body of a JSON array lambda. */
public final class JsonPredicate {

    private final String source;
    private final Test test;

    private JsonPredicate(final Test test, final String source) {
        this.test = test;
        this.source = source;
    }

    public static JsonPredicate comparison(final List<Step> path, final Operator op, final Object literal) {
        return new JsonPredicate(new Comparison(List.copyOf(path), op,
                literal instanceof String text ? new TextLiteral(text) : literal), "");
    }

    public static JsonPredicate truthy(final List<Step> path) {
        return new JsonPredicate(new Truthiness(List.copyOf(path)), "");
    }

    public static JsonPredicate not(final JsonPredicate operand) {
        return new JsonPredicate(new Negation(operand.test), "");
    }

    public static JsonPredicate connective(final List<JsonPredicate> operands, final boolean and) {
        return new JsonPredicate(new Connective(operands.stream().map(p -> p.test).toList(), and), "");
    }

    /** Preserves the SQL spelling for EXPLAIN. */
    public JsonPredicate named(final String sql) {
        return new JsonPredicate(test, sql);
    }

    @Override
    public String toString() {
        return source;
    }

    @Override
    public boolean equals(final Object other) {
        return other instanceof JsonPredicate predicate && test.equals(predicate.test);
    }

    @Override
    public int hashCode() {
        return test.hashCode();
    }

    public JsonPredicate compareBoolean(final Operator op, final Object literal) {
        return new JsonPredicate(new BooleanComparison(test, op, literal), "");
    }

    /** The input is one array. Non-arrays and malformed input yield false, including for ALL. */
    public boolean testArray(
            final Json json,
            final byte[] bytes,
            final int from,
            final int to,
            final boolean all
    ) {
        final int start = Json.whitespace(bytes, from, to);
        if (start == to || bytes[start] != '[' || json.invalidAt(bytes, start, to) != Json.VALID) {
            return false;
        }
        int p = Json.whitespace(bytes, start + 1, to);
        while (bytes[p] != ']') {
            final int end = json.value(bytes, p, to);
            final boolean match = test.evaluate(json, bytes, p, end) == Truth.TRUE;
            if (match != all) {
                return !all;
            }
            p = Json.whitespace(bytes, end, to);
            if (bytes[p] == ',') {
                p = Json.whitespace(bytes, p + 1, to);
            }
        }
        return all;
    }

    private static int readPath(
            final List<Step> path,
            final Json json,
            final byte[] bytes,
            final int from,
            final int to
    ) {
        int p = from;
        for (int i = 0; i < path.size(); i++) {
            final Step step = path.get(i);
            final JsonPath part = step.path();
            p = part.isIndex(0) ? json.element(bytes, p, to, part.index(0)) : json.member(bytes, p, to, part.key(0));
            if (p < 0) {
                if (step.optional()) {
                    return p;
                }
                throw new CdbException("cannot read JSON lambda path [step=" + step.name() + ']', -1);
            }
        }
        return p;
    }

    public record Step(JsonPath path, boolean optional, String name) {
    }

    public enum Operator {
        EQ, NE, LT, LE, GT, GE
    }

    public enum SqlNull {
        VALUE
    }

    private enum Truth {
        TRUE, FALSE, UNKNOWN;

        static Truth of(final boolean b) {
            return b ? TRUE : FALSE;
        }
    }

    private sealed interface Test {

        Truth evaluate(Json json, byte[] bytes, int from, int to);
    }

    private record Truthiness(List<Step> path) implements Test {

        @Override
        public Truth evaluate(final Json json, final byte[] bytes, final int from, final int to) {
            final int p = readPath(path, json, bytes, from, to);
            if (p < 0) {
                return Truth.UNKNOWN;
            }
            return switch (bytes[p]) {
                case 'n', 'f' -> Truth.FALSE;
                case 't', '{', '[' -> Truth.TRUE;
                case '"' -> Truth.of(bytes[p + 1] != '"');
                default -> {
                    final int end = json.value(bytes, p, to);
                    yield Truth.of(!json.numericValue(bytes, p, end).isZero());
                }
            };
        }
    }

    private record BooleanComparison(Test operand, Operator op, Object literal) implements Test {

        @Override
        public Truth evaluate(final Json json, final byte[] bytes, final int from, final int to) {
            final Truth value = operand.evaluate(json, bytes, from, to);
            if (value == Truth.UNKNOWN || literal == SqlNull.VALUE || op != Operator.EQ && op != Operator.NE) {
                return Truth.UNKNOWN;
            }
            final boolean equal = literal instanceof Boolean b && b == (value == Truth.TRUE);
            return Truth.of(equal == (op == Operator.EQ));
        }
    }

    private record Comparison(List<Step> path, Operator op, Object literal) implements Test {

        @Override
        public Truth evaluate(final Json json, final byte[] bytes, final int from, final int to) {
            final int p = readPath(path, json, bytes, from, to);
            if (p < 0 || literal == SqlNull.VALUE) {
                return Truth.UNKNOWN;
            }
            final byte first = bytes[p];
            final boolean number = first == '-' || first >= '0' && first <= '9';
            if (literal instanceof JsonNumber expected && number) {
                final int end = json.value(bytes, p, to);
                final int cmp = json.numericValue(bytes, p, end).compareTo(expected);
                return Truth.of(switch (op) {
                    case EQ -> cmp == 0;
                    case NE -> cmp != 0;
                    case LT -> cmp < 0;
                    case LE -> cmp <= 0;
                    case GT -> cmp > 0;
                    case GE -> cmp >= 0;
                });
            }
            if (op != Operator.EQ && op != Operator.NE) {
                return Truth.UNKNOWN;
            }
            final boolean equal = switch (literal) {
                case null -> first == 'n';
                case Boolean b -> first == (b ? 't' : 'f');
                case TextLiteral s -> first == '"' && equalText(json, bytes, p, json.value(bytes, p, to), s.utf8);
                default -> false;
            };
            return Truth.of(equal == (op == Operator.EQ));
        }

        private static boolean equalText(
                final Json json,
                final byte[] bytes,
                final int from,
                final int to,
                final byte[] expected
        ) {
            final int length = json.unescape(bytes, from + 1, to - 1);
            return length == Json.RAW
                    ? Arrays.equals(bytes, from + 1, to - 1, expected, 0, expected.length)
                    : Arrays.equals(json.buffer(), 0, length, expected, 0, expected.length);
        }
    }

    private record TextLiteral(String text, byte[] utf8) {

        private TextLiteral(final String text) {
            this(text, text.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof TextLiteral literal && text.equals(literal.text);
        }

        @Override
        public int hashCode() {
            return text.hashCode();
        }
    }

    private record Negation(Test operand) implements Test {

        @Override
        public Truth evaluate(final Json json, final byte[] bytes, final int from, final int to) {
            return switch (operand.evaluate(json, bytes, from, to)) {
                case TRUE -> Truth.FALSE;
                case FALSE -> Truth.TRUE;
                case UNKNOWN -> Truth.UNKNOWN;
            };
        }
    }

    private record Connective(List<Test> operands, boolean and) implements Test {

        @Override
        public Truth evaluate(final Json json, final byte[] bytes, final int from, final int to) {
            final Truth shortCircuit = and ? Truth.FALSE : Truth.TRUE;
            boolean unknown = false;
            for (int i = 0; i < operands.size(); i++) {
                final Truth result = operands.get(i).evaluate(json, bytes, from, to);
                if (result == shortCircuit) {
                    return result;
                }
                unknown |= result == Truth.UNKNOWN;
            }
            return unknown ? Truth.UNKNOWN : Truth.of(and);
        }
    }
}
