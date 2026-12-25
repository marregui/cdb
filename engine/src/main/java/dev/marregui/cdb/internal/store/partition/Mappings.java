package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.internal.store.files.StoreFiles;

/**
 * The memory mappings one {@code Store} holds, bounded so that the store never takes all the operating system has:
 * Linux allows a process {@code vm.max_map_count} of them, and macOS counts each mapped file among the open files of
 * the whole machine. One per store, shared by its tables' versions on every reader thread. A {@link Version} reserves
 * a mapping before it makes one. At the limit the reservation releases versions no read is using, which their next
 * read maps again. No read is refused: when reads in progress use every mapping, the count passes the limit by what
 * they are reading, for which the system's limit has room.
 */
public final class Mappings {

    private static final System.Logger LOG = System.getLogger(Mappings.class.getName());
    /** A store takes one part in this many of the system's limit: half, room for the JVM's own mappings. */
    static final long SYSTEM_SHARE = 2L;
    /**
     * The limit where the system's cannot be read (macOS): Linux's default for a process, a quarter of the 263,168
     * open files one Mac was measured to allow.
     */
    static final long LIMIT_UNREAD = 65_530L;
    // an idle time every version has, one read after the pass took its clock included
    private static final long ANY_IDLE_NANOS = Long.MIN_VALUE;
    // how long a read waits for another one making room before it goes past the limit: 100 ms, chosen so a query's
    // cancel is never held up for longer by it, not measured
    private static final long ROOM_WAIT_MILLIS = 100L;
    // the least time between two warnings: 10 min, chosen so a scan that goes past the limit again and again logs a
    // line an operator sees, not one per release
    private static final long WARN_NANOS = TimeUnit.MINUTES.toNanos(10L);

    private final AtomicLong count = new AtomicLong();
    // the versions with an arena open; each adds and removes itself under its own lock
    private final Set<Version> mapped = ConcurrentHashMap.newKeySet();
    // held by the one reader making room; taken before a version's lock, never while holding one
    private final ReentrantLock roomLock = new ReentrantLock();
    private final long limit;
    private final String store;
    private final System.Logger log;
    // guarded by roomLock
    private boolean warned;
    // guarded by roomLock: when warned was last logged
    private long warnedNanos;

    /** Counts without a limit. */
    @TestOnly
    Mappings() {
        this(Long.MAX_VALUE, "", LOG);
    }

    /**
     * Bounds {@code store}'s mappings by its share of the limit {@code limitFile} holds
     * ({@code /proc/sys/vm/max_map_count}), by {@link #LIMIT_UNREAD} when it cannot be read.
     */
    public Mappings(final Path limitFile, final String store) {
        this(limitOf(limitFile), store, LOG);
    }

    /** Bounds {@code store}'s mappings by {@code limit}, warning through {@code log}. */
    Mappings(final long limit, final String store, final System.Logger log) {
        this.limit = limit;
        this.store = store;
        this.log = log;
    }

    /**
     * Counts {@code segments} mappings the caller is about to make, first releasing unused versions when they would
     * pass the limit. The caller holds no version's lock and no pin, so readers making room at once can release each
     * other's versions, and gives back with {@link #unmapped} what it does not map.
     */
    void reserve(final int segments) {
        if (tryReserve(segments)) {
            return;
        }
        if (!lockRoom()) {
            count.addAndGet(segments);
            return;
        }
        try {
            // another reader may have made room while this one waited
            if (tryReserve(segments)) {
                return;
            }
            final long before = count.get();
            makeRoom();
            warn(before, count.getAndAdd(segments));
        } finally {
            roomLock.unlock();
        }
    }

    /** Counts {@code segments} mappings released, or reserved and not made. */
    void unmapped(final int segments) {
        count.addAndGet(-segments);
    }

    /** {@code version} opened its arena: {@link #reserve} may release it. Called under the version's lock. */
    void opened(final Version version) {
        mapped.add(version);
    }

    /** {@code version} is closing its arena. Called under the version's lock. */
    void closed(final Version version) {
        mapped.remove(version);
    }

    /** The mappings held now. */
    public long count() {
        return count.get();
    }

    /** The mappings past which unused ones are released. */
    public long limit() {
        return limit;
    }

    // false when another reader kept the lock for the whole wait, or this thread was interrupted
    private boolean lockRoom() {
        try {
            return roomLock.tryLock(ROOM_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean tryReserve(final int segments) {
        long now = count.get();
        while (now <= limit - segments) {
            final long seen = count.compareAndExchange(now, now + segments);
            if (seen == now) {
                return true;
            }
            now = seen;
        }
        return false;
    }

    // releases versions no read is using until a quarter of the limit is free, so the next reads find room without
    // another pass. Under roomLock
    private void makeRoom() {
        final long nowNanos = System.nanoTime();
        final long target = limit - Math.ceilDiv(limit, 4L);
        for (final Version version : mapped) {
            if (count.get() <= target) {
                return;
            }
            version.releaseIfIdle(nowNanos, ANY_IDLE_NANOS);
        }
    }

    // under roomLock
    private void warn(final long before, final long left) {
        final long nowNanos = System.nanoTime();
        if (warned && nowNanos - warnedNanos < WARN_NANOS) {
            return;
        }
        warned = true;
        warnedNanos = nowNanos;
        log.log(System.Logger.Level.WARNING, "store at its limit of mappings, releasing the unused ones [mappings="
                + before + ", left=" + left + ", limit=" + limit + ", store=" + store + ']');
    }

    // absent, unreadable or not a positive number: LIMIT_UNREAD
    private static long limitOf(final Path limitFile) {
        try {
            final long system = Long.parseLong(StoreFiles.readText(limitFile).strip());
            return system > 0L ? Math.max(1L, system / SYSTEM_SHARE) : LIMIT_UNREAD;
        } catch (final IOException | NumberFormatException _) {
            return LIMIT_UNREAD;
        }
    }
}
