/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.exec.exp.func;

import java.util.concurrent.CompletableFuture;
import org.apache.ignite.internal.sql.engine.exec.ExecutionContext;

/**
 * A table function that has to wait for something (such as a compute job) before it can return its first row.
 *
 * <p>The scan opens it without blocking: the execution thread that runs a query fragment must not wait for a job, because the job may
 * itself need that thread (for SQL that it runs against the same node).
 *
 * @param <RowT> Row type.
 */
public interface AsyncTableFunction<RowT> extends TableFunction<RowT> {
    /** Starts the function and completes with the instance that returns its rows. */
    CompletableFuture<TableFunctionInstance<RowT>> createInstanceAsync(ExecutionContext<RowT> ctx);
}
