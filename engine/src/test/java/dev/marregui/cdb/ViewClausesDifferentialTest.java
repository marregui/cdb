package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// [ViewSequences] that change the refresh clause of the view too.
class ViewClausesDifferentialTest {

    @TempDir
    private Path root;

    /// The changes of [ViewChangesDifferentialTest], with the refresh clause changed on the way.
    @Test
    void randomChangesUnderAChangingRefreshClauseAnswerAsTheQuery() {
        ViewSequences.assertSequences(root, ViewSequences.Steps.CLAUSES,
                Long.getLong("cdb.view.seed", System.nanoTime()));
    }
}
