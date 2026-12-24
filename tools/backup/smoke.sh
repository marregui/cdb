#!/usr/bin/env bash
# Usage: tools/backup/smoke.sh [--nanoseconds <candidate-jar>]
# Needs Java 25, curl and jq. The release check also needs signed-in gh and shasum.
# Leaves each run under build/backup-smoke for inspection.
set -euo pipefail
set -m

case "$#" in
    0)
        version=1.11.0
        build_label="v$version"
        timestamp_type=TIMESTAMP
        first='2026-01-01T00:00:00.123456Z'
        second='2026-01-01T00:00:00.123457Z'
        third='2026-01-02T00:00:00.987654Z'
        fourth='2026-01-02T00:00:00.987655Z'
        ;;
    2)
        if [[ "$1" != --nanoseconds || ! -f "$2" || ! -r "$2" ]]; then
            echo "Usage: $0 [--nanoseconds <readable candidate jar>]" >&2
            exit 2
        fi
        build_label="candidate ($2)"
        timestamp_type=TIMESTAMP_NS
        first='2026-01-01T00:00:00.123456001Z'
        second='2026-01-01T00:00:00.123456999Z'
        third='2026-01-02T00:00:00.987654321Z'
        fourth='2026-01-02T00:00:00.987654322Z'
        ;;
    *)
        echo "Usage: $0 [--nanoseconds <readable candidate jar>]" >&2
        exit 2
        ;;
esac

. "$(dirname "$0")/lib.sh"
make_work

if [[ "$#" == 0 ]]; then
    jar="$work/cdb-$version.jar"
    download_release "$version" "$work"
else
    # Use one stable classpath entry even if the supplied path contains a Java classpath separator.
    jar="$work/candidate.jar"
    cp -- "$2" "$jar"
fi
use_jar "$jar"

select_rows='SELECT ts, sensor, reading FROM readings ORDER BY ts'
expected_rows="$(cat <<EOF
{
  "columns":[{"name":"ts","type":"$timestamp_type"},{"name":"sensor","type":"SYMBOL"},{"name":"reading","type":"DOUBLE"}],
  "timestamp":0,
  "dataset":[
    ["$first","a",1.25],
    ["$second","a",null],
    ["$third","b",-2.5]
  ],
  "count":3
}
EOF
)"

start_server "$work/source"
reply="$(sql "CREATE TABLE readings (ts $timestamp_type, sensor SYMBOL, reading DOUBLE)
    TIMESTAMP(ts) PARTITION BY DAY")"
expect_json '{"ddl":"OK"}' "$reply"
reply="$(sql "INSERT INTO readings VALUES
    ('$first', 'a', 1.25),
    ('$second', 'a', NULL),
    ('$third', 'b', -2.5)")"
expect_json '{"dml":"OK","updated":3}' "$reply"
reply="$(sql "$select_rows")"
expect_json "$expected_rows" "$reply" '{columns, timestamp, dataset, count}'

backup="$work/backup"
reply="$(sql "BACKUP TO '${backup//\'/\'\'}'")"
expect_json '{"dml":"OK","updated":1}' "$reply"
reply="$(sql "INSERT INTO readings VALUES ('$fourth', 'b', 3)")"
expect_json '{"dml":"OK","updated":1}' "$reply"
stop_server

"${cdb[@]}" --restore "$backup" "$work/restored"
start_server "$work/restored"
reply="$(sql "$select_rows")"
expect_json "$expected_rows" "$reply" '{columns, timestamp, dataset, count}'
stop_server

echo "cdb $build_label backup/restore passed. Restored exactly three $timestamp_type rows."
