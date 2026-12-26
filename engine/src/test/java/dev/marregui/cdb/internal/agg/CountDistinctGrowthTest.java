package dev.marregui.cdb.internal.agg;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The table of a `count_distinct` asks the query's memory before it doubles: the page that would take it past the
/// budget fails the query before the new arrays exist, not after the page is in.
class CountDistinctGrowthTest {

    // the slots 100,000 values take pass it for every type; nothing but the table's growth asks for memory here
    private static final long BUDGET_BYTES = 1L << 20;
    private static final int VALUES = 100_000;

    /// Texts, LONGs and UUIDs: 100,000 values in one page do not fit in a mebibyte.
    @Test
    void theTableIsRefusedBeforeItGrows() {
        final Vector texts = Vector.of(CdbType.VARCHAR, VALUES);
        final Vector longs = Vector.of(CdbType.LONG, VALUES);
        final Vector uuids = Vector.of(CdbType.UUID, VALUES);
        for (int i = 0; i < VALUES; i++) {
            texts.setText(i, "t" + i);
            longs.setLong(i, i);
            uuids.setUuid(i, i, i);
        }
        refuses(new TextCountDistinctAccumulator(), texts);
        refuses(new LongCountDistinctAccumulator(false), longs);
        refuses(new LongCountDistinctAccumulator(true), uuids);
    }

    private static void refuses(final Accumulator distinct, final Vector values) {
        distinct.ensure(1);
        QueryMemory.scoped(new QueryMemory.Budget(BUDGET_BYTES), () -> {
            assertThatThrownBy(() -> distinct.addRange(0, values, 0, VALUES)).as("%s", values.type)
                    .isInstanceOf(CdbException.class);
            return null;
        });
    }
}
