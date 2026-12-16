# Transactions Specification

## Purpose

How procedure transaction statements map onto GridGain transactions, and where that differs from ASE.

## Requirements

### Requirement: One transaction when the procedure demands it
A procedure containing `BEGIN TRAN` or a nested `EXEC` SHALL run all its SQL in one read/write GridGain transaction,
opened before its first statement.

#### Scenario: Write before BEGIN
- **WHEN** a procedure updates stock, then `BEGIN TRAN`, then fails and rolls back
- **THEN** the earlier update is rolled back too (ASE would keep it)

### Requirement: Deferred commit
`COMMIT TRAN` SHALL be recorded and applied only when the call returns successfully.

#### Scenario: Later failure
- **WHEN** a nested call fails after the parent's logical `COMMIT TRAN`
- **THEN** the whole transaction rolls back

### Requirement: Rollback
`ROLLBACK TRAN` SHALL roll back every write the call has made so far.

#### Scenario: Duplicate key after stock update
- **WHEN** `sp_add_order_item` updates stock and the following INSERT hits a duplicate key
- **THEN** the stock change is undone

### Requirement: Open transaction at return
A procedure that returns with a `BEGIN TRAN` unmatched SHALL fail, and its transaction SHALL be rolled back.

#### Scenario: Missing commit
- **WHEN** a path returns while a transaction is open
- **THEN** the call fails and no write persists

### Requirement: Failure rolls back
Any exception in a transactional call SHALL roll the transaction back before the job ends.

#### Scenario: SQL error mid-call
- **WHEN** a statement throws
- **THEN** earlier writes of the call are not visible afterwards

### Requirement: Implicit transactions otherwise
In a procedure with neither `BEGIN TRAN` nor `EXEC`, DML SHALL use autocommit, and SELECTs follow `read-consistency`.

#### Scenario: Score customers
- **WHEN** `sp_score_customers` runs
- **THEN** each DML statement commits on its own

### Requirement: Unsupported transaction features
Nested `BEGIN`, savepoints and `@@error` SHALL be rejected at compile time.

#### Scenario: Savepoint
- **WHEN** a procedure uses `SAVE TRAN`
- **THEN** compilation fails

### Requirement: No exactly-once guarantee
The host SHALL NOT claim exactly-once. An uncertain outcome (timeout, node loss) MAY be repeated by an application retry.

#### Scenario: Increment retried
- **WHEN** a client retries `restock` after an ambiguous failure
- **THEN** the quantity may be incremented twice
