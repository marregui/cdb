package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.marregui.cdb.internal.store.files.ViewFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

/**
 * What one materialised view has yet to store. Every method and field, but the final ones and those of the state file,
 * is used under the lock of {@link Views}; nothing here does IO or takes a lock.
 */
final class ViewState {

    /** {@link #dirtySinceMicros} of a view with nothing to store. */
    static final long CLEAN = Long.MIN_VALUE;
    /** The one-minute samples kept of each kind: an hour of them, the longest a panel of the view shows. */
    static final int MAX_SAMPLES = 60;
    /**
     * The most spans a set of them to compute keeps: past it the two nearest join, with the time between. Not measured;
     * it holds 1,024 days apart from each other, and bounds the work each commit of an input does. Joined spans only
     * cost a computation too many. Spans whose rows are gone are never joined: the rows between them would no longer
     * be computed.
     */
    static final int MAX_SPANS = 1_024;
    private static final long MINUTE_MICROS = 60_000_000L;

    final TableDef def;
    final Path dir;
    /** Held over the write of the state file, so an older state never replaces a newer one. */
    final Object fileLock = new Object();
    final String key;

    private final Map<String, Input> inputs = new LinkedHashMap<>();
    private final Sample[] reads = new Sample[MAX_SAMPLES];
    private final Sample[] refreshes = new Sample[MAX_SAMPLES];

    /** Whether the state file could not be read and is left as it is. Guarded by {@link #fileLock}. */
    boolean fileKept;
    /** Whether the folder says that the state file lacks changes. Guarded by {@link #fileLock}. */
    boolean missed;
    /** The text of the state file, null when there is none or it is not known. Guarded by {@link #fileLock}. */
    String storedText;
    /** The version {@link #storedText} was made of. Guarded by {@link #fileLock}. */
    long storedVersion = -1L;
    /**
     * Whether the file may still hold changes of transactions a power cut undid. Written by the open and by each thread
     * that stores the state, read by every commit of a table the view reads.
     */
    volatile boolean holdsUndone;

    // the changes of its inputs' columns it was told of so far, those its query was last planned after, and those the
    // plan under way began after
    private long columnChanges;
    private long columnChangesPlanned;
    private long columnChangesPlanning;
    // set once, as the view is added
    private long created;
    // never without a reason, which can stand alone
    private Views.Invalidity invalidityOrNull;
    private long lastRefreshMicros;
    private long lastRefreshNanos;
    // when the marks since the last begin, and those before it, started
    private long newSinceMicros = CLEAN;
    private long oldSinceMicros = CLEAN;
    private TimeSpans ownNew = TimeSpans.NONE;
    private TimeSpans ownOld = TimeSpans.NONE;
    // the number of the last mark in ownOld, of those ownSeq counts
    private long ownOldSeq;
    private long ownSeq;
    // the columns of each input as the query was last planned under them, and as the plan under way is, null when none
    // is: every view is planned once after it is added, as nothing tells it of a change made while it was
    private Map<String, List<ColumnDef>> plannedUnder = Map.of();
    private Map<String, List<ColumnDef>> planningUnderOrNull;
    private String reasonOrNull;
    private long version;

    ViewState(final TableDef def, final Path dir) {
        this.def = def;
        this.dir = dir;
        this.key = TableState.key(def.name());
        for (final ViewInput input : def.view().inputs()) {
            inputs.putIfAbsent(TableState.key(input.table()), new Input(input.table()));
        }
    }

    /**
     * Separates what is marked from here on from what a refresh that starts now reads; {@code txns} by input key.
     * Returns the number of the last mark of the view's own ranges.
     */
    long begin(final Map<String, Long> txns) {
        for (final Map.Entry<String, Input> entry : inputs.entrySet()) {
            entry.getValue().seal(txns.get(entry.getKey()));
        }
        if (!ownNew.isEmpty()) {
            ownOld = join(ownOld, ownNew);
            ownOldSeq = ownSeq;
            ownNew = TimeSpans.NONE;
        }
        if (oldSinceMicros == CLEAN) {
            oldSinceMicros = newSinceMicros;
        }
        newSinceMicros = CLEAN;
        return ownSeq;
    }

    /** Transaction {@code txn} takes the rows of {@code spans} away, or brings them {@code back}. */
    void change(final String table, final TimeSpans spans, final boolean back, final long txn) {
        final Input input = inputs.get(table);
        final ViewFiles.Change last = input.changes.isEmpty() ? null : input.changes.getLast();
        if (last != null && last.txn() == txn && last.back() == back) {
            input.changes.set(input.changes.size() - 1, new ViewFiles.Change(txn, back, last.spans().union(spans)));
        } else {
            input.changes.add(new ViewFiles.Change(txn, back, spans));
        }
        version++;
    }

    void cleared(
            final TimeSpans ownOutput,
            final Map<String, TimeSpans> coveredInput,
            final Map<String, Long> upToTxn,
            final long nowMicros
    ) {
        final Map<String, TimeSpans> covered = byKey(coveredInput);
        final Map<String, Long> read = byKey(upToTxn);
        if (ownOldSeq <= read.getOrDefault(key, Long.MAX_VALUE)) {
            ownOld = ownOld.minus(ownOutput);
        }
        boolean oldLeft = !ownOld.isEmpty();
        for (final Map.Entry<String, Long> upTo : read.entrySet()) {
            final Input input = inputs.get(upTo.getKey());
            if (input != null) {
                input.clear(covered.getOrDefault(upTo.getKey(), TimeSpans.NONE), upTo.getValue());
                input.readTxn = Math.max(input.readTxn, upTo.getValue());
                if (ownOld.isEmpty() && input.old.isEmpty()) {
                    input.reflectedTxn = Math.max(input.reflectedTxn, upTo.getValue());
                }
            }
        }
        boolean newLeft = !ownNew.isEmpty();
        for (final Input input : inputs.values()) {
            oldLeft |= !input.old.isEmpty();
            newLeft |= !input.recent.isEmpty() || !input.last.isEmpty() || !input.unread.isEmpty();
        }
        if (!oldLeft) {
            oldSinceMicros = CLEAN;
        }
        if (!newLeft) {
            newSinceMicros = CLEAN;
        } else if (newSinceMicros == CLEAN) {
            newSinceMicros = nowMicros;
        }
        version++;
    }

    void columnsChanged() {
        columnChanges++;
    }

    /** The number the view got when it was added, which no other view of the open store has or had. */
    long created() {
        return created;
    }

    void created(final long number) {
        created = number;
    }

    /** What there is to store; {@code loggedTxns} by input key, as rows brought back count once their commit holds. */
    Views.Dirty dirty(final Map<String, Long> loggedTxns) {
        final Map<String, TimeSpans> written = new LinkedHashMap<>();
        final Map<String, TimeSpans> removed = new LinkedHashMap<>();
        for (final Map.Entry<String, Input> entry : inputs.entrySet()) {
            final Input input = entry.getValue();
            final TimeSpans toRead = input.written();
            if (!toRead.isEmpty()) {
                written.put(input.table, toRead);
            }
            final TimeSpans gone = input.removed(loggedTxns.get(entry.getKey()));
            if (!gone.isEmpty()) {
                removed.put(input.table, gone);
            }
        }
        return new Views.Dirty(version, own(), written, removed);
    }

    /** When what is still to be stored was first marked, {@link #CLEAN} for nothing. */
    long dirtySinceMicros() {
        return oldSinceMicros != CLEAN ? oldSinceMicros : newSinceMicros;
    }

    /** The keys of the tables the view reads. */
    List<String> inputKeys() {
        return List.copyOf(inputs.keySet());
    }

    void invalid(final Views.Invalidity invalidity, final String reason) {
        invalidityOrNull = invalidity;
        reasonOrNull = reason;
        version++;
    }

    /** Why the view cannot be refreshed, null for one that can. */
    Views.Invalidity invalidityOrNull() {
        return invalidityOrNull;
    }

    /** Whether a thread plans the query again now. */
    boolean isBeingPlanned() {
        return planningUnderOrNull != null;
    }

    /** Whether there is no time to compute; rows may still be gone. */
    boolean isClean() {
        boolean clean = own().isEmpty();
        for (final Input input : inputs.values()) {
            clean &= input.written().isEmpty();
        }
        return clean;
    }

    /**
     * Whether columns of an input changed since the query was planned, so that the state may no longer hold: it was
     * told so, or {@code columns}, those of each input now, are not the same lists. Told alone, it lacks a change that
     * can be read already, one before it was added, and the second of two told of before either could be read; the
     * lists alone, a change that cannot be read yet.
     */
    boolean isUnplanned(final Map<String, List<ColumnDef>> columns) {
        if (columnChanges != columnChangesPlanned) {
            return true;
        }
        for (final Map.Entry<String, List<ColumnDef>> input : columns.entrySet()) {
            // the same list, not an equal one: a list is immutable and a change of columns replaces it whole, so one
            // that brings back earlier columns shows too. A list copied without a change costs one plan more
            if (input.getValue() != plannedUnder.get(input.getKey())) {
                return true;
            }
        }
        return false;
    }

    long lastRefreshMicros() {
        return lastRefreshMicros;
    }

    long lastRefreshNanos() {
        return lastRefreshNanos;
    }

    /**
     * Takes {@code stored} as what there is to store: every mark of it one that the next refresh reads. Refused, with
     * nothing taken, for a kind of invalid view this store does not know.
     */
    void load(final ViewFiles.Stored stored, final long nowMicros) {
        invalidityOrNull = Views.Invalidity.ofOrNull(stored.invalidityOrNull());
        for (final Map.Entry<String, ViewFiles.Input> entry : stored.inputs().entrySet()) {
            final Input input = inputs.get(TableState.key(entry.getKey()));
            if (input != null) {
                input.old = entry.getValue().written();
                input.removed = entry.getValue().removed();
                input.changes.addAll(entry.getValue().changes());
                input.readTxn = entry.getValue().readTxn();
                input.reflectedTxn = entry.getValue().reflectedTxn();
            }
        }
        ownOld = stored.own();
        reasonOrNull = stored.reasonOrNull();
        lastRefreshMicros = stored.lastRefreshMicros();
        lastRefreshNanos = stored.lastRefreshNanos();
        oldSinceMicros = isClean() ? CLEAN : nowMicros;
        version++;
    }

    /**
     * The table {@code table} was lost and is made again, its transactions numbered from the start: the stored rows
     * reflect none of its own, so all of it is to be read. What was gone of the lost table stays gone, as the view may
     * hold the last output of it.
     */
    void madeAgain(final String table, final long nowMicros) {
        final Input input = inputs.get(table);
        input.restore(TimeSpans.NONE, input.removed(Long.MAX_VALUE));
        input.readTxn = 0L;
        input.reflectedTxn = 0L;
        input.unread = TimeSpans.ALL;
        marked(nowMicros);
    }

    void markInput(final String table, final TimeSpans spans, final long txn, final long nowMicros) {
        inputs.get(table).mark(spans, txn);
        marked(nowMicros);
    }

    void markOwn(final TimeSpans output, final long nowMicros) {
        ownNew = join(ownNew, output);
        ownSeq++;
        marked(nowMicros);
    }

    TimeSpans own() {
        return join(ownOld, ownNew);
    }

    /** Ends the plan under way, {@code done} when the state says what it found; a later change is still to plan. */
    void planEnded(final boolean done) {
        if (done) {
            columnChangesPlanned = columnChangesPlanning;
            plannedUnder = planningUnderOrNull;
        }
        planningUnderOrNull = null;
    }

    /** Begins a plan of the query; {@code columns} are those of each input, read before it. */
    void planStarted(final Map<String, List<ColumnDef>> columns) {
        columnChangesPlanning = columnChanges;
        planningUnderOrNull = columns;
    }

    /** Whether any row of {@code table} can change all of the view's output, so that a row taken away does too. */
    boolean readsWhole(final String table) {
        return def.view().inputs().stream().anyMatch(input -> input.mapping() == ViewMapping.FULL
                && TableState.key(input.table()).equals(table));
    }

    String reasonOrNull() {
        return reasonOrNull;
    }

    void record(final Views.Sample sample) {
        final long minute = Math.floorDiv(sample.atMicros(), MINUTE_MICROS);
        final Sample[] ring = sample.read() ? reads : refreshes;
        final int slot = (int) Math.floorMod(minute, (long) MAX_SAMPLES);
        final Sample before = ring[slot];
        final long atMicros = minute * MINUTE_MICROS;
        ring[slot] = before == null || before.atMicros != atMicros
                ? new Sample(atMicros, sample.buckets(), sample.rows(), sample.nanos(), 1L)
                : new Sample(atMicros, before.buckets + sample.buckets(), before.rows + sample.rows(),
                        before.nanos + sample.nanos(), before.count + 1L);
        if (!sample.read()) {
            lastRefreshMicros = sample.atMicros();
            lastRefreshNanos = sample.nanos();
        }
    }

    /**
     * The table was recovered as of {@code txn}: a change of its rows after it never held, and stored rows computed
     * from a later one, be it one range of them, hold commits a power cut lost, which this cannot tell the range of.
     */
    void recovered(final String table, final long txn, final long nowMicros) {
        final Input input = inputs.get(table);
        for (final ViewFiles.Change change : List.copyOf(input.changes)) {
            if (change.txn() > txn) {
                retract(table, change.txn(), nowMicros);
            }
        }
        settle(table, txn);
        if (input.readTxn > txn) {
            input.readTxn = txn;
            input.reflectedTxn = Math.min(input.reflectedTxn, txn);
            input.unread = TimeSpans.ALL;
            marked(nowMicros);
        }
    }

    Map<String, Long> reflectedTxns() {
        final Map<String, Long> txns = new LinkedHashMap<>();
        inputs.values().forEach(input -> txns.put(input.table, input.reflectedTxn));
        return txns;
    }

    /** The rows of {@code spans} that transaction {@code txn} brought back are gone with it: they are as before. */
    void removeAgain(final String table, final TimeSpans spans, final long txn) {
        TimeSpans back = TimeSpans.NONE;
        TimeSpans gone = inputs.get(table).removed;
        for (final ViewFiles.Change change : inputs.get(table).changes) {
            // a partition comes back whole, and only the time of the rows it had was gone
            back = change.back() ? back.union(gone.intersect(change.spans())) : back.minus(change.spans());
            gone = after(gone, change);
        }
        final TimeSpans again = back.intersect(spans);
        if (!again.isEmpty()) {
            change(table, again, false, txn);
        }
    }

    /** What is gone of {@code table}, that a commit not logged yet brings back left out. */
    TimeSpans removed(final String table) {
        return inputs.get(table).removed(Long.MAX_VALUE);
    }

    /** What is gone of {@code table} as of its transaction {@code txn}, not before its last checkpoint's. */
    TimeSpans removedAsOf(final String table, final long txn) {
        TimeSpans gone = inputs.get(table).removed;
        for (final ViewFiles.Change change : inputs.get(table).changes) {
            if (change.txn() <= txn) {
                gone = after(gone, change);
            }
        }
        return gone;
    }

    /**
     * Takes the view as one whose state is known again: {@code removed}, by input table, is what is gone apart from
     * what later transactions changed, and all of it is to be stored but {@code kept}, the output of what is gone.
     */
    void repaired(final TimeSpans kept, final Map<String, TimeSpans> removed, final long nowMicros) {
        for (final Map.Entry<String, TimeSpans> gone : byKey(removed).entrySet()) {
            final Input input = inputs.get(gone.getKey());
            input.removed = input.removed.union(gone.getValue());
        }
        invalidityOrNull = null;
        reasonOrNull = null;
        ownOld = ownOld.minus(kept);
        ownNew = TimeSpans.ALL.minus(kept);
        ownSeq++;
        marked(nowMicros);
    }

    void restore(final Views.Dirty state, final long nowMicros) {
        for (final Map.Entry<String, Input> entry : inputs.entrySet()) {
            entry.getValue().restore(byKey(state.input()).getOrDefault(entry.getKey(), TimeSpans.NONE),
                    byKey(state.removed()).getOrDefault(entry.getKey(), TimeSpans.NONE));
        }
        ownOld = state.own();
        ownNew = TimeSpans.NONE;
        newSinceMicros = CLEAN;
        oldSinceMicros = isClean() ? CLEAN : nowMicros;
        version++;
    }

    /** Transaction {@code txn} failed: the rows it took away or brought back are where they were. */
    void retract(final String table, final long txn, final long nowMicros) {
        final Input input = inputs.get(table);
        for (final ViewFiles.Change change : List.copyOf(input.changes)) {
            if (change.txn() == txn) {
                input.changes.remove(change);
                input.unread = join(input.unread, change.spans());
                marked(nowMicros);
            }
        }
        if (input.lastTxn == txn) {
            // no refresh can read a transaction that failed, so its number would keep these marks
            input.unread = join(input.unread, input.last);
            input.last = TimeSpans.NONE;
            input.lastTxn = Long.MIN_VALUE;
            version++;
        }
    }

    /** The last hour's samples, in time order. */
    List<Views.Sample> samples() {
        long newest = Long.MIN_VALUE;
        for (int i = 0; i < MAX_SAMPLES; i++) {
            newest = Math.max(newest, Math.max(reads[i] == null ? Long.MIN_VALUE : reads[i].atMicros,
                    refreshes[i] == null ? Long.MIN_VALUE : refreshes[i].atMicros));
        }
        final List<Views.Sample> samples = new ArrayList<>();
        for (int i = 0; i < MAX_SAMPLES; i++) {
            add(samples, reads[i], true, newest);
            add(samples, refreshes[i], false, newest);
        }
        samples.sort(Comparator.comparingLong(Views.Sample::atMicros).thenComparing(Views.Sample::read));
        return samples;
    }

    /** Takes the changes that the table's checkpoint of {@code txn} holds as done: no power cut undoes them. */
    void settle(final String table, final long txn) {
        final Input input = inputs.get(table);
        while (!input.changes.isEmpty() && input.changes.getFirst().txn() <= txn) {
            input.removed = after(input.removed, input.changes.removeFirst());
        }
    }

    ViewFiles.Stored stored() {
        final Map<String, ViewFiles.Input> stored = new LinkedHashMap<>();
        for (final Input input : inputs.values()) {
            stored.put(input.table, new ViewFiles.Input(input.reflectedTxn, input.readTxn, input.written(),
                    input.removed, List.copyOf(input.changes)));
        }
        return new ViewFiles.Stored(own(), stored, lastRefreshMicros, lastRefreshNanos,
                invalidityOrNull == null ? null : invalidityOrNull.stored, reasonOrNull);
    }

    /** Makes the view one that can be refreshed. */
    void valid() {
        invalidityOrNull = null;
        reasonOrNull = null;
        version++;
    }

    long version() {
        return version;
    }

    private static void add(final List<Views.Sample> samples, final Sample sample, final boolean read,
            final long newest) {
        if (sample != null && newest - sample.atMicros < MAX_SAMPLES * MINUTE_MICROS) {
            samples.add(new Views.Sample(sample.atMicros, read, sample.buckets, sample.rows, sample.nanos,
                    read ? 0L : sample.count, read ? sample.count : 0L));
        }
    }

    // what is gone once change is made to a table of which removed is gone
    private static TimeSpans after(final TimeSpans removed, final ViewFiles.Change change) {
        return change.back() ? removed.minus(change.spans()) : removed.union(change.spans());
    }

    private static <V> Map<String, V> byKey(final Map<String, V> byTable) {
        final Map<String, V> byKey = new LinkedHashMap<>();
        byTable.forEach((table, value) -> byKey.put(TableState.key(table), value));
        return byKey;
    }

    private static TimeSpans join(final TimeSpans a, final TimeSpans b) {
        return a.union(b).coalesced(MAX_SPANS);
    }

    private void marked(final long nowMicros) {
        if (newSinceMicros == CLEAN) {
            newSinceMicros = nowMicros;
        }
        version++;
    }

    /**
     * The marks of one table the view reads, in three sets by age, each with the last transaction that marked it: those
     * a refresh under way read ({@link #old}), those since it began, and those of the last transaction alone, which is
     * marked before it holds, so the others are all of transactions a refresh that begins now can read. Those of a
     * transaction that failed are kept apart ({@link #unread}), for the next refresh to read whatever its number is.
     */
    private final class Input {
        private final List<ViewFiles.Change> changes = new ArrayList<>();
        private final String table;
        private TimeSpans last = TimeSpans.NONE;
        private long lastTxn = Long.MIN_VALUE;
        private TimeSpans old = TimeSpans.NONE;
        private long oldTxn = Long.MIN_VALUE;
        // the last transaction any stored row was computed from: past reflectedTxn while a part is yet to store
        private long readTxn;
        private TimeSpans recent = TimeSpans.NONE;
        private long recentTxn = Long.MIN_VALUE;
        private long reflectedTxn;
        private TimeSpans removed = TimeSpans.NONE;
        private TimeSpans unread = TimeSpans.NONE;

        Input(final String table) {
            this.table = table;
        }

        void clear(final TimeSpans covered, final long upToTxn) {
            if (oldTxn <= upToTxn) {
                old = old.minus(covered);
            }
            if (recentTxn <= upToTxn) {
                recent = recent.minus(covered);
            }
            if (lastTxn <= upToTxn) {
                last = last.minus(covered);
            }
        }

        void mark(final TimeSpans spans, final long txn) {
            if (txn != lastTxn) {
                recent = join(recent, last);
                recentTxn = Math.max(recentTxn, lastTxn);
                last = TimeSpans.NONE;
                lastTxn = txn;
            }
            last = join(last, spans);
        }

        TimeSpans removed(final long loggedTxn) {
            TimeSpans gone = removed;
            for (final ViewFiles.Change change : changes) {
                if (!change.back() || change.txn() <= loggedTxn) {
                    gone = after(gone, change);
                }
            }
            return gone;
        }

        void restore(final TimeSpans toRead, final TimeSpans gone) {
            changes.clear();
            last = TimeSpans.NONE;
            lastTxn = Long.MIN_VALUE;
            old = toRead;
            oldTxn = Long.MIN_VALUE;
            recent = TimeSpans.NONE;
            recentTxn = Long.MIN_VALUE;
            removed = gone;
            unread = TimeSpans.NONE;
        }

        void seal(final long loggedTxn) {
            old = join(join(old, recent), unread);
            oldTxn = Math.max(oldTxn, recentTxn);
            recent = TimeSpans.NONE;
            recentTxn = Long.MIN_VALUE;
            unread = TimeSpans.NONE;
            if (lastTxn <= loggedTxn) {
                old = join(old, last);
                oldTxn = Math.max(oldTxn, lastTxn);
                last = TimeSpans.NONE;
                lastTxn = Long.MIN_VALUE;
            }
        }

        TimeSpans written() {
            return join(join(join(old, recent), last), unread);
        }
    }

    // samples being added up: the minute they started, the sums so far and how many they are of
    private record Sample(long atMicros, long buckets, long rows, long nanos, long count) {
    }
}
