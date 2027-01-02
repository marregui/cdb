package dev.marregui.cdb.internal.store.partition;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// What a zone map concludes about a block without reading it.
class ZoneMapTest {

    private static final long NULL = Long.MIN_VALUE;
    private static final long[] VALUES = {NULL, 1L, 2L, 3L};

    /// Every block of three rows over three values and NULL, a block of NULLs alone among them, against every range,
    /// inside and outside, with the NULLs wanted and not: a block that is skipped has no row to keep, one that is kept
    /// unread has no other, and a block of NULLs is never read.
    @Test
    void aVerdictIsNeverWrong() {
        for (int block = 0; block < 64; block++) {
            final long[] rows = {VALUES[block & 3], VALUES[block >> 2 & 3], VALUES[block >> 4]};
            for (long low = 0L; low <= 4L; low++) {
                for (long high = 0L; high <= 4L; high++) {
                    for (int kind = 0; kind < 4; kind++) {
                        check(rows, low, high, kind > 1, kind % 2 == 1);
                    }
                }
            }
        }
    }

    private static void check(final long[] rows, final long low, final long high, final boolean outside,
            final boolean nulls) {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        int empty = 0;
        int kept = 0;
        for (final long row : rows) {
            if (row == NULL) {
                empty++;
                kept += nulls ? 1 : 0;
            } else {
                min = Math.min(min, row);
                max = Math.max(max, row);
                kept += (row >= low && row <= high) != outside ? 1 : 0;
            }
        }

        final ZoneMap.Verdict verdict = ZoneMap.verdict(min, max, empty > 0, low, high, outside, nulls);

        final String what = "%s in [%d, %d], outside %b, NULL %b".formatted(Arrays.toString(rows), low, high,
                outside, nulls);
        switch (verdict) {
            case NONE -> assertThat(kept).as(what).isZero();
            case ALL -> assertThat(kept).as(what).isEqualTo(rows.length);
            case SOME -> assertThat(empty).as(what).isLessThan(rows.length);
        }
    }
}
