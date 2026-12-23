package dev.marregui.cdb.internal.json;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import dev.marregui.cdb.CdbException;

/** A value in the body of a JSON array lambda: an element's path, a literal, a column of the row or arithmetic. */
public sealed interface JsonOperand {

    /** The value for the element in scope, in {@code scratch} or in an object of its own, only read by the caller. */
    JsonValue load(JsonEvaluator scope, JsonValue scratch);

    /** The value {@code steps} reach from the element of the {@code depth}-th enclosing lambda, the outermost 0. */
    static JsonOperand path(final int depth, final List<Step> steps) {
        return new Path(depth, List.copyOf(steps));
    }

    /** A {@link JsonNumber}, a String, a Boolean, null for JSON null or {@link SqlNull}. */
    static JsonOperand literal(final Object value) {
        final JsonValue loaded = new JsonValue();
        switch (value) {
            case null -> loaded.setNull();
            case JsonNumber number -> loaded.setNumber(number);
            case String text -> {
                final byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
                loaded.setText(utf8, 0, utf8.length);
            }
            case Boolean truth -> loaded.setBoolean(truth);
            case SqlNull _ -> loaded.setAbsent();
            default -> throw new CdbException("cannot use literal in a JSON lambda [value=" + value + ']', -1);
        }
        return new Literal(value, loaded);
    }

    /** The {@code index}-th column of the row the lambda's call takes after the lambda. */
    static JsonOperand column(final int index) {
        return new Column(index);
    }

    /** Exact {@code +}, {@code -} or {@code *}; absent unless both sides are numbers. */
    static JsonOperand arithmetic(final char operator, final JsonOperand left, final JsonOperand right) {
        return new Arithmetic(operator, left, right);
    }

    /** True for a path or a column, which a lambda may test on its own. */
    default boolean isReference() {
        return this instanceof Path || this instanceof Column;
    }

    /** False for a literal that {@code <} and its kin can never order: they order two numbers or two strings. */
    default boolean isOrderable() {
        return !(this instanceof Literal(final Object value, final JsonValue _))
                || value instanceof JsonNumber || value instanceof String || value == SqlNull.VALUE;
    }

    /** One step of a path: {@code name} is how an error names it. */
    record Step(JsonPath path, boolean optional, String name) {
    }

    /** A bound SQL NULL, which makes any comparison unknown; JSON {@code null} is a value. */
    enum SqlNull {
        VALUE
    }

    /** See {@link #path}. */
    record Path(int depth, List<Step> steps) implements JsonOperand {

        @Override
        public JsonValue load(final JsonEvaluator scope, final JsonValue scratch) {
            final byte[] bytes = scope.bytes(depth);
            final int to = scope.end(depth);
            int p = scope.start(depth);
            for (int i = 0; i < steps.size(); i++) {
                final Step step = steps.get(i);
                final JsonPath part = step.path();
                p = part.isIndex(0) ? scope.json().element(bytes, p, to, part.index(0))
                        : scope.json().member(bytes, p, to, part.key(0));
                if (p < 0) {
                    if (step.optional() || i == steps.size() - 1) {
                        scratch.setAbsent();
                        return scratch;
                    }
                    throw new CdbException("cannot read JSON lambda path [step=" + step.name() + ']', -1);
                }
            }
            scratch.read(scope.json(), bytes, p, to);
            return scratch;
        }
    }

    /** See {@link #literal}; {@code loaded} is read-only once built, so threads share it. */
    record Literal(Object value, JsonValue loaded) implements JsonOperand {

        @Override
        public JsonValue load(final JsonEvaluator scope, final JsonValue scratch) {
            return loaded;
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof Literal(final Object that, final JsonValue _)
                    && Objects.equals(value, that);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(value);
        }
    }

    /** See {@link #column}. */
    record Column(int index) implements JsonOperand {

        @Override
        public JsonValue load(final JsonEvaluator scope, final JsonValue scratch) {
            return scope.column(index);
        }
    }

    /** See {@link #arithmetic}. */
    record Arithmetic(char operator, JsonOperand left, JsonOperand right) implements JsonOperand {

        @Override
        public JsonValue load(final JsonEvaluator scope, final JsonValue scratch) {
            final BigDecimal a = left.load(scope, scratch).decimal();
            final BigDecimal b = a == null ? null : right.load(scope, scratch).decimal();
            if (b == null) {
                scratch.setAbsent();
                return scratch;
            }
            scratch.setDecimal(switch (operator) {
                case '+' -> a.add(b);
                case '-' -> a.subtract(b);
                default -> a.multiply(b);
            });
            return scratch;
        }
    }
}
