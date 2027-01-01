package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;

import dev.marregui.cdb.internal.store.files.StoreFiles;

/// A recorder that hands every operation to a [DiskModel]: a test overrides the one it holds or fails.
class ModelRecorder implements StoreFiles.Recorder {

    final DiskModel model;

    ModelRecorder(final DiskModel model) {
        this.model = model;
    }

    @Override
    public void created(final Path path) {
        model.created(path);
    }

    @Override
    public void deleted(final Path path) {
        model.deleted(path);
    }

    @Override
    public void deleting(final Path path) {
        model.deleting(path);
    }

    @Override
    public void folderForcing(final Path folder) throws IOException {
        model.folderForcing(folder);
    }

    @Override
    public void forcing(final Path file) throws IOException {
        model.forcing(file);
    }

    @Override
    public void linked(final Path source, final Path target) {
        model.linked(source, target);
    }

    @Override
    public void moved(final Path from, final Path to) {
        model.moved(from, to);
    }

    @Override
    public void openedForForce(final Path path, final FileChannel channel) {
        model.openedForForce(path, channel);
    }

    @Override
    public void truncated(final Path file, final long size) {
        model.truncated(file, size);
    }

    @Override
    public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
        model.wrote(file, position, bytes);
    }
}
