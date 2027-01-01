package dev.marregui.cdb.internal.store;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The check that a call is refused with a given text.
final class Refusals {

    private Refusals() {
    }

    /// `call` throws a [CdbException] whose message starts with `message`.
    static void refused(final ThrowingCallable call, final String message) {
        assertThatThrownBy(call).isInstanceOf(CdbException.class).hasMessageStartingWith(message);
    }
}
