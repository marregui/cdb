# Sourced by the backup scripts: a run's work directory, release jars, and one cdb server at a time.
# The caller sets -euo pipefail, and -m, which keeps the server in its own job so a stop signal is scoped to the run.

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ "$repo" == *:* ]]; then
    echo "The checkout path cannot contain a Java classpath separator." >&2
    exit 2
fi

# Makes the run's folder and names it in work.
make_work() {
    mkdir -p "$repo/build/backup-smoke"
    work="$(mktemp -d "$repo/build/backup-smoke/run.XXXXXXXX")"
    echo "Backup smoke work directory: $work"
}

# Downloads the jar of release $1 into folder $2 and checks its checksum.
download_release() {
    gh release download "v$1" -R marregui/cdb -p "cdb-$1.jar" -p SHA256SUMS -D "$2"
    (cd "$2" && shasum -a 256 -c SHA256SUMS)
}

# Runs the next servers and restores from jar $1.
use_jar() {
    cdb=(java --enable-native-access=ALL-UNNAMED -cp "$1" dev.marregui.cdb.CdbServe)
}

server_pid=
server_root=
port=

stop_server() {
    local pid="$server_pid" status=0 attempt command
    [[ -n "$pid" ]] || return 0
    server_pid=
    if [[ "$(jobs -p %+ 2>/dev/null)" == "$pid" ]]; then
        command="$(/bin/ps -p "$pid" -o command=)" || command=
        if [[ "$command" != *"dev.marregui.cdb.CdbServe $server_root "* ]]; then
            echo "Cannot confirm ownership of cdb process $pid for $server_root." >&2
            return 1
        fi
        # This is the only background job. Job control also checks ownership when sending the signal.
        kill -TERM %+ 2>/dev/null || :
        # Allow 12 seconds for cdb's 10-second shutdown hook.
        for ((attempt=0; attempt<120; attempt++)); do
            kill -0 %+ 2>/dev/null || break
            sleep .1
        done
        if kill -0 %+ 2>/dev/null; then
            echo "cdb did not stop for $server_root. See $server_root.log." >&2
            kill -KILL %+ 2>/dev/null || :
            return 1
        fi
    fi
    wait "$pid" || status=$?
    [[ "$status" == 0 || "$status" == 143 ]]
}

cleanup() {
    local status=$?
    if ! stop_server && [[ "$status" == 0 ]]; then
        status=1
    fi
    exit "$status"
}

trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

start_server() {
    local root="$1" log="$1.log" attempt
    server_root="$root"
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
    curl --silent --show-error --fail --noproxy '*' --max-time 10 \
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
