package dev.marregui.cdb;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.LogManager;
import javax.net.ssl.SSLContext;

import dev.marregui.cdb.internal.exec.BackupRunner;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.server.CdbServer;
import dev.marregui.cdb.server.PgServer;
import dev.marregui.cdb.server.Secrets;
import dev.marregui.cdb.server.Tls;

/**
 * Serves a cdb data root over HTTP ({@code /exec}, {@code /write}) until the process stops. The required arguments
 * are the root folder and HTTP port. Optional arguments include {@code --pg-port N} for the PostgreSQL wire and
 * {@code --bind ADDR}, the address both servers listen on ({@code 127.0.0.1} by default; {@code 0.0.0.0} in a
 * container), and {@code --read-max-lag-ms N}, the most a read may lag the answered commits when its caller names none
 * (0 by default: every read sees every answered commit), {@code --query-threads N}, the workers of the process's query
 * pool (one fewer than the cores by default; 0 runs every query on its caller's thread), and {@code --log-force-ms N},
 * the most a table log's written records wait for their force (0 by default: each commit is forced before it is
 * answered; see {@link CdbOptions}), and {@code --auth-dir DIR}, the folder of the secrets both servers ask their
 * clients for ({@link Secrets}; none by default: every client is served). An address other than a loopback one is
 * refused without {@code --auth-dir}: the process exits with status 2 before it opens anything. {@code --tls-dir DIR}
 * names the folder of the TLS identity ({@link Tls}): when it holds a keystore, HTTP is served as HTTPS only and the
 * PostgreSQL wire requires TLS; without one, both serve plain, as without the option. {@code --storage-limit SIZE},
 * bytes or a number with {@code K}, {@code M}, {@code G} or {@code T} (powers of 1024), is the most disk the root may
 * take before statements that add rows are refused ({@link CdbOptions}; none by default). {@code --query-memory SIZE},
 * written alike, is the memory the process's queries may hold together before one is refused (half the heap by
 * default). {@code --files-dir DIR} is the folder {@code read_parquet} and {@code read_csv} read files from; without
 * it both are refused. It may share no folder with the root, {@code --auth-dir} or {@code --tls-dir}.
 *
 * <p>{@code --restore <backup> <root>} instead restores a backup ({@code BACKUP TO}) into a data root that is absent or
 * an empty folder, then exits; it starts no server ({@link #restore}).
 */
public final class CdbServe {

    /**
     * How long the shutdown hook waits for the servers and the store to close; a stop signal should not hang. No
     * shorter than their own bounds together (the wire 5 s, HTTP 1 s and 5 s, the store 10 s each for its applier, its
     * storage walk, its compressor, its log forcer, its tables and its folder deletions), so the
     * JVM does not end before the last log force and the checkpoints after it.
     */
    private static final long CLOSE_WAIT_SECONDS = 75;
    private static final String USAGE = "<root> <port> [--pg-port <port>] [--bind <address>]"
            + " [--read-max-lag-ms <millis>] [--query-threads <threads>] [--log-force-ms <millis>]"
            + " [--auth-dir <folder>] [--tls-dir <folder>] [--storage-limit <size>]"
            + " [--query-memory <size>] [--files-dir <folder>]";
    private static final String RESTORE = "--restore";
    private static final String RESTORE_USAGE = RESTORE + " <backup> <root>";
    /** The JDK's name of the log manager to use. */
    private static final String LOG_MANAGER = "java.util.logging.manager";
    /** The exit status of a command line refused before anything is opened. */
    private static final int EXIT_REFUSED = 2;

    private CdbServe() {
    }

    /**
     * Opens the cdb at {@code args[0]} and serves it on {@code args[1]} (and {@code --pg-port}) until the JVM ends. A
     * secret file whose content is not a secret fails the start, naming the file. With {@code --restore} first,
     * restores the backup {@code args[1]} into the data root {@code args[2]}, prints one line naming the tables
     * restored and returns; a refused or failed restore throws.
     */
    public static void main(final String[] args) throws InterruptedException, IOException {
        if (args.length > 0 && RESTORE.equals(args[0])) {
            if (args.length != 3) {
                throw new IllegalArgumentException("expected a backup and a data root [usage=" + RESTORE_USAGE + ']');
            }
            final Path backup = Path.of(args[1]);
            final Path root = Path.of(args[2]);
            final List<String> tables = restore(backup, root);
            System.out.println("cdb restored [backup=" + backup + ", root=" + root + ", tables=" + tables + ']');
            return;
        }
        final Options options = parse(args);
        final InetAddress address = options.bind() == null
                ? InetAddress.getLoopbackAddress() : InetAddress.getByName(options.bind());
        if (!address.isLoopbackAddress() && options.authDir() == null) {
            // a server other machines reach without a secret serves every change to anyone on the network
            System.err.println("refuse to bind a non-loopback address without --auth-dir [bind=" + options.bind()
                    + ']');
            System.exit(EXIT_REFUSED);
            return;
        }
        if (System.getProperty(LOG_MANAGER) == null) {
            // read once, as the first logger is made
            System.setProperty(LOG_MANAGER, StopLog.class.getName());
        }
        CdbServer.applyJdkLimits();
        final Secrets secrets = options.authDir() == null ? null : Secrets.load(options.authDir());
        final SSLContext tls = Tls.load(options.tlsDir());
        final CountDownLatch stopped = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        if (LogManager.getLogManager() instanceof final StopLog log) {
            log.closed = closed;
        }
        // the JVM owns shutdown-hook threads; this one releases main, then holds the exit until main has closed
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stopped.countDown();
            awaitClosed(closed);
        }, "cdb-serve-shutdown"));
        try (final Cdb cdb = open(options);
             final CdbServer server = CdbServer.start(cdb, new InetSocketAddress(address, options.port()), secrets,
                     tls);
             final PgServer pg = options.pgPort() < 0
                     ? null : PgServer.start(cdb, new InetSocketAddress(address, options.pgPort()), secrets, tls,
                             server)) {
            System.out.println("cdb serving [root=" + options.root() + ", address=" + address.getHostAddress()
                    + ", port=" + server.port() + (pg == null ? "" : ", pgPort=" + pg.port()) + ", auth="
                    + (secrets != null) + ", tls=" + (tls != null) + ']');
            stopped.await();
        } finally {
            closed.countDown();
        }
    }

    /**
     * The command line, checked: two positional arguments, the options, a read lag, a query pool size and a log force
     * interval not negative.
     */
    public static Options parse(final String[] args) {
        String bind = null;
        int pgPort = -1;
        long readMaxLagMillis = 0L;
        int queryThreads = -1;
        long logForceMillis = 0L;
        Path authDir = null;
        Path tlsDir = null;
        long storageLimitBytes = 0L;
        long queryMemoryBytes = 0L;
        Path filesDir = null;
        final List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--pg-port" -> pgPort = Integer.parseInt(value(args, i++));
                case "--bind" -> bind = value(args, i++);
                case "--read-max-lag-ms" -> readMaxLagMillis = Long.parseLong(value(args, i++));
                case "--query-threads" -> queryThreads = notNegative("--query-threads",
                        Integer.parseInt(value(args, i++)));
                case "--log-force-ms" -> logForceMillis = notNegative("--log-force-ms",
                        Long.parseLong(value(args, i++)));
                case "--auth-dir" -> authDir = Path.of(value(args, i++));
                case "--tls-dir" -> tlsDir = Path.of(value(args, i++));
                case "--storage-limit" -> storageLimitBytes = size("--storage-limit", value(args, i++));
                case "--query-memory" -> queryMemoryBytes = size("--query-memory", value(args, i++));
                case "--files-dir" -> filesDir = Path.of(value(args, i++));
                default -> positional.add(args[i]);
            }
        }
        if (positional.size() != 2) {
            throw new IllegalArgumentException("expected two arguments [usage=" + USAGE + ']');
        }
        if (readMaxLagMillis < 0L) {
            throw new IllegalArgumentException("refuse negative read lag [millis=" + readMaxLagMillis + ']');
        }
        return new Options(Path.of(positional.get(0)), Integer.parseInt(positional.get(1)), pgPort, bind,
                readMaxLagMillis, queryThreads, logForceMillis, authDir, tlsDir, storageLimitBytes, queryMemoryBytes,
                filesDir);
    }

    /**
     * Sizes the query pool when {@code options} name a size, then opens the store at their root with their log force
     * interval and read lag: what {@link #main} serves. A pool already running with another size fails it, nothing
     * opened; so does a files folder that shares files with the folder of the secrets or of the TLS identity.
     */
    public static Cdb open(final Options options) {
        if (options.filesDir() != null) {
            keepApart(options.filesDir(), "--auth-dir", options.authDir());
            keepApart(options.filesDir(), "--tls-dir", options.tlsDir());
        }
        // the pool is sized before the store opens, so nothing has made it with the default size yet
        if (options.queryThreads() >= 0) {
            QueryPool.configure(options.queryThreads());
        }
        if (options.queryMemoryBytes() > 0L) {
            QueryMemory.configure(options.queryMemoryBytes());
        }
        // the store's default read lag is set before anything serves
        final Cdb cdb = Cdb.open(options.root(), new CdbOptions(options.logForceMillis(),
                options.storageLimitBytes(), options.filesDir()));
        try {
            cdb.readMaxLagMillis(options.readMaxLagMillis());
            return cdb;
        } catch (final RuntimeException | Error e) {
            cdb.close();
            throw e;
        }
    }

    /**
     * Restores the backup at {@code backup} into the data root {@code root}, which must be absent or an empty folder
     * and no store may hold: opens the backup as a store, which proves it, and copies it as {@code BACKUP TO} copies a
     * store, into a folder beside the root that is renamed to it once whole, an empty root removed first. Answers the
     * tables restored. A refusal or a failure throws and leaves the root as it was, but an empty root found gone.
     */
    static List<String> restore(final Path backup, final Path root) {
        final Path from = backup.toAbsolutePath().normalize();
        final Path to = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(from)) {
            throw new CdbException("cannot restore from a backup that is not a folder [backup=" + from + ']', -1);
        }
        if (to.startsWith(from)) {
            throw new CdbException("refuse to restore into a folder inside the backup [backup=" + from + ", root=" + to
                    + ']', -1);
        }
        if (!absentOrEmpty(to)) {
            throw new CdbException("refuse to restore into a data root that is not empty [root=" + to + ']', -1);
        }
        try (final Store store = Store.open(from)) {
            final List<String> tables = store.tables();
            for (final String table : tables) {
                // A degraded table can be listed but cannot be copied. Validate before touching the destination.
                store.def(table);
            }
            try {
                // the copy is renamed to the root, which must not exist then; a root filled meanwhile stays, refused
                if (Files.isDirectory(to, LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(to);
                }
            } catch (final IOException e) {
                throw new CdbException("refuse to restore into a data root that is not empty [root=" + to + ']', e);
            }
            BackupRunner.run(new Plan.Backup(to.toString()), store, ParquetPartition.Origin.IMPORTED);
            return tables;
        }
    }

    private static void awaitClosed(final CountDownLatch closed) {
        try {
            closed.await(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean absentOrEmpty(final Path root) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (final DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            return !entries.iterator().hasNext();
        } catch (final IOException e) {
            throw new CdbException("cannot list data root [root=" + root + ']', e);
        }
    }

    // any client may read the files folder, so no secret or key may lie in it
    private static void keepApart(final Path filesDir, final String option, final Path secretDir) {
        if (secretDir == null) {
            return;
        }
        final Path files = real(filesDir);
        final Path secrets = real(secretDir);
        if (files.startsWith(secrets) || secrets.startsWith(files)) {
            throw new CdbException("refuse files folder that shares files with a secret folder [filesDir=" + filesDir
                    + ", option=" + option + ", folder=" + secretDir + ']', -1);
        }
    }

    private static int notNegative(final String option, final int value) {
        if (value < 0) {
            throw new IllegalArgumentException("refuse negative option value [option=" + option + ", value=" + value
                    + ']');
        }
        return value;
    }

    private static long notNegative(final String option, final long value) {
        if (value < 0L) {
            throw new IllegalArgumentException("refuse negative option value [option=" + option + ", value=" + value
                    + ']');
        }
        return value;
    }

    // links followed; a folder that does not exist yet is placed under its nearest parent that does
    private static Path real(final Path folder) {
        final Path path = folder.toAbsolutePath();
        try {
            return path.toRealPath();
        } catch (final IOException _) {
            // a `..` is resolved against the real parent: after a link it is not the folder the text names
            final Path parent = path.getParent();
            return parent == null ? path : real(parent).resolve(path.getFileName()).normalize();
        }
    }

    // bytes, or a positive number of K, M, G or T, each 1024 of the one before; refused when it overflows a long
    private static long size(final String option, final String text) {
        final String digits;
        final int shift;
        final char unit = text.isEmpty() ? '0' : Character.toUpperCase(text.charAt(text.length() - 1));
        switch (unit) {
            case 'K' -> shift = 10;
            case 'M' -> shift = 20;
            case 'G' -> shift = 30;
            case 'T' -> shift = 40;
            default -> shift = 0;
        }
        digits = shift == 0 ? text : text.substring(0, text.length() - 1);
        final long value;
        try {
            value = Long.parseLong(digits);
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("refuse size that is not a number [option=" + option + ", value=" + text
                    + ']', e);
        }
        if (value <= 0L || value > Long.MAX_VALUE >> shift) {
            throw new IllegalArgumentException("refuse size not positive or too large [option=" + option + ", value="
                    + text + ']');
        }
        return value << shift;
    }

    private static String value(final String[] args, final int option) {
        if (option + 1 >= args.length) {
            throw new IllegalArgumentException("missing option value [option=" + args[option] + ", usage=" + USAGE
                    + ']');
        }
        return args[option + 1];
    }

    /**
     * The JDK's log manager, whose log stays open until the servers and the store have closed. The JDK closes the log
     * as the JVM begins to stop, at the same time as they close, and what they log then would be lost. Public, as the
     * JDK makes it by its name.
     */
    public static final class StopLog extends LogManager {

        // written by main once, before anything is served, and read by the JDK's shutdown hook; null until then
        private volatile CountDownLatch closed;

        /** For the JDK, which makes the process's one log manager. */
        public StopLog() {
        }

        /** Closes the log, once what main serves has closed; at once while nothing is served. */
        @Override
        public void reset() {
            final CountDownLatch serving = closed;
            if (serving != null) {
                awaitClosed(serving);
            }
            super.reset();
        }
    }

    /**
     * What the command line asked for; {@code pgPort} and {@code queryThreads} are -1 and {@code bind},
     * {@code authDir}, {@code tlsDir} and {@code filesDir} null when not given, {@code logForceMillis},
     * {@code storageLimitBytes} and {@code queryMemoryBytes} 0.
     */
    public record Options(
            Path root,
            int port,
            int pgPort,
            String bind,
            long readMaxLagMillis,
            int queryThreads,
            long logForceMillis,
            Path authDir,
            Path tlsDir,
            long storageLimitBytes,
            long queryMemoryBytes,
            Path filesDir
    ) {

        /** The options of a 1.9.0 command line, which had neither {@code --tls-dir} nor {@code --storage-limit}. */
        public Options(
                final Path root,
                final int port,
                final int pgPort,
                final String bind,
                final long readMaxLagMillis,
                final int queryThreads,
                final long logForceMillis,
                final Path authDir
        ) {
            this(root, port, pgPort, bind, readMaxLagMillis, queryThreads, logForceMillis, authDir, null, 0L, 0L,
                    null);
        }

        /** The options of a command line without {@code --storage-limit}: no limit. */
        public Options(
                final Path root,
                final int port,
                final int pgPort,
                final String bind,
                final long readMaxLagMillis,
                final int queryThreads,
                final long logForceMillis,
                final Path authDir,
                final Path tlsDir
        ) {
            this(root, port, pgPort, bind, readMaxLagMillis, queryThreads, logForceMillis, authDir, tlsDir, 0L, 0L,
                    null);
        }

        /** The options of a command line with neither {@code --query-memory} nor {@code --files-dir}. */
        public Options(
                final Path root,
                final int port,
                final int pgPort,
                final String bind,
                final long readMaxLagMillis,
                final int queryThreads,
                final long logForceMillis,
                final Path authDir,
                final Path tlsDir,
                final long storageLimitBytes
        ) {
            this(root, port, pgPort, bind, readMaxLagMillis, queryThreads, logForceMillis, authDir, tlsDir,
                    storageLimitBytes, 0L, null);
        }
    }
}
