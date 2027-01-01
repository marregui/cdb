package dev.marregui.cdb.server;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The pool of body buffers at its bound.
class BodyBuffersTest {

    /// A body that needs more buffers than are left gets none and holds none back: the last one still serves a
    /// shorter body, and all come back.
    @Test
    void aBodyThatNeedsMoreThanAreLeftTakesNone() {
        final BodyBuffers buffers = new BodyBuffers();
        final byte[][] most = buffers.take(CdbServer.POOLED_BODIES - 1);

        assertThat(buffers.take(2)).isNull();
        final byte[][] last = buffers.take(1);
        assertThat(last.length).isEqualTo(1);
        assertThat(buffers.take(1)).isNull();

        buffers.give(most);
        buffers.give(last);
        assertThat(buffers.pooled()).isEqualTo(CdbServer.POOLED_BODIES);
    }
}
