package dev.marregui.cdb.internal.store.files;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import dev.marregui.cdb.CdbException;

/**
 * One file of the {@link ExternalFiles} folder as a statement found it: its size, its last write and its identity on
 * disk. A file that is no longer the same is refused, so one statement never reads two versions of it.
 */
public final class ExternalFile {

    // the file's identity where the file system has one, else null
    private final Object key;
    private final FileTime modified;
    private final String name;
    private final AtomicInteger openFiles;
    private final Path path;
    private final long sizeBytes;

    ExternalFile(
            final String name,
            final Path path,
            final BasicFileAttributes attributes,
            final AtomicInteger openFiles
    ) {
        this.name = name;
        this.path = path;
        this.sizeBytes = attributes.size();
        this.modified = attributes.lastModifiedTime();
        this.key = attributes.fileKey();
        this.openFiles = openFiles;
    }

    /** Refuses a file that was written, replaced or deleted since the statement found it. */
    public void check() {
        try {
            final BasicFileAttributes now =
                    Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (now.isRegularFile() && now.size() == sizeBytes && now.lastModifiedTime().equals(modified)
                    && Objects.equals(now.fileKey(), key)) {
                return;
            }
        } catch (final IOException failure) {
            throw new CdbException("cannot read file that disappeared during the statement [file=" + name + ']',
                    failure);
        }
        throw new CdbException("cannot read file that changed during the statement [file=" + name + ']', -1);
    }

    /** The path the statement gave, or the folder it gave and the name its pattern matched. */
    public String name() {
        return name;
    }

    /**
     * Opens the file. Its path is checked before, as opening a pipe put in its place waits for a writer, and again
     * after, as it is then: a link put in the path's place, in any part of it, is refused.
     */
    public Opened open() {
        check();
        final FileChannel channel;
        try {
            channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        } catch (final IOException failure) {
            check();
            throw new CdbException("cannot open file [file=" + name + ']', failure);
        }
        final Opened opened = new Opened(channel, openFiles);
        try {
            checkPath();
            check();
            return opened;
        } catch (final RuntimeException | Error failure) {
            try {
                opened.close();
            } catch (final IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    @Override
    public String toString() {
        return name;
    }

    // refuses a link in any folder of the path: they were free of them when the statement found the file. The file's
    // own name is left to check()
    private void checkPath() {
        final Path folder = path.getParent();
        try {
            if (folder.toRealPath().equals(folder)) {
                return;
            }
        } catch (final IOException failure) {
            throw new CdbException("cannot open file [file=" + name + ']', failure);
        }
        throw new CdbException("cannot read file that changed during the statement [file=" + name + ']', -1);
    }

    /** The open file, counted until it is closed. */
    public static final class Opened implements Closeable {

        private final FileChannel channel;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicInteger openFiles;

        private Opened(final FileChannel channel, final AtomicInteger openFiles) {
            this.channel = channel;
            this.openFiles = openFiles;
            openFiles.incrementAndGet();
        }

        /** The channel to read from; it belongs to this object. */
        public FileChannel channel() {
            return channel;
        }

        @Override
        public void close() throws IOException {
            if (closed.compareAndSet(false, true)) {
                channel.close();
                openFiles.decrementAndGet();
            }
        }
    }
}
