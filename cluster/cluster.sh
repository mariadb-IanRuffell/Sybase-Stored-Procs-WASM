#!/usr/bin/env bash
# Local GridGain 9 3-node persistent cluster.
#   ./cluster.sh up       start all nodes, initialise the cluster once, wait until it is ready
#   ./cluster.sh status   cluster state and topology
#   ./cluster.sh down     stop the nodes, KEEP the data volumes
#   ./cluster.sh wipe     stop the nodes and DELETE the data volumes (fresh, empty cluster)
# GG_VERSION selects the image; GG_LICENSE_FILE points at a GridGain licence file (not stored in this repository).
set -euo pipefail
cd "$(dirname "$0")"
REST="http://localhost:10300/management/v1"
PORTS="10300 10301 10302"

case "${1:-status}" in
  up)
    [ -f ext-lib/sybase-wasm-jobs.jar ] || ./fetch-ext-lib.sh
    docker compose up -d --build
    echo -n "waiting for the nodes"
    for p in $PORTS; do until curl -sf "http://localhost:$p/management/v1/node/state" >/dev/null 2>&1; do echo -n .; sleep 2; done; done; echo
    if curl -sf "$REST/cluster/state" >/dev/null 2>&1; then
      echo "cluster already initialised"
    else
      BODY='{"metaStorageNodes":["node1","node2","node3"],"cmgNodes":["node1","node2","node3"],"clusterName":"sybase-wasm"'
      if [ -n "${GG_LICENSE_FILE:-}" ] && [ -f "$GG_LICENSE_FILE" ]; then
        BODY="$BODY,\"license\":$(python3 -c 'import json,sys;print(json.dumps(open(sys.argv[1]).read()))' "$GG_LICENSE_FILE")"
      else
        echo "GG_LICENSE_FILE not set: initialising without a licence"
      fi
      curl -sf -X POST "$REST/cluster/init" -H 'Content-Type: application/json' -d "$BODY}" && echo "init sent"
      until curl -sf "$REST/cluster/state" >/dev/null 2>&1; do sleep 2; done
    fi
    for p in $PORTS; do until curl -s "http://localhost:$p/management/v1/node/state" | grep -q STARTED; do sleep 2; done; done
    echo "cluster ready"
    ;;
  status)
    curl -s "$REST/cluster/state" | python3 -m json.tool 2>/dev/null | head -30 || echo "not initialised"
    for p in $PORTS; do echo "node on :$p $(curl -s http://localhost:$p/management/v1/node/state)"; done
    ;;
  down) docker compose down ;;
  wipe) docker compose down -v ;;
  *) echo "usage: $0 up|status|down|wipe"; exit 2 ;;
esac
