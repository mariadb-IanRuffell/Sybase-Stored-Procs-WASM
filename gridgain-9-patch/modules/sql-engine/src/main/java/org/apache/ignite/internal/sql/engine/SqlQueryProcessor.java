/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.sql.engine;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static org.apache.ignite.internal.lang.SqlExceptionMapperUtil.mapToPublicSqlException;
import static org.apache.ignite.internal.sql.engine.exec.fsm.ValidationHelper.validateDynamicParameters;
import static org.apache.ignite.internal.sql.engine.exec.fsm.ValidationHelper.validateParsedStatement;
import static org.apache.ignite.internal.sql.engine.statistic.SqlStatisticManagerImpl.DEFAULT_SWEEP_INTERVAL_SECONDS;
import static org.apache.ignite.internal.util.CompletableFutures.nullCompletedFuture;
import static org.apache.ignite.internal.util.IgniteUtils.closeAll;
import static org.apache.ignite.lang.ErrorGroups.Common.NODE_STOPPING_ERR;
import static org.apache.ignite.lang.ErrorGroups.Sql.EXECUTION_CANCELLED_ERR;
import static org.gridgain.internal.security.context.GridGainSecurity.systemContext;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.apache.ignite.internal.catalog.CatalogManager;
import org.apache.ignite.internal.cluster.management.topology.api.LogicalTopologyService;
import org.apache.ignite.internal.eventlog.api.EventLog;
import org.apache.ignite.internal.failure.FailureManager;
import org.apache.ignite.internal.hlc.ClockService;
import org.apache.ignite.internal.hlc.HybridTimestamp;
import org.apache.ignite.internal.hlc.HybridTimestampTracker;
import org.apache.ignite.internal.lang.IgniteInternalException;
import org.apache.ignite.internal.lang.IgniteStringBuilder;
import org.apache.ignite.internal.lang.NodeStoppingException;
import org.apache.ignite.internal.logger.IgniteLogger;
import org.apache.ignite.internal.logger.Loggers;
import org.apache.ignite.internal.manager.ComponentContext;
import org.apache.ignite.internal.metrics.MetricManager;
import org.apache.ignite.internal.network.ClusterService;
import org.apache.ignite.internal.network.InternalClusterNode;
import org.apache.ignite.internal.placementdriver.PlacementDriver;
import org.apache.ignite.internal.placementdriver.event.PrimaryReplicaEvent;
import org.apache.ignite.internal.replicator.ReplicaService;
import org.apache.ignite.internal.schema.SchemaManager;
import org.apache.ignite.internal.schema.SchemaSyncService;
import org.apache.ignite.internal.sql.SqlCommon;
import org.apache.ignite.internal.sql.configuration.distributed.CreateTableDefaultsView;
import org.apache.ignite.internal.sql.configuration.distributed.SqlDistributedConfiguration;
import org.apache.ignite.internal.sql.configuration.local.SqlLocalConfiguration;
import org.apache.ignite.internal.sql.engine.api.expressions.ExpressionFactory;
import org.apache.ignite.internal.sql.engine.api.kill.CancellableOperationType;
import org.apache.ignite.internal.sql.engine.api.kill.OperationKillHandler;
import org.apache.ignite.internal.sql.engine.exec.DclCommandHandler;
import org.apache.ignite.internal.sql.engine.exec.ExchangeServiceImpl;
import org.apache.ignite.internal.sql.engine.exec.ExecutableTableRegistryImpl;
import org.apache.ignite.internal.sql.engine.exec.ExecutionDependencyResolverImpl;
import org.apache.ignite.internal.sql.engine.exec.ExecutionServiceImpl;
import org.apache.ignite.internal.sql.engine.exec.LifecycleAware;
import org.apache.ignite.internal.sql.engine.exec.MailboxRegistryImpl;
import org.apache.ignite.internal.sql.engine.exec.QueryTaskExecutor;
import org.apache.ignite.internal.sql.engine.exec.QueryTaskExecutorImpl;
import org.apache.ignite.internal.sql.engine.exec.SecuredExecutionService;
import org.apache.ignite.internal.sql.engine.exec.SqlRowHandler;
import org.apache.ignite.internal.sql.engine.exec.SqlRowHandler.RowWrapper;
import org.apache.ignite.internal.sql.engine.exec.TransactionalOperationTracker;
import org.apache.ignite.internal.sql.engine.exec.ddl.SecuredDdlCommandHandler;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteHandler;
import org.apache.ignite.internal.sql.engine.exec.exp.SqlExpressionFactory;
import org.apache.ignite.internal.sql.engine.exec.exp.func.TableFunctionRegistryImpl;
import org.apache.ignite.internal.sql.engine.exec.fsm.ExecutionPhase;
import org.apache.ignite.internal.sql.engine.exec.fsm.QueryExecutor;
import org.apache.ignite.internal.sql.engine.exec.fsm.QueryIdGenerator;
import org.apache.ignite.internal.sql.engine.exec.fsm.QueryInfo;
import org.apache.ignite.internal.sql.engine.exec.kill.KillCommandHandler;
import org.apache.ignite.internal.sql.engine.exec.mapping.ExecutionDistributionProviderImpl;
import org.apache.ignite.internal.sql.engine.exec.mapping.MappingServiceImpl;
import org.apache.ignite.internal.sql.engine.exec.memory.SqlMemoryManager;
import org.apache.ignite.internal.sql.engine.exec.query.CopyFileAccessConfig;
import org.apache.ignite.internal.sql.engine.exec.query.CopyHandler;
import org.apache.ignite.internal.sql.engine.exec.query.ShowHandler;
import org.apache.ignite.internal.sql.engine.exec.rel.AbstractNode;
import org.apache.ignite.internal.sql.engine.exec.statistics.StatisticsCommandHandler;
import org.apache.ignite.internal.sql.engine.expressions.SqlExpressionFactoryAdapter;
import org.apache.ignite.internal.sql.engine.message.MessageServiceImpl;
import org.apache.ignite.internal.sql.engine.prepare.PrepareService;
import org.apache.ignite.internal.sql.engine.prepare.PrepareServiceImpl;
import org.apache.ignite.internal.sql.engine.prepare.QueryMetadata;
import org.apache.ignite.internal.sql.engine.prepare.QueryPlan;
import org.apache.ignite.internal.sql.engine.prepare.copy.CopySqlToCommandConverter;
import org.apache.ignite.internal.sql.engine.prepare.ddl.ClusterWideNodeFilterValidator;
import org.apache.ignite.internal.sql.engine.prepare.ddl.ClusterWideStorageProfileValidator;
import org.apache.ignite.internal.sql.engine.prepare.ddl.DdlSqlToCommandConverter;
import org.apache.ignite.internal.sql.engine.prepare.pruning.PartitionPrunerImpl;
import org.apache.ignite.internal.sql.engine.prepare.show.QuerySqlToShowCommandConverter;
import org.apache.ignite.internal.sql.engine.schema.PartitionCalculator;
import org.apache.ignite.internal.sql.engine.schema.ResolverPartitionCalculator;
import org.apache.ignite.internal.sql.engine.schema.SqlSchemaManager;
import org.apache.ignite.internal.sql.engine.schema.SqlSchemaManagerImpl;
import org.apache.ignite.internal.sql.engine.sql.ParsedResult;
import org.apache.ignite.internal.sql.engine.sql.ParserServiceImpl;
import org.apache.ignite.internal.sql.engine.statistic.SqlStatisticManager;
import org.apache.ignite.internal.sql.engine.statistic.SqlStatisticManagerImpl;
import org.apache.ignite.internal.sql.engine.statistic.SqlStatisticUpdateManager;
import org.apache.ignite.internal.sql.engine.statistic.StatisticAggregatorImpl;
import org.apache.ignite.internal.sql.engine.statistic.StatisticsSelector;
import org.apache.ignite.internal.sql.engine.tx.QueryTransactionContext;
import org.apache.ignite.internal.sql.engine.tx.QueryTransactionContextImpl;
import org.apache.ignite.internal.sql.engine.util.cache.CacheFactory;
import org.apache.ignite.internal.sql.engine.util.cache.CaffeineCacheFactory;
import org.apache.ignite.internal.sql.metrics.SqlClientMetricSource;
import org.apache.ignite.internal.sql.metrics.SqlQueryMetricSource;
import org.apache.ignite.internal.storage.DataStorageManager;
import org.apache.ignite.internal.systemview.api.SystemView;
import org.apache.ignite.internal.systemview.api.SystemViewManager;
import org.apache.ignite.internal.systemview.api.SystemViewProvider;
import org.apache.ignite.internal.table.TableViewInternal;
import org.apache.ignite.internal.table.distributed.TableManager;
import org.apache.ignite.internal.table.distributed.TableStatsStalenessConfiguration;
import org.apache.ignite.internal.tx.InternalTransaction;
import org.apache.ignite.internal.tx.TxManager;
import org.apache.ignite.internal.tx.impl.TransactionInflights;
import org.apache.ignite.internal.util.ExceptionUtils;
import org.apache.ignite.internal.util.IgniteSpinBusyLock;
import org.apache.ignite.lang.CancellationToken;
import org.apache.ignite.sql.SqlException;
import org.apache.ignite.table.QualifiedName;
import org.gridgain.internal.license.LicenseFeature;
import org.gridgain.internal.license.LicenseFeatureChecker;
import org.gridgain.internal.license.MissingRequiredFeaturesException;
import org.gridgain.internal.rbac.Rbac;
import org.gridgain.internal.security.context.SecurityContext;
import org.gridgain.internal.upgrade.FeatureChecker;
import org.gridgain.internal.upgrade.GridGainFeature;
import org.gridgain.internal.upgrade.RollingUpgradeStatusChecker;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

/**
 * Main implementation of {@link QueryProcessor}.
 */
public class SqlQueryProcessor implements QueryProcessor, SystemViewProvider {
    private static final IgniteLogger LOG = Loggers.forClass(SqlQueryProcessor.class);

    private static final int PARSED_RESULT_CACHE_SIZE = 10_000;

    /** Size of the table access cache. */
    private static final int TABLE_CACHE_SIZE = 1024;

    /** Size of the compiled expressions cache. */
    public static final int COMPILED_EXPRESSIONS_CACHE_SIZE = 1024;

    /** Number of the schemas in cache. */
    private static final int SCHEMA_CACHE_SIZE = 128;

    /** Cache factory. */
    public static final CacheFactory CACHE_FACTORY = CaffeineCacheFactory.INSTANCE;

    private static final long EXECUTION_SERVICE_SHUTDOWN_TIMEOUT = 60_000;

    private final SqlQueriesViewProvider queriesViewProvider = new SqlQueriesViewProvider();

    private final List<LifecycleAware> services = new ArrayList<>();

    private final ClusterService clusterSrvc;

    private final LogicalTopologyService logicalTopologyService;

    private final TableManager tableManager;

    private final SchemaManager schemaManager;

    private final DataStorageManager dataStorageManager;

    /** Busy lock for stop synchronisation. */
    private final IgniteSpinBusyLock busyLock = new IgniteSpinBusyLock();

    private final AtomicBoolean stopGuard = new AtomicBoolean();

    private final ReplicaService replicaService;

    private final SqlSchemaManager sqlSchemaManager;
    private final SqlStatisticUpdateManager sqlStatisticManager;

    private final FailureManager failureManager;

    private final SystemViewManager systemViewManager;

    private final KillCommandHandler killCommandHandler;

    private final Path workDir;

    private volatile QueryExecutor queryExecutor;

    private volatile QueryTaskExecutor taskExecutor;

    private volatile PrepareService prepareSvc;

    private volatile ExecutionServiceImpl<?> executionSvc;

    private volatile @Nullable ExecuteHandler executeHandler;

    /** Clock. */
    private final ClockService clockService;

    private final SchemaSyncService schemaSyncService;

    /** Distributed catalog manager. */
    private final CatalogManager catalogManager;

    /** Metric manager. */
    private final MetricManager metricManager;

    /** Placement driver. */
    private final PlacementDriver placementDriver;

    /** Cluster SQL configuration. */
    private final SqlDistributedConfiguration clusterCfg;

    /** Node SQL configuration. */
    private final SqlLocalConfiguration nodeCfg;

    private final TxManager txManager;

    private final TransactionInflights transactionInflights;

    private final TransactionalOperationTracker txTracker;

    private final ScheduledExecutorService commonScheduler;

    private final EventLog eventLog;

    private final Rbac rbac;

    private final LicenseFeatureChecker licenseFeatureChecker;

    private SqlMemoryManager<RowWrapper> memoryManager;

    private final SqlExpressionFactory expressionFactory;

    private final FeatureChecker featureChecker;

    private final RollingUpgradeStatusChecker rollingUpgradeStatusChecker;

    private final Supplier<CopyFileAccessConfig> copyFileAccessConfigSupplier;

    /** Constructor. */
    public SqlQueryProcessor(
            ClusterService clusterSrvc,
            LogicalTopologyService logicalTopologyService,
            TableManager tableManager,
            SchemaManager schemaManager,
            DataStorageManager dataStorageManager,
            ReplicaService replicaService,
            ClockService clockService,
            SchemaSyncService schemaSyncService,
            CatalogManager catalogManager,
            MetricManager metricManager,
            SystemViewManager systemViewManager,
            FailureManager failureManager,
            PlacementDriver placementDriver,
            SqlDistributedConfiguration clusterCfg,
            SqlLocalConfiguration nodeCfg,
            TransactionInflights transactionInflights,
            TxManager txManager,
            ScheduledExecutorService commonScheduler,
            Executor commonExecutor,
            KillCommandHandler killCommandHandler,
            EventLog eventLog,
            Rbac rbac,
            LicenseFeatureChecker licenseChecker,
            Path workDir,
            FeatureChecker featureChecker,
            RollingUpgradeStatusChecker rollingUpgradeStatusChecker,
            SqlExpressionFactory expressionFactory,
            Supplier<CopyFileAccessConfig> copyFileAccessConfigSupplier
    ) {
        this.clusterSrvc = clusterSrvc;
        this.logicalTopologyService = logicalTopologyService;
        this.tableManager = tableManager;
        this.schemaManager = schemaManager;
        this.dataStorageManager = dataStorageManager;
        this.replicaService = replicaService;
        this.clockService = clockService;
        this.schemaSyncService = schemaSyncService;
        this.catalogManager = catalogManager;
        this.metricManager = metricManager;
        this.systemViewManager = systemViewManager;
        this.failureManager = failureManager;
        this.placementDriver = placementDriver;
        this.clusterCfg = clusterCfg;
        this.nodeCfg = nodeCfg;
        this.transactionInflights = transactionInflights;
        this.txTracker = new InflightTransactionalOperationTracker(transactionInflights, txManager);
        this.txManager = txManager;
        this.commonScheduler = commonScheduler;
        this.killCommandHandler = killCommandHandler;
        this.eventLog = eventLog;
        this.rbac = rbac;
        this.licenseFeatureChecker = licenseChecker;
        this.workDir = workDir;

        StatisticAggregatorImpl statAggregator = new StatisticAggregatorImpl(
                () -> logicalTopologyService.localLogicalTopology().nodes(),
                clusterSrvc.messagingService()
        );

        this.featureChecker = featureChecker;
        this.rollingUpgradeStatusChecker = rollingUpgradeStatusChecker;

        sqlStatisticManager = new SqlStatisticManagerImpl(
                tableManager,
                catalogManager,
                systemViewManager,
                commonScheduler,
                statAggregator,
                clusterCfg.statistics().autoRefresh().staleRowsCheckIntervalSeconds(),
                () -> featureChecker.isSupported(GridGainFeature.SQL_STAT_GATHERING_V2),
                schemaSyncService,
                placementDriver,
                clusterSrvc.topologyService(),
                logicalTopologyService,
                clusterSrvc.messagingService(),
                clockService,
                txManager,
                commonExecutor,
                nodeCfg.statistics().collectionConcurrency().value(),
                DEFAULT_SWEEP_INTERVAL_SECONDS
        );
        sqlSchemaManager = new SqlSchemaManagerImpl(
                catalogManager,
                sqlStatisticManager,
                this::rangePartitionCalculator,
                CACHE_FACTORY,
                SCHEMA_CACHE_SIZE
        );

        this.expressionFactory = expressionFactory;
        this.copyFileAccessConfigSupplier = copyFileAccessConfigSupplier;
    }

    private PartitionCalculator rangePartitionCalculator(int tableId) {
        TableViewInternal table = tableManager.cachedTable(tableId);

        if (table == null) {
            throw new IllegalStateException("Table not found: tableId=" + tableId);
        }

        return new ResolverPartitionCalculator(table.internalTable().partitionResolver(), table.schemaView().lastKnownSchema());
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletableFuture<Void> startAsync(ComponentContext componentContext) {
        InternalClusterNode localNode = clusterSrvc.staticLocalNode();
        String nodeName = localNode.name();

        taskExecutor = registerService(new QueryTaskExecutorImpl(
                nodeName,
                nodeCfg.execution().threadCount().value(),
                failureManager,
                metricManager));
        var mailboxRegistry = registerService(new MailboxRegistryImpl());

        SqlClientMetricSource sqlClientMetricSource = new SqlClientMetricSource(this::openedCursors);
        metricManager.registerSource(sqlClientMetricSource);
        metricManager.enable(sqlClientMetricSource);

        SqlQueryMetricSource sqlQueryMetricSource = new SqlQueryMetricSource();
        metricManager.registerSource(sqlQueryMetricSource);
        metricManager.enable(sqlQueryMetricSource);

        var storageProfileValidator = new ClusterWideStorageProfileValidator(logicalTopologyService);
        var nodeFilterValidator = new ClusterWideNodeFilterValidator(logicalTopologyService);

        Supplier<TableStatsStalenessConfiguration> stalenessProperties = () -> {
            CreateTableDefaultsView tablePropertiesView = clusterCfg.createTable().value();
            return new TableStatsStalenessConfiguration(
                    tablePropertiesView.staleRowsFraction(),
                    tablePropertiesView.minStaleRowsCount()
            );
        };

        var ddlSqlToCommandConverter = new DdlSqlToCommandConverter(
                storageProfileValidator,
                nodeFilterValidator,
                stalenessProperties,
                clockService,
                dataStorageManager,
                licenseFeatureChecker,
                () -> featureChecker.isSupported(GridGainFeature.SQL_TABLE_RENAME)
        );

        QuerySqlToShowCommandConverter showCommandConverter = new QuerySqlToShowCommandConverter();
        CopySqlToCommandConverter copySqlToCommandConverter = new CopySqlToCommandConverter();

        var prepareSvc = registerService(PrepareServiceImpl.create(
                nodeName,
                CACHE_FACTORY,
                showCommandConverter,
                copySqlToCommandConverter,
                metricManager,
                clusterCfg,
                nodeCfg,
                sqlSchemaManager,
                ddlSqlToCommandConverter,
                clockService::currentLong,
                commonScheduler,
                sqlStatisticManager
        ));

        var msgSrvc = registerService(new MessageServiceImpl(
                localNode,
                clusterSrvc.messagingService(),
                taskExecutor,
                busyLock,
                clockService
        ));

        var exchangeService = registerService(new ExchangeServiceImpl(
                mailboxRegistry,
                msgSrvc,
                clockService
        ));

        this.prepareSvc = prepareSvc;

        var ddlCommandHandler = registerService(
                new SecuredDdlCommandHandler(
                        catalogManager,
                        rbac,
                        clockService,
                        licenseFeatureChecker
                )
        );

        var dclCommandHandler = new DclCommandHandler(rbac.userManagement(),
                rbac.roleManagement(),
                rbac.privilegeManagement(),
                rbac.roleAssignmentManagement(),
                licenseFeatureChecker);

        var executableTableRegistry = new ExecutableTableRegistryImpl(
                tableManager, schemaManager, sqlSchemaManager, replicaService, clockService, TABLE_CACHE_SIZE, CACHE_FACTORY
        );

        var tableFunctionRegistry = new TableFunctionRegistryImpl(() -> executeHandler);

        var dependencyResolver = new ExecutionDependencyResolverImpl(
                executableTableRegistry,
                view -> () -> systemViewManager.scanView(view.name())
        );

        var partitionPruner = new PartitionPrunerImpl();

        var mappingService = new MappingServiceImpl(
                nodeName,
                clockService,
                CACHE_FACTORY,
                clusterCfg.planner().estimatedNumberOfQueries().value(),
                partitionPruner,
                new ExecutionDistributionProviderImpl(placementDriver, systemViewManager),
                taskExecutor,
                rollingUpgradeStatusChecker
        );

        logicalTopologyService.addEventListener(mappingService);
        logicalTopologyService.addEventListener(mailboxRegistry);

        placementDriver.listen(PrimaryReplicaEvent.PRIMARY_REPLICA_EXPIRED, mappingService::onPrimaryReplicaExpired);
        // Need to be implemented after https://issues.apache.org/jira/browse/IGNITE-23519 Add an event for lease Assignments
        // placementDriver.listen(PrimaryReplicaEvent.ASSIGNMENTS_CHANGED, mappingService::onPrimaryReplicaAssignment);

        var showHandler = new ShowHandler(rbac);

        CopyHandler copyHandler = registerService(
                new CopyHandler(nodeName, tableManager, licenseFeatureChecker, copyFileAccessConfigSupplier));

        SqlMemoryManager<RowWrapper> sqlMemoryManager = new SqlMemoryManager<>(
                nodeCfg.nodeMemoryQuota(),
                clusterCfg.statementMemoryQuota(),
                metricManager,
                clusterCfg.offloadingEnabled(),
                workDir,
                nodeCfg.offloadingDataDir(),
                nodeCfg.offloadingDataLimit(),
                clusterCfg.memoryQuotaBlockSize()
        );
        this.memoryManager = registerService(sqlMemoryManager);

        executionSvc = registerService(ExecutionServiceImpl.create(
                localNode,
                msgSrvc,
                sqlSchemaManager,
                ddlCommandHandler,
                dclCommandHandler,
                showHandler,
                copyHandler,
                taskExecutor,
                SqlRowHandler.INSTANCE,
                SqlRowHandler.INSTANCE,
                mailboxRegistry,
                exchangeService,
                mappingService,
                executableTableRegistry,
                dependencyResolver,
                tableFunctionRegistry,
                clockService,
                killCommandHandler,
                new StatisticsCommandHandler(sqlStatisticManager),
                expressionFactory,
                EXECUTION_SERVICE_SHUTDOWN_TIMEOUT,
                memoryManager::createFragmentMemoryContextFactory,
                SqlPlanToTxSchemaVersionValidator.create(schemaSyncService, catalogManager),
                () -> clusterCfg.allowFollowerReads().value()
        ));

        ExecuteHandler pendingExecuteHandler = executeHandler;

        if (pendingExecuteHandler != null) {
            executionSvc.setExecuteHandler(pendingExecuteHandler);
        }

        queryExecutor = registerService(new QueryExecutor(
                nodeName,
                CACHE_FACTORY,
                PARSED_RESULT_CACHE_SIZE,
                new ParserServiceImpl(),
                taskExecutor,
                commonScheduler,
                clockService,
                schemaSyncService,
                prepareSvc,
                catalogManager,
                new SecuredExecutionService(executionSvc, catalogManager, rbac.authorizer(), this::queryOwnerAsync),
                txTracker,
                new QueryIdGenerator(nodeName.hashCode()),
                eventLog,
                sqlQueryMetricSource,
                licenseFeatureChecker
        ));

        queriesViewProvider.init(queryExecutor, prepareSvc);

        // Proactively cancel queries whose read-only transaction was finished (e.g. by timeout) while their cursors were still open,
        // so the transaction's scan inflights are released and its low watermark locks stop being held.
        transactionInflights.setReadOnlyTxFinishedWithInflightsHandler(queryExecutor::cancelQueriesByTransaction);

        logicalTopologyService.addEventListener(executionSvc);

        registerService(sqlStatisticManager);

        services.forEach(LifecycleAware::start);

        killCommandHandler.register(new SqlQueryKillHandler());

        return nullCompletedFuture();
    }

    /** {@inheritDoc} */
    @Override
    public synchronized CompletableFuture<Void> stopAsync(ComponentContext componentContext) {
        if (!stopGuard.compareAndSet(false, true)) {
            return nullCompletedFuture();
        }

        busyLock.block();

        metricManager.unregisterSource(SqlClientMetricSource.NAME);

        List<LifecycleAware> services = new ArrayList<>(this.services);

        this.services.clear();

        Collections.reverse(services);

        try {
            closeAll(services.stream().map(s -> s::stop));
        } catch (Exception e) {
            return failedFuture(e);
        } finally {
            // Calling unregisterSource after closeAll ensures that
            // we are collecting metrics for queries interrupted during node termination,
            metricManager.unregisterSource(SqlQueryMetricSource.NAME);
        }

        return nullCompletedFuture();
    }

    /** {@inheritDoc} */
    @Override
    public CompletableFuture<QueryMetadata> prepareSingleAsync(
            SqlProperties properties,
            @Nullable InternalTransaction transaction,
            SecurityContext securityContext,
            String qry,
            Object... params
    ) {

        if (!busyLock.enterBusy()) {
            throw new IgniteInternalException(NODE_STOPPING_ERR, new NodeStoppingException());
        }

        try {
            licenseFeatureChecker.checkFeature(LicenseFeature.SQL);

            return prepareSingleAsync0(properties, transaction, securityContext, qry, params);
        } catch (MissingRequiredFeaturesException e) {
            return failedFuture(e);
        } finally {
            busyLock.leaveBusy();
        }
    }

    /** {@inheritDoc} */
    @Override
    public CompletableFuture<AsyncSqlCursor<InternalSqlRow>> queryAsync(
            SqlProperties properties,
            HybridTimestampTracker observableTimeTracker,
            @Nullable InternalTransaction transaction,
            @Nullable CancellationToken cancellationToken,
            String qry,
            SecurityContext securityContext,
            Object... params
    ) {
        if (!busyLock.enterBusy()) {
            throw new IgniteInternalException(NODE_STOPPING_ERR, new NodeStoppingException());
        }

        try {
            licenseFeatureChecker.checkFeature(LicenseFeature.SQL);

            QueryTransactionContext txContext = new QueryTransactionContextImpl(txManager, observableTimeTracker, transaction,
                    txTracker);

            return queryExecutor.executeQuery(properties, txContext, qry, cancellationToken, securityContext, params);
        } catch (MissingRequiredFeaturesException e) {
            return failedFuture(e);
        } finally {
            busyLock.leaveBusy();
        }
    }

    private <T extends LifecycleAware> T registerService(T service) {
        services.add(service);

        return service;
    }

    private CompletableFuture<QueryMetadata> prepareSingleAsync0(
            SqlProperties properties,
            @Nullable InternalTransaction explicitTransaction,
            SecurityContext securityContext,
            String sql,
            Object... params
    ) {
        String schemaName = properties.defaultSchema();
        long queryTimeout = properties.queryTimeout();

        QueryCancel queryCancel = new QueryCancel();
        if (queryTimeout != 0) {
            queryCancel.setTimeout(commonScheduler, queryTimeout);
        }

        ParsedResult parsedResult = queryExecutor.lookupParsedResultInCache(sql);

        CompletableFuture<ParsedResult> start = parsedResult != null
                ? completedFuture(parsedResult)
                : CompletableFuture.supplyAsync(() -> parseAndCache(sql), taskExecutor);

        return start.thenCompose(result -> {
            validateParsedStatement(properties, result);
            validateDynamicParameters(result.dynamicParamsCount(), params, false);

            HybridTimestamp timestamp = explicitTransaction != null ? explicitTransaction.schemaTimestamp() : clockService.now();

            CompletableFuture<QueryMetadata> f = prepareParsedStatement(schemaName, result, timestamp,
                    queryCancel, params, securityContext)
                    .thenApply(plan -> new QueryMetadata(plan.metadata(), plan.parameterMetadata()));

            try {
                queryCancel.onCancel(timeout -> {
                    String message = timeout ? QueryCancelledException.TIMEOUT_MSG : QueryCancelledException.CANCEL_MSG;

                    f.completeExceptionally(new SqlException(EXECUTION_CANCELLED_ERR, message));
                });
            } catch (QueryCancelledException ignored) {
                // no-op
            }

            return f;
        });
    }

    private CompletableFuture<QueryPlan> prepareParsedStatement(String schemaName,
            ParsedResult parsedResult,
            HybridTimestamp timestamp,
            QueryCancel queryCancel,
            Object[] params,
            SecurityContext securityContext
    ) {

        return waitForMetadata(timestamp)
                .thenCompose(schema -> {
                    SqlOperationContext ctx = SqlOperationContext.builder()
                            .queryId(UUID.randomUUID())
                            // time zone is used in execution phase,
                            // so we may use any time zone for preparation only
                            .timeZoneId(SqlCommon.DEFAULT_TIME_ZONE_ID)
                            .defaultSchemaName(schemaName)
                            .operationTime(timestamp)
                            .cancel(queryCancel)
                            .parameters(params)
                            .securityContext(securityContext)
                            .build();

                    return prepareSvc.prepareAsync(parsedResult, ctx);
                });
    }

    private CompletableFuture<Void> waitForMetadata(HybridTimestamp timestamp) {
        return schemaSyncService.waitForMetadataCompleteness(timestamp);
    }

    @TestOnly
    public MetricManager metricManager() {
        return metricManager;
    }

    @TestOnly
    public SqlStatisticManager sqlStatisticManager() {
        return sqlStatisticManager;
    }

    @TestOnly
    public SqlLocalConfiguration nodeConfig() {
        return nodeCfg;
    }

    @TestOnly
    public SqlDistributedConfiguration clusterConfig() {
        return clusterCfg;
    }

    private ParsedResult parseAndCache(String sql) {
        ParsedResult result = queryExecutor.parse(sql);

        if (result.queryType().supportsParseResultCaching()) {
            queryExecutor.updateParsedResultCache(sql, result);
        }

        return result;
    }

    /** Returns count of opened cursors. */
    public int openedCursors() {
        QueryExecutor executor = queryExecutor;

        if (executor == null) {
            return 0;
        }

        return (int) executor.runningQueries().stream()
                .filter(info -> info.phase() == ExecutionPhase.EXECUTING && !info.script())
                .count();
    }

    /** Returns the list of running queries. */
    @TestOnly
    public List<QueryInfo> runningQueries() {
        QueryExecutor executor = queryExecutor;

        if (executor == null) {
            return List.of();
        }

        return executor.runningQueries();
    }

    /** Registers the handler that runs the compute jobs of {@code EXECUTE} statements. */
    public void setExecuteHandler(ExecuteHandler executeHandler) {
        this.executeHandler = executeHandler;

        // The execution service is created on start; the handler is passed on then if it is registered earlier.
        ExecutionServiceImpl<?> svc = executionSvc;

        if (svc != null) {
            svc.setExecuteHandler(executeHandler);
        }
    }

    /** Returns the fragments of the query with the given id that run on this node. */
    @TestOnly
    public List<AbstractNode<?>> localFragments(UUID queryId) {
        ExecutionServiceImpl<?> svc = executionSvc;

        return svc == null ? List.of() : svc.localFragments(queryId);
    }

    /** Returns {@link SqlMemoryManager}. */
    @TestOnly
    public SqlMemoryManager<?> memoryManager() {
        return memoryManager;
    }

    @Override
    public List<SystemView<?>> systemViews() {
        return queriesViewProvider.getViews();
    }

    @Override
    public CompletableFuture<Void> invalidatePlannerCache(Set<String> tableNames) {
        return prepareSvc.invalidateCache(tableNames);
    }

    @Override
    public CompletableFuture<Void> reloadStatistics(@Nullable QualifiedName table) {
        return sqlStatisticManager.reloadStatistics(table == null ? StatisticsSelector.all() : StatisticsSelector.byTable(table));
    }

    /** Returns an expression factory to create executable expressions. */
    public ExpressionFactory expressionFactory() {
        return new SqlExpressionFactoryAdapter(expressionFactory);
    }

    /** Completes the provided future when the callback is called. */
    public static class PrefetchCallback implements QueryPrefetchCallback {
        private final CompletableFuture<Void> prefetchFuture = new CompletableFuture<>();

        @Override
        public void onPrefetchComplete(@Nullable Throwable ex) {
            if (ex == null) {
                prefetchFuture.complete(null);
            } else {
                prefetchFuture.completeExceptionally(mapToPublicSqlException(ExceptionUtils.unwrapCause(ex)));
            }
        }

        public CompletableFuture<Void> prefetchFuture() {
            return prefetchFuture;
        }
    }

    /**
     * Returns the name of the user who started the query, or {@code null} if it is not found. A query is registered only on the node that
     * started it, so a query this node does not run is looked up in the cluster-wide {@code SQL_QUERIES} view.
     */
    private CompletableFuture<@Nullable String> queryOwnerAsync(String operationId) {
        UUID queryId;

        try {
            queryId = UUID.fromString(operationId);
        } catch (IllegalArgumentException e) {
            return nullCompletedFuture();
        }

        String localOwner = queryExecutor.localQueryOwner(queryId);

        if (localOwner != null) {
            return completedFuture(localOwner);
        }

        SqlProperties properties = new SqlProperties().allowedQueryTypes(EnumSet.of(SqlQueryType.QUERY));

        return queryAsync(
                properties,
                HybridTimestampTracker.emptyTracker(),
                null,
                null,
                "SELECT USERNAME FROM SYSTEM.SQL_QUERIES WHERE QUERY_ID = ?",
                systemContext(),
                queryId.toString()
        ).thenCompose(cursor -> cursor.requestNextAsync(1)
                .whenComplete((batch, err) -> cursor.closeAsync())
                .thenApply(batch -> batch.items().isEmpty() ? null : (String) batch.items().get(0).get(0))
        ).exceptionally(e -> {
            // An unknown owner requires the cluster-wide privilege, so a failed lookup only stops the owner from killing the query.
            LOG.warn("Failed to find the owner of the query to kill [queryId={}].", e, queryId);

            return null;
        });
    }

    private class SqlQueryKillHandler implements OperationKillHandler {
        @Override
        public CompletableFuture<Boolean> cancelAsync(String operationId) {
            Objects.requireNonNull(operationId, "operationId");

            UUID queryId = UUID.fromString(operationId);

            return queryExecutor.cancelQuery(queryId);
        }

        @Override
        public boolean local() {
            return true;
        }

        @Override
        public CancellableOperationType type() {
            return CancellableOperationType.QUERY;
        }
    }

    @TestOnly
    @Override
    public void dumpState(IgniteStringBuilder writer, String indent) {
        queryExecutor.dumpState(writer, indent);
    }
}
