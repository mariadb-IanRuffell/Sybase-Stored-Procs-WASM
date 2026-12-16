# Resource Limits Specification

## Purpose

Bound a call's memory and work, since it runs outside the native WASM executor's fuel and memory controls.

## Requirements

### Requirement: Fixed limits
The host SHALL enforce: 10,000 rows per SQL result or cursor, 64 MiB cumulative accounted payload per call, 100,000 value
handles, 20,000 SQL callbacks, nesting depth 32, and 60 seconds cumulative `WAITFOR`.

#### Scenario: Row limit
- **WHEN** a query returns 100,000 rows
- **THEN** the call fails at the row limit

#### Scenario: Large but allowed
- **WHEN** a fixture returns 10,000 rows of 4,000 characters
- **THEN** the call succeeds

#### Scenario: Recursion
- **WHEN** nesting would pass 32
- **THEN** the call fails

### Requirement: Limit errors are clear
A breach SHALL fail the job with a message naming the limit.

#### Scenario: Handle cap
- **WHEN** the 100,001st handle is requested
- **THEN** the error names the handle limit

### Requirement: Payload is an accounting budget
The 64 MiB budget SHALL be an estimate of buffered payload, not a guarantee of peak JVM memory.

#### Scenario: Documentation
- **WHEN** a reader checks the limit
- **THEN** the estimate caveat is stated

### Requirement: Bounded delay
`WAITFOR DELAY` SHALL actually wait, check cancellation, and refuse to pass the cumulative cap.

#### Scenario: One second
- **WHEN** a procedure waits one second
- **THEN** the call takes at least one second

### Requirement: Trusted procedures only
Procedures SHALL be reviewed and bundled by the operator. The host SHALL NOT accept WASM or SQL from a client request.

#### Scenario: Unknown module
- **WHEN** a request supplies a module in the payload
- **THEN** it is ignored or rejected; only bundled modules run
