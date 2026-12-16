# Result Reporting Specification

## Purpose

The shape of a call's response: status, outputs, result sets, messages and errors.

## Requirements

### Requirement: Response envelope
The response SHALL be a JSON object with `node`, `status` (int), `outputs` (object), `result_sets` (array),
`messages` (array) and `timing`.

#### Scenario: Create order
- **WHEN** `sp_create_order(customer_id=1)` succeeds
- **THEN** `status` is 0, `outputs.order_id` is the new id, `result_sets` and `messages` are empty

### Requirement: Status and outputs from the export
The WASM export SHALL return `(status, outputs...)`. The host SHALL name and decode the outputs from the manifest.

#### Scenario: String output
- **WHEN** `sp_recalc_loyalty_tier` promotes a customer
- **THEN** `outputs.new_tier` is `"SILVER"`

### Requirement: Ordered result sets
Each executed client-facing SELECT SHALL append one result set `{columns, rows}` in execution order. Assignments,
internal snapshots, predicates, cursor queries and skipped statements SHALL append none. An executed SELECT that
returns no rows SHALL still append its columns with empty `rows`.

#### Scenario: Customer 360
- **WHEN** `sp_customer_360` runs for an existing customer
- **THEN** `result_sets` has six entries: profile, order summary, recent orders, category spend, interactions, loyalty

#### Scenario: Empty first set
- **WHEN** `inventory_results(minimum=99)` runs
- **THEN** the first set has columns and `rows: []`, and the second has one row

#### Scenario: Early return
- **WHEN** `inventory_summary(minimum=99)` returns early
- **THEN** `result_sets` is empty

### Requirement: Positional rows and encoding
Rows SHALL be positional arrays. Cells SHALL follow the `typed-values` JSON encoding, with NULL as `null`.

#### Scenario: Decimal cell
- **WHEN** a result has a DECIMAL column
- **THEN** its cell is a decimal string

### Requirement: Messages
`PRINT` and `RAISERROR` SHALL append `{procedure, number?, message}` to `messages`. `RAISERROR` SHALL NOT fail the call or change status by itself.

#### Scenario: Missing customer
- **WHEN** `sp_customer_360` raises 20002 "Customer not found" then `RETURN -1`
- **THEN** `status` is -1, `messages` has the error, and `result_sets` is empty

### Requirement: Event ordering for corpus calls
Corpus responses SHALL add `events`, one-based references into `messages` or `result_sets`, preserving their interleaving.

#### Scenario: Message order fixture
- **WHEN** a fixture prints five messages among three result sets
- **THEN** `events` lists them in execution order without duplicating rows

### Requirement: NULL return
`RETURN NULL` SHALL give status 0 with a warning message.

#### Scenario: Return null
- **WHEN** a procedure executes `RETURN NULL`
- **THEN** `status` is 0 and a warning is in `messages`

### Requirement: Failure is not a response
SQL and validation errors SHALL fail the compute call rather than appear as a `status`. Clients SHALL see the exception.

#### Scenario: Bad SQL
- **WHEN** GridGain rejects a statement
- **THEN** the job fails with the original error text

### Requirement: Cursor and rowcount deviations
`@@rowcount` after a cursor fetch SHALL be 1 or 0 per fetch rather than ASE's cumulative count, and the documentation SHALL say so.

#### Scenario: Three fetches
- **WHEN** three rows are fetched
- **THEN** `@@rowcount` is 1 after each
