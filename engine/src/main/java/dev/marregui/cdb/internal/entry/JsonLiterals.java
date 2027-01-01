package dev.marregui.cdb.internal.entry;

import dev.marregui.cdb.internal.sql.SqlJson;

/** Finds the JSON values written bare in a statement, where the engine's lexer finds them. Read from start to end. */
public final class JsonLiterals {

    private final SqlJson json;

    public JsonLiterals(final String sql) {
        json = new SqlJson(sql);
    }

    /**
     * The end of the JSON value that starts at {@code at}, -1 when none does. {@code at} is outside the statement's
     * strings and comments and never goes back.
     */
    public int end(final int at) {
        final int value = json.start(at);
        if (value >= 0) {
            final int end = json.end(at, value);
            if (end >= 0) {
                return end;
            }
            json.malformed(at, value);
        }
        json.punctuation(at);
        return -1;
    }

    /** True when {@code at} lies inside text that opens as a JSON value and is none, which is read as SQL. */
    public boolean inMalformed(final int at) {
        return json.inMalformed(at);
    }
}
