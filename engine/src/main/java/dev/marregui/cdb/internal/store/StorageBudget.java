package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.wal.Wal;

/**
 * The disk a store's root takes, and the check a statement that adds rows or rewrites columns passes before it writes.
 * Two refusals, each before anything is written: the file system's free space must hold what the commit writes (a
 * logged commit's rows twice, its log record, then its apply), the commits queued for the applier and
 * {@link #RESERVE_BYTES}; and, when the store has a limit, what the root takes plus the queued commits plus what the
 * commit writes must stay within it. Commits that free space (a
 * delete, a drop, a TTL, a detach) and the applier's writes are never refused: a commit answered from the log is
 * applied whatever the budget says. What the root takes is walked (every file counted once, by its file key, so a
 * column file a hard link shares between versions counts once): with a limit, once when the store opens, then every
 * {@link #WALK_AGE_NANOS} and right after a refusal by a thread of the budget's own, so no committing thread walks; the
 * bytes admitted since a walk began are added to it. Thread-safe.
 */
final class StorageBudget {

    /**
     * The free space the check keeps beyond what it counts: a checkpoint's small files, a partition rewritten to take
     * rows out of order, the other writers of the file system. 64 MiB, not measured: four times the 16 MiB a table's
     * log reaches before its checkpoint.
     */
    static final long RESERVE_BYTES = 64L << 20;

    /**
     * How often the walker measures the root: 10 s, as the applier's sweep of idle mappings; not measured. A walk reads
     * every file's size, about 10 us a file on a laptop's SSD (10,000 files in 100 ms).
     */
    static final long WALK_AGE_NANOS = TimeUnit.SECONDS.toNanos(10L);

    // the close waits this long for a walk in flight: as the store's wait for an open writer
    private static final long JOIN_MILLIS = 10_000L;
    private static final System.Logger LOG = System.getLogger(StorageBudget.class.getName());
    private static final String WAL = "_wal";

    // the bytes admitted since the last walk began
    private final AtomicLong admittedBytes = new AtomicLong();
    // the bytes admitted to be written after their check, not yet queued or landed: a logged commit's apply, a direct
    // commit's or an ATTACH's files; no walk takes them off
    private final AtomicLong applyingBytes = new AtomicLong();
    // commits refused for want of free space, and by the limit, since the store opened
    private final LongAdder diskRefusals = new LongAdder();
    private final FileStore fileStore;
    private final long limitBytes;
    private final LongAdder limitRefusals = new LongAdder();
    private final Path root;
    // the store's tables, a live view
    private final Iterable<TableState> states;
    // the tables whose logs failed during open, fixed before the walker starts
    private final Iterable<Store.DegradedTable> degraded;
    // measures the root every WALK_AGE_NANOS and after a refusal; null without a limit
    private final Thread walker;
    // one walk at a time: the walker's and SHOW STORAGE's
    private final ReentrantLock walking = new ReentrantLock();

    /** The free space the check keeps; {@link #RESERVE_BYTES}, lowered by tests only. */
    // written by a test before it commits, read by the committing threads
    @TestOnly
    volatile long reserveBytes = RESERVE_BYTES;

    /** The file system's free space for this process; the file store's, replaced by tests only. */
    // written by a test before it commits, read by the committing threads
    @TestOnly
    volatile LongSupplier usableBytes;

    /** Run by an admission between its two counts, so a test measures the root there; empty otherwise. */
    // written by a test before it commits, read by the committing threads
    @TestOnly
    volatile Runnable betweenCounts = () -> {
    };

    // written by stop before it unparks the walker, read by the walker
    private volatile boolean stopped;
    // written by a refusal before it unparks the walker, cleared by the walker before it walks
    private volatile boolean walkWanted;
    // written by the walking thread under walking, read by every admission: bytes or Long.MIN_VALUE when incomplete
    private volatile long walkedBytes;

    StorageBudget(
            final Path root,
            final long limitBytes,
            final Iterable<TableState> states,
            final Iterable<Store.DegradedTable> degraded,
            final String name
    ) throws IOException {
        this.root = root;
        this.limitBytes = limitBytes;
        this.states = states;
        this.degraded = degraded;
        this.fileStore = Files.getFileStore(root);
        this.usableBytes = this::fileStoreUsable;
        this.walker = limitBytes <= 0L ? null
                : Thread.ofPlatform().daemon().name("cdb-storage-" + name).unstarted(this::run);
    }

    /**
     * With a limit, measures the root on the calling thread, then starts the walker; once the tables are loaded. A
     * root that cannot be measured opens anyway, counted as empty until a walk succeeds.
     */
    void start() {
        if (walker == null) {
            return;
        }
        try {
            usage();
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot measure data root [root=" + root + ", cause="
                    + StoreDiagnostics.cause(e) + ']');
        }
        walker.start();
    }

    /** Stops the walker after its walk in flight; idempotent. */
    void stop() {
        stopped = true;
        if (walker == null) {
            return;
        }
        LockSupport.unpark(walker);
        if (walker.isAlive() && Thread.currentThread() != walker) {
            try {
                walker.join(JOIN_MILLIS);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The store's limit in bytes, 0 for none. */
    long limitBytes() {
        return limitBytes;
    }

    /**
     * Refuses, before it writes, a commit to {@code table} that writes about {@code bytes} to the disk at once and
     * {@code applyBytes} after the check (a logged commit's apply, a direct commit's write), while answered commits
     * whose applies will write {@code queuedBytes} wait for it. Only {@code bytes} are admitted; {@code applyBytes}
     * count as applying until queued or landed ({@link #applyQueued}), a queued apply as queued until it lands
     * ({@link #landed}), then as admitted until a walk that began after it sees it. {@code bytes} are never more than
     * {@code applyBytes}, and are written before {@link #applyQueued}: while they count as applying, a walk keeps as
     * many admitted bytes, for it may have begun before they were in a file.
     */
    void admit(final String table, final long bytes, final long applyBytes, final LongSupplier queuedBytes) {
        final long freeBytes = usableBytes.getAsLong();
        // read in the order bytes move through the terms: applying, queued, admitted, then walked; each move adds to
        // the next term before it takes off the last (a walk sets walkedBytes before it takes its admissions off), so
        // bytes that move while the terms are read are counted at least once
        final long applying = applyingBytes.get();
        final long pendingBytes = applying + queuedBytes.getAsLong();
        final long neededBytes = pendingBytes + bytes + applyBytes + reserveBytes;
        if (freeBytes < neededBytes) {
            diskRefusals.increment();
            throw new CdbException("refuse write, the disk is nearly full [table=" + table + ", freeBytes=" + freeBytes
                    + ", neededBytes=" + neededBytes + ']', -1);
        }
        if (limitBytes <= 0L) {
            applyingBytes.addAndGet(applyBytes);
            return;
        }
        // a partition written anew holds both versions until the old one is released
        final long growthBytes = pendingBytes + bytes + applyBytes;
        final long admitted = admittedBytes.get();
        final long measuredBytes = walkedBytes;
        if (measuredBytes == Long.MIN_VALUE) {
            limitRefusals.increment();
            walkWanted = true;
            LockSupport.unpark(walker);
            throw new CdbException("refuse write, storage usage is unknown [table=" + table + ", limitBytes="
                    + limitBytes + ']', -1);
        }
        final long usedBytes = admitted + measuredBytes;
        if (usedBytes + growthBytes > limitBytes) {
            // the measure may be stale and high (a drop, a delete or a checkpoint freed space since): the walker
            // measures again at once, so a retry counts what was freed
            limitRefusals.increment();
            walkWanted = true;
            LockSupport.unpark(walker);
            throw new CdbException("refuse write, the storage limit is reached [table=" + table + ", usedBytes="
                    + usedBytes + ", queuedBytes=" + pendingBytes + ", bytes=" + (bytes + applyBytes)
                    + ", limitBytes=" + limitBytes + ']', -1);
        }
        // applying first: a walk that reads the admission then reads that it may not be written yet
        applyingBytes.addAndGet(applyBytes);
        betweenCounts.run();
        admittedBytes.addAndGet(bytes);
    }

    /**
     * Whether {@link #admit} would pass a commit of one byte now, {@code queuedBytes} waiting for the applier: once
     * false, every statement that adds rows is refused. It counts no refusal and asks for no measure.
     */
    boolean acceptsRows(final LongSupplier queuedBytes) {
        // applying before queued, as admit reads them
        final long applying = applyingBytes.get();
        final long pendingBytes = applying + queuedBytes.getAsLong();
        if (usableBytes.getAsLong() <= pendingBytes + reserveBytes) {
            return false;
        }
        if (limitBytes <= 0L) {
            return true;
        }
        final long usedBytes = usedBytes();
        return usedBytes >= 0L && usedBytes + pendingBytes < limitBytes;
    }

    /** The file system's free space for this process. */
    long freeBytes() {
        return usableBytes.getAsLong();
    }

    /** What the root takes by the last measure and the admissions since; -1 without a limit or while unknown. */
    long usedBytes() {
        // admissions first, as admit reads them
        final long admitted = admittedBytes.get();
        final long measuredBytes = walkedBytes;
        return limitBytes <= 0L || measuredBytes == Long.MIN_VALUE ? -1L : admitted + measuredBytes;
    }

    /** The commits refused since the store opened because the disk was nearly full. */
    long diskRefusals() {
        return diskRefusals.sum();
    }

    /** The commits refused since the store opened by the limit, or while usage under a limit was unknown. */
    long limitRefusals() {
        return limitRefusals.sum();
    }

    /** Stops counting {@code applyBytes} as applying: the commit is queued, where they count, landed, or failed. */
    void applyQueued(final long applyBytes) {
        applyingBytes.addAndGet(-applyBytes);
    }

    /** The bytes admitted to be written after their check, not yet queued or landed. */
    @TestOnly
    long applyingBytes() {
        return applyingBytes.get();
    }

    /** The bytes admitted, or landed, since the last walk began. */
    @TestOnly
    long admittedBytes() {
        return admittedBytes.get();
    }

    /**
     * Counts {@code bytes} written after their check as admitted: a measure that began before they landed may have
     * missed them, and only admissions written before a measure began are taken off by it.
     */
    void landed(final long bytes) {
        admittedBytes.addAndGet(bytes);
    }

    /** What the root takes now, walked on the calling thread; the next admissions count from it. */
    StorageUsage usage() {
        walking.lock();
        try {
            return walk();
        } finally {
            walking.unlock();
        }
    }

    // walks every WALK_AGE_NANOS, sooner when a refusal asks, until stopped
    private void run() {
        long dueNanos = System.nanoTime() + WALK_AGE_NANOS;
        while (!stopped) {
            final long leftNanos = dueNanos - System.nanoTime();
            if (leftNanos > 0L && !walkWanted) {
                LockSupport.parkNanos(leftNanos);
                continue;
            }
            walkWanted = false;
            try {
                usage();
            } catch (final RuntimeException e) {
                // a failed walk sets nothing, so the last measure stands until the next one
                LOG.log(System.Logger.Level.WARNING, "cannot measure data root [root=" + root + ", cause="
                        + StoreDiagnostics.cause(e) + ']');
            } catch (final Error e) {
                LOG.log(System.Logger.Level.WARNING, "cannot measure data root [root=" + root + ']', e);
            }
            dueNanos = System.nanoTime() + WALK_AGE_NANOS;
        }
    }

    // the caller holds walking
    private StorageUsage walk() {
        // the admissions this walk sees in the files: those of commits still applying may be written after it passed
        // them, so as many bytes stay admitted, counted twice at most until the next walk; admitted before applying,
        // the order admit counts them against
        final long admittedBefore = admittedBytes.get();
        final long writtenBefore = Math.max(0L, admittedBefore - applyingBytes.get());
        final Set<Object> seen = new HashSet<>();
        final Set<Path> tableDirs = new HashSet<>();
        final List<StorageUsage.Table> tables = new ArrayList<>();
        long total = 0L;
        boolean complete = true;
        for (final TableState state : states) {
            final TableState.Snapshot snapshot = state.current();
            if (snapshot == null) {
                continue;
            }
            tableDirs.add(state.dir);
            final Set<String> named = new HashSet<>();
            for (final Version version : snapshot.orderedVersions()) {
                named.add(version.folder);
            }
            final StorageUsage.Table usage = walkTable(state.dir, named, snapshot.def().name(),
                    state.wal.usedBytes(), null, seen);
            tables.add(usage);
            total += usage.totalBytes();
        }
        for (final Store.DegradedTable table : degraded) {
            tableDirs.add(table.dir());
            try {
                if (table.checkpointed() == null) {
                    // The disk usage is measurable even when the checkpoint cannot classify its files.
                    total += treeBytes(table.dir(), seen, true) - space(table.dir().resolve(WAL), table.logBytes());
                    tables.add(unknownTableUsage(table));
                } else {
                    final StorageUsage.Table usage = walkTable(table.dir(), table.checkpointed(), table.def().name(),
                            table.logBytes(), table.reason(), seen);
                    tables.add(usage);
                    total += usage.totalBytes();
                }
            } catch (final CdbException | DirectoryIteratorException e) {
                if (!(e.getCause() instanceof IOException)) {
                    throw e;
                }
                complete = false;
                tables.add(unknownTableUsage(table));
            }
        }
        // the rest of the root: its lock, and the folders of dropped tables not yet deleted
        try (final DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (final Path entry : entries) {
                if (!tableDirs.contains(entry)) {
                    total += treeBytes(entry, seen, false);
                }
            }
        } catch (final IOException e) {
            throw new CdbException("cannot measure data root [root=" + root + ']', e);
        }
        tables.sort(Comparator.comparing(StorageUsage.Table::table));
        final long measured = complete ? total : Long.MIN_VALUE;
        walkedBytes = measured;
        if (complete) {
            admittedBytes.addAndGet(-writtenBefore);
        }
        return new StorageUsage(List.copyOf(tables), measured, limitBytes, usableBytes.getAsLong());
    }

    private static StorageUsage.Table unknownTableUsage(final Store.DegradedTable table) {
        return new StorageUsage.Table(table.def().name(), Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE,
                table.reason());
    }

    // a table's files: the folders its snapshot names first, so a file they share with an older version counts there
    private StorageUsage.Table walkTable(
            final Path dir,
            final Set<String> named,
            final String table,
            final long logBytes,
            final String error,
            final Set<Object> seen
    ) {
        long data = 0L;
        long versions = 0L;
        long log = 0L;
        for (final String folder : named) {
            data += treeBytes(dir.resolve(folder), seen, error != null);
        }
        try (final DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (final Path entry : entries) {
                final String name = entry.getFileName().toString();
                if (named.contains(name)) {
                    continue;
                }
                final long bytes = treeBytes(entry, seen, error != null);
                if (WAL.equals(name)) {
                    // by its own count: without the space laid out after its records, which admit does not count, and
                    // with a record admitted that is not in the file yet
                    log += logBytes == Long.MIN_VALUE ? bytes : logBytes;
                } else if (Wal.CUT_FILE.equals(name)) {
                    log += bytes;
                } else if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    versions += bytes;
                } else {
                    data += bytes;
                }
            }
        } catch (final NoSuchFileException _) {
            // dropped while walked
        } catch (final IOException e) {
            throw new CdbException("cannot measure table folder [dir=" + dir + ']', e);
        }
        return new StorageUsage.Table(table, data, versions, log, error);
    }

    // the bytes of a degraded table's log after its records, 0 when unknown
    private static long space(final Path log, final long logBytes) {
        try {
            return logBytes == Long.MIN_VALUE ? 0L : Math.max(0L, Files.size(log) - logBytes);
        } catch (final IOException _) {
            return 0L;
        }
    }

    // Unreadable files outside degraded tables count nothing, including special directories such as lost+found.
    private long treeBytes(final Path path, final Set<Object> seen, final boolean degradedTable) {
        if (stopped) {
            // a close ends the walk in flight: what it counted is not kept
            throw new CdbException("refuse to measure a closed store [root=" + root + ']', -1);
        }
        final BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (final IOException e) {
            if (e instanceof NoSuchFileException || !degradedTable && e instanceof AccessDeniedException) {
                return 0L;
            }
            throw new CdbException("cannot measure file [path=" + path + ']', e);
        }
        if (!attributes.isDirectory()) {
            final Object key = attributes.fileKey();
            return key != null && !seen.add(key) ? 0L : attributes.size();
        }
        long bytes = 0L;
        try (final DirectoryStream<Path> entries = Files.newDirectoryStream(path)) {
            for (final Path entry : entries) {
                bytes += treeBytes(entry, seen, degradedTable);
            }
        } catch (final IOException e) {
            if (!(e instanceof NoSuchFileException || !degradedTable && e instanceof AccessDeniedException)) {
                throw new CdbException("cannot measure folder [dir=" + path + ']', e);
            }
        }
        return bytes;
    }

    private long fileStoreUsable() {
        try {
            return fileStore.getUsableSpace();
        } catch (final IOException e) {
            throw new CdbException("cannot read free space [root=" + root + ']', e);
        }
    }
}
