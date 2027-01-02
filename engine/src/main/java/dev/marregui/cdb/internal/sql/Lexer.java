package dev.marregui.cdb.internal.sql;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import dev.marregui.cdb.CdbException;

/**
 * Splits SQL text into tokens, ending with one {@link Kind#END} token at the text's length. Whitespace, line comments
 * (from {@code --} to the end of the line) and block comments (from a slash-star to the next star-slash) separate
 * tokens and are dropped. A string's or a quoted identifier's token text is its value: the quotes removed, a doubled
 * quote read as one.
 */
final class Lexer {

    // how a statement that makes a materialised view starts; the first is there only when it is explained
    private static final List<String> CREATE_VIEW = List.of("explain", "create", "materialized", "view");
    private static final String ONE_CHARACTER_SYMBOLS = "=<>+-*/%(),.;[]!";
    private static final List<String> TWO_CHARACTER_SYMBOLS =
            List.of("<=", ">=", "!=", "<>", "||", "::", "->", "=>", "?.", "&&");
    private static final List<String> THREE_CHARACTER_SYMBOLS = List.of("->>", "===", "!==");

    private final String sql;
    private final SqlJson json;
    private final List<Token> tokens = new ArrayList<>();
    private int offset;
    // the brackets open outside a JSON lambda, where a colon stands between the bounds of a slice
    private int brackets;

    private Lexer(final String sql) {
        this.sql = sql;
        json = new SqlJson(sql);
    }

    /** The tokens of {@code sql}; the last is {@link Kind#END}. */
    static List<Token> tokenize(final String sql) {
        final Lexer lexer = new Lexer(sql);
        boolean more = true;
        while (more) {
            more = lexer.read();
        }
        return List.copyOf(lexer.tokens);
    }

    /** As {@link Parser#createsView}. */
    static boolean createsView(final String sql) {
        final Lexer lexer = new Lexer(sql);
        try {
            boolean more = true;
            while (more && lexer.tokens.size() < CREATE_VIEW.size()) {
                more = lexer.read();
            }
        } catch (final CdbException _) {
            // the words before what is no token say it
        }
        return lexer.createsView();
    }

    /** {@code c} as an error message shows it: itself when printable ASCII, {@code U+XXXX} otherwise. */
    static String printable(final char c) {
        return c >= ' ' && c < 0x7f ? String.valueOf(c) : String.format("U+%04X", (int) c);
    }

    private static boolean isIdentifierStart(final char c) {
        return Character.isLetter(c) || c == '_';
    }

    static boolean isIdentifierPart(final char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /** True when {@code text} is read as one word. */
    static boolean isWord(final String text) {
        if (text.isEmpty() || !isIdentifierStart(text.charAt(0))) {
            return false;
        }
        for (int i = 1; i < text.length(); i++) {
            if (!isIdentifierPart(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDigit(final char c) {
        return c >= '0' && c <= '9';
    }

    // whether the tokens read so far start a statement that makes a materialised view, or explains one that does
    private boolean createsView() {
        int at = 0;
        for (final String word : CREATE_VIEW) {
            if (at < tokens.size() && tokens.get(at).kind() == Kind.WORD
                    && tokens.get(at).text().equalsIgnoreCase(word)) {
                at++;
            } else if (!"explain".equals(word)) {
                return false;
            }
        }
        return true;
    }

    // adds the next token; false when it is the end
    private boolean read() {
        skipBlanks();
        if (offset >= sql.length()) {
            tokens.add(new Token(Kind.END, "", sql.length(), sql.length()));
            return false;
        }
        final Token token = next();
        tokens.add(token);
        if (token.kind() == Kind.SYMBOL) {
            json.punctuation(token.start());
            if (!json.inLambda()) {
                brackets += "[".equals(token.text()) ? 1 : "]".equals(token.text()) ? -1 : 0;
            }
        }
        return true;
    }

    private void skipBlanks() {
        while (offset < sql.length()) {
            final char c = sql.charAt(offset);
            if (Character.isWhitespace(c)) {
                offset++;
            } else if (sql.startsWith("--", offset)) {
                final int eol = sql.indexOf('\n', offset);
                offset = eol < 0 ? sql.length() : eol + 1;
            } else if (sql.startsWith("/*", offset)) {
                final int close = sql.indexOf("*/", offset + 2);
                if (close < 0) {
                    throw new CdbException("unterminated comment [position=" + offset + "]", offset);
                }
                offset = close + 2;
            } else {
                return;
            }
        }
    }

    private Token next() {
        final int start = offset;
        final char c = sql.charAt(offset);
        final int value = json.start(start);
        if (value >= 0) {
            return jsonLiteral(start, value, json.end(start, value));
        }
        if (c == '\'') {
            return quoted(Kind.STRING, '\'', "string");
        }
        if (c == '"') {
            return quoted(Kind.QUOTED, '"', "identifier");
        }
        if (isIdentifierStart(c)) {
            offset++;
            while (offset < sql.length() && isIdentifierPart(sql.charAt(offset))) {
                offset++;
            }
            return new Token(Kind.WORD, sql.substring(start, offset), start, offset);
        }
        // a token where a view's query is to be refused for it by name, else the character it is
        if (c == '$' && offset + 1 < sql.length() && isDigit(sql.charAt(offset + 1)) && createsView()) {
            offset++;
            while (offset < sql.length() && isDigit(sql.charAt(offset))) {
                offset++;
            }
            return new Token(Kind.PARAMETER, sql.substring(start, offset), start, offset);
        }
        if (isDigit(c) || c == '.' && offset + 1 < sql.length() && isDigit(sql.charAt(offset + 1))) {
            return number();
        }
        return symbol();
    }

    private Token jsonLiteral(final int start, final int value, final int end) {
        if (end < 0) {
            throw new CdbException("invalid JSON literal [position=" + value + ']', value);
        }
        offset = end;
        return new Token(Kind.JSON_LITERAL, sql.substring(value, end), start, end);
    }

    private Token quoted(final Kind kind, final char quote, final String what) {
        final int start = offset;
        final StringBuilder value = new StringBuilder();
        offset++;
        while (offset < sql.length()) {
            final char c = sql.charAt(offset);
            offset++;
            if (c != quote) {
                value.append(c);
            } else if (offset < sql.length() && sql.charAt(offset) == quote) {
                value.append(quote);
                offset++;
            } else {
                return new Token(kind, value.toString(), start, offset);
            }
        }
        throw new CdbException("unterminated " + what + " [position=" + start + "]", start);
    }

    /**
     * Digits with an optional fraction and exponent, and {@code _} between two digits, which the token's text leaves
     * out; an {@code e} with no digit after it and its sign, and any other {@code _}, are errors. Digits alone may
     * end in QuestDB's LONG suffix {@code L} or {@code l}, which the token's text leaves out; the suffix after a
     * fraction or an exponent, or followed by a letter or digit, is an error.
     */
    private Token number() {
        final int start = offset;
        final int radix = sql.charAt(offset) == '0' && offset + 1 < sql.length() ? radix(sql.charAt(offset + 1)) : 10;
        if (radix != 10) {
            return whole(radix);
        }
        skipDigits();
        final int digitsEnd = offset;
        if (offset < sql.length() && sql.charAt(offset) == '.') {
            offset++;
            skipDigits();
        }
        if (offset < sql.length() && (sql.charAt(offset) == 'e' || sql.charAt(offset) == 'E')) {
            int exponent = offset + 1;
            if (exponent < sql.length() && (sql.charAt(exponent) == '+' || sql.charAt(exponent) == '-')) {
                exponent++;
            }
            if (exponent == sql.length() || !isDigit(sql.charAt(exponent))) {
                offset = exponent;
                throw invalidNumber(start);
            }
            offset = exponent;
            skipDigits();
        }
        if (offset < sql.length() && sql.charAt(offset) == '_') {
            throw invalidNumber(start);
        }
        if (offset < sql.length() && (sql.charAt(offset) == 'L' || sql.charAt(offset) == 'l')) {
            final int suffix = offset;
            offset++;
            if (suffix != digitsEnd || offset < sql.length() && isIdentifierPart(sql.charAt(offset))) {
                throw invalidNumber(start);
            }
            return new Token(Kind.NUMBER, digits(start, suffix), start, offset);
        }
        return new Token(Kind.NUMBER, digits(start, offset), start, offset);
    }

    private static int radix(final char mark) {
        return switch (mark) {
            case 'x', 'X' -> 16;
            case 'o', 'O' -> 8;
            case 'b', 'B' -> 2;
            default -> 10;
        };
    }

    /**
     * A whole number in {@code radix} after its two characters, {@code 0x}, {@code 0o} or {@code 0b}, an {@code _}
     * allowed before each digit; the token's text is the number in decimal digits. Any other letter or digit after
     * them, or none of its digits, is an error.
     */
    private Token whole(final int radix) {
        final int start = offset;
        offset += 2;
        final int from = offset;
        boolean digit = false;
        while (offset < sql.length() && isIdentifierPart(sql.charAt(offset))) {
            final char c = sql.charAt(offset);
            if (c == '_' ? offset > from && !digit : c > 'f' || Character.digit(c, radix) < 0) {
                throw invalidNumber(start);
            }
            digit = c != '_';
            offset++;
        }
        if (!digit) {
            throw invalidNumber(start);
        }
        final String digits = digits(from, offset);
        int zeros = 0;
        while (zeros < digits.length() - 1 && digits.charAt(zeros) == '0') {
            zeros++;
        }
        // no LONG has more digits, in any base, and many thousands would take long to turn into decimal ones
        if (digits.length() - zeros > Long.SIZE) {
            throw CdbException.numberOutOfRange("number out of range [number=" + sql.substring(start, offset)
                    + ", position=" + start + "]", start);
        }
        return new Token(Kind.NUMBER, new BigInteger(digits, radix).toString(), start, offset);
    }

    /** The error of a number that starts at {@code start} and goes on, read to the end of its last word. */
    private CdbException invalidNumber(final int start) {
        while (offset < sql.length() && isIdentifierPart(sql.charAt(offset))) {
            offset++;
        }
        final int parameterEnd = Parser.DESCRIBE_PARAMETER_END.isBound()
                ? Parser.DESCRIBE_PARAMETER_END.get().applyAsInt(start) : -1;
        final int position = parameterEnd >= 0 && parameterEnd < offset ? parameterEnd : start;
        return new CdbException("invalid number [number=" + sql.substring(start, offset) + ", position="
                + position + "]", position);
    }

    private String digits(final int from, final int to) {
        return sql.substring(from, to).replace("_", "");
    }

    /** Skips digits, and each {@code _} that stands between two. */
    private void skipDigits() {
        while (offset < sql.length() && (isDigit(sql.charAt(offset)) || sql.charAt(offset) == '_'
                && isDigit(sql.charAt(offset - 1)) && offset + 1 < sql.length() && isDigit(sql.charAt(offset + 1)))) {
            offset++;
        }
    }

    private Token symbol() {
        final int start = offset;
        for (int i = 0; i < THREE_CHARACTER_SYMBOLS.size(); i++) {
            final String symbol = THREE_CHARACTER_SYMBOLS.get(i);
            if (sql.startsWith(symbol, offset)) {
                offset += symbol.length();
                return new Token(Kind.SYMBOL, symbol, start, offset);
            }
        }
        if (offset + 1 < sql.length()) {
            final String pair = sql.substring(offset, offset + 2);
            if (TWO_CHARACTER_SYMBOLS.contains(pair)) {
                offset += 2;
                return new Token(Kind.SYMBOL, pair, start, offset);
            }
        }
        final char c = sql.charAt(offset);
        if (ONE_CHARACTER_SYMBOLS.indexOf(c) < 0 && !(c == ':' && brackets > 0 && !json.inLambda())) {
            throw new CdbException("unexpected character [char=" + printable(c) + ", position=" + start + "]", start);
        }
        offset++;
        return new Token(Kind.SYMBOL, String.valueOf(c), start, offset);
    }

    /** What a token is. */
    enum Kind {
        /** An unquoted word: a keyword or an identifier, as written. */
        WORD,
        /** A double-quoted identifier; never a keyword. */
        QUOTED,
        /** A single-quoted string. */
        STRING,
        /** An unsigned number as written. */
        NUMBER,
        /** An operator or punctuation. */
        SYMBOL,
        /** One inline JSON value. */
        JSON_LITERAL,
        /** A {@code $1} no wire has put a value in the place of, in a statement that makes a view: it is refused. */
        PARAMETER,
        /** The end of the text. */
        END
    }

    /** One token: {@code start} and {@code end} are its offsets in the text, the end exclusive. */
    record Token(Kind kind, String text, int start, int end) {
    }
}
