package dev.marregui.cdb.internal.json;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;

/** A compiled JSON value used by the schema's structural equality assertions. */
sealed interface JsonLiteral {

    boolean matches(JsonInput input, int from, int to);

    static JsonLiteral read(final JsonInput input, final int from, final int to, final int remainingDepth) {
        if (remainingDepth < 0) {
            throw new CdbException("invalid JSON schema [reason=literal nesting exceeds schema depth limit]", -1);
        }
        return switch (input.byteAt(from)) {
            case 'n' -> Atom.NULL;
            case 'f' -> Atom.FALSE;
            case 't' -> Atom.TRUE;
            case '"' -> new Text(input.copyString(from, to));
            case '[' -> new Array(readArray(input, from, to, remainingDepth - 1));
            case '{' -> new ObjectValue(readMembers(input, from, to, remainingDepth - 1));
            default -> new NumberValue(JsonNumber.parse(input.text(from, to)));
        };
    }

    static List<JsonLiteral> readArray(final JsonInput input, final int from, final int to, final int remainingDepth) {
        final List<JsonLiteral> entries = new ArrayList<>();
        int at = input.start(from + 1, to);
        while (input.byteAt(at) != ']') {
            final int end = input.end(at, to);
            entries.add(read(input, at, end, remainingDepth));
            at = next(input, end, to);
        }
        return List.copyOf(entries);
    }

    private static Member[] readMembers(final JsonInput input, final int from, final int to, final int remainingDepth) {
        final List<Member> entries = new ArrayList<>();
        int at = input.start(from + 1, to);
        while (input.byteAt(at) != '}') {
            final int keyEnd = input.end(at, to);
            final byte[] key = input.copyString(at, keyEnd);
            final int value = input.start(input.start(keyEnd, to) + 1, to);
            final int end = input.end(value, to);
            entries.add(new Member(key, read(input, value, end, remainingDepth)));
            at = next(input, end, to);
        }
        final Member[] members = entries.toArray(Member[]::new);
        Arrays.sort(members, (a, b) -> Arrays.compareUnsigned(a.name, b.name));
        return members;
    }

    private static int next(final JsonInput input, final int end, final int to) {
        final int separator = input.start(end, to);
        return input.byteAt(separator) == ',' ? input.start(separator + 1, to) : separator;
    }

    enum Atom implements JsonLiteral {
        NULL((byte) 'n'), FALSE((byte) 'f'), TRUE((byte) 't');

        private final byte first;

        Atom(final byte first) {
            this.first = first;
        }

        @Override
        public boolean matches(final JsonInput input, final int from, final int to) {
            return input.byteAt(from) == first;
        }
    }

    record Text(byte[] value) implements JsonLiteral {

        @Override
        public boolean matches(final JsonInput input, final int from, final int to) {
            return input.byteAt(from) == '"' && input.compareString(from, to, value) == 0;
        }
    }

    record NumberValue(JsonNumber value) implements JsonLiteral {

        @Override
        public boolean matches(final JsonInput input, final int from, final int to) {
            final byte first = input.byteAt(from);
            return (first == '-' || first >= '0' && first <= '9') && input.number(from, to).compareTo(value) == 0;
        }
    }

    record Array(List<JsonLiteral> values) implements JsonLiteral {

        @Override
        public boolean matches(final JsonInput input, final int from, final int to) {
            if (input.byteAt(from) != '[') {
                return false;
            }
            int at = input.start(from + 1, to);
            for (int i = 0; i < values.size(); i++) {
                if (input.byteAt(at) == ']') {
                    return false;
                }
                final int end = input.end(at, to);
                if (!values.get(i).matches(input, at, end)) {
                    return false;
                }
                at = next(input, end, to);
            }
            return input.byteAt(at) == ']';
        }
    }

    record Member(byte[] name, JsonLiteral value) {
    }

    record ObjectValue(Member[] members) implements JsonLiteral {

        @Override
        public boolean matches(final JsonInput input, final int from, final int to) {
            if (input.byteAt(from) != '{') {
                return false;
            }
            int at = input.start(from + 1, to);
            int count = 0;
            while (input.byteAt(at) != '}') {
                if (++count > members.length) {
                    return false;
                }
                final int keyEnd = input.end(at, to);
                final JsonLiteral expected = member(input, at, keyEnd);
                if (expected == null) {
                    return false;
                }
                final int value = input.start(input.start(keyEnd, to) + 1, to);
                final int end = input.end(value, to);
                if (!expected.matches(input, value, end)) {
                    return false;
                }
                at = next(input, end, to);
            }
            return count == members.length;
        }

        private JsonLiteral member(final JsonInput input, final int from, final int to) {
            final int length = input.decode(from, to);
            final byte[] bytes = input.decodedBytes(length);
            final int start = length == Json.RAW ? from + 1 : 0;
            final int end = length == Json.RAW ? to - 1 : length;
            int low = 0;
            int high = members.length;
            while (low < high) {
                final int middle = (low + high) >>> 1;
                final Member member = members[middle];
                final int order = Arrays.compareUnsigned(bytes, start, end, member.name, 0, member.name.length);
                if (order == 0) {
                    return member.value;
                }
                if (order < 0) {
                    high = middle;
                } else {
                    low = middle + 1;
                }
            }
            return null;
        }
    }
}
