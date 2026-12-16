/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.client.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;
import org.apache.ignite.internal.sql.engine.SqlQueryType;
import org.apache.ignite.internal.testframework.BaseIgniteAbstractTest;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SqlQueryType} usage in JDBC statements.
 */
public class SqlQueryTypeInJdbcTest extends BaseIgniteAbstractTest {

    @Test
    public void selectStatementQueries() {
        Set<SqlQueryType> types = Set.of(
                SqlQueryType.QUERY,
                SqlQueryType.EXPLAIN,
                SqlQueryType.SHOW,
                SqlQueryType.COPY,
                SqlQueryType.EXECUTE
        );

        assertEquals(types, JdbcQueryEventHandlerImpl.SELECT_STATEMENT_QUERIES);
    }

    @Test
    public void updateStatementQueries() {
        Set<SqlQueryType> types = Set.of(
                SqlQueryType.DDL,
                SqlQueryType.DML,
                SqlQueryType.KILL,
                SqlQueryType.REFRESH_STATISTICS
        );

        assertEquals(types, JdbcQueryEventHandlerImpl.UPDATE_STATEMENT_QUERIES);
    }

    @Test
    public void zeroUpdateCountQueries() {
        Set<SqlQueryType> types = Set.of(
                SqlQueryType.DDL,
                SqlQueryType.DCL,
                SqlQueryType.KILL,
                SqlQueryType.REFRESH_STATISTICS,
                SqlQueryType.TX_CONTROL
        );

        assertEquals(types, JdbcHandlerBase.ZERO_UPDATE_COUNT_QUERIES);
    }
}
