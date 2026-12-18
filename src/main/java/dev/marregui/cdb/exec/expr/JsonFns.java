package dev.marregui.cdb.exec.expr;

import java.nio.charset.StandardCharsets;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.exec.Page;
import dev.marregui.cdb.exec.Vector;
import dev.marregui.cdb.json.Json;
import dev.marregui.cdb.json.JsonPath;
import dev.marregui.cdb.json.JsonPredicate;
import dev.marregui.cdb.plan.Bound;

/**
 * The JSON functions, over any text read as JSON: {@code json_extract(text, path)} and {@code text ->> key} give
 * VARCHAR, a string value's decoded contents or any other value's JSON text as the document holds it, NULL for JSON
 * {@code null}; {@code text -> key} gives the value's JSON text as JSON; {@code json_exists(text, path)} is true when
 * the path names a value, {@code null} included. A path that names nothing, NULL and a text that is not one JSON
 * text give NULL (false for {@code json_exists}). These lookups scan the bytes in place, stopping at the value; a
 * text that is not of type JSON is first checked whole, as a JSON value was checked when it was made.
 * {@code json_any} and {@code json_all} test array elements. Both give false for NULL, non-arrays and malformed text.
 */
final class JsonFns {

    private JsonFns() {
    }

    /** A multi-step lookup as decoded text or JSON. */
    static VectorFn extract(
            final List<Bound> args,
            final String function,
            final CdbType type,
            final long nowMicros
    ) {
        final Result result = "json_extract_json".equals(function) ? Result.JSON : Result.TEXT;
        return compile(args.getFirst(), path(args.getLast(), function), result, type, nowMicros);
    }

    /** {@code json_exists(text, path)}. */
    static VectorFn exists(final List<Bound> args, final CdbType type, final long nowMicros) {
        return compile(args.get(0), path(args.get(1), "json_exists"), Result.EXISTS, type, nowMicros);
    }

    /** {@code text -> key} (JSON) or {@code text ->> key} (VARCHAR): a member's name or an element's index. */
    static VectorFn field(
            final List<Bound> args,
            final boolean asText,
            final CdbType type,
            final long nowMicros
    ) {
        final String function = asText ? "->>" : "->";
        final JsonPath path = switch (args.get(1)) {
            case Bound.Constant(final Long index, final CdbType _) -> JsonPath.element(index);
            case Bound.Constant(final String name, final CdbType _) -> JsonPath.member(name);
            default -> throw new CdbException("argument must be a text or integer constant [function=" + function
                    + ']', -1);
        };
        return compile(args.get(0), path, asText ? Result.TEXT : Result.JSON, type, nowMicros);
    }

    /** {@code CAST(text AS JSON)}: each value checked as one JSON text, else an error. */
    static void castInto(final Vector in, final Vector out, final int n, final Json json, final StringBuilder sink) {
        for (int i = 0; i < n; i++) {
            if (in.isNull(i)) {
                out.setNull(i);
                continue;
            }
            byte[] a = in.type.isText() ? in.utf8(i) : null;
            int from = a == null ? 0 : in.utf8Start(i);
            int to = a == null ? 0 : from + in.utf8Length(i);
            if (a == null) {
                a = Cast.asText(in, i, sink).getBytes(StandardCharsets.UTF_8);
                to = a.length;
                from = 0;
            }
            final int invalidAt = json.invalidAt(a, from, to);
            if (invalidAt != Json.VALID) {
                throw new CdbException("cannot cast value to JSON [type=" + in.type + ", at=" + (invalidAt - from)
                        + ']', -1);
            }
            out.setText(i, a, from, to - from);
        }
    }

    /** Tests an entire valid array, leaving unknown element predicates unmatched. */
    static VectorFn quantify(final List<Bound> args, final boolean all, final long nowMicros) {
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        if (!(args.getLast() instanceof Bound.Constant(final JsonPredicate predicate, final CdbType _))) {
            throw new CdbException("cannot compile JSON quantifier without a predicate", -1);
        }
        final Json json = new Json();
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            final int size = page.size;
            for (int i = 0; i < size; i++) {
                byte[] bytes = in.utf8(i);
                final int from = bytes == null ? 0 : in.utf8Start(i);
                int to = bytes == null ? 0 : from + in.utf8Length(i);
                if (bytes == null && !in.isNull(i)) {
                    bytes = in.textAt(i).getBytes(StandardCharsets.UTF_8);
                    to = bytes.length;
                }
                out.setBoolean(i, bytes != null && predicate.testArray(json, bytes, from, to, all));
            }
            return out;
        };
    }

    /** Inspects a complete document. Malformed input, and non-arrays for length, yield SQL NULL. */
    static VectorFn inspect(final Bound arg, final CdbType type, final long nowMicros) {
        final VectorFn source = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        final Json json = new Json();
        return page -> {
            final Vector in = source.eval(page);
            for (int i = 0; i < page.size; i++) {
                if (in.isNull(i)) {
                    out.setNull(i);
                    continue;
                }
                byte[] bytes = in.utf8(i);
                final int from = bytes == null ? 0 : in.utf8Start(i);
                final int to;
                if (bytes == null) {
                    bytes = in.textAt(i).getBytes(StandardCharsets.UTF_8);
                    to = bytes.length;
                } else {
                    to = from + in.utf8Length(i);
                }
                if (type == CdbType.LONG) {
                    final int length = json.arrayLength(bytes, from, to);
                    out.setLong(i, length < 0 ? Vector.NULL_LONG : length);
                } else {
                    out.setText(i, json.typeOf(bytes, from, to));
                }
            }
            return out;
        };
    }

    /** Builds a JSON document from SQL values, writing SQL NULL values and infinite doubles as JSON null. */
    static VectorFn construct(final List<Bound> args, final boolean object, final long nowMicros) {
        final VectorFn[] sources = new VectorFn[args.size()];
        final Vector[] inputs = new Vector[sources.length];
        for (int j = 0; j < sources.length; j++) {
            sources[j] = Functions.compile(args.get(j), nowMicros);
        }
        final Vector out = Vector.of(CdbType.JSON, Page.CAPACITY);
        final StringBuilder document = new StringBuilder();
        final Json json = new Json();
        return page -> {
            for (int j = 0; j < sources.length; j++) {
                inputs[j] = sources[j].eval(page);
            }
            for (int i = 0; i < page.size; i++) {
                document.setLength(0);
                document.append(object ? '{' : '[');
                for (int j = 0; j < inputs.length; j++) {
                    if (j > 0) {
                        document.append(',');
                    }
                    if (object) {
                        final String key = inputs[j++].textAt(i);
                        if (key == null) {
                            throw new CdbException("cannot use a NULL key [function=json_object]", -1);
                        }
                        Json.appendQuoted(document, key);
                        document.append(':');
                    }
                    appendValue(document, inputs[j], i);
                }
                document.append(object ? '}' : ']');
                final byte[] bytes = document.toString().getBytes(StandardCharsets.UTF_8);
                final int invalid = json.invalidAt(bytes, 0, bytes.length);
                if (invalid != Json.VALID) {
                    throw new CdbException("cannot construct JSON [function=" + (object ? "json_object" : "json_array")
                            + ", at=" + invalid + ']', -1);
                }
                out.setText(i, bytes, 0, bytes.length);
            }
            return out;
        };
    }

    private static void appendValue(final StringBuilder document, final Vector input, final int row) {
        // JSON has no infinity; NaN is already SQL NULL
        if (input.isNull(row) || input.type == CdbType.DOUBLE && Double.isInfinite(input.getDouble(row))) {
            document.append("null");
            return;
        }
        switch (input.type) {
            case VARCHAR, SYMBOL -> Json.appendQuoted(document, input.textAt(row));
            case TIMESTAMP -> {
                document.append('"');
                Cast.appendText(document, input, row);
                document.append('"');
            }
            case JSON, LONG, DOUBLE, BOOLEAN -> Cast.appendText(document, input, row);
        }
    }

    private static JsonPath path(final Bound arg, final String function) {
        return JsonPath.parse(Functions.constantText(arg, function));
    }

    private static VectorFn compile(
            final Bound text,
            final JsonPath path,
            final Result result,
            final CdbType type,
            final long nowMicros
    ) {
        final VectorFn source = Functions.compile(text, nowMicros);
        final CdbType produced = switch (result) {
            case TEXT -> CdbType.VARCHAR;
            case JSON -> CdbType.JSON;
            case EXISTS -> CdbType.BOOLEAN;
        };
        final Vector out = Vector.of(produced, Page.CAPACITY);
        final Json json = new Json();
        final boolean checked = text.type() == CdbType.JSON;
        return Cast.exact(page -> {
            final Vector in = source.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                byte[] a = in.utf8(i);
                final int from = a == null ? 0 : in.utf8Start(i);
                int to = a == null ? 0 : from + in.utf8Length(i);
                if (a == null && !in.isNull(i)) {
                    // a SYMBOL held as its dictionary key
                    a = in.textAt(i).getBytes(StandardCharsets.UTF_8);
                    to = a.length;
                }
                final boolean readable = a != null && (checked || json.invalidAt(a, from, to) == Json.VALID);
                final long span = readable ? json.find(a, from, to, path) : Json.ABSENT;
                if (result == Result.EXISTS) {
                    out.setBoolean(i, span != Json.ABSENT);
                } else if (span == Json.ABSENT || result == Result.TEXT && Json.isNull(a, Json.start(span))) {
                    out.setNull(i);
                } else {
                    put(out, i, a, Json.start(span), Json.end(span), result, json);
                }
            }
            return out;
        }, produced, type);
    }

    private static void put(
            final Vector out,
            final int i,
            final byte[] a,
            final int start,
            final int end,
            final Result result,
            final Json json
    ) {
        if (result == Result.JSON || !Json.isString(a, start)) {
            out.setText(i, a, start, end - start);
            return;
        }
        final int n = json.unescape(a, start + 1, end - 1);
        if (n == Json.RAW) {
            out.setText(i, a, start + 1, end - start - 2);
        } else {
            out.setText(i, json.buffer(), 0, n);
        }
    }

    private enum Result {
        TEXT,
        JSON,
        EXISTS
    }
}
