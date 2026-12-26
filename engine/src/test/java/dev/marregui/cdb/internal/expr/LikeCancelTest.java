package dev.marregui.cdb.internal.expr;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonOperand;
import dev.marregui.cdb.internal.json.JsonPredicate;
import dev.marregui.cdb.internal.json.TextPattern;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A cancelled query stops inside `LIKE` over one long text: the check a query makes between two pages comes too late.
class LikeCancelTest {

    private static final String TEXT = "a".repeat(1 << 18);

    /// The function, in SQL, over a constant pattern, one with `_` among them.
    @ParameterizedTest
    @ValueSource(strings = {"%ab%", "%a_b%"})
    void aCancelEndsLike(final String pattern) {
        for (final String function : List.of("like", "ilike")) {
            assertCancelled(new Bound.Call(function, List.of(new Bound.Column(0, CdbType.VARCHAR), Exprs.lit(pattern)),
                    CdbType.BOOLEAN), TEXT);
        }
    }

    /// `LIKE` in the lambda of a JSON array function.
    @Test
    void aCancelEndsLikeInALambda() {
        final TextPattern pattern = new TextPattern();
        pattern.of("%ab%", false);
        final JsonPredicate predicate = JsonPredicate.like(JsonOperand.path(0, List.of()), "%ab%", pattern, false);
        for (final String function : List.of("json_any", "json_all")) {
            assertCancelled(new Bound.Call(function, List.of(new Bound.Column(0, CdbType.VARCHAR),
                    new Bound.Constant(predicate, CdbType.VARCHAR)), CdbType.BOOLEAN), "[\"" + TEXT + "\"]");
        }
    }

    // expr over a page of one text is false, and ends with the cancellation once the query is cancelled
    private static void assertCancelled(final Bound expr, final String text) {
        final Vector texts = Vector.of(CdbType.VARCHAR, 1);
        texts.setText(0, text);
        final Page page = new Page(new Vector[] {texts}, 1);
        final CdbCancel cancel = new CdbCancel();
        QueryMemory.scoped(() -> {
            QueryMemory.current().cancelledBy(cancel);
            final VectorFn function = Functions.compile(expr, Exprs.NOW_MICROS);
            assertThat(function.eval(page).getBoolean(0)).as("%s", expr).isFalse();
            cancel.cancel();
            assertThatThrownBy(() -> function.eval(page)).as("%s", expr).isInstanceOfSatisfying(CdbException.class,
                    e -> assertThat(e.isCancellation()).isTrue());
            return null;
        });
    }
}
