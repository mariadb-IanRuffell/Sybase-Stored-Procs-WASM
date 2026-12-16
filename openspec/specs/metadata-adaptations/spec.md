# Metadata Adaptations Specification

## Purpose

Provide GridGain equivalents for a few ASE system procedures, and explicit mocks for administration commands that have no meaning here.

## Requirements

### Requirement: Explicit, not emulated
Each adaptation SHALL be a separate GridGain source selected by the build. The upstream source SHALL stay unchanged, and
the corpus manifest SHALL record the replacement's path, kind and SHA-256.

#### Scenario: Original source
- **WHEN** the original `sp_#count` source is compiled directly
- **THEN** it reports its unsupported dependencies

### Requirement: `sp_#count`
It SHALL list tables from `SYSTEM.TABLES` filtered by a LIKE `objname` (default `%`) in a `schema` (default `PUBLIC`),
with exact `COUNT(*)` as `ROW_COUNT`, and SHALL return `DATA_MB`, `INDEX_MB`, `TOTAL_MB` as NULL with an explanatory message.

#### Scenario: Populated table
- **WHEN** `META_TARGET` has three rows
- **THEN** the row is `["PUBLIC","META_TARGET","3",null,null,null]`, with BIGINT as a string

#### Scenario: Not one snapshot
- **WHEN** counts run
- **THEN** each is its own transaction

### Requirement: `sp_#ls`
It SHALL list tables for `U`, system views (`SYSTEM.SYSTEM_VIEWS`) for `S`, and otherwise search `%<objname>%`, keeping LIKE wildcards and case. Types SHALL be `TABLE` or `SYSTEM_VIEW`. Categories `D`, `P`, `TR`, `V`, `R`, `SP` SHALL return status 1 with a message. Owner and creation date SHALL be NULL. Names with the `WASM_TMP_` prefix SHALL be excluded.

#### Scenario: Unsupported category
- **WHEN** `objname` is `V`
- **THEN** status 1, a message, no result set

### Requirement: `sp_#select`
It SHALL read `SYSTEM.TABLE_COLUMNS` and return one `CMD` column, one SQL line per row, alphabetical, with quoted names and explicit schema.
An unknown or NULL table SHALL return status 1 and "Table is undefined.". It SHALL NOT execute the generated SQL.

#### Scenario: Generated text
- **WHEN** the table has columns Z, A, ID
- **THEN** the lines are `SELECT`, `"A"`, `,"ID"`, `,"Z"`, `FROM "PUBLIC"."META_TARGET"`

### Requirement: Names are literal and bound
Schema and table parameters SHALL use exact catalog spelling without delimiters. Predicates SHALL be bound. Generated identifiers SHALL double embedded quotes.

#### Scenario: Hostile name
- **WHEN** a name contains `"; DROP`
- **THEN** it is treated as a literal name, not executed

### Requirement: DBCC no-op
A `DBCC` statement SHALL record a `kind: mock` message and `MOCK_ADMIN` trace, clear `@@rowcount`, issue no SQL and continue. A later `RETURN` SHALL still set status.

#### Scenario: Example
- **WHEN** `dbcc_noop` runs two DBCC statements
- **THEN** status 0 and `timing.sql_statements` 0

### Requirement: `sp_thresholdaction` mock
It SHALL accept the original four parameters, ignore their meaning, return status 0, and print a message beginning `MOCK sp_thresholdaction:`.

#### Scenario: Either status
- **WHEN** called with `status` 1 or 0
- **THEN** both return 0 and no dump, backup or cleanup occurs

### Requirement: Mocks are labelled
Mocks and rejections SHALL be counted separately from real adaptations in coverage reports.

#### Scenario: Coverage
- **WHEN** the report is generated
- **THEN** it shows 30 original, 3 adapted, 1 mock, 3 rejected
