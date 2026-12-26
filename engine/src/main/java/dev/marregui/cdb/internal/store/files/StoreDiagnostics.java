package dev.marregui.cdb.internal.store.files;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Map;

public final class StoreDiagnostics {

    private StoreDiagnostics() {
    }

    /** Logs an event of an operation that goes on: a log handler that throws does not fail it. */
    public static void log(final Logger logger, final Level level, final String message) {
        try {
            logger.log(level, message);
        } catch (final RuntimeException _) {
            // the handler is the embedding program's, and there is no failure to add its own to
        }
    }

    public static void log(final Logger logger, final Level level, final String message, final Throwable failure) {
        try {
            // Logger formats throwable messages separately, so printable context alone does not escape their paths.
            logger.log(level, message, printableTrace(failure, new IdentityHashMap<>()));
        } catch (final RuntimeException loggingFailed) {
            if (loggingFailed != failure) {
                failure.addSuppressed(loggingFailed);
            }
        }
    }

    public static String printable(final String text) {
        final StringBuilder escaped = new StringBuilder(text.length());
        final HexFormat hex = HexFormat.of();
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c < ' ' || c > '~' || c == '\\') {
                escaped.append("\\u").append(hex.toHexDigits(c));
            } else {
                escaped.append(c);
            }
        }
        return escaped.toString();
    }

    /** A printable description of the failure and the distinct causes below it. */
    public static String cause(final Throwable failure) {
        final Map<Throwable, Boolean> seen = new IdentityHashMap<>();
        final StringBuilder reason = new StringBuilder(printable(failure.toString()));
        seen.put(failure, true);
        for (Throwable cause = failure.getCause(); cause != null && seen.put(cause, true) == null;
             cause = cause.getCause()) {
            reason.append("; ").append(printable(cause.toString()));
        }
        return reason.toString();
    }

    private static Throwable printableTrace(final Throwable source, final Map<Throwable, Throwable> seen) {
        final Throwable existing = seen.get(source);
        if (existing != null) {
            return existing;
        }
        final Throwable copy = new RuntimeException(printable(source.toString()));
        seen.put(source, copy);
        copy.setStackTrace(source.getStackTrace());
        final Throwable cause = source.getCause();
        if (cause != null) {
            copy.initCause(printableTrace(cause, seen));
        }
        for (final Throwable suppressed : source.getSuppressed()) {
            copy.addSuppressed(printableTrace(suppressed, seen));
        }
        return copy;
    }
}
