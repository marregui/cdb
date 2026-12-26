package dev.marregui.cdb.internal.vector;

/**
 * The values of one SYMBOL column by key, as a {@link Vector} that carries keys resolves them. Keys of one dictionary
 * are dense from 0 and never reassigned, so two values with keys from the same dictionary object are equal exactly when
 * their keys are.
 */
public interface SymbolDictionary {

    /** The value of {@code key}, a key this dictionary gave. */
    String valueOf(int key);

    /**
     * The number of keys given so far, so every key given is below it; it only grows, and a value read before a call
     * has a key below the call's answer.
     */
    int size();

    /**
     * {@link Hashing#text(String)} of the value of {@code key}, a key this dictionary gave; from any thread. One that
     * keeps the hashes saves a pass over the text for each row that holds the key.
     */
    default long hashOf(final int key) {
        return Hashing.text(valueOf(key));
    }

    /** The key of {@code value} without adding it: -1 when the dictionary does not hold it, or for null. */
    int keyOf(String value);
}
