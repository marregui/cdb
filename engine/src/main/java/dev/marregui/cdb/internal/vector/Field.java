package dev.marregui.cdb.internal.vector;

import dev.marregui.cdb.CdbType;

/** One column of a cursor's output: its name as the result shows it, and its type. */
public record Field(String name, CdbType type) {
}
