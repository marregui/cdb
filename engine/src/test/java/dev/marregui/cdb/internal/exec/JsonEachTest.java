package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.SqlRows.columns;
import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `json_each` end to end: one row per array element or object member of a column of the row to its left.
class JsonEachTest {

    @TempDir
    private Path root;
    private Cdb cdb;

    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        cdb.run("create table o (ts timestamp, id long, doc json) timestamp(ts) partition by day");
        cdb.run("""
                insert into o values
                ('2026-06-01T09:00:00Z', 1, {"items":[{"sku":"lamp","qty":2,"tags":["home","light"]},
                                                     {"sku":"bulb","qty":4,"tags":["light"]}]}),
                ('2026-06-02T09:00:00Z', 2, {"items":[]}),
                ('2026-06-02T10:00:00Z', 3, {"items":null}),
                ('2026-06-03T09:00:00Z', 4, {"items":[{"sku":"lamp","qty":1,"tags":[]}]}),
                ('2026-06-03T10:00:00Z', 5, NULL)
                """);
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// The elements come in array order with their position, NULL as their key, and aggregate as any rows do.
    @Test
    void oneRowPerElementInOrder() {
        assertThat(columns(cdb.run("select * from json_each([1])"))).containsExactly("pos:LONG", "key:VARCHAR",
                "value:JSON");
        assertThat(rows(cdb.run("select o.id, i.pos, i.value ->> 'sku' s"
                + " from o cross join json_each(o.doc -> 'items') i")))
                .containsExactly("1|0|lamp", "1|1|bulb", "4|0|lamp");
        assertThat(rows(cdb.run("""
                select i.value ->> 'sku' as sku, sum((i.value ->> 'qty')::long) as units
                from o cross join json_each(o.doc -> 'items') i group by sku order by sku
                """))).containsExactly("bulb|4", "lamp|3");
    }

    /// A left join keeps an empty array, a JSON null and a NULL document; any condition but `true` is refused.
    @Test
    void leftJoinKeepsRowsWithoutElements() {
        assertThat(rows(cdb.run("select id, pos, value ->> 'sku' s"
                + " from o left join json_each(doc -> 'items') on true")))
                .containsExactly("1|0|lamp", "1|1|bulb", "2||", "3||", "4|0|lamp", "5||");
        assertThatThrownBy(() -> cdb.run("select id from o left join json_each(doc -> 'items') i on i.pos = 0"))
                .isInstanceOf(CdbException.class).hasMessageContaining("other than true");
    }

    /// A second `json_each` reads the first one's value; an object gives its members with decoded names; text that is
    /// not JSON, a scalar and NULL give no row.
    @Test
    void nestedArraysAndObjectMembers() {
        assertThat(rows(cdb.run("""
                select o.id, i.pos, t.value from o cross join json_each(o.doc -> 'items') i
                cross join json_each(i.value -> 'tags') t
                """))).containsExactly("1|0|\"home\"", "1|0|\"light\"", "1|1|\"light\"");
        assertThat(rows(cdb.run("select * from json_each({ \"a\\n\" : 1 , \"b\":[ 2 , 3 ], \"\":{} })")))
                .containsExactly("0|a\n|1", "1|b|[ 2 , 3 ]", "2||{}");
        assertThat(rows(cdb.run("select * from json_each('[1,')"))).isEmpty();
        assertThat(rows(cdb.run("select * from json_each(JSON: 7)"))).isEmpty();
        assertThat(rows(cdb.run("select * from json_each(NULL)"))).isEmpty();
    }

    /// An inner condition filters the pairs, a time range reaches the scan below, and SAMPLE BY keeps the timestamp.
    @Test
    void conditionsFilterAndPruneTheScan() {
        final String from = " from o join json_each(o.doc -> 'items') i on i.value ->> 'sku' = 'lamp' ";
        assertThat(rows(cdb.run("select o.id" + from + "where o.ts >= '2026-06-02'"))).containsExactly("4");
        assertThat(String.join("\n", rows(cdb.run("explain select o.id from o cross join json_each(o.doc -> 'items') i"
                + " where o.ts >= '2026-06-02' and i.pos = 0")))).contains("JsonEach", "[2026-06-02T00:00:00Z, +inf)");
        assertThat(rows(cdb.run("select ts, count() n from o cross join json_each(doc -> 'items') sample by 1d")))
                .containsExactly("2026-06-01T00:00:00Z|2", "2026-06-03T00:00:00Z|1");
    }

    /// More children than a page holds, the input's columns carried across the page boundary.
    @Test
    void crossesPages() {
        final String big = "[" + "7,".repeat(2500) + "7]";
        cdb.run("insert into o values ('2026-06-04T09:00:00Z', 6, '" + big + "')");
        assertThat(rows(cdb.run("select count(), min(id), max(id), min(pos), max(pos), count(distinct doc)"
                + " from o cross join json_each(doc) where id = 6"))).containsExactly("2501|6|6|0|2500|1");
    }

    /// A wrong argument count, a number and a column without a table to its left are refused.
    @Test
    void refusals() {
        assertThatThrownBy(() -> cdb.run("select * from json_each()")).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> cdb.run("select * from json_each(1)")).isInstanceOf(CdbException.class)
                .hasMessageContaining("non-text");
        assertThatThrownBy(() -> cdb.run("select * from json_each(doc)")).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot find column");
    }
}
