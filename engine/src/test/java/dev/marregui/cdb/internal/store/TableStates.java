package dev.marregui.cdb.internal.store;

/// The state the store keeps of a table, for a test that looks behind its readers and writers.
final class TableStates {

    private TableStates() {
    }

    /// The state of `table`; fails when the store holds no such table.
    static TableState state(final Store store, final String table) {
        for (final TableState state : store.states()) {
            if (state.key.equals(table)) {
                return state;
            }
        }
        throw new AssertionError("cannot find table [table=" + table + ']');
    }
}
