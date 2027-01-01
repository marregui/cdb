package dev.marregui.cdb.internal.store.files;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.store.FailingForces;
import dev.marregui.cdb.internal.store.SilentRecorder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the store's file operations do with what a disk, or a person, can leave there: a link to nothing, a file that
/// ends early, a file system without hard links, a write that fails half way.
///
/// The tests set [StoreFiles#recorder], a static: safe because cdb's tests run no two classes at once in one JVM.
class StoreFilesTest {

    @AfterEach
    void removeRecorder() {
        StoreFiles.recorder = null;
    }

    /// An absent file reads as absent; a link whose target is gone is a file that cannot be read, never an absent one,
    /// which an open could take for a table never checkpointed.
    @Test
    void aDanglingLinkIsNotAnAbsentFile(@TempDir final Path dir) throws IOException {
        final Path absent = dir.resolve("absent");
        final Path link = Files.createSymbolicLink(dir.resolve("link"), dir.resolve("gone"));
        assertThat(StoreFiles.readTextIfPresent(absent)).isNull();
        assertThat(StoreFiles.attributesIfPresent(absent)).isNull();
        assertThat(StoreFiles.sizeIfPresent(absent)).isEqualTo(-1L);
        assertThatThrownBy(() -> StoreFiles.readTextIfPresent(link)).isInstanceOf(NoSuchFileException.class);
        assertThatThrownBy(() -> StoreFiles.attributesIfPresent(link)).isInstanceOf(NoSuchFileException.class);
    }

    /// A file that ends inside the eight bytes asked for is refused, naming the file and the position.
    @Test
    void aLongPastTheEndIsRefused(@TempDir final Path dir) throws IOException {
        final Path file = Files.write(dir.resolve("f"), new byte[] {1, 0, 0, 0, 0, 0, 0, 0, 2});
        assertThat(StoreFiles.readLong(file, 0L)).isEqualTo(1L);
        assertThatThrownBy(() -> StoreFiles.readLong(file, 8L)).isInstanceOf(IOException.class)
                .hasMessageContaining("position=8");
    }

    /// A range replaces the target with its bytes alone, one that passes the source's end with those there are; a copy
    /// that fails leaves the target as it was and no part of itself.
    @Test
    void aRangeIsCopiedWholeOrNotAtAll(@TempDir final Path dir) throws IOException {
        final Path source = Files.writeString(dir.resolve("s"), "0123456789");
        final Path target = Files.writeString(dir.resolve("t"), "old");
        StoreFiles.copyRange(source, 2L, 5L, target);
        assertThat(target).hasContent("234");
        StoreFiles.copyRange(source, 8L, 50L, target);
        assertThat(target).hasContent("89");
        final Path tmp = dir.resolve("t.tmp");
        final IOException failure = new IOException("no force");
        StoreFiles.recorder = new FailingForces(failure);
        assertThatThrownBy(() -> StoreFiles.copyRange(source, 0L, 4L, target)).isSameAs(failure);
        assertThat(target).hasContent("89");
        assertThat(tmp).doesNotExist();
    }

    /// A copy that fails and whose part cannot be deleted either tells both, the copy's failure first.
    @Test
    void aCopysCleanupFailureIsToldWithIt(@TempDir final Path dir) throws IOException {
        final Path source = Files.writeString(dir.resolve("s"), "0123456789");
        final IOException failure = new IOException("no force");
        StoreFiles.recorder = new SilentRecorder() {

            private boolean failed;

            @Override
            public void deleting(final Path path) {
                if (failed) {
                    throw new IllegalStateException("injected delete failure [path=" + path + ']');
                }
            }

            @Override
            public void forcing(final Path file) throws IOException {
                failed = true;
                throw failure;
            }
        };
        assertThatThrownBy(() -> StoreFiles.copyRange(source, 0L, 4L, dir.resolve("t"))).isSameAs(failure)
                .satisfies(e -> assertThat(e.getSuppressed()).singleElement()
                        .isInstanceOf(IllegalStateException.class));
    }

    /// A file system without hard links gets a copy, and a name that is taken or a source that is gone is refused
    /// rather than copied over.
    @Test
    void aLinkIsACopyWhereThereAreNoLinks(@TempDir final Path dir) throws IOException {
        try (final FileSystem zip = FileSystems.newFileSystem(dir.resolve("z.zip"), Map.of("create", "true"))) {
            final Path source = Files.writeString(zip.getPath("/s"), "rows");
            StoreFiles.link(source, zip.getPath("/t"));
            assertThat(Files.readString(zip.getPath("/t"))).isEqualTo("rows");
        }
        final Path source = Files.writeString(dir.resolve("s"), "rows");
        final Path taken = Files.writeString(dir.resolve("taken"), "other");
        assertThatThrownBy(() -> StoreFiles.link(source, taken)).isInstanceOf(FileAlreadyExistsException.class);
        assertThat(taken).hasContent("other");
        assertThatThrownBy(() -> StoreFiles.link(dir.resolve("gone"), dir.resolve("t")))
                .isInstanceOf(NoSuchFileException.class);
        assertThat(dir.resolve("t")).doesNotExist();
    }

    /// A force channel whose owner cannot take it is closed.
    @Test
    void aForceChannelNobodyTakesIsClosed(@TempDir final Path dir) throws IOException {
        final Path file = Files.createFile(dir.resolve("f"));
        final AtomicReference<FileChannel> opened = new AtomicReference<>();
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void openedForForce(final Path path, final FileChannel channel) {
                opened.set(channel);
                throw new IllegalStateException("injected owner failure [path=" + path + ']');
            }
        };
        assertThatThrownBy(() -> StoreFiles.openForForce(file)).isInstanceOf(IllegalStateException.class);
        assertThat(opened.get().isOpen()).isFalse();
    }

    /// A partition folder that is a link goes without what it points to; a file of that name, and a table folder that
    /// is none, stay.
    @Test
    void aDeleteFollowsNoLink(@TempDir final Path dir) throws IOException {
        final Path outside = Files.createDirectory(dir.resolve("outside"));
        Files.writeString(outside.resolve("kept"), "rows");
        final Path link = Files.createSymbolicLink(dir.resolve("link"), outside);
        StoreFiles.deleteFolder(link);
        assertThat(Files.isSymbolicLink(link)).isFalse();
        assertThat(outside.resolve("kept")).hasContent("rows");
        final Path file = Files.writeString(dir.resolve("file"), "x");
        StoreFiles.deleteFolder(file);
        StoreFiles.deleteTable(file, "_dropped");
        assertThat(file).hasContent("x");
    }

    /// A trim interrupted after its marker was written is ended by the next: the file forced, the marker gone.
    @Test
    void aTrimLeftHalfDoneIsEnded(@TempDir final Path dir) throws IOException {
        final Path file = Files.writeString(dir.resolve("c.d"), "0123456789");
        final IOException failure = new IOException("no force");
        StoreFiles.recorder = new FailingForces(failure);
        assertThatThrownBy(() -> StoreFiles.trimTail(file, 10L, 4L)).isSameAs(failure);
        assertThat(file).hasContent("0123");
        assertThat(dir.toFile().list()).as("the marker left").hasSize(2);
        final AtomicReference<Path> forced = new AtomicReference<>();
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void forcing(final Path path) {
                forced.set(path);
            }
        };
        StoreFiles.trimTail(file, 4L, 4L);
        assertThat(forced.get()).isEqualTo(file);
        assertThat(dir.toFile().list()).containsExactly("c.d");
    }

    /// A file a library wrote is told to the recorder whole, as if written here; without one it is not read.
    @Test
    void anAdoptedFileIsToldWhole(@TempDir final Path dir) throws IOException {
        StoreFiles.adopt(dir.resolve("missing"));
        final Path file = Files.writeString(dir.resolve("f"), "rows");
        final AtomicReference<String> told = new AtomicReference<>();
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void wrote(final Path path, final long position, final ByteBuffer bytes) {
                told.set(position + StandardCharsets.UTF_8.decode(bytes).toString());
            }
        };
        StoreFiles.adopt(file);
        assertThat(told.get()).isEqualTo("0rows");
    }
}
