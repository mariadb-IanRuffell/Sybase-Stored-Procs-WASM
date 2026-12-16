#!/usr/bin/env bash
# Parity of the six Customer 360 procedures: the real Sybase procedures on ASE against their WASM compilations on GridGain 9.
# Needs: a Sybase ASE 16 server, a GridGain 9 cluster with the unit deployed (../deploy.sh), JDK 21, Maven, python3.
# Nothing else. Before each comparison the harness copies Sybase's rows into GridGain over JDBC (Sync.java).
#
#   ./parity.sh                run the comparisons (ASE already holds the reference schema, seed and procedures)
#   ./parity.sh --setup-ase    first create schema, seed data and procedures in ASE (drops and recreates the tables)
#
# Environment (defaults in brackets):
#   ASE_URL [jdbc:jtds:sybase://127.0.0.1:5000/testdb]  ASE_USER [tester]  ASE_PASSWORD [guest1234]
#   GG_ADDRS [127.0.0.1:10800]  GG_JDBC [jdbc:ignite:thin://127.0.0.1:10800]
set -euo pipefail
cd "$(dirname "$0")"
REF="$(cd ../../../sql/reference && pwd)"
SCHEMA="$(cd .. && pwd)/generated/customer360-schema.sql"
[ -d target/lib ] || mvn -q dependency:copy-dependencies
JVM=(--add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED
     --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.util.concurrent=ALL-UNNAMED -Duser.timezone=UTC)
run() { java "${JVM[@]}" -cp "target/lib/*" "$@" 2>&1 | { grep -v -E 'IgniteLoggerImpl|^INFO' || true; }; }

if [ "${1:-}" = "--setup-ase" ]; then
  python3 "$REF/generate_seed.py" >/dev/null
  run Sync.java ase-setup "$REF"
fi

rc=0
echo "### sp_add_order_item"
OID=$(run AddOrderItemParity.java create | tail -1)
run Sync.java gg-sync "$SCHEMA"
run AddOrderItemParity.java compare "$OID" || rc=1

echo "### the other five procedures"
read -r W E <<< "$(run ProcedureParity.java prepare | tail -1)"
run Sync.java gg-sync "$SCHEMA"
run ProcedureParity.java compare "$W" "$E" || rc=1
exit $rc
