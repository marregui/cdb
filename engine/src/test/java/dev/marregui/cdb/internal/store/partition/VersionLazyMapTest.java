package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A [Version] maps a column's files on its first read and counts them in its [Mappings]; [Version#releaseIfIdle]
/// unmaps an idle version, the next read maps again with the same answers, and a release racing readers neither fails
/// a read nor changes a value. Seed in the output; replay with `-Dcdb.store.seed=<seed>`.
class VersionLazyMapTest {

    private static final int ROWS = 5_000;
    private static final int READERS = 4;

    @TempDir
    private Path dir;
    private Random random;
    private long seed;

    /// A fresh generator per test, from the replay seed or a new one, printed.
    @BeforeEach
    void seed(final TestInfo test) {
        seed = Long.getLong("cdb.store.seed", System.nanoTime());
        System.out.println(test.getDisplayName() + " seed=" + seed);
        random = new Random(seed);
    }

    /// Opening maps nothing; a column's first read maps its files (one for a fixed-width column, two for a VARCHAR),
    /// a second read of it maps nothing more, and a column with no file maps nothing.
    @Test
    void mapsAColumnOnItsFirstRead() throws IOException {
        final Mappings mappings = new Mappings();
        final Version version = open(mappings);
        try {
            assertThat(mappings.count()).isZero();
            final Vector longs = Vector.of(CdbType.LONG, 10);
            version.read(VersionReadTest.L, 0L, 10, longs, 0);
            assertThat(mappings.count()).isEqualTo(1L);
            version.read(VersionReadTest.L, 10L, 10, longs, 0);
            assertThat(mappings.count()).isEqualTo(1L);
            version.read(VersionReadTest.V, 0L, 10, Vector.of(CdbType.VARCHAR, 10), 0);
            assertThat(mappings.count()).isEqualTo(3L);
            version.read(VersionReadTest.LATE, 0L, 10, longs, 0);
            assertThat(mappings.count()).isEqualTo(3L);
            assertThat(longs.isNull(0)).isTrue();
        } finally {
            version.unmap();
        }
        assertThat(mappings.count()).isZero();
    }

    /// `releaseIfIdle` keeps a version used within the idle time, unmaps one idle past it, and a later read maps again
    /// and reads what it read before; with nothing mapped it has nothing to release.
    @Test
    void releaseIfIdleUnmapsAndAReadMapsAgain() throws IOException {
        final Mappings mappings = new Mappings();
        final Version version = open(mappings);
        try {
            final List<Vector> before = readAll(version, ROWS);
            final long mapped = mappings.count();
            assertThat(mapped).isEqualTo(12L);
            assertThat(version.releaseIfIdle(System.nanoTime(), TimeUnit.HOURS.toNanos(1))).isFalse();
            assertThat(mappings.count()).isEqualTo(mapped);
            assertThat(version.releaseIfIdle(System.nanoTime(), 0L)).isTrue();
            assertThat(mappings.count()).isZero();
            assertThat(version.releaseIfIdle(System.nanoTime(), 0L)).isFalse();
            final List<Vector> after = readAll(version, ROWS);
            assertThat(mappings.count()).isEqualTo(mapped);
            for (int c = 0; c < before.size(); c++) {
                for (int i = 0; i < ROWS; i++) {
                    assertThat(equal(before.get(c), after.get(c), i)).as("column %d row %d", c, i).isTrue();
                }
            }
        } finally {
            version.unmap();
        }
        assertThat(mappings.count()).isZero();
    }

    /// After `unmap` the version is dropped: a read is refused rather than mapping again.
    @Test
    void aReadAfterUnmapIsRefused() throws IOException {
        final Mappings mappings = new Mappings();
        final Version version = open(mappings);
        version.read(VersionReadTest.L, 0L, 10, Vector.of(CdbType.LONG, 10), 0);
        version.unmap();
        assertThat(mappings.count()).isZero();
        assertThatThrownBy(() -> version.read(VersionReadTest.L, 0L, 10, Vector.of(CdbType.LONG, 10), 0))
                .isInstanceOf(IllegalStateException.class);
        assertThat(mappings.count()).isZero();
    }

    /// Four reader threads read random windows of random columns and compare each with the answer read before the
    /// race, while the main thread calls `releaseIfIdle` with no idle time in a loop: no read fails, no value differs,
    /// and the mapping count ends where the mapped columns put it. Halfway, the readers stop together and the version
    /// is released while they wait, so at least one release lands between reads whatever the scheduler does (a
    /// 3-core CI runner let the readers finish before the loop ever found the version idle); whether a release
    /// overlaps a read in flight stays up to the scheduler.
    @Test
    void releaseRacingReadersChangesNoValue() throws Exception {
        final Mappings mappings = new Mappings();
        final Version version = open(mappings);
        try {
            final List<Vector> expected = readAll(version, ROWS);
            final long mapped = mappings.count();
            final CyclicBarrier start = new CyclicBarrier(READERS + 1);
            final CyclicBarrier halfway = new CyclicBarrier(READERS + 1);
            final CyclicBarrier resume = new CyclicBarrier(READERS + 1);
            final CountDownLatch done = new CountDownLatch(READERS);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicInteger wrong = new AtomicInteger();
            final AtomicInteger reads = new AtomicInteger();
            final List<Thread> readers = new ArrayList<>(READERS);
            for (int t = 0; t < READERS; t++) {
                final Random local = new Random(seed + t);
                // platform threads: the readers spin, and as virtual threads they can hold every carrier of a small
                // CI runner while the others wait
                readers.add(Thread.ofPlatform().name("version-lazy-map-test-reader-" + t).start(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        for (int round = 0; round < 3_000; round++) {
                            if (round == 1_500) {
                                halfway.await(10, TimeUnit.SECONDS);
                                resume.await(10, TimeUnit.SECONDS);
                            }
                            final int c = local.nextInt(VersionReadTest.TYPES.length);
                            final int n = 1 + local.nextInt(256);
                            final long from = local.nextInt(ROWS - n + 1);
                            final Vector dst = Vector.of(VersionReadTest.TYPES[c], n);
                            if (local.nextBoolean()) {
                                version.read(c, from, n, dst, 0);
                            } else {
                                final long[] rows = new long[n];
                                for (int k = 0; k < n; k++) {
                                    rows[k] = from + k;
                                }
                                version.fetch(c, rows, 0, n, dst, 0);
                            }
                            for (int i = 0; i < n; i++) {
                                if (!equal(expected.get(c), (int) from + i, dst, i)) {
                                    wrong.incrementAndGet();
                                }
                            }
                            reads.incrementAndGet();
                        }
                    } catch (final Throwable e) {
                        failure.compareAndSet(null, e);
                    } finally {
                        done.countDown();
                    }
                }));
            }
            start.await(10, TimeUnit.SECONDS);
            int releases = 0;
            // the readers' bound, 60 s, set by the test: they take well under one
            final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (halfway.getNumberWaiting() < READERS && failure.get() == null
                    && System.nanoTime() - deadlineNanos < 0L) {
                if (version.releaseIfIdle(System.nanoTime(), 0L)) {
                    releases++;
                }
                assertThat(mappings.count()).isNotNegative();
            }
            // a reader that failed never reaches the barrier: say its failure, not the barrier's timeout
            assertThat(failure.get()).isNull();
            halfway.await(10, TimeUnit.SECONDS);
            // every reader waits at the barrier, so the version is idle: this call unmaps it, or the loop's last
            // release already did after the last read (false, nothing mapped); either way a release lies between reads
            if (version.releaseIfIdle(System.nanoTime(), 0L)) {
                releases++;
            }
            assertThat(mappings.count()).isZero();
            assertThat(releases).isPositive();
            resume.await(10, TimeUnit.SECONDS);
            while (done.getCount() > 0L && System.nanoTime() - deadlineNanos < 0L) {
                if (version.releaseIfIdle(System.nanoTime(), 0L)) {
                    releases++;
                }
                assertThat(mappings.count()).isNotNegative();
            }
            assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
            for (final Thread reader : readers) {
                assertThat(reader.join(Duration.ofSeconds(10))).isTrue();
            }
            assertThat(failure.get()).isNull();
            assertThat(wrong.get()).isZero();
            assertThat(reads.get()).isEqualTo(READERS * 3_000);
            assertThat(mappings.count()).isBetween(0L, mapped);
        } finally {
            version.unmap();
        }
        assertThat(mappings.count()).isZero();
    }

    /// A pin held by a thread of any stripe keeps a release out, the last read's time keeps out one with an idle time,
    /// and while a release has the pins shut no thread of any stripe pins. Threads one after the other have ids one
    /// after the other, so twice as many threads as stripes reach every stripe.
    @Test
    void aPinInAnyStripeKeepsAReleaseOut() throws InterruptedException {
        final long nowNanos = System.nanoTime();
        final Version.Pins pins = new Version.Pins(nowNanos);
        for (int t = 0; t < 2 * Version.Pins.STRIPES; t++) {
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final CountDownLatch pinned = new CountDownLatch(1);
            final CountDownLatch unpin = new CountDownLatch(1);
            final AtomicInteger refused = new AtomicInteger();
            final Thread reader = Thread.ofPlatform().name("version-lazy-map-test-pin-" + t).start(() -> {
                try {
                    if (!pins.tryPin()) {
                        throw new IllegalStateException("refuse pin while open");
                    }
                    pinned.countDown();
                    if (!unpin.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("no word to unpin");
                    }
                    if (!pins.tryPin()) {
                        refused.incrementAndGet();
                    }
                    pins.unpin(nowNanos + 5L);
                } catch (final Throwable e) {
                    failure.compareAndSet(null, e);
                } finally {
                    pinned.countDown();
                }
            });
            assertThat(pinned.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(pins.shut(nowNanos, Long.MIN_VALUE)).as("thread %d", t).isFalse();
            unpin.countDown();
            assertThat(reader.join(Duration.ofSeconds(10))).isTrue();
            assertThat(failure.get()).isNull();
            assertThat(refused.get()).isEqualTo(1);
            pins.reopen();
            assertThat(pins.shut(nowNanos + 10L, 6L)).as("thread %d idle for 5 ns", t).isFalse();
            pins.reopen();
            assertThat(pins.shut(nowNanos + 10L, 5L)).as("thread %d idle long enough", t).isTrue();
            pins.reopen();
        }
    }

    /// Threads that read at the same time write to stripes apart, as many as there are stripes: each stripe a thread
    /// of its own when their ids follow one another.
    @Test
    void threadsInARowPinInStripesOfTheirOwn() throws InterruptedException {
        final Set<Integer> stripes = ConcurrentHashMap.newKeySet();
        final List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < Version.Pins.STRIPES; t++) {
            threads.add(Thread.ofPlatform().name("version-lazy-map-test-stripe-" + t).unstarted(
                    () -> stripes.add(Version.Pins.stripe())));
        }
        for (final Thread thread : threads) {
            thread.start();
        }
        for (final Thread thread : threads) {
            assertThat(thread.join(Duration.ofSeconds(10))).isTrue();
        }
        // another thread of the JVM may take an id between two of them
        assertThat(stripes).hasSizeGreaterThan(Version.Pins.STRIPES / 2);
    }

    private Version open(final Mappings mappings) throws IOException {
        final List<SymbolTable> symbols = new ArrayList<>();
        VersionReadTest.writeVersion(dir.resolve("p"), ROWS, random, symbols);
        return Version.open(dir.resolve("p"), VersionReadTest.DEF, ROWS, symbols, mappings);
    }

    /// Every column with a type, read whole into a vector each.
    static List<Vector> readAll(final Version version, final int rows) {
        final List<Vector> all = new ArrayList<>();
        for (int c = 0; c < VersionReadTest.TYPES.length; c++) {
            final Vector v = Vector.of(VersionReadTest.TYPES[c], rows);
            version.read(c, 0L, rows, v, 0);
            all.add(v);
        }
        return all;
    }

    static boolean equal(final Vector a, final Vector b, final int i) {
        return equal(a, i, b, i);
    }

    private static boolean equal(final Vector a, final int i, final Vector b, final int j) {
        return switch (a.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> a.getLong(i) == b.getLong(j);
            case DOUBLE -> Double.doubleToRawLongBits(a.getDouble(i)) == Double.doubleToRawLongBits(b.getDouble(j));
            case BOOLEAN -> a.getBoolean(i) == b.getBoolean(j);
            case SYMBOL, VARCHAR, JSON -> a.isNull(i) ? b.isNull(j) : !b.isNull(j) && a.textEquals(i, b, j);
            case UUID -> a.uuidHigh(i) == b.uuidHigh(j) && a.uuidLow(i) == b.uuidLow(j);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> Objects.equals(ArraySamples.at(a, i), ArraySamples.at(b, j));
        };
    }
}
