package dev.marregui.cdb.internal.store.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The files folder a statement reads: the paths it takes, those it refuses, and a file that changes between its find
/// and its read. Every refusal is an error at the position of the path, and no file stays open.
class ExternalFilesTest {

    private static final int POS = 7;

    @TempDir
    Path dir;

    private Path folder;
    private ExternalFiles files;

    @BeforeEach
    void open() throws IOException {
        folder = Files.createDirectory(dir.resolve("files")).toRealPath();
        files = ExternalFiles.of(folder, Files.createDirectory(dir.resolve("root")));
    }

    /// The folder must exist, be a folder, and share nothing with the store's root.
    @Test
    void theFolderIsChecked() throws IOException {
        final Path root = dir.resolve("root");
        final Path file = Files.createFile(dir.resolve("plain"));
        final Path inner = Files.createDirectory(root.resolve("inner"));
        for (final Path refused : List.of(dir.resolve("none"), file, root, inner, dir)) {
            assertThatThrownBy(() -> ExternalFiles.of(refused, root)).as("%s", refused)
                    .isInstanceOf(CdbException.class).hasMessageContaining("filesDir=" + refused);
        }
    }

    /// An empty or absolute path, one that leaves the folder, one that names a folder or nothing, and a pattern before
    /// the last part are refused.
    @ParameterizedTest
    @ValueSource(strings = {"", "/", "/etc/hosts", "..", "sub/../a", "a\0b", "sub", "none", "none/a", "none/*", "a/*",
            "s*/a", "x*", "out", "out/x", "dangling", "su*"})
    void otherPathsAreRefused(final String path) throws IOException {
        Files.createFile(folder.resolve("a"));
        Files.createFile(Files.createDirectory(folder.resolve("sub")).resolve("b"));
        Files.createSymbolicLink(folder.resolve("out"), dir.resolve("root"));
        Files.createSymbolicLink(folder.resolve("dangling"), folder.resolve("nowhere"));
        assertThatThrownBy(() -> files.find(path, POS)).isInstanceOfSatisfying(CdbException.class,
                e -> assertThat(e.position()).isEqualTo(POS)).hasMessageContaining("path=" + path);
    }

    /// A pattern gives the files it matches in name order, under the folder it names: no folder, and a dot file only
    /// when the pattern starts with a dot. A link inside the folder is followed.
    @Test
    void aPatternMatchesInNameOrder() throws IOException {
        final Path sub = Files.createDirectory(folder.resolve("sub"));
        for (final String name : List.of("ab.csv", "b.csv", "aab.csv", ".ab.csv", "ab.txt")) {
            Files.createFile(sub.resolve(name));
        }
        Files.createDirectory(sub.resolve("dab.csv"));
        Files.createSymbolicLink(folder.resolve("link"), sub);
        assertThat(names("sub/*ab.csv")).containsExactly("sub/aab.csv", "sub/ab.csv");
        assertThat(names("sub/a*b*")).containsExactly("sub/aab.csv", "sub/ab.csv", "sub/ab.txt");
        assertThat(names("sub/.*")).containsExactly("sub/.ab.csv");
        assertThat(names("link/b*.csv**")).containsExactly("link/b.csv");
        assertThat(names("sub/b.csv")).containsExactly("sub/b.csv");
        assertThat(files.find("sub/b.csv", POS).getFirst()).hasToString("sub/b.csv");
    }

    /// A pattern that matches more files than one statement reads is refused, and the error gives the limit; one file
    /// less is read.
    @Test
    void aPatternOfTooManyFilesIsRefused() throws IOException {
        final Path sub = Files.createDirectory(folder.resolve("many"));
        for (int i = 0; i <= 10_000; i++) {
            Files.createFile(sub.resolve("f" + i));
        }
        assertThatThrownBy(() -> files.find("many/f*", POS)).isInstanceOfSatisfying(CdbException.class,
                e -> assertThat(e.position()).isEqualTo(POS)).hasMessageContaining("path=many/f*, limit=10000");
        Files.delete(sub.resolve("f0"));
        assertThat(files.find("many/f*", POS)).hasSize(10_000);
    }

    /// A folder that cannot be listed is an error that says so.
    @Test
    void aFolderThatCannotBeListedIsRefused() throws IOException {
        final Path sub = Files.createDirectory(folder.resolve("sub"));
        final Set<PosixFilePermission> before = Files.getPosixFilePermissions(sub);
        Files.setPosixFilePermissions(sub, Set.of());
        try {
            assertThatThrownBy(() -> files.find("sub/*", POS)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("path=sub/*");
        } finally {
            Files.setPosixFilePermissions(sub, before);
        }
    }

    /// A file written, replaced or deleted after it was found is refused at its open and at a later check; one left
    /// as it was opens, is counted while open, and closes once.
    @Test
    void aFileThatChangedIsRefused() throws IOException {
        final Path path = Files.writeString(folder.resolve("a"), "one");
        final ExternalFile found = files.find("a", POS).getFirst();
        final ExternalFile.Opened opened = found.open();
        try (opened) {
            assertThat(opened.channel().size()).isEqualTo(3L);
            assertThat(files.openFiles()).isOne();
        }
        assertThat(files.openFiles()).isZero();
        opened.close();
        assertThat(files.openFiles()).isZero();
        Files.writeString(path, "longer");
        assertThatThrownBy(found::open).isInstanceOf(CdbException.class).hasMessageContaining("file=a");
        Files.delete(path);
        assertThatThrownBy(found::check).isInstanceOf(CdbException.class).hasMessageContaining("file=a");
        assertThatThrownBy(found::open).isInstanceOf(CdbException.class);
        assertThat(files.openFiles()).isZero();
    }

    /// A file that cannot be read is an error, and so is one whose folder a link replaced: neither stays open.
    @Test
    void aFileThatCannotBeReadOrMovedBehindALinkIsRefused() throws IOException {
        final Path sub = Files.createDirectory(folder.resolve("sub"));
        final Path path = Files.writeString(sub.resolve("a"), "one");
        final ExternalFile found = files.find("sub/a", POS).getFirst();
        final Set<PosixFilePermission> before = Files.getPosixFilePermissions(path);
        Files.setPosixFilePermissions(path, Set.of());
        assertThatThrownBy(found::open).isInstanceOf(CdbException.class).hasMessageContaining("file=sub/a");
        Files.setPosixFilePermissions(path, before);
        found.open().close();
        Files.move(sub, folder.resolve("moved"));
        Files.createSymbolicLink(sub, folder.resolve("moved"));
        assertThatThrownBy(found::open).isInstanceOf(CdbException.class).hasMessageContaining("file=sub/a");
        assertThat(files.openFiles()).isZero();
    }

    private List<String> names(final String pattern) {
        return files.find(pattern, POS).stream().map(ExternalFile::name).toList();
    }
}
