/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.sql;

import static org.apache.ignite.internal.sql.engine.util.SqlTestUtils.assertThrowsSqlException;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.apache.calcite.sql.SqlNode;
import org.apache.ignite.internal.sql.engine.SqlQueryType;
import org.apache.ignite.internal.sql.engine.util.Commons;
import org.apache.ignite.lang.ErrorGroups.Sql;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Tests for EXECUTE SQL statement. */
public class SqlExecuteParserTest extends AbstractParserTest {
    @Test
    public void jobClassOnly() {
        String stmt = "EXECUTE 'org.example.MyJob'";

        IgniteSqlExecute execute = assertInstanceOf(IgniteSqlExecute.class, parse(stmt));

        assertEquals("org.example.MyJob", execute.jobClass().toValue());
        assertEquals(List.of(), execute.units());
        assertNull(execute.args());
        assertEquals(SqlQueryType.EXECUTE, Commons.getQueryType(execute));

        expectUnparsed(execute, stmt);
    }

    @Test
    public void unitsAndArgs() {
        String stmt = "EXECUTE 'org.example.MyJob' UNITS 'a:1.0.0', 'b:2.0.0' ARGS '{\"x\":1}'";

        SqlNode node = parse(stmt);

        IgniteSqlExecute execute = assertInstanceOf(IgniteSqlExecute.class, node);

        assertEquals(List.of("a:1.0.0", "b:2.0.0"), execute.units());
        assertEquals("{\"x\":1}", execute.args().toValue());

        expectUnparsed(execute, "EXECUTE 'org.example.MyJob' UNITS 'a:1.0.0', 'b:2.0.0' ARGS '{\"x\":1}'");
    }

    @Test
    public void colocate() {
        IgniteSqlExecute execute = assertInstanceOf(IgniteSqlExecute.class,
                parse("EXECUTE 'org.example.MyJob' UNITS 'a:1' COLOCATE 'CUSTOMER' KEY customer_id = 42 ARGS 'x'"));

        assertEquals("CUSTOMER", execute.colocateTable().toValue());
        assertEquals("CUSTOMER_ID", execute.keyColumn().getSimple());
        assertEquals("42", execute.keyValue().toValue());
        assertEquals("x", execute.args().toValue());

        IgniteSqlExecute text = assertInstanceOf(IgniteSqlExecute.class, parse("EXECUTE 'j' COLOCATE 't' KEY k = 'abc'"));

        assertEquals("abc", text.keyValue().toValue());
        assertNull(text.args());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "EXECUTE",
            "EXECUTE 1",
            "EXECUTE 'job' UNITS",
            "EXECUTE 'job' ARGS 1",
            "EXECUTE 'job' ARGS 'a' UNITS 'u:1'",
            "EXECUTE 'job' COLOCATE 't'",
            "EXECUTE 'job' COLOCATE 't' KEY",
            "EXECUTE 'job' COLOCATE 't' KEY k",
            "EXECUTE 'job' COLOCATE 't' KEY k = ",
            "EXECUTE 'job' ARGS 'a' COLOCATE 't' KEY k = 1",
    })
    public void invalid(String stmt) {
        assertThrowsSqlException(Sql.STMT_PARSE_ERR, "Failed to parse query", () -> parse(stmt));
    }
}
