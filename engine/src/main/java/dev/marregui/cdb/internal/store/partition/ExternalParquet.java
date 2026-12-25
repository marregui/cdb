package dev.marregui.cdb.internal.store.partition;

import java.util.List;

import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Vector;

/** Reads Parquet files any program wrote. A file that cannot be read fails with a message that names it. */
public interface ExternalParquet {

    /**
     * The rows of {@code file}. {@code fields} are found in the file by name; only those {@code needed} marks are
     * decoded. A row group {@code filter} excludes is not read.
     */
    ExternalRows open(ExternalFile file, List<Field> fields, boolean[] needed, GroupFilter filter);

    /** The columns of {@code file}, from its footer. */
    ExternalSchema schema(ExternalFile file);

    /** Decides from the statistics of a row group whether it can hold a row the statement keeps. */
    interface GroupFilter {

        /** Whether the filter depends on the field {@code column}. */
        boolean bounds(int column);

        /**
         * False when no row with values of the field {@code column} between {@code range}'s value 0 and its value 1 can
         * be kept; {@code range} is null when every value is NULL.
         */
        boolean mayMatch(int column, Vector range);
    }
}
