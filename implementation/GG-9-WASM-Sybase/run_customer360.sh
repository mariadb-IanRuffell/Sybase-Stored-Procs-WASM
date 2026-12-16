#!/usr/bin/env bash
# Customer 360 checks.
#   ./run_customer360.sh                 embedded node (needs a GridGain 9 checkout: GG_SOURCE)
#   GG_CLUSTER=1 ./run_customer360.sh    a running cluster (./cluster/cluster.sh up): regenerate, deploy the unit, run the checks.
#                                        Drops and recreates the Customer 360 tables. GG_ADDRS and GG_REST override the addresses.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
if [[ -n "${GG_CLUSTER:-}" ]]; then
    cd "$here"
    "${PYTHON:-$here/../.venv/bin/python}" prepare.py
    ./deploy.sh
    [[ -d parity/target/lib ]] || (cd parity && mvn -q dependency:copy-dependencies)
    mkdir -p target/c360
    javac -d target/c360 -cp "parity/target/lib/*" src/main/java/example/sybase/Customer360Checks.java src/main/java/example/sybase/Customer360ClusterRun.java
    SYBASE_UNIT_VERSION=latest exec java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED \
        -Duser.timezone=UTC -cp "target/c360:parity/target/lib/*" example.sybase.Customer360ClusterRun . \
        2> >(grep -v -E 'IgniteLoggerImpl|^INFO' >&2)
fi
export SYBASE_CUSTOMER360=true
exec "$here/run.sh" "$@"
