package dev.marregui.cdb.internal.store.files;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

/**
 * The {@code _view} file of a materialised view's table folder: what the view has yet to store, as of the last
 * checkpoint of a table it reads. One {@code key=value} per line, {@code format} first, then {@code own} (the spans of
 * the view's own time), {@code refreshed=<micros>,<nanos>} (the last refresh's time and how long it took),
 * {@code invalid=<kind>:<Base64 of the reason>} when it cannot be refreshed, with an empty kind when it can and its
 * result is not stored, and per table it reads one
 * {@code input=<table>:<reflected transaction>:<last transaction read>:<spans written>:<spans whose rows are gone>}
 * followed by a {@code change=<table>:<transaction>:<gone|back>:<spans>} for each change of what is gone that the
 * table's checkpoint does not hold yet. {@code end=} is the last line: a file without it was cut, and is refused.
 * Spans are {@code <from>,<to>} in microseconds, separated by {@code ;}. Unknown keys and formats are refused, not
 * skipped. A view without the file has stored nothing yet.
 *
 * <p>An empty file {@code _view.missed} beside it says that commits came while an open could not read {@code _view},
 * which was left as it was and lacks them: it is not the view's state any more, whoever can read it later.
 */
public final class ViewFiles {

    public static final String VIEW = "_view";
    private static final String BACK = "back";
    private static final int FORMAT = 1;
    private static final String GONE = "gone";
    private static final String MISSED = "_view.missed";

    private ViewFiles() {
    }

    /** Says that the state file in {@code dir} is the view's state again, durable once this returns. */
    public static void clearMissed(final Path dir) throws IOException {
        StoreFiles.delete(dir.resolve(MISSED));
        StoreFiles.forceFolder(dir);
    }

    public static Stored decode(final String text, final String source) {
        TimeSpans own = null;
        long refreshedMicros = 0L;
        long refreshedNanos = 0L;
        String invalidity = null;
        String reason = null;
        boolean ended = false;
        int format = 0;
        final Map<String, Input> inputs = new LinkedHashMap<>();
        try {
            for (final String line : text.split("\n")) {
                final int eq = line.indexOf('=');
                if (eq < 0 || ended) {
                    throw corrupt(source, line);
                }
                final String value = line.substring(eq + 1);
                switch (line.substring(0, eq)) {
                    case "format" -> {
                        format = Integer.parseInt(value);
                        if (format != FORMAT) {
                            throw new CdbException("refuse view state of unknown format [file=" + source + ", format="
                                    + value + ", supported=" + FORMAT + ']', -1);
                        }
                    }
                    case "own" -> own = spans(value, source, line);
                    case "refreshed" -> {
                        final String[] parts = fields(value, ",", 2, source, line);
                        refreshedMicros = Long.parseLong(parts[0]);
                        refreshedNanos = Long.parseLong(parts[1]);
                    }
                    case "invalid" -> {
                        final String[] parts = fields(value, ":", 2, source, line);
                        invalidity = parts[0].isEmpty() ? null : parts[0];
                        reason = new String(Base64.getDecoder().decode(parts[1]), StandardCharsets.UTF_8);
                    }
                    case "input" -> {
                        final String[] parts = fields(value, ":", 5, source, line);
                        inputs.put(parts[0], new Input(Long.parseLong(parts[1]), Long.parseLong(parts[2]),
                                spans(parts[3], source, line), spans(parts[4], source, line), new ArrayList<>()));
                    }
                    case "change" -> {
                        final String[] parts = fields(value, ":", 4, source, line);
                        final Input input = inputs.get(parts[0]);
                        if (input == null || !parts[2].equals(BACK) && !parts[2].equals(GONE)) {
                            throw corrupt(source, line);
                        }
                        input.changes().add(new Change(Long.parseLong(parts[1]), parts[2].equals(BACK),
                                spans(parts[3], source, line)));
                    }
                    case "end" -> ended = true;
                    default -> throw corrupt(source, line);
                }
            }
        } catch (final IllegalArgumentException e) {
            throw new CdbException("cannot read view state [file=" + source + ']', e);
        }
        if (format == 0 || own == null || !ended) {
            throw new CdbException("cannot read view state [file=" + source + ", missing=format|own|end]", -1);
        }
        return new Stored(own, inputs, refreshedMicros, refreshedNanos, invalidity, reason);
    }

    public static String encode(final Stored stored) {
        final StringBuilder sb = new StringBuilder(256);
        sb.append("format=").append(FORMAT).append("\nown=");
        append(sb, stored.own());
        sb.append("\nrefreshed=").append(stored.lastRefreshMicros()).append(',').append(stored.lastRefreshNanos())
                .append('\n');
        if (stored.reasonOrNull() != null) {
            sb.append("invalid=").append(stored.invalidityOrNull() == null ? "" : stored.invalidityOrNull())
                    .append(':').append(Base64.getEncoder()
                            .encodeToString(stored.reasonOrNull().getBytes(StandardCharsets.UTF_8))).append('\n');
        }
        stored.inputs().forEach((table, input) -> {
            sb.append("input=").append(table).append(':').append(input.reflectedTxn()).append(':')
                    .append(input.readTxn()).append(':');
            append(sb, input.written());
            sb.append(':');
            append(sb, input.removed());
            sb.append('\n');
            for (final Change change : input.changes()) {
                sb.append("change=").append(table).append(':').append(change.txn()).append(':')
                        .append(change.back() ? BACK : GONE).append(':');
                append(sb, change.spans());
                sb.append('\n');
            }
        });
        return sb.append("end=\n").toString();
    }

    /** Whether the state file in {@code dir} lacks commits that came while it could not be read. */
    public static boolean isMissed(final Path dir) throws IOException {
        return StoreFiles.readTextIfPresent(dir.resolve(MISSED)) != null;
    }

    /** Says that the state file in {@code dir}, left as it is, lacks commits; durable once this returns. */
    public static void markMissed(final Path dir) throws IOException {
        final IOException failedForce = StoreFiles.replaceText(dir.resolve(MISSED), "");
        if (failedForce != null) {
            throw failedForce;
        }
    }

    /** The text of the state file in {@code dir}, null when there is none. */
    public static String read(final Path dir) throws IOException {
        return StoreFiles.readTextIfPresent(dir.resolve(VIEW));
    }

    /** Replaces the state file in {@code dir} by {@code text}, durable once this returns. */
    public static void write(final Path dir, final String text) throws IOException {
        final IOException failedForce = StoreFiles.replaceText(dir.resolve(VIEW), text);
        if (failedForce != null) {
            throw failedForce;
        }
    }

    private static void append(final StringBuilder sb, final TimeSpans spans) {
        final long[] from = spans.fromMicros();
        for (int i = 0; i < from.length; i++) {
            sb.append(i == 0 ? "" : ";").append(from[i]).append(',').append(spans.toMicros()[i]);
        }
    }

    private static CdbException corrupt(final String source, final String line) {
        return new CdbException("cannot read view state line [file=" + source + ", line=" + line + ']', -1);
    }

    private static String[] fields(final String value, final String separator, final int count, final String source,
            final String line) {
        final String[] parts = value.split(separator, -1);
        if (parts.length != count) {
            throw corrupt(source, line);
        }
        return parts;
    }

    private static TimeSpans spans(final String value, final String source, final String line) {
        if (value.isEmpty()) {
            return TimeSpans.NONE;
        }
        final String[] parts = value.split(";", -1);
        final long[] from = new long[parts.length];
        final long[] to = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            final String[] ends = fields(parts[i], ",", 2, source, line);
            from[i] = Long.parseLong(ends[0]);
            to[i] = Long.parseLong(ends[1]);
            // sorted and apart is what every operation on them relies on
            if (from[i] > to[i] || i > 0 && (to[i - 1] == Long.MAX_VALUE || from[i] <= to[i - 1] + 1L)) {
                throw corrupt(source, line);
            }
        }
        return new TimeSpans(from, to);
    }

    /** Transaction {@code txn} of the table took the rows of {@code spans} away, or brought them {@code back}. */
    public record Change(long txn, boolean back, TimeSpans spans) {
    }

    /**
     * One table the view reads: the ranges written and gone, the last transaction all stored rows reflect, and the
     * last one any of them was computed from.
     */
    public record Input(long reflectedTxn, long readTxn, TimeSpans written, TimeSpans removed, List<Change> changes) {
    }

    /**
     * What the file holds. {@code invalidityOrNull}, the kind's name, is null for a view that can be refreshed;
     * {@code reasonOrNull} says why it cannot be, or why its result is not stored, and is null for neither.
     */
    public record Stored(
            TimeSpans own,
            Map<String, Input> inputs,
            long lastRefreshMicros,
            long lastRefreshNanos,
            String invalidityOrNull,
            String reasonOrNull
    ) {
    }
}
