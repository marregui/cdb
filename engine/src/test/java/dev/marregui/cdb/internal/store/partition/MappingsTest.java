package dev.marregui.cdb.internal.store.partition;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.ResourceBundle;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The bound on a store's mappings.
///
/// - half the system's limit; a fixed one when the system's cannot be read
/// - at the limit, versions no read is using are released and every value read stays the same
/// - a pass frees a quarter of the limit and no more
/// - a reader making room can release the version it is reading
/// - with nothing to release a read passes the limit by its own files, and nothing stays counted
/// - racing readers pass the limit by no more than the versions they are reading
class MappingsTest {

    private static final String STORE = "/data/cdb";
    private static final int ROWS = 40;
    // the mappings of one version with every column read
    private static final int WHOLE = 12;

    @TempDir
    Path dir;

    private final Captured log = new Captured();
    private Random random;

    /// The seed is printed and read back from `cdb.store.seed`.
    @BeforeEach
    void seed(final TestInfo test) {
        final long seed = Long.getLong("cdb.store.seed", System.nanoTime());
        System.out.println(test.getDisplayName() + " seed=" + seed);
        random = new Random(seed);
    }

    /// An absent file, one that holds no number and one that holds 0 give the fixed limit; a number gives its half.
    @Test
    void theLimitIsHalfTheSystemsOrAFixedOne() throws Exception {
        final Path file = dir.resolve("max_map_count");
        assertThat(new Mappings(file, STORE).limit()).isEqualTo(Mappings.LIMIT_UNREAD);
        for (final String unread : List.of("unlimited\n", "0\n", "")) {
            Files.writeString(file, unread);
            assertThat(new Mappings(file, STORE).limit()).as(unread).isEqualTo(Mappings.LIMIT_UNREAD);
        }
        Files.writeString(file, "65530\n");
        assertThat(new Mappings(file, STORE).limit()).isEqualTo(32_765L);
    }

    /// A reader interrupted as it makes room counts its mappings past the limit, releases nothing, and keeps the
    /// interrupt.
    @Test
    void anInterruptedReaderPassesTheLimit() {
        final Mappings mappings = new Mappings(1L, STORE, log);
        final boolean kept;
        Thread.currentThread().interrupt();
        try {
            mappings.reserve(2);
        } finally {
            kept = Thread.interrupted();
        }
        assertThat(kept).isTrue();
        assertThat(mappings.count()).isEqualTo(2L);
        assertThat(log.warnings).isEmpty();
        mappings.unmapped(2);
        assertThat(mappings.count()).isZero();
    }

    /// Six versions of seven mappings or more under a limit of ten, read whole twice: the count never passes ten, each
    /// version reads the same both times, and the many releases log one warning.
    @Test
    void readsPastTheLimitReleaseUnusedVersions() throws Exception {
        final Mappings mappings = new Mappings(10L, STORE, log);
        final List<Version> versions = open(6, mappings);
        try {
            final List<List<Vector>> first = new ArrayList<>();
            for (final Version version : versions) {
                first.add(VersionLazyMapTest.readAll(version, ROWS));
                assertThat(mappings.count()).isBetween(1L, 10L);
            }
            for (int v = 0; v < versions.size(); v++) {
                final List<Vector> again = VersionLazyMapTest.readAll(versions.get(v), ROWS);
                assertThat(mappings.count()).isBetween(1L, 10L);
                assertSame(first.get(v), again);
            }
        } finally {
            versions.forEach(Version::unmap);
        }
        assertThat(mappings.count()).isZero();
        assertThat(log.warnings).hasSize(1);
        assertThat(log.warnings.getFirst()).contains("limit=10", "store=" + STORE);
    }

    /// As many versions as fit are read whole under a limit of 100. The next version's read passes it: the pass
    /// brings the count to 75 or a little less, and leaves the other versions mapped.
    @Test
    void aPassFreesAQuarterOfTheLimit() throws Exception {
        final Mappings mappings = new Mappings(100L, STORE, log);
        final int fitting = 100 / WHOLE;
        final List<Version> versions = open(fitting + 1, mappings);
        try {
            for (int v = 0; v < fitting; v++) {
                VersionLazyMapTest.readAll(versions.get(v), ROWS);
            }
            assertThat(mappings.count()).isEqualTo((long) fitting * WHOLE);
            assertThat(log.warnings).isEmpty();
            VersionLazyMapTest.readAll(versions.get(fitting), ROWS);
            assertThat(mappings.count()).isBetween(75L - WHOLE, 75L + WHOLE);
            assertThat(log.warnings).hasSize(1);
            // a pass that follows within minutes frees as much and warns no second time
            for (final Version version : versions) {
                VersionLazyMapTest.readAll(version, ROWS);
            }
            assertThat(mappings.count()).isLessThanOrEqualTo(100L);
            assertThat(log.warnings).hasSize(1);
        } finally {
            versions.forEach(Version::unmap);
        }
        assertThat(mappings.count()).isZero();
    }

    /// One version with more files than the limit is read whole: it is released between its columns, so the count
    /// stays within the limit.
    @Test
    void aReaderReleasesItsOwnVersion() throws Exception {
        final Mappings mappings = new Mappings(4L, STORE, log);
        final Version version = open(1, mappings).getFirst();
        try {
            final List<Vector> first = VersionLazyMapTest.readAll(version, ROWS);
            assertThat(mappings.count()).isBetween(1L, 4L);
            assertSame(first, VersionLazyMapTest.readAll(version, ROWS));
            assertThat(mappings.count()).isBetween(1L, 4L);
        } finally {
            version.unmap();
        }
        assertThat(mappings.count()).isZero();
    }

    /// Every mapping is in use by others: a read still answers, past the limit by its own files, and gives them back.
    @Test
    void aReadWithNothingToReleasePassesTheLimit() throws Exception {
        final Mappings mappings = new Mappings(10L, STORE, log);
        final Version version = open(1, mappings).getFirst();
        try {
            mappings.reserve(10);
            VersionLazyMapTest.readAll(version, ROWS);
            assertThat(mappings.count()).isBetween(11L, 10L + WHOLE);
            mappings.unmapped(10);
        } finally {
            version.unmap();
        }
        assertThat(mappings.count()).isZero();
    }

    /// A file missing at its first read fails that read and gives its reservation back.
    @Test
    void aFailedMapGivesItsReservationBack() throws Exception {
        final Mappings mappings = new Mappings(10L, STORE, log);
        final Version version = open(1, mappings).getFirst();
        try (final Stream<Path> files = Files.list(version.dir)) {
            for (final Path file : files.toList()) {
                Files.delete(file);
            }
        }
        try {
            assertThatThrownBy(() -> VersionLazyMapTest.readAll(version, ROWS)).isInstanceOf(CdbException.class);
            assertThat(mappings.count()).isZero();
        } finally {
            version.unmap();
        }
    }

    /// Eight readers read forty versions in random order under a limit of sixteen, less than they use together: no read
    /// fails, no value differs, and the count passes the limit by at most the versions being read.
    @Test
    void racingReadersStayWithinTheLimit() throws Exception {
        final int readers = 8;
        final Mappings mappings = new Mappings(16L, STORE, log);
        final List<Version> versions = open(40, mappings);
        final CyclicBarrier start = new CyclicBarrier(readers);
        final CountDownLatch done = new CountDownLatch(readers);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicLong most = new AtomicLong();
        try {
            final List<List<Vector>> expected = new ArrayList<>();
            for (final Version version : versions) {
                expected.add(VersionLazyMapTest.readAll(version, ROWS));
            }
            for (int t = 0; t < readers; t++) {
                final Random local = new Random(random.nextLong());
                Thread.ofPlatform().name("mappings-test-" + t).start(() -> {
                    try {
                        start.await(10L, TimeUnit.SECONDS);
                        for (int i = 0; i < 2_000; i++) {
                            final int v = local.nextInt(versions.size());
                            assertSame(expected.get(v), VersionLazyMapTest.readAll(versions.get(v), ROWS));
                            most.accumulateAndGet(mappings.count(), Math::max);
                        }
                    } catch (final Throwable e) {
                        failure.compareAndSet(null, e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertThat(done.await(60L, TimeUnit.SECONDS)).isTrue();
        } finally {
            versions.forEach(Version::unmap);
        }
        assertThat(failure.get()).isNull();
        assertThat(most.get()).isBetween(1L, 16L + (long) readers * WHOLE);
        assertThat(mappings.count()).isZero();
    }

    private List<Version> open(final int count, final Mappings mappings) throws Exception {
        final List<Version> versions = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final List<SymbolTable> symbols = new ArrayList<>();
            final Path at = dir.resolve("p" + i);
            VersionReadTest.writeVersion(at, ROWS, random, symbols);
            versions.add(Version.open(at, VersionReadTest.DEF, ROWS, symbols, mappings));
        }
        return versions;
    }

    private static void assertSame(final List<Vector> expected, final List<Vector> actual) {
        for (int c = 0; c < expected.size(); c++) {
            for (int i = 0; i < ROWS; i++) {
                if (!VersionLazyMapTest.equal(expected.get(c), actual.get(c), i)) {
                    throw new AssertionError("a value differs [column=" + c + ", row=" + i + ']');
                }
            }
        }
    }

    /// A logger keeping the messages logged at WARNING, so the test reads them without a `LoggerFinder`.
    private static final class Captured implements System.Logger {

        final List<String> warnings = new CopyOnWriteArrayList<>();

        @Override
        public String getName() {
            return "captured";
        }

        @Override
        public boolean isLoggable(final Level level) {
            return true;
        }

        @Override
        public void log(final Level level, final ResourceBundle bundle, final String msg, final Throwable thrown) {
            if (level == Level.WARNING) {
                warnings.add(msg);
            }
        }

        @Override
        public void log(final Level level, final ResourceBundle bundle, final String format, final Object... params) {
            if (level == Level.WARNING) {
                warnings.add(format);
            }
        }
    }
}
