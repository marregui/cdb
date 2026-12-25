package dev.marregui.cdb.internal.json;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;

/** An immutable, compiled schema. Each validation owns its input scanner. */
public final class JsonSchema {

    // A conservative stack budget for compilation and validation, which can use several Java frames per level.
    // The limit counts schema applications and allows schema depth up to 64.
    private static final int MAX_SCHEMA_DEPTH = 64;
    private static final int OBJECT = 1;
    private static final int ARRAY = 1 << 1;
    private static final int STRING = 1 << 2;
    private static final int NUMBER = 1 << 3;
    private static final int INTEGER = 1 << 4;
    private static final int BOOLEAN = 1 << 5;
    private static final int NULL = 1 << 6;
    private static final Set<String> KEYWORDS = Set.of("type", "properties", "required", "additionalProperties",
            "items", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "minLength", "maxLength",
            "minItems", "maxItems", "minProperties", "maxProperties", "allOf", "anyOf", "oneOf", "not",
            "enum", "const", "title", "description", "default", "$comment", "$schema");
    private static final String DIALECT = "https://json-schema.org/draft/2020-12/schema";
    private static final Counts UNBOUNDED = new Counts(0, Integer.MAX_VALUE);
    private static final ObjectKeys NO_KEYS = new ObjectKeys(new Property[0], new byte[0][]);
    private static final Rule ANY = new Rule(true, 0, List.of(), NO_KEYS, true, null, null, List.of(),
            UNBOUNDED, UNBOUNDED, UNBOUNDED, List.of(), List.of(), List.of(), null, null, null);
    private static final Rule NEVER = new Rule(false, 0, List.of(), NO_KEYS, true, null, null, List.of(),
            UNBOUNDED, UNBOUNDED, UNBOUNDED, List.of(), List.of(), List.of(), null, null, null);

    private final Rule root;
    private final String text;

    private JsonSchema(final String text, final Rule root) {
        this.text = text;
        this.root = root;
    }

    /** Compiles the supported 2020-12 assertions. Unsupported keywords are rejected at definition time. */
    public static JsonSchema compile(final String text) {
        final int invalid = Json.invalidUtf16(text);
        if (invalid != Json.VALID) {
            throw invalidSchema("$", "unpaired surrogate", "character", invalid);
        }
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        final Json scanner = new Json();
        final String violation = scanner.schemaViolation(bytes, 0, bytes.length, null);
        if (violation != null) {
            throw new CdbException("invalid JSON schema [violation=" + violation + ']', -1);
        }
        final JsonInput input = scanner.input().of(bytes);
        final int start = input.start(0, bytes.length);
        if (input.byteAt(start) != '{') {
            throw invalidSchema("$", "expected a schema object");
        }
        return new JsonSchema(text, compile(input, start, bytes.length, "$", 0));
    }

    public String text() {
        return text;
    }

    /**
     * Compares declarations as JSON values. Object order and scalar spelling are immaterial, while array order
     * is significant. The original source remains the identity used by equals and by the persisted definition.
     */
    public boolean equivalentDefinition(final JsonSchema other) {
        if (equals(other)) {
            return true;
        }
        final byte[] leftBytes = text.getBytes(StandardCharsets.UTF_8);
        final byte[] rightBytes = other.text.getBytes(StandardCharsets.UTF_8);
        final JsonInput left = new Json().input().of(leftBytes);
        final JsonInput right = new Json().input().of(rightBytes);
        final int leftStart = left.start(0, leftBytes.length);
        final int rightStart = right.start(0, rightBytes.length);
        final ArrayDeque<ValuePair> pairs = new ArrayDeque<>();
        pairs.push(new ValuePair(new Span(leftStart, leftBytes.length), new Span(rightStart, rightBytes.length)));
        // An annotation such as default can nest beyond the assertion depth limit.
        while (!pairs.isEmpty()) {
            final ValuePair pair = pairs.pop();
            final Span a = pair.left;
            final Span b = pair.right;
            final boolean match = switch (left.byteAt(a.from)) {
                case '{' -> right.byteAt(b.from) == '{' && sameMembers(left, a, right, b, pairs);
                case '[' -> right.byteAt(b.from) == '[' && sameElements(left, a, right, b, pairs);
                default -> JsonLiteral.read(left, a.from, a.to, 0).matches(right, b.from, b.to);
            };
            if (!match) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean equals(final Object other) {
        return other instanceof JsonSchema schema && text.equals(schema.text);
    }

    @Override
    public int hashCode() {
        return text.hashCode();
    }

    @TestOnly
    public String violation(final String document) {
        final int invalid = Json.invalidUtf16(document);
        if (invalid != Json.VALID) {
            return "$: unpaired surrogate at character " + invalid;
        }
        final byte[] bytes = document.getBytes(StandardCharsets.UTF_8);
        return violation(new Json(), bytes, 0, bytes.length);
    }

    /** Uses the caller's scanner. Returns the first failing instance path and assertion, or null. */
    public String violation(final Json scanner, final byte[] bytes, final int from, final int to) {
        final String violation = scanner.schemaViolation(bytes, from, to, null);
        return violation == null ? validate(scanner, bytes, from, to, null) : violation;
    }

    /**
     * Gathers in {@code found} every rule the well-formed document breaks, by the code {@link #violation(Json, byte[],
     * int, int)} runs: its answer is the first entry. The rule is the schema's keyword; what a write refuses before it
     * reads the schema has no keyword and keeps the refusal's words.
     */
    public void errors(
            final Json scanner,
            final byte[] bytes,
            final int from,
            final int to,
            final JsonSchemaErrors found
    ) {
        found.begin();
        if (scanner.schemaViolation(bytes, from, to, found) != null) {
            found.add("$", "invalid JSON");
        }
        if (!found.isFull()) {
            validate(scanner, bytes, from, to, found);
        }
        found.end();
    }

    private String validate(
            final Json scanner,
            final byte[] bytes,
            final int from,
            final int to,
            final JsonSchemaErrors found
    ) {
        final JsonInput input = scanner.input().of(bytes);
        try {
            final int start = input.start(from, to);
            return root.validate(input, start, Json.trimEnd(bytes, start, to), "$", found);
        } finally {
            input.clear();
        }
    }

    private static boolean sameMembers(
            final JsonInput left,
            final Span a,
            final JsonInput right,
            final Span b,
            final ArrayDeque<ValuePair> pairs
    ) {
        final Map<String, Span> members = object(left, a.from, a.to, "$");
        final Map<String, Span> other = object(right, b.from, b.to, "$");
        if (members.size() != other.size()) {
            return false;
        }
        for (final Map.Entry<String, Span> entry : members.entrySet()) {
            final Span value = other.get(entry.getKey());
            if (value == null) {
                return false;
            }
            pairs.push(new ValuePair(entry.getValue(), value));
        }
        return true;
    }

    private static boolean sameElements(
            final JsonInput left,
            final Span a,
            final JsonInput right,
            final Span b,
            final ArrayDeque<ValuePair> pairs
    ) {
        int i = left.start(a.from + 1, a.to);
        int j = right.start(b.from + 1, b.to);
        while (left.byteAt(i) != ']' && right.byteAt(j) != ']') {
            final int iEnd = left.end(i, a.to);
            final int jEnd = right.end(j, b.to);
            pairs.push(new ValuePair(new Span(i, iEnd), new Span(j, jEnd)));
            i = next(left, iEnd, a.to);
            j = next(right, jEnd, b.to);
        }
        return left.byteAt(i) == ']' && right.byteAt(j) == ']';
    }

    private static Rule compile(
            final JsonInput input,
            final int from,
            final int to,
            final String path,
            final int depth
    ) {
        if (depth > MAX_SCHEMA_DEPTH) {
            throw invalidSchema(path, "schema nesting exceeds limit", "limit", MAX_SCHEMA_DEPTH);
        }
        if (input.byteAt(from) == 't') {
            return ANY;
        }
        if (input.byteAt(from) == 'f') {
            return NEVER;
        }
        final Map<String, Span> fields = object(input, from, to, path);
        for (final String keyword : fields.keySet()) {
            if (!KEYWORDS.contains(keyword)) {
                throw invalidSchema(member(path, keyword), "unsupported keyword");
            }
        }
        final String dialectPath = member(path, "$schema");
        if (fields.containsKey("$schema") && !DIALECT.equals(string(input, fields.get("$schema"), dialectPath))) {
            throw invalidSchema(dialectPath, "unsupported dialect");
        }
        for (final String annotation : List.of("title", "description", "$comment")) {
            final Span value = fields.get(annotation);
            if (value != null) {
                string(input, value, member(path, annotation));
            }
        }
        final String typePath = member(path, "type");
        final List<String> types = strings(input, fields.get("type"), typePath, true);
        int typeMask = 0;
        for (final String type : types) {
            final int bit = typeBit(type);
            if (bit == 0) {
                throw invalidSchema(typePath, "unknown type", "type", type);
            }
            typeMask |= bit;
        }
        final List<String> required = strings(input, fields.get("required"), member(path, "required"), false);
        final Map<String, Rule> properties = new LinkedHashMap<>();
        final Span props = fields.get("properties");
        if (props != null) {
            final String propertiesPath = member(path, "properties");
            for (final Map.Entry<String, Span> entry : object(input, props.from, props.to, propertiesPath).entrySet()) {
                final Span value = entry.getValue();
                properties.put(entry.getKey(),
                        compile(input, value.from, value.to, member(propertiesPath, entry.getKey()), depth + 1));
            }
        }

        final Span additional = fields.get("additionalProperties");
        final boolean allowAdditional = additional == null || input.byteAt(additional.from) != 'f';
        final Rule additionalRule = additional == null || input.byteAt(additional.from) == 't' || !allowAdditional
                ? null
                : compile(input, additional.from, additional.to, member(path, "additionalProperties"), depth + 1);
        final Span items = fields.get("items");
        final Rule itemRule = items == null ? null : compile(input, items.from, items.to, member(path, "items"),
                depth + 1);
        final List<Bound> bounds = new ArrayList<>();
        for (final String key : List.of("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum")) {
            final Span value = fields.get(key);
            if (value != null) {
                bounds.add(new Bound(key, number(input, value, member(path, key)),
                        key.equals("minimum") || key.equals("exclusiveMinimum"), key.startsWith("exclusive")));
            }
        }
        final Span negated = fields.get("not");
        final Span constant = fields.get("const");
        final Span enumeration = fields.get("enum");
        if (enumeration != null && input.byteAt(enumeration.from) != '[') {
            throw invalidSchema(member(path, "enum"), "expected an array");
        }
        final int literalDepth = MAX_SCHEMA_DEPTH - depth - 1;
        return new Rule(true, typeMask, types, keys(properties, required), allowAdditional, additionalRule, itemRule,
                List.copyOf(bounds), counts(input, fields, path, "Length"), counts(input, fields, path, "Items"),
                counts(input, fields, path, "Properties"),
                rules(input, fields.get("allOf"), member(path, "allOf"), depth),
                rules(input, fields.get("anyOf"), member(path, "anyOf"), depth),
                rules(input, fields.get("oneOf"), member(path, "oneOf"), depth),
                negated == null ? null : compile(input, negated.from, negated.to, member(path, "not"), depth + 1),
                constant == null ? null : JsonLiteral.read(input, constant.from, constant.to, literalDepth),
                enumeration == null ? null : JsonLiteral.readArray(input, enumeration.from, enumeration.to,
                        literalDepth));
    }

    private static List<Rule> rules(final JsonInput input, final Span span, final String path, final int depth) {
        if (span == null) {
            return List.of();
        }
        if (input.byteAt(span.from) != '[') {
            throw invalidSchema(path, "expected a schema array");
        }
        final List<Rule> rules = new ArrayList<>();
        int at = input.start(span.from + 1, span.to);
        while (input.byteAt(at) != ']') {
            final int end = input.end(at, span.to);
            rules.add(compile(input, at, end, path + '/' + rules.size(), depth + 1));
            at = next(input, end, span.to);
        }
        if (rules.isEmpty()) {
            throw invalidSchema(path, "expected at least one subschema");
        }
        return List.copyOf(rules);
    }

    private static Counts counts(
            final JsonInput input,
            final Map<String, Span> fields,
            final String path,
            final String unit
    ) {
        return new Counts(count(input, fields, path, "min" + unit, 0),
                count(input, fields, path, "max" + unit, Integer.MAX_VALUE));
    }

    private static int count(
            final JsonInput input,
            final Map<String, Span> fields,
            final String path,
            final String key,
            final int fallback
    ) {
        final Span span = fields.get(key);
        if (span == null) {
            return fallback;
        }
        final String field = member(path, key);
        final String reason = "expected a non-negative integer within range";
        try {
            final int value = new BigDecimal(input.text(span.from, span.to)).intValueExact();
            if (value >= 0) {
                return value;
            }
        } catch (final ArithmeticException | NumberFormatException failure) {
            throw new CdbException("invalid JSON schema [path=" + field + ", reason=" + reason + ']', failure);
        }
        throw invalidSchema(field, reason);
    }

    private static Map<String, Span> object(
            final JsonInput input,
            final int from,
            final int to,
            final String path
    ) {
        if (input.byteAt(from) != '{') {
            throw invalidSchema(path, "expected a schema object");
        }
        final Map<String, Span> members = new LinkedHashMap<>();
        int at = input.start(from + 1, to);
        while (input.byteAt(at) != '}') {
            final int keyEnd = input.end(at, to);
            final String key = input.string(at, keyEnd);
            final int valueAt = input.start(input.start(keyEnd, to) + 1, to);
            final int valueEnd = input.end(valueAt, to);
            if (members.putIfAbsent(key, new Span(valueAt, valueEnd)) != null) {
                throw invalidSchema(member(path, key), "duplicate key");
            }
            at = next(input, valueEnd, to);
        }
        return members;
    }

    private static List<String> strings(
            final JsonInput input,
            final Span span,
            final String path,
            final boolean union
    ) {
        if (span == null) {
            return List.of();
        }
        if (union && input.byteAt(span.from) == '"') {
            return List.of(string(input, span, path));
        }
        if (input.byteAt(span.from) != '[') {
            throw invalidSchema(path, "expected a string array");
        }
        final Set<String> seen = new HashSet<>();
        final List<String> values = new ArrayList<>();
        int at = input.start(span.from + 1, span.to);
        while (input.byteAt(at) != ']') {
            final int end = input.end(at, span.to);
            final String value = string(input, new Span(at, end), path);
            if (!seen.add(value)) {
                throw invalidSchema(path, "duplicate array value");
            }
            values.add(value);
            at = next(input, end, span.to);
        }
        if (union && values.isEmpty()) {
            throw invalidSchema(path, "expected at least one type");
        }
        return List.copyOf(values);
    }

    private static String string(final JsonInput input, final Span span, final String path) {
        if (input.byteAt(span.from) != '"') {
            throw invalidSchema(path, "expected a string");
        }
        return input.string(span.from, span.to);
    }

    private static JsonNumber number(final JsonInput input, final Span span, final String path) {
        if (kind(input.byteAt(span.from)) != NUMBER) {
            throw invalidSchema(path, "expected a number");
        }
        return JsonNumber.parse(input.text(span.from, span.to));
    }

    private static int next(final JsonInput input, final int end, final int to) {
        final int separator = input.start(end, to);
        return input.byteAt(separator) == ',' ? input.start(separator + 1, to) : separator;
    }

    private static int kind(final byte first) {
        return switch (first) {
            case '{' -> OBJECT;
            case '[' -> ARRAY;
            case '"' -> STRING;
            case 't', 'f' -> BOOLEAN;
            case 'n' -> NULL;
            default -> NUMBER;
        };
    }

    private static int typeBit(final String name) {
        return switch (name) {
            case "object" -> OBJECT;
            case "array" -> ARRAY;
            case "string" -> STRING;
            case "number" -> NUMBER;
            case "integer" -> INTEGER;
            case "boolean" -> BOOLEAN;
            case "null" -> NULL;
            default -> 0;
        };
    }

    private static String nameOf(final int kind) {
        return switch (kind) {
            case OBJECT -> "object";
            case ARRAY -> "array";
            case STRING -> "string";
            case BOOLEAN -> "boolean";
            case NULL -> "null";
            default -> "number";
        };
    }

    private static String member(final String path, final String key) {
        return path + '/' + pointerStep(key);
    }

    static String pointerStep(final String key) {
        return key.replace("~", "~0").replace("/", "~1");
    }

    private static CdbException invalidSchema(final String path, final String reason) {
        return new CdbException("invalid JSON schema [path=" + path + ", reason=" + reason + ']', -1);
    }

    private static CdbException invalidSchema(
            final String path,
            final String reason,
            final String key,
            final Object value
    ) {
        return new CdbException("invalid JSON schema [path=" + path + ", reason=" + reason
                + ", " + key + '=' + value + ']', -1);
    }

    private static ObjectKeys keys(final Map<String, Rule> properties, final List<String> required) {
        if (properties.isEmpty() && required.isEmpty()) {
            return NO_KEYS;
        }
        final Property[] ordered = new Property[properties.size()];
        int i = 0;
        for (final Map.Entry<String, Rule> entry : properties.entrySet()) {
            ordered[i++] = new Property(entry.getKey().getBytes(StandardCharsets.UTF_8), entry.getValue());
        }
        Arrays.sort(ordered, (a, b) -> Arrays.compareUnsigned(a.name, b.name));
        final byte[][] requiredNames = new byte[required.size()][];
        for (int r = 0; r < requiredNames.length; r++) {
            requiredNames[r] = required.get(r).getBytes(StandardCharsets.UTF_8);
        }
        Arrays.sort(requiredNames, Arrays::compareUnsigned);
        return new ObjectKeys(ordered, requiredNames);
    }

    private record ValuePair(Span left, Span right) {
    }

    private record Span(int from, int to) {
    }

    private record Bound(String keyword, JsonNumber value, boolean lower, boolean exclusive) {
        boolean allows(final JsonNumber.Cursor candidate) {
            final int order = candidate.compareTo(value);
            return order == 0 ? !exclusive : lower ? order > 0 : order < 0;
        }
    }

    private record Counts(int min, int max) {
    }

    private record Property(byte[] name, Rule rule) {
    }

    private record ObjectKeys(Property[] properties, byte[][] required) {

        private Rule property(final byte[] bytes, final int from, final int to) {
            int low = 0;
            int high = properties.length;
            while (low < high) {
                final int middle = (low + high) >>> 1;
                final Property property = properties[middle];
                final int cmp = Arrays.compareUnsigned(bytes, from, to, property.name, 0, property.name.length);
                if (cmp == 0) {
                    return property.rule;
                }
                if (cmp < 0) {
                    high = middle;
                } else {
                    low = middle + 1;
                }
            }
            return null;
        }

        private boolean requires(final byte[] bytes, final int from, final int to) {
            int low = 0;
            int high = required.length;
            while (low < high) {
                final int middle = (low + high) >>> 1;
                final byte[] name = required[middle];
                final int cmp = Arrays.compareUnsigned(bytes, from, to, name, 0, name.length);
                if (cmp == 0) {
                    return true;
                }
                if (cmp < 0) {
                    high = middle;
                } else {
                    low = middle + 1;
                }
            }
            return false;
        }
    }

    private record Rule(
            boolean accepts,
            int typeMask,
            List<String> types,
            ObjectKeys keys,
            boolean allowAdditional,
            Rule additional,
            Rule items,
            List<Bound> bounds,
            Counts length,
            Counts size,
            Counts members,
            List<Rule> all,
            List<Rule> any,
            List<Rule> one,
            Rule negated,
            JsonLiteral constant,
            List<JsonLiteral> enumeration
    ) {

        /**
         * The first broken rule, or null. With {@code found} the broken rules go there and null is the answer, unless
         * it is full: any other answer then ends the validation.
         */
        String validate(
                final JsonInput input,
                final int from,
                final int to,
                final String path,
                final JsonSchemaErrors found
        ) {
            if (!accepts) {
                return fail(input, path, "rejected by the false schema", "false schema", found);
            }
            String failure;
            final int type = kind(input.byteAt(from));
            final int acceptable = type == NUMBER ? NUMBER | INTEGER : type;
            if (typeMask != 0 && (typeMask & acceptable) == 0) {
                failure = fail(input, path, "expected " + types + ", got " + nameOf(type), "type", found);
                if (failure != null) {
                    return failure;
                }
            }
            if (constant != null || enumeration != null) {
                if (constant != null && !constant.matches(input, from, to)) {
                    failure = fail(input, path, "fails const", "const", found);
                    if (failure != null) {
                        return failure;
                    }
                }
                if (enumeration != null && !enumerated(input, from, to)) {
                    failure = fail(input, path, "fails enum", "enum", found);
                    if (failure != null) {
                        return failure;
                    }
                }
            }
            failure = switch (type) {
                case OBJECT -> validateObject(input, from, to, path, found);
                case ARRAY -> validateArray(input, from, to, path, found);
                case NUMBER -> validateNumber(input, from, to, path, found);
                case STRING -> validateString(input, from, to, path, found);
                default -> null;
            };
            if (failure != null) {
                return failure;
            }
            for (int i = 0; i < all.size(); i++) {
                failure = all.get(i).validate(input, from, to, path, found);
                if (failure != null) {
                    return failure;
                }
            }
            if (!any.isEmpty() && matching(any, input, from, to, path, 1) == 0) {
                failure = fail(input, path, "fails anyOf", "anyOf", found);
                if (failure != null) {
                    return failure;
                }
            }
            if (!one.isEmpty() && matching(one, input, from, to, path, 2) != 1) {
                failure = fail(input, path, "fails oneOf", "oneOf", found);
                if (failure != null) {
                    return failure;
                }
            }
            return negated != null && negated.validate(input, from, to, path, null) == null
                    ? fail(input, path, "fails not", "not", found) : null;
        }

        // the refusal when the first broken rule ends the validation or found is full, null when it goes on
        private static String fail(
                final JsonInput input,
                final String path,
                final String reason,
                final String rule,
                final JsonSchemaErrors found
        ) {
            if (found != null) {
                found.add(input, rule);
                if (!found.isFull()) {
                    return null;
                }
            }
            return path + ": " + reason;
        }

        private boolean enumerated(final JsonInput input, final int from, final int to) {
            for (int i = 0; i < enumeration.size(); i++) {
                if (enumeration.get(i).matches(input, from, to)) {
                    return true;
                }
            }
            return false;
        }

        // a part that fails is no broken rule of its own: the whole anyOf or oneOf is
        private static int matching(
                final List<Rule> rules,
                final JsonInput input,
                final int from,
                final int to,
                final String path,
                final int limit
        ) {
            int matches = 0;
            for (int i = 0; i < rules.size(); i++) {
                if (rules.get(i).validate(input, from, to, path, null) == null && ++matches == limit) {
                    return matches;
                }
            }
            return matches;
        }

        private String validateObject(
                final JsonInput input,
                final int from,
                final int to,
                final String path,
                final JsonSchemaErrors found
        ) {
            if (keys == NO_KEYS && allowAdditional && additional == null && members.equals(UNBOUNDED)) {
                return null;
            }
            int at = input.start(from + 1, to);
            int count = 0;
            int required = 0;
            String failure;
            while (input.byteAt(at) != '}') {
                // once, at the first member too many
                if (count++ == members.max) {
                    failure = fail(input, path, "exceeds maxProperties", "maxProperties", found);
                    if (failure != null) {
                        return failure;
                    }
                }
                final int keyEnd = input.end(at, to);
                final int start = input.start(input.start(keyEnd, to) + 1, to);
                final int end = input.end(start, to);
                Rule rule = null;
                if (keys != NO_KEYS) {
                    final int decoded = input.decode(at, keyEnd);
                    final byte[] bytes = input.decodedBytes(decoded);
                    final int keyFrom = decoded == Json.RAW ? at + 1 : 0;
                    final int keyTo = decoded == Json.RAW ? keyEnd - 1 : decoded;
                    rule = keys.property(bytes, keyFrom, keyTo);
                    if (keys.requires(bytes, keyFrom, keyTo)) {
                        required++;
                    }
                }
                final boolean refused = rule == null && !allowAdditional;
                final Rule applies = rule == null ? additional : rule;
                if (refused || applies != null) {
                    if (found != null) {
                        found.enterMember(at, keyEnd);
                    }
                    failure = refused ? fail(input, "", "additional property", "additionalProperties", found)
                            : applies.validate(input, start, end, "", found);
                    if (found != null) {
                        found.leave();
                    }
                    if (failure != null) {
                        return member(path, input.string(at, keyEnd)) + failure;
                    }
                }
                at = next(input, end, to);
            }
            if (count < members.min) {
                failure = fail(input, path, "below minProperties", "minProperties", found);
                if (failure != null) {
                    return failure;
                }
            }
            // a name written twice, which only a gathering validation passes over, counts twice
            if (required != keys.required.length || found != null) {
                for (final byte[] key : keys.required) {
                    if (!input.hasMember(from, to, key)) {
                        failure = missing(input, path, new String(key, StandardCharsets.UTF_8), found);
                        if (failure != null) {
                            return failure;
                        }
                    }
                }
            }
            return null;
        }

        // like fail, at a member the document does not have
        private static String missing(
                final JsonInput input,
                final String path,
                final String name,
                final JsonSchemaErrors found
        ) {
            if (found != null) {
                found.addMissing(input, name);
                if (!found.isFull()) {
                    return null;
                }
            }
            return member(path, name) + ": required property missing";
        }

        private String validateArray(
                final JsonInput input,
                final int from,
                final int to,
                final String path,
                final JsonSchemaErrors found
        ) {
            if (items == null && size.equals(UNBOUNDED)) {
                return null;
            }
            int at = input.start(from + 1, to);
            int size = 0;
            String failure;
            while (input.byteAt(at) != ']') {
                final int end = input.end(at, to);
                // once, at the first element too many
                if (size == this.size.max) {
                    failure = fail(input, path, "exceeds maxItems", "maxItems", found);
                    if (failure != null) {
                        return failure;
                    }
                }
                if (items != null) {
                    if (found != null) {
                        found.enterElement(size);
                    }
                    failure = items.validate(input, at, end, "", found);
                    if (found != null) {
                        found.leave();
                    }
                    if (failure != null) {
                        return path + '/' + size + failure;
                    }
                }
                size++;
                at = next(input, end, to);
            }
            return size < this.size.min ? fail(input, path, "below minItems", "minItems", found) : null;
        }

        private String validateNumber(
                final JsonInput input,
                final int from,
                final int to,
                final String path,
                final JsonSchemaErrors found
        ) {
            final boolean integer = (typeMask & (INTEGER | NUMBER)) == INTEGER;
            if (!integer && bounds.isEmpty()) {
                return null;
            }
            final JsonNumber.Cursor value = input.number(from, to);
            String failure;
            if (integer && !value.isInteger()) {
                failure = fail(input, path, "expected integer", "type", found);
                if (failure != null) {
                    return failure;
                }
            }
            for (int i = 0; i < bounds.size(); i++) {
                final Bound bound = bounds.get(i);
                if (!bound.allows(value)) {
                    failure = fail(input, path, "fails " + bound.keyword, bound.keyword, found);
                    if (failure != null) {
                        return failure;
                    }
                }
            }
            return null;
        }

        private String validateString(
                final JsonInput input,
                final int from,
                final int to,
                final String path,
                final JsonSchemaErrors found
        ) {
            if (length.equals(UNBOUNDED)) {
                return null;
            }
            final int length = input.codePoints(from, to);
            if (length < this.length.min) {
                final String failure = fail(input, path, "below minLength", "minLength", found);
                if (failure != null) {
                    return failure;
                }
            }
            return length > this.length.max ? fail(input, path, "exceeds maxLength", "maxLength", found) : null;
        }
    }
}
