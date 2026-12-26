#!/usr/bin/env bash
# Runs the README's shell blocks in order: start, check, log, query, stop. The first builds cdb's image from this clone, so
# the example runs against the commit checked out. The last removes the demo's data, so a demo already here is refused.
set -euo pipefail
cd "$(dirname "$0")"
if docker volume inspect cdb-demo_data > /dev/null 2>&1; then
    echo "a wind farm is already here; stop it first: docker compose down --volumes" >&2
    exit 1
fi
steps="$(mktemp -d "${RUNNER_TEMP:-$HOME}/cdb-demo-steps.XXXXXX")"

finish() {
    status=$?
    set +e
    if [ "$status" -ne 0 ]; then
        docker compose logs --tail 50
        docker compose down --volumes --rmi local
    fi
    rm -r "$steps"
    exit "$status"
}
trap finish EXIT

awk -v dir="$steps" '/^```sh$/ { n++; on = 1; next } /^```$/ { on = 0; next } on { print > (dir "/" n ".sh") }' README.md
blocks="$(find "$steps" -name '*.sh' | wc -l)"
[ "$blocks" -eq 5 ] || { echo "README has $blocks sh blocks, expected 5" >&2; exit 1; }

source "$steps/1.sh"
source "$steps/2.sh"
source "$steps/3.sh" | tee "$steps/log"
grep -q '"history":1036800' "$steps/log" || { echo "the farm did not log its history" >&2; exit 1; }
source "$steps/4.sh" | tee "$steps/answer"
grep -q '"count":3' "$steps/answer" || { echo "the README's query did not return three turbines" >&2; exit 1; }
source "$steps/5.sh"
