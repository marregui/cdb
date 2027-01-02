package dev.marregui.cdb.internal.sql;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tokens of the lexer: kinds, values and offsets, and where its errors point.
class LexerTest {

    /// Two-character operators win over one-character ones; a doubled quote in a string is one quote.
    @Test
    void operatorsAndStrings() {
        assertThat(Lexer.tokenize("a<>b||'it''s'::x")).containsExactly(
                new Lexer.Token(Lexer.Kind.WORD, "a", 0, 1),
                new Lexer.Token(Lexer.Kind.SYMBOL, "<>", 1, 3),
                new Lexer.Token(Lexer.Kind.WORD, "b", 3, 4),
                new Lexer.Token(Lexer.Kind.SYMBOL, "||", 4, 6),
                new Lexer.Token(Lexer.Kind.STRING, "it's", 6, 13),
                new Lexer.Token(Lexer.Kind.SYMBOL, "::", 13, 15),
                new Lexer.Token(Lexer.Kind.WORD, "x", 15, 16),
                new Lexer.Token(Lexer.Kind.END, "", 16, 16));
    }

    /// A number stops before a unit letter; an exponent's digits are part of it.
    @Test
    void numbers() {
        assertThat(Lexer.tokenize("1h 2.5 3e-2 4E1 .5")).containsExactly(
                new Lexer.Token(Lexer.Kind.NUMBER, "1", 0, 1),
                new Lexer.Token(Lexer.Kind.WORD, "h", 1, 2),
                new Lexer.Token(Lexer.Kind.NUMBER, "2.5", 3, 6),
                new Lexer.Token(Lexer.Kind.NUMBER, "3e-2", 7, 11),
                new Lexer.Token(Lexer.Kind.NUMBER, "4E1", 12, 15),
                new Lexer.Token(Lexer.Kind.NUMBER, ".5", 16, 18),
                new Lexer.Token(Lexer.Kind.END, "", 18, 18));
    }

    /// `_` between two digits groups them in every part of a number, and the token's text leaves it out.
    @Test
    void groupedDigits() {
        assertThat(Lexer.tokenize("1_000 1_0.2_5e1_0 1_0L")).containsExactly(
                new Lexer.Token(Lexer.Kind.NUMBER, "1000", 0, 5),
                new Lexer.Token(Lexer.Kind.NUMBER, "10.25e10", 6, 17),
                new Lexer.Token(Lexer.Kind.NUMBER, "10", 18, 22),
                new Lexer.Token(Lexer.Kind.END, "", 22, 22));
    }

    /// A whole number in hexadecimal, octal or binary digits, as PostgreSQL 16 reads them; the token's text is decimal.
    @Test
    void wholeNumbersOfAnotherBase() {
        assertThat(Lexer.tokenize("0x1F 0X_f_f 0o17 0B101")).containsExactly(
                new Lexer.Token(Lexer.Kind.NUMBER, "31", 0, 4),
                new Lexer.Token(Lexer.Kind.NUMBER, "255", 5, 11),
                new Lexer.Token(Lexer.Kind.NUMBER, "15", 12, 16),
                new Lexer.Token(Lexer.Kind.NUMBER, "5", 17, 22),
                new Lexer.Token(Lexer.Kind.END, "", 22, 22));
    }

    /// Zeros in front do not count, and a number of more digits than any LONG has is refused at once.
    @Test
    void aLongWholeNumberOfAnotherBase() {
        assertThat(Lexer.tokenize("0x" + "0".repeat(100) + "1F")).contains(
                new Lexer.Token(Lexer.Kind.NUMBER, "31", 0, 104));
        assertThat(position("select 0x" + "f".repeat(65))).isEqualTo(7);
    }

    /// An exponent without a digit, and a `_` that is not between two digits, fail at the number's start.
    @ParameterizedTest
    @ValueSource(strings = {"1e", "1e+", "1E-", "1ex", "1.5e", "1_", "1__0", "1_x", "1._5", "1.5_", "1e_5", "1e5_",
        "0x", "0x_", "0x1__0", "0x1_", "0x1G", "0o8", "0b2", "0x\uff11"})
    void invalidNumbers(final String number) {
        assertThat(position("select " + number)).isEqualTo(7);
        assertThat(position("select " + number + " from t")).isEqualTo(7);
    }

    /// Digits may end in QuestDB's LONG suffix, either case, which the token's text leaves out.
    @Test
    void longSuffix() {
        assertThat(Lexer.tokenize("7L")).contains(new Lexer.Token(Lexer.Kind.NUMBER, "7", 0, 2));
        assertThat(Lexer.tokenize("60000000L 7l)")).containsExactly(
                new Lexer.Token(Lexer.Kind.NUMBER, "60000000", 0, 9),
                new Lexer.Token(Lexer.Kind.NUMBER, "7", 10, 12),
                new Lexer.Token(Lexer.Kind.SYMBOL, ")", 12, 13),
                new Lexer.Token(Lexer.Kind.END, "", 13, 13));
    }

    /// The suffix after a fraction or an exponent, or followed by a letter or digit, fails at the number's start.
    @Test
    void longSuffixErrors() {
        assertThat(position("select 60000000Lx")).isEqualTo(7);
        assertThat(position("select 1.5L")).isEqualTo(7);
        assertThat(position("select 1e3L")).isEqualTo(7);
        assertThat(position("select 1L2")).isEqualTo(7);
    }

    /// Comments are dropped; a quoted identifier keeps its text, a doubled quote read as one.
    @Test
    void commentsAndQuotedIdentifiers() {
        assertThat(Lexer.tokenize("a -- x\n/* y */ \"Q\"\"t\"")).containsExactly(
                new Lexer.Token(Lexer.Kind.WORD, "a", 0, 1),
                new Lexer.Token(Lexer.Kind.QUOTED, "Q\"t", 15, 21),
                new Lexer.Token(Lexer.Kind.END, "", 21, 21));
    }

    /// Unterminated comments, strings and identifiers fail at their opening; an unknown character at itself.
    @Test
    void errorPositions() {
        assertThat(position("a /* x")).isEqualTo(2);
        assertThat(position("'abc")).isZero();
        assertThat(position("\"abc")).isZero();
        assertThat(position("a ? b")).isEqualTo(2);
    }

    /// A character that does not print is named by its code.
    @Test
    void aCharacterThatDoesNotPrintIsNamedByItsCode() {
        assertThatThrownBy(() -> Lexer.tokenize("a " + (char) 1)).isInstanceOf(CdbException.class)
                .hasMessage("unexpected character [char=U+0001, position=2]");
    }

    /// Only a letter or `_` starts a word, and no word is empty.
    @Test
    void words() {
        assertThat(Lexer.isWord("_a$1")).isTrue();
        assertThat(Lexer.isWord("")).isFalse();
        assertThat(Lexer.isWord("1a")).isFalse();
        assertThat(Lexer.isWord("a b")).isFalse();
    }

    private static int position(final String sql) {
        try {
            Lexer.tokenize(sql);
        } catch (final CdbException e) {
            return e.position();
        }
        throw new AssertionError("tokenized [sql=" + sql + "]");
    }
}
