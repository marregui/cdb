package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.partition.ExternalParquet;
import dev.marregui.cdb.internal.store.partition.ExternalParquet.GroupMemory;
import dev.marregui.cdb.internal.store.partition.ExternalRows;
import dev.marregui.cdb.internal.store.partition.ParquetFormats;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * The pages of a scan's Parquet files, in the order of the files, their row groups and the rows. The consumer reads the
 * row group it has come to, a page at a time; the ones after it, those of the next files included, are read whole on
 * the query's pool, one frame each. A file is checked after every read and before its rows are handed out, and stays
 * open until its last group is read. Used by one consumer thread.
 *
 * <p>The row groups being read take at most what a single one may ({@link ExternalParquet.Groups#maxBytes}), and what
 * is read ahead has a share of the query's memory: a group that finds no room is read when the consumer comes to it.
 * So reading ahead never fails a query.</p>
 */
final class ParquetFrames implements AutoCloseable {

    // how many pages a consumer that may stop early takes before groups are read ahead of it: a small LIMIT reads no
    // group it does not need; not measured
    private static final int LAZY_PAGES = 4;

    private final int aheadMost;
    // makes an empty page; called by the workers too
    private final Supplier<Page> blank;
    private final QueryContext ctx;
    // the heap of the group the consumer reads
    private final QueryMemory.Holding holding = QueryMemory.hold();
    private final boolean[] keyed;
    // what the groups being read take together: changed by the workers and the consumer
    private final AtomicLong loadedBytes = new AtomicLong();
    private final QueryMemory memory = QueryMemory.current();
    private final boolean[] needed;
    // the groups the consumer has come to or will next, in order; the first is the one it reads
    private final Deque<Group> planned = new ArrayDeque<>();
    private final Plan.FileScan scan;
    // the most groups read ahead: fewer when there was no memory for as many, and one more, up to aheadMost, after
    // each group the consumer has read, as the memory may have been other queries'
    private int aheadLimit;
    // set once no group is planned any more: every file was, one failed, or this was closed
    private boolean ended;
    private int handedOut;
    // the place of the next group to plan: the next file, the file open before it, null when there is none, and the
    // group of that
    private int nextFile;
    private int nextGroup;
    private OpenFile open;
    private OpenFile read;

    /**
     * The pages of {@code scan} with the columns {@code needed} marks, those {@code keyed} marks taking keys, each read
     * into a page {@code blank} makes. The consumer reads all of them when {@code whole}, and may stop early when not.
     */
    ParquetFrames(
            final Plan.FileScan scan,
            final boolean[] needed,
            final boolean[] keyed,
            final Supplier<Page> blank,
            final boolean whole,
            final QueryContext ctx
    ) {
        this.scan = scan;
        this.needed = needed;
        this.keyed = keyed;
        this.blank = blank;
        this.ctx = ctx;
        boolean decodes = false;
        for (final boolean column : needed) {
            decodes |= column;
        }
        final int threads = ctx.pool().threads();
        // one more than the pool runs at once, so that a worker that ends a group finds the next; rows that are only
        // counted take no time
        aheadMost = decodes && threads > 0 ? threads + 1 : 0;
        aheadLimit = aheadMost;
        handedOut = whole ? LAZY_PAGES : 0;
    }

    /** Ends every frame, then closes every file. */
    @Override
    public void close() {
        ended = true;
        RuntimeException failure = null;
        for (final Group group : planned) {
            group.stopped = true;
        }
        final List<Runnable> closes = new ArrayList<>();
        for (final Group group : planned) {
            closes.add(group::close);
        }
        for (final Group group : planned) {
            if (group.file != null) {
                closes.add(group.file::close);
            }
        }
        if (open != null) {
            closes.add(open::close);
        }
        planned.clear();
        open = null;
        for (final Runnable close : closes) {
            try {
                close.run();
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

    /** The file of the page {@link #next} gave last. */
    ExternalFile file() {
        return read.file;
    }

    /** The next page, with a row at least; null at the end, every file closed. */
    Page next() {
        while (true) {
            ctx.check();
            plan();
            final Group group = planned.peek();
            if (group == null) {
                return null;
            }
            final Page page = group.next();
            if (page != null) {
                handedOut++;
                read = group.file;
                return page;
            }
            planned.remove();
            aheadLimit = Math.min(aheadLimit + 1, aheadMost);
            group.file.unread--;
            group.file.closeRead();
        }
    }

    // the failure to give for one met while file was read: a file changed under the reader fails in any way, and the
    // change is the reason to give
    private static CdbException checked(final ExternalFile file, final CdbException failure) {
        try {
            file.check();
            return failure;
        } catch (final CdbException changed) {
            return changed;
        }
    }

    // gives up what is read ahead of the group the consumer reads, to be read when it comes to it; false when nothing
    // was
    private boolean evict() {
        boolean evicted = false;
        final Group first = planned.peek();
        for (final Group group : planned) {
            group.stopped |= group != first;
        }
        for (final Group group : planned) {
            if (group != first && group.job != null) {
                group.close();
                evicted = true;
            }
        }
        return evicted;
    }

    // the heap a page's own vectors take: those of the columns not read are shared
    private long heapBytes(final Page page) {
        long bytes = 0L;
        for (int i = 0; i < needed.length; i++) {
            if (needed[i]) {
                bytes += page.columns[i].heapBytes();
            }
        }
        return bytes;
    }

    private OpenFile open(final ExternalFile file) {
        try {
            return new OpenFile(file, ParquetFormats.external().open(file, scan.fields(), needed, keyed,
                    new FileTerms(scan.terms())));
        } catch (final CdbException failure) {
            throw checked(file, failure);
        }
    }

    // plans the group the consumer reads next and, once it reads on, starts those after it
    private void plan() {
        final int ahead = handedOut >= LAZY_PAGES ? aheadLimit : 0;
        while (planned.size() <= ahead && !ended) {
            planNext();
        }
        int place = 0;
        for (final Group group : planned) {
            // in order, so that a group waiting for room is not passed by a later one
            if (place > ahead || place > 0 && !group.start()) {
                return;
            }
            place++;
        }
    }

    // plans one group, or finds the end of the files; what fails is thrown when the consumer comes to it
    private void planNext() {
        try {
            while (true) {
                ctx.check();
                if (open == null) {
                    if (nextFile == scan.files().size()) {
                        ended = true;
                        return;
                    }
                    open = open(scan.files().get(nextFile++));
                    nextGroup = 0;
                }
                if (nextGroup == open.groups.count()) {
                    final OpenFile file = open;
                    file.file.check();
                    file.planned = true;
                    open = null;
                    file.closeRead();
                    continue;
                }
                final long storedBytes = open.groups.storedBytes(nextGroup);
                if (storedBytes != ExternalParquet.Groups.SKIPPED) {
                    planned.add(new Group(open, nextGroup++, storedBytes, null));
                    open.unread++;
                    return;
                }
                nextGroup++;
            }
        } catch (final CdbException failure) {
            ended = true;
            final CdbException first = open == null ? failure : checked(open.file, failure);
            if (planned.isEmpty()) {
                throw first;
            }
            planned.add(new Group(open, -1, 0L, first));
        }
    }

    /** One file while a group of it is planned or read. Used by the consumer; the workers read its groups. */
    private static final class OpenFile {

        private final ExternalFile file;
        private final ExternalParquet.Groups groups;
        // whether every group of the file was planned
        private boolean planned;
        // the groups planned and not yet read
        private int unread;

        private OpenFile(final ExternalFile file, final ExternalParquet.Groups groups) {
            this.file = file;
            this.groups = groups;
        }

        private void close() {
            try {
                groups.close();
            } catch (final IOException failure) {
                throw new CdbException("cannot close file [file=" + file.name() + ']', failure);
            }
        }

        private void closeRead() {
            if (planned && unread == 0) {
                close();
            }
        }
    }

    /**
     * One row group. A worker reads it ahead, or the consumer once it has come to it; the consumer also reads what a
     * worker left. Its fields pass between the two with its job: the consumer touches them only when no job runs.
     */
    private final class Group implements GroupMemory {

        // what planning it failed with, null when it did not
        private final CdbException failure;
        private final OpenFile file;
        private final int group;
        // the heap of each of the pages, 0 for one that is not counted
        private final Deque<Long> pageBytes = new ArrayDeque<>();
        private final Deque<Page> pages = new ArrayDeque<>();
        private final long storedBytes;
        // whether the consumer reads it: it is counted in holding, else in memory as read ahead
        private boolean alone;
        private long bytes;
        private boolean finished;
        private Job<Boolean> job;
        private ExternalRows rows;
        // written by the consumer, read by the worker that reads the group ahead
        private volatile boolean stopped;

        private Group(final OpenFile file, final int group, final long storedBytes, final CdbException failure) {
            this.file = file;
            this.group = group;
            this.storedBytes = storedBytes;
            this.failure = failure;
        }

        @Override
        public void set(final long now) {
            if (alone) {
                loadedBytes.addAndGet(now - bytes);
                bytes = now;
                if (loadedBytes.get() > file.groups.maxBytes() && evict()) {
                    aheadLimit /= 2;
                }
                hold(now);
            } else if (!reserve(now)) {
                throw new CdbException("cannot read row group ahead [group=" + group + ", bytes=" + now + ']', -1);
            }
        }

        // whether a worker read the group. When the consumer is interrupted while it waits, none did: the consumer
        // reads it, and its read of the file fails on the interrupt, as it does with nothing read ahead
        private boolean await() {
            try {
                return job.await(0);
            } catch (final CdbException e) {
                if (e.isCancellation() || !Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                return false;
            }
        }

        // ends its frame and lets go of all it holds; read again, it is read from its start
        private void close() {
            stopped = true;
            if (job != null) {
                job.close();
                job = null;
            }
            release();
        }

        private void closeRows() {
            final ExternalRows open = rows;
            rows = null;
            if (open != null) {
                try {
                    open.close();
                } catch (final IOException e) {
                    throw new CdbException("cannot close file [file=" + file.file.name() + ']', e);
                }
            }
        }

        // counts what the group the consumer reads takes, giving up what is read ahead when there is no room for both
        private void hold(final long now) {
            try {
                holding.set(now);
            } catch (final CdbException noRoom) {
                aheadLimit = 0;
                if (!evict()) {
                    throw noRoom;
                }
                holding.set(now);
            }
        }

        // the next page of the group the consumer has come to, null after the last
        private Page next() {
            if (failure != null) {
                throw failure;
            }
            if (job != null) {
                if (await()) {
                    job.close();
                    job = null;
                } else {
                    // read from the start by the consumer, which fails as it should if this was the group's fault
                    close();
                    evict();
                    aheadLimit /= 2;
                }
            }
            if (!pages.isEmpty()) {
                memory.removeAhead(pageBytes.remove());
                return pages.remove();
            }
            if (!finished) {
                if (!alone) {
                    alone = true;
                    memory.removeAhead(bytes);
                    hold(bytes);
                }
                final Page page = blank.get();
                if (read(page)) {
                    return page;
                }
            }
            release();
            return null;
        }

        // reads one page, false when there was no more; the file is checked after it
        private boolean read(final Page page) {
            final boolean more;
            try {
                if (rows == null) {
                    rows = file.groups.open(group, this);
                }
                more = rows.read(page);
            } catch (final IOException e) {
                throw checked(file.file, new CdbException("cannot read file [file=" + file.file.name() + ']', e));
            } catch (final CdbException e) {
                throw checked(file.file, e);
            }
            file.file.check();
            return more;
        }

        // a worker's whole work: reads pages until the group ends or there is no room for more. False when it must be
        // read again from its start
        private boolean readAhead() {
            try {
                while (!stopped) {
                    ctx.check();
                    final Page page = blank.get();
                    if (!read(page)) {
                        // its rows stay open until the consumer took the pages, which hold their dictionaries
                        finished = true;
                        return true;
                    }
                    final long heapBytes = heapBytes(page);
                    final boolean counted = memory.addAhead(heapBytes);
                    pages.add(page);
                    pageBytes.add(counted ? heapBytes : 0L);
                    if (!counted) {
                        return true;
                    }
                }
                return true;
            } catch (final CdbException e) {
                // no room, or a failure of the file: the consumer reads the group again, takes the pages before the
                // failure and then meets it itself
                if (e.isCancellation()) {
                    throw e;
                }
                return false;
            } catch (final OutOfMemoryError _) {
                // the groups read at once may ask for more than there is
                return false;
            }
        }

        // lets go of the pages and the rows
        private void release() {
            finished = false;
            pages.clear();
            while (!pageBytes.isEmpty()) {
                memory.removeAhead(pageBytes.remove());
            }
            try {
                closeRows();
            } finally {
                loadedBytes.addAndGet(-bytes);
                if (alone) {
                    holding.release();
                } else {
                    memory.removeAhead(bytes);
                }
                bytes = 0L;
            }
        }

        // counts now bytes for the group while it is read ahead; false, counting nothing, when there is no room
        private boolean reserve(final long now) {
            final long more = now - bytes;
            if (loadedBytes.addAndGet(more) > file.groups.maxBytes() && more > 0L
                    || more > 0L && !memory.addAhead(more)) {
                loadedBytes.addAndGet(-more);
                return false;
            }
            if (more < 0L) {
                memory.removeAhead(-more);
            }
            bytes = now;
            return true;
        }

        // has a worker read the group, true; false when it has to wait for room
        private boolean start() {
            if (failure != null || job != null) {
                return failure == null;
            }
            if (!reserve(storedBytes)) {
                return false;
            }
            stopped = false;
            job = ctx.pool().submit(1, _ -> readAhead(), ctx);
            return true;
        }
    }
}
