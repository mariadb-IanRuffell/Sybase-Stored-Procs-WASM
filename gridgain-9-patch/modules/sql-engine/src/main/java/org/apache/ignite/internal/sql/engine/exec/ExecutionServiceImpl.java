/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine.exec;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.apache.ignite.internal.lang.IgniteStringFormatter.format;
import static org.apache.ignite.internal.network.ErrorMessages.toErrorMessage;
import static org.apache.ignite.internal.sql.engine.externalize.RelJsonReader.fromJson;
import static org.apache.ignite.internal.sql.engine.util.TypeUtils.convertStructuredType;
import static org.apache.ignite.internal.util.CollectionUtils.nullOrEmpty;
import static org.apache.ignite.internal.util.CompletableFutures.nullCompletedFuture;
import static org.apache.ignite.internal.util.ExceptionUtils.sneakyThrow;
import static org.apache.ignite.lang.ErrorGroups.Common.INTERNAL_ERR;

import com.github.benmanes.caffeine.cache.Caffeine;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.ignite.internal.catalog.CatalogCommand;
import org.apache.ignite.internal.cluster.management.topology.api.LogicalNode;
import org.apache.ignite.internal.cluster.management.topology.api.LogicalTopologyEventListener;
import org.apache.ignite.internal.cluster.management.topology.api.LogicalTopologySnapshot;
import org.apache.ignite.internal.hlc.ClockService;
import org.apache.ignite.internal.hlc.HybridTimestamp;
import org.apache.ignite.internal.lang.Debuggable;
import org.apache.ignite.internal.lang.IgniteInternalCheckedException;
import org.apache.ignite.internal.lang.IgniteInternalException;
import org.apache.ignite.internal.lang.IgniteStringBuilder;
import org.apache.ignite.internal.logger.IgniteLogger;
import org.apache.ignite.internal.logger.IgniteThrottledLogger;
import org.apache.ignite.internal.logger.Loggers;
import org.apache.ignite.internal.network.InternalClusterNode;
import org.apache.ignite.internal.network.NetworkMessage;
import org.apache.ignite.internal.network.RecipientLeftException;
import org.apache.ignite.internal.network.message.ThrowableValueMessage;
import org.apache.ignite.internal.replicator.ZonePartitionId;
import org.apache.ignite.internal.replicator.message.ReplicaMessagesFactory;
import org.apache.ignite.internal.sql.engine.InternalSqlRow;
import org.apache.ignite.internal.sql.engine.InternalSqlRowImpl;
import org.apache.ignite.internal.sql.engine.InternalSqlRowSingleBoolean;
import org.apache.ignite.internal.sql.engine.InternalSqlRowSingleString;
import org.apache.ignite.internal.sql.engine.QueryCancel;
import org.apache.ignite.internal.sql.engine.QueryCancelledException;
import org.apache.ignite.internal.sql.engine.SchemaAwareConverter;
import org.apache.ignite.internal.sql.engine.SqlOperationContext;
import org.apache.ignite.internal.sql.engine.SqlPlanToTxSchemaVersionValidator;
import org.apache.ignite.internal.sql.engine.SqlQueryProcessor.PrefetchCallback;
import org.apache.ignite.internal.sql.engine.SqlQueryType;
import org.apache.ignite.internal.sql.engine.api.expressions.RowFactoryFactory;
import org.apache.ignite.internal.sql.engine.exec.AsyncDataCursor.CancellationReason;
import org.apache.ignite.internal.sql.engine.exec.ddl.DdlCommandHandler;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteHandler;
import org.apache.ignite.internal.sql.engine.exec.exp.SqlExpressionFactory;
import org.apache.ignite.internal.sql.engine.exec.exp.func.TableFunctionRegistry;
import org.apache.ignite.internal.sql.engine.exec.kill.KillCommand;
import org.apache.ignite.internal.sql.engine.exec.kill.KillCommandHandler;
import org.apache.ignite.internal.sql.engine.exec.mapping.ColocationGroup;
import org.apache.ignite.internal.sql.engine.exec.mapping.FragmentDescription;
import org.apache.ignite.internal.sql.engine.exec.mapping.FragmentPrinter;
import org.apache.ignite.internal.sql.engine.exec.mapping.MappedFragment;
import org.apache.ignite.internal.sql.engine.exec.mapping.MappedFragments;
import org.apache.ignite.internal.sql.engine.exec.mapping.MappingParameters;
import org.apache.ignite.internal.sql.engine.exec.mapping.MappingService;
import org.apache.ignite.internal.sql.engine.exec.mapping.MappingUtils;
import org.apache.ignite.internal.sql.engine.exec.memory.MemoryContext;
import org.apache.ignite.internal.sql.engine.exec.memory.MemoryContextFactory;
import org.apache.ignite.internal.sql.engine.exec.memory.MemoryContextProvider;
import org.apache.ignite.internal.sql.engine.exec.memory.NoOpMemoryContext;
import org.apache.ignite.internal.sql.engine.exec.query.CopyHandler;
import org.apache.ignite.internal.sql.engine.exec.query.ShowHandler;
import org.apache.ignite.internal.sql.engine.exec.rel.AbstractNode;
import org.apache.ignite.internal.sql.engine.exec.rel.AsyncRootNode;
import org.apache.ignite.internal.sql.engine.exec.rel.Outbox;
import org.apache.ignite.internal.sql.engine.exec.statistics.StatisticsCommandHandler;
import org.apache.ignite.internal.sql.engine.message.ColocationGroupMessage;
import org.apache.ignite.internal.sql.engine.message.ErrorMessage;
import org.apache.ignite.internal.sql.engine.message.ExecutionContextAwareMessage;
import org.apache.ignite.internal.sql.engine.message.MessageService;
import org.apache.ignite.internal.sql.engine.message.QueryCloseMessage;
import org.apache.ignite.internal.sql.engine.message.QueryFragmentItem;
import org.apache.ignite.internal.sql.engine.message.QueryFragmentItemResult;
import org.apache.ignite.internal.sql.engine.message.QueryStartRequestV3;
import org.apache.ignite.internal.sql.engine.message.QueryStartResponseV3;
import org.apache.ignite.internal.sql.engine.message.SqlQueryMessageGroup;
import org.apache.ignite.internal.sql.engine.message.SqlQueryMessageUtils;
import org.apache.ignite.internal.sql.engine.message.SqlQueryMessagesFactory;
import org.apache.ignite.internal.sql.engine.message.SqlValueMessageConverter;
import org.apache.ignite.internal.sql.engine.message.TxAttributesMessage;
import org.apache.ignite.internal.sql.engine.message.UnknownNodeException;
import org.apache.ignite.internal.sql.engine.prepare.CopyPlan;
import org.apache.ignite.internal.sql.engine.prepare.DclPlan;
import org.apache.ignite.internal.sql.engine.prepare.DdlPlan;
import org.apache.ignite.internal.sql.engine.prepare.ExecutePlan;
import org.apache.ignite.internal.sql.engine.prepare.ExplainPlan;
import org.apache.ignite.internal.sql.engine.prepare.Fragment;
import org.apache.ignite.internal.sql.engine.prepare.KeyValueModifyPlan;
import org.apache.ignite.internal.sql.engine.prepare.KillPlan;
import org.apache.ignite.internal.sql.engine.prepare.MultiStepPlan;
import org.apache.ignite.internal.sql.engine.prepare.QueryPlan;
import org.apache.ignite.internal.sql.engine.prepare.RefreshStatisticsPlan;
import org.apache.ignite.internal.sql.engine.prepare.ShowPlan;
import org.apache.ignite.internal.sql.engine.prepare.copy.CopyCommand;
import org.apache.ignite.internal.sql.engine.prepare.copy.CopyLocationSelect;
import org.apache.ignite.internal.sql.engine.rel.IgniteKeyValueModify.Operation;
import org.apache.ignite.internal.sql.engine.rel.IgniteRel;
import org.apache.ignite.internal.sql.engine.schema.IgniteTable;
import org.apache.ignite.internal.sql.engine.schema.SqlSchemaManager;
import org.apache.ignite.internal.sql.engine.tx.QueryTransactionContext;
import org.apache.ignite.internal.sql.engine.tx.QueryTransactionWrapper;
import org.apache.ignite.internal.sql.engine.util.Commons;
import org.apache.ignite.internal.sql.engine.util.IteratorToDataCursorAdapter;
import org.apache.ignite.internal.sql.engine.util.SingleRowDataCursor;
import org.apache.ignite.internal.sql.engine.util.TypeUtils;
import org.apache.ignite.internal.tx.InternalTransaction;
import org.apache.ignite.internal.util.AsyncCursor;
import org.apache.ignite.internal.util.CompletableFutures;
import org.apache.ignite.internal.util.ExceptionUtils;
import org.gridgain.internal.security.context.GridGainSecurity;
import org.gridgain.internal.security.context.SecurityContext;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

/**
 * Provide ability to execute SQL query plan and retrieve results of the execution.
 */
public class ExecutionServiceImpl<RowT> implements ExecutionService, LogicalTopologyEventListener, Debuggable {
    private static final int CACHE_SIZE = 1024;
    private static final IgniteLogger LOG = Loggers.forClass(ExecutionServiceImpl.class);
    private static final IgniteThrottledLogger THROTTLED_LOG = Loggers.toThrottledLogger(LOG);
    private static final String LEGACY_MESSAGE_THROTTLING_KEY = "legacyQueryStartMessageReceived";
    private static final SqlQueryMessagesFactory FACTORY = new SqlQueryMessagesFactory();
    private static final ReplicaMessagesFactory REPLICA_MESSAGES_FACTORY = new ReplicaMessagesFactory();
    private static final InternalSqlRow APPLIED_ROW = new InternalSqlRowSingleBoolean(true);
    private static final InternalSqlRow NOT_APPLIED_ROW = new InternalSqlRowSingleBoolean(false);
    private static final FragmentDescription DUMMY_DESCRIPTION = new FragmentDescription(
            0, true, Long2ObjectMaps.emptyMap(), null, null
    );

    private final ConcurrentMap<FragmentCacheKey, ExecutionTreeWithRelType<RowT>> physNodesCache = Caffeine.newBuilder()
            .maximumSize(CACHE_SIZE)
            .<FragmentCacheKey, ExecutionTreeWithRelType<RowT>>build()
            .asMap();

    private final AtomicInteger executionTokenGen = new AtomicInteger();

    private final MessageService messageService;

    private final InternalClusterNode localNode;

    private final SqlSchemaManager sqlSchemaManager;

    private final QueryTaskExecutor taskExecutor;

    private final MappingService mappingService;

    private final RowHandler<RowT> handler;
    private final RowFactoryFactory<RowT> rowFactoryFactory;

    private final DdlCommandHandler ddlCmdHnd;

    private final DclCommandHandler dclCommandHandler;

    private final ShowHandler showHandler;

    private final CopyHandler copyHandler;

    private final StatisticsCommandHandler statisticsHandler;

    private final ExecutionDependencyResolver dependencyResolver;

    private final ExecutableTableRegistry tableRegistry;

    private final ImplementorFactory<RowT> implementorFactory;

    private final Map<ExecutionId, DistributedQueryManager> queryManagerMap = new ConcurrentHashMap<>();

    private final long shutdownTimeout;

    private final ClockService clockService;

    private final KillCommandHandler killCommandHandler;

    private volatile @Nullable ExecuteHandler executeHandler;

    private final Supplier<MemoryContextFactory<RowT>> memoryContextFactorySupplier;

    private final SqlExpressionFactory sqlExpressionFactory;

    private final SqlPlanToTxSchemaVersionValidator implicitTxPlanValidator;

    private final BooleanSupplier allowFollowerReadsCfg;

    /**
     * Constructor.
     *
     * @param messageService Message service.
     * @param localNode Local node.
     * @param mappingService Nodes mapping calculation service.
     * @param sqlSchemaManager Schema manager.
     * @param ddlCmdHnd Handler of the DDL commands.
     * @param dclCommandHandler Handler of the DCL commands.
     * @param taskExecutor Task executor.
     * @param handler Row handler.
     * @param rowFactoryFactory Factory that produces factories to create row.
     * @param implementorFactory Relational node implementor factory.
     * @param clockService Clock service.
     * @param killCommandHandler Kill command handler.
     * @param statisticsHandler Statistics command handler.
     * @param shutdownTimeout Shutdown timeout.
     * @param implicitTxPlanValidator Validator of the catalog version from the plan relative to the transaction started by the SQL
     *         engine.
     * @param allowFollowerReadsCfg Provider of cluster configuration value that allow reading from non-primary partitions.
     */
    public ExecutionServiceImpl(
            MessageService messageService,
            InternalClusterNode localNode,
            MappingService mappingService,
            SqlSchemaManager sqlSchemaManager,
            DdlCommandHandler ddlCmdHnd,
            DclCommandHandler dclCommandHandler,
            ShowHandler showHandler,
            CopyHandler copyHandler,
            QueryTaskExecutor taskExecutor,
            RowHandler<RowT> handler,
            RowFactoryFactory<RowT> rowFactoryFactory,
            ExecutableTableRegistry tableRegistry,
            ExecutionDependencyResolver dependencyResolver,
            ImplementorFactory<RowT> implementorFactory,
            ClockService clockService,
            KillCommandHandler killCommandHandler,
            StatisticsCommandHandler statisticsHandler,
            SqlExpressionFactory sqlExpressionFactory,
            long shutdownTimeout,
            Supplier<MemoryContextFactory<RowT>> memoryContextFactorySupplier,
            SqlPlanToTxSchemaVersionValidator implicitTxPlanValidator,
            BooleanSupplier allowFollowerReadsCfg
    ) {
        this.localNode = localNode;
        this.handler = handler;
        this.rowFactoryFactory = rowFactoryFactory;
        this.messageService = messageService;
        this.mappingService = mappingService;
        this.sqlSchemaManager = sqlSchemaManager;
        this.taskExecutor = taskExecutor;
        this.ddlCmdHnd = ddlCmdHnd;
        this.dclCommandHandler = dclCommandHandler;
        this.showHandler = showHandler;
        this.copyHandler = copyHandler;
        this.tableRegistry = tableRegistry;
        this.dependencyResolver = dependencyResolver;
        this.implementorFactory = implementorFactory;
        this.clockService = clockService;
        this.killCommandHandler = killCommandHandler;
        this.statisticsHandler = statisticsHandler;
        this.sqlExpressionFactory = sqlExpressionFactory;
        this.shutdownTimeout = shutdownTimeout;
        this.memoryContextFactorySupplier = memoryContextFactorySupplier;
        this.implicitTxPlanValidator = implicitTxPlanValidator;
        this.allowFollowerReadsCfg = allowFollowerReadsCfg;
    }

    /**
     * Creates the execution services.
     *
     * @param <RowT> Type of the sql row.
     * @param localNode Local node.
     * @param msgSrvc Message service.
     * @param sqlSchemaManager Schema manager.
     * @param ddlCommandHandler Handler of the DDL commands.
     * @param dclCommandHandler Handler of the DCL commands.
     * @param taskExecutor Task executor.
     * @param handler Row handler.
     * @param rowFactoryFactory Factory that produces factories to create row.
     * @param mailboxRegistry Mailbox registry.
     * @param exchangeSrvc Exchange service.
     * @param mappingService Nodes mapping calculation service.
     * @param tableRegistry Table registry.
     * @param dependencyResolver Dependency resolver.
     * @param tableFunctionRegistry Table function registry.
     * @param clockService Clock service.
     * @param killCommandHandler Kill command handler.
     * @param statisticsHandler Statistics command handler.
     * @param shutdownTimeout Shutdown timeout.
     * @param memoryContextFactorySupplier Memory context factory supplier.
     * @param implicitTxPlanValidator Validator of the catalog version from the plan relative to the transaction started by the SQL
     *         engine.
     * @param allowFollowerReadsCfg Provider of cluster configuration value that allow reading from non-primary partitions.
     * @return An execution service.
     */
    public static <RowT> ExecutionServiceImpl<RowT> create(
            InternalClusterNode localNode,
            MessageService msgSrvc,
            SqlSchemaManager sqlSchemaManager,
            DdlCommandHandler ddlCommandHandler,
            DclCommandHandler dclCommandHandler,
            ShowHandler showHandler,
            CopyHandler copyHandler,
            QueryTaskExecutor taskExecutor,
            RowHandler<RowT> handler,
            RowFactoryFactory<RowT> rowFactoryFactory,
            MailboxRegistry mailboxRegistry,
            ExchangeService exchangeSrvc,
            MappingService mappingService,
            ExecutableTableRegistry tableRegistry,
            ExecutionDependencyResolver dependencyResolver,
            TableFunctionRegistry tableFunctionRegistry,
            ClockService clockService,
            KillCommandHandler killCommandHandler,
            StatisticsCommandHandler statisticsHandler,
            SqlExpressionFactory sqlExpressionFactory,
            long shutdownTimeout,
            Supplier<MemoryContextFactory<RowT>> memoryContextFactorySupplier,
            SqlPlanToTxSchemaVersionValidator implicitTxPlanValidator,
            BooleanSupplier allowFollowerReadsCfg
    ) {
        return new ExecutionServiceImpl<>(
                msgSrvc,
                localNode,
                mappingService,
                sqlSchemaManager,
                ddlCommandHandler,
                dclCommandHandler,
                showHandler,
                copyHandler,
                taskExecutor,
                handler,
                rowFactoryFactory,
                tableRegistry,
                dependencyResolver,
                (ctx, deps) -> new LogicalRelImplementor<>(
                        ctx,
                        mailboxRegistry,
                        exchangeSrvc,
                        deps,
                        tableFunctionRegistry
                ),
                clockService,
                killCommandHandler,
                statisticsHandler,
                sqlExpressionFactory,
                shutdownTimeout,
                memoryContextFactorySupplier,
                implicitTxPlanValidator,
                allowFollowerReadsCfg
        );
    }

    /** {@inheritDoc} */
    @Override
    public void start() {
        messageService.register((n, m) -> onMessage(n, (QueryStartRequestV3) m), SqlQueryMessageGroup.QUERY_START_REQUEST_V3);
        messageService.register((n, m) -> onMessage(n, (QueryStartResponseV3) m), SqlQueryMessageGroup.QUERY_START_RESPONSE_V3);
        messageService.register((n, m) -> onMessage(n, (QueryCloseMessage) m), SqlQueryMessageGroup.QUERY_CLOSE_MESSAGE);
        messageService.register((n, m) -> onMessage(n, (ErrorMessage) m), SqlQueryMessageGroup.ERROR_MESSAGE);

        // Legacy (only to provide clearer messages about outdated requests protocol)
        this.registerLegacyMessageListener(SqlQueryMessageGroup.LEGACY_QUERY_START_REQUEST);
        this.registerLegacyMessageListener(SqlQueryMessageGroup.LEGACY_QUERY_START_REQUEST_V2);
    }

    private void registerLegacyMessageListener(short msgType) {
        messageService.register((n, m) -> onLegacyMessage(n, msgType, (ExecutionContextAwareMessage) m), msgType);
    }

    @TestOnly
    public DdlCommandHandler ddlCommandHandler() {
        return ddlCmdHnd;
    }

    @TestOnly
    public ShowHandler showHandler() {
        return showHandler;
    }

    @TestOnly
    public CopyHandler copyHandler() {
        return copyHandler;
    }

    private CompletableFuture<AsyncDataCursor<InternalSqlRow>> executeQuery(
            SqlOperationContext operationContext,
            MultiStepPlan plan
    ) {
        boolean readOnly = plan.type().implicitTransactionReadOnlyMode();

        QueryTransactionWrapper txWrapper = getOrStartTransaction(operationContext, readOnly, plan.hasCaches());
        InternalTransaction tx = txWrapper.unwrap();

        CompletableFuture<AsyncDataCursor<InternalSqlRow>> cursorFuture = implicitTxPlanValidator.validate(plan, txWrapper)
                .thenCompose(ignore -> {
                    ExecutionId executionId = nextExecutionId(operationContext.queryId());
                    DistributedQueryManager queryManager =
                            new DistributedQueryManager(executionId, localNode.name(), true, operationContext);

                    DistributedQueryManager old = queryManagerMap.put(executionId, queryManager);

                    assert old == null;

                    PrefetchCallback prefetchCallback = queryManager.prefetchCallback;

                    Predicate<String> nodeExclusionFilter = operationContext.nodeExclusionFilter();

                    CompletableFuture<AsyncCursor<InternalSqlRow>> executed = queryManager.execute(tx, plan, nodeExclusionFilter);

                    CompletableFuture<Void> firstPageReady = prefetchCallback.prefetchFuture();

                    if (plan.type() == SqlQueryType.DML) {
                        // DML is supposed to have a single row response, so if the first page is ready, then all
                        // inputs have been processed, all tables have been updated, and now it should be safe to
                        // commit implicit transaction. The execution must have started on every node as well: losing a
                        // node before that fails the execution even after the data has arrived, and the query is run again.
                        firstPageReady = CompletableFuture.allOf(firstPageReady, executed)
                                .thenCompose(none -> txWrapper.finalise());
                    }

                    CompletableFuture<Void> firstPageReady0 = firstPageReady;

                    return executed
                            .thenApply(dataCursor -> new TxAwareAsyncCursor<>(
                                    txWrapper,
                                    dataCursor,
                                    firstPageReady0,
                                    queryManager::close,
                                    operationContext::notifyError
                            ));
                });

        return cursorFuture.handle((r, t) -> {
            if (t == null) {
                return completedFuture(r);
            }

            if (ExceptionUtils.unwrapCause(t) instanceof SqlPlanOutdatedException) {
                // QueryExecutionProgram replans on this very transaction, so it must stay open.
                return CompletableFuture.<AsyncDataCursor<InternalSqlRow>>failedFuture(t);
            }

            // We were unable to create cursor, hence need to finalise transaction wrapper
            // which was created solely for this operation.
            return txWrapper.finalise(t).handle((none, finalizationErr) -> {
                if (finalizationErr != null) {
                    t.addSuppressed(finalizationErr);
                }

                sneakyThrow(t);

                return (AsyncDataCursor<InternalSqlRow>) null;
            });
        }).thenCompose(Function.identity());
    }

    private static QueryTransactionWrapper getOrStartTransaction(
            SqlOperationContext operationContext,
            boolean readOnly,
            boolean cacheOnly
    ) {
        QueryTransactionContext txContext = operationContext.txContext();

        assert txContext != null;

        // Try to use previously started transaction.
        QueryTransactionWrapper txWrapper = operationContext.retryTx();

        if (txWrapper != null) {
            return txWrapper;
        }

        txWrapper = txContext.getOrStartSqlManaged(readOnly, false, cacheOnly);

        operationContext.notifyTxUsed(txWrapper);

        return txWrapper;
    }

    private static SqlOperationContext createOperationContext(
            UUID queryId,
            ZoneId timeZoneId,
            Object[] params,
            HybridTimestamp operationTime,
            @Nullable Long topologyVersion,
            @Nullable Long blockSize,
            SecurityContext securityContext
    ) {
        return SqlOperationContext.builder()
                .queryId(queryId)
                .parameters(params)
                .timeZoneId(timeZoneId)
                .operationTime(operationTime)
                .topologyVersion(topologyVersion)
                .memoryQuotaBlockSize(blockSize)
                .securityContext(securityContext)
                .build();
    }

    private ExecutionTreeWithRelType<RowT> executionTreeFromJsonString(
            int catalogVersion, String jsonFragment, ExecutionContext<RowT> context
    ) {
        return physNodesCache.computeIfAbsent(
                new FragmentCacheKey(catalogVersion, jsonFragment),
                key -> {
                    SchemaPlus rootSchema = sqlSchemaManager.schemas(catalogVersion).root();
                    IgniteRel root = fromJson(rootSchema, key.fragmentString);
                    ResolvedDependencies resolvedDependencies = dependencyResolver.resolveDependencies(List.of(root), catalogVersion);

                    AbstractNode<RowT> executionRoot = implementorFactory.create(context, resolvedDependencies).go(root);

                    return new ExecutionTreeWithRelType<>(
                            executionRoot,
                            root.getRowType()
                    );
                }
        );
    }

    /** {@inheritDoc} */
    @Override
    @SuppressWarnings("CastConflictsWithInstanceof") // IDEA incorrectly highlights casts in EXPLAIN and DDL branches
    public CompletableFuture<AsyncDataCursor<InternalSqlRow>> executePlan(
            QueryPlan plan, SqlOperationContext operationContext
    ) {
        SqlQueryType queryType = plan.type();

        switch (queryType) {
            case DML:
            case QUERY:
                if (plan instanceof ExecutablePlan) {
                    return completedFuture(executeExecutablePlan(operationContext, (ExecutablePlan) plan));
                }

                assert plan instanceof MultiStepPlan : plan.getClass();

                return executeQuery(operationContext, (MultiStepPlan) plan);
            case EXPLAIN:
                return completedFuture(executeExplain(operationContext, (ExplainPlan) plan));
            case DDL:
                return completedFuture(executeDdl(operationContext, (DdlPlan) plan));
            case DCL:
                return completedFuture(executeDcl((DclPlan) plan));
            case KILL:
                return completedFuture(executeKill((KillPlan) plan));
            case EXECUTE:
                return completedFuture(executeJob((ExecutePlan) plan));
            case REFRESH_STATISTICS:
                return completedFuture(executeRefreshStatistics((RefreshStatisticsPlan) plan));
            case SHOW:
                return completedFuture(executeShow((ShowPlan) plan));
            case COPY:
                return executeCopy(operationContext, (CopyPlan) plan);
            default:
                throw new AssertionError("Unexpected query type: " + plan);
        }
    }

    @Override
    public CompletableFuture<List<AsyncDataCursor<InternalSqlRow>>> executeDdlBatch(
            List<DdlPlan> batch,
            SecurityContext securityContext,
            Consumer<HybridTimestamp> activationTimeListener
    ) {
        List<CatalogCommand> commands = batch.stream()
                .map(DdlPlan::command)
                .collect(Collectors.toList());

        return ddlCmdHnd.handle(commands).thenApply(result -> {
            activationTimeListener.accept(HybridTimestamp.hybridTimestamp(result.getCatalogTime()));

            List<AsyncDataCursor<InternalSqlRow>> cursors = new ArrayList<>(commands.size());
            for (int i = 0; i < commands.size(); i++) {
                InternalSqlRow resultRow = result.isApplied(i) ? APPLIED_ROW : NOT_APPLIED_ROW;

                cursors.add(new SingleRowDataCursor<>(completedFuture(resultRow)));
            }

            return cursors;
        });
    }

    private CompletableFuture<AsyncDataCursor<InternalSqlRow>> executeCopy(SqlOperationContext operationContext, CopyPlan plan) {
        CopyCommand cmd = plan.copyCommand();

        if (cmd.from() instanceof CopyLocationSelect) {
            var location = (CopyLocationSelect) cmd.from();

            return executePlan(location.plan(), operationContext)
                    .thenApply(locationCursor -> {
                        location.cursor(locationCursor);

                        return executeCopyHavingLocationCursorResolved(cmd, operationContext);
                    });
        } else {
            return completedFuture(executeCopyHavingLocationCursorResolved(cmd, operationContext));
        }
    }

    private AsyncDataCursor<InternalSqlRow> executeCopyHavingLocationCursorResolved(CopyCommand cmd, SqlOperationContext opCtx) {
        return copyHandler.handle(cmd, opCtx.securityContext());
    }

    private AsyncDataCursor<InternalSqlRow> executeShow(ShowPlan plan) {
        return new IteratorToDataCursorAdapter<>(showHandler.handle(plan.showCommand()), Runnable::run);
    }

    private AsyncDataCursor<InternalSqlRow> executeExecutablePlan(
            SqlOperationContext operationContext,
            ExecutablePlan plan
    ) {
        ExecutionId executionId = nextExecutionId(operationContext.queryId());
        ExecutionContext<RowT> ectx = new ExecutionContext<>(
                sqlExpressionFactory,
                taskExecutor,
                executionId,
                localNode,
                localNode.name(),
                localNode.id(),
                DUMMY_DESCRIPTION,
                handler,
                rowFactoryFactory,
                Commons.parametersMap(operationContext.parameters()),
                TxAttributes.dummy(),
                operationContext.timeZoneId(),
                // KeyValue plans are not expected to use a memory tracker.
                NoOpMemoryContext.instance(),
                null,
                tableRegistry,
                plan.catalogVersion(),
                -1,
                Clock.systemUTC(),
                // ExecutablePlan use no mapping.
                null,
                operationContext.securityContext()
        );

        QueryTransactionContext txContext = operationContext.txContext();

        assert txContext != null;

        QueryPlan queryPlan = (QueryPlan) plan;

        boolean implicit = !(queryPlan instanceof KeyValueModifyPlan)
                || ((KeyValueModifyPlan) queryPlan).getRel().operation() != Operation.UPDATE;

        boolean readOnly = queryPlan.type().implicitTransactionReadOnlyMode();
        QueryTransactionWrapper txWrapper = txContext.getOrStartSqlManaged(readOnly, implicit, plan.hasCaches());
        operationContext.notifyTxUsed(txWrapper);

        AsyncDataCursor<InternalSqlRow> dataCursor;
        try {
            dataCursor = plan.execute(ectx, txWrapper.unwrap(), tableRegistry);
        } catch (Throwable t) {
            dataCursor = new SingleRowDataCursor<>(CompletableFuture.failedFuture(t));
        }

        CompletableFuture<Void> firstPageReady = dataCursor.onFirstPageReady();

        if (txWrapper.sqlManaged()) {
            firstPageReady = firstPageReady.handle((ignored, err) -> {
                if (err != null) {
                    // Finalise the transaction, but preserve the original error: neither a successful rollback
                    // nor a rollback failure must override the exception that actually failed the execution.
                    return txWrapper.finalise(err).handle((none, finalisationErr) -> {
                        if (finalisationErr != null) {
                            err.addSuppressed(finalisationErr);
                        }

                        sneakyThrow(err);

                        // Never reached.
                        return (Void) null;
                    });
                }

                return txWrapper.finalise();
            }).thenCompose(Function.identity());
        }

        return new TxAwareAsyncCursor<>(
                txWrapper,
                dataCursor,
                firstPageReady,
                dataCursor::cancelAsync,
                operationContext::notifyError
        );
    }

    private AsyncDataCursor<InternalSqlRow> executeDdl(SqlOperationContext operationContext,
            DdlPlan plan
    ) {
        CompletableFuture<InternalSqlRow> ret = ddlCmdHnd.handle(plan.command()).thenApply(result -> {
            QueryTransactionContext txCtx = operationContext.txContext();

            assert txCtx != null;

            txCtx.updateObservableTime(HybridTimestamp.hybridTimestamp(result.getCatalogTime()));

            return result.isApplied(0) ? APPLIED_ROW : NOT_APPLIED_ROW;
        });

        return new SingleRowDataCursor<>(ret);
    }

    private AsyncDataCursor<InternalSqlRow> executeDcl(DclPlan plan) {
        CompletableFuture<InternalSqlRow> ret = dclCommandHandler.handle(plan.command())
                .thenApply(applied -> applied ? APPLIED_ROW : NOT_APPLIED_ROW);

        return new SingleRowDataCursor<>(ret);
    }

    private AsyncDataCursor<InternalSqlRow> executeRefreshStatistics(RefreshStatisticsPlan plan) {
        CompletableFuture<InternalSqlRow> ret = statisticsHandler.handle(plan.command())
                .thenApply(unused -> APPLIED_ROW);

        return new SingleRowDataCursor<>(ret);
    }

    private AsyncDataCursor<InternalSqlRow> executeJob(ExecutePlan plan) {
        ExecuteHandler handler = executeHandler;

        if (handler == null) {
            return new SingleRowDataCursor<>(CompletableFuture.failedFuture(
                    new IgniteInternalException(INTERNAL_ERR, "EXECUTE is not available: no compute handler is registered")));
        }

        CompletableFuture<InternalSqlRow> ret = handler.execute(plan.command())
                .thenApply(result -> (InternalSqlRow) new InternalSqlRowSingleString(result == null ? "" : result));

        return new SingleRowDataCursor<>(ret);
    }

    /** Registers the handler that runs the jobs of {@code EXECUTE} statements. */
    public void setExecuteHandler(ExecuteHandler executeHandler) {
        this.executeHandler = executeHandler;
    }

    private AsyncDataCursor<InternalSqlRow> executeKill(
            KillPlan plan
    ) {
        KillCommand cmd = plan.command();

        CompletableFuture<InternalSqlRow> ret = killCommandHandler.handle(cmd)
                .thenApply(cancelled -> cancelled ? APPLIED_ROW : NOT_APPLIED_ROW)
                .exceptionally(th -> {
                    Throwable e = ExceptionUtils.unwrapCause(th);

                    if (e instanceof IgniteInternalCheckedException) {
                        throw new IgniteInternalException(INTERNAL_ERR, "Failed to execute KILL statement"
                                + " [command=" + cmd + ", err=" + e.getMessage() + ']', e);
                    }

                    throw (e instanceof RuntimeException) ? (RuntimeException) e : new IgniteInternalException(INTERNAL_ERR, e);
                });

        return new SingleRowDataCursor<>(ret);
    }

    private AsyncDataCursor<InternalSqlRow> executeExplain(
            SqlOperationContext operationContext,
            ExplainPlan plan
    ) {
        switch (plan.mode()) {
            case PLAN: {
                String planString = plan.plan().explain();

                InternalSqlRow res = new InternalSqlRowSingleString(planString);

                return new SingleRowDataCursor<>(completedFuture(res));
            }
            case MAPPING:
                CompletableFuture<MappedFragments> mappedFragments;
                if (plan.plan() instanceof MultiStepPlan) {
                    QueryTransactionContext txContext = operationContext.txContext();

                    assert txContext != null;

                    boolean readOnly = plan.type().implicitTransactionReadOnlyMode();
                    QueryTransactionWrapper txWrapper = txContext.explicitTx();
                    if (txWrapper != null) {
                        InternalTransaction tx = txWrapper.unwrap();
                        readOnly = tx.isReadOnly();
                    }

                    Predicate<String> nodeExclusionFilter = operationContext.nodeExclusionFilter();
                    boolean mapOnBackups = isMapOnBackupsAllowed(readOnly, operationContext.allowFollowerReads());

                    MappingParameters mappingParameters = MappingParameters.create(
                            operationContext.parameters(), operationContext.timeZoneId(), mapOnBackups, nodeExclusionFilter);

                    mappedFragments = mappingService.map((MultiStepPlan) plan.plan(), mappingParameters);
                } else {
                    MappedFragment singleNodeMapping = MappingUtils.createSingleNodeMapping(localNode.name(), plan.plan().getRel());
                    mappedFragments = completedFuture(new MappedFragments(List.of(singleNodeMapping), 0));
                }

                CompletableFuture<Iterator<InternalSqlRow>> fragments0 =
                        mappedFragments.thenApply(mfs -> FragmentPrinter.fragmentsToString(false, mfs.fragments()))
                                .thenApply(InternalSqlRowSingleString::new)
                                .thenApply(InternalSqlRow.class::cast)
                                .thenApply(List::of)
                                .thenApply(List::iterator);

                return new IteratorToDataCursorAdapter<>(fragments0, Runnable::run);
            default:
                throw new IllegalArgumentException("Unsupported mode: " + plan.mode());
        }
    }

    private void onLegacyMessage(InternalClusterNode node, short msgType, ExecutionContextAwareMessage msg) {
        THROTTLED_LOG.warn(LEGACY_MESSAGE_THROTTLING_KEY,
                "Legacy message of type={} received from node {} [queryId={}]", msgType, node.name(), msg.queryId());

        rejectLegacyStartRequest(node.name(), msg.queryId(), msg.executionToken(), msg.fragmentId());
    }

    /**
     * Replies to a node that tried to start a query fragment using the legacy, no longer supported query start protocol.
     *
     * <p>Such a request can only arrive from a node that has not yet been upgraded during a rolling upgrade. The reply uses the
     * legacy protocol's fragment-acknowledgement message, {@code LegacyQueryStartResponse}, instead of {@link ErrorMessage}, so that the
     * not yet upgraded sender can still understand and process it as a failed fragment start, rather than being left waiting for an
     * acknowledgement that will never come.
     */
    private void rejectLegacyStartRequest(String nodeName, UUID queryId, int executionToken, long fragmentId) {
        IgniteInternalException ex = new IgniteInternalException(INTERNAL_ERR,
                "Legacy query start protocol is no longer supported, the sending node must be upgraded");

        messageService.send(
                nodeName,
                FACTORY.legacyQueryStartResponse()
                        .queryId(queryId)
                        .executionToken(executionToken)
                        .fragmentId(fragmentId)
                        .error(ex)
                        .build()
        );
    }

    private void onMessage(InternalClusterNode node, QueryStartRequestV3 msg) {
        assert node != null && msg != null;

        sqlSchemaManager.schemaReadyFuture(msg.catalogVersion()).whenComplete((mgr, ex) -> {
            if (ex != null) {
                handleBatchError(ex, node.name(), msg);
                return;
            }

            submitFragments(node, msg);
        });
    }

    private void onMessage(InternalClusterNode node, QueryStartResponseV3 msg) {
        assert node != null && msg != null;

        DistributedQueryManager dqm = queryManagerMap.get(new ExecutionId(msg.queryId(), msg.executionToken()));

        if (dqm != null) {
            ThrowableValueMessage commonErrorMessage = msg.errorMessage();

            for (QueryFragmentItemResult result : msg.results()) {
                ThrowableValueMessage errorMessage = result.errorMessage() != null ? result.errorMessage() : commonErrorMessage;

                dqm.acknowledgeFragment(
                        node.name(),
                        result.fragmentId(),
                        toRemoteFragmentException(node.name(), msg.queryId(), result.fragmentId(), errorMessage)
                );
            }
        }
    }

    private void onMessage(InternalClusterNode node, ErrorMessage msg) {
        assert node != null && msg != null;

        DistributedQueryManager dqm = queryManagerMap.get(new ExecutionId(msg.queryId(), msg.executionToken()));

        if (dqm != null) {
            RemoteFragmentExecutionException e =
                    msg.retriable()
                            ?
                            new RetriableRemoteFragmentExecutionException(
                                    node.name(),
                                    msg.queryId(),
                                    msg.fragmentId(),
                                    msg.traceId(),
                                    msg.code(),
                                    msg.message()
                            ) :
                            new RemoteFragmentExecutionException(
                                    node.name(),
                                    msg.queryId(),
                                    msg.fragmentId(),
                                    msg.traceId(),
                                    msg.code(),
                                    msg.message()
                            );
            if (LOG.isDebugEnabled()) {
                LOG.debug("Query remote fragment execution failed [nodeName={}, queryId={}, fragmentId={}, originalMessage={}]",
                        node.name(), e.queryId(), e.fragmentId(), e.getMessage());
            }

            dqm.onError(e);
        }
    }

    private void onMessage(InternalClusterNode node, QueryCloseMessage msg) {
        assert node != null && msg != null;

        DistributedQueryManager dqm = queryManagerMap.get(new ExecutionId(msg.queryId(), msg.executionToken()));

        if (dqm != null) {
            dqm.close(CancellationReason.CANCEL);
        }
    }

    /** {@inheritDoc} */
    @Override
    public void stop() throws Exception {
        CompletableFuture<Void> f = CompletableFuture.allOf(queryManagerMap.values().stream()
                .filter(mgr -> mgr.rootFragmentId != null)
                .map(mgr -> mgr.close(CancellationReason.CANCEL))
                .toArray(CompletableFuture[]::new)
        );

        try {
            // If the service was unable to stop within the provided timeout, debugging information will be printed to the log.
            f.get(shutdownTimeout, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            String message = format("SQL execution service could not be stopped within the specified timeout ({} ms).", shutdownTimeout);

            LOG.warn(message + dumpDebugInfo() + dumpThreads());
        } catch (CancellationException e) {
            LOG.warn("The stop future was cancelled, going to proceed the stop procedure", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            String message = format("The stop future was interrupted, going to proceed the stop procedure. Exception: {}", e);
            LOG.warn(message + dumpDebugInfo() + dumpThreads());
        }
    }

    /** {@inheritDoc} */
    @Override
    public void onNodeLeft(LogicalNode leftNode, LogicalTopologySnapshot newTopology) {
        queryManagerMap.values().forEach(qm -> qm.onNodeLeft(leftNode.name(), newTopology.version()));
    }

    /** Returns local fragments for the query with given id. */
    @TestOnly
    public List<AbstractNode<?>> localFragments(UUID queryId) {
        return queryManagerMap.entrySet().stream()
                .filter(e -> e.getKey().queryId().equals(queryId))
                .flatMap(e -> e.getValue().localFragments().stream())
                .collect(Collectors.toList());
    }

    private static @Nullable RemoteFragmentExecutionException toRemoteFragmentException(
            String nodeName,
            UUID queryId,
            long fragmentId,
            @Nullable ThrowableValueMessage error
    ) {
        if (error == null) {
            return null;
        }

        UUID traceId = error.traceId();
        int code = error.code();
        String message = error.message();

        return error.retriable()
                ? new RetriableRemoteFragmentExecutionException(nodeName, queryId, fragmentId, traceId, code, message)
                : new RemoteFragmentExecutionException(nodeName, queryId, fragmentId, traceId, code, message);
    }

    private void submitFragments(InternalClusterNode initiatorNode, QueryStartRequestV3 msg) {
        DistributedQueryManager queryManager = getOrCreateQueryManager(initiatorNode.name(), msg);

        queryManager.submitFragments(initiatorNode, msg);
    }

    private void handleBatchError(Throwable ex, String nodeName, QueryStartRequestV3 msg) {
        DistributedQueryManager queryManager = getOrCreateQueryManager(nodeName, msg);

        queryManager.handleError(ex, nodeName, msg);
    }

    private DistributedQueryManager getOrCreateQueryManager(String coordinatorNodeName, QueryStartRequestV3 msg) {
        return queryManagerMap.computeIfAbsent(new ExecutionId(msg.queryId(), msg.executionToken()), key -> {
            Object[] parameters = Arrays.stream(msg.parameters())
                    .map(SqlValueMessageConverter::unwrapParameterValue)
                    .toArray();

            SqlOperationContext operationContext = createOperationContext(
                    key.queryId(),
                    ZoneId.of(msg.timeZoneId()),
                    parameters,
                    msg.operationTime(),
                    msg.topologyVersion(),
                    msg.memoryQuotaBlockSize(),
                    extractSecurityContext(msg)
            );

            return new DistributedQueryManager(key, coordinatorNodeName, operationContext);
        });
    }

    private boolean isMapOnBackupsAllowed(boolean isReadOnly, @Nullable Boolean allowFollowerReadsForStatement) {
        if (!isReadOnly) {
            return false;
        }

        if (allowFollowerReadsForStatement != null) {
            return allowFollowerReadsForStatement;
        }

        return allowFollowerReadsCfg.getAsBoolean();
    }

    private static SecurityContext extractSecurityContext(QueryStartRequestV3 msg) {
        String username = msg.username();
        Set<String> roles = msg.roles();

        if (username != null) {
            // It seems safer to create a user context without roles than use system context.
            return GridGainSecurity.context(username, roles != null ? roles : Set.of());
        }

        return GridGainSecurity.systemContext();
    }

    /**
     * Collects debug information about current state of execution.
     *
     * <p>This information has the following format:
     *
     * <pre>
     * Debug info for query: [uuid] (canceled=[true/false], stopped=[true/false])
     *   Coordinator node: [nodeName] [(current node)]
     *   Root node state: [opened/closed/absent/exception]
     *
     *   Fragments awaiting init completion:
     *     id=[id], node=[nodeName]"
     *     ...
     *
     *   Local fragments:
     *     id=[id], state=[opened/closed], canceled=[true/false], class=[SimpleClassName]  [(root)]
     *     ...
     *
     * ...
     * </pre>
     *
     * @return String containing debugging information.
     */
    @TestOnly
    public String dumpDebugInfo() {
        IgniteStringBuilder writer = new IgniteStringBuilder();

        dumpState(writer, "");

        return writer.length() > 0 ? writer.toString() : " No debug information available.";
    }

    @Override
    @TestOnly
    public void dumpState(IgniteStringBuilder writer, String indent) {
        String indent0 = Debuggable.childIndentation(indent);

        for (Map.Entry<ExecutionId, DistributedQueryManager> entry : queryManagerMap.entrySet()) {
            ExecutionId executionId = entry.getKey();
            DistributedQueryManager mgr = entry.getValue();

            writer.app(indent)
                    .app("Debug info for query: ").app(executionId)
                    .app(" (canceled=").app(mgr.cancelled.get()).app(", stopped=").app(mgr.cancelFut.isDone()).app(")")
                    .nl();

            writer.app(indent0)
                    .app("Coordinator node: ").app(mgr.coordinatorNodeName)
                    .app(mgr.coordinator ? " (current node)" : "")
                    .nl();

            CompletableFuture<AsyncRootNode<RowT, InternalSqlRow>> rootNodeFut = mgr.root;
            if (rootNodeFut != null) {
                writer.app(indent0).app("Root node state: ");
                try {
                    AsyncRootNode<RowT, InternalSqlRow> rootNode = rootNodeFut.getNow(null);

                    //noinspection NestedConditionalExpression
                    String state = rootNode == null ? "absent" : rootNode.isClosed() ? "closed" : "opened";

                    writer.app(state);
                } catch (CompletionException ex) {
                    writer.app("completed exceptionally ").app('(').app(ExceptionUtils.unwrapCause(ex)).app(')');
                } catch (CancellationException ex) {
                    writer.app("canceled");
                }
                writer.nl();
            }

            writer.nl();

            List<RemoteFragmentKey> initFragments = mgr.remoteFragmentInitCompletion.entrySet().stream()
                    .filter(entry0 -> !entry0.getValue().isDone())
                    .map(Entry::getKey)
                    .sorted(Comparator.comparingLong(RemoteFragmentKey::fragmentId))
                    .collect(Collectors.toList());

            if (!initFragments.isEmpty()) {
                writer.app(indent0).app("Fragments awaiting init completion:").nl();

                String fragmentIndent = Debuggable.childIndentation(indent0);
                for (RemoteFragmentKey fragmentKey : initFragments) {
                    writer.app(fragmentIndent).app("id=").app(fragmentKey.fragmentId()).app(", node=").app(fragmentKey.nodeName());
                    writer.nl();
                }

                writer.nl();
            }

            List<AbstractNode<?>> localFragments = mgr.localFragments().stream()
                    .sorted(Comparator.comparingLong(n -> n.context().fragmentId()))
                    .collect(Collectors.toList());

            if (!localFragments.isEmpty()) {
                writer.app(indent0).app("Local fragments:").nl();

                String fragmentIndent = Debuggable.childIndentation(indent0);
                for (AbstractNode<?> fragment : localFragments) {
                    long fragmentId = fragment.context().fragmentId();

                    writer.app(fragmentIndent).app("id=").app(fragmentId)
                            .app(", state=").app(fragment.isClosed() ? "closed" : "opened")
                            .app(", canceled=").app(fragment.context().isCancelled())
                            .app(", class=").app(fragment.getClass().getSimpleName());

                    Long rootFragmentId = mgr.rootFragmentId;

                    writer.app(rootFragmentId != null && rootFragmentId == fragmentId ? " (root)" : "");
                    writer.nl();
                }

                writer.nl();

                for (AbstractNode<?> fragment : localFragments) {
                    long fragmentId = fragment.context().fragmentId();

                    writer.app(indent0).app("Fragment#").app(fragmentId).app(" tree:").nl();
                    fragment.dumpState(writer, Debuggable.childIndentation(indent0));
                    writer.nl();
                }
            }
        }
    }

    private static String dumpThreads() {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        ThreadInfo[] infos = bean.dumpAllThreads(bean.isObjectMonitorUsageSupported(), bean.isSynchronizerUsageSupported());
        IgniteStringBuilder buf = new IgniteStringBuilder();

        buf.nl().nl().app("Dumping threads:").nl().nl();

        for (ThreadInfo info : infos) {
            if (info != null) {
                buf.app(info.toString()).nl();
            }
        }

        return buf.toString();
    }

    /**
     * A convenient class that manages the initialization and termination of distributed queries.
     */
    private class DistributedQueryManager {
        private final ExecutionId executionId;
        private final boolean coordinator;

        private final String coordinatorNodeName;

        private final SqlOperationContext ctx;

        private final CompletableFuture<Void> cancelFut = new CompletableFuture<>();
        private final PrefetchCallback prefetchCallback = new PrefetchCallback();
        private final AtomicBoolean cancelled = new AtomicBoolean();

        private final Map<RemoteFragmentKey, CompletableFuture<Void>> remoteFragmentInitCompletion = new HashMap<>();

        private final Queue<AbstractNode<RowT>> localFragments = new ConcurrentLinkedQueue<>();

        private final @Nullable CompletableFuture<AsyncRootNode<RowT, InternalSqlRow>> root;

        /** Guards {@link #remoteFragmentInitCompletion} and {@link #leftNodes}. */
        private final Object initMux = new Object();

        /** Topology versions at which nodes left the cluster, so that fragments registered later see it. Guarded by {@link #initMux}. */
        private final Object2LongMap<String> leftNodes = new Object2LongOpenHashMap<>(0);

        /**
         * Completes when the query is cancelled before the cursor is handed out, with {@code true} if the cause is a timeout. Nothing else
         * closes the execution on such a cancellation.
         */
        private final CompletableFuture<Boolean> cancellation = new CompletableFuture<>();

        private volatile Long rootFragmentId = null;

        /** On the initiator this field is assigned when mapping completes. */
        private volatile @Nullable Long topologyVersion;

        private final MemoryContextFactory<RowT> memoryContextFactory;

        private final MemoryContextProvider<RowT> memoryContextProvider;

        private DistributedQueryManager(
                ExecutionId executionId,
                String coordinatorNodeName,
                boolean coordinator,
                SqlOperationContext ctx
        ) {
            this.executionId = executionId;
            this.ctx = ctx;
            this.coordinator = coordinator;
            this.coordinatorNodeName = coordinatorNodeName;
            this.memoryContextFactory = memoryContextFactorySupplier.get();
            this.memoryContextProvider = memoryContextFactory.createMemoryContextProvider(ctx.blockSize());

            if (coordinator) {
                var root = new CompletableFuture<AsyncRootNode<RowT, InternalSqlRow>>();

                root.exceptionally(t -> {
                    this.close(CancellationReason.CANCEL);

                    return null;
                });

                this.root = root;
            } else {
                this.root = null;
            }

            this.topologyVersion = ctx.topologyVersion();
        }

        private DistributedQueryManager(
                ExecutionId executionId,
                String coordinatorNodeName,
                SqlOperationContext ctx
        ) {
            this(executionId, coordinatorNodeName, false, ctx);
        }

        private List<AbstractNode<?>> localFragments() {
            return List.copyOf(localFragments);
        }

        private void acknowledgeFragment(String nodeName, long fragmentId, @Nullable Throwable ex) {
            if (ex != null) {
                Long rootFragmentId0 = rootFragmentId;

                if (rootFragmentId0 != null && fragmentId == rootFragmentId0) {
                    root.completeExceptionally(ex);
                } else {
                    root.thenAccept(root -> {
                        root.onError(ex);

                        close(CancellationReason.CANCEL);
                    });
                }
            }

            remoteFragmentInitCompletion.get(new RemoteFragmentKey(nodeName, fragmentId)).complete(null);
        }

        private void onError(RemoteFragmentExecutionException ex) {
            root.thenAccept(root -> {
                root.onError(ex);

                close(CancellationReason.CANCEL);
            });
        }

        private void onNodeLeft(String nodeName, long topologyVersion) {
            List<CompletableFuture<Void>> initCompletions;

            synchronized (initMux) {
                Long mappingTopologyVersion = this.topologyVersion;
                if (mappingTopologyVersion != null && mappingTopologyVersion > topologyVersion) {
                    return; // Ignore outdated event.
                }

                leftNodes.mergeLong(nodeName, topologyVersion, Math::max);

                initCompletions = remoteFragmentInitCompletion.entrySet().stream()
                        .filter(e -> nodeName.equals(e.getKey().nodeName()))
                        .map(Entry::getValue)
                        .collect(Collectors.toList());
            }

            initCompletions.forEach(f -> f.completeExceptionally(new UnknownNodeException(nodeName)));
        }

        private void executeFragmentLocally(
                ExecutionTreeWithRelType<RowT> executionTreeWithRelType, ExecutionContext<RowT> ectx
        ) {
            AbstractNode<RowT> node = (AbstractNode<RowT>) executionTreeWithRelType.root.copy(ectx);

            localFragments.add(node);

            if (!(node instanceof Outbox)) {
                SchemaAwareConverter<Object, Object> internalTypeConverter = TypeUtils.resultTypeConverter(
                        executionTreeWithRelType.type
                );

                AsyncRootNode<RowT, InternalSqlRow> rootNode = new AsyncRootNode<>(
                        ectx,
                        ectx.rowFactoryFactory().create(convertStructuredType(executionTreeWithRelType.type)),
                        node,
                        inRow -> new InternalSqlRowImpl<>(inRow, ectx.rowAccessor(), internalTypeConverter)
                );
                node.onRegister(rootNode);

                rootNode.startPrefetch()
                        .whenComplete((res, err) -> prefetchCallback.onPrefetchComplete(err));

                assert root != null;

                root.complete(rootNode);
            }

            if (node instanceof Outbox) {
                ((Outbox<?>) node).prefetch();
            }
        }

        private ExecutionContext<RowT> createContext(
                InternalClusterNode initiatorNode,
                FragmentDescription desc,
                TxAttributes txAttributes,
                int catalogVersion,
                @Nullable Long topologyVersion,
                MemoryContextFactory<RowT> memoryContextFactory,
                MemoryContextProvider<RowT> memoryContextProvider
        ) {
            MemoryContext<RowT> memCtx = memoryContextProvider.create();

            return new ExecutionContext<>(
                    sqlExpressionFactory,
                    taskExecutor,
                    executionId,
                    localNode,
                    initiatorNode.name(),
                    initiatorNode.id(),
                    desc,
                    handler,
                    rowFactoryFactory,
                    Commons.parametersMap(ctx.parameters()),
                    txAttributes,
                    ctx.timeZoneId(),
                    memCtx,
                    memoryContextFactory.createRowStorageFactory(memCtx, executionId, desc.fragmentId()),
                    tableRegistry,
                    catalogVersion,
                    -1,
                    Clock.systemUTC(),
                    topologyVersion,
                    ctx.securityContext()
            );
        }

        private void submitFragments(InternalClusterNode initiatorNode, QueryStartRequestV3 msg) {
            TxAttributes txAttributes = SqlQueryMessageUtils.toTxAttributes(msg.txAttributes());
            Long topologyVersion = msg.topologyVersion();
            int catalogVersion = msg.catalogVersion();

            List<CompletableFuture<QueryFragmentItemResult>> results = new ArrayList<>(msg.items().size());

            for (QueryFragmentItem item : msg.items()) {
                CompletableFuture<QueryFragmentItemResult> result = new CompletableFuture<>();
                results.add(result);

                taskExecutor.execute(msg.queryId(), item.fragmentId(), () -> {
                    Throwable error = null;

                    try {
                        ExecutionContext<RowT> context = createContext(
                                initiatorNode,
                                SqlQueryMessageUtils.toFragmentDescription(item),
                                txAttributes,
                                catalogVersion,
                                topologyVersion,
                                memoryContextFactory,
                                memoryContextProvider
                        );

                        ExecutionTreeWithRelType<RowT> executionTreeWithRelType = executionTreeFromJsonString(
                                catalogVersion, item.root(), context
                        );

                        executeFragmentLocally(executionTreeWithRelType, context);

                    } catch (Throwable ex) {
                        LOG.debug("Unable to start query fragment", ex);

                        error = ex;
                    }

                    result.complete(FACTORY.queryFragmentItemResult()
                            .fragmentId(item.fragmentId())
                            .errorMessage(toErrorMessage(error))
                            .build());
                });
            }

            CompletableFutures.allOf(results).thenRun(() -> {
                List<QueryFragmentItemResult> itemResults = new ArrayList<>(results.size());

                for (CompletableFuture<QueryFragmentItemResult> result : results) {
                    itemResults.add(result.join());
                }

                sendFragmentsResponse(initiatorNode.name(), itemResults, null);
            });
        }

        private void handleError(Throwable ex, String initiatorNode, QueryStartRequestV3 msg) {
            LOG.debug("Unable to start query fragment batch", ex);

            List<QueryFragmentItemResult> results = new ArrayList<>(msg.items().size());

            for (QueryFragmentItem item : msg.items()) {
                results.add(FACTORY.queryFragmentItemResult()
                        .fragmentId(item.fragmentId())
                        .build());
            }

            sendFragmentsResponse(initiatorNode, results, toErrorMessage(ex));
        }

        private void sendFragmentsResponse(
                String initiatorNode,
                List<QueryFragmentItemResult> results,
                @Nullable ThrowableValueMessage errorMessage
        ) {
            // TODO: https://ggsystems.atlassian.net/browse/GG-52425

            try {
                messageService.send(
                        initiatorNode,
                        FACTORY.queryStartResponseV3()
                                .queryId(executionId.queryId())
                                .executionToken(executionId.executionToken())
                                .errorMessage(errorMessage)
                                .results(results)
                                .build()
                );
            } catch (Exception e) {
                LOG.info("Unable to send error message", e);

                try {
                    messageService.send(
                            initiatorNode,
                            FACTORY.queryCloseMessage()
                                    .queryId(executionId.queryId())
                                    .executionToken(executionId.executionToken())
                                    .build()
                    );
                } finally {
                    close(CancellationReason.CANCEL);
                }
            }
        }

        private CompletableFuture<AsyncCursor<InternalSqlRow>> execute(
                InternalTransaction tx,
                MultiStepPlan multiStepPlan,
                @Nullable Predicate<String> nodeExclusionFilter
        ) {
            assert root != null;

            boolean mapOnBackups = isMapOnBackupsAllowed(tx.isReadOnly(), ctx.allowFollowerReads());
            MappingParameters mappingParameters = MappingParameters.create(
                    ctx.parameters(), ctx.timeZoneId(), mapOnBackups, nodeExclusionFilter);

            QueryCancel startCancel = new QueryCancel();

            return mappingService.map(multiStepPlan, mappingParameters)
                    .thenComposeAsync(mappedFragments -> {
                        QueryCancel queryCancel = ctx.cancel();

                        // skipping initialization if cancel has already been triggered. The query has a single cancel hook,
                        // which is taken by the cursor, so the start of the fragments watches a cancellation of its own.
                        if (queryCancel != null) {
                            startCancel.onCancel(cancellation::complete);

                            queryCancel.attach(startCancel);
                        }

                        return rootOnceStarted(sendFragments(tx, multiStepPlan, mappedFragments));
                    }, taskExecutor)
                    .thenApply(this::wrapRootNode)
                    .whenComplete((cursor, err) -> {
                        // The query holds every attached cancellation until it ends. Dropping the hook lets this execution
                        // be collected when the query is run again. The cursor handles later cancellations.
                        startCancel.reset();

                        if (err != null) {
                            // A failure before the fragments went out leaves root untouched, so the self-close hung on
                            // it never fires and no cursor is handed out to carry close().
                            close(CancellationReason.CANCEL);
                        }
                    });
        }

        /**
         * Sends the fragments and completes once every one of them has started. Fails at once, sending nothing, if a node of the mapping
         * has already left, and otherwise once a fragment could not be sent or started.
         */
        private CompletableFuture<Void> sendFragments(
                InternalTransaction tx,
                MultiStepPlan multiStepPlan,
                MappedFragments mappedFragmentList
        ) {
            long topologyVersion = mappedFragmentList.topologyVersion();
            this.topologyVersion = topologyVersion;

            List<MappedFragment> mappedFragments = mappedFragmentList.fragments();

            // we rely on the fact that the very first fragment is a root. Otherwise we need to handle
            // the case when a non-root fragment will fail before the root is processed.
            assert !nullOrEmpty(mappedFragments) && mappedFragments.get(0).fragment().rootFragment()
                    : mappedFragments;

            // first let's enlist all tables to the transaction.
            if (!tx.isReadOnly()) {
                for (MappedFragment mappedFragment : mappedFragments) {
                    enlistPartitions(mappedFragment, tx);
                }
            }

            synchronized (initMux) {
                for (MappedFragment mappedFragment : mappedFragments) {
                    for (String nodeName : mappedFragment.nodes()) {
                        if (leftNodes.getOrDefault(nodeName, -1L) >= topologyVersion) {
                            // Nothing has been sent, so the query can be mapped again at once instead of waiting for the other nodes.
                            return CompletableFuture.failedFuture(new UnknownNodeException(nodeName));
                        }
                    }
                }

                // then let's register all remote fragment's initialization futures. This need
                // to handle race when root fragment initialization failed and the query is cancelled
                // while sending is actually still in progress
                for (MappedFragment mappedFragment : mappedFragments) {
                    if (mappedFragment.fragment().rootFragment()) {
                        assert rootFragmentId == null;

                        rootFragmentId = mappedFragment.fragment().fragmentId();
                    }

                    for (String nodeName : mappedFragment.nodes()) {
                        remoteFragmentInitCompletion.put(
                                new RemoteFragmentKey(nodeName, mappedFragment.fragment().fragmentId()),
                                new CompletableFuture<>()
                        );
                    }
                }
            }

            List<CompletableFuture<?>> resultsOfFragmentSending = new ArrayList<>();

            // group fragment payloads by target node - batch per node
            Map<String, List<QueryFragmentItem>> itemsByNode = new LinkedHashMap<>();

            int numberOfFragments = mappedFragments.size();

            for (MappedFragment mappedFragment : mappedFragments) {
                Fragment fragment = mappedFragment.fragment();

                List<ColocationGroupMessage> groupMessages = mappedFragment.groups().stream()
                        .map(group -> SqlQueryMessageUtils.toColocationGroupMessage(FACTORY, group))
                        .collect(Collectors.toList());

                ColocationGroup target = mappedFragment.target();

                QueryFragmentItem item = FACTORY.queryFragmentItem()
                        .fragmentId(fragment.fragmentId())
                        .root(fragment.serialized())
                        .prefetch(!fragment.correlated())
                        .groups(groupMessages)
                        .target(target == null ? null : SqlQueryMessageUtils.toColocationGroupMessage(FACTORY, target))
                        .exchangeSources(SqlQueryMessageUtils.toExchangeSourcesMessages(FACTORY, mappedFragment.sourcesByExchangeId()))
                        .build();

                for (String nodeName : mappedFragment.nodes()) {
                    itemsByNode.computeIfAbsent(nodeName, key -> new ArrayList<>(numberOfFragments)).add(item);
                }
            }

            // now transaction is initialized for sure including assignment
            // of the commit partition (if there is at least one table in the fragments)
            TxAttributes attributes = TxAttributes.fromTx(tx);

            // same for every node in the batch, so compute once rather than per node
            NetworkMessage[] parameters = Arrays.stream(ctx.parameters())
                    .map(SqlValueMessageConverter::toMessage)
                    .toArray(NetworkMessage[]::new);

            TxAttributesMessage txAttributesMessage = SqlQueryMessageUtils.toTxAttributesMessage(
                    REPLICA_MESSAGES_FACTORY, FACTORY, attributes);

            HybridTimestamp timestamp = clockService.now();

            // start remote execution
            for (Entry<String, List<QueryFragmentItem>> entry : itemsByNode.entrySet()) {
                String nodeName = entry.getKey();
                List<QueryFragmentItem> items = entry.getValue();

                CompletableFuture<Void> resultOfSending = sendFragmentsRequest(
                        nodeName, items, parameters, txAttributesMessage, timestamp, multiStepPlan.catalogVersion(), topologyVersion
                );

                resultOfSending.whenComplete((ignored, t) -> {
                    if (t == null) {
                        return;
                    }

                    // if we were unable to send a request, then no need
                    // to wait for the remote node to complete initialization

                    for (QueryFragmentItem item : items) {
                        CompletableFuture<?> completionFuture = remoteFragmentInitCompletion.get(
                                new RemoteFragmentKey(nodeName, item.fragmentId())
                        );

                        if (completionFuture != null) {
                            completionFuture.complete(null);
                        }
                    }
                });

                resultsOfFragmentSending.add(resultOfSending);
            }

            CompletableFuture<Void> sent = CompletableFutures.allOf(resultsOfFragmentSending);
            CompletableFuture<Void> started = CompletableFutures.allOf(remoteFragmentInitCompletion.values());

            return sent
                    .handle((ignored, err) -> Commons.deriveExceptionFromListOfFutures(resultsOfFragmentSending))
                    .thenCompose(sendError -> started.handle((ignored, initError) -> {
                        Throwable error = sendError != null ? sendError : initError;

                        if (error != null) {
                            sneakyThrow(error);
                        }

                        return null;
                    }));
        }

        /**
         * Returns the root once the fragments have started. Fails once the root fails, another fragment cannot start, or the query is
         * cancelled, because then the query is over.
         */
        private CompletableFuture<AsyncCursor<InternalSqlRow>> rootOnceStarted(CompletableFuture<Void> started) {
            assert root != null;

            CompletableFuture<Throwable> startError = started.handle((ignored, err) -> err);

            CompletableFuture<Void> rootFailed = new CompletableFuture<>();

            root.whenComplete((ignored, rootError) -> {
                if (rootError != null) {
                    rootFailed.complete(null);
                }
            });

            // A send keeps retrying until its recipient leaves the topology, so a cancellation does not wait for it.
            return Commons.cast(CompletableFuture.anyOf(startError, rootFailed, cancellation)
                    .thenCompose(ignored -> rootOrFailure(startError.getNow(null))));
        }

        /**
         * Returns the root, or fails if a fragment could not start or the query was cancelled meanwhile. Only a failure of a fragment other
         * than the root waits for the execution to close.
         */
        private CompletableFuture<AsyncRootNode<RowT, InternalSqlRow>> rootOrFailure(@Nullable Throwable startError) {
            assert root != null;

            if (root.isCompletedExceptionally()) {
                // The root fragment failed to start. Its error is more useful than that of a node that left at the same time. As on a
                // cancellation, the other fragments are closed in the background.
                return root;
            }

            Throwable error;

            if (cancellation.isDone()) {
                // Takes precedence over a failed send or a node loss, since a cancelled query must not be run again.
                error = new QueryCancelledException(cancellation.join());
            } else if (startError != null) {
                error = ExceptionUtils.unwrapCause(startError);
            } else {
                return root;
            }

            if (!root.completeExceptionally(error)) {
                root.thenAccept(root -> root.onError(error));

                close(CancellationReason.CANCEL);
            }

            if (error instanceof QueryCancelledException) {
                // Unlike a cancelled cursor, does not wait for the fragments to close, because a node may be slow to acknowledge
                // the start, or never do it. The transaction may thus end first, and then a fragment that starts late fails to write.
                return CompletableFuture.failedFuture(error);
            }

            return cancelFut
                    .thenRun(() -> sneakyThrow(error))
                    .thenCompose(none -> root);
        }

        private CompletableFuture<Void> sendFragmentsRequest(
                String targetNodeName,
                List<QueryFragmentItem> items,
                NetworkMessage[] parameters,
                TxAttributesMessage txAttributesMessage,
                HybridTimestamp timestamp,
                int catalogVersion,
                long topologyVersion
        ) {
            // TODO: https://ggsystems.atlassian.net/browse/GG-52425

            QueryStartRequestV3 request = FACTORY.queryStartRequestV3()
                    .queryId(executionId.queryId())
                    .executionToken(executionId.executionToken())
                    .items(items)
                    .parameters(parameters)
                    .txAttributes(txAttributesMessage)
                    .timestamp(timestamp)
                    .catalogVersion(catalogVersion)
                    .topologyVersion(topologyVersion)
                    .timeZoneId(ctx.timeZoneId().getId())
                    .operationTime(ctx.operationTime())
                    .username(ctx.securityContext().authentication().username())
                    .roles(ctx.securityContext().authentication().roles())
                    .memoryQuotaBlockSize(ctx.blockSize())
                    .build();

            if (LOG.isDebugEnabled()) {
                LOG.debug("Sending query start request batch ["
                                + "targetNode={}, "
                                + "queryId={}, "
                                + "executionToken={}, "
                                + "fragmentIds={}, "
                                + "catalogVersion={}, "
                                + "topologyVersion={}"
                                + "]",
                        targetNodeName,
                        executionId.queryId(),
                        executionId.executionToken(),
                        items.stream().map(QueryFragmentItem::fragmentId).collect(Collectors.toList()),
                        catalogVersion,
                        topologyVersion
                );
            }

            return messageService.send(targetNodeName, request)
                    .exceptionally(ex -> {
                        Throwable cause = ExceptionUtils.unwrapCause(ex);

                        // The recipient left before acknowledging the delivery of the request, so it may have started the fragments
                        // or not. Either way they are gone with it, and the query can be run again without that node.
                        sneakyThrow(cause instanceof RecipientLeftException ? new UnknownNodeException(targetNodeName, cause) : ex);

                        throw new AssertionError("Should not get here");
                    });
        }

        private void enlistPartitions(MappedFragment mappedFragment, InternalTransaction tx) {
            boolean shouldAssignCommitPartition = tx.commitPartition() == null;
            for (Long2ObjectMap.Entry<IgniteTable> entry : mappedFragment.fragment().tables().long2ObjectEntrySet()) {
                long sourceId = entry.getLongKey();
                IgniteTable table = entry.getValue();

                ColocationGroup colocationGroup = mappedFragment.groupsBySourceId().get(sourceId);
                Int2ObjectMap<NodeWithConsistencyToken> assignments = colocationGroup.assignments();

                if (assignments.isEmpty()) {
                    continue;
                }

                int tableId = table.id();
                int zoneId = table.zoneId();

                if (shouldAssignCommitPartition) {
                    tx.assignCommitPartition(new ZonePartitionId(zoneId, assignments.keySet().iterator().nextInt()));
                    shouldAssignCommitPartition = false;
                }

                for (Int2ObjectMap.Entry<NodeWithConsistencyToken> partWithToken : assignments.int2ObjectEntrySet()) {
                    ZonePartitionId partitionId = new ZonePartitionId(zoneId, partWithToken.getIntKey());

                    NodeWithConsistencyToken assignment = partWithToken.getValue();

                    tx.enlist(
                            partitionId,
                            tableId,
                            assignment.name(),
                            assignment.enlistmentConsistencyToken()
                    );
                }
            }
        }

        /** Releases the resources of this execution and deregisters it. Idempotent: later calls return the same future. */
        private CompletableFuture<Void> close(CancellationReason reason) {
            if (!cancelled.compareAndSet(false, true)) {
                return cancelFut;
            }

            CompletableFuture<Void> stage;

            if (coordinator) {
                stage = closeRootNode(reason)
                        .thenCompose(ignored -> awaitFragmentInitialisationAndClose());
            } else {
                stage = closeLocalFragments();
            }

            stage.whenComplete((r, e) -> {
                if (e != null) {
                    Throwable ex = ExceptionUtils.unwrapCause(e);

                    LOG.warn("Fragment closing processed with errors: [queryId={}]", ex, ctx.queryId());
                }

                queryManagerMap.remove(executionId);

                cancelFut.complete(null);
            }).whenComplete((r, t) -> {
                localFragments.forEach(f -> f.context().cancel());

                memoryContextProvider.close();
            });

            return cancelFut;
        }

        private CompletableFuture<Void> closeLocalFragments() {
            List<CompletableFuture<?>> localFragmentCompletions = new ArrayList<>();
            for (AbstractNode<?> node : localFragments) {
                assert !node.context().isCancelled() : "node context is cancelled, but node still processed";

                localFragmentCompletions.add(
                        node.context().submit(() -> {
                            Throwable th = null;
                            try {
                                node.close();
                            } catch (Throwable th0) {
                                th = th0;
                            }

                            try {
                                node.context().cleanUp();
                            } catch (Throwable th0) {
                                if (th == null) {
                                    th = th0;
                                } else {
                                    th.addSuppressed(th0);
                                }
                            }

                            if (th != null) {
                                node.onError(th);
                            }
                        }, node::onError)
                );
            }

            return CompletableFuture.allOf(
                    localFragmentCompletions.toArray(new CompletableFuture[0])
            );
        }

        private CompletableFuture<Void> awaitFragmentInitialisationAndClose() {
            Map<String, List<CompletableFuture<?>>> requestsPerNode = new HashMap<>();

            synchronized (initMux) {
                for (Map.Entry<RemoteFragmentKey, CompletableFuture<Void>> entry : remoteFragmentInitCompletion.entrySet()) {
                    requestsPerNode.computeIfAbsent(entry.getKey().nodeName(), key -> new ArrayList<>()).add(entry.getValue());
                }
            }

            List<CompletableFuture<?>> cancelFuts = new ArrayList<>();
            for (Map.Entry<String, List<CompletableFuture<?>>> entry : requestsPerNode.entrySet()) {
                String nodeId = entry.getKey();

                cancelFuts.add(
                        CompletableFuture.allOf(entry.getValue().toArray(new CompletableFuture[0]))
                                .handle((none2, t) -> {
                                    // Some fragments may be completed exceptionally, and that is fine.
                                    // Here we need to make sure that all query initialisation requests
                                    // have been processed before sending a cancellation request. That's
                                    // why we just ignore any exception.

                                    return null;
                                })
                                .thenCompose(ignored -> {
                                    // for local fragments don't send the message, just close the fragments
                                    if (localNode.name().equals(nodeId)) {
                                        return closeLocalFragments();
                                    }

                                    return messageService.send(
                                            nodeId,
                                            FACTORY.queryCloseMessage()
                                                    .queryId(executionId.queryId())
                                                    .executionToken(executionId.executionToken())
                                                    .build()
                                    ).exceptionally(ignore -> null);
                                })
                );
            }

            return CompletableFuture.allOf(cancelFuts.toArray(new CompletableFuture[0]));
        }

        /**
         * Synchronously closes the tree's execution iterator.
         *
         * @param closeReason Reason to use in {@link QueryCancelledException}.
         * @return Completable future that should run asynchronously.
         */
        private CompletableFuture<Void> closeRootNode(CancellationReason closeReason) {
            assert root != null;

            String message;
            if (closeReason == CancellationReason.TIMEOUT) {
                message = QueryCancelledException.TIMEOUT_MSG;
            } else {
                message = QueryCancelledException.CANCEL_MSG;
            }

            if (!root.isDone()) {
                root.completeExceptionally(new QueryCancelledException(message));
            }

            if (!root.isCompletedExceptionally()) {
                AsyncRootNode<RowT, InternalSqlRow> node = root.getNow(null);

                if (closeReason != CancellationReason.CLOSE) {
                    node.onError(new QueryCancelledException(message));
                }

                return node.closeAsync();
            }

            return nullCompletedFuture();
        }

        private AsyncCursor<InternalSqlRow> wrapRootNode(AsyncCursor<InternalSqlRow> cursor) {
            return new AsyncCursor<>() {
                @Override
                public CompletableFuture<BatchedResult<InternalSqlRow>> requestNextAsync(int rows) {
                    CompletableFuture<BatchedResult<InternalSqlRow>> fut = cursor.requestNextAsync(rows);

                    fut.thenAccept(batch -> {
                        if (!batch.hasMore()) {
                            DistributedQueryManager.this.close(CancellationReason.CLOSE);
                        }
                    });

                    return fut;
                }

                @Override
                public CompletableFuture<Void> closeAsync() {
                    return DistributedQueryManager.this.close(CancellationReason.CLOSE);
                }
            };
        }
    }

    private ExecutionId nextExecutionId(UUID queryId) {
        return new ExecutionId(queryId, executionTokenGen.getAndIncrement());
    }

    /**
     * A factory of the relational node implementors.
     *
     * @param <RowT> A type of the row the execution tree will be working with.
     * @see LogicalRelImplementor
     */
    @FunctionalInterface
    public interface ImplementorFactory<RowT> {
        /** Creates the relational node implementor with the given context. */
        LogicalRelImplementor<RowT> create(ExecutionContext<RowT> ctx, ResolvedDependencies resolvedDependencies);
    }

    private static class FragmentCacheKey {
        private final int catalogVersion;
        private final String fragmentString;

        FragmentCacheKey(int catalogVersion, String fragmentString) {
            this.catalogVersion = catalogVersion;
            this.fragmentString = fragmentString;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }

            if (o == null || getClass() != o.getClass()) {
                return false;
            }

            FragmentCacheKey that = (FragmentCacheKey) o;

            return catalogVersion == that.catalogVersion
                    && fragmentString.equals(that.fragmentString);
        }

        @Override
        public int hashCode() {
            return Objects.hash(catalogVersion, fragmentString);
        }
    }

    static class ExecutionTreeWithRelType<RowT> {
        private final AbstractNode<RowT> root;
        private final RelDataType type;

        ExecutionTreeWithRelType(AbstractNode<RowT> root, RelDataType type) {
            this.root = root;
            this.type = type;
        }
    }
}
