package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.partition.Mappings;
import dev.marregui.cdb.internal.store.partition.SymbolTable;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.store.wal.Wal;
import dev.marregui.cdb.internal.store.wal.WalStatus;

/**
 * One table of a {@link Store}: its folder, its log, its symbol dictionaries, its committed snapshot, the snapshot
 * {@code _txn} names (the last checkpoint's) and the one-writer lease. {@link #lock} guards both snapshots, every
 * {@link Version#refs} of the table, the holders of each folder and the lease; files are freed outside it. Snapshots
 * may hold several versions of one folder, each at its own row count (a commit appends in place): a version is unmapped
 * when no snapshot holds it, and its folder deleted when no held version maps it and the checkpointed {@code _txn} does
 * not name it, since a crash brings that transaction back.
 */
final class TableState {

    // Both waits poll a statement's cancel flag at the freshness wait's 50 ms interval.
    private static final long CANCEL_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final System.Logger LOG = System.getLogger(TableState.class.getName());
    private static final Poison UNKNOWN_POISON = new Poison(null, null);

    final Path dir;
    final String key;
    // its own monitor's: the lease holder appends, whoever checkpoints cuts after it
    final Wal wal;

    /**
     * Held by whoever writes the column files, the dictionaries, {@link #torn}, {@link #written} and {@link #created},
     * or checkpoints: the applier, the checkpointer, a direct commit, the store's checkpoint and close. Taken before
     * {@link #lock}.
     */
    final ApplyLock applyLock = new ApplyLock();
    /**
     * Held by whoever forces the column files: a checkpoint for all of them, and the checkpointer for one folder at a
     * time when it forces them ahead, without {@link #applyLock}. Taken after {@link #applyLock} and the log's
     * monitors, before {@link #lock}. The wait for it has no bound: the holder does what the waiter needs done.
     */
    final ReentrantLock forceLock = new ReentrantLock();
    // the store's mappings, shared by every table's versions
    final Mappings mappings;

    private final Store store;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition writerFree = lock.newCondition();
    private final Condition applied = lock.newCondition();
    // guarded by lock: the commits answered from the log and not yet applied, in transaction order
    private final ArrayDeque<Queued> queue = new ArrayDeque<>();
    // guarded by lock
    private long queuedRows;
    // guarded by lock
    private long queuedBytes;
    // guarded by lock: the bytes the queued commits' applies will write on disk
    private long queuedDiskBytes;
    // guarded by lock: the disk bytes of queued commits published and not yet counted as admitted by the budget
    private long releasedDiskBytes;
    // guarded by lock: the bytes of queued commits published and not yet taken by the applier's accounting
    private long releasedBytes;
    // guarded by lock: set once a suspend or a drop took the table's bytes off the store's queued budget, so neither
    // that path nor a later apply takes them off again
    private boolean offBudget;
    // guarded by lock: readers waiting for the applier since it last applied the table
    private int demands;
    // written by the lease holder once a commit is answered, under lock; read by readers and the applier
    private volatile long loggedTxn;
    // written under lock when a snapshot is published; read by readers deciding whether to wait
    private volatile long appliedTxn;
    // written by the applier or the checkpointer when it gives up on the table; read by commits and readers
    private volatile boolean suspended;
    // applyLock's: set by the drop before it lets the lock go, so a turn of the applier or the checkpointer that
    // takes the lock after it writes nothing into the dropped folder
    private boolean forgotten;
    // the last apply failure, written by the applier or the checkpointer's drain under applyLock and cleared by the
    // next apply; read by the status listing
    private volatile String lastError;
    // written under applyLock by whoever applies or checkpoints; the status listing reads them racily
    private volatile long applies;
    private volatile long demandedApplies;
    private volatile long appliedTxns;
    private volatile long appliedRows;
    private volatile long lastApplyMicros;
    private volatile long applyMicros;
    private volatile long checkpoints;
    private volatile long checkpointNanos = System.nanoTime();
    // when the table's apply or its checkpoint last wrote, forced or published something: written by the threads that
    // do, under applyLock or for its holder, read by the reads that wait for the apply
    private volatile long progressNanos = System.nanoTime();
    // true from when a turn of the table with commits to apply finds the apply lock held until one gets it, over the
    // retries between: written by the applier's thread alone, read by the reads that wait for the apply
    volatile boolean lockedOut;
    // guarded by applyLock: a checkpoint was put off since the last one that ran
    private boolean checkpointPostponed;
    final ApplySchedule schedule = new ApplySchedule();
    // batches failed in a row: written under applyLock by the applier and the checkpointer, whose drain applies too;
    // read by the applier without it
    volatile int failures;
    // when a failed batch is retried, by System.nanoTime(): written before failures and read after it, by the same
    volatile long retryNanos;
    // guarded by lock
    private Snapshot current;
    // guarded by lock: the snapshot the checkpointed _txn names; a folder it names is never deleted
    private Snapshot named;
    // written by the checkpoint thread after the move, under applyLock or during single-threaded recovery. Writers
    // read it to decide whether to undo. Version release reads it to keep the new folders if checkpointing stops
    // before named or doubted records them. Startup uses it to account for the visible checkpoint after replay fails.
    private volatile Snapshot replaced;
    // guarded by applyLock: whether the checkpoint under way, or the last one, has forced all its _txn names
    private boolean checkpointForced;
    // guarded by lock: the snapshots whose _txn was moved into place without its folder force holding since named's,
    // so any of them or named may come back after a power cut; their folders are kept as named's until one holds
    private final List<Snapshot> doubted = new ArrayList<>();
    // guarded by lock: the last published snapshot, current while the table is open and the last one after close
    private Snapshot latest;
    // guarded by lock: per folder, the versions mapping it that some snapshot holds
    private final Map<String, Integer> holders = new HashMap<>();
    // guarded by lock
    private boolean writerOpen;
    // guarded by lock: threads waiting in leaseUnlessClosed. A thread that asks while others wait joins them, so a
    // holder that lets the lease go and asks again at once cannot take it from a waiter every time.
    private int leaseWaiters;
    // guarded by lock: set once the table is dropped, and once its folder's delete is claimed, by the last to let go
    private boolean dropped;
    private boolean folderDeleted;
    // applyLock's, and the opening thread's before it: one dictionary per column index, null for non-SYMBOL
    private final List<SymbolTable> symbols = new ArrayList<>();
    // the lease holder's: when the last wait for the dictionaries failed, what was applied then, -1 for none, and how
    // long it had lasted
    private long symbolWaitFailedNanos;
    private long symbolWaitFailedTxn = -1L;
    private long symbolWaitNanos;
    // written under applyLock, read by a commit's storage estimate without it: folders with bytes past their
    // committed ends, cut only at the next open
    private final Set<String> torn = ConcurrentHashMap.newKeySet();
    // applyLock's
    private final LateTail lateTail = new LateTail();
    // applyLock's: the folders applies wrote to since the last checkpoint, and those of them they created
    private final Set<String> written = new HashSet<>();
    private final Set<String> created = new HashSet<>();
    // guarded by lock: the folders of written whose files and entries the checkpointer forced after their last write
    private final Set<String> forcedAhead = new HashSet<>();
    // guarded by lock: the folder the checkpointer forces now, null once it is forced or a commit wrote to it meanwhile
    private String forcingAhead;
    // Set under lock by the writer, the applier, the checkpointer or the log forcer and read by commits and status. The
    // lock orders a failed force with WAL enqueue, which is the point at which the writer may answer its commit.
    private volatile Poison poison;

    /**
     * A commit answered from the log, not yet applied: its rows, when it was queued, its rows' estimated memory and the
     * bytes its apply will write on disk, the partitions it writes anew included.
     */
    record Queued(long txn, RowBlock rows, long queuedNanos, long bytes, long diskBytes) {
    }

    /** A committed transaction: its number, the definition and the partitions in time order. */
    record Snapshot(long txn, TableDef def, List<Version> partitions, List<Version> detached) {

        Snapshot(final long txn, final TableDef def, final List<Version> partitions) {
            this(txn, def, partitions, List.of());
        }

        Snapshot {
            partitions = List.copyOf(partitions);
            detached = List.copyOf(detached);
            for (final Version v : partitions) {
                if (v.isParquet()) {
                    // a query would read its columns as NULL: only a detached partition is kept as Parquet
                    throw new IllegalStateException("refuse attached Parquet partition [folder=" + v.folder + ']');
                }
            }
        }

        List<Version> orderedVersions() {
            if (detached.isEmpty()) {
                return partitions;
            }
            final List<Version> versions = new ArrayList<>(partitions.size() + detached.size());
            versions.addAll(partitions);
            versions.addAll(detached);
            versions.sort(Comparator.comparingLong(Version::lowerBound));
            return versions;
        }

        long rowCount() {
            long rows = 0L;
            for (final Version v : partitions) {
                rows += v.rowCount();
            }
            return rows;
        }
    }

    /**
     * The table in {@code dir} of definition {@code def}, its log {@code wal}; {@code symbolBytes} holds per column the
     * length its symbol file had at the last checkpoint, the file cut to it (-1, or past its end: taken as it is).
     */
    TableState(final Store store, final Path dir, final TableDef def, final long[] symbolBytes, final Wal wal) {
        this.store = store;
        this.dir = dir;
        this.key = key(def.name());
        this.wal = wal;
        this.mappings = store.mappings();
        final List<ColumnDef> columns = def.columns();
        try {
            for (int c = 0; c < columns.size(); c++) {
                addSymbols(columns.get(c), c < symbolBytes.length ? symbolBytes[c] : -1L);
            }
        } catch (final RuntimeException | Error e) {
            trimSymbols(0);
            throw e;
        }
    }

    static String key(final String table) {
        return table.toLowerCase(Locale.ROOT);
    }

    /** The symbol dictionaries by column index, null for a column that is not SYMBOL. */
    List<SymbolTable> symbols() {
        return symbols;
    }

    /**
     * The folders no commit appends to until the store opens again and cuts their files to the committed ends, which
     * they run past: a failed commit appended to them, or a part keeps only their first rows, the others still read
     * there by the snapshots before it.
     */
    Set<String> torn() {
        return torn;
    }

    /** The length of the tails of the table's partitions, the caller holding {@link #applyLock}. */
    LateTail lateTail() {
        return lateTail;
    }

    /** Adds the dictionary of {@code column}, the next column, opening its file. */
    void addSymbols(final ColumnDef column) {
        addSymbols(column, -1L);
    }

    /**
     * True once a force failed under a commit: its log append, or a checkpoint after a logged commit, of a direct
     * commit or after a replay. The page cache cannot be trusted after it, so commits are refused until reopen.
     */
    boolean poisoned() {
        return poison != null;
    }

    void poison() {
        recordPoison(UNKNOWN_POISON);
    }

    /** Keeps the first known failure for commit refusals and status until reopen, whatever applies after. */
    void poison(final String error, final Throwable cause) {
        recordPoison(new Poison(error, cause));
    }

    private void recordPoison(final Poison failure) {
        lock.lock();
        try {
            if (poison == null || poison == UNKNOWN_POISON) {
                poison = failure;
            }
        } finally {
            lock.unlock();
        }
    }

    CdbException failedCommit() {
        final Poison failure = poison;
        final String prefix = "refuse commit to failed table [table=" + StoreDiagnostics.printable(key);
        if (failure == null || failure == UNKNOWN_POISON) {
            return new CdbException(prefix + ']', -1);
        }
        return new CdbException(prefix + ", cause=" + StoreDiagnostics.printable(failure.error()) + ']',
                failure.cause());
    }

    /**
     * True when the applier gave up on the table after repeated failures: its commits are refused and reads that need
     * the queued ones fail, until the store reopens and replays the log.
     */
    boolean suspended() {
        return suspended;
    }

    void suspend(final String error) {
        lastError = error;
        suspended = true;
        signalApplied();
    }

    void failed(final String error) {
        lastError = error;
    }

    /**
     * Marks the table dropped, the caller holding {@link #applyLock}: later turns of the applier and the
     * checkpointer write nothing.
     */
    void forget() {
        forgotten = true;
    }

    /** True once {@link #forget} marked the table, the caller holding {@link #applyLock}. */
    boolean forgotten() {
        return forgotten;
    }

    /** The last transaction answered: logged, or written by a direct commit. */
    long loggedTxn() {
        return loggedTxn;
    }

    /** The last transaction published to readers. */
    long appliedTxn() {
        return appliedTxn;
    }

    /**
     * Queues {@code commit}, answered once this returns; its transaction becomes the logged one. A closed or poisoned
     * table refuses the commit, and the writer then cuts its record out of the log.
     * True when its bytes count on the store's queued budget; false once
     * {@link #takeBudgetBytes} took the table off it, so the caller adds nothing that no later path takes off.
     */
    boolean enqueue(final Queued commit) {
        lock.lock();
        try {
            if (current == null) {
                throw new CdbException("refuse commit to closed table [table=" + key + ", txn=" + commit.txn() + ']',
                        -1);
            }
            if (poisoned()) {
                throw failedCommit();
            }
            queue.addLast(commit);
            queuedRows += commit.rows().size;
            queuedBytes += commit.bytes();
            queuedDiskBytes += commit.diskBytes();
            loggedTxn = commit.txn();
            return !offBudget;
        } finally {
            lock.unlock();
        }
    }

    /** The queued commits from the oldest, as many as fit in {@code maxRows} rows and at least one; empty when none. */
    List<Queued> peekQueued(final int maxRows) {
        lock.lock();
        try {
            final List<Queued> batch = new ArrayList<>();
            long rows = 0L;
            for (final Queued q : queue) {
                if (!batch.isEmpty() && rows + q.rows().size > maxRows) {
                    break;
                }
                batch.add(q);
                rows += q.rows().size;
            }
            return batch;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The bytes of the queued commits published since the last call, which {@link #publish} dropped; 0 once
     * {@link #takeBudgetBytes} took the table off the budget.
     */
    long takeReleasedBytes() {
        lock.lock();
        try {
            final long released = offBudget ? 0L : releasedBytes;
            releasedBytes = 0L;
            return released;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The bytes the table holds on the store's queued budget, its queued commits and those published since the last
     * {@link #takeReleasedBytes}, taken off once, by a suspend or a drop: every later call answers 0.
     */
    long takeBudgetBytes() {
        lock.lock();
        try {
            if (offBudget) {
                return 0L;
            }
            offBudget = true;
            final long bytes = queuedBytes + releasedBytes;
            releasedBytes = 0L;
            return bytes;
        } finally {
            lock.unlock();
        }
    }

    // called with lock held: drops the queued commits up to txn, published with it, so no reader sees them twice
    private void dequeueThrough(final long txn) {
        while (!queue.isEmpty() && queue.peekFirst().txn() <= txn) {
            final Queued q = queue.removeFirst();
            queuedRows -= q.rows().size;
            queuedBytes -= q.bytes();
            queuedDiskBytes -= q.diskBytes();
            releasedDiskBytes += q.diskBytes();
            releasedBytes += q.bytes();
        }
    }

    /** When the oldest queued commit was queued, by {@link System#nanoTime()}; {@code none} when nothing is queued. */
    long oldestQueuedNanos(final long none) {
        lock.lock();
        try {
            return queue.isEmpty() ? none : queue.peekFirst().queuedNanos();
        } finally {
            lock.unlock();
        }
    }

    long queuedRows() {
        lock.lock();
        try {
            return queuedRows;
        } finally {
            lock.unlock();
        }
    }

    /** The estimated memory of the queued commits' rows. */
    long queuedBytes() {
        lock.lock();
        try {
            return queuedBytes;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The bytes the queued commits' applies will write on disk, and those published commits wrote that the budget has
     * not yet counted ({@link #countedDiskBytes}).
     */
    long queuedDiskBytes() {
        lock.lock();
        try {
            return queuedDiskBytes + releasedDiskBytes;
        } finally {
            lock.unlock();
        }
    }

    /** The disk bytes published commits wrote that the budget has not yet counted. */
    long releasedDiskBytes() {
        lock.lock();
        try {
            return releasedDiskBytes;
        } finally {
            lock.unlock();
        }
    }

    /** Takes {@code bytes} of {@link #releasedDiskBytes} off, once the budget counts them as admitted. */
    void countedDiskBytes(final long bytes) {
        lock.lock();
        try {
            releasedDiskBytes -= bytes;
        } finally {
            lock.unlock();
        }
    }

    /** Counts a reader that is about to wait for the applier, before it wakes the applier. */
    void demand() {
        lock.lock();
        try {
            demands++;
        } finally {
            lock.unlock();
        }
    }

    /** True when a reader waited for the applier since the last call; clears it. */
    boolean takeDemand() {
        lock.lock();
        try {
            final boolean demanded = demands > 0;
            demands = 0;
            return demanded;
        } finally {
            lock.unlock();
        }
    }

    /** True when a reader waits for the applier. */
    boolean demanded() {
        lock.lock();
        try {
            return demands > 0;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits for transaction {@code txn} to be published; false when it was not: {@code timeoutNanos} passed since the
     * wait began and since the last progress the wait counts ({@link Applier#progressBefore}); the table closed or its
     * applier gave up. A read stopped by cancellation throws a
     * {@link CdbException#queryCancelled() cancellation failure}.
     */
    boolean awaitApplied(final long txn, final long timeoutNanos, final Applier applier, final CdbCancel cancel) {
        lock.lock();
        try {
            final long startNanos = System.nanoTime();
            while (current != null && current.txn() < txn && !suspended) {
                final long lastNanos = applier.progressBefore(this);
                final long sinceNanos = lastNanos - startNanos > 0L ? lastNanos : startNanos;
                final long remainingNanos = timeoutNanos - (System.nanoTime() - sinceNanos);
                checkCancellation(cancel);
                if (remainingNanos <= 0L) {
                    return false;
                }
                applied.awaitNanos(cancel == null ? remainingNanos : Math.min(remainingNanos, CANCEL_POLL_NANOS));
            }
            return current != null && current.txn() >= txn;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            checkCancellation(cancel);
            throw new CdbException("cannot read table, interrupted waiting for its commits [table=" + key + ", txn="
                    + txn + ']', e);
        } finally {
            lock.unlock();
        }
    }

    /** Tells the reads that wait for the table's apply that it, or the checkpoint before it, goes on. */
    void progressed() {
        progressNanos = System.nanoTime();
    }

    /** When the table last {@link #progressed} or its {@link #applyLock} was last taken, whichever is later. */
    long progressNanos() {
        final long lastNanos = progressNanos;
        final long heldNanos = applyLock.heldNanos();
        return heldNanos - lastNanos > 0L ? heldNanos : lastNanos;
    }

    /** Counts a batch the applier published: {@code txns} commits of {@code rows} rows in {@code micros}. */
    void countApply(final long txns, final long rows, final long micros, final boolean demanded) {
        applies++;
        if (demanded) {
            demandedApplies++;
        }
        appliedTxns += txns;
        appliedRows += rows;
        lastApplyMicros = micros;
        applyMicros += micros;
        lastError = null;
    }

    /** Counts a checkpoint of transaction {@code txn}. */
    void countCheckpoint(final long txn) {
        checkpoints++;
        checkpointNanos = System.nanoTime();
        checkpointPostponed = false;
    }

    /**
     * Puts the checkpoint off by the idle interval, or until the next commit when one is due by the log's size. True
     * for the first since a checkpoint ran.
     */
    boolean postponeCheckpoint() {
        final boolean first = !checkpointPostponed;
        checkpointPostponed = true;
        checkpointNanos = System.nanoTime();
        return first;
    }

    /** When the last checkpoint ran or was put off, by {@link System#nanoTime()}, or the table opened. */
    long checkpointNanos() {
        return checkpointNanos;
    }

    /** The table's log and its application now, under the definition's name {@code table}. */
    WalStatus status(final String table, final long nowNanos, final int memoryPressure) {
        final long txns;
        final long rows;
        final long bytes;
        final long oldest;
        lock.lock();
        try {
            txns = queue.size();
            rows = queuedRows;
            bytes = queuedBytes;
            oldest = queue.isEmpty() ? nowNanos : queue.peekFirst().queuedNanos();
        } finally {
            lock.unlock();
        }
        final Snapshot checkpointedSnapshot = checkpointed();
        final Poison failure = poison;
        return new WalStatus(table, failure != null || suspended, appliedTxn, loggedTxn, txns, rows, bytes,
                TimeUnit.NANOSECONDS.toMillis(nowNanos - oldest),
                TimeUnit.NANOSECONDS.toMillis(schedule.intervalNanos()),
                applies, demandedApplies, appliedTxns, appliedRows, lastApplyMicros, applyMicros, checkpoints,
                checkpointedSnapshot == null ? 0L : checkpointedSnapshot.txn(), wal.bytes(), memoryPressure,
                failure == null || failure == UNKNOWN_POISON ? lastError : failure.error());
    }

    /**
     * Records {@code versions}, written by a commit, for the next checkpoint to force; {@code fresh} if it made them.
     */
    void wrote(final List<Version> versions, final boolean fresh) {
        lock.lock();
        try {
            for (final Version v : versions) {
                written.add(v.folder);
                if (fresh) {
                    created.add(v.folder);
                }
                // a force under way may have missed these bytes, and one before them did
                forcedAhead.remove(v.folder);
                if (v.folder.equals(forcingAhead)) {
                    forcingAhead = null;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** Marks {@code folder} as being forced ahead of the next checkpoint, the caller holding {@link #forceLock}. */
    void forcingAhead(final String folder) {
        lock.lock();
        try {
            forcingAhead = folder;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Records that the folder given to {@link #forcingAhead(String)} is forced, unless a commit wrote to it since: the
     * next checkpoint then forces it again.
     */
    void recordForcedAhead() {
        lock.lock();
        try {
            if (forcingAhead != null) {
                forcedAhead.add(forcingAhead);
                forcingAhead = null;
            }
        } finally {
            lock.unlock();
        }
    }

    /** True when the files and entries of {@code folder} were forced after its last write. */
    boolean forcedAhead(final String folder) {
        lock.lock();
        try {
            return forcedAhead.contains(folder);
        } finally {
            lock.unlock();
        }
    }

    /** Forgets the folders written, the caller holding {@link #applyLock}: a checkpoint made them durable. */
    void clearWritten() {
        written.clear();
        created.clear();
        lock.lock();
        try {
            forcedAhead.clear();
        } finally {
            lock.unlock();
        }
    }

    /** The folders written since the last checkpoint. */
    Set<String> written() {
        return written;
    }

    /** The folders created since the last checkpoint. */
    Set<String> created() {
        return created;
    }

    /** The snapshot the checkpointed {@code _txn} names. */
    Snapshot checkpointed() {
        lock.lock();
        try {
            return named;
        } finally {
            lock.unlock();
        }
    }

    /** The snapshot the visible {@code _txn} names, even if its rename could not be forced. */
    Snapshot visibleCheckpoint() {
        final Snapshot moved = replaced;
        return moved == null ? checkpointed() : moved;
    }

    /**
     * Makes {@code snapshot} the checkpointed one, once {@code _txn} names it durably: the folders only the previous
     * checkpointed snapshot or those in doubt since it named, which no snapshot holds, are deleted.
     */
    void recordCheckpoint(final Snapshot snapshot) {
        final List<Path> delete = new ArrayList<>();
        lock.lock();
        try {
            final List<Version> previous = new ArrayList<>(named.partitions());
            previous.addAll(named.detached());
            for (final Snapshot d : doubted) {
                previous.addAll(d.partitions());
                previous.addAll(d.detached());
            }
            named = snapshot;
            doubted.clear();
            for (final Version v : previous) {
                if (!holders.containsKey(v.folder) && !names(snapshot, v.folder) && !delete.contains(v.dir)) {
                    delete.add(v.dir);
                }
            }
        } finally {
            lock.unlock();
        }
        free(List.of(), delete);
    }

    /**
     * Keeps the folders of {@code snapshot} as those of the checkpointed one: its {@code _txn} was moved into place but
     * the folder force failed, so a power cut may bring it or any earlier one back.
     */
    void recordInDoubt(final Snapshot snapshot) {
        lock.lock();
        try {
            doubted.add(snapshot);
        } finally {
            lock.unlock();
        }
    }

    /** Pins the snapshot named by the rename before any further disk operations or checkpoint bookkeeping. */
    void recordCheckpointMove(final Snapshot snapshot) {
        replaced = snapshot;
    }

    /** Whether the checkpoint under way has forced all that its {@code _txn} will name. */
    void recordCheckpointForced(final boolean forced) {
        checkpointForced = forced;
    }

    /**
     * True if the last checkpoint forced all that its {@code _txn} was to name. An IOException it ended with then only
     * means that no new {@code _txn} was written: the one there still stands, and nothing is in doubt.
     */
    boolean checkpointForced() {
        return checkpointForced;
    }

    /** True if the last rename installed this transaction, which must then survive a failed commit's cleanup. */
    boolean checkpointMoved(final long txn) {
        final Snapshot snapshot = replaced;
        return snapshot != null && snapshot.txn() == txn;
    }

    /**
     * Waits, with the writer's lease held, until every commit answered is applied, so the dictionaries hold its
     * values. A wait that timed out is not repeated for as long again: the rows of one group would each wait in turn.
     */
    void awaitSymbols(final Store store) {
        final long startNanos = System.nanoTime();
        // an applier that has moved since is worth another wait
        if (appliedTxn() == symbolWaitFailedTxn && startNanos - symbolWaitFailedNanos < symbolWaitNanos
                && appliedTxn() < loggedTxn()) {
            throw Applier.notApplied(this, loggedTxn());
        }
        try {
            store.awaitApplied(this);
        } catch (final CdbException e) {
            symbolWaitFailedNanos = System.nanoTime();
            symbolWaitFailedTxn = appliedTxn();
            symbolWaitNanos = symbolWaitFailedNanos - startNanos;
            throw e;
        }
    }

    /** Drops the dictionaries past {@code columns}: those of columns rolled back, or all of a table that closes. */
    void trimSymbols(final int columns) {
        while (symbols.size() > columns) {
            final SymbolTable last = symbols.removeLast();
            if (last != null) {
                last.close();
            }
        }
    }

    /**
     * Replaces the dictionaries with {@code next}, one per column of a definition whose columns were dropped or
     * renamed, the caller holding {@link #applyLock}; returns those it replaced. A version already open keeps the
     * dictionaries it was opened with.
     */
    List<SymbolTable> replaceSymbols(final List<SymbolTable> next) {
        final List<SymbolTable> before = new ArrayList<>(symbols);
        symbols.clear();
        symbols.addAll(next);
        return before;
    }

    /** Publishes the first snapshot, read from the folder at open. */
    void init(final Snapshot snapshot) {
        lock.lock();
        try {
            hold(snapshot.partitions());
            hold(snapshot.detached());
            current = snapshot;
            named = snapshot;
            latest = snapshot;
            loggedTxn = snapshot.txn();
            appliedTxn = snapshot.txn();
        } finally {
            lock.unlock();
        }
    }

    /** The committed snapshot, without holding it; for the writer and for {@link Store#def}. */
    Snapshot current() {
        lock.lock();
        try {
            return current;
        } finally {
            lock.unlock();
        }
    }

    /** The committed snapshot, its attached versions held until {@link #release}. */
    Snapshot acquire() {
        return acquire(false);
    }

    /** Holds the requested versions. Release the snapshot with the same {@code includeDetached} value. */
    Snapshot acquire(final boolean includeDetached) {
        lock.lock();
        try {
            if (current == null) {
                throw new CdbException("refuse read of closed table [table=" + key + ']', -1);
            }
            hold(current.partitions());
            if (includeDetached) {
                hold(current.detached());
            }
            return current;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Releases the mappings of the committed snapshot's versions no read used for {@code idleNanos} before
     * {@code nowNanos}; the next read maps them again. The versions are held meanwhile, so none is unmapped under the
     * sweep. A closed table is skipped.
     */
    void releaseIdle(final long nowNanos, final long idleNanos) {
        final Snapshot held;
        lock.lock();
        try {
            if (current == null) {
                return;
            }
            held = current;
            hold(held.partitions());
            hold(held.detached());
        } finally {
            lock.unlock();
        }
        try {
            for (final Version v : held.partitions()) {
                v.releaseIfIdle(nowNanos, idleNanos);
            }
            for (final Version v : held.detached()) {
                v.releaseIfIdle(nowNanos, idleNanos);
            }
        } finally {
            release(held, true);
        }
    }

    /** Lets go of a snapshot taken by {@link #acquire}; frees the versions nobody holds any more. */
    void release(final Snapshot snapshot) {
        release(snapshot, false);
    }

    /** Releases the versions held by the caller, including detached versions only if the caller held them. */
    void release(final Snapshot snapshot, final boolean includeDetached) {
        final List<Version> unmap = new ArrayList<>();
        final List<Path> delete = new ArrayList<>();
        final boolean deleteFolder;
        lock.lock();
        try {
            for (final Version v : snapshot.partitions()) {
                letGo(v, unmap, delete);
            }
            if (includeDetached) {
                for (final Version v : snapshot.detached()) {
                    letGo(v, unmap, delete);
                }
            }
            deleteFolder = claimFolderDelete();
        } finally {
            lock.unlock();
        }
        free(unmap, delete);
        if (deleteFolder) {
            store.deleteDroppedTable(this);
        }
    }

    /**
     * Drops the table, the caller holding its lease and the table out of the store's catalog: closes it as
     * {@link #close} does, lease included, and its log; the folder is deleted now when no reader holds a version,
     * else when the last one lets go. A drop in doubt leaves its folder intact for the next open.
     */
    void drop(final boolean markerDurable) {
        close(true);
        wal.close();
        if (!markerDurable) {
            return;
        }
        final boolean deleteFolder;
        lock.lock();
        try {
            dropped = true;
            deleteFolder = claimFolderDelete();
        } finally {
            lock.unlock();
        }
        if (deleteFolder) {
            store.deleteDroppedTable(this);
        }
    }

    private record Poison(String error, Throwable cause) {
    }

    // called with lock held: true, once, when the table is dropped and no reader holds a version of it
    private boolean claimFolderDelete() {
        if (!dropped || folderDeleted || !holders.isEmpty()) {
            return false;
        }
        folderDeleted = true;
        return true;
    }

    /**
     * Makes {@code next} the committed snapshot and releases the previous snapshot's holds. A direct commit
     * publishes once the atomic replacement of {@code _txn} has succeeded, even if the directory force
     * or later checkpoint work fails.
     */
    void publish(final Snapshot next) {
        final List<Version> unmap = new ArrayList<>();
        final List<Path> delete = new ArrayList<>();
        final boolean closed;
        lock.lock();
        try {
            closed = current == null;
            final Snapshot previous = latest;
            latest = next;
            progressed();
            if (closed) {
                // the store closed under the writer: the new versions, which nothing holds, are unmapped and their
                // folders kept for the next open, which deletes those the checkpointed _txn does not name and replays
                // the log; those carried over from the snapshot close released are its already
                for (final Version v : next.orderedVersions()) {
                    if (!previous.partitions().contains(v) && !previous.detached().contains(v)) {
                        unmap.add(v);
                    }
                }
            } else {
                hold(next.partitions());
                // An unchanged detached list carries its existing holds forward into the new snapshot.
                final boolean membershipChanged = current.detached() != next.detached();
                if (membershipChanged) {
                    hold(next.detached());
                }
                for (final Version v : current.partitions()) {
                    letGo(v, unmap, delete);
                }
                if (membershipChanged) {
                    for (final Version v : current.detached()) {
                        letGo(v, unmap, delete);
                    }
                }
                current = next;
                dequeueThrough(next.txn());
                appliedTxn = next.txn();
                if (next.txn() > loggedTxn) {
                    // a direct commit or a replay, published without the queue
                    loggedTxn = next.txn();
                }
                applied.signalAll();
            }
        } finally {
            lock.unlock();
        }
        free(unmap, delete);
        if (closed) {
            throw new CdbException("refuse commit to closed table [table=" + key + ']', -1);
        }
    }

    /**
     * Takes the writer lease, waiting up to {@code waitMillis} for the holder to let it go. With a positive wait, a
     * caller that finds others waiting waits behind them even when the lease is free, and can time out then; a zero
     * wait takes a free lease at once.
     */
    void lease(final long waitMillis) {
        if (!leaseUnlessClosed(waitMillis, null)) {
            throw new CdbException("refuse writer of closed table [table=" + key + ']', -1);
        }
    }

    /**
     * Takes the writer lease as {@link #lease} does; false, without the lease, when the table is closed, or dropped,
     * once the holder lets it go. Throws a cancellation failure if the token is set before taking the lease.
     */
    boolean leaseUnlessClosed(final long waitMillis, final CdbCancel cancel) {
        lock.lock();
        try {
            final long waitNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, waitMillis));
            if (writerOpen || (leaseWaiters > 0 && waitNanos > 0L)) {
                final long startNanos = System.nanoTime();
                leaseWaiters++;
                try {
                    do {
                        checkCancellation(cancel);
                        final long remainingNanos = waitNanos - (System.nanoTime() - startNanos);
                        if (remainingNanos <= 0L) {
                            throw new CdbException("cannot open writer held by another [table=" + key
                                    + ", waitMillis=" + waitMillis + ']', -1);
                        }
                        writerFree.awaitNanos(cancel == null ? remainingNanos
                                : Math.min(remainingNanos, CANCEL_POLL_NANOS));
                    } while (writerOpen);
                } finally {
                    leaseWaiters--;
                    if (!writerOpen && leaseWaiters > 0) {
                        // a waiter that leaves without the lease, refused or interrupted, passes the wake-up on
                        writerFree.signalAll();
                    }
                }
            }
            checkCancellation(cancel);
            if (current == null) {
                return false;
            }
            writerOpen = true;
            return true;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            checkCancellation(cancel);
            throw new CdbException("cannot open writer, interrupted [table=" + key + ']', e);
        } finally {
            lock.unlock();
        }
    }

    private static void checkCancellation(final CdbCancel cancel) {
        if (cancel != null && cancel.cancelled()) {
            throw CdbException.queryCancelled();
        }
    }

    /** Lets go of the writer lease and wakes its waiters. */
    void unlease() {
        lock.lock();
        try {
            writerOpen = false;
            writerFree.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits up to {@code waitMillis} for the writer to close and takes its lease for the closing store, so no writer
     * opens before {@link #close}; true when it could, false when a writer was left open.
     */
    boolean leaseForClose(final long waitMillis) {
        lock.lock();
        try {
            final boolean drained = awaitWriterClosed(waitMillis);
            if (drained) {
                writerOpen = true;
            }
            return drained;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Lets go of the committed snapshot, and of the lease {@link #leaseForClose} took: the versions no reader holds
     * are freed now, the others when their reader closes; a writer waiting for the lease is refused.
     */
    void close(final boolean leased) {
        // the apply lock first (the lock order): an apply in progress, the applier's or a direct commit's, still
        // copies queued blocks, so they are freed only once it ends
        applyLock.lock();
        closeHeld(leased);
    }

    /**
     * As {@link #close(boolean)}, waiting up to {@code waitMillis} for an apply in progress to let the apply lock go;
     * false, the table left open, when it did not.
     */
    boolean close(final boolean leased, final long waitMillis) {
        if (!tryApplyLock(waitMillis)) {
            return false;
        }
        closeHeld(leased);
        return true;
    }

    /** True once {@link #close} let go of the committed snapshot. */
    boolean closed() {
        lock.lock();
        try {
            return current == null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Takes {@link #applyLock}, waiting up to {@code waitMillis}; false when an apply held it past the wait. An
     * interrupt does not end the wait, and is kept for the caller: a close the interrupt cut short would leave the
     * table open, answering the commits of a writer it was closing under.
     */
    boolean tryApplyLock(final long waitMillis) {
        return tryLock(applyLock, waitMillis);
    }

    /**
     * Waits as {@link #tryApplyLock} does for the folder the checkpointer forces ahead; false when the wait ran out. No
     * other follows it once the store closes.
     */
    boolean awaitForceAhead(final long waitMillis) {
        if (!tryLock(forceLock, waitMillis)) {
            return false;
        }
        forceLock.unlock();
        return true;
    }

    private static boolean tryLock(final ReentrantLock lock, final long waitMillis) {
        boolean interrupted = Thread.interrupted();
        try {
            final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
            while (true) {
                try {
                    return lock.tryLock(Math.max(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (final InterruptedException _) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // called holding applyLock, which it lets go before it releases the last snapshot
    private void closeHeld(final boolean leased) {
        final Snapshot last;
        final List<Queued> unapplied;
        try {
            lock.lock();
            try {
                last = current;
                current = null;
                applied.signalAll();
                if (leased) {
                    writerOpen = false;
                    writerFree.signalAll();
                }
                // commits the applier never published (it stopped first, or the table was suspended): logged, so the
                // next open replays them; their blocks are freed here, they have no other owner
                unapplied = new ArrayList<>(queue);
                queue.clear();
                queuedDiskBytes = 0L;
            } finally {
                lock.unlock();
            }
            for (final Queued q : unapplied) {
                q.rows().close();
            }
            for (final SymbolTable dictionary : symbols) {
                if (dictionary != null) {
                    dictionary.close();
                }
            }
        } finally {
            applyLock.unlock();
        }
        if (last != null) {
            release(last, true);
        }
    }

    private void signalApplied() {
        lock.lock();
        try {
            applied.signalAll();
        } finally {
            lock.unlock();
        }
    }

    // called with lock held
    private boolean awaitWriterClosed(final long waitMillis) {
        long remainingNanos = TimeUnit.MILLISECONDS.toNanos(waitMillis);
        try {
            while (writerOpen && remainingNanos > 0L) {
                remainingNanos = writerFree.awaitNanos(remainingNanos);
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        return !writerOpen;
    }

    // called with lock held
    private void hold(final Version v) {
        if (v.addHolder()) {
            holders.merge(v.folder, 1, Integer::sum);
        }
    }

    // called with lock held: the version goes to unmap when no snapshot holds it, its folder to delete when no held
    // version maps it and the checkpointed _txn does not name it
    private void letGo(final Version v, final List<Version> unmap, final List<Path> delete) {
        if (!v.dropHolder()) {
            return;
        }
        unmap.add(v);
        if (holders.merge(v.folder, -1, Integer::sum) == 0) {
            holders.remove(v.folder);
            if (!checkpointedNames(v.folder)) {
                delete.add(v.dir);
            }
        }
    }

    private void addSymbols(final ColumnDef column, final long committedBytes) {
        symbols.add(column.type() == CdbType.SYMBOL
                ? SymbolTable.open(dir.resolve(column.name() + ".sym"), committedBytes, store.symbolBudget)
                : null);
    }

    // called with lock held: true when a _txn a power cut may bring back names folder
    private boolean checkpointedNames(final String folder) {
        if (names(named, folder)) {
            return true;
        }
        final Snapshot moved = replaced;
        if (moved != null && moved != named && names(moved, folder)) {
            return true;
        }
        for (final Snapshot d : doubted) {
            if (names(d, folder)) {
                return true;
            }
        }
        return false;
    }

    /** True when {@code snapshot} has a version in {@code folder}. */
    static boolean names(final Snapshot snapshot, final String folder) {
        return names(snapshot.partitions(), folder) || names(snapshot.detached(), folder);
    }

    private static boolean names(final List<Version> versions, final String folder) {
        for (final Version v : versions) {
            if (v.folder.equals(folder)) {
                return true;
            }
        }
        return false;
    }

    private void hold(final List<Version> versions) {
        for (final Version version : versions) {
            hold(version);
        }
    }

    // every version is unmapped before a folder is deleted: a folder to delete is mapped by none of them
    private void free(final List<Version> versions, final List<Path> folders) {
        for (final Version v : versions) {
            try {
                v.unmap();
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot unmap partition version [dir=" + v.dir + ']', e);
            }
        }
        for (final Path folder : folders) {
            store.deleteRetiredPartition(this, folder);
        }
    }
}
