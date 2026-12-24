package dev.marregui.cdb;

import java.nio.file.Path;

/**
 * How a store makes its commits durable, how much disk it may take and which folder its SQL may read files from, set
 * when it opens and not persisted.
 *
 * @param logForceMillis    0: a logged commit is answered after its log record is forced, as before; N &gt; 0: it is
 *     answered after its record is written to the page cache, and each table log with records written since its last
 *     force is forced at most N ms after the first of them, so an OS crash or a power cut loses at most the commits
 *     answered in the last N ms plus one round of forces; a process crash loses none
 * @param storageLimitBytes 0: no limit; N &gt; 0: a statement that adds rows or rewrites columns is refused, before it
 *     writes, when what the root takes, the commits queued for the applier and its own rows would pass N bytes
 * @param filesDir          the folder {@code read_parquet} and {@code read_csv} read files from, apart from the store's
 *     root; null: both are refused
 */
public record CdbOptions(long logForceMillis, long storageLimitBytes, Path filesDir) {

    /** The force per commit, no storage limit, no files folder. */
    public static final CdbOptions DEFAULT = new CdbOptions(0L, 0L, null);

    /** Validates the interval and the limit; the store checks the folder when it opens. */
    public CdbOptions {
        if (logForceMillis < 0L) {
            throw new IllegalArgumentException("refuse negative log force interval [logForceMillis=" + logForceMillis
                    + ']');
        }
        if (storageLimitBytes < 0L) {
            throw new IllegalArgumentException("refuse negative storage limit [storageLimitBytes=" + storageLimitBytes
                    + ']');
        }
    }

    /** The interval {@code logForceMillis}, no storage limit, no files folder. */
    public CdbOptions(final long logForceMillis) {
        this(logForceMillis, 0L, null);
    }

    /** The interval {@code logForceMillis} and the limit {@code storageLimitBytes}, no files folder. */
    public CdbOptions(final long logForceMillis, final long storageLimitBytes) {
        this(logForceMillis, storageLimitBytes, null);
    }

    /** True when commits are answered before their force. */
    public boolean isTimed() {
        return logForceMillis > 0L;
    }
}
