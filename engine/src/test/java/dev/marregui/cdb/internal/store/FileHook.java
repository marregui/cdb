package dev.marregui.cdb.internal.store;

import java.io.IOException;

/// What a test runs on the thread that is at a file operation.
interface FileHook {
    void run() throws IOException;
}
