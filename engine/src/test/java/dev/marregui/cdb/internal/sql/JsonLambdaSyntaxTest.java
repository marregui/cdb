package dev.marregui.cdb.internal.sql;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;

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

    private static String filter(final String array, final String lambda) {
        return cdb.run("SELECT json_filter(" + array + ", " + lambda + ')').getText(0, 0);
    }
}
