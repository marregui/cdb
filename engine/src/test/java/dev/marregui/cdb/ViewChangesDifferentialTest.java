package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// [ViewSequences] of every change of the rows and of the partitions of the tables and the view.
class ViewChangesDifferentialTest {

    @TempDir
    private Path root;

    /// Random views over random tables, each through a random sequence of changes, refreshes, removals and reopenings.
    @Test
    void randomChangesAnswerAsTheQuery() {
        ViewSequences.assertSequences(root, ViewSequences.Steps.CHANGES,
                Long.getLong("cdb.view.seed", System.nanoTime()));
    }
}
