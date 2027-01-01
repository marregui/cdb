package dev.marregui.cdb.internal.json;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The three-valued logic of a JSON array lambda through SQL: a test over something absent is unknown, which no
/// negation makes true.
class JsonLambdaEdgeTest {

    @TempDir
    private Path root;

    /// `json_any` of each body over two elements, one whose `a` is 1 and one without it.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "x.a <= 1                          | true",
            "x.a >= 2                          | false",
            "x.a <> 1                          | false",
            "x.b <= 1                          | false",
            "not x.b <= 1                      | false",
            "(x.a = 1) = true                  | true",
            "(x.a = 1) = false                 | false",
            "(x.a = 1) <> false                | true",
            "(x.a = 1) = 1                     | false",
            "(x.a = 1) <> 1                    | true",
            "(x.a = 1) = null                  | false",
            "not (x.a = 1) = null              | true",
            "(x.zz = 1) = true                 | false",
            "not (x.zz = 1) = true             | false",
            "(x.a = 2) = true                  | false",
            "(x.a = 2) = false                 | true",
            "x.a <= 0                          | false",
            "json_any(x, y => y = 1)           | false",
            "json_any(x.a, y => y = 1)         | false",
            "json_any(x.list, y => y > 2)      | true",
            "json_all(x.list, y => y > 2)      | false",
            "json_all(x.list, y => y > 0)      | true",
    })
    void bodyIsThreeValued(final String body, final boolean expected) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select json_any('[{\"a\":1,\"list\":[1,3]},{\"b\":\"s\"}]', x => " + body + ") r")
                    .getBoolean(0, 0)).isEqualTo(expected);
        }
    }

    /// A text column is an array to a quantifier only when it spells one whole, at the top level and inside another.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "` [1]` | true",
            "abc    | false",
            "``     | false",
            "`  `   | false",
            "[1     | false",
    })
    void aTextColumnIsAnArrayOnlyWhenItSpellsOne(final String text, final boolean expected) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (tags varchar, ts timestamp) timestamp(ts) partition by day");
            cdb.run("insert into t values ('" + text + "', '2026-06-01T00:00:00Z')");
            assertThat(cdb.run("select json_any(tags, y => y = 1) from t").getBoolean(0, 0)).isEqualTo(expected);
            assertThat(cdb.run("select json_any('[1]', x => json_any(tags, y => y = x)) from t").getBoolean(0, 0))
                    .isEqualTo(expected);
            cdb.run("insert into t values (null, '2026-06-01T00:00:01Z')");
            assertThat(cdb.run("select json_any('[1]', x => json_any(tags, y => y = x)) from t order by ts")
                    .getBoolean(1, 0)).isFalse();
        }
    }

    /// An escaped string shorter than the one before it is read whole, and no longer than it is.
    @Test
    void escapedStringsOfAnyLengthFollowOneAnother() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select json_all('[\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\\t\", \"a\\t\"]', "
                    + "x => x like 'a%\t') r").getBoolean(0, 0)).isTrue();
        }
    }

    /// Arithmetic refuses a number that takes more digits to write out than it computes with.
    @ParameterizedTest
    @CsvSource({"1e99999999999999999999", "1e2000", "1e-2000", "0.1e-999999999999999999999"})
    void arithmeticRefusesTooManyDigits(final String number) {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String value : new String[] {number, "1".repeat(1_001)}) {
                assertThatThrownBy(() -> cdb.run("select json_any('[" + value + "]', x => x + 1 > 0)"))
                        .isInstanceOf(CdbException.class)
                        .hasMessage("cannot compute with a JSON number of so many digits [limit=1000]");
            }
        }
    }

    /// Lambdas nested past the evaluator's first buffers still see their own element.
    @Test
    void deeplyNestedLambdasKeepTheirElements() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select json_any('[[[[[[7]]]]]]', a => json_any(a, b => json_any(b, c => "
                    + "json_any(c, d => json_any(d, e => json_any(e, f => f = 7)))))) r").getBoolean(0, 0)).isTrue();
        }
    }

    /// A filtered array keeps its matches for a longer input and for a shorter one after it.
    @Test
    void filterReusesItsBufferAcrossRows() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (id long, doc json, ts timestamp) timestamp(ts) partition by day");
            cdb.run("""
                    insert into t values (1, '[1,22222,3,44444,5]', '2026-06-01T00:00:00Z'),
                      (2, '[7]', '2026-06-01T00:00:01Z')""");
            final CdbResult result = cdb.run("select json_filter(doc, x => x > 0) from t order by id");
            assertThat(result.getText(0, 0)).isEqualTo("[1,22222,3,44444,5]");
            assertThat(result.getText(1, 0)).isEqualTo("[7]");
        }
    }
}
