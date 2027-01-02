package dev.marregui.cdb.internal.expr;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;

import static org.assertj.core.api.Assertions.assertThat;

/// Every name in the scalar registry is sorted into row-local or not, and [Functions#rowLocal] answers each as its
/// list says. A new entry fails this test until it is put in one list, and a definition whose `rowLocal` and
/// `cannotFail` flags were swapped fails it here or in [FunctionsCannotFailTest].
class ScalarFunctionsFlagsTest {

    private static final Set<String> NOT_ROW_LOCAL = Set.of("rnd_symbol", "rnd_double", "rnd_uuid4",
            "timestamp_sequence");
    private static final Set<String> ROW_LOCAL = Set.of("abs", "round", "ceil", "ceiling", "floor", "coalesce",
            "concat", "||", "substring",
            "replace", "length", "upper", "lower", "to_str", "json_extract", "json_extract_json", "json_type",
            "json_array_length", "json_array", "json_object", "json_object absent on null", "split_part",
            "json_exists", "json_contains", "json_remove",
            "json_scalar", "json_schema_errors", "json_set", "json_project", "now", "dateadd",
            "datediff", "timestamp_floor", "date_trunc", "hour", "array element", "array literal", "array slice",
            "array_avg", "array_count", "array_cum_sum", "array_max", "array_min", "array_position", "array_sum",
            "dim_length", "dot_product", "convert_from", "convert_to", "decode", "encode", "wrapping_add",
            "wrapping_sub", "wrapping_mul", "wrapping_neg", "wrapping_dateadd", "wrapping_array_sum",
            "wrapping_array_cum_sum", "wrapping_dot_product", "truncating_cast", "round_half_up");

    /// The two lists are disjoint and together are exactly the registry's names.
    @Test
    void everyRegisteredFunctionIsListedOnce() {
        final Set<String> all = new TreeSet<>(ROW_LOCAL);
        all.addAll(NOT_ROW_LOCAL);
        assertThat(all).hasSize(ROW_LOCAL.size() + NOT_ROW_LOCAL.size());
        assertThat(all).isEqualTo(new TreeSet<>(ScalarFunctions.names()));
    }

    /// Each name's definition, and a call of it over a column, is row-local exactly when its list says so.
    @Test
    void eachFunctionIsRowLocalAsListed() {
        final Bound x = new Bound.Column(0, CdbType.LONG);
        for (final String name : ScalarFunctions.names()) {
            final boolean listed = ROW_LOCAL.contains(name);
            assertThat(ScalarFunctions.get(name).rowLocal()).as(name).isEqualTo(listed);
            assertThat(Functions.rowLocal(new Bound.Call(name, List.of(x), CdbType.LONG))).as(name).isEqualTo(listed);
        }
    }
}
