# Read Consistency Specification

## Purpose

Make a procedure see a write a client completed just before calling it, despite GridGain snapshot reads.

## Background

An autocommit read in a compute job is a snapshot at the timestamp held by a tracker behind the job's `sql()` and
`transactions()`. A thin client's last write does not update that tracker, so the snapshot can be older than the write.

## Requirements

### Requirement: Read modes
The host SHALL support four modes held per node: `all` (default), `written`, `none`, `now`.

| Mode | Behaviour |
| --- | --- |
| `all` | every autocommit SELECT runs in its own short read/write transaction |
| `written` | only SELECTs on tables the call writes, and temporary tables |
| `none` | plain snapshot reads |
| `now` | plain snapshot reads after advancing the job's timestamp trackers to the node clock |

#### Scenario: Default
- **WHEN** nothing is configured
- **THEN** mode is `all`

### Requirement: Mode switching
The mode SHALL be settable at start (`-Dsybase.wasm.readMode=`) and at run time per node with `_read_mode`. An unknown value SHALL be rejected.

#### Scenario: Switch
- **WHEN** `{"procedure":"_read_mode","parameters":{"mode":"now"}}` runs on a node
- **THEN** later calls on that node use `now`; other nodes are unchanged

### Requirement: Currency of reads
Modes `all` and `now` SHALL show a client's immediately preceding write in 40 of 40 trials of the alternating add/remove test. Modes `written` and `none` MAY NOT (measured 18 and 19 of 40).

#### Scenario: Add then call
- **WHEN** a client adds a recent order and calls `sp_score_customers` at once
- **THEN** in `all` and `now` the score reflects the order

### Requirement: Transactional procedures ignore the mode
A procedure with `BEGIN TRAN` or `EXEC` SHALL run in one read/write transaction in every mode.

#### Scenario: Complete order in `none`
- **WHEN** the mode is `none` and `sp_complete_order` runs
- **THEN** its reads are current

### Requirement: Read-only procedures
A procedure that only reads SHALL share one read/write transaction, or in `now` one read-only transaction without locks.

#### Scenario: Customer 360 in `now`
- **WHEN** `sp_customer_360` runs in `now`
- **THEN** it uses one read-only transaction and takes no read locks

### Requirement: Observable time advance
In `now` mode the host SHALL advance both the SQL and transaction timestamp trackers to the node's hybrid clock
before a plain read.

#### Scenario: Snapshot floor
- **WHEN** a write committed before the call
- **THEN** the snapshot timestamp is not earlier than that commit

### Requirement: Reflection is isolated and self-disabling
Access to the trackers SHALL be confined to one class using reflection over the 9.2.0-b1 layout. If the layout
differs, the class SHALL log one line to standard error and disable itself so reads fall back to plain snapshots.

#### Scenario: Different layout
- **WHEN** a field path is missing
- **THEN** one warning is logged and calls still run

### Requirement: Clock skew caveat
The documentation SHALL state that a write committed through a node whose clock runs ahead of the job's node, within the
maximum skew, can still be missed in `now`, and that a supported API should be requested from GridGain before production use.

#### Scenario: Reading the docs
- **WHEN** a reader checks `now`
- **THEN** the skew caveat and the open question are visible

### Requirement: Cost tradeoff recorded
The documentation SHALL record that `all` costs a transaction per SELECT and read locks, which caused about 1 in 8 calls
of `sp_score_customers` to fail with a retriable transaction exception at 4 to 16 concurrent callers.

#### Scenario: Concurrency
- **WHEN** 16 callers run `sp_score_customers` in `all`
- **THEN** some calls may fail with `Retriable transaction exception`; `none` and `now` show no errors
