#!/usr/bin/env bash
# Usage: tools/release/formula.sh <version>
# Moves the Homebrew formula to a published release: its jar's address, and the checksum the release's SHA256SUMS gives.
set -euo pipefail

if [[ "$#" -ne 1 || ! "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "Usage: $0 <version>" >&2
    exit 2
fi
version="$1"
formula="$(dirname "$0")/../../Formula/cdb-server.rb"
release="https://github.com/marregui/cdb/releases/download/v$version"
sums="$(curl --fail --silent --show-error --location "$release/SHA256SUMS")"
sha="$(awk -v jar="cdb-$version.jar" '$2 == jar { print $1 }' <<< "$sums")"
if [[ ! "$sha" =~ ^[0-9a-f]{64}$ ]]; then
    echo "SHA256SUMS of $version names no cdb-$version.jar." >&2
    exit 1
fi
sed -e "s|^  url \".*\"$|  url \"$release/cdb-$version.jar\"|" -e "s|^  sha256 \".*\"$|  sha256 \"$sha\"|" \
    "$formula" > "$formula.new"
mv "$formula.new" "$formula"
