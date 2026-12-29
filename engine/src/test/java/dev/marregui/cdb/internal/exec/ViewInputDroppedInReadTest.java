package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A view and then the table it reads are dropped while a read of the view is under way.
class ViewInputDroppedInReadTest {

    @TempDir
    private Path root;

    /// The read, which has the view's state already, is planned again and refused as one of a view that is gone.
    @Test
    void theReadIsRefused() {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String table : new String[]{"t", "u"}) {
                cdb.run("CREATE TABLE " + table + " (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
                cdb.run("INSERT INTO " + table + " VALUES ('2026-11-10', 1)");
            }
            cdb.run("CREATE MATERIALIZED VIEW r REFRESH ON READ FULL REFRESH PARTITION BY DAY AS SELECT ts, v FROM t");
            // plans r, and has nothing of it stored: the read below has to compute it
            cdb.run("EXPLAIN SELECT * FROM r");
            // planned for the first time by the read below, after that read has the state of r
            cdb.run("CREATE MATERIALIZED VIEW e REFRESH ON READ PARTITION BY DAY AS "
                    + "SELECT ts, sum(v) AS s FROM u SAMPLE BY 1h");
            final AtomicBoolean fired = new AtomicBoolean();
            assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                if (fired.compareAndSet(false, true)) {
                    cdb.run("DROP MATERIALIZED VIEW r");
                    cdb.run("DROP TABLE t");
                }
            }).run(() -> cdb.run("SELECT * FROM r UNION ALL SELECT * FROM e UNION ALL SELECT * FROM r")))
                    .isInstanceOf(CdbException.class);
            assertThat(fired).isTrue();
        }
    }
}
