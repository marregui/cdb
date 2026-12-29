package dev.marregui.cdb.internal.store.schema;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A table a view reads, with the bucket and the reach of its changes: a value, and its form in the definition file.
class ViewInputTest {

    private static final String WRITTEN = "viewInput=EXACT,1,h,0,0,trades";

    /// Two are equal when every part is: a view that reads one table in two ways has two inputs.
    @Test
    void equalsOneOfTheSameParts() {
        final ViewInput input = new ViewInput("t", ViewMapping.BOUNDED, 15L, "m", 1L, 2L);

        assertThat(new ViewInput("t", ViewMapping.BOUNDED, 15L, "m", 1L, 2L)).isEqualTo(input)
                .hasSameHashCodeAs(input);
        assertThat(List.of(
                new ViewInput("u", ViewMapping.BOUNDED, 15L, "m", 1L, 2L),
                new ViewInput("t", ViewMapping.EXACT, 15L, "m", 1L, 2L),
                new ViewInput("t", ViewMapping.BOUNDED, 1L, "m", 1L, 2L),
                new ViewInput("t", ViewMapping.BOUNDED, 15L, "M", 1L, 2L),
                new ViewInput("t", ViewMapping.BOUNDED, 15L, "m", 2L, 2L),
                new ViewInput("t", ViewMapping.BOUNDED, 15L, "m", 1L, 1L))).doesNotContain(input);
    }

    /// An input of any mapping comes back from the file as it was.
    @ParameterizedTest
    @MethodSource("inputs")
    void readsBackFromTheFile(final ViewInput input) {
        assertThat(ViewDefTest.readBack(of(input)).inputs()).containsExactly(input);
    }

    /// An input of no table or mapping, and a negative count or reach, are refused as they are made.
    @Test
    void refusesPartsItCannotHave() {
        assertThatThrownBy(() -> new ViewInput(null, ViewMapping.EXACT, 1L, "h", 0L, 0L))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ViewInput("t", null, 1L, "h", 0L, 0L)).isInstanceOf(NullPointerException.class);
        assertRefused("", 1L, "h", 0L, 0L);
        assertRefused("t", -1L, "h", 0L, 0L);
        assertRefused("t", 1L, "h", -1L, 0L);
        assertRefused("t", 1L, "h", 0L, -1L);
    }

    /// An input's line that lacks a field, names no table or no mapping there is, or has text for a number or a number
    /// it cannot have, is refused.
    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "EXACT",
            "EXACT,1,h,0,0",
            "EXACT,1,h,0,0,",
            "exact,1,h,0,0,trades",
            "GUESSED,1,h,0,0,trades",
            "EXACT,,h,0,0,trades",
            "EXACT,one,h,0,0,trades",
            "EXACT,1,h,0s,0,trades",
            "EXACT,1,h,0,9223372036854775808,trades",
            "EXACT,-1,h,0,0,trades",
            "EXACT,1,h,-1,0,trades",
            "EXACT,1,h,0,-1,trades"
    })
    void refusesWhatIsNoInput(final String written) {
        final String text = ViewDefTest.text(of(ViewDefTest.TRADES));
        final String broken = text.replace(WRITTEN, "viewInput=" + written);

        assertThat(broken).isNotEqualTo(text);
        assertThatThrownBy(() -> ViewDefTest.read(broken)).isInstanceOf(CdbException.class);
    }

    private static void assertRefused(final String table, final long count, final String unit, final long beforeMicros,
            final long afterMicros) {
        assertThatThrownBy(() -> new ViewInput(table, ViewMapping.BOUNDED, count, unit, beforeMicros, afterMicros))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Stream<ViewInput> inputs() {
        return Stream.of(
                new ViewInput("trades", ViewMapping.EXACT, 1L, "h", 0L, 0L),
                // months and minutes differ by case alone
                new ViewInput("trades", ViewMapping.EXACT, 3L, "M", 0L, 0L),
                // a reach to either side, and one that saturated
                new ViewInput("quotes", ViewMapping.BOUNDED, 15L, "m", 7L, 10_000_000L),
                new ViewInput("quotes", ViewMapping.BOUNDED, Long.MAX_VALUE, "d", Long.MAX_VALUE, Long.MAX_VALUE),
                // no bucket, its unit empty or none
                new ViewInput("quotes", ViewMapping.BOUNDED, 0L, "", 0L, 5L),
                new ViewInput("trades", ViewMapping.FULL, 0L, null, 0L, 0L),
                // a bucket without a unit, which release 1.16.0 wrote for a unit it did not know
                new ViewInput("trades", ViewMapping.EXACT, 1L, null, 0L, 0L),
                // the name is the last field, so it can hold what separates them
                new ViewInput("a,b,,c", ViewMapping.EXACT, 1L, "h", 0L, 0L)
        );
    }

    private static ViewDef of(final ViewInput input) {
        return new ViewDef("SELECT 1", ViewDefTest.ON_READ, List.of(input));
    }
}
