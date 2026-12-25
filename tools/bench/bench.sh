#!/usr/bin/env bash
# Fetch the versions of the benchmark page, check them, and run tools/bench/bench.py with the arguments given.
# Usage: tools/bench/bench.sh [bench.py's options]      e.g. tools/bench/bench.sh --rows 1000000 --rounds 1
# Needs Java 25, Python 3.13 or later and curl. Downloads go to bench-work/versions; BENCH_CDB_JAR runs another cdb.
set -euo pipefail

cdb=1.13.0
questdb=10.4.0
duckdb=2.0.1
here="$(cd "$(dirname "$0")" && pwd)"
versions="$PWD/bench-work/versions"
mkdir -p "$versions"

fetch() { # url, sha-256
  local file="$versions/${1##*/}"
  [[ -f "$file" ]] || curl -fsSL -o "$file.part" "$1"
  [[ -f "$file" ]] || mv "$file.part" "$file"
  echo "$2  $file" | shasum -a 256 -c - >&2
}

fetch "https://github.com/marregui/cdb/releases/download/v$cdb/cdb-$cdb.jar" \
  5c2f062ca5cb293ba92fc9549ae16cd9df25340c14eef60a9e24847422ad2ad2
if [[ "$(uname -sm)" == "Linux x86_64" ]]; then
  distribution="questdb-$questdb-rt-linux-x86-64"
  sum=4bc7d3a7f924c205da2c9d08ea3a613569afbc25cebe886d9da403157d64a6a3
else
  distribution="questdb-$questdb-no-jre-bin"
  sum=cd3705c576ccb25ed6140eb44e8887b0e4eec42ba9f4040569fcb00cd6ea04f9
fi
fetch "https://github.com/questdb/questdb/releases/download/$questdb/$distribution.tar.gz" "$sum"
if [[ ! -d "$versions/$distribution" ]]; then
  # unpacked beside its place, so an interrupted run leaves no half a distribution
  mkdir -p "$versions/unpacking"
  tar -xzf "$versions/$distribution.tar.gz" -C "$versions/unpacking"
  mv "$versions/unpacking/$distribution" "$versions/$distribution"
fi
[[ -x "$versions/python/bin/python" ]] || python3 -m venv "$versions/python"
"$versions/python/bin/pip" install --quiet --disable-pip-version-check "duckdb==$duckdb"

# a store keeps many files open
ulimit -n "$(ulimit -Hn)" 2>/dev/null || ulimit -n 8192
exec "$versions/python/bin/python" "$here/bench.py" --cdb "${BENCH_CDB_JAR:-$versions/cdb-$cdb.jar}" \
  --questdb "$versions/$distribution" "$@"
