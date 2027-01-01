package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;

/// A recorder under which every force of a file fails with one exception, which a test tells from any other failure.
public class FailingForces extends SilentRecorder {

    private final IOException failure;

    public FailingForces(final IOException failure) {
        this.failure = failure;
    }

    @Override
    public void forcing(final Path file) throws IOException {
        throw failure;
    }
}
