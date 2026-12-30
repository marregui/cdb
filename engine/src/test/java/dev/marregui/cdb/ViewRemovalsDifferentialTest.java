package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/// [ViewSequences] of partitions that leave the tables and the view.
class ViewRemovalsDifferentialTest {

    @TempDir
    private Path root;

    /// Partitions that leave the tables, by a drop, a detach or a TTL of theirs, and partitions a TTL of the view takes
    /// of what it kept of them, in one sequence.
    @ParameterizedTest
    @ValueSource(longs = {1L, 2L, 3L})
    void removalsOfTheTablesAndOfTheViewsTtlAnswerAsTheQuery(final long seed) {
        ViewSequences.assertSequences(root, ViewSequences.Steps.REMOVALS, seed);
    }
}
