#!/usr/bin/env bash
# Build a GridGain 9 image from a source checkout that has the EXECUTE patch (with COLOCATE) applied, and print how to run it.
#   GG_SOURCE=/path/to/gridgain-9 ./build-patched-image.sh
# The patch is ../implementation/GG-9-WASM-Sybase/gridgain-9-execute-statement.patch; apply it to the checkout first:
#   git -C "$GG_SOURCE" apply <patch>
set -euo pipefail
cd "$(dirname "$0")"
: "${GG_SOURCE:?set GG_SOURCE to a GridGain 9 checkout}"
grep -q "SqlExecute" "$GG_SOURCE/modules/sql-engine/src/main/codegen/config.fmpp" \
    || { echo "the EXECUTE patch is not applied to $GG_SOURCE"; exit 1; }
if [[ -z "${JAVA_HOME:-}" && "$(uname -s)" == Darwin ]]; then JAVA_HOME=$(/usr/libexec/java_home -v 21); export JAVA_HOME; fi
"$GG_SOURCE/gradlew" -p "$GG_SOURCE" :packaging-db:distZip --console=plain
zip=$(ls -t "$GG_SOURCE"/packaging/db/build/distributions/gridgain9-db-*.zip | head -1)
rm -rf dist && mkdir dist
unzip -q "$zip" -d dist/unzipped
mv dist/unzipped/*/lib dist/lib && rm -rf dist/unzipped
echo "built from $(basename "$zip"): $(ls dist/lib | wc -l) jars"
GG_TAG=patched GG_DOCKERFILE=Dockerfile.patched docker compose build gridgain1   # one service: all three share the image
echo
echo "run it (fresh data: the on-disk format is not compatible with 9.2.0-b1):"
echo "  GG_TAG=patched GG_DOCKERFILE=Dockerfile.patched ./cluster.sh wipe"
echo "  GG_TAG=patched GG_DOCKERFILE=Dockerfile.patched ./cluster.sh up"
