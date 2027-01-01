package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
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
 * copied. A materialised view's rows, and what it has yet to store, are taken before any table is copied: they never
 * reflect a row its table's copy lacks. When a table it reads took a commit between the two, or a partition of the view
 * was dropped as it was read, the copy computes all of the view again; it keeps what the view stored of the time whose
 * rows are gone from the table's copy. A view made after the backup began is not copied. The copy sets its TTL while
 * the partitions are detached, then restores exactly the
 * source's attached membership, so no batch of the copy expires a row the source still holds. It rewrites native
 * partitions and copies and verifies detached Parquet files. The copy's commits and close make its files durable, and
 * the rename is forced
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
     * Restores the backup at {@code backup} to {@code root}, absent or an empty folder: opens the backup as a store,
     * which proves it, and copies it as {@link #run} does. Answers the tables restored.
     */
    public static List<String> restore(final Path backup, final Path root) {
        try (final Store store = Store.open(backup)) {
            final List<String> tables = store.tables();
            for (final String table : tables) {
                // A degraded table can be listed but cannot be copied. Validate before touching the destination.
                store.def(table);
            }
            try {
                // the copy is renamed to the root, which must not exist then; a root filled meanwhile stays, refused
                if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(root);
                }
            } catch (final IOException e) {
                throw new CdbException("refuse to restore into a data root that is not empty [root=" + root + ']', e);
            }
            run(new Plan.Backup(root.toString()), store, ParquetPartition.Origin.IMPORTED);
            return tables;
        }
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
            try (final Store copy = Store.open(temp); final Sources views = new Sources(new LinkedHashMap<>())) {
                // the source holds these values already, so its backup is not refused them
                copy.symbolBudget.lift();
                views.open(store);
                // by view, then table: what is gone of the rows copied, not of those the table has by the view's copy
                final Map<String, Map<String, TimeSpans>> removed = new HashMap<>();
                for (final String table : store.tables()) {
                    cancelCheck.run();
                    final TableDef def = store.def(table);
                    if (def != null && def.view() != null) {
                        continue;
                    }
                    final Map<String, TimeSpans> gone = new HashMap<>();
                    final TableReader reader = open(store, table, gone);
                    if (reader == null) {
                        continue;
                    }
                    gone.forEach((view, spans) -> removed.computeIfAbsent(view, _ -> new HashMap<>())
                            .put(table, spans));
                    tables++;
                    rows += copy(reader, copy, origin, cancelCheck);
                }
                for (final Map.Entry<String, Source> view : views.byView().entrySet()) {
                    cancelCheck.run();
                    final long copied = copyView(store, copy, view.getValue(),
                            removed.getOrDefault(view.getKey(), Map.of()), origin, cancelCheck);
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
     * A snapshot of {@code table}, and in {@code removed}, by view that reads it, the time whose rows are gone from it;
     * null when a drop removed the table before the snapshot was taken.
     */
    private static TableReader open(final Store store, final String table, final Map<String, TimeSpans> removed) {
        try {
            return store.backupReader(table, removed);
        } catch (final CdbException e) {
            if (store.def(table) == null) {
                LOG.log(System.Logger.Level.INFO, "skipped table dropped during backup [table=" + table + ']');
                return null;
            }
            throw e;
        }
    }

    /** Copies the table {@code reader} is a snapshot of into {@code copy}, and closes it; answers its rows. */
    private static long copy(
            final TableReader reader,
            final Store copy,
            final ParquetPartition.Origin origin,
            final Runnable cancelCheck
    ) {
        final TableDef def;
        final TableWriter writer;
        try {
            def = reader.def();
            copy.create(def.withTtlMicrosOrMonths(0L), false);
            writer = copy.writer(def.name(), TableChange.WAIT_MILLIS);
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
            final long[] detach = toDetach.stream().mapToLong(PartitionReader::lowerBound).distinct().toArray();
            final long[] attach;
            if (ttl != 0L) {
                final Set<PartitionReader> archived = Set.copyOf(detached);
                attach = toDetach.stream().filter(p -> !archived.contains(p)).mapToLong(PartitionReader::lowerBound)
                        .distinct().toArray();
            } else {
                attach = null;
            }
            // lent, as the rewrite closes its reader: the snapshot keeps the Parquet files read below from a drop
            long rows = TableChange.rewrite("BACKUP", def.name(), null, new Lent(reader), writer, 0L,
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

    /**
     * Copies {@code source} as {@link #copy} does a table, with what it had yet to store; {@code removed} is what is
     * gone of each table it reads, as copied. Answers its rows, -1 when the view or a table it reads was dropped during
     * the backup.
     */
    private static long copyView(
            final Store store,
            final Store copy,
            final Source source,
            final Map<String, TimeSpans> removed,
            final ParquetPartition.Origin origin,
            final Runnable cancelCheck
    ) {
        final Views.Status before = source.status();
        final String view = before.def().name();
        // the tables are copied: a commit they hold has a transaction at or below these
        final Views.Status after = status(store, view);
        if (after == null || store.views().created(view) != source.created() || !copied(copy, before.def())) {
            LOG.log(System.Logger.Level.INFO, "skipped view dropped during backup [view=" + view + ']');
            return -1;
        }
        final long rows = ScopedValue.where(Store.VIEW_WRITE, view)
                .call(() -> copy(source.reader(), copy, origin, cancelCheck));
        final Map<String, TimeSpans> input = new HashMap<>(before.dirty().input());
        before.inputTxn().forEach((table, txn) -> {
            if (source.moved() || !txn.equals(after.inputTxn().get(table))) {
                input.put(table, TimeSpans.ALL);
            }
        });
        // the reason first, as the restore is what makes both durable
        if (before.reason() != null) {
            copy.views().invalid(view, before.invalidityOrNull(), before.reason());
        }
        copy.views().restore(view, new Views.Dirty(before.dirty().version(), before.dirty().own(), input, removed));
        return rows;
    }

    // true when the copy has every table the view reads
    private static boolean copied(final Store copy, final TableDef view) {
        for (final ViewInput input : view.view().inputs()) {
            if (copy.def(input.table()) == null) {
                return false;
            }
        }
        return true;
    }

    // null for a view that is gone
    private static Views.Status status(final Store store, final String view) {
        for (final Views.Status status : store.views().statuses()) {
            if (status.def().name().equals(view)) {
                return status;
            }
        }
        return null;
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

    /**
     * A view as the backup began: {@code status} read before {@code reader}'s snapshot was taken, so that a refresh in
     * between leaves time to compute again for nothing; {@code moved} when what the view had yet to store changed in
     * between, as a drop of its partitions does, whose rows the snapshot then lacks; {@code created} tells it from a
     * later view of the same name.
     */
    private record Source(long created, Views.Status status, TableReader reader, boolean moved) {
    }

    /** The store's views as the backup began, by name; closes the snapshots of those not copied. */
    private record Sources(Map<String, Source> byView) implements AutoCloseable {

        void open(final Store store) {
            for (final TableDef def : store.views().all()) {
                final String view = def.name();
                final long created = store.views().created(view);
                final Views.Status status = status(store, view);
                final TableReader reader = status == null ? null
                        : BackupRunner.open(store, view, new HashMap<>());
                if (reader != null) {
                    final Views.Status now = status(store, view);
                    byView.put(view, new Source(created, status, reader,
                            now == null || now.dirty().version() != status.dirty().version()));
                }
            }
        }

        @Override
        public void close() {
            RuntimeException failure = null;
            for (final Source source : byView.values()) {
                try {
                    source.reader().close();
                } catch (final RuntimeException e) {
                    if (failure == null) {
                        failure = e;
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    /** Appends every row of each page to the copy, committing once {@link #BATCH_ROWS} rows are pending. */
    private static final class Batches implements TableChange.PageEdit {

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
                TableChange.append(writer, fields, timestamp, page, r, null, 0);
            }
            pending += page.size;
            if (pending >= BATCH_ROWS) {
                writer.commit();
                pending = 0;
            }
        }
    }
}
