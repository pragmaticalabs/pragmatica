// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.replication;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.stream.OwnerActivation;
import org.pragmatica.aether.stream.replication.ReplicaPlacement.Placement;
import org.pragmatica.aether.stream.replication.ReplicaPlacement.StreamClass;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.stream.replication.ReplicaPlacement.StreamClass.APP;
import static org.pragmatica.aether.stream.replication.ReplicaPlacement.StreamClass.SYSTEM;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// Per-node controller that keeps the local {@link ReplicaRegistry} in agreement with the
/// HRW-derived desired replica set ({@link ReplicaPlacement}) for every `(stream, partition)`,
/// reconciling on every membership change. This is what finally makes replication live: prior to
/// this the registry was constructed but never populated in production.
///
/// ## What it does
/// On {@link #reconcile()} it snapshots the current core members and cluster size, then for each
/// stream from the {@link StreamCatalog}:
///   1. classifies it APP vs SYSTEM ({@code system:*} namespace ⇒ {@link StreamClass#SYSTEM}),
///   2. computes the effective replication factor (APP ⇒ the configured `replication_factor` — total
///      copies including the owner — clamped to cluster size;
///      SYSTEM ⇒ {@link ReplicaPlacement#systemReplicationFactor(int)}),
///   3. for each partition computes {@link ReplicaPlacement#place} and diffs the desired replica
///      set against {@link ReplicaRegistry#replicasFor}, issuing
///      {@link ReplicaRegistry#registerReplica} for newly-added nodes and
///      {@link ReplicaRegistry#unregisterReplica} for removed ones.
///
/// Reconciliation is **idempotent**: re-running with unchanged inputs issues zero register /
/// unregister calls.
///
/// ## Self-role
/// {@link #roleFor} reports whether THIS node is the {@code OWNER}, a (non-owner) {@code REPLICA},
/// or {@code NONE} for a given `(stream, partition)`, derived from the same placement. The B3
/// emit-gating increment calls {@link #isOwner} to decide whether to emit.
///
/// ## Catch-up seam (A4)
/// Catch-up / backfill is NOT implemented here. When reconcile detects that THIS node newly
/// became a replica for a partition that already holds data locally, it invokes the injected
/// `onBecameReplica` callback `(streamName, partition)`. The default is a no-op; A4 wires the real
/// backfill transport behind this seam. "Newly became a replica" is derived from the registry diff
/// itself (self appears among the to-add set for that partition), so the seam is naturally
/// idempotent — a steady-state reconcile fires it for nothing.
///
/// ## Owner-reconciled batch driver seam (1d-iii / #265)
/// The partition loop ACCUMULATES every `(stream, partition)` that has a placement into a
/// pass-scoped list; at the END of the reconcile pass the controller invokes the injected
/// `onReconcilePassComplete` callback ONCE with that whole {@link PartitionKey} list. The default is
/// a no-op; in production AetherNode binds it to the leader-only {@link StreamPartitionOwnershipWriter}
/// batch driver, which makes the stream ownership fence live: on a genuine HRW owner change the leader
/// emits a consensus-committed `StreamPartitionOwnershipValue` with an advanced epoch, so a
/// deposed-but-alive owner's stale-epoch append is fenced. The seam fires on every node's controller,
/// but the writer self-limits — its `isLeaderSupplier` gate short-circuits to {@link Option#none} on a
/// follower BEFORE any committed-state read, and its `decide` returns {@link Option#none} for an
/// unchanged owner — so only the leader, and only for moved partitions, produces a write. Flushing the
/// whole pass as ONE list lets the bound driver apply the moved-partition ownership Puts as a SINGLE
/// consensus batch (#265 reshuffle fan-out bound) rather than one apply per moved partition.
///
/// ## Concurrency & quorum
/// All reconciles are serialized on a single-thread executor, so the registry diff is never
/// interleaved. While the consensus engine is `PASSIVE` (out of quorum) reconciles are suppressed
/// to avoid thrashing placement against a transient minority view; the controller reconciles again
/// on the next `ACTIVE` edge. Wire {@link #onMembershipDecision} via the AetherNode membership tail
/// and {@link #onQuorumStateChange} to the `ClusterStateNotification` route.
public final class ReplicaSetController implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ReplicaSetController.class);
    private static final String SYSTEM_NAMESPACE_PREFIX = "system:";

    /// Explicitly-typed no-op default for the batch driver seam. Needed to disambiguate the factory
    /// delegation from the sibling `Executor`-tailed overload: a bare `_ -> {}` would match both the
    /// single-arg `Consumer<List<PartitionKey>>` and `Executor` functional interfaces.
    private static final Consumer<List<PartitionKey>> NO_OP_PASS_SEAM = _ -> {};

    /// #1555 sticky ownership: the COMMITTED owner of `(stream, partition)` — the ownership record in this node's
    /// applied state — or [Option#none] when no record exists yet.
    @FunctionalInterface
    public interface CommittedOwnerLookup {
        Option<NodeId> committedOwner(String stream, int partition);
    }

    /// #1730: the committed in-sync replica set of `(stream, partition)`, empty when the record carries none.
    @FunctionalInterface
    public interface CommittedIsrLookup {
        List<NodeId> committedIsr(String stream, int partition);
    }

    /// Self-role for a single `(stream, partition)` under the current placement.
    public enum Role {
        OWNER,
        REPLICA,
        NONE
    }

    private final ReplicaRegistry registry;
    private final NodeId self;
    private final Supplier<List<NodeId>> membersSupplier;
    private final IntSupplier clusterSizeSupplier;
    private final StreamCatalog catalog;
    private final BiConsumer<String, Integer> onBecameReplica;
    private final Consumer<List<PartitionKey>> onReconcilePassComplete;
    private final Executor executor;
    private final boolean ownsExecutor;
    private final AtomicBoolean passive = new AtomicBoolean(false);
    /// True while a reconcile run is queued and has not yet started reading its inputs (see [#reconcile]).
    private final AtomicBoolean reconcilePending = new AtomicBoolean(false);
    /// #1555 sticky ownership source. Default: no records, so every placement is pure HRW (Forge/unit/legacy
    /// controllers). `AetherNode` binds the committed `StreamPartitionOwnershipValue`.
    private volatile CommittedOwnerLookup committedOwners = (_, _) -> none();
    /// #1730 committed ISR source. Default: none, so placement ignores the ISR.
    private volatile CommittedIsrLookup committedIsr = (_, _) -> List.of();
    /// Membership snapshot captured by the LAST completed reconcile. `roleFor` / `isOwner` (the B3
    /// emit-gate) compute placement from THIS snapshot — the same generation the registry was
    /// reconciled against — so emit-ownership and replica-ownership never read the live topology at
    /// two different instants during a membership transition (which could make two nodes both-emit or
    /// both-drop an advisory event). Until the first reconcile lands it is `none()` and the gate falls
    /// back to a fresh supplier read (bootstrap window; a transient dup/drop of advisory,
    /// retention-bounded cluster-events there is acceptable).
    private final AtomicReference<Option<ReconciledView>> reconciledView = new AtomicReference<>(none());

    private record ReconciledView(List<NodeId> members, int clusterSize) {}

    private ReplicaSetController(ReplicaRegistry registry,
                                 NodeId self,
                                 Supplier<List<NodeId>> membersSupplier,
                                 IntSupplier clusterSizeSupplier,
                                 StreamCatalog catalog,
                                 BiConsumer<String, Integer> onBecameReplica,
                                 Consumer<List<PartitionKey>> onReconcilePassComplete,
                                 Executor executor,
                                 boolean ownsExecutor) {
        this.registry = registry;
        this.self = self;
        this.membersSupplier = membersSupplier;
        this.clusterSizeSupplier = clusterSizeSupplier;
        this.catalog = catalog;
        this.onBecameReplica = onBecameReplica;
        this.onReconcilePassComplete = onReconcilePassComplete;
        this.executor = executor;
        this.ownsExecutor = ownsExecutor;
    }

    /// Production factory: owns a dedicated single-thread executor for serialized reconciles and
    /// uses a no-op catch-up seam (A4 replaces it).
    public static ReplicaSetController replicaSetController(ReplicaRegistry registry,
                                                            NodeId self,
                                                            Supplier<List<NodeId>> membersSupplier,
                                                            IntSupplier clusterSizeSupplier,
                                                            StreamCatalog catalog) {
        return replicaSetController(registry,
                                    self,
                                    membersSupplier,
                                    clusterSizeSupplier,
                                    catalog,
                                    (_, _) -> {});
    }

    /// Production factory with an explicit catch-up seam. Owns a dedicated single-thread executor.
    public static ReplicaSetController replicaSetController(ReplicaRegistry registry,
                                                            NodeId self,
                                                            Supplier<List<NodeId>> membersSupplier,
                                                            IntSupplier clusterSizeSupplier,
                                                            StreamCatalog catalog,
                                                            BiConsumer<String, Integer> onBecameReplica) {
        return replicaSetController(registry,
                                    self,
                                    membersSupplier,
                                    clusterSizeSupplier,
                                    catalog,
                                    onBecameReplica,
                                    NO_OP_PASS_SEAM);
    }

    /// Production factory with an explicit catch-up seam (A4) AND an owner-reconciled batch driver seam
    /// (1d-iii / #265). Owns a dedicated single-thread executor. The `onReconcilePassComplete` callback
    /// fires once per reconcile pass, on EVERY node's controller, with the whole {@link PartitionKey}
    /// list of partitions reconciled that pass; the bound driver (the leader-only
    /// [StreamPartitionOwnershipWriter] batch driver) self-limits to the leader and to genuinely-moved
    /// partitions and applies the moved-partition ownership Puts as a SINGLE consensus batch, so a
    /// follower's pass and unchanged partitions emit nothing.
    public static ReplicaSetController replicaSetController(ReplicaRegistry registry,
                                                            NodeId self,
                                                            Supplier<List<NodeId>> membersSupplier,
                                                            IntSupplier clusterSizeSupplier,
                                                            StreamCatalog catalog,
                                                            BiConsumer<String, Integer> onBecameReplica,
                                                            Consumer<List<PartitionKey>> onReconcilePassComplete) {
        // The queue is unbounded, so a refusal means closed: a reconcile after close is dropped, not thrown at the trigger.
        var executor = new ThreadPoolExecutor(1,
                                              1,
                                              0L,
                                              TimeUnit.MILLISECONDS,
                                              new LinkedBlockingQueue<>(),
                                              runnable -> {
                                                  var thread = new Thread(runnable, "replica-set-controller");

                                                  thread.setDaemon(true);

                                                  return thread;
                                              },
                                              new ThreadPoolExecutor.DiscardPolicy());

        return new ReplicaSetController(registry,
                                        self,
                                        membersSupplier,
                                        clusterSizeSupplier,
                                        catalog,
                                        onBecameReplica,
                                        onReconcilePassComplete,
                                        executor,
                                        true);
    }

    /// Test/advanced factory: caller supplies the executor (e.g. a same-thread executor for
    /// deterministic unit tests) and is responsible for its lifecycle. Uses a no-op owner-reconciled
    /// batch driver seam.
    public static ReplicaSetController replicaSetController(ReplicaRegistry registry,
                                                            NodeId self,
                                                            Supplier<List<NodeId>> membersSupplier,
                                                            IntSupplier clusterSizeSupplier,
                                                            StreamCatalog catalog,
                                                            BiConsumer<String, Integer> onBecameReplica,
                                                            Executor executor) {
        return new ReplicaSetController(registry,
                                        self,
                                        membersSupplier,
                                        clusterSizeSupplier,
                                        catalog,
                                        onBecameReplica,
                                        NO_OP_PASS_SEAM,
                                        executor,
                                        false);
    }

    /// Test/advanced factory with an explicit owner-reconciled batch driver seam (1d-iii / #265): caller
    /// supplies the executor (e.g. a same-thread executor for deterministic unit tests) and is
    /// responsible for its lifecycle.
    public static ReplicaSetController replicaSetController(ReplicaRegistry registry,
                                                            NodeId self,
                                                            Supplier<List<NodeId>> membersSupplier,
                                                            IntSupplier clusterSizeSupplier,
                                                            StreamCatalog catalog,
                                                            BiConsumer<String, Integer> onBecameReplica,
                                                            Consumer<List<PartitionKey>> onReconcilePassComplete,
                                                            Executor executor) {
        return new ReplicaSetController(registry,
                                        self,
                                        membersSupplier,
                                        clusterSizeSupplier,
                                        catalog,
                                        onBecameReplica,
                                        onReconcilePassComplete,
                                        executor,
                                        false);
    }

    /// Late-bind the committed ownership source (#1555 sticky ownership). Set once at wiring.
    @Contract
    public void committedOwnerSource(CommittedOwnerLookup lookup) {
        this.committedOwners = lookup;
    }

    /// Late-bind the committed ISR source (#1730). Set once at wiring.
    @Contract
    public void committedIsrSource(CommittedIsrLookup lookup) {
        this.committedIsr = lookup;
    }

    /// #1555 sticky ownership, the placement EVERY node routes by: with a committed ownership record its owner leads,
    /// unconditionally — liveness is judged only by the leader's writer ([#desiredOwner]) — and the other replicas
    /// are the HRW-top of the rest; with no record yet, pure HRW. Every node agrees on the owner by construction,
    /// because the record is consensus state, not a local membership verdict.
    private Option<Placement> effectivePlacement(String streamName, int partition, List<NodeId> members, int rf) {
        return committedOwners.committedOwner(streamName, partition)
                              .fold(() -> ReplicaPlacement.place(streamName, partition, members, rf),
                                    owner -> Option.some(ReplicaPlacement.placeWithOwnerAndIsr(streamName,
                                                                                               partition,
                                                                                               owner,
                                                                                               committedIsr.committedIsr(streamName,
                                                                                                                         partition),
                                                                                               members,
                                                                                               rf)));
    }

    /// The owner the LEADER's ownership writer should commit (#1555 sticky ownership): the committed owner while it
    /// is in this node's live member set, else the HRW rank-0 of that set. Ownership therefore moves only when the
    /// committed owner leaves the leader's live set — never because a higher-ranked node joined.
    public Option<NodeId> desiredOwner(String streamName, int partition) {
        var members = currentMembers();

        return committedOwners.committedOwner(streamName, partition)
                              .filter(members::contains)
                              .orElse(() -> ReplicaPlacement.place(streamName,
                                                                   partition,
                                                                   members,
                                                                   rfFor(streamName,
                                                                         classify(streamName))).map(Placement::owner));
    }

    /// #1730: the replica placement of `(stream, partition)` led by `owner`, the owner first — the ISR the leader's
    /// writer mints with a partition's first ownership record (a fresh partition holds nothing, so every placed
    /// replica is trivially in sync).
    public List<NodeId> placementWithOwner(String streamName, int partition, NodeId owner) {
        return ReplicaPlacement.placeWithOwnerAndIsr(streamName,
                                                     partition,
                                                     owner,
                                                     committedIsr.committedIsr(streamName, partition),
                                                     currentMembers(),
                                                     rfFor(streamName,
                                                           classify(streamName)))
                               .replicas();
    }

    /// #1730: the unclean-failover refusal, as an operator-readable block: the committed owner is not in the live set
    /// and no member of the committed ISR is, so the leader's writer elects nobody. None otherwise.
    public Option<OwnerActivation.ActivationBlock> noInSyncReplica(String streamName, int partition) {
        var members = currentMembers();
        var isr = committedIsr.committedIsr(streamName, partition);

        return committedOwners.committedOwner(streamName, partition)
                              .filter(owner -> !members.contains(owner)
                                               && !isr.isEmpty()
                                               && isr.stream()
                                                     .noneMatch(members::contains))
                              .map(owner -> new OwnerActivation.ActivationBlock.NoInSyncReplica(streamName,
                                                                                                partition,
                                                                                                owner,
                                                                                                isr));
    }

    /// Membership-tail hook: any {@link MembershipDecision} variant triggers a reconcile. Wire via
    /// `wireMembershipDecisionTail` in AetherNode.
    @Contract
    public void onMembershipDecision(MembershipDecision decision) {
        log.debug("ReplicaSetController: membership decision {} — scheduling reconcile",
                  decision.getClass().getSimpleName());
        reconcile();
    }

    /// Quorum-state hook: track ACTIVE/PASSIVE. On a fresh ACTIVE edge, reconcile (the cluster view
    /// may have changed while we were suppressing). PASSIVE just flips the suppression flag.
    @Contract
    public void onQuorumStateChange(ClusterStateNotification notification) {
        var nowPassive = notification.state() == ClusterStateNotification.State.PASSIVE;
        var wasPassive = passive.getAndSet(nowPassive);

        if (wasPassive && !nowPassive) {
            log.debug("ReplicaSetController: PASSIVE -> ACTIVE — scheduling reconcile");
            reconcile();
        }
    }

    /// Schedule a serialized reconcile. Returns immediately; the work runs on the controller's
    /// executor. Safe to call from any thread and any number of times: calls made while a run is
    /// still QUEUED coalesce into it, and a call made while a run is EXECUTING schedules exactly one
    /// more — the pending flag is cleared BEFORE the run reads its inputs, so an input that changed
    /// after that read is always followed by a run that sees it. That ordering is the whole point of
    /// the flag: a trigger can be coalesced only into a run that has not yet read.
    ///
    /// This is the one entry every placement-input trigger calls. The pass derives everything from
    /// CURRENT state when it runs (members, cluster size, committed ownership records, the stream
    /// catalog), so a trigger carries no payload and ordering between a trigger and the state it
    /// announces cannot lose an update — it can only make one extra pass redundant.
    @Contract
    public void reconcile() {
        if (reconcilePending.compareAndSet(false, true)) {
            executor.execute(this::runPendingReconcile);
        }
    }

    private void runPendingReconcile() {
        reconcilePending.set(false);
        reconcileNow();
    }

    private void reconcileNow() {
        if (passive.get()) {
            log.debug("ReplicaSetController: PASSIVE — skipping reconcile");

            return;
        }

        var members = List.copyOf(membersSupplier.get());

        if (members.isEmpty()) {
            log.debug("ReplicaSetController: no members yet — skipping reconcile");

            return;
        }

        var clusterSize = clusterSizeSupplier.getAsInt();
        // B3: publish the exact membership generation this reconcile is about to apply, so the
        // emit-gate (roleFor/isOwner) computes ownership from the SAME snapshot the registry is
        // reconciled against — not an independent live read taken at a different instant.
        reconciledView.set(some(new ReconciledView(members, clusterSize)));
        // #265: accumulate the (stream, partition) pairs reconciled this pass, then flush the WHOLE
        // list once at the end through onReconcilePassComplete — the bound owner-reconciled driver
        // applies the moved-partition ownership Puts as a SINGLE consensus batch per pass instead of
        // one apply per partition. Thread-confined: reconciles are serialized on the controller's
        // single-thread executor, so this local accumulator is never touched concurrently.
        var reconciled = new ArrayList<PartitionKey>();

        for (var spec : catalog.streams()) {
            reconcileStream(spec, members, clusterSize, reconciled);
        }

        onReconcilePassComplete.accept(List.copyOf(reconciled));
    }

    private void reconcileStream(StreamCatalog.StreamSpec spec,
                                 List<NodeId> members,
                                 int clusterSize,
                                 List<PartitionKey> reconciled) {
        var streamClass = classify(spec.name());
        var rf = ReplicaPlacement.replicationFactor(streamClass, spec.replicationFactor(), clusterSize);

        for (var partition = 0; partition < spec.partitions(); partition++) {
            var p = partition;

            effectivePlacement(spec.name(), partition, members, rf).onPresent(placement -> reconcilePlacement(spec.name(),
                                                                                                              p,
                                                                                                              placement,
                                                                                                              reconciled));
        }
    }

    /// Per-partition reconcile: keep the local registry in agreement with the desired replica set, then
    /// ACCUMULATE this `(stream, partition)` into the pass-scoped list the controller flushes ONCE at the
    /// end of the pass (1d-iii / #265). Every node runs this (the method runs on every node's controller)
    /// for EVERY partition with a placement; the bound [StreamPartitionOwnershipWriter] batch driver
    /// self-limits — it returns nothing on a follower (its internal `isLeaderSupplier` gate short-circuits
    /// BEFORE any committed-state read) and nothing for an unchanged owner (its `decide` returns
    /// [Option#none]). So a full reshuffle emits at most one consensus BATCH per pass, holding one Put per
    /// genuinely-moved partition, only from the leader.
    private void reconcilePlacement(String streamName,
                                    int partition,
                                    Placement placement,
                                    List<PartitionKey> reconciled) {
        reconcilePartition(streamName, partition, placement);
        reconciled.add(PartitionKey.partitionKey(streamName, partition));
    }

    private void reconcilePartition(String streamName, int partition, Placement placement) {
        var desired = Set.copyOf(placement.replicas());
        var current = new HashSet<NodeId>();

        registry.replicasFor(streamName, partition).forEach(descriptor -> current.add(descriptor.nodeId()));
        // Removed: in registry but no longer desired.
        for (var node : current) {
            if (!desired.contains(node)) {
                registry.unregisterReplica(streamName, partition, node);
            }
        }
        // Added: desired but not yet in registry.
        for (var node : desired) {
            if (!current.contains(node)) {
                registry.registerReplica(streamName, partition, node);
                if (node.equals(self)) {
                    // A4 seam: this node newly became a replica. Always attempt backfill — the source
                    // partition's history is on the OWNER/peers, NOT in this node's (empty) local ring,
                    // so gating on the LOCAL buffer's eventCount (partitionHasData) inverted the intent
                    // and skipped backfill for exactly the fresh replicas that need it (#261). Backfill
                    // is a no-op when the best caught-up source is genuinely empty.
                    onBecameReplica.accept(streamName, partition);
                }
            }
        }
    }

    /// Self-role for `(stream, partition)` under the membership snapshot the controller last
    /// reconciled from (B3). Computed from the same placement the registry is reconciled against, so
    /// the emit-gate and the replica-set share one generation. Before the first reconcile the snapshot
    /// is absent and we fall back to a fresh supplier read (bootstrap window).
    public Role roleFor(String streamName, int partition) {
        var members = currentMembers();
        var streamClass = classify(streamName);
        var rf = rfFor(streamName, streamClass);

        return effectivePlacement(streamName, partition, members, rf).map(placement -> roleFrom(placement))
                                 .or(Role.NONE);
    }

    /// Members of the last-reconciled snapshot, or a fresh supplier read before the first reconcile.
    private List<NodeId> currentMembers() {
        return reconciledView.get()
                             .map(ReconciledView::members)
                             .or(membersSupplier::get);
    }

    /// Cluster size of the last-reconciled snapshot, or a fresh supplier read before the first
    /// reconcile.
    private int currentClusterSize() {
        return reconciledView.get()
                             .map(ReconciledView::clusterSize)
                             .or(clusterSizeSupplier::getAsInt);
    }

    private Role roleFrom(Placement placement) {
        if (placement.owner().equals(self)) {
            return Role.OWNER;
        }

        return placement.replicas()
                        .contains(self)
               ? Role.REPLICA
               : Role.NONE;
    }

    /// True when THIS node is the owner of `(stream, partition)`. Called by the B3 emit-gating
    /// increment.
    public boolean isOwner(String streamName, int partition) {
        return roleFor(streamName, partition) == Role.OWNER;
    }

    /// HRW owner of `(stream, partition)` under the membership snapshot the controller last reconciled
    /// from (B3) — the SAME placement that drives {@link #roleFor} / {@link #isOwner} and the registry
    /// reconcile, so the publish owner-routing agrees with the replica-set owner on every node during
    /// churn. Returns {@link Option#none()} only when no placement can be computed (empty member view /
    /// bootstrap window before the first reconcile reports members); publish callers fall back to a
    /// local write in that case (#47).
    public Option<NodeId> ownerFor(String streamName, int partition) {
        var members = currentMembers();
        var rf = rfFor(streamName, classify(streamName));

        return effectivePlacement(streamName, partition, members, rf).map(Placement::owner);
    }

    /// The membership snapshot this controller last reconciled from — the SINGLE placement view (#445).
    /// {@link #roleFor} / {@link #ownerFor} and the registry reconcile all compute HRW placement from
    /// THIS snapshot, so exposing it lets the backfill orchestrator ({@link PartitionBackfill}) rank its
    /// owner/member view from the SAME snapshot instead of an independent LIVE topology read. That closes
    /// the divergence by construction: a node the owner registers as a replica classifies itself REPLICA
    /// (and materializes its ring) rather than self-classifying NONE off a differently-aged live view and
    /// bouncing every apply `PARTITION_NOT_LOCAL`. Before the first reconcile the snapshot is absent and
    /// this falls back to a fresh member-supplier read (bootstrap window) — the SAME fallback
    /// {@link #roleFor} uses, so cold-start owner-immediate self-promotion is unaffected.
    public List<NodeId> reconciledMembers() {
        return currentMembers();
    }

    private int rfFor(String streamName, StreamClass streamClass) {
        var clusterSize = currentClusterSize();
        var requested = catalog.streams()
                               .stream()
                               .filter(spec -> spec.name()
                                                   .equals(streamName))
                               .mapToInt(StreamCatalog.StreamSpec::replicationFactor)
                               .findFirst()
                               .orElse(0);

        return ReplicaPlacement.replicationFactor(streamClass, requested, clusterSize);
    }

    private static StreamClass classify(String streamName) {
        return streamName.startsWith(SYSTEM_NAMESPACE_PREFIX)
               ? SYSTEM
               : APP;
    }

    @Contract
    @Override
    public void close() {
        if (ownsExecutor && executor instanceof ExecutorService service) {
            service.shutdownNow();
        }
    }
}
