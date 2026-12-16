# Procedure Invocation Specification

## Purpose

Define the compute job that runs a compiled procedure, its JSON request and response, and how calls are dispatched.

## Requirements

### Requirement: Single compute job entry point
The host SHALL expose one compute job class taking a JSON string and returning a JSON string, runnable through the
public compute API, the SQL `EXECUTE` statement or any client that can submit a job.

#### Scenario: Thin client call
- **WHEN** a client submits the job with `{"procedure":"sp_customer_360","parameters":{"customer_id":1}}`
- **THEN** the job returns one JSON object containing `status`, `outputs`, `result_sets`, `messages` and `timing`

### Requirement: Request fields
A request SHALL accept `procedure` (name), `parameters` (object keyed by lower-case name without `@`), optional
`trace` (Boolean, default false) and, for corpus calls, `fixture`.

#### Scenario: Omitted parameters
- **WHEN** an input parameter with a default is omitted
- **THEN** the default is used; omitted outputs start as their default or NULL

#### Scenario: Invalid trace flag
- **WHEN** `trace` is present and not a Boolean
- **THEN** the job fails with an `IllegalArgumentException`

### Requirement: Unknown procedure
A request naming a procedure the unit does not contain SHALL fail without SQL.

#### Scenario: Typo
- **WHEN** `procedure` is `sp_nope`
- **THEN** the job fails with a message listing the available procedures

### Requirement: Fixture selection
When two upstream procedures share a name, `fixture` SHALL select one by manifest key. A request that gives both and
they disagree SHALL fail.

#### Scenario: Mismatch
- **WHEN** `fixture` belongs to `echo` and `procedure` is `other`
- **THEN** the job fails with "Fixture/procedure mismatch"

### Requirement: Adapted procedures addressable by name
A procedure with a GridGain adaptation SHALL resolve by its original name without `fixture`.

#### Scenario: Metadata port
- **WHEN** the request names `sp_#ls`
- **THEN** the adapted source runs

### Requirement: Isolation per call
Each call SHALL get its own WASM instance, handle table, snapshots, temporary tables, result buffers and trace id.

#### Scenario: Concurrent calls
- **WHEN** two calls to the same procedure run concurrently on one node
- **THEN** neither observes the other's handles, outputs or messages

### Requirement: No automatic retry
Submissions SHALL set `maxRetries` to 0. The host SHALL NOT retry a failed write on its own.

#### Scenario: Node failure
- **WHEN** the executing node dies after an unacknowledged commit
- **THEN** the client sees a failure and an application retry may repeat the write

### Requirement: Failure semantics
A SQL error or a type validation error SHALL fail the compute call. An ASE `RAISERROR` SHALL NOT fail it (see
`result-reporting`). Statements committed before a failure SHALL stay committed unless a procedure transaction is open.

#### Scenario: Overflow
- **WHEN** an integer input does not fit its declared type
- **THEN** the job fails and no SQL runs

### Requirement: Control pseudo procedures
Two reserved names SHALL be handled by the job: `_noop`, which returns immediately and measures submission overhead,
and `_read_mode`, which switches the read mode on that node (see `read-consistency`).

#### Scenario: No-op
- **WHEN** `{"procedure":"_noop"}` is submitted
- **THEN** the response arrives with `sql_statements` 0

### Requirement: Dispatch target
Callers SHALL choose the target. The host does not route.

#### Scenario: Any node
- **WHEN** a caller uses `JobTarget.anyNode(nodes)`
- **THEN** any of the nodes may run the job, and the result is the same

### Requirement: Timing block
Every response SHALL include `timing` with `total_ms`, `sql_ms`, `sql_statements`, `wasm_load_ms`,
`wasm_instantiate_ms`, `wasm_engine` and per-`statements` durations.

#### Scenario: Engine reported
- **WHEN** a call uses a build-time compiled module
- **THEN** `timing.wasm_engine` is `build-time`
