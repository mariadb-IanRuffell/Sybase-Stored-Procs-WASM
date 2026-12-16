/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.exec;

import static org.apache.ignite.internal.sql.engine.exec.PrivilegesCollector.getPrivileges;
import static org.gridgain.internal.security.context.GridGainSecurity.getWith;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import org.apache.ignite.internal.catalog.CatalogService;
import org.apache.ignite.internal.hlc.HybridTimestamp;
import org.apache.ignite.internal.sql.engine.InternalSqlRow;
import org.apache.ignite.internal.sql.engine.SqlOperationContext;
import org.apache.ignite.internal.sql.engine.SqlQueryType;
import org.apache.ignite.internal.sql.engine.api.kill.CancellableOperationType;
import org.apache.ignite.internal.sql.engine.prepare.DdlPlan;
import org.apache.ignite.internal.sql.engine.prepare.KillPlan;
import org.apache.ignite.internal.sql.engine.prepare.QueryPlan;
import org.apache.ignite.internal.sql.engine.prepare.RefreshStatisticsPlan;
import org.gridgain.internal.rbac.authorization.Authorizer;
import org.gridgain.internal.rbac.privileges.Action;
import org.gridgain.internal.rbac.privileges.Privilege;
import org.gridgain.internal.rbac.privileges.Selector;
import org.gridgain.internal.security.context.SecurityContext;
import org.jetbrains.annotations.Nullable;

/**
 * Execution service wrapper which authorizes execution of {@code DML}, {@code QUERY}, {@code EXPLAIN} and {@code KILL} queries and pass
 * the security context from the query context to the {@code DDL} and {@code SHOW} query type handlers.
 */
public class SecuredExecutionService implements ExecutionService {
    private final ExecutionService executionService;
    private final CatalogService catalogService;

    private final Authorizer authorizer;

    private final Function<String, CompletableFuture<@Nullable String>> queryOwner;

    /**
     * Constructor.
     *
     * @param executionService Execution service.
     * @param authorizer Authorizer.
     * @param queryOwner Returns the name of the user who started the query with the given ID, or {@code null} if it is not found.
     */
    public SecuredExecutionService(
            ExecutionService executionService,
            CatalogService catalogService,
            Authorizer authorizer,
            Function<String, CompletableFuture<@Nullable String>> queryOwner
    ) {
        this.executionService = executionService;
        this.catalogService = catalogService;
        this.authorizer = authorizer;
        this.queryOwner = queryOwner;
    }

    @Override
    public CompletableFuture<AsyncDataCursor<InternalSqlRow>> executePlan(QueryPlan plan, SqlOperationContext ctx) {
        return getWith(ctx.securityContext(), () -> doExecutePlan(plan, ctx));
    }

    @Override
    public CompletableFuture<List<AsyncDataCursor<InternalSqlRow>>> executeDdlBatch(
            List<DdlPlan> batch, SecurityContext securityContext, Consumer<HybridTimestamp> activationTimeListener) {
        return getWith(securityContext, () -> executionService.executeDdlBatch(batch, securityContext, activationTimeListener));
    }

    private CompletableFuture<AsyncDataCursor<InternalSqlRow>> doExecutePlan(QueryPlan plan, SqlOperationContext ctx) {
        SqlQueryType queryType = plan.type();
        assert queryType != null : "Root plan can not be a fragment";

        return switch (queryType) {
            case DML, QUERY, COPY, EXPLAIN -> {
                Set<Privilege> privileges = getPrivileges(plan);
                yield authorizer.authorizeThenCompose(privileges, () -> executionService.executePlan(plan, ctx));
            }
            case DDL, DCL, SHOW -> executionService.executePlan(plan, ctx);
            case KILL -> doExecuteKillPlan((KillPlan) plan, ctx);
            // The job is submitted through the secured compute facade, which authorizes the caller itself.
            case EXECUTE -> executionService.executePlan(plan, ctx);
            case REFRESH_STATISTICS -> doExecuteRefreshStatisticsPlan((RefreshStatisticsPlan) plan, ctx);
            default -> throw new AssertionError("Unexpected query type: " + queryType);
        };
    }

    private CompletableFuture<AsyncDataCursor<InternalSqlRow>> doExecuteKillPlan(KillPlan plan, SqlOperationContext ctx) {
        CancellableOperationType operationType = plan.command().type();

        return switch (operationType) {
            case QUERY -> queryOwner.apply(plan.command().operationId()).thenCompose(owner -> authorizer.authorizeThenCompose(
                    ctx.securityContext(),
                    killQueryPrivilege(owner),
                    () -> getWith(ctx.securityContext(), () -> executionService.executePlan(plan, ctx))
            ));
            case TRANSACTION -> authorizer.authorizeThenCompose(
                    ctx.securityContext(),
                    Privilege.fromAction(Action.KILL_TRANSACTION),
                    () -> executionService.executePlan(plan, ctx)
            );
            // IgniteComputeImpl.cancelAsync authorizes KILL_JOB against the job owner, so a user may kill their own jobs.
            case COMPUTE -> executionService.executePlan(plan, ctx);
        };
    }

    /**
     * As with {@code KILL_JOB}, the privilege is scoped to the query owner, so users may kill their own queries. An unknown owner needs the
     * cluster-wide privilege: the lookup and the cancellation reach the nodes separately, so the cancellation may find a query the
     * lookup missed.
     */
    private static Privilege killQueryPrivilege(@Nullable String owner) {
        return owner == null
                ? Privilege.fromAction(Action.KILL_QUERY)
                : Privilege.builder().action(Action.KILL_QUERY).selector(Selector.user(owner)).build();
    }

    @Override
    public void start() {
    }

    @Override
    public void stop() throws Exception {
    }

    private CompletableFuture<AsyncDataCursor<InternalSqlRow>> doExecuteRefreshStatisticsPlan(
            RefreshStatisticsPlan plan,
            SqlOperationContext ctx
    ) {
        // TODO: https://ggsystems.atlassian.net/browse/GG-51681
        return authorizer.authorizeThenCompose(
                getPrivileges(plan, catalogService.latestCatalog()),
                () -> executionService.executePlan(plan, ctx)
        );
    }
}
