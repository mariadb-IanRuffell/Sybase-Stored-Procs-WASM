/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.exec.execute;

import java.util.concurrent.CompletableFuture;
import org.jetbrains.annotations.Nullable;

/**
 * Runs the compute job named by an SQL {@code EXECUTE} statement.
 *
 * <p>The SQL engine cannot depend on the compute module (compute depends on SQL), so the node registers an implementation on start.
 */
public interface ExecuteHandler {
    /**
     * Runs the job on a cluster node and completes with its result rendered as a string.
     *
     * @param command The command.
     * @return Job result as a string, or {@code null} if the job returned {@code null}.
     */
    CompletableFuture<@Nullable String> execute(ExecuteCommand command);
}
