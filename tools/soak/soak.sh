#!/usr/bin/env bash
# Usage: tools/soak/soak.sh [options] <jar> <seconds> <seed>
# Runs a mixed load against a cdb server of its own, checks what the server holds at the end, prints a table and writes
# result.json. The mix, the checks and how to read the numbers: docs/soak.md. Exits 0 when every check passed, 1 when
# one failed, 2 on wrong arguments, and 3 when none failed but this machine was too slow for the run to prove one.
#   --heap-mib N        the server's heap (1024)
#   --storage-mib N     the server's --storage-limit, and the budget of the data folder (512)
#   --resident-mib N    the budget of the server's resident memory (2048)
#   --drift-floor-ms N  the median of a kind of request in the last quarter may always be this high (250)
#   --out DIR           where the run's folder goes (build)
#   --keep              keep the data, the backup and the restored copy
#   --break WHAT        spoil the run on purpose, to see its check fail: row sends one row less than planned, backup
#                       removes a file from the backup, restore empties the restored tables
# <seconds> is 40 to 28800. Rows live 48 minutes of the run, and what is sent around the kill must outlive its end.
# Needs Java 25 and the jar.
set -euo pipefail
set -m

usage() {
    sed -n '2,/^# Needs/s/^# \{0,1\}//p' "$0" >&2
    exit 2
}

heap_mib=1024
storage_mib=512
# the heap, and as much again for mapped column files and memory outside the heap
resident_mib=2048
# a busy laptop moved a median from 22 to 96 ms; a request that takes longer than this is slow to a person
drift_floor_ms=250
out=
keep=
spoil=
while [[ "${1:-}" == --* ]]; do
    if [[ "$1" == --keep ]]; then
        keep=1
        shift
        continue
    fi
    [[ "$#" -ge 2 ]] || usage
    case "$1" in
        --heap-mib) heap_mib="$2" ;;
        --storage-mib) storage_mib="$2" ;;
        --resident-mib) resident_mib="$2" ;;
        --drift-floor-ms) [[ "$2" =~ ^[0-9]{1,9}$ ]] || usage; drift_floor_ms="$2" ;;
        --out) mkdir -p "$2"; out="$(cd "$2" && pwd)" ;;
        --break) spoil="$2" ;;
        *) usage ;;
    esac
    shift 2
done
[[ "$#" == 3 && -r "$1" && "$2" =~ ^[1-9][0-9]{0,8}$ && "$3" =~ ^-?[0-9]{1,18}$ ]] || usage
for number in "$heap_mib" "$storage_mib" "$resident_mib"; do
    [[ "$number" =~ ^[0-9]{1,9}$ ]] || usage
done
[[ -z "$spoil" || "$spoil" == row || "$spoil" == backup || "$spoil" == restore ]] || usage
# a shorter run has no last quarter to speak of: its reports come every 2 s
[[ "$2" -ge 40 ]] || { echo "A soak needs at least 40 seconds." >&2; exit 2; }
# the plan of the kill, the late rows and the time to live is computed for runs up to this long
[[ "$2" -le 28800 ]] || { echo "A soak runs for at most 28800 seconds." >&2; exit 2; }

. "$(dirname "$0")/../backup/lib.sh"
make_work soak "$out"
jar="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
data="$work/db"
backup="$work/backup"
handled=0
starts=0

# Replaces lib.sh's exit trap: every process this run started ends, whichever step a signal met, then the data goes.
# shellcheck disable=SC2329
finish() {
    local status=$?
    local pid attempt
    trap '' INT TERM
    set +e
    for pid in $(jobs -p); do
        kill -KILL "$pid" 2>/dev/null
    done
    wait 2>/dev/null
    if [[ -z "$keep" ]]; then
        nohup rm -rf -- "$work/auth" "$data" "$backup" "$work/restored" "$work/commands" "$work/answers" \
            >/dev/null 2>&1 &
        pid=$!
        # thousands of files: a busy disk took 25 s, and after a signal nobody should wait that long for the prompt
        for ((attempt=0; attempt<50; attempt++)); do
            [[ "$status" == 130 || "$status" == 143 ]] || break
            kill -0 "$pid" 2>/dev/null || break
            sleep .1
        done
        if [[ "$attempt" == 50 ]]; then
            echo "Process $pid is still removing the data in $work." >&2
        else
            wait "$pid"
        fi
    fi
    exit "$status"
}
trap finish EXIT

# Starts a server on root $1 and tells the client where it listens, or that it did not start. Each start has its own
# logs, in English: the client looks for the JVM's words in them.
serve() {
    local pg_port
    starts=$((starts + 1))
    use_jar "$jar" -Duser.language=en "-Xmx${heap_mib}m" "-Xlog:gc:file=$work/gc-$starts.log"
    # start_server reads the log at once, maybe before the server's shell has made it
    : >"$1.log"
    # three threads for queries: a query then runs in parallel, as on a server that has cores to spare
    start_server "$1" --auth-dir "$work/auth" --pg-port 0 --storage-limit "${storage_mib}m" --query-threads 3 ||
        { echo failed >&4; return; }
    pg_port="$(sed -n 's/^cdb serving .*, pgPort=\([0-9][0-9]*\).*/\1/p' "$1.log")"
    echo "started $port $pg_port $server_pid" >&4
}

restore() {
    local victim
    if ! stop_server; then
        echo "SEVERE: the server did not stop, so nothing was restored" >"$work/restore.log"
        return 1
    fi
    if [[ "$spoil" == backup ]]; then
        victim="$(find "$backup" -type f -name '*.d' | sort | sed -n 1p)"
        echo "Removing $victim from the backup." >&2
        rm -- "$victim"
    fi
    use_jar "$jar" -Duser.language=en
    # a signal ends a wait at once, and a command in the foreground only when it is over
    "${cdb[@]}" --restore "$backup" "$work/restored" >"$work/restore.log" 2>&1 &
    wait $!
}

mkdir "$work/auth"
# plain files, which each side can look into without blocking: in bash 3.2 a signal can hang a read that has a timeout
: >"$work/commands"
exec 4>"$work/answers"
java -Xmx512m -Duser.language=en "$(dirname "$0")/Soak.java" \
    work="$work" data="$data" backup="$backup" secret="$work/auth/secret" \
    jar="$(basename "$jar")" seconds="$2" seed="$3" heap-mib="$heap_mib" storage-mib="$storage_mib" \
    resident-mib="$resident_mib" drift-floor-ms="$drift_floor_ms" break="$spoil" \
    <"$work/answers" >"$work/commands" 4>&- &
client_pid=$!
# after the client, which reports a server that does not start
serve "$data"

# the client asks; it ends when it has checked everything
while kill -0 "$client_pid" 2>/dev/null; do
    sleep .1
    command="$(sed -n "$((handled + 1))p" "$work/commands")"
    case "$command" in
        kill)
            handled=$((handled + 1))
            # a server that is gone already is the client's to report
            kill_server || :
            mv "$data.log" "$work/db-before-the-kill.log"
            echo restarting >&4
            serve "$data"
            ;;
        restore)
            handled=$((handled + 1))
            if restore; then
                echo restored >&4
                serve "$work/restored"
            else
                echo failed >&4
            fi
            ;;
    esac
done
status=0
wait "$client_pid" || status=$?
[[ ! -e "$work/result.json" ]] || echo "Results: $work/result.json"
exit "$status"
