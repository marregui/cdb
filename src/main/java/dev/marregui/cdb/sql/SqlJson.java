package dev.marregui.cdb.sql;

import dev.marregui.cdb.json.Json;

/** Recognises the same inline JSON values in the SQL lexer and the PostgreSQL wire. */
public final class SqlJson {

    private static final String SCALAR_TAG = "json:";
    private final String sql;
    private int lambdaDepth = -1;
    private int parentheses;

    public SqlJson(final String sql) {
        this.sql = sql;
    }

    /** The start of a bare container or the value following a {@code JSON:} tag, or -1 outside a literal. */
    public int start(final int at) {
        final char c = sql.charAt(at);
        if (c == '{' || c == '[' && lambdaDepth < 0) {
            return at;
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
        if (at == value) {
            return json.containerEnd(sql, value);
        }
        final int end = json.scalarEnd(sql, value);
        if (end >= 0 && end < sql.length() && sql.charAt(value) != '"' && Lexer.isIdentifierPart(sql.charAt(end))) {
            return -1;
        }
        return end;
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
                if (sql.startsWith("=>", at)) {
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
}
