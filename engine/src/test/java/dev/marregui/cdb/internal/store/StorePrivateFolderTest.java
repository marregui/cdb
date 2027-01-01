package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.StoreFiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

/// The data folder is its owner's alone from the open on, whoever made it: every file below it is behind it.
class StorePrivateFolderTest {

    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");

    /// A folder the open creates, and the one a backup leaves, which is opened as a store while it is written.
    @Test
    void aNewDataFolderAndABackupAreTheOwnersAlone(@TempDir final Path folder) throws IOException {
        final Path root = folder.resolve("data");
        final Path backup = folder.resolve("backup");
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(Files.getPosixFilePermissions(root)).isEqualTo(OWNER_ONLY);
            cdb.run("CREATE TABLE t (n LONG)");
            cdb.run("INSERT INTO t VALUES (7)");
            cdb.run("BACKUP TO '" + backup + "'");
            assertThat(Files.getPosixFilePermissions(backup)).isEqualTo(OWNER_ONLY);
        }
        try (final Cdb cdb = Cdb.open(backup)) {
            assertThat(cdb.run("SELECT n FROM t").getLong(0, 0)).isEqualTo(7L);
        }
    }

    /// A folder an older release left readable to all is closed to them before its lock file is opened, and its rows
    /// read as before.
    @Test
    void anOlderDataFolderIsClosedToOthersFirst(@TempDir final Path folder) throws IOException {
        final Path root = folder.resolve("data");
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (n LONG)");
            cdb.run("INSERT INTO t VALUES (7)");
        }
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"));
        final Queue<Set<PosixFilePermission>> opened = new ConcurrentLinkedQueue<>();
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void opening(final Path path) {
                if (!path.startsWith(root)) {
                    return;
                }
                try {
                    opened.add(Files.getPosixFilePermissions(root));
                } catch (final IOException e) {
                    throw new AssertionError("cannot read permissions [root=" + root + ']', e);
                }
            }
        };
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT n FROM t").getLong(0, 0)).isEqualTo(7L);
        } finally {
            StoreFiles.recorder = null;
        }
        assertThat(opened).isNotEmpty().allMatch(OWNER_ONLY::equals);
    }

    /// A folder on a file system without POSIX permissions stays as it is, and the open goes on, telling so in the log.
    /// The file system is a zip archive.
    @Test
    void aFolderWithoutPermissionsIsToldAndOpened(@TempDir final Path folder) throws IOException {
        try (final FileSystem zip = FileSystems.newFileSystem(folder.resolve("z.zip"), Map.of("create", "true"))) {
            final Path root = Files.createDirectory(zip.getPath("/data"));
            assertThat(warnings(() -> Store.open(root).close())).singleElement().asString()
                    .contains("cannot make data root private", "root=/data", "cause=");
            assertThat(root).isDirectory();
        }
    }

    /// The folder of another user stays as it is, and the open goes on, telling so in the log. The root of the file
    /// system is such a folder, and no store can be made in it: the open then fails at its lock file, past the warning.
    @Test
    void aFolderOfAnotherUserIsToldAndOpened() throws IOException {
        final Path root = Path.of("/");
        assumeThat(Files.isWritable(root)).as("the tests run as a user who may change /").isFalse();
        final Set<PosixFilePermission> before = Files.getPosixFilePermissions(root);
        assertThat(warnings(() -> assertThatThrownBy(() -> Store.open(root)).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot open store"))).singleElement().asString()
                .contains("cannot make data root private", "root=/", "cause=");
        assertThat(Files.getPosixFilePermissions(root)).isEqualTo(before);
    }

    // what the store warns of while open runs
    private static Queue<String> warnings(final Runnable open) {
        try (final Logged log = new Logged(Store.class)) {
            open.run();
            return log.messages;
        }
    }
}
