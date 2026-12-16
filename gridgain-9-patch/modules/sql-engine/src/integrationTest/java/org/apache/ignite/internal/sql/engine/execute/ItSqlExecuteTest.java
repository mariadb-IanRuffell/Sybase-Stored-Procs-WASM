/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.execute;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.apache.ignite.compute.JobDescriptor;
import org.apache.ignite.compute.JobTarget;
import org.apache.ignite.table.Tuple;
import org.apache.ignite.compute.ComputeJob;
import org.apache.ignite.compute.JobExecutionContext;
import org.apache.ignite.internal.sql.BaseSqlIntegrationTest;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** End-to-end tests of the SQL {@code EXECUTE} statement, which runs a compute job. */
public class ItSqlExecuteTest extends BaseSqlIntegrationTest {
    @Override
    protected int initialNodes() {
        return 3;
    }

    @Test
    void executeReturnsJobResult() {
        List<List<Object>> rows = sql("EXECUTE '" + EchoJob.class.getName() + "' ARGS 'hello'");

        assertEquals(List.of(List.of("echo:hello")), rows);
    }

    @Test
    void executeWithoutArgs() {
        List<List<Object>> rows = sql("EXECUTE '" + EchoJob.class.getName() + "'");

        assertEquals(List.of(List.of("echo:null")), rows);
    }

    @Test
    void executeFromAnyEntryNode() {
        for (int node = 0; node < initialNodes(); node++) {
            List<List<Object>> rows = sql(node, null, "EXECUTE '" + EchoJob.class.getName() + "' ARGS 'x'", new Object[0]);

            assertEquals(List.of(List.of("echo:x")), rows);
        }
    }

    @Test
    void colocatedRunsOnTheNodeThatOwnsTheKey() {
        sql("CREATE TABLE colocated_t (id INT PRIMARY KEY, v INT)");

        Set<String> nodesSeen = new TreeSet<>();

        for (int key = 0; key < 40; key++) {
            String expected = CLUSTER.node(0).compute().execute(
                    JobTarget.colocated("COLOCATED_T", Tuple.create().set("ID", key)),
                    JobDescriptor.builder(WhereJob.class).build(),
                    null
            );

            List<List<Object>> rows = sql(
                    "EXECUTE '" + WhereJob.class.getName() + "' COLOCATE 'COLOCATED_T' KEY id = " + key + " ARGS 'x'");

            assertEquals(List.of(List.of(expected)), rows, "key " + key);

            nodesSeen.add(expected);
        }

        // The keys must spread over more than one node, otherwise the check proves nothing.
        assertEquals(initialNodes(), nodesSeen.size(), nodesSeen.toString());
    }

    @Test
    void colocatedWithUnknownTableFails() {
        assertThrows(Exception.class, () -> sql("EXECUTE '" + EchoJob.class.getName() + "' COLOCATE 'NO_SUCH_TABLE' KEY id = 1"));
    }

    @Test
    void unknownJobClassFails() {
        assertThrows(Exception.class, () -> sql("EXECUTE 'no.such.Job'"));
    }

    @Test
    void badUnitFormatFails() {
        assertThrows(Exception.class, () -> sql("EXECUTE '" + EchoJob.class.getName() + "' UNITS 'oops'"));
    }

    private static final String ROWS_JOB_JSON = "{\"node\":\"n\",\"status\":0,\"outputs\":{},\"result_sets\":["
            + "{\"columns\":[\"id\",\"name\",\"total\"],\"rows\":[[1,\"ann\",10.50],[2,\"bob\",20.25],[3,null,5]]},"
            + "{\"columns\":[\"k\"],\"rows\":[[7]]}]}";

    private static String rowsCall(String columns, int resultSet) {
        return "EXECUTE_JOB('" + RowsJob.class.getName() + "', '', NULL, '" + columns + "', " + resultSet + ")";
    }

    @Test
    void tableFunctionReturnsTypedRows() {
        List<List<Object>> rows = sql("SELECT id, name, total FROM TABLE(" + rowsCall("id INT, name VARCHAR, total DECIMAL(10,2)", 1)
                + ") ORDER BY id");

        assertEquals(3, rows.size());
        assertEquals(List.of(1, "ann", new java.math.BigDecimal("10.50")), rows.get(0));
        assertEquals(java.util.Arrays.asList(3, null, new java.math.BigDecimal("5.00")), rows.get(2));
    }

    @Test
    void tableFunctionComposesWithFilterAggregateAndJoin() {
        sql("CREATE TABLE tf_names (id INT PRIMARY KEY, city VARCHAR)");
        sql("INSERT INTO tf_names VALUES (1, 'oslo'), (2, 'rome')");

        String call = "TABLE(" + rowsCall("id INT, name VARCHAR, total DECIMAL(10,2)", 1) + ")";

        assertEquals(List.of(List.of(2L, new java.math.BigDecimal("30.75"))),
                sql("SELECT COUNT(*), SUM(total) FROM " + call + " WHERE id < 3"));

        assertEquals(List.of(List.of("rome", "bob")),
                sql("SELECT n.city, t.name FROM " + call + " t JOIN tf_names n ON n.id = t.id WHERE t.total > 15"));

        // The second result set is addressed by its number.
        assertEquals(List.of(List.of(7)), sql("SELECT k FROM TABLE(" + rowsCall("k INT", 2) + ")"));
    }

    @Test
    void tableFunctionColocated() {
        sql("CREATE TABLE tf_col (id INT PRIMARY KEY, v INT)");

        List<List<Object>> rows = sql("SELECT k FROM TABLE(EXECUTE_JOB('" + RowsJob.class.getName()
                + "', '', NULL, 'k INT', 2, 'TF_COL', 'id', 5))");

        assertEquals(List.of(List.of(7)), rows);
    }

    @Test
    void tableFunctionWrongColumnCountFails() {
        assertThrows(Exception.class, () -> sql("SELECT * FROM TABLE(" + rowsCall("id INT", 1) + ")"));
    }

    @Test
    void tableFunctionBadTypeFails() {
        assertThrows(Exception.class, () -> sql("SELECT * FROM TABLE(" + rowsCall("id BLOB", 1) + ")"));
    }

    @Test
    void tableFunctionJobMaySelfQueryWithoutDeadlock() {
        sql("CREATE TABLE tf_self (id INT PRIMARY KEY, v INT)");
        sql("INSERT INTO tf_self SELECT x, x FROM TABLE(SYSTEM_RANGE(1, 200))");

        // The job runs SQL that needs the same execution threads as the query that started it; many in parallel to fill the pools.
        java.util.List<java.util.concurrent.CompletableFuture<List<List<Object>>>> all = new java.util.ArrayList<>();

        for (int i = 0; i < 32; i++) {
            all.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> sql("SELECT n FROM TABLE(EXECUTE_JOB('"
                    + SelfQueryJob.class.getName() + "', '', NULL, 'n BIGINT', 1))")));
        }

        for (var f : all) {
            assertEquals(List.of(List.of(200L)), f.orTimeout(60, java.util.concurrent.TimeUnit.SECONDS).join());
        }
    }

    /** Job that queries the cluster over SQL and reports the count as a result set. */
    public static class SelfQueryJob implements ComputeJob<String, String> {
        @Override
        public @Nullable java.util.concurrent.CompletableFuture<String> executeAsync(JobExecutionContext context, @Nullable String arg) {
            long n;

            try (var rs = context.ignite().sql().execute((org.apache.ignite.tx.Transaction) null, "SELECT COUNT(*) FROM tf_self")) {
                n = rs.next().longValue(0);
            }

            return java.util.concurrent.CompletableFuture.completedFuture("{\"result_sets\":[{\"columns\":[\"n\"],\"rows\":[[" + n + "]]}]}");
        }
    }

    /** Job that answers with two result sets in the format of the Sybase WASM job. */
    public static class RowsJob implements ComputeJob<String, String> {
        @Override
        public @Nullable java.util.concurrent.CompletableFuture<String> executeAsync(JobExecutionContext context, @Nullable String arg) {
            return java.util.concurrent.CompletableFuture.completedFuture(ROWS_JOB_JSON);
        }
    }

    /** Job that returns the name of the node it runs on. */
    public static class WhereJob implements ComputeJob<String, String> {
        @Override
        public @Nullable java.util.concurrent.CompletableFuture<String> executeAsync(JobExecutionContext context, @Nullable String arg) {
            return java.util.concurrent.CompletableFuture.completedFuture(context.ignite().name());
        }
    }

    /** Job that echoes its argument. */
    public static class EchoJob implements ComputeJob<String, String> {
        @Override
        public @Nullable java.util.concurrent.CompletableFuture<String> executeAsync(JobExecutionContext context, @Nullable String arg) {
            return java.util.concurrent.CompletableFuture.completedFuture("echo:" + arg);
        }
    }
}
