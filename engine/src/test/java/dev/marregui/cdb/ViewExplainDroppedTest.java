package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.Collections;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static dev.marregui.cdb.ViewDroppedInReadTest.assertAnsweredOrRefused;

/// [Cdb#explain] of a read of a materialised view that another thread drops and makes again.
class ViewExplainDroppedTest {

    private static final int EXPLAINERS = 6;

    @TempDir
    private Path root;

    /// Each one answers a plan or is refused with a [CdbException], whichever step of it the drop falls in. A machine
    /// too busy for all the drops makes fewer.
    @Test
    void anExplainOfADroppedViewIsAnsweredOrRefused() throws Exception {
        assertAnsweredOrRefused(root, "ViewExplainDroppedTest", "explainer",
                Collections.nCopies(EXPLAINERS, cdb -> cdb.explain("SELECT * FROM d")));
    }
}
