#!/usr/bin/env bash
# Writes the storage-compatibility fixtures CompatTest opens: for each cdb release, downloads its jar from GitHub,
# checks it against the release's SHA256SUMS, writes a data root with that jar (tools/compat/fixture.jsh), and copies
# the closed root and its EXPECTED file to engine/src/test/resources/compat/<version>/.
#
# Usage: tools/compat/make-fixtures.sh [version ...]   (no version: every release below)
# Needs gh (signed in), jshell 25 and shasum. CDB_COMPAT_SCRATCH names the download and work folder
# (default build/compat-fixtures); the test run itself needs none of this, only the committed fixtures.
set -euo pipefail

RELEASES="1.0.0 1.1.0 1.2.0 1.3.0 1.4.0 1.5.0 1.5.1 1.5.2 1.5.3 1.6.0 1.7.0 1.8.0 1.9.0 1.10.0 1.10.1 1.10.2 1.11.0 1.12.0 1.13.0 1.14.0 1.15.0 1.16.0 1.17.0"
# DETACH ... TO PARQUET exists from this release on; a fixture from it or later must hold a Parquet partition
PARQUET_SINCE="1.3.0"
# UUID, array and generated columns exist from the first of these on, BINARY from the second; a fixture must hold them
GENERATED_SINCE="1.12.0"
BINARY_SINCE="1.14.0"
# a fixture from this release on must hold two compressed days, one of which CompatTest updates
COMPRESSED_SINCE="1.15.0"
# a fixture from this release on must hold a materialised view
VIEW_SINCE="1.16.0"
# a BOOLEAN column a fixture makes from this release on keeps a missing value as NULL
NULL_BOOLEAN_SINCE="1.17.0"
# the whole compat resource folder stays small enough to keep in the repository
MAX_KB=4096

repo="$(cd "$(dirname "$0")/../.." && pwd)"
scratch="${CDB_COMPAT_SCRATCH:-$repo/build/compat-fixtures}"
resources="$repo/engine/src/test/resources/compat"
script="$repo/tools/compat/fixture.jsh"

# true when version $1 is at least version $2 (both major.minor.patch)
at_least() {
    local a b
    a=$(echo "$1" | awk -F. '{ printf "%05d%05d%05d", $1, $2, $3 }')
    b=$(echo "$2" | awk -F. '{ printf "%05d%05d%05d", $1, $2, $3 }')
    [[ "$a" > "$b" || "$a" == "$b" ]]
}

make_one() {
    local ver="$1"
    local work="$scratch/$ver"
    local jar="cdb-$ver.jar"
    echo "== cdb $ver"
    rm -rf "$work"
    mkdir -p "$work"
    gh release download "v$ver" -R marregui/cdb -p "$jar" -p SHA256SUMS -D "$work"
    (cd "$work" && /usr/bin/grep " $jar\$" SHA256SUMS | shasum -a 256 -c -)
    CDB_COMPAT_ROOT="$work/root" CDB_COMPAT_EXPECTED="$work/EXPECTED" CDB_COMPAT_RELEASE="$ver" \
        jshell -q --class-path "$work/$jar" -R--enable-native-access=ALL-UNNAMED "$script"
    if at_least "$ver" "$PARQUET_SINCE" && /usr/bin/grep -qx 'parquet=none' "$work/EXPECTED"; then
        echo "cdb $ver refused DETACH ... TO PARQUET, which exists since $PARQUET_SINCE" >&2
        exit 1
    fi
    if at_least "$ver" "$GENERATED_SINCE" && /usr/bin/grep -qx 'generated=none' "$work/EXPECTED"; then
        echo "cdb $ver refused a UUID, an array or a generated column, which exist since $GENERATED_SINCE" >&2
        exit 1
    fi
    if at_least "$ver" "$BINARY_SINCE" && ! /usr/bin/grep -q '^columns=.*,bin:BINARY' "$work/EXPECTED"; then
        echo "cdb $ver refused a BINARY column, which exists since $BINARY_SINCE" >&2
        exit 1
    fi
    if at_least "$ver" "$COMPRESSED_SINCE" && ! /usr/bin/grep -qx 'compressed=2026-01-02,2026-01-03' "$work/EXPECTED"; then
        echo "cdb $ver did not compress both days, which it can since $COMPRESSED_SINCE" >&2
        exit 1
    fi
    if at_least "$ver" "$VIEW_SINCE" && /usr/bin/grep -qx 'view=none' "$work/EXPECTED"; then
        echo "cdb $ver refused a materialized view, which exists since $VIEW_SINCE" >&2
        exit 1
    fi
    if at_least "$ver" "$NULL_BOOLEAN_SINCE" && ! /usr/bin/grep -qx 'col=b:BOOLEAN:nullable' "$work/root/compat/_meta"; then
        echo "cdb $ver made a BOOLEAN column without NULL, which it has since $NULL_BOOLEAN_SINCE" >&2
        exit 1
    fi
    rm -rf "${resources:?}/$ver"
    mkdir -p "$resources/$ver"
    cp -R "$work/root" "$resources/$ver/root"
    cp "$work/EXPECTED" "$resources/$ver/EXPECTED"
}

if [[ $# -gt 0 ]]; then
    versions="$*"
else
    versions="$RELEASES"
fi
mkdir -p "$scratch" "$resources"
for ver in $versions; do
    make_one "$ver"
done
size=$(du -sk "$resources" | awk '{ print $1 }')
echo "compat fixtures: ${size} KB"
if [[ "$size" -gt "$MAX_KB" ]]; then
    echo "compat fixtures exceed ${MAX_KB} KB" >&2
    exit 1
fi
