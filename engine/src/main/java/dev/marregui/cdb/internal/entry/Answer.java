package dev.marregui.cdb.internal.entry;

import dev.marregui.cdb.CdbResult;

/** What a statement answered: its rows, or the count of those it changed, and what kind of statement it was. */
public record Answer(CdbResult result, StatementKind kind) {
}
