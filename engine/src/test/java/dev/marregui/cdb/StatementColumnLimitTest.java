package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.Collections;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The columns one statement computes are counted over all of it, so none takes a page of memory for each of a hundred
/// thousand columns.
class StatementColumnLimitTest {

    private static final int LIMIT = 16_384;

    /// A select of as many columns as the limit is planned.
    @Test
    void aStatementAtTheLimitIsPlanned(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("explain select " + list("1", LIMIT)).rowCount()).isPositive();
        }
    }

    /// The columns a join adds count, though the select reads none of them; as many wide tables in a union run.
    @Test
    void joinedColumnsCount(@TempDir final Path root) {
        final int columns = 1_024;
        final int tables = LIMIT / columns;
        final StringBuilder create = new StringBuilder("create table w (c0 long");
        for (int i = 1; i < columns; i++) {
            create.append(", c").append(i).append(" long");
        }
        final StringBuilder joined = new StringBuilder("w t0");
        for (int i = 1; i <= tables; i++) {
            joined.append(" cross join w t").append(i);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(create.append(')').toString());
            assertThatThrownBy(() -> cdb.run("select count(*) from " + joined)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse statement over the column limit");
            final String union = String.join(" union all ", Collections.nCopies(tables, "select * from w"));
            assertThat(cdb.run(union).columnCount()).isEqualTo(columns);
        }
    }

    /// Wherever the columns are, one past the limit refuses the statement: `#` stands for half the limit's columns.
    @ParameterizedTest
    @ValueSource(strings = {
            "select #, #, 1",
            "select # union all select # union all select #",
            "select count(*) from (select #) a cross join (select #) b",
            "with c as (select #) select count(*) from c a cross join c b",
            "select x from long_sequence(1) order by #, #",
            "select count(*) from long_sequence(1) group by #, #",
            "select x from long_sequence(1) where x in (select 1 from (select #) a cross join (select #) b)"
    })
    void aStatementPastTheLimitIsRefused(final String statement, @TempDir final Path root) {
        final String sql = statement.replace("#", list(statement.contains("long_sequence(1) order")
                || statement.contains("long_sequence(1) group") ? "x + 1" : "1", LIMIT / 2));
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse statement over the column limit")
                    .hasMessageContaining("limit=" + LIMIT);
        }
    }

    /// Aggregates inside one select item count too.
    @Test
    void aggregatesOfOneItemCount(@TempDir final Path root) {
        final StringBuilder sums = new StringBuilder("sum(x)");
        for (int i = 1; i <= LIMIT; i++) {
            sums.append(", sum(x + ").append(i).append(')');
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("select coalesce(" + sums + ") from long_sequence(1)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse statement over the column limit");
        }
    }

    private static String list(final String expression, final int n) {
        return String.join(", ", Collections.nCopies(n, expression));
    }
}
