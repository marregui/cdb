package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

/**
 * Runs {@code BACKUP TO 'folder'}: every table's committed state copied, through the store's public API, into a new
 * store at {@code folder}, which must not exist. The backup first takes the name, creating {@code folder} empty, so
 * nothing can take it during the copy; the copy is built in a sibling folder {@code <folder>.tmp-<random>} and renamed
 * over the empty {@code folder} once its store is closed, so {@code folder} holds a whole backup or nothing; a failure
 * removes the sibling and the empty folder, and a crash during the copy leaves both. Neither removes a parent the
 * backup made, as another backup may be about to use it. Each table is copied at one committed transaction, one
 * reader's snapshot, the tables one after another (cdb has no transaction across tables); writes go on meanwhile. A
 * table a drop removes before its snapshot is taken is skipped, one created after the backup listed the tables is not
 * copied. The copy sets its TTL while the partitions are detached, then restores exactly the source's attached
 * membership, so no batch of the copy expires a row the source still holds. It rewrites native partitions and copies
 * and verifies detached Parquet files. The copy's commits and close make its files durable, and the rename is forced
 * into its parent folder before the answer, as is each parent the backup made. A cancel stops the copy at the next
 * page, Parquet partition or table, and last before the rename; it removes the copy as a failure does. The folder is
 * absolute and outside the store's root: a relative one would depend on the server's working folder, and one inside the
 * root would be read as a table at the next open.
 */
public final class BackupRunner {

    private static final System.Logger LOG = System.getLogger(BackupRunner.class.getName());

    /**
     * The rows of a copy's commit, ended at a page boundary. Not measured: above the store's direct-commit threshold
     * (100,000 rows), so a batch goes straight into the copy's column files rather than through its log, and small
     * enough that a writer's pending rows stay bounded for a table of any size.
     */
    static final long BATCH_ROWS = 262_144L;

    private BackupRunner() {
    }

    /**
     * Backs every table of {@code store} up into {@code backup}'s folder, an absolute path outside the store's root;
     * answers the tables copied. A folder that exists is refused; one made by hand during the copy is refused its name.
     * The JSON of {@code store}'s detached Parquet files is checked only when {@code origin} is
     * {@link ParquetPartition.Origin#IMPORTED}, as for a restore from a backup folder.
     */
    public static long run(final Plan.Backup backup, final Store store, final ParquetPartition.Origin origin) {
        return run(backup, store, origin, () -> { });
    }

    /** As {@link #run(Plan.Backup, Store, ParquetPartition.Origin)}, stopped once {@code cancelCheck} throws. */
    static long run(
            final Plan.Backup backup,
            final Store store,
            final ParquetPartition.Origin origin,
            final Runnable cancelCheck
    ) {
        final Path folder = folderOf(backup.folder());
        final Path root = store.root().toAbsolutePath().normalize();
        if (folder.startsWith(root)) {
            throw new CdbException("cannot back up into the store's own folder [folder=" + folder + ", root=" + root
                    + ']', -1);
        }
        final List<Path> made = missingParents(folder);
        final Path temp = folder.resolveSibling(folder.getFileName() + ".tmp-"
                + Long.toHexString(ThreadLocalRandom.current().nextLong()));
        // the name is taken, empty, before the copy: the rename into place replaces an empty folder, so a folder made
        // during the copy would be replaced, not refused; taking it refuses whatever holds the name, at once
        try {
            Files.createDirectories(folder.getParent());
            Files.createDirectory(folder);
        } catch (final FileAlreadyExistsException _) {
            throw exists(folder);
        } catch (final IOException e) {
            throw new CdbException("cannot back up into folder [folder=" + folder + ", temp=" + temp + ']', e);
        }
        try {
            Files.createDirectory(temp);
        } catch (final IOException e) {
            final CdbException failure = new CdbException("cannot back up into folder [folder=" + folder + ", temp="
                    + temp + ']', e);
            release(folder, failure);
            throw failure;
        }
        LOG.log(System.Logger.Level.INFO, "backing up store [folder=" + folder + ", temp=" + temp + ']');
        long tables = 0;
        long rows = 0;
        try {
            try (final Store copy = Store.open(temp)) {
                // the source holds these values already, so its backup is not refused them
                copy.symbolBudget.lift();
                final List<String> names = store.tables();
                for (final String table : names) {
                    cancelCheck.run();
                    final long copied = copy(store, copy, table, origin, cancelCheck);
                    if (copied >= 0) {
                        tables++;
                        rows += copied;
                    }
                }
            }
            cancelCheck.run();
            Files.move(temp, folder, StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException e) {
            // the rename fails on the taken folder only when something wrote into it during the copy
            final CdbException failure = new CdbException("cannot back up into folder [folder=" + folder + ", temp="
                    + temp + ']', e);
            remove(temp, failure);
            release(folder, failure);
            throw failure;
        } catch (final RuntimeException | Error e) {
            remove(temp, e);
            release(folder, e);
            throw e;
        }
        try {
            Store.forceFolder(folder.getParent());
            for (final Path parent : made) {
                Store.forceFolder(parent.getParent());
            }
        } catch (final IOException e) {
            // the rename may not survive a power cut: the backup is removed rather than answered
            final CdbException failure = new CdbException("cannot force backup's folder entry [folder=" + folder + ']',
                    e);
            remove(folder, failure);
            throw failure;
        }
        LOG.log(System.Logger.Level.INFO, "backed up store [folder=" + folder + ", tables=" + tables + ", rows=" + rows
                + ']');
        return tables;
    }

    /**
     * Copies {@code table} of {@code store} into {@code copy} at one snapshot; answers its rows, -1 when a drop removed
     * the table before the snapshot was taken.
     */
    private static long copy(
            final Store store,
            final Store copy,
            final String table,
            final ParquetPartition.Origin origin,
            final Runnable cancelCheck
    ) {
        final TableReader reader;
        try {
            reader = store.backupReader(table);
        } catch (final CdbException e) {
            if (store.def(table) == null) {
                LOG.log(System.Logger.Level.INFO, "skipped table dropped during backup [table=" + table + ']');
                return -1;
            }
            throw e;
        }
        final TableDef def;
        final TableWriter writer;
        try {
            def = reader.def();
            copy.create(def.withTtlMicrosOrMonths(0L), false);
            writer = copy.writer(def.name(), UpdateRunner.WAIT_MILLIS);
        } catch (final RuntimeException | Error e) {
            try {
                reader.close();
            } catch (final RuntimeException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        try (reader; writer) {
            final long ttl = def.ttlMicrosOrMonths();
            final List<PartitionReader> detached = reader.detachedPartitions();
            // A reattached partition can already be due for expiry. Keep every partition out of the TTL commit.
            final List<PartitionReader> toDetach = ttl == 0L ? detached : reader.partitions();
            final long[] detach = toDetach.stream().mapToLong(PartitionReader::lowerBound).toArray();
            final long[] attach;
            if (ttl != 0L) {
                final Set<PartitionReader> archived = Set.copyOf(detached);
                attach = toDetach.stream().filter(p -> !archived.contains(p)).mapToLong(PartitionReader::lowerBound)
                        .toArray();
            } else {
                attach = null;
            }
            // lent, as the rewrite closes its reader: the snapshot keeps the Parquet files read below from a drop
            long rows = UpdateRunner.rewrite("BACKUP", def.name(), null, new Lent(reader), writer, 0L,
                    (fields, timestamp) -> new Batches(writer, fields, timestamp, cancelCheck));
            if (detach.length > 0) {
                writer.changePartitionMembership(PartitionAction.DETACH, detach);
            }
            for (final ParquetPartition partition : reader.parquetPartitions()) {
                cancelCheck.run();
                rows += writer.importDetachedParquet(partition, origin);
            }
            if (attach != null) {
                writer.setTtl(ttl);
                writer.commit();
                if (attach.length > 0) {
                    writer.changePartitionMembership(PartitionAction.ATTACH, attach);
                }
            }
            return rows;
        }
    }

    private static Path folderOf(final String folder) {
        final Path path;
        try {
            path = Path.of(folder);
        } catch (final InvalidPathException e) {
            throw new CdbException("cannot back up into a folder that is not a path [folder=" + folder + ']', e);
        }
        if (!path.isAbsolute()) {
            throw new CdbException("cannot back up into a relative folder [folder=" + folder + ']', -1);
        }
        final Path target = path.normalize();
        if (target.getParent() == null) {
            throw exists(target);
        }
        return target;
    }

    /** The parents of {@code folder} that do not exist, the ones the backup makes. */
    private static List<Path> missingParents(final Path folder) {
        final List<Path> missing = new ArrayList<>();
        for (Path parent = folder.getParent(); parent != null && !Files.exists(parent); parent = parent.getParent()) {
            missing.add(parent);
        }
        return missing;
    }

    private static CdbException exists(final Path folder) {
        return new CdbException("cannot back up into a folder that exists [folder=" + folder + ']', -1);
    }

    /**
     * Deletes the backup's {@code folder}, taken empty before the copy, a failure to do so added to {@code failure};
     * one that is no longer empty holds what someone else wrote into it, and is kept.
     */
    private static void release(final Path folder, final Throwable failure) {
        try {
            Files.deleteIfExists(folder);
        } catch (final DirectoryNotEmptyException _) {
            LOG.log(System.Logger.Level.WARNING, "kept backup's folder written into during the copy [folder=" + folder
                    + ']');
        } catch (final IOException e) {
            failure.addSuppressed(new CdbException("cannot remove backup's folder [folder=" + folder + ']', e));
        }
    }

    /** Deletes the copy's folder {@code temp} and everything in it, a failure to do so added to {@code failure}. */
    private static void remove(final Path temp, final Throwable failure) {
        try {
            Files.walkFileTree(temp, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes)
                        throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(final Path dir, final IOException e) throws IOException {
                    if (e != null) {
                        throw e;
                    }
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (final IOException e) {
            failure.addSuppressed(new CdbException("cannot remove backup's temporary folder [temp=" + temp + ']', e));
        }
    }

    /** The rows of {@code reader}, whose snapshot stays open when this is closed. */
    private record Lent(TableReader reader) implements TableReader {

        @Override
        public TableDef def() {
            return reader.def();
        }

        @Override
        public List<PartitionReader> partitions() {
            return reader.partitions();
        }

        @Override
        public List<PartitionReader> detachedPartitions() {
            return reader.detachedPartitions();
        }

        @Override
        public List<ParquetPartition> parquetPartitions() {
            return reader.parquetPartitions();
        }

        @Override
        public long rowCount() {
            return reader.rowCount();
        }

        @Override
        public void close() {
            // its lender closes the reader
        }
    }

    /** Appends every row of each page to the copy, committing once {@link #BATCH_ROWS} rows are pending. */
    private static final class Batches implements UpdateRunner.PageEdit {

        private final TableWriter writer;
        private final List<Field> fields;
        private final int timestamp;
        private final Runnable cancelCheck;
        private long pending;

        private Batches(
                final TableWriter writer,
                final List<Field> fields,
                final int timestamp,
                final Runnable cancelCheck
        ) {
            this.writer = writer;
            this.fields = fields;
            this.timestamp = timestamp;
            this.cancelCheck = cancelCheck;
        }

        @Override
        public void apply(final Page page, final boolean[] hit) {
            cancelCheck.run();
            for (int r = 0; r < page.size; r++) {
                UpdateRunner.append(writer, fields, timestamp, page, r, null, 0);
            }
            pending += page.size;
            if (pending >= BATCH_ROWS) {
                writer.commit();
                pending = 0;
            }
        }
    }
}
