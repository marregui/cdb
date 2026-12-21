package dev.marregui.cdb.store;

import java.util.List;

/**
 * What a store's root takes on disk, walked once: every file counted once, so a column file two partition versions
 * share through a hard link counts in the newer one only.
 *
 * @param tables     each table's bytes, by name
 * @param totalBytes the root's bytes: the tables' and the rest (its lock, dropped tables' folders not yet deleted)
 * @param limitBytes the store's storage limit, 0 for none
 * @param freeBytes  the file system's free space for this process
 */
public record StorageUsage(List<Table> tables, long totalBytes, long limitBytes, long freeBytes) {

    /**
     * One table's bytes.
     *
     * @param table        the table's name
     * @param dataBytes    the partition versions its committed state names, attached and detached, and its own files
     *                     (definition, transaction file, dictionaries)
     * @param versionBytes older partition versions: kept while a query reads them or until the next checkpoint
     * @param logBytes     its write-ahead log
     */
    public record Table(String table, long dataBytes, long versionBytes, long logBytes) {

        /** The table's bytes. */
        public long totalBytes() {
            return dataBytes + versionBytes + logBytes;
        }
    }
}
