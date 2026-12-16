# Tasks

## 1. Measure
- [ ] 1.1 Start the 3-node cluster and deploy the current unit
- [ ] 1.2 Benchmark `sp_customer_360`, `sp_recalc_loyalty_tier`, `sp_add_order_item` with `anyNode`, 300 calls each over distinct customers
- [ ] 1.3 Repeat with `colocated` targets; record median, p95 and calls per second at 1, 4, 16 threads
- [ ] 1.4 Decide go or no-go against the threshold in `design.md`

## 2. Compiler
- [ ] 2.1 Emit `colocation` in the ABI manifest when derivable
- [ ] 2.2 Unit tests: derivable, ambiguous, none

## 3. Client dispatch
- [ ] 3.1 Add the target helper
- [ ] 3.2 Switch the demos, checks and parity classes to it
- [ ] 3.3 Confirm results are identical for every checked procedure

## 4. EXECUTE
- [ ] 4.1 Add the `COLOCATE ... KEY ...` clause to the grammar, parse tree and handler
- [ ] 4.2 Tests: colocated run, bad table, bad key type
- [ ] 4.3 Update the JDBC and ODBC demos

## 5. Docs
- [ ] 5.1 Record the measured result in `project.md` open question 3
- [ ] 5.2 Archive the change after merge
