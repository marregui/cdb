package dev.marregui.cdb.internal.store.partition;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [TextCache] gives the text of the bytes it is asked for: the same String again for a value it kept, and a new one
/// for a value too long to keep or met once the cache is full.
class TextCacheTest {

    /// Twice as many values as it keeps, asked for twice: each reads as its bytes, and as many as the limit are kept.
    @Test
    void aFullCacheStillReadsEveryValue() {
        final TextCache cache = new TextCache();
        int kept = 0;
        for (int i = 0; i < 2 * TextCache.LIMIT; i++) {
            final String value = "value-\u20ac-" + i;
            final String first = text(cache, value);
            assertThat(first).isEqualTo(value);
            final String second = text(cache, value);
            assertThat(second).isEqualTo(value);
            if (first == second) {
                kept++;
            }
        }
        assertThat(kept).isEqualTo(TextCache.LIMIT);
    }

    /// A value of the longest length kept is the same String twice, one a byte longer is not; the empty value is kept.
    @Test
    void onlyShortValuesAreKept() {
        final TextCache cache = new TextCache();
        final String longest = "x".repeat(TextCache.MAX_BYTES);
        assertThat(text(cache, longest)).isEqualTo(longest).isSameAs(text(cache, longest));
        final String longer = longest + 'y';
        assertThat(text(cache, longer)).isEqualTo(longer).isNotSameAs(text(cache, longer));
        assertThat(text(cache, "")).isEqualTo("").isSameAs(text(cache, ""));
    }

    private static String text(final TextCache cache, final String value) {
        final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        // a start that is no multiple of a word
        final byte[] data = new byte[bytes.length + 3];
        System.arraycopy(bytes, 0, data, 3, bytes.length);
        return cache.text(MemorySegment.ofArray(data), 3L, bytes.length);
    }
}
