# SQL EXECUTE Statement Specification

## Purpose

Let JDBC, ODBC and SQL tools run a compute job, and so a compiled procedure, with an ordinary SQL statement. This needs
a patch to GridGain, so it is optional and separate from the job itself.

## Requirements

### Requirement: Statement syntax
The patched SQL parser SHALL accept `EXECUTE 'job.class.Name' [UNITS 'unit:version' [, ...]] [COLOCATE 'table' KEY column = literal] [ARGS 'argument']`, with the clauses in that order.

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
Without `COLOCATE` the statement SHALL submit the job to any node. With `COLOCATE 'table' KEY column = literal` it SHALL submit it to the node that holds the
partition of that table row, as `JobTarget.colocated(table, key)` does. An integer key that fits 32 bits SHALL be passed as an INT, a larger one as a BIGINT,
a decimal as a DECIMAL and a string literal as a string. An unknown table SHALL fail the statement.

#### Scenario: Any node
- **WHEN** an `EXECUTE` without `COLOCATE` runs on a 3-node cluster
- **THEN** any node may execute the job

#### Scenario: Colocated
- **WHEN** `EXECUTE 'job' COLOCATE 'CUSTOMER' KEY customer_id = 7` runs
- **THEN** the job runs on the same node the compute API picks for customer 7

#### Scenario: Unknown table
- **WHEN** `COLOCATE 'NO_SUCH_TABLE' KEY id = 1` is used
- **THEN** the statement fails with a table-not-found error

#### Scenario: Clause order
- **WHEN** `ARGS` is written before `COLOCATE`
- **THEN** the statement fails to parse

### Requirement: Result sets as rows
The patch SHALL provide a table function `EXECUTE_JOB(job_class, units, args, columns, result_set [, table, key_column, key_value])`
that runs the job as `EXECUTE` does and returns one result set of the job's JSON answer as typed rows, so that the result can be filtered, joined and aggregated in a query. `columns` SHALL be a string literal such as `'id INT, name VARCHAR, total DECIMAL(12,2)'` that gives the row type, `result_set` SHALL be 1-based, and all arguments SHALL be literals. The function SHALL NOT block an execution thread while the job runs.

#### Scenario: Filter, aggregate and join
- **WHEN** `SELECT ... FROM TABLE(EXECUTE_JOB(...)) t JOIN other ON ... WHERE ... GROUP BY ...` runs
- **THEN** the result is computed over the typed rows of the chosen result set

#### Scenario: Job that queries the cluster
- **WHEN** the job runs SQL that needs the same execution threads as the query that started it, with many such queries in parallel
- **THEN** every query completes

#### Scenario: Colocated
- **WHEN** a table, key column and key value are given
- **THEN** the job runs on the node that owns that row, as with `COLOCATE`

#### Scenario: Declared columns do not match
- **WHEN** the result set has a different number of columns than declared, an unsupported type is named, or the result set number is out of range
- **THEN** the query fails with a message that names the problem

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
