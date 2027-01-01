package dev.marregui.cdb.internal.expr;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.sql.Parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The argument types each function refuses, with its name and the types in the message, and the types it gives for
/// those it takes.
class SignaturesRefusalTest {

    /// A call with too few or too many arguments, or a type the function has no meaning for.
    @ParameterizedTest
    @ValueSource(strings = {
        "now LONG", "abs VARCHAR", "round DOUBLE DOUBLE", "round VARCHAR", "coalesce LONG", "coalesce LONG VARCHAR",
        "coalesce VARCHAR LONG", "coalesce VARCHAR LONG LONG", "coalesce LONG_ARRAY LONG",
        "json_contains VARCHAR VARCHAR",
        "|| BINARY VARCHAR", "dot_product LONG LONG_ARRAY", "dot_product LONG_ARRAY LONG",
        "json_array BINARY", "json_object VARCHAR", "json_object VARCHAR BINARY", "json_object LONG LONG",
        "json_object JSON LONG", "json_project VARCHAR LONG", "json_project VARCHAR",
        "json_project VARCHAR VARCHAR VARCHAR VARCHAR", "rnd_symbol LONG", "timestamp_sequence DOUBLE LONG",
        "timestamp_sequence TIMESTAMP DOUBLE", "timestamp_sequence BOOLEAN LONG", "length LONG",
        "+ BOOLEAN LONG", "+ LONG", "+ TIMESTAMP TIMESTAMP", "+ TIMESTAMP DOUBLE",
        "- LONG TIMESTAMP", "* TIMESTAMP LONG", "% LONG", "% LONG_ARRAY LONG",
        "neg VARCHAR", "neg LONG LONG", "= LONG BOOLEAN", "= LONG", "< LONG_ARRAY LONG", "= UUID LONG",
        "= TIMESTAMP DOUBLE", "and BOOLEAN LONG", "and BOOLEAN", "not LONG", "in LONG", "in LONG BOOLEAN",
        "between LONG LONG", "between LONG LONG BOOLEAN", "is_null", "is_null LONG LONG", "like LONG VARCHAR",
        "like VARCHAR LONG", "like VARCHAR", "case BOOLEAN", "case LONG LONG", "case BOOLEAN LONG VARCHAR",
        "->> LONG LONG", "->> JSON DOUBLE", "-> JSON", "lag", "lag LONG DOUBLE",
        "lag LONG LONG LONG LONG", "lag JSON LONG TIMESTAMP",
        "lag TIMESTAMP LONG JSON", "lag UUID LONG VARCHAR", "lag VARCHAR LONG UUID", "lead LONG_ARRAY LONG LONG",
        "lead LONG LONG BINARY", "= BINARY LONG_ARRAY", "first_value", "row_number LONG",
        "count LONG LONG", "count_distinct", "sum VARCHAR", "sum", "avg BOOLEAN", "min BOOLEAN", "max LONG_ARRAY",
        "first", "approx_percentile LONG", "approx_percentile LONG DOUBLE LONG LONG",
        "approx_percentile VARCHAR DOUBLE",
        "percentile_disc LONG", "percentile_cont VARCHAR DOUBLE", "percentile_cont LONG VARCHAR",
        "percentile_cont LONG",
        "json_array_agg BINARY", "json_object_agg VARCHAR", "json_object_agg JSON LONG",
        "json_object_agg VARCHAR BINARY",
        "array_elem_sum LONG", "array_elem_avg LONG", "no_such_function LONG"
    })
    void argumentsRefused(final String call) {
        final String name = name(call);
        assertThatThrownBy(() -> Signatures.returnType(name, types(call))).as(call).isInstanceOf(CdbException.class)
                .hasMessageContaining("[function=" + name);
    }

    /// The type of a call over types it takes, the wider one where two meet.
    @ParameterizedTest
    @CsvSource({
        "+ LONG TIMESTAMP, TIMESTAMP", "- TIMESTAMP TIMESTAMP_NS, LONG", "- TIMESTAMP_NS LONG, TIMESTAMP_NS",
        "+ LONG_ARRAY DOUBLE, DOUBLE_ARRAY", "* LONG LONG_ARRAY, LONG_ARRAY", "% LONG DOUBLE, DOUBLE",
        "case BOOLEAN LONG DOUBLE, DOUBLE", "case BOOLEAN SYMBOL BOOLEAN JSON, VARCHAR",
        "case BOOLEAN LONG_ARRAY DOUBLE_ARRAY, DOUBLE_ARRAY", "coalesce TIMESTAMP TIMESTAMP_NS, TIMESTAMP_NS",
        "neg DOUBLE, DOUBLE", "not BOOLEAN, BOOLEAN",
        "is_null LONG_ARRAY, BOOLEAN", "lag UUID LONG UUID, UUID", "lead TIMESTAMP LONG TIMESTAMP, TIMESTAMP",
        "row_number, LONG", "= BINARY BINARY, BOOLEAN", "!= LONG_ARRAY DOUBLE_ARRAY, BOOLEAN",
        "coalesce SYMBOL SYMBOL, VARCHAR", "coalesce JSON JSON, JSON", "->> JSON LONG, VARCHAR",
        "-> VARCHAR VARCHAR, JSON",
        "min SYMBOL, VARCHAR", "max UUID, UUID", "percentile_disc DOUBLE LONG, DOUBLE", "first LONG_ARRAY, LONG_ARRAY",
        "|| BINARY BINARY, BINARY", "dot_product LONG_ARRAY DOUBLE_ARRAY, DOUBLE",
        "dot_product LONG_ARRAY LONG_ARRAY, LONG",
        "timestamp_sequence VARCHAR LONG, TIMESTAMP", "timestamp_sequence LONG LONG, TIMESTAMP"
    })
    void argumentsTaken(final String call, final CdbType type) {
        assertThat(Signatures.returnType(name(call), types(call))).isEqualTo(type);
    }

    /// A slice takes an array and LONG bounds; an array literal takes numbers, and one at least, as an empty one has
    /// no type.
    @Test
    void arrays() {
        assertThat(Signatures.returnType(Parser.ARRAY_SLICE,
                List.of(CdbType.LONG_ARRAY, CdbType.LONG, CdbType.LONG))).isEqualTo(CdbType.LONG_ARRAY);
        assertRefused(Parser.ARRAY_SLICE, CdbType.LONG, CdbType.LONG);
        assertRefused(Parser.ARRAY_SLICE, CdbType.LONG_ARRAY, CdbType.DOUBLE, CdbType.LONG);
        assertRefused(Parser.ARRAY_SLICE, CdbType.LONG_ARRAY, CdbType.LONG, CdbType.DOUBLE);
        assertThat(Signatures.returnType(Parser.ARRAY_LITERAL, List.of(CdbType.LONG, CdbType.DOUBLE)))
                .isEqualTo(CdbType.DOUBLE_ARRAY);
        assertRefused(Parser.ARRAY_LITERAL, CdbType.LONG, CdbType.VARCHAR);
        assertRefused(Parser.ARRAY_LITERAL);
    }

    /// The type of a call with OVER, where it differs from the aggregate's, and the arguments refused there.
    @Test
    void windowTypes() {
        assertThat(Signatures.windowType("sum", List.of(CdbType.LONG))).isEqualTo(CdbType.DOUBLE);
        assertThat(Signatures.windowType("min", List.of(CdbType.SYMBOL))).isEqualTo(CdbType.SYMBOL);
        assertThat(Signatures.windowType("lag", List.of(CdbType.UUID, CdbType.LONG))).isEqualTo(CdbType.UUID);
        assertThat(Signatures.windowType("row_number", List.of())).isEqualTo(CdbType.LONG);
        assertThat(Signatures.windowType("last_value", List.of(CdbType.BOOLEAN))).isEqualTo(CdbType.BOOLEAN);
        for (final String call : List.of("min LONG_ARRAY", "first BINARY", "row_number LONG", "sum VARCHAR",
                "count LONG LONG", "stddev LONG")) {
            assertThatThrownBy(() -> Signatures.windowType(name(call), types(call))).as(call)
                    .isInstanceOf(CdbException.class);
        }
    }

    /// A UUID and BINARY convert to and from a text that is not JSON; an array to and from any text and array.
    @Test
    void casts() {
        assertThat(Signatures.castable(CdbType.BINARY, CdbType.VARCHAR)).isTrue();
        assertThat(Signatures.castable(CdbType.SYMBOL, CdbType.BINARY)).isTrue();
        assertThat(Signatures.castable(CdbType.BINARY, CdbType.BINARY)).isTrue();
        assertThat(Signatures.castable(CdbType.JSON, CdbType.BINARY)).isFalse();
        assertThat(Signatures.castable(CdbType.UUID, CdbType.VARCHAR)).isTrue();
        assertThat(Signatures.castable(CdbType.SYMBOL, CdbType.UUID)).isTrue();
        assertThat(Signatures.castable(CdbType.UUID, CdbType.UUID)).isTrue();
        assertThat(Signatures.castable(CdbType.UUID, CdbType.JSON)).isFalse();
        assertThat(Signatures.castable(CdbType.LONG, CdbType.UUID)).isFalse();
        assertThat(Signatures.castable(CdbType.LONG_ARRAY, CdbType.JSON)).isTrue();
        assertThat(Signatures.castable(CdbType.JSON, CdbType.DOUBLE_ARRAY)).isTrue();
        assertThat(Signatures.castable(CdbType.LONG_ARRAY, CdbType.DOUBLE_ARRAY)).isTrue();
        assertThat(Signatures.castable(CdbType.LONG, CdbType.LONG_ARRAY)).isFalse();
        assertThat(Signatures.castable(CdbType.LONG_ARRAY, CdbType.LONG)).isFalse();
    }

    private static void assertRefused(final String function, final CdbType... args) {
        assertThatThrownBy(() -> Signatures.returnType(function, List.of(args))).as("%s %s", function,
                Arrays.toString(args)).isInstanceOf(CdbException.class);
    }

    private static String name(final String call) {
        return call.split(" ")[0];
    }

    private static List<CdbType> types(final String call) {
        return Arrays.stream(call.split(" ")).skip(1).map(CdbType::valueOf).toList();
    }
}
