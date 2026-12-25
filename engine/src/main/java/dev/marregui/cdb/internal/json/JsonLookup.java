package dev.marregui.cdb.internal.json;

/**
 * One path looked up in document after document, as {@code json_extract} gives its value as text ({@code asText}) and
 * {@code json_extract_json} as JSON: a string as text is its decoded contents, any other value its JSON text as the
 * document holds it. The bytes of a value found are {@code [start(), start() + length())} of {@link #bytes()}, the
 * document's own array or a buffer of this lookup, until the next {@link #find}. Not safe for concurrent use.
 */
public final class JsonLookup {

    private final JsonPath path;
    private final boolean asText;
    private final Json json = new Json();
    private byte[] bytes;
    private int start;
    private int length;

    public JsonLookup(final JsonPath path, final boolean asText) {
        this.path = path;
        this.asText = asText;
    }

    /**
     * Looks the path up in the checked JSON text {@code a[from, to)}; false when it names nothing and, as text, when
     * the value is JSON {@code null}.
     */
    public boolean find(final byte[] a, final int from, final int to) {
        final long span = json.find(a, from, to, path);
        if (span == Json.ABSENT) {
            return false;
        }
        bytes = a;
        start = Json.start(span);
        length = Json.end(span) - start;
        if (!asText) {
            return true;
        }
        if (Json.isNull(a, start)) {
            return false;
        }
        if (Json.isString(a, start)) {
            final int decoded = json.unescape(a, start + 1, start + length - 1);
            if (decoded == Json.RAW) {
                start++;
                length -= 2;
            } else {
                bytes = json.buffer();
                start = 0;
                length = decoded;
            }
        }
        return true;
    }

    public byte[] bytes() {
        return bytes;
    }

    public int length() {
        return length;
    }

    public int start() {
        return start;
    }
}
