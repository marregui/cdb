package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `split_part` end to end, with PostgreSQL's results.
class SplitPartTest {

    @TempDir
    private Path root;

    /// Parts count from 1, or from the end from -1; past either end is the empty text; an empty separator splits
    /// nothing; separators that overlap are found from the left both ways.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "'opcua/PumpRPM', '/', -1 | PumpRPM",
            "'opcua/PumpRPM', '/', 1 | opcua",
            "'a/b/c', '/', 2 | b",
            "'a/b/c', '/', -2 | b",
            "'a/b/c', '/', -3 | a",
            "'a/b/c', '/', 4 | ``",
            "'a/b/c', '/', -4 | ``",
            "'a//c', '/', 2 | ``",
            "'/a/', '/', 1 | ``",
            "'/a/', '/', -1 | ``",
            "'/a/', '/', -2 | a",
            "'abc', '/', 1 | abc",
            "'abc', '/', -1 | abc",
            "'abc', '/', 2 | ``",
            "'', '/', 1 | ``",
            "'abc', '', 1 | abc",
            "'abc', '', -1 | abc",
            "'abc', '', 2 | ``",
            "'aaa', 'aa', 1 | ``",
            "'aaa', 'aa', 2 | a",
            "'aaa', 'aa', -1 | a",
            "'aaa', 'aa', -2 | ``",
            "'x::y::z', '::', -1 | z",
            "'ñ/日本/é', '/', 2 | 日本",
            "'a/b', '/', 9223372036854775807 | ``",
            "'a/b', '/', -9223372036854775807 | ``",
    })
    void takesOnePart(final String args, final String expected) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("select split_part(" + args + ") x").getText(0, 0)).isEqualTo(expected);
        }
    }

    /// A NULL argument gives NULL; part 0, another type and another count of arguments are refused.
    @Test
    void nullsAndRefusals() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb.run("select split_part(null, '/', 1) is null, split_part('a', null, 1) is null,"
                    + " split_part('a', '/', null::long) is null"))).containsExactly("true|true|true");
            for (final String args : new String[] {"'a', '/', 0", "'a', '/'", "'a', '/', 1.5", "1, '/', 1"}) {
                assertThatThrownBy(() -> cdb.run("select split_part(" + args + ")")).as(args)
                        .isInstanceOf(CdbException.class);
            }
        }
    }

    /// Over a table: a SYMBOL's parts as a GROUP BY key, and part numbers from a column.
    @Test
    void overColumns() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table m (ts timestamp, topic symbol, n long) timestamp(ts) partition by day");
            cdb.run("""
                    insert into m values ('2026-06-01T00:00:00Z', 'site/a/t', 1),
                      ('2026-06-01T00:00:01Z', 'site/b/t', -1), ('2026-06-02T00:00:00Z', 'site/a/p', 2),
                      ('2026-06-02T00:00:01Z', null, 1)""");
            assertThat(rows(cdb.run("select split_part(topic, '/', 2) line, count() from m group by line"
                    + " order by line")))
                    .containsExactly("|1", "a|2", "b|1");
            assertThat(rows(cdb.run("select split_part(topic, '/', n) p from m where topic is not null")))
                    .containsExactly("site", "t", "a");
        }
    }
}
