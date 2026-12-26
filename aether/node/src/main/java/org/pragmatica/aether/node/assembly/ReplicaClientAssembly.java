// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.node.WarnOnce;
import org.pragmatica.aether.node.health.HierarchyPeerPolicy;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.worker.metadata.WorkerMetadataMessage;
import org.pragmatica.cluster.metrics.ClusterDirectory;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.replica.ReplicaApplier;
import org.pragmatica.cluster.replica.ReplicaClientLimits;
import org.pragmatica.cluster.replica.ReplicaFeedClient;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaEntries;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaHeartbeat;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaRefused;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaSnapshotChunk;
import org.pragmatica.cluster.replica.ReplicaReadiness;
import org.pragmatica.cluster.replica.ReplicaServeGate;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.messaging.MessageRouter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// W-OBS wiring of the replica feed client on a worker: [#replicaClient] builds and starts it. The client follows its community's governor when it
/// has one and a core uplink otherwise, installs the cluster directory it caches from ClusterSync into the three consumers the projection used to
/// feed, and drives the engine's readiness flag and the node's freshness gate from the one [ReplicaReadiness] computation (I-W6). A governor's
/// member serving is gated by the [ReplicaServeGate] built here.
public sealed interface ReplicaClientAssembly {
    TimeSpan TICK = TimeSpan.timeSpan(100).millis();
    int QUEUE_CAPACITY = 1024;

    /// The consumers a worker's cluster directory fed through the projection, now fed from the ClusterSync directory. `voters` is the
    /// leader's installed electorate (#2543): the only way a passive client learns a roster change.
    record DirectoryInstall(Function<List<NodeInfo>, Result<Unit>> peers,
                            Consumer<List<NodeInfo>> endpoints,
                            Consumer<WorkerMetadataMessage.DhtReplication> dhtReplication,
                            Consumer<VoterConfiguration> voters) {}

    /// What `replicaClient` reads from the assembly built so far.
    record Inputs(NodeId self,
                  KVStore<AetherKey, AetherValue> kvStore,
                  RabiaNode<KVCommand<AetherKey>> clusterNode,
                  Supplier<Option<ClusterDirectory>> heldDirectory,
                  Supplier<java.util.Set<NodeId>> coreIds,
                  ReplicaFeedClient.GovernorArm governorArm,
                  DirectoryInstall directoryInstall,
                  Runnable workerReady,
                  AtomicReference<BooleanSupplier> workerProjectionFreshRef,
                  List<MessageRouter.Entry<?>> routes,
                  Consumer<Supplier<ScheduledFuture<?>>> defer) {}

    /// The client and the gate of its member serving, when the node is a worker; empty otherwise (nothing is constructed, nothing is routed,
    /// nothing is scheduled).
    record Started(ReplicaFeedClient<AetherKey, AetherValue> client, ReplicaServeGate serveGate) {}

    static Option<Started> replicaClient(boolean worker, Inputs in) {
        return worker
               ? Option.some(startClient(in))
               : Option.none();
    }

    private static Started startClient(Inputs in) {
        var limits = ReplicaClientLimits.DEFAULT;
        var serial = serialExecutor();
        var installer = DirectoryInstaller.directoryInstaller(in.heldDirectory(), in.directoryInstall());
        var applier = ReplicaApplier.replicaApplier(in.kvStore(), limits.bufferBytes());
        var readiness = ReplicaReadiness.replicaReadiness(System::nanoTime,
                                                          applier::position,
                                                          () -> assignedWorker(in.kvStore(), in.self()),
                                                          installer::isInstalled,
                                                          ready -> publishReadiness(in.clusterNode(),
                                                                                    in.workerReady(),
                                                                                    ready),
                                                          limits);
        var client = ReplicaFeedClient.replicaFeedClient(in.self(),
                                                         applier,
                                                         readiness,
                                                         in.clusterNode().network()::send,
                                                         () -> uplinks(in.self(),
                                                                       in.coreIds().get()),
                                                         serial,
                                                         System::nanoTime,
                                                         limits,
                                                         () -> in.clusterNode()
                                                                 .completePassiveRestore(),
                                                         in.governorArm());

        in.workerProjectionFreshRef().set(readiness::ready);
        in.routes().add(MessageRouter.Entry.route(ReplicaEntries.class, client::onEntries));
        in.routes().add(MessageRouter.Entry.route(ReplicaHeartbeat.class, client::onHeartbeat));
        in.routes().add(MessageRouter.Entry.route(ReplicaRefused.class, client::onRefused));
        in.routes().add(MessageRouter.Entry.route(ReplicaSnapshotChunk.class, client::onSnapshotChunk));
        in.defer().accept(() -> SharedScheduler.scheduleAtFixedRate(client::tick, TICK));
        in.defer().accept(() -> SharedScheduler.scheduleAtFixedRate(() -> serial.execute(installer::tick), TICK));

        return new Started(client, serveGate(in.governorArm(), client, readiness));
    }

    /// The gate of a governor's member serving (I-W5): the node is the governor, its own upstream is a core, and its replica is current against it.
    /// Each term is wired from a different object, so each is pinned on its own by `ReplicaClientAssemblyTest`.
    static ReplicaServeGate serveGate(ReplicaFeedClient.GovernorArm arm,
                                      ReplicaFeedClient<?, ?> client,
                                      ReplicaReadiness readiness) {
        return ReplicaServeGate.replicaServeGate(arm.selfIsGovernor(), client::followsCore, readiness::servable);
    }

    /// One thread, so the client's state and the directory installs never race; it dies when idle.
    private static Executor serialExecutor() {
        var executor = new ThreadPoolExecutor(1,
                                              1,
                                              5L,
                                              TimeUnit.SECONDS,
                                              new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                                              task -> Thread.ofPlatform()
                                                            .daemon()
                                                            .name("replica-feed-client")
                                                            .unstarted(task),
                                              new ThreadPoolExecutor.DiscardPolicy());

        executor.allowCoreThreadTimeOut(true);

        return executor;
    }

    /// The node's two deterministic core uplinks, in a fixed order.
    static List<NodeId> uplinks(NodeId self, java.util.Set<NodeId> cores) {
        return HierarchyPeerPolicy.coreUplinks(self, cores)
                                  .stream()
                                  .sorted(Comparator.comparing(NodeId::id))
                                  .toList();
    }

    /// Readiness (d): this node's own activation directive names the WORKER role.
    static boolean assignedWorker(KVStore<AetherKey, AetherValue> kvStore, NodeId self) {
        return kvStore.getTyped(new AetherKey.ActivationDirectiveKey(self),
                                AetherValue.ActivationDirectiveValue.class)
                      .map(directive -> AetherValue.ActivationDirectiveValue.WORKER.equals(directive.role()))
                      .or(false);
    }

    /// The only publisher of what readiness drives (I-W6): the engine's flag follows `ready` both ways; the first ready edge also runs the
    /// worker-ready step the projection ran (switch to forwarding mode, reconcile activation).
    @Contract
    static void publishReadiness(RabiaNode<KVCommand<AetherKey>> clusterNode, Runnable workerReady, boolean ready) {
        clusterNode.setPassiveClientReady(ready);
        if (ready) {
            workerReady.run();
        }
    }

    /// Installs the directory this node holds (cached from ClusterSync, F-1) into the consumers whenever it is strictly newer than the one
    /// installed; readiness (f) holds once one with generation > 0 is in. Confined to the client's serial executor.
    final class DirectoryInstaller {
        private static final Logger log = LoggerFactory.getLogger(DirectoryInstaller.class);

        private final Supplier<Option<ClusterDirectory>> held;
        private final DirectoryInstall install;
        private final AtomicReference<DirectoryVersion> installed = new AtomicReference<>(DirectoryVersion.NONE);
        private final WarnOnce refusals = WarnOnce.warnOnce();

        private DirectoryInstaller(Supplier<Option<ClusterDirectory>> held, DirectoryInstall install) {
            this.held = held;
            this.install = install;
        }

        static DirectoryInstaller directoryInstaller(Supplier<Option<ClusterDirectory>> held,
                                                     DirectoryInstall install) {
            return new DirectoryInstaller(held, install);
        }

        @Contract
        void tick() {
            held.get()
                .filter(directory -> directory.version()
                                              .isStrictlyAfter(installed.get()))
                .onPresent(this::installNow);
        }

        private void installNow(ClusterDirectory directory) {
            install.peers()
                   .apply(directory.nodes())
                   .onSuccess(_ -> installRest(directory))
                   .onFailure(cause -> refusals.failed(cause.message(),
                                                       () -> reportRefused(directory, cause)));
        }

        private static void reportRefused(ClusterDirectory directory, Cause cause) {
            log.warn("Cluster directory of generation {} was not installed on this worker: {}. Every tick retries it (logged once per cause until"
                    + " one installs); this node keeps the directory it had, and without one it stays not ready",
                     directory.version().generation(),
                     cause.message());
        }

        private void installRest(ClusterDirectory directory) {
            install.endpoints().accept(directory.nodes());
            install.dhtReplication().accept(workerReplication(directory.dhtReplication()));
            directory.voters().onPresent(install.voters());
            installed.set(directory.version());
            refusals.allSucceeded();
        }

        boolean isInstalled() {
            return installed.get()
                            .generation() > 0L;
        }

        private static WorkerMetadataMessage.DhtReplication workerReplication(ClusterDirectory.DhtReplication replication) {
            return new WorkerMetadataMessage.DhtReplication(replication.replicationFactor(),
                                                            replication.confirmationFactor(),
                                                            replication.cacheReplicationFactor(),
                                                            replication.cacheConfirmationFactor(),
                                                            replication.configVersion(),
                                                            replication.changeVersion(),
                                                            replication.floorWriteQuorum(),
                                                            replication.floorReadQuorum(),
                                                            replication.changeSettled());
        }
    }

    record unused() implements ReplicaClientAssembly {}
}
