package dev.marregui.cdb.internal.server.wire;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The body of a query request: a statement as it stands, or a JSON object of a statement and its parameters, whose
/// values reach the engine with the type and the value JSON gave them.
class QueryBodyTest {

    /// A body that opens no object is the statement itself, blanks included.
    @ParameterizedTest
    @ValueSource(strings = {"select 1", " select 1\n", "", " \t\r\n"})
    void aBodyThatIsNoObjectIsTheStatement(final String body) {
        assertThat(parse(body)).isEqualTo(body);
    }

    /// Each kind of JSON value as the literal the engine reads, a whole number a LONG and any other a DOUBLE, whichever
    /// way its exponent is written; blanks around the object are no part of it.
    @Test
    void parametersKeepTheirValues() {
        final String[][] values = {{"7", "7"}, {"-7", "(-7)"}, {"1.5", "(1.5)"}, {"1e3", "(1000.0)"},
            {"1E3", "(1000.0)"}, {"-0.0", "(-0.0)"}, {"\"it's\"", "'it''s'"}, {"true", "true"}, {"false", "false"},
            {"null", "(null)"}, {"[1,2]", "('[1,2]'::JSON)"}};
        for (final String[] value : values) {
            assertThat(parse("\t {\"sql\":\"select $1\",\"params\":[" + value[0] + "]} \r\n\t")).as(value[0])
                    .isEqualTo("select " + value[1]);
        }
    }

    /// A member given twice, one of another type than its own, one nobody reads and a number no type holds are refused,
    /// not dropped or rounded.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"sql\":\"a\",\"sql\":\"b\"} | refuse body member, unknown or repeated [member=sql]",
        "{\"sql\":\"a\",\"params\":[],\"params\":[]} | refuse body member, unknown or repeated [member=params]",
        "{\"sql\":\"a\",\"limit\":1} | refuse body member, unknown or repeated [member=limit]",
        "{\"sql\":1} | expected sql to be a string",
        "{\"sql\":\"a\",\"params\":{}} | expected params to be an array",
        "{\"params\":[]} | missing sql member",
        "{\"sql\":\"a\" | invalid JSON body [offset=10]",
        "{\"sql\":\"select $1\",\"params\":[9223372036854775808]} "
                + "| number out of range [parameter=$1, number=9223372036854775808]",
        "{\"sql\":\"select $1\",\"params\":[1E999]} | number out of range [parameter=$1, number=1E999]"})
    void bodiesThatSayNoOneThingAreRefused(final String body, final String message) {
        assertThatThrownBy(() -> parse(body)).isInstanceOf(CdbException.class).hasMessageStartingWith(message);
    }

    private static String parse(final String body) {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return QueryBody.parse(bytes, bytes.length).sql();
    }
}
