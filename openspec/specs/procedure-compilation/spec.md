# Procedure Compilation Specification

## Purpose

Turn ASE stored procedure source into a WebAssembly module plus the metadata the host needs to run it.

## Requirements

### Requirement: Artifacts per procedure
For every compiled procedure the compiler SHALL emit an AST dump (`.ast.txt`), readable text (`.wat`), a binary module
(`.wasm`), an ABI manifest (`.abi.json`) and SQL bindings (`.bindings.json`).

#### Scenario: Six procedures compiled
- **WHEN** a script containing six `CREATE PROCEDURE` statements is compiled for the GridGain 9 target
- **THEN** each procedure has its own five artifacts in the output directory

### Requirement: Control flow in WASM, SQL outside it
The compiler SHALL express `IF/ELSE`, `WHILE`, `RETURN`, assignments, cursor loops and statement sequencing as WASM
instructions, and SHALL keep SQL text in the bindings file, referenced by operation name.

#### Scenario: Branch on a predicate
- **WHEN** a procedure contains `IF @qty <= 0 RETURN 1`
- **THEN** the predicate is an imported host call returning an `i32` boolean and the branch is a WASM `if`

### Requirement: SQL expressions evaluated by GridGain
The compiler SHALL NOT evaluate SQL expressions, including decimal arithmetic and string concatenation, in WASM. They
SHALL be sent to GridGain SQL with explicit casts on every placeholder.

#### Scenario: Decimal arithmetic
- **WHEN** a procedure computes `@amount * @qty`
- **THEN** the binding is a parameterized SQL expression with `CAST(? AS DECIMAL(p,s))`, not WASM arithmetic

### Requirement: Declared types in the manifest
The ABI manifest SHALL list every parameter, local and output with its ASE type, GridGain binding type, default and
direction, and SHALL list the export's result signature.

#### Scenario: Output parameter
- **WHEN** a procedure declares `@new_tier varchar(10) OUTPUT`
- **THEN** the manifest marks it as an output, and the export returns `(status, new_tier_handle)`

### Requirement: Schema-aware dialect translation
When given the source schema, the compiler SHALL translate ASE constructs that GridGain rejects: `bit` columns become
`BOOLEAN` comparisons and assignments, `TOP n` becomes `LIMIT n`, `REPLICATE` becomes `REPEAT`, `CONVERT(int, x)` truncates toward zero.

#### Scenario: Bit column filter
- **WHEN** the schema declares `active bit` and the source says `WHERE active = 1`
- **THEN** the emitted SQL says `active = TRUE`, also in `SET` and `INSERT`

### Requirement: Supported statement subset
The compiler SHALL support `DECLARE`, `SET`, SELECT assignment, SELECT returning rows, INSERT, UPDATE, DELETE, `IF/ELSE`,
`WHILE`, `RETURN`, `RAISERROR`, `PRINT`, `BEGIN/COMMIT/ROLLBACK TRAN`, `EXEC` of another compiled procedure, cursors
(`DECLARE/OPEN/FETCH/CLOSE/DEALLOCATE`), temporary-table DDL, bounded `WAITFOR DELAY`, and `DBCC` as a recorded no-op.

#### Scenario: Unsupported statement
- **WHEN** a procedure uses `GOTO`, dynamic `EXEC(@sql)`, `SAVE TRAN` or a user-defined type
- **THEN** compilation fails with a message naming the construct and procedure

### Requirement: Deployment scaffolding is skipped
`USE` and guarded `DROP PROCEDURE` batches SHALL be recognised and not compiled or executed.

#### Scenario: Script with drop guard
- **WHEN** a script begins with `IF EXISTS (...) DROP PROCEDURE sp_x`
- **THEN** the guard produces no artifact and no compile error

### Requirement: Identity inserts
For an INSERT into a table with an identity column the compiler SHALL emit a host call that allocates the id and
returns `(rowcount, identity_handle)`, and the INSERT SHALL supply the allocated value explicitly.

#### Scenario: Order insert
- **WHEN** `sp_create_order` inserts into `orders`
- **THEN** the binding takes the allocated `order_id` as a parameter and the identity handle is available as `@@identity`

### Requirement: Denormalised colocation keys
The compiler SHALL accept a per-table mapping that adds a colocation column to INSERTs, filled by a subquery against the parent.

#### Scenario: Child row
- **WHEN** `order_item` is mapped as denormalised on `customer_id`
- **THEN** the INSERT supplies `(SELECT customer_id FROM orders WHERE order_id = ?)` for that column

### Requirement: Rejected sources fail before execution
A source that parses but depends on unavailable ASE services SHALL be rejected, by the compiler or by the host before
any SQL is issued, with a diagnostic.

#### Scenario: Process catalog dependency
- **WHEN** a fixture reads ASE process or lock catalogs
- **THEN** the call returns an error naming the missing capability and issues zero SQL statements

### Requirement: Integer-only inventory target
The compiler SHALL retain a legacy target that emits the integer-only ABI v1 for the inventory procedures.

#### Scenario: Legacy target
- **WHEN** compiled with the legacy target
- **THEN** the manifest has `abi_version` 1 and uses snapshot placeholders instead of handles
