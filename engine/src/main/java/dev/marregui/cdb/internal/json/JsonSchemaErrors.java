package dev.marregui.cdb.internal.json;

import java.util.Arrays;

/**
 * The rules one document breaks, gathered as the text of a JSON array: an object with the {@code path} and the
 * {@code rule} for each, in the order they were found. A validator that is given one goes on after a broken rule
 * until {@link #isFull}. Reused from document to document.
 */
public final class JsonSchemaErrors {

    /** The most entries one document gets: more than a person reads, and enough to see what is wrong with it. */
    public static final int MAX = 100;
    /**
     * No entry is added to a text of this many characters. Each entry has its whole path, whose names can be as long
     * as the document, so their number alone bounds no memory. 100 entries with paths of 100 characters fit.
     */
    public static final int MAX_CHARS = 16 << 10;

    private static final int INITIAL_DEPTH = 16;

    private int count;
    private int depth;
    // a step into a member is the span of its name, quotes included; a step into an array is an index and end -1
    private int[] ends = new int[INITIAL_DEPTH];
    private int[] starts = new int[INITIAL_DEPTH];
    private final StringBuilder text = new StringBuilder();

    /** The array, valid until this object is used for the next document. */
    public CharSequence text() {
        return text;
    }

    void add(final String path, final String rule) {
        if (isFull()) {
            return;
        }
        text.append(count++ == 0 ? "[{\"path\":" : ",{\"path\":");
        Json.appendQuoted(text, path);
        text.append(",\"rule\":");
        Json.appendQuoted(text, rule);
        text.append('}');
    }

    /** Adds {@code rule} at the value the validator stands on. */
    void add(final JsonInput input, final String rule) {
        add(path(input).toString(), rule);
    }

    /** Adds the required member {@code name}, which the object the validator stands on lacks. */
    void addMissing(final JsonInput input, final String name) {
        add(path(input).append('/').append(JsonSchema.pointerStep(name)).toString(), "required");
    }

    void begin() {
        count = 0;
        depth = 0;
        text.setLength(0);
    }

    void end() {
        text.append(count == 0 ? "[]" : "]");
    }

    void enterElement(final int index) {
        enter(index, -1);
    }

    void enterMember(final int nameFrom, final int nameTo) {
        enter(nameFrom, nameTo);
    }

    /** Whether the document gets no more entries: it has {@link #MAX} of them, or {@link #MAX_CHARS} characters. */
    boolean isFull() {
        return count == MAX || text.length() >= MAX_CHARS;
    }

    void leave() {
        depth--;
    }

    private void enter(final int start, final int end) {
        if (depth == starts.length) {
            starts = Arrays.copyOf(starts, JsonNameScope.grow(starts.length, depth + 1));
            ends = Arrays.copyOf(ends, starts.length);
        }
        starts[depth] = start;
        ends[depth++] = end;
    }

    private StringBuilder path(final JsonInput input) {
        final StringBuilder path = new StringBuilder("$");
        for (int d = 0; d < depth; d++) {
            path.append('/');
            if (ends[d] < 0) {
                path.append(starts[d]);
            } else {
                path.append(JsonSchema.pointerStep(input.string(starts[d], ends[d])));
            }
        }
        return path;
    }
}
