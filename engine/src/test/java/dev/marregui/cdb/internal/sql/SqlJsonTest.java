package dev.marregui.cdb.internal.sql;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Where JSON literals start and end in a statement, for the lexer and for the clients' scan, which reads on after a
/// malformed one.
class SqlJsonTest {

    /// A tag without a value, at the end of the text too, is malformed: the text after the tag is SQL again, and the
    /// brackets in it start a literal.
    @Test
    void aTagWithoutAValueIsMalformed() {
        final String sql = "json: nope, [1]";
        final SqlJson json = new SqlJson(sql);

        final int value = json.start(0);
        assertThat(value).isEqualTo(6);
        assertThat(json.end(0, value)).isEqualTo(-1);
        json.malformed(0, value);

        assertThat(json.inMalformed(5)).isTrue();
        assertThat(json.inMalformed(6)).isFalse();
        final int bracket = sql.indexOf('[');
        assertThat(json.start(bracket)).isEqualTo(bracket);
        assertThat(json.end(bracket, bracket)).isEqualTo(sql.length());

        final SqlJson empty = new SqlJson("json:");
        assertThat(empty.start(0)).isEqualTo(5);
        assertThat(empty.end(0, 5)).isEqualTo(-1);
    }

    /// No literal starts inside a malformed container, which reaches to its last bracket, or to the end of the text
    /// when it has none.
    @Test
    void noLiteralStartsInsideAMalformedContainer() {
        final SqlJson closed = new SqlJson("[x, [1]], [2]");
        assertThat(closed.end(0, closed.start(0))).isEqualTo(-1);
        closed.malformed(0, 0);
        assertThat(closed.start(4)).isEqualTo(-1);
        assertThat(closed.start(10)).isEqualTo(10);

        final SqlJson open = new SqlJson("[x, [1]");
        open.malformed(0, 0);
        assertThat(open.start(4)).isEqualTo(-1);
        assertThat(open.inMalformed(6)).isTrue();
    }

    /// A comment, closed or not, leaves the token before it as it is: after a value a bracket starts no literal.
    @Test
    void aCommentLeavesTheTokenBeforeIt() {
        final SqlJson after = new SqlJson("a /* [1]");
        assertThat(after.start(5)).isEqualTo(-1);
        final SqlJson none = new SqlJson("= /* [1]");
        assertThat(none.start(5)).isEqualTo(5);
        final SqlJson closed = new SqlJson("a -- [0]\n/* = */ [1]");
        assertThat(closed.start(17)).isEqualTo(-1);
    }
}
