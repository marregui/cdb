package dev.marregui.cdb.internal.request;

import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;

/**
 * What a server asks of one statement beside its text. A null component asks for nothing: no cancel, the store's own
 * read lag, a text constant that is a text.
 *
 * @param offset the first rows of a query to skip
 * @param maxRows the most rows a query keeps after those, no bound when not positive
 * @param cancel ends the statement once cancelled; null: nothing does
 * @param maxLagMillis the most its reads may lag the answered commits, not negative; null: the store's default
 * @param durable whether an INSERT returns only once its rows are durable
 * @param texts what the wire knows about the statement's texts
 * @param parameterNullTypes the type of a parameter to bind as NULL by its literal's offset, null for any other literal
 * @param parameterEnds while a statement is only described, the end of the parameter put at an offset, -1 for none
 */
public record StatementOptions(
        long offset,
        int maxRows,
        CdbCancel cancel,
        Long maxLagMillis,
        boolean durable,
        WireTexts texts,
        IntFunction<CdbType> parameterNullTypes,
        IntUnaryOperator parameterEnds
) {

    public StatementOptions {
        if (maxLagMillis != null && maxLagMillis < 0L) {
            throw new CdbException("refuse negative read lag [millis=" + maxLagMillis + ']', -1);
        }
    }

    /** The options of a statement whose texts are as they stand. */
    public static StatementOptions of(
            final long offset,
            final int maxRows,
            final CdbCancel cancel,
            final Long maxLagMillis
    ) {
        return new StatementOptions(offset, maxRows, cancel, maxLagMillis, false, null, null, null);
    }

    public StatementOptions withTexts(final WireTexts wireTexts) {
        return new StatementOptions(offset, maxRows, cancel, maxLagMillis, durable, wireTexts, parameterNullTypes,
                parameterEnds);
    }
}
