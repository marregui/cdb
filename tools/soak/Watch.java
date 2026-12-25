import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Follows what the server uses while the soak runs: resident memory and disk every second, the rest every five. */
final class Watch implements AutoCloseable {

    /** What one collection left, in MiB, as the JVM's collection log writes it: {@code 512M->96M(1024M)}. */
    private static final Pattern COLLECTED = Pattern.compile("\\d+M->(\\d+)M\\(\\d+M\\)");
    /** Enough of one log to see what went wrong in it; the log itself is kept. */
    private static final int LOGGED_ERRORS = 5;
    /** {@code ps} has closed its output by then and only has to end. */
    private static final Duration PS_TIMEOUT = Duration.ofSeconds(5);
    /** The logs of the server before and after the kill, and of the one on the restored copy. */
    private static final Pattern SERVER_LOG = Pattern.compile("(db.*|restored)\\.log");
    private static final Pattern STORAGE = Pattern.compile("\"dataset\":\\[\\[(\\d+),(\\d+)]]");
    private static final Pattern SUSPENDED = metric("cdb_tables_suspended");
    private static final Pattern WAL_LAG = metric("cdb_wal_lag_seconds");

    private final Path data;
    private final Faults faults;
    private final Node node;
    private final Thread thread = Thread.ofPlatform().daemon().name("soak-watch").unstarted(this::run);

    // the peaks are written by the watching thread and read once close() has joined it
    private long peakDataBytes;
    private long peakResidentKib;
    private double peakSuspended;
    private long peakTemporaryBytes;
    private double peakWalLagSeconds;
    /** Written by the owner in close(), read by the watching thread. */
    private volatile boolean stopped;

    Watch(final Node node, final Path data, final Faults faults) {
        this.node = node;
        this.data = data;
        this.faults = faults;
    }

    @Override
    public void close() {
        stopped = true;
        try {
            // past the timeout of a request, so the one in flight ends first
            if (thread.isAlive() && !thread.join(Node.REQUEST_TIMEOUT.plusSeconds(10))) {
                faults.unexpected("watch", "did not end in time");
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** The bytes of the files under {@code folder}, a file with several names counted once. */
    static long bytesUnder(final Path folder) throws IOException {
        final Set<Object> seen = new HashSet<>();
        final long[] bytes = new long[1];
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult postVisitDirectory(final Path dir, final IOException e) {
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && seen.add(attributes.fileKey())) {
                    bytes[0] += attributes.size();
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(final Path file, final IOException e) {
                // the server removes files while they are counted
                return FileVisitResult.CONTINUE;
            }
        });
        return bytes[0];
    }

    /**
     * The first lines of {@code log} that tell of an error: a severe record, a thread that ended by an exception, or no
     * memory left. The JVM writes them in its language, so every JVM of the soak runs in English. None when there is no
     * such file.
     */
    static List<String> loggedErrors(final Path log) throws IOException {
        if (!Files.exists(log)) {
            return List.of();
        }
        try (final Stream<String> lines = Files.lines(log)) {
            return lines.filter(line -> line.startsWith("SEVERE: ") || line.startsWith("Exception in thread ")
                    || line.contains("OutOfMemoryError")).limit(LOGGED_ERRORS).toList();
        }
    }

    long peakDataBytes() {
        return peakDataBytes;
    }

    /** The most a collection left on the heap, in MiB, over every collection log in {@code folder}. */
    static long peakHeapMib(final Path folder) throws IOException {
        long peak = 0;
        try (final Stream<Path> files = Files.list(folder)) {
            for (final Path file : files.filter(f -> f.getFileName().toString().startsWith("gc-")).toList()) {
                try (final Stream<String> lines = Files.lines(file)) {
                    peak = Math.max(peak, lines.map(COLLECTED::matcher).filter(Matcher::find)
                            .mapToLong(m -> Long.parseLong(m.group(1))).max().orElse(0));
                }
            }
        }
        return peak;
    }

    long peakResidentKib() {
        return peakResidentKib;
    }

    double peakSuspended() {
        return peakSuspended;
    }

    /** The most the store held beside its tables: superseded partition versions and the write-ahead log. */
    long peakTemporaryBytes() {
        return peakTemporaryBytes;
    }

    double peakWalLagSeconds() {
        return peakWalLagSeconds;
    }

    /** The logs that the servers of a run left in {@code folder}, by name. */
    static List<Path> serverLogs(final Path folder) throws IOException {
        try (final Stream<Path> files = Files.list(folder)) {
            return files.filter(file -> SERVER_LOG.matcher(file.getFileName().toString()).matches()).sorted()
                    .toList();
        }
    }

    void start() {
        thread.start();
    }

    private static double highest(final Pattern metric, final String text) {
        return metric.matcher(text).results().mapToDouble(m -> Double.parseDouble(m.group(1))).max().orElse(0);
    }

    private static Pattern metric(final String name) {
        return Pattern.compile("^" + name + "(?:\\{[^}]*})? ([0-9.eE+-]+)$", Pattern.MULTILINE);
    }

    // 0 when the process has ended
    private static long residentKib(final long pid) throws IOException, InterruptedException {
        final Process ps = new ProcessBuilder("ps", "-o", "rss=", "-p", Long.toString(pid)).start();
        try (final BufferedReader output = ps.inputReader()) {
            final String line = output.readLine();
            if (!ps.waitFor(PS_TIMEOUT)) {
                ps.destroyForcibly();
            }
            return line == null ? 0 : Long.parseLong(line.strip());
        }
    }

    private void look(final boolean askServer) throws IOException, InterruptedException {
        peakResidentKib = Math.max(peakResidentKib, residentKib(node.pid()));
        peakDataBytes = Math.max(peakDataBytes, bytesUnder(data));
        if (!askServer) {
            return;
        }
        final Node.Reply storage = node.query(
                "SELECT version_bytes, log_bytes FROM storage() WHERE table_name IS NULL");
        final Matcher matcher = STORAGE.matcher(storage.body());
        if (storage.status() != 200 || !matcher.find()) {
            throw new IOException("storage not read [" + storage.describe() + ']');
        }
        peakTemporaryBytes = Math.max(peakTemporaryBytes,
                Long.parseLong(matcher.group(1)) + Long.parseLong(matcher.group(2)));
        final Node.Reply metrics = node.get("/metrics");
        if (metrics.status() != 200) {
            throw new IOException("metrics not read [" + metrics.describe() + ']');
        }
        peakWalLagSeconds = Math.max(peakWalLagSeconds, highest(WAL_LAG, metrics.body()));
        peakSuspended = Math.max(peakSuspended, highest(SUSPENDED, metrics.body()));
    }

    private void run() {
        try {
            for (int second = 0; !stopped; second++) {
                final long beganNanos = System.nanoTime();
                try {
                    look(second % 5 == 0);
                } catch (final IOException e) {
                    if (!node.provoked(beganNanos)) {
                        faults.unexpected("watch", e.toString());
                    }
                }
                Thread.sleep(1_000);
            }
        } catch (final Throwable e) {
            // the peaks seen so far say nothing about the rest of the run
            faults.unexpected("watch", "ended early: " + e);
        }
    }
}
