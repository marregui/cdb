package dev.marregui.cdb.internal.store.schema;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// When a view stores what changed: the policy each `REFRESH` clause stands for, and its form in the definition file.
class RefreshPolicyTest {

    private static final TableDef VIEW = new TableDef("v", List.of(new ColumnDef("ts", CdbType.TIMESTAMP)), 0,
            PartitionBy.DAY, List.of(), 0L).withView(new ViewDef("SELECT ts FROM trades", ViewDefTest.ON_READ,
            List.of(ViewDefTest.TRADES)));

    /// Each way to write a refresh is one kind. Only a delay and an interval are times; a close without a delay waits
    /// for nothing more.
    @ParameterizedTest
    @CsvSource({
            "ON READ, ON_READ, 0",
            "ON COMMIT, ON_COMMIT, 0",
            "ON CLOSE, ON_CLOSE, 0",
            "ON CLOSE DELAY 5m, ON_CLOSE, 300000000",
            "EVERY 10s, EVERY, 10000000"
    })
    void aClauseIsAPolicy(final String clause, final RefreshPolicy.Kind kind, final long micros) {
        final Plan plan = Planner.plan(Parser.parse("ALTER MATERIALIZED VIEW v SET REFRESH " + clause), _ -> VIEW, 0L);

        assertThat(plan).isEqualTo(new Plan.SetRefresh("v", new RefreshPolicy(kind, micros)));
    }

    /// Two are equal when both the kind and the time are.
    @Test
    void equalsOneOfTheSameKindAndTime() {
        final RefreshPolicy policy = new RefreshPolicy(RefreshPolicy.Kind.EVERY, 1L);

        assertThat(new RefreshPolicy(RefreshPolicy.Kind.EVERY, 1L)).isEqualTo(policy).hasSameHashCodeAs(policy);
        assertThat(new RefreshPolicy(RefreshPolicy.Kind.EVERY, 2L)).isNotEqualTo(policy);
        assertThat(new RefreshPolicy(RefreshPolicy.Kind.ON_CLOSE, 1L)).isNotEqualTo(policy);
    }

    /// Every kind comes back from the file with its time, up to the longest there is, and is written by its name: a
    /// view of an earlier release keeps its refresh when a kind is added.
    @ParameterizedTest
    @EnumSource(RefreshPolicy.Kind.class)
    void readsBackFromTheFile(final RefreshPolicy.Kind kind) {
        for (final long micros : new long[] {0L, 1L, Long.MAX_VALUE}) {
            if (kind == RefreshPolicy.Kind.EVERY && micros == 0L) {
                continue;
            }
            final ViewDef view = new ViewDef("SELECT 1", new RefreshPolicy(kind, micros), List.of(ViewDefTest.TRADES));

            assertThat(ViewDefTest.text(view)).contains("\nrefresh=" + kind.name() + ':' + micros + '\n');
            assertThat(ViewDefTest.readBack(view).refresh()).isEqualTo(view.refresh());
        }
    }

    /// A time before now, an interval of nothing and a policy of no kind are refused as they are made.
    @Test
    void refusesATimeThatIsNone() {
        for (final RefreshPolicy.Kind kind : RefreshPolicy.Kind.values()) {
            assertThatThrownBy(() -> new RefreshPolicy(kind, -1L)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new RefreshPolicy(RefreshPolicy.Kind.EVERY, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefreshPolicy(null, 0L)).isInstanceOf(NullPointerException.class);
    }

    /// A refresh without its time, of a kind there is not, or whose time is no number or none it can have, is refused.
    @ParameterizedTest
    @ValueSource(strings = {"", "EVERY", "EVERY:", ":1", "every:1", "NEVER:1", "EVERY:1s", "EVERY:1:2",
            "EVERY:0", "ON_CLOSE:-1",
            "EVERY:9223372036854775808"})
    void refusesWhatIsNoPolicy(final String written) {
        final String text = ViewDefTest.text(VIEW.view());
        final String broken = text.replace("refresh=ON_READ:0", "refresh=" + written);

        assertThat(broken).isNotEqualTo(text);
        assertThatThrownBy(() -> ViewDefTest.read(broken)).isInstanceOf(CdbException.class);
    }
}
