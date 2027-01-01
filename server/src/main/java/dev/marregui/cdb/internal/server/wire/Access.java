package dev.marregui.cdb.internal.server.wire;

import dev.marregui.cdb.internal.entry.StatementKind;

/** What the read-only secret may run, the same rule for both listeners. */
public final class Access {

    private Access() {
    }

    /**
     * Whether {@code sql} only reads: a query, a {@code SHOW} or an {@code EXPLAIN} (of any statement, which plans it
     * without running it). Text that does not parse counts as reading: the engine then refuses it with its parse error,
     * and runs nothing.
     */
    public static boolean readOnly(final String sql) {
        final StatementKind kind = StatementKind.of(sql);
        return kind == StatementKind.READ || kind == StatementKind.INVALID;
    }
}
