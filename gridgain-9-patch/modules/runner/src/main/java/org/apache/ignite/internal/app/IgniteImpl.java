/*
 *  Copyright (C) GridGain Systems. All Rights Reserved.
 *  _________        _____ __________________        _____
 *  __  ____/___________(_)______  /__  ____/______ ____(_)_______
 *  _  / __  __  ___/__  / _  __  / _  / __  _  __ `/__  / __  __ \
 *  / /_/ /  _  /    _  /  / /_/ /  / /_/ /  / /_/ / _  /  _  / / /
 *  \____/   /_/     /_/   \_,__/   \____/   \__,_/  /_/   /_/ /_/
 */

package org.apache.ignite.internal.app;

import static java.util.concurrent.TimeUnit.MINUTES;
import static org.apache.ignite.internal.configuration.IgnitePaths.cmgPath;
import static org.apache.ignite.internal.configuration.IgnitePaths.metastoragePath;
import static org.apache.ignite.internal.configuration.IgnitePaths.partitionsPath;
import static org.apache.ignite.internal.configuration.IgnitePaths.preDeployedUnitsPath;
import static org.apache.ignite.internal.configuration.IgnitePaths.secondaryStoragePath;
import static org.apache.ignite.internal.configuration.IgnitePaths.vaultPath;
import static org.apache.ignite.internal.distributionzones.rebalance.ZoneRebalanceUtil.zonePartitionStableAssignments;
import static org.apache.ignite.internal.lang.IgniteSystemProperties.GG_LICENSE_OVERRIDE;
import static org.apache.ignite.internal.partition.replicator.network.command.PartitionVersionAwareCommand.INITIAL_PARTITION_VERSION;
import static org.apache.ignite.internal.thread.ThreadOperation.STORAGE_READ;
import static org.apache.ignite.internal.thread.ThreadOperation.STORAGE_WRITE;
import static org.apache.ignite.internal.util.CompletableFutures.copyStateTo;
import static org.apache.ignite.internal.util.CompletableFutures.falseCompletedFuture;
import static org.apache.ignite.internal.util.CompletableFutures.nullCompletedFuture;
import static org.apache.ignite.internal.util.ExceptionUtils.extractCodeFrom;
import static org.apache.ignite.internal.util.ExceptionUtils.unwrapRootCause;
import static org.apache.ignite.lang.ErrorGroups.Common.INTERNAL_ERR;
import static org.gridgain.internal.security.context.GridGainSecurity.embeddedContext;
import static org.gridgain.internal.security.context.GridGainSecurity.systemContext;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigRenderOptions;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.ignite.Ignite;
import org.apache.ignite.IgniteServer;
import org.apache.ignite.cache.manager.IgniteCaches;
import org.apache.ignite.catalog.IgniteCatalog;
import org.apache.ignite.client.handler.ClientHandlerMetricSource;
import org.apache.ignite.client.handler.ClientHandlerModule;
import org.apache.ignite.client.handler.ClusterInfo;
import org.apache.ignite.client.handler.configuration.ClientConnectorConfiguration;
import org.apache.ignite.client.handler.configuration.ClientConnectorExtensionConfiguration;
import org.apache.ignite.compute.IgniteCompute;
import org.apache.ignite.compute.JobDescriptor;
import org.apache.ignite.compute.JobTarget;
import org.apache.ignite.configuration.ConfigurationDynamicDefaultsPatcher;
import org.apache.ignite.configuration.ConfigurationModule;
import org.apache.ignite.configuration.validation.ConfigurationValidationException;
import org.apache.ignite.configuration.validation.ValidationIssue;
import org.apache.ignite.configuration.validation.Validator;
import org.apache.ignite.deployment.DeploymentUnit;
import org.apache.ignite.internal.catalog.CatalogManager;
import org.apache.ignite.internal.catalog.CatalogManagerImpl;
import org.apache.ignite.internal.catalog.DataNodesAwarePartitionCountCalculator;
import org.apache.ignite.internal.catalog.PartitionCountCalculator;
import org.apache.ignite.internal.catalog.PartitionCountCalculatorWrapper;
import org.apache.ignite.internal.catalog.commands.CatalogUtils;
import org.apache.ignite.internal.catalog.compaction.CatalogCompactionRunner;
import org.apache.ignite.internal.catalog.configuration.SchemaSynchronizationConfiguration;
import org.apache.ignite.internal.catalog.configuration.SchemaSynchronizationExtensionConfiguration;
import org.apache.ignite.internal.catalog.sql.IgniteCatalogSqlImpl;
import org.apache.ignite.internal.catalog.storage.UpdateLogImpl;
import org.apache.ignite.internal.cluster.management.ClusterInitializer;
import org.apache.ignite.internal.cluster.management.ClusterManagementGroupManager;
import org.apache.ignite.internal.cluster.management.ClusterState;
import org.apache.ignite.internal.cluster.management.ClusterStopper;
import org.apache.ignite.internal.cluster.management.CmgGroupId;
import org.apache.ignite.internal.cluster.management.InvalidNodeConfigurationException;
import org.apache.ignite.internal.cluster.management.NodeAttributesCollector;
import org.apache.ignite.internal.cluster.management.configuration.NodeAttributesExtensionConfiguration;
import org.apache.ignite.internal.cluster.management.raft.ClusterStateStorage;
import org.apache.ignite.internal.cluster.management.raft.ClusterStateStorageManager;
import org.apache.ignite.internal.cluster.management.raft.PhysicalTopologyAwareRaftGroupServiceFactory;
import org.apache.ignite.internal.cluster.management.raft.RocksDbClusterStateStorage;
import org.apache.ignite.internal.cluster.management.topology.LocalNodeRemovalListener;
import org.apache.ignite.internal.cluster.management.topology.LogicalTopologyImpl;
import org.apache.ignite.internal.cluster.management.topology.LogicalTopologyServiceImpl;
import org.apache.ignite.internal.cluster.management.topology.api.LogicalNode;
import org.apache.ignite.internal.cluster.management.topology.api.LogicalTopologyEventListener;
import org.apache.ignite.internal.cluster.management.topology.api.LogicalTopologyService;
import org.apache.ignite.internal.cluster.management.topology.api.LogicalTopologySnapshot;
import org.apache.ignite.internal.components.LogSyncer;
import org.apache.ignite.internal.components.LongJvmPauseDetector;
import org.apache.ignite.internal.compute.AntiHijackIgniteCompute;
import org.apache.ignite.internal.compute.ComputeComponentImpl;
import org.apache.ignite.internal.compute.IgniteComputeImpl;
import org.apache.ignite.internal.compute.IgniteComputeInternal;
import org.apache.ignite.internal.compute.LicensedIgniteCompute;
import org.apache.ignite.internal.compute.SecuredIgniteCompute;
import org.apache.ignite.internal.compute.configuration.ComputeConfiguration;
import org.apache.ignite.internal.compute.configuration.ComputeExtensionConfiguration;
import org.apache.ignite.internal.compute.executor.ComputeExecutorImpl;
import org.apache.ignite.internal.compute.executor.SecuredIgnite;
import org.apache.ignite.internal.compute.state.InMemoryComputeStateMachine;
import org.apache.ignite.internal.configuration.ComponentWorkingDir;
import org.apache.ignite.internal.configuration.CompoundModule;
import org.apache.ignite.internal.configuration.ConfigurationDynamicDefaultsPatcherImpl;
import org.apache.ignite.internal.configuration.ConfigurationRegistry;
import org.apache.ignite.internal.configuration.ConfigurationTreeGenerator;
import org.apache.ignite.internal.configuration.JdbcPortProviderImpl;
import org.apache.ignite.internal.configuration.RaftGroupOptionsConfigHelper;
import org.apache.ignite.internal.configuration.SuggestionsClusterExtensionConfiguration;
import org.apache.ignite.internal.configuration.SuggestionsConfiguration;
import org.apache.ignite.internal.configuration.SystemDistributedConfiguration;
import org.apache.ignite.internal.configuration.SystemDistributedExtensionConfiguration;
import org.apache.ignite.internal.configuration.SystemLocalConfiguration;
import org.apache.ignite.internal.configuration.SystemLocalExtensionConfiguration;
import org.apache.ignite.internal.configuration.SystemLocalView;
import org.apache.ignite.internal.configuration.ThreadPoolsExtensionConfiguration;
import org.apache.ignite.internal.configuration.hocon.HoconConverter;
import org.apache.ignite.internal.configuration.storage.ConfigurationStorage;
import org.apache.ignite.internal.configuration.storage.DistributedConfigurationStorage;
import org.apache.ignite.internal.configuration.storage.LocalFileConfigurationStorage;
import org.apache.ignite.internal.configuration.tree.ConfigurationSource;
import org.apache.ignite.internal.configuration.validation.ConfigurationValidator;
import org.apache.ignite.internal.configuration.validation.ConfigurationValidatorImpl;
import org.apache.ignite.internal.deployunit.DeploymentManagerImpl;
import org.apache.ignite.internal.deployunit.IgniteDeployment;
import org.apache.ignite.internal.deployunit.configuration.DeploymentExtensionConfiguration;
import org.apache.ignite.internal.deployunit.loader.UnitsClassLoaderFactory;
import org.apache.ignite.internal.deployunit.loader.UnitsContextManager;
import org.apache.ignite.internal.deployunit.metastore.DeploymentUnitStoreImpl;
import org.apache.ignite.internal.disaster.system.AuthorizedSystemDisasterRecoveryManager;
import org.apache.ignite.internal.disaster.system.ClusterIdService;
import org.apache.ignite.internal.disaster.system.MetastorageRepairImpl;
import org.apache.ignite.internal.disaster.system.ServerRestarter;
import org.apache.ignite.internal.disaster.system.SystemDisasterRecoveryManager;
import org.apache.ignite.internal.disaster.system.SystemDisasterRecoveryManagerImpl;
import org.apache.ignite.internal.disaster.system.SystemDisasterRecoveryStorage;
import org.apache.ignite.internal.distributionzones.DistributionZoneManager;
import org.apache.ignite.internal.distributionzones.configuration.DistributionExtensionConfiguration;
import org.apache.ignite.internal.distributionzones.range.RangeBoundariesCache;
import org.apache.ignite.internal.distributionzones.range.ZoneRangeSystemViewProvider;
import org.apache.ignite.internal.distributionzones.rebalance.RebalanceMinimumRequiredTimeProviderImpl;
import org.apache.ignite.internal.eventlog.api.Event;
import org.apache.ignite.internal.eventlog.config.schema.EventLogExtensionConfiguration;
import org.apache.ignite.internal.eventlog.impl.EventLogImpl;
import org.apache.ignite.internal.failure.FailureManager;
import org.apache.ignite.internal.failure.configuration.FailureProcessorConfiguration;
import org.apache.ignite.internal.failure.configuration.FailureProcessorExtensionConfiguration;
import org.apache.ignite.internal.hlc.ClockService;
import org.apache.ignite.internal.hlc.ClockServiceImpl;
import org.apache.ignite.internal.hlc.ClockWaiter;
import org.apache.ignite.internal.hlc.HybridClock;
import org.apache.ignite.internal.hlc.HybridClockImpl;
import org.apache.ignite.internal.hlc.HybridTimestampTracker;
import org.apache.ignite.internal.index.IndexBuildingManager;
import org.apache.ignite.internal.index.IndexManager;
import org.apache.ignite.internal.index.IndexNodeFinishedRwTransactionsChecker;
import org.apache.ignite.internal.lang.IgniteInternalException;
import org.apache.ignite.internal.lang.IgniteStringBuilder;
import org.apache.ignite.internal.lang.IgniteSystemProperties;
import org.apache.ignite.internal.lang.NodeStoppingException;
import org.apache.ignite.internal.logger.IgniteLogger;
import org.apache.ignite.internal.logger.Loggers;
import org.apache.ignite.internal.logstorage.LogStorageCompactionManager;
import org.apache.ignite.internal.logstorage.LogStorageCompactionManagerImpl;
import org.apache.ignite.internal.logstorage.LogStorageSizesImpl;
import org.apache.ignite.internal.lowwatermark.LowWatermarkImpl;
import org.apache.ignite.internal.manager.ComponentContext;
import org.apache.ignite.internal.manager.IgniteComponent;
import org.apache.ignite.internal.metastorage.MetaStorageManager;
import org.apache.ignite.internal.metastorage.cache.IdempotentCacheVacuumizer;
import org.apache.ignite.internal.metastorage.impl.MetaStorageCompactionTrigger;
import org.apache.ignite.internal.metastorage.impl.MetaStorageManagerImpl;
import org.apache.ignite.internal.metastorage.impl.MetaStorageRevisionListenerRegistry;
import org.apache.ignite.internal.metastorage.server.ReadOperationForCompactionTracker;
import org.apache.ignite.internal.metastorage.server.persistence.EncryptedRocksDbKeyValueStorage;
import org.apache.ignite.internal.metastorage.server.raft.MetastorageGroupId;
import org.apache.ignite.internal.metrics.MetricManager;
import org.apache.ignite.internal.metrics.MetricManagerImpl;
import org.apache.ignite.internal.metrics.SecuredMetricManager;
import org.apache.ignite.internal.metrics.configuration.MetricExtensionConfiguration;
import org.apache.ignite.internal.metrics.logstorage.LogStorageMetrics;
import org.apache.ignite.internal.metrics.messaging.MetricMessaging;
import org.apache.ignite.internal.metrics.sources.ClockServiceMetricSource;
import org.apache.ignite.internal.metrics.sources.JvmMetricSource;
import org.apache.ignite.internal.metrics.sources.OsMetricSource;
import org.apache.ignite.internal.network.ChannelType;
import org.apache.ignite.internal.network.ChannelTypeRegistryProvider;
import org.apache.ignite.internal.network.ClusterService;
import org.apache.ignite.internal.network.DefaultMessagingService;
import org.apache.ignite.internal.network.IgniteClusterImpl;
import org.apache.ignite.internal.network.InternalClusterNode;
import org.apache.ignite.internal.network.LogicalTopologyEventsListener;
import org.apache.ignite.internal.network.MessageSerializationRegistryImpl;
import org.apache.ignite.internal.network.MessagingService;
import org.apache.ignite.internal.network.NettyBootstrapFactory;
import org.apache.ignite.internal.network.NettyWorkersRegistrar;
import org.apache.ignite.internal.network.NetworkMessage;
import org.apache.ignite.internal.network.PublicApiThreadingIgniteCluster;
import org.apache.ignite.internal.network.configuration.NetworkConfiguration;
import org.apache.ignite.internal.network.configuration.NetworkExtensionConfiguration;
import org.apache.ignite.internal.network.recovery.InMemoryStaleIds;
import org.apache.ignite.internal.network.scalecube.ScaleCubeClusterService;
import org.apache.ignite.internal.network.serialization.MessageSerializationRegistry;
import org.apache.ignite.internal.network.serialization.SerializationRegistryServiceLoader;
import org.apache.ignite.internal.network.wrapper.JumpToExecutorByConsistentIdAfterSend;
import org.apache.ignite.internal.partition.replicator.PartitionMajorityLossDetectorImpl;
import org.apache.ignite.internal.partition.replicator.PartitionReplicaLifecycleManager;
import org.apache.ignite.internal.partition.replicator.admission.PartitionStorageAdmission;
import org.apache.ignite.internal.partition.replicator.admission.PartitionStorageAdmissionImpl;
import org.apache.ignite.internal.partition.replicator.network.PartitionReplicationMessageGroup;
import org.apache.ignite.internal.partition.replicator.network.PartitionReplicationMessagesFactory;
import org.apache.ignite.internal.partition.replicator.raft.snapshot.outgoing.OutgoingSnapshotsManager;
import org.apache.ignite.internal.partition.replicator.schema.CatalogValidationSchemasSource;
import org.apache.ignite.internal.partition.replicator.split.SplitScanner;
import org.apache.ignite.internal.placementdriver.PlacementDriver;
import org.apache.ignite.internal.placementdriver.PlacementDriverManager;
import org.apache.ignite.internal.raft.Loza;
import org.apache.ignite.internal.raft.Marshaller;
import org.apache.ignite.internal.raft.RaftGroupOptionsConfigurer;
import org.apache.ignite.internal.raft.client.TopologyAwareRaftGroupServiceFactory;
import org.apache.ignite.internal.raft.configuration.LogStorageExtensionConfiguration;
import org.apache.ignite.internal.raft.configuration.RaftConfiguration;
import org.apache.ignite.internal.raft.configuration.RaftExtensionConfiguration;
import org.apache.ignite.internal.raft.server.impl.GroupStoragesContextResolver;
import org.apache.ignite.internal.raft.status.RaftStatusMessaging;
import org.apache.ignite.internal.raft.storage.GroupStoragesDestructionIntents;
import org.apache.ignite.internal.raft.storage.LogStorageManager;
import org.apache.ignite.internal.raft.storage.impl.EncryptedLogStorageManager;
import org.apache.ignite.internal.raft.storage.impl.LogMigrationPermit;
import org.apache.ignite.internal.raft.storage.impl.RocksDbLogStorageOptions;
import org.apache.ignite.internal.raft.storage.impl.VaultGroupStoragesDestructionIntents;
import org.apache.ignite.internal.raft.storage.impl.VolatileLogStorageManagerCreator;
import org.apache.ignite.internal.raft.storage.segstore.DriveSpaceBudget;
import org.apache.ignite.internal.raft.storage.segstore.LogEntryEncryptor;
import org.apache.ignite.internal.raft.storage.segstore.SegmentLogStorageOptions;
import org.apache.ignite.internal.raft.storage.segstore.SegstoreSystemProperties;
import org.apache.ignite.internal.raft.util.LogManagerStripeProvider;
import org.apache.ignite.internal.raft.util.LogManagerStripeProviderImpl;
import org.apache.ignite.internal.raft.util.RaftGroupId;
import org.apache.ignite.internal.raft.util.SharedLogStorageManagerUtils;
import org.apache.ignite.internal.replicator.PartitionGroupId;
import org.apache.ignite.internal.replicator.PartitionOperationInflightLimiter;
import org.apache.ignite.internal.replicator.ReplicaManager;
import org.apache.ignite.internal.replicator.ReplicaRequestExecutorChooser;
import org.apache.ignite.internal.replicator.ReplicaService;
import org.apache.ignite.internal.replicator.configuration.ReplicationConfiguration;
import org.apache.ignite.internal.replicator.configuration.ReplicationExtensionConfiguration;
import org.apache.ignite.internal.rest.RestComponent;
import org.apache.ignite.internal.rest.RestFactory;
import org.apache.ignite.internal.rest.RestManager;
import org.apache.ignite.internal.rest.RestManagerFactory;
import org.apache.ignite.internal.rest.api.recovery.system.RecoveryToken;
import org.apache.ignite.internal.rest.authentication.AuthenticationProviderFactory;
import org.apache.ignite.internal.rest.authentication.RecoveryAuthentication;
import org.apache.ignite.internal.rest.cluster.ClusterManagementRestFactory;
import org.apache.ignite.internal.rest.cluster.ClusterSystemGroupsRestFactory;
import org.apache.ignite.internal.rest.cluster.DataNodesRestFactory;
import org.apache.ignite.internal.rest.compute.ComputeRestFactory;
import org.apache.ignite.internal.rest.configuration.PresentationsFactory;
import org.apache.ignite.internal.rest.configuration.RestConfiguration;
import org.apache.ignite.internal.rest.configuration.RestExtensionConfiguration;
import org.apache.ignite.internal.rest.deployment.CodeDeploymentRestFactory;
import org.apache.ignite.internal.rest.distribution.DistributionRestFactory;
import org.apache.ignite.internal.rest.events.RestEventsFactory;
import org.apache.ignite.internal.rest.metrics.MetricRestFactory;
import org.apache.ignite.internal.rest.node.NodeManagementRestFactory;
import org.apache.ignite.internal.rest.node.NodeSystemGroupsRestFactory;
import org.apache.ignite.internal.rest.recovery.DisasterRecoveryFactory;
import org.apache.ignite.internal.rest.recovery.lowwatermark.LowWatermarkRestFactory;
import org.apache.ignite.internal.rest.recovery.system.SystemDisasterRecoveryFactory;
import org.apache.ignite.internal.rest.sql.SqlQueryRestFactory;
import org.apache.ignite.internal.schema.SchemaManager;
import org.apache.ignite.internal.schema.SchemaSafeTimeTrackerImpl;
import org.apache.ignite.internal.schema.SchemaSyncService;
import org.apache.ignite.internal.schema.configuration.GcConfiguration;
import org.apache.ignite.internal.schema.configuration.GcExtensionConfiguration;
import org.apache.ignite.internal.security.authentication.AuthenticationManagerImpl;
import org.apache.ignite.internal.security.configuration.SecurityConfiguration;
import org.apache.ignite.internal.security.configuration.SecurityExtensionConfiguration;
import org.apache.ignite.internal.sql.TableSqlProcessorImpl;
import org.apache.ignite.internal.sql.api.IgniteSqlImpl;
import org.apache.ignite.internal.sql.api.PublicApiThreadingIgniteSql;
import org.apache.ignite.internal.sql.api.SecuredIgniteSql;
import org.apache.ignite.internal.sql.configuration.distributed.SqlClusterExtensionConfiguration;
import org.apache.ignite.internal.sql.configuration.local.SqlNodeExtensionConfiguration;
import org.apache.ignite.internal.sql.engine.QueryProcessor;
import org.apache.ignite.internal.sql.engine.SqlQueryProcessor;
import org.apache.ignite.internal.sql.engine.api.expressions.ExpressionFactory;
import org.apache.ignite.internal.sql.engine.api.kill.CancellableOperationType;
import org.apache.ignite.internal.sql.engine.api.kill.OperationKillHandler;
import org.apache.ignite.internal.sql.engine.exec.SqlRowHandler;
import org.apache.ignite.internal.sql.engine.exec.execute.ExecuteHandler;
import org.apache.ignite.internal.sql.engine.exec.exp.SqlExpressionFactory;
import org.apache.ignite.internal.sql.engine.exec.exp.SqlExpressionFactoryImpl;
import org.apache.ignite.internal.sql.engine.exec.kill.KillCommandHandler;
import org.apache.ignite.internal.sql.engine.exec.query.CopyFileAccessConfig;
import org.apache.ignite.internal.sql.engine.expressions.SqlExpressionFactoryAdapter;
import org.apache.ignite.internal.storage.DataStorageManager;
import org.apache.ignite.internal.storage.DataStorageModule;
import org.apache.ignite.internal.storage.DataStorageModules;
import org.apache.ignite.internal.storage.SecondaryStorageModule;
import org.apache.ignite.internal.storage.configurations.StorageConfiguration;
import org.apache.ignite.internal.storage.configurations.StorageExtensionConfiguration;
import org.apache.ignite.internal.storage.engine.StorageEngine;
import org.apache.ignite.internal.storage.engine.ThreadAssertingStorageEngine;
import org.apache.ignite.internal.storage.pagememory.PersistentPageMemoryStorageEngine;
import org.apache.ignite.internal.storage.pagememory.VolatilePageMemoryStorageEngine;
import org.apache.ignite.internal.storage.secondary.SecondaryStorageEngine;
import org.apache.ignite.internal.storage.secondary.ThreadAssertingSecondaryStorageEngine;
import org.apache.ignite.internal.system.CpuInformationProvider;
import org.apache.ignite.internal.system.JvmCpuInformationProvider;
import org.apache.ignite.internal.systemview.SystemViewManagerImpl;
import org.apache.ignite.internal.systemview.api.SystemViewManager;
import org.apache.ignite.internal.table.configuration.TableConfiguration;
import org.apache.ignite.internal.table.configuration.TableExtensionConfiguration;
import org.apache.ignite.internal.table.distributed.DefaultMvTableStorageFactory;
import org.apache.ignite.internal.table.distributed.PartitionModificationCounterFactory;
import org.apache.ignite.internal.table.distributed.PublicApiThreadingIgniteCaches;
import org.apache.ignite.internal.table.distributed.PublicApiThreadingIgniteTables;
import org.apache.ignite.internal.table.distributed.SecuredCaches;
import org.apache.ignite.internal.table.distributed.SecuredTables;
import org.apache.ignite.internal.table.distributed.TableManager;
import org.apache.ignite.internal.table.distributed.TableSubsystem;
import org.apache.ignite.internal.table.distributed.disaster.AuthorizedDisasterRecoveryManager;
import org.apache.ignite.internal.table.distributed.disaster.DisasterRecoveryManager;
import org.apache.ignite.internal.table.distributed.index.IndexMetaStorage;
import org.apache.ignite.internal.table.distributed.raft.MinimumRequiredTimeCollectorServiceImpl;
import org.apache.ignite.internal.table.distributed.raft.PartitionSafeTimeValidator;
import org.apache.ignite.internal.table.distributed.schema.CheckCatalogVersionOnActionRequest;
import org.apache.ignite.internal.table.distributed.schema.CheckCatalogVersionOnAppendEntries;
import org.apache.ignite.internal.table.distributed.schema.SchemaSyncMetricSource;
import org.apache.ignite.internal.table.distributed.schema.SchemaSyncServiceImpl;
import org.apache.ignite.internal.table.distributed.schema.ThreadLocalPartitionCommandsMarshaller;
import org.apache.ignite.internal.table.policy.RlsPolicyManager;
import org.apache.ignite.internal.thread.IgniteThreadFactory;
import org.apache.ignite.internal.threading.PublicApiThreadingIgniteCatalog;
import org.apache.ignite.internal.tx.TxManager;
import org.apache.ignite.internal.tx.configuration.TransactionConfiguration;
import org.apache.ignite.internal.tx.configuration.TransactionExtensionConfiguration;
import org.apache.ignite.internal.tx.impl.HeapLockManager;
import org.apache.ignite.internal.tx.impl.HeapLockManagerV2;
import org.apache.ignite.internal.tx.impl.IgniteTransactionsImpl;
import org.apache.ignite.internal.tx.impl.PublicApiThreadingIgniteTransactions;
import org.apache.ignite.internal.tx.impl.RemotelyTriggeredResourceRegistry;
import org.apache.ignite.internal.tx.impl.ResourceVacuumManager;
import org.apache.ignite.internal.tx.impl.TransactionIdGenerator;
import org.apache.ignite.internal.tx.impl.TransactionInflights;
import org.apache.ignite.internal.tx.impl.TxManagerImpl;
import org.apache.ignite.internal.tx.impl.VolatileTxStateMetaStorage;
import org.apache.ignite.internal.tx.message.TxMessageGroup;
import org.apache.ignite.internal.tx.message.TxUnlockMessageRequest;
import org.apache.ignite.internal.tx.message.WriteIntentSwitchReplicaRequestBase;
import org.apache.ignite.internal.tx.storage.state.rocksdb.TxStateRocksDbSharedStorage;
import org.apache.ignite.internal.util.ClusterNameProvider;
import org.apache.ignite.internal.util.CompletableFutures;
import org.apache.ignite.internal.util.IgniteUtils;
import org.apache.ignite.internal.util.retry.ExponentialBackoffTimeoutStrategy;
import org.apache.ignite.internal.vault.VaultManager;
import org.apache.ignite.internal.vault.persistence.PersistentVaultService;
import org.apache.ignite.internal.version.DefaultIgniteProductVersionSource;
import org.apache.ignite.internal.worker.CriticalWorkerWatchdog;
import org.apache.ignite.internal.worker.ThreadAssertions;
import org.apache.ignite.lang.IgniteException;
import org.apache.ignite.network.ClusterNode;
import org.apache.ignite.network.IgniteCluster;
import org.apache.ignite.network.NetworkAddress;
import org.apache.ignite.network.NodeMetadata;
import org.apache.ignite.raft.jraft.rpc.impl.RaftGroupEventsClientListener;
import org.apache.ignite.sql.IgniteSql;
import org.apache.ignite.table.IgniteTables;
import org.apache.ignite.table.Tuple;
import org.apache.ignite.tx.IgniteTransactions;
import org.gridgain.internal.cdc.api.CdcManager;
import org.gridgain.internal.cdc.api.source.SourceType;
import org.gridgain.internal.cdc.core.CdcManagerImpl;
import org.gridgain.internal.cdc.core.LicensedCdcManager;
import org.gridgain.internal.cdc.core.SecuredCdcManager;
import org.gridgain.internal.cdc.core.sink.CatalogSchemaActivation;
import org.gridgain.internal.cdc.core.source.CdcSourceFactoryImpl;
import org.gridgain.internal.cdc.core.source.CdcSourceRegistration;
import org.gridgain.internal.cdc.core.source.CdcSourceValidatorFactoryImpl;
import org.gridgain.internal.cdc.source.mariadb.MariaDbCdcSource;
import org.gridgain.internal.cdc.source.mariadb.MariaDbCdcSourceValidator;
import org.gridgain.internal.cdc.source.mssql.MssqlCdcSource;
import org.gridgain.internal.cdc.source.mssql.MssqlCdcSourceValidator;
import org.gridgain.internal.dcr.DcrManager;
import org.gridgain.internal.dcr.DcrManagerImpl;
import org.gridgain.internal.dcr.LicensedDcrManager;
import org.gridgain.internal.dcr.SecuredDcrManager;
import org.gridgain.internal.dcr.configuration.ClusterDcrExtensionConfiguration;
import org.gridgain.internal.encryption.DataEncryptionKeyManager;
import org.gridgain.internal.encryption.EncryptionConfigurationVault;
import org.gridgain.internal.encryption.EncryptionManager;
import org.gridgain.internal.encryption.EncryptionManagerImpl;
import org.gridgain.internal.encryption.configuration.EncryptionConfiguration;
import org.gridgain.internal.encryption.configuration.EncryptionExtensionConfiguration;
import org.gridgain.internal.encryption.configuration.ReencryptionConfiguration;
import org.gridgain.internal.encryption.raftlog.SegstoreRaftLogEntryEncryptor;
import org.gridgain.internal.encryption.storage.DataEncryptionKeyManagerImpl;
import org.gridgain.internal.encryption.storage.KeyStorage.NoopKeyStorage;
import org.gridgain.internal.eviction.EvictionManager;
import org.gridgain.internal.eviction.PrimaryReplicaProvider;
import org.gridgain.internal.eviction.task.EvictionTaskFactory;
import org.gridgain.internal.license.GridLicenseManager;
import org.gridgain.internal.license.HasLicenseFeatureValidator;
import org.gridgain.internal.license.JsonLicenseField;
import org.gridgain.internal.license.LicenseAttributesCollector;
import org.gridgain.internal.license.LicenseFeature;
import org.gridgain.internal.license.LicenseFeatureChecker;
import org.gridgain.internal.license.LicenseFeatureCheckerImpl;
import org.gridgain.internal.license.LicenseValidationManager;
import org.gridgain.internal.license.configuration.LicenseConfiguration;
import org.gridgain.internal.license.configuration.LicenseExtensionConfiguration;
import org.gridgain.internal.license.event.LicenseEvent;
import org.gridgain.internal.license.event.LicenseUpdateEventParameters;
import org.gridgain.internal.license.provider.LicenseProviderFactory;
import org.gridgain.internal.ml.IgniteMlImpl;
import org.gridgain.internal.ml.LicensedIgniteMl;
import org.gridgain.internal.ml.MlComponent;
import org.gridgain.internal.ml.PublicApiThreadingIgniteMl;
import org.gridgain.internal.ml.SecuredIgniteMl;
import org.gridgain.internal.ml.configuration.MlExtensionConfiguration;
import org.gridgain.internal.orthus.OrthusExtensionManager;
import org.gridgain.internal.pitr.PitrManager;
import org.gridgain.internal.pitr.configuration.NodePitrExtensionConfiguration;
import org.gridgain.internal.rbac.Rbac;
import org.gridgain.internal.rbac.authorization.Authorizer;
import org.gridgain.internal.rest.cdc.CdcRestFactory;
import org.gridgain.internal.rest.dcr.DcrRestFactory;
import org.gridgain.internal.rest.jwt.JwtRestFactory;
import org.gridgain.internal.rest.license.LicenseManagementRestFactory;
import org.gridgain.internal.rest.rbac.RbacRestFactory;
import org.gridgain.internal.rest.recovery.pitr.PitrRestFactory;
import org.gridgain.internal.rest.snapshot.SnapshotManagementRestFactory;
import org.gridgain.internal.rest.upgrade.RollingUpgradeRestFactory;
import org.gridgain.internal.security.context.SecurityContext;
import org.gridgain.internal.security.jwt.JwtTokenManager;
import org.gridgain.internal.security.key.NodeKeyManager;
import org.gridgain.internal.security.key.NodeKeyManagerImpl;
import org.gridgain.internal.security.key.store.PrivateKeyStore;
import org.gridgain.internal.security.key.store.PublicKeyStore;
import org.gridgain.internal.snapshots.SecuredSnapshotFacade;
import org.gridgain.internal.snapshots.SnapshotFacade;
import org.gridgain.internal.snapshots.SnapshotFacadeImpl;
import org.gridgain.internal.snapshots.SnapshotManager;
import org.gridgain.internal.snapshots.buffer.SnapshotBufferManager;
import org.gridgain.internal.snapshots.configuration.ClusterSnapshotConfiguration;
import org.gridgain.internal.snapshots.configuration.ClusterSnapshotExtensionConfiguration;
import org.gridgain.internal.snapshots.configuration.NodeSnapshotConfiguration;
import org.gridgain.internal.snapshots.configuration.NodeSnapshotExtensionConfiguration;
import org.gridgain.internal.snapshots.filesystem.SnapshotFileSystemManager;
import org.gridgain.internal.snapshots.filesystem.SnapshotFileSystemManagerImpl;
import org.gridgain.internal.snapshots.tombstone.SnapshotTombstoneManager;
import org.gridgain.internal.sql.copy.configuration.ImportExportView;
import org.gridgain.internal.sql.copy.configuration.NodeImportExportExtensionConfiguration;
import org.gridgain.internal.structure.GridgainStructuresComponent;
import org.gridgain.internal.structure.StructuresWrapper;
import org.gridgain.internal.table.InternalTablesWrapper;
import org.gridgain.internal.upgrade.CachingFeatureSupplier;
import org.gridgain.internal.upgrade.FeatureChecker;
import org.gridgain.internal.upgrade.FeatureCheckerImpl;
import org.gridgain.internal.upgrade.GridGainFeature;
import org.gridgain.internal.upgrade.GridGainFeatureAttributesProvider;
import org.gridgain.internal.upgrade.RollingUpgradeManager;
import org.gridgain.internal.upgrade.RollingUpgradeManagerImpl;
import org.gridgain.internal.upgrade.RollingUpgradeStatusChecker;
import org.gridgain.internal.upgrade.RollingUpgradeStatusCheckerImpl;
import org.gridgain.internal.upgrade.SecuredRollingUpgradeManager;
import org.gridgain.ml.IgniteMl;
import org.gridgain.structure.IgniteStructures;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

/**
 * Ignite internal implementation.
 */
public class IgniteImpl implements Ignite {
    /**
     * Specifies whether DDL operations are allowed to be performed during a rolling upgrade. Intended for compatibility integration tests
     * only.
     */
    public static final String ALLOW_DDL_DURING_UPGRADE_FOR_TESTING_PURPOSES = "ALLOW_DDL_DURING_UPGRADE_FOR_TESTING_PURPOSES";

    /** The logger. */
    private static final IgniteLogger LOG = Loggers.forClass(IgniteImpl.class);

    /** ML component for executor management. */
    private final MlComponent mlComponent;

    /** Used for durable destruction purposes. */
    private static final String PARTITION_GROUP_NAME = "partition";

    /** Name of a transaction state directory. */
    private static final String TX_STATE_DIR = "tx-state";

    /** Configuration key emitted by {@code LicenseContentValidatorImpl} for license-driven validation failures. */
    private static final String LICENSE_CONFIG_KEY = "ignite.license";

    /** Ignite node name. */
    private final String name;

    private final Path workDir;

    private final Executor asyncContinuationExecutor;

    /** Lifecycle manager. */
    private final LifecycleManager lifecycleManager;

    private final ThreadPoolsManager threadPoolsManager;

    /** Vault manager. */
    private final VaultManager vaultMgr;

    private final NodeProperties nodeProperties;

    /** Sql query engine. */
    private final SqlQueryProcessor qryEngine;

    /** Sql API facade. */
    private final IgniteSqlImpl sql;

    /** Sql API facade with injected embedded security context. */
    private final IgniteSql embeddedSqlFacade;

    /** Configuration registry that handles node (local) configuration. */
    private final ConfigurationRegistry nodeConfigRegistry;

    private final ClusterIdService clusterIdService;

    /** Cluster service (cluster network manager). */
    private final ClusterService clusterSvc;

    private final ComputeComponentImpl computeComponent;

    private final CriticalWorkerWatchdog criticalWorkerRegistry;

    /** License feature checker. */
    private final LicenseFeatureCheckerImpl licenseFeatureChecker;

    /** Failure processor. */
    private final FailureManager failureManager;

    /** Netty bootstrap factory. */
    private final NettyBootstrapFactory nettyBootstrapFactory;

    private final NettyWorkersRegistrar nettyWorkersRegistrar;

    /** Raft manager. */
    private final Loza raftMgr;

    private final RaftStatusMessaging raftStatusMessaging;

    /** Meta storage manager. */
    private final MetaStorageManagerImpl metaStorageMgr;

    /** Metastorage compaction trigger. */
    private final MetaStorageCompactionTrigger metaStorageCompactionTrigger;

    /** Placement driver manager. */
    private final PlacementDriverManager placementDriverMgr;

    /** Configuration registry that handles cluster (distributed) configuration. */
    private final ConfigurationRegistry clusterConfigRegistry;

    /** Idempotent cache vacuumizer. */
    private final IdempotentCacheVacuumizer idempotentCacheVacuumizer;

    /** Cluster initializer. */
    private final ClusterInitializer clusterInitializer;

    /** Replica manager. */
    private final ReplicaManager replicaMgr;

    private final PartitionStorageAdmission partitionStorageAdmission;

    /** Replica service. */
    private final ReplicaService replicaSvc;

    /** Transactions manager. */
    private final TxManagerImpl txManager;

    private final TableSubsystem tableSubsystem;

    private final TxStateRocksDbSharedStorage sharedTxStateStorage;

    /** Disaster recovery manager. */
    private final DisasterRecoveryManager disasterRecoveryManager;

    private final IndexManager indexManager;

    /** Rest module. */
    private final RestComponent restComponent;

    private final ClusterStateStorage clusterStateStorage;

    private final ClusterManagementGroupManager cmgMgr;

    private final LogicalTopologyService logicalTopologyService;

    private final ComponentWorkingDir partitionsWorkDir;

    private final ComponentWorkingDir metastorageWorkDir;

    private final ComponentWorkingDir cmgWorkDir;

    /** Client handler module. */
    private final ClientHandlerModule clientHandlerModule;

    /** Distributed configuration storage. */
    private final ConfigurationStorage cfgStorage;

    /** Compute. */
    private final IgniteComputeInternal compute;

    /** ML. */
    private final IgniteMl ml;

    /** JVM pause detector. */
    private final LongJvmPauseDetector longJvmPauseDetector;

    /** Data storage manager. */
    private final DataStorageManager dataStorageMgr;

    private final SchemaSafeTimeTrackerImpl schemaSafeTimeTracker;

    /** Schema manager. */
    private final SchemaManager schemaManager;

    /** Metric manager. */
    private final MetricManagerImpl metricManager;

    /** Metric messaging. */
    private final MetricMessaging metricMessaging;

    private final DeploymentManagerImpl deploymentManager;

    private final DistributionZoneManager distributionZoneManager;

    private final RangeBoundariesCache rangeBoundariesCache;

    /** {@code null} unless range partitioning is enabled. */
    private final @Nullable SplitScanner splitScanner;

    private final PartitionReplicaLifecycleManager partitionReplicaLifecycleManager;

    /** Creator for volatile {@link LogStorageManager} instances. */
    private final VolatileLogStorageManagerCreator volatileLogStorageManagerCreator;

    private final LogStorageSizesImpl logStorageSizes;

    private final LogStorageMetrics logStorageMetrics;

    private final SystemPropertiesComponent systemPropertiesComponent;

    /** A hybrid logical clock. */
    private final HybridClock clock;

    private final ClockWaiter clockWaiter;

    private final ClockService clockService;

    private final LowWatermarkImpl lowWatermark;

    private final SnapshotTombstoneManager snapshotTombstoneManager;

    private final OutgoingSnapshotsManager outgoingSnapshotsManager;

    private final CatalogManager catalogManager;

    private final CatalogCompactionRunner catalogCompactionRunner;

    private final AuthenticationManagerImpl authenticationManager;

    private final Rbac rbac;

    /** Timestamp tracker for embedded transactions. */
    private final HybridTimestampTracker observableTimestampTracker = HybridTimestampTracker.atomicTracker(null);

    /** System views manager. */
    private final SystemViewManagerImpl systemViewManager;

    /** Index building manager. */
    private final IndexBuildingManager indexBuildingManager;

    /** Local node RW transaction completion checker for indexes. */
    private final IndexNodeFinishedRwTransactionsChecker indexNodeFinishedRwTransactionsChecker;

    /** Cleanup manager for tx resources. */
    private final ResourceVacuumManager resourceVacuumManager;

    /** Remote triggered resources registry. */
    private final RemotelyTriggeredResourceRegistry resourcesRegistry;

    private final SystemDisasterRecoveryManagerImpl systemDisasterRecoveryManager;

    private final IgniteTables publicTables;
    private final IgniteTransactions publicTransactions;
    private final IgniteSql publicSql;
    private final IgniteCompute publicCompute;
    private final IgniteCatalog publicCatalog;
    private final IgniteCaches publicCaches;
    private final IgniteCluster publicCluster;

    private final IgniteMl publicMl;

    /** Partitions log storage factory for raft. */
    private final LogStorageManager partitionsLogStorageManager;

    private final LogStorageManager msLogStorageManager;

    private final LogStorageManager cmgLogStorageManager;

    /** Encrypts/decrypts Segstore Raft log entries, or {@code null} if the Segstore is disabled. */
    private final @Nullable SegstoreRaftLogEntryEncryptor raftLogEntryEncryptor;

    private final IndexMetaStorage indexMetaStorage;

    private final SnapshotManager snapshotManager;

    private final SnapshotBufferManager snapshotBufferManager;

    private final SnapshotFileSystemManager snapshotFileSystemManager;

    private final PitrManager pitrManager;

    /** Node key manager. */
    private final NodeKeyManager nodeKeyManager;

    /** JWT token manager. */
    private final JwtTokenManager jwtTokenManager;

    private final DcrManager dcrManager;

    private final RollingUpgradeManager rollingUpgradeManager;

    private final RollingUpgradeManager unsecuredRollingUpgradeManager;

    private final RollingUpgradeStatusChecker rollingUpgradeStatusChecker;

    private final FeatureChecker featureChecker;

    /** Client-side api for working with snapshots. */
    private final SnapshotFacade snapshotFacade;

    private final EncryptionManager encryptionManager;

    private final EncryptionConfigurationVault encryptionConfigurationVault;

    private final EventLogImpl eventLog;

    private final EvictionManager evictionManager;

    private final IgniteStructures igniteStructures;

    private final GridLicenseManager licenseManager;

    private final KillCommandHandler killCommandHandler;

    private final AtomicBoolean stopGuard = new AtomicBoolean();

    private final CompletableFuture<Void> stopFuture = new CompletableFuture<>();

    /**
     * Completes as soon as node stop is requested (before the actual stop finishes).
     */
    private final CompletableFuture<Void> stopRequestedFuture = new CompletableFuture<>();

    @Nullable
    private volatile ClusterState clusterState;

    private final CdcManager cdcManager;

    private final ClockServiceMetricSource clockServiceMetricSource;

    private final PartitionModificationCounterFactory partitionModificationCounterFactory;

    private final PartitionCountCalculatorWrapper partitionCountCalculatorWrapper;

    private final OrthusExtensionManager orthusExtensionManager;

    /** Future that completes when the node has joined the cluster. */
    private final CompletableFuture<Ignite> joinFuture = new CompletableFuture<>();

    /**
     * The Constructor.
     *
     * @param node Embedded node.
     * @param configPath Path to node configuration in the HOCON format.
     * @param workDir Work directory for the started node. Must not be {@code null}.
     * @param serviceProviderClassLoader The class loader to be used to load provider-configuration files and provider classes, or
     *         {@code null} if the system class loader (or, failing that the bootstrap class loader) is to be used.
     * @param asyncContinuationExecutor Executor in which user-facing futures will be completed.
     */
    IgniteImpl(
            IgniteServer node,
            ServerRestarter restarter,
            Path configPath,
            Path workDir,
            @Nullable ClassLoader serviceProviderClassLoader,
            Executor asyncContinuationExecutor
    ) {
        this.name = node.name();
        this.workDir = workDir;
        this.asyncContinuationExecutor = asyncContinuationExecutor;

        longJvmPauseDetector = new LongJvmPauseDetector(name);

        lifecycleManager = new LifecycleManager(name);

        vaultMgr = new VaultManager(new PersistentVaultService(vaultPath(workDir)));

        DefaultIgniteProductVersionSource versionProvider = new DefaultIgniteProductVersionSource();
        nodeProperties = new NodeProperties(vaultMgr, versionProvider);

        CpuInformationProvider cpuInformationProvider = new JvmCpuInformationProvider();

        List<ConfigurationModule> allModules = CompoundModule.loadAllConfigurationModules(serviceProviderClassLoader);
        ConfigurationModule localModule = CompoundModule.local(allModules);
        ConfigurationModule distributedModule = CompoundModule.distributed(allModules);

        ConfigurationTreeGenerator localConfigurationGenerator = new ConfigurationTreeGenerator(
                localModule.rootKeys(),
                localModule.schemaExtensions(),
                localModule.polymorphicSchemaExtensions()
        );

        LocalFileConfigurationStorage localFileConfigurationStorage = new LocalFileConfigurationStorage(
                name,
                configPath,
                localConfigurationGenerator,
                localModule
        );

        ConfigurationValidator localConfigurationValidator =
                ConfigurationValidatorImpl.withDefaultValidators(localConfigurationGenerator, localModule.validators());

        nodeConfigRegistry = ConfigurationRegistry.create(
                localModule,
                localFileConfigurationStorage,
                localConfigurationGenerator,
                localConfigurationValidator
        );

        // Start local configuration to be able to read all local properties.
        try {
            lifecycleManager.startComponentsAsync(new ComponentContext(), nodeConfigRegistry);
        } catch (NodeStoppingException e) {
            throw new AssertionError(String.format("Unexpected exception: [nodeName=%s, configPath=%s]", name, configPath), e);
        }

        LOG.info("Starting node: [name={}, workDir={}, configPath={}]", name, workDir, configPath);

        LOG.info("Local node configuration: {}", convertToHoconString(nodeConfigRegistry));

        NetworkConfiguration networkConfiguration = nodeConfigRegistry.getConfiguration(NetworkExtensionConfiguration.KEY).network();

        MessageSerializationRegistry serializationRegistry = createSerializationRegistry(serviceProviderClassLoader);

        licenseFeatureChecker = new LicenseFeatureCheckerImpl();

        FailureProcessorConfiguration failureProcessorConfiguration = nodeConfigRegistry.getConfiguration(
                FailureProcessorExtensionConfiguration.KEY).failureHandler();
        failureManager = new FailureManager(name, node::shutdown, failureProcessorConfiguration);

        SystemLocalConfiguration systemConfiguration = nodeConfigRegistry.getConfiguration(SystemLocalExtensionConfiguration.KEY).system();

        cmgWorkDir = cmgPath(systemConfiguration, workDir);

        // TODO: IGNITE-16841 - use common RocksDB instance to store cluster state as well.
        clusterStateStorage = new RocksDbClusterStateStorage(cmgWorkDir.dbPath(), name);

        clusterIdService = new ClusterIdService(vaultMgr);

        metricManager = new MetricManagerImpl(name, () -> clusterState().clusterTag().clusterId());

        ThreadPoolsExtensionConfiguration threadPoolsConfiguration = nodeConfigRegistry
                .getConfiguration(ThreadPoolsExtensionConfiguration.KEY);

        threadPoolsManager = new ThreadPoolsManager(name, threadPoolsConfiguration.authentication(), metricManager);

        criticalWorkerRegistry = new CriticalWorkerWatchdog(
                systemConfiguration.criticalWorkers(),
                threadPoolsManager.commonScheduler(),
                failureManager
        );

        nettyBootstrapFactory = new NettyBootstrapFactory(networkConfiguration, name);
        nettyWorkersRegistrar = new NettyWorkersRegistrar(
                criticalWorkerRegistry,
                threadPoolsManager.commonScheduler(),
                nettyBootstrapFactory,
                systemConfiguration.criticalWorkers(),
                failureManager
        );

        // The placement driver uses the same stale node IDs, so that it does not return a lease whose holder the network rejects.
        InMemoryStaleIds staleIds = new InMemoryStaleIds();

        clusterSvc = new ScaleCubeClusterService(
                name,
                networkConfiguration,
                nettyBootstrapFactory,
                serializationRegistry,
                staleIds,
                clusterIdService,
                criticalWorkerRegistry,
                failureManager,
                ChannelTypeRegistryProvider.loadByServiceLoader(serviceProviderClassLoader),
                new DefaultIgniteProductVersionSource(),
                metricManager,
                this::byteBufferBuiltInTypeEnabled
        );

        clock = new HybridClockImpl(failureManager);

        clockWaiter = new ClockWaiter(name, clock, threadPoolsManager.commonScheduler());

        RaftConfiguration raftConfiguration = nodeConfigRegistry.getConfiguration(RaftExtensionConfiguration.KEY).raft();

        // TODO https://issues.apache.org/jira/browse/IGNITE-19051
        RaftGroupEventsClientListener raftGroupEventsClientListener = new RaftGroupEventsClientListener();

        partitionsWorkDir = partitionsPath(systemConfiguration, workDir);

        LogManagerStripeProviderImpl logStripeProvider;

        SegmentLogStorageOptions segstoreSpecificOptions;

        SegmentLogStorageOptions msSegstoreOptions;

        SegmentLogStorageOptions cmgSegstoreOptions;

        var logMigrationPermit = new LogMigrationPermit(workDir);

        boolean segmentLogStorageEnabled = IgniteSystemProperties.segmentLogStorageEnabled();

        if (segmentLogStorageEnabled) {
            // Encryptor for the Segstore Raft log. The encryption manager is created later (it needs the cluster
            // configuration registry), so it is supplied lazily, just like for EncryptedLogStorageManager below.
            raftLogEntryEncryptor = new SegstoreRaftLogEntryEncryptor(vaultMgr, this::encryptionManager, failureManager);

            logStripeProvider = new LogManagerStripeProviderImpl(raftConfiguration.disruptor().logManagerStripes().value());

            DriveSpaceBudget driveSpaceBudget;

            try {
                // Partition writes are rejected once the partitions log drive is used past this limit.
                driveSpaceBudget = DriveSpaceBudget.withUsageLimit(
                        partitionsWorkDir.raftLogPath(),
                        () -> raftConfiguration.logStorage().hardPartitionsLogDriveUsageLimitBytes().value()
                );
            } catch (IOException e) {
                throw new IgniteInternalException(
                        INTERNAL_ERR,
                        "Failed to create the partitions log directory or identify its drive [path={}]",
                        e,
                        partitionsWorkDir.raftLogPath()
                );
            }

            segstoreSpecificOptions = getSegmentLogStorageOptions(logStripeProvider, raftLogEntryEncryptor)
                    .withDriveSpaceBudget(driveSpaceBudget)
                    .withLogMigrationPermit(logMigrationPermit::granted);

            msSegstoreOptions = segstoreSpecificOptions.withSingleGroup(RaftGroupId.METASTORAGE);

            cmgSegstoreOptions = segstoreSpecificOptions.withSingleGroup(RaftGroupId.CMG);
        } else {
            LOG.warn(
                    "RocksDB Raft log storage is deprecated and will be removed in a future release. Set the {} system property "
                            + "to true to switch to the segment log storage. Existing Raft logs are migrated automatically, "
                            + "and the migration cannot be reverted.",
                    IgniteSystemProperties.SEGSTORE_ENABLED_PROPERTY
            );

            raftLogEntryEncryptor = null;
            logStripeProvider = null;
            segstoreSpecificOptions = null;
            msSegstoreOptions = null;
            cmgSegstoreOptions = null;
        }

        InternalClusterNode localNode = clusterSvc.staticLocalNode();

        partitionsLogStorageManager = SharedLogStorageManagerUtils.create(
                "table data log",
                localNode.name(),
                partitionsWorkDir.raftLogPath(),
                raftConfiguration.fsync().value(),
                (nodeName, path) -> new EncryptedLogStorageManager(
                        "table data log",
                        nodeName,
                        path,
                        this::encryptionManager,
                        raftConfiguration.fsync().value(),
                        RocksDbLogStorageOptions.forPartitions(systemConfiguration.value())
                ),
                segstoreSpecificOptions
        );

        LogSyncer partitionsLogSyncer = partitionsLogStorageManager.logSyncer();

        metastorageWorkDir = metastoragePath(systemConfiguration, workDir);

        msLogStorageManager = SharedLogStorageManagerUtils.create(
                "meta-storage log",
                localNode.name(),
                metastorageWorkDir.raftLogPath(),
                true,
                (nodeName, path) -> new EncryptedLogStorageManager(
                        "meta-storage log",
                        nodeName,
                        path,
                        this::encryptionManager,
                        // If it changes, then it will be necessary to set LogSyncer to RocksDbKeyValueStorage.
                        true
                ),
                msSegstoreOptions
        );

        cmgLogStorageManager = SharedLogStorageManagerUtils.create(
                "cluster-management-group log",
                localNode.name(),
                cmgWorkDir.raftLogPath(),
                true,
                (nodeName, path) -> new EncryptedLogStorageManager(
                        "cluster-management-group log",
                        nodeName,
                        path,
                        this::encryptionManager,
                        true
                ),
                cmgSegstoreOptions
        );

        RaftGroupOptionsConfigurer cmgRaftConfigurer =
                RaftGroupOptionsConfigHelper.configureProperties(cmgLogStorageManager, cmgWorkDir.metaPath());

        RaftGroupOptionsConfigurer msRaftConfigurer =
                RaftGroupOptionsConfigHelper.configureProperties(msLogStorageManager, metastorageWorkDir.metaPath());

        RaftGroupOptionsConfigurer partitionRaftConfigurer =
                RaftGroupOptionsConfigHelper.configureProperties(partitionsLogStorageManager, partitionsWorkDir.metaPath());

        GroupStoragesContextResolver groupStoragesContextResolver = createGroupStoragesContextResolver();

        GroupStoragesDestructionIntents groupStoragesDestructionIntents = new VaultGroupStoragesDestructionIntents(vaultMgr);

        raftMgr = new Loza(
                clusterSvc,
                metricManager,
                raftConfiguration,
                systemConfiguration,
                clock,
                raftGroupEventsClientListener,
                failureManager,
                groupStoragesDestructionIntents,
                groupStoragesContextResolver,
                logStripeProvider
        );

        MessagingService messagingServiceReturningToStorageOperationsPool = new JumpToExecutorByConsistentIdAfterSend(
                clusterSvc.messagingService(),
                name,
                message -> threadPoolsManager.partitionOperationsExecutor()
        );

        var logicalTopology = new LogicalTopologyImpl(clusterStateStorage, failureManager);
        logicalTopology.addEventListener(logicalTopologyJoinedNodesListener(clusterSvc.topologyService()));
        logicalTopology.addEventListener(new LocalNodeRemovalListener(clusterSvc.staticLocalNode().id(), failureManager));

        ConfigurationTreeGenerator distributedConfigurationGenerator = new ConfigurationTreeGenerator(
                distributedModule.rootKeys(),
                distributedModule.schemaExtensions(),
                distributedModule.polymorphicSchemaExtensions()
        );

        Set<Validator<?, ?>> clusterCfgValidators = new HashSet<>(distributedModule.validators());
        HasLicenseFeatureValidator hasLicenseFeatureValidator = new HasLicenseFeatureValidator(licenseFeatureChecker);
        clusterCfgValidators.add(hasLicenseFeatureValidator);

        ConfigurationValidator distributedCfgValidator = ConfigurationValidatorImpl.withDefaultValidators(
                distributedConfigurationGenerator,
                clusterCfgValidators
        );

        ConfigurationDynamicDefaultsPatcher clusterCfgDynamicDefaultsPatcher = new ConfigurationDynamicDefaultsPatcherImpl(
                distributedModule,
                distributedConfigurationGenerator
        );

        clusterInitializer = new ClusterInitializer(
                clusterSvc,
                clusterCfgDynamicDefaultsPatcher,
                distributedCfgValidator
        );

        NodeAttributesCollector nodeAttributesCollector =
                new NodeAttributesCollector(
                        nodeConfigRegistry.getConfiguration(NodeAttributesExtensionConfiguration.KEY).userAttributes(),
                        nodeConfigRegistry.getConfiguration(StorageExtensionConfiguration.KEY).storage()
                );

        nodeAttributesCollector.register(nodeProperties);
        nodeAttributesCollector.register(new GridGainFeatureAttributesProvider());
        nodeAttributesCollector.register(new TestingValidatedAttributeProvider());

        var clusterStateStorageMgr = new ClusterStateStorageManager(clusterStateStorage);
        var validationManager = new LicenseValidationManager(clusterStateStorageMgr, logicalTopology, this::fireEvent);

        SystemDisasterRecoveryStorage systemDisasterRecoveryStorage = new SystemDisasterRecoveryStorage(vaultMgr);
        cmgMgr = new ClusterManagementGroupManager(
                vaultMgr,
                systemDisasterRecoveryStorage,
                clusterSvc,
                clusterInitializer,
                raftMgr,
                clusterStateStorageMgr,
                logicalTopology,
                validationManager,
                nodeAttributesCollector,
                failureManager,
                raftGroupEventsClientListener,
                clusterIdService,
                cmgRaftConfigurer,
                metricManager,
                node::shutdown,
                versionProvider,
                networkConfiguration
        );

        logicalTopologyService = new LogicalTopologyServiceImpl(logicalTopology, cmgMgr);

        raftStatusMessaging = new RaftStatusMessaging(
                name,
                raftMgr,
                clusterSvc.messagingService(),
                clusterSvc.topologyService(),
                SystemRaftGroups.BY_WIRE_NAME
        );

        var topologyAwareRaftGroupServiceFactory = new TopologyAwareRaftGroupServiceFactory(
                clusterSvc,
                logicalTopologyService,
                Loza.FACTORY,
                raftGroupEventsClientListener
        );

        var msRaftGroupServiceFactory = new PhysicalTopologyAwareRaftGroupServiceFactory(
                clusterSvc,
                raftGroupEventsClientListener,
                failureManager
        );

        var readOperationForCompactionTracker = new ReadOperationForCompactionTracker();

        var storage = new EncryptedRocksDbKeyValueStorage(
                name,
                metastorageWorkDir.dbPath(),
                failureManager,
                readOperationForCompactionTracker,
                threadPoolsManager.commonScheduler(),
                this::encryptionManager
        );

        metaStorageMgr = new MetaStorageManagerImpl(
                localNode,
                cmgMgr,
                logicalTopologyService,
                raftMgr,
                storage,
                clock,
                msRaftGroupServiceFactory,
                metricManager,
                systemDisasterRecoveryStorage,
                new MetastorageRepairImpl(clusterSvc.messagingService(), logicalTopology, cmgMgr),
                msRaftConfigurer,
                readOperationForCompactionTracker,
                threadPoolsManager.tableIoExecutor(),
                failureManager
        );

        cfgStorage = new DistributedConfigurationStorage(name, metaStorageMgr);

        clusterConfigRegistry = ConfigurationRegistry.create(
                distributedModule,
                cfgStorage,
                distributedConfigurationGenerator,
                distributedCfgValidator
        );

        metricManager.configure(clusterConfigRegistry.getConfiguration(MetricExtensionConfiguration.KEY).metrics());

        cmgMgr.setClusterConfigurationRegistry(clusterConfigRegistry);

        SecurityConfiguration securityConfiguration = clusterConfigRegistry.getConfiguration(SecurityExtensionConfiguration.KEY).security();

        eventLog = new EventLogImpl(
                clusterConfigRegistry.getConfiguration(EventLogExtensionConfiguration.KEY).eventlog(),
                () -> clusterState().clusterTag().clusterId(),
                name
        );

        rbac = new Rbac(threadPoolsManager.authenticationExecutor(), securityConfiguration, eventLog);

        SystemDistributedConfiguration systemDistributedConfiguration =
                clusterConfigRegistry.getConfiguration(SystemDistributedExtensionConfiguration.KEY).system();

        metaStorageMgr.configure(systemDistributedConfiguration);

        systemDisasterRecoveryManager = new AuthorizedSystemDisasterRecoveryManager(
                name,
                clusterSvc.topologyService(),
                clusterSvc.messagingService(),
                vaultMgr,
                restarter,
                metaStorageMgr,
                cmgMgr,
                clusterIdService,
                rbac.authorizer()
        );

        metaStorageCompactionTrigger = new MetaStorageCompactionTrigger(
                name,
                storage,
                metaStorageMgr,
                failureManager,
                readOperationForCompactionTracker,
                systemDistributedConfiguration
        );

        SchemaSynchronizationConfiguration schemaSyncConfig = clusterConfigRegistry
                .getConfiguration(SchemaSynchronizationExtensionConfiguration.KEY).schemaSync();

        clockServiceMetricSource = new ClockServiceMetricSource();

        clockService = new ClockServiceImpl(
                clock,
                clockWaiter,
                () -> schemaSyncConfig.maxClockSkewMillis().value(),
                clockServiceMetricSource::onMaxClockSkewExceeded
        );

        idempotentCacheVacuumizer = new IdempotentCacheVacuumizer(
                name,
                threadPoolsManager.commonScheduler(),
                metaStorageMgr::evictIdempotentCommandsCache,
                raftConfiguration.retryTimeoutMillis(),
                clockService,
                failureManager,
                1,
                1,
                MINUTES
        );

        metaStorageMgr.addElectionListener(idempotentCacheVacuumizer);

        var registry = new MetaStorageRevisionListenerRegistry(metaStorageMgr);

        LongSupplier delayDurationMsSupplier = delayDurationMsSupplier(schemaSyncConfig);

        partitionCountCalculatorWrapper = new PartitionCountCalculatorWrapper();

        SqlExpressionFactory sqlExpressionFactory = new SqlExpressionFactoryImpl(
                SqlQueryProcessor.COMPILED_EXPRESSIONS_CACHE_SIZE, SqlQueryProcessor.CACHE_FACTORY
        );
        ExpressionFactory expressionFactory = new SqlExpressionFactoryAdapter(sqlExpressionFactory);

        ReplicationConfiguration replicationConfig = clusterConfigRegistry
                .getConfiguration(ReplicationExtensionConfiguration.KEY).replication();

        UpdateLogImpl updateLog = new UpdateLogImpl(
                metaStorageMgr,
                failureManager,
                longOperationTimeoutMillisSupplier(replicationConfig)
        );

        Supplier<CompletableFuture<Boolean>> rollingUpgradeStateSupplier =
                IgniteSystemProperties.getBoolean(ALLOW_DDL_DURING_UPGRADE_FOR_TESTING_PURPOSES)
                        ? CompletableFutures::falseCompletedFuture
                        : () -> unsecuredRollingUpgradeManager().isUpgradeInProgress();

        CatalogManagerImpl catalogManager = new CatalogManagerImpl(
                updateLog,
                clockService,
                failureManager,
                delayDurationMsSupplier,
                partitionCountCalculatorWrapper,
                rollingUpgradeStateSupplier,
                expressionFactory,
                // TODO: https://ggsystems.atlassian.net/browse/GG-50320 replace with common compute pool
                threadPoolsManager.partitionOperationsExecutor(),
                threadPoolsManager.commonScheduler()
        );

        // Setter-based wiring (not ctor injection): MetaStorageManagerImpl is constructed before clusterConfigRegistry
        // is fully resolved. Until this call lands, the impl runs with its no-cap default (Integer.MAX_VALUE).
        metaStorageMgr.setMaxConcurrentWaitingUserOperationsSupplier(maxConcurrentWaitingUserOperationsSupplier(replicationConfig));

        var majorityLossDetector = new PartitionMajorityLossDetectorImpl(metaStorageMgr, logicalTopologyService, catalogManager);

        placementDriverMgr = new PlacementDriverManager(
                name,
                metaStorageMgr,
                MetastorageGroupId.INSTANCE,
                clusterSvc,
                cmgMgr::metaStorageNodes,
                logicalTopologyService,
                raftMgr,
                topologyAwareRaftGroupServiceFactory,
                clockService,
                failureManager,
                replicationConfig,
                threadPoolsManager.commonScheduler(),
                metricManager,
                staleIds::isIdStale,
                zoneId -> distributionZoneManager().currentDataNodes(zoneId),
                majorityLossDetector
        );

        TransactionConfiguration txConfig = clusterConfigRegistry.getConfiguration(TransactionExtensionConfiguration.KEY).transaction();

        replicaSvc = new ReplicaService(
                messagingServiceReturningToStorageOperationsPool,
                clockService,
                threadPoolsManager.partitionOperationsExecutor(),
                replicationConfig,
                threadPoolsManager.commonScheduler(),
                majorityLossDetector
        );

        LongSupplier partitionIdleSafeTimePropagationPeriodMsSupplier = partitionIdleSafeTimePropagationPeriodMsSupplier(replicationConfig);

        // TODO: IGNITE-22222 this instantiation should be moved inside ReplicaManager's constructor
        Marshaller raftMarshaller = new ThreadLocalPartitionCommandsMarshaller(clusterSvc.serializationRegistry());

        volatileLogStorageManagerCreator = new VolatileLogStorageManagerCreator(name, workDir.resolve("volatile-log-spillout"));

        unsecuredRollingUpgradeManager = new RollingUpgradeManagerImpl(
                clusterSvc.messagingService(),
                clusterSvc.topologyService(),
                cmgMgr,
                metaStorageMgr,
                versionProvider,
                clusterConfigRegistry,
                metricManager,
                failureManager,
                threadPoolsManager.commonScheduler()
        );

        rollingUpgradeStatusChecker = new RollingUpgradeStatusCheckerImpl(unsecuredRollingUpgradeManager);

        featureChecker = new FeatureCheckerImpl(logicalTopologyService, unsecuredRollingUpgradeManager);

        // A permit granted on a node that runs without the segment log storage would let a later upgrade that enables it write there
        // before that upgrade is committed.
        if (segmentLogStorageEnabled) {
            unsecuredRollingUpgradeManager.registerUpgradeListener(stableVersion -> {
                logMigrationPermit.onStableVersion(stableVersion);

                return nullCompletedFuture();
            });
        }

        logStorageSizes = new LogStorageSizesImpl(
                name,
                cmgLogStorageManager,
                msLogStorageManager,
                partitionsLogStorageManager,
                volatileLogStorageManagerCreator,
                partitionsWorkDir.raftLogPath(),
                partitionsWorkDir.dbPath()
        );

        partitionStorageAdmission = new PartitionStorageAdmissionImpl(
                name,
                () -> raftConfiguration.logStorage().hardPartitionsLogDriveUsageLimitBytes().value(),
                () -> raftConfiguration.logStorage().hardPartitionsDataDriveUsageLimitBytes().value(),
                clusterSvc.messagingService(),
                logicalTopologyService,
                new PartitionReplicationMessagesFactory(),
                () -> featureChecker.isSupported(GridGainFeature.PARTITION_STORAGE_ADMISSION),
                logStorageSizes
        );

        logStorageMetrics = new LogStorageMetrics(metricManager, logStorageSizes);

        schemaSafeTimeTracker = new SchemaSafeTimeTrackerImpl(metaStorageMgr.clusterTime(), metaStorageMgr.watchExecutor());
        metaStorageMgr.registerNotificationEnqueuedListener(schemaSafeTimeTracker);

        SchemaSyncMetricSource schemaSyncMetricSource = new SchemaSyncMetricSource();
        metricManager.registerSource(schemaSyncMetricSource);
        metricManager.enable(schemaSyncMetricSource);

        SchemaSyncService schemaSyncService = new SchemaSyncServiceImpl(
                schemaSafeTimeTracker,
                delayDurationMsSupplier,
                schemaSyncMetricSource::recordWait
        );

        schemaManager = new SchemaManager(registry, catalogManager);

        GcConfiguration gcConfig = clusterConfigRegistry.getConfiguration(GcExtensionConfiguration.KEY).gc();

        lowWatermark = new LowWatermarkImpl(
                name,
                gcConfig.lowWatermark(),
                clockService,
                vaultMgr,
                failureManager,
                clusterSvc.messagingService(),
                clusterSvc.topologyService(),
                metricManager
        );

        this.indexMetaStorage = new IndexMetaStorage(catalogManager, lowWatermark, metaStorageMgr);

        var validationSchemasSource = new CatalogValidationSchemasSource(catalogManager, schemaManager, indexMetaStorage);

        PartitionOperationInflightLimiter partitionOperationInFlightLimiter = new PartitionOperationInflightLimiter(
                () -> replicationConfig.partitionOperationHeapUsagePercent().value()
        );

        LogStorageCompactionManager logStorageCompactionManager = new LogStorageCompactionManagerImpl(
                raftMgr,
                logStorageSizes,
                threadPoolsManager.tableIoExecutor(),
                failureManager,
                raftConfiguration.logStorage(),
                partitionsLogStorageManager,
                volatileLogStorageManagerCreator
        );

        ReplicaRequestExecutorChooser replicaRequestExecutorChooser = new ReplicaRequestExecutorChooser(
                threadPoolsManager.partitionOperationsExecutor(),
                threadPoolsManager.writeIntentSwitchAndTxCleanupExecutor(),
                req -> req instanceof WriteIntentSwitchReplicaRequestBase || req instanceof TxUnlockMessageRequest
        );

        replicaMgr = new ReplicaManager(
                clusterSvc,
                cmgMgr,
                groupId -> zonePartitionStableAssignments(metaStorageMgr, groupId),
                clockService,
                Set.of(PartitionReplicationMessageGroup.class, TxMessageGroup.class),
                replicaRequestExecutorChooser,
                placementDriverMgr.placementDriver(),
                threadPoolsManager.partitionOperationsExecutor(),
                partitionOperationInFlightLimiter,
                partitionIdleSafeTimePropagationPeriodMsSupplier,
                failureManager,
                raftMarshaller,
                new PartitionSafeTimeValidator(validationSchemasSource, catalogManager, schemaSyncService),
                topologyAwareRaftGroupServiceFactory,
                raftMgr,
                partitionRaftConfigurer,
                volatileLogStorageManagerCreator,
                threadPoolsManager.tableIoExecutor(),
                threadPoolsManager.commonScheduler(),
                logStorageCompactionManager
        );

        DataStorageModules dataStorageModules = new DataStorageModules(
                ServiceLoader.load(DataStorageModule.class, serviceProviderClassLoader),
                ServiceLoader.load(SecondaryStorageModule.class, serviceProviderClassLoader)
        );

        Path storagePath = partitionsWorkDir.dbPath();
        Path secondaryStoragePath = createPartitionsStoreDirectory(secondaryStoragePath(workDir));

        encryptionManager = createEncryptionManager();

        var logStorageManagersComponent = new IgniteComponent() {
            private final List<IgniteComponent> logStorageManagers = List.of(
                    cmgLogStorageManager,
                    msLogStorageManager,
                    partitionsLogStorageManager
            );

            @Override
            public CompletableFuture<Void> startAsync(ComponentContext componentContext) {
                CompletableFuture<Void> logEntryEncryptorStartFuture = raftLogEntryEncryptor == null
                        ? nullCompletedFuture()
                        : raftLogEntryEncryptor.startAsync(componentContext);

                return logEntryEncryptorStartFuture.thenCompose(v -> IgniteUtils.startAsync(componentContext, logStorageManagers));
            }

            @Override
            public CompletableFuture<Void> stopAsync(ComponentContext componentContext) {
                CompletableFuture<Void> logManagersStopped = IgniteUtils.stopAsync(componentContext, logStorageManagers);

                return raftLogEntryEncryptor == null
                        ? logManagersStopped
                        : logManagersStopped.thenCompose(unused -> raftLogEntryEncryptor.stopAsync(componentContext));
            }
        };

        encryptionConfigurationVault = new EncryptionConfigurationVault(
                (EncryptionManagerImpl) encryptionManager,
                vaultMgr,
                distributedConfigurationGenerator::createSuperRoot,
                cmgMgr,
                logStorageManagersComponent,
                threadPoolsManager.tableIoExecutor(),
                clusterConfigRegistry.getConfiguration(EncryptionExtensionConfiguration.KEY).encryption()
        );

        StorageConfiguration storageConfiguration = nodeConfigRegistry.getConfiguration(StorageExtensionConfiguration.KEY).storage();

        // Resolved lazily: re-encryption config is polymorphic distributed configuration, and reading it (which resolves the
        // polymorphic instance via ConfigurationChanger) is only safe after the distributed configuration has been started.
        Supplier<ReencryptionConfiguration> reencryptionConfiguration = () -> clusterConfigRegistry
                .getConfiguration(EncryptionExtensionConfiguration.KEY).encryption().reencryption();

        Map<String, StorageEngine> storageEngines = dataStorageModules.createStorageEngines(
                name,
                metricManager,
                nodeConfigRegistry,
                storagePath,
                longJvmPauseDetector,
                failureManager,
                vaultMgr,
                encryptionManager,
                reencryptionConfiguration,
                partitionsLogSyncer,
                clock,
                threadPoolsManager.commonScheduler()
        );

        Map<String, SecondaryStorageEngine> secondaryStorageEngines = dataStorageModules.createSecondaryStorageEngines(
                name,
                nodeConfigRegistry,
                secondaryStoragePath
        );

        dataStorageMgr = new DataStorageManager(
                applyThreadAssertionsIfNeeded(storageEngines),
                applyThreadAssertionsToSecondariesIfNeeded(secondaryStorageEngines),
                storageConfiguration,
                licenseFeatureChecker
        );

        outgoingSnapshotsManager = new OutgoingSnapshotsManager(
                name,
                clusterSvc.messagingService(),
                failureManager,
                raftConfiguration.outgoingSnapshotsThreadPoolSize().value()
        );

        systemViewManager = new SystemViewManagerImpl(name, catalogManager, failureManager);
        nodeAttributesCollector.register(systemViewManager);
        logicalTopology.addEventListener(systemViewManager);
        systemViewManager.register(catalogManager);

        this.catalogManager = catalogManager;

        raftMgr.appendEntriesRequestInterceptor(new CheckCatalogVersionOnAppendEntries(catalogManager));
        raftMgr.actionRequestInterceptor(new CheckCatalogVersionOnActionRequest(catalogManager));

        distributionZoneManager = new DistributionZoneManager(
                localNode,
                metaStorageMgr,
                logicalTopologyService,
                failureManager,
                catalogManager,
                systemDistributedConfiguration,
                clockService,
                metricManager,
                lowWatermark
        );

        rangeBoundariesCache = new RangeBoundariesCache(metaStorageMgr);

        if (IgniteSystemProperties.rangePartitioningEnabled()) {
            systemViewManager.register(new ZoneRangeSystemViewProvider(catalogManager, rangeBoundariesCache));

            splitScanner = new SplitScanner(
                    localNode,
                    catalogManager,
                    placementDriverMgr.placementDriver(),
                    clockService,
                    rangeBoundariesCache,
                    clusterConfigRegistry.getConfiguration(DistributionExtensionConfiguration.KEY).distribution().splitScanIntervalMillis(),
                    // TODO: https://ggsystems.atlassian.net/browse/GG-51250 Add the size-based split policy.
                    List.of(),
                    // TODO: https://ggsystems.atlassian.net/browse/GG-51248 Read the version of the partition.
                    zonePartitionId -> INITIAL_PARTITION_VERSION,
                    replicaSvc
            );
        } else {
            splitScanner = null;
        }

        var dataNodesAwarePartitionCountCalculator = new DataNodesAwarePartitionCountCalculator(
                distributionZoneManager::estimatedDataNodesCount,
                cpuInformationProvider
        );

        partitionCountCalculatorWrapper.setPartitionCountCalculator(dataNodesAwarePartitionCountCalculator);

        indexNodeFinishedRwTransactionsChecker = new IndexNodeFinishedRwTransactionsChecker(
                catalogManager,
                clusterSvc.messagingService(),
                clock
        );

        MinimumRequiredTimeCollectorServiceImpl minTimeCollectorService = new MinimumRequiredTimeCollectorServiceImpl();

        CatalogCompactionRunner catalogCompactionRunner = new CatalogCompactionRunner(
                localNode,
                catalogManager,
                clusterSvc.messagingService(),
                logicalTopologyService,
                placementDriverMgr.placementDriver(),
                replicaSvc,
                clockService,
                schemaSyncService,
                lowWatermark,
                indexNodeFinishedRwTransactionsChecker,
                minTimeCollectorService,
                new RebalanceMinimumRequiredTimeProviderImpl(metaStorageMgr, catalogManager),
                this::zoneDestructionMinimumRequiredTime,
                () -> unsecuredRollingUpgradeManager().isUpgradeInProgress()
        );

        metaStorageMgr.addElectionListener(catalogCompactionRunner::updateCoordinator);
        this.catalogCompactionRunner = catalogCompactionRunner;

        killCommandHandler = new KillCommandHandler(name, logicalTopologyService, clusterSvc.messagingService());

        resourcesRegistry = new RemotelyTriggeredResourceRegistry();

        VolatileTxStateMetaStorage txStateVolatileStorage = new VolatileTxStateMetaStorage();

        TransactionInflights transactionInflights =
                new TransactionInflights(placementDriverMgr.placementDriver(), clockService, txStateVolatileStorage);

        // TODO: IGNITE-19344 - use nodeId that is validated on join (and probably generated differently).
        txManager = new TxManagerImpl(
                localNode,
                txConfig,
                systemDistributedConfiguration,
                messagingServiceReturningToStorageOperationsPool,
                clusterSvc.topologyService(),
                replicaSvc,
                replicaMgr,
                () -> HeapLockManagerV2.enabled(systemDistributedConfiguration)
                        ? new HeapLockManagerV2(systemConfiguration, txStateVolatileStorage)
                        : new HeapLockManager(systemConfiguration, txStateVolatileStorage),
                txStateVolatileStorage,
                clockService,
                new TransactionIdGenerator(localNode.name().hashCode()),
                placementDriverMgr.placementDriver(),
                partitionIdleSafeTimePropagationPeriodMsSupplier,
                indexNodeFinishedRwTransactionsChecker,
                threadPoolsManager.partitionOperationsExecutor(),
                threadPoolsManager.writeIntentSwitchAndTxCleanupExecutor(),
                resourcesRegistry,
                transactionInflights,
                lowWatermark,
                threadPoolsManager.commonScheduler(),
                failureManager,
                metricManager,
                new ExponentialBackoffTimeoutStrategy(),
                () -> partitionReplicaLifecycleManager().transactionStateResolver()
        );

        sharedTxStateStorage = new TxStateRocksDbSharedStorage(
                name,
                storagePath.resolve(TX_STATE_DIR),
                threadPoolsManager.commonScheduler(),
                threadPoolsManager.tableIoExecutor(),
                partitionsLogSyncer,
                failureManager
        );

        partitionReplicaLifecycleManager = new PartitionReplicaLifecycleManager(
                catalogManager,
                replicaMgr,
                distributionZoneManager,
                metaStorageMgr,
                clusterSvc.topologyService(),
                localNode,
                lowWatermark,
                failureManager,
                threadPoolsManager.tableIoExecutor(),
                threadPoolsManager.rebalanceScheduler(),
                threadPoolsManager.partitionOperationsExecutor(),
                threadPoolsManager.writeIntentSwitchAndTxCleanupExecutor(),
                replicaRequestExecutorChooser,
                threadPoolsManager.commonScheduler(),
                clockService,
                placementDriverMgr.placementDriver(),
                schemaSyncService,
                systemDistributedConfiguration,
                sharedTxStateStorage,
                txManager,
                schemaManager,
                dataStorageMgr,
                outgoingSnapshotsManager,
                metricManager,
                messagingServiceReturningToStorageOperationsPool,
                replicaSvc,
                indexMetaStorage,
                partitionStorageAdmission,
                this::snapshotTombstoneManager,
                () -> featureChecker.isSupported(GridGainFeature.FINISH_TX_V3)
        );

        systemViewManager.register(txManager);
        killCommandHandler.register(transactionKillHandler(txManager));

        resourceVacuumManager = new ResourceVacuumManager(
                name,
                resourcesRegistry,
                clusterSvc.topologyService(),
                messagingServiceReturningToStorageOperationsPool,
                transactionInflights,
                txManager,
                lowWatermark,
                failureManager,
                metricManager
        );

        TableConfiguration tableConfiguration = nodeConfigRegistry.getConfiguration(TableExtensionConfiguration.KEY).table();

        partitionModificationCounterFactory = new PartitionModificationCounterFactory(clockService::current, clusterSvc.messagingService());

        var tableSqlProcessor = new TableSqlProcessorImpl();

        RlsPolicyManager rlsPolicyManager = RlsPolicyManager.create(
                catalogManager,
                schemaManager,
                lowWatermark,
                threadPoolsManager.commonScheduler(),
                licenseFeatureChecker,
                SqlRowHandler.INSTANCE,
                SqlRowHandler.INSTANCE,
                expressionFactory
        );

        var rangePartitioningSupported = new CachingFeatureSupplier(featureChecker, GridGainFeature.RANGE_PARTITIONING);
        unsecuredRollingUpgradeManager.registerUpgradeListener(rangePartitioningSupported);

        tableSubsystem = new TableSubsystem(
                localNode,
                registry,
                gcConfig,
                replicationConfig,
                messagingServiceReturningToStorageOperationsPool,
                clusterSvc.topologyService(),
                replicaSvc,
                txManager,
                dataStorageMgr,
                metaStorageMgr,
                rangeBoundariesCache,
                schemaManager,
                validationSchemasSource,
                threadPoolsManager.tableIoExecutor(),
                threadPoolsManager.partitionOperationsExecutor(),
                threadPoolsManager.writeIntentSwitchAndTxCleanupExecutor(),
                replicaRequestExecutorChooser,
                threadPoolsManager.commonScheduler(),
                clockService,
                outgoingSnapshotsManager,
                schemaSyncService,
                catalogManager,
                failureManager,
                observableTimestampTracker,
                placementDriverMgr.placementDriver(),
                this::unsecuredSqlFacade,
                resourcesRegistry,
                tableConfiguration.expiration(),
                lowWatermark,
                transactionInflights,
                indexMetaStorage,
                partitionReplicaLifecycleManager,
                minTimeCollectorService,
                systemDistributedConfiguration,
                metricManager,
                licenseFeatureChecker,
                partitionModificationCounterFactory,
                new DefaultMvTableStorageFactory(dataStorageMgr, catalogManager, lowWatermark, encryptionManager),
                tableSqlProcessor,
                rlsPolicyManager,
                rangePartitioningSupported
        );

        ClusterSnapshotConfiguration clusterSnapshotConfiguration = clusterConfigRegistry
                .getConfiguration(ClusterSnapshotExtensionConfiguration.KEY)
                .snapshot();

        NodeSnapshotConfiguration nodeSnapshotConfiguration = nodeConfigRegistry
                .getConfiguration(NodeSnapshotExtensionConfiguration.KEY)
                .snapshot();

        snapshotTombstoneManager = new SnapshotTombstoneManager(
                clusterSnapshotConfiguration,
                tableSubsystem.tableManager(),
                threadPoolsManager.commonScheduler(),
                threadPoolsManager.partitionOperationsExecutor(),
                vaultMgr,
                clock,
                failureManager
        );

        var primaryReplicaProvider = new PrimaryReplicaProvider(localNode, placementDriverMgr.placementDriver());

        var evictionTaskFactory = new EvictionTaskFactory(
                threadPoolsManager.commonScheduler(),
                lowWatermark,
                gcConfig.lowWatermark(),
                clockService,
                catalogManager,
                tableSubsystem.tableManager(),
                schemaManager,
                primaryReplicaProvider,
                failureManager
        );

        evictionManager = new EvictionManager(tableConfiguration.eviction(),
                (VolatilePageMemoryStorageEngine) storageEngines.get(VolatilePageMemoryStorageEngine.ENGINE_NAME),
                // TODO: use a shared pool for cleanup https://issues.apache.org/jira/browse/IGNITE-22017
                threadPoolsManager.partitionOperationsExecutor(),
                threadPoolsManager.commonScheduler(),
                evictionTaskFactory,
                licenseFeatureChecker,
                failureManager
        );

        Authorizer authorizer = rbac.authorizer();

        disasterRecoveryManager = new AuthorizedDisasterRecoveryManager(
                threadPoolsManager.tableIoExecutor(),
                messagingServiceReturningToStorageOperationsPool,
                metaStorageMgr,
                catalogManager,
                distributionZoneManager,
                raftMgr,
                localNode,
                logicalTopologyService,
                tableSubsystem.tableManager(),
                metricManager,
                authorizer,
                failureManager,
                partitionReplicaLifecycleManager,
                systemViewManager,
                placementDriverMgr.placementDriver()
        );

        indexManager = new IndexManager(
                schemaManager,
                tableSubsystem.tableManager(),
                catalogManager,
                threadPoolsManager.tableIoExecutor(),
                registry,
                lowWatermark
        );

        indexBuildingManager = new IndexBuildingManager(
                name,
                replicaSvc,
                catalogManager,
                metaStorageMgr,
                indexManager,
                indexMetaStorage,
                placementDriverMgr.placementDriver(),
                clusterSvc,
                logicalTopologyService,
                clockService,
                failureManager,
                lowWatermark,
                txManager,
                partitionReplicaLifecycleManager,
                metricManager
        );

        qryEngine = new SqlQueryProcessor(
                clusterSvc,
                logicalTopologyService,
                tableSubsystem.tableManager(),
                schemaManager,
                dataStorageMgr,
                replicaSvc,
                clockService,
                schemaSyncService,
                catalogManager,
                metricManager,
                systemViewManager,
                failureManager,
                placementDriverMgr.placementDriver(),
                clusterConfigRegistry.getConfiguration(SqlClusterExtensionConfiguration.KEY).sql(),
                nodeConfigRegistry.getConfiguration(SqlNodeExtensionConfiguration.KEY).sql(),
                transactionInflights,
                txManager,
                threadPoolsManager.commonScheduler(),
                threadPoolsManager.partitionOperationsExecutor(),
                killCommandHandler,
                eventLog,
                rbac,
                licenseFeatureChecker,
                workDir,
                featureChecker,
                rollingUpgradeStatusChecker,
                sqlExpressionFactory,
                this::copyFileAccessConfig
        );

        tableSqlProcessor.setExpressionFactory(qryEngine.expressionFactory());

        systemViewManager.register(qryEngine);

        sql = new IgniteSqlImpl(qryEngine, observableTimestampTracker, threadPoolsManager.commonScheduler());
        embeddedSqlFacade = new SecuredIgniteSql(sql, embeddedContext());

        ComputeConfiguration computeCfg = nodeConfigRegistry.getConfiguration(ComputeExtensionConfiguration.KEY).compute();
        InMemoryComputeStateMachine stateMachine = new InMemoryComputeStateMachine(computeCfg, name);
        ComputeExecutorImpl computeExecutor = new ComputeExecutorImpl(
                this,
                this::createJobScopedIgnite,
                this::createSecuredIgnite,
                stateMachine,
                computeCfg,
                localNode,
                clockService,
                eventLog
        );

        var deploymentManagerImpl = new DeploymentManagerImpl(
                clusterSvc,
                new DeploymentUnitStoreImpl(metaStorageMgr),
                logicalTopologyService,
                workDir,
                nodeConfigRegistry.getConfiguration(DeploymentExtensionConfiguration.KEY).deployment(),
                cmgMgr,
                authorizer,
                name,
                computeExecutor::onUnitRemoving, // TODO IGNITE-25759 cleaner platform unit removal.
                preDeployedUnitsPath(systemConfiguration)
        );
        deploymentManager = deploymentManagerImpl;

        UnitsContextManager unitsContextManager = new UnitsContextManager(
                deploymentManagerImpl,
                deploymentManagerImpl.deploymentUnitAccessor(),
                new UnitsClassLoaderFactory()
        );

        computeComponent = new ComputeComponentImpl(
                name,
                clusterSvc.messagingService(),
                clusterSvc.topologyService(),
                localNode,
                unitsContextManager,
                computeExecutor,
                computeCfg,
                eventLog
        );

        systemViewManager.register(computeComponent);

        mlComponent = new MlComponent(
                name,
                nodeConfigRegistry.getConfiguration(MlExtensionConfiguration.KEY).ml()
        );

        compute = new LicensedIgniteCompute(
                new IgniteComputeImpl(
                        name,
                        placementDriverMgr.placementDriver(),
                        clusterSvc.topologyService(),
                        tableSubsystem.tableManager(),
                        computeComponent,
                        clock,

                        observableTimestampTracker,
                        authorizer
                ),
                licenseFeatureChecker
        );

        ml = new LicensedIgniteMl(new IgniteMlImpl(
                compute,
                embeddedSqlFacade,
                this::clusterNodes,
                mlComponent::executor),
                licenseFeatureChecker);

        killCommandHandler.register(computeKillHandler(compute));
        qryEngine.setExecuteHandler(computeExecuteHandler(compute, this::clusterNodes));

        authenticationManager = createAuthenticationManager();

        ClientConnectorConfiguration clientConnectorConfiguration = nodeConfigRegistry
                .getConfiguration(ClientConnectorExtensionConfiguration.KEY).clientConnector();

        publicSql = new PublicApiThreadingIgniteSql(embeddedSqlFacade, asyncContinuationExecutor);
        igniteStructures = new GridgainStructuresComponent(catalogManager, tableSubsystem.tableManager(), publicSql, name);

        SuggestionsConfiguration suggestionsConfiguration = clusterConfigRegistry
                .getConfiguration(SuggestionsClusterExtensionConfiguration.KEY).suggestions();

        clientHandlerModule = new ClientHandlerModule(
                qryEngine,
                new InternalTablesWrapper(tableSubsystem.tableManager(), authorizer),
                txManager,
                compute,
                clusterSvc,
                nettyBootstrapFactory,
                () -> {
                    ClusterState localClusterState = clusterState();

                    return new ClusterInfo(localClusterState.clusterTag(), localClusterState.clusterIdHistory());
                },
                metricManager,
                new ClientHandlerMetricSource(),
                authenticationManager,
                clockService,
                schemaSyncService,
                catalogManager,
                placementDriverMgr.placementDriver(),
                clientConnectorConfiguration,
                eventLog,
                lowWatermark,
                threadPoolsManager.partitionOperationsExecutor(),
                authorizer,
                new StructuresWrapper(igniteStructures, authorizer),
                licenseFeatureChecker,
                () -> suggestionsConfiguration.sequentialDdlExecution().enabled().value()
        );

        computeExecutor.setPlatformComputeTransport(clientHandlerModule);

        metricMessaging = new MetricMessaging(metricManager, clusterSvc.messagingService(), clusterSvc.topologyService());
        systemPropertiesComponent = new SystemPropertiesComponent(systemDistributedConfiguration);

        restComponent = createRestComponent(name);

        SecuredTables embeddedTable = new SecuredTables(tableSubsystem.tableManager(), embeddedContext());
        SecuredCaches embeddedCaches = new SecuredCaches(tableSubsystem.tableManager(), embeddedContext());
        publicTables = new PublicApiThreadingIgniteTables(embeddedTable, asyncContinuationExecutor);
        publicCaches = new PublicApiThreadingIgniteCaches(embeddedCaches, asyncContinuationExecutor);
        publicTransactions = new PublicApiThreadingIgniteTransactions(
                new IgniteTransactionsImpl(txManager, observableTimestampTracker, licenseFeatureChecker), asyncContinuationExecutor
        );
        publicCompute = new AntiHijackIgniteCompute(new SecuredIgniteCompute(compute, embeddedContext()), asyncContinuationExecutor);
        IgniteCatalogSqlImpl catalog = new IgniteCatalogSqlImpl(embeddedSqlFacade, embeddedTable, embeddedCaches);
        publicCatalog = new PublicApiThreadingIgniteCatalog(catalog, asyncContinuationExecutor);
        publicCluster = new PublicApiThreadingIgniteCluster(new IgniteClusterImpl(clusterSvc.topologyService(), clusterIdService));
        publicMl = new PublicApiThreadingIgniteMl(new SecuredIgniteMl(ml, embeddedContext()), asyncContinuationExecutor);

        DataEncryptionKeyManager dataEncryptionKeyManager = new DataEncryptionKeyManagerImpl(
                NoopKeyStorage.INSTANCE,
                encryptionManager,
                failureManager
        );

        snapshotBufferManager = new SnapshotBufferManager(nodeSnapshotConfiguration);

        snapshotFileSystemManager = new SnapshotFileSystemManagerImpl(
                clusterSnapshotConfiguration,
                workDir,
                name,
                encryptionManager,
                dataEncryptionKeyManager,
                snapshotBufferManager
        );

        snapshotManager = createSnapshotManager(
                nodeSnapshotConfiguration,
                schemaSyncService,
                replicationConfig,
                dataEncryptionKeyManager,
                systemConfiguration,
                clockService
        );

        PrivateKeyStore privateKeyStore = new PrivateKeyStore(vaultMgr);
        PublicKeyStore publicKeyStore = new PublicKeyStore(metaStorageMgr);

        nodeKeyManager = new NodeKeyManagerImpl(
                name,
                privateKeyStore,
                publicKeyStore,
                securityConfiguration
        );

        jwtTokenManager = new JwtTokenManager(
                clusterNameProvider(),
                () -> name,
                securityConfiguration.jwt(),
                nodeKeyManager,
                metaStorageMgr,
                authorizer,
                authenticationManager
        );

        dcrManager = new LicensedDcrManager(
                new SecuredDcrManager(
                        authorizer,
                        new DcrManagerImpl(
                                localNode,
                                clusterNameFuture(),
                                tableSubsystem.tableManager(),
                                metaStorageMgr,
                                logicalTopologyService,
                                clusterSvc.messagingService(),
                                clusterSvc.topologyService(),
                                metricManager,
                                clockService,
                                systemDistributedConfiguration,
                                clusterConfigRegistry.getConfiguration(ClusterDcrExtensionConfiguration.KEY).dcr(),
                                threadPoolsManager.commonScheduler()
                        )
                ),
                licenseFeatureChecker);

        snapshotFacade = new SecuredSnapshotFacade(
                new SnapshotFacadeImpl(
                        clusterSvc,
                        metaStorageMgr,
                        encryptionManager,
                        snapshotFileSystemManager,
                        logicalTopologyService,
                        featureChecker
                ),
                licenseFeatureChecker,
                authorizer
        );

        pitrManager = new PitrManager(
                nodeConfigRegistry.getConfiguration(NodePitrExtensionConfiguration.KEY).pitr(),
                clusterSvc,
                metaStorageMgr,
                catalogManager,
                tableSubsystem.tableManager(),
                txManager,
                distributionZoneManager,
                logicalTopologyService,
                clock,
                replicationConfig,
                replicaMgr,
                placementDriverMgr.placementDriver(),
                partitionReplicaLifecycleManager,
                systemConfiguration
        );

        rollingUpgradeManager = new SecuredRollingUpgradeManager(
                authorizer,
                unsecuredRollingUpgradeManager
        );

        var clusterStopper = new ClusterStopper(clusterSvc, threadPoolsManager.commonScheduler(), node::shutdown);

        var licenseAttributesCollector = new LicenseAttributesCollector(
                dataStorageMgr,
                (PersistentPageMemoryStorageEngine) storageEngines.get(PersistentPageMemoryStorageEngine.ENGINE_NAME),
                ManagementFactory.getMemoryMXBean(),
                ManagementFactory.getOperatingSystemMXBean()
        );

        nodeAttributesCollector.register(licenseAttributesCollector);

        LicenseConfiguration licenseConfiguration = clusterConfigRegistry.getConfiguration(LicenseExtensionConfiguration.KEY).license();

        LicenseProviderFactory licenseProviderFactory = new LicenseProviderFactory(configPath);

        licenseManager = new GridLicenseManager(
                licenseConfiguration,
                logicalTopology,
                clusterStopper,
                threadPoolsManager.commonScheduler(),
                metricManager,
                this::fireEvent,
                licenseProviderFactory
        );

        licenseManager.listen(LicenseEvent.LICENSE_APPLIED, validationManager);
        licenseManager.listen(LicenseEvent.LICENSE_APPLIED, licenseFeatureChecker);
        listenLicenseSecurityFeature();

        systemViewManager.register(licenseManager);

        cdcManager = new LicensedCdcManager(
                licenseFeatureChecker,
                new SecuredCdcManager(
                        authorizer,
                        new CdcManagerImpl(
                                localNode,
                                publicTables,
                                publicTransactions,
                                catalogManager,
                                new CdcSinkFactoryImpl(
                                        unitsContextManager,
                                        publicTables,
                                        new CatalogSchemaActivation(catalogManager, clockService)),
                                new CdcSinkValidatorFactoryImpl(),
                                new CdcSourceFactoryImpl(
                                        publicTables,
                                        Map.of(
                                                SourceType.MSSQL, CdcSourceRegistration.withRestartRecovery(MssqlCdcSource::new),
                                                SourceType.MARIADB,
                                                CdcSourceRegistration.withRestartRecovery(MariaDbCdcSource::new))),
                                new CdcSourceValidatorFactoryImpl(
                                        publicTables,
                                        Map.of(
                                                SourceType.MSSQL, sd -> new MssqlCdcSourceValidator(),
                                                SourceType.MARIADB, sd -> new MariaDbCdcSourceValidator())),
                                logicalTopologyService,
                                systemDistributedConfiguration,
                                clockService,
                                partitionIdleSafeTimePropagationPeriodMsSupplier(replicationConfig)

                        )));

        orthusExtensionManager = new OrthusExtensionManager(
                systemDistributedConfiguration,
                systemViewManager
        );
    }

    private SecuredIgnite createSecuredIgnite(Ignite delegate, SecurityContext securityContext) {
        return new SecuredIgnite(delegate, sql, compute, ml, rbac.authorizer(), securityContext);
    }

    private boolean byteBufferBuiltInTypeEnabled() {
        // The cluster service is created before the feature checker, and it marshals messages only after the node starts.
        FeatureChecker checker = featureChecker;

        if (checker == null) {
            throw new IllegalStateException("Feature checker is not created yet");
        }

        return checker.isSupported(GridGainFeature.BYTE_BUFFER_BUILT_IN_TYPE);
    }

    private void listenLicenseSecurityFeature() {
        licenseManager.listen(LicenseEvent.LICENSE_APPLIED, (LicenseUpdateEventParameters parameters) -> {
            Set<LicenseFeature> licenseFeatures = parameters.license().field(JsonLicenseField.FEATURES);
            boolean rbacEnabled = containsSecurityFlag(licenseFeatures, LicenseFeature.RBAC);
            boolean basicAuthEnabled = containsSecurityFlag(licenseFeatures, LicenseFeature.BASIC_AUTH);
            rbac.enableRbacFeature(rbacEnabled);
            authenticationManager.enableSecurityFeature(basicAuthEnabled);
            return falseCompletedFuture();
        });
    }

    private static boolean containsSecurityFlag(@Nullable Set<LicenseFeature> allFeatures, LicenseFeature requiredFeature) {
        return allFeatures != null && (allFeatures.contains(requiredFeature) || allFeatures.contains(LicenseFeature.SECURITY));
    }

    private SegmentLogStorageOptions getSegmentLogStorageOptions(LogManagerStripeProvider logStripeProvider, LogEntryEncryptor encryptor) {
        LogStorageExtensionConfiguration logStorageConfig = nodeConfigRegistry.getConfiguration(LogStorageExtensionConfiguration.KEY);

        RaftConfiguration raftConfiguration = nodeConfigRegistry.getConfiguration(RaftExtensionConfiguration.KEY).raft();

        SystemLocalView systemConfiguration = nodeConfigRegistry.getConfiguration(SystemLocalExtensionConfiguration.KEY).system().value();

        return new SegmentLogStorageOptions(
                logStripeProvider,
                logStorageConfig.logStorage(),
                raftConfiguration.logStorage(),
                failureManager,
                encryptor,
                metricManager
        ).withSegstoreProperties(SegstoreSystemProperties.fromSystemProperties(systemConfiguration));
    }

    private JobScopedIgnite createJobScopedIgnite(HybridTimestampTracker tracker) {
        return new JobScopedIgnite(this, tracker, txManager, licenseFeatureChecker, sql, asyncContinuationExecutor);
    }

    private GroupStoragesContextResolver createGroupStoragesContextResolver() {
        Map<String, LogStorageManager> logStorageManagerByGroupName = Map.of(
                PARTITION_GROUP_NAME, partitionsLogStorageManager,
                MetastorageGroupId.INSTANCE.toString(), msLogStorageManager,
                CmgGroupId.INSTANCE.toString(), cmgLogStorageManager
        );

        Map<String, Path> serverDataPathByGroupName = Map.of(
                PARTITION_GROUP_NAME, partitionsWorkDir.metaPath(),
                MetastorageGroupId.INSTANCE.toString(), metastorageWorkDir.metaPath(),
                CmgGroupId.INSTANCE.toString(), cmgWorkDir.metaPath()
        );

        return new GroupStoragesContextResolver(
                replicationGroupId -> replicationGroupId instanceof PartitionGroupId ? PARTITION_GROUP_NAME : replicationGroupId.toString(),
                serverDataPathByGroupName,
                logStorageManagerByGroupName
        );
    }

    private static LogicalTopologyEventListener logicalTopologyJoinedNodesListener(LogicalTopologyEventsListener listener) {
        return new LogicalTopologyEventListener() {
            @Override
            public void onNodeJoined(LogicalNode joinedNode, LogicalTopologySnapshot newTopology) {
                listener.onJoined(joinedNode, newTopology.version());
            }

            @Override
            public void onNodeLeft(LogicalNode leftNode, LogicalTopologySnapshot newTopology) {
                listener.onLeft(leftNode, newTopology.version());
            }

            @Override
            public void onTopologyLeap(LogicalTopologySnapshot newTopology) {
                listener.onTopologyLeap(newTopology.nodes(), newTopology.version());
            }
        };
    }

    private ClusterState clusterState() {
        ClusterState localClusterState = clusterState;

        assert localClusterState != null : "Cluster has not been initialized yet.";

        return localClusterState;
    }

    private static Map<String, StorageEngine> applyThreadAssertionsIfNeeded(Map<String, StorageEngine> storageEngines) {
        boolean enabled = ThreadAssertions.enabled();

        LOG.info("Thread assertions enablement status: {}", enabled);

        if (!enabled) {
            return storageEngines;
        }

        Map<String, StorageEngine> decoratedEngines = new HashMap<>();

        for (Entry<String, StorageEngine> entry : storageEngines.entrySet()) {
            decoratedEngines.put(entry.getKey(), new ThreadAssertingStorageEngine(entry.getValue()));
        }

        return Map.copyOf(decoratedEngines);
    }

    private static Map<String, SecondaryStorageEngine> applyThreadAssertionsToSecondariesIfNeeded(
            Map<String, SecondaryStorageEngine> storageEngines
    ) {
        if (!ThreadAssertions.enabled()) {
            return storageEngines;
        }

        Map<String, SecondaryStorageEngine> decoratedEngines = new HashMap<>();

        for (Entry<String, SecondaryStorageEngine> entry : storageEngines.entrySet()) {
            decoratedEngines.put(entry.getKey(), new ThreadAssertingSecondaryStorageEngine(entry.getValue()));
        }

        return Map.copyOf(decoratedEngines);
    }

    private static LongSupplier delayDurationMsSupplier(SchemaSynchronizationConfiguration schemaSyncConfig) {
        return () -> schemaSyncConfig.delayDurationMillis().value();
    }

    private static LongSupplier partitionIdleSafeTimePropagationPeriodMsSupplier(ReplicationConfiguration replicationConfig) {
        return () -> replicationConfig.idleSafeTimePropagationDurationMillis().value();
    }

    private static LongSupplier longOperationTimeoutMillisSupplier(ReplicationConfiguration replicationConfig) {
        return () -> replicationConfig.longOperationTimeoutMillis().value();
    }

    /**
     * Reads the current node-local server-side COPY security policy. Invoked per COPY statement so configuration
     * changes take effect without a restart.
     */
    private CopyFileAccessConfig copyFileAccessConfig() {
        ImportExportView view = nodeConfigRegistry
                .getConfiguration(NodeImportExportExtensionConfiguration.KEY).importExport().value();

        return CopyFileAccessConfig.builder()
                .fileAccessEnabled(view.fileAccessEnabled())
                .importRoots(List.of(view.importRoots()))
                .allowedS3Endpoints(List.of(view.allowedS3Endpoints()))
                .allowedS3Buckets(List.of(view.allowedS3Buckets()))
                .allowedIcebergClasses(List.of(view.allowedIcebergClasses()))
                .allowedCatalogUris(List.of(view.allowedCatalogUris()))
                .maxGlobDepth(view.maxGlobDepth())
                .maxGlobFiles(view.maxGlobFiles())
                .build();
    }

    private static IntSupplier maxConcurrentWaitingUserOperationsSupplier(ReplicationConfiguration replicationConfig) {
        return () -> replicationConfig.maxConcurrentWaitingUserOperations().value();
    }

    private AuthenticationManagerImpl createAuthenticationManager() {
        SecurityConfiguration securityConfiguration = clusterConfigRegistry
                .getConfiguration(SecurityExtensionConfiguration.KEY).security();

        return new AuthenticationManagerImpl(
                threadPoolsManager.authenticationExecutor(),
                securityConfiguration,
                licenseFeatureChecker,
                eventLog
        );
    }

    private EncryptionManager createEncryptionManager() {
        EncryptionConfiguration encryptionConfiguration = clusterConfigRegistry
                .getConfiguration(EncryptionExtensionConfiguration.KEY).encryption();

        return new EncryptionManagerImpl(encryptionConfiguration, licenseFeatureChecker);
    }

    private RestComponent createRestComponent(String name) {
        RestManager restManager = new RestManager();
        Supplier<RestFactory> presentationsFactory =
                () -> new PresentationsFactory(nodeConfigRegistry, clusterConfigRegistry, rbac.authorizer());
        Supplier<RestFactory> clusterManagementRestFactory = () -> new ClusterManagementRestFactory(
                clusterSvc,
                clusterInitializer,
                cmgMgr,
                () -> joinFuture
        );
        SecuredIgniteSql systemSqlFacade = new SecuredIgniteSql(sql, systemContext());
        Supplier<RestFactory> nodeManagementRestFactory = () -> new NodeManagementRestFactory(lifecycleManager, () -> name,
                new JdbcPortProviderImpl(nodeConfigRegistry));
        var systemGroupsStateProvider = new SystemGroupsStateProviderImpl(raftStatusMessaging);
        Supplier<RestFactory> nodeSystemGroupsRestFactory = () -> new NodeSystemGroupsRestFactory(systemGroupsStateProvider);
        Supplier<RestFactory> clusterSystemGroupsRestFactory = () -> new ClusterSystemGroupsRestFactory(systemGroupsStateProvider);
        Supplier<RestFactory> metricRestFactory = () -> new MetricRestFactory(
                new SecuredMetricManager(metricManager, rbac.authorizer()), metricMessaging);
        Supplier<RestFactory> authProviderFactory = () -> new AuthenticationProviderFactory(
                authenticationManager, new RecoveryAuthentication(workDir.resolve(RecoveryToken.FILE_NAME),
                        authenticationManager::authenticationInitialized));
        Supplier<RestFactory> deploymentCodeRestFactory =
                () -> new CodeDeploymentRestFactory(deploymentManager, deploymentManager.tempStorageProvider());
        Supplier<RestFactory> restManagerFactory = () -> new RestManagerFactory(restManager);
        Supplier<RestFactory> computeRestFactory = () -> new ComputeRestFactory(compute);
        Supplier<RestFactory> distributionRestFactory = () -> new DistributionRestFactory(placementDriverMgr.placementDriver());
        Supplier<RestFactory> disasterRecoveryFactory = () -> new DisasterRecoveryFactory(disasterRecoveryManager);
        Supplier<RestFactory> lowWatermarkRestFactory = () -> new LowWatermarkRestFactory(lowWatermark);
        Supplier<RestFactory> systemDisasterRecoveryFactory = () -> new SystemDisasterRecoveryFactory(systemDisasterRecoveryManager);
        Supplier<RestFactory> dataNodesRestFactory = () -> new DataNodesRestFactory(distributionZoneManager);
        Supplier<RestFactory> restEventsFactory = () -> new RestEventsFactory(eventLog, name);
        Supplier<RestFactory> rbacRestFactory = () -> new RbacRestFactory(rbac);
        Supplier<RestFactory> pitrRestFactory = () -> new PitrRestFactory(pitrManager.api(licenseFeatureChecker, rbac.authorizer()));
        Supplier<RestFactory> licenseManagementRestFactory = () -> new LicenseManagementRestFactory(licenseFeatureChecker, licenseManager);
        Supplier<RestFactory> jwtRestFactory = () -> new JwtRestFactory(authenticationManager, licenseFeatureChecker, jwtTokenManager);
        Supplier<RestFactory> snapshotManagementRestFactory = () -> new SnapshotManagementRestFactory(snapshotFacade);
        Supplier<RestFactory> dcrRestFactory = () -> new DcrRestFactory(dcrManager);
        Supplier<RestFactory> rollingUpgradeRestFactory = () -> new RollingUpgradeRestFactory(rollingUpgradeManager);
        Supplier<RestFactory> cdcRestFactory = () -> new CdcRestFactory(cdcManager);

        RestConfiguration restConfiguration = nodeConfigRegistry.getConfiguration(RestExtensionConfiguration.KEY).rest();

        // System views are read through the system-context facade so that listing running queries does not depend on the caller's
        // privileges; caller-submitted statements go through the plain facade so that the caller's own privileges do apply.
        Supplier<RestFactory> sqlQueryRestFactory = () -> new SqlQueryRestFactory(
                systemSqlFacade,
                sql,
                killCommandHandler,
                rbac.authorizer(),
                name,
                restConfiguration
        );

        return new RestComponent(
                List.of(presentationsFactory,
                        clusterManagementRestFactory,
                        clusterSystemGroupsRestFactory,
                        nodeManagementRestFactory,
                        nodeSystemGroupsRestFactory,
                        metricRestFactory,
                        deploymentCodeRestFactory,
                        authProviderFactory,
                        restManagerFactory,
                        computeRestFactory,
                        distributionRestFactory,
                        disasterRecoveryFactory,
                        lowWatermarkRestFactory,
                        systemDisasterRecoveryFactory,
                        sqlQueryRestFactory,
                        dataNodesRestFactory,
                        restEventsFactory,
                        rbacRestFactory,
                        pitrRestFactory,
                        licenseManagementRestFactory,
                        jwtRestFactory,
                        snapshotManagementRestFactory,
                        dcrRestFactory,
                        rollingUpgradeRestFactory,
                        cdcRestFactory
                ),
                restManager,
                restConfiguration,
                workDir
        );
    }

    private ClusterNameProvider clusterNameProvider() {
        return () -> {
            try {
                return cmgMgr.clusterState().get().clusterTag().clusterName();
            } catch (InterruptedException | ExecutionException e) {
                throw new IgniteInternalException(INTERNAL_ERR, e);
            }
        };
    }

    private CompletableFuture<String> clusterNameFuture() {
        return cmgMgr.joinFuture().thenCompose(unused -> cmgMgr.clusterState().thenApply(state -> state.clusterTag().clusterName()));
    }

    private static MessageSerializationRegistry createSerializationRegistry(@Nullable ClassLoader classLoader) {
        var serviceLoader = new SerializationRegistryServiceLoader(classLoader);

        var serializationRegistry = new MessageSerializationRegistryImpl();

        serviceLoader.registerSerializationFactories(serializationRegistry);

        return serializationRegistry;
    }

    /**
     * Starts ignite node.
     *
     * <p>When the returned future completes, the node is partially started and ready to accept the init command (that is, its
     * REST endpoint is functional).
     *
     * @return Future that will be completed when the node is started.
     */
    CompletableFuture<Void> startAsync() {
        ExecutorService startupExecutor = Executors.newSingleThreadExecutor(
                IgniteThreadFactory.create(name, "start", LOG, STORAGE_READ, STORAGE_WRITE)
        );
        ComponentContext componentContext = new ComponentContext(startupExecutor);

        try {
            JvmMetricSource jvmMetrics = new JvmMetricSource();
            metricManager.registerSource(jvmMetrics);
            metricManager.enable(jvmMetrics);

            OsMetricSource osMetrics = new OsMetricSource();
            metricManager.registerSource(osMetrics);
            metricManager.enable(osMetrics);

            metricManager.registerSource(clockServiceMetricSource);
            metricManager.enable(clockServiceMetricSource);

            partitionModificationCounterFactory.start();

            // Start the components that are required to join the cluster.
            // TODO https://issues.apache.org/jira/browse/IGNITE-22570
            CompletableFuture<Void> componentsStartFuture = lifecycleManager.startComponentsAsync(
                    componentContext,
                    longJvmPauseDetector,
                    vaultMgr,
                    nodeProperties,
                    threadPoolsManager,
                    clockWaiter,
                    failureManager,
                    clusterStateStorage,
                    clusterIdService,
                    systemDisasterRecoveryManager,
                    criticalWorkerRegistry,
                    nettyBootstrapFactory,
                    nettyWorkersRegistrar,
                    clusterSvc,
                    restComponent,
                    raftMgr,
                    // After the Raft manager, so that it stops first and the Raft manager's stop does not wait for a read stuck on a lock.
                    raftStatusMessaging,
                    encryptionConfigurationVault,
                    cmgMgr,
                    lowWatermark,
                    licenseManager
            );

            return componentsStartFuture
                    .thenRunAsync(() -> {
                        vaultMgr.putName(name);

                        clusterSvc.updateMetadata(
                                new NodeMetadata(restComponent.hostName(), restComponent.httpPort(), restComponent.httpsPort()));

                        LOG.info("Components started");
                    }, startupExecutor)
                    .handleAsync((v, e) -> {
                        if (e != null) {
                            throw handleStartException(e);
                        }

                        return v;
                    }, startupExecutor)
                    // Moving to the common pool on purpose to close the join pool and proceed with user's code in the common pool.
                    .whenCompleteAsync((res, ex) -> startupExecutor.shutdownNow());
        } catch (Throwable e) {
            startupExecutor.shutdownNow();

            throw handleStartException(e);
        }
    }

    /**
     * Continues the join process, returns the Ignite API future which will be completed when node is joined the logical topology.
     *
     * @return Ignite API future.
     */
    CompletableFuture<Ignite> joinClusterAsync() {
        LOG.info("Joining the cluster");

        ExecutorService joinExecutor = Executors.newSingleThreadExecutor(
                IgniteThreadFactory.create(name, "join", LOG, STORAGE_READ, STORAGE_WRITE)
        );
        ComponentContext componentContext = new ComponentContext(joinExecutor);

        cmgMgr.joinFuture()
                .thenComposeAsync(unused -> cmgMgr.clusterState(), joinExecutor)
                .thenAcceptAsync(clusterState -> {
                    this.clusterState = clusterState;

                    systemDisasterRecoveryManager.saveClusterState(clusterState);
                }, joinExecutor)
                // Disable REST component during initialization.
                .thenRunAsync(restComponent::disable, joinExecutor)
                .thenComposeAsync(unused -> {
                    LOG.info("Join complete, starting MetaStorage");

                    try {
                        lifecycleManager.startComponentAsync(metaStorageMgr, componentContext);
                    } catch (NodeStoppingException e) {
                        throw new CompletionException(e);
                    }

                    return metaStorageMgr.recoveryFinishedFuture();
                }, joinExecutor)
                .thenComposeAsync(unused -> initializeClusterConfiguration(joinExecutor), joinExecutor)
                .thenComposeAsync(unused -> rollingUpgradeManager.blockConfigurationUpdatesIfNeeded(), joinExecutor)
                .thenRunAsync(() -> {
                    try {
                        lifecycleManager.startComponentsAsync(componentContext, clusterConfigRegistry);
                    } catch (NodeStoppingException e) {
                        throw new CompletionException(e);
                    }
                }, joinExecutor)
                .thenComposeAsync(unused -> licenseManager.refreshLicense(), joinExecutor)
                .thenRunAsync(() -> {
                    LOG.info("MetaStorage started, starting the remaining components");

                    dataStorageMgr.checkLoadedStorageEnginesForLicense();

                    // Start all other components after the join request has completed and the node has been validated.
                    try {
                        lifecycleManager.startComponentsAsync(
                                componentContext,
                                encryptionManager,
                                rbac,
                                catalogManager,
                                new LowWatermarkRectifier(lowWatermark, catalogManager),
                                catalogCompactionRunner,
                                indexMetaStorage,
                                idempotentCacheVacuumizer,
                                authenticationManager,
                                placementDriverMgr,
                                metricManager,
                                metricMessaging,
                                distributionZoneManager,
                                rangeBoundariesCache,
                                computeComponent,
                                mlComponent,
                                volatileLogStorageManagerCreator,
                                partitionStorageAdmission,
                                logStorageSizes,
                                logStorageMetrics,
                                replicaMgr,
                                indexNodeFinishedRwTransactionsChecker,
                                txManager,
                                dataStorageMgr,
                                schemaSafeTimeTracker,
                                schemaManager,
                                outgoingSnapshotsManager,
                                sharedTxStateStorage,
                                partitionReplicaLifecycleManager,
                                tableSubsystem,
                                disasterRecoveryManager,
                                indexManager,
                                indexBuildingManager,
                                qryEngine,
                                clientHandlerModule,
                                deploymentManager,
                                snapshotManager,
                                snapshotFileSystemManager,
                                sql,
                                systemPropertiesComponent,
                                resourceVacuumManager,
                                metaStorageCompactionTrigger,
                                nodeKeyManager,
                                jwtTokenManager,
                                dcrManager,
                                evictionManager,
                                snapshotTombstoneManager,
                                pitrManager,
                                rollingUpgradeManager,
                                eventLog,
                                cdcManager,
                                orthusExtensionManager
                        );

                        if (splitScanner != null) {
                            lifecycleManager.startComponentAsync(splitScanner, componentContext);
                        }

                        // The system view manager comes last because other components
                        // must register system views before it starts.
                        lifecycleManager.startComponentAsync(systemViewManager, componentContext);
                    } catch (NodeStoppingException e) {
                        throw new CompletionException(e);
                    }
                }, joinExecutor)
                .thenComposeAsync(v -> {
                    LOG.info("Components started, performing recovery");

                    LOG.info("Cluster configuration: {}", convertToHoconString(clusterConfigRegistry));

                    return recoverComponentsStateOnStart(joinExecutor, lifecycleManager.allComponentsStartFuture(joinExecutor));
                }, joinExecutor)
                // In Gridgain persisting defaults could be postponed until Rolling Upgrade is completed, so we wait just for registry
                // to start.
                .thenComposeAsync(v -> clusterConfigRegistry.startFuture(), joinExecutor)
                // Signal that local recovery is complete and the node is ready to join the cluster.
                .thenComposeAsync(v -> {
                    LOG.info("Recovery complete, finishing join");

                    return cmgMgr.onJoinReady();
                }, joinExecutor)
                .thenComposeAsync(v -> unsecuredRollingUpgradeManager.awaitListenersOnStartup(), joinExecutor)
                .thenComposeAsync(ignored -> awaitSelfInLocalLogicalTopology(), joinExecutor)
                .thenCompose(ignored -> catalogManager.catalogInitializationFuture())
                .thenCompose(ignored -> systemViewManager.completeRegistration())
                .thenCompose(ignored -> initSystemZone())
                .thenRunAsync(() -> {
                    try {
                        dataStorageMgr.onLocalRecoveryComplete();

                        // Enable watermark events.
                        lowWatermark.scheduleUpdates();

                        // Enable compute messages handling
                        computeComponent.enable();

                        // Enable client requests handling on start complete.
                        clientHandlerModule.enable();

                        // Enable REST component on start complete.
                        restComponent.enable();

                        licenseManager.checkLimits();

                        // Transfer the node to the STARTED state.
                        lifecycleManager.onStartComplete();
                    } catch (NodeStoppingException e) {
                        throw new CompletionException(e);
                    }
                }, joinExecutor)
                .handleAsync((v, e) -> {
                    if (e != null) {
                        throw handleStartException(e);
                    }

                    return (Ignite) this;
                }, joinExecutor)
                // Moving to the common pool on purpose to close the join pool and proceed with user's code in the common pool.
                .whenCompleteAsync((res, ex) -> {
                    joinExecutor.shutdownNow();
                    if (ex != null) {
                        joinFuture.completeExceptionally(ex);
                    } else {
                        joinFuture.complete(res);
                    }
                });

        return joinFuture;
    }

    private CompletableFuture<Void> awaitSelfInLocalLogicalTopology() {
        CompletableFuture<Void> awaitSelfInLogicalTopologyFuture = new CompletableFuture<>();

        cmgMgr.awaitSelfInLocalLogicalTopology().whenComplete(copyStateTo(awaitSelfInLogicalTopologyFuture));

        stopRequestedFuture.whenComplete((v, e) -> awaitSelfInLogicalTopologyFuture.completeExceptionally(new NodeStoppingException()));

        return awaitSelfInLogicalTopologyFuture;
    }

    private RuntimeException handleStartException(Throwable e) {
        String errMsg = "Unable to start [node=" + name + "]";
        var igniteException = new IgniteException(extractCodeFrom(e), errMsg, e);

        Throwable rootEx = unwrapRootCause(e);
        String licenseReason = licenseValidationReason(rootEx);
        if (rootEx instanceof InvalidNodeConfigurationException) {
            LOG.error("{}. Reason: {}", errMsg,  rootEx.getMessage());
        } else if (licenseReason != null) {
            LOG.error("{}. Reason: {}. To restore the cluster, set the {} environment variable to the path of a valid license file "
                            + "on each node and start the nodes. The variable can be unset after a successful start.",
                    igniteException, errMsg, licenseReason, GG_LICENSE_OVERRIDE);
        } else {
            // We log the exception as soon as possible to minimize the probability that it gets lost due to something like an OOM later.
            LOG.error(errMsg, igniteException);
        }

        ExecutorService lifecycleExecutor = stopExecutor();

        try {
            lifecycleManager.stopNode(new ComponentContext(lifecycleExecutor)).get();
        } catch (Throwable ex) {
            // We add ex as a suppressed subexception, but we don't know how the caller will handle it, so we also log it ourselves.
            LOG.error("Node stop failed after node start failure", ex);

            igniteException.addSuppressed(ex);
        } finally {
            lifecycleExecutor.shutdownNow();
        }

        return igniteException;
    }

    /**
     * If the start failure is a license-driven configuration validation error, returns the violation message so callers can render a
     * recovery hint. Returns {@code null} otherwise.
     */
    private static @Nullable String licenseValidationReason(Throwable rootEx) {
        if (!(rootEx instanceof ConfigurationValidationException)) {
            return null;
        }

        return ((ConfigurationValidationException) rootEx).getIssues().stream()
                .filter(issue -> LICENSE_CONFIG_KEY.equals(issue.key()))
                .map(ValidationIssue::message)
                .reduce((a, b) -> a + "; " + b)
                .orElse(null);
    }

    /**
     * Synchronously stops ignite node.
     */
    public void stop() throws ExecutionException, InterruptedException {
        stopAsync().get();
    }

    /**
     * Asynchronously stops ignite node.
     */
    public CompletableFuture<Void> stopAsync() {
        if (!stopGuard.compareAndSet(false, true)) {
            return stopFuture;
        }

        stopRequestedFuture.complete(null);

        ExecutorService lifecycleExecutor = stopExecutor();

        cmgMgr.markAsStopping();

        // TODO https://issues.apache.org/jira/browse/IGNITE-22570
        lifecycleManager.stopNode(new ComponentContext(lifecycleExecutor))
                // Moving to the common pool on purpose to close the stop pool and proceed user's code in the common pool.
                .whenCompleteAsync((res, ex) -> lifecycleExecutor.shutdownNow())
                .whenCompleteAsync(copyStateTo(stopFuture));

        return stopFuture;
    }

    private ExecutorService stopExecutor() {
        return Executors.newSingleThreadExecutor(
                IgniteThreadFactory.create(name, "stop", LOG, STORAGE_READ, STORAGE_WRITE)
        );
    }

    /** {@inheritDoc} */
    @Override
    public IgniteTables tables() {
        return publicTables;
    }

    @Override
    public IgniteStructures structures() {
        return igniteStructures;
    }

    @TestOnly
    public DisasterRecoveryManager disasterRecoveryManager() {
        return disasterRecoveryManager;
    }

    @Override
    public IgniteCaches caches() {
        return publicCaches;
    }

    @TestOnly
    public ReplicaService replicaService() {
        return replicaSvc;
    }

    @TestOnly
    public VaultManager vault() {
        return vaultMgr;
    }

    @TestOnly
    public ClusterStateStorage clusterStateStorage() {
        return clusterStateStorage;
    }

    @TestOnly
    public ClusterManagementGroupManager clusterManagementGroupManager() {
        return cmgMgr;
    }

    @TestOnly
    public QueryProcessor queryEngine() {
        return qryEngine;
    }

    @TestOnly
    public SystemViewManager systemViewManager() {
        return systemViewManager;
    }

    @TestOnly
    public MetaStorageManager metaStorageManager() {
        return metaStorageMgr;
    }

    @TestOnly
    public LicenseFeatureChecker licenseFeatureChecker() {
        return licenseFeatureChecker;
    }

    @TestOnly
    public FailureManager failureProcessor() {
        return failureManager;
    }

    @TestOnly
    public MetricManager metricManager() {
        return metricManager;
    }

    @TestOnly
    public TableManager distributedTableManager() {
        return tableSubsystem.tableManager();
    }

    @TestOnly
    public ConfigurationStorage clusterCfgStorage() {
        return cfgStorage;
    }

    /** {@inheritDoc} */
    @Override
    public IgniteTransactions transactions() {
        return publicTransactions;
    }

    private IgniteSql unsecuredSqlFacade() {
        return sql;
    }

    /** {@inheritDoc} */
    @Override
    public IgniteSql sql() {
        return publicSql;
    }

    /** {@inheritDoc} */
    @Override
    public String name() {
        return name;
    }

    /** {@inheritDoc} */
    @Override
    public IgniteCompute compute() {
        return publicCompute;
    }

    @Override
    public IgniteCatalog catalog() {
        return publicCatalog;
    }

    /** {@inheritDoc} */
    @Override
    public IgniteMl ml() {
        return publicMl;
    }

    @Override
    public IgniteCluster cluster() {
        return publicCluster;
    }

    private RollingUpgradeManager unsecuredRollingUpgradeManager() {
        return unsecuredRollingUpgradeManager;
    }

    /**
     * Creates the system zone, handing the creation to the rolling upgrade manager if the cluster is being upgraded: the catalog rejects
     * schema changes for the duration of an upgrade, and a node must still be able to join while one is running.
     *
     * @return Future that completes once the zone is present in the catalog, or once its creation has been postponed.
     */
    private CompletableFuture<Void> initSystemZone() {
        return CatalogUtils.initSystemZone(
                catalogManager,
                cmgMgr.metaStorageNodes().thenApply(Set::size),
                // The listener is called back right away if the upgrade has committed by the time it is registered.
                create -> unsecuredRollingUpgradeManager().registerUpgradeListener(version -> create.get())
        );
    }

    public Path workDir() {
        return workDir;
    }

    /**
     * Returns node configuration.
     */
    public ConfigurationRegistry nodeConfiguration() {
        return nodeConfigRegistry;
    }

    /**
     * Returns cluster configuration.
     */
    public ConfigurationRegistry clusterConfiguration() {
        return clusterConfigRegistry;
    }

    public HybridTimestampTracker observableTimeTracker() {
        return observableTimestampTracker;
    }

    /**
     * Returns the id of the current node.
     */
    // TODO: should be encapsulated in local properties, see https://issues.apache.org/jira/browse/IGNITE-15131
    public UUID id() {
        return clusterSvc.staticLocalNode().id();
    }

    /**
     * Returns the local HTTP address of REST endpoints.
     *
     * @return address or null if HTTP is not enabled.
     * @throws IgniteInternalException if the REST module is not started.
     */
    // TODO: should be encapsulated in local properties, see https://issues.apache.org/jira/browse/IGNITE-15131
    @Nullable
    public NetworkAddress restHttpAddress() {
        String host = restComponent.hostName();
        int port = restComponent.httpPort();
        if (port != -1) {
            return new NetworkAddress(host, port);
        } else {
            return null;
        }
    }

    /**
     * Returns the local HTTPS address of REST endpoints.
     *
     * @return address or null if HTTPS is not enabled.
     * @throws IgniteInternalException if the REST module is not started.
     */
    // TODO: should be encapsulated in local properties, see https://issues.apache.org/jira/browse/IGNITE-15131
    @Nullable
    public NetworkAddress restHttpsAddress() {
        String host = restComponent.hostName();
        int port = restComponent.httpsPort();
        if (port != -1) {
            return new NetworkAddress(host, port);
        } else {
            return null;
        }
    }

    /**
     * Returns the local address of the Thin Client.
     *
     * @throws IgniteInternalException if the Client module is not started.
     */
    // TODO: should be encapsulated in local properties, see https://issues.apache.org/jira/browse/IGNITE-15131
    public NetworkAddress clientAddress() {
        return NetworkAddress.from(clientHandlerModule.localAddress());
    }

    /**
     * Initializes the cluster that this node is present in.
     *
     * @param metaStorageNodeNames names of nodes that will host the Meta Storage.
     * @param cmgNodeNames names of nodes that will host the CMG.
     * @param clusterName Human-readable name of a cluster.
     * @param clusterConfiguration cluster configuration, that will be applied after init.
     * @param license License content.
     * @return Completable future which completes when the cluster is initialized.
     * @throws NodeStoppingException If node stopping intention was detected.
     */
    CompletableFuture<Void> initClusterAsync(
            Collection<String> metaStorageNodeNames,
            Collection<String> cmgNodeNames,
            String clusterName,
            String clusterConfiguration,
            String license
    ) throws NodeStoppingException {
        return cmgMgr.initClusterAsync(metaStorageNodeNames, cmgNodeNames, clusterName, clusterConfiguration, license);
    }

    /**
     * Checks if the local revision is {@code 0} and initializes the cluster configuration with the specified user-provided configuration
     * upon cluster initialization. If the local revision is not {@code 0}, does nothing.
     */
    private CompletableFuture<Void> initializeClusterConfiguration(ExecutorService startupExecutor) {
        return cfgStorage.localRevision()
                .thenComposeAsync(appliedRevision -> {
                    if (appliedRevision != 0) {
                        return nullCompletedFuture();
                    } else {
                        return cmgMgr.initialClusterConfigurationFuture()
                                .thenAcceptAsync(initialConfigHocon -> {
                                    if (initialConfigHocon == null) {
                                        return;
                                    }

                                    Config config = ConfigFactory.parseString(initialConfigHocon);
                                    ConfigurationSource hoconSource = HoconConverter.hoconSource(config.root());
                                    clusterConfigRegistry.initializeConfigurationWith(hoconSource);
                                }, startupExecutor);
                    }
                }, startupExecutor)
                .thenRunAsync(systemDisasterRecoveryManager::markInitConfigApplied, startupExecutor);
    }

    private CompletableFuture<?> recoverComponentsStateOnStart(ExecutorService startupExecutor, CompletableFuture<Void> startFuture) {
        encryptionConfigurationVault.saveCurrentEncryptionConfig();

        CompletableFuture<Void> startupRevisionUpdate = metaStorageMgr.notifyRevisionUpdateListenerOnStart();

        return CompletableFuture.allOf(startupRevisionUpdate, startFuture)
                .thenComposeAsync(unused -> {
                    // Deploy all registered watches because all components are ready and have registered their listeners.
                    return metaStorageMgr.deployWatches();
                }, startupExecutor);
    }

    /**
     * Returns a path to the partitions store directory. Creates a directory if it doesn't exist.
     *
     * @param storePath Storages path.
     * @return Partitions store path.
     */
    private static Path createPartitionsStoreDirectory(Path storePath) {
        try {
            Files.createDirectories(storePath);
        } catch (IOException e) {
            throw new IgniteInternalException("Failed to create directory for partitions storage: "
                    + e.getMessage(), e);
        }

        return storePath;
    }

    private SnapshotManager createSnapshotManager(
            NodeSnapshotConfiguration snapshotConfiguration,
            SchemaSyncService schemaSyncService,
            ReplicationConfiguration replicationConfiguration,
            DataEncryptionKeyManager dataEncryptionKeyManager,
            SystemLocalConfiguration systemLocalConfiguration,
            ClockService clockService
    ) {
        return new SnapshotManager(
                clusterSvc,
                metaStorageMgr,
                catalogManager,
                tableSubsystem.tableManager(),
                txManager,
                partitionReplicaLifecycleManager,
                distributionZoneManager,
                logicalTopologyService,
                schemaSyncService,
                placementDriverMgr.placementDriver(),
                replicaMgr,
                clock,
                snapshotFileSystemManager,
                snapshotConfiguration,
                replicationConfiguration,
                snapshotTombstoneManager,
                encryptionManager,
                dataEncryptionKeyManager,
                systemLocalConfiguration,
                clockService
        );
    }

    private void fireEvent(Event evt) {
        assert eventLog != null;

        eventLog.log(evt);
    }

    /**
     * Returns the handler of the SQL {@code EXECUTE} statement: submits the named job to any node, or to the node that holds the partition of the COLOCATE row, with a string argument and a string
     * result, through the same (secured, licensed) compute facade the public API uses.
     */
    private static ExecuteHandler computeExecuteHandler(IgniteCompute compute, Supplier<Collection<ClusterNode>> nodes) {
        return command -> {
            List<DeploymentUnit> units = command.units().stream()
                    .map(unit -> {
                        int sep = unit.lastIndexOf(':');

                        if (sep <= 0 || sep == unit.length() - 1) {
                            throw new IllegalArgumentException("Deployment unit must be 'name:version': " + unit);
                        }

                        return new DeploymentUnit(unit.substring(0, sep), unit.substring(sep + 1));
                    })
                    .collect(Collectors.toList());

            JobDescriptor<String, String> descriptor = JobDescriptor.<String, String>builder(command.jobClassName())
                    .units(units)
                    .resultClass(String.class)
                    .build();

            var colocation = command.colocation();

            JobTarget target = colocation == null
                    ? JobTarget.anyNode(nodes.get())
                    : JobTarget.colocated(colocation.table(), Tuple.create().set(colocation.keyColumn(), colocation.keyValue()));

            return compute.executeAsync(target, descriptor, command.args());
        };
    }

    /** Returns a {@link OperationKillHandler kill handler} for the compute job. */
    private static OperationKillHandler computeKillHandler(IgniteComputeInternal compute) {
        return new OperationKillHandler() {
            @Override
            public CompletableFuture<Boolean> cancelAsync(String operationId) {
                UUID jobId = UUID.fromString(operationId);

                return compute.cancelAsync(jobId)
                        .thenApply(res -> res != null ? res : Boolean.FALSE);
            }

            @Override
            public boolean local() {
                return false;
            }

            @Override
            public CancellableOperationType type() {
                return CancellableOperationType.COMPUTE;
            }
        };
    }

    /** Returns a {@link OperationKillHandler kill handler} for the transaction. */
    private static OperationKillHandler transactionKillHandler(TxManager txManager) {
        return new OperationKillHandler() {
            @Override
            public CompletableFuture<Boolean> cancelAsync(String operationId) {
                UUID transactionId = UUID.fromString(operationId);

                return txManager.kill(transactionId);
            }

            @Override
            public boolean local() {
                return true;
            }

            @Override
            public CancellableOperationType type() {
                return CancellableOperationType.TRANSACTION;
            }
        };
    }

    @TestOnly
    public Loza raftManager() {
        return raftMgr;
    }

    @TestOnly
    public RollingUpgradeManager securedRollingUpgradeManager() {
        return rollingUpgradeManager;
    }

    @TestOnly
    public InternalClusterNode node() {
        return clusterSvc.topologyService().localMember();
    }

    @TestOnly
    public DistributionZoneManager distributionZoneManager() {
        return distributionZoneManager;
    }

    @TestOnly
    public LogicalTopologyService logicalTopologyService() {
        return logicalTopologyService;
    }

    @TestOnly
    public IgniteDeployment deployment() {
        return deploymentManager;
    }

    @TestOnly
    public Rbac rbac() {
        return rbac;
    }

    @TestOnly
    public TableManager tableManager() {
        return tableSubsystem.tableManager();
    }

    public SnapshotTombstoneManager snapshotTombstoneManager() {
        return snapshotTombstoneManager;
    }

    @TestOnly
    public SnapshotManager snapshotManager() {
        return snapshotManager;
    }

    @TestOnly
    public SnapshotFileSystemManager snapshotFileSystemManager() {
        return snapshotFileSystemManager;
    }

    // TODO: IGNITE-18493 - remove/move this
    @TestOnly
    public void dropMessages(BiPredicate<@Nullable String, NetworkMessage> predicate) {
        ((DefaultMessagingService) clusterSvc.messagingService()).dropMessages(predicate);
    }

    // TODO: IGNITE-18493 - remove/move this
    @TestOnly
    @Nullable
    public BiPredicate<String, NetworkMessage> dropMessagesPredicate() {
        return ((DefaultMessagingService) clusterSvc.messagingService()).dropMessagesPredicate();
    }

    // TODO IGNITE-18493 - remove/move this
    @TestOnly
    public void sendFakeMessage(String recipientConsistentId, NetworkMessage msg) {
        clusterSvc.messagingService().send(recipientConsistentId, ChannelType.DEFAULT, msg);
    }

    // TODO: IGNITE-18493 - remove/move this
    @TestOnly
    public void stopDroppingMessages() {
        ((DefaultMessagingService) clusterSvc.messagingService()).stopDroppingMessages();
    }

    /** Returns the node's hybrid clock. */
    @TestOnly
    public HybridClock clock() {
        return clock;
    }

    @TestOnly
    public ClockService clockService() {
        return clockService;
    }

    @TestOnly
    public ComponentWorkingDir partitionsWorkDir() {
        return partitionsWorkDir;
    }

    @TestOnly
    public ComponentWorkingDir metastorageWorkDir() {
        return metastorageWorkDir;
    }

    @TestOnly
    public LogStorageManager partitionsLogStorageManager() {
        return partitionsLogStorageManager;
    }

    @TestOnly
    public LogStorageManager metastorageLogStorageManager() {
        return msLogStorageManager;
    }

    @TestOnly
    public LogStorageManager cmgLogStorageManager() {
        return cmgLogStorageManager;
    }

    /** Returns the node's transaction manager. */
    @TestOnly
    public TxManager txManager() {
        return txManager;
    }

    /** Returns the node's placement driver service. */
    @TestOnly
    public PlacementDriver placementDriver() {
        return placementDriverMgr.placementDriver();
    }

    /** Returns the node's catalog manager. */
    @TestOnly
    public CatalogManager catalogManager() {
        return catalogManager;
    }

    /** Returns the node's catalog compaction runner. */
    @TestOnly
    public CatalogCompactionRunner catalogCompactionRunner() {
        return catalogCompactionRunner;
    }

    /** Returns {@link NettyBootstrapFactory}. */
    @TestOnly
    public NettyBootstrapFactory nettyBootstrapFactory() {
        return nettyBootstrapFactory;
    }

    /** Returns cluster service (cluster network manager). */
    @TestOnly
    public ClusterService clusterService() {
        return clusterSvc;
    }

    @TestOnly
    public ClusterIdService clusterIdService() {
        return clusterIdService;
    }

    /** Returns resources registry. */
    @TestOnly
    public RemotelyTriggeredResourceRegistry resourcesRegistry() {
        return resourcesRegistry;
    }

    /** Returns low watermark. */
    @TestOnly
    public LowWatermarkImpl lowWatermark() {
        return lowWatermark;
    }

    /** Returns replicas manager. */
    @TestOnly
    public ReplicaManager replicaManager() {
        return replicaMgr;
    }

    /** Returns disaster recovery manager for system groups. */
    @TestOnly
    public SystemDisasterRecoveryManager systemDisasterRecoveryManager() {
        return systemDisasterRecoveryManager;
    }

    /** Catalog time that unfinished zone destructions still need. */
    private long zoneDestructionMinimumRequiredTime() {
        return partitionReplicaLifecycleManager.minimumRequiredTime();
    }

    @TestOnly
    public PartitionReplicaLifecycleManager partitionReplicaLifecycleManager() {
        return partitionReplicaLifecycleManager;
    }

    @TestOnly
    public TxStateRocksDbSharedStorage sharedTxStateStorage() {
        return sharedTxStateStorage;
    }

    @TestOnly
    public SchemaSafeTimeTrackerImpl schemaSafeTimeTracker() {
        return schemaSafeTimeTracker;
    }

    @TestOnly
    public PartitionCountCalculator partitionCountCalculator() {
        return partitionCountCalculatorWrapper;
    }

    @TestOnly
    public EncryptionManager encryptionManager() {
        return encryptionManager;
    }

    @TestOnly
    public DataStorageManager dataStorageManager() {
        return dataStorageMgr;
    }

    @TestOnly
    public EvictionManager evictionManager() {
        return evictionManager;
    }

    @TestOnly
    public GridLicenseManager licenseManager() {
        return licenseManager;
    }

    @TestOnly
    public CdcManager cdcManager() {
        return cdcManager;
    }

    @TestOnly
    public PitrManager pitrManager() {
        return pitrManager;
    }

    @TestOnly
    public void useStaticPartitionCountCalculator(int partitions) {
        partitionCountCalculatorWrapper.setPartitionCountCalculator(PartitionCountCalculator.staticPartitionCountCalculator(partitions));
    }

    /** Triggers dumping node components state. This method is used for debugging purposes only. */
    @TestOnly
    public void dumpClusterState() {
        IgniteStringBuilder sb = new IgniteStringBuilder()
                .app("Dumping cluster state for node ").app(node().name()).app(":")
                .nl();

        lifecycleManager.dumpState(sb, "");

        LOG.info(sb.toString());
    }

    @TestOnly
    public SnapshotBufferManager snapshotBufferManager() {
        return snapshotBufferManager;
    }

    @TestOnly
    public VolatileLogStorageManagerCreator volatileLogStorageManagerCreator() {
        return volatileLogStorageManagerCreator;
    }

    /**
     * Converts the entire configuration from the registry to a HOCON string without spaces, comments and quotes. For example,
     * "ignite{clientConnector{connectTimeoutMillis=5000,idleTimeoutMillis=0}}".
     */
    private static String convertToHoconString(ConfigurationRegistry configRegistry) {
        return HoconConverter.represent(configRegistry.superRoot(), List.of()).render(ConfigRenderOptions.concise().setJson(false));
    }
}
