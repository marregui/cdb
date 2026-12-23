package dev.marregui.cdb.internal.store;

import dev.marregui.cdb.CommitInDoubtException;

/**
 * The durability of one answered commit: done once the log force covering its record has held. Under the force per
 * commit every ticket is done when the commit is answered.
 */
public interface ForceTicket {

    /** A ticket that is already done. */
    ForceTicket DONE = _ -> true;

    /**
     * Waits at most {@code timeoutNanos} for the force covering the commit; true once it held. A force that failed
     * throws {@link CommitInDoubtException}: the written change may be lost.
     */
    boolean await(long timeoutNanos) throws InterruptedException;
}
