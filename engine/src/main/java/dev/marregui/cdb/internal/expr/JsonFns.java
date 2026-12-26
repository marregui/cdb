package dev.marregui.cdb.internal.expr;

import java.nio.charset.StandardCharsets;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonContainment;
import dev.marregui.cdb.internal.json.JsonEdit;
import dev.marregui.cdb.internal.json.JsonEvaluator;
import dev.marregui.cdb.internal.json.JsonLookup;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.json.JsonPredicate;
import dev.marregui.cdb.internal.json.JsonProjection;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.json.JsonSchemaErrors;
import dev.marregui.cdb.internal.json.JsonValue;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The JSON functions, over any text read as JSON: {@code json_extract(text, path)} and {@code text ->> key} give
 * VARCHAR, a string value's decoded contents or any other value's JSON text as the document holds it, NULL for JSON
 * {@code null}; {@code text -> key} gives the value's JSON text as JSON; {@code json_exists(text, path)} is true when
 * the path names a value, {@code null} included. A path that names nothing, NULL and a text that is not one JSON
 * text give NULL (false for {@code json_exists}). These lookups scan the bytes in place, stopping at the value; a
 * text that is not of type JSON is first checked whole, as a JSON value was checked when it was made.
 * {@code json_any} and {@code json_all} test array elements, {@code json_filter} keeps those that match. The tests give
 * false, and the filter NULL, for NULL, non-arrays and malformed text.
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
        final JsonPath path = step(args.get(1));
        if (path == null) {
            throw new CdbException("argument must be a text or integer constant [function=" + function + ']', -1);
        }
        return compile(args.get(0), path, asText ? Result.TEXT : Result.JSON, type, nowMicros);
    }

    // the path of an arrow's right side, null when it is no text or integer constant
    private static JsonPath step(final Bound key) {
        return switch (key) {
            case Bound.Constant(final Long index, final CdbType _) -> JsonPath.element(index);
            case Bound.Constant(final String name, final CdbType _) -> JsonPath.member(name);
            default -> null;
        };
    }

    /** {@code CAST(text AS JSON)}: each value checked as one JSON text, else an error. */
    static void castInto(final Vector in, final Vector out, final int n, final Json json, final StringBuilder sink) {
        out.clear();
        for (int i = 0; i < n; i++) {
            if (in.isNull(i)) {
                out.setNull(i);
                continue;
            }
            byte[] a = in.type.isText() ? in.utf8(i) : null;
            int from = a == null ? 0 : in.utf8Start(i);
            int to = a == null ? 0 : from + in.utf8Length(i);
            if (a == null) {
                if (in.type.isArray()) {
                    sink.setLength(0);
                    ArrayFns.append(sink, in, i, true);
                    a = sink.toString().getBytes(StandardCharsets.UTF_8);
                } else {
                    a = Cast.asText(in, i, sink).getBytes(StandardCharsets.UTF_8);
                }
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

    /** {@code json_any} or {@code json_all}: the array, the lambda, then the columns of the row the lambda reads. */
    static VectorFn quantify(final List<Bound> args, final boolean all, final long nowMicros) {
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        final LambdaRow row = new LambdaRow(args, nowMicros);
        final Utf8Span array = new Utf8Span();
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            row.open(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final boolean present = array.of(in, i);
                if (present) {
                    row.at(i);
                }
                out.setBoolean(i, present && row.evaluator.test(array.bytes, array.from, array.to, all));
            }
            return out;
        };
    }

    /** {@code json_filter}, with the arguments of {@link #quantify}: NULL for NULL, a non-array and malformed text. */
    static VectorFn filter(final List<Bound> args, final long nowMicros) {
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        final LambdaRow row = new LambdaRow(args, nowMicros);
        final Utf8Span array = new Utf8Span();
        final Vector out = Vector.of(CdbType.JSON, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            row.open(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                if (!array.of(in, i)) {
                    out.setNull(i);
                    continue;
                }
                row.at(i);
                if (row.evaluator.filter(array.bytes, array.from, array.to)) {
                    out.setText(i, row.evaluator.kept(), 0, row.evaluator.keptLength());
                } else {
                    out.setNull(i);
                }
            }
            return out;
        };
    }

    /** {@code json_set(doc, path, value)}, or {@code json_remove(doc, path)} when there is no value. */
    static VectorFn edit(final List<Bound> args, final String function, final long nowMicros) {
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        final JsonEdit edit = new JsonEdit(Functions.constantText(args.get(1), function));
        final VectorFn value = args.size() == 3 ? Functions.compile(args.get(2), nowMicros) : null;
        final boolean checked = args.getFirst().type() == CdbType.JSON;
        final Json json = new Json();
        final Utf8Span document = new Utf8Span();
        final StringBuilder text = new StringBuilder();
        final Vector out = Vector.of(CdbType.JSON, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            final Vector values = value == null ? null : value.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                if (!document.of(in, i)) {
                    out.setNull(i);
                    continue;
                }
                if (!checked && json.invalidAt(document.bytes, document.from, document.to) != Json.VALID) {
                    throw new CdbException("cannot edit malformed JSON [function=" + function + ']', -1);
                }
                if (values == null) {
                    edit.remove(document.bytes, document.from, document.to);
                } else {
                    text.setLength(0);
                    appendValue(text, values, i);
                    edit.set(document.bytes, document.from, document.to,
                            text.toString().getBytes(StandardCharsets.UTF_8));
                }
                out.setText(i, edit.bytes(), 0, edit.length());
            }
            return out;
        };
    }

    /**
     * {@code json_project(doc, from, to)}, or {@code json_project(doc, mappings)} with the mappings a JSON array per
     * row: NULL for a NULL or non-object document and for mappings that are NULL or JSON {@code null}.
     */
    static VectorFn project(final List<Bound> args, final long nowMicros) {
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        final JsonProjection projection = new JsonProjection();
        final VectorFn mapping;
        if (args.size() == 3) {
            projection.add(Functions.constantText(args.get(1), "json_project"),
                    Functions.constantText(args.get(2), "json_project"));
            mapping = null;
        } else {
            mapping = Functions.compile(args.get(1), nowMicros);
        }
        final boolean checked = args.getFirst().type() == CdbType.JSON;
        final Json json = new Json();
        final Utf8Span document = new Utf8Span();
        final Utf8Span mappings = new Utf8Span();
        final Vector out = Vector.of(CdbType.JSON, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            final Vector maps = mapping == null ? null : mapping.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                if (!document.of(in, i) || maps != null && !mappings.of(maps, i)
                        || !checked && json.invalidAt(document.bytes, document.from, document.to) != Json.VALID) {
                    out.setNull(i);
                    continue;
                }
                if (maps != null && !projection.map(mappings.bytes, mappings.from, mappings.to)) {
                    out.setNull(i);
                    continue;
                }
                if (projection.project(document.bytes, document.from, document.to)) {
                    out.setText(i, projection.bytes(), 0, projection.length());
                } else {
                    out.setNull(i);
                }
            }
            return out;
        };
    }

    /** {@code json_contains(doc, part)}: false for NULL on either side and for a malformed document. */
    static VectorFn contains(final List<Bound> args, final long nowMicros) {
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        final VectorFn part = Functions.compile(args.getLast(), nowMicros);
        final boolean checked = args.getFirst().type() == CdbType.JSON;
        final JsonContainment containment = new JsonContainment();
        final Json json = new Json();
        final Utf8Span document = new Utf8Span();
        final Utf8Span wanted = new Utf8Span();
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            final Vector parts = part.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                out.setBoolean(i, document.of(in, i) && wanted.of(parts, i)
                        && (checked || json.invalidAt(document.bytes, document.from, document.to) == Json.VALID)
                        && containment.contains(document.bytes, document.from, document.to, wanted.bytes, wanted.from,
                                wanted.to));
            }
            return out;
        };
    }

    /** {@code json_schema_errors(doc, schema)}: the rules the document breaks, none for a document a write takes. */
    static VectorFn schemaErrors(final List<Bound> args, final long nowMicros) {
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        final JsonSchema schema = JsonSchema.compile(Functions.constantText(args.getLast(), "json_schema_errors"));
        final boolean checked = args.getFirst().type() == CdbType.JSON;
        final Json json = new Json();
        final JsonSchemaErrors errors = new JsonSchemaErrors();
        final Utf8Span document = new Utf8Span();
        final Vector out = Vector.of(CdbType.JSON, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                if (!document.of(in, i)) {
                    out.setNull(i);
                    continue;
                }
                if (!checked && json.invalidAt(document.bytes, document.from, document.to) != Json.VALID) {
                    throw new CdbException("cannot check malformed JSON [function=json_schema_errors]", -1);
                }
                schema.errors(json, document.bytes, document.from, document.to, errors);
                out.setText(i, errors.text().toString());
            }
            return out;
        };
    }

    /** A SQL value as the JSON value it compares as; NULL stays NULL. */
    static VectorFn scalar(final Bound arg, final long nowMicros) {
        final VectorFn source = Functions.compile(arg, nowMicros);
        final StringBuilder text = new StringBuilder();
        final Vector out = Vector.of(CdbType.JSON, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                if (in.isNull(i)) {
                    out.setNull(i);
                } else {
                    text.setLength(0);
                    appendValue(text, in, i);
                    out.setText(i, text.toString());
                }
            }
            return out;
        };
    }

    /** Sets {@code value} to row {@code i} of {@code in}; NULL is absent, and a TIMESTAMP never gets here. */
    static void load(final JsonValue value, final Vector in, final int i, final Utf8Span text, final Json json) {
        if (in.isNull(i)) {
            value.setAbsent();
            return;
        }
        switch (in.type) {
            case LONG -> value.setLong(in.getLong(i));
            case DOUBLE -> value.setDouble(in.getDouble(i));
            case BOOLEAN -> value.setBoolean(in.getBoolean(i));
            case SYMBOL, VARCHAR -> {
                text.of(in, i);
                value.setText(text.bytes, text.from, text.to);
            }
            case JSON -> {
                text.of(in, i);
                value.read(json, text.bytes, text.from, text.to);
            }
            case UUID -> {
                final byte[] utf8 = Uuids.text(in.uuidHigh(i), in.uuidLow(i)).getBytes(StandardCharsets.UTF_8);
                value.setText(utf8, 0, utf8.length);
            }
            case DOUBLE_ARRAY, LONG_ARRAY -> {
                final StringBuilder document = new StringBuilder();
                ArrayFns.append(document, in, i, true);
                final byte[] utf8 = document.toString().getBytes(StandardCharsets.UTF_8);
                value.read(json, utf8, 0, utf8.length);
            }
            case TIMESTAMP, TIMESTAMP_NS -> throw new CdbException(
                    "cannot compare a timestamp with JSON [type=" + in.type + ']', -1);
            case BINARY -> throw noJson(in.type);
        }
    }

    /** Inspects a complete document. Malformed input, and non-arrays for length, yield SQL NULL. */
    static VectorFn inspect(final Bound arg, final CdbType type, final long nowMicros) {
        final VectorFn source = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        final Json json = new Json();
        return page -> {
            final Vector in = source.eval(page);
            out.clear();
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

    /** The text {@code "name":value} of an object's member, the value as {@code json_object} writes it. */
    static VectorFn member(final List<Bound> args, final long nowMicros) {
        final VectorFn name = Functions.compile(args.getFirst(), nowMicros);
        final VectorFn value = Functions.compile(args.getLast(), nowMicros);
        final StringBuilder text = new StringBuilder();
        final Vector out = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        return page -> {
            final Vector names = name.eval(page);
            final Vector values = value.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                text.setLength(0);
                appendName(text, names, i, "json_object_agg");
                appendValue(text, values, i);
                out.setText(i, text.toString());
            }
            return out;
        };
    }

    /**
     * Builds a JSON document from SQL values, writing SQL NULL values and infinite doubles as JSON null; an object
     * with {@code absentOnNull} leaves a member out whose value is SQL NULL.
     */
    static VectorFn construct(
            final List<Bound> args,
            final boolean object,
            final boolean absentOnNull,
            final long nowMicros
    ) {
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
            out.clear();
            for (int i = 0; i < page.size; i++) {
                document.setLength(0);
                document.append(object ? '{' : '[');
                for (int j = 0; j < inputs.length; j++) {
                    final int before = document.length();
                    if (before > 1) {
                        document.append(',');
                    }
                    if (object) {
                        appendName(document, inputs[j++], i, "json_object");
                        if (absentOnNull && inputs[j].isNull(i)) {
                            document.setLength(before);
                            continue;
                        }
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

    private static void appendName(
            final StringBuilder document,
            final Vector names,
            final int row,
            final String function
    ) {
        final String name = names.textAt(row);
        if (name == null) {
            throw new CdbException("cannot use a NULL key [function=" + function + ']', -1);
        }
        Json.appendQuoted(document, name);
        document.append(':');
    }

    static void appendValue(final StringBuilder document, final Vector input, final int row) {
        // JSON has no infinity; NaN is already SQL NULL
        if (input.isNull(row) || input.type == CdbType.DOUBLE && Double.isInfinite(input.getDouble(row))) {
            document.append("null");
            return;
        }
        switch (input.type) {
            case VARCHAR, SYMBOL -> Json.appendQuoted(document, input.textAt(row));
            case TIMESTAMP, TIMESTAMP_NS, UUID -> {
                document.append('"');
                Cast.appendText(document, input, row);
                document.append('"');
            }
            case JSON, LONG, DOUBLE, BOOLEAN -> Cast.appendText(document, input, row);
            case DOUBLE_ARRAY, LONG_ARRAY -> ArrayFns.append(document, input, row, true);
            case BINARY -> throw noJson(input.type);
        }
    }

    // the planner refuses BINARY where JSON is made of a value, so a call that gets here is a planner defect
    private static IllegalStateException noJson(final CdbType type) {
        return new IllegalStateException("cannot write a value as JSON [type=" + type + ']');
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
        if (text instanceof Bound.Call(final String inner, final List<Bound> args, final CdbType _)
                && "->".equals(inner) && args.size() == 2 && step(args.getLast()) instanceof final JsonPath first) {
            // doc -> 'a' ->> 'b' is one lookup of both steps: the value between them is not copied out
            return compile(args.getFirst(), first.then(path), result, type, nowMicros);
        }
        final VectorFn source = Functions.compile(text, nowMicros);
        final CdbType produced = switch (result) {
            case TEXT -> CdbType.VARCHAR;
            case JSON -> CdbType.JSON;
            case EXISTS -> CdbType.BOOLEAN;
        };
        final Vector out = Vector.of(produced, Page.CAPACITY);
        final Json json = new Json();
        final JsonLookup lookup = new JsonLookup(path, result == Result.TEXT);
        final boolean checked = text.type() == CdbType.JSON;
        return Cast.exact(page -> {
            final Vector in = source.eval(page);
            out.clear();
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
                if (result == Result.EXISTS) {
                    out.setBoolean(i, readable && json.find(a, from, to, path) != Json.ABSENT);
                } else if (readable && lookup.find(a, from, to)) {
                    out.setText(i, lookup.bytes(), lookup.start(), lookup.length());
                } else {
                    out.setNull(i);
                }
            }
            return out;
        }, produced, type);
    }

    /** A lambda and the columns of the row it reads. */
    private static final class LambdaRow {

        private final VectorFn[] columns;
        private final JsonEvaluator evaluator;
        private final Vector[] inputs;
        private final Utf8Span text = new Utf8Span();

        private LambdaRow(final List<Bound> args, final long nowMicros) {
            if (!(args.get(1) instanceof Bound.Constant(final JsonPredicate predicate, final CdbType _))) {
                throw new CdbException("cannot compile a JSON array function without a lambda", -1);
            }
            columns = new VectorFn[args.size() - 2];
            for (int j = 0; j < columns.length; j++) {
                columns[j] = Functions.compile(args.get(2 + j), nowMicros);
            }
            evaluator = new JsonEvaluator(predicate, columns.length, QueryMemory::checkCancelled);
            inputs = new Vector[columns.length];
        }

        private void open(final Page page) {
            for (int j = 0; j < columns.length; j++) {
                inputs[j] = columns[j].eval(page);
            }
        }

        private void at(final int i) {
            for (int j = 0; j < inputs.length; j++) {
                load(evaluator.column(j), inputs[j], i, text, evaluator.json());
            }
        }
    }

    private enum Result {
        TEXT,
        JSON,
        EXISTS
    }
}
