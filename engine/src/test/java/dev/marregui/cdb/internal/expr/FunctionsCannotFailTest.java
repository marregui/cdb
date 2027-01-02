package dev.marregui.cdb.internal.expr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;

import static org.assertj.core.api.Assertions.assertThat;

/// Every function [Functions#compile] knows is sorted into exactly one of three lists: cannot fail, cannot fail on a
/// constant argument it checks, or can fail; and [Functions#cannotFail] answers each as its list says. The names
/// `compile` knows come from the scalar registry and the switch for SQL syntax and operators. A new function
/// fails this test until it is put in one of the lists. Rows chosen to break the true answers are in
/// `dev.marregui.cdb.internal.planner.CannotFailTest`.
class FunctionsCannotFailTest {

    private static final Set<String> CANNOT_FAIL = Set.of("now", "neg", "+", "-", "*", "/", "%", "abs", "round",
            "ceil", "ceiling", "floor",
            "and", "or", "not", "is_null", "is_not_null", "case", "coalesce", "cast", "timestamp", "||", "concat",
            "replace", "length", "upper", "lower", "hour", "json_type", "json_array_length", "array element",
            "array literal", "array slice", "array_avg", "array_count", "array_cum_sum", "array_max", "array_min",
            "array_position", "array_sum", "wrapping_add", "wrapping_sub", "wrapping_mul", "wrapping_neg",
            "wrapping_array_sum", "wrapping_array_cum_sum", "round_half_up", "truncating_cast");
    private static final Set<String> ON_CONSTANT = Set.of("like", "ilike", "dateadd", "wrapping_dateadd");
    private static final Set<String> CAN_FAIL = Set.of("=", "!=", "<", "<=", ">", ">=", "in", "not_in", "in_query",
            "each_query",
            "between", "between_symmetric", "distinct_from", "not_distinct_from",
            "dim_length", "dot_product", "wrapping_dot_product",
            "substring", "to_str", "json_extract", "json_extract_json",
            "json_exists", "json_any", "json_all", "json_filter", "json_array", "json_object",
            "json_object absent on null", "json_member", "split_part",
            "json_contains", "json_remove", "json_scalar", "json_schema_errors",
            "json_set", "json_project", "->", "->>", "convert_from", "convert_to", "decode", "encode",
            "datediff", "timestamp_floor", "date_trunc", "rnd_symbol", "rnd_double", "rnd_uuid4",
            "timestamp_sequence");

    private static final Path SOURCE = Path.of("src/main/java/dev/marregui/cdb/internal/expr/Functions.java");
    private static final Pattern CASE = Pattern.compile("case\\s+(\"[^\"]+\"(?:,\\s+\"[^\"]+\")*)\\s+->");
    private static final Pattern NAME = Pattern.compile("\"([^\"]+)\"");

    /// The three lists are disjoint and together are exactly the names `compile` dispatches on, each of which it knows
    /// when probed, while a name in none is unknown to it.
    @Test
    void everyFunctionIsListedOnce() throws IOException {
        final Set<String> all = new TreeSet<>(CANNOT_FAIL);
        all.addAll(ON_CONSTANT);
        all.addAll(CAN_FAIL);
        assertThat(all).hasSize(CANNOT_FAIL.size() + ON_CONSTANT.size() + CAN_FAIL.size());
        final Set<String> compiled = compiledNames();
        assertThat(all).isEqualTo(compiled);
        for (final String name : compiled) {
            assertThat(unknown(name)).as(name).isFalse();
        }
        assertThat(unknown("no_such_function")).isTrue();
    }

    /// Each name answers as its list says, with the arguments a call of it takes.
    @Test
    void eachFunctionAnswersAsListed() {
        final Bound x = new Bound.Column(0, CdbType.LONG);
        for (final String name : CANNOT_FAIL) {
            assertThat(Functions.cannotFail(new Bound.Call(name, List.of(x), CdbType.LONG))).as(name).isTrue();
        }
        for (final String name : CAN_FAIL) {
            assertThat(Functions.cannotFail(new Bound.Call(name, List.of(x, x), CdbType.LONG))).as(name).isFalse();
        }
        final Bound text = new Bound.Column(0, CdbType.VARCHAR);
        for (final String like : new String[] {"like", "ilike"}) {
            assertThat(Functions.cannotFail(call(like, text, constant("a%")))).as(like).isTrue();
            assertThat(Functions.cannotFail(call(like, text, text))).as(like).isTrue();
            assertThat(Functions.cannotFail(call(like, text, constant("a\\")))).as(like).isFalse();
        }
        for (final String shift : new String[] {"dateadd", "wrapping_dateadd"}) {
            assertThat(Functions.cannotFail(call(shift, constant("d"), x, x))).as(shift).isTrue();
            assertThat(Functions.cannotFail(call(shift, constant("q"), x, x))).as(shift).isFalse();
            assertThat(Functions.cannotFail(call(shift, text, x, x))).as(shift).isFalse();
        }
    }

    /// Arithmetic that cannot fail over numbers can over arrays, whose lengths may differ.
    @Test
    void arithmeticOverArraysCanFail() {
        final Bound array = new Bound.Column(0, CdbType.LONG_ARRAY);
        for (final String operator : new String[] {"+", "-", "*", "/"}) {
            assertThat(Functions.cannotFail(new Bound.Call(operator, List.of(array, array), CdbType.LONG_ARRAY)))
                    .as(operator).isFalse();
        }
    }

    /// A call that cannot fail is still one that can when it is typed JSON, as text that is no JSON fails there.
    @Test
    void callTypedJsonCanFail() {
        final Bound text = new Bound.Column(0, CdbType.VARCHAR);
        assertThat(Functions.cannotFail(new Bound.Call("cast", List.of(text), CdbType.JSON))).isFalse();
    }

    /// Converting any text to BOOLEAN returns a value.
    @Test
    void textCastToBooleanCannotFail() {
        final Bound text = new Bound.Column(0, CdbType.VARCHAR);
        assertThat(Functions.cannotFail(new Bound.Call("cast", List.of(text), CdbType.BOOLEAN))).isTrue();
    }

    /// A cast, a `case` and a `coalesce` can fail when a value of theirs converts from TIMESTAMP to TIMESTAMP_NS, whose
    /// range is shorter, or from bytes; not when the values have the call's type, or convert the other way.
    @Test
    void aConversionThatCanFail() {
        final Bound test = new Bound.Column(0, CdbType.BOOLEAN);
        final Bound micros = new Bound.Column(1, CdbType.TIMESTAMP);
        final Bound nanos = new Bound.Column(2, CdbType.TIMESTAMP_NS);
        final Bound bytes = new Bound.Column(3, CdbType.BINARY);
        for (final Bound.Call call : List.of(
                new Bound.Call("cast", List.of(micros), CdbType.TIMESTAMP_NS),
                new Bound.Call("case", List.of(test, micros, nanos), CdbType.TIMESTAMP_NS),
                new Bound.Call("case", List.of(test, nanos, micros), CdbType.TIMESTAMP_NS),
                new Bound.Call("coalesce", List.of(nanos, micros), CdbType.TIMESTAMP_NS),
                new Bound.Call("coalesce", List.of(bytes), CdbType.VARCHAR))) {
            assertThat(Functions.cannotFail(call)).as(call.toString()).isFalse();
        }
        for (final Bound.Call call : List.of(
                new Bound.Call("cast", List.of(nanos), CdbType.TIMESTAMP),
                new Bound.Call("case", List.of(test, nanos, nanos), CdbType.TIMESTAMP_NS),
                new Bound.Call("coalesce", List.of(micros, micros), CdbType.TIMESTAMP),
                new Bound.Call("coalesce", List.of(bytes, bytes), CdbType.BINARY))) {
            assertThat(Functions.cannotFail(call)).as(call.toString()).isTrue();
        }
    }

    /// Bytes joined can pass the longest array, which a concatenation of texts does not check.
    @Test
    void joiningBytesCanFail() {
        final Bound bytes = new Bound.Column(0, CdbType.BINARY);
        for (final String name : new String[] {"||", "concat"}) {
            assertThat(Functions.cannotFail(new Bound.Call(name, List.of(bytes, bytes), CdbType.BINARY))).as(name)
                    .isFalse();
        }
    }

    private static Set<String> compiledNames() throws IOException {
        final String source = Files.readString(SOURCE);
        final int from = source.indexOf("private static VectorFn call(");
        final int to = source.indexOf("private static", from + 1);
        assertThat(from).isPositive();
        final Set<String> names = new TreeSet<>();
        final Matcher labels = CASE.matcher(source.substring(from, to));
        while (labels.find()) {
            final Matcher name = NAME.matcher(labels.group(1));
            while (name.find()) {
                names.add(name.group(1));
            }
        }
        assertThat(names).doesNotContainAnyElementsOf(ScalarFunctions.names());
        names.addAll(ScalarFunctions.names());
        return names;
    }

    // compile refuses only a name it does not know as unknown; any other refusal is of the arguments
    private static boolean unknown(final String name) {
        try {
            final CdbType type = name.equals("array literal") ? CdbType.LONG_ARRAY : CdbType.LONG;
            Functions.compile(new Bound.Call(name, List.of(), type), 0L);
            return false;
        } catch (final CdbException e) {
            return e.getMessage().startsWith("unknown function");
        }
    }

    private static Bound.Call call(final String name, final Bound... args) {
        return new Bound.Call(name, List.of(args), CdbType.BOOLEAN);
    }

    private static Bound constant(final String text) {
        return new Bound.Constant(text, CdbType.VARCHAR);
    }
}
