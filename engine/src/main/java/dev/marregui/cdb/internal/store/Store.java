package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.Serial;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IntSummaryStatistics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.request.IngestKind;
import dev.marregui.cdb.internal.store.files.ExternalFiles;
import dev.marregui.cdb.internal.store.files.Published;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.Mappings;
import dev.marregui.cdb.internal.store.partition.ParquetFormat;
import dev.marregui.cdb.internal.store.partition.ParquetFormats;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.partition.SymbolBudget;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.store.wal.Wal;
import dev.marregui.cdb.internal.store.wal.WalStatus;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The tables under one root folder: {@code <root>/<table>/} holds {@code _meta} (the {@link TableDef}), {@code _txn}
 * (the last checkpoint: each partition's folder name and row count, replaced atomically by rename), {@code _wal} (the
 * {@link Wal} of the commits since) and one folder per partition version, {@code <partition>.<txn>/}, with one file
 * per column. Opening a table replays its log; closing the store checkpoints every table. Thread-safe.
 */
public final class Store implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(Store.class.getName());
    // how long close waits for each table's open writer, and for an apply holding its apply lock; past it the close
    // fails and keeps the root's lock
    private static final long CLOSE_WAIT_MILLIS = 10_000L;
    // how long a checkpoint waits for the table's writer; as CLOSE_WAIT_MILLIS
    private static final long CHECKPOINT_WAIT_MILLIS = 10_000L;
    // DROP waits for the same in-flight apply work as close, independently of the caller's writer deadline.
    private static final long DROP_APPLY_WAIT_MILLIS = CLOSE_WAIT_MILLIS;
    // the root's lock file; a store holds it from open to close, so two never write one root
    private static final String LOCK = "_lock";
    // the process's limit on memory mappings, on Linux; absent elsewhere, where Mappings has a limit of its own
    private static final Path MAX_MAP_COUNT = Path.of("/proc/sys/vm/max_map_count");
    // a partition version no read used this long has its mappings released, the next read maps it again: 60 s, set
    // with the lazy mapping and not measured, long enough that a dashboard refreshing each minute keeps its maps
    private static final long MAP_IDLE_NANOS = TimeUnit.SECONDS.toNanos(60L);
    // how often the applier looks for idle versions: 10 s, set with MAP_IDLE_NANOS, so a version is released at most
    // 70 s after its last read
    static final long MAP_SWEEP_NANOS = TimeUnit.SECONDS.toNanos(10L);

    /** Run by a commit right before it replaces {@code _txn}: a crash test stops the process there. */
    @TestOnly
    Runnable beforeTxnReplace = () -> {
    };

    /** False makes every commit rewrite the partitions it touches, never append in place: the tests' reference. */
    @TestOnly
    boolean appendInPlace = true;

    /** The sizes a partition that takes late rows is cut by; lowered by tests, so few rows make many parts. */
    // written by a test before it commits, read under each table's apply lock
    @TestOnly
    volatile LateTail.Limits partLimits = LateTail.Limits.DEFAULT;

    /** Run by a logged commit right before it appends its record to the table's log. */
    @TestOnly
    Runnable beforeWalAppend = () -> {
    };

    /** Run by a logged commit once its record is written (forced unless the force is timed) and its rows queued. */
    @TestOnly
    Runnable afterWalForce = () -> {
    };
    // run by the checkpointer between a table's return and the applier's next look at it
    // written by a test before it commits, read by the checkpointer
    @TestOnly
    volatile Runnable beforeCheckpointEnded = () -> {
    };
    // run by a logged commit between its record and its queueing; a throw is a failure there
    @TestOnly
    Runnable beforeEnqueue = () -> {
    };

    /**
     * The table is checkpointed once this many commits were applied since the last checkpoint: a recovery
     * replays about 256 commits plus those queued. Not measured; set for the plan of the log.
     */
    @TestOnly
    int checkpointRecords = 256;

    /**
     * A checkpoint that has more forces than this to make has the checkpointer make them ahead of it, without the
     * table's apply lock, so reads of new commits do not wait for them. 64 take about 0.3 s on a Mac's disk at rest,
     * at 4 to 5 ms each, and 2 s on a busy one: well under {@link #readWaitNanos}.
     */
    // written by a test before it commits, read by the checkpointer
    @TestOnly
    volatile int aheadForces = 64;

    /** The table is checkpointed once its log holds this many bytes: 16 MiB, as {@link #checkpointRecords}. */
    @TestOnly
    long checkpointBytes = 16L << 20;

    /**
     * A commit of at least this many rows is written as a checkpoint, not logged: as {@code CommitQueue}'s largest
     * group, so a bulk statement is not written twice nor held twice in memory. 0 checkpoints every commit, as before
     * the log.
     */
    @TestOnly
    int directRows = 100_000;

    /**
     * The heap estimate of the commits queued in every table past which a commit waits for the applier: 64 MiB, about
     * a quarter of the 256 MiB heap cdb's server runs in. Not measured; set for the plan of the applier.
     */
    @TestOnly
    long queuedBudgetBytes = 64L << 20;

    /**
     * True makes a logged commit apply its own record, and checkpoint when the log holds enough, on its thread before
     * it returns, as before the applier: the reference of the tests that check files right after a commit.
     */
    // written by a test before it commits, read by the committing threads
    @TestOnly
    public volatile boolean applyOnCommit;

    /**
     * A table whose log holds anything is checkpointed this long after its last checkpoint: 30 s, so a quiet
     * table's recovery replays little. Not measured; set for the plan of the applier.
     */
    @TestOnly
    long checkpointIdleNanos = TimeUnit.SECONDS.toNanos(30L);

    /**
     * The longest a read waits for the applier to publish the commits answered before it without a sign that the
     * table's apply or checkpoint, or the apply of a table before it, goes on ({@link Applier#progressBefore}), and
     * the longest in all a commit over the queued budget waits for it to catch up, or behind a log its table's
     * checkpoint has yet to drain: 10 s, as the store's wait for an open writer.
     */
    // written by a test before it reads, read by readers and by commits
    @TestOnly
    volatile long readWaitNanos = TimeUnit.SECONDS.toNanos(10L);

    /**
     * True prevents the applier thread from starting another turn, and the checkpointer from starting another
     * checkpoint. A turn in progress can still drain its queue, so set this before creating the table when a test needs
     * commits to stay queued.
     */
    // written by a test, read by the applier and checkpointer threads
    @TestOnly
    volatile boolean applierPaused;

    /**
     * The most UTF-8 text one VARCHAR column of one partition takes, as a commit checks before it is answered: the
     * apply refuses a partition past 2 GB, an {@code int} offset. Lowered by tests only.
     */
    // written by a test before it commits, read by the committing threads
    @TestOnly
    volatile long textLimitBytes = Integer.MAX_VALUE;

    /**
     * How long close waits for the tables' open writers, and for the applies holding their apply locks, in all:
     * {@code CLOSE_WAIT_MILLIS}, lowered by tests only.
     */
    @TestOnly
    long closeWaitMillis = CLOSE_WAIT_MILLIS;

    /**
     * The most a read may lag the answered commits, in milliseconds, for the reads of the scope it is bound in: 0, a
     * read sees every commit answered before it began; above 0, a read waits for the applier only when a commit older
     * than that is not yet applied. Unbound, the store's {@link #readMaxLagMillis(long)} holds.
     */
    public static final ScopedValue<Long> READ_MAX_LAG_MILLIS = ScopedValue.newInstance();

    /**
     * The statement's cancellation token, checked while the files it reads are found and during snapshot and writer
     * acquisition.
     */
    public static final ScopedValue<CdbCancel> READ_CANCEL = ScopedValue.newInstance();

    /**
     * The definitions a statement was planned under, bound for the statement's run: a snapshot or a writer of a table
     * it planned whose columns no longer begin with the planned ones (a column dropped or renamed, the table made anew
     * with other columns) is refused with {@link DefinitionChanged}, so a plan never reads or writes columns by the
     * indexes of a definition it was not planned under; the statement is planned again. A column added at the end, as
     * the line protocol adds one, keeps the planned indexes and is not refused.
     */
    public static final ScopedValue<PlannedDefs> PLANNED_UNDER = ScopedValue.newInstance();

    /**
     * The materialised view whose table the scope may write: a refresh binds it, and every other write to a view's
     * table is to be refused.
     */
    public static final ScopedValue<String> VIEW_WRITE = ScopedValue.newInstance();

    /**
     * The most tables a store holds, created by SQL or by the line protocol: 1,000. Not measured; set with the server's
     * limits so a client cannot fill the root with tables, each a log channel and its own folders.
     */
    public static final int MAX_TABLES = 1_000;

    /** What the tables' symbol dictionaries hold of the heap; its bound lowered by tests only. */
    public final SymbolBudget symbolBudget = new SymbolBudget();
    private final Path root;
    private final CdbOptions options;
    // the logs whose recovery cut bytes that may have been records; written by the opening thread before the store is
    // handed to others
    private long cutLogs;
    private final Map<String, TableState> tables = new ConcurrentHashMap<>();
    private final Views views = new Views(tables);
    // Populated only during open, before the store and the budget walker are published.
    private final Map<String, DegradedTable> degraded = new HashMap<>();
    // written by the launcher before it serves, read by every reader
    private volatile long readMaxLagMillis;
    private final Object createLock = new Object();
    // DROP reserves a failed marker under createLock before removing its table. Retries read without taking the lock.
    private final Map<String, IOException> inDoubtDrops = new ConcurrentHashMap<>();
    // the folders of dropped tables not yet deleted: added under createLock at the drop, removed once the delete ends
    // (a failed one leaves the drop marker, which freeFolder also skips); read by freeFolder under createLock
    private final Set<Path> dying = ConcurrentHashMap.newKeySet();
    // the folder a refused create could not remove, by table, guarded by createLock. It may hold _meta: beside the
    // folder of a later create of that table, the next open would refuse the whole root for its duplicate name. No
    // other table gets a folder of that name meanwhile (freeFolder): the later create deletes it with what it holds
    private final Map<String, Path> unremoved = new HashMap<>();
    // serialises close: a close that kept the lock is finished by a later one
    private final Object closeLock = new Object();
    // set once by logOpened, before the store is handed to the threads that create tables
    private volatile boolean logsNewFormats;
    // Admission and completion of retired folder deletions, with filesystem work outside the monitor.
    private final Object deletionLock = new Object();
    private final Map<TableState, FolderDeletions> folderDeletions = new HashMap<>();
    // the tables a close left unclosed, guarded by closeLock: a writer open past the wait, or an apply holding the
    // table's apply lock past it; the root's lock is kept while any is
    private final List<Unclosed> unclosedAtClose = new ArrayList<>();
    // guarded by closeLock: a close got past the log forcer's end and ran its pass over the tables
    private boolean tablesClosed;
    // written by the closing thread, read by every caller and the applier's sweep: once set, no table opens a reader
    // or writer, and a sweep in progress stops
    private volatile boolean closed;
    // the mappings of every table's versions, bounded below the system's limit
    private final Mappings mappings;
    // the channel holding the root's exclusive lock: one store per root, across processes; null until open has it
    private FileChannel lock;
    // started once every table is loaded; null before
    private Applier applier;
    // started after the applier when options are timed; null before, and for a store that forces each commit
    private LogForcer forcer;
    // started after the applier; null before
    private Compressor compressor;
    // the disk the root takes and the check of statements that grow it; set by open before any table loads
    private StorageBudget budget;
    // the folder SQL reads files from; set by open before the store is published, null when it has none
    private ExternalFiles externalFiles;

    private Store(final Path root, final CdbOptions options, final Path mapLimitFile) {
        this.root = root;
        this.options = options;
        this.mappings = new Mappings(mapLimitFile, root.toString());
    }

    /** Opens the store at {@code root}, creating the folder when it is missing, forcing each commit. */
    public static Store open(final Path root) {
        return open(root, CdbOptions.DEFAULT);
    }

    /**
     * Opens the store at {@code root} as {@link #open(Path)} does, its commits made durable as {@code options} says:
     * timed, a {@link LogForcer} thread forces each table's log within the interval, started after the applier.
     */
    public static Store open(final Path root, final CdbOptions options) {
        return open(root, options, MAX_MAP_COUNT);
    }

    /** {@link #open(Path, CdbOptions)} reading the system's limit on mappings from {@code mapLimitFile}. */
    static Store open(final Path root, final CdbOptions options, final Path mapLimitFile) {
        final Store store = new Store(root, options, mapLimitFile);
        try {
            Files.createDirectories(root);
            makePrivate(root);
            store.lock = StoreFiles.lockExclusively(root.resolve(LOCK));
            if (store.lock == null) {
                throw new CdbException("refuse to open store another store holds [root=" + root + ']', -1);
            }
            if (options.filesDir() != null) {
                store.externalFiles = ExternalFiles.of(options.filesDir(), root);
            }
            store.budget = new StorageBudget(root, options.storageLimitBytes(), store.tables.values(),
                    store.degraded.values(),
                    root.getFileName() == null ? "store" : root.getFileName().toString());
            store.openTables();
            final String name = root.getFileName() == null ? "store" : root.getFileName().toString();
            store.applier = new Applier(store, name);
            store.applier.start();
            store.budget.start();
            store.compressor = new Compressor(store, name);
            store.compressor.start();
            if (options.isTimed()) {
                store.forcer = new LogForcer(name, options.logForceMillis());
                store.forcer.start();
            }
            return store;
        } catch (final IOException | RuntimeException | Error e) {
            try {
                store.close();
            } catch (final RuntimeException cleanup) {
                if (cleanup != e) {
                    e.addSuppressed(cleanup);
                }
            } catch (final Error fatal) {
                if (fatal != e) {
                    fatal.addSuppressed(e);
                }
                throw fatal;
            }
            if (e instanceof CdbException failure) {
                throw failure;
            }
            if (e instanceof Error failure) {
                throw failure;
            }
            throw new CdbException("cannot open store [root=" + root + ']', e);
        }
    }

    // before anything in the root is read or written: the files below it then need no permissions of their own. A root
    // of another user, or on a file system without permissions, cannot be changed and opens as it is, which the log
    // tells
    private static void makePrivate(final Path root) {
        try {
            StoreFiles.makePrivate(root);
        } catch (final IOException e) {
            StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot make data root private, other users of "
                    + "this machine may read it [root=" + StoreDiagnostics.printable(root.toString()) + ", cause="
                    + StoreDiagnostics.cause(e) + ']');
        }
    }

    /** The folder SQL reads files from; null when the store was opened without one. */
    public ExternalFiles externalFiles() {
        return externalFiles;
    }

    /** The folder this store keeps its tables in, as {@link #open(Path)} was given it. */
    public Path root() {
        return root;
    }

    /**
     * Forces {@code folder}'s entries to the device, so a rename into it survives a power cut once this returns: how a
     * backup or a restore makes its copy's rename into place durable.
     */
    public static void forceFolder(final Path folder) throws IOException {
        StoreFiles.forceFolder(folder);
    }

    /** A table lookup to plan a statement through, recording each definition it answers for {@link #PLANNED_UNDER}. */
    public PlannedDefs plannedDefs() {
        return new PlannedDefs(this, new ConcurrentHashMap<>());
    }

    // true when a statement planned table under a definition whose columns current's do not begin with
    private boolean planStale(final String table, final TableDef current) {
        if (!PLANNED_UNDER.isBound()) {
            return false;
        }
        final PlannedDefs planned = PLANNED_UNDER.get();
        if (planned.store() != this) {
            return false;
        }
        final TableDef def = planned.defs().get(TableState.key(table));
        if (def == null) {
            return false;
        }
        final List<ColumnDef> columns = def.columns();
        return current.columns().size() < columns.size()
                || !current.columns().subList(0, columns.size()).equals(columns)
                || current.timestampIndex() != def.timestampIndex();
    }

    /**
     * Logs what an open found: this build's version, the tables, those of them recovery could not open, and the
     * lowest and highest format their definitions need, which says the releases that can open the root. From then on
     * {@link #create} logs a table of a higher format; a copy's store, which is no data root yet, never calls this.
     */
    public void logOpened() {
        logsNewFormats = true;
        final IntSummaryStatistics formats = formats().summaryStatistics();
        StoreDiagnostics.log(LOG, System.Logger.Level.INFO, "opened data root [root="
                + StoreDiagnostics.printable(root.toString())
                + ", version=" + Objects.requireNonNullElse(Store.class.getPackage().getImplementationVersion(), "dev")
                + ", tables=" + formats.getCount() + ", unavailable=" + degraded.size() + ", formats="
                + (formats.getCount() == 0L ? "none" : formats.getMin() + ".." + formats.getMax()) + ']');
    }

    /** The tables' names, sorted. */
    public List<String> tables() {
        checkOpen();
        final List<String> names = new ArrayList<>(tables.size() + degraded.size());
        for (final TableState state : tables.values()) {
            final TableState.Snapshot snapshot = state.current();
            if (snapshot == null) {
                // a close running past the check above, or a table dropped since the walk began
                checkOpen();
                continue;
            }
            names.add(snapshot.def().name());
        }
        for (final DegradedTable table : degraded.values()) {
            names.add(table.def().name());
        }
        names.sort(null);
        return names;
    }

    /**
     * The table's committed definition; null when there is no such table (names match without regard to case).
     * A table whose startup replay failed reports that failure.
     */
    public TableDef def(final String table) {
        checkOpen();
        final TableState state = availableTable(TableState.key(table));
        if (state == null) {
            return null;
        }
        final TableState.Snapshot snapshot = state.current();
        return snapshot == null ? null : snapshot.def();
    }

    /** The checkpoint definition of a degraded table for catalog listings, or null for any other name. */
    public TableDef degradedDefinition(final String table) {
        checkOpen();
        final DegradedTable failed = degraded.get(TableState.key(table));
        return failed == null ? null : failed.def();
    }

    /** Table definition for WAL diagnostics, including a degraded table's checkpoint definition. */
    public TableDef walDefinition(final String table) {
        final TableDef failed = degradedDefinition(table);
        return failed == null ? def(table) : failed;
    }

    /**
     * Creates {@code def}; false when a table of that name exists, which is an error unless {@code ifNotExists}. A
     * view is made while no direct commit to a table it reads is under way: made and filled between that commit's marks
     * and the write that makes it hold, it would lack the commit's rows with no durable mark of them. It waits for one
     * up to ten seconds, as a drop does, and is refused after them. It holds back no other table meanwhile: it waits
     * for one at a time, holding none.
     */
    public boolean create(final TableDef def, final boolean ifNotExists) {
        checkOpen();
        check(def);
        if (def.view() == null) {
            return createTable(def, ifNotExists);
        }
        if (availableTable(TableState.key(def.name())) != null) {
            // answered or refused at once: there is nothing to wait for
            return createTable(def, ifNotExists);
        }
        // once each
        final Map<String, TableState> inputs = new TreeMap<>();
        for (final ViewInput input : def.view().inputs()) {
            final TableState state = availableTable(TableState.key(input.table()));
            // a missing one is refused below, under the lock of the catalog
            if (state != null) {
                inputs.put(state.key, state);
            }
        }
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DROP_APPLY_WAIT_MILLIS);
        TableState awaited = null;
        while (true) {
            final List<TableState> held = new ArrayList<>();
            TableState busy = null;
            try {
                if (awaited != null) {
                    // with nothing held; the others are only tried after it, so two creates cannot wait for each other
                    if (awaited.tryApplyLock(TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()))) {
                        held.add(awaited);
                    } else {
                        busy = awaited;
                    }
                }
                for (final TableState state : inputs.values()) {
                    if (busy == null && state != awaited) {
                        if (state.tryApplyLock(0L)) {
                            held.add(state);
                        } else {
                            busy = state;
                        }
                    }
                }
                if (busy == null) {
                    return createTable(def, ifNotExists);
                }
            } finally {
                held.forEach(state -> state.applyLock.unlock());
            }
            if (deadlineNanos - System.nanoTime() <= 0L) {
                throw new CdbException("cannot create materialized view while apply is running [view="
                        + StoreDiagnostics.printable(def.name()) + ", table=" + StoreDiagnostics.printable(busy.key)
                        + ", waitMillis=" + DROP_APPLY_WAIT_MILLIS + ']', -1);
            }
            awaited = busy;
        }
    }

    private boolean createTable(final TableDef def, final boolean ifNotExists) {
        synchronized (createLock) {
            checkOpen();
            final String key = TableState.key(def.name());
            final IOException failedDrop = inDoubtDrops.get(key);
            if (failedDrop != null) {
                throw new CdbException("cannot create table, drop in doubt until reopen [table="
                        + StoreDiagnostics.printable(def.name()) + ", cause="
                        + StoreDiagnostics.printable(failedDrop.toString()) + ']', failedDrop);
            }
            if (availableTable(key) != null) {
                if (ifNotExists) {
                    return false;
                }
                throw new CdbException("refuse to create existing table [table=" + def.name() + ']', -1);
            }
            if (tables.size() + degraded.size() + inDoubtDrops.size() >= MAX_TABLES) {
                throw new CdbException("cannot create table: too many tables [table=" + def.name() + ", limit="
                        + MAX_TABLES + ']', -1);
            }
            if (def.view() != null) {
                for (final ViewInput input : def.view().inputs()) {
                    // under the lock a drop of the table takes to check for its views
                    if (availableTable(TableState.key(input.table())) == null) {
                        throw new CdbException("refuse materialized view of missing table [view=" + def.name()
                                + ", table=" + input.table() + ']', -1);
                    }
                }
            }
            removeUnremoved(key, def.name());
            final int highest = formats().max().orElse(TableFiles.FORMAT);
            final Path dir = freeFolder(def.name());
            Wal wal = null;
            try {
                StoreFiles.createFolder(dir);
                // a folder force that fails after a rename leaves the create in doubt: a power cut may keep _meta
                // without _txn, or lose both, so the create is refused rather than answered
                StoreFiles.replaceText(dir.resolve(TableFiles.TXN), TableFiles.encodeTxn(0L, List.of())).orThrow();
                // _meta last: open takes a folder with _meta for a table
                StoreFiles.replaceText(dir.resolve(TableFiles.META), TableFiles.encodeMeta(def)).orThrow();
                wal = Wal.open(dir);
                // the table folder's entry: without it a power cut loses the table
                StoreFiles.forceFolder(root);
                final TableState state = new TableState(this, dir, def, new long[0], wal);
                state.init(new TableState.Snapshot(0L, def, List.of()));
                if (def.view() != null) {
                    views.register(def, dir);
                }
                views.madeAgain(state);
                tables.put(state.key, state);
            } catch (final IOException | RuntimeException | Error e) {
                if (wal != null) {
                    wal.close();
                }
                final CdbException refused = new CdbException("cannot create table [table=" + def.name() + ", dir="
                        + dir + ']', e);
                removeFolder(key, dir, refused);
                if (e instanceof final Error error) {
                    error.addSuppressed(refused);
                    throw error;
                }
                throw refused;
            }
            LOG.log(System.Logger.Level.DEBUG, "created table [table=" + def.name() + ", dir=" + dir + ']');
            final int format = TableFiles.format(def);
            if (logsNewFormats && format > highest) {
                StoreDiagnostics.log(LOG, System.Logger.Level.INFO, "created table in a format new to "
                        + "the data root, cdb releases without it refuse the data root [table="
                        + def.name() + ", format=" + format + ']');
            }
            return true;
        }
    }

    /**
     * Drops the table, waiting up to {@code waitMillis} for its writer as {@link #writer} does. An apply already
     * in progress has a separate deadline of ten seconds. Returns false when there is no such table.
     * On success, {@link #def} and {@link #reader} no longer find the table and {@link #create} makes
     * a new one, while a reader that already held a snapshot reads it until it closes. The table's commits are gone,
     * the queued ones included; its folder is deleted when the last such reader closes, or at the next open. The drop
     * holds once its marker is forced. If that force fails, the files stay for reopen and subsequent drops refuse
     * the name with the original force failure. A materialised view, and a table one reads, are refused.
     */
    public boolean dropTable(final String table, final long waitMillis) {
        return drop(table, waitMillis, false);
    }

    private boolean drop(final String table, final long waitMillis, final boolean view) {
        checkOpen();
        final String key = TableState.key(table);
        final TableState state = availableTable(key);
        if (state != null) {
            // before the wait for the writer: a refusal needs none
            if (view && state.current().def().view() == null) {
                return false;
            }
            checkDroppable(state, view);
        }
        if (state == null || !state.leaseUnlessClosed(waitMillis, statementCancel())) {
            final IOException failedDrop = inDoubtDrops.get(key);
            if (failedDrop != null) {
                throw new CdbException("cannot drop table, drop in doubt until reopen [table="
                        + StoreDiagnostics.printable(table) + ", cause="
                        + StoreDiagnostics.printable(failedDrop.toString()) + ']', failedDrop);
            }
            return false;
        }
        if (!state.tryApplyLock(DROP_APPLY_WAIT_MILLIS)) {
            state.unlease();
            throw new CdbException("cannot drop table while apply is running [table="
                    + StoreDiagnostics.printable(table) + ", waitMillis=" + DROP_APPLY_WAIT_MILLIS + ']', -1);
        }
        final Published marked;
        ViewState forgotten = null;
        boolean removed = false;
        try {
            // A stalled apply must not hold up the catalog lock that close needs to begin shutdown.
            synchronized (createLock) {
                checkOpen();
                // again under the lock a view is created with
                checkDroppable(state, view);
                marked = StoreFiles.replaceText(state.dir.resolve(TableFiles.DROPPED), "");
                switch (marked) {
                    case Published.Durable() -> dying.add(state.dir);
                    case Published.NotForced(final IOException cause) -> inDoubtDrops.put(state.key, cause);
                }
                tables.remove(state.key);
                forgotten = views.forget(state.key);
                applier.forget(state);
                if (forcer != null) {
                    forcer.forget(state);
                }
                removed = true;
            }
        } catch (final IOException e) {
            throw new CdbException("cannot drop table [table=" + StoreDiagnostics.printable(table) + ", dir="
                    + StoreDiagnostics.printable(state.dir.toString()) + ']', e);
        } finally {
            state.applyLock.unlock();
            if (!removed) {
                state.unlease();
            }
        }
        if (forgotten != null) {
            // not under the catalog lock: the file's write can be stalled
            Views.close(forgotten);
        }
        if (marked instanceof Published.NotForced(final IOException cause)) {
            final CdbException failure = new CdbException("drop in doubt, cannot force marker [table="
                    + StoreDiagnostics.printable(table) + ", dir=" + StoreDiagnostics.printable(state.dir.toString())
                    + ", cause=" + StoreDiagnostics.printable(cause.toString()) + ']', cause);
            try {
                state.drop(false);
            } catch (final RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, failure.getMessage(), failure);
            throw failure;
        }
        state.drop(true);
        LOG.log(System.Logger.Level.INFO, "dropped table [table=" + StoreDiagnostics.printable(table)
                + ", dir=" + StoreDiagnostics.printable(state.dir.toString()) + ']');
        return true;
    }

    /**
     * Drops materialised view {@code view} and its table as {@link #dropTable} drops a table; false when there is no
     * such view.
     */
    public boolean dropView(final String view, final long waitMillis) {
        return drop(view, waitMillis, true);
    }

    private void checkDroppable(final TableState state, final boolean view) {
        final String name = state.current().def().name();
        if (!view && state.current().def().view() != null) {
            throw new CdbException("refuse to drop materialized view as a table, use DROP MATERIALIZED VIEW [view="
                    + StoreDiagnostics.printable(name) + ']', -1);
        }
        final List<String> readers = views.readers(name);
        if (!readers.isEmpty()) {
            throw new CdbException("refuse to drop table that materialized views read [table="
                    + StoreDiagnostics.printable(name) + ", views="
                    + StoreDiagnostics.printable(String.join(",", readers)) + ']', -1);
        }
    }

    /** The materialised views among the tables, and what each has yet to store. */
    public Views views() {
        return views;
    }

    /**
     * What {@code view} has yet to store, for a read of it under the lag in force ({@link #READ_MAX_LAG_MILLIS}). A
     * range of an input whose rows are gone stays gone for a read whose snapshot can lack the commit that writes there
     * again: read as brought back, the range would answer neither its stored rows nor that commit's.
     */
    public Views.Dirty viewState(final String view) {
        final long lagMillis = readLagMillis();
        final TableDef def = def(view);
        // a view dropped since the read was planned, and a table made under its name, are refused there
        if (lagMillis == 0L || def == null || def.view() == null) {
            return views.dirty(view);
        }
        // what the lag does not allow is applied first, as the readers opened next wait for it
        for (final ViewInput input : def.view().inputs()) {
            final TableState state = availableTable(TableState.key(input.table()));
            if (state != null) {
                awaitFresh(state, lagMillis);
            }
        }
        return views.dirtyApplied(view);
    }

    /** The committed attached partitions in time order. The newest attached partition is active. */
    @TestOnly
    public List<PartitionInfo> partitions(final String table) {
        checkOpen();
        return partitionListing(state(table), false).partitions();
    }

    /** The table definition and its attached and detached partitions, in time order, from one reader snapshot. */
    public PartitionListing partitionListing(final String table) {
        checkOpen();
        final TableState state = availableTable(TableState.key(table));
        if (state == null) {
            throw new CdbException("table does not exist [table=" + table + "]", -1);
        }
        return partitionListing(state, true);
    }

    private PartitionListing partitionListing(final TableState state, final boolean includeDetached) {
        awaitFresh(state, readLagMillis());
        final TableState.Snapshot snapshot = state.acquire(includeDetached);
        try {
            final TableDef def = snapshot.def();
            final PartitionBy partitionBy = def.partitionBy();
            final List<Version> attached = snapshot.partitions();
            final List<Version> versions = includeDetached ? snapshot.orderedVersions() : attached;
            final Set<Version> detached = includeDetached ? Set.copyOf(snapshot.detached()) : Set.of();
            final Version active = attached.isEmpty() ? null : attached.getLast();
            final List<PartitionInfo> out = new ArrayList<>(versions.size());
            int end;
            for (int i = 0; i < versions.size(); i = end) {
                end = PartitionReader.partsEnd(versions, i);
                final Version v = versions.get(i);
                final Version last = versions.get(end - 1);
                long rows = 0L;
                long bytes = 0L;
                boolean packed = true;
                for (final Version part : versions.subList(i, end)) {
                    rows += part.rowCount();
                    bytes += part.mappedBytes();
                    packed &= part.packed;
                }
                out.add(new PartitionInfo(TableFiles.partitionName(v.lowerBound(), partitionBy),
                        def.timestampMicros(v.minTimestamp()), def.timestampMicros(last.maxTimestamp()),
                        rows, bytes, last == active, detached.contains(v),
                        v.isParquet() ? PartitionInfo.PARQUET
                                : packed ? PartitionInfo.COMPRESSED : PartitionInfo.NATIVE));
            }
            return new PartitionListing(snapshot.def(), out);
        } finally {
            state.release(snapshot, includeDetached);
        }
    }

    public record PartitionListing(TableDef def, List<PartitionInfo> partitions) {
    }

    /**
     * A snapshot of the table's committed state: waits for the applier to publish the commits answered before the call
     * when one of them is older than the read's lag ({@link #READ_MAX_LAG_MILLIS}), all of them when the lag is 0.
     */
    public TableReader reader(final String table) {
        checkOpen();
        return reader(table, state(table));
    }

    private TableReader reader(final String table, final TableState state) {
        awaitFresh(state, readLagMillis());
        final DefaultReader reader = newReader(state, false);
        if (planStale(table, reader.def())) {
            reader.close();
            throw new DefinitionChanged(table);
        }
        return reader;
    }

    /**
     * As {@link #reader}; null when there is no such table, or none any more once the read has waited for it. The
     * table is looked up once: one made meanwhile, such as a view listed just before it can be read, is not there yet.
     */
    public TableReader readerOrNull(final String table) {
        checkOpen();
        final String key = TableState.key(table);
        final TableState state = availableTable(key);
        if (state == null) {
            return null;
        }
        try {
            return reader(table, state);
        } catch (final CdbException e) {
            if (!e.isCancellation() && tables.get(key) != state) {
                return null;
            }
            throw e;
        }
    }

    /**
     * As {@link #reader}, with every answered commit applied whatever read lag is bound, the queued ones by the calling
     * thread, and not checked against {@link #PLANNED_UNDER}: the snapshot a rewrite reads under the table's writer, so
     * that every commit its truncate removes is in it and no definition can change between its plan's writer and it;
     * or a backup's, which reads each table's own definition.
     */
    public TableReader freshReader(final String table) {
        checkOpen();
        final TableState state = state(table);
        state.applyLock.lock();
        try {
            applyQueued(state, table);
        } finally {
            state.applyLock.unlock();
        }
        return newReader(state, false);
    }

    /** A single fresh snapshot of both attached and detached rows for backup and restore. */
    public TableReader backupReader(final String table) {
        return backupReader(table, new HashMap<>());
    }

    /**
     * As {@link #backupReader(String)}, and puts in {@code removed}, by the name of each view that reads the table, the
     * time whose rows are gone from that snapshot.
     */
    public TableReader backupReader(final String table, final Map<String, TimeSpans> removed) {
        checkOpen();
        final TableState state = state(table);
        // no drop is under way with it held: what is gone is of the snapshot
        state.applyLock.lock();
        try {
            applyQueued(state, table);
            removed.putAll(views.removedAsOf(state, state.current().txn()));
            return newReader(state, true);
        } finally {
            state.applyLock.unlock();
        }
    }

    // with every answered commit applied; called with state's apply lock held
    private void applyQueued(final TableState state, final String table) {
        // dropped since it was looked up: its folder takes no more writes
        if (state.forgotten()) {
            throw new CdbException("refuse unknown table [table=" + table + ']', -1);
        }
        applier.applyAllHeld(state, false);
    }

    // a reader of state's committed snapshot; a failure to build it lets the snapshot it pinned go
    private static DefaultReader newReader(final TableState state, final boolean includeDetached) {
        final TableState.Snapshot snapshot = state.acquire(includeDetached);
        try {
            return new DefaultReader(state, snapshot, includeDetached);
        } catch (final RuntimeException | Error e) {
            try {
                state.release(snapshot, includeDetached);
            } catch (final RuntimeException | Error release) {
                e.addSuppressed(release);
            }
            throw e;
        }
    }

    /**
     * The table's writer, waiting up to {@code waitMillis} for another to be closed; a table that is absent, or that a
     * drop removes before its writer is taken, is refused as one that cannot be found. A SQL statement waiting for
     * the lease checks its cancellation token.
     */
    public TableWriter writer(final String table, final long waitMillis) {
        final TableWriter writer = writerUnlessDropped(table, waitMillis);
        if (writer == null) {
            // a drop or a close of the store let the lease go: a closed store says so first
            checkOpen();
            throw new CdbException("cannot find table [table=" + table + ']', -1);
        }
        return writer;
    }

    /** As {@link #writer}, null, without a writer, when the table is absent or a drop removes it first. */
    DefaultWriter writerUnlessDropped(final String table, final long waitMillis) {
        checkOpen();
        final TableState state = availableTable(TableState.key(table));
        if (state == null || !state.leaseUnlessClosed(waitMillis, statementCancel())) {
            return null;
        }
        final DefaultWriter writer;
        try {
            writer = new DefaultWriter(this, state);
        } catch (final RuntimeException | Error e) {
            state.unlease();
            throw e;
        }
        if (planStale(table, writer.def())) {
            writer.close();
            throw new DefinitionChanged(table);
        }
        return writer;
    }

    /**
     * Sets the most a read may lag the answered commits when no {@link #READ_MAX_LAG_MILLIS} is bound; 0, the default,
     * keeps every read up to date with every answered commit.
     */
    public void readMaxLagMillis(final long millis) {
        checkOpen();
        if (millis < 0L) {
            throw new CdbException("refuse negative read lag [millis=" + millis + ']', -1);
        }
        readMaxLagMillis = millis;
    }

    /** Each table's log and its application, by table name. */
    public List<WalStatus> walStatus() {
        checkOpen();
        final List<WalStatus> out = new ArrayList<>(tables.size() + degraded.size());
        for (final TableState state : tables.values()) {
            final TableState.Snapshot snapshot = state.current();
            if (snapshot != null) {
                out.add(state.status(snapshot.def().name(), System.nanoTime(), applier.memoryPressure()));
            }
        }
        for (final DegradedTable failed : degraded.values()) {
            // A table that did not finish opening has no live writer or apply counters.
            final long unknown = Long.MIN_VALUE;
            out.add(new WalStatus(failed.def().name(), true, unknown, unknown, unknown, unknown, unknown, unknown,
                    unknown, unknown, unknown, unknown, unknown, unknown, unknown, unknown, failed.checkpointTxn(),
                    failed.logBytes(), applier.memoryPressure(), failed.reason()));
        }
        out.sort(Comparator.comparing(WalStatus::table));
        return out;
    }

    /**
     * Refuses, before it writes, a commit to {@code table} that writes {@code bytes} at once and {@code applyBytes}
     * after the check: when the free space cannot hold them, the commits queued for the applier and a reserve, or when
     * they would take the root past the storage limit ({@link CdbOptions#storageLimitBytes()}). Called by every
     * commit that adds or rewrites rows and by an {@code ATTACH} of Parquet partitions; one that only frees space is
     * never refused. A logged commit passes its log record as {@code bytes} and its apply, its rows again and the
     * partitions it writes anew, as {@code applyBytes}; a direct one passes all it writes as {@code applyBytes}. They
     * count as applying until the caller passes them to {@link #applyQueued}: once queued, or once landed
     * ({@link #landed}), or failed.
     */
    void admitGrowth(final String table, final long bytes, final long applyBytes) {
        checkOpen();
        budget.admit(table, bytes, applyBytes, this::queuedDiskBytes);
    }

    /** Stops counting {@code applyBytes} an admission held as applying: now queued, landed or failed. */
    void applyQueued(final long applyBytes) {
        budget.applyQueued(applyBytes);
    }

    /**
     * The bytes the queued commits of every table the applier serves will write on disk; a suspended table's wait for
     * the reopen.
     */
    long queuedDiskBytes() {
        long bytes = 0L;
        for (final TableState state : tables.values()) {
            if (!state.suspended()) {
                bytes += state.queuedDiskBytes();
            }
        }
        return bytes;
    }

    /**
     * The disk an {@code ATTACH} of {@code partitions} of a table of {@code def} adds, estimated: for each one detached
     * as Parquet, its values decoded ({@link ParquetFormat#decodedBytes}), plus for each row the slot of every column,
     * at least 8 bytes: a text's offset, or the value a NULL takes in a column file and not in Parquet. 0 when none is
     * Parquet, as a native attach writes no files.
     */
    static long attachBytes(final TableDef def, final List<Version> partitions) {
        long slots = 0L;
        for (final ColumnDef column : def.columns()) {
            slots += Math.max(Long.BYTES, TableFiles.width(column.type()));
        }
        long bytes = 0L;
        for (final Version v : partitions) {
            if (v.isParquet()) {
                bytes += decodedBytes(v) + v.rowCount() * slots;
            }
        }
        return bytes;
    }

    // the bytes a Parquet partition's values take decoded
    private static long decodedBytes(final Version v) {
        try {
            return ParquetFormats.installed().decodedBytes(v.parquetFile);
        } catch (final IOException e) {
            throw new CdbException("cannot size detached Parquet partition [file=" + v.parquetFile + ']', e);
        }
    }

    /**
     * Counts {@code bytes} written after their check, by the applier for queued commits or by a direct commit, as
     * admitted until the next measure of the root.
     */
    void landed(final long bytes) {
        budget.landed(bytes);
    }

    /** What the root takes on disk now, walked on the calling thread; the limit's next checks count from it. */
    public StorageUsage storageUsage() {
        checkOpen();
        return budget.usage();
    }

    /** The tables' logs and the disk, summed for a monitor; walks no folder. */
    public CdbHealth health() {
        final List<WalStatus> logs = walStatus();
        int suspended = 0;
        long commits = 0L;
        long rows = 0L;
        long bytes = 0L;
        long lagMillis = 0L;
        for (final WalStatus log : logs) {
            if (log.suspended()) {
                // its commits wait for the reopen: their growing age would hide the lag of the tables still applied
                suspended++;
                continue;
            }
            commits += log.pendingTxns();
            rows += log.pendingRows();
            bytes += log.pendingBytes();
            lagMillis = Math.max(lagMillis, log.lagMillis());
        }
        return new CdbHealth(logs.size(), suspended, commits, rows, bytes, lagMillis, budget.freeBytes(),
                budget.usedBytes(), budget.limitBytes(), budget.acceptsRows(this::queuedDiskBytes),
                budget.diskRefusals(), budget.limitRefusals(), mappings.count(), mappings.limit(),
                cutLogs);
    }

    /** The store's disk check. */
    @TestOnly
    StorageBudget budget() {
        return budget;
    }

    // the read lag in force: the bound one, else the store's
    private long readLagMillis() {
        return READ_MAX_LAG_MILLIS.isBound() ? READ_MAX_LAG_MILLIS.get() : readMaxLagMillis;
    }

    /** What {@link #READ_CANCEL} is bound to, null when it is not. */
    public static CdbCancel statementCancel() {
        return READ_CANCEL.isBound() ? READ_CANCEL.get() : null;
    }

    // the read's wait for the queued commits its lag does not allow
    private void awaitFresh(final TableState state, final long lagMillis) {
        final long logged = state.loggedTxn();
        if (state.appliedTxn() >= logged) {
            return;
        }
        if (lagMillis > 0L) {
            final long nowNanos = System.nanoTime();
            final long oldestNanos = state.oldestQueuedNanos(nowNanos);
            if (nowNanos - oldestNanos <= TimeUnit.MILLISECONDS.toNanos(lagMillis)) {
                return;
            }
        }
        // the demand is counted before the table is queued, so the applier that takes it sees a reader waiting
        state.demand();
        applier.demanded(state);
        if (!state.awaitApplied(logged, readWaitNanos, applier, statementCancel())) {
            throw Applier.notApplied(state, logged);
        }
    }

    /** Waits until every commit answered for {@code state} is applied, bounded as a read's wait is. */
    void awaitApplied(final TableState state) {
        awaitFresh(state, 0L);
    }

    // applyOnCommit's apply, on the committing thread
    void applyNow(final TableState state) {
        state.applyLock.lock();
        try {
            applier.applyAllHeld(state, false);
            applier.checkpointIfDue(state);
        } finally {
            state.applyLock.unlock();
        }
    }

    /** The tables' states, for the applier. */
    Iterable<TableState> states() {
        return tables.values();
    }

    /** The timed force, null for a store that forces each commit. */
    LogForcer forcer() {
        return forcer;
    }

    /** How the store makes its commits durable. */
    @TestOnly
    CdbOptions options() {
        return options;
    }

    /** The store's compressor. */
    @TestOnly
    Compressor compressor() {
        return compressor;
    }

    /** The store's applier. */
    Applier applier() {
        return applier;
    }

    /**
     * Appends a server row using the writer's actual designated type. Each value is in that type's unit;
     * {@link Long#MIN_VALUE} denotes an out-of-range conversion. For an implicit row time a matching timestamp
     * field may supply the designation. The text reader is supplied by {@link IngestKind#JSON} ingest only, and
     * refused with {@link IllegalArgumentException} when it does not match {@code kind}. An appender other than the
     * store's gets one encoding: {@code atNanos(nanos)} for {@link IngestKind#ILP_NANOS}, else {@code at(micros)}.
     */
    public static void appendIngestRow(
            final CdbAppender appender,
            final long micros,
            final long nanos,
            final boolean explicitTimestamp,
            final IngestKind kind,
            final ToLongFunction<String> timestampText
    ) {
        if ((kind == IngestKind.JSON) != (timestampText != null)) {
            throw new IllegalArgumentException("refuse ingest row whose text reader does not match its kind [kind="
                    + kind + ", textReader=" + (timestampText != null) + ']');
        }
        if (appender instanceof final IlpAppender ilp) {
            ilp.appendRow(micros, nanos, explicitTimestamp, kind, timestampText);
        } else if (kind == IngestKind.ILP_NANOS) {
            appender.atNanos(nanos);
        } else {
            appender.at(micros);
        }
    }

    /**
     * Adds a field of the JSON array {@code text}, valid JSON, to {@code appender}'s row: an array column takes its
     * elements, any other column its text. An appender other than the store's gets the text.
     */
    public static void ingestJsonArray(final CdbAppender appender, final String column, final String text) {
        if (appender instanceof final IlpAppender ilp) {
            ilp.jsonArrayColumn(column, text);
        } else {
            appender.stringColumn(column, text);
        }
    }

    /**
     * Adds a text field that came over a wire without a form for bytes to {@code appender}'s row: a BINARY column
     * takes the bytes its base64 says, padded (RFC 4648, section 4), and refuses any other text; any other column
     * takes it as {@link CdbAppender#stringColumn} does. An appender other than the store's gets the text.
     */
    public static void ingestText(final CdbAppender appender, final String column, final String text) {
        if (appender instanceof final IlpAppender ilp) {
            ilp.wireTextColumn(column, text);
        } else {
            appender.stringColumn(column, text);
        }
    }

    /** A line-protocol appender over this store (tables and columns created on first write). */
    public CdbAppender appender() {
        checkOpen();
        return new IlpAppender(this);
    }

    /**
     * Checkpoints {@code table}: forces what its commits since the last checkpoint wrote, replaces {@code _txn} and
     * empties its log. Waits for the table's writer like {@link #writer}.
     */
    @TestOnly
    void checkpoint(final String table) {
        checkOpen();
        final TableState state = state(table);
        state.lease(CHECKPOINT_WAIT_MILLIS);
        try {
            if (state.poisoned()) {
                throw new CdbException("refuse checkpoint of failed table [table=" + table + ']', -1);
            }
            state.applyLock.lock();
            try {
                applier.applyAllHeld(state, false);
                if (Checkpoint.run(this, state, state.current())
                        instanceof Published.NotForced(final IOException cause)) {
                    throw new CdbException("cannot force folder after checkpoint, log kept [table=" + table + ']',
                            cause);
                }
            } finally {
                state.applyLock.unlock();
            }
        } catch (final IOException e) {
            throw new CdbException("cannot checkpoint table [table=" + table + ']', e);
        } finally {
            state.unlease();
        }
    }

    /**
     * Waits for open writers to close, then releases every file; idempotent. A writer still open past the wait may
     * still replace its table's {@code _txn}, an apply still holding a table's apply lock past it may still write its
     * files, and a log force or a retired folder deletion may still be in flight. The close then fails naming what
     * it waited for and keeps the root's lock. A later close waits again, closes what is left and releases the lock.
     *
     * <p>It waits in six stages, each for at most 10 s of its own: the applier with the checkpointer, the storage
     * walk, the compressor, the log force, the tables, the folder deletions. A later stage can only finish the work
     * with time of its own. The waits add up to 60 s at most, 40 s without a storage limit and a log force interval,
     * whose stages are then not there.
     */
    @Override
    public void close() {
        close(0L);
    }

    /**
     * As {@link #close()}, for a caller that already waited {@code waitedNanos} for a refresh to end: a refresh holds
     * its table's writer at most, so that time comes off the wait for the tables.
     */
    public void close(final long waitedNanos) {
        synchronized (closeLock) {
            if (!closed) {
                // under the create lock: a create either published its table before this, so the loop below closes
                // it, or sees the store closed and refuses, never adding an open log after the root lock is released
                synchronized (createLock) {
                    closed = true;
                }
                if (applier != null) {
                    applier.stop();
                }
                if (budget != null) {
                    budget.stop();
                }
                if (compressor != null) {
                    compressor.stop();
                }
            }
            // it reads a table's files and writes beside them, so no table is closed under it
            if (compressor != null && !compressor.join()) {
                throw new CdbException("cannot close store, compression still running, root lock kept [root=" + root
                        + ']', -1);
            }
            // a last force of every dirty log; a commit of a writer still open is forced on its own thread. A force
            // still running past the wait may use any table's log, so no table is closed under it
            if (forcer != null && !forcer.stop()) {
                throw new CdbException("cannot close store, log force still running, root lock kept [root=" + root
                        + ", waitMillis=" + forcer.joinMillis + ']', -1);
            }
            // every table is tried, a failing one recorded as unclosed: a later close then finds each table it must
            // still close, and never releases the lock over an open log
            final List<CloseFailure> failures = new ArrayList<>();
            // one deadline for all the tables, after the threads' own: past it each is still tried, without a wait
            final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(closeWaitMillis)
                    - waitedNanos;
            if (!tablesClosed) {
                tablesClosed = true;
                for (final TableState state : tables.values()) {
                    closeAtFirst(state, failures, deadlineNanos);
                }
            } else {
                for (final ListIterator<Unclosed> it = unclosedAtClose.listIterator(); it.hasNext(); ) {
                    final Unclosed table = it.next();
                    try {
                        if (finishClose(table, deadlineNanos)) {
                            it.remove();
                        }
                    } catch (final Throwable t) {
                        it.set(new Unclosed(table.state(), table.leased(), true));
                        failures.add(closeFailed(table.state(), t));
                    }
                }
            }
            if (!unclosedAtClose.isEmpty()) {
                throw unclosedFailure(failures);
            }
            views.closing();
            final FileChannel held = detachRootLock();
            if (held != null) {
                try {
                    held.close();
                } catch (final IOException e) {
                    LOG.log(System.Logger.Level.WARNING, "cannot release store lock [root=" + root
                            + ", cause=" + StoreDiagnostics.cause(e) + ']');
                }
            }
        }
    }

    // Close has stopped new deletions. The final in-flight deletion must finish before another store owns the root.
    private FileChannel detachRootLock() {
        synchronized (deletionLock) {
            final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(closeWaitMillis);
            while (!folderDeletions.isEmpty()) {
                final long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    throw new CdbException("cannot close store, retired folder deletion still running, root lock"
                            + " kept [root=" + StoreDiagnostics.printable(root.toString()) + ", waitMillis="
                            + closeWaitMillis + ']', -1);
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(deletionLock, remainingNanos);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CdbException("cannot close store, interrupted waiting for retired folder deletion,"
                            + " root lock kept [root=" + StoreDiagnostics.printable(root.toString()) + ']', e);
                }
            }
            final FileChannel held = lock;
            lock = null;
            return held;
        }
    }

    /**
     * Releases, in every open table, the mappings of the versions no read used for {@code MAP_IDLE_NANOS} before
     * {@code nowNanos} (a {@link System#nanoTime()} reading): the applier's sweep every {@code MAP_SWEEP_NANOS}, which
     * a test drives with its own clock. A table that fails is logged and the others swept.
     */
    void sweepIdle(final long nowNanos) {
        for (final TableState state : tables.values()) {
            if (closed) {
                return;
            }
            try {
                state.releaseIdle(nowNanos, MAP_IDLE_NANOS);
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot release idle mappings [root=" + root + ", table="
                        + state.key + ']', e);
            }
        }
    }

    /** The mappings of every table's versions. */
    Mappings mappings() {
        return mappings;
    }

    /**
     * Removes a retired partition while this store still owns the root and the table is open. A reader can
     * outlive that ownership and release its snapshot after a new table has reused the same path.
     */
    void deleteRetiredPartition(final TableState state, final Path dir) {
        final FolderDeletions deleting;
        synchronized (deletionLock) {
            if (closed || state.closed()) {
                return;
            }
            deleting = folderDeletions.computeIfAbsent(state, _ -> new FolderDeletions());
            deleting.partitions++;
        }
        try {
            StoreFiles.deleteFolder(dir);
        } catch (final IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot delete partition version [dir="
                    + StoreDiagnostics.printable(dir.toString()) + ", cause=" + StoreDiagnostics.cause(e) + ']');
        } finally {
            final boolean drop;
            synchronized (deletionLock) {
                deleting.partitions--;
                drop = deleting.partitions == 0 && deleting.dropPending;
                if (deleting.partitions == 0 && !drop) {
                    finishFolderDeletion(state);
                }
            }
            if (drop) {
                deleteDroppedFolder(state);
            }
        }
    }

    /**
     * Defers deleting the table folder until its last in-flight partition cleanup ends. Keeping the folder
     * reserved until both deletions finish prevents a later create reusing a path an old reader can still unlink.
     */
    void deleteDroppedTable(final TableState state) {
        synchronized (deletionLock) {
            if (closed) {
                dying.remove(state.dir);
                return;
            }
            final FolderDeletions deleting = folderDeletions.computeIfAbsent(state, _ -> new FolderDeletions());
            if (deleting.partitions != 0) {
                deleting.dropPending = true;
                return;
            }
        }
        deleteDroppedFolder(state);
    }

    private void deleteDroppedFolder(final TableState state) {
        try {
            StoreFiles.deleteTable(state.dir, TableFiles.DROPPED);
            LOG.log(System.Logger.Level.DEBUG, "deleted dropped table [table=" + StoreDiagnostics.printable(state.key)
                    + ", dir=" + StoreDiagnostics.printable(state.dir.toString()) + ']');
        } catch (final IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot delete dropped table, the next open deletes it [table="
                    + StoreDiagnostics.printable(state.key) + ", dir="
                    + StoreDiagnostics.printable(state.dir.toString()) + ", cause=" + StoreDiagnostics.cause(e) + ']');
        } finally {
            synchronized (deletionLock) {
                dying.remove(state.dir);
                finishFolderDeletion(state);
            }
        }
    }

    // Called with deletionLock held.
    private void finishFolderDeletion(final TableState state) {
        folderDeletions.remove(state);
        if (folderDeletions.isEmpty()) {
            deletionLock.notifyAll();
        }
    }

    // Guarded by deletionLock. A queued drop inherits the last partition deletion's admission.
    private static final class FolderDeletions {
        private int partitions;
        private boolean dropPending;
    }

    // closes a table at the store's close, after its checkpoint when the close holds its lease and no earlier close
    // of it threw (an Error may have left its files half-written: the next open replays its log instead); false when
    // an apply held the table's apply lock, or the checkpointer was still forcing a folder, past the wait: the table is
    // left open, and a later close tries again
    private boolean closeTable(final Unclosed table, final long deadlineNanos) {
        final TableState state = table.state();
        return state.awaitForceAhead(millisUntil(deadlineNanos))
                && (!table.leased() || table.threw() || checkpointOnClose(state, deadlineNanos))
                && state.close(table.leased(), millisUntil(deadlineNanos));
    }

    // 0 once it passed; rounded up, so a wait of these milliseconds never ends before the deadline
    private static long millisUntil(final long deadlineNanos) {
        final long nanos = deadlineNanos - System.nanoTime();
        return nanos <= 0L ? 0L : TimeUnit.NANOSECONDS.toMillis(nanos + TimeUnit.MILLISECONDS.toNanos(1L) - 1L);
    }

    // a later close's pass over a table the first left: closed once its apply let the lock go, its log closed once
    // its writer did
    private boolean finishClose(final Unclosed table, final long deadlineNanos) {
        final TableState state = table.state();
        if (!state.closed() && !closeTable(table, deadlineNanos)) {
            return false;
        }
        if (!table.leased() && !state.leaseForClose(millisUntil(deadlineNanos))) {
            return false;
        }
        state.wal.close();
        return true;
    }

    // the first close's pass over a table: closed, or recorded as unclosed for a later close, also when it throws
    private void closeAtFirst(final TableState state, final List<CloseFailure> failures,
            final long deadlineNanos) {
        boolean leased = false;
        try {
            leased = state.leaseForClose(millisUntil(deadlineNanos));
            final Unclosed table = new Unclosed(state, leased, false);
            if (closeTable(table, deadlineNanos) && leased) {
                state.wal.close();
            } else {
                unclosedAtClose.add(table);
            }
        } catch (final Throwable t) {
            unclosedAtClose.add(new Unclosed(state, leased, true));
            failures.add(closeFailed(state, t));
        }
    }

    private CloseFailure closeFailed(final TableState state, final Throwable error) {
        LOG.log(System.Logger.Level.WARNING, "cannot close table, kept for the next close [root=" + root + ", table="
                + state.key + ']', error);
        return new CloseFailure(state.key, error);
    }

    // the close's refusal, naming each cause and its tables: a writer it holds no lease from, an apply it could not
    // close the table under or a checkpoint's force, a table whose close threw. The throws are suppressed in it; an
    // Error among them is thrown as itself, the refusal suppressed in it, so the caller still sees an Error
    private RuntimeException unclosedFailure(final List<CloseFailure> failures) {
        final List<String> failed = new ArrayList<>(failures.size());
        for (final CloseFailure failure : failures) {
            failed.add(failure.table());
        }
        final List<String> tables = new ArrayList<>(unclosedAtClose.size());
        final List<String> applying = new ArrayList<>();
        boolean writerOpen = false;
        for (final Unclosed table : unclosedAtClose) {
            tables.add(table.state().key);
            writerOpen |= !table.leased();
            if (!table.state().closed() && !failed.contains(table.state().key)) {
                applying.add(table.state().key);
            }
        }
        final List<String> causes = new ArrayList<>(3);
        if (writerOpen) {
            causes.add("writer still open");
        }
        if (!applying.isEmpty()) {
            causes.add("apply or checkpoint still running");
        }
        if (!failed.isEmpty()) {
            causes.add("table close failed");
        }
        final CdbException refused = new CdbException("cannot close store, " + String.join(", ", causes)
                + ", root lock kept [root=" + root + ", tables=" + tables
                + (applying.isEmpty() ? "" : ", applying=" + applying) + (failed.isEmpty() ? "" : ", failed=" + failed)
                + ", waitMillis=" + closeWaitMillis + ']', -1);
        Error error = null;
        for (final CloseFailure failure : failures) {
            if (error == null && failure.error() instanceof final Error e) {
                error = e;
            } else {
                refused.addSuppressed(failure.error());
            }
        }
        if (error != null) {
            error.addSuppressed(refused);
            throw error;
        }
        return refused;
    }

    // the closing thread holds the lease: a clean shutdown applies the queued commits and leaves every log empty, else
    // the next open replays it; false when an apply held the table's apply lock past the close's wait
    private boolean checkpointOnClose(final TableState state, final long deadlineNanos) {
        if (!needsCloseCheckpoint(state)) {
            return true;
        }
        if (!state.tryApplyLock(millisUntil(deadlineNanos))) {
            return false;
        }
        try {
            if (!needsCloseCheckpoint(state)) {
                return true;
            }
            applier.applyAllHeld(state, false);
            final TableState.Snapshot snapshot = state.current();
            if (Checkpoint.run(this, state, snapshot) instanceof Published.NotForced(final IOException cause)) {
                StoreDiagnostics.log(LOG, System.Logger.Level.WARNING,
                        "cannot force folder after checkpoint, log kept [table=" + StoreDiagnostics.printable(state.key)
                                + ", txn=" + snapshot.txn() + ']', cause);
            }
        } catch (final IOException | RuntimeException e) {
            StoreDiagnostics.log(LOG, System.Logger.Level.WARNING,
                    "cannot checkpoint table on close, log kept [table=" + StoreDiagnostics.printable(state.key)
                            + ", txn=" + state.loggedTxn() + ']', e);
        } finally {
            state.applyLock.unlock();
        }
        return true;
    }

    private static boolean needsCloseCheckpoint(final TableState state) {
        return !state.poisoned() && !state.suspended() && state.current() != null && state.wal.records() != 0;
    }

    // a refused create's folder, best effort: once gone, and its absence forced, no open takes it for a table; a
    // failure is added to the refusal, and an open that finds the folder with _meta takes it as an empty table. A
    // later create of the table removes it first; called with createLock held
    private void removeFolder(final String key, final Path dir, final CdbException refused) {
        unremoved.put(key, dir);
        try {
            StoreFiles.deleteFolder(dir);
            StoreFiles.forceFolder(root);
            unremoved.remove(key);
        } catch (final IOException | RuntimeException e) {
            refused.addSuppressed(e);
        }
    }

    // called with createLock held, before a table of that key gets a folder
    private void removeUnremoved(final String key, final String name) {
        final Path dir = unremoved.get(key);
        if (dir == null) {
            return;
        }
        try {
            StoreFiles.deleteFolder(dir);
            StoreFiles.forceFolder(root);
        } catch (final IOException | RuntimeException e) {
            throw new CdbException("cannot create table, cannot remove folder of an earlier refused create [table="
                    + StoreDiagnostics.printable(name) + ", dir=" + StoreDiagnostics.printable(dir.toString())
                    + ']', e);
        }
        unremoved.remove(key);
    }

    // the format each table's definition needs, the unavailable ones' included
    private IntStream formats() {
        return Stream.concat(
                tables.values().stream().map(TableState::current).filter(Objects::nonNull)
                        .map(TableState.Snapshot::def),
                degraded.values().stream().map(DegradedTable::def)).mapToInt(TableFiles::format);
    }

    private TableState availableTable(final String key) {
        final TableState state = tables.get(key);
        if (state != null) {
            return state;
        }
        final DegradedTable failed = degraded.get(key);
        if (failed != null) {
            throw new CdbException("cannot use table, startup recovery failed [table="
                    + StoreDiagnostics.printable(failed.def().name()) + ", cause=" + failed.reason() + ']',
                    failed.failure());
        }
        return null;
    }

    private TableState state(final String table) {
        final TableState state = availableTable(TableState.key(table));
        if (state == null) {
            throw new CdbException("refuse unknown table [table=" + table + ']', -1);
        }
        return state;
    }

    private void checkOpen() {
        if (closed) {
            throw closedException();
        }
    }

    private CdbException closedException() {
        return new CdbException("refuse use of closed store [root=" + root + ']', -1);
    }

    // The folder of a new table: its name or the first available suffix. An existing definition can occupy either
    // path because the catalog takes names from _meta. A stray folder a cut create left without _meta is reusable.
    private Path freeFolder(final String name) {
        Path dir = root.resolve(name);
        for (int n = 1; toBeDeleted(dir) || Files.exists(dir.resolve(TableFiles.DROPPED))
                || Files.exists(dir.resolve(TableFiles.META)); n++) {
            dir = root.resolve(name + '~' + n);
        }
        return dir;
    }

    // true for the folder of a dropped table or of a refused create, which a deletion to come takes with all it holds.
    // Path equality can distinguish two spellings of the same directory on a case-insensitive filesystem.
    private boolean toBeDeleted(final Path dir) {
        final String name = TableState.key(dir.getFileName().toString());
        return Stream.concat(dying.stream(), unremoved.values().stream())
                .anyMatch(folder -> name.equals(TableState.key(folder.getFileName().toString())));
    }

    private static void check(final TableDef def) {
        TableFiles.checkName(def.name(), "table");
        if (def.columns().isEmpty()) {
            throw new CdbException("refuse table without columns [table=" + def.name() + ']', -1);
        }
        if (def.name().length() > TableDef.MAX_NAME_LENGTH) {
            throw new CdbException("cannot create table: name too long [table=" + def.name() + ", length="
                    + def.name().length() + ", limit=" + TableDef.MAX_NAME_LENGTH + ']', -1);
        }
        if (def.columns().size() > TableDef.MAX_COLUMNS) {
            throw new CdbException("cannot create table: too many columns [table=" + def.name() + ", columns="
                    + def.columns().size() + ", limit=" + TableDef.MAX_COLUMNS + ']', -1);
        }
        final Set<String> names = new HashSet<>();
        for (final ColumnDef column : def.columns()) {
            TableFiles.checkName(column.name(), "column");
            if (column.name().length() > TableDef.MAX_NAME_LENGTH) {
                throw new CdbException("cannot create table: column name too long [table=" + def.name() + ", column="
                        + column.name() + ", length=" + column.name().length() + ", limit=" + TableDef.MAX_NAME_LENGTH
                                + ']',
                        -1);
            }
            if (!names.add(TableState.key(column.name()))) {
                throw new CdbException("refuse duplicate column [table=" + def.name() + ", column=" + column.name()
                        + ']', -1);
            }
        }
        final int ts = def.timestampIndex();
        if (ts >= def.columns().size() || ts >= 0 && !def.columns().get(ts).type().isTimestamp()) {
            throw new CdbException("refuse designated timestamp that is not a TIMESTAMP column [table=" + def.name()
                    + ", index=" + ts + ']', -1);
        }
        if (ts < 0 && def.partitionBy() != PartitionBy.NONE) {
            throw new CdbException("refuse partitioning without designated timestamp [table=" + def.name()
                    + ", partitionBy=" + def.partitionBy() + ']', -1);
        }
        boolean timestampKey = false;
        for (final String key : def.dedupKeys()) {
            final int c = def.columnIndex(key);
            if (c < 0) {
                throw new CdbException("refuse unknown dedup key [table=" + def.name() + ", column=" + key + ']', -1);
            }
            timestampKey |= c == ts;
        }
        if (!def.dedupKeys().isEmpty() && !timestampKey) {
            throw new CdbException("refuse dedup keys without the designated timestamp [table=" + def.name() + ']', -1);
        }
    }

    // When the checkpoint cannot be read, def identifies the table from its visible _meta.
    // trimmed is true when the checkpoint, or the log of a table without one, is older than the stored definition, so
    // def is not what the file holds.
    private record PersistedTable(Path dir, TableFiles.Txn txn, TableDef def, boolean trimmed,
            TableFiles.Prev previous, Exception recoveryFailure) {
    }

    // checkpointed is null when recovery could not determine which partition folders the checkpoint names.
    record DegradedTable(Path dir, TableDef def, Set<String> checkpointed, long checkpointTxn, long logBytes,
            String reason, Throwable failure) {
    }

    // Resolve every table's checkpoint and catalog name before any recovery can change a file.
    private void openTables() throws IOException {
        final Map<String, PersistedTable> persisted = new LinkedHashMap<>();
        final List<Path> dropped = new ArrayList<>();
        try (final DirectoryStream<Path> dirs = Files.newDirectoryStream(root, Files::isDirectory)) {
            for (final Path dir : dirs) {
                final PersistedTable entry = discoverTable(dir, dropped);
                if (entry != null) {
                    final String name = entry.def().name();
                    final PersistedTable duplicate = persisted.putIfAbsent(TableState.key(name), entry);
                    if (duplicate != null) {
                        throw new CdbException("refuse duplicate table name [table=" + StoreDiagnostics.printable(name)
                                + ", firstDir=" + StoreDiagnostics.printable(duplicate.dir().toString())
                                + ", secondDir=" + StoreDiagnostics.printable(dir.toString()) + ']', -1);
                    }
                }
            }
        }
        for (final Path dir : dropped) {
            // A process kill can leave the marker in cache. Make it durable before deleting anything in the table.
            StoreFiles.forceFolder(dir);
            StoreFiles.deleteTable(dir, TableFiles.DROPPED);
            LOG.log(System.Logger.Level.INFO, "deleted dropped table [dir="
                    + StoreDiagnostics.printable(dir.toString()) + ']');
        }
        // before any replay, which marks again what a view's file does not have
        for (final PersistedTable entry : persisted.values()) {
            if (entry.def().view() != null) {
                views.load(entry.def(), entry.dir(), entry.txn() == null || !entry.txn().partitions().isEmpty());
            }
        }
        for (final PersistedTable entry : persisted.values()) {
            final TableState state = loadOrDegrade(entry);
            if (state != null) {
                tables.put(state.key, state);
            }
        }
        views.recovered(tables.values());
    }

    /**
     * Loads the table of {@code entry}; null when it is left degraded. A table the heap cannot hold is one of them:
     * what it had loaded is garbage once {@link #load} has thrown, so the tables after it open.
     */
    private TableState loadOrDegrade(final PersistedTable entry) throws IOException {
        try {
            return load(this, entry);
        } catch (final OutOfMemoryError e) {
            degrade(entry.dir(), entry.def(), null, Long.MIN_VALUE, new CdbException("cannot hold table in"
                    + " memory, a larger heap may open it [table=" + StoreDiagnostics.printable(entry.def().name())
                    + ", maxHeapBytes=" + Runtime.getRuntime().maxMemory() + ", error=" + e.getMessage() + ']', e));
            return null;
        }
    }

    private static PersistedTable discoverTable(final Path dir, final List<Path> dropped) throws IOException {
        final BasicFileAttributes marker;
        try {
            marker = StoreFiles.attributesIfPresent(dir.resolve(TableFiles.DROPPED));
        } catch (final IOException e) {
            if (e instanceof AccessDeniedException && dir.getFileName().toString().equals("lost+found")
                    && hasNoTableFiles(dir)) {
                return null;
            }
            return identifyFailedTable(dir, e);
        }
        if (marker != null) {
            dropped.add(dir);
            return null;
        }
        return StoreFiles.attributesIfPresent(dir.resolve(TableFiles.META)) == null ? null : readTable(dir);
    }

    private static boolean hasNoTableFiles(final Path dir) throws IOException {
        // Listing names requires no search permission. An unsuccessful listing cannot establish absence.
        try (final DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (final Path entry : entries) {
                final String name = entry.getFileName().toString();
                if (name.equalsIgnoreCase(TableFiles.META) || name.equalsIgnoreCase(TableFiles.META_PREV)
                        || name.equalsIgnoreCase(TableFiles.TXN) || name.equalsIgnoreCase(TableFiles.DROPPED)
                        || name.equalsIgnoreCase(Wal.FILE) || name.equalsIgnoreCase(Wal.CUT_FILE)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static PersistedTable readTable(final Path dir) throws IOException {
        final Path meta = dir.resolve(TableFiles.META);
        final Path txnFile = dir.resolve(TableFiles.TXN);
        final Path prevFile = dir.resolve(TableFiles.META_PREV);
        try {
            final String transaction = StoreFiles.readTextIfPresent(txnFile);
            final TableFiles.Txn txn = transaction == null ? new TableFiles.Txn(0L, List.of())
                    : TableFiles.decodeTxn(transaction, txnFile.toString());
            final String prior = StoreFiles.readTextIfPresent(prevFile);
            final TableFiles.Prev previous = prior == null ? null : TableFiles.decodePrev(prior, prevFile.toString());
            final TableDef stored = previous != null && txn.number() < previous.txn()
                    ? checkpointDefinition(previous.meta(), prevFile)
                    : checkpointDefinition(StoreFiles.readText(meta), meta);
            final TableDef def = trim(stored, txn, txnFile);
            if (def != stored) {
                check(def);
            }
            return new PersistedTable(dir, txn, def, !def.equals(stored), previous, null);
        } catch (final IOException | CdbException e) {
            return identifyFailedTable(dir, e);
        }
    }

    private static PersistedTable identifyFailedTable(final Path dir, final Exception failure) throws IOException {
        // Reserve the name only if the visible definition can still establish it.
        final Path meta = dir.resolve(TableFiles.META);
        try {
            final TableDef visible = checkpointDefinition(StoreFiles.readText(meta), meta);
            return new PersistedTable(dir, null, visible, false, null, failure);
        } catch (final IOException | CdbException identityFailure) {
            identityFailure.addSuppressed(failure);
            throw identityFailure;
        }
    }

    private static TableDef checkpointDefinition(final String text, final Path file) {
        final TableDef def = TableFiles.decodeMeta(text, file.toString());
        try {
            check(def);
        } catch (final CdbException e) {
            throw new CdbException("cannot validate checkpoint definition [file=" + file + ']', e);
        }
        return def;
    }

    /**
     * Recovers a table from the catalog scan. Restores its checkpoint's definition, discards uncommitted files and
     * bytes, then opens the versions it names and replays and checkpoints the log. Returns null when a table-local
     * metadata or I/O failure during recovery, or a failed WAL replay, leaves the table degraded.
     */
    private static TableState load(final Store store, final PersistedTable persisted) throws IOException {
        final Path dir = persisted.dir();
        final TableDef def = persisted.def();
        if (persisted.recoveryFailure() != null) {
            store.degrade(dir, def, null, Long.MIN_VALUE, persisted.recoveryFailure());
            return null;
        }
        final Path txnFile = dir.resolve(TableFiles.TXN);
        final TableFiles.Txn txn = persisted.txn();
        final Set<String> named;
        try {
            named = checkpointFolders(dir, txn, def);
        } catch (final IOException | DirectoryIteratorException | CdbException e) {
            store.degrade(dir, def, null, Long.MIN_VALUE,
                    new CdbException("cannot validate checkpoint partitions [file=" + txnFile + ']', e));
            return null;
        }
        // A process kill can leave the visible _txn rename unforced. Make it durable before deleting any file
        // the previous transaction might need, including _meta.prev when the new transaction names a column change.
        try {
            StoreFiles.forceFolder(dir);
        } catch (final IOException | RuntimeException e) {
            store.degrade(dir, def, named, Long.MIN_VALUE, e);
            return null;
        }
        final List<Version> versions = new ArrayList<>(txn.partitions().size());
        final List<Version> detached = new ArrayList<>();
        final Wal wal;
        try {
            prepareRecovery(persisted, named);
            wal = Wal.open(dir);
        } catch (final IOException | RuntimeException e) {
            store.degrade(dir, def, named, txn.number(), e);
            return null;
        }
        TableState built = null;
        final TableState state;
        try {
            state = new TableState(store, dir, def, txn.symbolBytes(), wal);
            built = state;
            for (final TableFiles.Entry entry : txn.partitions()) {
                final Path partition = dir.resolve(entry.folder());
                if (entry.parquet()) {
                    // This file was written whole and forced before _txn named it, so there is no tail to cut.
                    detached.add(Version.parquet(partition, def, entry.rows(), entry.minTimestamp(),
                            entry.maxTimestamp(), entry.columns(), state.mappings));
                    continue;
                }
                cutToCommitted(partition, def, entry.rows());
                final List<Version> target = entry.detached() ? detached : versions;
                target.add(entry.packed()
                        ? Version.openPacked(partition, def, entry.rows(), state.symbols(), entry.columns(),
                        state.mappings)
                        : Version.open(partition, def, entry.rows(), state.symbols(), entry.columns(),
                        state.mappings));
            }
            state.init(new TableState.Snapshot(txn.number(), def, versions, detached));
        } catch (final IOException | RuntimeException | Error e) {
            if (built != null) {
                built.trimSymbols(0);
            }
            try {
                unmapUnpublished(versions, e);
                unmapUnpublished(detached, e);
            } finally {
                closeWalAfterFailure(wal, e);
            }
            if (e instanceof IOException || e instanceof CdbException) {
                store.degrade(dir, def, named, txn.number(), e);
                return null;
            }
            throw e;
        }
        try {
            final List<Wal.Entry> entries = wal.scan(txn.number(), def);
            if (wal.cutRecords()) {
                store.cutLogs++;
            }
            replay(store, state, entries);
        } catch (final IOException | RuntimeException | Error e) {
            final TableState.Snapshot visible = state.visibleCheckpoint();
            final long checkpointTxn = state.checkpointed().txn();
            try {
                state.close(false);
            } catch (final RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            } catch (final Error fatal) {
                fatal.addSuppressed(e);
                throw fatal;
            } finally {
                closeWalAfterFailure(wal, e);
            }
            if (e instanceof Error fatal) {
                throw fatal;
            }
            if (visible.txn() == txn.number()) {
                // Replay ran after forcing the old checkpoint. Until _txn moves, only that checkpoint names files
                // recovery needs. Leave its folders and all metadata and WAL intact.
                for (final String folder : state.created()) {
                    if (!named.contains(folder)) {
                        deleteReplayFile(dir.resolve(folder), e);
                    }
                }
                deleteReplayFile(txnFile.resolveSibling(TableFiles.TXN + ".tmp"), e);
            }
            named.clear();
            for (final Version version : visible.partitions()) {
                named.add(version.folder);
            }
            for (final Version version : visible.detached()) {
                named.add(version.folder);
            }
            store.degrade(dir, visible.def(), named, checkpointTxn, e);
            return null;
        }
        return state;
    }

    private static Set<String> checkpointFolders(final Path dir, final TableFiles.Txn txn, final TableDef def)
            throws IOException {
        // Recovery can only discard unnamed folders after checking all of the checkpoint's references.
        final Set<String> named = new HashSet<>();
        for (final TableFiles.Entry entry : txn.partitions()) {
            final String folder = entry.folder();
            TableFiles.checkName(folder, "partition");
            if (!named.add(folder)) {
                throw new CdbException("refuse duplicate checkpoint partition [dir=" + dir + ", folder="
                        + folder + ']', -1);
            }
            final Path path = dir.resolve(folder);
            final BasicFileAttributes attributes = StoreFiles.attributesIfPresent(path, LinkOption.NOFOLLOW_LINKS);
            if (attributes == null || !attributes.isDirectory()) {
                throw new IOException("cannot find checkpoint partition directory [dir=" + dir
                        + ", partition=" + folder + ']');
            }
            if (entry.parquet()) {
                checkParquetEntry(entry, def, dir.resolve(TableFiles.TXN));
            } else {
                if (entry.columns() > def.columns().size()) {
                    throw new CdbException("refuse partition with more columns than its checkpoint definition [dir="
                            + path + ", columns=" + entry.columns() + ", defined=" + def.columns().size() + ']', -1);
                }
                for (final ColumnDef column : def.columns()) {
                    checkNativeColumnFile(path.resolve(column.name() + ".d"));
                    if (entry.packed()) {
                        checkNativeColumnFile(path.resolve(column.name() + TableFiles.PACKED_SUFFIX));
                    }
                    if (column.type().isVariable()) {
                        checkNativeColumnFile(path.resolve(column.name() + ".i"));
                    }
                    try {
                        TableFiles.fixedBytes(column.type(), entry.rows());
                    } catch (final ArithmeticException e) {
                        throw new CdbException("refuse overflowing checkpoint row count [dir=" + path
                                + ", column=" + column.name() + ", rows=" + entry.rows() + ']', e);
                    }
                }
            }
        }
        if (!named.isEmpty()) {
            // Some filesystems resolve aliases that do not match the entry's spelling used during cleanup.
            final Set<String> unmatched = new HashSet<>(named);
            try (final DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
                for (final Path path : entries) {
                    unmatched.remove(path.getFileName().toString());
                }
            }
            if (!unmatched.isEmpty()) {
                throw new IOException("cannot match checkpoint partition names [dir=" + dir + ", folders="
                        + unmatched + ']');
            }
        }
        return named;
    }

    private static void checkNativeColumnFile(final Path file) throws IOException {
        final BasicFileAttributes attributes = StoreFiles.attributesIfPresent(file, LinkOption.NOFOLLOW_LINKS);
        if (attributes != null && !attributes.isRegularFile()) {
            throw new IOException("refuse non-regular checkpoint column file [file=" + file + ']');
        }
    }

    private static void prepareRecovery(final PersistedTable persisted, final Set<String> named) throws IOException {
        final Path dir = persisted.dir();
        restoreMeta(dir, persisted.txn(), persisted.previous());
        if (persisted.trimmed()) {
            rewriteMeta(dir, persisted);
        }
        // the dictionaries of the definition's SYMBOL columns, in lower case: on a file system that ignores case a
        // file keeps the name it was created with, which a column may have had in another case before
        final Set<String> symbolFiles = new HashSet<>();
        for (final ColumnDef column : persisted.def().columns()) {
            if (column.type() == CdbType.SYMBOL) {
                symbolFiles.add(TableState.key(column.name() + ".sym"));
            }
        }
        try (final DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (final Path entry : entries) {
                final String name = entry.getFileName().toString();
                if (Files.isDirectory(entry) && !named.contains(name)) {
                    StoreFiles.deleteFolder(entry);
                    LOG.log(System.Logger.Level.INFO, "deleted partition of an unfinished commit [dir="
                            + StoreDiagnostics.printable(entry.toString()) + ']');
                } else if (name.endsWith(".tmp")
                        || name.endsWith(".sym") && !symbolFiles.contains(TableState.key(name))) {
                    // a column a checkpoint did not reach (its _meta written, its _txn not, its log record the
                    // replay's), or one a column change dropped or renamed away
                    StoreFiles.delete(entry);
                }
            }
        }
        // Finish the on-disk cleanup before opening, replaying or cutting the log.
        StoreFiles.forceFolder(dir);
    }

    private static void unmapUnpublished(final List<Version> versions, final Throwable failure) {
        for (final Version version : versions) {
            try {
                version.unmap();
            } catch (final RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
        }
    }

    private static void closeWalAfterFailure(final Wal wal, final Throwable failure) {
        try {
            wal.close();
        } catch (final RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        } catch (final Error fatal) {
            fatal.addSuppressed(failure);
            throw fatal;
        }
    }

    private static void deleteReplayFile(final Path path, final Throwable failure) {
        try {
            if (Files.isDirectory(path)) {
                StoreFiles.deleteFolder(path);
            } else {
                StoreFiles.delete(path);
            }
        } catch (final IOException | RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    private void degrade(
            final Path dir,
            final TableDef def,
            final Set<String> checkpointed,
            final long checkpointTxn,
            final Throwable failure
    ) {
        final String name = def.name();
        final String reason = StoreDiagnostics.cause(failure);
        final Set<String> folders = checkpointed == null ? null : Set.copyOf(checkpointed);
        degraded.put(TableState.key(name), new DegradedTable(dir, def, folders, checkpointTxn, degradedLogBytes(dir),
                reason, failure));
        StoreDiagnostics.log(LOG, System.Logger.Level.ERROR, "opened store with degraded table"
                + " [table=" + StoreDiagnostics.printable(name) + ", cause=" + reason + ']', failure);
    }

    private static long degradedLogBytes(final Path dir) {
        try {
            return Wal.writtenBytes(dir.resolve(Wal.FILE));
        } catch (final IOException _) {
            return Long.MIN_VALUE;
        }
    }

    // a Parquet entry's range lies in one partition, the one its folder names, and its columns hold the timestamp;
    // before year 1 the folder may have the name an earlier release gave the partition's start
    private static void checkParquetEntry(final TableFiles.Entry entry, final TableDef def, final Path txnFile) {
        final PartitionBy partitionBy = def.partitionBy();
        final long lower = Retention.floor(def.timestampMicros(entry.minTimestamp()), partitionBy);
        final boolean ok = partitionBy != PartitionBy.NONE
                && entry.minTimestamp() != Long.MIN_VALUE
                && Retention.floor(def.timestampMicros(entry.maxTimestamp()), partitionBy) == lower
                && (lower < PartRules.YEAR_ONE_MICROS
                        || entry.folder().startsWith(TableFiles.partitionName(lower, partitionBy) + '.'))
                && entry.columns() <= def.columns().size()
                && entry.columns() > def.timestampIndex();
        if (!ok) {
            throw new CdbException("refuse Parquet partition record that does not fit its table [file=" + txnFile
                    + ", folder=" + entry.folder() + ", min=" + entry.minTimestamp() + ", max=" + entry.maxTimestamp()
                    + ", columns=" + entry.columns() + ']', -1);
        }
    }

    /**
     * Restores {@code dir}'s definition as {@code txn} names it. A column change writes {@code _meta.prev}, then
     * {@code _meta}, then its {@code _txn}: a {@code _txn} older than the change pairs with the definition before it,
     * which is moved back over {@code _meta} (forced) before {@code _meta.prev} is deleted, so commits replayed or
     * made after this open, whose transactions reach the change's number, never pair with the dropped definition.
     */
    private static void restoreMeta(final Path dir, final TableFiles.Txn txn, final TableFiles.Prev prev)
            throws IOException {
        if (prev == null) {
            return;
        }
        if (txn.number() < prev.txn()) {
            StoreFiles.replaceText(dir.resolve(TableFiles.META), prev.meta()).orThrow();
            LOG.log(System.Logger.Level.INFO, "restored definition of an unfinished column change [dir="
                    + StoreDiagnostics.printable(dir.toString()) + ", txn=" + txn.number()
                    + ", changeTxn=" + prev.txn() + ']');
        }
        // forced with the folder after the cleanup that follows, before anything is replayed
        StoreFiles.delete(dir.resolve(TableFiles.META_PREV));
    }

    // an unfinished change may have left a definition in a format older releases refuse, for columns no checkpoint
    // and no log record has; the table opens without this, so a failure, as on a full disk, leaves it to the next open
    private static void rewriteMeta(final Path dir, final PersistedTable persisted) {
        try {
            StoreFiles.replaceText(dir.resolve(TableFiles.META), TableFiles.encodeMeta(persisted.def())).orThrow();
        } catch (final IOException e) {
            StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot rewrite definition of an "
                    + "unfinished change, the next open tries again [dir="
                    + StoreDiagnostics.printable(dir.toString()) + ", cause="
                    + StoreDiagnostics.cause(e) + ']');
            return;
        }
        StoreDiagnostics.log(LOG, System.Logger.Level.INFO, "rewrote definition without its unfinished change [dir="
                + StoreDiagnostics.printable(dir.toString()) + ", txn=" + persisted.txn().number() + ']');
    }

    /**
     * {@code stored} as of the checkpoint {@code txn} names: its first columns and its TTL. Without a checkpoint that
     * names them, the first columns the log's records have: an unfinished checkpoint, the table's first, may have
     * written a definition with a column added after them.
     */
    private static TableDef trim(final TableDef stored, final TableFiles.Txn txn, final Path txnFile)
            throws IOException {
        if (!txn.checkpointed()) {
            final int logged = Wal.firstColumns(txnFile.getParent());
            return logged < 0 || logged >= stored.columns().size() ? stored
                    : withFirstColumns(stored, logged, stored.ttlMicrosOrMonths());
        }
        if (txn.columns() > stored.columns().size()) {
            throw new CdbException("refuse transaction naming more columns than the definition [file=" + txnFile
                    + ", columns=" + txn.columns() + ", defined=" + stored.columns().size() + ']', -1);
        }
        return withFirstColumns(stored, txn.columns(), txn.ttlMicrosOrMonths());
    }

    private static TableDef withFirstColumns(final TableDef stored, final int columns, final long ttlMicrosOrMonths) {
        return new TableDef(stored.name(), stored.columns().subList(0, columns), stored.timestampIndex(),
                stored.partitionBy(), stored.dedupKeys(), ttlMicrosOrMonths, stored.compressed(), stored.view());
    }

    /**
     * Commits the log's {@code entries} again through a writer that neither logs nor checkpoints, in batches as the
     * applier does, each published as the last transaction it holds, then checkpoints the table once: the log is empty
     * when the store opens, unless a view that reads the table cannot write its state, which leaves the checkpoint to
     * a later commit.
     */
    private static void replay(final Store store, final TableState state, final List<Wal.Entry> entries)
            throws IOException {
        if (entries.isEmpty()) {
            if (state.wal.records() > 0) {
                // records at or before the durable _txn, left by a checkpoint that stopped before its reset: cut, so
                // the next record follows _txn's transaction
                state.wal.reset();
            } else {
                // A process restart can see a header-only log whose last truncate or header write was not forced.
                StoreFiles.force(state.dir.resolve(Wal.FILE));
            }
            return;
        }
        final String table = state.current().def().name();
        long last = state.current().txn();
        int batched = 0;
        try {
            try (final DefaultWriter writer = new DefaultWriter(store, state, true)) {
                for (final Wal.Entry entry : entries) {
                    if (entry.txn() != last + 1L) {
                        throw new CdbException("refuse log entry out of order [table=" + table + ", txn="
                                + entry.txn() + ", expected=" + (last + 1L) + ']', -1);
                    }
                    try {
                        // plain commits in a row are applied as one batch, as the applier does; a truncate or a
                        // definition change ends it and is a commit of its own
                        if (entry.truncate() || entry.def() != null) {
                            if (batched > 0) {
                                writer.commitAs(last);
                                batched = 0;
                            }
                            apply(writer, entry);
                            writer.commitAs(entry.txn());
                        } else {
                            writer.addRows(entry.rows());
                            batched += entry.rows().size;
                            if (batched >= Applier.MAX_BATCH_ROWS) {
                                writer.commitAs(entry.txn());
                                batched = 0;
                            }
                        }
                    } catch (final RuntimeException e) {
                        throw new CdbException("cannot replay log [table=" + table + ", txn=" + entry.txn() + ']',
                                e);
                    }
                    last = entry.txn();
                }
                if (batched > 0) {
                    try {
                        writer.commitAs(last);
                    } catch (final RuntimeException e) {
                        throw new CdbException("cannot replay log [table=" + table + ", txn=" + last + ']', e);
                    }
                }
            }
        } finally {
            // the scan's blocks, copied into the writer: freed here, on a failure too
            for (final Wal.Entry entry : entries) {
                if (entry.rows() != null) {
                    entry.rows().close();
                }
            }
        }
        final TableState.Snapshot replayed = state.current();
        final Published published;
        try {
            published = Checkpoint.recover(store, state, replayed);
        } catch (final Views.UnwrittenException e) {
            StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "replayed log and kept it, a view that reads the "
                    + "table cannot write its state [table=" + StoreDiagnostics.printable(table) + ", entries="
                    + entries.size() + ", txn=" + replayed.txn() + ", cause=" + StoreDiagnostics.cause(e) + ']');
            return;
        }
        // until the directory entry is durable, the previous checkpoint and the log must remain recoverable
        published.orThrow();
        LOG.log(System.Logger.Level.INFO, "replayed log [table=" + table + ", entries=" + entries.size() + ", txn="
                + replayed.txn() + ']');
    }

    private static void apply(final DefaultWriter writer, final Wal.Entry entry) {
        if (entry.truncate()) {
            writer.truncate();
        }
        final TableDef logged = entry.def();
        if (logged != null) {
            for (int c = writer.def().columns().size(); c < logged.columns().size(); c++) {
                writer.addColumn(logged.columns().get(c));
            }
            if (logged.ttlMicrosOrMonths() != writer.def().ttlMicrosOrMonths()) {
                writer.setTtl(logged.ttlMicrosOrMonths());
            }
        }
        final RowBlock rows = entry.rows();
        final int ts = writer.def().timestampIndex();
        for (int r = 0; r < rows.size; r++) {
            writer.newRow(ts >= 0 ? rows.getLong(ts, r) : Long.MIN_VALUE);
            for (int c = 0; c < rows.types.length; c++) {
                if (c == ts) {
                    continue;
                }
                switch (rows.types[c]) {
                    case LONG, TIMESTAMP, TIMESTAMP_NS -> writer.putLong(c, rows.getLong(c, r));
                    case DOUBLE -> writer.putDouble(c, rows.getDouble(c, r));
                    case BOOLEAN -> {
                        if (rows.getBits(c, r) != Vector.NULL_BOOLEAN) {
                            writer.putBoolean(c, rows.getBoolean(c, r));
                        }
                    }
                    case SYMBOL, VARCHAR, JSON -> writer.putText(c, rows.textAt(c, r));
                    case UUID -> writer.putUuid(c, rows.uuidHigh(c, r), rows.uuidLow(c, r));
                    case DOUBLE_ARRAY -> writer.putDoubleArray(c, rows.doubleArrayAt(c, r));
                    case LONG_ARRAY -> writer.putLongArray(c, rows.longArrayAt(c, r));
                    case BINARY -> writer.putBinary(c, rows.binaryAt(c, r));
                }
            }
            writer.endRow();
        }
    }

    /**
     * Cuts each column file of the partition folder {@code partition} to what its {@code rows} committed rows take
     * (a variable-length {@code .d}: to the end offset of the last committed row): a commit that failed or crashed
     * before {@code _txn} left its rows past there. Runs before anything maps the files; a file shorter than its rows
     * need is left for the mapping to refuse.
     */
    private static void cutToCommitted(final Path partition, final TableDef def, final long rows) throws IOException {
        for (final ColumnDef column : def.columns()) {
            final Path data = partition.resolve(column.name() + ".d");
            final long dataBytes = StoreFiles.sizeIfPresent(data);
            if (dataBytes < 0L) {
                continue;
            }
            if (column.type().isVariable()) {
                final Path index = partition.resolve(column.name() + ".i");
                final long indexBytes = StoreFiles.sizeIfPresent(index);
                final long committedBytes = TableFiles.fixedBytes(column.type(), rows);
                if (indexBytes >= committedBytes) {
                    cut(index, indexBytes, committedBytes);
                    cut(data, dataBytes, Version.decodeEnd(StoreFiles.readLong(index, committedBytes - Long.BYTES)));
                }
            } else {
                cut(data, dataBytes, TableFiles.fixedBytes(column.type(), rows));
            }
        }
    }

    private static void cut(final Path file, final long bytes, final long committedBytes) throws IOException {
        StoreFiles.trimTail(file, bytes, committedBytes);
        if (bytes > committedBytes) {
            LOG.log(System.Logger.Level.INFO, "cut partition file past its committed rows [file="
                    + StoreDiagnostics.printable(file.toString()) + ", bytes=" + bytes + ", committedBytes="
                    + committedBytes + ']');
        }
    }

    /** The definitions of {@code store}'s tables a statement was planned under, by table key, as it looked them up. */
    public record PlannedDefs(Store store, Map<String, TableDef> defs) implements Function<String, TableDef> {

        /**
         * The table's definition, as {@link Store#def} answers it, recorded when there is one; a table looked up again
         * answers the definition first recorded, so every part of one plan holds one definition, which the run's
         * check then compares the table's snapshots and writers with.
         */
        @Override
        public TableDef apply(final String table) {
            final TableDef def = store.def(table);
            if (def == null) {
                return null;
            }
            final TableDef first = defs.putIfAbsent(TableState.key(table), def);
            return first == null ? def : first;
        }
    }

    /**
     * A snapshot or a writer refused because its table's columns changed after the statement was planned; the
     * statement is planned again by its runner, which turns a refusal that keeps recurring into a {@link CdbException}.
     */
    public static final class DefinitionChanged extends RuntimeException {

        @Serial
        private static final long serialVersionUID = 1L;

        DefinitionChanged(final String table) {
            super("refuse a plan made before a definition change [table=" + table + ']', null, false, false);
        }
    }

    // a table the store's close left: leased when the close holds its writer's lease, threw when a close of it threw
    private record Unclosed(TableState state, boolean leased, boolean threw) {
    }

    // a table's close that threw, for the store close's refusal
    private record CloseFailure(String table, Throwable error) {
    }
}
