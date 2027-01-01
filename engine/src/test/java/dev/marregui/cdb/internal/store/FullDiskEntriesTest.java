package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardOpenOption;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CommitInDoubtException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/// A disk with no space for one more entry: a new file, a new folder, a hard link or a rename fails, while files
/// already there take their bytes. The store runs on a file system of its own that refuses them before they are done,
/// as a disk does.
class FullDiskEntriesTest {

    private static final String FULL = "No space left on device";
    // far over the entries of one statement on two rows: reached, the disk is refusing entries it should not
    private static final int MAX_ENTRIES = 200;
    private static final List<String> SEEDED = List.of("1|a", "2|b");

    @TempDir
    private Path dir;

    /// The disk fills at each new entry of a statement in turn and stays full until the store closed. A refusal names
    /// the full disk and leaves the rows as they were, an answer holds; with space again the store takes the
    /// statement, at once or, when it refuses the table's commits until then, once it is opened again.
    @ParameterizedTest
    @EnumSource
    void aDiskFullOfEntriesLosesNothing(final Change change) throws IOException {
        final Map<Entry, Integer> refusals = new EnumMap<>(Entry.class);
        int entries = 0;
        int atOnce = 0;
        Entry refused;
        do {
            assertThat(entries).as("entries of one statement").isLessThan(MAX_ENTRIES);
            final String at = "entries=" + entries;
            final FillingDisk disk = new FillingDisk();
            final Path root = disk.path(Files.createDirectory(dir.resolve("store" + entries)));
            seed(root);
            boolean done;
            try (final Cdb cdb = Cdb.open(root)) {
                if (change.direct) {
                    ViewPowerCutTest.store(cdb).directRows = 0;
                }
                disk.fillAfter(entries);
                final CdbException refusal = catchThrowableOfType(CdbException.class, () -> cdb.run(change.sql));
                done = refusal == null;
                if (!done) {
                    // the operator reads in the refusal what to repair
                    assertThat(refusal).as(at).isNotInstanceOf(CommitInDoubtException.class)
                            .hasMessageContaining(FULL);
                    assertThat(rows(cdb)).as("refused, " + at).isEqualTo(SEEDED);
                    refusals.merge(disk.refused(), 1, Integer::sum);
                    disk.free();
                    final CdbException again = catchThrowableOfType(CdbException.class, () -> cdb.run(change.sql));
                    done = again == null;
                    if (done) {
                        atOnce++;
                    } else {
                        assertThat(again).as("space again, " + at)
                                .hasMessageStartingWith("refuse commit to failed table").hasMessageContaining(FULL);
                    }
                    assertThat(rows(cdb)).as("space again, " + at).isEqualTo(done ? change.after : SEEDED);
                }
            }
            refused = disk.refused();
            disk.free();
            try (final Cdb cdb = Cdb.open(root)) {
                assertThat(rows(cdb)).as("reopened, " + at).isEqualTo(done ? change.after : SEEDED);
                if (!done) {
                    cdb.run(change.sql);
                }
            }
            try (final Cdb cdb = Cdb.open(root)) {
                assertThat(rows(cdb)).as("reopened again, " + at).isEqualTo(change.after);
            }
            entries++;
        } while (refused != null);
        System.out.println("FullDiskEntriesTest change=" + change + " entries=" + (entries - 1) + " refusals="
                + refusals + " atOnce=" + atOnce);
        assertThat(refusals.keySet()).as("entries whose failure refuses the statement").isEqualTo(change.refusedBy);
    }

    private static List<String> rows(final Cdb cdb) {
        final CdbResult result = cdb.run("SELECT * FROM m ORDER BY ts");
        final List<String> rows = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            rows.add(result.getLong(row, 1) + (result.columnCount() == 2 ? "" : "|" + result.getText(row, 2)));
        }
        return rows;
    }

    // two rows of two days, checkpointed by the close
    private static void seed(final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE m (ts TIMESTAMP, x LONG, v VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO m VALUES ('2026-11-01T00:00:00Z', 1, 'a'), ('2026-11-02T00:00:00Z', 2, 'b')");
        }
    }

    /// A statement, whether it is a checkpoint of its own or a record of the log, the rows after it, and the entries
    /// that refuse it.
    private enum Change {

        DROP_COLUMN("ALTER TABLE m DROP COLUMN v", true, List.of("1", "2"),
                Set.of(Entry.FILE, Entry.FOLDER, Entry.LINK, Entry.RENAME)),
        INSERT("INSERT INTO m VALUES ('2026-11-03T00:00:00Z', 3, 'c')", true, List.of("1|a", "2|b", "3|c"),
                Set.of(Entry.FILE, Entry.FOLDER, Entry.RENAME)),
        INSERT_LOGGED("INSERT INTO m VALUES ('2026-11-03T00:00:00Z', 3, 'c')", false, List.of("1|a", "2|b", "3|c"),
                Set.of()),
        UPDATE("UPDATE m SET x = x + 100", true, List.of("101|a", "102|b"),
                Set.of(Entry.FILE, Entry.FOLDER, Entry.LINK, Entry.RENAME));

        final List<String> after;
        final boolean direct;
        final Set<Entry> refusedBy;
        final String sql;

        Change(final String sql, final boolean direct, final List<String> after, final Set<Entry> refusedBy) {
            this.sql = sql;
            this.direct = direct;
            this.after = after;
            this.refusedBy = refusedBy;
        }
    }

    /// What takes a place in a folder.
    private enum Entry {
        FILE, FOLDER, LINK, RENAME
    }

    /// The default file system, whose disk takes no new entry after some. Its paths are [DiskPath]s.
    private static final class FillingDisk extends FileSystemProvider {

        private final FileSystem files = new DiskFiles(this);

        // guarded by this: set by the test's thread, counted down by any thread of the store
        private int left = Integer.MAX_VALUE;
        private Entry refused;

        @Override
        public void checkAccess(final Path path, final AccessMode... modes) throws IOException {
            provider().checkAccess(real(path), modes);
        }

        @Override
        public void copy(final Path source, final Path target, final CopyOption... options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void createDirectory(final Path folder, final FileAttribute<?>... attributes) throws IOException {
            take(Entry.FOLDER, folder);
            provider().createDirectory(real(folder), attributes);
        }

        @Override
        public void createLink(final Path link, final Path existing) throws IOException {
            take(Entry.LINK, link);
            provider().createLink(real(link), real(existing));
        }

        @Override
        public void delete(final Path path) throws IOException {
            provider().delete(real(path));
        }

        @Override
        public <V extends FileAttributeView> V getFileAttributeView(final Path path, final Class<V> type,
                final LinkOption... options) {
            return provider().getFileAttributeView(real(path), type, options);
        }

        @Override
        public FileStore getFileStore(final Path path) throws IOException {
            return provider().getFileStore(real(path));
        }

        @Override
        public FileSystem getFileSystem(final URI uri) {
            return files;
        }

        @Override
        public Path getPath(final URI uri) {
            return path(Path.of(uri));
        }

        @Override
        public String getScheme() {
            return "filling";
        }

        @Override
        public boolean isHidden(final Path path) throws IOException {
            return provider().isHidden(real(path));
        }

        @Override
        public boolean isSameFile(final Path path, final Path other) throws IOException {
            return provider().isSameFile(real(path), real(other));
        }

        @Override
        public void move(final Path source, final Path target, final CopyOption... options) throws IOException {
            take(Entry.RENAME, target);
            provider().move(real(source), real(target), options);
        }

        @Override
        public SeekableByteChannel newByteChannel(final Path path, final Set<? extends OpenOption> options,
                final FileAttribute<?>... attributes) throws IOException {
            return newFileChannel(path, options, attributes);
        }

        @Override
        public DirectoryStream<Path> newDirectoryStream(final Path folder,
                final DirectoryStream.Filter<? super Path> filter) throws IOException {
            final DirectoryStream<Path> entries =
                    provider().newDirectoryStream(real(folder), entry -> filter.accept(path(entry)));
            return new DirectoryStream<>() {
                @Override
                public void close() throws IOException {
                    entries.close();
                }

                @Override
                public Iterator<Path> iterator() {
                    return StreamSupport.stream(entries.spliterator(), false).map(FillingDisk.this::path).iterator();
                }
            };
        }

        @Override
        public FileChannel newFileChannel(final Path path, final Set<? extends OpenOption> options,
                final FileAttribute<?>... attributes) throws IOException {
            final boolean creates = options.contains(StandardOpenOption.CREATE)
                    || options.contains(StandardOpenOption.CREATE_NEW);
            if (creates && Files.notExists(real(path), LinkOption.NOFOLLOW_LINKS)) {
                take(Entry.FILE, path);
            }
            return provider().newFileChannel(real(path), options, attributes);
        }

        @Override
        public FileSystem newFileSystem(final URI uri, final Map<String, ?> environment) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <A extends BasicFileAttributes> A readAttributes(final Path path, final Class<A> type,
                final LinkOption... options) throws IOException {
            return provider().readAttributes(real(path), type, options);
        }

        @Override
        public Map<String, Object> readAttributes(final Path path, final String attributes,
                final LinkOption... options) throws IOException {
            return provider().readAttributes(real(path), attributes, options);
        }

        @Override
        public void setAttribute(final Path path, final String attribute, final Object value,
                final LinkOption... options) throws IOException {
            provider().setAttribute(real(path), attribute, value, options);
        }

        synchronized void fillAfter(final int entries) {
            left = entries;
        }

        synchronized void free() {
            left = Integer.MAX_VALUE;
        }

        // the path `real` on this disk; none for none
        Path path(final Path real) {
            return real == null ? null : new DiskPath(files, real);
        }

        // the first entry refused, null for none
        synchronized Entry refused() {
            return refused;
        }

        private static FileSystemProvider provider() {
            return Path.of("").getFileSystem().provider();
        }

        private static Path real(final Path path) {
            return path instanceof DiskPath(_, final Path real) ? real : path;
        }

        private synchronized void take(final Entry entry, final Path path) throws FileSystemException {
            if (left == 0) {
                refused = refused == null ? entry : refused;
                throw new FileSystemException(path.toString(), null, FULL);
            }
            left--;
        }
    }

    /// The file system of a [FillingDisk]: the default one's names.
    private static final class DiskFiles extends FileSystem {

        private final FillingDisk disk;
        private final FileSystem real = Path.of("").getFileSystem();

        DiskFiles(final FillingDisk disk) {
            this.disk = disk;
        }

        @Override
        public void close() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Iterable<FileStore> getFileStores() {
            return real.getFileStores();
        }

        @Override
        public Path getPath(final String first, final String... more) {
            return disk.path(real.getPath(first, more));
        }

        @Override
        public PathMatcher getPathMatcher(final String pattern) {
            final PathMatcher matcher = real.getPathMatcher(pattern);
            return path -> matcher.matches(FillingDisk.real(path));
        }

        @Override
        public Iterable<Path> getRootDirectories() {
            return StreamSupport.stream(real.getRootDirectories().spliterator(), false).map(disk::path).toList();
        }

        @Override
        public String getSeparator() {
            return real.getSeparator();
        }

        @Override
        public UserPrincipalLookupService getUserPrincipalLookupService() {
            return real.getUserPrincipalLookupService();
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public boolean isReadOnly() {
            return false;
        }

        @Override
        public WatchService newWatchService() {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileSystemProvider provider() {
            return disk;
        }

        @Override
        public Set<String> supportedFileAttributeViews() {
            return real.supportedFileAttributeViews();
        }
    }

    /// A path of a [FillingDisk]: `real`'s names, with `files` as its file system.
    private record DiskPath(FileSystem files, Path real) implements Path {

        @Override
        public int compareTo(final Path other) {
            return real.compareTo(FillingDisk.real(other));
        }

        @Override
        public boolean endsWith(final Path other) {
            return real.endsWith(FillingDisk.real(other));
        }

        @Override
        public Path getFileName() {
            return path(real.getFileName());
        }

        @Override
        public FileSystem getFileSystem() {
            return files;
        }

        @Override
        public Path getName(final int index) {
            return path(real.getName(index));
        }

        @Override
        public int getNameCount() {
            return real.getNameCount();
        }

        @Override
        public Path getParent() {
            return path(real.getParent());
        }

        @Override
        public Path getRoot() {
            return path(real.getRoot());
        }

        @Override
        public boolean isAbsolute() {
            return real.isAbsolute();
        }

        @Override
        public Path normalize() {
            return path(real.normalize());
        }

        @Override
        public WatchKey register(final WatchService watcher, final WatchEvent.Kind<?>[] events,
                final WatchEvent.Modifier... modifiers) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Path relativize(final Path other) {
            return path(real.relativize(FillingDisk.real(other)));
        }

        @Override
        public Path resolve(final Path other) {
            return path(real.resolve(FillingDisk.real(other)));
        }

        @Override
        public boolean startsWith(final Path other) {
            return real.startsWith(FillingDisk.real(other));
        }

        @Override
        public Path subpath(final int from, final int to) {
            return path(real.subpath(from, to));
        }

        @Override
        public Path toAbsolutePath() {
            return path(real.toAbsolutePath());
        }

        @Override
        public Path toRealPath(final LinkOption... options) throws IOException {
            return path(real.toRealPath(options));
        }

        @Override
        public String toString() {
            return real.toString();
        }

        @Override
        public URI toUri() {
            return real.toUri();
        }

        private Path path(final Path other) {
            return other == null ? null : new DiskPath(files, other);
        }
    }
}
