package dev.marregui.cdb.internal.server.wire;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The SQL literal a PostgreSQL parameter becomes, in text and in binary, and the message that refuses a value its type
/// does not have: a value that got through changed would be a wrong row, not an error.
class PgTypesTest {

    /// A number's text is its value whatever its spelling; a negative one stands in parentheses, so that a minus in
    /// front of its placeholder starts no comment; NaN is NULL.
    @ParameterizedTest
    @CsvSource({"21, ' 7 ', 7", "23, -7, (-7)", "20, -9223372036854775808, (-9223372036854775808)", "26, 0, 0",
        "700, 1.50, 1.50", "701, -0.5, (-0.5)", "1700, 1e3, 1E+3", "701, NaN, (null)"})
    void numbersInText(final int oid, final String text, final String literal) {
        assertThat(literal(oid, text)).isEqualTo(literal);
    }

    /// PostgreSQL's spellings of both truth values, in any case.
    @Test
    void booleansInText() {
        for (final String text : new String[] {"t", "TRUE", "1", "y", "Yes", " on "}) {
            assertThat(literal(PgTypes.BOOL, text)).as(text).isEqualTo("true");
        }
        for (final String text : new String[] {"f", "False", "0", "n", "NO", "off"}) {
            assertThat(literal(PgTypes.BOOL, text)).as(text).isEqualTo("false");
        }
    }

    /// The types whose text needs more than quotes, and NULL in both formats.
    @Test
    void otherTypesInText() {
        assertThat(literal(PgTypes.TIMESTAMP, "1970-01-01 00:00:01")).isEqualTo("(1000000)::TIMESTAMP");
        assertThat(literal(PgTypes.DATE, "1970-01-02")).isEqualTo("(86400000000)::TIMESTAMP");
        assertThat(literal(PgTypes.BYTEA, "\\x00ff")).isEqualTo("('\\x00ff'::BINARY)");
        assertThat(literal(PgTypes.VARCHAR, "it's")).isEqualTo("'it''s'");
        assertThat(PgTypes.literal(PgTypes.INT8, 0, null)).isEqualTo("(null)");
        assertThat(PgTypes.literal(PgTypes.INT8, 1, null)).isEqualTo("(null)");
    }

    /// A text its type cannot read is refused, naming the value.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "20 | 1.5 | invalid parameter value [oid=20, value=1.5]",
        "701 | one | invalid parameter value [oid=701, value=one]",
        "701 | Infinity | unsupported parameter value [value=Infinity]",
        "700 | -infinity | unsupported parameter value [value=-infinity]",
        "16 | maybe | invalid boolean parameter [value=maybe]",
        "17 | 00ff | refuse bytea text without the \\x of its hex form [chars=4]",
        "17 | \\x0g | invalid hex digit in bytea text [offset=3]",
        "17 | \\x0 | refuse bytea text of an odd number of hex digits [digits=1]"})
    void textsATypeCannotReadAreRefused(final int oid, final String text, final String message) {
        assertThatThrownBy(() -> literal(oid, text)).isInstanceOf(CdbException.class).hasMessage(message);
    }

    /// PostgreSQL's array text: spaces, quotes, NULL as a word and not in quotes, bounds from 1, the values a double
    /// has beside its numbers, and the long that is cdb's NULL.
    @Test
    void arraysInText() {
        assertThat(doubles(" { 1.5 , null , \"2\" } ")).isEqualTo("[1.5,null,2.0]");
        assertThat(doubles("{}")).isEqualTo("[]");
        assertThat(doubles("[1:2]={1,2}")).isEqualTo("[1.0,2.0]");
        assertThat(doubles("{NaN,Infinity,-infinity,-0.0,0}")).isEqualTo("[null,Infinity,-Infinity,-0.0,0.0]");
        assertThat(PgTypes.arrayText("{9223372036854775807,-9223372036854775808}", CdbType.LONG_ARRAY))
                .isEqualTo("[9223372036854775807,null]");
        assertThat(PgTypes.arrayText("\\x0a", CdbType.BINARY)).isEqualTo("\\x0a");
        assertThat(literal(PgTypes.INT8_ARRAY, "{1,NULL}")).isEqualTo("('[1,null]'::LONG[])");
    }

    /// A text that starts as no array is none: a caller reads it some other way, and a parameter of an array type is
    /// refused.
    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "1,2", "[1.5,2.5]", "[1:2]= "})
    void textsThatAreNoArray(final String text) {
        assertThat(doubles(text)).isNull();
        assertThatThrownBy(() -> literal(PgTypes.FLOAT8_ARRAY, text)).isInstanceOf(CdbException.class)
                .hasMessage("invalid array parameter [type=DOUBLE[], offset=0]");
    }

    /// An array cdb cannot hold, one cut short, one with text after it or with other bounds than its elements, and an
    /// element its type cannot read are refused, never shortened.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{{1},{2}} | refuse array of more than one dimension [type=DOUBLE[]]",
        "[1:1][1:1]={{1}} | refuse array of more than one dimension [type=DOUBLE[]]",
        "[0:1]={1,2} | refuse array whose lower bound is not 1 [type=DOUBLE[], lowerBound=0]",
        "[1:3]={1,2} | invalid array parameter [type=DOUBLE[], offset=11]",
        "[1:1]={} | invalid array parameter [type=DOUBLE[], offset=8]",
        "{ | invalid array parameter [type=DOUBLE[], offset=1]",
        "{1,2 | invalid array parameter [type=DOUBLE[], offset=4]",
        "{\"1 | invalid array parameter [type=DOUBLE[], offset=3]",
        "{\"1\"2} | invalid array parameter [type=DOUBLE[], offset=4]",
        "{1}2 | invalid array parameter [type=DOUBLE[], offset=3]",
        "{1,} | invalid array element [type=DOUBLE[], index=1, value=]",
        "{1,\"null\"} | invalid array element [type=DOUBLE[], index=1, value=null]",
        "{1e400} | invalid array element [type=DOUBLE[], index=0, value=1e400]"})
    void arraysThatAreRefused(final String text, final String message) {
        assertThatThrownBy(() -> doubles(text)).isInstanceOf(CdbException.class).hasMessage(message);
    }

    /// Each type's binary form, big-endian and, for times, counted from PostgreSQL's epoch of 2000.
    @Test
    void valuesInBinary() {
        assertThat(PgTypes.literal(PgTypes.INT2, 1, bytes(2).putShort((short) -7).array())).isEqualTo("(-7)");
        assertThat(PgTypes.literal(PgTypes.INT4, 1, bytes(4).putInt(7).array())).isEqualTo("7");
        assertThat(PgTypes.literal(PgTypes.OID, 1, bytes(4).putInt(26).array())).isEqualTo("26");
        assertThat(PgTypes.literal(PgTypes.INT8, 1, bytes(8).putLong(1L << 40).array())).isEqualTo("1099511627776");
        assertThat(PgTypes.literal(PgTypes.FLOAT4, 1, bytes(4).putFloat(-1.5f).array())).isEqualTo("(-1.5)");
        assertThat(PgTypes.literal(PgTypes.FLOAT8, 1, bytes(8).putDouble(Double.NaN).array())).isEqualTo("(null)");
        assertThat(PgTypes.literal(PgTypes.BOOL, 1, new byte[] {1})).isEqualTo("true");
        assertThat(PgTypes.literal(PgTypes.BOOL, 1, new byte[] {0})).isEqualTo("false");
        assertThat(PgTypes.literal(PgTypes.TIMESTAMPTZ, 1, bytes(8).putLong(1L).array()))
                .isEqualTo("(946684800000001)::TIMESTAMP");
        assertThat(PgTypes.literal(PgTypes.DATE, 1, bytes(4).putInt(-1).array()))
                .isEqualTo("(946598400000000)::TIMESTAMP");
        assertThat(PgTypes.literal(PgTypes.UUID_OID, 1, bytes(16).putLong(1L).putLong(2L).array()))
                .isEqualTo("'00000000-0000-0001-0000-000000000002'");
        assertThat(PgTypes.literal(PgTypes.BYTEA, 1, new byte[] {0, -1})).isEqualTo("('\\x00ff'::BINARY)");
        assertThat(PgTypes.literal(PgTypes.TEXT, 1, "é'".getBytes(StandardCharsets.UTF_8))).isEqualTo("'é'''");
    }

    /// An empty array has no dimension; a long's least value in an array is cdb's NULL; a count of dimensions or of
    /// elements below zero is refused.
    @Test
    void arraysInBinary() {
        final byte[] empty = bytes(12).putInt(0).putInt(0).putInt(PgTypes.INT8).array();
        assertThat(PgTypes.literal(PgTypes.INT8_ARRAY, 1, empty)).isEqualTo("('[]'::LONG[])");
        final byte[] longs = bytes(44).putInt(1).putInt(0).putInt(PgTypes.INT8).putInt(2).putInt(1)
                .putInt(8).putLong(5L).putInt(8).putLong(Long.MIN_VALUE).array();
        assertThat(PgTypes.literal(PgTypes.INT8_ARRAY, 1, longs)).isEqualTo("('[5,null]'::LONG[])");
        final byte[] dimensions = bytes(12).putInt(-1).putInt(0).putInt(PgTypes.INT8).array();
        assertThatThrownBy(() -> PgTypes.literal(PgTypes.INT8_ARRAY, 1, dimensions)).isInstanceOf(CdbException.class)
                .hasMessage("invalid array parameter [type=LONG[], offset=12]");
        final byte[] length = bytes(20).putInt(1).putInt(0).putInt(PgTypes.INT8).putInt(-1).putInt(1).array();
        assertThatThrownBy(() -> PgTypes.literal(PgTypes.INT8_ARRAY, 1, length)).isInstanceOf(CdbException.class)
                .hasMessage("invalid array parameter [type=LONG[], offset=20]");
    }

    /// A binary value of another width than its type's, one of a type whose binary form cdb does not read, and a text
    /// that is not UTF-8 are refused.
    @Test
    void binaryValuesThatAreRefused() {
        assertThatThrownBy(() -> PgTypes.literal(PgTypes.INT8, 1, new byte[4])).isInstanceOf(CdbException.class)
                .hasMessage("invalid binary parameter [oid=20, bytes=4, expected=8]");
        assertThatThrownBy(() -> PgTypes.literal(PgTypes.NUMERIC, 1, new byte[8])).isInstanceOf(CdbException.class)
                .hasMessage("unsupported binary parameter [oid=1700]");
        assertThatThrownBy(() -> PgTypes.literal(PgTypes.FLOAT8, 1,
                bytes(8).putDouble(Double.POSITIVE_INFINITY).array())).isInstanceOf(CdbException.class)
                .hasMessage("unsupported parameter value [value=Infinity]");
        assertThatThrownBy(() -> PgTypes.literal(PgTypes.TEXT, 1, new byte[] {'a', -1}))
                .isInstanceOf(CdbException.class).hasMessage("refuse invalid UTF-8 in PostgreSQL text [offset=1]");
    }

    /// How RowDescription names each of cdb's types and the width of its binary value, -1 for one of any length.
    @ParameterizedTest
    @CsvSource({"BOOLEAN, 16, 1", "LONG, 20, 8", "DOUBLE, 701, 8", "TIMESTAMP, 1114, 8", "TIMESTAMP_NS, 1114, 8",
        "SYMBOL, 1043, -1", "VARCHAR, 1043, -1", "JSON, 114, -1", "UUID, 2950, 16", "DOUBLE_ARRAY, 1022, -1",
        "LONG_ARRAY, 1016, -1", "BINARY, 17, -1"})
    void columnsAreDescribedByTheirType(final CdbType type, final int oid, final short size) {
        assertThat(PgTypes.oid(type)).isEqualTo(oid);
        assertThat(PgTypes.size(type)).isEqualTo(size);
    }

    /// A NULL keeps the type its parameter was declared with where that loses nothing; a text and a boolean do not.
    @ParameterizedTest
    @CsvSource({"21, LONG", "23, LONG", "20, LONG", "26, LONG", "700, DOUBLE", "701, DOUBLE", "1700, DOUBLE",
        "1114, TIMESTAMP", "1184, TIMESTAMP", "1082, TIMESTAMP", "1022, DOUBLE_ARRAY", "1016, LONG_ARRAY",
        "17, BINARY", "16,", "25,", "1043,", "0,"})
    void aNullKeepsItsDeclaredType(final int oid, final CdbType type) {
        assertThat(PgTypes.boundNullType(oid)).isEqualTo(type);
    }

    /// A statement described before its values are bound is planned with a value of each parameter's own type.
    @Test
    void placeholdersHaveTheParametersType() {
        assertThat(PgTypes.placeholder(PgTypes.INT2)).isEqualTo("0");
        assertThat(PgTypes.placeholder(PgTypes.NUMERIC)).isEqualTo("0.0");
        assertThat(PgTypes.placeholder(PgTypes.BOOL)).isEqualTo("false");
        assertThat(PgTypes.placeholder(PgTypes.DATE)).isEqualTo("(0)::TIMESTAMP");
        assertThat(PgTypes.placeholder(PgTypes.UUID_OID)).isEqualTo("''");
        assertThat(PgTypes.placeholder(PgTypes.INT8_ARRAY)).isEqualTo("('[]'::LONG[])");
        assertThat(PgTypes.placeholder(PgTypes.BYTEA)).isEqualTo("('\\x'::BINARY)");
        assertThat(PgTypes.placeholder(PgTypes.UNSPECIFIED)).isEqualTo("null");
    }

    private static ByteBuffer bytes(final int length) {
        return ByteBuffer.allocate(length);
    }

    private static String doubles(final String text) {
        return PgTypes.arrayText(text, CdbType.DOUBLE_ARRAY);
    }

    private static String literal(final int oid, final String text) {
        return PgTypes.literal(oid, 0, text.getBytes(StandardCharsets.UTF_8));
    }
}
