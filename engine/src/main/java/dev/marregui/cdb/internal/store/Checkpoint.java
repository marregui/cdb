package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import dev.marregui.cdb.internal.store.files.Published;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.SymbolTable;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.partition.WriteFrames;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

/**
 * A table's checkpoint: makes durable what its commits since the last one wrote unforced, then names their snapshot in
 * {@code _txn}, so the log can be cut back to its header. In order: the column files of the folders written that the
 * snapshot names, the entries of those of them created, the symbol dictionaries, {@code _meta} when the definition
 * changed, the table's folder when it holds new partition folders {@code _meta}'s replace did not force, what the
 * materialised views that read the table have yet to store, then {@code _txn}. A {@code _txn} that names no definition
 * is replaced before {@code _meta} by one that names the old. Runs under the table's apply lock, and leaves out the
 * folders the checkpointer forced ahead of it ({@link Applier#checkpointHanded}).
 */
final class Checkpoint {

    private static final System.Logger LOG = System.getLogger(Checkpoint.class.getName());

    private Checkpoint() {
    }

    /**
     * Checkpoints {@code snapshot}, the table's published one or the one a commit is about to publish. An IOException
     * means that {@code _txn} was not moved: the last checkpoint holds. The result tells whether the move survives a
     * power cut. An unchecked failure after the move poisons the table and keeps the new snapshot's folders pinned
     * for recovery.
     */
    static Published run(final Store store, final TableState state, final TableState.Snapshot snapshot)
            throws IOException {
        return run(store, state, snapshot, WriteFrames.SERIAL);
    }

    /**
     * {@link #run(Store, TableState, TableState.Snapshot)}, the column files forced by {@code frames}, then the
     * folders created for them: all before anything that names them, in no order among themselves.
     */
    static Published run(
            final Store store,
            final TableState state,
            final TableState.Snapshot snapshot,
            final WriteFrames frames
    ) throws IOException {
        return run(store, state, snapshot, false, frames);
    }

    /**
     * Checkpoints the replayed snapshot before admitting readers or writers. Also throws if the durable checkpoint's
     * WAL cannot be reset.
     */
    static Published recover(final Store store, final TableState state, final TableState.Snapshot snapshot)
            throws IOException {
        return run(store, state, snapshot, true, WriteFrames.SERIAL);
    }

    private static Published run(
            final Store store,
            final TableState state,
            final TableState.Snapshot snapshot,
            final boolean recovering,
            final WriteFrames frames
    ) throws IOException {
        state.recordCheckpointForced(false);
        boolean entries = forceWritten(state, snapshot, frames);
        final TableDef def = snapshot.def();
        final List<ColumnDef> columns = def.columns();
        final long[] symbolBytes = new long[columns.size()];
        for (int c = 0; c < columns.size(); c++) {
            final SymbolTable symbols = state.symbols().get(c);
            if (symbols == null) {
                symbolBytes[c] = -1L;
            } else {
                // a dictionary's first sync creates its file, an entry of the table folder like a new partition's; a
                // first sync that failed leaves the file there, its entry not yet durable
                entries |= symbols.size() > 0 && !symbols.nameDurable();
                symbols.sync();
                symbolBytes[c] = symbols.syncedBytes();
            }
        }
        if (!columns.equals(state.checkpointed().def().columns())) {
            // a query that still plans can give other rows: one that reads every column, or one whose column was
            // dropped and added again under its name
            store.views().committed(state, TimeSpans.ALL, snapshot.txn());
        }
        // before the table's own files name anything new: one that fails here leaves the table as its last checkpoint
        store.views().persist(state);
        if (!def.equals(state.checkpointed().def())) {
            nameDefinition(state);
            final Path meta = state.dir.resolve(TableFiles.META);
            // a _txn naming columns that a lost _meta rename leaves out would not open
            StoreFiles.replaceText(meta, TableFiles.encodeMeta(def)).orThrow();
            final int from = TableFiles.format(state.checkpointed().def());
            final int to = TableFiles.format(def);
            if (to > from) {
                StoreDiagnostics.log(LOG, System.Logger.Level.INFO, "raised table format, cdb releases without it "
                        + "refuse the data root [table=" + def.name() + ", from=" + from + ", to=" + to + ']');
            }
            // that folder force made the new entries durable with _meta
            entries = false;
        }
        if (entries) {
            // unforced entries of one folder persist in any order: a _txn naming a folder whose entry a power cut
            // lost would not open
            StoreFiles.forceFolder(state.dir);
        }
        // every synced dictionary's name is durable now: forced above or with _meta, else durable already
        for (final SymbolTable symbols : state.symbols()) {
            if (symbols != null) {
                symbols.folderForced();
            }
        }
        final List<TableFiles.Entry> partitions = new ArrayList<>(
                snapshot.partitions().size() + snapshot.detached().size());
        for (final Version v : snapshot.partitions()) {
            partitions.add(columnFiles(v, false));
        }
        for (final Version v : snapshot.detached()) {
            partitions.add(v.isParquet()
                    ? new TableFiles.Entry(v.folder, v.rowCount(), v.fileColumns, true, true, v.minTimestamp(),
                            v.maxTimestamp())
                    : columnFiles(v, true));
        }
        store.beforeTxnReplace.run();
        final Path txnFile = state.dir.resolve(TableFiles.TXN);
        state.recordCheckpointForced(true);
        final Path tmp = StoreFiles.moveText(txnFile, TableFiles.encodeTxn(new TableFiles.Txn(
                snapshot.txn(), partitions, columns.size(), def.ttlMicrosOrMonths(), symbolBytes)));
        state.recordCheckpointMove(snapshot);
        try {
            return finish(state, snapshot, tmp, txnFile, recovering);
        } catch (final RuntimeException | Error e) {
            state.poison();
            throw e;
        }
    }

    /**
     * The folders written since the last checkpoint that {@code snapshot} names, those already forced ahead left out;
     * the caller holds the table's apply lock.
     */
    static List<String> unforced(final TableState state, final TableState.Snapshot snapshot) {
        final List<String> folders = new ArrayList<>();
        for (final String folder : state.written()) {
            if (TableState.names(snapshot, folder) && !state.forcedAhead(folder)) {
                folders.add(folder);
            }
        }
        return folders;
    }

    /**
     * The forces a checkpoint of {@code snapshot} makes for {@code folders}, folders of its partitions: each one's
     * entries and its files, told from the definition, no folder listed.
     */
    static long forces(final TableState.Snapshot snapshot, final List<String> folders) {
        final Set<String> left = new HashSet<>(folders);
        long forces = folders.size();
        for (final List<Version> versions : List.of(snapshot.partitions(), snapshot.detached())) {
            for (final Version v : versions) {
                if (left.remove(v.folder)) {
                    forces += files(v, snapshot.def().columns());
                }
            }
        }
        return forces;
    }

    // a column of a fixed width has one file, packed or not, one of a variable width its values' and their offsets'
    private static int files(final Version v, final List<ColumnDef> columns) {
        if (v.isParquet()) {
            return 1;
        }
        int files = 0;
        for (final ColumnDef column : columns.subList(0, Math.min(v.fileColumns, columns.size()))) {
            files += column.type().isVariable() ? 2 : 1;
        }
        return files;
    }

    /**
     * Forces the files of the folders written since the last checkpoint that {@code snapshot} names, then the entries
     * of those created; true when the table's folder holds the entry of a created one, not forced here.
     */
    private static boolean forceWritten(
            final TableState state,
            final TableState.Snapshot snapshot,
            final WriteFrames frames
    ) throws IOException {
        // the checkpointer may be forcing this table's files ahead: it lets go after the folder it is at
        state.forceLock.lock();
        try {
            if (state.poisoned()) {
                // a force of those files may have failed, and one here could hold and hide the pages it lost
                throw state.failedCommit();
            }
            final List<Path> files = new ArrayList<>();
            for (final String folder : unforced(state, snapshot)) {
                try (final DirectoryStream<Path> held = Files.newDirectoryStream(state.dir.resolve(folder))) {
                    held.forEach(files::add);
                }
            }
            frames.run(files.size(), i -> {
                StoreFiles.force(files.get(i));
                state.progressed();
            });
            final List<Path> created = new ArrayList<>();
            boolean entries = false;
            for (final String folder : state.created()) {
                if (TableState.names(snapshot, folder)) {
                    entries = true;
                    if (!state.forcedAhead(folder)) {
                        created.add(state.dir.resolve(folder));
                    }
                }
            }
            frames.run(created.size(), i -> {
                StoreFiles.forceFolder(created.get(i));
                state.progressed();
            });
            return entries;
        } finally {
            state.forceLock.unlock();
        }
    }

    /**
     * Makes sure that the durable {@code _txn} names the columns and the TTL of the table's last checkpoint, which one
     * its {@code CREATE TABLE} wrote, or an engine from before the log, does not. {@code _meta} is replaced next: until
     * the new {@code _txn} is in place, an open must be able to tell the old definition from the new one, whose change
     * was not answered or was refused.
     */
    private static void nameDefinition(final TableState state) throws IOException {
        final TableState.Snapshot base = state.checkpointed();
        final Path txnFile = state.dir.resolve(TableFiles.TXN);
        final String text = StoreFiles.readTextIfPresent(txnFile);
        final TableFiles.Txn visible = text == null ? new TableFiles.Txn(base.txn(), List.of())
                : TableFiles.decodeTxn(text, txnFile.toString());
        if (visible.checkpointed()) {
            if (state.visibleCheckpoint() != base) {
                // its rename is in doubt: a power cut could bring back one that names nothing
                StoreFiles.forceFolder(state.dir);
            }
            return;
        }
        // no length of a dictionary: the open then takes the file as it is, a torn tail cut, as it did before. The one
        // of a column this change drops may hold bytes that a failed sync left unforced
        final long[] symbolBytes = new long[base.def().columns().size()];
        Arrays.fill(symbolBytes, -1L);
        StoreFiles.replaceText(txnFile, TableFiles.encodeTxn(new TableFiles.Txn(
                visible.number(), visible.partitions(), symbolBytes.length, base.def().ttlMicrosOrMonths(),
                symbolBytes))).orThrow();
    }

    private static TableFiles.Entry columnFiles(final Version v, final boolean detached) {
        return new TableFiles.Entry(v.folder, v.rowCount(), v.fileColumns, detached, false, Long.MIN_VALUE,
                Long.MIN_VALUE, v.packed);
    }

    private static Published finish(
            final TableState state,
            final TableState.Snapshot snapshot,
            final Path tmp,
            final Path txnFile,
            final boolean recovering
    ) throws IOException {
        final Published published = StoreFiles.forceReplacement(tmp, txnFile);
        if (published instanceof Published.NotForced) {
            state.recordInDoubt(snapshot);
            return published;
        }
        state.recordCheckpoint(snapshot);
        state.clearWritten();
        state.countCheckpoint(snapshot.txn());
        try {
            // a commit logged after the snapshot keeps the log until a checkpoint with none after it
            state.wal.resetThrough(snapshot.txn());
        } catch (final IOException e) {
            if (recovering) {
                throw e;
            }
            // the records left are at or before _txn's transaction, which a scan skips; the next checkpoint cuts them
            LOG.log(System.Logger.Level.WARNING, "cannot reset log after checkpoint [table=" + snapshot.def().name()
                    + ", txn=" + snapshot.txn() + ", cause=" + StoreDiagnostics.cause(e) + ']');
        }
        LOG.log(System.Logger.Level.DEBUG, "checkpointed table [table=" + snapshot.def().name() + ", txn="
                + snapshot.txn() + ", partitions=" + (PartitionReader.countPartitions(snapshot.partitions())
                + PartitionReader.countPartitions(snapshot.detached())) + ']');
        return published;
    }
}
