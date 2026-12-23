package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.SqlRows.columns;
import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A scalar subquery over the JSON of its own row: one value per row, whatever the row's array holds.
class JsonSubqueryTest {

    private static final String UNITS = "(select sum((i.value ->> 'qty')::long) from json_each(doc -> 'items') i)";

    @TempDir
    private Path root;
    private Cdb cdb;

    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        cdb.run("create table o (ts timestamp, id long, shop symbol, value long, doc json) timestamp(ts)"
                + " partition by day");
        cdb.run("""
                insert into o values
                ('2026-06-01T09:00:00Z', 1, 'n', 10, {"items":[{"sku":"lamp","qty":2,"tags":["home","light"]},
                                                             {"sku":"bulb","qty":4,"tags":["light"]}]}),
                ('2026-06-02T09:00:00Z', 2, 's', 20, {"items":[]}),
                ('2026-06-02T10:00:00Z', 3, 'n', 30, {"items":null}),
                ('2026-06-03T09:00:00Z', 4, 's', 40, {"items":[{"sku":"lamp","qty":1,"tags":[]}]}),
                ('2026-06-03T10:00:00Z', 5, 'n', 50, NULL)
                """);
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// Each row gets its own elements, in document order; a row without any gets the aggregates of no row.
    @Test
    void oneValuePerRow() {
        assertThat(rows(cdb.run("""
                select id, (select json_array_agg(i.value -> 'sku') from json_each(doc -> 'items') i) skus,
                  (select count() from json_each(doc -> 'items')) n,
                  coalesce((select json_array_agg(value) from json_each(doc -> 'items' ) where value ->> 'qty' = '1'),
                           []) ones
                from o
                """))).containsExactly("1|[\"lamp\",\"bulb\"]|2|[]", "2||0|[]", "3||0|[]",
                "4|[\"lamp\"]|1|[{\"sku\":\"lamp\",\"qty\":1,\"tags\":[]}]", "5||0|[]");
    }

    /// The elements rebuilt with fewer members and others computed, beside columns of the row.
    @Test
    void projectsAndFiltersElements() {
        assertThat(rows(cdb.run("""
                select id, (select json_array_agg(json_object('sku', i.value ->> 'sku', 'at', i.pos, 'shop', o.shop))
                            from json_each(doc -> 'items') i where (i.value ->> 'qty')::long > 2) kept
                from o where id in (1, 4)
                """))).containsExactly("1|[{\"sku\":\"bulb\",\"at\":1,\"shop\":\"n\"}]", "4|");
    }

    /// Every aggregate takes part, several in one expression, with DISTINCT, and around the row's own columns.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "count(distinct i.value ->> 'sku') | 2",
            "max((i.value ->> 'qty')::long) - min((i.value ->> 'qty')::long) | 2",
            "avg((i.value ->> 'qty')::double) * o.value | 30.0",
            "sum((i.value ->> 'qty')::long) + sum((i.value ->> 'qty')::long) | 12",
            "first(i.value ->> 'sku') | lamp",
            "last(i.value ->> 'sku') | bulb",
            "count_if(i.value ->> 'sku' = 'bulb') | 1",
            "case when count() > 1 then 'many' else shop end | many",
            "sum(o.value) | 20",
            "max(ts) = o.ts | true",
            "approx_median((i.value ->> 'qty')::long) >= 2 | true",
            "json_object_agg(i.value ->> 'sku', i.value -> 'qty') | {\"lamp\":2,\"bulb\":4}",
    })
    void everyAggregate(final String aggregate, final String expected) {
        assertThat(rows(cdb.run("select (select " + aggregate + " from json_each(doc -> 'items') i) x from o"
                + " where id = 1"))).containsExactly(expected);
    }

    /// An element's `value`, `pos` and `key` are the subquery's even where the table has a column of that name; the
    /// table's is there under its alias.
    @Test
    void innerNamesHideOuterOnes() {
        assertThat(rows(cdb.run("select (select json_array_agg(value ->> 'qty') from json_each(doc -> 'items')"
                + " where o.value = 10) x from o where id = 1"))).containsExactly("[\"2\",\"4\"]");
        assertThat(rows(cdb.run("select (select max(key) from json_each(doc)) k from o where id = 1")))
                .containsExactly("items");
    }

    /// In WHERE, in both sides of a comparison, in CASE, as a GROUP BY key, in ORDER BY, HAVING and an aggregate.
    @Test
    void everyClause() {
        assertThat(rows(cdb.run("select id from o where " + UNITS + " > 1"))).containsExactly("1");
        assertThat(rows(cdb.run("select id from o where " + UNITS + " is null"))).containsExactly("2", "3", "5");
        assertThat(rows(cdb.run("select id from o where ts >= '2026-06-03' and " + UNITS + " = 1")))
                .containsExactly("4");
        assertThat(rows(cdb.run("select id from o order by coalesce(" + UNITS + ", 0) desc, id desc limit 3")))
                .containsExactly("1", "4", "5");
        assertThat(rows(cdb.run("select shop, sum(" + UNITS + ") u from o group by shop order by shop")))
                .containsExactly("n|6", "s|1");
        assertThat(rows(cdb.run("select " + UNITS + " u, count() from o group by u order by u")))
                .containsExactly("|3", "1|1", "6|1");
        assertThat(rows(cdb.run("select " + UNITS + " u, count() c from o group by " + UNITS + " having " + UNITS
                + " > 1"))).containsExactly("6|1");
        assertThat(rows(cdb.run("select ts, max(" + UNITS + ") m from o sample by 1d")))
                .containsExactly("2026-06-01T00:00:00Z|6", "2026-06-02T00:00:00Z|", "2026-06-03T00:00:00Z|1");
        assertThat(rows(cdb.run("select distinct " + UNITS + " > 0 x from o order by x")))
                .containsExactly("false", "true");
        assertThat(rows(cdb.run("select id, row_number() over (order by ts) r, " + UNITS + " u from o limit 1")))
                .containsExactly("1|1|6");
        assertThat(rows(cdb.run("select a.id, b.id from o a join o b on a.id = b.id"
                + " and (select count() from json_each(b.doc -> 'items')) = 1"))).containsExactly("4|4");
    }

    /// Beside an aggregate and without a GROUP BY, a subquery that reads a column is a key, as any such expression
    /// is, and one that reads none is not.
    @Test
    void implicitGroupBy() {
        assertThat(rows(cdb.run("select (select count() from json_each(doc -> 'items')) n, count() c from o"
                + " order by n"))).containsExactly("0|3", "1|1", "2|1");
        assertThat(rows(cdb.run("select (select count() from json_each([7, 8])) n, count() c from o")))
                .containsExactly("2|5");
        assertThatThrownBy(() -> cdb.run("select shop, (select count() from json_each(first(doc) -> 'items')) n"
                + " from o"))
                .isInstanceOf(CdbException.class).hasMessageContaining("cannot use aggregate here");
        assertThat(rows(cdb.run("select shop, (select count() from json_each(d -> 'items')) n"
                + " from (select shop, first(doc) d from o group by shop) order by shop")))
                .containsExactly("n|2", "s|0");
    }

    /// Two subqueries that differ only inside are two keys, two aggregates and two sort orders; so are two INs over
    /// different subqueries.
    @Test
    void subqueriesThatDifferInsideStayApart() {
        assertThat(rows(cdb.run("""
                select sum((select count() from json_each(doc -> 'items'))) a,
                       sum((select count() from json_each(doc))) b from o
                """))).containsExactly("3|4");
        cdb.run("create table ids (ts timestamp, a long, b long) timestamp(ts) partition by day");
        cdb.run("insert into ids values ('2026-06-01T00:00:00Z', 1, 2)");
        assertThat(rows(cdb.run("select id from o where id in (select a from ids) or id in (select b from ids)")))
                .containsExactly("1", "2");
        assertThatThrownBy(() -> cdb.run("select id in (select a from ids) x from o")).isInstanceOf(CdbException.class);
    }

    /// Several `json_each` joined, a condition on the join, a left join, and an object's members.
    @Test
    void joinedArrays() {
        assertThat(rows(cdb.run("""
                select id, (select json_array_agg(i.value ->> 'sku' || ':' || json_extract(t.value, '$'))
                            from json_each(doc -> 'items') i cross join json_each(i.value -> 'tags') t) x
                from o where id in (1, 4)
                """)))
                .containsExactly("1|[\"lamp:home\",\"lamp:light\",\"bulb:light\"]", "4|");
        assertThat(rows(cdb.run("""
                select id, (select count() from json_each(doc -> 'items') i
                            left join json_each(i.value -> 'tags') t on true) n,
                  (select count() from json_each(doc -> 'items') i join json_each(i.value -> 'tags') t
                   on t.pos = i.pos) same
                from o where id in (1, 4)
                """))).containsExactly("1|3|1", "4|1|0");
        assertThat(rows(cdb.run("select (select json_array_agg(key) from json_each(doc -> 'items' -> 0)) k from o"
                + " where id = 1"))).containsExactly("[\"sku\",\"qty\",\"tags\"]");
    }

    /// A subquery inside a subquery reads the element around it and the row around both.
    @Test
    void nested() {
        assertThat(rows(cdb.run("""
                select id, (select json_array_agg(json_object('sku', i.value ->> 'sku',
                              'tags', (select json_array_agg(json_object('t', t.value, 'id', id,
                                                                         'sku', i.value ->> 'sku'))
                                       from json_each(i.value -> 'tags') t)))
                            from json_each(doc -> 'items') i
                            where (select count() from json_each(i.value -> 'tags')) < 2) x
                from o where id in (1, 2, 4)
                """))).containsExactly(
                "1|[{\"sku\":\"bulb\",\"tags\":[{\"t\":\"light\",\"id\":1,\"sku\":\"bulb\"}]}]", "2|",
                "4|[{\"sku\":\"lamp\",\"tags\":null}]");
        assertThat(rows(cdb.run("select count() from o cross join json_each((select json_array_agg(i.value)"
                + " from json_each(doc -> 'items') i where i.pos > 0)) e"))).containsExactly("1");
        assertThat(rows(cdb.run("select id, json_any(doc -> 'items', i => i.qty > 3) a,"
                + " (select count_if(json_any(i.value -> 'tags', t => t = 'light')) from json_each(doc -> 'items') i) l"
                + " from o where id = 1"))).containsExactly("1|true|2");
    }

    /// Without a table, and in an INSERT's values and query.
    @Test
    void withoutATableAndInInsert() {
        assertThat(rows(cdb.run("select (select sum(value::long) from json_each([1, 2, 39])) x")))
                .containsExactly("42");
        cdb.run("insert into o values ('2026-06-05T00:00:00Z', 6, 'x',"
                + " (select max(value::long) from json_each([5, 6])),"
                + " (select json_array_agg(pos) from json_each([9, 9])))");
        cdb.run("insert into o select dateadd('d', 7, ts), id + 10, shop, " + UNITS + ", doc from o where id = 1");
        assertThat(rows(cdb.run("select id, value, doc from o where id = 6 or id = 11 order by id")))
                .startsWith("6|6|[0,1]").last().asString().startsWith("11|6|");
    }

    /// UPDATE sets an array to its changed elements, only on the rows its own subquery keeps; DELETE filters by one.
    @Test
    void updateAndDelete() {
        assertThat(cdb.run("""
                update o set doc = json_set(doc, '$.items',
                  (select json_array_agg(json_set(i.value, '$.qty', (i.value ->> 'qty')::long * 10))
                   from json_each(doc -> 'items') i))
                where (select count() from json_each(doc -> 'items')) > 0
                """).updateCount()).isEqualTo(2);
        assertThat(rows(cdb.run("select id, " + UNITS + " from o"))).containsExactly("1|60", "2|", "3|", "4|10", "5|");
        assertThat(cdb.run("delete from o where " + UNITS + " = 10").updateCount()).isEqualTo(1);
        assertThat(rows(cdb.run("select id from o"))).containsExactly("1", "2", "3", "5");
    }

    /// Text that is no JSON, a scalar and NULL have no elements, as in FROM; an object's members are its elements.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {"'[1,' | 0", "JSON: 7 | 0", "NULL | 0", "'[]' | 0",
            "{\"a\":1,\"b\":2} | 2", "'[null]' | 1"})
    void whatHasElements(final String array, final long expected) {
        assertThat(cdb.run("select (select count() from json_each(" + array + ")) n").getLong(0, 0))
                .isEqualTo(expected);
    }

    /// The answer is the joined and grouped form's over more rows and elements than a page holds, on every partition.
    @Test
    void agreesWithTheJoinedForm() {
        cdb.run("create table big (ts timestamp, id long, doc json) timestamp(ts) partition by day");
        cdb.run("insert into big select timestamp_sequence('2026-01-01', 120000000), x, case when x % 7 = 0 then null"
                + " else json_object('a', json_array(x, x % 13, x * 3), 'pad', 'p') end from long_sequence(5000)");
        final String wide = "[" + "3,".repeat(2999) + "4]";
        cdb.run("insert into big values ('2026-02-01T00:00:00Z', 5001, '{\"a\":" + wide + "}')");
        final List<String> joined = rows(cdb.run("""
                select id, sum(e.value::long) s, count() n, max(e.pos) p, json_array_agg(e.value) a
                from big cross join json_each(doc -> 'a') e where e.value != 5 group by id order by id
                """));
        final List<String> subquery = rows(cdb.run("""
                select * from (select id, (select sum(e.value::long) from json_each(doc -> 'a') e where e.value != 5) s,
                  (select count() from json_each(doc -> 'a') e where e.value != 5) n,
                  (select max(e.pos) from json_each(doc -> 'a') e where e.value != 5) p,
                  (select json_array_agg(e.value) from json_each(doc -> 'a') e where e.value != 5) a from big)
                where n > 0 order by id
                """));
        assertThat(subquery).hasSizeGreaterThan(4000).isEqualTo(joined);
    }

    /// The column takes the name and the type of the subquery's one item.
    @Test
    void columnNameAndType() {
        assertThat(columns(cdb.run("select (select count() n from json_each(doc)), (select json_array_agg(value)"
                + " from json_each(doc)), (select max(pos) from json_each(doc)) + 1 from o")))
                .containsExactly("n:LONG", "json_array_agg(value):JSON", "(select) + 1:LONG");
        assertThat(String.join("\n", rows(cdb.run("explain select id from o where (select count() from json_each(doc)"
                + " where pos > 0) = 1")))).contains("each_query(", "json_each($1) filter >($2, 0)", "count()");
    }

    /// Anything that is not one aggregate expression over the row's own JSON is refused with what is taken.
    @ParameterizedTest
    @ValueSource(strings = {
            "(select max(id) from o)",
            "(select 1)",
            "(select value from json_each(doc))",
            "(select count(), max(pos) from json_each(doc))",
            "(select * from json_each(doc))",
            "(select count() from json_each(doc) group by pos)",
            "(select count() from json_each(doc) order by 1)",
            "(select count() from json_each(doc) limit 1)",
            "(select distinct count() from json_each(doc))",
            "(select count() from json_each(doc) having count() > 1)",
            "(select count() from json_each(doc) sample by 1d)",
            "(select count() from json_each(doc) union select 1)",
            "(with w as (select 1) select count() from json_each(doc))",
            "(select count() from json_each(doc) i join o b on b.id = i.pos)",
            "(select count() from long_sequence(3))",
            "(select count() from json_each(doc) where pos)",
            "(select count() from json_each(doc) where nosuch = 1)",
            "(select count() + pos from json_each(doc))",
            "(select sum(count()) from json_each(doc))",
            "(select sum(rnd_double()) from json_each(doc))",
            "(select row_number() over () from json_each(doc))",
            "(select count() from json_each(doc) where pos in (select id from o))",
            "(select count() from json_each(id))",
            "(select count() from json_each(doc, doc))",
            "(select sum(value) from json_each(doc))",
            "(select json_array_agg(distinct value) from json_each(doc))",
    })
    void refusals(final String subquery) {
        assertThatThrownBy(() -> cdb.run("select " + subquery + " x from o")).isInstanceOf(CdbException.class);
    }

    /// The refusals a writer meets first say what to write instead.
    @Test
    void refusalsSayWhatIsTaken() {
        assertThatThrownBy(() -> cdb.run("select (select value from json_each(doc)) x from o"))
                .hasMessageContaining("first(x)");
        assertThatThrownBy(() -> cdb.run("select (select max(id) from o) x")).hasMessageContaining("json_each");
        assertThatThrownBy(() -> cdb.run("select shop, count() c, (select count() from json_each(doc)) n from o"
                + " group by shop")).hasMessageContaining("outside GROUP BY");
    }

    /// Eighty levels, near the most the parser lets through, plan and run on a default stack; past it the statement is
    /// refused.
    @Test
    void deepNestingPlansAndRuns() {
        final int levels = 80;
        final String sql = "select " + "(select max(value::long) + ".repeat(levels) + "1"
                + " from json_each([1]))".repeat(levels) + " x";
        assertThat(cdb.run(sql).getLong(0, 0)).isEqualTo(levels + 1L);
        assertThatThrownBy(() -> cdb.run("select " + "(select count() + ".repeat(300) + "1"
                + " from json_each([1]))".repeat(300) + " x")).isInstanceOf(CdbException.class)
                .hasMessageContaining("depth limit");
    }

    /// A cancel ends a chain that multiplies one document's elements without end in sight, in a subquery, in FROM and
    /// in an UPDATE.
    @ParameterizedTest
    @Timeout(60)
    @ValueSource(strings = {
            "select (select count() from json_each(doc) a cross join json_each(doc) b cross join json_each(doc) c) x"
                    + " from o where id = 9",
            "select count() from o cross join json_each(doc) a cross join json_each(doc) b cross join json_each(doc) c"
                    + " where id = 9 and c.pos < 0",
            "update o set value = (select count() from json_each(doc) a cross join json_each(doc) b"
                    + " cross join json_each(doc) c) where id = 9"})
    void cancelEndsAChain(final String sql) throws InterruptedException {
        cdb.run("insert into o values ('2026-06-09T00:00:00Z', 9, 'x', 0, '[" + "1,".repeat(9999) + "1]')");
        final CdbCancel cancel = new CdbCancel();
        final CountDownLatch done = new CountDownLatch(1);
        final Thread canceller = Thread.ofVirtual().name("canceller").start(() -> {
            try {
                // the query cannot end by itself: 10^12 rows
                if (!done.await(300, TimeUnit.MILLISECONDS)) {
                    cancel.cancel();
                }
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        assertThatThrownBy(() -> cdb.run(sql, 0L, 0, cancel)).isInstanceOf(CdbException.class)
                .hasMessageContaining("cancel");
        done.countDown();
        canceller.join(10_000L);
        assertThat(rows(cdb.run("select value from o where id = 9"))).containsExactly("0");
    }
}
