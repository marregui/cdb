package dev.marregui.cdb.internal.request;

import dev.marregui.cdb.CdbType;

/**
 * What a wire knows about the texts of a statement it runs, asked while the statement is parsed
 * and planned: how its own text form of an array or a BINARY reads, and which text constants are parameters
 * whose type the client left open. Such a parameter is a text, except where a BINARY goes: there it is its own bytes.
 */
@FunctionalInterface
public interface WireTexts {

    /**
     * A text constant that meets a {@code type}, an array type or BINARY, as the text a cast to that type reads; null
     * where it is none. A parameter is known by being the object {@link #bound} gave, never by what it says.
     */
    String read(String text, CdbType type);

    /**
     * The text of the open parameter whose literal starts at the token's {@code offset}, as an object of its own for
     * one constant of the plan; null for any other token.
     */
    default String bound(final int offset) {
        return null;
    }

    /**
     * What stands for that parameter where expressions are compared by their text; null for any other token, and
     * for a parameter that means what a constant of its text does wherever it stands.
     */
    default String key(final int offset) {
        return null;
    }

    /** The constant at {@code offset} was compared by its text, so its place may have no constant in the plan. */
    default void compared(final int offset) {
    }

    /** Whether the client sent the constant at {@code offset} as a parameter, of whatever type. */
    default boolean parameter(final int offset) {
        return false;
    }

    /**
     * Whether the constant at {@code offset}, a number with a fraction, is a parameter the client sent as a DOUBLE: it
     * rounds as a DOUBLE of a row does, where a number the statement writes rounds as a decimal.
     */
    default boolean isDouble(final int offset) {
        return false;
    }

    /**
     * The day that the parameter at {@code offset} names with a time zone and no time, as {@code 2026-06-01}; null for
     * any other token. Java's drivers send a plain date so, and its instant can be on the day before.
     */
    default String day(final int offset) {
        return null;
    }

    /** The statement is planned: refuses it when a parameter that is no text stands where a text goes. */
    default void planned() {
    }
}
