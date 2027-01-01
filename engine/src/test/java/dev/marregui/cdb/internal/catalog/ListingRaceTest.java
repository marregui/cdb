package dev.marregui.cdb.internal.catalog;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;

import static org.assertj.core.api.Assertions.assertThat;

/// The listings beside statements that make and drop what they list: as QuestDB's `tables()`, they never fail on a
/// table that comes or goes.
class ListingRaceTest {

    private static final int LISTERS = 4;
    private static final int ROUNDS = 400;
    private static final long WAIT_MILLIS = TimeUnit.SECONDS.toMillis(60L);

    /// A view is made and dropped over and over, and every listing meanwhile answers, also one that falls between the
    /// steps that make the view.
    @Test
    void aListingOutlivesTheViewsThatComeAndGo(@TempDir final Path root) throws InterruptedException {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicBoolean done = new AtomicBoolean();
        final LongAdder listed = new LongAdder();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            final List<Thread> listers = new ArrayList<>();
            for (int i = 0; i < LISTERS; i++) {
                listers.add(Thread.ofPlatform().name("test-lister-" + i)
                        .uncaughtExceptionHandler((_, e) -> failure.compareAndSet(null, e)).start(() -> {
                            while (!done.get() && failure.get() == null) {
                                listed.add(cdb.run("SELECT stored_rows FROM materialized_views()").rowCount());
                                cdb.run("SHOW TABLES");
                                cdb.run("SELECT * FROM tables()");
                            }
                        }));
            }
            try {
                for (int i = 0; i < ROUNDS && failure.get() == null; i++) {
                    cdb.run("CREATE MATERIALIZED VIEW v REFRESH ON READ AS SELECT ts, sum(x) AS s FROM t SAMPLE BY 1h");
                    cdb.run("DROP MATERIALIZED VIEW v");
                }
            } finally {
                done.set(true);
                for (final Thread lister : listers) {
                    lister.join(WAIT_MILLIS);
                }
            }
            assertThat(listers).noneMatch(Thread::isAlive);
        }
        assertThat(failure.get()).isNull();
        assertThat(listed.sum()).as("views listed").isPositive();
    }
}
