package dev.marregui.cdb.internal.store.files;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.store.FailingForces;
import dev.marregui.cdb.internal.store.SilentRecorder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a replaced file answers on each side of its move: an exception before it, a result after it.
class PublishedTest {

    /// The recorder a test installs is gone before the next.
    @AfterEach
    void removeRecorder() {
        StoreFiles.recorder = null;
    }

    /// The folder's force fails after the move: the new text is in place, and the result carries the failure, which
    /// `orThrow` throws as it is.
    @Test
    void aFailedFolderForceIsAResult(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("_txn");
        Files.writeString(file, "old");
        final IOException failure = new IOException("no force");
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void folderForcing(final Path folder) throws IOException {
                throw failure;
            }
        };
        final Published published = StoreFiles.replaceText(file, "new");
        assertThat(published).isEqualTo(new Published.NotForced(failure));
        assertThatThrownBy(published::orThrow).isSameAs(failure);
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo("new");
    }

    /// The force of the new text fails before the move: an exception, and the old text stays.
    @Test
    void aFailedWriteThrowsAndKeepsTheOldText(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("_txn");
        Files.writeString(file, "old");
        final IOException failure = new IOException("no force");
        StoreFiles.recorder = new FailingForces(failure);
        assertThatThrownBy(() -> StoreFiles.replaceText(file, "new")).isSameAs(failure);
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo("old");
    }

    /// A durable result has nothing to throw.
    @Test
    void aDurableResultThrowsNothing() {
        assertThatCode(Published.DURABLE::orThrow).doesNotThrowAnyException();
    }
}
