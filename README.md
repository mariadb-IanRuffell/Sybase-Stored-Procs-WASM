# Sybase stored procedures on GridGain 9 under WebAssembly: specification

This folder holds an [OpenSpec](https://github.com/Fission-AI/OpenSpec) specification for running SAP/Sybase ASE
Transact-SQL stored procedures inside a GridGain 9 cluster. A compiler turns each procedure into a WebAssembly (WASM)
module. A compute job on a cluster node hosts the module, and all data access goes through GridGain SQL.

It is written to stand alone. It describes the behaviour of the system, not any particular repository, data
pipeline or customer, and it does not depend on any other project.

```
openspec/
  project.md                  goals, context, conventions, non-goals, open questions
  specs/                      what the system does today (source of truth)
    procedure-compilation/    T-SQL source to WASM module, ABI and SQL bindings
    procedure-invocation/     the compute job: request, response, dispatch
    typed-values/             ASE types, handles, NULL, JSON encoding
    sql-host-interface/       how WASM reaches GridGain SQL
    transactions/             BEGIN/COMMIT/ROLLBACK, identities, cursors, nested calls
    result-reporting/         result sets, messages, status, outputs, errors
    execution-engines/        interpreter, run-time AOT, build-time AOT
    read-consistency/         read modes and observable timestamps
    tracing/                  per-call event trace
    resource-limits/          buffers, counters, depth, cancellation
    sql-execute-statement/    SQL EXECUTE statement over JDBC/ODBC (GridGain patch)
    metadata-adaptations/     GridGain catalog ports of ASE system procedures, mocks
    deployment-packaging/     deployment unit, node libraries, build
    verification/             regression, parity and corpus checks
  changes/                    proposed changes, not yet part of the specs
    colocated-dispatch/       route calls to the node that owns the data
```

Suggested reading order: `project.md`, then `procedure-invocation`, `sql-host-interface` and `transactions`.

## Implementation

```
implementation/
  ase.lark, ase_parser.py, compiler.py, gg9_compiler.py   T-SQL parser and the typed GridGain 9 compiler (Python)
  test_*.py                                               compiler tests (17)
  corpus/                                                 37 pinned upstream ASE fixtures, coverage report, evidence
  GG-9-WASM-Sybase/                                       Java host (compute job), prepare.py, build and run scripts,
                                                          EXECUTE patch, JDBC/ODBC demos, generated WASM artifacts
gridgain-9-patch/                                         the changed GridGain 9 source files (EXECUTE, COLOCATE, EXECUTE_JOB)
cluster/                                                  local 3-node GridGain 9 cluster (Docker), smoke test
sql/reference/                                            reference schema and the six Customer 360 procedures
```

```sh
python3 -m venv implementation/.venv && implementation/.venv/bin/pip install -r implementation/requirements.txt
cd implementation && .venv/bin/python -m unittest discover          # compiler tests
cd GG-9-WASM-Sybase && ../.venv/bin/python prepare.py               # regenerate WASM artifacts
mvn -q -DskipTests package                                          # deployment unit with build-time AOT
GG_SOURCE=/path/to/gridgain-9 ./run_customer360.sh                  # embedded-node regression (needs a GridGain 9 checkout)
```

Local cluster (Docker, 3 nodes, persistent; client ports 10800-10802, REST 10300-10302):

```sh
export GG_LICENSE_FILE=/path/to/gridgain-license.json   # optional; never commit it
./cluster/cluster.sh up                                  # builds the job jar, starts and initialises the cluster
(cd implementation/GG-9-WASM-Sybase && ./deploy.sh)      # deploys the unit sybase-wasm-example
cd implementation/GG-9-WASM-Sybase/parity && mvn -q dependency:copy-dependencies && java -cp "target/lib/*" ../../../cluster/Smoke.java ../generated/customer360-schema.sql
```

SQL `EXECUTE` (with `COLOCATE`) needs a GridGain built with the patch, not the stock image. With the patch applied to a GridGain 9 checkout:

```sh
GG_SOURCE=/path/to/gridgain-9 ./cluster/build-patched-image.sh      # gradle distZip, then a Docker image from the built jars
export GG_TAG=patched GG_DOCKERFILE=Dockerfile.patched
./cluster/cluster.sh wipe && ./cluster/cluster.sh up                 # fresh data: the on-disk format differs from 9.2.0-b1
```

```sql
EXECUTE 'example.sybase.SybaseWasmJob' UNITS 'sybase-wasm-example:latest'
    COLOCATE 'CUSTOMER' KEY customer_id = 1
    ARGS '{"procedure":"sp_customer_360","parameters":{"customer_id":1}}'
```

To run more SQL on the result, use the `EXECUTE_JOB` table function. It takes the job, its units, its arguments, the column list
that gives the row type, and the number of the result set (1-based); add a table, key column and key value to colocate:

```sql
SELECT c.category, c.spend, COUNT(p.product_id) AS products
  FROM TABLE(EXECUTE_JOB('example.sybase.SybaseWasmJob', 'sybase-wasm-example:latest',
             '{"procedure":"sp_customer_360","parameters":{"customer_id":1}}',
             'category VARCHAR, spend DECIMAL(14,2), qty INT', 4)) c
  LEFT JOIN product p ON p.category = c.category
 GROUP BY c.category, c.spend ORDER BY c.spend DESC
```

The arguments must be literals. A query that reads the function twice (for example the inner side of a join) runs the job twice, so
for a procedure with side effects read it once. `cluster/ExecuteTable.java` runs three such queries over JDBC.

The ASE parity harness (`implementation/GG-9-WASM-Sybase/parity/`) needs only an ASE server and a GridGain cluster; see the host README.

## Using it

The layout follows OpenSpec conventions: `specs/<capability>/spec.md` states requirements with `SHALL` and
`#### Scenario:` blocks, and each change under `changes/<id>/` has a proposal, tasks, an optional design and spec
deltas (`## ADDED`, `## MODIFIED`, `## REMOVED Requirements`). With the OpenSpec CLI installed:

```sh
openspec list --specs
openspec validate --strict
openspec archive colocated-dispatch --yes   # after implementing, merges the delta into specs/
```

## Status of the statements in the specs

The specs record behaviour that was implemented and checked against a disposable GridGain 9.2 node and a 3-node
cluster. Each requirement says **what** must hold. Anything not checked against a real ASE server is marked in
`verification` and in the limitations in `project.md`. Equivalence with ASE is not claimed.
