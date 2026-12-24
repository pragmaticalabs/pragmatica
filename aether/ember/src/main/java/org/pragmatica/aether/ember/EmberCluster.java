// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.config.ConfigSource;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.aether.controller.ControllerConfig;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.invoke.ObservabilityConfig;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProviderDefaults;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.ParticipationMarker;
import org.pragmatica.consensus.rabia.ProtocolConfig;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.aether.config.ApiVersioningDetection;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.BackupConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.config.SecurityMode;
import org.pragmatica.aether.config.RepositoryType;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.config.StreamingConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.concurrent.CancellableTask;
import org.pragmatica.aether.http.HttpRoutePublisher;
import org.pragmatica.aether.http.RouteTable;
import org.pragmatica.aether.slice.SliceActionConfig;
import org.pragmatica.consensus.topology.BackoffConfig;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.CertificateProvider;
import org.pragmatica.net.tcp.security.SelfSignedCertificateProvider;
import org.pragmatica.storage.EncryptionError;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;


@Contract
@SuppressWarnings("JBCT-RET-03")
public final class EmberCluster {
    private static final Logger log = LoggerFactory.getLogger(EmberCluster.class);
    public static final int DEFAULT_BASE_PORT = 6000;
    public static final int DEFAULT_BASE_MGMT_PORT = 6100;
    public static final int DEFAULT_BASE_APP_HTTP_PORT = 8070;
    /// #4216, C-D6-1.am4: the exit code [#exitCodeOf] reports for a node fail-stopped on a terminal DHT marker refusal,
    /// the code `Main#exitWithError` exits a process with (`System.exit(1)`).
    static final int MAIN_EXIT_WITH_ERROR = 1;
    /// #4232: slack on top of the node's own stop budget, for the hop onto the stop thread and the stop's synchronous prologue.
    static final TimeSpan NODE_STOP_MARGIN = TimeSpan.timeSpan(5).seconds();

    /// The per-node stop bound, DERIVED from the node's declared worst-case stop ([AetherNode#STOP_BUDGET]) plus a fixed margin, so a stop that
    /// stays inside its own bounds never outlives Ember's (#4232: a literal 10 s sat below the stop's own 10 s backup flush bound alone).
    static final TimeSpan NODE_TIMEOUT = TimeSpan.timeSpan(AetherNode.STOP_BUDGET.millis() + NODE_STOP_MARGIN.millis()).millis();

    private static final long ROLLING_RESTART_DELAY_MS = 5_000;
    /// #727 review B1 — the two values [#observedState] can produce, both read from the node.
    /// "active" is short for consensus-active ([AetherNode#isReady]), not a general health verdict.
    public static final String STATE_ACTIVE = "active";
    public static final String STATE_INACTIVE = "inactive";

    private final Map<String, AetherNode> nodes = new ConcurrentHashMap<>();
    /// TEST SEAM (#509 probe) — nodes CREATED by [#start] with the full configured topology but whose
    /// `start()` was DEFERRED, keyed by their stable node id. Held instances keep their identity, port
    /// and slot, so [#startHeldBackNodes] brings the SAME node up later. They are deliberately absent
    /// from [#nodes] while held: `nodes` is the RUNNING-node registry every accessor reads
    /// ([#currentLeader], [#allNodes]), and an unstarted entry there would
    /// let a leader lookup answer from a node that has no consensus state. Empty in every production
    /// and existing-test path (plain [#start] holds nothing back).
    private final Map<String, AetherNode> heldBackNodes = new ConcurrentHashMap<>();
    /// The held-back ids whose `start()` is running. The node stays in [#heldBackNodes] until that start settles, so a teardown
    /// meanwhile still finds it and stops it (#3923).
    private final Set<String> startingHeldBack = ConcurrentHashMap.newKeySet();
    /// Initial node ids left out of the genesis roster: the ones [#start] holds back.
    private volatile Set<String> genesisExcluded = Set.of();
    private final Map<String, NodeInfo> nodeInfos = new ConcurrentHashMap<>();
    /// Immutable provider identity. Initial/manual nodes use the harness prefix as cluster name,
    /// their explicit source (or default), and configured role. Provider-created nodes retain the
    /// exact ProvisionContext identity. Tags survive restart and disappear with the instance.
    private final Map<String, Map<String, String>> instanceTags = new ConcurrentHashMap<>();
    private final AtomicInteger nodeCounter = new AtomicInteger(0);
    /// TEST SEAM (#1543 F) — the `NodeInfo.LABEL_VERSION` every node booted from now on advertises ("" = none, as before).
    /// Production stamps it from the binary (`Main.collectNodeLabels`); every in-JVM node runs the same build, so an upgrade
    /// test sets it to the OLD label before `start` and to the TARGET label before the run, and the nodes the run provisions
    /// then carry the new one. Harness-scoped.
    private volatile String versionLabel = "";
    /// TEST SEAM (#2981 step 6) — the `NodeInfo.LABEL_WIRE_GENERATION` every node booted from now on advertises ("" = none: the
    /// consensus layer stamps this binary's generation). Lets one in-JVM build boot an OLDER generation, so a test can show a later
    /// node refusing to join it. Harness-scoped.
    private volatile String wireGenerationLabel = "";
    private final Queue<Integer> availableSlots = new ConcurrentLinkedQueue<>();
    private final Map<String, Integer> slotsByNodeId = new ConcurrentHashMap<>();
    /// Slot each node last ran on, retained after the node is killed — lets [#relaunchNode] start a
    /// new process at the SAME address as the killed one.
    private final Map<String, Integer> lastSlotByNodeId = new ConcurrentHashMap<>();
    /// Exit code each node exited with (see [#exitCodeOf]); the latest exit wins for a reused NodeId.
    private final Map<String, Integer> exitCodes = new ConcurrentHashMap<>();
    /// TimeoutsConfig each node was created with (see [#timeoutsOf]); the latest creation wins for a reused NodeId.
    private final Map<String, TimeoutsConfig> timeoutsByNodeId = new ConcurrentHashMap<>();

    /// #3173/#3174, #3923: the stop of every node whose stop has begun and has not SUCCEEDED, by node identity. A stop that expired its
    /// bound is still running (QUIC port bound) and one that failed left its node running, so both stay here and [#stop] answers for them.
    /// One rule ties it to the registry ([#nodes] and [#heldBackNodes]): a node is recorded here BEFORE it leaves the registry, so a node
    /// that may be running is always in one of the two. [#forget] and [#register] are the only ways out of the registry.
    private final Map<AetherNode, Promise<Unit>> stops = Collections.synchronizedMap(new IdentityHashMap<>());

    /// The per-node stop bound of this cluster: [#NODE_TIMEOUT], unless a test shortens it ([#nodeTimeoutForTest]).
    private volatile TimeSpan nodeTimeout = NODE_TIMEOUT;

    /// What constructs a node: the product's factory, unless a test replaces it ([#nodeFactoryForTest]).
    private volatile Functions.Fn2<Result<AetherNode>, AetherNodeConfig, IntConsumer> nodeFactory = AetherNode::aetherNode;

    private static final String CLUSTER_START = "cluster start";

    /// #3923: the constructions running right now, from before a node is constructed until it is registered and its start is submitted. The
    /// key is the id of the node being added, or [#CLUSTER_START]. [#stop] awaits them, because such a node is in no registry yet.
    private final Map<String, Promise<Unit>> additions = new ConcurrentHashMap<>();
    /// #3923: whether nodes may be constructed. [#stop] closes it and only a later [#start] opens it again ([#whileAdmitted]).
    private final AtomicReference<Admission> admission = new AtomicReference<>(Admission.admission());

    /// `open` is false from the moment a stop begins; `stopsRunning` keeps a start from opening it while any stop has not ended.
    private record Admission(boolean open, int stopsRunning) {
        static Admission admission() {
            return new Admission(true, 0);
        }

        Admission stopBegun() {
            return new Admission(false, stopsRunning + 1);
        }

        Admission stopEnded() {
            return new Admission(false, stopsRunning - 1);
        }

        Admission startRequested() {
            return new Admission(stopsRunning == 0, stopsRunning);
        }
    }

    /// #3791: the failure of [#killNode] for a stop that did not complete: it outlasted `bound` (the node may still be running,
    /// its ports bound) or it failed. `origin` is the stop's own failure, the timeout's for an expiry.
    private record NodeNotStopped(String nodeId, TimeSpan bound, Cause origin) implements Cause.Wrapped {
        static NodeNotStopped nodeNotStopped(String nodeId, TimeSpan bound, Cause origin) {
            return new NodeNotStopped(nodeId, bound, origin);
        }

        @Override
        public String message() {
            return "Node " + nodeId + " not stopped within " + bound + " (it may still be running): " + origin.message();
        }
    }

    private final int initialClusterSize;
    private final Set<String> localWorkerAdmissions = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<String> localCoreAdmissions = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final int basePort;
    private final int baseMgmtPort;
    private final int baseAppHttpPort;
    private final String nodeIdPrefix;
    private final AtomicBoolean rollingRestartActive = new AtomicBoolean(false);
    private final ScheduledExecutorService rollingRestartExecutor = Executors.newSingleThreadScheduledExecutor();
    private final CancellableTask rollingRestartTask = CancellableTask.cancellableTask();
    private final Random random = new Random();
    private long lastTotalInvocations = 0;
    private long lastTotalSuccess = 0;
    private double emaRps = 0.0;
    private double emaSuccessRate = 1.0;
    private double emaAvgLatencyMs = 0.0;

    private static final double EMA_ALPHA = 0.2;

    private final int targetClusterSize;
    private int additionalNodeSlots;
    /// Port distance between consecutive slots; 1 unless a measurement run needs more than 100 slots (see [#withPortStride]).
    private int portStride = 1;
    private final Option<ConfigurationProvider> configProvider;
    private final ObservabilityConfig observability;

    /// The literal `MemberDescriptor.isCoreRole` tests against — anything else, including blank,
    /// classifies as CORE. Duplicated here because that constant is private to the FSM module; if it
    /// ever moves, `EmberAddNodeRoleLabelTest` fails rather than this drifting silently.
    private static final String WORKER_ROLE = "worker";

    private final int coreMax;

    /// TEST SEAM (#336 probe) — decorator applied to the base [EmberComputeProvider] before the
    /// shared [EnvironmentIntegration] is built. Defaults to identity (production behaviour
    /// unchanged). A test installs a fault-injecting wrapper via [#withComputeProviderDecorator]
    /// BEFORE [#start] so the leader's CTM `provisionReplacement` path exercises the wrapper. The
    /// integration is built lazily (first node creation) so the decorator set after construction
    /// but before start is honoured.
    private final AtomicReference<Functions.Fn1<ComputeProvider, ComputeProvider>> computeProviderDecorator = new AtomicReference<>(provider -> provider);

    private final AtomicReference<EnvironmentIntegration> emberEnvironmentRef = new AtomicReference<>();

    /// TEST SEAM (#198 §7) — cluster-level API-version detection mode applied to every node's
    /// [AppHttpConfig]. Defaults to PATH (production behaviour). A test sets HEADER via
    /// [#withApiVersioningDetection] BEFORE [#start] to deploy a slice in header mode.
    private final AtomicReference<ApiVersioningDetection> apiVersioningDetection = new AtomicReference<>(ApiVersioningDetection.PATH);

    private final AtomicReference<String> apiVersionHeaderName = new AtomicReference<>(AppHttpConfig.DEFAULT_API_VERSION_HEADER);

    /// Cluster-level app-HTTP security applied to every node's [AppHttpConfig]. Defaults to
    /// [SecurityMode#NONE] with no keys, which is what an in-JVM harness wants: `securityEnabled()` is
    /// false, so the app-HTTP plane installs `denyUnlessPublicValidator` and only Public routes answer there; the management plane is fully open (#1121).
    ///
    /// This is the harness's EXPLICIT opt-out (#665): the bare `AppHttpConfig` builders default to
    /// `API_KEY`, so an Ember node that should answer unauthenticated must say NONE here, and the mode
    /// is passed to the full factory by name below rather than inherited from a convenience default.
    ///
    /// Forge sets these from the sibling `aether.toml`'s `[app-http]` via [#withAppHttpSecurity] BEFORE
    /// [#start]. Without that seam a Forge cluster could not authenticate ANY caller — NONE with an
    /// empty key map means an application declaring `role:admin` or `authenticated` routes has every
    /// one of them refused with no credential able to satisfy them, and no config or environment path
    /// could reach the node. That made Aether's own local simulator unable to demonstrate the
    /// access-control model applications are expected to declare.
    private final AtomicReference<SecurityMode> appHttpSecurityMode = new AtomicReference<>(SecurityMode.NONE);

    private final AtomicReference<Option<SecurityMode>> managementSecurityMode = new AtomicReference<>(Option.empty());

    private final AtomicReference<Map<String, ApiKeyEntry>> appHttpApiKeys = new AtomicReference<>(Map.of());

    /// The `[app-http]` JWT verification settings every node gets (#2983); empty unless [#withAppHttpSecurity] supplies them.
    private final AtomicReference<Option<JwtConfig>> appHttpJwtConfig = new AtomicReference<>(Option.empty());

    /// TEST SEAM (streaming A-WAL) — opt-in writable, restart-stable per-node data dir. Defaults to
    /// [Option#none] (production + existing tests: nodes get an UNCREATABLE storage root, see
    /// [#unwritableStorageBaseDir] → disk tier and WAL off, streaming non-crash-durable). A test sets a
    /// writable base dir (e.g. a JUnit `@TempDir`) via [#withDataBaseDir] BEFORE [#start] to turn the
    /// disk tier and the per-partition stream WAL on; see [#perNodeStorageConfig].
    private final AtomicReference<Option<Path>> dataBaseDir = new AtomicReference<>(Option.none());
    /// Opt-in restart-stable consensus state for recovery tests; retained across stop/start.
    private final AtomicReference<Option<KvBackup>> kvBackup = new AtomicReference<>(Option.none());
    private volatile Set<String> kvBackupOff = Set.of();
    /// #1212 — where this instance's nodes keep their durable first-boot markers when the test did
    /// not opt into [#withDataBaseDir]. Created ONCE per `EmberCluster` instance and deliberately
    /// NOT cleaned by [#stop], because that is exactly what gives the marker its meaning here:
    /// `stop()` followed by `start()` rebuilds every node through [#createNode] under the same node
    /// ids, and those rebuilt nodes must read `PARTICIPATED` rather than re-asserting newness. A
    /// fresh `EmberCluster` — a new test — gets a fresh dir and therefore genuinely new nodes.
    /// Harness-scoped; production nodes get their marker from the deployment path instead.
    ///
    /// Created LAZILY, by the first node that needs it (#3021): [#withHarnessTempRoot] runs after construction, so an eager
    /// creation would already have put a directory in `java.io.tmpdir` that the seam can no longer redirect.
    private Option<Path> participationMarkerBaseDir = Option.none();
    /// #3021 — where this cluster's harness temp dirs (participation marker, unwritable storage root) are created
    /// instead of `java.io.tmpdir`; [Option#none] (the default) keeps today's location. See [#withHarnessTempRoot].
    private final AtomicReference<Option<Path>> harnessTempRoot = new AtomicReference<>(Option.none());
    /// #3021 — the repositories every node resolves slices from; defaults to `[Local]`. See [#withSliceRepositories].
    private final AtomicReference<SliceConfig> sliceConfig = new AtomicReference<>(SliceConfig.sliceConfig());

    /// #3021 — a test-supplied config source layered into every node's provider; see [#withConfigSource].
    private final AtomicReference<Option<ConfigSource>> testConfigSource = new AtomicReference<>(Option.none());

    /// #3021 probe 2 — see [#withRoutePublicationHeld]; off by default.
    private final AtomicBoolean routePublicationHeld = new AtomicBoolean(false);

    /// #1276 — the storage root for nodes when the test did not opt into [#withDataBaseDir]: a path
    /// under a regular FILE in a per-instance temp dir, so no directory can ever be created beneath it,
    /// not even by root. Before this, those nodes got an empty `storageConfig` and resolved the
    /// production default `/data/aether/...`. That degraded to memory + DHT only where `/data` is not
    /// writable. On a host where it IS writable, every cluster on the machine shared one storage
    /// directory across runs, trees and branches. This keeps the degraded behaviour on every host.
    ///
    /// Created lazily, by the first node built without a data dir, and deleted by [#stop] and by a failed
    /// start (both registry clears release it). It holds no
    /// state (nothing can be written beneath it), so a `stop()` → `start()` restart simply gets a fresh
    /// one. [Option#none] until first use and after `stop()`.
    private final AtomicReference<Option<Path>> unwritableStorageBaseDir = new AtomicReference<>(Option.none());

    /// #491 pinned convergence variant — when set (via [#withRaisedSwimTimeouts]) every node is created
    /// with raised SWIM / transport / membership timeouts so a single graceful owner-kill does not trip
    /// the transient QuorumLost→PASSIVE false-removal cascade that falsely marks LIVE survivors DEAD.
    private final AtomicBoolean raisedSwimTimeouts = new AtomicBoolean(false);

    /// The `communityAbsence` window every node created FROM NOW ON is configured with, in place of the default (#1840).
    /// [Option#none] keeps the default. Nodes already started keep theirs.
    private final AtomicReference<Option<TimeSpan>> communityAbsence = new AtomicReference<>(Option.none());

    /// The `timeouts.deployment.reconciliationInterval` every node created FROM NOW ON is configured with, in place of the default
    /// (#3243). Both engines read this one setting: legacy through `ClusterDeploymentManager`'s tick, FSM2 through `Timing.withTick`.
    /// [Option#none] keeps the default. Nodes already started keep theirs.
    private final AtomicReference<Option<TimeSpan>> reconciliationInterval = new AtomicReference<>(Option.none());

    /// The `coreAbsence` window (the worker-side fence) every node created FROM NOW ON is configured with, in place of the
    /// default. [Option#none] keeps the default. Nodes already started keep theirs.
    private final AtomicReference<Option<TimeSpan>> coreAbsence = new AtomicReference<>(Option.none());
    /// The `timeouts.cluster.pingInterval` (the leader's ClusterSync ping period) every node created FROM NOW ON is configured
    /// with, in place of the default (#4251). [Option#none] keeps the default. Nodes already started keep theirs.
    private final AtomicReference<Option<TimeSpan>> pingInterval = new AtomicReference<>(Option.none());

    /// The `[streaming]` section every node is created with. Defaults to [StreamingConfig#streamingConfig()];
    /// [#withStreamingConfig] overrides it (e.g. `reshuffle_concurrency = 1` to make a partition's
    /// materialization queue behind another).
    private final AtomicReference<StreamingConfig> streamingConfig = new AtomicReference<>(StreamingConfig.streamingConfig());

    /// The DHT replication every node is created with. FULL by default — every node holds everything, which is
    /// what the harness has always run — so an Ember green says NOTHING about placement-dependent DHT behaviour;
    /// [#withDhtReplication] runs the production shape instead (#1777: a non-FULL DHT resolves its factors from
    /// committed state, and a worker from its projection).
    private final AtomicReference<DHTConfig> dhtReplication = new AtomicReference<>(DHTConfig.FULL);
    /// #715 — this instance's own cluster QUIC/SWIM identity secret. Defaults to a fresh
    /// `SecureRandom` value so distinct `EmberCluster` instances never share cluster identity and
    /// cannot admit each other's nodes; [#withClusterSecret] is the only sanctioned override.
    /// Exposed to tests via [#currentClusterSecret].
    private final AtomicReference<byte[]> clusterSecret = new AtomicReference<>(generateClusterSecret());
    /// The engine the global selector names ([EngineSelector], `-Daether.deployment.engine`): read once per cluster. A value that names no
    /// engine refuses [#start] instead of running the default.
    private final Result<DeploymentEngine> selectedEngine = EngineSelector.fromSystemProperty();

    /// The deployment engine every node of this cluster is constructed with (phase-3 design 8.2): the selector's engine (FSM2 when the
    /// property is absent) unless a test says otherwise. The committed engine marker, minted by the first leader, then makes the choice
    /// cluster-wide.
    private final AtomicReference<DeploymentEngine> deploymentEngine = new AtomicReference<>(selectedEngine.or(DeploymentEngine.FSM2));

    /// Per-node engine overrides (phase-3 design 8.2, W-29's misconfigured-newcomer arms), by NodeId; a node absent here takes [#deploymentEngine].
    private final Map<String, DeploymentEngine> nodeEngines = new ConcurrentHashMap<>();
    /// [#withSubmissionClock]: the submission clocks of the nodes that do not use the system clock.
    private final Map<String, LongSupplier> submissionClocks = new ConcurrentHashMap<>();
    /// Per-node `[streaming]` overrides (#2923), keyed by node id; a node without an entry uses [#streamingConfig].
    private final Map<String, StreamingConfig> nodeStreamingConfigs = new ConcurrentHashMap<>();

    /// #715 — the [AetherNodeConfig] object actually passed to the most recently constructed node's
    /// constructor. Captured from the real `config` value itself, never mirrored independently at
    /// construction time, so [#wiredCertificateProvider] and [#wiredQuicTls] can never drift from
    /// what a node was truly wired with.
    private final AtomicReference<Option<AetherNodeConfig>> lastNodeConfig = new AtomicReference<>(Option.empty());

    /// #727 review B2 — the cluster state as it was when a start failed, retained past the teardown
    /// that empties [#nodes], [#nodeInfos] and [#slotsByNodeId].
    ///
    /// Both start-failure paths ([#abortStart] and [#handleStartResults]) end in
    /// `clearClusterStateOnFailure` BEFORE the failure reaches the caller, so a caller that reports
    /// `status()` on a start failure reads an emptied registry and prints `leader=none` with no node
    /// lines — empty on exactly the failures the report exists for. The snapshot is taken before the
    /// stops begin and the first capture of a start attempt wins, because the two paths can both run
    /// (whichever settles the outcome first) and the earlier observation is the one taken closest to
    /// the failure. Reset at the head of every [#start] so a retry cannot report its predecessor's
    /// state as its own.
    private final AtomicReference<StartFailure> lastStartFailure = new AtomicReference<>();

    private static byte[] generateClusterSecret() {
        var secret = new byte[32];

        new SecureRandom().nextBytes(secret);

        return secret;
    }

    private final class EmberComputeProvider implements ComputeProvider {
        @Override
        public ProviderDefaults providerDefaults() {
            return ProviderDefaults.providerDefaults("in-jvm", "", "", "", Option.none(), false);
        }

        /// Provisioned roles are explicit node configuration. An omitted provider role defaults
        /// to core, matching provider tags; unknown explicit roles remain unknown and inadmissible.
        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return request.context()
                          .nodeId()
                          .map(id -> NodeId.nodeId(id)
                                           .async()
                                           .flatMap(node -> addProvisionedNode(node,
                                                                               provisionLabels(request.context()))))
                          .or(() -> addNode(provisionLabels(request.context())))
                          .map(node -> stampAndDescribe(request.context(),
                                                        node.id()));
        }

        /// #694: the tag map is built from the provisioning context AT PROVISION TIME and stored per
        /// node, because [#toInstanceInfo] is also reached from [#listInstances]/[#instanceStatus],
        /// which hold no request. Without the stamp every in-JVM instance carried an EMPTY tag map, an
        /// instance with no tags matches no non-empty selector, and the CTM's worker reconcile — which
        /// lists ACTUAL inventory through the `aether-cluster`/`aether-source`/`aether-role` selector —
        /// read `actual = 0` forever: re-provisioning every pass, never able to see a scale-down
        /// victim, and pointing the next investigation at the CTM instead of this harness (the #590
        /// role-label infidelity one layer up).
        private InstanceInfo stampAndDescribe(ProvisionContext context, String nodeIdStr) {
            instanceTags.put(nodeIdStr, provisionTags(context, nodeIdStr));

            return toInstanceInfo(nodeIdStr);
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            return killNode(instanceId.value());
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            var infos = nodes.keySet().stream().map(this::toInstanceInfo).toList();

            return Promise.success(infos);
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return Option.option(nodes.get(instanceId.value()))
                         .map(_ -> toInstanceInfo(instanceId.value()))
                         .async(EnvironmentError.instanceNotFound(instanceId));
        }

        private InstanceInfo toInstanceInfo(String nodeIdStr) {
            var addresses = Option.option(nodeInfos.get(nodeIdStr))
                                  .map(info -> List.of("localhost:" + info.address().port()))
                                  .or(List.of());

            return new InstanceInfo(new InstanceId(nodeIdStr),
                                    InstanceStatus.RUNNING,
                                    addresses,
                                    InstanceType.ON_DEMAND,
                                    Option.option(instanceTags.get(nodeIdStr)).or(Map.of()),
                                    Option.some(nodeIdStr),
                                    org.pragmatica.lang.Option.none());
        }

        /// Mirrors `HetznerComputeProvider.labelsFor`, the reference native stamping: the three
        /// selector keys the CTM's worker-reconcile filter is built from, with the blank role
        /// defaulting to `core` exactly as the Hetzner provider defaults it, plus the
        /// provider-agnostic dotted `aether.node-id` upper layers (`NodeLifecycleManager.NODE_ID_TAG`)
        /// select by — Ember has no native key charset, so no dotted-to-hyphenated translation
        /// applies. One deliberate divergence, recorded rather than hidden: an ABSENT cluster name
        /// stamps the empty string where every cloud provider refuses to create the VM outright
        /// (RFC-0017 C2) — the CTM's selector renders an unresolvable name as the same empty string,
        /// so the round-trip holds, and refusing here would be a behavior change to every existing
        /// harness consumer that provisions without a cluster name.
        private static Map<String, String> provisionTags(ProvisionContext context, String nodeIdStr) {
            return Map.of("aether-cluster",
                          context.clusterName().map(ClusterName::value).or(""),
                          "aether-role",
                          context.role().isEmpty()
                          ? "core"
                          : context.role(),
                          "aether-source",
                          context.sourceName().value(),
                          "aether.node-id",
                          nodeIdStr);
        }
    }

    private EmberCluster(int initialClusterSize,
                         int basePort,
                         int baseMgmtPort,
                         int baseAppHttpPort,
                         String nodeIdPrefix,
                         Option<ConfigurationProvider> configProvider,
                         ObservabilityConfig observability,
                         int coreMax) {
        this.initialClusterSize = initialClusterSize;
        this.basePort = basePort;
        this.baseMgmtPort = baseMgmtPort;
        this.baseAppHttpPort = baseAppHttpPort;
        this.nodeIdPrefix = nodeIdPrefix;
        this.targetClusterSize = initialClusterSize;
        this.configProvider = configProvider;
        this.observability = observability;
        this.coreMax = coreMax;
    }

    /// TEST SEAM (#336 probe) — install a decorator that wraps the base [EmberComputeProvider]
    /// used by EVERY node in this cluster. MUST be called before [#start] (the shared
    /// [EnvironmentIntegration] is built lazily on first node creation and then frozen). Used by
    /// the provisioning-recovery probe to inject a transient burst of `provision` failures that
    /// trips the CTM #148 circuit breaker, then delegate to the real provider so recovery can be
    /// observed. Production paths never call this (decorator stays identity).
    public void withComputeProviderDecorator(Functions.Fn1<ComputeProvider, ComputeProvider> decorator) {
        computeProviderDecorator.set(decorator);
    }

    /// TEST SEAM (#198 §7) — select the cluster-level API-version detection mode for every node.
    /// MUST be called before [#start]. Deploys the same compiled slice in header mode (versions
    /// share a bare path, selected from the `headerName` request header) instead of path mode.
    ///
    /// @param detection  the API-version detection mode
    /// @param headerName the version header name (header mode)
    @Contract
    public void withApiVersioningDetection(ApiVersioningDetection detection, String headerName) {
        apiVersioningDetection.set(detection);
        apiVersionHeaderName.set(headerName);
    }

    /// Set the app-HTTP security mode and API keys for EVERY node in this cluster. MUST be called
    /// before [#start]. Forge calls this from the sibling `aether.toml`'s `[app-http]` section, the
    /// same file [#withApiVersioningDetection] is fed from.
    ///
    /// Passing [SecurityMode#NONE] keeps the prior behaviour exactly (deny-unless-public), so callers
    /// that never invoke this are byte-for-byte unchanged.
    @Contract
    public void withAppHttpSecurity(SecurityMode securityMode, Map<String, ApiKeyEntry> apiKeys) {
        withAppHttpSecurity(securityMode, apiKeys, Option.empty());
    }

    /// As [#withAppHttpSecurity(SecurityMode, Map)], also handing every node the `[app-http]` JWT config (#2983), so
    /// `security_mode = "jwt"` verifies tokens exactly as it does on a production node. Without it the nodes would run JWT
    /// mode with no verifier and refuse every non-public route.
    @Contract
    public void withAppHttpSecurity(SecurityMode securityMode,
                                    Map<String, ApiKeyEntry> apiKeys,
                                    Option<JwtConfig> jwtConfig) {
        appHttpSecurityMode.set(securityMode);
        appHttpApiKeys.set(Map.copyOf(apiKeys));
        appHttpJwtConfig.set(jwtConfig);
    }

    /// Give the Management API of EVERY node in this cluster its own security mode (#962), as `[management]
    /// security_mode` does on a production node. `Option.empty()` (the default) inherits the app-HTTP mode. MUST be
    /// called before [#start]. Forge feeds it from the sibling `aether.toml`.
    @Contract
    public void withManagementSecurityMode(Option<SecurityMode> mode) {
        managementSecurityMode.set(mode);
    }

    /// The `[app-http]` section every node of this cluster gets, with the management plane's own mode (#962).
    public AppHttpConfig appHttpConfigFor(int appHttpPort) {
        return AppHttpConfig.appHttpConfig(true,
                                           appHttpPort,
                                           appHttpApiKeys.get(),
                                           AppHttpConfig.DEFAULT_MAX_REQUEST_SIZE,
                                           appHttpSecurityMode.get(),
                                           appHttpJwtConfig.get(),
                                           HttpProtocol.H1,
                                           apiVersioningDetection.get(),
                                           apiVersionHeaderName.get())
                            .unwrap()
                            .withManagementSecurityMode(managementSecurityMode.get());
    }

    /// TEST SEAM (streaming A-WAL) — set the writable, restart-stable base data dir for EVERY node in
    /// this cluster (opt-in). MUST be called before [#start]. Each node then gets a `storageConfig`
    /// `artifacts` [StorageConfig] keyed by its STABLE node id, so a `stop()`→`start()` restart reuses
    /// the same dir and the stream WAL/segments survive. Production node paths never call this (without it
    /// each node gets an uncreatable storage root, #1276 → WAL off); Forge — a local
    /// dev simulator, not a production path — calls it at startup (`ForgeServer.applyForgeDataDir`) to
    /// home node data under the dir `ForgeDataDir` resolves for the run, which since #718 is scoped to
    /// the project owning the `--config` file rather than being machine-wide. See [#perNodeStorageConfig].
    ///
    /// @param baseDir writable base dir (e.g. a JUnit `@TempDir`) under which each node gets `<baseDir>/<nodeId>`
    @Contract
    public void withDataBaseDir(Path baseDir) {
        dataBaseDir.set(Option.option(baseDir));
    }

    /// TEST SEAM (#1532/#1533) — enable the change-triggered KV backup on every node created from now on:
    /// node N backs up into `<baseDir>/<nodeId>` and pushes to `remote`, which every node shares (a bare
    /// repository path or URL), and a cold restart applies `restore`. Consensus itself runs in memory
    /// (owner ruling, session 28), so the backup is the only thing a whole-cluster restart restores from.
    /// Call again before a restart to change the restore mode.
    @Contract
    public Unit withKvBackup(Path baseDir, String remote, BackupConfig.RestoreMode restore) {
        kvBackup.set(Option.some(new KvBackup(baseDir, remote, restore)));

        return Unit.unit();
    }

    private record KvBackup(Path baseDir, String remote, BackupConfig.RestoreMode restore) {}

    /// TEST SEAM (#3525 L2) — the nodes named here run with `[backup]` OFF whatever [#withKvBackup] says: the one-node-disagrees core
    /// the cluster's label agreement must refuse. Applies to nodes created from now on; empty (the default) = every node follows
    /// [#withKvBackup]. Harness-scoped.
    @Contract
    public Unit withoutKvBackupOn(Set<String> nodeIds) {
        kvBackupOff = Set.copyOf(nodeIds);

        return Unit.unit();
    }

    private Option<BackupConfig> kvBackupConfig(NodeId nodeId) {
        return kvBackup.get()
                       .filter(_ -> !kvBackupOff.contains(nodeId.id()))
                       .map(backup -> BackupConfig.backupConfig(true,
                                                                backup.baseDir().resolve(nodeId.id()).toString(),
                                                                backup.remote(),
                                                                backup.restore()));
    }

    /// TEST SEAM (#491 pinned convergence variant) — raise the SWIM suspect timeout, the transport
    /// hello timeout, and the membership split timeout for EVERY node in this cluster so a single
    /// graceful owner-kill does not trip the transient QuorumLost→PASSIVE window's false-removal
    /// cascade (LIVE survivors evicted as stale links → SWIM-DEAD-stuck → quorum-loss self-fence).
    /// MUST be called before [#start]. The killed owner still departs via graceful SWIM leave
    /// (`handlePeerLeft`), NOT suspect-timeout, so raising these does NOT slow the real failover — it
    /// only keeps LIVE survivors from being falsely evicted/FAULTY during the transient. Harness-scoped
    /// (Ember is the in-JVM test harness, not shipped runtime); production paths never call this.
    @Contract
    public void withRaisedSwimTimeouts() {
        raisedSwimTimeouts.set(true);
    }

    /// TEST SEAM (#1840) — the `communityAbsence` window of every node created after this call, so a test can make a
    /// worker's held-announce overdue bound shorter than its normal assignment time. Nodes already started keep
    /// their window. Harness-scoped; production paths never call this.
    @Contract
    public void withCommunityAbsenceForNewNodes(TimeSpan window) {
        communityAbsence.set(Option.some(window));
    }

    /// TEST SEAM (#3243) — the periodic reconcile tick (`timeouts.deployment.reconciliationInterval`) of every node created after
    /// this call, so a test can set it beyond its own deadline and thereby exclude the tick as a producer of whatever it observes.
    /// Applies to both deployment engines. Nodes already started keep their interval. Harness-scoped; production paths never call this.
    @Contract
    public void withReconciliationIntervalForNewNodes(TimeSpan interval) {
        reconciliationInterval.set(Option.some(interval));
    }

    /// TEST SEAM (#3028) — the `coreAbsence` window of every node created after this call, so a test can order a worker's
    /// fence (exit code 2) before or after the cores' removal of it. Keep it strictly below the `communityAbsence` window
    /// (#590). Nodes already started keep their window. Harness-scoped; production paths never call this.
    @Contract
    public void withCoreAbsenceForNewNodes(TimeSpan window) {
        coreAbsence.set(Option.some(window));
    }

    /// TEST SEAM (#4251) — the ClusterSync ping period (`timeouts.cluster.pingInterval`) of every node created after this call,
    /// so a test can move the leader's missed-pong `PEER_UNRESPONSIVE` hint (three missed pings) past its own fault window. Nodes
    /// already started keep their interval. Harness-scoped; production paths never call this.
    @Contract
    public void withPingIntervalForNewNodes(TimeSpan interval) {
        pingInterval.set(Option.some(interval));
    }

    /// TEST SEAM (#1777) — the DHT replication EVERY node is created with, in place of FULL. MUST be called before
    /// [#start]. Harness-scoped; production paths never call this.
    @Contract
    public void withDhtReplication(DHTConfig config) {
        dhtReplication.set(config);
    }

    /// TEST SEAM (#1735 sibling, F1a) — the `[streaming]` section for EVERY node in this cluster. MUST be called
    /// before [#start]. Harness-scoped; production paths never call this.
    @Contract
    public void withStreamingConfig(StreamingConfig config) {
        streamingConfig.set(config);
    }

    /// TEST SEAM (#2923) — the `[streaming]` section for the single node `nodeIdStr`, whatever the cluster's is: a per-node
    /// off-heap budget (`StreamingConfig#withMemoryBudget`) makes that node's replica budget-deferred. MUST be called before
    /// that node is created. Harness-scoped; production paths never call this.
    @Contract
    public void withStreamingConfig(String nodeIdStr, StreamingConfig config) {
        nodeStreamingConfigs.put(nodeIdStr, config);
    }

    /// Phase-3 design 8.2 — construct every node of this cluster with `engine`. MUST be called before [#start]. Harness-scoped: the engine
    /// has no TOML key in phase 3.
    @Contract
    public void withDeploymentEngine(DeploymentEngine engine) {
        deploymentEngine.set(engine);
    }

    /// W-29 — construct the node `nodeIdStr` with `engine`, whatever the cluster's engine is: a misconfigured node of the other engine. MUST be
    /// called before that node is created (before [#start] for an initial node, before [#addCoreNode] for a newcomer). Harness-scoped.
    @Contract
    public void withDeploymentEngine(String nodeIdStr, DeploymentEngine engine) {
        nodeEngines.put(nodeIdStr, engine);
    }

    /// TEST SEAM (#4334) — the node `nodeIdStr` mints its submission ids from `clock` (milliseconds since the epoch) instead of the system
    /// clock, as a host whose clock is off does. MUST be called before that node is created. Harness-scoped; production paths never call this.
    @Contract
    public void withSubmissionClock(String nodeIdStr, LongSupplier clock) {
        submissionClocks.put(nodeIdStr, clock);
    }

    private ProtocolConfig protocolOf(NodeId nodeId) {
        var protocol = ProtocolConfig.testConfig(participationMarker(nodeId), identityLedgerFile(nodeId));

        return Option.option(submissionClocks.get(nodeId.id())).fold(() -> protocol, protocol::withSubmissionClock);
    }

    private StreamingConfig streamingConfigOf(NodeId nodeId) {
        return Option.option(nodeStreamingConfigs.get(nodeId.id())).or(streamingConfig::get);
    }

    private DeploymentEngine engineOf(NodeId nodeId) {
        return Option.option(nodeEngines.get(nodeId.id())).or(deploymentEngine::get);
    }

    /// #715 — override this instance's cluster QUIC/SWIM identity secret. MUST be called before
    /// [#start] (nodes derive their certificate/gossip-key material from this secret at creation).
    /// Production callers never call this: each instance otherwise gets a fresh `SecureRandom`
    /// secret, so two independently-created `EmberCluster`/Forge instances never share cluster
    /// identity and cannot admit each other's nodes. This setter is the ONLY sanctioned way two
    /// instances can join one cluster — callers who want that pass the SAME bytes to both.
    @Contract
    public void withClusterSecret(byte[] secret) {
        clusterSecret.set(secret.clone());
    }

    /// TEST SEAM (#715) — exposes this instance's current cluster QUIC/SWIM identity secret, so
    /// tests can pin whether distinct `EmberCluster` instances are cryptographically distinguishable.
    byte[] currentClusterSecret() {
        return clusterSecret.get()
                            .clone();
    }

    /// TEST SEAM (#715) — exposes the `certificateProvider` actually present in the most recently
    /// constructed node's real [AetherNodeConfig] object, so tests can pin whether SWIM gossip
    /// encryption is wired for real nodes rather than inferring it from a value set independently of
    /// the config that was actually built (reverting the config argument alone flips this, since it
    /// reads the config object itself).
    Option<CertificateProvider> wiredCertificateProvider() {
        return lastNodeConfig.get()
                             .flatMap(AetherNodeConfig::certificateProvider);
    }

    /// TEST SEAM (#715) — exposes the QUIC `TlsConfig` actually present in the most recently
    /// constructed node's real [AetherNodeConfig] object — the same value [AetherNode]'s QUIC
    /// transport uses — so tests can build genuine cross-instance QUIC clients/servers through the
    /// production wiring instead of re-deriving TLS material independently of it.
    Option<TlsConfig> wiredQuicTls() {
        return lastNodeConfig.get()
                             .map(AetherNodeConfig::quicTls);
    }

    /// TEST SEAM (#3021) — the slice repositories in the most recently constructed node's real [AetherNodeConfig].
    Option<List<RepositoryType>> wiredSliceRepositories() {
        return lastNodeConfig.get()
                             .map(config -> config.sliceConfig()
                                                  .repositories());
    }

    /// TEST SEAM (#3021) — `key` as the most recently constructed node's real configuration provider answers it.
    Option<String> wiredConfigString(String key) {
        return lastNodeConfig.get()
                             .flatMap(AetherNodeConfig::configProvider)
                             .flatMap(provider -> provider.getString(key));
    }

    private EnvironmentIntegration emberEnvironment() {
        return emberEnvironmentRef.updateAndGet(this::resolveEnvironment);
    }

    private EnvironmentIntegration resolveEnvironment(EnvironmentIntegration existing) {
        return Option.option(existing).or(() -> EnvironmentIntegration.withLocalCompute(computeProviderDecorator.get()
                                                                                                                .apply(new EmberComputeProvider()),
                                                                                        localCoreAdmissions::contains,
                                                                                        localWorkerAdmissions::contains));
    }

    public static EmberCluster emberCluster() {
        return emberCluster(5);
    }

    public static EmberCluster emberCluster(int initialSize) {
        return new EmberCluster(initialSize,
                                DEFAULT_BASE_PORT,
                                DEFAULT_BASE_MGMT_PORT,
                                DEFAULT_BASE_APP_HTTP_PORT,
                                "node",
                                Option.empty(),
                                ObservabilityConfig.DEFAULT,
                                0);
    }

    public static EmberCluster emberCluster(int initialSize, int basePort, int baseMgmtPort) {
        return new EmberCluster(initialSize,
                                basePort,
                                baseMgmtPort,
                                DEFAULT_BASE_APP_HTTP_PORT,
                                "node",
                                Option.empty(),
                                ObservabilityConfig.DEFAULT,
                                0);
    }

    public static EmberCluster emberCluster(int initialSize, int basePort, int baseMgmtPort, String nodeIdPrefix) {
        return new EmberCluster(initialSize,
                                basePort,
                                baseMgmtPort,
                                DEFAULT_BASE_APP_HTTP_PORT,
                                nodeIdPrefix,
                                Option.empty(),
                                ObservabilityConfig.DEFAULT,
                                0);
    }

    public static EmberCluster emberCluster(int initialSize,
                                            int basePort,
                                            int baseMgmtPort,
                                            int baseAppHttpPort,
                                            String nodeIdPrefix) {
        return emberCluster(initialSize,
                            basePort,
                            baseMgmtPort,
                            baseAppHttpPort,
                            nodeIdPrefix,
                            Option.empty(),
                            ObservabilityConfig.DEFAULT,
                            0);
    }

    public static EmberCluster emberCluster(int initialSize,
                                            int basePort,
                                            int baseMgmtPort,
                                            int baseAppHttpPort,
                                            String nodeIdPrefix,
                                            Option<ConfigurationProvider> configProvider) {
        return emberCluster(initialSize,
                            basePort,
                            baseMgmtPort,
                            baseAppHttpPort,
                            nodeIdPrefix,
                            configProvider,
                            ObservabilityConfig.DEFAULT,
                            0);
    }

    public static EmberCluster emberCluster(int initialSize,
                                            int basePort,
                                            int baseMgmtPort,
                                            int baseAppHttpPort,
                                            String nodeIdPrefix,
                                            Option<ConfigurationProvider> configProvider,
                                            ObservabilityConfig observability) {
        return emberCluster(initialSize,
                            basePort,
                            baseMgmtPort,
                            baseAppHttpPort,
                            nodeIdPrefix,
                            configProvider,
                            observability,
                            0);
    }

    public static EmberCluster emberCluster(int initialSize,
                                            int basePort,
                                            int baseMgmtPort,
                                            int baseAppHttpPort,
                                            String nodeIdPrefix,
                                            Option<ConfigurationProvider> configProvider,
                                            ObservabilityConfig observability,
                                            int coreMax) {
        return new EmberCluster(initialSize,
                                basePort,
                                baseMgmtPort,
                                baseAppHttpPort,
                                nodeIdPrefix,
                                configProvider,
                                observability,
                                coreMax);
    }

    /// Forge-only capacity for mixed-role acceptance fixtures; configure before starting nodes.
    public Result<Unit> withAdditionalNodeSlots(int additionalSlots) {
        if (additionalSlots < 0 || additionalSlots > 256 || !nodes.isEmpty() || !heldBackNodes.isEmpty()) {
            return org.pragmatica.lang.utils.Causes.cause("Additional node slots must be 0..256 and configured before start")
                                                   .result();
        }

        additionalNodeSlots = additionalSlots;

        return Result.unitResult();
    }

    private boolean notStarted() {
        return nodes.isEmpty() && heldBackNodes.isEmpty();
    }

    private Result<Unit> refuseAfterStart(String what) {
        return org.pragmatica.lang.utils.Causes.cause(what + " must be configured before start")
                                               .result();
    }

    /// Set the repositories EVERY node resolves slices from (#3021), before [#start]; the default is `[Local]`. The Ember
    /// JUnit extension passes `[Staged(root, moduleSet)]` and nothing else, so a module coordinate that is not in the staged
    /// root has no repository left to fall through to. A null list, an empty one or one holding a null entry is refused with an
    /// `InvalidSliceConfig`, like [SliceConfig#sliceConfigFromNames] refuses an empty list.
    public Result<Unit> withSliceRepositories(List<RepositoryType> repositories) {
        if (!notStarted()) {
            return refuseAfterStart("Slice repositories");
        }

        return Option.option(repositories)
                     .filter(EmberCluster::usableRepositories)
                     .toResult(SliceConfig.SliceConfigError.InvalidSliceConfig.invalidSliceConfig("repositories list cannot be null, empty or hold a null entry"))
                     .map(List::copyOf)
                     .onSuccess(valid -> sliceConfig.updateAndGet(current -> current.withRepositories(valid)))
                     .mapToUnit();
    }

    private static boolean usableRepositories(List<RepositoryType> repositories) {
        return ! repositories.isEmpty() && repositories.stream()
                                                       .noneMatch(Objects::isNull);
    }

    /// Layer one more [ConfigSource] into every node's configuration provider (#3021), before [#start]. Refused when the
    /// cluster was built with a constructor `configProvider`: two competing sources of node configuration would leave the
    /// layering to chance, and the constructor one is the caller's declared single source.
    public Result<Unit> withConfigSource(ConfigSource source) {
        if (!notStarted()) {
            return refuseAfterStart("Config source");
        }

        if (configProvider.isPresent()) {
            return org.pragmatica.lang.utils.Causes.cause("A config source cannot be added to a cluster built with a configProvider")
                                                   .result();
        }

        testConfigSource.set(Option.some(source));

        return Result.unitResult();
    }

    /// Create this cluster's harness temp dirs (participation marker, unwritable storage root) under `root` instead of
    /// `java.io.tmpdir` (#3021), before [#start]. Creates `root` when it does not exist.
    public Result<Unit> withHarnessTempRoot(Path root) {
        if (!notStarted()) {
            return refuseAfterStart("Harness temp root");
        }

        return Result.lift(org.pragmatica.lang.utils.Causes::fromThrowable,
                           () -> Files.createDirectories(root))
                     .onSuccess(created -> harnessTempRoot.set(Option.some(created)))
                     .mapToUnit();
    }

    /// TEST SEAM (#3021 probe 2): HOLD route publication on every node, before [#start]. A slice deployed while the hold is
    /// on is activated as usual, but its routes are only recorded as pending: they are not in any route table and not in
    /// the cluster until [#releaseRoutePublication]. Only the route table lags; slice activation is not held back.
    public Result<Unit> withRoutePublicationHeld() {
        if (!notStarted()) {
            return refuseAfterStart("Route publication hold");
        }

        routePublicationHeld.set(true);

        return Result.unitResult();
    }

    /// End the hold set by [#withRoutePublicationHeld]: every node publishes its pending routes. Completes when all nodes
    /// have them in the cluster; later deployments publish at once. Without a hold it completes at once.
    public Promise<Unit> releaseRoutePublication() {
        routePublicationHeld.set(false);

        return Promise.allOf(nodes.values().stream().map(EmberCluster::releasedPublications).toList()).flatMap(results -> Result.allOf(results)
                                                                                                                                .mapToUnit()
                                                                                                                                .async());
    }

    private static Promise<Unit> releasedPublications(AetherNode node) {
        return node.appHttpServer()
                   .httpRoutePublisher()
                   .map(HttpRoutePublisher::releaseRoutePublication)
                   .or(Promise.unitPromise());
    }

    /// The route table `nodeIdStr` currently serves from, or none when no such node is running (#3021).
    public Option<RouteTable> routeTable(String nodeIdStr) {
        return getNode(nodeIdStr).map(node -> node.appHttpServer()
                                                  .currentRouteTable());
    }

    /// Measurement-only: with more than 100 slots a node's SWIM UDP port (its cluster port + 100) lands on another slot's QUIC port.
    /// A stride of 3 keeps every QUIC port at an offset divisible by 3 and every SWIM port at one that leaves remainder 1, so they never meet.
    /// Configure before starting nodes.
    public Result<Unit> withPortStride(int stride) {
        if (stride < 1 || !nodes.isEmpty() || !heldBackNodes.isEmpty()) {
            return org.pragmatica.lang.utils.Causes.cause("Port stride must be at least 1 and configured before start")
                                                   .result();
        }

        portStride = stride;

        return Result.unitResult();
    }

    /// Starts the cluster. A cluster below [EmberConfig#MINIMUM_NODES] is refused with the typed
    /// `EmberConfigError.InvalidValue` before any node is created (#3299).
    public Promise<Unit> start() {
        return start(Set.of());
    }

    /// TEST SEAM (#509 probe) — start the cluster with `heldBackNodeIds` CREATED but NOT started.
    /// Every node, held or started, is created with the SAME complete `initialNodes` topology list, so
    /// each started node's configured core set (and therefore its `MembershipFsm` config seed) names
    /// all [#initialClusterSize] members while the held ones are physically absent. That is exactly
    /// the "configured stable-id members are merely SLOW to rejoin" shape, produced deterministically
    /// instead of by racing a real restart. [#startHeldBackNodes] brings them up afterwards, on their
    /// original identities, ports and slots. An id naming no member of the initial set is ignored.
    ///
    /// Failure semantics for the STARTED subset are unchanged (all-or-nothing: any failure stops the
    /// successfully-started nodes and clears cluster state). Held-back nodes take no part in that
    /// cleanup beyond being dropped — they were never started, so there is nothing to stop.
    ///
    /// @param heldBackNodeIds ids of initial nodes whose `start()` is deferred; empty = plain [#start]
    public Promise<Unit> start(Set<String> heldBackNodeIds) {
        return start(heldBackNodeIds, heldBackNodeIds);
    }

    /// TEST SEAM (#1554) — a cold start where some initial cores boot late: they are held back like
    /// [#start(Set)] but stay in the genesis roster, so the started cores wait in genesis for them, as
    /// production cores do when a configured core is slow to boot. Start them with [#startHeldBackNodes].
    public Promise<Unit> startWithLateGenesisMembers(Set<String> lateNodeIds) {
        return start(lateNodeIds, Set.of());
    }

    private Promise<Unit> start(Set<String> heldBackNodeIds, Set<String> excludedFromGenesis) {
        if (initialClusterSize < EmberConfig.MINIMUM_NODES) {
            return EmberConfig.tooFewNodes(initialClusterSize).promise();
        }
        // Opened here and not in the chain below: a stop that follows this call must close it again, whenever the chain runs (#3923).
        return selectedEngine.onSuccess(_ -> admission.updateAndGet(Admission::startRequested))
                             .async()
                             .flatMap(_ -> whileAdmitted(CLUSTER_START,
                                                         () -> startNodes(heldBackNodeIds, excludedFromGenesis)));
    }

    /// #3923: runs `addition`, which constructs and registers nodes, unless the cluster is stopped or stopping, or the same addition is
    /// already running. It is recorded first and the admission is read second, while [#stop] closes the admission first and reads the
    /// record second: so either this one is refused or the stop sees it and waits for it.
    private <T> Promise<T> whileAdmitted(String key, Supplier<Promise<T>> addition) {
        var ended = Promise.<Unit> promise();

        return Option.option(additions.putIfAbsent(key, ended)).isPresent()
               ? EnvironmentError.operationNotSupported("Already in progress: " + key).promise()
               : additionEnded(key, ended, admitted(key, addition));
    }

    private <T> Promise<T> admitted(String key, Supplier<Promise<T>> addition) {
        return admission.get()
                        .open()
               ? Result.lift(addition::get).fold(Cause::promise, added -> added)
               : EnvironmentError.operationNotSupported("The cluster is stopped or stopping, refused: " + key).promise();
    }

    private <T> Promise<T> additionEnded(String key, Promise<Unit> ended, Promise<T> added) {
        additions.remove(key, ended);
        ended.succeed(Unit.unit());

        return added;
    }

    private Promise<Unit> startNodes(Set<String> heldBackNodeIds, Set<String> excludedFromGenesis) {
        log.info("Starting Ember cluster with {} nodes on ports {}-{} ({} held back: {}), deployment engine {}",
                 initialClusterSize,
                 basePort,
                 basePort + initialClusterSize - 1,
                 heldBackNodeIds.size(),
                 heldBackNodeIds,
                 deploymentEngine.get());
        int poolSize = 2 * targetClusterSize + additionalNodeSlots;

        genesisExcluded = Set.copyOf(excludedFromGenesis);
        availableSlots.clear();
        for (int i = 0; i < poolSize; i++) {
            availableSlots.offer(i);
        }

        var initialNodes = new ArrayList<NodeInfo>();

        for (int i = 1; i <= initialClusterSize; i++) {
            var slot = availableSlots.poll();
            var nodeId = nodeId(nodeIdPrefix + "-" + i).unwrap();
            var port = basePort + slot * portStride;
            var seamLabels = withSeamLabels(Map.of());
            var info = seamLabels.isEmpty()
                       ? NodeInfo.nodeInfo(nodeId, nodeAddress("localhost", port).unwrap())
                       : NodeInfo.nodeInfo(nodeId, nodeAddress("localhost", port).unwrap(), seamLabels);

            initialNodes.add(info);
            instanceTags.put(nodeId.id(), harnessInstanceTags(nodeId, Map.of()));
            nodeInfos.put(nodeId.id(), info);
            slotsByNodeId.put(nodeId.id(), slot);
            lastSlotByNodeId.put(nodeId.id(), slot);
        }

        nodeCounter.set(initialClusterSize);
        var startPromises = new ArrayList<Promise<NodeStartResult>>();
        var firstFailure = Promise.<Unit> promise();
        // #727 review B2: node id -> why its start failed, accumulated as the failures land so the
        // snapshot below can name them. Recorded BEFORE `firstFailure` fires, so the abort path that
        // `firstFailure` triggers always sees at least the failure that triggered it.
        var startFailures = new ConcurrentHashMap<String, String>();

        lastStartFailure.set(null);
        for (int i = 0; i < initialClusterSize; i++) {
            var nodeInfo = initialNodes.get(i);
            var nodeIdStr = nodeInfo.id().id();
            var slot = slotsByNodeId.get(nodeIdStr);
            var port = basePort + slot * portStride;
            var mgmtPort = baseMgmtPort + slot * portStride;
            var appHttpPort = baseAppHttpPort + slot * portStride;
            var created = createNode(nodeInfo.id(), port, mgmtPort, appHttpPort, initialNodes, false);
            // #3923: a refused node is a node whose start failed, so the abort below stops the ones already constructed.
            if (created.isFailure()) {
                startPromises.add(startAttempt(created.async().mapToUnit(),
                                               nodeIdStr,
                                               port,
                                               mgmtPort,
                                               startFailures,
                                               firstFailure));
                break;
            }

            var node = created.unwrap();

            if (heldBackNodeIds.contains(nodeIdStr)) {
                register(heldBackNodes, nodeIdStr, node);
                log.info("Node {} created on port {} but HELD BACK (start deferred)", nodeIdStr, port);
                continue;
            }

            register(nodes, nodeIdStr, node);
            startPromises.add(startAttempt(node.start(), nodeIdStr, port, mgmtPort, startFailures, firstFailure));
            signalOnMarkerRefusal(node.dhtMarkerCheck(), nodeIdStr, startFailures, firstFailure);
        }

        var outcome = Promise.<Unit> promise();

        Promise.allOf(startPromises)
               .flatMap(results -> handleStartResults(results, startFailures))
               .onResult(outcome::resolve);
        firstFailure.onFailure(cause -> abortStart(cause, startFailures).onResult(outcome::resolve));

        return outcome;
    }

    /// One node's start as a [NodeStartResult] that never fails: a failure is recorded and signalled first, then carried in the result.
    private static Promise<NodeStartResult> startAttempt(Promise<Unit> start,
                                                         String nodeIdStr,
                                                         int port,
                                                         int mgmtPort,
                                                         Map<String, String> startFailures,
                                                         Promise<Unit> firstFailure) {
        return recordFailureThenSignal(start, nodeIdStr, startFailures, firstFailure).map(_ -> NodeStartResult.nodeStartResult(nodeIdStr,
                                                                                                                               port,
                                                                                                                               mgmtPort,
                                                                                                                               Option.none()))
                                      .recover(cause -> NodeStartResult.nodeStartResult(nodeIdStr,
                                                                                        port,
                                                                                        mgmtPort,
                                                                                        Option.some(cause)));
    }

    /// #1611: record the failing node, THEN signal the abort, in ONE `onFailure` handler. The abort
    /// snapshots `startFailures`, so the entry must already be there when `firstFailure` fires. With two
    /// registrations on `start`, a `start` that resolved between them ran the second inline in `push()`
    /// while the first was still queued, so the signal could precede the put; one handler has no such
    /// window. Package-visible so `EmberClusterStartFailureOrderTest` pins it with a delayed map put.
    static <T> Promise<T> recordFailureThenSignal(Promise<T> start,
                                                  String nodeIdStr,
                                                  Map<String, String> startFailures,
                                                  Promise<Unit> firstFailure) {
        return start.onFailure(cause -> recordThenSignal(cause, nodeIdStr, startFailures, firstFailure));
    }

    /// #4216, C-D6-1.am4: `AetherNode.start()` launches the DHT encryption-marker check and does not await it
    /// (C-D6-1.am2), so a terminal refusal no longer fails `start()`. It reaches [#abortStart] through this observer, on
    /// the same record-then-signal path a failed start takes, so the refusal text lands in [#lastStartFailure] and the
    /// cluster is stopped, never left with a node `JOINING` forever. It can arrive after the cluster start has resolved;
    /// [#abortStart] still stops the nodes and records it. The check resolves only on a terminal cause, so a retryable
    /// one never signals. `DhtMarkerCheckAbandoned` is a stop's own cause (every node's check ends with it when the
    /// cluster stops), not a refusal, and never signals. Package-visible so a test can drive it with a scripted check.
    @Contract
    static void signalOnMarkerRefusal(Promise<Unit> dhtMarkerCheck,
                                      String nodeIdStr,
                                      Map<String, String> startFailures,
                                      Promise<Unit> firstFailure) {
        // The promise recordThenSignal returns is `firstFailure` itself, which [#startNodes] already observes.
        onMarkerRefusal(dhtMarkerCheck, cause -> recordThenSignal(cause, nodeIdStr, startFailures, firstFailure));
    }

    /// #4216, C-D6-1.am4: the one filter both fail-stop observers ([#signalOnMarkerRefusal], [#failStopOnMarkerRefusal])
    /// share. Runs `failStop` on a terminal marker refusal. The check resolves only on a terminal cause, so a retryable
    /// one never runs it; `DhtMarkerCheckAbandoned` is a stop's own cause, not a refusal, and never runs it either.
    /// Package-visible so a test drives it with a scripted check.
    @Contract
    static void onMarkerRefusal(Promise<Unit> dhtMarkerCheck, Consumer<Cause> failStop) {
        dhtMarkerCheck.onFailure(cause -> failStopUnlessStopped(cause, failStop));
    }

    @Contract
    private static void failStopUnlessStopped(Cause cause, Consumer<Cause> failStop) {
        if (! (cause instanceof EncryptionError.DhtMarkerCheckAbandoned)) {
            failStop.accept(cause);
        }
    }

    /// #4216, C-D6-1.am4: the per-node fail-stop for a node started outside the cluster start ([#registerStartedHeldBackNode],
    /// [#addProvisionedNode], so also `addCoreNode` and `relaunchNode`). Before C-D6-1.am2 a terminal marker refusal failed
    /// that node's `start()` and so the caller's promise; `start()` now resolves without it, so the refusal is handled as
    /// `Main#exitWithError` handles it in a process: an ERROR with the refusal text, then the node's own exit path
    /// ([#handleSelfDrain]: unregistered, stopped, [#exitCodeOf] reports [#MAIN_EXIT_WITH_ERROR]), never left `JOINING`
    /// forever. The rest of the cluster keeps running, as a held-back start failure leaves it (#1308).
    @Contract
    private void failStopOnMarkerRefusal(String nodeIdStr, AetherNode node) {
        onMarkerRefusal(node.dhtMarkerCheck(), cause -> exitRefusedNode(nodeIdStr, cause));
    }

    @Contract
    private void exitRefusedNode(String nodeIdStr, Cause cause) {
        log.error("Node {} refused by its DHT marker check, exiting it: {}", nodeIdStr, cause.message());
        handleSelfDrain(nodeIdStr, MAIN_EXIT_WITH_ERROR);
    }

    private static Promise<Unit> recordThenSignal(Cause cause,
                                                  String nodeIdStr,
                                                  Map<String, String> startFailures,
                                                  Promise<Unit> firstFailure) {
        startFailures.put(nodeIdStr, cause.message());

        return firstFailure.fail(cause);
    }

    /// #727: the first node-start failure aborts the whole start, instead of waiting for every node.
    ///
    /// A node whose start FAILS settles its promise at once, but a node whose start SUCCEEDS settles
    /// only on consensus quorum (`AetherNode.start()` resolves inside `clusterNode.start()`). So once
    /// enough peers have failed that quorum can no longer form, every survivor's start is pending
    /// forever, `allOf` never settles, and [#start] hangs with no bound at all. Observed 2026-09-06 on
    /// a 3-node cluster with two management ports already taken: the third node waited 500+ s for a
    /// quorum of one, the caller's untimed `await()` then ignored JUnit's 8-minute interrupt, and only
    /// failsafe's 30-minute fork wall ended it — with no failing test named. Whichever path settles
    /// `outcome` first wins (`resolve` is compare-and-set); the other's stops are bounded, recovered,
    /// and idempotent on an already-stopped node.
    Promise<Unit> abortStart(Cause cause, Map<String, String> startFailures) {
        log.error("Cluster startup aborted on first node failure: {}", cause.message());
        // #727 review B2: BEFORE the stops and the clear that follows them, while `nodes` and
        // `nodeInfos` still hold the attempt. Moving this below the stops empties the snapshot.
        captureStartFailure(startFailures);
        var taken = noNodes();

        return clearThenSettle(everyNodeStopped(taken, new ConcurrentLinkedQueue<>()),
                               _ -> clearClusterStateOnFailure(taken),
                               cause::promise);
    }

    /// The registry clear between the stops settling and the outcome the caller sees (#913 contract:
    /// a start failure empties the registry BEFORE the failure reaches the caller; [#stop] likewise
    /// before its own resolution). One chain for all three paths, package-visible so the ordering is
    /// pinned on the exact chain the product runs (`EmberClusterClearBeforeOutcomeTest`), and the
    /// wiring of each call site through it on the real paths (`EmberClusterTeardownWiringTest`).
    ///
    /// #1112: the clear is a `flatMap`, not an `onSuccess`. `onSuccess` is dispatched to a virtual
    /// thread, so it raced the caller's own `onResult` continuation and the caller could still read
    /// the aborted nodes as `inactive` (34–83 of 20,000 iterations). The ordering is structural, not
    /// a thread property: `CompletionFold.complete` (`core/.../Promise.java`) applies the transformer
    /// and only then resolves the derived promise, on whichever thread resolved `stopsSettled`, and
    /// no path dispatches it — so the clear has RETURNED before the outcome can resolve.
    ///
    /// The clear runs under [Result#lift]: a throw inside a plain mapper never resolves the derived
    /// promise (core's total-mapper contract), which would leave the caller's `await()` hanging
    /// forever. Lifted, a throwing clear settles the outcome as a FAILURE carrying the throwable's
    /// cause instead (`EmberClusterClearBeforeOutcomeTest.aThrowingClear_settlesAFailure_neverAHang`).
    static Promise<Unit> clearThenSettle(Promise<Unit> stopsSettled,
                                         Functions.Fn1<Unit, Unit> clear,
                                         Functions.Fn0<Promise<Unit>> outcome) {
        return stopsSettled.flatMap(_ -> Result.lift(() -> clear.apply(Unit.unit())).async())
                           .flatMap(_ -> outcome.apply());
    }

    /// TEST SEAM (#1112 wiring pin) — put a node into the RUNNING-node registry exactly as [#start]
    /// does, without booting one, so `EmberClusterTeardownWiringTest` can drive the real
    /// [#abortStart], [#handleStartResults] and [#stop] paths over fakes whose `stop()` it controls.
    void adoptNode(NodeInfo info, AetherNode node) {
        register(nodes,
                 info.id().id(),
                 node);
        nodeInfos.put(info.id().id(),
                      info);
    }

    /// TEST SEAM (#2734 wiring pin) — hold a node back exactly as [#start(Set)] does, without creating one, so
    /// `EmberClusterHeldBackRegistrationTest` can drive the real [#startHeldBackNodes] path over a fake whose `start()` it
    /// resolves itself.
    void adoptHeldBackNode(String nodeIdStr, AetherNode node) {
        register(heldBackNodes, nodeIdStr, node);
    }

    /// TEST SEAM (#1112 wiring pin) — the live [#nodes] map. A `computeIfAbsent` in flight on it
    /// blocks the `clear()` every teardown path starts with, which is how the test HOLDS the clear
    /// and proves the outcome cannot reach the caller until it returns. Never read by product code.
    Map<String, AetherNode> nodeRegistry() {
        return nodes;
    }

    private void captureStartFailure(Map<String, String> startFailures) {
        lastStartFailure.compareAndSet(null, new StartFailure(status(), Map.copyOf(startFailures)));
    }

    /// #727 review B2 — what [#status] answered at the moment the most recent [#start] failed, plus
    /// each failing node's cause, or [Option#none] when no start of this instance has failed. Read it
    /// when `status()` is empty: a start failure clears the live registries before the caller sees the
    /// failure, so `status()` alone cannot distinguish "the cluster has no nodes" from "the cluster
    /// had three nodes and the abort cleared them".
    public Option<StartFailure> lastStartFailure() {
        return Option.option(lastStartFailure.get());
    }

    /// TEST SEAM (#509 probe) — start the instances [#start] created and held back, in their original
    /// identities/ports/slots, registering each in [#nodes] only once its `start()` has SUCCEEDED (so a
    /// concurrent [#currentLeader] never answers from a node that is still coming up). Succeeds
    /// trivially when nothing was held back. Failures are accumulated and propagated, and the node
    /// whose start failed is stopped (#1308, [#stopFailedHeldBackNode]); unlike [#start] no cleanup of
    /// the already-running cluster is attempted, because a held-back start failure is a probe-setup
    /// failure, not a formation failure.
    public Promise<Unit> startHeldBackNodes() {
        var heldIds = heldBackNodes.keySet().stream().filter(startingHeldBack::add).toList();

        if (heldIds.isEmpty()) {
            return Promise.success(Unit.unit());
        }

        log.info("Starting {} held-back node(s): {}", heldIds.size(), heldIds);
        var startPromises = heldIds.stream().map(this::startHeldBackNode).toList();

        return Promise.allOf(startPromises).flatMap(EmberCluster::allHeldBackStartedOrFail);
    }

    private Promise<Unit> startHeldBackNode(String nodeIdStr) {
        return Option.option(heldBackNodes.get(nodeIdStr))
                     .map(node -> startHeldBackInstance(nodeIdStr, node))
                     .or(() -> nodeNotFound(nodeIdStr));
    }

    private Promise<Unit> startHeldBackInstance(String nodeIdStr, AetherNode node) {
        return node.start()
                   .fold(result -> result.fold(cause -> stopFailedHeldBackNode(nodeIdStr, node, cause),
                                               _ -> registerStartedHeldBackNode(nodeIdStr, node)));
    }

    /// #2734: the registration is a step of the chain that resolves [#startHeldBackNodes], so a caller that has seen it
    /// resolve finds the node in [#getNode]. It used to be an `onSuccess` side effect, which a promise runs on another thread
    /// AFTER its dependent steps, so the outcome reached the caller first and `getNode` answered empty (the #1112 shape).
    private Promise<Unit> registerStartedHeldBackNode(String nodeIdStr, AetherNode node) {
        register(nodes, nodeIdStr, node);
        if (!releasedFromHold(nodeIdStr, node)) {
            // Only [#forget] takes a held-back node away, so its stop is recorded.
            forget(only(node));

            return Causes.cause("Held-back node " + nodeIdStr + " was stopped while it was starting").promise();
        }
        // After the put, so a refusal that lands at once finds the node to exit (#4216, C-D6-1.am4).
        failStopOnMarkerRefusal(nodeIdStr, node);
        log.info("Held-back node {} started and rejoined the cluster", nodeIdStr);

        return Promise.unitPromise();
    }

    /// The node has moved to [#nodes]. False when a teardown has already taken it (#3923).
    private boolean releasedFromHold(String nodeIdStr, AetherNode node) {
        startingHeldBack.remove(nodeIdStr);

        return heldBackNodes.remove(nodeIdStr, node);
    }

    /// #1308: a held-back node enters [#nodes] only once its start SUCCEEDS, so on a start failure
    /// its own `jvmExit` ([#handleSelfDrain]) finds nothing to remove and stops nothing — a node whose
    /// SWIM could not bind kept running SWIM-less, with its QUIC and management ports bound. The
    /// failure is made to reach the node here: stop it (bounded, recovered — the failure it is
    /// stopped for is the one propagated), then fail the held-back start with the original cause. FER: a stop that
    /// fails or outlives its bound stays in [#stops], so the next [#stop] fails naming the node (#3923).
    private Promise<Unit> stopFailedHeldBackNode(String nodeIdStr, AetherNode node, Cause cause) {
        log.error("Held-back node {} failed to start: {}", nodeIdStr, cause.message());

        return submitStop(node).recover(_ -> Unit.unit())
                         .withResult(_ -> forget(only(node)))
                         .flatMap(_ -> cause.promise());
    }

    private static Promise<Unit> allHeldBackStartedOrFail(List<Result<Unit>> results) {
        return Result.allOf(results)
                     .mapToUnit()
                     .async();
    }

    record NodeStartResult(String nodeId, int port, int mgmtPort, Option<Cause> failure) {
        static NodeStartResult nodeStartResult(String nodeId, int port, int mgmtPort, Option<Cause> failure) {
            return new NodeStartResult(nodeId, port, mgmtPort, failure);
        }

        boolean succeeded() {
            return failure.isEmpty();
        }
    }

    Promise<Unit> handleStartResults(List<Result<NodeStartResult>> results, Map<String, String> startFailures) {
        var nodeResults = results.stream().flatMap(Result::stream).toList();
        var failed = nodeResults.stream().filter(r -> !r.succeeded()).toList();
        // Nodes ATTEMPTED, not configured: with the #509 held-back seam these differ.
        var attempted = nodeResults.size();

        if (failed.isEmpty()) {
            log.info("All nodes started, waiting for cluster stabilization...");

            return Promise.promise(timeSpan(2).seconds(),
                                   () -> Result.success(Unit.unit()))
                          .onSuccess(_ -> log.info("Ember cluster started with {} of {} nodes ({} held back)",
                                                   attempted,
                                                   initialClusterSize,
                                                   heldBackNodes.size()));
        }

        for (var f : failed) {
            f.failure()
             .onPresent(cause -> log.error("Node {} failed to start on port {} (mgmt: {}): {}",
                                           f.nodeId(),
                                           f.port(),
                                           f.mgmtPort(),
                                           cause.message()));
        }

        log.error("Cluster startup failed: {} of {} nodes failed to start", failed.size(), attempted);
        // #727 review B2: same reason as in `abortStart` — this path also clears the registries
        // before the caller sees the failure, so the snapshot must be taken here, not after.
        captureStartFailure(startFailures);
        var taken = noNodes();

        return clearThenSettle(everyNodeStopped(taken, new ConcurrentLinkedQueue<>()),
                               _ -> clearClusterStateOnFailure(taken),
                               () -> failed.getFirst()
                                           .failure()
                                           .<Promise<Unit>> map(Cause::promise)
                                           .or(Promise.success(Unit.unit())));
    }

    /// Stops every node of the cluster that is not in `taken` yet, and repeats until there is none: `relaunchNode` and auto-heal register
    /// nodes while a teardown is already running, also while a late one is stopping. A node whose start failed is stopped too, because a
    /// failed start does not stop its node. `taken` collects the nodes, whose stops are all recorded: what the teardown may [#forget].
    /// A node that does not stop is named in `unstopped`. FER for a failed start: the caller is about to see the start failure, so there
    /// `unstopped` is only logged; the stop stays in [#stops] and the next [#stop] fails naming the node (#3923).
    private Promise<Unit> everyNodeStopped(Set<AetherNode> taken, ConcurrentLinkedQueue<String> unstopped) {
        var arrived = nodesNow().stream().filter(taken::add).toList();

        if (arrived.isEmpty()) {
            return Promise.unitPromise();
        }

        var settled = arrived.stream()
                             .map(node -> submitStop(node).recover(cause -> noteUnstopped(unstopped,
                                                                                          node.self().id(),
                                                                                          cause)))
                             .toList();

        return Promise.allOf(settled).flatMap(_ -> everyNodeStopped(taken, unstopped));
    }

    private Unit clearClusterStateOnFailure(Set<AetherNode> taken) {
        clearStateOf(taken);
        nodeCounter.set(0);

        return Unit.unit();
    }

    /// Stops every node and fails, naming it, when a node's stop fails or does not resolve inside [#NODE_TIMEOUT]. The wait covers the
    /// registry AND every stop in [#stops]: a node removed by `killNode` or a self-drain is no longer in the registry
    /// but may still hold its ports (#3173/#3174).
    ///
    /// A node's stop is run once, so a retry does not re-stop a leaked node. It does answer for that node's stop, though, and fails
    /// naming it again until that stop has succeeded: a retry is not cleanup, but it never reports success while the node holds its ports.
    ///
    /// #3923: from this call on no node is constructed until the next [#start], which is refused while a stop runs. A node already being
    /// constructed is waited for, inside the same bound, and then stopped.
    public Promise<Unit> stop() {
        log.info("Stopping Ember cluster");
        admission.updateAndGet(Admission::stopBegun);
        rollingRestartTask.cancel();
        rollingRestartActive.set(false);
        var unstopped = new ConcurrentLinkedQueue<String>();
        var constructing = additions.entrySet()
                                    .stream()
                                    .map(addition -> bounded(addition.getValue(),
                                                             nodeTimeout).recover(cause -> noteUnstopped(unstopped,
                                                                                                         addition.getKey(),
                                                                                                         cause)))
                                    .toList();
        // Read after the constructions: one that ends in between has registered its node by then.
        var taken = noNodes();
        var registered = everyNodeStopped(taken, unstopped);
        var settled = Promise.allOf(Stream.concat(constructing.stream(), Stream.of(registered)).toList()).flatMap(_ -> everyNodeStopped(taken,
                                                                                                                                        unstopped));
        // Ended as a dependent step: a caller that has seen the outcome can start the cluster again.
        return clearThenSettle(settled, _ -> clearClusterState(taken), () -> unstoppedOutcome(unstopped)).withResult(_ -> admission.updateAndGet(Admission::stopEnded));
    }

    /// #3173/#3174: a node whose stop did not resolve inside [#NODE_TIMEOUT] is still running, with its QUIC port bound. The
    /// cluster stop used to swallow that and succeed, so the next cluster's bind failed. The node is recorded here (the recover
    /// runs before the settle, so the outcome sees every entry) and [#unstoppedOutcome] turns the record into a failure.
    private static Unit noteUnstopped(ConcurrentLinkedQueue<String> unstopped, String nodeId, Cause cause) {
        log.error("Node {} did not stop: {}", nodeId, cause.message());
        unstopped.add(nodeId);

        return Unit.unit();
    }

    private Promise<Unit> unstoppedOutcome(ConcurrentLinkedQueue<String> unstopped) {
        return unstopped.isEmpty()
               ? Promise.success(Unit.unit())
               : Causes.cause("Ember cluster stop: node(s) not stopped within " + nodeTimeout
                             + ", still running: " + unstopped).promise();
    }

    /// Every node that may be running right now, by identity. A held-back node counts although it never started, because it holds its
    /// stream volume from its construction on (#3923). Read in the direction a node moves, held back, then running, then stopping, and it
    /// is in the next one before it leaves the last: so a node that moves meanwhile is still seen.
    private Set<AetherNode> nodesNow() {
        var present = noNodes();

        present.addAll(heldBackNodes.values());
        present.addAll(nodes.values());
        present.addAll(List.copyOf(stops.keySet()));

        return present;
    }

    private static Set<AetherNode> noNodes() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    private static Set<AetherNode> only(AetherNode node) {
        var single = noNodes();

        single.add(node);

        return single;
    }

    /// Run one node's stop OFF the caller's thread so [`#NODE_TIMEOUT`] can actually see it (#929).
    ///
    /// `AetherNode.stop()` runs a long SYNCHRONOUS prologue before it returns its promise, and
    /// `.toList()` is eager — so every node's prologue used to run to completion on the caller's
    /// thread (in forge, the JUnit thread) BEFORE there was any promise to bound. #915's
    /// `.timeout(NODE_TIMEOUT)` therefore decorated only the async tail and could not see the part
    /// that blocks; the same is true one level up, where `LifecycleAwait.bestEffort("cluster stop",
    /// c, c.stop())` evaluates `c.stop()` as an ARGUMENT, fully, before its 240 s bound starts
    /// counting. Submitting the whole call puts the prologue inside the window the timeout covers.
    ///
    /// This RAISES stop concurrency — the prologues now overlap instead of running in sequence, so
    /// teardown produces more simultaneous membership churn. That is precisely the input that
    /// triggered #929, which is why this lands only together with the `MembershipFsm` transition
    /// guard; on its own it would make that deadlock more frequent, not less.
    private Promise<Unit> submitStop(AetherNode node) {
        return bounded(recordedStop(node,
                                    () -> Promise.promise(ran -> stopped(node).withResult(ran::resolve))),
                       nodeTimeout);
    }

    /// `node.stop()` as a plain "the node is stopped" outcome (#3565): the stop succeeds with a report once every step has
    /// settled, so a report carrying step failures (a listener close that timed out) still means STOPPED. It is logged here and
    /// never read as "did not stop"; only a stop that FAILS (the sequence could not complete) is a node that did not stop.
    /// Strategy: FER (degrade forward) -- the step failures are dropped from the outcome because every step ran and the node is stopped;
    /// the WARN line here, the step's own WARN in `NodeStopSequence` and the report itself keep them legible. Pinned by
    /// `EmberClusterStopBoundTest#clusterStop_succeeds_whenANodeStopCompletedWithFailures_theNodeCountsAsStopped`.
    private static Promise<Unit> stopped(AetherNode node) {
        return node.stop()
                   .onSuccess(report -> Option.option(report)
                                              .filter(r -> !r.isClean())
                                              .onPresent(r -> log.warn("Node {} stopped with {} step failure(s): {}",
                                                                       node.self().id(),
                                                                       r.failures().size(),
                                                                       r.summary())))
                   .mapToUnit();
    }

    /// Records the stop of `node` in [#stops], THEN begins it, once however many paths ask for it: the prologue can be long (#929), and a
    /// path that asks meanwhile gets this stop. The record is dropped only when the stop has SUCCEEDED (#3923). The promise is the node's own,
    /// never failed by a bound: bound a COPY with [#bounded], so a stop that resolves after its bound is still seen.
    private Promise<Unit> recordedStop(AetherNode node, Supplier<Promise<Unit>> begin) {
        var stop = Promise.<Unit> promise();

        return Option.option(stops.putIfAbsent(node, stop)).or(() -> beginStop(node, stop, begin));
    }

    private Promise<Unit> beginStop(AetherNode node, Promise<Unit> stop, Supplier<Promise<Unit>> begin) {
        return begin.get()
                    .withSuccess(_ -> stops.remove(node))
                    .withResult(stop::resolve);
    }

    private static Promise<Unit> bounded(Promise<Unit> stop, TimeSpan bound) {
        return Promise.<Unit> promise(copy -> stop.onResult(copy::resolve)).timeout(bound);
    }

    /// #4232 test seam: a cluster whose fake node stops never resolve would otherwise wait out the derived [#NODE_TIMEOUT] to observe the expiry path.
    @Contract
    void nodeTimeoutForTest(TimeSpan bound) {
        nodeTimeout = bound;
    }

    /// TEST SEAM (#3923): a test that holds a construction, or needs the real add and start paths over fakes, supplies the node itself.
    @Contract
    void nodeFactoryForTest(Functions.Fn2<Result<AetherNode>, AetherNodeConfig, IntConsumer> factory) {
        nodeFactory = factory;
    }

    private Option<Promise<Unit>> inFlightStopOf(String nodeId) {
        return Option.from(List.copyOf(stops.keySet())
                               .stream()
                               .filter(node -> node.self()
                                                   .id()
                                                   .equals(nodeId))
                               .findFirst()).flatMap(node -> Option.option(stops.get(node)));
    }

    /// Puts a node into `registry` ([#nodes] or [#heldBackNodes]). A node it replaces under the same id leaves the registry here, so its stop
    /// is recorded first, in the same atomic step, and runs on another thread, outside the registry's lock (#3923).
    @Contract
    private void register(Map<String, AetherNode> registry, String nodeIdStr, AetherNode node) {
        registry.compute(nodeIdStr, (_, replaced) -> replacing(Option.option(replaced), node));
    }

    private AetherNode replacing(Option<AetherNode> replaced, AetherNode node) {
        replaced.filter(previous -> previous != node).onPresent(this::submitStop);

        return node;
    }

    /// The removal from the registry (#3923): only for nodes whose stop [#recordedStop] has recorded, so that [#stop] still answers for them.
    /// The held-back ones go first: [#registerStartedHeldBackNode] registers a node before it takes it from there, so a node whose start
    /// completes meanwhile is either removed here or withdrawn by that method. True when a running node was removed.
    private boolean forget(Set<AetherNode> recorded) {
        heldBackNodes.values().removeIf(recorded::contains);
        recorded.forEach(node -> startingHeldBack.remove(node.self().id()));

        return nodes.values()
                    .removeIf(recorded::contains);
    }

    /// Forgets the nodes the teardown has taken and what is kept per node id. A node that registered too late for the teardown stays the
    /// cluster's, with its address and slot, until the next [#stop]. The ids are read in the direction a node moves, as in [#nodesNow].
    @Contract
    private void clearStateOf(Set<AetherNode> taken) {
        releaseUnwritableStorageBase();
        forget(taken);
        var remaining = Stream.of(additions, heldBackNodes, nodes)
                              .map(Map::keySet)
                              .flatMap(Set::stream)
                              .collect(Collectors.toSet());

        nodeInfos.keySet().retainAll(remaining);
        instanceTags.keySet().retainAll(remaining);
        slotsByNodeId.keySet().retainAll(remaining);
        availableSlots.clear();
    }

    private Unit clearClusterState(Set<AetherNode> taken) {
        clearStateOf(taken);
        log.info("Ember cluster stopped");

        return Unit.unit();
    }

    /// Adds a node with NO role label — production-default shape, and byte-identical to the behaviour
    /// every existing forge test relies on. Pinned by `EmberAddNodeRoleLabelTest`.
    public Promise<NodeId> addNode() {
        return addNode(Map.of());
    }

    /// Adds a node advertising `role=worker` (#590 fidelity restoration).
    ///
    /// ## Why this exists, and why it is the ROLE LABEL rather than a peer-list tweak
    ///
    /// Community-tier mechanisms are gated on a node being positively known NOT to be a core. The
    /// chain is `TopologyObserver.coreNodes()` → `MembershipFsm.coreObservedMembers` →
    /// `isCoreCountedMember()` → `MemberDescriptor.isCore()` → `isCoreRole(role) = !"worker".equals(role)`
    /// — so **a blank or unknown role counts as CORE**, deliberately (fencing on an unresolved view is
    /// the dangerous direction).
    ///
    /// In production that role is the self-asserted SWIM label `NodeInfo.LABEL_ROLE`, set from
    /// `AETHER_ROLE` (`Main.collectNodeLabels`) or the cloud providers' `aether-role`. **Ember set no
    /// label at all**, so every in-JVM node read as a core and the #590 core-absence fence was
    /// structurally suppressed — measured on a live 6-node cluster as `armed=true sinceLastPingMs=40922
    /// remainingMs=0 thresholdMs=10000 fenced=false`: every precondition met, window exceeded fourfold,
    /// correctly suppressed.
    ///
    /// That is a harness INFIDELITY, not a product defect, and this restores the production shape at
    /// its cause. Excluding the joiner from its own `coreNodes` list would have treated a symptom and
    /// left the label — the thing production actually keys on — still absent.
    public Promise<NodeId> addWorkerNode() {
        return addNode(Map.of(NodeInfo.LABEL_ROLE, WORKER_ROLE));
    }

    /// Provider source and configured role become immutable advertised identity.
    private static Map<String, String> provisionLabels(ProvisionContext context) {
        var labels = new java.util.HashMap<>(roleLabels(context.role()));

        labels.put(NodeInfo.LABEL_SOURCE,
                   context.sourceName().value());

        return Map.copyOf(labels);
    }

    static Map<String, String> roleLabels(String role) {
        return Map.of(NodeInfo.LABEL_ROLE,
                      Verify.Is.present(role)
                      ? role
                      : "core");
    }

    /// Shared implementation. `labels` are attached to the node's advertised `NodeInfo`, which is what
    /// peers and its own `MemberDescriptor` classify from — the same field production populates.
    public Promise<NodeId> addNode(Map<String, String> labels) {
        return addConfiguredNode(configuredNodeLabels(labels));
    }

    static Map<String, String> configuredNodeLabels(Map<String, String> labels) {
        var configured = new java.util.HashMap<>(labels);

        configured.putIfAbsent(NodeInfo.LABEL_ROLE, "core");

        return Map.copyOf(configured);
    }

    /// TEST SEAM (#1554) — add a core under an explicit NodeId, so a test can place the joiner at a chosen
    /// position in the NodeId order (the lower NodeId of a pair is its designated dialer). Harness-scoped.
    public Promise<NodeId> addCoreNode(String nodeIdStr) {
        return addConfiguredNode(nodeId(nodeIdStr).unwrap(), configuredNodeLabels(Map.of()));
    }

    /// TEST SEAM (#1803) — add a core whose configured peer list is exactly `mintTimePeers` plus itself, the
    /// shape production gives a replacement: the peers that existed when it was MINTED, frozen into its boot
    /// config. Every other harness path hands a new node the full current node list, which hides any defect that
    /// depends on a joiner not having been told about a later node (a newer leader, a sibling replacement).
    /// Harness-scoped.
    public Promise<NodeId> addCoreNode(String nodeIdStr, Set<String> mintTimePeers) {
        var nodeId = nodeId(nodeIdStr).unwrap();
        var labels = configuredNodeLabels(Map.of());

        localCoreAdmissions.add(nodeId.id());
        instanceTags.put(nodeId.id(), harnessInstanceTags(nodeId, labels));

        return addProvisionedNode(nodeId,
                                  labels,
                                  Option.none(),
                                  Option.some(Set.copyOf(mintTimePeers)));
    }

    private Promise<NodeId> addConfiguredNode(Map<String, String> labels) {
        return addConfiguredNode(nodeId(nodeIdPrefix + "-" + nodeCounter.incrementAndGet()).unwrap(),
                                 labels);
    }

    private Promise<NodeId> addConfiguredNode(NodeId nodeId, Map<String, String> labels) {
        if ("core".equalsIgnoreCase(labels.getOrDefault(NodeInfo.LABEL_ROLE, "core"))) {
            localCoreAdmissions.add(nodeId.id());
        } else if ("worker".equalsIgnoreCase(labels.get(NodeInfo.LABEL_ROLE)) || "spot".equalsIgnoreCase(labels.get(NodeInfo.LABEL_ROLE))) {
            localWorkerAdmissions.add(nodeId.id());
        }

        instanceTags.put(nodeId.id(), harnessInstanceTags(nodeId, labels));

        return addProvisionedNode(nodeId, labels);
    }

    private Map<String, String> harnessInstanceTags(NodeId node, Map<String, String> labels) {
        return Map.of("aether-cluster",
                      nodeIdPrefix,
                      "aether-source",
                      labels.getOrDefault(NodeInfo.LABEL_SOURCE, "default"),
                      "aether-role",
                      labels.getOrDefault(NodeInfo.LABEL_ROLE, "core"),
                      "aether.node-id",
                      node.id());
    }

    /// TEST SEAM (#1528) — start a NEW process under the NodeId of a node this harness killed, as an
    /// operator restarting a container would. Under terminal removal the running cluster must refuse
    /// it: the new process carries a fresh boot token. `sameAddress` reuses the killed node's slot
    /// (same ports); otherwise the next free slot is taken. Harness-scoped; production never calls this.
    public Promise<NodeId> relaunchNode(String nodeIdStr, boolean sameAddress) {
        var nodeId = nodeId(nodeIdStr).unwrap();
        // A force-kill's slot returns to the pool only when the killed node's stop completes, which a
        // hard kill does not wait for; the same-address relaunch takes the slot back directly.
        var slot = Option.option(lastSlotByNodeId.get(nodeIdStr))
                         .filter(_ -> sameAddress)
                         .map(last -> TakenSlot.takenSlot(last,
                                                          availableSlots.remove(last)));

        if (sameAddress && slot.isEmpty()) {
            return EnvironmentError.operationNotSupported("No recorded slot for node: " + nodeIdStr).promise();
        }

        return addProvisionedNode(nodeId, Map.of(NodeInfo.LABEL_ROLE, "core"), slot);
    }

    private Promise<NodeId> addProvisionedNode(NodeId nodeId, Map<String, String> labels) {
        return addProvisionedNode(nodeId, labels, Option.none());
    }

    private Promise<NodeId> addProvisionedNode(NodeId nodeId,
                                               Map<String, String> labels,
                                               Option<TakenSlot> chosenSlot) {
        return addProvisionedNode(nodeId, labels, chosenSlot, Option.none());
    }

    /// `mintTimePeers` empty means the full current node list (the default for every harness path); present
    /// means only those peers plus the node itself (see [#addCoreNode(String, Set)]).
    private Promise<NodeId> addProvisionedNode(NodeId nodeId,
                                               Map<String, String> labels,
                                               Option<TakenSlot> chosenSlot,
                                               Option<Set<String>> mintTimePeers) {
        return whileAdmitted(nodeId.id(), () -> addAdmittedNode(nodeId, labels, chosenSlot, mintTimePeers));
    }

    private Promise<NodeId> addAdmittedNode(NodeId nodeId,
                                            Map<String, String> labels,
                                            Option<TakenSlot> chosenSlot,
                                            Option<Set<String>> mintTimePeers) {
        if (nodes.containsKey(nodeId.id())) {
            return EnvironmentError.operationNotSupported("Node identity already exists: " + nodeId.id()).promise();
        }

        var slotOpt = chosenSlot.orElse(() -> Option.option(availableSlots.poll()).map(free -> TakenSlot.takenSlot(free,
                                                                                                                   true)));

        if (slotOpt.isEmpty()) {
            log.warn("Slot pool exhausted — no available ports for new node");

            return EnvironmentError.operationNotSupported("No available port slots for new node").promise();
        }

        var taken = slotOpt.unwrap();
        var slot = taken.slot();
        var port = basePort + slot * portStride;
        var mgmtPort = baseMgmtPort + slot * portStride;
        var appHttpPort = baseAppHttpPort + slot * portStride;
        var advertised = withSeamLabels(labels);
        var info = advertised.isEmpty()
                   ? NodeInfo.nodeInfo(nodeId, nodeAddress("localhost", port).unwrap())
                   : NodeInfo.nodeInfo(nodeId, nodeAddress("localhost", port).unwrap(), advertised);

        log.info("Adding new node {} on port {} labels={}", nodeId.id(), port, advertised);
        slotsByNodeId.put(nodeId.id(), slot);
        lastSlotByNodeId.put(nodeId.id(), slot);
        nodeInfos.put(nodeId.id(), info);
        var allNodes = configuredPeerList(nodeId, mintTimePeers);

        return createNode(nodeId, port, mgmtPort, appHttpPort, allNodes, false).fold(cause -> refusedNode(nodeId,
                                                                                                          taken,
                                                                                                          cause),
                                                                                     node -> startAddedNode(nodeId, node));
    }

    /// #3923: a node that could not be constructed has nothing to stop. BER: what was registered for it is undone, as [#removeAndStop]
    /// does, so it is no peer of a later node and a slot it took from the pool is free again.
    private Promise<NodeId> refusedNode(NodeId nodeId, TakenSlot taken, Cause cause) {
        log.error("Node {} could not be created: {}", nodeId.id(), cause.message());
        unregister(nodeId.id()).filter(_ -> taken.fromPool()).onPresent(availableSlots::offer);

        return cause.promise();
    }

    /// The slot of a node being added. `fromPool` is false for a same-address relaunch that takes the slot before the killed node's stop has
    /// given it back: that stop still does, so a refused relaunch must not give it back as well.
    private record TakenSlot(int slot, boolean fromPool) {
        static TakenSlot takenSlot(int slot, boolean fromPool) {
            return new TakenSlot(slot, fromPool);
        }
    }

    private Promise<NodeId> startAddedNode(NodeId nodeId, AetherNode node) {
        register(nodes, nodeId.id(), node);
        failStopOnMarkerRefusal(nodeId.id(), node);

        return node.start()
                   .map(_ -> nodeId)
                   .onSuccess(_ -> log.info("Node {} joined the cluster",
                                            nodeId.id()));
    }

    /// TEST SEAM (#1543 F) — see [#versionLabel]. Applies to nodes booted after the call; running nodes keep theirs.
    public EmberCluster nodeVersion(String version) {
        versionLabel = version;

        return this;
    }

    /// TEST SEAM (#2981 step 6) — see [#wireGenerationLabel]. Applies to nodes booted after the call; running nodes keep theirs.
    public EmberCluster nodeWireGeneration(String generation) {
        wireGenerationLabel = generation;

        return this;
    }

    private Map<String, String> withSeamLabels(Map<String, String> labels) {
        return withSeamLabel(withSeamLabel(labels, NodeInfo.LABEL_VERSION, versionLabel),
                             NodeInfo.LABEL_WIRE_GENERATION,
                             wireGenerationLabel);
    }

    private static Map<String, String> withSeamLabel(Map<String, String> labels, String key, String value) {
        if (value.isEmpty() || labels.containsKey(key)) {
            return labels;
        }

        var labelled = new java.util.HashMap<>(labels);

        labelled.put(key, value);

        return Map.copyOf(labelled);
    }

    /// The core list a new node is configured with: the full current list, or only `mintTimePeers` plus the node
    /// itself (see [#addCoreNode(String, Set)]).
    private List<NodeInfo> configuredPeerList(NodeId self, Option<Set<String>> mintTimePeers) {
        return nodeInfos.values()
                        .stream()
                        .filter(peer -> mintTimePeers.map(ids -> ids.contains(peer.id().id()) || peer.id()
                                                                                                     .equals(self))
                                                     .or(true))
                        .collect(Collectors.toCollection(ArrayList::new));
    }

    /// [#killNode(String, boolean)] with `graceful` set.
    public Promise<Unit> killNode(String nodeIdStr) {
        return killNode(nodeIdStr, true);
    }

    /// Black-hole fault injection (silent death) — distinct from [#killNode]. The node stays
    /// registered in the cluster and its QUIC channels stay OPEN, but it silently drops all
    /// inbound and outbound application traffic (SWIM probes/acks, ClusterSync ping/pong,
    /// consensus). Peers continue to believe the link is connected, exactly as after a hard
    /// `docker kill` with QUIC MAX_IDLE_TIMEOUT disabled. Reproduces the Docker-only
    /// silent-death failure-detection bug on the fast in-process loop.
    public Promise<Unit> blackhole(String nodeIdStr) {
        return Option.option(nodes.get(nodeIdStr))
                     .onPresent(node -> log.info("Black-holing node {} (silent death; channels stay open)",
                                                 nodeIdStr))
                     .onPresent(node -> node.blackhole(true))
                     .map(_ -> Promise.success(Unit.unit()))
                     .or(() -> nodeNotFound(nodeIdStr));
    }

    private static final Cause NULL_NODE_ID = org.pragmatica.lang.utils.Causes.cause("killNode needs a node id, got null");

    /// Stop and remove the node. Resolves successfully only when the node HAS stopped (#3791): a stop that outlasts its bound
    /// (the node timeout, graceful or forced alike: `graceful` only names the stop in the log) or fails resolves as a failure naming the node and the bound, and the node
    /// may still be running with its ports bound. A node another path is already stopping is awaited under the same bound. An id
    /// not in the registry, or one the node was already gone for, has nothing to stop and resolves successfully; a null id fails.
    public Promise<Unit> killNode(String nodeIdStr, boolean graceful) {
        return Option.option(nodeIdStr)
                     .map(id -> killRegisteredOrInFlight(id, graceful))
                     .or(NULL_NODE_ID::promise);
    }

    /// The stop this call answers for: the one it starts by removing the node from the registry, or else the one another path (a
    /// concurrent kill, a self-drain) already has in flight for that id. With neither there is nothing to stop ([#nodeNotFound]).
    private Promise<Unit> killRegisteredOrInFlight(String nodeIdStr, boolean graceful) {
        return Option.option(nodes.get(nodeIdStr))
                     .map(node -> removeAndStop(nodeIdStr, node, graceful))
                     .orElse(() -> inFlightStopOf(nodeIdStr))
                     .map(stop -> stoppedWithinBound(nodeIdStr, stop))
                     .or(() -> nodeNotFound(nodeIdStr));
    }

    /// An id that is not in the registry and has no stop in flight has nothing to stop: success, so a repeated kill and a provisioner
    /// terminate are idempotent (#3791 S3; pinned by `EmberClusterStopBoundTest#killNode_ofAnIdNotInTheRegistry_succeeds_nothingToStop`).
    private Promise<Unit> nodeNotFound(String nodeIdStr) {
        log.warn("Node {} not found", nodeIdStr);

        return Promise.success(Unit.unit());
    }

    /// The stop's outcome under [#NODE_TIMEOUT], the bound every node stop gets (cluster stop, rollback, self-drain). The result FAILS when
    /// the bound expires (the node may still be running) or the stop fails, naming the node and the bound (#3791); the caller decides
    /// whether that matters, as the self-exit path does. The bound is on a copy: the stop itself stays tracked in [#stops]
    /// until it succeeds. A forced kill used to get one second, which a real node's stop (its HTTP listener close alone may take two) never
    /// met; with the expiry swallowed that was invisible, and a bound a stop cannot meet only turns every kill into a failure.
    private Promise<Unit> stoppedWithinBound(String nodeIdStr, Promise<Unit> stop) {
        return bounded(stop, nodeTimeout).mapError(cause -> NodeNotStopped.nodeNotStopped(nodeIdStr, nodeTimeout, cause))
                      .onFailure(cause -> log.warn("Kill of node {} failed: {}",
                                                   nodeIdStr,
                                                   cause.message()));
    }

    /// The node's own stop promise (unbounded). The order is the rule of [#stops]: the stop is recorded, the node leaves the registry, the
    /// stop begins, on this thread (#3923). When another path has recorded the node's stop already, that path takes the node out and this
    /// is the stop it began.
    private Promise<Unit> removeAndStop(String nodeIdStr, AetherNode node, boolean graceful) {
        return recordedStop(node, () -> removedAndStopped(nodeIdStr, node, graceful));
    }

    private Promise<Unit> removedAndStopped(String nodeIdStr, AetherNode node, boolean graceful) {
        // False when the node has stopped and left meanwhile: its id may be another node's by now, so its slot is not touched.
        var removed = forget(only(node));

        log.info("{} node {}",
                 graceful
                 ? "Stopping"
                 : "Force-killing",
                 nodeIdStr);
        var slotOpt = removed
                      ? unregister(nodeIdStr)
                      : Option.<Integer> none();

        return stopped(node).onSuccess(_ -> slotOpt.onPresent(availableSlots::offer))
                      .onSuccess(_ -> log.info("Node {} removed from cluster", nodeIdStr));
    }

    /// Drops the node's info, tags and slot assignment, and returns the slot, which the caller gives back once it is free.
    private Option<Integer> unregister(String nodeIdStr) {
        nodeInfos.remove(nodeIdStr);
        instanceTags.remove(nodeIdStr);

        return Option.option(slotsByNodeId.remove(nodeIdStr));
    }

    public int targetClusterSize() {
        return targetClusterSize;
    }

    public int effectiveClusterSize() {
        return targetClusterSize;
    }

    /// The running node whose own [AetherNode#isLeader] holds — the same self-claim
    /// (`LeaderElectionContext.isLeader`: committed leader equals `self`) every leader-bound route
    /// answers from. Empty while no running node claims leadership.
    ///
    /// #1070 review B1 — this used to be `nodes.values().stream().findFirst()` → [AetherNode#leader]: the
    /// leader VIEW of whichever node `ConcurrentHashMap` iterates first. Fixed membership hid the
    /// defect; after [#addNode] the first entry can be the newborn, which holds no leader view yet, so
    /// [#getLeaderManagementPort] and [#status] answered "no leader" from a node that had not joined
    /// while the real leader was running, and probes reading membership through the same entry counted
    /// the newborn's seeded core set as a completed scale-up.
    public Option<String> currentLeader() {
        var claimant = nodes.values().stream().filter(AetherNode::isLeader).findFirst();

        return Option.from(claimant)
                     .map(AetherNode::self)
                     .map(NodeId::id);
    }

    public ClusterStatus status() {
        var leaderId = currentLeader();
        var nodeStatuses = nodes.entrySet().stream().map(entry -> toNodeStatus(entry, leaderId)).toList();

        return new ClusterStatus(nodeStatuses, leaderId.or("none"));
    }

    private NodeStatus toNodeStatus(Map.Entry<String, AetherNode> entry, Option<String> leaderId) {
        var clusterPort = nodeInfos.get(entry.getKey()).address().port();

        return new NodeStatus(entry.getKey(),
                              clusterPort,
                              baseMgmtPort + (clusterPort - basePort),
                              observedState(entry.getValue()),
                              leaderId.map(entry.getKey()::equals).or(false));
    }

    /// #727 review B1 — [NodeStatus#state] used to be the string literal `"healthy"`, passed in
    /// unconditionally with no code path able to produce any other value. Every node in every status
    /// answer, every `/api/nodes/status` body and every failing test's state dump therefore read
    /// `healthy`, including a node that never formed. A diagnostic that fabricates its own evidence is
    /// worse than one that omits the field: the reader of the next formation stall sees `leader=none`
    /// beside three healthy nodes and looks in the wrong place.
    ///
    /// The value is now read from the node: [AetherNode#isReady] is `clusterNode.isActive()`, the same
    /// consensus-active sample the readiness pong answers from. It is named for what it measures —
    /// [#STATE_ACTIVE] means consensus-active, NOT "healthy in every respect" — because the next
    /// unqualified word here would be the same defect again.
    private static String observedState(AetherNode node) {
        return node.isReady()
               ? STATE_ACTIVE
               : STATE_INACTIVE;
    }

    public Option<AetherNode> getNode(String nodeIdStr) {
        return Option.option(nodes.get(nodeIdStr));
    }

    /// TEST SEAM (#644 contract test) — the created-but-never-started instance for a held-back id,
    /// while it is still held back ([#startHeldBackNodes] moves it into [#getNode]'s view). Lets a
    /// test observe what a constructed-but-unstarted node holds (it must hold NO armed periodic
    /// work) without reaching into this class's private state.
    public Option<AetherNode> heldBackNode(String nodeIdStr) {
        return Option.option(heldBackNodes.get(nodeIdStr));
    }

    /// TEST SEAM (#4251) — the TimeoutsConfig this harness built for a node when it created it: the defaults plus every
    /// `with*ForNewNodes` override in force at that moment, or none for an id it never created. Lets a test pin that a
    /// seam such as [#withPingIntervalForNewNodes] reached the node it configures. Kept after the node is removed; the
    /// latest creation wins for a reused NodeId. Harness-scoped; production paths never call this.
    public Option<TimeoutsConfig> timeoutsOf(String nodeIdStr) {
        return Option.option(timeoutsByNodeId.get(nodeIdStr));
    }

    public List<AetherNode> allNodes() {
        return new ArrayList<>(nodes.values());
    }

    public int nodeCount() {
        return nodes.size();
    }

    public Option<Integer> getLeaderManagementPort() {
        return currentLeader().flatMap(leaderId -> Option.option(nodeInfos.get(leaderId)))
                            .map(info -> baseMgmtPort + (info.address()
                                                             .port() - basePort));
    }

    public int getAppHttpPort() {
        return baseAppHttpPort;
    }

    public List<NodeInfo> getNodeInfos() {
        return List.copyOf(nodeInfos.values());
    }

    public List<Integer> getAvailableAppHttpPorts() {
        return nodes.entrySet()
                    .stream()
                    .filter(entry -> entry.getValue()
                                          .appHttpServer()
                                          .isRouteReady())
                    .map(entry -> slotsByNodeId.get(entry.getKey()))
                    .filter(slot -> slot != null)
                    .map(slot -> baseAppHttpPort + slot * portStride)
                    .sorted()
                    .toList();
    }

    private static TlsConfig buildForgeQuicTls(NodeId nodeId, CertificateProvider provider) {
        return TlsConfig.fromProvider(provider,
                                      nodeId.id(),
                                      "localhost")
                        .unwrap();
    }

    // #491 pinned convergence variant — raised timeouts applied when [#withRaisedSwimTimeouts] was set.
    // hello ×10 (5s→50s) so the transport stale-link eviction (staleness ~ helloTimeout×3) cannot fire
    // inside the transient PASSIVE window; SWIM suspect 10s→60s so LIVE survivors are not marked DEAD;
    // membership split 15s→60s so the minority does not self-fence during the same window.
    private static final TimeSpan RAISED_HELLO_TIMEOUT = timeSpan(50).seconds();
    private static final TimeoutsConfig RAISED_TIMEOUTS = raisedSwimTimeoutsConfig();

    private static final Option<MembershipConfig> RAISED_MEMBERSHIP = Option.some(new MembershipConfig(timeSpan(60).seconds()));

    private static TimeoutsConfig raisedSwimTimeoutsConfig() {
        var defaults = TimeoutsConfig.timeoutsConfig();
        var swim = new TimeoutsConfig.SwimTimeouts(defaults.swim().period(),
                                                   defaults.swim().probeTimeout(),
                                                   timeSpan(60).seconds());

        return new TimeoutsConfig(defaults.invocation(),
                                  defaults.forwarding(),
                                  defaults.deployment(),
                                  defaults.cluster(),
                                  defaults.election(),
                                  swim,
                                  defaults.observability(),
                                  defaults.dht(),
                                  defaults.scaling(),
                                  defaults.storageMaintenance());
    }

    private static TimeoutsConfig withAbsence(TimeoutsConfig base,
                                              Option<TimeSpan> core,
                                              Option<TimeSpan> community,
                                              Option<TimeSpan> ping) {
        var cluster = base.cluster();
        var coreWindow = core.or(cluster.coreAbsence());
        var communityWindow = community.or(cluster.communityAbsence());

        return new TimeoutsConfig(base.invocation(),
                                  base.forwarding(),
                                  base.deployment(),
                                  new TimeoutsConfig.ClusterTimeouts(cluster.hello(),
                                                                     cluster.reconciliationInterval(),
                                                                     ping.or(cluster.pingInterval()),
                                                                     cluster.channelProtection(),
                                                                     coreWindow,
                                                                     communityWindow,
                                                                     cluster.offlineBufferCap()),
                                  base.election(),
                                  base.swim(),
                                  base.observability(),
                                  base.dht(),
                                  base.scaling(),
                                  base.storageMaintenance());
    }

    private static TimeoutsConfig withReconciliation(TimeoutsConfig base, Option<TimeSpan> interval) {
        var d = base.deployment();
        var deployment = new TimeoutsConfig.DeploymentTimeouts(d.loading(),
                                                               d.activating(),
                                                               d.deactivating(),
                                                               d.unloading(),
                                                               d.activationChain(),
                                                               d.transitionRetryDelay(),
                                                               interval.or(d.reconciliationInterval()),
                                                               d.maxLifecycleRetries(),
                                                               d.applyDeadline(),
                                                               d.applySchemaPauseMax());

        return new TimeoutsConfig(base.invocation(),
                                  base.forwarding(),
                                  deployment,
                                  base.cluster(),
                                  base.election(),
                                  base.swim(),
                                  base.observability(),
                                  base.dht(),
                                  base.scaling(),
                                  base.storageMaintenance());
    }

    /// The constructed node, or why there is none: a refusal, or a throw out of the construction, which gives up what it had taken itself.
    private Result<AetherNode> createNode(NodeId nodeId,
                                          int port,
                                          int mgmtPort,
                                          int appHttpPort,
                                          List<NodeInfo> coreNodes,
                                          boolean activationGated) {
        var raised = raisedSwimTimeouts.get();
        var helloTimeout = raised
                           ? RAISED_HELLO_TIMEOUT
                           : TopologyConfig.DEFAULT_HELLO_TIMEOUT;
        var baseTimeouts = raised
                           ? RAISED_TIMEOUTS
                           : TimeoutsConfig.timeoutsConfig();
        var nodeTimeouts = withReconciliation(withAbsence(baseTimeouts,
                                                          coreAbsence.get(),
                                                          communityAbsence.get(),
                                                          pingInterval.get()),
                                              reconciliationInterval.get());
        Option<MembershipConfig> membership = raised
                                              ? RAISED_MEMBERSHIP
                                              : Option.empty();
        var topology = new TopologyConfig(nodeId,
                                          targetClusterSize,
                                          timeSpan(1).seconds(),
                                          timeSpan(10).seconds(),
                                          helloTimeout,
                                          coreNodes,
                                          Option.empty(),
                                          BackoffConfig.DEFAULT,
                                          coreMax,
                                          targetClusterSize);
        var certificateProvider = SelfSignedCertificateProvider.selfSignedCertificateProvider(clusterSecret.get()).unwrap();
        var quicTls = buildForgeQuicTls(nodeId, certificateProvider);
        var config = new AetherNodeConfig(topology,
                                          protocolOf(nodeId),
                                          SliceActionConfig.sliceActionConfig(),
                                          sliceConfig.get(),
                                          mgmtPort,
                                          dhtReplication.get(),
                                          DHTConfig.CACHE_DEFAULT,
                                          Option.empty(),
                                          quicTls,
                                          appHttpConfigFor(appHttpPort),
                                          ControllerConfig.forgeDefaults(),
                                          Option.some(nodeConfiguration(nodeId)),
                                          Option.some(emberEnvironment()),
                                          AutoHealConfig.DEFAULT,
                                          observability,
                                          DeploymentAtomicity.ALL_OR_NOTHING,
                                          activationGated,
                                          nodeTimeouts,
                                          Option.some(certificateProvider),
                                          Option.empty(),
                                          AetherNodeConfig.DeploymentDefaults.DEFAULT,
                                          HttpProtocol.H1,
                                          perNodeStorageConfig(nodeId),
                                          kvBackupConfig(nodeId),
                                          membership,
        // membership-config override: raised split-timeout ONLY for the #491 pinned convergence variant
        // (via withRaisedSwimTimeouts); otherwise none — forge nodes use MembershipConfig defaults
                                          streamingConfigOf(nodeId),
        // #298 — in-process nodes never pass through Main, so no cluster
        // name is stamped and the fleet cap stays inert here. Forge has no
        // cloud provider to cap in the first place.
                                          Option.empty(),
        // #253 — forge/Ember nodes don't exercise storage encryption; opt-in only.
                                          Option.empty(),
        // #957 — no [alerts] section in-process; AlertManager falls back to the shipped
        // defaults (damping at AlertConfig.DEFAULT_HYSTERESIS_MARGIN, webhooks disabled).
                                          Option.empty(),
        // #980 — the SAME secret the certificate provider two statements up was built from, so an
        // in-process node derives its bootstrap admin key exactly as a production node does rather
        // than falling back to a random one. An Ember harness that diverged here would be a fixture
        // encoding different behaviour from the code it exists to exercise.
                                          Option.some(new String(clusterSecret.get(), StandardCharsets.UTF_8))).withDeploymentEngine(engineOf(nodeId));

        lastNodeConfig.set(Option.some(config));
        timeoutsByNodeId.put(nodeId.id(), nodeTimeouts);
        // Single-JVM hosting: when this node would exit (drain complete, or its identity refused by the
        // cluster), do NOT halt the JVM (would kill all other in-process nodes). Record the exit code
        // the process would have exited with, then stop the node gracefully and remove it from the
        // cluster's registry instead.
        return Result.lift(() -> nodeFactory.apply(config,
                                                   code -> onNodeExit(nodeId.id(),
                                                                      code)))
                     .flatMap(created -> created)
                     .map(this::publicationHoldApplied);
    }

    private AetherNode publicationHoldApplied(AetherNode node) {
        if (routePublicationHeld.get()) {
            node.appHttpServer().httpRoutePublisher().onPresent(HttpRoutePublisher::holdRoutePublication);
        }

        return node;
    }

    /// Per-node `storageConfig` map for [#createNode]. When a writable base dir was set via
    /// [#withDataBaseDir] (opt-in), each node gets an `artifacts` [StorageConfig] whose `diskPath` is
    /// `<baseDir>/<nodeId>/storage` — turning the artifact disk tier AND the per-partition stream WAL
    /// (`<...>/stream-segments/<nodeId>/wal`) writable so streaming runs crash-durable. The id-keyed
    /// dir is restart-stable: [#start] after [#stop] regenerates the same `<nodeIdPrefix>-<i>` ids, so
    /// each node reuses its dir and the WAL/segments survive the restart. Without it, the same shape is
    /// rooted at [#unwritableStorageBaseDir] (#1276), which cannot be created → WAL off, as before.
    /// #1212 — the durable first-boot marker for one node.
    ///
    /// `creationAsserted` is unconditionally TRUE, and that is correct rather than lazy: [#createNode]
    /// is the ONLY construction path in this harness, and every node reaching it is being created now.
    /// The assertion is consulted ONLY when no marker file exists — an existing marker always wins —
    /// so a rebuilt node under an old node id reads its previous `PARTICIPATED` and stays on the
    /// conservative bound. Prefers the opt-in [#withDataBaseDir] location when a test set one, so a
    /// node's marker sits with the rest of its durable state.
    private Option<ParticipationMarker> participationMarker(NodeId nodeId) {
        var configured = dataBaseDir.get();
        var base = configured.isPresent()
                   ? configured
                   : participationMarkerBase();

        return base.map(dir -> dir.resolve(nodeId.id())
                                  .resolve(".aether-participation"))
                   .map(path -> ParticipationMarker.fileBacked(path, true));
    }

    /// #2429 — the node's identity ledger, beside its participation marker and for the same reason: the id-keyed directory is
    /// restart-stable, so a node that is stopped and started again (an operator restarting a container) loads what it had
    /// retired before. A directory that does not exist yet is a node being created now, which is exactly what a first
    /// start of a harness node is. [Option#none] when no base directory exists: the node then derives its own location.
    Option<Path> identityLedgerFile(NodeId nodeId) {
        var configured = dataBaseDir.get();
        var base = configured.isPresent()
                   ? configured
                   : participationMarkerBase();

        return base.map(dir -> dir.resolve(nodeId.id())
                                  .resolve(".aether-identity")
                                  .resolve("ledger"));
    }

    /// [Option#none] when the temp dir cannot be created — the nodes then get no marker at all and
    /// fall back to the amnesiac's adoption bound, which is #1171's behaviour. A harness that cannot
    /// write to the temp dir should degrade to "slower to form quorum", never to "unsafe".
    ///
    /// Package-visible so a test can check where the marker dir lives and that nothing is created before first use.
    synchronized Option<Path> participationMarkerBase() {
        participationMarkerBaseDir = participationMarkerBaseDir.orElse(() -> createHarnessTempDir("ember-participation-"));

        return participationMarkerBaseDir;
    }

    /// A fresh temp dir under the [#harnessTempRoot] when one is set, else under `java.io.tmpdir`; [Option#none] when it
    /// cannot be created.
    private Option<Path> createHarnessTempDir(String prefix) {
        try {
            return Option.some(harnessTempRoot.get()
                                              .isPresent()
                               ? Files.createTempDirectory(harnessTempRoot.get().unwrap(),
                                                           prefix)
                               : Files.createTempDirectory(prefix));
        } catch (IOException e) {
            return Option.none();
        }
    }

    /// Only the initial nodes that [#start] actually starts carry `cluster.genesis_voters` (#1526):
    /// genesis forms only when every member of its roster announces it, so a held-back node is not a
    /// genesis member. Like a node added later, it joins the formed electorate (it announces itself, a
    /// formed core answers) and is voted in through a Rabia §4 add command. Consensus state is
    /// in-memory (owner ruling, session 28), so no consensus storage path is injected.
    private ConfigurationProvider nodeConfiguration(NodeId nodeId) {
        var genesisIds = java.util.stream.IntStream.rangeClosed(1, initialClusterSize)
                                                   .mapToObj(index -> nodeIdPrefix + "-" + index)
                                                   .filter(id -> !genesisExcluded.contains(id))
                                                   .toList();
        var builder = ConfigurationProvider.builder();

        if (genesisIds.contains(nodeId.id())) {
            builder = builder.withSource(new org.pragmatica.config.source.MapConfigSource("ember-node-consensus",
                                                                                          Map.of("cluster.genesis_voters",
                                                                                                 String.join(",",
                                                                                                             genesisIds)),
                                                                                          Integer.MAX_VALUE));
        }

        configProvider.onPresent(builder::withSource);
        testConfigSource.get().onPresent(builder::withSource);

        return builder.build();
    }

    Map<String, StorageConfig> perNodeStorageConfig(NodeId nodeId) {
        return dataBaseDir.get()
                          .orElse(this::unwritableStorageBase)
                          .map(base -> artifactsStorageConfig(base, nodeId))
                          .or(Map.of());
    }

    /// The current [#unwritableStorageBaseDir], creating it on first use. Package-visible so a test can
    /// check where nodes are rooted and that [#stop] removes it.
    Option<Path> unwritableStorageBase() {
        return unwritableStorageBaseDir.updateAndGet(current -> current.orElse(this::createUnwritableStorageBaseDir));
    }

    /// Delete the [#unwritableStorageBaseDir] this cluster created, if any: the blocker file and the temp
    /// dir holding it. Nothing else can exist there, because the blocker is a file.
    private void releaseUnwritableStorageBase() {
        unwritableStorageBaseDir.getAndSet(Option.none()).onPresent(EmberCluster::deleteUnwritableStorageBaseDir);
    }

    private static void deleteUnwritableStorageBaseDir(Path blocker) {
        try {
            Files.deleteIfExists(blocker);
            Files.deleteIfExists(blocker.getParent());
        } catch (IOException e) {
            log.warn("Could not delete Ember storage temp dir {}: {}", blocker.getParent(), e.getMessage());
        }
    }

    /// [Option#none] when the temp dir cannot be created — the nodes then get the empty `storageConfig`
    /// and the production default, which is the pre-#1276 behaviour.
    private Option<Path> createUnwritableStorageBaseDir() {
        return createHarnessTempDir("ember-storage-").flatMap(EmberCluster::writeStorageBlocker);
    }

    private static Option<Path> writeStorageBlocker(Path dir) {
        try {
            var blocker = dir.resolve("not-a-directory");

            Files.writeString(blocker, "#1276: storage roots under this file cannot be created");

            return Option.some(blocker);
        } catch (IOException e) {
            return Option.none();
        }
    }

    private static Map<String, StorageConfig> artifactsStorageConfig(Path base, NodeId nodeId) {
        var nodeDir = base.resolve(nodeId.id());
        var defaults = StorageConfig.storageConfig();
        var config = StorageConfig.storageConfig(defaults.memoryMaxBytes(),
                                                 defaults.diskMaxBytes(),
                                                 nodeDir.resolve("storage").toString(),
                                                 nodeDir.resolve("metadata-snapshots").toString(),
                                                 defaults.snapshotMutationThreshold(),
                                                 defaults.snapshotMaxInterval(),
                                                 defaults.snapshotRetentionCount());

        return Map.of("artifacts", config);
    }

    /// Package-visible so a test can fire a node's exit callback over a fake node.
    void onNodeExit(String nodeIdStr, int exitCode) {
        handleSelfDrain(nodeIdStr, exitCode);
    }

    /// The process exit code a node exited with in this harness (`AetherNode.EXIT_DRAINED`,
    /// `AetherNode.EXIT_IDENTITY_REFUSED`, ...), or none while it has not exited. Kept after the node is
    /// removed, so a test can read why a node left.
    public Option<Integer> exitCodeOf(String nodeIdStr) {
        return Option.option(exitCodes.get(nodeIdStr));
    }

    /// #3173/#3174: the exit is reported (`exitCodeOf`) only after the node's stop RESOLVED, however late: the exit is recorded
    /// off the node's own stop promise, not the bounded copy, so a stop that outlives [#NODE_TIMEOUT] and resolves later still
    /// reports. While it has not resolved the node is unreported, and an expiry is logged. A node already out of the registry
    /// has its stop in flight on another path (`killNode`, an earlier exit): the exit waits for that stop. Only a node with
    /// no stop in flight at all is reported at once.
    private void handleSelfDrain(String nodeIdStr, int exitCode) {
        Option.option(nodes.get(nodeIdStr))
              .map(node -> removeAndStop(nodeIdStr, node, true))
              .onPresent(stop -> reportWhenResolved(nodeIdStr, exitCode, stop))
              .onPresent(stop -> bounded(stop, nodeTimeout).onFailure(cause -> log.warn("Self-drain stop of {} did not resolve, exit {} not reported until it does: {}",
                                                                                        nodeIdStr,
                                                                                        exitCode,
                                                                                        cause.message())))
              .onEmpty(() -> reportAfterInFlightStop(nodeIdStr, exitCode));
    }

    private void reportAfterInFlightStop(String nodeIdStr, int exitCode) {
        inFlightStopOf(nodeIdStr).onPresent(stop -> reportWhenResolved(nodeIdStr, exitCode, stop))
                      .onEmpty(() -> exitCodes.put(nodeIdStr, exitCode));
    }

    private void reportWhenResolved(String nodeIdStr, int exitCode, Promise<Unit> stop) {
        stop.onSuccess(_ -> exitCodes.put(nodeIdStr, exitCode));
    }

    public List<NodeMetrics> nodeMetrics() {
        var leaderId = currentLeader().or("");
        var leaderNode = nodes.get(leaderId);

        if (leaderNode == null) {
            if (nodes.isEmpty()) {
                return List.of();
            }

            leaderNode = nodes.values().iterator().next();
        }

        var allMetrics = leaderNode.metricsCollector().allMetrics();

        return allMetrics.entrySet()
                         .stream()
                         .map(entry -> toNodeMetrics(entry.getKey().id(),
                                                     entry.getValue(),
                                                     leaderId))
                         .toList();
    }

    public AetherAggregates aetherAggregates() {
        var leaderId = currentLeader().or("");
        var leaderNode = nodes.get(leaderId);

        if (leaderNode == null) {
            if (nodes.isEmpty()) {
                return new AetherAggregates(0, 1.0, 0, 0, 0, 0);
            }

            leaderNode = nodes.values().iterator().next();
        }

        var allNodeMetrics = leaderNode.metricsCollector().allMetrics();
        long totalInvocations = 0;
        long totalSuccess = 0;
        long totalFailure = 0;
        double totalDurationNs = 0.0;

        for (var nodeMetrics : allNodeMetrics.values()) {
            for (var entry : nodeMetrics.entrySet()) {
                var key = entry.getKey();

                if (!key.startsWith("inv|")) {
                    continue;
                }

                if (key.endsWith("|count")) {
                    totalInvocations += entry.getValue().longValue();
                } else if (key.endsWith("|success")) {
                    totalSuccess += entry.getValue().longValue();
                } else if (key.endsWith("|failure")) {
                    totalFailure += entry.getValue().longValue();
                } else if (key.endsWith("|totalNs")) {
                    totalDurationNs += entry.getValue();
                }
            }
        }

        long deltaInvocations = Math.max(0, totalInvocations - lastTotalInvocations);
        long deltaSuccess = Math.max(0, totalSuccess - lastTotalSuccess);
        double instantRps = deltaInvocations;
        double instantSuccessRate = deltaInvocations > 0
                                    ? (double) deltaSuccess / deltaInvocations
                                    : 1.0;
        double avgLatencyMs = totalInvocations > 0
                              ? totalDurationNs / totalInvocations / 1_000_000.0
                              : 0.0;

        emaRps = EMA_ALPHA * instantRps + (1 - EMA_ALPHA) * emaRps;
        emaSuccessRate = EMA_ALPHA * instantSuccessRate + (1 - EMA_ALPHA) * emaSuccessRate;
        emaAvgLatencyMs = EMA_ALPHA * avgLatencyMs + (1 - EMA_ALPHA) * emaAvgLatencyMs;
        lastTotalInvocations = totalInvocations;
        lastTotalSuccess = totalSuccess;

        return new AetherAggregates(emaRps,
                                    emaSuccessRate * 100.0,
                                    emaAvgLatencyMs,
                                    totalInvocations,
                                    totalSuccess,
                                    totalFailure);
    }

    public List<InvocationDetail> invocationDetails() {
        var allNodeMetrics = leaderOrFirstNodeMetrics();

        if (allNodeMetrics.isEmpty()) {
            return List.of();
        }

        var aggregated = new HashMap<String, long[]>();

        for (var nodeMetrics : allNodeMetrics.values()) {
            for (var entry : nodeMetrics.entrySet()) {
                var key = entry.getKey();

                if (!key.startsWith("inv|")) {
                    continue;
                }

                var parts = key.split("\\|");

                if (parts.length != 4) {
                    continue;
                }

                var compositeKey = parts[1] + "|" + parts[2];
                var values = aggregated.computeIfAbsent(compositeKey, _ -> new long[4]);

                accumulateInvocationMetric(values, parts[3], entry.getValue());
            }
        }

        return aggregated.entrySet()
                         .stream()
                         .map(EmberCluster::toInvocationDetail)
                         .toList();
    }

    private static void accumulateInvocationMetric(long[] values, String suffix, double value) {
        switch (suffix) {
            case "count" -> values[0] += (long) value;
            case "success" -> values[1] += (long) value;
            case "failure" -> values[2] += (long) value;
            case "totalNs" -> values[3] += (long) value;
            default -> {}
        }
    }

    private static InvocationDetail toInvocationDetail(Map.Entry<String, long[]> entry) {
        var parts = entry.getKey().split("\\|", 2);
        var values = entry.getValue();
        var count = values[0];
        var avgMs = count > 0
                    ? (double) values[3] / count / 1_000_000.0
                    : 0.0;

        return new InvocationDetail(parts[0], parts[1], count, values[1], values[2], avgMs);
    }

    private Map<NodeId, Map<String, Double>> leaderOrFirstNodeMetrics() {
        var leaderId = currentLeader().or("");
        var leaderNode = nodes.get(leaderId);

        if (leaderNode == null) {
            if (nodes.isEmpty()) {
                return Map.of();
            }

            leaderNode = nodes.values().iterator().next();
        }

        return leaderNode.metricsCollector()
                         .allMetrics();
    }

    private NodeMetrics toNodeMetrics(String nodeId, Map<String, Double> metrics, String leaderId) {
        var cpuUsage = metrics.getOrDefault("cpu.usage", 0.0);
        var heapUsed = metrics.getOrDefault("heap.used", 0.0);
        var heapMax = metrics.getOrDefault("heap.max", 1.0);

        return new NodeMetrics(nodeId,
                               leaderId.equals(nodeId),
                               cpuUsage,
                               (long)(heapUsed / 1024 / 1024),
                               (long)(heapMax / 1024 / 1024));
    }

    public record NodeStatus(String id, int port, int mgmtPort, String state, boolean isLeader) {}

    /// #727 review B2 — a start failure's evidence, taken before the abort clears the cluster.
    ///
    /// @param status       what [EmberCluster#status] answered at the moment of failure
    /// @param nodeFailures node id -> the message of the cause that failed that node's `start()`;
    ///                     empty when the start failed without any node reporting a cause
    public record StartFailure(ClusterStatus status, Map<String, String> nodeFailures) {}

    public record ClusterStatus(List<NodeStatus> nodes, String leaderId) {}

    public record NodeMetrics(String nodeId, boolean isLeader, double cpuUsage, long heapUsedMb, long heapMaxMb) {}

    public record SliceStatus(String artifact, String state, List<SliceInstanceStatus> instances) {}

    public record SliceInstanceStatus(String nodeId, String state, String health) {}

    public record EventLogEntry(String type, String message) {}

    public record RollingRestartResponse(boolean success, String message) {}

    public record RollingRestartStatusResponse(boolean active) {}

    public record AetherAggregates(double rps,
                                   double successRate,
                                   double avgLatencyMs,
                                   long totalInvocations,
                                   long totalSuccess,
                                   long totalFailures) {}

    public record InvocationDetail(String artifact,
                                   String method,
                                   long count,
                                   long successCount,
                                   long failureCount,
                                   double avgLatencyMs) {}

    public List<SliceStatus> slicesStatus() {
        if (nodes.isEmpty()) {
            return List.of();
        }

        var node = nodes.values().iterator().next();

        return node.deploymentMap()
                   .allDeployments()
                   .stream()
                   .map(info -> new SliceStatus(info.artifact(),
                                                info.aggregateState().name(),
                                                info.instances()
                                                    .stream()
                                                    .map(i -> new SliceInstanceStatus(i.nodeId(),
                                                                                      i.state().name(),
                                                                                      i.state() == SliceState.ACTIVE
                                                                                      ? "HEALTHY"
                                                                                      : "UNHEALTHY"))
                                                    .toList()))
                   .toList();
    }

    public Promise<RollingRestartResponse> startRollingRestart(Consumer<EventLogEntry> eventLogger) {
        if (rollingRestartActive.compareAndSet(false, true)) {
            eventLogger.accept(new EventLogEntry("ROLLING_RESTART", "Rolling restart started"));
            log.info("Starting rolling restart cycle");
            scheduleNextCycle(eventLogger);

            return Promise.success(new RollingRestartResponse(true, "Rolling restart started"));
        }

        return Promise.success(new RollingRestartResponse(false, "Rolling restart already active"));
    }

    private void scheduleNextCycle(Consumer<EventLogEntry> eventLogger) {
        if (!rollingRestartActive.get()) {
            return;
        }

        rollingRestartTask.set(rollingRestartExecutor.schedule(() -> performRollingRestartCycle(eventLogger),
                                                               ROLLING_RESTART_DELAY_MS,
                                                               TimeUnit.MILLISECONDS));
    }

    private void performRollingRestartCycle(Consumer<EventLogEntry> eventLogger) {
        if (!rollingRestartActive.get() || nodes.isEmpty()) {
            return;
        }

        var nodeIds = new ArrayList<>(nodes.keySet());
        var targetNodeId = nodeIds.get(random.nextInt(nodeIds.size()));

        log.info("Rolling restart: killing node {}", targetNodeId);
        eventLogger.accept(new EventLogEntry("ROLLING_RESTART", "Killing node " + targetNodeId));
        killNode(targetNodeId).onSuccess(_ -> {
                                             eventLogger.accept(new EventLogEntry("ROLLING_RESTART",
                                                                                  "CDM auto-heal will replace node"));
                                             scheduleNextCycleWithDelay(eventLogger, ROLLING_RESTART_DELAY_MS * 2);
                                         })
                .onFailure(cause -> handleRollingRestartFailure(eventLogger, "kill node", cause));
    }

    private void scheduleNextCycleWithDelay(Consumer<EventLogEntry> eventLogger, long delayMs) {
        if (!rollingRestartActive.get()) {
            return;
        }

        rollingRestartTask.set(rollingRestartExecutor.schedule(() -> performRollingRestartCycle(eventLogger),
                                                               delayMs,
                                                               TimeUnit.MILLISECONDS));
    }

    private void handleRollingRestartFailure(Consumer<EventLogEntry> eventLogger, String operation, Cause cause) {
        log.error("Rolling restart: failed to {}: {}", operation, cause.message());
        eventLogger.accept(new EventLogEntry("ROLLING_RESTART_ERROR", "Failed to " + operation + ": " + cause.message()));
        scheduleNextCycle(eventLogger);
    }

    public Promise<RollingRestartResponse> stopRollingRestart(Consumer<EventLogEntry> eventLogger) {
        if (rollingRestartActive.compareAndSet(true, false)) {
            rollingRestartTask.cancel();
            eventLogger.accept(new EventLogEntry("ROLLING_RESTART", "Rolling restart stopped"));
            log.info("Rolling restart stopped");

            return Promise.success(new RollingRestartResponse(true, "Rolling restart stopped"));
        }

        return Promise.success(new RollingRestartResponse(false, "Rolling restart not active"));
    }

    public RollingRestartStatusResponse rollingRestartStatus() {
        return new RollingRestartStatusResponse(rollingRestartActive.get());
    }
}
