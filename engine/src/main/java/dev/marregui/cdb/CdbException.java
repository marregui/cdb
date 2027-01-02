package dev.marregui.cdb;

import java.io.Serial;

/**
 * A statement cdb refuses or fails: a syntax error, an unknown table or column, a type mismatch, an unsupported
 * construct, a storage failure. The message follows {@code verb phrase [key=value]}; {@link #position()} is the
 * offset in the SQL text, or -1.
 */
public sealed class CdbException extends RuntimeException permits CommitInDoubtException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final Kind kind;
    private final int position;

    /** A failure at {@code position} in the SQL text, -1 when it has none. */
    public CdbException(final String message, final int position) {
        this(message, position, Kind.STATEMENT);
    }

    /** A failure with no position, caused by {@code cause} (an I/O failure of the store). */
    public CdbException(final String message, final Throwable cause) {
        this(message, -1, cause);
    }

    /** A failure with its underlying cause and SQL position, or -1 when it has no position. */
    public CdbException(final String message, final int position, final Throwable cause) {
        super(message, cause);
        this.position = position;
        // a failure restated with its position stays the kind it was
        kind = cause instanceof CdbException e ? e.kind : Kind.STATEMENT;
    }

    private CdbException(final String message, final int position, final Kind kind) {
        super(message);
        this.position = position;
        this.kind = kind;
    }

    /**
     * A read that waited for the commits answered before it and ran out of time: they are safe in the log and still
     * being applied, so running it again may work.
     */
    public static CdbException notYetApplied(final String message) {
        return new CdbException(message, -1, Kind.NOT_YET_APPLIED);
    }

    /** A statement with a number, asked for, that its type does not hold, at {@code position}, -1 for none. */
    public static CdbException numberOutOfRange(final String message, final int position) {
        return new CdbException(message, position, Kind.NUMBER_OUT_OF_RANGE);
    }

    /** A statement that stopped at a cancellation check. */
    public static CdbException queryCancelled() {
        return new CdbException("query cancelled", -1, Kind.CANCELLED);
    }

    /**
     * A query refused for the memory it needs: {@code busy} when it would fit were other queries not using it, else
     * too large however often it is run.
     */
    public static CdbException overMemory(final String message, final boolean busy) {
        return new CdbException(message, -1, busy ? Kind.MEMORY_BUSY : Kind.OVER_MEMORY);
    }

    /** A statement with a time, asked for, that its type does not hold, at {@code position}, -1 for none. */
    public static CdbException timeOutOfRange(final String message, final int position) {
        return new CdbException(message, position, Kind.TIME_OUT_OF_RANGE);
    }

    /** Whether cancellation stopped the statement, independent of when its token was set. */
    public boolean isCancellation() {
        return kind == Kind.CANCELLED;
    }

    /** Whether the query was refused because other queries use the memory it needs, so running it again may work. */
    public boolean isMemoryBusy() {
        return kind == Kind.MEMORY_BUSY;
    }

    /** Whether the read gave up waiting for commits that are still being applied, so running it again may work. */
    public boolean isNotYetApplied() {
        return kind == Kind.NOT_YET_APPLIED;
    }

    /** Whether a number or a time the statement computed is one its type does not hold. */
    public boolean isOutOfRange() {
        return kind == Kind.NUMBER_OUT_OF_RANGE || kind == Kind.TIME_OUT_OF_RANGE;
    }

    /** Whether the value that {@link #isOutOfRange} is a time. */
    public boolean isTimeOutOfRange() {
        return kind == Kind.TIME_OUT_OF_RANGE;
    }

    /** Whether the query was refused because it needs more memory than all queries may use together. */
    public boolean isOverMemory() {
        return kind == Kind.OVER_MEMORY;
    }

    /** The offset in the SQL text the failure is at, -1 when it has none. */
    public int position() {
        return position;
    }

    // what a caller may do about the failure
    private enum Kind {
        STATEMENT,
        CANCELLED,
        MEMORY_BUSY,
        NOT_YET_APPLIED,
        NUMBER_OUT_OF_RANGE,
        OVER_MEMORY,
        TIME_OUT_OF_RANGE
    }
}
