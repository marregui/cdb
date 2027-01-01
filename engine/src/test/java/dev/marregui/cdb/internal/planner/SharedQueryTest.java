package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Which queries of a WITH run once for all their uses: those that cost more than a scan and answer the same each time.
class SharedQueryTest {

    @TempDir
    private static Path root;

    // read by every test, written only here
    private static Cdb db;

    /// A table with an array of each row's own, and a second one to join.
    @BeforeAll
    static void open() {
        db = Cdb.open(root);
        db.run("create table t (ts timestamp, x long, s symbol, j json) timestamp(ts) partition by day");
        db.run("create table u (ts timestamp, x long, s symbol) timestamp(ts) partition by day");
    }

    /// The database is the class's own.
    @AfterAll
    static void close() {
        db.close();
    }

    private static boolean isShared(final String query, final String number) {
        return db.explain("with r as (select ts, x, s, j, " + number + " y from t), w as (" + query.replace("$", number)
                + ") select count(*) n from w a cross join w b").contains("Shared w");
    }

    /// A query is shared whatever its steps, and the same query is not once a random number is drawn in the query it
    /// reads (`r`) or in an expression of its own (`$`): each use would see another one.
    @ParameterizedTest
    @ValueSource(strings = {
            "select * from r order by x",
            "select * from r limit 3",
            "select distinct x, y from r",
            "select * from r latest on ts partition by s",
            "select ts, max(y) m from r sample by 1h",
            "select ts, max($) m from t sample by 1h",
            "select s, max(x) m from r group by s",
            "select s, max($) m from t group by s",
            "select y from r union select x from u",
            "select x from u union select y from r",
            "select y from r union all select max(x) from u",
            "select max(x) from u union all select y from r",
            "select r.x from r join u on r.x = u.x",
            "select u.x from u join r on r.x = u.x",
            "select t.x from t join u on t.x = u.x and t.x > $",
            "select r.x from r asof join u",
            "select u.x from u asof join r",
            "select x, row_number() over (partition by s order by ts) n from r",
            "select x, sum($) over (partition by s order by ts) n from t",
            "select distinct x from t where x > $",
            "select distinct x from t where x in (select x from u where x > $)",
            "select r.x from r cross join json_each(r.j) e",
    })
    void aQueryIsSharedUnlessItDrawsARandomNumber(final String query) {
        assertThat(isShared(query, "0.5")).as(query).isTrue();
        assertThat(isShared(query, "rnd_double()")).as(query).isFalse();
    }

    /// A subquery over a row's own JSON answers the same each time, as it may not draw a random number.
    @Test
    void aQueryOverARowsJsonIsShared() {
        assertThat(isShared("select distinct (select count(*) from json_each(t.j) e where e.key > 'a') n from t", "1"))
                .isTrue();
        assertThatThrownBy(() -> isShared("select distinct (select max($) from json_each(t.j) e) n from t",
                "rnd_double()")).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot generate values in a scalar subquery");
    }

    /// Two uses on the right side of a step share their query, with nothing shared on its left.
    @ParameterizedTest
    @ValueSource(strings = {
            "select s from t union all select a.s from c a join c b on a.s = b.s",
            "select t.s from t join (select a.s from c a join c b on a.s = b.s) z on t.s = z.s",
            "select t.s from t asof join (select a.ts from c a union select b.ts from c b order by ts) z",
    })
    void twoUsesOnTheRightOfAStepAreShared(final String query) {
        assertThat(db.explain("with c as (select s, max(ts) ts from t group by s) " + query).lines()
                .filter(line -> line.strip().startsWith("Shared c"))).hasSize(2);
    }
}
