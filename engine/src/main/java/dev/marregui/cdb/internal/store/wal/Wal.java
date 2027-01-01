package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32C;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The write-ahead log of one table, {@code <table>/_wal}: a header (magic, format version, salt), then one frame per
 * commit since the last checkpoint. A frame is its body's length and CRC32C, then the body: the commit's transaction
 * number, whether it truncated the table, the table's definition when the commit changed it, and its pending rows by
 * column, in the order they were written. Symbols are logged as text, so a replay interns them again. A commit is
 * durable once its frame is forced: by {@link #append} itself, or by a later {@link #force} that covers the sequence
 * number {@link #write} gave it. The writes, the cuts and the scan hold its monitor: the table's writer appends while
 * the store's checkpointer cuts the log after a checkpoint; {@link #force} holds it only to read the last sequence
 * number, and a durable waiter never takes it.
 * <p>
 * Every number is little-endian. Header: u32 magic {@code CWAL}, u32 version, u64 salt. Frame: u32 body length, u32
 * CRC32C of the salt's 8 bytes then the body. Body: u64 txn, u8 flags (bit 0 truncate, bit 1 definition follows), [u32
 * length and the UTF-8 of the definition as {@code _meta} holds it], u32 rows, u16 columns, then each column's
 * values: LONG, TIMESTAMP and TIMESTAMP_NS i64, UUID its high and its low half as i64, DOUBLE its raw bits as i64,
 * BOOLEAN u8, SYMBOL, VARCHAR and JSON an i32 length (-1 for NULL) and the UTF-8 bytes, DOUBLE_ARRAY and LONG_ARRAY an
 * i32 length in bytes (-1 for NULL) and the elements, 8 bytes each, BINARY an i32 length (-1 for NULL) and the bytes.
 * <p>
 * The salt is drawn anew when the log is created and at every cut, and forced with the header before a frame follows
 * it: after a power cut, bytes of an earlier generation that a new frame did not overwrite fail their CRC, so the scan
 * cuts there rather than reading them as a commit. Format 1, the previous one, has an 8-byte header (magic, version)
 * and CRCs of the body alone; such a log is read and appended to as it is, and written as format 2 at its next cut.
 * <p>
 * The file is longer than its frames: a small commit that runs past its end writes {@link #AHEAD} zeros after itself,
 * and the commits after it land inside the file. To force a write that leaves the file's length alone costs the device
 * the data; to force one that grew the file costs it the file system's journal too. The zeros are no frame, as no body
 * is empty, so a scan ends at them; {@link #bytes} does not count them.
 */
public final class Wal {

    /** The log's file name in the table's folder. */
    public static final String FILE = "_wal";
    /** The name, in the same folder, of the copy of what the last cut that may have dropped records cut. */
    public static final String CUT_FILE = "_wal.cut";
    /** The header's bytes in format 2: magic, version and salt. */
    public static final int HEADER = 16;
    /** The bytes before a frame's body: its length and CRC. */
    static final int FRAME = 8;
    // the bytes a replay reads at a time, so a log larger than the heap replays: a frame up to it is checked in place,
    // a larger one has its CRC computed through it, and the buffer grows past it only to decode a frame whose CRC
    // held, a commit its writer once held whole in the heap. A sizing hint: it bounds memory, not what replays
    static final int WINDOW = 1 << 20;
    // the zeros a small commit lays out past itself: 64 KiB, the 256 commits after which a checkpoint cuts the log, up
    // to 256 bytes each
    static final int AHEAD = 1 << 16;
    // the longest frame that lays space out: longer ones would use it up in a few commits, each byte written twice. Not
    // measured
    static final int AHEAD_FRAME = AHEAD / 8;

    private static final System.Logger LOG = System.getLogger(Wal.class.getName());
    // "CWAL" read as a little-endian int
    private static final int MAGIC = 0x4C415743;
    private static final int VERSION = 2;
    // the format before the salt: an 8-byte header, magic and version
    private static final int UNSALTED = 1;
    private static final int UNSALTED_HEADER = 8;
    // a salt only tells one generation of the log from the next, but two stores' generations must not repeat each
    // other's, so it comes from the system's entropy rather than a seeded generator
    private static final SecureRandom SALTS = new SecureRandom();
    private static final int TRUNCATE = 1;
    private static final int DEF = 2;
    // txn, flags, rows, columns
    private static final int MIN_BODY = Long.BYTES + 1 + Integer.BYTES + Short.BYTES;
    // the format's u16 column count
    private static final int MAX_COLUMNS = 0xFFFF;

    private final Path file;
    // records and bytes: written by whoever holds the monitor (a commit's append, a checkpoint's reset, a scan), read
    // by the applier and the status listing without it, so a read never waits for an append's force
    private volatile int records;
    private volatile long bytes;
    // where the frame being written will end, 0 when none is; left when its bytes could not be cut back. Written by
    // whoever holds the monitor, read by the storage limit's walk without it
    private volatile long writingTo;
    // the last record's transaction and its offset, meaningful while records > 0
    private long lastTxn;
    // the sequence number of the last record written, never reused (a retract reuses a txn): written under this
    // after its frame is in the file, read by a force without the monitor, so a force never waits for a drain that
    // holds it, and covers every record its read counts
    private volatile long writtenSeq;
    private long lastStart;
    // guarded by this: the header's bytes in the file's format, and the salt its frames' CRCs start from, its 8 bytes
    // as the header holds them (null in format 1)
    private int header;
    private byte[] salt;
    // guarded by this: the disk may hold frames of this salt past the log's end, cut by a scan, or by a cut that did
    // not get to its new header; so of every log opened, as nothing in the file tells. The next frame that would
    // follow the header alone gets a new salt first
    private boolean staleSalt;
    // guarded by this: a commit's frame, or the cut before it, began and neither held nor was cut back
    private boolean inDoubt;
    // guarded by this: the scan cut bytes that may have been records, not only a frame's torn header or zeros
    private boolean cutRecords;
    // guarded by this: the largest the last scan's read buffer grew
    private int scanBufferBytes;
    // the durable waiters' monitor, taken inside this one (a write, a cut) or alone (a force, a waiter), never the
    // other way round, so a waiter never queues behind a drain or a force-per-commit append holding the log's monitor
    private final Object forced = new Object();
    // written under forced by a force that held, a cut and an append; read by durable waiters and the forcer, the
    // fast path without the lock
    private volatile long forcedSeq;
    // guarded by forced: the first failed force (a cut's included), and the sequence numbers it left in doubt; null
    // while none failed
    private Throwable failure;
    private long failedFromSeq;
    private long failedToSeq;
    // held by a force and by a cut of the log's end around their device force and the record of its outcome, so that of
    // two on one file the later finds the earlier's failure, whose error the device tells once; taken before forced and
    // channelLock, inside this one by a cut
    private final Object deviceForce = new Object();
    // guards the force channel's swaps: a reopen after an interrupt closed it, and the close; taken alone
    private final Object channelLock = new Object();
    // the channel every force of the log goes through, opened with the log: written under channelLock by a reopen and
    // by close, read without it by every force (the timed forcer's, a cut's), so a force never waits for a swap
    private volatile FileChannel channel;
    // written under channelLock by close, before the channel is detached; read by a force and a cut without it
    private volatile boolean closed;

    private Wal(final Path file, final long bytes, final byte[] salt, final FileChannel channel) {
        this.file = file;
        this.bytes = bytes;
        this.header = salt == null ? UNSALTED_HEADER : HEADER;
        this.salt = salt;
        this.channel = channel;
    }

    /**
     * Opens the log of the table folder {@code dir}, creating it with its header and a new salt, forced with its
     * folder, when it is missing or holds only a header a crash cut (its creation's write landed in part). Reads
     * format 2 and format 1; refuses a header of an unknown magic or version. The log holds a channel on its file for
     * its forces, opened last: its owner {@link #close closes} it.
     */
    public static Wal open(final Path dir) throws IOException {
        final Path file = dir.resolve(FILE);
        if (Files.exists(file) && isCutHeader(file)) {
            StoreFiles.delete(file);
        }
        if (!Files.exists(file)) {
            final byte[] salt = newSalt(null);
            StoreFiles.writeNew(file, headerOf(salt), true);
            StoreFiles.forceFolder(dir);
            return new Wal(file, HEADER, salt, StoreFiles.openForForce(file));
        }
        final long size = Files.size(file);
        final byte[] salt = readSalt(file);
        final Wal wal = new Wal(file, size, salt, StoreFiles.openForForce(file));
        wal.staleSalt = true;
        return wal;
    }

    /**
     * The columns of the first record in the log of the table folder {@code dir}, those of the table's definition when
     * it was logged; -1 when no whole record begins the log, when that record carries a definition of its own, or when
     * the header is of an unknown format, which {@link #open} refuses. Changes no file, so it can tell the definition
     * before any recovery starts.
     */
    public static int firstColumns(final Path dir) throws IOException {
        final Path file = dir.resolve(FILE);
        // no format's header leaves room for a frame in so few bytes, and a header a crash cut is no longer
        if (!Files.exists(file) || Files.size(file) <= HEADER) {
            return -1;
        }
        final byte[] salt;
        try {
            salt = readSalt(file);
        } catch (final CdbException _) {
            return -1;
        }
        final Wal unopened = new Wal(file, 0L, salt, null);
        final long at = unopened.header;
        try (final Window log = new Window(file, WINDOW)) {
            if (log.size - at < FRAME + MIN_BODY) {
                return -1;
            }
            final long length = Integer.toUnsignedLong(log.intAt(at));
            final int crc = log.intAt(at + Integer.BYTES);
            if (length < MIN_BODY || length > log.size - at - FRAME
                    || unopened.checksum(log, at + FRAME, length) != crc) {
                return -1;
            }
            final ByteBuffer body = log.slice(at + FRAME, MIN_BODY);
            return (body.get(Long.BYTES) & DEF) != 0 ? -1 : body.getShort(MIN_BODY - Short.BYTES) & 0xFFFF;
        }
    }

    /** The salt in the header of {@code file}, null in format 1; refuses an unknown magic or version. */
    private static byte[] readSalt(final Path file) throws IOException {
        final long head = StoreFiles.readLong(file, 0L);
        final int magic = (int) head;
        final int version = (int) (head >>> Integer.SIZE);
        if (magic != MAGIC || (version != VERSION && version != UNSALTED)) {
            throw new CdbException("refuse log of unknown format [file=" + file + ", magic=0x"
                    + Integer.toHexString(magic) + ", version=" + version + ']', -1);
        }
        return version == UNSALTED ? null : ByteBuffer.allocate(Long.BYTES)
                .order(ByteOrder.LITTLE_ENDIAN).putLong(StoreFiles.readLong(file, UNSALTED_HEADER)).array();
    }

    /**
     * Whether {@code file} holds a format 2 header a crash cut, so no commit is left in it to replay: shorter than a
     * header, or at most a header long with its magic and version a part of format 2's followed by zeros. A crash
     * leaves that in the creation, whose forced write landed only in part, or in the rewrite of a format 1 header at a
     * cut that had already emptied the log; a file of a whole header, or one with other bytes, is left to the format
     * check.
     */
    private static boolean isCutHeader(final Path file) throws IOException {
        final long size = Files.size(file);
        if (size < UNSALTED_HEADER) {
            return true;
        }
        if (size > HEADER) {
            return false;
        }
        final long head = StoreFiles.readLong(file, 0L);
        final long whole = (long) VERSION << Integer.SIZE | MAGIC;
        if (head == whole) {
            return size < HEADER;
        }
        // a landed prefix of the header's first 8 bytes, the rest zeros: its version is zero, its magic a prefix
        for (int landed = 0; landed <= Integer.BYTES; landed++) {
            if (head == (whole & ((1L << (landed * Byte.SIZE)) - 1L))) {
                return true;
            }
        }
        return false;
    }

    /** A format 2 header holding {@code salt}, ready to write. */
    private static ByteBuffer headerOf(final byte[] salt) {
        return ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN).putInt(MAGIC).putInt(VERSION).put(salt)
                .flip();
    }

    /** The header of format 1: its magic and version. */
    private static byte[] unsaltedHeader() {
        return ByteBuffer.allocate(UNSALTED_HEADER).order(ByteOrder.LITTLE_ENDIAN).putInt(MAGIC).putInt(UNSALTED)
                .array();
    }

    /** A random salt other than {@code previous}, the salt of the generation it follows (null for none). */
    private static byte[] newSalt(final byte[] previous) {
        final byte[] salt = new byte[Long.BYTES];
        do {
            SALTS.nextBytes(salt);
        } while (Arrays.equals(salt, previous));
        return salt;
    }

    /** The CRC32C a frame of this log carries for {@code body}: seeded with the salt in format 2. */
    private int checksum(final ByteBuffer body) {
        final CRC32C crc = new CRC32C();
        if (salt != null) {
            crc.update(salt);
        }
        crc.update(body.duplicate());
        return (int) crc.getValue();
    }

    /**
     * The commits logged after transaction {@code afterTxn}, in order, decoded against {@code def}, the definition at
     * that transaction (a logged definition applies from its entry on). A torn tail (a short frame, a length past the
     * end, a CRC mismatch) ends the scan and is cut off the file, forced, first copied to {@link #CUT_FILE} when it
     * may have held records ({@link #cutRecords}); a frame whose CRC holds but which does not
     * decode, or a transaction that does not follow the previous one, is refused as corruption, nothing cut. Called
     * once, on open, before any append. Frames at or below {@code afterTxn}, left by a checkpoint that crashed before
     * its reset, are skipped undecoded: their rows are in the checkpointed files, in columns that may be fewer than
     * {@code def}'s. The entries' row blocks are the caller's, to close once their rows are applied; on a throw the
     * scan closes those it decoded. The log is read through a window of {@link #WINDOW} bytes, never whole.
     */
    public synchronized List<Entry> scan(final long afterTxn, final TableDef def) throws IOException {
        return scanThrough(afterTxn, def, WINDOW);
    }

    /** {@link #scan} through a window of {@code windowBytes}, so a test reaches frames larger than its window. */
    @TestOnly
    synchronized List<Entry> scan(final long afterTxn, final TableDef def, final int windowBytes) throws IOException {
        return scanThrough(afterTxn, def, windowBytes);
    }

    /**
     * Whether the scan cut bytes that hold a whole frame header and are not all zeros: a write a crash cut short, or
     * damage before records that were answered as durable, which the log alone cannot tell apart.
     */
    public synchronized boolean cutRecords() {
        return cutRecords;
    }

    /** The largest the last scan's read buffer grew: its window, or the largest frame it decoded when larger. */
    @TestOnly
    synchronized int scanBufferBytes() {
        return scanBufferBytes;
    }

    // called with the monitor held: scan's body around the entries it closes on a throw
    private List<Entry> scanThrough(final long afterTxn, final TableDef def, final int windowBytes)
            throws IOException {
        final List<Entry> entries = new ArrayList<>();
        try {
            return scanInto(afterTxn, def, windowBytes, entries);
        } catch (final Throwable t) {
            for (final Entry entry : entries) {
                entry.rows().close();
            }
            throw t;
        }
    }

    // called with the monitor held: each decoded entry added to entries as it is read
    private List<Entry> scanInto(final long afterTxn, final TableDef def, final int windowBytes,
                                 final List<Entry> entries) throws IOException {
        TableDef current = def;
        long previous = 0L;
        int frames = 0;
        long end = header;
        final long size;
        final long written;
        // read into the heap, not mapped: the scan cuts a torn tail, and a cut under a mapping ends the JVM
        try (final Window log = new Window(file, windowBytes)) {
            size = log.size;
            try {
                while (size - end >= FRAME) {
                    final long length = Integer.toUnsignedLong(log.intAt(end));
                    final int crc = log.intAt(end + Integer.BYTES);
                    if (length < MIN_BODY || length > size - end - FRAME) {
                        break;
                    }
                    if (checksum(log, end + FRAME, length) != crc) {
                        break;
                    }
                    final long txn = log.longAt(end + FRAME);
                    if (frames > 0 && txn != previous + 1L) {
                        throw new CdbException("refuse log record out of order [file=" + file + ", offset=" + end
                                + ", txn=" + txn + ", previous=" + previous + ']', -1);
                    }
                    if (txn > afterTxn) {
                        // the first commit after the checkpoint is its txn + 1; a later one means commits were lost
                        if (entries.isEmpty() && txn != afterTxn + 1L) {
                            throw new CdbException("refuse log that skips commits after the checkpoint [file=" + file
                                    + ", offset=" + end + ", txn=" + txn + ", checkpointTxn=" + afterTxn + ']', -1);
                        }
                        if (length > Integer.MAX_VALUE - FRAME) {
                            throw undecodable("record over 2 GB", end, txn, length);
                        }
                        final ByteBuffer body = log.slice(end + FRAME, (int) length).position(Long.BYTES);
                        final Entry entry = decode(body, txn, current, end);
                        if (entry.def() != null) {
                            current = entry.def();
                        }
                        entries.add(entry);
                    }
                    previous = txn;
                    lastTxn = txn;
                    frames++;
                    end += FRAME + length;
                }
            } finally {
                scanBufferBytes = log.capacity();
            }
            written = writtenEnd(log, end, size);
        }
        if (written > end) {
            // the end of a write a crash cut short looks as damage in an older record does: said, as the latter loses
            // commits that were answered as durable
            final boolean evidence = written - end >= FRAME;
            final Path kept = evidence ? keepCut(end, written) : null;
            LOG.log(System.Logger.Level.WARNING, "cut log after its last whole record [file=" + file + ", keptBytes="
                    + end + ", cutBytes=" + (written - end) + ", records=" + frames
                    + (kept == null ? "" : ", copy=" + kept) + ']');
            cutRecords = evidence;
        }
        if (size > end) {
            // the space too: the next commit lays it out anew, after the last whole record
            StoreFiles.truncate(file, end);
        }
        records = frames;
        bytes = end;
        return entries;
    }

    /**
     * The bytes of the log {@code file}, whole or damaged, without the space laid out after its records: what a log
     * that no {@link Wal} has scanned holds. The file's length when it cannot be read.
     */
    public static long writtenBytes(final Path file) throws IOException {
        try (final Window log = new Window(file, WINDOW)) {
            if (log.size <= HEADER) {
                return log.size;
            }
            return writtenEnd(log, log.intAt(Integer.BYTES) == UNSALTED ? UNSALTED_HEADER : HEADER, log.size);
        } catch (final IOException _) {
            return Files.size(file);
        }
    }

    // the offset from which log holds nothing but zeros up to end, its end, looked for from the frame at at on: the
    // space laid out for the next commits, or the tail of a file that grew before its bytes landed. By the frames' own
    // lengths, whatever their CRCs, as a record may end in zeros; past the last length that fits, by the bytes
    private static long writtenEnd(final Window log, final long at, final long end) throws IOException {
        long written = at;
        while (end - written >= FRAME) {
            final long length = Integer.toUnsignedLong(log.intAt(written));
            if (length < MIN_BODY || length > end - written - FRAME) {
                break;
            }
            written += FRAME + length;
        }
        long from = written;
        while (from < end) {
            // the last bytes, fewer than a long, are the high ones of the file's last long: its header makes it one
            final long left = Math.min(Long.BYTES, end - from);
            final long value = log.longAt(from + left - Long.BYTES) >>> (Long.SIZE - left * Byte.SIZE);
            if (value != 0L) {
                written = from + Long.BYTES - Long.numberOfLeadingZeros(value) / Byte.SIZE;
            }
            from += left;
        }
        return written;
    }

    // copies the log's bytes from end to written beside it, forced, before the cut; null when that failed: the cut goes
    // on, as the table must open on a disk without space for the copy
    private Path keepCut(final long end, final long written) {
        final Path copy = file.resolveSibling(CUT_FILE);
        try {
            StoreFiles.copyRange(file, end, written, copy);
            return copy;
        } catch (final IOException e) {
            StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot copy bytes cut from log [file=" + file
                    + ", copy=" + copy + ']', e);
            return null;
        }
    }

    /**
     * The CRC32C of the {@code length} bytes of {@code log} from {@code at}, as {@link #checksum(ByteBuffer)} gives
     * it: checked in place when they fit the window, else streamed through it, so a length a torn tail made up never
     * grows the buffer.
     */
    private int checksum(final Window log, final long at, final long length) throws IOException {
        if (length <= log.capacity()) {
            return checksum(log.slice(at, (int) length));
        }
        final CRC32C crc = new CRC32C();
        if (salt != null) {
            crc.update(salt);
        }
        log.update(crc, at, length);
        return (int) crc.getValue();
    }

    /**
     * Writes the commit {@code txn} as {@link #append} does, without the force, and returns its record's sequence
     * number, one past the last record's and never reused (a retract gives its txn back, not its sequence number): the
     * commit is durable once {@link #forcedSeq()} reaches that number. On a failure the log is cut back as
     * {@link #append} does.
     */
    public synchronized long write(final long txn, final boolean truncate, final TableDef def, final RowBlock rows)
            throws IOException {
        frame(txn, truncate, def, rows, false);
        writtenSeq++;
        return writtenSeq;
    }

    /**
     * Forces every record written so far; the force itself runs outside the log's monitor, so writes go on during
     * it. A failure is thrown and {@link #forcedSeq()} does not move: the records since the last force are in doubt,
     * every later {@link #awaitForced} past them throws, and every later force throws without forcing, since a force
     * that holds after a failed one does not prove the pages the failure dropped. A force waits for a write or a
     * {@link #retract} that is cutting the log's end, and throws when that cut failed. An interrupt is cleared for the
     * force, which it would fail by closing its channel, and restored after. After {@link #close} a force with records
     * to cover throws without recording a failure: the records stay unforced, not in doubt.
     */
    public void force() throws IOException {
        synchronized (deviceForce) {
            final long target = writtenSeq;
            synchronized (forced) {
                if (target <= forcedSeq) {
                    return;
                }
                if (failure != null) {
                    throw new IOException("refuse force of log after failed force [file=" + file + ", forcedSeq="
                            + forcedSeq + ", writtenSeq=" + target + ']', failure);
                }
            }
            if (closed) {
                throw closedLog("force");
            }
            final boolean interrupted = Thread.interrupted();
            try {
                StoreFiles.forceData(channel(), file);
            } catch (final Throwable t) {
                // an Error is a failed force too: whether the pages reached the disk is unknown after either
                failed(t, target);
                throw t;
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            forcedThrough(target, false);
        }
    }

    /**
     * The channel the forces go through, opened again when an interrupt closed it during a force, a force that failed
     * and was recorded: a cut still forces the log after it, as it did on a channel of its own. Throws once closed.
     */
    private FileChannel channel() throws IOException {
        final FileChannel open = channel;
        if (open != null && open.isOpen()) {
            return open;
        }
        synchronized (channelLock) {
            if (closed) {
                throw closedLog("force");
            }
            final FileChannel current = channel;
            if (current != null && current.isOpen()) {
                return current;
            }
            final FileChannel reopened = StoreFiles.openForForce(file);
            channel = reopened;
            return reopened;
        }
    }

    /**
     * Closes the log's force channel; idempotent. Its owner calls it once no force runs or follows: the timed forcer
     * stopped and the table's writer closed. A force after it throws, a force in flight fails as a failed force.
     */
    public void close() {
        final FileChannel open;
        synchronized (channelLock) {
            if (closed) {
                return;
            }
            closed = true;
            open = channel;
            channel = null;
        }
        if (open != null) {
            try {
                open.close();
            } catch (final IOException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot close log channel [file=" + file
                        + ", cause=" + StoreDiagnostics.cause(e) + ']');
            }
        }
    }

    private boolean failedBefore() {
        synchronized (forced) {
            return failure != null;
        }
    }

    private IOException closedLog(final String operation) {
        return new IOException("refuse " + operation + " of closed log [file=" + file + ", forcedSeq=" + forcedSeq
                + ", writtenSeq=" + writtenSeq + ']');
    }

    // records the first failed force, the records after forcedSeq up to target in doubt, and wakes the durable waiters
    // past forcedSeq, which fail now rather than at their timeout
    private void failed(final Throwable t, final long target) {
        synchronized (forced) {
            if (failure == null) {
                failure = t;
                failedFromSeq = forcedSeq + 1L;
                failedToSeq = target;
            }
            forced.notifyAll();
        }
    }

    /**
     * Waits at most {@code timeoutNanos} until a force covers record {@code seq}; true once one has, false when the
     * time ran out first. Throws the "commit in doubt" failure once a force of this log failed with {@code seq} not
     * covered, and {@link InterruptedException} when the thread is interrupted while it waits.
     */
    public boolean awaitForced(final long seq, final long timeoutNanos) throws InterruptedException {
        if (forcedSeq >= seq) {
            return true;
        }
        final long startNanos = System.nanoTime();
        synchronized (forced) {
            while (forcedSeq < seq) {
                if (failure != null) {
                    throw new CommitInDoubtException("refuse durable commit, commit in doubt after failed log force"
                            + " [table=" + file.getParent().getFileName() + ", seq=" + seq + ", fromSeq="
                            + failedFromSeq + ", toSeq=" + failedToSeq + ']', failure);
                }
                final long leftNanos = timeoutNanos - (System.nanoTime() - startNanos);
                if (leftNanos <= 0L) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(forced, leftNanos);
            }
            return true;
        }
    }

    /** The sequence number of the last record a force covered. */
    public long forcedSeq() {
        return forcedSeq;
    }

    /**
     * Appends the commit {@code txn} and forces the log: once this returns the commit is durable. {@code def} is the
     * definition after the commit when it changed, else null; {@code rows} holds {@code rows.size} rows in the columns
     * of the definition after the commit. On a failure the log is cut back to its length before the append, when it
     * can be, and the failure thrown: as {@link Undone} when the write failed before any force and the cut held, the
     * log then as it was, else as it came, and the caller then refuses the table's commits until it reopens. Refused
     * once a force of the log failed, a cut's included: a force that holds after it does not prove the header.
     */
    public synchronized void append(final long txn, final boolean truncate, final TableDef def, final RowBlock rows)
            throws IOException {
        synchronized (forced) {
            if (failure != null) {
                throw new IOException("refuse append to log after failed force [file=" + file + ", txn=" + txn + ']',
                        failure);
            }
        }
        frame(txn, truncate, def, rows, true);
        writtenSeq++;
        forcedThrough(writtenSeq, false);
    }

    // called with the monitor held: writes the commit's frame after the last one, forced when force; on a failure cuts
    // it back, with the space laid out
    private void frame(final long txn, final boolean truncate, final TableDef def, final RowBlock rows,
                       final boolean force) throws IOException {
        final ByteBuffer frame = encode(txn, truncate, def, rows);
        final int length = frame.remaining();
        // before the cut, whose forces take long enough for a walk of the storage limit to pass
        writingTo = bytes + length;
        if (records > 0 && txn != lastTxn + 1L || staleSalt && sizeBeforeWrite() == header) {
            // a direct commit came between: its checkpoint's _txn, durable, covers the records left when its reset
            // failed; cut, so a scan never meets a gap. Or the log is its header alone under a salt the disk may hold
            // frames of: cut for a new one
            inDoubt = true;
            try {
                cut();
            } catch (final IOException e) {
                // nothing of the commit is in the file
                inDoubt = false;
                if (failedBefore()) {
                    throw e;
                }
                // the next one cuts again
                writingTo = 0L;
                throw new Undone(e);
            }
            inDoubt = false;
        }
        // now that the salt is the one it is read with
        frame.putInt(Integer.BYTES, checksum(frame.slice(FRAME, length - FRAME)));
        final long before = bytes;
        final int ahead = before + length > sizeBeforeWrite() && length <= AHEAD_FRAME ? AHEAD : 0;
        inDoubt = true;
        writingTo = before + length;
        try {
            StoreFiles.writeTellingForce(file, before, frame, ahead, force);
        } catch (final StoreFiles.NotWritten e) {
            // the log is as it was: nothing to cut, and no replay can find the commit
            inDoubt = false;
            writingTo = 0L;
            final IOException cause = (IOException) e.getCause();
            if (failedBefore()) {
                throw cause;
            }
            throw new Undone(cause);
        } catch (final IOException thrown) {
            final boolean forceFailed = thrown instanceof StoreFiles.ForceFailed;
            final IOException e = forceFailed ? (IOException) thrown.getCause() : thrown;
            // a failed write's bytes, never forced, are cut by a forced truncate; a failed force may have lost pages of
            // the file, which no later force would show, as may a force the log failed before
            if (!undone(txn, before, e) || forceFailed || failedBefore()) {
                throw e;
            }
            inDoubt = false;
            throw new Undone(e);
        } catch (final RuntimeException | Error e) {
            // whether the write or its force ran is unknown: cut, so no replay finds the commit, and left in doubt
            undone(txn, before, e);
            throw e;
        }
        records++;
        lastTxn = txn;
        lastStart = before;
        bytes = before + length;
        writingTo = 0L;
        inDoubt = false;
    }

    // called with the monitor held, before a byte of the commit is written: a size that cannot be read refuses it alone
    private long sizeBeforeWrite() throws IOException {
        try {
            return Files.size(file);
        } catch (final IOException e) {
            writingTo = 0L;
            if (failedBefore()) {
                throw e;
            }
            throw new Undone(e);
        }
    }

    // called with the monitor held: cuts what the failed append of txn left past before; false when the cut failed too
    private boolean undone(final long txn, final long before, final Throwable failed) {
        // an interrupt that closed the force's channel would close the cut's too: cleared for the cut, restored
        final boolean interrupted = Thread.interrupted();
        try {
            cutBack(before);
            writingTo = 0L;
            return true;
        } catch (final IOException | RuntimeException | Error cut) {
            failed.addSuppressed(cut);
            LOG.log(System.Logger.Level.ERROR, "cannot cut log after failed append, commit in doubt [file=" + file
                    + ", txn=" + txn + ", bytes=" + before + ']', cut);
            return false;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * After a {@link #write} or {@link #append} that threw anything but {@link Undone}: true when bytes of its
     * record may have reached the file, false when it failed before the first one and the log is as it was.
     */
    public synchronized boolean inDoubt() {
        return inDoubt;
    }

    /**
     * Cuts the last record, commit {@code txn}, back out of the log and forces the cut: a commit refused after it was
     * logged, so no replay makes visible a commit its caller saw fail. False, and the log kept, when the last record is
     * not {@code txn}. The record's sequence number is not given back. A failed cut is the log's failed force: the
     * records not yet forced are in doubt. After a failed force the cut is made and refused as unproved: the record may
     * be on the device still.
     */
    public synchronized boolean retract(final long txn) throws IOException {
        if (records == 0 || lastTxn != txn) {
            return false;
        }
        cutBack(lastStart);
        records--;
        lastTxn = txn - 1L;
        bytes = lastStart;
        synchronized (forced) {
            if (failure != null) {
                throw new IOException("refuse cut of log record as durable after failed force [file=" + file + ", txn="
                        + txn + ']', failure);
            }
        }
        return true;
    }

    /**
     * Called with the monitor held: cuts the log's end back to {@code size} and forces the cut. The cut's force covers
     * the records written unforced before it as well, so its failure is the log's failed force. A force in flight ends
     * first: when it failed, the cut's force proves nothing, which the caller finds by {@link #failedBefore}.
     */
    private void cutBack(final long size) throws IOException {
        synchronized (deviceForce) {
            try {
                StoreFiles.truncate(file, size);
            } catch (final Throwable t) {
                failed(t, writtenSeq);
                throw t;
            }
        }
    }

    /**
     * Cuts the log back to its header when no record follows transaction {@code txn}, the one a checkpoint just named:
     * false, and the log kept, when a commit logged after it is still to be applied. A scan skips the records at or
     * before the checkpoint, so the next checkpoint with nothing after it cuts them.
     */
    public synchronized boolean resetThrough(final long txn) throws IOException {
        if (records > 0 && lastTxn > txn) {
            return false;
        }
        reset();
        return true;
    }

    /**
     * Runs {@code drain} holding the log's monitor, so no commit appends meanwhile: the checkpointer's last resort to
     * empty a log that a stream of commits never let it cut. {@code drain} may call {@link #resetThrough}: a Java
     * monitor is reentrant by the language (JLS 17.1), not by this class's convention.
     */
    public synchronized void holdingAppends(final Runnable drain) {
        drain.run();
    }

    /** Cuts the log back to its header and forces it: every logged commit is in the checkpointed files. */
    public synchronized void reset() throws IOException {
        cut();
        writingTo = 0L;
    }

    /**
     * Called with the monitor held: cuts the log back to its header, forced, then writes a format 2 header with a new
     * salt over it, forced before any frame follows. A truncate that held and whose force failed leaves the file cut
     * and this object's count where it was: the next append cuts again first, for the new salt, as it does after a
     * header write that left the old header. A header in part, or a force of it that failed, leaves unknown which salt
     * the file or the disk holds, and a frame under the other one would be cut at the next open: that failure is the
     * log's failed force, and every later force and append is refused. Once the truncate holds every record written is
     * covered: the records left were in the checkpointed files. A file that is its header alone is not truncated: the
     * header's force makes its length durable too.
     * Refused, nothing cut, once the log is closed.
     */
    private void cut() throws IOException {
        if (closed) {
            throw closedLog("cut");
        }
        staleSalt = true;
        // an interrupt would close the channel of the truncate, which leaves the log uncut, or that of the header's
        // write or force, which fails the log for good: cleared for the three, restored
        final boolean interrupted = Thread.interrupted();
        try {
            if (Files.size(file) > header) {
                StoreFiles.truncate(file, header);
            }
            records = 0;
            bytes = header;
            // the records left are the checkpoint's, durable whatever becomes of the header
            forcedThrough(writtenSeq, true);
            final byte[] next = newSalt(salt);
            writeHeader(next);
            header = HEADER;
            salt = next;
            bytes = HEADER;
            try {
                StoreFiles.force(channel(), file);
            } catch (final Throwable t) {
                failed(t, writtenSeq);
                throw t;
            }
            staleSalt = false;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // called with the monitor held and the file cut to its header: writes one with the salt next over it. When the
    // write throws, the file says what became of it: the new header whole, as good as written; the old one, the failure
    // thrown and the log as it was; anything else, the log's failed force
    private void writeHeader(final byte[] next) throws IOException {
        try {
            StoreFiles.writeAt(file, 0L, headerOf(next), false);
        } catch (final IOException e) {
            if (holds(headerOf(next).array())) {
                LOG.log(System.Logger.Level.WARNING, "wrote log header after a failure [file=" + file + ", cause="
                        + StoreDiagnostics.cause(e) + ']');
                return;
            }
            if (!holds(salt == null ? unsaltedHeader() : headerOf(salt).array())) {
                failed(e, writtenSeq);
            }
            throw e;
        } catch (final RuntimeException | Error e) {
            failed(e, writtenSeq);
            throw e;
        }
    }

    // whether the file is these bytes and nothing else; false when it cannot be read
    private boolean holds(final byte[] whole) {
        try {
            return Files.size(file) == whole.length && Arrays.equals(Files.readAllBytes(file), whole);
        } catch (final IOException _) {
            return false;
        }
    }

    /**
     * Moves {@link #forcedSeq} up to {@code seq} and wakes the durable waiters; after a failed force only for a cut
     * to the header ({@code byCut}), whose records the checkpoint made durable, not the log's force.
     */
    private void forcedThrough(final long seq, final boolean byCut) {
        synchronized (forced) {
            if ((byCut || failure == null) && seq > forcedSeq) {
                forcedSeq = seq;
                forced.notifyAll();
            }
        }
    }

    /** The commits logged since the last reset. */
    public int records() {
        return records;
    }

    /** The bytes of the log's header and records, without the space laid out after them. */
    public long bytes() {
        return bytes;
    }

    /** {@link #bytes}, with the record being written, if one is: what the storage limit counts. */
    public long usedBytes() {
        // the write's end first: once it is 0, bytes holds the record
        final long writing = writingTo;
        return Math.max(writing, bytes);
    }

    // the commit's frame but for its CRC, left zero
    private ByteBuffer encode(final long txn, final boolean truncate, final TableDef def, final RowBlock rows) {
        final int columns = rows.types.length;
        if (columns > MAX_COLUMNS) {
            throw new CdbException("refuse log record over column limit [file=" + file + ", txn=" + txn + ", columns="
                    + columns + ", limit=" + MAX_COLUMNS + ']', -1);
        }
        final int n = rows.size;
        final byte[] meta = def == null ? null : TableFiles.encodeMeta(def).getBytes(StandardCharsets.UTF_8);
        long length = MIN_BODY + (meta == null ? 0L : Integer.BYTES + (long) meta.length);
        for (int c = 0; c < columns; c++) {
            if (rows.isVariable(c)) {
                for (int r = 0; r < n; r++) {
                    length += Integer.BYTES + Math.max(0, rows.valueLength(c, r));
                }
            } else {
                length += (long) TableFiles.width(rows.types[c]) * n;
            }
        }
        if (length > Integer.MAX_VALUE - FRAME) {
            throw new CdbException("refuse log record over 2 GB [file=" + file + ", txn=" + txn + ", bytes=" + length
                    + ']', -1);
        }
        final ByteBuffer frame = ByteBuffer.allocate(FRAME + (int) length).order(ByteOrder.LITTLE_ENDIAN);
        frame.putInt((int) length).putInt(0);
        frame.putLong(txn);
        frame.put((byte) ((truncate ? TRUNCATE : 0) | (meta == null ? 0 : DEF)));
        if (meta != null) {
            frame.putInt(meta.length).put(meta);
        }
        frame.putInt(n).putShort((short) columns);
        for (int c = 0; c < columns; c++) {
            switch (rows.types[c]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                    for (int r = 0; r < n; r++) {
                        frame.putLong(rows.getLong(c, r));
                    }
                }
                case UUID -> {
                    for (int r = 0; r < n; r++) {
                        frame.putLong(rows.uuidHigh(c, r)).putLong(rows.uuidLow(c, r));
                    }
                }
                case DOUBLE -> {
                    for (int r = 0; r < n; r++) {
                        frame.putLong(Double.doubleToRawLongBits(rows.getDouble(c, r)));
                    }
                }
                case BOOLEAN -> {
                    for (int r = 0; r < n; r++) {
                        frame.put(rows.getBits(c, r));
                    }
                }
                case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
                    for (int r = 0; r < n; r++) {
                        final int bytes = rows.valueLength(c, r);
                        frame.putInt(bytes);
                        if (bytes > 0) {
                            rows.copyValue(c, r, frame.array(), frame.position());
                            frame.position(frame.position() + bytes);
                        }
                    }
                }
            }
        }
        return frame.flip();
    }

    /** The body after its txn, read against {@code def}; every length is checked against the bytes left first. */
    private Entry decode(final ByteBuffer body, final long txn, final TableDef def, final long offset) {
        final int flags = body.get() & 0xFF;
        if ((flags & ~(TRUNCATE | DEF)) != 0) {
            throw undecodable("unknown flags", offset, txn, flags);
        }
        TableDef logged = null;
        if ((flags & DEF) != 0) {
            final int length = valueLength(body, "text", offset, txn);
            if (length < 0) {
                throw undecodable("definition of negative length", offset, txn, length);
            }
            final byte[] meta = new byte[length];
            body.get(meta);
            try {
                logged = TableFiles.decodeMeta(new String(meta, StandardCharsets.UTF_8), file.toString());
            } catch (final CdbException e) {
                throw new CdbException("refuse log record with unreadable definition [file=" + file + ", offset="
                        + offset + ", txn=" + txn + ']', e);
            }
        }
        final TableDef inForce = logged == null ? def : logged;
        if (body.remaining() < Integer.BYTES + Short.BYTES) {
            throw undecodable("row count past the record", offset, txn, body.remaining());
        }
        final long n = Integer.toUnsignedLong(body.getInt());
        final int columns = body.getShort() & 0xFFFF;
        if (columns != inForce.columns().size()) {
            throw new CdbException("refuse log record of another definition [file=" + file + ", offset=" + offset
                    + ", txn=" + txn + ", columns=" + columns + ", expected=" + inForce.columns().size() + ']', -1);
        }
        long least = 0L;
        for (final ColumnDef column : inForce.columns()) {
            final CdbType type = column.type();
            least += (type.isText() || type.isVariable() ? Integer.BYTES : TableFiles.width(type)) * n;
        }
        if (n > Integer.MAX_VALUE || least > body.remaining()) {
            throw undecodable("rows past the record", offset, txn, n);
        }
        final int size = (int) n;
        final RowBlock rows = new RowBlock(inForce.columns(), size);
        try {
            rows.size = size;
            decodeRows(body, rows, offset, txn);
        } catch (final Throwable t) {
            rows.close();
            throw t;
        }
        return new Entry(txn, (flags & TRUNCATE) != 0, logged, rows);
    }

    /** Fills {@code rows}, {@code rows.size} rows, from {@code body}, then checks no byte is left past them. */
    private void decodeRows(final ByteBuffer body, final RowBlock rows, final long offset, final long txn) {
        final int columns = rows.types.length;
        final int size = rows.size;
        for (int c = 0; c < columns; c++) {
            switch (rows.types[c]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                    for (int r = 0; r < size; r++) {
                        rows.setLong(c, r, body.getLong());
                    }
                }
                case UUID -> {
                    for (int r = 0; r < size; r++) {
                        final long high = body.getLong();
                        rows.setUuid(c, r, high, body.getLong());
                    }
                }
                case DOUBLE -> {
                    for (int r = 0; r < size; r++) {
                        rows.setDouble(c, r, Double.longBitsToDouble(body.getLong()));
                    }
                }
                case BOOLEAN -> {
                    for (int r = 0; r < size; r++) {
                        final byte b = body.get();
                        if (b != 0 && b != 1 && b != Vector.NULL_BOOLEAN) {
                            throw undecodable("boolean other than 0, 1 or 3", offset, txn, b);
                        }
                        rows.setBits(c, r, b);
                    }
                }
                case SYMBOL, VARCHAR, JSON -> {
                    for (int r = 0; r < size; r++) {
                        final byte[] utf8 = value(body, "text", offset, txn);
                        if (utf8 != null) {
                            rows.setText(c, r, new String(utf8, StandardCharsets.UTF_8));
                        }
                    }
                }
                case BINARY -> {
                    for (int r = 0; r < size; r++) {
                        rows.setArray(c, r, value(body, "binary", offset, txn));
                    }
                }
                case DOUBLE_ARRAY, LONG_ARRAY -> {
                    for (int r = 0; r < size; r++) {
                        final byte[] elements = value(body, "array", offset, txn);
                        if (elements != null && elements.length % Long.BYTES != 0) {
                            throw undecodable("array of a broken element", offset, txn, elements.length);
                        }
                        rows.setArray(c, r, elements);
                    }
                }
            }
        }
        if (body.hasRemaining()) {
            throw undecodable("bytes past the rows", offset, txn, body.remaining());
        }
    }

    /** The bytes of a value, a {@code kind} in messages, its length before them; null for NULL. */
    private byte[] value(final ByteBuffer body, final String kind, final long offset, final long txn) {
        final int length = valueLength(body, kind, offset, txn);
        if (length < -1) {
            throw undecodable(kind + " of negative length", offset, txn, length);
        }
        if (length < 0) {
            return null;
        }
        final byte[] bytes = new byte[length];
        body.get(bytes);
        return bytes;
    }

    /** A value's i32 length, checked against the bytes left in {@code body}; -1 for NULL. */
    private int valueLength(final ByteBuffer body, final String kind, final long offset, final long txn) {
        if (body.remaining() < Integer.BYTES) {
            throw undecodable(kind + " length past the record", offset, txn, body.remaining());
        }
        final int length = body.getInt();
        if (length > body.remaining()) {
            throw undecodable(kind + " past the record", offset, txn, length);
        }
        return length;
    }

    private CdbException undecodable(final String problem, final long offset, final long txn, final long value) {
        return new CdbException("refuse log record that does not decode [file=" + file + ", offset=" + offset
                + ", txn=" + txn + ", problem=" + problem + ", value=" + value + ']', -1);
    }

    /**
     * An append that wrote nothing, or whose write failed before any force and whose bytes the forced cut removed: the
     * log is as it was before the append. The write's failure is the cause.
     */
    public static final class Undone extends IOException {

        Undone(final IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /**
     * One logged commit: {@code def} is the table's definition after it when the commit changed it, else null;
     * {@code rows} holds its pending rows, {@code rows.size} of them, in the columns of that definition; whoever holds
     * the entry closes {@code rows} once they are applied.
     */
    public record Entry(long txn, boolean truncate, TableDef def, RowBlock rows) {
    }

    /**
     * One scan's view of the log: positional reads into a heap buffer of the window's bytes, which {@link #slice} alone
     * grows, to the length of a frame it must hand over whole. A slice is valid until the next read through the window.
     */
    private static final class Window implements AutoCloseable {
        private final FileChannel channel;
        private final Path file;
        private final long size;
        // the file offset of the buffer's first byte
        private long base;
        private ByteBuffer buffer;
        // how many bytes from base the buffer holds
        private int filled;

        Window(final Path file, final int windowBytes) throws IOException {
            this.file = file;
            channel = StoreFiles.openForRead(file);
            try {
                size = channel.size();
                // a frame's header and txn fit any window, so only a body ever needs more
                final long capacity = Math.max(FRAME + MIN_BODY, Math.min(windowBytes, size));
                buffer = ByteBuffer.allocate((int) capacity).order(ByteOrder.LITTLE_ENDIAN);
            } catch (final Throwable t) {
                try {
                    channel.close();
                } catch (final IOException e) {
                    t.addSuppressed(e);
                }
                throw t;
            }
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }

        int capacity() {
            return buffer.capacity();
        }

        int intAt(final long at) throws IOException {
            cover(at, Integer.BYTES);
            return buffer.getInt((int) (at - base));
        }

        long longAt(final long at) throws IOException {
            cover(at, Long.BYTES);
            return buffer.getLong((int) (at - base));
        }

        /** The {@code length} bytes from {@code at}, little-endian; grows the buffer to {@code length} if smaller. */
        ByteBuffer slice(final long at, final int length) throws IOException {
            if (length > buffer.capacity()) {
                buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
                filled = 0;
            }
            cover(at, length);
            return buffer.slice((int) (at - base), length).order(ByteOrder.LITTLE_ENDIAN);
        }

        /** Feeds {@code crc} the {@code length} bytes from {@code at}, a buffer's worth at a time. */
        void update(final CRC32C crc, final long at, final long length) throws IOException {
            long done = 0L;
            while (done < length) {
                final int chunk = (int) Math.min(buffer.capacity(), length - done);
                cover(at + done, chunk);
                crc.update(buffer.array(), (int) (at + done - base), chunk);
                done += chunk;
            }
        }

        // makes the file's bytes [at, at + need) readable at buffer index at - base; the caller has checked that need
        // fits the buffer
        private void cover(final long at, final int need) throws IOException {
            if (at >= base && at + need <= base + filled) {
                return;
            }
            if (at + need > size) {
                throw new IOException("cannot read log past its end [file=" + file + ", offset=" + at + ", bytes="
                        + need + ", size=" + size + ']');
            }
            // a scan moves forward: keep what is already read past at, so each byte is read once
            final int keep = at >= base && at < base + filled ? (int) (base + filled - at) : 0;
            if (keep > 0) {
                System.arraycopy(buffer.array(), (int) (at - base), buffer.array(), 0, keep);
            }
            base = at;
            filled = keep;
            buffer.clear().limit((int) Math.min(buffer.capacity(), size - at));
            while (filled < need) {
                final int read = channel.read(buffer.position(filled), base + filled);
                if (read < 0) {
                    throw new IOException("cannot read log past its end [file=" + file + ", offset=" + (base + filled)
                            + ", size=" + size + ']');
                }
                filled += read;
            }
        }
    }
}
