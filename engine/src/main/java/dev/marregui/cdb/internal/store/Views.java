package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.Serial;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.ToLongFunction;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.files.ViewFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

/**
 * The materialised views of a store: which there are, and for each the time ranges its inputs' commits touched since
 * its stored rows were last computed. One lock guards it, taken last and never held over IO or a listener's call: a
 * thread may hold a table's writer or its state's lock when it takes this one, and takes neither while it holds it.
 * A commit marks its ranges, with its transaction, before a reader can see its rows. A refresh takes the marks of the
 * transactions {@link #begin} saw and no later one: the mark of a row that arrives while the view is refreshed stays
 * until the next refresh, whether or not this one read the row.
 * A set of ranges to compute keeps at most {@value ViewState#MAX_SPANS} spans: past that the nearest are joined.
 */
public final class Views {

    /** The state of a view that has stored all it can. */
    public static final String VALID = "valid";
    private static final String FILLING = "filling";
    private static final String INVALID = "invalid";
    private static final System.Logger LOG = System.getLogger(Views.class.getName());
    // how often a wait for a plan looks at its statement's cancel: chosen, not measured
    private static final long PLAN_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    // how long a read waits for another thread's plan of the view: as long as a statement waits for a table's writer
    private static final long PLAN_WAIT_NANOS = TimeUnit.SECONDS.toNanos(30L);

    // guards every ViewState, and states, readers and registrations as they change
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition planEnded = lock.newCondition();
    private final Map<String, ViewState> states = new LinkedHashMap<>();
    private final Map<String, TableState> tables;
    // written by the thread that starts the refresher, read by every committing and reading thread
    private volatile Listener listenerOrNull;
    // by the key of the table read, replaced whole under the lock; read without it by every commit
    private volatile Map<String, List<ViewState>> readers = Map.of();
    // moves with every view added, after it is in readers; written under the lock, read by every commit
    private volatile long registrations;

    /** The views of the store whose open tables {@code tables} holds, by key. */
    Views(final Map<String, TableState> tables) {
        this.tables = tables;
    }

    /** The refusal of a plan of {@code view} that no longer fits it: its statement is planned again. */
    public static Store.DefinitionChanged changed(final String view) {
        return new Store.DefinitionChanged(view);
    }

    /** Every view's table. */
    public List<TableDef> all() {
        final List<TableDef> defs = new ArrayList<>();
        for (final ViewState state : snapshot()) {
            defs.add(def(state));
        }
        return defs;
    }

    /**
     * The last logged transaction of each input of {@code view}, by table: read before a refresh reads its inputs, and
     * given back to {@link #cleared}. Under the view's own name is the number of the last mark of its own ranges.
     */
    public Map<String, Long> begin(final String view) {
        final ViewState state = state(view);
        // before the lock and before the refresh reads: a commit after this is marked with a later transaction
        final Map<String, Long> txns = loggedTxns(state);
        final long ownMark;
        lock.lock();
        try {
            ownMark = state.begin(txns);
        } finally {
            lock.unlock();
        }
        final Map<String, Long> byTable = new LinkedHashMap<>();
        state.def.view().inputs().forEach(i -> byTable.put(i.table(), txns.get(TableState.key(i.table()))));
        byTable.put(state.def.name(), ownMark);
        return byTable;
    }

    /**
     * A refresh stored {@code ownOutput}, which reflects {@code coveredInput} of each input. Only what was marked by a
     * transaction at or below that input's in {@code upToTxn} becomes clean; a later commit stays to be computed.
     * Of the view's own ranges, only what was marked before the {@link #begin} that gave {@code upToTxn} does; before
     * the last one when it has no entry for the view. Nothing for a view that is gone.
     */
    public void cleared(
            final String view,
            final TimeSpans ownOutput,
            final Map<String, TimeSpans> coveredInput,
            final Map<String, Long> upToTxn
    ) {
        change(view, state -> state.cleared(ownOutput, coveredInput, upToTxn, nowMicros()));
    }

    /**
     * Tells of a change of the columns of {@code table} that {@link #columnsChanging} announced, one that failed too:
     * its columns can be the table's all the same. A view can have been planned under the old ones between the two.
     * Plans nothing: the caller or the listener does, or the next read of a view that comes before them.
     */
    public void columnsChanged(final String table) {
        columnsChanging(table);
        final Listener listener = listenerOrNull;
        if (listener != null) {
            readers(table).forEach(listener::columnsChanged);
        }
    }

    /**
     * Has every view that reads {@code table} planned again before anything goes by its state. Called before a change
     * of the table's columns can be read, so that nothing goes by a state from before it once it can. The listener is
     * told by {@link #columnsChanged} alone, when there is something to plan.
     */
    public void columnsChanging(final String table) {
        lock.lock();
        try {
            readers.getOrDefault(TableState.key(table), List.of()).forEach(ViewState::columnsChanged);
        } finally {
            lock.unlock();
        }
    }

    /**
     * The number {@code view} got when it was added, 0 for a view that is gone: another one after the view is dropped
     * and made again under its name. Holds while the store is open; another open numbers the views anew.
     */
    public long created(final String view) {
        lock.lock();
        try {
            final ViewState state = states.get(TableState.key(view));
            return state == null ? 0L : state.created();
        } finally {
            lock.unlock();
        }
    }

    /**
     * What {@code view} has yet to store, as of now. Asked after a reader of its inputs is open, it has every range
     * whose rows are gone from that reader's snapshot.
     */
    public Dirty dirty(final String view) {
        return dirty(state(view), TableState::loggedTxn);
    }

    /**
     * {@link #dirty}, as the rows applied show it: a range whose rows are gone stays gone until the commit that writes
     * there again is applied. For a read that may take the rows of a while ago, which can lack that commit's.
     */
    public Dirty dirtyApplied(final String view) {
        return dirty(state(view), TableState::appliedTxn);
    }

    /**
     * Marks {@code view} as one that cannot be refreshed, for {@code reason}, until {@link #valid}. Without an
     * {@code invalidity} the view stays valid, and {@code reason} says why its result is not stored. Nothing for a view
     * that is gone.
     */
    public void invalid(final String view, final Invalidity invalidity, final String reason) {
        change(view, state -> state.invalid(invalidity, reason));
    }

    /** Has {@code listener} told of changes from now on, in place of the one before it. */
    public void listen(final Listener listener) {
        listenerOrNull = listener;
    }

    /**
     * Marks {@code output} of the view's own rows as to be computed again, as after a drop of its partitions. Nothing
     * for a view that is gone.
     */
    public void markOwn(final String view, final TimeSpans output) {
        if (change(view, state -> state.markOwn(output, nowMicros()))) {
            tellDirty(view);
        }
    }

    /**
     * Has {@code replan} plan {@code view} again and set its state, when the columns of an input changed since it last
     * was, or it never was since it was added: called before anything goes by the state. One thread does it at a time;
     * another waits for it, 30 seconds at most and until its statement is cancelled. One that fails is still to be
     * done. Nothing for a view that is gone.
     */
    public void plan(final String view, final Runnable replan) {
        plan(view, replan, true);
    }

    /** The names of the views that read {@code baseTable}. */
    public List<String> readers(final String baseTable) {
        return readers.getOrDefault(TableState.key(baseTable), List.of()).stream().map(s -> s.def.name()).toList();
    }

    /** Adds {@code sample} to the view's last hour of reads and refreshes. Nothing for a view that is gone. */
    public void record(final String view, final Sample sample) {
        change(view, state -> state.record(sample));
    }

    /**
     * Makes a view whose state could not be read one that is refreshed again, durable once this returns: all of it is
     * yet to store but {@code kept}, the output of {@code removed}, the ranges of its inputs, by table, whose rows
     * are gone. What the inputs' commits marked since the store was opened stays.
     */
    public void repaired(final String view, final TimeSpans kept, final Map<String, TimeSpans> removed) {
        final ViewState state = state(view);
        lock.lock();
        try {
            state.repaired(kept, removed, nowMicros());
        } finally {
            lock.unlock();
        }
        synchronized (state.fileLock) {
            state.fileKept = false;
        }
        store(state);
    }

    /** Asks for {@code output} of {@code view} to be stored: a read computed it and hands it over. */
    public void request(final String view, final TimeSpans output) {
        final Listener listener = listenerOrNull;
        if (listener != null) {
            listener.requested(view, output);
        }
    }

    /**
     * Replaces what {@code view} has yet to store by {@code state}, durable once this returns: a backup's copy takes
     * the original's.
     */
    public void restore(final String view, final Dirty state) {
        final ViewState to = state(view);
        lock.lock();
        try {
            to.restore(state, nowMicros());
        } finally {
            lock.unlock();
        }
        store(to);
    }

    /** Every view as the catalog shows it. */
    public List<Status> statuses() {
        final List<Status> statuses = new ArrayList<>();
        for (final ViewState state : snapshot()) {
            // before the lock, which is taken last
            final TableDef def = def(state);
            final Map<String, Long> txns = loggedTxns(state);
            final Map<String, Long> byTable = new LinkedHashMap<>();
            def.view().inputs().forEach(i -> byTable.put(i.table(), txns.getOrDefault(TableState.key(i.table()), 0L)));
            lock.lock();
            try {
                final Dirty dirty = state.dirty(txns);
                final Invalidity invalidity = state.invalidityOrNull();
                statuses.add(new Status(def, invalidity != null ? INVALID : dirty.own().isEmpty() ? VALID : FILLING,
                        invalidity, state.reasonOrNull(), dirty, state.dirtySinceMicros(), byTable,
                        state.reflectedTxns(), state.lastRefreshMicros(), state.lastRefreshNanos(), state.samples()));
            } finally {
                lock.unlock();
            }
        }
        return statuses;
    }

    /**
     * {@link #plan}, but nothing while another thread plans {@code view}: that plan began before the change this thread
     * told of, or goes by it, so whoever goes by the state next has the view planned again when it must be. For a
     * thread whose change holds already, and is not to fail or wait for another's plan.
     */
    public void tryPlan(final String view, final Runnable replan) {
        plan(view, replan, false);
    }

    /** Makes {@code view} one that can be refreshed again. Nothing for a view that is gone. */
    public void valid(final String view) {
        change(view, ViewState::valid);
    }

    /** True when a view reads {@code base}: the one check a commit to any other table does. */
    boolean areReading(final TableState base) {
        return readers.containsKey(base.key);
    }

    /**
     * Transaction {@code txn} is to bring back rows of {@code base} in {@code spans}, taken away before: marks it, and
     * the output the views kept for it is computed again once the transaction holds.
     */
    void broughtBack(final TableState base, final TimeSpans spans, final long txn) {
        final long nowMicros = nowMicros();
        changeReaders(base, state -> {
            state.change(base.key, spans, true, txn);
            state.markInput(base.key, spans, txn, nowMicros);
        }, true);
    }

    /** Ends the writes of a forgotten view's file, waiting for one under way: its folder can be deleted after. */
    static void close(final ViewState forgotten) {
        synchronized (forgotten.fileLock) {
            forgotten.storedVersion = Long.MAX_VALUE;
        }
    }

    /**
     * Writes every state that changed since it was stored, once the tables are closed: what the last refresh stored is
     * not to be computed again after the next open. One that cannot be written is logged; its file then only has more
     * to compute than there is.
     */
    void closing() {
        for (final ViewState state : snapshot()) {
            try {
                write(state);
            } catch (final UnwrittenException e) {
                StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot write view state, the next open "
                        + "computes again what was stored last [view=" + StoreDiagnostics.printable(state.def.name())
                        + ", dir=" + StoreDiagnostics.printable(state.dir.toString()) + ", cause="
                        + StoreDiagnostics.cause(e) + ']');
            }
        }
    }

    /**
     * Transaction {@code txn} is to write rows of {@code base} in {@code spans}, or to change its columns, which is
     * all of its time: marks it in every view that reads it, whatever its state. Called before the transaction can be
     * read; one that fails after it leaves a range to compute for nothing.
     */
    void committed(final TableState base, final TimeSpans spans, final long txn) {
        final long nowMicros = nowMicros();
        changeReaders(base, state -> state.markInput(base.key, spans, txn, nowMicros), true);
    }

    /**
     * Drops the state of {@code view}, whose table is gone, and returns it for {@link #close}; null for a table that is
     * no view.
     */
    ViewState forget(final String view) {
        lock.lock();
        try {
            final ViewState state = states.remove(TableState.key(view));
            if (state != null) {
                index();
            }
            return state;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Adds the view {@code view} with the state its folder {@code dir} holds, before any log is replayed: the replay
     * marks again what the state does not have. Without a file all of it is yet to store, unless the view
     * {@code hasRows}: their first commit wrote one, so it was lost. A lost file, or one that cannot be read, leaves
     * the view invalid until {@link #repaired}, as what its rows can no longer be computed for is not known. Until
     * then a file that cannot be read is left as it is: it may be of a later release, which finds the view as it left
     * it when neither its rows, nor its inputs' rows or columns, changed meanwhile. When they did the folder says so,
     * and no open reads the file as the view's state.
     */
    void load(final TableDef view, final Path dir, final boolean hasRows) {
        final ViewState state = new ViewState(view, dir);
        try {
            state.fileKept = true;
            state.missed = ViewFiles.isMissed(dir);
            if (state.missed) {
                throw new CdbException("refuse view state that lacks changes [file=" + dir.resolve(ViewFiles.VIEW)
                        + ']', -1);
            }
            final String text = ViewFiles.read(dir);
            state.fileKept = text != null;
            if (text == null && hasRows) {
                throw new CdbException("cannot find view state [file=" + dir.resolve(ViewFiles.VIEW) + ']', -1);
            }
            if (text == null) {
                state.markOwn(TimeSpans.ALL, nowMicros());
            } else {
                state.load(ViewFiles.decode(text, dir.resolve(ViewFiles.VIEW).toString()), nowMicros());
                state.fileKept = false;
                state.storedText = text;
            }
        } catch (final IOException | CdbException e) {
            state.markOwn(TimeSpans.ALL, nowMicros());
            state.invalid(Invalidity.STATE_UNREADABLE, "cannot read its state: " + e.getMessage());
            state.storedVersion = state.version();
            StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot read view state, the view answers what it "
                    + "has stored until REFRESH MATERIALIZED VIEW with FULL [view="
                    + StoreDiagnostics.printable(view.name()) + ", dir=" + StoreDiagnostics.printable(dir.toString())
                    + ']', e);
        }
        add(state);
    }

    /**
     * The new table {@code base} takes the name of one that views read and that was lost: every range of it is to be
     * read again. Stored before its first commit, whose number the lost table may have used.
     */
    void madeAgain(final TableState base) throws IOException {
        final List<ViewState> reading = readers.getOrDefault(base.key, List.of());
        final long nowMicros = nowMicros();
        changeReaders(base, state -> state.madeAgain(base.key, nowMicros), false);
        for (final ViewState state : reading) {
            write(state);
        }
    }

    /**
     * Forces to disk the state of every view that reads {@code table}, and its own when it is a view's, unless it is
     * there. Runs before the table's {@code _txn} is replaced: after it, the log no longer holds the commits the state
     * would be rebuilt from.
     *
     * @throws UnwrittenException when a state cannot be written: nothing of the table itself failed
     */
    void persist(final TableState table) throws UnwrittenException {
        final List<ViewState> reading = readers.getOrDefault(table.key, List.of());
        if (!reading.isEmpty()) {
            final long checkpointed = table.checkpointed().txn();
            lock.lock();
            try {
                for (final ViewState state : reading) {
                    state.settle(table.key, checkpointed);
                }
            } finally {
                lock.unlock();
            }
            for (final ViewState state : reading) {
                write(state);
            }
        }
        final ViewState own = own(table.key);
        if (own != null) {
            write(own);
        }
    }

    /**
     * A direct commit to {@code base} can be read: tells the listener again of every view that reads it and has time to
     * compute, as the ranges were marked before the commit held, when a refresh could not read it yet.
     */
    void published(final TableState base) {
        final List<ViewState> dirty = new ArrayList<>();
        lock.lock();
        try {
            for (final ViewState state : readers.getOrDefault(base.key, List.of())) {
                if (!state.isClean()) {
                    dirty.add(state);
                }
            }
        } finally {
            lock.unlock();
        }
        dirty.forEach(state -> tellDirty(state.def.name()));
    }

    /**
     * Sets every view's state against the transactions its tables were {@code recovered} as of, and stores it: what a
     * power cut undid is undone here too, before a later commit takes the number of a lost one. A state that cannot be
     * written is logged, and written by the next commit to a table the view reads: the tables open without it.
     */
    void recovered(final Iterable<TableState> recovered) {
        final long nowMicros = nowMicros();
        for (final TableState table : recovered) {
            final long txn = table.loggedTxn();
            changeReaders(table, state -> state.recovered(table.key, txn, nowMicros), false);
        }
        for (final ViewState state : snapshot()) {
            try {
                write(state);
            } catch (final UnwrittenException e) {
                state.holdsUndone = true;
                StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot write view state, the next commit "
                        + "tries again [view=" + StoreDiagnostics.printable(state.def.name()) + ", dir="
                        + StoreDiagnostics.printable(state.dir.toString()) + ", cause=" + StoreDiagnostics.cause(e)
                        + ']');
            }
        }
    }

    /** Starts the state of the new view {@code view} in {@code dir}, all of it yet to be stored. */
    void register(final TableDef view, final Path dir) {
        final ViewState state = new ViewState(view, dir);
        state.markOwn(TimeSpans.ALL, nowMicros());
        add(state);
    }

    /**
     * How many views were ever added. A commit that finds it moved after it is published marks the views it did not see
     * when it began.
     */
    long registrations() {
        return registrations;
    }

    /**
     * Transaction {@code txn} lets rows of {@code base} in {@code spans} expire that no reader had yet: where they
     * were to bring back rows taken away before, the views keep the output they stored for those after all.
     */
    void removeAgain(final TableState base, final TimeSpans spans, final long txn) {
        changeReaders(base, state -> state.removeAgain(base.key, spans, txn), false);
    }

    /**
     * Transaction {@code txn} is to drop the rows of {@code base} in {@code spans}, or they expire with it: the views
     * that read it keep the output they stored for it, since it can no longer be computed, but for one whose output
     * any row can change: that is computed again. Called before the transaction can be read; {@link #retract} undoes it
     * when the transaction fails.
     */
    void removed(final TableState base, final TimeSpans spans, final long txn) {
        final long nowMicros = nowMicros();
        changeReaders(base, state -> {
            state.change(base.key, spans, false, txn);
            if (state.readsWhole(base.key)) {
                state.markInput(base.key, spans, txn, nowMicros);
            }
        }, false);
        for (final ViewState state : readers.getOrDefault(base.key, List.of())) {
            if (state.readsWhole(base.key)) {
                tellDirty(state.def.name());
            }
        }
    }

    /** The time of {@code base} whose rows were taken away, as any of the views that read it has it. */
    TimeSpans removed(final TableState base) {
        TimeSpans removed = TimeSpans.NONE;
        final List<ViewState> reading = readers.getOrDefault(base.key, List.of());
        lock.lock();
        try {
            for (final ViewState state : reading) {
                removed = removed.union(state.removed(base.key));
            }
        } finally {
            lock.unlock();
        }
        return removed;
    }

    /**
     * The time of {@code base} whose rows are gone as of its transaction {@code txn}, not before its last checkpoint's,
     * by the name of each view that reads it.
     */
    Map<String, TimeSpans> removedAsOf(final TableState base, final long txn) {
        final Map<String, TimeSpans> removed = new HashMap<>();
        changeReaders(base, state -> removed.put(state.def.name(), state.removedAsOf(base.key, txn)), false);
        return removed;
    }

    /** Transaction {@code txn} of {@code base} failed: rows it was to drop or bring back are where they were. */
    void retract(final TableState base, final long txn) {
        final long nowMicros = nowMicros();
        changeReaders(base, state -> state.retract(base.key, txn, nowMicros), false);
    }

    /**
     * Stores the states {@link #recovered} could not, before a transaction of {@code base} is logged: it may take the
     * number of one a power cut undid, whose changes the files still hold.
     *
     * @throws CdbException when one still cannot be written: the commit is refused with nothing logged
     */
    void storeRecovered(final TableState base) {
        for (final ViewState state : readers.getOrDefault(base.key, List.of())) {
            if (state.holdsUndone) {
                store(state);
            }
        }
    }

    private static long nowMicros() {
        final Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000L;
    }

    private void add(final ViewState state) {
        lock.lock();
        try {
            state.created(registrations + 1L);
            states.put(state.key, state);
            index();
            registrations++;
        } finally {
            lock.unlock();
        }
    }

    // false when the view is gone
    private boolean change(final String view, final Change change) {
        lock.lock();
        try {
            final ViewState state = states.get(TableState.key(view));
            if (state == null) {
                return false;
            }
            change.apply(state);
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void changeReaders(final TableState base, final Change change, final boolean tell) {
        final List<ViewState> reading = readers.getOrDefault(base.key, List.of());
        if (reading.isEmpty()) {
            return;
        }
        lock.lock();
        try {
            reading.forEach(change::apply);
        } finally {
            lock.unlock();
        }
        if (tell) {
            for (final ViewState state : reading) {
                tellDirty(state.def.name());
            }
        }
    }

    // of each input, as they are now; none of one that is closed or lost
    private Map<String, List<ColumnDef>> columns(final ViewState state) {
        final Map<String, List<ColumnDef>> columns = new HashMap<>();
        for (final String input : state.inputKeys()) {
            final TableState table = tables.get(input);
            final TableState.Snapshot current = table == null ? null : table.current();
            columns.put(input, current == null ? List.of() : current.def().columns());
        }
        return columns;
    }

    // the table's current definition: its TTL can change after the view was created. A closed table has none
    private TableDef def(final ViewState state) {
        final TableState table = tables.get(state.key);
        final TableState.Snapshot current = table == null ? null : table.current();
        return current == null ? state.def : current.def();
    }

    // as of the transaction txn gives of each input
    private Dirty dirty(final ViewState state, final ToLongFunction<TableState> txn) {
        final Map<String, Long> txns = txns(state, txn);
        lock.lock();
        try {
            return state.dirty(txns);
        } finally {
            lock.unlock();
        }
    }

    // called with the lock held
    private void index() {
        final Map<String, List<ViewState>> next = new HashMap<>();
        for (final ViewState state : states.values()) {
            for (final String input : state.inputKeys()) {
                next.computeIfAbsent(input, _ -> new ArrayList<>()).add(state);
            }
        }
        next.replaceAll((_, reading) -> List.copyOf(reading));
        readers = next;
    }

    private Map<String, Long> loggedTxns(final ViewState state) {
        return txns(state, TableState::loggedTxn);
    }

    // null for a table that is no view
    private ViewState own(final String key) {
        lock.lock();
        try {
            return states.get(key);
        } finally {
            lock.unlock();
        }
    }

    private void plan(final String view, final Runnable replan, final boolean waits) {
        final ViewState state = startPlan(view, waits);
        if (state == null) {
            return;
        }
        boolean done = false;
        try {
            replan.run();
            done = true;
        } finally {
            lock.lock();
            try {
                state.planEnded(done);
                planEnded.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private List<ViewState> snapshot() {
        lock.lock();
        try {
            return List.copyOf(states.values());
        } finally {
            lock.unlock();
        }
    }

    // the view, for this thread to plan; null when there is nothing to plan, or another thread plans it and this one
    // does not wait
    private ViewState startPlan(final String view, final boolean waits) {
        final String key = TableState.key(view);
        final CdbCancel cancelOrNull = Store.statementCancel();
        final long startNanos = System.nanoTime();
        while (true) {
            // looked up each time: it can be dropped, and made again, while this waits
            final ViewState state = own(key);
            if (state == null) {
                return null;
            }
            // before the lock, which is taken last
            final Map<String, List<ColumnDef>> columns = columns(state);
            lock.lock();
            try {
                if (states.get(key) != state) {
                    continue;
                }
                if (!state.isUnplanned(columns)) {
                    return null;
                }
                if (!state.isBeingPlanned()) {
                    state.planStarted(columns);
                    return state;
                }
                if (!waits) {
                    return null;
                }
                if (cancelOrNull != null && cancelOrNull.cancelled()) {
                    throw CdbException.queryCancelled();
                }
                final long leftNanos = PLAN_WAIT_NANOS - (System.nanoTime() - startNanos);
                if (leftNanos <= 0L) {
                    throw new CdbException("cannot read a materialized view another thread still plans [view=" + view
                            + ", waitMillis=" + TimeUnit.NANOSECONDS.toMillis(PLAN_WAIT_NANOS) + ']', -1);
                }
                planEnded.awaitNanos(Math.min(leftNanos, PLAN_POLL_NANOS));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CdbException("interrupted waiting for the plan of a materialized view [view=" + view + ']',
                        e);
            } finally {
                lock.unlock();
            }
        }
    }

    private ViewState state(final String view) {
        lock.lock();
        try {
            final ViewState state = states.get(TableState.key(view));
            if (state == null) {
                throw new CdbException("cannot find materialized view [view=" + view + ']', -1);
            }
            return state;
        } finally {
            lock.unlock();
        }
    }

    private void store(final ViewState state) {
        try {
            write(state);
        } catch (final UnwrittenException e) {
            throw new CdbException("cannot write view state [view=" + state.def.name() + ", dir=" + state.dir + ']', e);
        }
    }

    private void tellDirty(final String view) {
        final Listener listener = listenerOrNull;
        if (listener != null) {
            listener.dirty(view);
        }
    }

    // by key; 0 for a table that did not open, whose commits nothing reads
    private Map<String, Long> txns(final ViewState state, final ToLongFunction<TableState> txn) {
        final Map<String, Long> txns = new HashMap<>();
        for (final String input : state.inputKeys()) {
            final TableState table = tables.get(input);
            txns.put(input, table == null ? 0L : txn.applyAsLong(table));
        }
        return txns;
    }

    // the state file is replaced only when what it holds changed. One that is kept is not: the folder says that it
    // lacks what changed, so that no later open takes it as the view's state
    private void write(final ViewState state) throws UnwrittenException {
        synchronized (state.fileLock) {
            final long version;
            final ViewFiles.Stored stored;
            lock.lock();
            try {
                version = state.version();
                if (version <= state.storedVersion) {
                    return;
                }
                stored = state.stored();
            } finally {
                lock.unlock();
            }
            try {
                if (state.fileKept) {
                    if (!state.missed) {
                        ViewFiles.markMissed(state.dir);
                        state.missed = true;
                    }
                    state.storedVersion = version;
                    return;
                }
                final String text = ViewFiles.encode(stored);
                if (!text.equals(state.storedText)) {
                    // a failed force leaves unknown what the file holds
                    state.storedText = null;
                    ViewFiles.write(state.dir, text);
                    state.storedText = text;
                }
                if (state.missed) {
                    // after the file it speaks of: a power cut between them leaves the view to be repaired again
                    ViewFiles.clearMissed(state.dir);
                    state.missed = false;
                }
            } catch (final IOException e) {
                throw new UnwrittenException(state, e);
            }
            state.storedVersion = version;
            state.holdsUndone = false;
        }
    }

    /**
     * What a view has yet to store: {@code own} in the view's time, {@code input} by input table in that table's time,
     * and {@code removed}, the input ranges whose rows are gone. {@code version} moves with every change of it.
     */
    public record Dirty(long version, TimeSpans own, Map<String, TimeSpans> input, Map<String, TimeSpans> removed) {
    }

    /** Why a view cannot be refreshed. */
    public enum Invalidity {

        /** Its query plans no more, or no longer to the view's columns: it is valid again once it does. */
        NOT_PLANNED("not-planned"),
        /** What it has yet to store could not be read: a full refresh makes it valid again. */
        STATE_UNREADABLE("state-unreadable");

        // in every view's state file: never changed
        final String stored;

        Invalidity(final String stored) {
            this.stored = stored;
        }

        static Invalidity ofOrNull(final String storedOrNull) {
            if (storedOrNull == null) {
                return null;
            }
            for (final Invalidity invalidity : values()) {
                if (invalidity.stored.equals(storedOrNull)) {
                    return invalidity;
                }
            }
            throw new CdbException("refuse view state of unknown invalidity [invalidity=" + storedOrNull + ']', -1);
        }
    }

    /** Told of changes with no lock of {@link Views} held, on the thread that made the change; must not block. */
    public interface Listener {
        /** The columns of an input of {@code view} can have changed, and its query plan no more, or again. */
        void columnsChanged(String view);

        /** An input of {@code view} changed. */
        void dirty(String view);

        /** A read asks for {@code output} of {@code view} to be stored. */
        void requested(String view, TimeSpans output);
    }

    /**
     * What reads ({@code read}) or refreshes of a view computed. As {@link #record} takes it, one of them, at
     * {@code atMicros}; in a {@link Status}, all of the minute from {@code atMicros}: {@code refreshes} of them, or
     * {@code reads}, the other 0.
     */
    public record Sample(long atMicros, boolean read, long buckets, long rows, long nanos, long refreshes, long reads) {

        /** One read or one refresh. */
        public Sample(
                final long atMicros,
                final boolean read,
                final long buckets,
                final long rows,
                final long nanos
        ) {
            this(atMicros, read, buckets, rows, nanos, read ? 0L : 1L, read ? 1L : 0L);
        }
    }

    /**
     * A view's state ({@code valid}, {@code filling} while some of its own time was never stored or was dropped,
     * whether or not it can be stored, or {@code invalid}, with its {@code invalidityOrNull}, else null), what it has
     * yet to store and since when, and by
     * input table the last transaction there is and the last one its rows reflect. {@code reason} says why an invalid
     * view is, or why a valid one's result is not stored; null for neither.
     *
     * <p>Nothing dirty: every span of {@code dirty} is empty and {@code oldestDirtyMicros} is {@code Long.MIN_VALUE}.
     * Never refreshed: {@code lastRefreshMicros} and {@code lastRefreshNanos} are 0. An input whose
     * {@code reflectedTxn} is 0 has no transaction in the view's rows; transactions count from 1.
     */
    public record Status(
            TableDef def,
            String state,
            Invalidity invalidityOrNull,
            String reason,
            Dirty dirty,
            long oldestDirtyMicros,
            Map<String, Long> inputTxn,
            Map<String, Long> reflectedTxn,
            long lastRefreshMicros,
            long lastRefreshNanos,
            List<Sample> samples
    ) {
    }

    /** A view's state could not be written. The table being checkpointed is as it was, and a later one tries again. */
    static final class UnwrittenException extends IOException {

        @Serial
        private static final long serialVersionUID = 1L;

        private UnwrittenException(final ViewState state, final IOException cause) {
            super("cannot write view state [view=" + state.def.name() + ", dir=" + state.dir + ']', cause);
        }
    }

    // what to do to a view's state, with the lock held
    private interface Change {
        void apply(ViewState state);
    }
}
