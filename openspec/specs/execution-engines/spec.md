# Execution Engines Specification

## Purpose

Choose how a WASM module runs inside the job: interpreted or compiled to JVM bytecode.

## Requirements

### Requirement: Three engines
The host SHALL support the Chicory interpreter (`interpreter`), run-time compilation (`run-time`) and compiled classes
produced at build time (`build-time`), and SHALL report the one used in `timing.wasm_engine`.

#### Scenario: Reported engine
- **WHEN** a procedure runs
- **THEN** `wasm_engine` is one of the three values

### Requirement: AOT by default
Unless forced otherwise, the host SHALL prefer `build-time`, then `run-time`, then `interpreter`.

#### Scenario: Index hit
- **WHEN** a module appears in `example/sybase/aot/index.properties`
- **THEN** its compiled class is used and nothing is compiled on the node

#### Scenario: Compiler jar missing
- **WHEN** no compiled class exists and the compiler is not on the classpath
- **THEN** the interpreter runs the module and the call succeeds

### Requirement: Mode override
`SYBASE_WASM_MODE=interpreter` or `-Dsybase.wasm.mode=interpreter` SHALL force the interpreter.

#### Scenario: Forced
- **WHEN** the variable is set
- **THEN** every call reports `interpreter`

### Requirement: Build-time compilation
The build SHALL compile every module under `generated/` into a class `example.sybase.aot.M<i>`, write the index and
compile the generated entry sources, in the same step that packages the unit.

#### Scenario: Package
- **WHEN** `mvn package` runs
- **THEN** the jar contains one class set per module and `index.properties` mapping resource path to class

### Requirement: Module and machine factory cached together
A compiled machine factory only accepts the exact parsed module object it was built from. The host SHALL cache the
parsed module and its factory together for the JVM's life.

#### Scenario: Second call
- **WHEN** the same procedure runs twice on one node
- **THEN** no second parse or compile occurs and no "module does not match factory" error arises

### Requirement: Cache must survive jobs
Each job loads deployment-unit classes fresh, so the cache class SHALL live on the node classpath (`lib/` or `ext-lib`)
and be `public`, or caches reset every call.

#### Scenario: Cold library
- **WHEN** the cache class is only in the unit jar
- **THEN** each call pays parse cost (about 4 to 9 ms for run-time compile, about 2 ms build-time)

### Requirement: Tracing forces the interpreter
A call with `trace: true` SHALL use the interpreter, because local-variable write tracing needs its execution listener.

#### Scenario: Traced call
- **WHEN** `trace` is true
- **THEN** `wasm_engine` is `interpreter`

### Requirement: Cancellation granularity
Under compiled engines cancellation SHALL be honoured at the next host call. CPU-only WASM loops are not interruptible.

#### Scenario: Cancel between statements
- **WHEN** a job is cancelled while WASM is looping with no host calls
- **THEN** cancellation takes effect at the next SQL call

### Requirement: Fallback for oversized functions
A function too large for the JVM SHALL stay interpreted without failing the call (`InterpreterFallback.SILENT`).

#### Scenario: Huge function
- **WHEN** the compiler cannot emit a method
- **THEN** that function is interpreted and results are unchanged

### Requirement: Equivalence
Results from the three engines SHALL be identical for the checked procedures.

#### Scenario: Customer 360 checks
- **WHEN** the 23-call Customer 360 suite runs under each engine
- **THEN** all checks pass and outputs match

### Requirement: Performance expectation recorded
The documentation SHALL state that AOT showed no measurable gain on these procedures because time is in SQL, and that it benefits WASM-heavy loops.

#### Scenario: Measured
- **WHEN** reading the performance notes
- **THEN** medians are shown near 18 ms (build-time) and 19.6 ms (interpreter) including SQL
