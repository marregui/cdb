package dev.marregui.cdb.internal.sql;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.planner.Planner;

import static org.assertj.core.api.Assertions.assertThat;

/// Expressions and queries nested or chained up to the parser's depth limit parse and plan on a 1 MiB thread stack;
/// past it they are refused with a CdbException, never a stack overflow.
class ParserDepthTest {

    // the JVM's default platform-thread stack on 64-bit macOS and Linux
    private static final long STACK_BYTES = 1L << 20;
    private static final Duration JOIN = Duration.ofSeconds(30);

    /// Each shape at the limit parses and plans; one more level is refused, naming the limit.
    @Test
    void depthIsLimited() {
        final int limit = Parser.MAX_DEPTH;
        for (final Shape shape : Shape.values()) {
            final Throwable within = onSmallStack(() -> Planner.plan(Parser.parse(shape.sql(limit - 1)), _ -> null,
                    0L));
            assertThat(within).as("%s at the limit", shape).isNull();
            final Throwable past = onSmallStack(() -> Parser.parse(shape.sql(limit + 1)));
            assertThat(past).as("%s past the limit", shape).isInstanceOf(CdbException.class)
                    .hasMessageContaining("depth limit [limit=" + limit);
            final Throwable far = onSmallStack(() -> Parser.parse(shape.sql(100 * limit)));
            assertThat(far).as("%s far past the limit", shape).isInstanceOf(CdbException.class);
        }
    }

    /// A chain grows above its operands: what a bracket, or a tighter operator, holds on its left counts with the
    /// chain's own operators. Each statement has ten chains of 100 operators, the next one around the one before.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SELECT  | (  | 1        | ' + 1'                | )
            SELECT  | (  | 1        | ' * 1'                | )
            SELECT  | (  | 'a'      | ' || 1'               | )
            SELECT  | (  | true     | ' = true'             | )
            SELECT  | (  | true     | ' AND true'           | )
            SELECT  | (  | true     | ' OR true'            | )
            SELECT  | (  | 1        | '::LONG'              | )
            SELECT  | (  | true     | ' NOT BETWEEN SYMMETRIC 1 AND 2' | )
            ''      | (  | SELECT 1 | ' UNION ALL SELECT 1' | )
            ''      | (  | SELECT 1 | ' INTERSECT SELECT 1' | )
            SELECT * FROM | (SELECT * FROM | t | ' CROSS JOIN t' | )
            SELECT json_any([1], x => | ( | x | ' + 1' | )
            """)
    void aChainCountsTheDepthOfItsLeftOperand(
            final String start,
            final String open,
            final String first,
            final String operator,
            final String close
    ) {
        final String sql = start + ' ' + (open + ' ').repeat(10) + first + (operator.repeat(100) + close).repeat(10);

        assertThat(onSmallStack(() -> Parser.parse(sql))).isInstanceOf(CdbException.class)
                .hasMessageContaining("depth limit [limit=" + Parser.MAX_DEPTH);
    }

    /// A chain of tighter operators at the start of a chain is as deep as the two are long.
    @Test
    void aTighterChainCountsToo() {
        assertThat(onSmallStack(() -> Parser.parse("SELECT 1" + " * 1".repeat(150) + " + 1".repeat(150))))
                .isInstanceOf(CdbException.class);
    }

    /// A NOT BETWEEN SYMMETRIC is a call under a `not`: two levels.
    @Test
    void aNegatedSymmetricBetweenIsTwoLevels() {
        final String one = " NOT BETWEEN SYMMETRIC 1 AND 2";

        assertThat(onSmallStack(() -> Parser.parse("SELECT 1" + one.repeat(127)))).isNull();
        assertThat(onSmallStack(() -> Parser.parse("SELECT 1" + one.repeat(128)))).isInstanceOf(CdbException.class);
    }

    /// Operands side by side are as deep as the deepest, however many there are and wherever it stands.
    @ParameterizedTest
    @ValueSource(strings = {"SELECT 1%2$s", "SELECT %1$s%2$s", "SELECT 1%2$s + %1$s", "SELECT f(%1$s, 1%2$s)"})
    void operandsSideBySideDoNotAddUp(final String shape) {
        final String operand = "(1" + " + 1".repeat(100) + ')';
        final String sql = String.format(shape, operand, (" + " + operand).repeat(100));

        assertThat(onSmallStack(() -> Parser.parse(sql))).isNull();
    }

    /// A WITH query counts where it is read, as the same query in brackets there does: in a chain of them, each one
    /// reads the one before, and 254 of them around a SELECT are the limit. They plan within the stack.
    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM %s", "SELECT * FROM '%s'", "%s",
            "SELECT a FROM long_sequence(1) CROSS JOIN %s", "SELECT 1 a UNION ALL SELECT a FROM %s",
            "SELECT 1 a WHERE 1 IN (SELECT a FROM %s)",
            "SELECT * FROM (WITH d AS (SELECT * FROM %s) SELECT * FROM d) y"})
    void aChainOfWithQueriesIsAsDeepAsItsQueriesInBrackets(final String link) {
        final int links = IntStream.rangeClosed(1, Parser.MAX_DEPTH)
                .takeWhile(n -> onSmallStack(() -> Parser.parse(nested(link, n))) == null).max().orElse(0);

        assertThat(links).isBetween(50, Parser.MAX_DEPTH);
        assertThat(onSmallStack(() -> Planner.plan(Parser.parse(chained(link, links)), _ -> null, 0L))).isNull();
        for (final int past : new int[] {links + 1, 5_000}) {
            assertThat(onSmallStack(() -> Parser.parse(chained(link, past)))).as("%s links", past)
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("depth limit [limit=" + Parser.MAX_DEPTH);
        }
    }

    /// WITH queries that read no other, or the same one, are as deep as the deepest, however many there are; one that
    /// nobody reads adds nothing to the query after it.
    @ParameterizedTest
    @ValueSource(strings = {"SELECT 1 a", "SELECT * FROM c0"})
    void withQueriesSideBySideDoNotAddUp(final String query) {
        final StringBuilder sql = new StringBuilder("WITH c0 AS (SELECT 1 a)");
        for (int i = 1; i <= 1_000; i++) {
            sql.append(", c").append(i).append(" AS (").append(query).append(')');
        }

        sql.append(" SELECT 1 FROM c1 CROSS JOIN c1000");

        assertThat(onSmallStack(() -> Planner.plan(Parser.parse(sql.toString()), _ -> null, 0L))).isNull();
    }

    /// A name means the nearest WITH query of that name before it, in any case of letters, and a table where there is
    /// none: in the query itself, in a later place of the list, and behind the brackets that hold the WITH.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            WITH deep AS (%s) SELECT * FROM <DEEP>                                                        | false
            WITH deep AS (%s) SELECT * FROM <"deep">                                                      | false
            WITH deep AS (%s) SELECT * FROM (WITH deep AS (SELECT 1 a) SELECT * FROM <deep>) x            | true
            WITH deep AS (%s) SELECT 1 FROM (WITH deep AS (SELECT 1 a) SELECT 1) x CROSS JOIN <deep>      | false
            WITH deep AS (SELECT 1 a) SELECT 1 FROM (WITH deep AS (%s) SELECT 1) x CROSS JOIN <deep>      | true
            SELECT 1 FROM (WITH deep AS (%s) SELECT 1) x CROSS JOIN <deep>                                | true
            WITH b AS (SELECT * FROM <deep>), deep AS (%s) SELECT * FROM b                                | true
            WITH deep AS (%s), flat AS (SELECT 1 a) SELECT * FROM <flat>                                  | true
            WITH deep AS (%s) SELECT * FROM <information_schema.deep>                                     | true
            """)
    void aNameReadsTheNearestWithQuery(final String shape, final boolean parses) {
        // it fits where each of them defines it, and not inside the three brackets that each name is read in
        final String deep = nested("SELECT * FROM %s", Parser.MAX_DEPTH - 5);
        final String sql = shape.replace("%s", deep).replaceAll("<(.*?)>",
                "(SELECT * FROM (SELECT * FROM (SELECT * FROM $1) y) y) y");

        assertThat(onSmallStack(() -> Parser.parse(sql)) == null).isEqualTo(parses);
    }

    /// The SQL shapes that nest: parentheses, NOT, unary minus, operator chains, set operations, subqueries, EXPLAIN.
    private enum Shape {
        PARENTHESES, NOT, MINUS, SUM, AND, COMPARISON, CAST, UNION, SUBQUERY, EXPLAIN;

        // a statement of about `n` levels of this shape
        String sql(final int n) {
            return switch (this) {
                case PARENTHESES -> "SELECT " + "(".repeat(n - 1) + "1" + ")".repeat(n - 1);
                case NOT -> "SELECT " + "NOT ".repeat(n - 1) + "true";
                case MINUS -> "SELECT " + "- ".repeat(n - 1) + "1";
                case SUM -> "SELECT 1" + " + 1".repeat(n - 1);
                case AND -> "SELECT true" + " AND true".repeat(n - 2);
                case COMPARISON -> "SELECT true" + " = true".repeat(n - 1);
                case CAST -> "SELECT 1" + "::LONG".repeat(n - 1);
                case UNION -> "SELECT 1" + " UNION ALL SELECT 1".repeat(n - 1);
                case SUBQUERY -> "SELECT * FROM (".repeat(n - 1) + "SELECT 1" + ")".repeat(n - 1);
                case EXPLAIN -> "EXPLAIN ".repeat(n - 1) + "SELECT 1";
            };
        }
    }

    // `links` of `link`, each read by the next one as a query in brackets
    private static String nested(final String link, final int links) {
        // a name alone is a query of all its columns, and a name may stand in single quotes
        final String select = "%s".equals(link) ? "SELECT * FROM %s" : link.replace("'%s'", "%s");
        String sql = "SELECT 1 a";
        for (int i = 0; i < links; i++) {
            sql = select.replace("%s", '(' + sql + ") x");
        }
        return sql;
    }

    // the same, each one named in a WITH and read by its name
    private static String chained(final String link, final int links) {
        final StringBuilder sql = new StringBuilder("WITH c0 AS (SELECT 1 a)");
        for (int i = 1; i < links; i++) {
            sql.append(", c").append(i).append(" AS (").append(link.replace("%s", "c" + (i - 1))).append(')');
        }
        return sql.append(' ').append(link.replace("%s", "c" + (links - 1))).toString();
    }

    // what `work` threw on a named platform thread with a 1 MiB stack, null when it returned
    private static Throwable onSmallStack(final Runnable work) {
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final Thread thread = new Thread(null, () -> {
            try {
                work.run();
            } catch (final Throwable t) {
                thrown.set(t);
            }
        }, "parser-depth-test", STACK_BYTES);
        thread.start();
        try {
            thread.join(JOIN);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted waiting for the parse", e);
        }
        assertThat(thread.isAlive()).as("parse finished within %s", JOIN).isFalse();
        return thrown.get();
    }
}
