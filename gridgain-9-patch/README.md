# GridGain 9 source changes

The files here are the GridGain 9 source files changed for SQL `EXECUTE`, `EXECUTE ... COLOCATE` and the `EXECUTE_JOB` table function,
with their module paths kept. They are a copy of the working tree of a GridGain 9 checkout based on commit `11e25dbaa2`.

The same change as a diff is `../implementation/GG-9-WASM-Sybase/gridgain-9-execute-statement.patch`; apply that to a checkout with
`git apply`. Copying these files over a checkout of the same base commit gives the same result. Do not push them to any GridGain repository.

New files: `ExecuteJobColumns`, `ExecuteJobTableFunction`, `AsyncTableFunction`, `SqlExecuteJobFunction`, `ExecuteCommand`, `ExecuteHandler`,
`ExecutePlan`, `IgniteSqlExecute`, `SqlExecuteParserTest`, `ItSqlExecuteTest`. The rest are edits to existing files.
