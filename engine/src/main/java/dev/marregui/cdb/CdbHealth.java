package dev.marregui.cdb;

/**
 * What a monitor asks of a running cdb, answered from memory and one read of the free space, never by a walk of the
 * data root. The counts cover every table, the ones that did not finish opening included.
 *
 * @param tables            the tables
 * @param suspendedTables   those that refuse commits until the store reopens
 * @param pendingCommits    commits answered from the logs and not yet applied to the column files, a suspended table's
 *                          left out here and in the three below, as they wait for the reopen
 * @param pendingRows       their rows
 * @param pendingBytes      their rows' estimated bytes in memory
 * @param lagMillis         the age of the oldest commit not yet applied, 0 when none
 * @param freeBytes         the file system's free space for this process
 * @param usedBytes         what the data root takes, measured in the last seconds; -1 without a storage limit, as the
 *                          root is then not measured, and while a table's files cannot be measured; when the measure
 *                          at open failed, only what was written since, until one succeeds
 * @param storageLimitBytes the storage limit, 0 for none
 * @param acceptsRows       false when a commit that adds rows would be refused for want of space, however small
 * @param diskRefusals      commits refused since the store opened because the disk was nearly full
 * @param limitRefusals     commits refused since the store opened by the storage limit
 * @param mappedFiles       the partition files mapped into memory now
 * @param mappedFilesLimit  the count past which the store releases the ones no read is using
 * @param cutLogs           the table logs whose end was cut as unreadable when the store opened and may have held
 *                          commits; what was cut is in the table's folder as {@code _wal.cut}
 */
public record CdbHealth(
        int tables,
        int suspendedTables,
        long pendingCommits,
        long pendingRows,
        long pendingBytes,
        long lagMillis,
        long freeBytes,
        long usedBytes,
        long storageLimitBytes,
        boolean acceptsRows,
        long diskRefusals,
        long limitRefusals,
        long mappedFiles,
        long mappedFilesLimit,
        long cutLogs
) {

    /** True when some writes are refused until an operator acts: a table is suspended, or there is no space. */
    public boolean degraded() {
        return suspendedTables > 0 || !acceptsRows;
    }
}
