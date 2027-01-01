package dev.marregui.cdb;

import java.io.Serial;

/** A change whose outcome cdb could not confirm: it may or may not be there once the store is opened again. */
public final class CommitInDoubtException extends CdbException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final boolean written;

    /** A change that was written, whose durability is not known. */
    public CommitInDoubtException(final String message, final Throwable cause) {
        this(message, true, cause);
    }

    public CommitInDoubtException(final String message, final boolean written, final Throwable cause) {
        super(message, cause);
        this.written = written;
    }

    /**
     * True when the change was written and a fresh read can see it once any pending apply finishes; false when its
     * record may have reached the disk but the commit failed: no read sees it until the store is opened again, which
     * brings it back if the record is whole.
     */
    public boolean written() {
        return written;
    }
}
