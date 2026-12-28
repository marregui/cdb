package dev.marregui.cdb.internal.vector;

/**
 * A column whose values are not laid out as a {@link Vector} holds them, so that they are decoded into its arrays
 * rather than copied. Each method fits one kind of column and is refused, or gives values of no use, on another.
 */
public interface ColumnSource {

    /** Writes the LONG or timestamp values of rows {@code [from, from + n)} to {@code dst} from index {@code at}. */
    void longs(long from, int n, long[] dst, int at);

    /** Writes the DOUBLE values of rows {@code [from, from + n)} to {@code dst} from index {@code at}. */
    void doubles(long from, int n, double[] dst, int at);

    /**
     * Writes the SYMBOL keys of rows {@code [from, from + n)} to {@code dst} from index {@code at}, a negative one for
     * NULL, unchecked: the caller knows how many keys the dictionary has.
     */
    void keys(long from, int n, int[] dst, int at);
}
