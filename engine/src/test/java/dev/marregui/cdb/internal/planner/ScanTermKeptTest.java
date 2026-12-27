package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.schema.Compare;

import static org.assertj.core.api.Assertions.assertThat;

/// A single-table WHERE whose terms cannot fail keeps the symbol's scan term: a LIKE, an arithmetic, a cast or a
/// `dateadd` term reads the row and never fails, so it must not take the scan term away.
class ScanTermKeptTest {

    private static final long NOW = Times.parse("2026-12-15T12:00:00", 0);
    private static final Plan.ScanTerm SYM_S07 = new Plan.ScanTerm(1, Compare.EQ, Long.MIN_VALUE, Double.NaN, "s07");

    @TempDir
    private Path root;

    /// A LIKE with a constant pattern that compiles cannot fail on a row, so the term keeps the scan term.
    @Test
    void likeTermKeepsTheSymbolScanTerm() {
        try (final Store store = store()) {
            assertThat(terms(store, "SELECT count() FROM t WHERE sym = 's07' AND name LIKE 'o%'"))
                    .containsExactly(SYM_S07);
        }
    }

    /// An escape inside a constant pattern compiles, as LIKE itself decides, so the term keeps the scan term too.
    @Test
    void escapedLikeTermKeepsTheSymbolScanTerm() {
        try (final Store store = store()) {
            assertThat(terms(store, "SELECT count() FROM t WHERE sym = 's07' AND name LIKE 'o\\_%'"))
                    .containsExactly(SYM_S07);
        }
    }

    /// Arithmetic, `abs` and a cast of a DOUBLE cannot fail on a row, so each term keeps the scan term.
    @Test
    void arithmeticTermKeepsTheSymbolScanTerm() {
        try (final Store store = store()) {
            assertThat(terms(store, "SELECT count() FROM t WHERE sym = 's07' AND v * 2 > 1"))
                    .containsExactly(SYM_S07);
            assertThat(terms(store, "SELECT count() FROM t WHERE sym = 's07' AND abs(v) > 0.5"))
                    .containsExactly(SYM_S07);
            assertThat(terms(store, "SELECT count() FROM t WHERE sym = 's07' AND cast(v AS LONG) > 0"))
                    .containsExactly(SYM_S07);
        }
    }

    /// A `dateadd` by months of `now()` cannot fail on a single table's row, so the term keeps the scan term; only
    /// under a join does a calendar unit keep a term above it.
    @Test
    void monthWindowKeepsTheSymbolScanTerm() {
        try (final Store store = store()) {
            assertThat(terms(store, "SELECT count() FROM t WHERE sym = 's07' AND ts > dateadd('M', -1, now())"))
                    .containsExactly(SYM_S07);
        }
    }

    private Store store() {
        final Store store = Store.open(root);
        run(store, "CREATE TABLE t (ts TIMESTAMP, sym SYMBOL, v DOUBLE, name VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        run(store, "INSERT INTO t VALUES ('2026-12-14T00:00:00Z', 's07', 1.0, 'one')");
        return store;
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    private static List<Plan.ScanTerm> terms(final Store store, final String sql) {
        return ScanTermsTest.find(Planner.plan(Parser.parse(sql), store::def, NOW), Plan.Scan.class).terms();
    }
}
