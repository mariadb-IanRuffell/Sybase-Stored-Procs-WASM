# SQL Host Interface Specification

## Purpose

The imported functions through which WASM runs SQL, and what the host does for each.

## Requirements

### Requirement: Named operations
Each SQL statement in a procedure SHALL be an operation in the bindings with a `kind`, SQL text and parameter
descriptors. WASM SHALL invoke the host with the operation id and input handles and SHALL NOT contain SQL text.

#### Scenario: Update
- **WHEN** WASM calls the `update` operation with two handles
- **THEN** the host binds them, runs the statement and returns the affected row count as `i32`

### Requirement: Operation kinds
The host SHALL support these kinds: `dml` (affected rows), `assign` (SELECT into variables, returns assigned handles
and row count), `predicate` (returns boolean `i32`), `result_set` (appends a client result set), `insert_identity`
(returns row count and identity handle), `cursor_open/fetch/close`, `execute_procedure`, `snapshot` (ABI v1 only),
`raiserror`, `print`, `waitfor`, `transaction`, and intrinsics.

#### Scenario: Result set kind
- **WHEN** a `result_set` operation runs
- **THEN** its columns and rows are appended to `result_sets` in call order

### Requirement: Public API only
SQL SHALL run through `context.ignite().sql().execute(transaction, cancellationToken, sql, args)`. Transactions SHALL
come from `context.ignite().transactions()`.

#### Scenario: No private SQL path
- **WHEN** the unit is audited
- **THEN** the only SQL entry points used are public GridGain APIs (read-consistency `now` mode excepted, see that spec)

### Requirement: Parameterised statements only
Values SHALL be bound, never concatenated. The one exception is generated identifiers in metadata adaptations, which SHALL double any embedded `"`.

#### Scenario: Injection-shaped input
- **WHEN** a parameter is `'; DROP TABLE t;--`
- **THEN** it is stored or compared as a literal and no table is dropped

### Requirement: Snapshot placeholders in ABI v1
In ABI v1, `INTO #temp` results SHALL be captured per call and later referenced as a parameterised `VALUES` relation
bound with the captured cells.

#### Scenario: Summary over a snapshot
- **WHEN** `inventory_summary` aggregates into `#stock` then selects from it
- **THEN** the second query binds the captured rows and does not read live inventory

### Requirement: Temporary tables
In ABI v2, temporary-table DDL SHALL create a uniquely named physical table (prefix `WASM_TMP_`) with a hidden UUID key,
expose source columns for `SELECT *`, and drop it when the call ends, on success, failure or cancellation.

#### Scenario: Cleanup after failure
- **WHEN** a call that created `#t` fails
- **THEN** the `WASM_TMP_*` table is dropped

#### Scenario: Process death
- **WHEN** the process terminates mid-call
- **THEN** a `WASM_TMP_*` table may remain, which is a documented limitation

### Requirement: Identity allocation
Identity values SHALL be drawn from a counter table. Each draw SHALL be a separate committed, retried transaction. The
counter name SHALL be configurable per table; an absent counter SHALL start at a configurable base (default 1,000,000,000).

#### Scenario: Rolled back procedure
- **WHEN** a procedure allocates an id then rolls back
- **THEN** the id is not reused, leaving a gap, as in ASE

#### Scenario: Fixture seeding
- **WHEN** an embedded test seeds the counter explicitly
- **THEN** allocation continues from that value

### Requirement: Cursors
A cursor SHALL be a forward-only snapshot of its query materialised in the job. `FETCH` SHALL set `@@sqlstatus` to 0 on a row and 2 at the end. `@@rowcount` after a fetch SHALL be 1 or 0.

#### Scenario: Empty cursor
- **WHEN** the query returns no rows
- **THEN** the first `FETCH` sets `@@sqlstatus` to 2

### Requirement: Nested procedures
`EXEC` of another compiled procedure SHALL run its export in the same job and transaction, sharing the parent's
result and message collector, with its own call id linked to the parent.

#### Scenario: Complete order
- **WHEN** `sp_complete_order` executes `sp_recalc_loyalty_tier`
- **THEN** the child's trace has its own `call_id` linked by `child_call_id`, and its changes commit or roll back with the parent

### Requirement: Intrinsics
The host SHALL implement `GG_ROW_COUNT(schema, table)`, which checks the table exists in `SYSTEM.TABLES` and returns
its exact `COUNT(*)` as a BIGINT handle.

#### Scenario: Unknown table
- **WHEN** the table is not in `SYSTEM.TABLES`
- **THEN** the call fails without issuing a count

### Requirement: Cancellation
Host calls SHALL pass the job's cancellation token to SQL and SHALL check it before each operation. `WAITFOR` SHALL be cancellable.

#### Scenario: Cancelled job
- **WHEN** the client cancels during a SELECT
- **THEN** the SQL is cancelled and the call ends with a cancellation error
