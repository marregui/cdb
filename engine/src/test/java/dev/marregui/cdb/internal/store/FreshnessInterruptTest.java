package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static org.assertj.core.api.Assertions.assertThat;

/// A read waiting for its table's commits that is cancelled and then interrupted, as a server's close does once its
/// drain runs out, fails as cancelled, the outcome its caller asked for, not as a generic interrupted read.
class FreshnessInterruptTest {

    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer exists here: a wait this long for the lease is a leak
    private static final long WAIT_MILLIS = 1_000L;

    /// The waiter parks for a commit that never comes; the cancel is set and the waiter interrupted at once, so the
    /// interrupt ends the park before the 50 ms cancel poll does, and the waiter reports the cancellation.
    @Test
    void aCancelledReadInterruptedInItsWaitFailsAsCancelled(@TempDir final Path root) throws InterruptedException {
        try (final Store store = Store.open(root)) {
            final TableDef def = new TableDef("f", List.of(
                    new ColumnDef("value", CdbType.DOUBLE),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);
            store.create(def, false);
            try (final TableWriter writer = store.writer(def.name(), WAIT_MILLIS)) {
                writer.newRow(TS);
                writer.putDouble(0, 1.0);
                writer.endRow();
                writer.commit();
            }
            final TableState state = store.states().iterator().next();
            final CdbCancel cancel = new CdbCancel();
            final AtomicReference<Throwable> outcome = new AtomicReference<>();
            final Thread waiter = Thread.ofPlatform().name("test-freshness-waiter").start(() -> {
                try {
                    state.awaitApplied(Long.MAX_VALUE, TimeUnit.SECONDS.toNanos(30L), store.applier(), cancel);
                } catch (final RuntimeException e) {
                    outcome.set(e);
                }
            });
            final long start = System.nanoTime();
            while (waiter.getState() != Thread.State.TIMED_WAITING) {
                assertThat(System.nanoTime() - start).as("waiter parked").isLessThan(TimeUnit.SECONDS.toNanos(10L));
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
            }
            cancel.cancel();
            waiter.interrupt();
            waiter.join(TimeUnit.SECONDS.toMillis(10L));
            assertThat(waiter.isAlive()).as("waiter ended").isFalse();
            assertThat(outcome.get()).isInstanceOf(CdbException.class);
            assertThat(((CdbException) outcome.get()).isCancellation()).as("reported as cancelled").isTrue();
        }
    }
}
