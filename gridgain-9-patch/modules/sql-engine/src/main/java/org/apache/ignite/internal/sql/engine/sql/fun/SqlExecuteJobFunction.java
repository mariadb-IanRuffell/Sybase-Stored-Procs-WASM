/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.sql.fun;

import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlOperatorBinding;
import org.apache.calcite.sql.SqlTableFunction;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlOperandCountRanges;
import org.apache.calcite.sql.type.SqlReturnTypeInference;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteJobColumns;

/**
 * The {@code EXECUTE_JOB} table function: runs a compute job and returns one result set of the job's JSON answer as rows.
 *
 * <pre>
 * EXECUTE_JOB(job_class, units, args, columns, result_set [, colocate_table, key_column, key_value])
 * </pre>
 *
 * <p>All operands must be literals. {@code columns} is a list such as {@code 'id INT, name VARCHAR'} that gives the row type;
 * {@code result_set} is 1-based.
 */
public class SqlExecuteJobFunction extends SqlFunction implements SqlTableFunction {
    SqlExecuteJobFunction() {
        super(
                "EXECUTE_JOB",
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.CURSOR,
                null,
                OperandTypes.variadic(SqlOperandCountRanges.between(5, 8)),
                SqlFunctionCategory.USER_DEFINED_TABLE_FUNCTION);
    }

    @Override
    public boolean isDeterministic() {
        return false;
    }

    @Override
    public SqlReturnTypeInference getRowTypeInference() {
        return (SqlOperatorBinding cb) -> {
            String columns = cb.getOperandLiteralValue(3, String.class);

            if (columns == null) {
                throw new IllegalArgumentException("EXECUTE_JOB: the column list (fourth argument) must be a string literal");
            }

            return ExecuteJobColumns.rowType(cb.getTypeFactory(), ExecuteJobColumns.parse(columns));
        };
    }
}
