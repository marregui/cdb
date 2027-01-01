package dev.marregui.cdb.internal.store;

import java.util.concurrent.TimeUnit;

/// The apply lock of a table, taken by a test that holds the table's applies back.
final class ApplyLocks {

    private ApplyLocks() {
    }

    /// Takes `state`'s apply lock, which the caller lets go; fails once [Eventually#EVENTUALLY_NANOS] pass without it,
    /// as only a hang holds it that long.
    static void lockApply(final TableState state) {
        final long waitMillis = TimeUnit.NANOSECONDS.toMillis(Eventually.EVENTUALLY_NANOS);
        if (!state.tryApplyLock(waitMillis)) {
            throw new AssertionError("apply lock still held by another thread [table=" + state.key + ", waitMillis="
                    + waitMillis + ']');
        }
    }
}
