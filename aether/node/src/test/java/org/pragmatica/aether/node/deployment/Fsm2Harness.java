// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.ByteBuf;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.StreamingConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.deployment.membership.committed.OwnRecordRead;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.slice.SliceStore;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngineValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVNotificationRouter;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.ProtocolConfig;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.wiring.FsmTimers;
import org.pragmatica.aether.deployment.wiring.NodeFsmInterpreter;
import org.pragmatica.aether.deployment.wiring.SliceRuntimeAdapter;
import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.aether.deployment.config.ConfigNotificationManager;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.swim.SwimConfig;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.awaitility.Awaitility.await;

/// The production assembly of the deployment wiring over a real `KVStore` applier, minus the slice runtime: the same `DeploymentWiring`,
/// `Fsm2Routes`, `Fsm2System`, route table and boot-token registry that `AetherNode` builds, with a real notification router and a store that
/// commits batches at increasing slots (so notifications carry revisions). Slice execution needs a slice store and is covered where the tests
/// provide one; the routes, gates and drivers need none.
final class Fsm2Harness implements AutoCloseable {
    static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    static final NodeId PEER = NodeId.nodeId("core-2").unwrap();
    static final LeaderValue LEADER = new LeaderValue(SELF, 3L);
    static final long SELF_TOKEN = 0xABCDL;

    final MessageRouter.MutableRouter router = MessageRouter.mutable();
    /// What a snapshot install restores: the store's deserializer reads this map, whatever the snapshot bytes (no codec in this rig).
    volatile Map<AetherKey, AetherValue> installing = Map.of();
    final KVStore<AetherKey, AetherValue> store = new KVStore<>(router, new Serializer() {
        @Override
        public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override
        @SuppressWarnings("unchecked")
        public <T> T read(ByteBuf buffer) {
            return (T) installing;
        }
    });
    private volatile List<SliceStore.LoadedSlice> loadedSlices = List.of();
    final AtomicLong slot = new AtomicLong();
    final BootTokens bootTokens = BootTokens.bootTokens(SELF_TOKEN);
    final ClusterNodeStub cluster = new ClusterNodeStub(SELF);
    final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    final List<Message> events = Collections.synchronizedList(new ArrayList<>());
    final List<OperatorWarning> warnings = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger selfReady = new AtomicInteger();
    /// Run on the node consumer after each `SelfReady` effect: a test that needs the consumer held (a backlog, a stalled stop) blocks in it.
    volatile Runnable selfReadyHook = () -> {};
    /// Run wherever the seams are sampled, which includes the cluster consumer at `Rebuild`: a test that needs that consumer held blocks in it.
    volatile Runnable countedCoresHook = () -> {};
    /// The membership `source` label per node the seams read (#3172); empty unless a test labels a node.
    final Map<NodeId, String> memberSources = new ConcurrentHashMap<>();
    /// Run wherever the member sources are sampled, after the labels were copied: a test that needs the cluster consumer held at `Rebuild`
    /// with the labels it had then blocks in it.
    volatile Runnable memberSourceHook = () -> {};
    /// The bound a stop gives each interpreter (design 7, 2b); the design's 10 s unless a test shortens it, before `assembled()`.
    private long stopWaitMs = NodeFsmInterpreter.STOP_WAIT_MS;
    private boolean defaultStopWait;
    final List<String> exits = Collections.synchronizedList(new ArrayList<>());
    /// Whether the node's drain runs, as the production wiring reads it.
    final AtomicBoolean draining = new AtomicBoolean();
    final EngineMarkerGuard guard;
    final DeploymentWiring wiring;
    final List<MessageRouter.Entry<?>> entries = new ArrayList<>();
    Option<Fsm2System> system = Option.none();
    private final boolean worker;

    /// How many times the seam poller has sampled the cluster's counted cores (one per sample).
    final AtomicInteger samples = new AtomicInteger();
    /// The engine the committed marker names: the engine the constructor was given unless a test commits a different one. The node itself is always FSM2.
    volatile DeploymentEngine markerEngine;
    /// An incarnation is committed while the marker is not (a pre-phase-3 cluster), when the marker is otherwise withheld.
    volatile boolean incarnationOnly;
    /// The timer service the interpreters and the seam cadence use; the shared scheduler unless a test substitutes a manual one.
    private FsmTimers.TimerService clock = FsmTimers.sharedScheduler();
    /// The consensus `applyTimeout` the node is configured with; the default unless a test sets another, before `assembled()`.
    private TimeSpan applyTimeout = ProtocolConfig.DEFAULT_APPLY_TIMEOUT;
    /// Whether the cluster's engine marker is committed; false holds the guard closed (WAITING) until a test commits it.
    final AtomicBoolean markerCommitted = new AtomicBoolean(true);
    /// The readiness condition the observer's entry edge reads when its signal arrives.
    final AtomicBoolean consensusReady = new AtomicBoolean(true);

    Fsm2Harness(DeploymentEngine markerEngine, boolean worker) {
        this(markerEngine, worker, true);
    }

    Fsm2Harness(DeploymentEngine markerEngine, boolean worker, boolean markerCommitted) {
        this(markerEngine, worker, markerCommitted, false);
    }

    /// The wiring built the way `AetherNode` builds it: through the production factory, which binds the store's own stamp accessors and builds the
    /// guard over the store's committed mirror. The guard then opens only when the engine marker and the incarnation are really committed.
    static Fsm2Harness production(DeploymentEngine markerEngine) {
        return new Fsm2Harness(markerEngine, false, true, true);
    }

    /// As [#production], for a worker: the production factory also registers the store's install listener for the node FSM (ruling D8).
    static Fsm2Harness productionWorker(DeploymentEngine markerEngine) {
        return new Fsm2Harness(markerEngine, true, true, true);
    }

    private Fsm2Harness(DeploymentEngine markerEngine, boolean worker, boolean markerCommitted, boolean production) {
        this.markerCommitted.set(markerCommitted);
        this.markerEngine = markerEngine;
        this.worker = worker;
        cluster.script = commands -> Promise.success(commitAll(commands));
        if (production) {
            this.wiring = DeploymentWiring.deploymentWiring(configFor(),
                                                            worker,
                                                            store,
                                                            AdmissionSeam.admissionSeam(bootTokens::tokenOf, _ -> 0L),
                                                            registry,
                                                            OperatorWarningSink.handingOffTo(warnings::add),
                                                            draining::get,
                                                            () -> exits.add("exit"),
                                                            cluster::apply);
            this.guard = wiring.guard();
        } else {
            this.guard = openGuard();
            this.wiring = DeploymentWiring.deploymentWiring(worker,
                                                            registry,
                                                            guard,
                                                            new DeploymentWiring.Node(SELF, () -> store.notificationRevision().or(0L), store::isReplaying, AdmissionSeam.admissionSeam(bootTokens::tokenOf, _ -> 0L), OwnRecordRead.unwired()),
                                                            () -> exits.add("own-departed"));
            DeploymentWiring.listeningForInstalls(wiring, store);
        }
    }

    /// A guard whose marker names `markerEngine`, so it is open for FSM2 (the gate's own rows are `EngineMarkerGuardTest`'s).
    private EngineMarkerGuard openGuard() {
        var guard = EngineMarkerGuard.engineMarkerGuard(SELF, 1_000L, new EngineMarkerGuard.Reader() {
            @Override
            public Option<DeploymentEngineValue> marker() {
                return markerCommitted.get()
                       ? Option.some(new DeploymentEngineValue(markerEngine, SELF, 1L))
                       : Option.none();
            }

            @Override
            public boolean incarnationPresent() {
                return markerCommitted.get() || incarnationOnly;
            }

            @Override
            public Option<LeaderValue> leader() {
                return Option.some(LEADER);
            }
        }, FsmTimers.sharedScheduler(), () -> 1L, OperatorWarningSink.handingOffTo(warnings::add), exits::add);

        guard.evaluate();

        return guard;
    }

    /// Shortens the stop bound; before `assembled()`.
    Fsm2Harness withStopWait(long ms) {
        stopWaitMs = ms;

        return this;
    }

    /// Builds the system through the one-argument factory, the one production calls, so its default bound is the one under test.
    Fsm2Harness withDefaultStopWait() {
        defaultStopWait = true;

        return this;
    }

    private void selfReadied() {
        selfReady.incrementAndGet();
        selfReadyHook.run();
    }

    /// Configures another consensus `applyTimeout`; before `assembled()`.
    Fsm2Harness withApplyTimeout(TimeSpan timeout) {
        applyTimeout = timeout;

        return this;
    }

    /// Substitutes the timer service; before `assembled()`.
    Fsm2Harness withClock(FsmTimers.TimerService timers) {
        clock = timers;

        return this;
    }

    private Set<NodeId> countedCores() {
        samples.incrementAndGet();
        countedCoresHook.run();

        return Set.of(SELF, PEER);
    }

    private Map<NodeId, String> memberSources() {
        var labels = Map.copyOf(memberSources);

        memberSourceHook.run();

        return labels;
    }

    /// The system of the other role (a worker's for a core, a core's for a worker), for a test that hands it to this wiring.
    Fsm2System foreignRoleSystem() {
        var c = collaborators();

        return Fsm2System.fsm2System(new Fsm2System.Collaborators(c.config(), c.process(), c.swim(), c.splitTimeout(), c.store(), c.cluster(), c.adapter(), c.loaded(), c.selfReady(), c.translator(), c.seamSources(), c.admissions(), c.dead(), c.guard(), c.clock(), !worker),
                                     stopWaitMs);
    }

    /// Builds the route table and the system the way `assembleNode` does, then starts the consumers.
    Fsm2Harness assembled() {
        var builder = KVNotificationRouter.<AetherKey, AetherValue> builder(AetherKey.class);

        wiring.registerKv(builder);
        entries.addAll(builder.build().asRouteEntries());
        wiring.registerEntries(entries, consensusReady::get);
        entries.addAll(wiring.guardEntries());
        entries.forEach(this::register);
        wiring.attach(defaultStopWait
                      ? Fsm2System.fsm2System(collaborators())
                      : Fsm2System.fsm2System(collaborators(), stopWaitMs));
        wiring.start();
        system = wiring.system();

        return this;
    }

    private static AetherNodeConfig configFor() {
        return configFor(ProtocolConfig.DEFAULT_APPLY_TIMEOUT);
    }

    private static AetherNodeConfig configFor(TimeSpan applyTimeout) {
        var defaults = ProtocolConfig.defaultConfig();

        return AetherNodeConfig.builder()
                               .self(SELF)
                               .coreNodes(List.of())
                               .managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
                               .sliceConfig(SliceConfig.sliceConfig())
                               .artifactRepo(DHTConfig.FULL)
                               .coreMax(3)
                               .appHttp(AppHttpConfig.appHttpConfig())
                               .tls(Option.none())
                               .quicTls(TlsConfig.selfSignedMutual())
                               .certificateProvider(Option.none())
                               .configProvider(Option.none())
                               .environment(Option.none())
                               .managementHttpProtocol(HttpProtocol.H1)
                               .storageConfig(Map.of())
                               .backupConfig(Option.none())
                               .membership(Option.none())
                               .streaming(StreamingConfig.streamingConfig())
                               .protocol(new ProtocolConfig(defaults.cleanupInterval(),
                                                            defaults.syncRetryInterval(),
                                                            defaults.removeOlderThanPhases(),
                                                            defaults.maxPendingBatches(),
                                                            applyTimeout,
                                                            defaults.decisionGapTimeout(),
                                                            defaults.participationMarker()))
                               .build();
    }

    private Fsm2System.Collaborators collaborators() {
        var config = configFor(applyTimeout);

        return new Fsm2System.Collaborators(config,
                                            new ProcessIncarnation(1L, SELF_TOKEN),
                                            SwimConfig.DEFAULT,
                                            TimeSpan.timeSpan(15).seconds(),
                                            store,
                                            () -> cluster,
                                            new SliceRuntimeAdapter.Collaborators(SELF, failingStore(), unregistering(), null, Option.none(), Option.none(), ConfigNotificationManager.configNotificationManager(), store, () -> cluster, System::currentTimeMillis, () -> OperatorWarningSink.logOnly()),
                                            Set::of,
                                            this::selfReadied,
                                            new EffectTranslator.Targets(SELF, events::add, () -> OperatorWarningSink.handingOffTo(warnings::add), registry, _ -> Promise.unitPromise()),
                                            new SeamPoller.Sources(this::countedCores,
                                                                   () -> Option.some(Set.of(SELF, PEER)),
                                                                   Set::of,
                                                                   () -> Option.some(Set.of(SELF, PEER)),
                                                                   () -> Option.some(Set.of(SELF, PEER)),
                                                                   Set::of,
                                                                   this::memberSources,
                                                                   Set::of,
                                                                   () -> Set.of(SELF, PEER),
                                                                   bootTokens::tokenOf),
                                            AdmissionSeam.admissionSeam(bootTokens::tokenOf, _ -> 0L),
                                            () -> ClusterInput.DeadSet.NONE,
                                            guard,
                                            clock,
                                            worker);
    }

    /// An invocation handler that accepts every call: enough for a forced cleanup to sever a slice.
    private static InvocationHandler unregistering() {
        return (InvocationHandler) Proxy.newProxyInstance(Fsm2Harness.class.getClassLoader(),
                                                          new Class<?>[]{InvocationHandler.class},
                                                          (_, _, _) -> null);
    }

    /// The slice the store reports as loaded; set before `assembled()`.
    Fsm2Harness withLoadedSlice(Artifact artifact, Slice slice) {
        loadedSlices = List.of(new Loaded(artifact, slice));

        return this;
    }

    private record Loaded(Artifact artifact, Slice slice) implements SliceStore.LoadedSlice {}

    /// A slice store whose loads, deactivations and unloads fail: enough for a local op to run and be counted as failed.
    private SliceStore failingStore() {
        return (SliceStore) Proxy.newProxyInstance(Fsm2Harness.class.getClassLoader(),
                                                                                               new Class<?>[]{SliceStore.class},
                                                                                               (_, method, _) -> storeAnswer(method));
    }

    private Object storeAnswer(Method method) {
        if (method.getName().equals("loaded")) {
            return loadedSlices;
        }

        return method.getReturnType() == Promise.class
               ? Causes.cause("no slice store in this rig").promise()
               : Option.none();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void register(MessageRouter.Entry<?> entry) {
        entry.entries().forEach(route -> router.addRoute((Class) route.first(), (Consumer) route.last()));
    }

    // -- committing ----------------------------------------------------------------------------------------------------------
    @SuppressWarnings({"unchecked", "rawtypes"})
    synchronized List<Object> commitAll(List<? extends KVCommand> commands) {
        var raw = (KVStore) store;

        return (List<Object>) raw.processCommitted(raw.createBatch((List) List.copyOf(commands)), slot.incrementAndGet());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    void put(AetherKey key, AetherValue value) {
        commitAll(List.of(new KVCommand.Put(key, value)));
    }

    /// A mutation applied without a slot (`KVStore.process`): it carries the unchanged committed revision.
    @SuppressWarnings({"unchecked", "rawtypes"})
    void putWithoutSlot(AetherKey key, AetherValue value) {
        var raw = (KVStore) store;

        raw.process(raw.createBatch((List) List.of(new KVCommand.Put(key, value))));
    }

    /// A leader-authorized write: one `LeaderTransaction` under the committed leader, as the cluster FSM writes.
    @SuppressWarnings({"unchecked", "rawtypes"})
    void leaderPut(AetherKey key, AetherValue value) {
        var raw = (KVStore) store;
        LeaderValue leader = (LeaderValue) raw.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap();

        commitAll(List.of(new KVCommand.LeaderTransaction(key, "tx-" + slot.get(), leader, List.of(), List.of(new KVCommand.Mutation(key, raw.get(key), Option.some(value))))));
    }

    /// A leader-authorized removal: one `LeaderTransaction` under the committed leader whose mutation deletes the key.
    @SuppressWarnings({"unchecked", "rawtypes"})
    void leaderRemove(AetherKey key) {
        var raw = (KVStore) store;
        LeaderValue leader = (LeaderValue) raw.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap();

        commitAll(List.of(new KVCommand.LeaderTransaction(key, "tx-" + slot.get(), leader, List.of(), List.of(new KVCommand.Mutation(key, raw.get(key), Option.none())))));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    void remove(AetherKey key) {
        commitAll(List.of(new KVCommand.Remove(key)));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    void commitLeader() {
        commitAll(List.of(new KVCommand.Put(LeaderKey.INSTANCE, LEADER)));
    }

    // -- observing ------------------------------------------------------------------------------------------------------------
    double count(String input, String result, String fsm) {
        return registry.find("aether_deployment_fsm_inputs_total").tags("fsm", fsm, "input", input, "result", result).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    void awaitThat(BooleanSupplier condition) {
        await().atMost(Duration.ofSeconds(10)).until(condition::getAsBoolean);
    }

    @Override
    public void close() {
        wiring.stop();
    }
}
