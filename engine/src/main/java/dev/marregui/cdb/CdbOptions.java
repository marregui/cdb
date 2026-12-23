package dev.marregui.cdb;

/**
 * How a store makes its commits durable and how much disk it may take, set when it opens and not persisted.
 *
 * @param logForceMillis    0: a logged commit is answered after its log record is forced, as before; N &gt; 0: it is
 *     answered after its record is written to the page cache, and each table log with records written since its last
 *     force is forced at most N ms after the first of them, so an OS crash or a power cut loses at most the commits
 *     answered in the last N ms plus one round of forces; a process crash loses none
 * @param storageLimitBytes 0: no limit; N &gt; 0: a statement that adds rows or rewrites columns is refused, before it
 *     writes, when what the root takes, the commits queued for the applier and its own rows would pass N bytes
 */
public record CdbOptions(long logForceMillis, long storageLimitBytes) {

    /** The force per commit, no storage limit. */
    public static final CdbOptions DEFAULT = new CdbOptions(0L, 0L);

    /** Validates the interval and the limit. */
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

    /** The interval {@code logForceMillis}, no storage limit. */
    public CdbOptions(final long logForceMillis) {
        this(logForceMillis, 0L);
    }

    /** True when commits are answered before their force. */
    public boolean isTimed() {
        return logForceMillis > 0L;
    }
}
