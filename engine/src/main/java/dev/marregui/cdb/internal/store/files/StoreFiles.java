package dev.marregui.cdb.internal.store.files;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Set;

import org.jetbrains.annotations.TestOnly;

/**
 * The file operations of the store that change the disk, map or lock a file, and those a power-cut test watches
 * ({@link Recorder}). A partition's column files grow only past their committed end, and are cut only
 * when the store opens, before anything maps them: a version folder is deleted only when no reader maps it. So a
 * mapping never meets a file cut under it.
 */
public final class StoreFiles {

    /**
     * Run on the writing thread after each buffer written into a file, and after each file linked: how the apply of
     * a table's commits tells the reads that wait for them that it goes on. Unbound, a write tells nobody.
     */
    public static final ScopedValue<Runnable> WRITTEN = ScopedValue.newInstance();

    private static final System.Logger LOG = System.getLogger(StoreFiles.class.getName());
    private static final Set<PosixFilePermission> OWNER_ONLY = Set.copyOf(EnumSet.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
    // bytes read per step of a copy: a sizing hint
    private static final int COPY_BYTES = 1 << 20;
    // zeros written per step past a log's last record: a sizing hint
    private static final ByteBuffer ZEROS = ByteBuffer.allocateDirect(1 << 16).asReadOnlyBuffer();

    /**
     * Sees every operation that changes the disk, in the order the store makes them; a power-cut test replays them
     * into a model of what a crash keeps. Null outside such a test. Written by the test's thread before and after the
     * store runs; read by whichever thread makes a store write, the volatile read ordering it after the test's write.
     */
    @TestOnly
    public static volatile Recorder recorder;

    /**
     * The disk operations of the store, as a power-cut test sees them. {@code forcing} and {@code folderForcing} run
     * before the force and may throw, as a failed force would.
     */
    @TestOnly
    public interface Recorder {

        /** {@code path}, a file or a folder, was created empty. */
        void created(Path path);

        /** {@code bytes} were written into {@code file} at {@code position}; a test fails the write by throwing. */
        void wrote(Path file, long position, ByteBuffer bytes) throws IOException;

        /** {@code file} was cut to {@code size} bytes. */
        void truncated(Path file, long size);

        /** {@code file}'s data is about to be forced to the device. */
        void forcing(Path file) throws IOException;

        /** {@code folder}'s entries are about to be forced to the device. */
        void folderForcing(Path folder) throws IOException;

        /** {@code from} was renamed to {@code to}, replacing it. */
        void moved(Path from, Path to);

        /**
         * {@code target}, a new name, was given to the file {@code source}: both name one file from now on. A
         * recorder that models no names, only forces or failures, has nothing to do.
         */
        default void linked(final Path source, final Path target) {
        }

        /** {@code path}, a file or an empty folder, was deleted. */
        void deleted(Path path);

        /**
         * A delete of {@code path} is about to run, whether or not it exists: the cost of a missing one is an error.
         */
        default void deleting(final Path path) {
        }

        /** A channel on {@code path}, a file or a folder, is about to be opened; it changes nothing on the disk. */
        default void opening(final Path path) {
        }

        /** The owner is about to take this force channel. A leak check may observe whether it is closed. */
        default void openedForForce(final Path path, final FileChannel channel) {
        }
    }

    private StoreFiles() {
    }

    /**
     * The channel of {@code file} holding the exclusive lock on it, the file made when missing; null when another
     * process, or another channel in this JVM, holds it. The lock goes when the channel closes, or the process ends.
     */
    public static FileChannel lockExclusively(final Path file) throws IOException {
        final FileChannel channel = open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() != null) {
                return channel;
            }
        } catch (final OverlappingFileLockException _) {
            // this JVM already holds it, through another store on the same root
        } catch (final IOException | RuntimeException | Error e) {
            try {
                channel.close();
            } catch (final IOException closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
        channel.close();
        return null;
    }

    /**
     * Leaves {@code folder} to its owner alone, {@code rwx------}, whatever it was created with. Throws, the folder as
     * it was, when its permissions cannot be changed: on a folder of another user, and on a file system without POSIX
     * permissions.
     */
    public static void makePrivate(final Path folder) throws IOException {
        final PosixFileAttributeView view = Files.getFileAttributeView(folder, PosixFileAttributeView.class);
        if (view == null) {
            throw new IOException("cannot set permissions, file system has none [folder=" + folder + ']');
        }
        if (!view.readAttributes().permissions().equals(OWNER_ONLY)) {
            view.setPermissions(OWNER_ONLY);
        }
    }

    /** Maps {@code file} read-only into {@code arena}; an empty file is an empty segment. */
    public static MemorySegment map(final Path file, final Arena arena) throws IOException {
        try (final FileChannel channel = open(file, StandardOpenOption.READ)) {
            final long size = channel.size();
            return size == 0L ? MemorySegment.NULL : channel.map(FileChannel.MapMode.READ_ONLY, 0L, size, arena);
        }
    }

    /** The whole of {@code file} as UTF-8 text, read from a mapping. */
    public static String readText(final Path file) throws IOException {
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment segment = map(file, arena);
            final long size = segment.byteSize();
            if (size > Integer.MAX_VALUE) {
                throw new IOException("refuse text file over 2 GB [file=" + file + ", bytes=" + size + ']');
            }
            final byte[] bytes = new byte[(int) size];
            MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, 0L, bytes, 0, bytes.length);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    /** Returns null only when the directory entry is absent, including a check for dangling links. */
    public static String readTextIfPresent(final Path file) throws IOException {
        try {
            return readText(file);
        } catch (final NoSuchFileException e) {
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            throw e;
        }
    }

    /** Returns null for a confirmed absent entry and preserves catalog lookup failures. */
    public static BasicFileAttributes attributesIfPresent(final Path file,
            final LinkOption... options) throws IOException {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class, options);
        } catch (final NoSuchFileException e) {
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            throw e;
        }
    }

    /** Writes {@code bytes} to the new file {@code file} and forces it to the device. */
    static void writeNew(final Path file, final ByteBuffer bytes) throws IOException {
        writeNew(file, bytes, true);
    }

    /** Writes {@code bytes} to the new file {@code file}, forced to the device when {@code force}. */
    public static void writeNew(final Path file, final ByteBuffer bytes, final boolean force) throws IOException {
        try (final FileChannel channel = open(file, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            final Recorder r = recorder;
            if (r != null) {
                r.created(file);
            }
            final ByteBuffer written = bytes.duplicate();
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            if (r != null) {
                r.wrote(file, 0L, written);
            }
            tellWritten();
            if (force) {
                force(channel, file);
            }
        }
    }

    /** Appends {@code bytes} to {@code file}, created when missing, and forces it to the device. */
    public static void append(final Path file, final ByteBuffer bytes) throws IOException {
        append(file, bytes, true);
    }

    /** Appends {@code bytes} to {@code file}, created when missing, forced to the device when {@code force}. */
    public static void append(final Path file, final ByteBuffer bytes, final boolean force) throws IOException {
        final boolean existed = Files.exists(file);
        try (final FileChannel channel = open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND)) {
            final Recorder r = recorder;
            if (r != null && !existed) {
                r.created(file);
            }
            final long at = channel.size();
            final ByteBuffer written = bytes.duplicate();
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            if (r != null) {
                r.wrote(file, at, written);
            }
            tellWritten();
            if (force) {
                force(channel, file);
            }
        }
    }

    /**
     * Writes {@code bytes} into the existing {@code file} from {@code position}, then {@code zeroBytes} zeros after
     * them, and with {@code force} forces both through the same channel as {@link #forceData} does. So that the caller
     * can tell them from a failed write, a file that cannot be opened is thrown as {@link NotWritten}, and a failure
     * from the force on, the channel's close included, as {@link ForceFailed}; the cause of either is the failure with
     * what was suppressed on it.
     */
    public static void writeTellingForce(final Path file, final long position, final ByteBuffer bytes,
            final int zeroBytes, final boolean force) throws IOException {
        final FileChannel opened;
        try {
            opened = open(file, StandardOpenOption.WRITE);
        } catch (final IOException e) {
            throw new NotWritten(e);
        }
        // from the force on, a failure, the channel's close included, may have left the written bytes on the device
        boolean forcing = false;
        try (final FileChannel channel = opened) {
            long at = write(channel, file, position, bytes);
            for (int left = zeroBytes; left > 0;) {
                final ByteBuffer zeros = ZEROS.duplicate().limit(Math.min(left, ZEROS.capacity()));
                left -= zeros.remaining();
                at = write(channel, file, at, zeros);
            }
            if (force) {
                forcing = true;
                forceData(channel, file);
            }
        } catch (final IOException e) {
            throw forcing ? new ForceFailed(e) : e;
        }
    }

    /** A write that failed before its first byte, as the file could not be opened; that failure is the cause. */
    public static final class NotWritten extends IOException {

        NotWritten(final IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** A force that failed after the bytes it was to cover were written; the force's failure is the cause. */
    public static final class ForceFailed extends IOException {

        ForceFailed(final IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /**
     * Writes {@code bytes} into the existing {@code file} from {@code position}, over whatever lies there, and forces
     * it to the device; the file grows when the bytes reach past its end.
     */
    @TestOnly
    public static void writeAt(final Path file, final long position, final ByteBuffer bytes) throws IOException {
        writeAt(file, position, bytes, true);
    }

    /**
     * Writes {@code bytes} into the existing {@code file} from {@code position}, over whatever lies there, forced to
     * the device when {@code force}; the file grows when the bytes reach past its end.
     */
    public static void writeAt(final Path file, final long position, final ByteBuffer bytes, final boolean force)
            throws IOException {
        try (final FileChannel channel = open(file, StandardOpenOption.WRITE)) {
            write(channel, file, position, bytes);
            if (force) {
                force(channel, file);
            }
        }
    }

    // writes all of bytes into file from position; returns the position after them
    private static long write(final FileChannel channel, final Path file, final long position, final ByteBuffer bytes)
            throws IOException {
        final ByteBuffer written = bytes.duplicate();
        long at = position;
        while (bytes.hasRemaining()) {
            at += channel.write(bytes, at);
        }
        final Recorder r = recorder;
        if (r != null) {
            r.wrote(file, position, written);
        }
        tellWritten();
        return at;
    }

    private static void tellWritten() {
        if (WRITTEN.isBound()) {
            WRITTEN.get().run();
        }
    }

    /**
     * Copies {@code source}, a file outside the store, into the new file {@code target}, unforced, through the store's
     * writes, so the copy's bytes are those a power cut can keep; one buffer at a time, whatever the file's size.
     */
    public static void copyNew(final Path source, final Path target) throws IOException {
        writeNew(target, ByteBuffer.allocate(0), false);
        try (final FileChannel in = FileChannel.open(source, StandardOpenOption.READ)) {
            final ByteBuffer buffer = ByteBuffer.allocate(COPY_BYTES);
            while (in.read(buffer) >= 0) {
                buffer.flip();
                if (buffer.hasRemaining()) {
                    append(target, buffer, false);
                }
                buffer.clear();
            }
        }
    }

    /**
     * Copies the bytes of {@code source} from {@code from} up to {@code to} into {@code target}, replacing it: written
     * to {@code <target>.tmp}, forced, moved over it atomically, then the folder forced, one buffer at a time. A throw
     * leaves an earlier {@code target} or the whole new one.
     */
    public static void copyRange(final Path source, final long from, final long to, final Path target)
            throws IOException {
        final Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        delete(tmp);
        try (final FileChannel in = open(source, StandardOpenOption.READ)) {
            writeNew(tmp, ByteBuffer.allocate(0), false);
            final ByteBuffer buffer = ByteBuffer.allocate(COPY_BYTES);
            long at = from;
            while (at < to) {
                final int read = in.read(buffer.clear().limit((int) Math.min(COPY_BYTES, to - at)), at);
                if (read < 0) {
                    break;
                }
                at += read;
                append(tmp, buffer.flip(), false);
            }
            force(tmp);
        } catch (final IOException | RuntimeException e) {
            try {
                // a part of a copy would hold the space the disk lacks
                delete(tmp);
            } catch (final IOException | RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        forceReplacement(tmp, target).orThrow();
    }

    /**
     * Gives the existing file {@code source} the new name {@code target}, unforced: a hard link, so both names share
     * one file and its bytes are written once; the name is durable once its folder is forced. Where the file system
     * refuses hard links, a copy through {@link #copyNew}, the target unforced as well. Either way the bytes under
     * {@code target} are those of {@code source} up to its end, and nothing writes below a committed end, so sharing
     * them is safe: a column file grows only past its committed end and is cut only on open.
     */
    public static void link(final Path source, final Path target) throws IOException {
        try {
            Files.createLink(target, source);
        } catch (final UnsupportedOperationException | FileSystemException e) {
            if (e instanceof FileAlreadyExistsException || e instanceof NoSuchFileException) {
                throw (FileSystemException) e;
            }
            LOG.log(System.Logger.Level.DEBUG, "cannot link file, copying it [source=" + source + ", target="
                    + target + ", cause=" + StoreDiagnostics.cause(e) + ']');
            copyNew(source, target);
            return;
        }
        final Recorder r = recorder;
        if (r != null) {
            r.linked(source, target);
        }
        tellWritten();
    }

    /**
     * Tells the recorder of {@code file}, written whole by a library that does its own I/O: created, then its bytes
     * as they lie. Without a recorder (outside power-cut tests) it reads nothing.
     */
    public static void adopt(final Path file) throws IOException {
        final Recorder r = recorder;
        if (r != null) {
            r.created(file);
            r.wrote(file, 0L, ByteBuffer.wrap(Files.readAllBytes(file)));
        }
    }

    /** Forces the data of the existing {@code file} to the device. */
    public static void force(final Path file) throws IOException {
        try (final FileChannel channel = open(file, StandardOpenOption.WRITE)) {
            force(channel, file);
        }
    }

    /** {@link #force(Path)} of every file in {@code folder}. */
    public static void forceFiles(final Path folder) throws IOException {
        try (final DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
            for (final Path file : files) {
                force(file);
            }
        }
    }

    /**
     * A channel on the existing {@code file} for {@link #force(FileChannel, Path)}, kept open by an owner that forces
     * the file often, so no force opens it; the owner closes it. An interrupt during a force through it closes it.
     */
    public static FileChannel openForForce(final Path file) throws IOException {
        final FileChannel channel = open(file, StandardOpenOption.WRITE);
        final Recorder r = recorder;
        if (r != null) {
            try {
                r.openedForForce(file, channel);
            } catch (final RuntimeException | Error e) {
                try {
                    channel.close();
                } catch (final IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
                throw e;
            }
        }
        return channel;
    }

    /**
     * A read-only channel on the existing {@code file} for positional reads into the heap, never a mapping: its owner
     * may cut the file once it has read it, and closes the channel.
     */
    public static FileChannel openForRead(final Path file) throws IOException {
        return open(file, StandardOpenOption.READ);
    }

    /**
     * Creates the folder {@code folder} when it is missing, its parent existing; its entry is durable once the parent
     * is forced.
     */
    public static void createFolder(final Path folder) throws IOException {
        if (Files.isDirectory(folder)) {
            return;
        }
        Files.createDirectory(folder);
        final Recorder r = recorder;
        if (r != null) {
            r.created(folder);
        }
    }

    /** Deletes {@code path}, a file or an empty folder, when it exists. */
    public static void delete(final Path path) throws IOException {
        final Recorder r = recorder;
        if (r != null) {
            r.deleting(path);
        }
        if (Files.deleteIfExists(path)) {
            if (r != null) {
                r.deleted(path);
            }
        }
    }

    /** The little-endian long at {@code position} of {@code file}. */
    public static long readLong(final Path file, final long position) throws IOException {
        final ByteBuffer buffer = ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        try (final FileChannel channel = open(file, StandardOpenOption.READ)) {
            long at = position;
            while (buffer.hasRemaining()) {
                final int read = channel.read(buffer, at);
                if (read < 0) {
                    throw new IOException("cannot read past end of file [file=" + file + ", position=" + position
                            + ']');
                }
                at += read;
            }
        }
        return buffer.flip().getLong();
    }

    /**
     * Cuts {@code file} to {@code size} bytes: a column file only on open, before anything maps it; a log and a
     * dictionary, which nothing maps, at any time.
     */
    public static void truncate(final Path file, final long size) throws IOException {
        try (final FileChannel channel = open(file, StandardOpenOption.WRITE)) {
            channel.truncate(size);
            final Recorder r = recorder;
            if (r != null) {
                r.truncated(file, size);
            }
            force(channel, file);
        }
    }

    /** Returns -1 for a missing file and preserves other lookup failures. */
    public static long sizeIfPresent(final Path file) throws IOException {
        try {
            return Files.size(file);
        } catch (final NoSuchFileException _) {
            return -1L;
        }
    }

    /**
     * Makes a recovery trim durable before a writer can append to the file. The empty marker's name survives a crash
     * before the force, even when the file already shows the trimmed size on the next process start. If the marker
     * deletion is lost, the next start forces the file again.
     */
    public static void trimTail(final Path file, final long bytes, final long committedBytes) throws IOException {
        final Path marker = trimMarker(file);
        final boolean marked = sizeIfPresent(marker) >= 0L;
        if (bytes > committedBytes) {
            if (!marked) {
                writeNew(marker, ByteBuffer.allocate(0), false);
            }
            forceFolder(file.getParent());
            truncate(file, committedBytes);
        } else if (marked) {
            force(file);
        } else {
            return;
        }
        delete(marker);
    }

    private static Path trimMarker(final Path file) {
        // A column filename can already take up the filesystem's whole component limit.
        final byte[] name = file.getFileName().toString().getBytes(StandardCharsets.UTF_8);
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(name);
            return file.resolveSibling(".trim-" + HexFormat.of().formatHex(digest));
        } catch (final NoSuchAlgorithmException e) {
            // Every Java implementation provides SHA-256.
            throw new AssertionError(e);
        }
    }

    /**
     * Replaces {@code file} with {@code text} whole: written to {@code <file>.tmp}, forced, moved over it atomically,
     * then its folder forced, so a crash leaves the old content or the new, never a mix. Throws when the old
     * content is still in place.
     */
    public static Published replaceText(final Path file, final String text) throws IOException {
        return forceReplacement(moveText(file, text), file);
    }

    /**
     * Replaces the file atomically and returns the temporary path it moved. The caller can record the move before
     * notifying the recorder or forcing the rename with {@link #forceReplacement}.
     */
    public static Path moveText(final Path file, final String text) throws IOException {
        final Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        final ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
        try {
            writeNew(tmp, bytes);
        } catch (final FileAlreadyExistsException _) {
            // a crash between the write and the move left it, rare: deleted then, not before every replace, where
            // the delete of a missing file costs an exception inside the JDK
            delete(tmp);
            writeNew(tmp, bytes);
        }
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return tmp;
    }

    /** Reports the move and forces the folder, whose failure is logged and returned, as the move is done. */
    public static Published forceReplacement(final Path tmp, final Path file) {
        final Recorder r = recorder;
        if (r != null) {
            r.moved(tmp, file);
        }
        try {
            forceFolder(file.getParent());
            return Published.DURABLE;
        } catch (final IOException e) {
            // an interrupt closing the channel keeps the thread's interrupt status set for the caller to see
            StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot force folder after replace [file="
                    + StoreDiagnostics.printable(file.toString()) + ']', e);
            return new Published.NotForced(e);
        }
    }

    /** Forces {@code folder}'s entries to the device, so a rename in it survives a crash. */
    public static void forceFolder(final Path folder) throws IOException {
        final Recorder r = recorder;
        if (r != null) {
            r.folderForcing(folder);
        }
        try (final FileChannel channel = open(folder, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /** Forces the data of {@code file} to the device through {@code channel}, a channel on it. */
    public static void force(final FileChannel channel, final Path file) throws IOException {
        final Recorder r = recorder;
        if (r != null) {
            r.forcing(file);
        }
        channel.force(true);
    }

    /**
     * As {@link #force(FileChannel, Path)}, but leaves out what no read of the data needs, as the modification time: a
     * write inside the file then costs no write of the file's own record. A new length is forced with the data.
     */
    public static void forceData(final FileChannel channel, final Path file) throws IOException {
        final Recorder r = recorder;
        if (r != null) {
            r.forcing(file);
        }
        channel.force(false);
    }

    private static FileChannel open(final Path path, final StandardOpenOption... options) throws IOException {
        final Recorder r = recorder;
        if (r != null) {
            r.opening(path);
        }
        return FileChannel.open(path, options);
    }

    /**
     * Deletes a dropped table's folder {@code dir}: every entry but {@code marker}, the folder forced, then
     * {@code marker} and the folder; a power cut part way leaves the marker while any other entry is left.
     */
    public static void deleteTable(final Path dir, final String marker) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (final DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (final Path entry : entries) {
                if (entry.getFileName().toString().equals(marker)) {
                    continue;
                }
                if (Files.isDirectory(entry)) {
                    deleteFolder(entry);
                } else {
                    delete(entry);
                }
            }
        }
        forceFolder(dir);
        delete(dir.resolve(marker));
        delete(dir);
    }

    /** Deletes a partition folder and its files, or a symbolic link without visiting its target. */
    public static void deleteFolder(final Path folder) throws IOException {
        if (Files.isSymbolicLink(folder)) {
            delete(folder);
            return;
        }
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (final DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
            for (final Path file : files) {
                delete(file);
            }
        }
        delete(folder);
    }
}
