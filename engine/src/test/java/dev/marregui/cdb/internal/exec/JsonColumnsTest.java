package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.SqlRows.columns;
import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `json_each(x COLUMNS(name TYPE, …))`: an element's members as typed columns, the same plan and rows as the
/// expressions over `value` written out.
class JsonColumnsTest {

    private static final String ITEMS = "json_each(o.doc -> 'items' columns(sku varchar, qty long, tags json)) i";

    @TempDir
    private Path root;
    private Cdb cdb;

    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        cdb.run("create table o (ts timestamp, id long, shop symbol, qty long, doc json) timestamp(ts)"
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

    /// `*` gives the named columns only, in the order and case written, each of its type.
    @Test
    void starGivesTheTypedColumns() {
        final String each = "json_each([{\"b\":1.5,\"a\":\"x\",\"C\":true,\"d\":[1]}] columns(a string, b double,"
                + " C boolean, d json, t timestamp, s symbol, n int))";
        assertThat(columns(cdb.run("select * from " + each))).containsExactly("a:VARCHAR", "b:DOUBLE", "C:BOOLEAN",
                "d:JSON", "t:TIMESTAMP", "s:SYMBOL", "n:LONG");
        assertThat(rows(cdb.run("select * from " + each))).containsExactly("x|1.5|true|[1]|||");
    }

    /// Each type plans exactly as the expression over `value` it stands for, with several columns and with one.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "json | value -> 'a' | value",
            "varchar | value ->> 'a' | json_extract(value, '$')",
            "long | (value ->> 'a')::long | json_extract(value, '$')::long",
            "double precision | (value ->> 'a')::double | json_extract(value, '$')::double",
            "boolean | (value ->> 'a')::boolean | json_extract(value, '$')::boolean",
            "timestamp | (value ->> 'a')::timestamp | json_extract(value, '$')::timestamp",
            "symbol | (value ->> 'a')::symbol | json_extract(value, '$')::symbol"})
    void sameAsTheLongForm(final String type, final String member, final String whole) {
        final String from = " from o cross join json_each(doc -> 'items'";
        same("select a" + from + " columns(a " + type + ", b long))", "select " + member + " a" + from + ")");
        same("select a" + from + " columns(a " + type + "))", "select case when json_type(value) = 'object' then "
                + member + " else " + whole + " end a" + from + ")");
    }

    /// Every type over a right value, a text holding one, a wrong kind, JSON null and a missing member: what does not
    /// convert is NULL (false for BOOLEAN), never an error, and no row is lost.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "long | 7 | 7", "long | \"7\" | 7", "long | 1.5 | ''", "long | \"x\" | ''", "long | true | ''",
            "long | [7] | ''", "long | {} | ''", "long | null | ''", "long | 9223372036854775807 | 9223372036854775807",
            "long | 9223372036854775808 | ''", "long | -3 | -3", "long | \"\" | ''",
            "double | 1.5 | 1.5", "double | 2 | 2.0", "double | \"1e3\" | 1000.0", "double | \"x\" | ''",
            "double | null | ''", "double | [] | ''",
            "boolean | true | true", "boolean | false | false", "boolean | \"true\" | true", "boolean | null | false",
            "boolean | \"x\" | false",
            "varchar | \"a\\nb\" | 'a\nb'", "varchar | \"\" | ''", "varchar | 7 | 7", "varchar | true | true",
            "varchar | null | ''", "varchar | [1,2] | [1,2]", "varchar | {\"k\":1} | {\"k\":1}",
            "symbol | \"s\" | s", "symbol | null | ''",
            "timestamp | \"2026-06-01T09:00:00Z\" | 2026-06-01T09:00:00Z", "timestamp | \"x\" | ''",
            "timestamp | null | ''",
            "json | \"a\" | '\"a\"'", "json | null | null", "json | {\"k\":[1]} | {\"k\":[1]}"})
    void valuesOfEachType(final String type, final String json, final String expected) {
        final String missing = "boolean".equals(type) ? "false" : "";
        final String document = "[{\"a\":" + json + "},{\"b\":1}]";
        assertThat(rows(cdb.run("select a from json_each('" + document + "' columns(a " + type + ", b long))")))
                .containsExactly(expected, missing);
        assertThat(rows(cdb.run("select * from json_each('" + document + "' columns(a " + type + "))")))
                .containsExactly(expected, missing);
    }

    /// One column over plain values takes the elements themselves; an object among them still gives its member, and a
    /// string comes without its quotes.
    @Test
    void oneColumnTakesPlainElements() {
        assertThat(rows(cdb.run("select * from json_each([1,2.5,\"3\",\"x\",null,true,[4],{\"n\":5},{\"m\":6}]"
                + " columns(n double))"))).containsExactly("1.0", "2.5", "3.0", "", "", "", "", "5.0", "");
        assertThat(rows(cdb.run("select * from json_each([\"a\\\"b\",\"\",1,null,[1,\"x\"],{\"s\":\"in\"}]"
                + " columns(s varchar))"))).containsExactly("a\"b", "", "1", "", "[1,\"x\"]", "in");
        assertThat(rows(cdb.run("select * from json_each([\"a\",null,{\"j\":[1]},{}] columns(j json))")))
                .containsExactly("\"a\"", "null", "[1]", "");
        assertThat(rows(cdb.run("select * from json_each([\"2026-06-01\"] columns(t timestamp))")))
                .containsExactly("2026-06-01T00:00:00Z");
        assertThat(rows(cdb.run("select sum(n) from json_each([1,2,3] columns(n long))"))).containsExactly("6");
    }

    /// Several columns read members only: a plain element gives a row of NULLs.
    @Test
    void severalColumnsReadMembersOnly() {
        assertThat(rows(cdb.run("select * from json_each([1,\"a\",null,[2],{\"a\":3}] columns(a long, b varchar))")))
                .containsExactly("|", "|", "|", "|", "3|");
    }

    /// Over an object, each member's value is the element, and `key` says which.
    @Test
    void overAnObjectsMembers() {
        assertThat(rows(cdb.run("select key, qty, at from json_each({\"lamp\":{\"qty\":2,\"at\":\"a\"},\"bulb\":{}}"
                + " columns(qty long, at varchar))"))).containsExactly("lamp|2|a", "bulb||");
        assertThat(rows(cdb.run("select key, n from json_each({\"a\":1,\"b\":\"2\"} columns(n long))")))
                .containsExactly("a|1", "b|2");
    }

    /// A name is the member's literal key: quoted it may hold a dot, a space, a `$` or a quote, and its case counts;
    /// references to the column ignore case as they do for any other.
    @Test
    void namesAreLiteralKeys() {
        assertThat(rows(cdb.run("""
                select "ship.to", "$x", "a b", "it's", QTY, "é"
                from json_each([{"ship.to":"x","ship":{"to":"no"},"$x":1,"a b":2,"it's":3,"qty":4,"Qty":5,"é":6}]
                  columns("ship.to" varchar, "$x" long, "a b" long, "it's" long, Qty long, "é" long))
                """))).containsExactly("x|1|2|3|5|6");
        assertThat(rows(cdb.run("select * from json_each([{\"qty\":4}] columns(QTY long))"))).containsExactly("");
        assertThat(rows(cdb.run("select * from json_each([{\"a\":1,\"a\":2}] columns(a long, b long))")))
                .isEqualTo(rows(cdb.run("select (value ->> 'a')::long, (value ->> 'b')::long"
                        + " from json_each([{\"a\":1,\"a\":2}])")));
    }

    /// `pos`, `key` and `value` are read by name though `*` leaves them out, and a column of one of these names hides
    /// its own `json_each`'s only.
    @Test
    void positionKeyAndValue() {
        assertThat(rows(cdb.run("select pos, i.value ->> 'sku', i.*, key from o cross join " + ITEMS
                + " where id = 1"))).containsExactly("0|lamp|lamp|2|[\"home\",\"light\"]|",
                "1|bulb|bulb|4|[\"light\"]|");
        assertThat(rows(cdb.run("select t.pos, t.KEY, t.value, pos from json_each([{\"pos\":7,\"key\":\"k\","
                + "\"value\":1.5}] columns(value double, pos long, key varchar)) t"))).containsExactly("7|k|1.5|7");
        assertThat(rows(cdb.run("select a.value, b.value, b.pos from json_each([{\"value\":[8,9]}]"
                + " columns(value json, x long)) a cross join json_each(a.value) b"))).containsExactly("[8,9]|8|0",
                "[8,9]|9|1");
    }

    /// `*` over several sources keeps each `json_each`'s columns in its place; `t.*` gives one's.
    @Test
    void starsOverSeveralSources() {
        final String from = " from (select id from o where id = 4) o cross join json_each([{\"a\":1,\"b\":2}]"
                + " columns(b long, a long)) x cross join json_each([3]) y cross join json_each([4] columns(n long)) z";
        assertThat(columns(cdb.run("select *" + from))).containsExactly("id:LONG", "b:LONG", "a:LONG", "pos:LONG",
                "key:VARCHAR", "value:JSON", "n:LONG");
        assertThat(rows(cdb.run("select *" + from))).containsExactly("4|2|1|0||3|4");
        assertThat(rows(cdb.run("select z.*, x.*" + from))).containsExactly("4|2|1");
    }

    /// A name a table has too must say which it means, as any two tables' do.
    @Test
    void aTablesColumnOfTheSameName() {
        assertThat(rows(cdb.run("select id, o.qty, i.qty from o cross join " + ITEMS))).containsExactly("1|10|2",
                "1|10|4", "4|40|1");
        assertThatThrownBy(() -> cdb.run("select qty from o cross join " + ITEMS)).isInstanceOf(CdbException.class)
                .hasMessageContaining("ambiguous");
        assertThat(rows(cdb.run("select json_each.qty from o cross join json_each(doc -> 'items' columns(qty long))"
                + " where id = 4"))).containsExactly("1");
    }

    /// Every clause reads a typed column as it reads the expression, plan and rows.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "select i.sku x, i.qty y | where i.qty > 1 and i.sku like 'l%'",
            "select i.sku x, sum(i.qty) y, count() n | group by i.sku order by i.sku",
            "select i.sku x, sum(i.qty) y | order by y desc, x",
            "select i.sku x, i.qty + 1 y | order by i.qty desc, i.sku",
            "select distinct i.sku x | order by x",
            "select i.sku x, max(i.qty) y | group by i.sku having max(i.qty) > 2 and i.sku <> 'z'",
            "select o.ts ts, sum(i.qty) y | sample by 1d",
            "select o.ts ts, i.sku x, count() y | sample by 1d",
            "select id x, row_number() over (partition by i.sku order by i.pos) y | order by id, i.pos",
            "select id x, json_any(i.tags, t => t = 'home') y | where json_contains(i.tags, 'light')",
            "select id x, sum(i.qty) over (partition by i.sku) y | where i.qty is not null",
            "select count(distinct i.sku) x, json_array_agg(i.qty) y, count_if(i.qty > 1) z | where o.qty < 50",
            "select case when i.qty > 2 then i.sku else 'few' end x | where i.sku in ('lamp', 'bulb')",
            "select i.sku x | where i.qty in (select id from o) and o.ts >= '2026-06-02'",
            "select i.qty x | where i.qty between 2 and 4 order by 1 limit 1"})
    void everyClauseReadsThem(final String select, final String clauses) {
        final String shortForm = select + " from o cross join " + ITEMS + " " + clauses;
        final String longForm = shortForm.replace(ITEMS, "json_each(o.doc -> 'items') i")
                .replace("i.sku", "(i.value ->> 'sku')").replace("i.qty", "((i.value ->> 'qty')::long)")
                .replace("i.tags", "(i.value -> 'tags')");
        same(shortForm, longForm);
        assertThat(rows(cdb.run(shortForm))).isNotEmpty();
    }

    /// Grouped rows read a key by its bare and its qualified name; a column that is no key is refused.
    @Test
    void groupKeys() {
        final String from = " from o cross join " + ITEMS;
        assertThat(rows(cdb.run("select i.sku, count()" + from + " group by sku order by sku"))).containsExactly(
                "bulb|1", "lamp|2");
        assertThat(rows(cdb.run("select sku, i.sku || '!', count()" + from + " group by i.sku order by i.sku")))
                .containsExactly("bulb|bulb!|1", "lamp|lamp!|2");
        assertThatThrownBy(() -> cdb.run("select i.qty, count()" + from + " group by sku"))
                .isInstanceOf(CdbException.class).hasMessageContaining("outside GROUP BY");
        assertThatThrownBy(() -> cdb.run("select nope, count()" + from + " group by sku"))
                .isInstanceOf(CdbException.class);
    }

    /// A join's condition reads them: after an inner join with `json_each`, and in a join of a table to its right.
    @Test
    void joinConditions() {
        assertThat(rows(cdb.run("select id from o join " + ITEMS + " on i.sku = 'lamp' and i.qty > 1")))
                .containsExactly("1");
        cdb.run("create table stock (sku varchar, left_over long)");
        cdb.run("insert into stock values ('lamp', 9), ('cord', 1)");
        assertThat(rows(cdb.run("select id, i.sku, s.left_over, i.pos from o cross join " + ITEMS
                + " left join stock s on s.sku = i.sku order by id, i.pos"))).containsExactly("1|lamp|9|0",
                "1|bulb||1", "4|lamp|9|0");
        assertThat(columns(cdb.run("select * from json_each([{\"a\":1,\"b\":2}] columns(a long, b long)) i"
                + " join stock s on i.a < s.left_over"))).containsExactly("a:LONG", "b:LONG", "sku:VARCHAR",
                "left_over:LONG");
    }

    /// A left join keeps an empty array, a JSON null and a NULL document with every typed column NULL.
    @Test
    void leftJoinKeepsRowsWithoutElements() {
        assertThat(rows(cdb.run("select id, i.* from o left join " + ITEMS + " on true where id > 1")))
                .containsExactly("2|||", "3|||", "4|lamp|1|[]", "5|||");
        assertThat(rows(cdb.run("select id, i.n from o left join json_each(doc -> 'items' columns(n json)) i on true"
                + " where id in (2, 5)"))).containsExactly("2|", "5|");
    }

    /// An empty array, a scalar, NULL and text that is not JSON give no row, as without COLUMNS.
    @ParameterizedTest
    @ValueSource(strings = {"[]", "{}", "JSON: 7", "NULL", "'[1,'", "'no json'", "''"})
    void documentsWithoutElements(final String document) {
        assertThat(rows(cdb.run("select * from json_each(" + document + " columns(a long))"))).isEmpty();
        assertThat(rows(cdb.run("select count() from json_each(" + document + " columns(a long, b json))")))
                .containsExactly("0");
    }

    /// A later `json_each` reads an earlier one's typed column, and the chain gives the long form's plan.
    @Test
    void chains() {
        final String chain = "select id, i.sku, t.tag from o cross join " + ITEMS
                + " cross join json_each(i.tags columns(tag varchar)) t";
        assertThat(rows(cdb.run(chain))).containsExactly("1|lamp|home", "1|lamp|light", "1|bulb|light");
        same(chain, "select id, i.value ->> 'sku' sku, case when json_type(t.value) = 'object' then t.value ->> 'tag'"
                + " else json_extract(t.value, '$') end tag from o cross join json_each(o.doc -> 'items') i"
                + " cross join json_each(i.value -> 'tags') t");
    }

    /// A scalar subquery over the row's own array: its typed columns come before the row's of the same name, its
    /// captures and a second `json_each` keep their places.
    @Test
    void scalarSubqueries() {
        assertThat(rows(cdb.run("select id, (select sum(qty) from " + ITEMS + ") n from o"))).containsExactly("1|6",
                "2|", "3|", "4|1", "5|");
        assertThat(rows(cdb.run("select id, (select sum(i.qty * o.qty) + o.id from " + ITEMS
                + " where i.sku <> shop and i.qty > 1) n from o where id in (1, 4)"))).containsExactly("1|61", "4|");
        assertThat(rows(cdb.run("select id, (select json_array_agg(t.tag) from " + ITEMS
                + " cross join json_each(i.tags columns(tag varchar)) t where i.qty < o.qty) tags from o"
                + " where id = 1"))).containsExactly("1|[\"home\",\"light\",\"light\"]");
        assertThat(rows(cdb.run("select id from o where (select max(qty) from " + ITEMS + ") > 2")))
                .containsExactly("1");
        same("select (select sum(i.qty) from " + ITEMS + " where i.sku = shop) n from o",
                "select (select sum((i.value ->> 'qty')::long) from json_each(o.doc -> 'items') i"
                        + " where i.value ->> 'sku' = shop) n from o");
        assertThatThrownBy(() -> cdb.run("select (select sum(qty) + i.qty from " + ITEMS + ") from o"))
                .isInstanceOf(CdbException.class).hasMessageContaining("outside an aggregate");
    }

    /// A scalar subquery reads the typed columns of the rows around it, beside its own of the same name, with the rows
    /// the long form gives. It takes each as one value of the outer row, so here only the plans may differ.
    @Test
    void scalarSubqueriesReadOuterTypedColumns() {
        final String typed = "select i.sku, (select json_array_agg(t.tag || i.sku || i.qty || o.id)"
                + " from json_each(i.tags columns(tag varchar)) t where i.qty > 1) a from o cross join " + ITEMS;
        assertThat(rows(cdb.run(typed))).containsExactly("lamp|[\"homelamp21\",\"lightlamp21\"]",
                "bulb|[\"lightbulb41\"]", "lamp|");
        assertThat(rows(cdb.run("select i.n, (select sum(n) + i.n from json_each([1,2] columns(n long))) s"
                + " from json_each([{\"n\":10},{\"n\":20},{}] columns(n long, m long)) i"))).containsExactly("10|13",
                "20|23", "|");
    }

    /// The plan equals the long form's over a left join, an inner join's condition, and tables joined after it, in
    /// `WHERE` terms that go below a join too.
    @Test
    void joinsPlanAsTheLongForm() {
        cdb.run("create table stock (sku varchar, left_over long)");
        cdb.run("insert into stock values ('lamp', 9), ('cord', 1)");
        final String select = "select o.id id, i.sku sku, i.qty qty from o ";
        for (final String rest : List.of("left join " + ITEMS + " on true", "join " + ITEMS + " on i.qty > 1",
                "cross join " + ITEMS + " join stock s on s.sku = i.sku where i.qty > 1 and s.left_over = 9",
                "left join " + ITEMS + " on true left join stock s on s.sku = i.sku and i.qty = 1 where o.id > 1")) {
            same(select + rest, (select + rest).replace(ITEMS, "json_each(o.doc -> 'items') i")
                    .replace("i.sku", "(i.value ->> 'sku')").replace("i.qty", "((i.value ->> 'qty')::long)"));
            assertThat(rows(cdb.run(select + rest))).as(rest).isNotEmpty();
        }
    }

    /// Through a subquery, a common table expression and a set operation they are ordinary columns, `LATEST ON` and a
    /// window's order included.
    @Test
    void asASubquerysColumns() {
        final String from = " from o cross join " + ITEMS;
        assertThat(rows(cdb.run("with e as (select o.ts, i.*" + from + ") select sku, sum(qty) from e order by sku")))
                .containsExactly("bulb|4", "lamp|3");
        assertThat(rows(cdb.run("select id, sku from (select ts, id, i.sku sku" + from
                + ") latest on ts partition by sku order by sku"))).containsExactly("1|bulb", "4|lamp");
        assertThat(rows(cdb.run("select sku, row_number() over (order by qty desc) n from (select i.*" + from
                + ") order by n"))).containsExactly("bulb|1", "lamp|2", "lamp|3");
        assertThat(rows(cdb.run("select * from json_each([1] columns(n long)) union all"
                + " select * from json_each([2.5] columns(n double))"))).containsExactly("1.0", "2.5");
        assertThat(rows(cdb.run("select id from o where id in (select n from json_each([2,4,9] columns(n long)))")))
                .containsExactly("2", "4");
    }

    /// `INSERT … SELECT *` writes them to a table of their types.
    @Test
    void insertSelect() {
        cdb.run("create table line (ts timestamp, sku symbol, qty long, price double, gift boolean, at timestamp,"
                + " tags json) timestamp(ts) partition by day");
        cdb.run("""
                insert into line select '2026-06-05'::timestamp, i.* from json_each(
                  [{"sku":"lamp","qty":2,"price":9.5,"gift":true,"at":"2026-06-01T09:00:00Z","tags":["a"]},{"sku":7}]
                  columns(sku symbol, qty long, price double, gift boolean, at timestamp, tags json)) i
                """);
        assertThat(rows(cdb.run("select sku, qty, price, gift, at, tags from line"))).containsExactly(
                "lamp|2|9.5|true|2026-06-01T09:00:00Z|[\"a\"]", "7|||false||");
    }

    /// The word stays free: a table, a column and an alias may be called `columns`.
    @Test
    void columnsIsStillAName() {
        cdb.run("create table columns (columns json)");
        cdb.run("insert into columns values ([1,2])");
        assertThat(rows(cdb.run("select columns.columns from columns cross join"
                + " json_each(columns.columns COLUMNS(columns long)) c where c.columns = 2"))).containsExactly("[1,2]");
        assertThat(rows(cdb.run("select columns from columns"))).containsExactly("[1,2]");
        assertThat(rows(cdb.run("select columns.value from json_each([3]) columns"))).containsExactly("3");
    }

    /// A column for each of many members, over more elements than a page holds.
    @Test
    void manyColumnsAcrossPages() {
        final int width = 60;
        final int count = 2500;
        final StringBuilder element = new StringBuilder("{");
        final StringBuilder named = new StringBuilder();
        final StringBuilder sums = new StringBuilder();
        for (int c = 0; c < width; c++) {
            final String separator = c == 0 ? "" : ",";
            element.append(separator).append("\"c").append(c).append("\":").append(c);
            named.append(separator).append('c').append(c).append(" long");
            sums.append(c == 0 ? "" : "+").append('c').append(c);
        }
        final String document = "[" + (element + "},").repeat(count - 1) + element + "}]";
        assertThat(rows(cdb.run("select count(), sum(" + sums + "), max(pos) from json_each('" + document
                + "' columns(" + named + "))"))).containsExactly(count + "|" + (long) count * width * (width - 1) / 2
                + "|" + (count - 1));
    }

    /// What the planner refuses: a name given twice whatever its case, a type cdb has not, a typed column where only a
    /// stored one serves.
    @Test
    void refusals() {
        refused("select * from json_each([1] columns(a long, b long, A json))", "cannot repeat column name [name=A]",
                "A json");
        refused("select * from json_each([1] columns(\"\u03a3\" long, x long, \"\u03c2\" long))",
                "cannot repeat column name [name=\u03c2]", "\"\u03c2\" long");
        refused("select * from json_each([1] columns(a long, b interval))",
                "unsupported type [type=INTERVAL, use=VARCHAR]", "b interval");
        refused("select * from json_each([1] columns(a nope))", "unsupported type", "a nope");
        refused("select (select count() from json_each(doc columns(a long, a long))) from o", "cannot repeat column",
                "a long))");
        refused("select sku from json_each([1] columns(a long))", "cannot find column", "sku");
        refused("select * from json_each([1] columns(a long)) t where t.b = 1", "cannot find column", "t.b");
        assertThatThrownBy(() -> cdb.run("select * from o cross join " + ITEMS
                + " latest on ts partition by sku")).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot take latest on a column of json_each's COLUMNS");
        assertThatThrownBy(() -> cdb.run("select * from json_each([{}] columns(a long, at timestamp))"
                + " latest on at partition by key")).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot take latest on a column of json_each's COLUMNS");
        assertThatThrownBy(() -> cdb.run("select id from o left join " + ITEMS + " on i.qty = 1"))
                .isInstanceOf(CdbException.class).hasMessageContaining("other than true");
    }

    private void refused(final String sql, final String message, final String at) {
        assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOfSatisfying(CdbException.class,
                e -> assertThat(e.position()).as(sql).isEqualTo(sql.indexOf(at))).hasMessageContaining(message);
    }

    /// Both forms explain alike but for the names a key or an aggregate takes from its text, and give the same rows.
    private void same(final String shortForm, final String longForm) {
        assertThat(plan(shortForm)).as(shortForm).isEqualTo(plan(longForm));
        assertThat(columns(cdb.run(shortForm))).as(shortForm).isEqualTo(columns(cdb.run(longForm)));
        assertThat(rows(cdb.run(shortForm))).as(shortForm).isEqualTo(rows(cdb.run(longForm)));
    }

    private List<String> plan(final String sql) {
        return rows(cdb.run("explain " + sql)).stream()
                .map(line -> line.replaceAll("[^\\[,=]*:(LONG|DOUBLE|BOOLEAN|TIMESTAMP|SYMBOL|VARCHAR|JSON)=", "="))
                .toList();
    }
}
