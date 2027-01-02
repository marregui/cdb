package dev.marregui.cdb.internal.sql;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/// The forms a JSON lambda may be written in, each by the elements it keeps.
class JsonLambdaSyntaxTest {

    @TempDir
    private static Path root;
    private static Cdb cdb;

    /// A store with two documents, for the lambdas that read columns.
    @BeforeAll
    static void open() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, k LONG, doc JSON) TIMESTAMP(ts)");
        cdb.run("INSERT INTO t VALUES (1, 1, '[1,2,3]'), (2, 2, '[\"b\",\"B\"]')");
    }

    /// Closes the store.
    @AfterAll
    static void close() {
        cdb.close();
    }

    /// Lists, patterns, paths, truth values and numbers in each of their spellings.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            [1,2,3] | x => (x in (1, 3)) | [1,3]
            [0,1,2] | x => x not in (1) | [0,2]
            ["a"] | x => x like (null) | []
            ["a","b"] | x => x not like 'a%' | ["b"]
            ["a","B"] | x => x not ilike 'b%' | ["a"]
            [{"a":1},{"a":2}] | x => x["a"] = 1 | [{"a":1}]
            [{"a":1},{"a":2}] | x => x['a'] = 1 | [{"a":1}]
            [{"in":1},{"in":2}] | x => (x.in) = 1 | [{"in":1}]
            [1,2,3] | x => ((x)) = 1 | [1]
            [1,2,3] | x => ((x > 1)) | [2,3]
            [1,2,3] | json_any => json_any = 1 | [1]
            [0.25,0.75] | x => x > .5 | [0.75]
            [0.25,0.75] | x => x > 1. | []
            [1,2,3] | x => x = 01 | [1]
            [{"a":[1],"order":[2]}] | x => json_any(x.a, y => y = 1) and x?.["order"][0] = 2 | [{"a":[1],"order":[2]}]
            [{"a":[1],"order":[2]}] | x => json_any(x.a, y => y = 1) and x.order[0] = 2 | [{"a":[1],"order":[2]}]
            """)
    void eachSpellingKeepsItsElements(final String array, final String lambda, final String kept) {
        assertThat(filter(array, lambda)).isEqualTo(kept);
    }

    /// A test compared with a truth value is that test or its negation. Compared with a number, a text or `null` it is
    /// never true, as a JSON `true` equals none of them.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            x => (x > 1) = true | [2,3]
            x => (x > 1) != false | [2,3]
            x => !x = true | []
            x => (x > 1) = (1) | []
            x => (x > 1) > 0 | []
            x => (x > 1) >= 1 | []
            x => (x > 1) < 1 | []
            x => (x > 1) <= 1 | []
            x => (x > 1) = null | []
            x => (x > 1) = (null) | []
            x => (x > 1) > (null) | []
            x => (x > 1) = 'true' | []
            x => !x = (null) | []
            """)
    void aTestEqualsOnlyATruthValue(final String lambda, final String kept) {
        assertThat(filter("[1,2,3]", lambda)).isEqualTo(kept);
    }

    /// A column named twice, once with its table, is read from the row beside each element.
    @Test
    void aColumnIsReadFromItsRow() {
        final CdbResult result = cdb.run("SELECT json_filter(doc, x => x = k or x = t.k or x = k) FROM t");

        assertThat(result.getText(0, 0)).isEqualTo("[1]");
        assertThat(result.getText(1, 0)).isEqualTo("[]");
    }

    /// A lambda may name as many columns as its text holds, each found at once among those before it: the
    /// time grows with their number, not with its square. On an Apple M2 Max a search through a list took 5.6 s for
    /// 40,000, and would take four times that for the 80,000 here.
    @Test
    void manyColumnsAreFoundAtOnce() {
        final String tests = IntStream.range(0, 80_000).mapToObj(i -> "x = c" + i).collect(Collectors.joining(" or "));
        final Ast.Query query = assertTimeoutPreemptively(Duration.ofSeconds(4),
                () -> (Ast.Query) Parser.parse("SELECT json_any(d, x => " + tests + " or x = C0 or x = c0)"));

        final Ast.Call call = (Ast.Call) ((Ast.Select) query.body()).items().getFirst().expr();
        // the array and the lambda, then each column once; the case of letters tells columns apart here
        assertThat(call.args()).hasSize(2 + 80_001);
    }

    /// Names that differ only in where they are quoted and parted stay different columns.
    @Test
    void namesOfSeveralPartsStayApart() {
        final Ast.Query query = (Ast.Query) Parser.parse(
                "SELECT json_any(d, x => x = a.b or x = \"a.b\" or x = \"a\".\"b\" or x = \"a\"\".b\" or x = a.\"b\")");

        final Ast.Call call = (Ast.Call) ((Ast.Select) query.body()).items().getFirst().expr();
        assertThat(call.args().subList(2, call.args().size())).extracting(arg -> ((Ast.Ident) arg).parts())
                .containsExactly(List.of("a", "b"), List.of("a.b"), List.of("a\".b"));
    }

    private static String filter(final String array, final String lambda) {
        return cdb.run("SELECT json_filter(" + array + ", " + lambda + ')').getText(0, 0);
    }
}
