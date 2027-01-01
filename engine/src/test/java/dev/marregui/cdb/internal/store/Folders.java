package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/// What a test sees of a store's folders from outside.
final class Folders {

    private Folders() {
    }

    /// Copies the files of a store as they are now, as a killed process leaves them.
    static void copyTree(final Path from, final Path to) throws IOException {
        try (final Stream<Path> paths = Files.walk(from)) {
            for (final Path path : paths.filter(p -> !p.endsWith("_lock")).toList()) {
                Files.copy(path, to.resolve(from.relativize(path)));
            }
        }
    }

    /// The names of the folders in `dir`, sorted.
    static List<String> in(final Path dir) throws IOException {
        try (final Stream<Path> entries = Files.list(dir)) {
            return entries.filter(Files::isDirectory).map(path -> path.getFileName().toString()).sorted().toList();
        }
    }
}
