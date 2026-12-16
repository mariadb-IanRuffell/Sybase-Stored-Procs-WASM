#!/usr/bin/env bash
# Build the job jar and copy it, with the Chicory WASM runtime, into ext-lib/, where docker-compose.yml mounts them into every
# node's lib/. Jars on the node classpath are loaded once and stay warm; jars bundled in a deployment unit are loaded cold on
# every compute job (about 14 ms for Chicory, about 58 ms for Jackson). Rerun this and restart the nodes after changing a
# procedure or the host.
set -euo pipefail
cd "$(dirname "$0")"
HOST=../implementation/GG-9-WASM-Sybase
mkdir -p ext-lib
mvn -q -f "$HOST/pom.xml" dependency:copy-dependencies \
    -DincludeArtifactIds=runtime,wasm -DincludeGroupIds=com.dylibso.chicory -DoutputDirectory="$PWD/ext-lib"
for f in runtime wasm; do for j in ext-lib/"$f"-*.jar; do mv -f "$j" "ext-lib/chicory-$(basename "$j")"; done; done
mvn -q -DskipTests -f "$HOST/pom.xml" package
cp "$HOST/target/sybase-wasm-jobs.jar" ext-lib/sybase-wasm-jobs.jar
ls -1 ext-lib
