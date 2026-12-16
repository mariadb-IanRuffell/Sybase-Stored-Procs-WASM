# Typed Values Specification

## Purpose

Carry ASE scalar values through WASM, which only has integers, without losing precision, scale or NULL.

## Requirements

### Requirement: Handles
A parameter, local, identity value or output SHALL be an `i32` handle into a per-call table of Java values. Handle `0`
SHALL mean SQL NULL. A handle for integer zero SHALL be nonzero. Handles SHALL be discarded when the call ends.

#### Scenario: Zero versus NULL
- **WHEN** `@x` is assigned `0`
- **THEN** its handle is nonzero and decodes to 0, and `IF @x IS NULL` is false

### Requirement: Unboxed values
Procedure status, `@@rowcount`, `@@sqlstatus` and predicate booleans SHALL be plain `i32` values, not handles.

#### Scenario: Row count
- **WHEN** an UPDATE touches two rows
- **THEN** WASM stores 2 in its `@@rowcount` local directly

### Requirement: Type mapping
The runtime SHALL map ASE types as follows.

| ASE | GridGain / Java | JSON |
| --- | --- | --- |
| tinyint, smallint, int, bigint, unsigned variants | range-checked SMALLINT/INT/BIGINT; unsigned bigint as DECIMAL(20,0) | small ints as numbers; BIGINT and unsigned BIGINT as strings |
| bit | SMALLINT 0 or 1 (BOOLEAN accepted as input) | 0 or 1 |
| numeric, decimal, money, smallmoney | DECIMAL / BigDecimal up to precision 38; money scale 4 | decimal strings |
| real, float, double | REAL/Float or DOUBLE/Double, finite only | numbers |
| char, varchar, nchar, nvarchar, unichar, univarchar, text, unitext, sysname | VARCHAR/String, length checked, CHAR space padded | strings |
| binary, varbinary, image, timestamp | VARBINARY/byte[], fixed binary zero padded; ASE timestamp is 8 bytes | `0x` hex strings |
| date | DATE | ISO date |
| time, bigtime | TIME(6) | ISO local time |
| datetime, smalldatetime, bigdatetime | TIMESTAMP(6) | ISO local datetime, no zone |

#### Scenario: Maximum bigint
- **WHEN** `big` is `"9223372036854775807"`
- **THEN** the value round-trips with every digit intact

### Requirement: Exact decimals
Decimals SHALL NOT pass through a floating-point type. Assignment scaling SHALL use HALF_UP. `CONVERT(int, x)` SHALL truncate toward zero.

#### Scenario: numeric(38,9)
- **WHEN** `amount` is `"12345678901234567890123456789.123456789"`
- **THEN** the output is the identical string

### Requirement: Strict input validation
The runtime SHALL fail the call on integer overflow, a fractional value for an integer, excess decimal scale, a
malformed binary string, an over-long string, or a type not mapped.

#### Scenario: Fractional integer
- **WHEN** an `int` parameter receives `1.5`
- **THEN** the call fails and no SQL runs

### Requirement: Placeholders cast explicitly
Every SQL placeholder SHALL carry an explicit CAST to the declared GridGain type.

#### Scenario: Null parameter
- **WHEN** a NULL VARCHAR is bound
- **THEN** the statement has `CAST(? AS VARCHAR(n))` so the planner can type it

### Requirement: Assignment semantics
A SELECT assignment SHALL keep the variable's previous value when the query returns no rows, and SHALL use the last
row otherwise, coerced to the declared type. Uninitialised locals and omitted outputs SHALL be NULL. Defaults apply only to omitted inputs.

#### Scenario: Empty select
- **WHEN** `SELECT @tier = tier FROM t WHERE 1=0` runs with `@tier = 'A'`
- **THEN** `@tier` is still `'A'`

### Requirement: Empty strings
An empty string SHALL normalise to one blank, as ASE does.

#### Scenario: Empty varchar
- **WHEN** `''` is stored in a varchar variable
- **THEN** it reads back as `" "`

### Requirement: Text locators
A `text_locator` parameter SHALL accept `{"text":"..."}` and treat it as a materialised value. Raw ASE locator tokens SHALL be rejected.

#### Scenario: Large text
- **WHEN** a 70,000 character value is sent
- **THEN** it is stored and returned intact

### Requirement: Unemulated semantics are documented
The runtime SHALL NOT emulate datetime tick or smalldatetime rounding, charset or collation, native text/image
locators, or automatic `timestamp` updates, and the documentation SHALL say so.

#### Scenario: Documentation
- **WHEN** a reader looks up datetime behaviour
- **THEN** the limitation is stated
