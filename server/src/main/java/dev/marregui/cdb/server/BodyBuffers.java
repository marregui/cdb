package dev.marregui.cdb.server;

import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import dev.marregui.cdb.internal.server.wire.Limits;

/**
 * The {@code /write} body buffers, each {@link Limits#BODY_CHUNK_BYTES}, at most {@link CdbServer#POOLED_BODIES} made:
 * a request takes the buffers its body needs, free ones or new ones while fewer were made, else none, and gives them
 * back once answered. A buffer is not cleared, as a body is read only to its own length. A queue rather than a
 * thread-local cache: each request runs on a virtual thread of its own.
 */
final class BodyBuffers {

    // never full, as it holds no more buffers than were made
    private final ArrayBlockingQueue<byte[]> free = new ArrayBlockingQueue<>(CdbServer.POOLED_BODIES);
    private final AtomicInteger made = new AtomicInteger();

    void give(final byte[][] buffers) {
        for (final byte[] buffer : buffers) {
            free.offer(buffer);
        }
    }

    int longest() {
        int longest = 0;
        for (final byte[] buffer : free) {
            longest = Math.max(longest, buffer.length);
        }
        return longest;
    }

    int made() {
        return made.get();
    }

    int pooled() {
        return free.size();
    }

    // all count buffers, or null when fewer are free and the bound is reached: the ones taken go back
    byte[][] take(final int count) {
        final byte[][] buffers = new byte[count][];
        for (int i = 0; i < count; i++) {
            buffers[i] = take();
            if (buffers[i] == null) {
                give(Arrays.copyOf(buffers, i));
                return null;
            }
        }
        return buffers;
    }

    // null when every buffer is in use and the bound is reached
    private byte[] take() {
        final byte[] buffer = free.poll();
        if (buffer != null) {
            return buffer;
        }
        if (made.getAndUpdate(n -> n < CdbServer.POOLED_BODIES ? n + 1 : n) >= CdbServer.POOLED_BODIES) {
            return null;
        }
        try {
            return new byte[Limits.BODY_CHUNK_BYTES];
        } catch (final OutOfMemoryError e) {
            // the buffer was never made: its slot is free for a later request
            made.decrementAndGet();
            throw e;
        }
    }
}
