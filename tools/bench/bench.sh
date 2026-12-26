#!/usr/bin/env bash
# Fetch the versions of the benchmark page, check them, and run tools/bench/bench.py with the arguments given.
# Usage: tools/bench/bench.sh [bench.py's options]      e.g. tools/bench/bench.sh --rows 1000000 --rounds 1
# Needs Java 25, Python 3.13 or later, curl and Docker, on Linux x86-64 or macOS arm64. Downloads go to bench-work/versions; BENCH_CDB_JAR runs another cdb.
set -euo pipefail

cdb=1.14.0
questdb=10.4.0
duckdb=2.0.1
influxdb=3.12.4
sqlite=3.55.0.0 # the version of apsw, which holds the SQLite of the same number
psycopg=3.3.11
# TimescaleDB 2.32.3 on PostgreSQL 18.7, for both processors
timescaledb=timescale/timescaledb-ha@sha256:cc6bd9c12357c7434219f0be607d7731fe19a68e529d1d97ac58077505ab1067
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
  4a6bba5c78542d5824457a7e6a167517f5f67b1505d7e435b056600ff661e3bf
if [[ "$(uname -sm)" == "Linux x86_64" ]]; then
  distribution="questdb-$questdb-rt-linux-x86-64"
  sum=4bc7d3a7f924c205da2c9d08ea3a613569afbc25cebe886d9da403157d64a6a3
  influx_platform=linux_amd64
  influx_sum=f5462c7abf696e90713de1d0ba8523ee3e56ee7941e36e52aad28367d13febab
else
  distribution="questdb-$questdb-no-jre-bin"
  sum=cd3705c576ccb25ed6140eb44e8887b0e4eec42ba9f4040569fcb00cd6ea04f9
  influx_platform=darwin_arm64
  influx_sum=375962ae864eafbabbcad7ecdcfd6a865a6da49b39070c9b493761772cb07812
fi
fetch "https://github.com/questdb/questdb/releases/download/$questdb/$distribution.tar.gz" "$sum"
influx="influxdb3-core-$influxdb"
fetch "https://dl.influxdata.com/influxdb/releases/${influx}_$influx_platform.tar.gz" "$influx_sum"

unpack() { # archive, the folder it holds
  [[ -d "$versions/$2" ]] && return
  # unpacked beside its place, so an interrupted run leaves no half a distribution
  mkdir -p "$versions/unpacking"
  tar -xzf "$versions/$1" -C "$versions/unpacking"
  mv "$versions/unpacking/$2" "$versions/$2"
}
unpack "$distribution.tar.gz" "$distribution"
unpack "${influx}_$influx_platform.tar.gz" "$influx"
docker pull --quiet "$timescaledb" >&2
[[ -x "$versions/python/bin/python" ]] || python3 -m venv "$versions/python"
"$versions/python/bin/pip" install --quiet --disable-pip-version-check \
  "duckdb==$duckdb" "apsw==$sqlite" "psycopg[binary]==$psycopg"

# a store keeps many files open
ulimit -n "$(ulimit -Hn)" 2>/dev/null || ulimit -n 8192
exec "$versions/python/bin/python" "$here/bench.py" --cdb "${BENCH_CDB_JAR:-$versions/cdb-$cdb.jar}" \
  --questdb "$versions/$distribution" --influxdb "$versions/$influx" --timescaledb "$timescaledb" "$@"
