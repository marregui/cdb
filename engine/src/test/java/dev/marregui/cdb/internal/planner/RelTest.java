package dev.marregui.cdb.internal.planner;

import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// How a name finds its column: a column of a file that cdb cannot read is refused by its name and never mistaken for
/// another, and a BOOLEAN that can be NULL reads as false where the rule for that is in force.
class RelTest {

    private static final Plan SOURCE = new Plan.Source("some", List.of(),
            List.of(new Field("a", CdbType.LONG), new Field("b", CdbType.BOOLEAN)));

    /// A file `f` with the columns `a` and `b`, and `c` and `a` of a type cdb does not read under `g`.
    private static final Rel REL = new Rel(SOURCE, List.of(new Rel.Col("f", "a", CdbType.LONG),
            new Rel.Col("f", "b", CdbType.BOOLEAN, true, false)), -1, List.of(),
            List.of(new Rel.Unreadable("g", "c", "INT96"), new Rel.Unreadable("g", "a", "INT96")));

    private static Bound coalesced(final Bound b) {
        return new Bound.Call("coalesce", List.of(b, new Bound.Constant(false, CdbType.BOOLEAN)), CdbType.BOOLEAN);
    }

    /// The rows of the input with an unreadable column cannot be taken whole; those of another input can.
    @Test
    void aStarOverAnUnreadableColumnIsRefused() {
        for (final String qualifier : new String[] {null, "G"}) {
            assertThatThrownBy(() -> REL.checkStar(qualifier, 7))
                    .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.position()).isEqualTo(7))
                    .hasMessage("cannot select * over a column of unsupported type; name the columns instead "
                            + "[column=c, type=INT96]");
        }
        REL.checkStar("f", 7);
    }

    /// An unreadable column is refused by name and type, with its qualifier or without.
    @ParameterizedTest
    @ValueSource(strings = {"c", "C", "g.c", "g.a"})
    void anUnreadableColumnIsRefusedByName(final String name) {
        final List<String> parts = List.of(name.split("\\."));
        assertThat(REL.find(parts, 3)).isEqualTo(-1);
        assertThatThrownBy(() -> REL.resolve(parts, 3)).isInstanceOf(CdbException.class)
                .hasMessage("cannot read column of unsupported type [column="
                        + parts.getLast().toLowerCase(Locale.ROOT) + ", type=INT96]");
    }

    /// A name that is a readable column of one input and an unreadable one of another is ambiguous until qualified, and
    /// a name no input has is not found.
    @Test
    void aNameOfTwoInputsNeedsItsQualifier() {
        assertThatThrownBy(() -> REL.find(List.of("a"), 3)).isInstanceOf(CdbException.class)
                .hasMessage("cannot resolve ambiguous column [column=a]");
        assertThat(REL.resolve(List.of("f", "a"), 3)).isZero();
        assertThat(REL.resolve(List.of("b"), 3)).isEqualTo(1);
        for (final List<String> name : List.of(List.of("z"), List.of("h", "c"))) {
            assertThatThrownBy(() -> REL.resolve(name, 3)).isInstanceOf(CdbException.class)
                    .hasMessage("cannot find column [column=" + String.join(".", name) + ']');
        }
    }

    /// An operator that reads a BOOLEAN column itself reads it under a projection that makes NULL false, only while
    /// that rule is in force and only for a column that can be NULL.
    @Test
    void aNullableColumnIsProjectedUnderTheRule() {
        assertThat(REL.nullAsFalse(1)).isSameAs(REL);
        ScopedValue.where(NullAsFalse.RULE, new NullAsFalse()).run(() -> {
            assertThat(REL.nullAsFalse(0)).isSameAs(REL);
            assertThat(REL.nullAsFalse(2)).isSameAs(REL);
            final Rel projected = REL.nullAsFalse(1);
            assertThat(projected.plan()).isEqualTo(new Plan.Project(SOURCE, List.of(
                    new Bound.Column(0, CdbType.LONG), coalesced(new Bound.Column(1, CdbType.BOOLEAN))),
                    SOURCE.fields()));
            assertThat(projected.nullAsFalse(1)).isSameAs(projected);
        });
    }

    /// Under the rule an expression that can be NULL becomes false there, and one that cannot is left as it is: a CASE
    /// by its values and its ELSE, a `coalesce` by all its arguments, a comparison and a test never.
    @Test
    void onlyAnExpressionThatCanBeNullIsReplaced() {
        final Bound column = new Bound.Column(1, CdbType.BOOLEAN);
        final Bound none = new Bound.Constant(null, CdbType.BOOLEAN);
        final Bound yes = new Bound.Constant(true, CdbType.BOOLEAN);
        final Bound any = new Bound.Agg("max", List.of(column), false, CdbType.BOOLEAN);
        final Bound lag = new Bound.WindowCall("lag", List.of(column), List.of(), List.of(), CdbType.BOOLEAN);
        final Bound cast = call("truncating_cast", new Bound.Constant("x", CdbType.VARCHAR));
        for (final Bound b : List.of(call("case", column, yes), call("case", column, none, yes),
                call("case", column, yes, none), call("coalesce", none, none), call("coalesce", cast), cast)) {
            assertThat(computed(b, true)).as("%s", b).isEqualTo(coalesced(b));
            assertThat(NullAsFalse.computed(b)).as("%s", b).isSameAs(b);
        }
        for (final Bound b : List.of(call("case", column, yes, yes), call("coalesce", none, column),
                call("coalesce", any), call("coalesce", lag), call("=", column, yes), call("and", column, yes),
                column, none, new Bound.Call("case", List.of(column, yes), CdbType.LONG))) {
            assertThat(computed(b, false)).as("%s", b).isSameAs(b);
        }
    }

    private static Bound call(final String function, final Bound... args) {
        return new Bound.Call(function, List.of(args), CdbType.BOOLEAN);
    }

    /// `b` under the rule, which must then say whether it changed it.
    private static Bound computed(final Bound b, final boolean changed) {
        final NullAsFalse rule = new NullAsFalse();
        final Bound out = ScopedValue.where(NullAsFalse.RULE, rule).call(() -> NullAsFalse.computed(b));
        assertThat(rule.applied()).as("%s", b).isEqualTo(changed);
        return out;
    }
}
