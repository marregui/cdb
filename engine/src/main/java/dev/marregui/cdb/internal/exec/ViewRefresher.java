package dev.marregui.cdb.internal.exec;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

/**
 * Refreshes a store's materialised views on one thread, {@code cdb-view-refresher-<name>}, each when its refresh
 * policy says and when a read asks. It also plans again the views that read a table an appender gave a column. Whoever
 * opens the store starts it, and closes it before the store. A refresh or a plan that fails is logged and tried again,
 * each time later; what it had to compute stays to be computed, and a read plans the view itself, so a read is never
 * wrong for it.
 */
public final class ViewRefresher implements AutoCloseable, Views.Listener {

    // how long a change waits for those that follow it, so a burst is one refresh: not measured, a refresh writes a new
    // version of each partition it touches, and 100 ms is not seen by a person waiting for it
    static final long BURST_NANOS = TimeUnit.MILLISECONDS.toNanos(100L);
    // the first wait after a failure, doubled by each that follows up to the longest: not measured, the cause is mostly
    // memory another query holds, back within seconds, or a disk, which is not
    static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(1L);
    // the longest it sleeps with nothing due: a policy's time is read by the wall clock, which can be set
    private static final long IDLE_PARK_NANOS = TimeUnit.SECONDS.toNanos(1L);
    // twice the second a refresh waits for its table's writer, the longest it does not look at the cancel: one longer
    // in a commit holds that writer, for which the store's own close, next, waits as long as for any other, this time
    // taken off
    private static final long JOIN_MILLIS = 2_000L;
    private static final System.Logger LOG = System.getLogger(ViewRefresher.class.getName());
    // the longest wait after a failure, for a cause that stays: not measured, as the first
    private static final long RETRY_MAX_NANOS = TimeUnit.SECONDS.toNanos(60L);

    // stops the query of a refresh that runs as the refresher closes
    private final CdbCancel cancel = new CdbCancel();
    // the views told of since they were last refreshed; added by the threads that commit, removed by this one
    private final Set<String> changed = ConcurrentHashMap.newKeySet();
    // the views to plan again; added by the threads that commit, removed by this one
    private final Set<String> unplanned = ConcurrentHashMap.newKeySet();
    // the refreshes asked for by reads: united by the threads that read, taken by this one. A view has one entry
    private final Map<String, TimeSpans> requests = new ConcurrentHashMap<>();
    // the views whose last plan failed, each until one does not; of the refresher's thread alone
    private final Map<String, FailedPlan> failedPlans = new HashMap<>();
    // of the refresher's thread alone
    private final Map<String, Schedule> schedules = new HashMap<>();
    private final Store store;
    private final Thread thread;

    // the current time, a test's own when it sets one before start
    @TestOnly
    LongSupplier clockMicros = () -> ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
    // what is logged of a failure, from the text made of it, a test's own when it sets one before start
    @TestOnly
    UnaryOperator<String> message = UnaryOperator.identity();
    // plans a view again if its inputs' columns changed, a test's own when it sets one before start
    @TestOnly
    Consumer<String> planner;
    // lists the views a pass looks at, a test's own when it sets one before start
    @TestOnly
    Supplier<List<Views.Status>> statuses;

    // written by any thread that tells it of work, before it unparks the refresher's, which clears it before it looks
    // for the work and reads it before it parks
    private volatile boolean signalled;
    // written by the closing thread, before it unparks the refresher's, which reads it
    private volatile boolean stopped;

    /** The refresher of {@code store}, not started; {@code name} names its thread. */
    public ViewRefresher(final Store store, final String name) {
        this.store = store;
        this.planner = view -> ViewRunner.planChanged(view, store);
        this.statuses = store.views()::statuses;
        this.thread = Thread.ofPlatform().daemon().name("cdb-view-refresher-" + name).unstarted(this::run);
    }

    /** Stops the refresh that runs, and waits for the thread to end. */
    @Override
    public void close() {
        store.views().listen(null);
        stopped = true;
        cancel.cancel();
        LockSupport.unpark(thread);
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(JOIN_MILLIS);
        boolean interrupted = false;
        long leftNanos = deadlineNanos - System.nanoTime();
        while (thread.isAlive() && leftNanos > 0L) {
            try {
                TimeUnit.NANOSECONDS.timedJoin(thread, leftNanos);
            } catch (final InterruptedException _) {
                // the store closes next, and a refresh must not write to it then
                interrupted = true;
            }
            leftNanos = deadlineNanos - System.nanoTime();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) {
            LOG.log(System.Logger.Level.WARNING, "view refresher still runs after its close [thread=" + thread.getName()
                    + ", waitMillis=" + JOIN_MILLIS + ']');
        }
    }

    @Override
    public void columnsChanged(final String view) {
        unplanned.add(view);
        signal();
    }

    @Override
    public void dirty(final String view) {
        if (changed.add(view)) {
            signal();
        }
    }

    @Override
    public void requested(final String view, final TimeSpans output) {
        requests.merge(view, output, TimeSpans::union);
        signal();
    }

    /**
     * Plans every view again, as a base table can have changed while no refresher ran, starts the thread, and has the
     * store's views tell it of changes.
     */
    public void start() {
        ViewRunner.revalidateAll(store);
        store.views().listen(this);
        thread.start();
    }

    // how long the next try waits after a failure that followed `failures` others in a row
    private static long retryNanos(final int failures) {
        return Math.min(RETRY_MAX_NANOS, RETRY_NANOS << Math.min(failures, 6));
    }

    // the dirty buckets whose end and the delay have passed, and those no input holds a row of: they are stored as they
    // are, and a row that comes marks its own again. The schedule keeps when the next one's have
    private TimeSpans closed(final Views.Status status, final Schedule schedule, final TimeSpans dirty) {
        if (ViewSpans.isStoredWhole(status.def().view())) {
            // it has no bucket to close: a change of its inputs tells of it
            schedule.closeDueMicros = Long.MAX_VALUE;
            return dirty;
        }
        final long delayMicros = schedule.policy.micros();
        final long beforeMicros = clockMicros.getAsLong() - delayMicros;
        final long openMicros = ViewRunner.aligned(status.def().view(), TimeSpans.of(beforeMicros, beforeMicros))
                .fromMicros()[0];
        if (openMicros == Long.MIN_VALUE) {
            // no bucket ends: its unit is none there is
            schedule.closeDueMicros = Long.MAX_VALUE;
            return TimeSpans.NONE;
        }
        final TimeSpans open = dirty.intersect(TimeSpans.of(openMicros, Long.MAX_VALUE))
                .intersect(ViewReads.held(status.def().view().inputs(), store));
        long closeDueMicros = Long.MAX_VALUE;
        if (!open.isEmpty()) {
            final long first = open.fromMicros()[0];
            final long end = ViewRunner.aligned(status.def().view(), TimeSpans.of(first, first)).toMicros()[0];
            closeDueMicros = end >= Long.MAX_VALUE - 1L - delayMicros ? Long.MAX_VALUE : end + 1L + delayMicros;
        }
        schedule.closeDueMicros = closeDueMicros;
        return dirty.minus(open);
    }

    // logs t after what failed, whose last key is of value; a log that fails as well, as with no memory left to make
    // its text, says nothing
    private void failed(final String what, final String value, final Throwable t) {
        try {
            LOG.log(System.Logger.Level.WARNING, message.apply(what + value + ']'), t);
        } catch (final Throwable _) {
            // there is no other place to tell it
        }
    }

    // refreshes what is due; returns the nanoseconds until the next is
    private long pass() {
        long waitNanos = plan();
        for (final Views.Status status : statuses.get()) {
            final String view = status.def().name();
            if (stopped) {
                return 0L;
            }
            if (status.invalidityOrNull() != null || ViewRunner.lacksUnit(status.def().view())) {
                // what it is to compute stays marked, and is due again once its query plans; without a unit, never
                schedules.remove(view);
                requests.remove(view);
                changed.remove(view);
                continue;
            }
            try {
                waitNanos = Math.min(waitNanos, visit(status));
            } catch (final Throwable t) {
                // an Error too, that of the log of a failure among them: it is not the other views'
                failed("failed to look at a materialized view, will try again [view=", view, t);
                final Schedule schedule = schedules.get(view);
                if (schedule != null) {
                    schedule.failed();
                }
                waitNanos = Math.min(waitNanos, RETRY_NANOS);
            }
        }
        // by the views there are now: one made since the pass began can have been read already
        schedules.keySet().removeIf(view -> store.views().created(view) == 0L);
        for (final String view : requests.keySet()) {
            // at once with a read of the view made again under the name
            requests.computeIfPresent(view, (name, spans) -> store.views().created(name) == 0L ? null : spans);
        }
        changed.removeIf(view -> store.views().created(view) == 0L);
        return waitNanos;
    }

    // waits before the next try, whatever signals of work come: each would fail at once and be logged
    private void pause() {
        final long untilNanos = System.nanoTime() + RETRY_NANOS;
        long leftNanos = RETRY_NANOS;
        while (!stopped && leftNanos > 0L) {
            LockSupport.parkNanos(this, leftNanos);
            leftNanos = untilNanos - System.nanoTime();
        }
    }

    // plans again the views told of, but for one that failed and whose wait is not over, whatever signals of work come:
    // it would fail at once and be logged; returns the nanoseconds until the next of those is tried
    private long plan() {
        long waitNanos = IDLE_PARK_NANOS;
        for (final String view : List.copyOf(unplanned)) {
            if (stopped) {
                break;
            }
            final long created = store.views().created(view);
            final FailedPlan last = failedPlans.get(view);
            // one of a view made again under the name says nothing of this one
            final boolean failedBefore = last != null && last.created == created;
            if (failedBefore) {
                final long leftNanos = last.dueNanos - System.nanoTime();
                if (leftNanos > 0L) {
                    waitNanos = Math.min(waitNanos, leftNanos);
                    continue;
                }
            }
            // before the plan: a column that comes from here on tells of itself again
            unplanned.remove(view);
            try {
                // another thread can be planning it: the close ends the wait
                ScopedValue.where(Store.READ_CANCEL, cancel).run(() -> planner.accept(view));
                failedPlans.remove(view);
            } catch (final Throwable t) {
                if (stopped && t instanceof final CdbException refused && refused.isCancellation()) {
                    break;
                }
                unplanned.add(view);
                final int failures = failedBefore ? last.failures : 0;
                final long retryNanos = retryNanos(failures);
                failedPlans.put(view, new FailedPlan(created, failures + 1, System.nanoTime() + retryNanos));
                failed("failed to plan a materialized view again, will try again [view=", view, t);
                waitNanos = Math.min(waitNanos, retryNanos);
            }
        }
        return waitNanos;
    }

    private void refresh(final String view, final TimeSpans output) {
        ScopedValue.where(Store.READ_CANCEL, cancel)
                .call(() -> ViewRunner.refresh(view, output, store, clockMicros.getAsLong(),
                        new QueryContext(cancel, QueryPool.shared()), true));
    }

    // the thread ends with its close alone, whatever a pass throws
    private void run() {
        while (!stopped) {
            signalled = false;
            try {
                final long waitNanos = pass();
                if (!signalled && !stopped && waitNanos > 0L) {
                    LockSupport.parkNanos(this, waitNanos);
                }
            } catch (final Throwable t) {
                failed("failed to refresh the materialized views, will try again [thread=", thread.getName(), t);
                pause();
            }
        }
    }

    // what the policy has a due refresh compute
    private TimeSpans scheduled(final Views.Status status, final Schedule schedule) {
        final TimeSpans dirty = ViewSpans.dirty(status.def().view(), store.views().dirty(status.def().name()));
        return switch (schedule.policy.kind()) {
            case ON_READ -> TimeSpans.NONE;
            case ON_COMMIT, EVERY -> dirty;
            case ON_CLOSE -> closed(status, schedule, dirty);
        };
    }

    private void signal() {
        signalled = true;
        LockSupport.unpark(thread);
    }

    // refreshes one view if it is due; returns the nanoseconds until it is. What fails is this view's alone
    private long visit(final Views.Status status) {
        final String view = status.def().name();
        final RefreshPolicy policy = status.def().view().refresh();
        final long created = store.views().created(view);
        if (created == 0L) {
            // dropped since the pass listed it
            return IDLE_PARK_NANOS;
        }
        final long nowNanos = System.nanoTime();
        Schedule schedule = schedules.get(view);
        if (schedule == null || schedule.created != created || !schedule.policy.equals(policy)) {
            // seen first, made again, or under another policy: whatever is to be computed is looked at now
            schedule = new Schedule(policy, created, nowNanos);
            schedules.put(view, schedule);
        }
        if (schedule.failures > 0 && schedule.dueNanos - nowNanos > 0L) {
            return schedule.dueNanos - nowNanos;
        }
        if (policy.kind() == RefreshPolicy.Kind.ON_READ) {
            changed.remove(view);
        } else if (policy.kind() != RefreshPolicy.Kind.EVERY && !schedule.armed && changed.contains(view)) {
            schedule.arm(nowNanos + BURST_NANOS);
        }
        final boolean due = schedule.armed && schedule.dueNanos - nowNanos <= 0L;
        final TimeSpans asked = requests.remove(view);
        TimeSpans output = TimeSpans.NONE;
        try {
            if (due || policy.kind() == RefreshPolicy.Kind.ON_CLOSE
                    && clockMicros.getAsLong() >= schedule.closeDueMicros) {
                schedule.armed = false;
                // before the marks are read: one made from here on tells of itself again
                changed.remove(view);
                output = scheduled(status, schedule);
            }
            if (asked != null) {
                output = output.union(asked.intersect(ViewSpans.dirty(status.def().view(), store.views().dirty(view))));
            }
            if (!output.isEmpty()) {
                refresh(view, output);
            }
            schedule.failures = 0;
            if (due && policy.kind() == RefreshPolicy.Kind.EVERY) {
                schedule.arm(System.nanoTime() + TimeUnit.MICROSECONDS.toNanos(policy.micros()));
            }
        } catch (final RuntimeException | Error e) {
            if (asked != null) {
                // a view made again under the name can have asked by now: the pass drops what is of none
                requests.merge(view, asked, TimeSpans::union);
            }
            if (stopped && e instanceof final CdbException refused && refused.isCancellation()
                    || store.views().created(view) != created) {
                // stopped, or of a view that is gone: one made again under its name has a schedule of its own
                return 0L;
            }
            if (LOG.isLoggable(System.Logger.Level.WARNING)) {
                LOG.log(System.Logger.Level.WARNING, "failed to refresh a materialized view, will try again [view="
                        + view + ", spans=" + output.fromMicros().length + ']', e);
            }
            schedule.failed();
        }
        return schedule.armed ? Math.max(0L, schedule.dueNanos - System.nanoTime()) : IDLE_PARK_NANOS;
    }

    /** How often in a row the plan of the view of number {@code created} failed, and when it is tried again. */
    private record FailedPlan(long created, int failures, long dueNanos) {
    }

    /** When one view is next looked at. */
    private static final class Schedule {
        private final long created;
        private final RefreshPolicy policy;
        private boolean armed;
        // the wall clock's time at which the first open bucket to compute is closed, looked at once at first
        private long closeDueMicros = Long.MAX_VALUE;
        private long dueNanos;
        private int failures;

        Schedule(final RefreshPolicy policy, final long created, final long dueNanos) {
            this.policy = policy;
            this.created = created;
            arm(dueNanos);
        }

        void arm(final long atNanos) {
            armed = true;
            dueNanos = atNanos;
        }

        void failed() {
            final long waitNanos = retryNanos(failures);
            failures++;
            arm(System.nanoTime() + waitNanos);
        }
    }
}
