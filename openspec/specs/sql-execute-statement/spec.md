# SQL EXECUTE Statement Specification

## Purpose

Let JDBC, ODBC and SQL tools run a compute job, and so a compiled procedure, with an ordinary SQL statement. This needs
a patch to GridGain, so it is optional and separate from the job itself.

## Requirements

### Requirement: Statement syntax
The patched SQL parser SHALL accept `EXECUTE 'job.class.Name' [UNITS 'unit:version' [, ...]] [ARGS 'argument']`.

#### Scenario: Run a procedure
- **WHEN** a client runs `EXECUTE 'example.sybase.SybaseWasmJob' UNITS 'sybase-wasm-example:1.0.0' ARGS '{"procedure":"sp_customer_360","parameters":{"customer_id":1}}'`
- **THEN** the job runs and one row is returned

### Requirement: Single-row result
The result SHALL have one row holding the job's string result. Over JDBC the statement SHALL be classed as a query so `executeQuery` returns it.

#### Scenario: JDBC
- **WHEN** `Statement.executeQuery` runs an `EXECUTE`
- **THEN** a ResultSet with one string column is returned

### Requirement: Malformed input
An unknown class or a malformed `UNITS` clause SHALL produce an error, not a hang.

#### Scenario: Missing class
- **WHEN** `EXECUTE 'no.such.Job'` runs
- **THEN** an exception is raised

#### Scenario: Bad units
- **WHEN** `UNITS 'oops'` has no version
- **THEN** an exception is raised

### Requirement: No handler registered
If no compute handler is registered the statement SHALL fail with "EXECUTE is not available".

#### Scenario: Handler absent
- **WHEN** the node starts without the handler
- **THEN** the statement fails with that message

### Requirement: Target
The statement SHALL submit to any node (`JobTarget.anyNode`). It has no key from which to derive a colocation target (see `changes/colocated-dispatch`).

#### Scenario: Any node
- **WHEN** an `EXECUTE` runs on a 3-node cluster
- **THEN** any node may execute the job

### Requirement: Client demonstrations
The package SHALL include a JDBC demo and a C++/ODBC demo that run a procedure through `EXECUTE`, and an embedded-node server for them.

#### Scenario: JDBC demo
- **WHEN** the JDBC demo runs against an embedded node
- **THEN** it prints "EXECUTE-OVER-JDBC CHECKS PASSED"

### Requirement: Stock images lack it
The stock GridGain image SHALL be assumed not to include the patch. Demos SHALL document that they need a patched build and start their own embedded node.

#### Scenario: Stock cluster
- **WHEN** `EXECUTE` is sent to an unpatched cluster
- **THEN** the parser rejects it
