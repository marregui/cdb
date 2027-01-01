package dev.marregui.cdb.internal.store;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a [TableWriter] does that implements only what every writer must: a change it cannot make is refused, never
/// lost, and what it may leave out asks the caller for the plain calls.
class TableWriterTest {

    // the texts put, as column:text
    private final List<String> texts = new ArrayList<>();
    private final TableWriter writer = (TableWriter) Proxy.newProxyInstance(TableWriter.class.getClassLoader(),
            new Class<?>[] {TableWriter.class}, handler());

    /// Each change the writer has no code for is refused.
    @Test
    void aChangeWithoutCodeIsRefused() {
        assertRefused(() -> writer.setCompressed(true));
        assertRefused(() -> writer.setRefresh(null));
        assertRefused(() -> writer.setJsonSchema("j", null, false));
        assertRefused(() -> writer.dropPartition(0L));
        assertRefused(() -> writer.replaceColumns(0L, new int[0]));
        assertRefused(() -> writer.changePartitionMembership(null, new long[0]));
        assertRefused(() -> writer.importDetachedParquet(null, null));
    }

    /// Bytes and pages are left to the calls by text and by row, a copied JSON value is put as a text, and a commit
    /// needs no wait to be durable.
    @Test
    void whatItLeavesOutHasThePlainCallsInstead() {
        assertThat(writer.putUtf8(0, new byte[] {'a'}, 0, 1)).isFalse();
        assertThat(writer.putPage(null, new int[0])).isFalse();
        writer.copyJson(3, "{}");
        assertThat(texts).containsExactly("3:{}");
        assertThat(writer.ticket()).isSameAs(ForceTicket.DONE);
        writer.markDelete();
        writer.refuseDetached(0L, Long.MAX_VALUE);
        assertThat(texts).hasSize(1);
    }

    private static void assertRefused(final Runnable change) {
        assertThatThrownBy(change::run).isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("unsupported");
    }

    private InvocationHandler handler() {
        return (proxy, method, arguments) -> {
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, arguments);
            }
            if ("putText".equals(method.getName())) {
                texts.add(arguments[0] + ":" + arguments[1]);
                return null;
            }
            throw new AssertionError("unexpected call [method=" + method.getName() + ']');
        };
    }
}
