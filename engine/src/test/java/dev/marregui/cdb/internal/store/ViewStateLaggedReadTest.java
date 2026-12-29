package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.B;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.MV;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The state of a view asked for by a read that may lag the answered commits.
class ViewStateLaggedReadTest {

    // any lag but 0: nothing is committed that the read could wait for
    private static final long LAG_MILLIS = 1_000L;
    // the test has the store to itself: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    /// A view dropped since the read was planned, and a table made under its name, is refused as a view that is gone.
    @Test
    void aTableUnderTheNameOfADroppedViewIsRefused(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            store.dropView(MV.name(), WAIT_MILLIS);
            store.create(new TableDef(MV.name(), MV.columns(), 0, MV.partitionBy(), List.of(), 0L), false);

            assertThatThrownBy(() -> ScopedValue.where(Store.READ_MAX_LAG_MILLIS, LAG_MILLIS)
                    .call(() -> store.viewState(MV.name()))).isInstanceOf(CdbException.class);
        }
    }
}
