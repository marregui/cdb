package dev.marregui.cdb.internal.store.schema;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Spans of time are equal by the times they hold.
class TimeSpansEqualityTest {

    /// The same start with another end, the same end with another start and a value of another type are not equal.
    @Test
    void spansAreEqualByBothEnds() {
        final TimeSpans spans = TimeSpans.of(1L, 5L);
        assertThat(spans).isEqualTo(TimeSpans.of(1L, 5L)).hasSameHashCodeAs(TimeSpans.of(1L, 5L));
        assertThat(spans).isNotEqualTo(TimeSpans.of(1L, 6L));
        assertThat(spans).isNotEqualTo(TimeSpans.of(2L, 5L));
        assertThat(spans).isNotEqualTo("1-5");
    }
}
