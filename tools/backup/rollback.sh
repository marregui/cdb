#!/usr/bin/env bash
# Usage: tools/backup/rollback.sh [<candidate-jar>]
# Rehearses going back to an earlier release from a copy taken before the upgrade. cdb 1.9.0 fills two related tables
# and backs them up with their writers paused; the newer cdb (1.10.2, or the candidate) opens the root and changes a
# table's format, which 1.9.0 then refuses; 1.9.0 restores the copy into a new root and answers the rows it held.
# Prints how long the restore took and which rows the rollback lost.
# Needs Java 25, curl, jq, signed-in gh and shasum. Leaves each run under build/backup-smoke for inspection.
set -euo pipefail
set -m

old_version=1.9.0
new_version=1.10.2
if [[ "$#" -gt 1 || ( "$#" == 1 && ! -r "$1" ) ]]; then
    echo "Usage: $0 [<readable candidate jar>]" >&2
    exit 2
fi
. "$(dirname "$0")/lib.sh"
make_work

old_jar="$work/old/cdb-$old_version.jar"
download_release "$old_version" "$work/old"
if [[ "$#" == 0 ]]; then
    new_label="v$new_version"
    new_jar="$work/new/cdb-$new_version.jar"
    download_release "$new_version" "$work/new"
else
    new_label="candidate ($1)"
    new_jar="$work/candidate.jar"
    cp -- "$1" "$new_jar"
fi

run() {
    expect_json "$1" "$(sql "$2")"
}

lines='SELECT o.id, l.item FROM orders o JOIN order_lines l ON o.id = l.order_id ORDER BY o.id'
before='[[1,"valve"],[2,"pump"]]'
after='[[1,"valve"],[2,"pump"],[3,"gauge"]]'

use_jar "$old_jar"
start_server "$work/root"
run '{"ddl":"OK"}' 'CREATE TABLE orders (ts TIMESTAMP, id LONG) TIMESTAMP(ts) PARTITION BY DAY'
run '{"ddl":"OK"}' 'CREATE TABLE order_lines (ts TIMESTAMP, order_id LONG, item VARCHAR) TIMESTAMP(ts) PARTITION BY DAY'
run '{"dml":"OK","updated":2}' "INSERT INTO orders VALUES ('2026-01-01T00:00:00Z', 1), ('2026-01-02T00:00:00Z', 2)"
run '{"dml":"OK","updated":2}' "INSERT INTO order_lines VALUES ('2026-01-01T00:00:00Z', 1, 'valve'),
    ('2026-01-02T00:00:00Z', 2, 'pump')"
# No writer runs here, so both tables are copied at the same moment of the application's work.
backup="$work/before-upgrade"
run '{"dml":"OK","updated":2}' "BACKUP TO '${backup//\'/\'\'}'"
stop_server

use_jar "$new_jar"
start_server "$work/root"
expect_json "$before" "$(sql "$lines")" .dataset
run '{"dml":"OK","updated":1}' "INSERT INTO orders VALUES ('2026-01-03T00:00:00Z', 3)"
run '{"dml":"OK","updated":1}' "INSERT INTO order_lines VALUES ('2026-01-03T00:00:00Z', 3, 'gauge')"
sql 'ALTER TABLE orders ADD COLUMN device_ts TIMESTAMP_NS' >/dev/null
expect_json "$after" "$(sql "$lines")" .dataset
stop_server

use_jar "$old_jar"
if start_server "$work/root" 2>/dev/null; then
    echo "cdb $old_version started on a root holding a table in a format it does not know." >&2
    exit 1
fi
stop_server 2>/dev/null || :
if ! grep -q 'refuse table of unknown format' "$work/root.log"; then
    echo "cdb $old_version did not start, and not over the table's format. See $work/root.log." >&2
    exit 1
fi

started=$SECONDS
"${cdb[@]}" --restore "$backup" "$work/rolled-back"
start_server "$work/rolled-back"
expect_json "$before" "$(sql "$lines")" .dataset
recovery=$((SECONDS - started))
stop_server

echo "cdb v$old_version does not start on the root after $new_label changed a table's format."
echo "Rollback to v$old_version passed in $recovery s. Kept orders 1 and 2; lost order 3, written after the backup."
