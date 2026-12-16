/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import java.util.Set;
import org.apache.ignite.internal.testframework.BaseIgniteAbstractTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tests for {@link SqlQueryType}.
 */
public class SqlQueryTypeSelfTest extends BaseIgniteAbstractTest {

    @ParameterizedTest
    @EnumSource(SqlQueryType.class)
    public void supportsParseResultCaching(SqlQueryType queryType) {
        Set<SqlQueryType> types = Set.of(
                SqlQueryType.QUERY,
                SqlQueryType.DML
        );
        assertEquals(types.contains(queryType), queryType.supportsParseResultCaching(),  queryType.name());
    }

    @ParameterizedTest
    @EnumSource(SqlQueryType.class)
    public void supportsExplain(SqlQueryType queryType) {
        Set<SqlQueryType> types = Set.of(
                SqlQueryType.QUERY,
                SqlQueryType.DML
        );
        assertEquals(types.contains(queryType), queryType.supportsExplain(), queryType.name());
    }

    @ParameterizedTest
    @EnumSource(SqlQueryType.class)
    public void supportsExplicitTransactions(SqlQueryType queryType) {
        // OptimizingPhaseHandler ensureStatementMatchesTx

        Set<SqlQueryType> types = Set.of(
                SqlQueryType.QUERY,
                SqlQueryType.DML,
                SqlQueryType.EXPLAIN,
                SqlQueryType.KILL,
                SqlQueryType.REFRESH_STATISTICS,
                SqlQueryType.SHOW,
                SqlQueryType.COPY,
                SqlQueryType.EXECUTE
        );
        assertEquals(types.contains(queryType), queryType.supportsExplicitTransactions(), queryType.name());
    }

    @ParameterizedTest
    @EnumSource(SqlQueryType.class)
    public void supportsTransactions(SqlQueryType queryType) {
        // ScriptTransactionContext registerCursorFuture

        Set<SqlQueryType> types = Set.of(
                SqlQueryType.QUERY,
                SqlQueryType.DML
        );
        assertEquals(types.contains(queryType), queryType.supportsTransactions(), queryType.name());
    }

    @ParameterizedTest
    @EnumSource(SqlQueryType.class)
    public void supportsIndependentExecution(SqlQueryType queryType) {
        // ValidationHelper validateParsedStatement

        Set<SqlQueryType> types = Set.of(
                SqlQueryType.QUERY,
                SqlQueryType.DML,
                SqlQueryType.DDL,
                SqlQueryType.DCL,
                SqlQueryType.EXPLAIN,
                SqlQueryType.KILL,
                SqlQueryType.REFRESH_STATISTICS,
                SqlQueryType.SHOW,
                SqlQueryType.COPY,
                SqlQueryType.EXECUTE
        );
        assertEquals(types.contains(queryType), queryType.supportsIndependentExecution(), queryType.name());

        Set<SqlQueryType> singleStmtTypes = SqlQueryType.SINGLE_STMT_TYPES;
        assertEquals(singleStmtTypes.contains(queryType), types.contains(queryType), queryType.name()
                + " SINGLE_STMT_TYPES/standaloneStatement do not match");
    }

    @ParameterizedTest
    @EnumSource(SqlQueryType.class)
    public void implicitTransactionReadOnlyMode(SqlQueryType queryType) {
        // ExecutionService executeQuery
        // ExecutionService executeExecutablePlan
        Map<SqlQueryType, Boolean> implicitTxReadOnlyMode = Map.of(
                SqlQueryType.QUERY, true,
                SqlQueryType.EXPLAIN, true,
                SqlQueryType.DML, false
        );

        if (implicitTxReadOnlyMode.containsKey(queryType)) {
            assertEquals(queryType.implicitTransactionReadOnlyMode(), implicitTxReadOnlyMode.get(queryType));
        } else {
            assertThrows(UnsupportedOperationException.class,
                    queryType::implicitTransactionReadOnlyMode,
                    queryType.name() + " should not support this method"
            );
        }
    }

    @ParameterizedTest
    @EnumSource(SqlQueryType.class)
    public void hasRowSet(SqlQueryType queryType) {
        // AsyncResultSetImpl hasRowSet

        Set<SqlQueryType> types = Set.of(
                SqlQueryType.QUERY,
                SqlQueryType.EXPLAIN,
                SqlQueryType.SHOW,
                SqlQueryType.COPY,
                SqlQueryType.EXECUTE
        );
        assertEquals(types.contains(queryType), queryType.hasRowSet(), queryType.name());
    }

    @ParameterizedTest
    @EnumSource(SqlQueryType.class)
    public void returnsAffectedRows(SqlQueryType queryType) {
        // AsyncResultSetImpl affectedRows

        Set<SqlQueryType> types = Set.of(
                SqlQueryType.DML
        );
        assertEquals(types.contains(queryType), queryType.returnsAffectedRows(), queryType.name());
    }

    @ParameterizedTest
    @EnumSource(SqlQueryType.class)
    public void supportsWasApplied(SqlQueryType queryType) {
        // AsyncResultSetImpl wasApplied
        Set<SqlQueryType> types = Set.of(
                SqlQueryType.DDL,
                SqlQueryType.DCL,
                SqlQueryType.KILL,
                SqlQueryType.REFRESH_STATISTICS
        );
        assertEquals(types.contains(queryType), queryType.supportsWasApplied(), queryType.name());
    }
}
