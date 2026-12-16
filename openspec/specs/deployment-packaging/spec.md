# Deployment and Packaging Specification

## Purpose

Build the deployment unit, put the right libraries on the nodes, and deploy to a cluster or an embedded node.

## Requirements

### Requirement: Deployment unit contents
The unit SHALL contain the job classes, the generated WASM, manifests and bindings as resources, and (when built) the AOT classes and index.

#### Scenario: Jar size
- **WHEN** the unit is built without the corpus
- **THEN** it is small (about 66 KB before corpus and AOT classes)

### Requirement: Node-side libraries
Jackson SHALL be taken from the node (scope `provided`). The Chicory runtime and wasm jars SHALL be placed in each node's
`lib/`, so they load once and stay warm. The compiler and ASM jars SHALL NOT be needed on nodes when build-time AOT is used.

#### Scenario: Missing runtime
- **WHEN** the nodes lack the Chicory jars
- **THEN** jobs fail with `NoClassDefFoundError`, and changing the scope back to `compile` bundles it at about 14 ms per call

### Requirement: Cold-load cost documented
The documentation SHALL record that GridGain loads unit classes fresh per job, so bundled libraries cost: an
`ObjectMapper` build about 58 ms, a Chicory parse and instantiate about 14 ms, against about 0 and 0.7 ms when on the node.

#### Scenario: Result
- **WHEN** libraries move to the node
- **THEN** `sp_customer_360` drops from about 96 ms to about 18 ms

### Requirement: Build outputs
Maven SHALL package the unit; the AOT step SHALL run in `process-classes`. Embedded harnesses (`Customer360Checks`, `CorpusChecks`, `ComputeDemo`) SHALL be excluded from the unit.

#### Scenario: Harness excluded
- **WHEN** the unit jar is listed
- **THEN** no demo harness classes appear

### Requirement: Deploy script
A script SHALL build, deploy the unit through the REST API under one name and version, and remove old versions.

#### Scenario: Redeploy
- **WHEN** the script runs twice
- **THEN** one version remains deployed

### Requirement: Embedded demo
A Gradle flow SHALL start a disposable node with `aipersist` storage on loopback ports (network 33490, client 10890, REST 10390), deploy the unit, run checks, restart the node and verify persistence.

#### Scenario: Restart check
- **WHEN** the flow finishes
- **THEN** it prints "ALL COMPUTE CHECKS PASSED" with persistent data verified after restart

### Requirement: Configurable locations
The GridGain source checkout, Python interpreter and licence path SHALL be overridable by environment variables.

#### Scenario: Custom licence
- **WHEN** `GG_LICENSE` is set
- **THEN** the node uses it

### Requirement: Storage region capped
Cluster nodes SHALL have their storage region capped so they are not OOM-killed under load.

#### Scenario: Load test
- **WHEN** a benchmark runs on the cluster
- **THEN** no node is killed for memory

### Requirement: No product edits
The build SHALL NOT modify the GridGain source or settings, apart from the optional `EXECUTE` patch applied by the operator.

#### Scenario: Source clean
- **WHEN** the demos finish
- **THEN** the GridGain checkout has no changes
