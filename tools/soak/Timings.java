import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;

/** How long each kind of request took, from when it was due to its answer, kept whole so percentiles are exact. */
final class Timings {

    private final Map<String, Samples> byName = new ConcurrentSkipListMap<>();
    private final Timeline timeline;

    Timings(final Timeline timeline) {
        this.timeline = timeline;
    }

    void add(final String name, final long dueMillis, final long nanos) {
        byName.computeIfAbsent(name, _ -> new Samples()).add(dueMillis, nanos);
    }

    /** Each name's latencies, by name. */
    Map<String, Summary> summaries() {
        final long runMillis = timeline.runMillis();
        final Map<String, Summary> all = new ConcurrentSkipListMap<>();
        byName.forEach((name, samples) -> all.put(name, new Summary(
                samples.dueIn(Long.MIN_VALUE, Long.MAX_VALUE),
                samples.dueIn(runMillis / 4, runMillis / 2),
                samples.dueIn(timeline.lastQuarterMillis(), runMillis))));
        return all;
    }

    /** The latencies, in milliseconds, of the requests that fell due in a part of the run. */
    record Part(int count, double p50Millis, double p99Millis, double maxMillis) {
    }

    /** One kind's latencies: over the whole run, and in the two parts of it that no disturbance falls in. */
    record Summary(Part run, Part secondQuarter, Part lastQuarter) {
    }

    private static final class Samples {

        private long[] dueMillis = new long[1024];
        private long[] nanos = new long[1024];
        private int size;

        // nearest rank: the smallest sample that at least this share of all samples does not pass
        private static double percentile(final long[] sorted, final double share) {
            return sorted.length == 0 ? 0 : sorted[(int) Math.ceil(share * sorted.length) - 1] / 1e6;
        }

        private synchronized void add(final long requestDueMillis, final long tookNanos) {
            if (size == dueMillis.length) {
                dueMillis = Arrays.copyOf(dueMillis, Math.multiplyExact(size, 2));
                nanos = Arrays.copyOf(nanos, dueMillis.length);
            }
            dueMillis[size] = requestDueMillis;
            nanos[size++] = tookNanos;
        }

        private synchronized Part dueIn(final long fromMillis, final long toMillis) {
            final long[] kept = new long[size];
            int count = 0;
            for (int i = 0; i < size; i++) {
                if (dueMillis[i] >= fromMillis && dueMillis[i] < toMillis) {
                    kept[count++] = nanos[i];
                }
            }
            final long[] sorted = Arrays.copyOf(kept, count);
            Arrays.sort(sorted);
            return new Part(count, percentile(sorted, 0.5), percentile(sorted, 0.99), percentile(sorted, 1));
        }
    }
}
