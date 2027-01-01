package dev.marregui.cdb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The ends of the ranges of times, UUID texts and options.
class ValueEdgesTest {

    private static final long NULL = Long.MIN_VALUE;

    /// A sum or difference of nanoseconds outside 64 bits is NULL, as is one with a NULL on either side.
    @Test
    void nanosecondsOutOfRangeAreNull() {
        assertThat(Timestamps.addNanosOrNull(5L, -7L)).isEqualTo(-2L);
        assertThat(Timestamps.addNanosOrNull(Long.MAX_VALUE, 1L)).isEqualTo(NULL);
        assertThat(Timestamps.addNanosOrNull(-Long.MAX_VALUE, -2L)).isEqualTo(NULL);
        assertThat(Timestamps.addNanosOrNull(NULL, 1L)).isEqualTo(NULL);
        assertThat(Timestamps.addNanosOrNull(1L, NULL)).isEqualTo(NULL);

        assertThat(Timestamps.subtractNanosOrNull(5L, 7L)).isEqualTo(-2L);
        assertThat(Timestamps.subtractNanosOrNull(Long.MAX_VALUE, -1L)).isEqualTo(NULL);
        assertThat(Timestamps.subtractNanosOrNull(-Long.MAX_VALUE, 2L)).isEqualTo(NULL);
        assertThat(Timestamps.subtractNanosOrNull(NULL, 1L)).isEqualTo(NULL);
        assertThat(Timestamps.subtractNanosOrNull(1L, NULL)).isEqualTo(NULL);

        assertThat(Timestamps.nanosExact(NULL)).isEqualTo(NULL);
        assertThat(Timestamps.nanosExact(3L)).isEqualTo(3_000L);
    }

    /// Only 36 characters with dashes at their places and ASCII hexadecimal digits elsewhere are a UUID.
    @ParameterizedTest
    @CsvSource({
            "4f5a0b1c-2d3e-4f60-9a7b-8c9d0e1f2a3b, true",
            "4F5A0B1C-2D3E-4F60-9A7B-8C9D0E1F2A3B, true",
            "4f5a0b1c-2d3e-4f60-9a7b-8c9d0e1f2a3, false",
            "4f5a0b1c02d3e-4f60-9a7b-8c9d0e1f2a3b, false",
            "4f5a0b1-c2d3e-4f60-9a7b-8c9d0e1f2a3b, false",
            "4f5a0b1g-2d3e-4f60-9a7b-8c9d0e1f2a3b, false",
            "4f5a0b1/-2d3e-4f60-9a7b-8c9d0e1f2a3b, false",
            "4f5a0b1:-2d3e-4f60-9a7b-8c9d0e1f2a3b, false",
            "4f5a0b1\u0665-2d3e-4f60-9a7b-8c9d0e1f2a3b, false",
            "4f5a0b1\u0141-2d3e-4f60-9a7b-8c9d0e1f2a3b, false"
    })
    void aUuidTextHasItsDashesAndDigits(final String text, final boolean uuid) {
        assertThat(Uuids.isText(text)).isEqualTo(uuid);
        assertThat(Uuids.parseOrNull(text) != null).isEqualTo(uuid);
    }

    /// A negative storage limit is refused; 0 is none.
    @Test
    void aNegativeStorageLimitIsRefused() {
        assertThatThrownBy(() -> new CdbOptions(0L, -1L)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("refuse negative storage limit [storageLimitBytes=-1]");
        assertThat(new CdbOptions(0L, 0L)).isEqualTo(CdbOptions.DEFAULT);
    }
}
