/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.exec.exp.func;

import java.util.function.Supplier;
import org.apache.calcite.rex.RexCall;
import org.apache.ignite.internal.sql.engine.exec.ExecutionContext;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteHandler;
import org.apache.ignite.internal.sql.engine.exec.exp.SqlScalar;
import org.apache.ignite.internal.sql.engine.sql.fun.IgniteSqlOperatorTable;
import org.jetbrains.annotations.Nullable;

/** Implementation of {@link TableFunctionRegistry}. */
public class TableFunctionRegistryImpl implements TableFunctionRegistry {
    private final Supplier<@Nullable ExecuteHandler> executeHandler;

    /** Creates a registry without a compute handler; {@code EXECUTE_JOB} then fails when run. */
    public TableFunctionRegistryImpl() {
        this(() -> null);
    }

    /** Constructor. */
    public TableFunctionRegistryImpl(Supplier<@Nullable ExecuteHandler> executeHandler) {
        this.executeHandler = executeHandler;
    }

    /** {@inheritDoc} */
    @Override
    public <RowT> TableFunction<RowT> getTableFunction(ExecutionContext<RowT> ctx, RexCall rexCall) {
        if (rexCall.getOperator() == IgniteSqlOperatorTable.SYSTEM_RANGE) {
            SqlScalar<Number> start = ctx.expressionFactory().scalar(rexCall.operands.get(0));
            SqlScalar<Number> end = ctx.expressionFactory().scalar(rexCall.operands.get(1));
            SqlScalar<Number> increment;

            if (rexCall.operands.size() > 2) {
                increment = rexCall.operands.get(2) != null ? ctx.expressionFactory().scalar(rexCall.operands.get(2)) : null;
            } else {
                increment = null;
            }

            return new SystemRangeTableFunction<>(start, end, increment);
        } else if (rexCall.getOperator() == IgniteSqlOperatorTable.EXECUTE_JOB) {
            return new ExecuteJobTableFunction<>(executeHandler, rexCall);
        } else {
            throw new IllegalArgumentException("Unsupported table function: " + rexCall.getOperator());
        }
    }
}
