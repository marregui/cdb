package dev.marregui.cdb.internal.store.files;

import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [StoreDiagnostics] logs without failing the operation it logs for, and prints text and failures in printable ASCII.
class StoreDiagnosticsTest {

    /// A log handler that throws does not fail an operation that goes on, and its failure is added to the one logged,
    /// unless it is that one.
    @Test
    void aHandlerThatThrowsFailsNothing() {
        final RuntimeException handler = new IllegalStateException("handler");
        final System.Logger logger = new Throwing(handler);
        StoreDiagnostics.log(logger, System.Logger.Level.INFO, "text");
        final Exception failure = new Exception("disk");
        StoreDiagnostics.log(logger, System.Logger.Level.ERROR, "text", failure);
        assertThat(failure.getSuppressed()).containsExactly(handler);
        StoreDiagnostics.log(logger, System.Logger.Level.ERROR, "text", handler);
        assertThat(handler.getSuppressed()).isEmpty();
    }

    /// A failure is logged with printable messages, its stacks, causes and suppressed failures kept, also when two of
    /// them name each other.
    @Test
    void aLoggedFailureIsPrintableAndKeepsItsShape() {
        final Exception cause = new Exception("caf\u00e9\n");
        final Exception failure = new Exception("outer", cause);
        cause.addSuppressed(failure);
        final Throwing logger = new Throwing(null);
        StoreDiagnostics.log(logger, System.Logger.Level.ERROR, "text", failure);
        final Throwable logged = logger.thrown.getFirst();
        assertThat(logged.getStackTrace()).isEqualTo(failure.getStackTrace());
        assertThat(logged.getCause().getMessage()).isEqualTo("java.lang.Exception: caf\\u00e9\\u000a");
        assertThat(logged.getCause().getSuppressed()).containsExactly(logged);
    }

    /// Only the characters from space to tilde, the backslash aside, stand as they are.
    @Test
    void textIsEscapedOutsidePrintableAscii() {
        assertThat(StoreDiagnostics.printable("a ~\\\u007f\u001f")).isEqualTo("a ~\\u005c\\u007f\\u001f");
    }

    /// The causes are told in order, each once, though the chain turns back on itself.
    @Test
    void causesAreToldOnce() {
        final Exception root = new Exception("root");
        final Exception middle = new Exception("middle", root);
        root.initCause(middle);
        assertThat(StoreDiagnostics.cause(new Exception("top", middle))).isEqualTo("java.lang.Exception: top; "
                + "java.lang.Exception: middle; java.lang.Exception: root");
        assertThat(StoreDiagnostics.cause(new Exception("alone"))).isEqualTo("java.lang.Exception: alone");
    }

    /// Keeps the failures it is given, or throws its own.
    private static final class Throwing implements System.Logger {

        private final RuntimeException failure;
        private final List<Throwable> thrown = new ArrayList<>();

        private Throwing(final RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public String getName() {
            return "throwing";
        }

        @Override
        public boolean isLoggable(final Level level) {
            return true;
        }

        @Override
        public void log(final Level level, final ResourceBundle bundle, final String message, final Throwable cause) {
            thrown.add(cause);
            fail();
        }

        @Override
        public void log(final Level level, final ResourceBundle bundle, final String format, final Object... params) {
            fail();
        }

        private void fail() {
            if (failure != null) {
                throw failure;
            }
        }
    }
}
