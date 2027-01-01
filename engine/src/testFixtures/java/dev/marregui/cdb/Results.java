package dev.marregui.cdb;

import dev.marregui.cdb.internal.entry.RowPage;

/// Results made without a statement, for a test of what writes them out.
public final class Results {

    private Results() {
    }

    /// The rows of `page`.
    public static CdbResult of(final RowPage page) {
        return CdbResult.of(page);
    }

    /// The result of a statement that changed `count` rows.
    public static CdbResult updated(final long count) {
        return CdbResult.updated(count);
    }
}
