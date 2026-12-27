package dev.marregui.cdb.internal.store.partition;

import java.io.Closeable;
import java.util.List;

import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Vector;

/** Reads Parquet files any program wrote. A file that cannot be read fails with a message that names it. */
public interface ExternalParquet {

    /**
     * The row groups of {@code file}. {@code fields} are found in the file by name; only those {@code needed} marks are
     * decoded. A VARCHAR field {@code keyed} marks is read into a vector that takes keys ({@link Vector#ofKeyed}): the
     * texts its group stores in a dictionary are set as keys of that dictionary, where it is small. A row group
     * {@code filter} excludes is not read.
     */
    Groups open(ExternalFile file, List<Field> fields, boolean[] needed, boolean[] keyed, GroupFilter filter);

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

    /** Where the bytes of one row group are counted while it is read. */
    @FunctionalInterface
    interface GroupMemory {

        /** Sets what the group takes from now on. */
        void set(long bytes);
    }

    /**
     * The row groups of one file, which stays open until this is closed. The thread that opened it asks for the groups'
     * sizes, and closes it once every group's rows are closed; the rows of different groups may be read by different
     * threads at the same time.
     */
    interface Groups extends Closeable {

        /** The {@link #storedBytes} of a group that is not read. */
        long SKIPPED = -1L;

        /** The number of row groups, those that are not read included. */
        int count();

        /** The most bytes one group may take while it is read. */
        long maxBytes();

        /**
         * The rows of group {@code group}. {@code memory} is told, on the thread that reads, what the group takes each
         * time that changes, before the memory is taken; what it throws ends the read.
         */
        ExternalRows open(int group, GroupMemory memory);

        /**
         * What the columns read of group {@code group} take as they are stored: {@link #SKIPPED} for a group with no
         * row the statement keeps, 0 when only its rows are counted. Reads nothing. A group that cannot be read by its
         * footer fails here.
         */
        long storedBytes(int group);
    }
}
