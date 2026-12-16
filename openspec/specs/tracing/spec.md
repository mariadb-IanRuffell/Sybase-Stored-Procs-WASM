# Tracing Specification

## Purpose

Let an operator see exactly what a call did: SQL, variable assignments, results and errors.

## Requirements

### Requirement: Opt-in per call
Tracing SHALL be off unless the request sets `trace: true`. Trace SHALL NOT appear in the response.

#### Scenario: Omitted
- **WHEN** `trace` is absent
- **THEN** no `[SYBASE-TRACE]` line is emitted

### Requirement: Line format
Each event SHALL be one JSON object on its own line prefixed `[SYBASE-TRACE]`, written to the executing node's standard
output, carrying `call_id`, `sequence`, `node`, `procedure` and `event`.

#### Scenario: Interleaving
- **WHEN** two calls run together
- **THEN** their lines interleave but each is ordered by `sequence` within its `call_id`

### Requirement: Event set
The runtime SHALL emit: `CALL_START`, `WASM_CALL`, `SQL_START`, `SQL_END`, `SNAPSHOT`, `HOST_RETURN`, `ROWCOUNT_SET`,
`OUTPUT_SET`, `RESULT_SET`, `WASM_RETURN`, `OUTPUT`, `CALL_END`, `SQL_ERROR`, `CALL_ERROR`, and in ABI v2 `TRANSACTION`,
`IDENTITY`, `CURSOR_FETCH`, `RAISERROR`, `EXECUTE_PROCEDURE`, `EXECUTE_RETURN`, `MOCK_ADMIN`, `UNSUPPORTED_CAPABILITY`.

#### Scenario: Summary call
- **WHEN** `inventory_summary(minimum=1)` is traced
- **THEN** events include `SQL_START` with the expanded SQL and bound values, `ROWCOUNT_SET`, `OUTPUT_SET`, `RESULT_SET`, and `CALL_END` with `sql_call_count`

### Requirement: Local-variable observation
`ROWCOUNT_SET` and `OUTPUT_SET` SHALL be derived from the interpreter's execution listener and the local names in the
module's name section, observing the stack before `local.set` or `local.tee` without changing it.

#### Scenario: Name section
- **WHEN** a module lacks its name section
- **THEN** local-variable events are not produced, so the build SHALL keep the section

### Requirement: Nested linkage
A nested call SHALL have its own `call_id`, and the parent SHALL record it as `child_call_id`.

#### Scenario: Complete order
- **WHEN** traced
- **THEN** two `call_id` values appear, linked

### Requirement: Failure events
A failing call SHALL emit `SQL_ERROR` or `CALL_ERROR`, and the original error SHALL still fail the job.

#### Scenario: Expected failure
- **WHEN** a duplicate key is injected
- **THEN** `SQL_ERROR` is traced and the compute job fails

### Requirement: Disclosure
The documentation SHALL state that traces print complete bound values and result rows to the node's output and are not in the response.

#### Scenario: Sensitive data
- **WHEN** tracing is enabled in production
- **THEN** operators know row contents reach node logs

### Requirement: Verifiers
Standard-library verifiers SHALL check a captured log against the responses, including skipped SQL, ordered empty sets
and snapshot bindings, and SHALL support a `--disabled` check that no events appear.

#### Scenario: Untraced run
- **WHEN** the demo runs with tracing off
- **THEN** the verifier in disabled mode passes with zero events
