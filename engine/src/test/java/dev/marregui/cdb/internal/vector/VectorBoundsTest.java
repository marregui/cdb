package dev.marregui.cdb.internal.vector;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The refusals of a vector, its capacity per type, text order around surrogates, keys read from a column, and the
/// texts that are or are not a number or a timestamp.
class VectorBoundsTest {

    private static final SymbolDictionary SYMBOLS = new NumberedDictionary("s", 3);

    /// Each type holds the number of values asked for; a UUID takes two longs.
    @ParameterizedTest
    @ValueSource(strings = {"LONG", "UUID", "BOOLEAN", "DOUBLE", "VARCHAR"})
    void capacityCountsValues(final CdbType type) {
        assertThat(Vector.of(type, 7).capacity()).isEqualTo(7);
    }

    /// Only text is keyed, only fixed-width values are copied in bulk, and a number has no text to size.
    @Test
    void refusesWhatATypeDoesNotHave() {
        assertThatThrownBy(() -> Vector.ofKeyed(CdbType.LONG, 1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("refuse keys for a type that is not text [type=LONG]");
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment out = arena.allocate(64);
            assertThatThrownBy(() -> Vector.of(CdbType.VARCHAR, 1).copyTo(out, 0L, 1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("refuse bulk copy of values that vary in length [type=VARCHAR]");
        }
        final Vector longs = Vector.of(CdbType.LONG, 1);
        assertThat(longs.mostTextBytes(0)).isZero();
        assertThat(longs.longestText()).isZero();
        assertThat(longs.textBytes()).isZero();
    }

    /// A value past the capacity has no place, and a length below zero is no length.
    @Test
    void refusesAValueOutsideTheVector() {
        final Vector text = Vector.of(CdbType.VARCHAR, 2);
        assertThatThrownBy(() -> text.setText(2, "a")).isInstanceOf(ArrayIndexOutOfBoundsException.class)
                .hasMessage("value index past the capacity [index=2, capacity=2]");
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment data = arena.allocate(8);
            assertThatThrownBy(() -> Vector.of(CdbType.BINARY, 1).setBytes(0, data, 0L, -2))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("value length is negative [length=-2]");
        }
    }

    /// Text order is that of `String`, also where an unpaired high surrogate meets the pair it could have begun.
    @ParameterizedTest
    @CsvSource({
            "\ud83d\ud83d\ude00, \ud83d\ude00",
            "\ud83d\ue000, \ud83d\ude00",
            "\ud83dz, \ud83d\ude00",
    })
    void textOrderAroundUnpairedSurrogates(final String left, final String right) {
        final Vector vector = Vector.of(CdbType.VARCHAR, 2);
        vector.setText(0, left);
        vector.setText(1, right);
        final int expected = Integer.signum(left.compareTo(right));
        assertThat(Integer.signum(vector.textCompare(0, vector, 1))).isEqualTo(expected);
        assertThat(Integer.signum(vector.textCompare(1, vector, 0))).isEqualTo(-expected);
        assertThat(Integer.signum(vector.textCompare(0, right))).isEqualTo(expected);
        assertThat(Integer.signum(vector.textCompare(1, left))).isEqualTo(-expected);
    }

    /// Keys of a column are read as keys into a SYMBOL vector and as texts into one that holds none, -1 as NULL; a key
    /// the dictionary had not given is refused, and no rows is no work.
    @ParameterizedTest
    @ValueSource(strings = {"SYMBOL", "VARCHAR"})
    void readsTheKeysOfAColumn(final CdbType type) {
        final int[] keys = {2, -1, 0};
        final Vector vector = Vector.of(type, 3);
        assertThat(vector.readSymbols(0, column(keys), 0L, 0, SYMBOLS, 3)).isTrue();
        assertThat(vector.readSymbols(0, column(keys), 0L, 3, SYMBOLS, 3)).isTrue();
        assertThat(vector.textEquals(0, "s2")).isTrue();
        assertThat(vector.isNull(1)).isTrue();
        assertThat(vector.textEquals(2, "s0")).isTrue();
        assertThat(vector.readSymbols(0, column(new int[] {1}), 0L, 1, SYMBOLS, 3)).isTrue();
        assertThat(vector.textEquals(0, "s1")).isTrue();
        assertThat(Vector.of(type, 3).readSymbols(0, column(keys), 0L, 3, SYMBOLS, 2)).isFalse();
    }

    /// The same keys read from memory.
    @ParameterizedTest
    @ValueSource(strings = {"SYMBOL", "VARCHAR"})
    void readsTheKeysOfASegment(final CdbType type) {
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment src = arena.allocateFrom(ValueLayout.JAVA_INT, 1, -1);
            final Vector vector = Vector.of(type, 2);
            assertThat(vector.readSymbols(0, src, 0L, 0, SYMBOLS, 3)).isTrue();
            assertThat(vector.readSymbols(0, src, 0L, 2, SYMBOLS, 3)).isTrue();
            assertThat(vector.textEquals(0, "s1")).isTrue();
            assertThat(vector.isNull(1)).isTrue();
            assertThat(vector.readSymbols(0, src, 0L, 2, SYMBOLS, 3)).isTrue();
            assertThat(vector.textEquals(0, "s1")).isTrue();
            assertThat(Vector.of(type, 2).readSymbols(0, src, 0L, 2, SYMBOLS, 1)).isFalse();
        }
    }

    /// A vector that keys one dictionary reads the keys of another as their texts.
    @Test
    void readsTheKeysOfASecondDictionary() {
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment src = arena.allocateFrom(ValueLayout.JAVA_INT, 1);
            final Vector vector = Vector.of(CdbType.SYMBOL, 3);
            final SymbolDictionary other = new NumberedDictionary("t", 3);
            assertThat(vector.readSymbols(0, src, 0L, 1, SYMBOLS, 3)).isTrue();
            assertThat(vector.readSymbols(1, src, 0L, 1, other, 3)).isTrue();
            assertThat(vector.readSymbols(2, column(new int[] {2}), 0L, 1, other, 3)).isTrue();
            assertThat(vector.textEquals(0, "s1")).isTrue();
            assertThat(vector.textEquals(1, "t1")).isTrue();
            assertThat(vector.textEquals(2, "t2")).isTrue();
        }
    }

    private static ColumnSource column(final int[] keys) {
        return new ColumnSource() {
            @Override
            public void longs(final long from, final int n, final long[] dst, final int at) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void doubles(final long from, final int n, final double[] dst, final int at) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void keys(final long from, final int n, final int[] dst, final int at) {
                System.arraycopy(keys, (int) from, dst, at, n);
            }
        };
    }

    /// A literal past the DOUBLE range is no number; the words for infinity and NaN, and any zero, are.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "` 1e999`     | NaN",
            "-1e999       | NaN",
            "+1e-999      | NaN",
            "`  0e999`    | 0.0",
            "0.000        | 0.0",
            "0.001e-999   | NaN",
            "0x0p5        | 0.0",
            "0x0.0p-2000  | 0.0",
            "0x1p-2000    | NaN",
            "0x0.ap-2000  | NaN",
            "-Infinity    | -Infinity",
            "NaN          | NaN",
    })
    void doubleTextsKeepTheRange(final String text, final double expected) {
        assertThat(TextValues.toJavaDouble(text)).isEqualTo(Double.valueOf(expected));
    }

    /// Only the types held as a long are read from text as one.
    @Test
    void refusesToReadADoubleAsALong() {
        assertThatThrownBy(() -> TextValues.toLong("1", CdbType.DOUBLE)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("refuse text read as a type not held as a long [type=DOUBLE]");
    }

    /// Each field of a timestamp text is held to its range, and the zone to its three spellings.
    @ParameterizedTest
    @ValueSource(strings = {"2026-00", "2026-13", "2026-x1", "2026-02-00", "2026-02-29", "2026-01-xx",
            "2026-01-01T24", "2026-01-01Txx", "2026-01-01T00:60", "2026-01-01T00:xx", "2026-01-01T00:00:60",
            "2026-01-01T00:00:xx", "2026-01-01T00:00x", "2026-01x", "2026-01-01x",
            "2026-01-01T00:00:00Zx", "2026-01-01T00:00:00x01",
            "2026-01-01T00:00:00+01-00", "2026-01-01T00:00:00+24", "2026-01-01T00:00:00+xx",
            "2026-01-01T00:00:00+01:60", "2026-01-01T00:00:00+01:xx", "2026-01-01T00:00:00+0"})
    void refusesATimestampOutOfRange(final String text) {
        assertThat(Civil.parse(text)).isEqualTo(Vector.NULL_LONG);
    }

    /// A timestamp may stop after any field; what it leaves out is the start of it.
    @ParameterizedTest
    @ValueSource(strings = {"2026", "2026-01", "2026-01-01", "2026-01-01T00", "2026-01-01T00:00"})
    void aShorterTimestampIsTheStartOfItsPeriod(final String text) {
        assertThat(Civil.parse(text)).isEqualTo(Civil.parse("2026-01-01T00:00:00Z"));
    }

    /// Digits past nanoseconds are refused where nanoseconds are asked, and dropped at microseconds.
    @Test
    void fractionDigitsPastThePrecision() {
        final String text = "1970-01-01T00:00:00.0000000019";
        assertThat(Civil.parseNanos(text)).isEqualTo(Vector.NULL_LONG);
        assertThat(Civil.parse(text)).isZero();
    }

    /// The Gregorian leap rule, a month count that is short of the day it started on, and the sign of a padded year.
    @Test
    void calendarRules() {
        assertThat(Civil.isLeap(2000)).isTrue();
        assertThat(Civil.isLeap(1900)).isFalse();
        assertThat(Civil.isLeap(2024)).isTrue();
        assertThat(Civil.isLeap(2025)).isFalse();
        assertThat(Civil.daysInMonth(2024, 2)).isEqualTo(29);
        assertThat(Civil.daysInMonth(2025, 2)).isEqualTo(28);
        final long jan31 = Civil.parse("2026-01-31");
        assertThat(Civil.monthsBetween(jan31, Civil.parse("2026-02-28"))).isZero();
        assertThat(Civil.monthsBetween(Civil.parse("2026-01-01"), Civil.parse("2026-02-01"))).isEqualTo(1L);
        assertThat(Civil.monthsBetween(Civil.parse("2026-03-01"), jan31)).isEqualTo(1L);
        final StringBuilder sink = new StringBuilder();
        Civil.pad(sink, -5L, 4);
        assertThat(sink.toString()).isEqualTo("-0005");
    }

    /// Rows nobody wrote are NULL, and a copy of them with the rows before, which share their text, keeps them so.
    @Test
    void unwrittenRowsAfterSharedText() {
        final Vector source = Vector.of(CdbType.VARCHAR, 1_024);
        source.setText(0, "a");
        source.copy(source, 0, 1);
        source.setText(2, "b");
        final Vector copy = Vector.of(CdbType.VARCHAR, 1_024);
        copy.copy(source, 0, 0, 1_024);
        assertThat(copy.textAt(0)).isEqualTo("a");
        assertThat(copy.textAt(1)).isEqualTo("a");
        assertThat(copy.textAt(2)).isEqualTo("b");
        for (int i = 3; i < 1_024; i++) {
            assertThat(copy.isNull(i)).as("row %d", i).isTrue();
        }
    }
}
