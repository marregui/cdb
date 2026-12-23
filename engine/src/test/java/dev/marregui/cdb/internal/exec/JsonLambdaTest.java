package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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

/// The body of a JSON array lambda, and the three functions that take one.
class JsonLambdaTest {

    private static final String CREATE = "create table orders (id long, floor double, sku varchar, ok boolean, "
            + "wanted json, doc json, ts timestamp) timestamp(ts) partition by day";
    private static final String LINES = """
            [{"sku":"tea","qty":2,"price":4.5,"gift":true,"tags":["hot","new"]},\
            {"sku":"cup","qty":1,"price":12,"gift":false,"tags":[]},\
            {"sku":"pot","qty":3,"price":30.10,"seen":null}]""";

    private static final Pattern SKU = Pattern.compile("\"sku\":\"(\\w+)\"");

    @TempDir
    private Path root;

    /// Every operator of SQL and JavaScript the body takes, judged by which of the three lines it keeps.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "l.qty > 1 and l.price > 5                        | pot",
            "l.qty > 1 && l.price > 5                         | pot",
            "l.qty = 1 or l.price > 30                        | cup,pot",
            "l.qty = 1 or l.qty = 2 and l.price > 100         | cup",
            "(l.qty = 1 or l.qty = 2) and l.price > 5         | cup",
            "not l.qty = 1                                    | tea,pot",
            "not not l.qty = 1                                | cup",
            "not (l.qty = 1 or l.qty = 2)                     | pot",
            "l.sku <> 'tea'                                   | cup,pot",
            "l.gift                                           | tea",
            "not l.gift                                       | cup",
            "!l.gift                                          | cup",
            "l.gift and l.qty > 1                             | tea",
            "(l.gift)                                         | tea",
            "(l.gift) = false                                 | cup",
            "l.sku in ('tea', 'pot')                          | tea,pot",
            "l.sku not in ('tea', 'pot')                      | cup",
            "l.qty in (1, 1 + 2)                              | cup,pot",
            "l.sku like '_u%'                                 | cup",
            "l.sku not like '%o%'                             | tea,cup",
            "l.sku ilike 'T%'                                 | tea",
            "l.qty like '2'                                   | ``",
            "l.qty * l.price > 10                             | cup,pot",
            "l.qty * (l.price + 1) = 11                       | tea",
            "l.price - 0.1 = 30                               | pot",
            "-l.qty < -2                                      | pot",
            "-l.qty+3 = 0                                     | pot",
            "10 < l.price                                     | cup,pot",
            "l.sku + 1 = 1                                    | ``",
            "l.seen = null                                    | pot",
            "l.qty = l?.tags[7]                               | ``",
            "l.sku > 'pot'                                    | tea",
            "'d' > l.sku                                      | cup",
            "l.sku > l?.tags[0]                               | tea",
            "l.sku > 1                                        | ``",
            "not l.sku > 1                                    | ``",
            "l.typo > 1                                       | ``",
            "not l.typo > 1                                   | ``",
            "l.typo = 1 or l.qty = 1                          | cup",
            "l.gift <> true                                   | cup",
            "json_any(l.tags, t => t = 'hot')                 | tea",
            "not json_any(l.tags, t => t = 'hot')             | cup,pot",
            "!json_any(l.tags, t => t = 'hot') && l.qty > 1   | pot",
            "json_all(l.tags, t => t like '%e%' or t = 'hot') | tea,cup",
            "json_any(l.tags, t => t = 'new' and l.qty = 2)   | tea",
    })
    void bodyKeepsTheLinesItMatches(final String body, final String skus) {
        try (final Cdb cdb = Cdb.open(root)) {
            final String kept = cdb.run("select json_filter('" + LINES + "', l => " + body + ") x").getText(0, 0);
            assertThat(SKU.matcher(kept).results().map(m -> m.group(1)).collect(Collectors.joining(",")))
                    .isEqualTo(skus);
        }
    }

    /// A name that is no parameter is a column of the row, of any type but TIMESTAMP; a NULL one matches nothing.
    @Test
    void bodyReadsColumnsOfTheRow() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(CREATE);
            cdb.run("insert into orders values (2, 5.5, 'cup', true, '{\"b\":[1.0],\"a\":1}', '" + LINES
                    + "', '2026-06-01T00:00:00Z'), (null, null, null, false, null, '" + LINES
                    + "', '2026-06-02T00:00:00Z')");
            assertThat(rows(cdb.run("""
                    select json_any(doc, l => l.qty = id) a, json_any(doc, l => l.price > floor * id) b,
                           json_any(doc, l => l.sku = sku) c, json_any(doc, l => l.gift = ok and ok) d,
                           json_any('[{"a":1,"b":[1]}]', l => l = wanted) e,
                           json_any(doc, l => json_any(l.tags, t => orders.floor < l.price)) f
                    from orders order by ts"""))).containsExactly("true|true|true|true|true|false",
                    "false|false|false|false|false|false");
            assertThat(rows(cdb.run("select json_any(doc, l => l.sku < sku) a, json_any(doc, l => json_any(list,"
                    + " x => x = l.qty)) b from (select doc, sku, ' [1]' list, ts from orders) order by ts")))
                    .containsExactly("false|true", "false|true");
            assertThat(columns(cdb.run("select json_any(doc, l => l.qty = id), json_any(doc, l => l.qty = 1)"
                    + " from orders"))).containsExactly("json_any(doc, l => l.qty = id):BOOLEAN",
                    "json_any(doc, l => l.qty = 1):BOOLEAN");
            assertThat(rows(cdb.run("select id from orders where json_any(doc, l => l.qty = id)")))
                    .containsExactly("2");
            assertThat(rows(cdb.run("select json_any(x, l => l.price > low) a from (select doc x, floor low, ts "
                    + "from orders) order by ts"))).containsExactly("true", "false");
            assertThatThrownBy(() -> cdb.run("select json_any(doc, l => l.at = ts) from orders"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("TIMESTAMP");
            assertThatThrownBy(() -> cdb.run("select json_any(doc, l => l.at = nowhere) from orders"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("nowhere");
        }
    }

    /// Escaped strings compare decoded on both sides, and decimals are exact.
    @Test
    void comparesPathsByDecodedValue() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb.run("""
                    select json_any('[{"a":"\\u0041b","b":"A\\u0062"}]', x => x.a = x.b) a,
                           json_any('[{"a":"\\u0041b","b":"A\\u0063"}]', x => x.a = x.b) b,
                           json_any('[{"a":0.1,"b":0.2}]', x => x.a + x.b = 0.3) c,
                           json_any('[{"a":{"p":1,"q":2},"b":{"q":2.0,"p":1e0}}]', x => x.a = x.b) d"""
                    .replace("\\\\", "\\")))).containsExactly("true|false|true|true");
            assertThatThrownBy(() -> cdb.run("select json_any('[1e999999999]', x => x + 1 > 0)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("so many digits");
        }
    }

    /// json_filter keeps the spelling of what it keeps, and gives NULL where there is no array.
    @Test
    void filterGivesAnArrayOrNull() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb.run("""
                    select json_filter(' [ 1.0 , "x", 5e0 ,[2] ] ', x => x > 0) a, json_filter('[]', x => x > 0) b,
                           json_array_length(json_filter('[1,2]', x => x > 9)) c, json_filter('{}', x => x > 0) d,
                           json_filter(null, x => x > 0) e, json_filter('[1', x => x > 0) f""")))
                    .containsExactly("[1.0,5e0]|[]|0|||");
        }
    }

    /// What the body does not take is refused when the statement is parsed or planned.
    @ParameterizedTest
    @ValueSource(strings = {"l.a / 2 = 1", "true", "1 + 1", "l.a = length(l.b)", "l.a like l.b", "l.a like 'x\\'",
            "l.a < true", "null < l.a", "(l.a = 1) < 'x'",
            "json_any('[1]', x => x = 1)", "l.a in ()", "l.a == 1", "(l.a", "l.a = "})
    void refusesWhatTheBodyDoesNotTake(final String body) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("select json_any('[]', l => " + body + ")"))
                    .isInstanceOf(CdbException.class);
        }
    }
}
