package dev.marregui.cdb.internal.store;

import java.nio.file.Path;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;

/// The process [SymbolHeapTest] runs in a small heap: it opens a store one of whose tables holds more symbols than the
/// heap, prints that table's state in `storage()` as `state=<state> <error>` and what a read of it says as
/// `read=<message>`, reads and writes the healthy tables, then prints [#DONE] and exits 0; any throw exits 1 after its
/// stack trace. Given a folder as well, it backs the store up into it instead, and prints [#DONE] once that answered.
final class SymbolHeapChild {

    /// The line the child prints once the healthy tables took a row each and the store closed.
    static final String DONE = "healthy-tables-written";
    static final String STATE = "state=";
    static final String READ = "read=";
    /// The table of too many symbols; the open loads one healthy table before it and one after.
    static final String LARGE = "m";
    static final String[] HEALTHY = {"a", "z"};

    private SymbolHeapChild() {
    }

    /// Opens the store at `args[0]`, and backs it up into `args[1]` when given.
    static void main(final String[] args) {
        try {
            if (args.length > 1) {
                backUp(Path.of(args[0]), args[1]);
            } else {
                run(Path.of(args[0]));
            }
        } catch (final Throwable t) {
            t.printStackTrace(System.out);
            System.out.flush();
            System.exit(1);
        }
        System.out.println(DONE);
        System.out.flush();
        System.exit(0);
    }

    private static void backUp(final Path root, final String folder) {
        try (final Cdb cdb = Cdb.open(root)) {
            try {
                cdb.run("INSERT INTO " + LARGE + " (s, timestamp) VALUES ('new', 0)");
                throw new IllegalStateException("took a new symbol past the bound");
            } catch (final CdbException e) {
                System.out.println(READ + e.getMessage());
            }
            cdb.run("BACKUP TO '" + folder + '\'');
        }
    }

    private static void run(final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult storage = cdb.run("SELECT state, error FROM storage() WHERE table_name = '" + LARGE + '\'');
            System.out.println(STATE + storage.getText(0, 0) + ' ' + storage.getText(0, 1));
            try {
                cdb.run("SELECT count() FROM " + LARGE);
                throw new IllegalStateException("read a table the heap cannot hold");
            } catch (final CdbException e) {
                System.out.println(READ + e.getMessage());
            }
            for (final String table : HEALTHY) {
                final long rows = cdb.run("SELECT count() FROM " + table).getLong(0, 0);
                if (rows != 1L) {
                    throw new IllegalStateException("read wrong rows [table=" + table + ", rows=" + rows + ']');
                }
                cdb.run("INSERT INTO " + table + " VALUES ('new')");
            }
        }
    }
}
