package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.ColumnPacker;
import dev.marregui.cdb.internal.store.partition.PartitionRewrite;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.schema.TableDef;

/**
 * The store's compressor: one platform daemon thread, {@code cdb-compressor-<root>}, that compresses the partitions of
 * the tables defined with compression once they are closed (attached, and not the newest) and no commit has touched
 * them for a while. The store owns it: starts it once every table is loaded, and stops it before it closes one.
 * <p>
 * A partition is compressed from a snapshot into a folder of its own, outside every lock, and its files are forced;
 * only then is the table's writer taken, to name the files in a new version of the partition, if it is still the one
 * read. So a commit waits for that change alone, however large the partition. A partition changed meanwhile is left as
 * it is and looked at again later. The folder is of transaction 0, which no commit has, and an open deletes it as it
 * does every folder no transaction names.
 */
final class Compressor {

    private static final System.Logger LOG = System.getLogger(Compressor.class.getName());
    // how often the thread looks at the tables: 10 s, as the applier's sweep of idle mappings; not measured
    private static final long PASS_NANOS = TimeUnit.SECONDS.toNanos(10L);
    // how long a partition is left alone after its last change, so that rows arriving late do not have it compressed
    // and written plain again in turns: 60 s, not measured
    private static final long QUIET_NANOS = TimeUnit.SECONDS.toNanos(60L);
    // how long the thread waits for a table's writer before it leaves the partition for the next pass
    private static final long WRITER_WAIT_MILLIS = 1_000L;
    // the most the close waits for the thread, which looks for the stop at every block it packs: as the log forcer's
    private static final long JOIN_MILLIS = 10_000L;

    private final Store store;
    private final Thread thread;
    // the thread's own: per table and partition version it may compress, when it first saw it, by System.nanoTime()
    private final Map<TableState, Map<Version, Long>> seen = new HashMap<>();
    // lowered by a test before the store's first commit, read by the thread
    @TestOnly
    volatile long quietNanos = QUIET_NANOS;
    // written by the store's close, read by the thread; written before the unpark that wakes it
    private volatile boolean stopped;

    /** {@code name} is the store's root's, for the thread's name. */
    Compressor(final Store store, final String name) {
        this.store = store;
        this.thread = Thread.ofPlatform().daemon().name("cdb-compressor-" + name).unstarted(this::run);
    }

    /** Waits for the thread to end after {@link #stop}; false when it still runs past the wait. */
    boolean join() {
        boolean interrupted = false;
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(JOIN_MILLIS);
        while (thread.isAlive()) {
            final long leftNanos = deadlineNanos - System.nanoTime();
            if (leftNanos <= 0L) {
                break;
            }
            try {
                thread.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(leftNanos)));
            } catch (final InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return !thread.isAlive();
    }

    void start() {
        thread.start();
    }

    /** Tells the thread to end, without waiting for it. */
    void stop() {
        stopped = true;
        LockSupport.unpark(thread);
    }

    /** Has the thread look at the tables now. */
    @TestOnly
    void wake() {
        LockSupport.unpark(thread);
    }

    // true when the table now holds v's rows compressed; no failure escapes, so the partitions after it have their turn
    private boolean compress(final TableState state, final TableDef def, final Version v) {
        final Path prepared = state.dir.resolve(TableFiles.folder(v.lowerBound(), def.partitionBy(), 0L));
        try {
            PartitionRewrite.createFolder(prepared);
            try {
                if (!ColumnPacker.compress(prepared, def, v, () -> stopped)) {
                    return false;
                }
                StoreFiles.forceFiles(prepared);
                try (final DefaultWriter writer =
                             store.writerUnlessDropped(def.name(), WRITER_WAIT_MILLIS)) {
                    return writer != null && writer.adoptCompressed(v, prepared);
                }
            } finally {
                StoreFiles.deleteFolder(prepared);
            }
        } catch (final IOException | RuntimeException | Error e) {
            final String after = state.poisoned() ? "table takes no commits until reopened" : "tried again later";
            StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot compress partition, " + after + " [table="
                    + StoreDiagnostics.printable(def.name()) + ", folder=" + v.folder + ']', e);
            return false;
        }
    }

    private void pass() {
        final Map<TableState, Map<Version, Long>> still = new HashMap<>();
        for (final TableState state : store.states()) {
            if (stopped) {
                return;
            }
            final TableState.Snapshot current = state.current();
            if (current != null && current.def().compressed() && !state.poisoned() && !state.suspended()) {
                still.put(state, serve(state, current.partitions(), seen.getOrDefault(state, Map.of())));
            }
        }
        seen.clear();
        seen.putAll(still);
    }

    private void run() {
        while (!stopped) {
            try {
                pass();
            } catch (final Throwable t) {
                // the tables' next passes rely on this thread: it goes on
                Applier.report("compressor pass failed, it goes on", t);
            }
            if (!stopped) {
                LockSupport.parkNanos(this, Math.min(PASS_NANOS, Math.max(1L, quietNanos)));
            }
        }
    }

    // compresses the partitions of the table that were quiet long enough; returns those still to do, as seen holds them
    private Map<Version, Long> serve(final TableState state, final List<Version> partitions,
            final Map<Version, Long> before) {
        final Map<Version, Long> waiting = new IdentityHashMap<>();
        for (int i = 0; i < partitions.size() && !stopped; i++) {
            final Version v = partitions.get(i);
            if (v.packed || v.lowerBound() == partitions.getLast().lowerBound()) {
                continue;
            }
            final long nowNanos = System.nanoTime();
            final long sinceNanos = before.getOrDefault(v, nowNanos);
            if (nowNanos - sinceNanos < quietNanos) {
                waiting.put(v, sinceNanos);
                continue;
            }
            // held for this partition alone, so that the files of the one before it are deleted by now, and those a
            // drop leaves; and read again, as the partition may be gone or the compression turned off meanwhile
            final TableState.Snapshot held;
            try {
                held = state.acquire();
            } catch (final CdbException _) {
                // the table was dropped: the tables after it have their turn
                return Map.of();
            }
            try {
                if (held.def().compressed() && !state.poisoned() && held.partitions().indexOf(v) >= 0
                        && !compress(state, held.def(), v)) {
                    // changed, its writer busy, or failed: quiet again from now
                    waiting.put(v, System.nanoTime());
                }
            } finally {
                state.release(held);
            }
        }
        return waiting;
    }
}
