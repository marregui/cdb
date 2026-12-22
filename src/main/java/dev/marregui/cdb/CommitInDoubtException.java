package dev.marregui.cdb;

import java.io.Serial;

/** A change cdb has written whose durability it could not confirm. */
public final class CommitInDoubtException extends CdbException {

    @Serial
    private static final long serialVersionUID = 1L;

    public CommitInDoubtException(final String message, final Throwable cause) {
        super(message, cause);
    }

    /** The change was written and a fresh read can see it once any pending apply finishes. */
    public boolean written() {
        return true;
    }
}
