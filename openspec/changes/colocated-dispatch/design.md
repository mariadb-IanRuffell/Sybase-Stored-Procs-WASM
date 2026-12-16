# Design: Colocated dispatch

## Questions to answer by measurement first

1. Where do the job's SQL statements run when the job is on a non-owner node? Does a read go to the partition primary?
2. What does colocation save per call? Compare `anyNode` and `colocated` over a few hundred calls across many customers on a 3-node cluster, for `sp_customer_360` (read-heavy) and `sp_add_order_item` (write).
3. Does it matter under concurrency, 1 to 16 callers?

Proceed with the rest only if the median improves by a margin worth the API change (suggested: 10% or 1 ms).

## Manifest

Add to `.abi.json`:

```json
"colocation": {"table": "CUSTOMER", "parameter": "customer_id"}
```

Present only when a parameter maps to the table's colocation key through the procedure's first statements. Absent means
`anyNode`. Compiler heuristic: the parameter is compared for equality with the colocation column in the first statement
that touches a colocated table. Anything ambiguous yields no key.

## Client helper

```java
JobTarget target(Manifest m, JsonNode params, Collection<ClusterNode> nodes) {
    var c = m.colocation();
    if (c == null || !params.hasNonNull(c.parameter())) return JobTarget.anyNode(nodes);
    return JobTarget.colocated(c.table(), Tuple.create().set(c.keyColumn(), params.get(c.parameter()).asLong()));
}
```

## EXECUTE

Two options:

- **Explicit clause:** `EXECUTE 'job' UNITS '...' COLOCATE 'CUSTOMER' KEY '1' ARGS '...'`. Simple, visible, no manifest read in the SQL layer.
- **Derived:** the handler reads the manifest from the unit. Couples the SQL layer to the job's resources; reject.

Chosen and implemented: `COLOCATE 'table' KEY column = literal`. The column is named in the statement, because the public colocated target needs a key tuple with column names. The literal becomes an INT, BIGINT, DECIMAL or string.

## Compatibility

Existing requests and statements behave as before. A wrong key still returns a correct result, only slower, because any node holds the data.
