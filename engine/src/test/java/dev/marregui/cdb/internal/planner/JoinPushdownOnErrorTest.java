package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.Store;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A join condition that can fail on a pair (text read as a timestamp, a negative substring length) runs on every
/// pair, as it does with the WHERE above the join: a WHERE term pushed below the join must not hide a pair from it.
/// The tables are [JoinPushdownErrorTest]'s.
class JoinPushdownOnErrorTest {

    @TempDir
    private Path root;

    static Stream<Arguments> failingOn() {
        return Stream.of(
                // the bad pair (fv = 'garbage') has fx = -1: WHERE fx > 0 pushed below would drop it before ON reads it
                Arguments.of("SELECT * FROM e2 JOIN e1 ON fv > ets WHERE fx > 0", "cannot read text as timestamp"),
                // the same with a left join: the query fails; a pushed term must not turn the failure into a padded
                // row
                Arguments.of("SELECT * FROM e2 LEFT JOIN e1 ON fv > ets WHERE fx > 0", "cannot read text as timestamp"),
                // a symbol term that cannot fail, pushed to the right, would hide the bad right row from a nested-loop
                // ON
                Arguments.of("SELECT * FROM e1 JOIN e2 ON ets < fv WHERE fk = 'x'", "cannot read text as timestamp"),
                // a failing call in ON: substring with the bad row's negative length
                Arguments.of("SELECT * FROM e2 JOIN e1 ON substring(fv, 1, fx) = ev WHERE fx > 0",
                        "negative substring length")
        );
    }

    /// The ON fails on the bad pair whatever WHERE term the planner pushes below the join.
    @ParameterizedTest(name = "{0}")
    @MethodSource("failingOn")
    void onStillFailsWhenWhereTermIsPushed(final String sql, final String message) {
        try (final Store store = JoinPushdownErrorTest.store(root)) {
            assertThatThrownBy(() -> JoinPushdownErrorTest.count(store, sql))
                    .isInstanceOf(CdbException.class).hasMessageContaining(message);
        }
    }
}
