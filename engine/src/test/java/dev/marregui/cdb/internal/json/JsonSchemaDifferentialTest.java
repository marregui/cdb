package dev.marregui.cdb.internal.json;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Random schemas from the documented subset against random documents, each checked against an oracle written from
/// the Draft 2020-12 validation text. Documents never repeat a member name: duplicates have their own tests.
class JsonSchemaDifferentialTest {

    private static final String[] NUMBERS = {"0", "-0", "1", "1.0", "1.5", "-2", "10", "1e1", "2.50",
            "12345678901234567890123", "0.1", "3", "1E+0", "-0.0", "2e-1", "-1.5e0", "100e-2"};
    private static final String[] STRINGS = {"", "a", "ab", "abc", "\uD83D\uDE00", "\u00e9", "e\u0301",
            "😀😀", "x\"y", "a/b"};
    private static final String[] KEYS = {"a", "b", "c"};
    private static final String[] TYPES = {"object", "array", "string", "number", "integer", "boolean", "null"};

    /// Generated differential run; the seed is printed and is replayed with CDB_JSON_SCHEMA_SEED.
    @Test
    void validatorAgreesWithOracle() {
        final long seed = Long.getLong("cdb.json.schema.seed", System.nanoTime());
        System.out.println("JsonSchemaDifferentialTest seed=" + seed);
        final Random random = new Random(seed);
        final List<String> failures = new ArrayList<>();
        final Json scanner = new Json();
        final JsonSchemaErrors errors = new JsonSchemaErrors();
        int compared = 0;
        int accepted = 0;
        // 4,000 schemas x 50 documents run in about a second; ten failures are enough to read the class of a defect
        for (int s = 0; s < 4000 && failures.size() < 10; s++) {
            final Object schema = schemaObject(random, 0);
            final String schemaText = write(schema, random);
            final JsonSchema compiled = JsonSchema.compile(schemaText);
            for (int d = 0; d < 50; d++) {
                final Object doc = value(random, 0);
                final String docText = write(doc, random);
                final boolean expected = valid(schema, doc);
                final String violation = compiled.violation(docText);
                compared++;
                if (expected) {
                    accepted++;
                }
                final byte[] bytes = docText.getBytes(StandardCharsets.UTF_8);
                compiled.errors(scanner, bytes, 0, bytes.length, errors);
                final String first = violation == null ? "[]"
                        : "[{\"path\":\"" + violation.substring(0, violation.indexOf(": ")) + "\",";
                if (!errors.text().toString().startsWith(first)) {
                    failures.add("first entry is not the violation [seed=" + seed + ", schema=" + schemaText + ", doc="
                            + docText + ", entries=" + errors.text() + ", violation=" + violation + ']');
                }
                if (expected != (violation == null)) {
                    failures.add("validator disagrees with oracle [seed=" + seed + ", schema=" + schemaText + ", doc="
                            + docText + ", oracle=" + expected + ", cdb=" + violation + ']');
                }
            }
        }
        System.out.println("JsonSchemaDifferentialTest compared=" + compared + " oracleAccepted=" + accepted);
        assertThat(failures).isEmpty();
    }

    // ---- generators ----

    static Object value(final Random r, final int depth) {
        final int k = r.nextInt(depth >= 3 ? 4 : 6);
        return switch (k) {
            case 0 -> null;
            case 1 -> r.nextBoolean();
            case 2 -> new Num(NUMBERS[r.nextInt(NUMBERS.length)]);
            case 3 -> STRINGS[r.nextInt(STRINGS.length)];
            case 4 -> {
                final List<Object> list = new ArrayList<>();
                final int n = r.nextInt(4);
                for (int i = 0; i < n; i++) {
                    list.add(value(r, depth + 1));
                }
                yield list;
            }
            default -> {
                final Map<String, Object> map = new LinkedHashMap<>();
                for (final String key : KEYS) {
                    if (r.nextInt(2) == 0) {
                        map.put(key, value(r, depth + 1));
                    }
                }
                yield map;
            }
        };
    }

    private static Object subschema(final Random r, final int depth) {
        final int k = r.nextInt(10);
        if (k == 0) {
            return true;
        }
        if (k == 1) {
            return false;
        }
        return schemaObject(r, depth);
    }

    static Map<String, Object> schemaObject(final Random r, final int depth) {
        final Map<String, Object> s = new LinkedHashMap<>();
        final int budget = depth >= 3 ? 1 : 3;
        final int keywords = r.nextInt(budget + 1);
        for (int i = 0; i < keywords; i++) {
            final int k = r.nextInt(depth >= 3 ? 9 : 15);
            switch (k) {
                case 0 -> {
                    if (r.nextBoolean()) {
                        s.put("type", TYPES[r.nextInt(TYPES.length)]);
                    } else {
                        final List<Object> types = new ArrayList<>();
                        for (final String t : TYPES) {
                            if (r.nextInt(3) == 0) {
                                types.add(t);
                            }
                        }
                        if (types.isEmpty()) {
                            types.add("integer");
                        }
                        s.put("type", types);
                    }
                }
                case 1 -> {
                    final List<Object> req = new ArrayList<>();
                    for (final String key : KEYS) {
                        if (r.nextInt(3) == 0) {
                            req.add(key);
                        }
                    }
                    s.put("required", req);
                }
                case 2 -> s.put(r.nextBoolean() ? "minItems" : "maxItems", new Num(Integer.toString(r.nextInt(4))));
                case 3 -> s.put(r.nextBoolean() ? "minLength" : "maxLength", new Num(Integer.toString(r.nextInt(4))));
                case 4 -> s.put(r.nextBoolean() ? "minProperties" : "maxProperties",
                        new Num(Integer.toString(r.nextInt(4))));
                case 5, 6 -> s.put(new String[]{"minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum"}[r
                        .nextInt(4)], new Num(NUMBERS[r.nextInt(NUMBERS.length)]));
                case 7 -> s.put("title", "t");
                case 8 -> s.put("default", value(r, 2));
                case 9 -> {
                    final Map<String, Object> props = new LinkedHashMap<>();
                    for (final String key : KEYS) {
                        if (r.nextInt(2) == 0) {
                            props.put(key, subschema(r, depth + 1));
                        }
                    }
                    s.put("properties", props);
                }
                case 10 -> s.put("additionalProperties", subschema(r, depth + 1));
                case 11 -> s.put("items", subschema(r, depth + 1));
                case 12 -> s.put("not", subschema(r, depth + 1));
                default -> {
                    final List<Object> subs = new ArrayList<>();
                    final int n = 1 + r.nextInt(3);
                    for (int j = 0; j < n; j++) {
                        subs.add(subschema(r, depth + 1));
                    }
                    s.put(new String[]{"allOf", "anyOf", "oneOf"}[r.nextInt(3)], subs);
                }
            }
        }
        return s;
    }

    // ---- writer: random spellings of the same value ----

    static String write(final Object v, final Random r) {
        final StringBuilder sb = new StringBuilder();
        write(v, r, sb);
        return sb.toString();
    }

    private static void write(final Object v, final Random r, final StringBuilder sb) {
        switch (v) {
            case null -> sb.append("null");
            case Boolean b -> sb.append(b);
            case Num n -> sb.append(n.text);
            case String s -> string(s, r, sb);
            case List<?> list -> {
                sb.append('[');
                for (int i = 0; i < list.size(); i++) {
                    sb.append(i == 0 ? "" : r.nextBoolean() ? "," : " , ");
                    write(list.get(i), r, sb);
                }
                sb.append(']');
            }
            case Map<?, ?> map -> {
                sb.append('{');
                boolean first = true;
                for (final Map.Entry<?, ?> e : map.entrySet()) {
                    sb.append(first ? "" : ",");
                    first = false;
                    string((String) e.getKey(), r, sb);
                    sb.append(r.nextBoolean() ? ":" : " : ");
                    write(e.getValue(), r, sb);
                }
                sb.append('}');
            }
            default -> throw new IllegalStateException("cannot write generated value [class=" + v.getClass().getName()
                    + ']');
        }
    }

    private static void string(final String s, final Random r, final StringBuilder sb) {
        sb.append('"');
        final boolean escapeAll = r.nextInt(3) == 0;
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (escapeAll) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
    }

    // ---- oracle, by the Draft 2020-12 validation text ----

    @SuppressWarnings("unchecked")
    private static boolean valid(final Object schema, final Object v) {
        if (schema instanceof Boolean b) {
            return b;
        }
        final Map<String, Object> s = (Map<String, Object>) schema;
        final Object type = s.get("type");
        if (type != null) {
            final List<Object> types = type instanceof String t ? List.of(t) : (List<Object>) type;
            boolean any = false;
            for (final Object t : types) {
                any |= hasType(v, (String) t);
            }
            if (!any) {
                return false;
            }
        }
        if (v instanceof Num n) {
            final BigDecimal x = n.value();
            if (s.containsKey("minimum") && x.compareTo(((Num) s.get("minimum")).value()) < 0) {
                return false;
            }
            if (s.containsKey("maximum") && x.compareTo(((Num) s.get("maximum")).value()) > 0) {
                return false;
            }
            if (s.containsKey("exclusiveMinimum") && x.compareTo(((Num) s.get("exclusiveMinimum")).value()) <= 0) {
                return false;
            }
            if (s.containsKey("exclusiveMaximum") && x.compareTo(((Num) s.get("exclusiveMaximum")).value()) >= 0) {
                return false;
            }
        }
        if (v instanceof String str) {
            final int len = str.codePointCount(0, str.length());
            if (s.containsKey("minLength") && len < count(s, "minLength")) {
                return false;
            }
            if (s.containsKey("maxLength") && len > count(s, "maxLength")) {
                return false;
            }
        }
        if (v instanceof List<?> list) {
            if (s.containsKey("minItems") && list.size() < count(s, "minItems")) {
                return false;
            }
            if (s.containsKey("maxItems") && list.size() > count(s, "maxItems")) {
                return false;
            }
            if (s.containsKey("items")) {
                for (final Object e : list) {
                    if (!valid(s.get("items"), e)) {
                        return false;
                    }
                }
            }
        }
        if (v instanceof Map<?, ?> map) {
            if (s.containsKey("minProperties") && map.size() < count(s, "minProperties")) {
                return false;
            }
            if (s.containsKey("maxProperties") && map.size() > count(s, "maxProperties")) {
                return false;
            }
            if (s.containsKey("required")) {
                for (final Object k : (List<Object>) s.get("required")) {
                    if (!map.containsKey(k)) {
                        return false;
                    }
                }
            }
            final Map<String, Object> props = (Map<String, Object>) s.getOrDefault("properties", Map.of());
            for (final Map.Entry<?, ?> e : map.entrySet()) {
                final Object sub = props.containsKey(e.getKey()) ? props.get(e.getKey())
                        : s.get("additionalProperties");
                if (sub != null && !valid(sub, e.getValue())) {
                    return false;
                }
            }
        }
        if (s.containsKey("allOf")) {
            for (final Object sub : (List<Object>) s.get("allOf")) {
                if (!valid(sub, v)) {
                    return false;
                }
            }
        }
        if (s.containsKey("anyOf")) {
            int n = 0;
            for (final Object sub : (List<Object>) s.get("anyOf")) {
                n += valid(sub, v) ? 1 : 0;
            }
            if (n == 0) {
                return false;
            }
        }
        if (s.containsKey("oneOf")) {
            int n = 0;
            for (final Object sub : (List<Object>) s.get("oneOf")) {
                n += valid(sub, v) ? 1 : 0;
            }
            if (n != 1) {
                return false;
            }
        }
        return !s.containsKey("not") || !valid(s.get("not"), v);
    }

    /// Adds the path and the keyword of every rule `v` breaks, a sub-schema of `anyOf`, `oneOf` and `not` aside.
    @SuppressWarnings("unchecked")
    static void broken(final Object schema, final Object v, final String path, final List<String> out) {
        if (schema instanceof Boolean b) {
            if (!b) {
                out.add(path + " false schema");
            }
            return;
        }
        final Map<String, Object> s = (Map<String, Object>) schema;
        // a keyword that reads nothing below the value or below another schema stands or falls alone
        for (final Map.Entry<String, Object> keyword : s.entrySet()) {
            switch (keyword.getKey()) {
                case "properties", "additionalProperties", "items", "allOf", "required", "title", "default" -> {
                }
                default -> {
                    if (!valid(Map.of(keyword.getKey(), keyword.getValue()), v)) {
                        out.add(path + ' ' + keyword.getKey());
                    }
                }
            }
        }
        if (v instanceof List<?> list && s.containsKey("items")) {
            for (int i = 0; i < list.size(); i++) {
                broken(s.get("items"), list.get(i), path + '/' + i, out);
            }
        }
        if (v instanceof Map<?, ?> map) {
            for (final Object name : (List<Object>) s.getOrDefault("required", List.of())) {
                if (!map.containsKey(name)) {
                    out.add(path + '/' + name + " required");
                }
            }
            final Map<String, Object> properties = (Map<String, Object>) s.getOrDefault("properties", Map.of());
            for (final Map.Entry<?, ?> member : map.entrySet()) {
                final String at = path + '/' + member.getKey();
                if (properties.containsKey(member.getKey())) {
                    broken(properties.get(member.getKey()), member.getValue(), at, out);
                } else if (Boolean.FALSE.equals(s.get("additionalProperties"))) {
                    out.add(at + " additionalProperties");
                } else if (s.containsKey("additionalProperties")) {
                    broken(s.get("additionalProperties"), member.getValue(), at, out);
                }
            }
        }
        for (final Object part : (List<Object>) s.getOrDefault("allOf", List.of())) {
            broken(part, v, path, out);
        }
    }

    private static int count(final Map<String, Object> s, final String key) {
        return ((Num) s.get(key)).value().intValueExact();
    }

    private static boolean hasType(final Object v, final String t) {
        return switch (t) {
            case "null" -> v == null;
            case "boolean" -> v instanceof Boolean;
            case "string" -> v instanceof String;
            case "array" -> v instanceof List;
            case "object" -> v instanceof Map;
            case "number" -> v instanceof Num;
            case "integer" -> v instanceof Num n && (n.value().signum() == 0
                    || n.value().stripTrailingZeros().scale() <= 0);
            default -> throw new IllegalStateException("unknown JSON type [type=" + t + ']');
        };
    }

    private record Num(String text) {
        BigDecimal value() {
            return new BigDecimal(text);
        }
    }
}
