package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// What a dictionary's file holds after its last whole entry is cut when it opens.
class SymbolTailTest {

    /// An entry that gives itself a length below zero ends the file, as a torn one does: the keys before it stay, and
    /// the next one is appended where it began.
    @Test
    void anEntryOfNegativeLengthIsCut(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("s.sym");
        try (final SymbolTable symbols = SymbolTable.open(file)) {
            symbols.intern("a");
            symbols.sync();
        }
        final long synced = Files.size(file);
        Files.write(file, new byte[] {-1, -1, -1, -1, 'x', 'y'}, StandardOpenOption.APPEND);
        try (final SymbolTable reopened = SymbolTable.open(file)) {
            assertThat(reopened.size()).isOne();
            assertThat(Files.size(file)).isEqualTo(synced);
            assertThat(reopened.intern("b")).isOne();
            reopened.sync();
        }
        try (final SymbolTable last = SymbolTable.open(file)) {
            assertThat(last.valueOf(0)).isEqualTo("a");
            assertThat(last.valueOf(1)).isEqualTo("b");
        }
    }
}
