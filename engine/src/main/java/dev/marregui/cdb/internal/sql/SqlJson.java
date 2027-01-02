package dev.marregui.cdb.internal.sql;

import dev.marregui.cdb.internal.json.Json;

/** Recognises the same inline JSON values in the SQL lexer and the PostgreSQL wire. */
public final class SqlJson {

    private static final String SCALAR_TAG = "json:";
    private final String sql;
    // the text before this offset is read, and the last token in it is a value a bracket may follow
    private int read;
    private boolean afterValue;
    // the parentheses open around the outermost lambda, -1 outside of one
    private int lambdaDepth = -1;
    private int parentheses;
    // the end of the last malformed literal: inside it no literal starts, so nested openers are not tried again
    private int plainUntil = -1;

    public SqlJson(final String sql) {
        this.sql = sql;
    }

    /**
     * The start of a bare container or the value following a {@code JSON:} tag, or -1 outside a literal. A bracket
     * after a name, an END, a closing parenthesis or a closing bracket belongs to an array type, an array literal, an
     * element or a slice, and starts no container. Offsets asked for must not go back.
     */
    public int start(final int at) {
        if (at < plainUntil) {
            return -1;
        }
        final char c = sql.charAt(at);
        if (c == '{' || c == '[' && lambdaDepth < 0) {
            return c == '[' && isAfterValue(at) ? -1 : at;
        }
        final int after = at + SCALAR_TAG.length();
        if (lambdaDepth >= 0 || (c != 'j' && c != 'J') || at > 0 && Lexer.isIdentifierPart(sql.charAt(at - 1))
                || !sql.regionMatches(true, at, SCALAR_TAG, 0, SCALAR_TAG.length())
                || after < sql.length() && sql.charAt(after) == ':') {
            return -1;
        }
        int value = after;
        while (value < sql.length() && Character.isWhitespace(sql.charAt(value))) {
            value++;
        }
        return value;
    }

    /** The end of the literal with the given start and value offsets, or -1 if it is malformed. */
    public int end(final int at, final int value) {
        final Json json = new Json();
        final int end;
        if (container(value)) {
            end = json.containerEnd(sql, value);
        } else {
            end = json.scalarEnd(sql, value);
            if (end >= 0 && end < sql.length() && sql.charAt(value) != '"'
                    && Lexer.isIdentifierPart(sql.charAt(end))) {
                return -1;
            }
        }
        if (end >= 0) {
            read = end;
            afterValue = false;
        }
        return end;
    }

    /**
     * Marks the literal with the given start and value offsets as malformed: the text up to its end, its brackets'
     * for a container, is then scanned as SQL, and {@link #inMalformed} answers for it.
     */
    public void malformed(final int at, final int value) {
        if (!container(value)) {
            plainUntil = value;
            return;
        }
        final int end = Json.containerSpan(sql, value);
        plainUntil = end < 0 ? sql.length() : end;
    }

    /** True when {@code at} lies inside the literal {@link #malformed} marked last. */
    public boolean inMalformed(final int at) {
        return at < plainUntil;
    }

    /** True inside a JSON lambda, whose brackets and names are its path syntax. */
    boolean inLambda() {
        return lambdaDepth >= 0;
    }

    private boolean container(final int value) {
        return value < sql.length() && (sql.charAt(value) == '{' || sql.charAt(value) == '[');
    }

    /** Observes punctuation outside literals and comments. Brackets in a JSON lambda belong to its path syntax. */
    public void punctuation(final int at) {
        switch (sql.charAt(at)) {
            case '(' -> parentheses++;
            case ')' -> {
                if (parentheses-- == lambdaDepth) {
                    lambdaDepth = -1;
                }
            }
            case '=' -> {
                // the end of a lambda inside another leaves the other open
                if (lambdaDepth < 0 && sql.startsWith("=>", at)) {
                    lambdaDepth = parentheses;
                }
            }
            case ';' -> {
                parentheses = 0;
                lambdaDepth = -1;
            }
            default -> {
                // Other punctuation does not affect a lambda's scope.
            }
        }
    }

    // reads on to `at`: comments and blanks leave the last token as it is
    private boolean isAfterValue(final int at) {
        while (read < at) {
            final char c = sql.charAt(read);
            if (Character.isWhitespace(c)) {
                read++;
            } else if (sql.startsWith("--", read)) {
                read = after("\n", read + 2);
            } else if (sql.startsWith("/*", read)) {
                read = after("*/", read + 2);
            } else if (c == '\'' || c == '"') {
                read = after(String.valueOf(c), read + 1);
                afterValue = c == '"';
            } else if (Lexer.isIdentifierPart(c)) {
                final int start = read;
                while (read < at && Lexer.isIdentifierPart(sql.charAt(read))) {
                    read++;
                }
                final String word = sql.substring(start, read);
                // of the reserved words, the END of a CASE closes a value
                afterValue = !Character.isDigit(c) && (!Parser.isReserved(word) || "end".equalsIgnoreCase(word));
            } else {
                afterValue = c == ')' || c == ']';
                read++;
            }
        }
        return afterValue;
    }

    private int after(final String text, final int from) {
        final int found = sql.indexOf(text, from);
        return found < 0 ? sql.length() : found + text.length();
    }
}
