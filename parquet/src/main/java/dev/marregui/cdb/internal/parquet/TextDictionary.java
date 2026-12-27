package dev.marregui.cdb.internal.parquet;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.apache.parquet.column.Dictionary;

import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.SymbolDictionary;

/**
 * The texts of one dictionary of a Parquet file, each checked and decoded once. A file may store a text twice; both
 * have one key here. Never changes, so any thread may use it.
 */
final class TextDictionary implements SymbolDictionary {

    // what a text takes beside its characters: the String and its array, the entry of the map and the Integer in it,
    // and their references
    private static final long ENTRY_BYTES = 128L;
    // a dictionary of more texts is read as bytes: Parquet's writers end one near 1 MiB, so a larger one is no list
    // of names; not measured
    private static final long MAX_BYTES = 2L << 20;

    private final Map<String, Integer> keys;
    // per code of the file, the key of its text
    private final int[] keysOfCodes;
    private final String[] texts;

    private TextDictionary(final Map<String, Integer> keys, final int[] keysOfCodes, final String[] texts) {
        this.keys = keys;
        this.keysOfCodes = keysOfCodes;
        this.texts = texts;
    }

    @Override
    public int keyOf(final String value) {
        return value == null ? -1 : keys.getOrDefault(value, -1);
    }

    @Override
    public int size() {
        return texts.length;
    }

    @Override
    public String valueOf(final int key) {
        return texts[key];
    }

    /** The heap the texts of {@code dictionary}, {@code storedBytes} in the file, take here at most. */
    static long heapBytes(final Dictionary dictionary, final long storedBytes) {
        return (dictionary.getMaxId() + 1L) * ENTRY_BYTES + 2L * storedBytes;
    }

    /** The key of the text that {@code code} of the file stands for. */
    int keyOfCode(final int code) {
        return keysOfCodes[code];
    }

    /**
     * The texts of {@code dictionary}, {@code storedBytes} in the file, their heap counted as read ahead in
     * {@code memory}: whoever asked gives {@link #heapBytes} back. Null, with nothing counted, when they are too many,
     * when there is no room for them, or when one is not UTF-8, which fails only the rows that hold it.
     */
    static TextDictionary of(final Dictionary dictionary, final long storedBytes, final QueryMemory memory) {
        final long heapBytes = heapBytes(dictionary, storedBytes);
        if (storedBytes > MAX_BYTES || !memory.addAhead(heapBytes)) {
            return null;
        }
        TextDictionary texts = null;
        try {
            texts = decoded(dictionary);
            return texts;
        } finally {
            if (texts == null) {
                memory.removeAhead(heapBytes);
            }
        }
    }

    private static TextDictionary decoded(final Dictionary dictionary) {
        final int codes = dictionary.getMaxId() + 1;
        final Map<String, Integer> keys = HashMap.newHashMap(codes);
        final int[] keysOfCodes = new int[codes];
        for (int code = 0; code < codes; code++) {
            final byte[] utf8 = dictionary.decodeToBinary(code).getBytesUnsafe();
            if (!FileColumn.isUtf8(utf8, 0, utf8.length)) {
                return null;
            }
            final String text = new String(utf8, StandardCharsets.UTF_8);
            final Integer known = keys.putIfAbsent(text, keys.size());
            keysOfCodes[code] = known == null ? keys.size() - 1 : known;
        }
        final String[] texts = new String[keys.size()];
        for (final Map.Entry<String, Integer> entry : keys.entrySet()) {
            texts[entry.getValue()] = entry.getKey();
        }
        return new TextDictionary(keys, keysOfCodes, texts);
    }
}
