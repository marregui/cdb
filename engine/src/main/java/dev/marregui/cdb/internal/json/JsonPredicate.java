package dev.marregui.cdb.internal.json;

import java.util.List;

/**
 * An immutable predicate compiled from the body of a JSON array lambda. Its truth has three values: a comparison with
 * an absent value is unknown, {@code and}, {@code or} and {@code not} combine unknowns as SQL does, and an element
 * matches only when the whole body is true.
 */
public final class JsonPredicate {

    private final String source;
    private final Test test;

    private JsonPredicate(final Test test, final String source) {
        this.test = test;
        this.source = source;
    }

    public static JsonPredicate comparison(final JsonOperand left, final Operator op, final JsonOperand right) {
        return new JsonPredicate(new Comparison(left, op, right), "");
    }

    /** {@code pattern} is not re-pointed afterwards; unknown unless the operand is a string. */
    public static JsonPredicate like(
            final JsonOperand operand,
            final String text,
            final TextPattern pattern,
            final boolean ignoreCase
    ) {
        return new JsonPredicate(new Like(operand, text, pattern, ignoreCase), "");
    }

    /** {@code json_any} or {@code json_all} inside a lambda; {@code depth} counts the lambdas around it. */
    public static JsonPredicate quantified(
            final JsonOperand array,
            final JsonPredicate body,
            final boolean all,
            final int depth
    ) {
        return new JsonPredicate(new Quantified(array, body.test, all, depth), "");
    }

    public static JsonPredicate truthy(final JsonOperand operand) {
        return new JsonPredicate(new Truthiness(operand), "");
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

    /** True when the element in {@code scope} matches. */
    boolean matches(final JsonEvaluator scope) {
        return test.evaluate(scope) == Truth.TRUE;
    }

    public enum Operator {
        EQ, NE, LT, LE, GT, GE
    }

    private enum Truth {
        TRUE, FALSE, UNKNOWN;

        static Truth of(final boolean b) {
            return b ? TRUE : FALSE;
        }
    }

    private sealed interface Test {

        Truth evaluate(JsonEvaluator scope);
    }

    private record Truthiness(JsonOperand operand) implements Test {

        @Override
        public Truth evaluate(final JsonEvaluator scope) {
            final JsonValue value = operand.load(scope, scope.left());
            return value.isAbsent() ? Truth.UNKNOWN : Truth.of(value.isTruthy());
        }
    }

    private record BooleanComparison(Test operand, Operator op, Object literal) implements Test {

        @Override
        public Truth evaluate(final JsonEvaluator scope) {
            final Truth value = operand.evaluate(scope);
            if (value == Truth.UNKNOWN || literal == JsonOperand.SqlNull.VALUE
                    || op != Operator.EQ && op != Operator.NE) {
                return Truth.UNKNOWN;
            }
            final boolean equal = literal instanceof Boolean b && b == (value == Truth.TRUE);
            return Truth.of(equal == (op == Operator.EQ));
        }
    }

    private record Comparison(JsonOperand left, Operator op, JsonOperand right) implements Test {

        @Override
        public Truth evaluate(final JsonEvaluator scope) {
            final JsonValue a = left.load(scope, scope.left());
            if (a.isAbsent()) {
                return Truth.UNKNOWN;
            }
            final JsonValue b = right.load(scope, scope.right());
            if (b.isAbsent()) {
                return Truth.UNKNOWN;
            }
            final boolean equality = op == Operator.EQ || op == Operator.NE;
            final int order = equality ? a.compare(b, scope.equality()) : a.order(b);
            if (!equality && order == JsonValue.DIFFERENT) {
                return Truth.UNKNOWN;
            }
            return Truth.of(switch (op) {
                case EQ -> order == 0;
                case NE -> order != 0;
                case LT -> order < 0;
                case LE -> order <= 0;
                case GT -> order > 0;
                case GE -> order >= 0;
            });
        }
    }

    private record Like(JsonOperand operand, String text, TextPattern pattern, boolean ignoreCase) implements Test {

        @Override
        public Truth evaluate(final JsonEvaluator scope) {
            final String value = operand.load(scope, scope.left()).text();
            return value == null ? Truth.UNKNOWN : Truth.of(pattern.matches(value, ignoreCase, scope.work()));
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof Like like && operand.equals(like.operand) && text.equals(like.text)
                    && ignoreCase == like.ignoreCase;
        }

        @Override
        public int hashCode() {
            return 31 * operand.hashCode() + text.hashCode();
        }
    }

    private record Quantified(JsonOperand array, Test body, boolean all, int depth) implements Test {

        @Override
        public Truth evaluate(final JsonEvaluator scope) {
            final JsonValue value = array.load(scope, scope.left());
            // a text column is read as JSON, as at the top level; a missing array has no element to match
            if (!value.isArray() && !(array instanceof JsonOperand.Column && value.spellsArray(scope.json()))) {
                return Truth.FALSE;
            }
            // the body loads its own values into the scratch that holds this one
            final byte[] bytes = value.bytes();
            final int to = value.end();
            int p = JsonEvaluator.firstElement(bytes, value.start(), to);
            while (bytes[p] != ']') {
                final int end = scope.json().value(bytes, p, to);
                scope.enter(depth, bytes, p, end);
                if ((body.evaluate(scope) == Truth.TRUE) != all) {
                    return Truth.of(!all);
                }
                p = JsonEvaluator.nextElement(bytes, end, to);
            }
            return Truth.of(all);
        }
    }

    private record Negation(Test operand) implements Test {

        @Override
        public Truth evaluate(final JsonEvaluator scope) {
            return switch (operand.evaluate(scope)) {
                case TRUE -> Truth.FALSE;
                case FALSE -> Truth.TRUE;
                case UNKNOWN -> Truth.UNKNOWN;
            };
        }
    }

    private record Connective(List<Test> operands, boolean and) implements Test {

        @Override
        public Truth evaluate(final JsonEvaluator scope) {
            final Truth shortCircuit = and ? Truth.FALSE : Truth.TRUE;
            boolean unknown = false;
            for (int i = 0; i < operands.size(); i++) {
                final Truth result = operands.get(i).evaluate(scope);
                if (result == shortCircuit) {
                    return result;
                }
                unknown |= result == Truth.UNKNOWN;
            }
            return unknown ? Truth.UNKNOWN : Truth.of(and);
        }
    }
}
