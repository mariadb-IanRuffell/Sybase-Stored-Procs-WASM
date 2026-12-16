# Change: Colocated dispatch of procedure calls

## Why

Customer-owned tables are colocated by a key (`customer_id`) so one customer's rows share a partition. The procedure job
is submitted with `JobTarget.anyNode(...)` everywhere, including the SQL `EXECUTE` handler. On a 3-node cluster about two
thirds of calls therefore start on a node that does not own the data, and the job's SQL probably crosses the network.
SQL is about 80% of a call's time (about 5 statements at about 3.5 ms each), so the extra hop may be a real part of that.
This is unmeasured. The first task is to measure it.

## What changes

- A request MAY carry a colocation key. When present the caller targets the partition owner with `JobTarget.colocated(table, key)`.
- The compiler records, per procedure, which parameter is the colocation key and for which table (when one exists).
- The SQL `EXECUTE` statement gains an optional `COLOCATE 'table' KEY '...'` clause, or derives the key from the manifest.
- Demos, checks and parity classes use the helper instead of `anyNode`.

## Impact

- Specs: `procedure-invocation` (dispatch target), `sql-execute-statement` (target), `procedure-compilation` (manifest).
- Code: compiler manifest emitter, a client-side dispatch helper, the `EXECUTE` handler patch, the demos.
- No change to results. Cross-customer procedures keep `anyNode`.
- Risk: a hot customer concentrates load on one node. With 3 replicas on 3 nodes every node holds the data, so the primary is the preferred, not the only, location.

## Non-goals

- Changing read modes (see `read-consistency`).
- Splitting one procedure across partitions.
