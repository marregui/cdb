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

    private final int position;
    private final boolean cancellation;

    /** A failure at {@code position} in the SQL text, -1 when it has none. */
    public CdbException(final String message, final int position) {
        this(message, position, false);
    }

    /** A failure with no position, caused by {@code cause} (an I/O failure of the store). */
    public CdbException(final String message, final Throwable cause) {
        this(message, -1, cause);
    }

    /** A failure with its underlying cause and SQL position, or -1 when it has no position. */
    public CdbException(final String message, final int position, final Throwable cause) {
        super(message, cause);
        this.position = position;
        cancellation = false;
    }

    private CdbException(final String message, final int position, final boolean cancellation) {
        super(message);
        this.position = position;
        this.cancellation = cancellation;
    }

    /** A statement that stopped at a cancellation check. */
    public static CdbException queryCancelled() {
        return new CdbException("query cancelled", -1, true);
    }

    /** Whether cancellation stopped the statement, independent of when its token was set. */
    public boolean isCancellation() {
        return cancellation;
    }

    /** The offset in the SQL text the failure is at, -1 when it has none. */
    public int position() {
        return position;
    }
}
