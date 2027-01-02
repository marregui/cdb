package dev.marregui.cdb.internal.vector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;

/// A text read as a BOOLEAN or a LONG, as PostgreSQL 18 reads one, and as a stored view or column still does.
class TextValuesTest {

    /// The words, their beginnings and 1, in any case and with blanks around them, are true.
    @ParameterizedTest
    @ValueSource(strings = {"t", "tr", "tru", "true", "TRUE", "y", "ye", "yes", "Yes", "on", "ON", "1", " true ",
        "\t1\n"})
    void trueTexts(final String text) {
        assertThat(TextValues.readBoolean(text)).isEqualTo((byte) 1);
    }

    /// So are those of false.
    @ParameterizedTest
    @ValueSource(strings = {"f", "fa", "fal", "fals", "false", "FALSE", "n", "no", "No", "of", "off", "OFF", "0", " f",
        "0\r"})
    void falseTexts(final String text) {
        assertThat(TextValues.readBoolean(text)).isEqualTo((byte) 0);
    }

    /// A beginning that two words have, a word with more after it, and any other text are NULL.
    @ParameterizedTest
    @ValueSource(strings = {"", " ", "o", "O", "10", "00", "truex", "true x", "yess", "falsey", "nope", "offf", "onn",
        "x", "2", "t\u00e9", "\u0131", "-1", "1\u0001", "1\u000e"})
    void otherTexts(final String text) {
        assertThat(TextValues.readBoolean(text)).isEqualTo(Vector.NULL_BOOLEAN);
    }

    /// A LONG may have a sign, blanks around it, or both; the older reading took no blank and no plus.
    @ParameterizedTest
    @ValueSource(strings = {" 12", "12 ", "\t12\n", "+12", " +12 "})
    void aLongMayHaveBlanksAndAPlus(final String text) {
        assertThat(TextValues.toLong(text, CdbType.LONG)).isEqualTo(12L);
        assertThat(TextValues.toBareLong(text)).isEqualTo(Vector.NULL_LONG);
    }

    /// What only Java writes as a number is none: a type's letter after the digits, and hexadecimal digits. The older
    /// reading took them.
    @ParameterizedTest
    @CsvSource({"1f, 1", "1F, 1", "'2.5d ', 2.5", "1e3D, 1000", "0x1p3, 8", "-0X1P3, -8"})
    void aDoubleHasNoJavaForm(final String text, final double older) {
        assertThat(TextValues.toDouble(text)).isNaN();
        assertThat(TextValues.toJavaDouble(text)).isEqualTo(older);
    }

    /// Every other text is read alike by both, one that is no number too.
    @ParameterizedTest
    @ValueSource(strings = {"1", " -2.5 ", "+1e3", ".5", "5.", "Infinity", "-Infinity", "NaN", "", " ", "x", "d",
        "1e400"})
    void aDoubleIsReadAlike(final String text) {
        assertThat(TextValues.toDouble(text)).isEqualTo(Double.valueOf(TextValues.toJavaDouble(text)));
    }

    /// Without them both readings are one, of a text that is no number too.
    @ParameterizedTest
    @ValueSource(strings = {"12", "-12", "1_000", "12L", "", "-", "+-1", "1 2", "x"})
    void aBareLongIsReadAlike(final String text) {
        assertThat(TextValues.toBareLong(text)).isEqualTo(TextValues.toLong(text, CdbType.LONG));
    }

    /// The older reading knows one word, in any case and with nothing around it.
    @Test
    void theOlderReading() {
        assertThat(TextValues.toBoolean("true")).isTrue();
        assertThat(TextValues.toBoolean("TrUe")).isTrue();
        for (final String text : new String[] {"", "t", "tru", " true", "yes", "1", "abcd", "truE1", "false"}) {
            assertThat(TextValues.toBoolean(text)).as(text).isFalse();
        }
    }
}
