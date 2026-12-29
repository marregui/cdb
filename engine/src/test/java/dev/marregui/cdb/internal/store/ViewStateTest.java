package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.ViewFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a view has yet to store, mark by mark: which marks a refresh takes away, what a failed or lost transaction
/// leaves, and the bounds on spans and samples.
class ViewStateTest {

    private static final String B = ViewDirtyPowerCutTest.B.name();
    private static final long MINUTE_MICROS = 60_000_000L;

    /// Rows taken away by a transaction that failed are not gone, and what the views kept for them is computed again.
    @Test
    void aFailedDropIsUndone() {
        final ViewState state = state();
        state.change(B, TimeSpans.of(10L, 20L), false, 5L);

        assertThat(removed(state, 4L)).isEqualTo(TimeSpans.of(10L, 20L));

        state.retract(B, 5L, 100L);

        assertThat(removed(state, 5L)).isEqualTo(TimeSpans.NONE);
        assertThat(written(state, 5L)).isEqualTo(TimeSpans.of(10L, 20L));
    }

    /// A failed transaction's marks go with the next refresh, whatever its number: the next to hold takes the same one.
    @Test
    void aFailedTransactionsMarksGoWithTheNextRefresh() {
        final ViewState state = state();
        state.markInput(B, TimeSpans.of(10L, 20L), 5L, 100L);
        state.retract(B, 5L, 110L);

        assertThat(written(state, 4L)).isEqualTo(TimeSpans.of(10L, 20L));

        state.begin(Map.of(B, 4L));
        state.cleared(TimeSpans.NONE, Map.of(B, TimeSpans.ALL), Map.of(B, 4L), 200L);

        assertThat(written(state, 4L)).isEqualTo(TimeSpans.NONE);
    }

    /// A refresh of part of the time leaves the rest marked, since when it first was, and does not count as reflecting
    /// the transaction.
    @Test
    void aPartialRefreshLeavesTheRest() {
        final ViewState state = state();
        state.markInput(B, TimeSpans.of(10L, 20L), 1L, 100L);
        state.begin(Map.of(B, 1L));
        state.cleared(TimeSpans.NONE, Map.of(B, TimeSpans.of(0L, 14L)), Map.of(B, 1L), 200L);

        assertThat(written(state, 1L)).isEqualTo(TimeSpans.of(15L, 20L));
        assertThat(state.dirtySinceMicros()).isEqualTo(100L);
        assertThat(state.reflectedTxns()).containsEntry(B, 0L);
    }

    /// A mark is made before its transaction can be read: a refresh that begins between the two leaves it.
    @Test
    void aRefreshLeavesAMarkWhoseTransactionItCannotRead() {
        final ViewState state = state();
        state.markInput(B, TimeSpans.of(10L, 20L), 1L, 100L);
        state.begin(Map.of(B, 0L));
        state.cleared(TimeSpans.NONE, Map.of(B, TimeSpans.ALL), Map.of(B, 0L), 200L);

        assertThat(written(state, 0L)).isEqualTo(TimeSpans.of(10L, 20L));

        state.begin(Map.of(B, 1L));
        state.cleared(TimeSpans.NONE, Map.of(B, TimeSpans.ALL), Map.of(B, 1L), 300L);

        assertThat(written(state, 1L)).isEqualTo(TimeSpans.NONE);
        assertThat(state.dirtySinceMicros()).isEqualTo(ViewState.CLEAN);
    }

    /// A refresh takes away what was marked up to the transaction it read, and leaves what came after, even over the
    /// same time.
    @Test
    void aRefreshLeavesLaterMarks() {
        final ViewState state = state();
        state.markInput(B, TimeSpans.of(10L, 20L), 1L, 100L);
        state.begin(Map.of(B, 1L));
        state.markInput(B, TimeSpans.of(15L, 16L), 2L, 200L);
        state.cleared(TimeSpans.NONE, Map.of(B, TimeSpans.ALL), Map.of(B, 1L), 300L);

        assertThat(written(state, 2L)).isEqualTo(TimeSpans.of(15L, 16L));
        assertThat(state.dirtySinceMicros()).isEqualTo(200L);
        assertThat(state.reflectedTxns()).containsEntry(B, 1L);
    }

    /// Of the view's own time, a mark made after a refresh began stays.
    @Test
    void aRefreshLeavesLaterOwnMarks() {
        final ViewState state = state();
        state.markOwn(TimeSpans.of(0L, 9L), 100L);
        state.begin(Map.of(B, 0L));
        state.markOwn(TimeSpans.of(5L, 5L), 200L);
        state.cleared(TimeSpans.ALL, Map.of(), Map.of(B, 0L), 300L);

        assertThat(state.own()).isEqualTo(TimeSpans.of(5L, 5L));
    }

    /// A refresh that gives back the number of its own begin takes no mark away that was made after it, though another
    /// refresh began since.
    @Test
    void aRefreshLeavesOwnMarksOfALaterBegin() {
        final ViewState state = state();
        state.markOwn(TimeSpans.of(0L, 9L), 100L);
        final long first = state.begin(Map.of(B, 0L));
        state.markOwn(TimeSpans.of(5L, 5L), 200L);
        final long second = state.begin(Map.of(B, 0L));
        state.cleared(TimeSpans.ALL, Map.of(), Map.of(B, 0L, ViewDirtyPowerCutTest.MV.name(), first), 300L);

        assertThat(state.own().intersect(TimeSpans.of(5L, 5L))).isEqualTo(TimeSpans.of(5L, 5L));

        state.cleared(TimeSpans.ALL, Map.of(), Map.of(B, 0L, ViewDirtyPowerCutTest.MV.name(), second), 400L);

        assertThat(state.own()).isEqualTo(TimeSpans.NONE);
    }

    /// A repaired view can be refreshed, and has all of its output to store but what no source is left for.
    @Test
    void aRepairKeepsWhatHasNoSource() {
        final ViewState state = state();
        state.markOwn(TimeSpans.ALL, 100L);
        state.begin(Map.of(B, 0L));
        state.invalid(Views.Invalidity.STATE_UNREADABLE, "cut short");
        state.change(B, TimeSpans.of(50L, 60L), false, 1L);
        final TimeSpans kept = TimeSpans.of(0L, 9L);
        state.repaired(kept, Map.of(B, TimeSpans.of(3L, 4L)), 200L);

        assertThat(state.invalidityOrNull()).isNull();
        assertThat(state.reasonOrNull()).isNull();
        assertThat(state.own()).isEqualTo(TimeSpans.ALL.minus(kept));
        assertThat(removed(state, 1L)).isEqualTo(TimeSpans.of(3L, 4L).union(TimeSpans.of(50L, 60L)));
    }

    /// A refresh that began before a repair does not take away what the repair marked, even when another began since.
    @Test
    void aRepairOutlastsARefreshUnderWay() {
        final ViewState state = state();
        final long before = state.begin(Map.of(B, 0L));
        state.repaired(TimeSpans.NONE, Map.of(), 100L);
        final long after = state.begin(Map.of(B, 0L));
        state.cleared(TimeSpans.ALL, Map.of(), Map.of(ViewDirtyPowerCutTest.MV.name(), before), 200L);

        assertThat(state.own()).isEqualTo(TimeSpans.ALL);

        state.cleared(TimeSpans.ALL, Map.of(), Map.of(ViewDirtyPowerCutTest.MV.name(), after), 300L);

        assertThat(state.own()).isEqualTo(TimeSpans.NONE);
    }

    /// A restore replaces every mark there was.
    @Test
    void aRestoreReplacesTheMarks() {
        final ViewState state = state();
        state.markOwn(TimeSpans.ALL, 100L);
        state.markInput(B, TimeSpans.ALL, 3L, 100L);
        state.change(B, TimeSpans.ALL, false, 3L);
        state.restore(new Views.Dirty(0L, TimeSpans.NONE, Map.of(B, TimeSpans.of(1L, 2L)),
                Map.of(B, TimeSpans.of(3L, 4L))), 200L);

        assertThat(state.own()).isEqualTo(TimeSpans.NONE);
        assertThat(written(state, 3L)).isEqualTo(TimeSpans.of(1L, 2L));
        assertThat(removed(state, 3L)).isEqualTo(TimeSpans.of(3L, 4L));
        assertThat(state.dirtySinceMicros()).isEqualTo(200L);
    }

    /// A table lost and made again is to be read whole, its transactions counted from the start, and what was gone of
    /// it stays gone.
    @Test
    void aTableMadeAgainIsReadWhole() {
        final ViewState state = state();
        state.begin(Map.of(B, 7L));
        state.cleared(TimeSpans.ALL, Map.of(B, TimeSpans.ALL), Map.of(B, 7L), 100L);
        state.change(B, TimeSpans.of(1L, 2L), false, 8L);
        state.madeAgain(B, 200L);

        assertThat(written(state, 0L)).isEqualTo(TimeSpans.ALL);
        assertThat(removed(state, 0L)).isEqualTo(TimeSpans.of(1L, 2L));
        assertThat(state.reflectedTxns()).containsEntry(B, 0L);
        assertThat(state.stored().inputs().get(B).readTxn()).isZero();
        assertThat(state.dirtySinceMicros()).isEqualTo(200L);
    }

    /// A table read in two ways is one input, and is read whole when one of them has no bounded reach.
    @Test
    void aTableReadTwiceIsOneInput() {
        final ViewInput hours = new ViewInput(B, ViewMapping.EXACT, 1L, "h", 0L, 0L);
        final ViewInput whole = new ViewInput(B, ViewMapping.FULL, 0L, "", 0L, 0L);

        assertThat(state(hours, hours).inputKeys()).containsExactly(B);
        assertThat(state(hours, hours).readsWhole(B)).isFalse();
        assertThat(state(hours, whole).inputKeys()).containsExactly(B);
        assertThat(state(hours, whole).readsWhole(B)).isTrue();
        assertThat(state(hours, whole).readsWhole("other")).isFalse();
    }

    /// A table recovered as of an earlier transaction than the stored rows reflect leaves all of it to compute: which
    /// rows the lost commits had is not known. The changes past it are undone.
    @Test
    void aTableRecoveredShortLeavesAllToCompute() {
        final ViewState state = state();
        state.begin(Map.of(B, 7L));
        state.cleared(TimeSpans.ALL, Map.of(B, TimeSpans.ALL), Map.of(B, 7L), 100L);
        state.change(B, TimeSpans.of(1L, 2L), false, 7L);
        state.recovered(B, 6L, 200L);

        assertThat(removed(state, 7L)).isEqualTo(TimeSpans.NONE);
        assertThat(written(state, 6L)).isEqualTo(TimeSpans.ALL);
        assertThat(state.reflectedTxns()).containsEntry(B, 6L);
    }

    /// A view made valid has no reason left, and what it had to store it still has. A reader sees by the number of the
    /// state that it changed.
    @Test
    void aValidViewKeepsItsMarks() {
        final ViewState state = state();
        state.markOwn(TimeSpans.of(1L, 2L), 100L);
        state.invalid(Views.Invalidity.NOT_PLANNED, "no column v");
        final long version = state.version();
        state.valid();

        assertThat(state.version()).isGreaterThan(version);
        assertThat(state.invalidityOrNull()).isNull();
        assertThat(state.reasonOrNull()).isNull();
        assertThat(state.own()).isEqualTo(TimeSpans.of(1L, 2L));
    }

    /// Columns equal to those the query was planned under but in another list are a change of columns: one that brought
    /// back earlier columns. The very list it was planned under is none.
    @Test
    void equalColumnsInAnotherListAreUnplanned() {
        final ViewState state = state();
        final List<ColumnDef> columns = List.of(new ColumnDef("v", CdbType.LONG));
        state.planStarted(Map.of(B, columns));
        state.planEnded(true);

        assertThat(state.isUnplanned(Map.of(B, columns))).isFalse();

        final List<ColumnDef> broughtBack = List.of(new ColumnDef("v", CdbType.LONG));

        assertThat(broughtBack).isEqualTo(columns);
        assertThat(state.isUnplanned(Map.of(B, broughtBack))).isTrue();
    }

    /// A view with rows gone and no time to compute is clean; a mark on either side is not.
    @Test
    void isCleanWithoutTimeToCompute() {
        final ViewState state = state();

        assertThat(state.isClean()).isTrue();

        state.change(B, TimeSpans.of(1L, 2L), false, 1L);

        assertThat(state.isClean()).isTrue();

        state.markInput(B, TimeSpans.of(1L, 2L), 1L, 100L);

        assertThat(state.isClean()).isFalse();

        final ViewState own = state();
        own.markOwn(TimeSpans.of(1L, 2L), 100L);

        assertThat(own.isClean()).isFalse();
    }

    /// A set to compute at its bound keeps every span apart; one past it joins the two nearest, and no time is lost.
    /// Spans whose rows are gone are never joined: the time between them would no longer be computed.
    @Test
    void joinsSpansPastTheBound() {
        final ViewState state = state();
        TimeSpans marked = TimeSpans.NONE;
        for (long i = 0L; i < ViewState.MAX_SPANS; i++) {
            final TimeSpans span = TimeSpans.of(i * 100L, i * 100L + 9L);
            marked = marked.union(span);
            state.markInput(B, span, i + 1L, 0L);
            state.change(B, span, false, i + 1L);
        }
        state.settle(B, ViewState.MAX_SPANS);

        assertThat(written(state, 0L)).isEqualTo(marked);
        assertThat(removed(state, 0L)).isEqualTo(marked);

        final TimeSpans near = TimeSpans.of(ViewState.MAX_SPANS * 100L - 80L, ViewState.MAX_SPANS * 100L - 80L);
        state.markInput(B, near, ViewState.MAX_SPANS + 1L, 0L);
        state.change(B, near, false, ViewState.MAX_SPANS + 1L);
        state.settle(B, ViewState.MAX_SPANS + 1L);

        final TimeSpans joined = marked.union(TimeSpans.of(ViewState.MAX_SPANS * 100L - 100L,
                ViewState.MAX_SPANS * 100L - 80L));
        assertThat(written(state, 0L)).isEqualTo(joined);
        assertThat(written(state, 0L).fromMicros()).hasSize(ViewState.MAX_SPANS);
        assertThat(removed(state, 0L)).isEqualTo(marked.union(near));
        assertThat(removed(state, 0L).fromMicros()).hasSize(ViewState.MAX_SPANS + 1);
    }

    /// Samples add up and are counted by minute, reads apart from refreshes, and the ones of an hour ago make room for
    /// the new.
    @Test
    void keepsAnHourOfSamplesByMinute() {
        final ViewState state = state();
        for (long minute = 0L; minute < ViewState.MAX_SAMPLES; minute++) {
            state.record(new Views.Sample(minute * MINUTE_MICROS + 1L, true, 1L, 10L, 100L));
            state.record(new Views.Sample(minute * MINUTE_MICROS + 2L, true, 2L, 20L, 200L));
        }
        state.record(new Views.Sample(3L, false, 5L, 6L, 7L));

        assertThat(state.samples()).hasSize(ViewState.MAX_SAMPLES + 1).startsWith(
                new Views.Sample(0L, false, 5L, 6L, 7L, 1L, 0L), new Views.Sample(0L, true, 3L, 30L, 300L, 0L, 2L));
        assertThat(state.lastRefreshMicros()).isEqualTo(3L);
        assertThat(state.lastRefreshNanos()).isEqualTo(7L);

        state.record(new Views.Sample(ViewState.MAX_SAMPLES * MINUTE_MICROS, true, 9L, 9L, 9L));

        final List<Views.Sample> samples = state.samples();
        assertThat(samples).hasSize(ViewState.MAX_SAMPLES);
        assertThat(samples.getFirst().atMicros()).isEqualTo(MINUTE_MICROS);
        assertThat(samples.getLast())
                .isEqualTo(new Views.Sample(ViewState.MAX_SAMPLES * MINUTE_MICROS, true, 9L, 9L, 9L, 0L, 1L));
    }

    /// What is stored and loaded again leaves the same to compute.
    @Test
    void loadsWhatItStored() {
        final ViewState state = state();
        state.markOwn(TimeSpans.of(1L, 2L), 100L);
        state.markInput(B, TimeSpans.of(10L, 20L), 3L, 100L);
        state.change(B, TimeSpans.of(30L, 40L), false, 3L);
        state.invalid(Views.Invalidity.NOT_PLANNED, "no column v");
        final ViewFiles.Stored stored = state.stored();

        final ViewState loaded = state();
        loaded.load(stored, 500L);

        assertThat(loaded.stored()).isEqualTo(stored);
        assertThat(loaded.invalidityOrNull()).isEqualTo(Views.Invalidity.NOT_PLANNED);
        assertThat(loaded.reasonOrNull()).isEqualTo("no column v");
        assertThat(loaded.dirtySinceMicros()).isEqualTo(500L);
    }

    /// Rows are gone from before their drop holds, and back only once the attach does.
    @Test
    void rowsAreBackOnceTheirTransactionHolds() {
        final ViewState state = state();
        state.change(B, TimeSpans.of(10L, 20L), false, 5L);
        state.change(B, TimeSpans.of(10L, 14L), true, 6L);

        assertThat(removed(state, 5L)).isEqualTo(TimeSpans.of(10L, 20L));
        assertThat(removed(state, 6L)).isEqualTo(TimeSpans.of(15L, 20L));

        state.settle(B, 6L);

        assertThat(removed(state, 6L)).isEqualTo(TimeSpans.of(15L, 20L));
        assertThat(state.stored().inputs().get(B).changes()).isEmpty();
    }

    /// Rows a transaction brought back and a later one takes again are gone as before, as of the later one; those it
    /// did not bring back leave no mark. A partition comes back whole: what of it was not gone is not gone now either,
    /// and what was taken again in between is not taken twice.
    @Test
    void rowsBroughtBackAreGoneAgain() {
        final ViewState state = state();
        state.change(B, TimeSpans.of(10L, 20L), false, 1L);
        state.change(B, TimeSpans.of(0L, 24L), true, 2L);
        state.change(B, TimeSpans.of(12L, 13L), false, 3L);
        final long version = state.version();
        state.removeAgain(B, TimeSpans.of(30L, 40L), 4L);

        assertThat(state.version()).isEqualTo(version);

        state.removeAgain(B, TimeSpans.of(0L, 16L), 4L);

        assertThat(state.removedAsOf(B, 3L)).isEqualTo(TimeSpans.of(12L, 13L));
        assertThat(state.removedAsOf(B, 4L)).isEqualTo(TimeSpans.of(10L, 16L));

        state.retract(B, 4L, 100L);

        assertThat(removed(state, 4L)).isEqualTo(TimeSpans.of(12L, 13L));
        assertThat(written(state, 4L)).isEqualTo(TimeSpans.of(10L, 11L).union(TimeSpans.of(14L, 16L)));
    }

    /// A stored state that is invalid for a cause of a later release is refused, and nothing of it is taken.
    @Test
    void takesNothingOfAStateItDoesNotKnow() {
        final ViewState state = state();
        final ViewFiles.Stored later = new ViewFiles.Stored(TimeSpans.ALL,
                Map.of(B, new ViewFiles.Input(1L, 1L, TimeSpans.ALL, TimeSpans.ALL, List.of())), 5L, 6L, "later", "r");
        final ViewFiles.Stored before = state.stored();

        assertThatThrownBy(() -> state.load(later, 100L)).isInstanceOf(CdbException.class);
        assertThat(state.stored()).isEqualTo(before);
    }

    /// Rows that came back after a transaction are still gone as of it, and a return not known to hold counts for the
    /// view as made.
    @Test
    void whatIsGoneIsAsOfATransaction() {
        final ViewState state = state();
        state.change(B, TimeSpans.of(10L, 20L), false, 5L);
        state.change(B, TimeSpans.of(10L, 14L), true, 6L);

        assertThat(state.removedAsOf(B, 4L)).isEqualTo(TimeSpans.NONE);
        assertThat(state.removedAsOf(B, 5L)).isEqualTo(TimeSpans.of(10L, 20L));
        assertThat(state.removedAsOf(B, 6L)).isEqualTo(TimeSpans.of(15L, 20L));
        assertThat(state.removed(B)).isEqualTo(TimeSpans.of(15L, 20L));
    }

    private static TimeSpans removed(final ViewState state, final long loggedTxn) {
        return state.dirty(Map.of(B, loggedTxn)).removed().getOrDefault(B, TimeSpans.NONE);
    }

    private static ViewState state() {
        return new ViewState(ViewDirtyPowerCutTest.MV, Path.of("unused"));
    }

    private static ViewState state(final ViewInput... inputs) {
        final ViewDef view = ViewDirtyPowerCutTest.MV.view();
        return new ViewState(ViewDirtyPowerCutTest.MV.withView(new ViewDef(view.query(), view.refresh(),
                List.of(inputs))), Path.of("unused"));
    }

    private static TimeSpans written(final ViewState state, final long loggedTxn) {
        return state.dirty(Map.of(B, loggedTxn)).input().getOrDefault(B, TimeSpans.NONE);
    }
}
