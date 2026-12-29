package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.JOINED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.SPARES;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.micros;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewThroughCdbTest.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// Columns come and go under views that a client reads and lists without a pause, the refresher at work: a view that
/// does not say it is invalid answers the rows of its query.
class ViewColumnReadersTest {

    // of every case, for a longer run: a change under 100 views forces the state of each to the disk twice
    private static final Integer CHANGES_OR_NULL = Integer.getInteger("cdb.viewcolumns.changes");
    private static final String FAILS = "fails";
    // every change takes milliseconds; this only bounds one that hangs
    private static final long STOP_SECONDS = 60L;

    @TempDir
    private Path root;

    /// The reader never waits for the writer. A sample counts when no other change began in it and the query answered
    /// the same at both its ends: one change commits once, so the columns were the same all through the sample.
    @ParameterizedTest
    @CsvSource({"alter,100,5", "append,2,200"})
    void aViewReadsAsItsQueryOrSaysItIsInvalid(final String change, final int views, final int few)
            throws Exception {
        final int changes = CHANGES_OR_NULL == null ? few : CHANGES_OR_NULL;
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.viewcolumns", "ViewColumnReadersTest");
        // written by this thread before each change, read by the reader
        final AtomicInteger started = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb, views);
            final Reader reader = new Reader(cdb, views, started);
            final Thread thread = Thread.ofPlatform().name("ViewColumnReadersTest-reader").start(() -> {
                try {
                    reader.run();
                } catch (final Throwable e) {
                    failure.set(e);
                }
            });
            try {
                boolean w = false;
                boolean spare = true;
                for (int i = 1; i <= changes; i++) {
                    if (random.nextInt(4) == 0) {
                        refresh(cdb, random.nextInt(views));
                    }
                    started.incrementAndGet();
                    if (random.nextBoolean()) {
                        w = !w;
                        change(cdb, change, "w", w, i);
                    } else {
                        spare = !spare;
                        change(cdb, change, "spare", spare, i);
                    }
                    final int samples = reader.samples.get();
                    // the one under way, and one that is all in this change
                    awaitTrue(() -> reader.samples.get() > samples + 1 || failure.get() != null);
                }
            } finally {
                started.set(Reader.STOP);
                thread.join(TimeUnit.SECONDS.toMillis(STOP_SECONDS));
            }
            assertThat(thread.isAlive()).isFalse();
            System.out.println("ViewColumnReadersTest " + change + " views=" + views + " changes=" + changes
                    + " samples=" + reader.samples + " valid=" + reader.valid + " invalid=" + reader.invalid);
            assertThat(failure).hasNullValue();
            assertThat(reader.valid).hasPositiveValue();
            assertThat(reader.invalid).hasPositiveValue();
        }
    }

    // one commit: a column that comes with a row of the appender or by a statement, or one that goes
    private static void change(
            final Cdb cdb,
            final String how,
            final String column,
            final boolean comes,
            final int number
    ) {
        if (!comes) {
            cdb.run("ALTER TABLE t DROP COLUMN " + column);
        } else if (how.equals("alter")) {
            cdb.run("ALTER TABLE t ADD COLUMN " + column + " LONG");
        } else {
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("t").longColumn("v", number).longColumn(column, number)
                        .at(micros("2026-11-10T05:00:00Z") + number);
                appender.flush();
            }
        }
    }

    // the even views read w of c, which one of t makes ambiguous, and the odd ones read spare of t
    private static void create(final Cdb cdb, final int views) {
        cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG, spare LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 1, 10), ('2026-11-10T02:00:00Z', 2, 20)");
        cdb.run("CREATE TABLE c (ts TIMESTAMP, w LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO c VALUES ('2026-11-10', 7)");
        for (int view = 0; view < views; view++) {
            cdb.run("CREATE MATERIALIZED VIEW w" + view + " REFRESH ON READ"
                    + (view % 2 == 0 ? " FULL REFRESH" : "") + " PARTITION BY DAY AS " + query(view));
            cdb.run("REFRESH MATERIALIZED VIEW w" + view);
        }
    }

    private static String query(final int view) {
        return view % 2 == 0 ? JOINED : SPARES;
    }

    private static void refresh(final Cdb cdb, final int view) {
        try {
            cdb.run("REFRESH MATERIALIZED VIEW w" + view);
        } catch (final CdbException _) {
            // the view is invalid now
        }
    }

    /// Reads one view after another; its counts are read by the writer.
    private static final class Reader {

        private static final int STOP = Integer.MAX_VALUE;

        private final Cdb cdb;
        private final AtomicInteger invalid = new AtomicInteger();
        private final TwoSeedRandom random =
                TwoSeedRandom.of("cdb.viewcolumns.reader", "ViewColumnReadersTest reader");
        private final AtomicInteger samples = new AtomicInteger();
        private final AtomicInteger started;
        private final AtomicInteger valid = new AtomicInteger();
        private final int views;

        private Reader(final Cdb cdb, final int views, final AtomicInteger started) {
            this.cdb = cdb;
            this.views = views;
            this.started = started;
        }

        private String answer(final int view) {
            try {
                return rows(cdb, query(view)).toString();
            } catch (final CdbException _) {
                return FAILS;
            }
        }

        private void run() {
            int change = started.get();
            while (change != STOP) {
                final int view = random.nextInt(views);
                final String before = answer(view);
                final List<String> listed = rows(cdb, "SELECT state FROM materialized_views() WHERE view_name = 'w"
                        + view + '\'');
                final String read = rows(cdb, "SELECT * FROM w" + view).toString();
                final String after = answer(view);
                final int next = started.get();
                if (next == change && before.equals(after)) {
                    if (listed.equals(List.of("[invalid]"))) {
                        invalid.incrementAndGet();
                    } else {
                        assertThat(read).as("w" + view + ' ' + listed + " in change " + change).isEqualTo(before);
                        valid.incrementAndGet();
                    }
                }
                samples.incrementAndGet();
                change = next;
            }
        }
    }
}
