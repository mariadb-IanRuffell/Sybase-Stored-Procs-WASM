## MODIFIED Requirements

### Requirement: Dispatch target
Callers SHALL choose the target. When the procedure's manifest declares a colocation key and the request supplies it, callers
SHOULD target the partition owner with `JobTarget.colocated(table, key)`. Otherwise they SHALL use `JobTarget.anyNode(nodes)`.
The host does not route.

#### Scenario: Keyed call
- **WHEN** `sp_customer_360` is called with `customer_id` 7 and the manifest names `CUSTOMER` and `customer_id`
- **THEN** the job runs on the node that owns customer 7's partition

#### Scenario: No key
- **WHEN** a procedure has no colocation entry
- **THEN** the caller uses any node

#### Scenario: Wrong key
- **WHEN** a key points at the wrong partition
- **THEN** the result is still correct

## ADDED Requirements

### Requirement: Colocation declared in the manifest
The ABI manifest SHALL carry an optional `colocation` object `{table, parameter}`, present only when the compiler can derive it unambiguously.

#### Scenario: Ambiguous
- **WHEN** a procedure touches two customers' rows from different parameters
- **THEN** no `colocation` is emitted
