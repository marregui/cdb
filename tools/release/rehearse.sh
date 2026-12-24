#!/usr/bin/env bash
# Usage: tools/release/rehearse.sh <candidate-jar> [<candidate-image>]
# Puts the files a release would publish through the failures a user meets, the jar first, then the image:
#   1. a hard restart: the server is killed while a client writes, and every answered row is there after a restart
#   2. a lost reply: the client leaves without reading the answer and sends the row again; with dedup keys it is stored once
#   3. an upgrade: the previous release is killed with commits in its log, and the candidate opens them
#   4. a restore: a backup taken while serving comes back with exactly the rows it held
#   5. a full disk: a write is refused, reads go on, a killed server starts again, and writes resume once space is free
# Needs Java 25, curl, jq, signed-in gh (or GH_TOKEN) and shasum; the image needs Docker. The full disk is a small one
# of its own: a tmpfs mounted with sudo on Linux, a disk image on macOS. Docker on macOS shows a container the Mac's free
# space, not the small disk's, so there the image skips the full disk. Leaves each run under build/release-rehearsal.
set -euo pipefail
set -m

# the latest release: what a user upgrades from
previous_version=1.10.2
if [[ "$#" -lt 1 || "$#" -gt 2 || ! -r "$1" ]]; then
    echo "Usage: $0 <readable candidate jar> [<candidate image>]" >&2
    exit 2
fi
. "$(dirname "$0")/../backup/lib.sh"
make_work release-rehearsal

candidate_jar="$work/candidate.jar"
cp -- "$1" "$candidate_jar"
image="${2:-}"
previous_jar="$work/previous/cdb-$previous_version.jar"
download_release "$previous_version" "$work/previous"

container="cdb-rehearsal-$$"
disk=
disk_device=

# Replaces lib.sh's exit trap: a server a failed step left goes first, then the disk under it.
finish() {
    local status=$?
    set +e
    [[ -z "$server_pid" ]] || kill_server
    [[ -z "$image" ]] || docker rm --force "$container" >/dev/null 2>&1
    [[ -z "$disk" ]] || remove_small_disk || echo "Could not remove the small disk $disk." >&2
    exit "$status"
}
trap finish EXIT

# A data folder $1 holds the store in db and the secrets in auth, for the jar as for the image.
start() {
    local folder="$1" attempt
    mkdir -p "$folder/db" "$folder/auth"
    if [[ "$kind" == jar ]]; then
        start_server "$folder/db" --auth-dir "$folder/auth"
    else
        docker run --detach --name "$container" --user "$(id -u):$(id -g)" --publish 127.0.0.1::9000 \
            --volume "$folder:/data" "$image" --query-threads 0 >/dev/null
        for ((attempt=0; attempt<200; attempt++)); do
            [[ "$(docker logs "$container" 2>&1)" != *"cdb serving "* ]] || break
            sleep .1
        done
        if [[ "$(docker logs "$container" 2>&1)" != *"cdb serving "* ]]; then
            docker logs "$container" >&2
            echo "The image did not start on $folder." >&2
            return 1
        fi
        port="$(docker port "$container" 9000/tcp | sed -n '1s/.*://p')"
    fi
    secret="$(cat "$folder/auth/secret")"
}

stop() {
    local code
    if [[ "$kind" == jar ]]; then
        stop_server
    else
        docker stop --timeout 70 "$container" >/dev/null
        code="$(docker inspect --format '{{.State.ExitCode}}' "$container")"
        docker rm "$container" >/dev/null
        # 143 is a JVM ended by TERM; 137 is Docker's kill, once the time was up
        [[ "$code" == 143 || "$code" == 0 ]] || { echo "The image did not stop by itself: exit $code." >&2; return 1; }
    fi
}

hard_kill() {
    if [[ "$kind" == jar ]]; then
        kill_server
    else
        docker kill "$container" >/dev/null
        docker rm "$container" >/dev/null
    fi
}

# Runs statement $2 and checks that its answer is $1.
run() {
    expect_json "$1" "$(sql "$2")"
}

# Checks that query $2 returns rows $1.
rows() {
    expect_json "$1" "$(sql "$2")" .dataset
}

# Sends statement $1 on descriptor 3 and leaves its answer unread.
send_only() {
    exec 3<>"/dev/tcp/127.0.0.1/$port"
    printf 'POST /query HTTP/1.1\r\nHost: 127.0.0.1:%d\r\nAuthorization: Bearer %s\r\nContent-Length: %d\r\n\r\n%s' \
        "$port" "$secret" "${#1}" "$1" >&3
}

# Waits until query $2 returns rows $1.
await_rows() {
    local attempt
    for ((attempt=0; attempt<100; attempt++)); do
        rows "$1" "$2" 2>/dev/null && return 0
        sleep .1
    done
    rows "$1" "$2"
}

# Mounts an empty disk of 256 MB: cdb keeps 64 MiB of it free.
make_small_disk() {
    if [[ "$(uname)" == Darwin ]]; then
        hdiutil create -quiet -size 256m -fs APFS -volname "cdb-rehearsal-$$" "$work/small.dmg"
        disk_device="$(hdiutil attach -nobrowse "$work/small.dmg" | sed -n '1s/[[:space:]].*//p')"
        disk="/Volumes/cdb-rehearsal-$$"
    else
        mkdir "$work/small"
        sudo mount -t tmpfs -o "size=256m,uid=$(id -u),gid=$(id -g)" tmpfs "$work/small"
        disk="$work/small"
    fi
}

remove_small_disk() {
    if [[ "$(uname)" == Darwin ]]; then
        hdiutil detach -quiet "$disk_device"
        rm "$work/small.dmg"
    else
        sudo umount "$disk"
        rmdir "$disk"
    fi
    disk=
}

hard_restart() {
    local folder="$work/$kind-restart" answered="$work/$kind-answered" writer last count
    start "$folder"
    run '{"ddl":"OK"}' 'CREATE TABLE readings (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY'
    # writes one row after another, noting each once it is answered, until the server is gone
    : >"$answered"
    (for ((n=1; n<=100000; n++)); do
        [[ "$(sql "INSERT INTO readings VALUES ($n, $n)")" == '{"dml":"OK","updated":1}' ]] || exit 0
        echo "$n" >>"$answered"
    done) >/dev/null 2>&1 &
    writer=$!
    while [[ "$(wc -l <"$answered")" -lt 50 ]]; do
        kill -0 "$writer" 2>/dev/null || { echo "The writer stopped before the kill." >&2; return 1; }
        sleep .05
    done
    hard_kill
    wait "$writer" || :
    last="$(tail -n 1 "$answered")"
    start "$folder"
    # the row in flight was never answered: it may be there or not
    count="$(sql 'SELECT count() FROM readings' | jq '.dataset[0][0]')"
    if [[ "$count" != "$last" && "$count" != "$((last + 1))" ]]; then
        echo "$last rows were answered, $count are there." >&2
        return 1
    fi
    rows "[[$count,1,$count,$count]]" 'SELECT count(), min(n), max(n), count_distinct(n) FROM readings'
    run '{"dml":"OK","updated":1}' 'INSERT INTO readings VALUES (100001, 100001)'
    stop
    echo "$kind: hard restart passed. $last answered rows kept; $((count - last)) of 1 in flight."
}

lost_reply() {
    local table keys stored
    start "$work/$kind-reply"
    for table in once twice; do
        keys=
        stored=2
        [[ "$table" == twice ]] || { keys=' DEDUP UPSERT KEYS(ts, sensor)'; stored=1; }
        run '{"ddl":"OK"}' "CREATE TABLE $table (ts TIMESTAMP, sensor SYMBOL, n LONG) TIMESTAMP(ts) PARTITION BY DAY$keys"
        send_only "INSERT INTO $table VALUES (1, 'a', 7)"
        await_rows '[[1]]' "SELECT count() FROM $table"
        exec 3>&-
        run '{"dml":"OK","updated":1}' "INSERT INTO $table VALUES (1, 'a', 7)"
        # without dedup keys the retry adds a row, which shows that the first one was stored
        rows "[[$stored,7]]" "SELECT count(), max(n) FROM $table"
    done
    stop
    echo "$kind: lost reply passed. The row sent twice is stored once with dedup keys."
}

upgrade() {
    local folder="$work/$kind-upgrade" candidate="$kind" n logged
    kind=jar
    use_jar "$previous_jar"
    start "$folder"
    run '{"ddl":"OK"}' 'CREATE TABLE readings (ts TIMESTAMP, n LONG, note VARCHAR) TIMESTAMP(ts) PARTITION BY DAY'
    for ((n=1; n<=20; n++)); do
        run '{"dml":"OK","updated":1}' "INSERT INTO readings VALUES ($n, $n, 'before')"
    done
    logged="$(sql "SELECT log_bytes FROM storage() WHERE table_name = 'readings'" | jq '.dataset[0][0]')"
    hard_kill
    # an empty log is 16 bytes; 20 commits are about 1,000
    [[ "$logged" -gt 500 ]] || { echo "The previous release left no commits in its log: $logged bytes." >&2; return 1; }
    kind="$candidate"
    use_jar "$candidate_jar"
    start "$folder"
    rows '[[20,1,20]]' "SELECT count(), min(n), max(n) FROM readings WHERE note = 'before'"
    run '{"dml":"OK","updated":1}' "INSERT INTO readings VALUES (21, 21, 'after')"
    stop
    start "$folder"
    rows '[[21,21]]' 'SELECT count(), max(n) FROM readings'
    stop
    echo "$kind: upgrade from $previous_version passed. $logged bytes of log replayed, 20 rows kept."
}

restore() {
    local folder="$work/$kind-restore" seen="$work/$kind-restore"
    [[ "$kind" == jar ]] || seen=/data
    start "$folder"
    run '{"ddl":"OK"}' 'CREATE TABLE readings (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY'
    run '{"dml":"OK","updated":2}' "INSERT INTO readings VALUES ('2026-01-01', 1), ('2026-01-02', 2)"
    run '{"dml":"OK","updated":1}' "BACKUP TO '$seen/backup'"
    run '{"dml":"OK","updated":1}' "INSERT INTO readings VALUES ('2026-01-03', 3)"
    stop
    mkdir -p "$folder/restored/auth"
    if [[ "$kind" == jar ]]; then
        "${cdb[@]}" --restore "$folder/backup" "$folder/restored/db"
    else
        docker run --rm --user "$(id -u):$(id -g)" --volume "$folder:/data" --entrypoint /jre/bin/java "$image" \
            --enable-native-access=ALL-UNNAMED -cp /cdb.jar dev.marregui.cdb.CdbServe \
            --restore /data/backup /data/restored/db
    fi
    start "$folder/restored"
    rows '[[1],[2]]' 'SELECT n FROM readings ORDER BY n'
    stop
    echo "$kind: restore passed. Exactly the two rows of the backup are back."
}

full_disk() {
    local folder free_mib reply insert='INSERT INTO readings VALUES (2, 2)'
    if [[ "$kind" == image && "$(uname)" == Darwin ]]; then
        echo "image: full disk skipped. It needs Linux."
        return 0
    fi
    make_small_disk
    folder="$disk/data"
    start "$folder"
    run '{"ddl":"OK"}' 'CREATE TABLE readings (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY'
    run '{"dml":"OK","updated":1}' 'INSERT INTO readings VALUES (1, 1)'
    # another program's file leaves about 32 MiB, less than the 64 MiB cdb keeps free
    free_mib="$(df -Pk "$disk" | awk 'NR == 2 { print int($4 / 1024) }')"
    dd if=/dev/zero of="$disk/other" bs=1048576 count="$((free_mib - 32))" 2>/dev/null
    reply="$(curl --silent --noproxy '*' --max-time 10 --header "Authorization: Bearer $secret" \
        --data-binary "$insert" "http://127.0.0.1:$port/query")"
    if ! jq -e '.error | startswith("refuse write, the disk is nearly full")' <<<"$reply" >/dev/null; then
        echo "Expected a refusal on a full disk, got $reply" >&2
        return 1
    fi
    rows '[[1]]' 'SELECT n FROM readings'
    hard_kill
    start "$folder"
    rows '[[1]]' 'SELECT n FROM readings'
    rm "$disk/other"
    run '{"dml":"OK","updated":1}' "$insert"
    rows '[[1],[2]]' 'SELECT n FROM readings ORDER BY n'
    stop
    remove_small_disk
    echo "$kind: full disk passed. The write was refused, reads went on, and writes resumed."
}

for kind in jar ${image:+image}; do
    use_jar "$candidate_jar"
    hard_restart
    lost_reply
    upgrade
    restore
    full_disk
done

echo "The release rehearsal passed for the jar${image:+ and the image}."
