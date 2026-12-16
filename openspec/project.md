# Project: Sybase stored procedures on GridGain 9 under WASM

## Purpose

Let an application keep calling its existing SAP/Sybase ASE stored procedures after the data has moved to GridGain 9.
The procedure source is not rewritten. A compiler translates it, a cluster node runs it, and GridGain SQL does the
data access. The result of a call (status, output parameters, result sets, messages) matches the shape an ASE client
expects.

This is a compatibility layer and a proof of concept for small, trusted procedures. It is not a general ASE server.

## How it works

```
 T-SQL source ──► parser ──► AST ──► compiler ──► .wasm + .abi.json + .bindings.json (+ .wat, .ast)
                                                         │
                          packaged as resources in a deployment unit with the host job
                                                         ▼
 client ──JSON request──► compute job (host) ──► WASM export (control flow, locals as handles)
                               ▲                      │ imported host functions
                               └──────────────────────┘
                               host runs parameterized SQL on GridGain, returns counts and handles
 client ◄──JSON response── status, outputs, result_sets, messages, timing
```

- **Compiler** (Python, Lark grammar): emits WASM for control flow, assignments, loops, cursors, transactions and
  nested calls. SQL text stays outside WASM, as bindings.
- **Host** (Java 21, a GridGain compute job): instantiates the WASM module with the Chicory runtime, implements the
  imported functions, issues SQL through the public GridGain API, and builds the response.
- **Typed ABI v2**: WASM holds only `i32`. Every SQL value (decimal, string, date, NULL) is an invocation-local handle
  into a Java value table. Status, row counts and predicate results are plain `i32`.
- **Inventory ABI v1** is an earlier integer-only subset kept for regression.

## Tech stack and constraints

| Area | Choice |
| --- | --- |
| Cluster | GridGain 9.2 (`9.2.0-b1` tested), unmodified except the optional `EXECUTE` patch |
| Runtime | JDK 21; Chicory WASM runtime (1.6.1 in the Maven build, 1.7.5 in the GridGain build catalog) |
| Compiler | Python 3 with `lark`; `wasmtime` for compiler-level tests |
| Build | Maven for the deployment unit; Gradle for embedded-node demos and checks |
| APIs | Public compute, SQL, transaction and deployment APIs only. No GridGain product source is edited, apart from the separately packaged `EXECUTE` patch. |
| Storage | Tables use the `aipersist` engine so data survives a node restart |

## Conventions

- Requirements use `SHALL`/`SHALL NOT` and are testable. Every requirement has at least one scenario.
- A capability's spec describes current behaviour. Proposed behaviour lives in `changes/` until implemented.
- Identifiers follow ASE: parameters and locals keep their `@` names in the ABI manifest, lower-cased without the `@` in JSON.
- JSON is the only wire format between client and job. Big numbers are strings (see `typed-values`).
- Generated artifacts (`ast`, `wat`, `wasm`, `abi.json`, `bindings.json`) are build outputs and carry source and artifact hashes.

## Reference procedure suite (used by the scenarios)

The specs use a small order-management schema and six procedures ("Customer 360") as the worked example. The
compiler takes any T-SQL within the supported subset; these are the checked examples.

| Procedure | Exercises |
| --- | --- |
| `sp_recalc_loyalty_tier` | decimal aggregate, date filter, subquery, nullable VARCHAR locals, `OUTPUT` parameter, conditional update, missing-customer error |
| `sp_customer_360` | `NOT EXISTS`, joins, `TOP` as `LIMIT`, aggregates, `CASE`, SELECT assignment, six ordered result sets, empty sets, NULL cells |
| `sp_create_order` | default string parameter, INSERT with generated identity, `@order_id OUTPUT`, inactive-customer error |
| `sp_add_order_item` | decimal multiply, conditional stock UPDATE, `@@rowcount`, explicit commit and rollback, validation errors |
| `sp_complete_order` | several assignments, decimal to integer truncation, transactional order/payment/points writes, nested call to `sp_recalc_loyalty_tier` |
| `sp_score_customers` | nullable datetime defaults, forward-only cursor, `FETCH` and `@@sqlstatus`, WASM `loop`, `CASE` scoring, update-then-insert, grouped summary |

Plus: three inventory procedures (`restock`, `inventory_summary`, `inventory_results`), `typed_roundtrip` (18
parameters across every type family), a 37-procedure corpus of upstream ASE fixtures, and GridGain catalog ports of
three ASE system procedures.

## Non-goals

- A TDS server, ASE wire compatibility, or streamed result tokens.
- Full ASE session semantics: `@@error`, triggers, savepoints, nested `BEGIN TRAN`, dynamic SQL, `GOTO`, `SELECT INTO #temp` in ABI v2, user-defined types.
- ASE storage semantics: datetime tick rounding, collation and charset, native text/image locators, `timestamp` row-version updates.
- Exactly-once execution or automatic retry of writes.
- Resource isolation equal to the native WASM executor (fuel, memory limits).
- Untrusted procedures. Only bundled, reviewed procedures are supported.

## Known gaps and open questions

1. **No ASE parity for the corpus.** Customer 360 has parity scripts against a live ASE; the 37-fixture corpus does not.
2. **Observable timestamp by reflection.** `read-consistency` `now` mode reaches GridGain internals; ask GridGain for a supported way to pass a client's last-write timestamp into a job.
3. **Dispatch is not data-aware.** Calls go to any node; see `changes/colocated-dispatch`.
4. **SQL dominates latency.** A call is about 5 to 15 SQL round trips at about 3.5 ms each; WASM itself is about 0.5 ms. Ideas: fewer statements, `now` read mode, colocation.
5. **Transaction boundaries differ from ASE.** A procedure with `BEGIN TRAN` or nested `EXEC` runs in one transaction from the start, so a rollback also undoes earlier statements and a nested failure can undo an earlier logical commit.
6. **Single-request memory.** Responses are buffered up to 64 MiB; no streaming.

## Glossary

- **ASE**: SAP Adaptive Server Enterprise (Sybase).
- **ABI manifest**: per-procedure JSON listing parameters, types, outputs, SQL operations and exports.
- **Handle**: an `i32` index into a per-call table of Java values; `0` means SQL NULL.
- **Host function**: a function the WASM module imports and the job implements, such as "run this SQL operation".
- **AOT**: ahead-of-time compilation of WASM to JVM bytecode.
- **Deployment unit**: a versioned JAR set deployed to the cluster and loaded by compute jobs.
