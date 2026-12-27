package dev.marregui.cdb.internal.vector;

/// `count` values, each `prefix` and its number.
public record NumberedDictionary(String prefix, int count) implements SymbolDictionary {

    @Override
    public int keyOf(final String value) {
        for (int key = 0; key < count; key++) {
            if (valueOf(key).equals(value)) {
                return key;
            }
        }
        return -1;
    }

    @Override
    public int size() {
        return count;
    }

    @Override
    public String valueOf(final int key) {
        return prefix + key;
    }
}
