#!/usr/bin/env bash
# Runs the README's shell blocks in order, checks Grafana's answers for both panels, then runs the README's cleanup.
# SMOKE_DIR: a fresh folder for the demo (the README's DEMO). The README's first block builds cdb's image from this
# clone, so the example runs against the commit checked out.
set -euo pipefail
cd "$(dirname "$0")"
: "${SMOKE_DIR:?SMOKE_DIR names a fresh folder for the demo}"
steps="$SMOKE_DIR.steps"
mkdir "$steps"

awk -v dir="$steps" '/^```sh$/ { n++; on = 1; next } /^```$/ { on = 0; next } on { print > (dir "/" n ".sh") }' README.md
[ "$(ls "$steps" | wc -l)" -eq 4 ] || { echo "README has $(ls "$steps" | wc -l) sh blocks, expected 4" >&2; exit 1; }

# Each replacement must match exactly one line, so a README change that breaks the script fails here
replace() {
    [ "$(grep -c -- "$2" "$1")" -eq 1 ] || { echo "$1: expected one line matching $2" >&2; exit 1; }
    sed -i.bak "s|$2|$3|" "$1"
}
replace "$steps/1.sh" '^DEMO=.*' 'DEMO="$SMOKE_DIR"'

finish() {
    status=$?
    if [ "$status" -ne 0 ]; then
        docker logs --tail 50 cdb-demo-db 2>&1 || true
        docker logs --tail 50 cdb-demo-grafana 2>&1 || true
    fi
    set +e
    source "$steps/4.sh"
    rm -r "$steps"
    exit "$status"
}
trap finish EXIT

source "$steps/1.sh"
source "$steps/2.sh"
source "$steps/3.sh"
node grafana-check.mjs http://127.0.0.1:3000 3600
