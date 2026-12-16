# Verification Specification

## Purpose

How the system proves it works, and what it does not prove.

## Requirements

### Requirement: Compiler unit tests
Tests SHALL cover the parser, the GridGain 9 compiler and procedure results, including WASM execution with `wasmtime` and DBCC no-op behaviour.

#### Scenario: Suite
- **WHEN** `python -m unittest discover` runs
- **THEN** all tests pass (17 at last count)

### Requirement: Embedded regression
The embedded flow SHALL run 40 client calls for Customer 360 (34 responses and 6 expected failures), with the 11 inventory calls included, and verify persistence after restart.

#### Scenario: Pass line
- **WHEN** it completes
- **THEN** it prints "ALL COMPUTE CHECKS PASSED (40 client calls: 34 responses + 6 expected failures; persistent data after restart)"

### Requirement: Expected failures are asserted
Six injected failures (such as a duplicate key) SHALL be asserted as failures, including rollback of the preceding change.

#### Scenario: Rollback proof
- **WHEN** a duplicate key follows a stock update in `sp_add_order_item`
- **THEN** the stock is unchanged afterwards

### Requirement: Corpus
All 37 upstream fixtures SHALL be classified and exercised: 30 original and three adapted run for real, one threshold action
is a mock, three are rejected for unavailable ASE services. The upstream SQL and licences SHALL be unchanged and pinned by SHA-256.

#### Scenario: Pass line
- **WHEN** the corpus flow completes
- **THEN** it prints "ALL CORPUS CHECKS PASSED (30 original + 3 metadata adaptations + 1 mock; 3 ASE-service rejections; DBCC no-op verified)"

### Requirement: Evidence is tied to hashes
Saved results SHALL be accepted only if the source hash, artifact digest and compiler/wrapper/harness fingerprint match.

#### Scenario: Stale evidence
- **WHEN** the compiler changes
- **THEN** old results are not counted as passing

### Requirement: ASE parity for Customer 360
Parity scripts SHALL run the same cases on a live ASE server and on GridGain and compare return status, error number,
outputs, result sets and resulting rows: 22 checks for `sp_add_order_item` and 82 for the other five.

#### Scenario: Parity case
- **WHEN** a missing item is added on both systems
- **THEN** status, error and rows match

### Requirement: Parity harness is self-contained
The harness SHALL need only an ASE server, a GridGain cluster with the unit deployed, and standard tooling (JDK, Maven,
Python). It SHALL NOT depend on any replication or change-capture pipeline.

#### Scenario: State alignment
- **WHEN** a comparison starts
- **THEN** the harness recreates the GridGain tables from the generated schema, copies every Sybase row over JDBC, sets the identity counters past the copied ids, and fails if any row count differs

#### Scenario: Fresh ASE
- **WHEN** run with `--setup-ase`
- **THEN** it creates the reference schema, a deterministic seed and the six procedures in ASE first

### Requirement: What is not claimed
The corpus SHALL NOT be claimed equivalent to ASE; it has not run against ASE. The documentation SHALL say so.

#### Scenario: Coverage report
- **WHEN** coverage is generated
- **THEN** it states executed on ASE: 0

### Requirement: Trace verification
Verifiers SHALL check traces from both the inventory and Customer 360 runs (113 inventory events across eight calls; 30 WASM calls including one nested for Customer 360).

#### Scenario: Run
- **WHEN** a verifier is given a traced log
- **THEN** it exits 0 only if every expectation holds

### Requirement: Performance measurement
Benchmarks SHALL record median latency and throughput against ASE at 1 to 16 threads using the response `timing` block.

#### Scenario: Recorded
- **WHEN** a benchmark runs
- **THEN** `sp_customer_360` is about 18 ms on GridGain against 0.4 ms on ASE, with GridGain throughput growing with callers
