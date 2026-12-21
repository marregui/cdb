#!/usr/bin/env bash
# Usage: tools/backup/smoke.sh
# Needs Java 25, signed-in gh, shasum, curl and jq. Leaves each run under build/backup-smoke for inspection.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
mkdir -p "$repo/build/backup-smoke"
work="$(mktemp -d "$repo/build/backup-smoke/run.XXXXXXXX")"
echo "Backup smoke work directory: $work"

version=1.9.0
jar="cdb-$version.jar"
gh release download "v$version" -R marregui/cdb -p "$jar" -p SHA256SUMS -D "$work"
(cd "$work" && shasum -a 256 -c SHA256SUMS)
cdb=(java --enable-native-access=ALL-UNNAMED -cp "$work/$jar" dev.marregui.cdb.CdbServe)

server_pid=
port=

stop_server() {
    local pid="$server_pid" status=0
    [[ -n "$pid" ]] || return 0
    server_pid=
    kill -TERM "$pid"
    wait "$pid" || status=$?
    [[ "$status" == 0 || "$status" == 143 ]]
}

trap stop_server EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

start_server() {
    local root="$1" log="$1.log" attempt
    "${cdb[@]}" "$root" 0 --bind 127.0.0.1 --query-threads 0 >"$log" 2>&1 &
    server_pid=$!
    for ((attempt=0; attempt<200; attempt++)); do
        port="$(sed -n 's/^cdb serving .*address=127\.0\.0\.1, port=\([0-9][0-9]*\),.*/\1/p' "$log")"
        [[ "$port" =~ ^[1-9][0-9]*$ ]] && return 0
        kill -0 "$server_pid" 2>/dev/null || break
        sleep .1
    done
    echo "cdb did not start for $root. See $log." >&2
    return 1
}

sql() {
    curl --silent --show-error --fail-with-body --noproxy '*' --max-time 10 \
        --get --data-urlencode "query=$1" "http://127.0.0.1:$port/exec"
}

expect_json() {
    local expected="$1" actual="$2" filter="${3:-.}"
    if ! jq -se --argjson expected "$expected" "length == 1 and (.[0] | ($filter) == \$expected)" \
            <<<"$actual" >/dev/null; then
        echo "Expected $expected, got $actual" >&2
        return 1
    fi
}

select_rows='SELECT ts, sensor, reading FROM readings ORDER BY ts'
expected_rows='{
  "columns":[{"name":"ts","type":"TIMESTAMP"},{"name":"sensor","type":"SYMBOL"},{"name":"reading","type":"DOUBLE"}],
  "timestamp":0,
  "dataset":[
    ["2026-01-01T00:00:00.123456Z","a",1.25],
    ["2026-01-01T00:00:00.123457Z","a",null],
    ["2026-01-02T00:00:00.987654Z","b",-2.5]
  ],
  "count":3
}'

start_server "$work/source"
reply="$(sql 'CREATE TABLE readings (ts TIMESTAMP, sensor SYMBOL, reading DOUBLE) TIMESTAMP(ts) PARTITION BY DAY')"
expect_json '{"ddl":"OK"}' "$reply"
reply="$(sql "INSERT INTO readings VALUES
    ('2026-01-01T00:00:00.123456Z', 'a', 1.25),
    ('2026-01-01T00:00:00.123457Z', 'a', NULL),
    ('2026-01-02T00:00:00.987654Z', 'b', -2.5)")"
expect_json '{"dml":"OK","updated":3}' "$reply"
reply="$(sql "$select_rows")"
expect_json "$expected_rows" "$reply" '{columns, timestamp, dataset, count}'

backup="$work/backup"
reply="$(sql "BACKUP TO '${backup//\'/\'\'}'")"
expect_json '{"dml":"OK","updated":1}' "$reply"
reply="$(sql "INSERT INTO readings VALUES ('2026-01-02T00:00:00.987655Z', 'b', 3)")"
expect_json '{"dml":"OK","updated":1}' "$reply"
stop_server

"${cdb[@]}" --restore "$backup" "$work/restored"
start_server "$work/restored"
reply="$(sql "$select_rows")"
expect_json "$expected_rows" "$reply" '{columns, timestamp, dataset, count}'
stop_server

echo "cdb v$version backup/restore passed. Restored exactly three rows at microsecond precision."
