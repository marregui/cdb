package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;

import dev.marregui.cdb.internal.store.files.StoreFiles;

/// A recorder that notes nothing: a test overrides the operation it watches or fails.
public class SilentRecorder implements StoreFiles.Recorder {

    @Override
    public void created(final Path path) {
    }

    @Override
    public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
    }

    @Override
    public void truncated(final Path file, final long size) {
    }

    @Override
    public void forcing(final Path file) throws IOException {
    }

    @Override
    public void folderForcing(final Path folder) throws IOException {
    }

    @Override
    public void moved(final Path from, final Path to) {
    }

    @Override
    public void deleted(final Path path) {
    }
}
