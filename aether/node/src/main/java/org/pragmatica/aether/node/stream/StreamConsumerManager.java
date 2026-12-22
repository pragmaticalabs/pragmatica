// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.node.stream.StreamConsumerRegistry.ConsumerDeclaration;
import org.pragmatica.aether.slice.SliceBridge;
import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.stream.ConsumerFence;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.StreamConsumerRuntime.ConsumerCallback;
import org.pragmatica.aether.stream.StreamConsumerRuntime.IdlePolicy;
import org.pragmatica.aether.stream.StreamConsumerRuntime.SubscriptionSnapshot;
import org.pragmatica.aether.stream.replication.ReplicaPlacement;
import org.pragmatica.aether.slice.topic.MessageContext;
import org.pragmatica.aether.stream.topic.DurableGroupIdentity;
import org.pragmatica.aether.stream.topic.DurableTopicNames;
import org.pragmatica.aether.stream.topic.TopicEventEnvelope;
import org.pragmatica.aether.stream.replication.ReplicaPlacement.Placement;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Drives declarative `[streams.X]` consumers (#488): turns the cluster-wide registration written by
/// `NodeDeploymentState` into an actual delivery loop on this node.
///
/// ## Which node consumes which partition
///
/// Exactly ONE node is assigned per `(stream, partition, consumer group)`. Given the candidate set
/// `C` — the nodes where the declaring artifact is `ACTIVE`, intersected with the live member view —
/// this node consumes partition `P` of stream `S` iff it is the assignee, which is:
///   1. the HRW **owner** of `(S, P)` when the owner is in `C`, else
///   2. the HRW pick over `C` itself, via the same [ReplicaPlacement#place] function stream ownership
///      uses, ranking `C` instead of cluster membership.
///
/// Rule 1 alone was the #488 model, and it is why a default deployment delivered NOTHING (#535):
/// delivery required `partition owner ∩ slice-bearing` to be non-empty, and at default replication
/// (slice on 3 of 5 nodes) that intersection is usually EMPTY. Rule 2 is the repair, and it is a
/// strict EXTENSION — where rule 1 already picked a node, the assignment is unchanged, so the
/// co-located case keeps local reads and push delivery exactly as live-validated.
///
/// An assignee that is not the owner does not hold the partition's ring. It reads THROUGH the owner:
/// the node wires `StreamConsumerRuntime.PartitionReader` to the routed reader, whose `GOVERNOR`
/// preference reads local and forwards to the HRW owner on `PARTITION_NOT_LOCAL`. Consuming wherever
/// the ring happens to be materialized would NOT work in its place — REPLICA-role nodes materialize
/// rings too, so that would deliver every event once per replica.
///
/// There is no role-change callback available to a third party — the `onBecameReplica` and
/// `onReconcilePassComplete` seams are single-consumer and already taken — so both inputs are polled
/// by [#reconcile], driven from the node's periodic task list.
///
/// ## Guarantee
///
/// **At-least-once delivery per partition, conditional on the slice being ACTIVE on at least one live
/// node.** Duplicates arise from redelivery after a handler failure under `RETRY`; from resuming at the
/// last checkpoint (≤1000 events or ≤1s of progress — 500ms for durable-topic groups, while the partition
/// keeps receiving events) rather than the last delivered offset after an UNGRACEFUL move — a graceful
/// detach flushes the exact cursor; and from
/// the BOUNDED reassignment overlap below. This is NOT effectively-once, and it is NOT a guarantee of a
/// single deliverer at every instant.
///
/// Replay after an ungraceful move is bounded by that checkpoint cadence only while the partition keeps
/// receiving events, because the cadence is DELIVERY-driven, not timer-driven:
/// `ConsumerRuntimeState.checkpointIfNeeded` runs only from `advanceCursor`, so the time half is
/// evaluated when the NEXT delivery lands. A lone trailing event stays un-checkpointed until then, and a
/// loser that detaches without a final flush (below) hands it to the successor again. A partition whose
/// events all land inside its first interval after attach and then goes quiet never commits a checkpoint,
/// so an ungraceful move replays it from offset 0; at-least-once holds, the bound does not (#1385).
///
/// **Assignment fencing (#1271).** Which node delivers a `(group, partition)` is decided by a COMMITTED
/// record ([ConsumerAssignmentWriter], leader-only), not by each node's own view:
///   - **Attach** — a node attaches only where its locally applied committed record names it, under the
///     record's epoch; an absent record admits nobody. [mechanism: `admittedPartitions` reads the
///     committed record; the local computation only feeds the leader's writer]
///   - **Deliver** — the runtime re-reads the record before every delivery pass, so two nodes deliver one
///     partition only while their committed-state MIRRORS disagree about it: the overlap is bounded by
///     the apply skew between the two nodes plus the one batch already in flight on the loser.
///     [mechanism: `ConsumerFence#admitted` checked per pass] [unverified: the skew itself is unmeasured]
///   - **Cursor** — the consensus applier admits a checkpoint only from the committed assignee at the
///     committed epoch, so a deposed node never moves or regresses the committed cursor, including before
///     its successor's first checkpoint. [mechanism: `AssignmentGuarded` arm of the KV applier]
///   - **Loser** — detaches without a final flush, on its first refused commit or on the next reconcile
///     that sees the moved record, whichever comes first.
///   - **Quorum loss** — a node that loses quorum cannot learn of a reassignment made by the majority, so
///     its mirror freezes; it abandons every subscription at the quorum-loss DETECTION ([#abandonAll], wired
///     to the self-fence), which bounds that overlap by the detector's threshold rather than by the drain's
///     halt. [unverified: the end-to-end bound on a partitioned cluster has not been measured]
///
/// Operator recovery: none is needed for an overlap — it ends on its own when the mirrors converge or the
/// minority side's detector fires; its cost is duplicate delivery, which consumers must tolerate anyway.
///
/// Delivery is ZERO only when the slice is ACTIVE on no live node — nothing can run the handler. That
/// case is reported loudly and appears in [#statuses] as `unassignedPartitions`.
public interface StreamConsumerManager {
    /// Re-evaluate what this node should consume and apply the difference. Idempotent; safe to call
    /// from the periodic tick and from a registration change. Passes never overlap (#1267): a call
    /// arriving while a pass is in flight waits for it, and every call that waited is covered by ONE
    /// follow-up pass that reads the state as of after those calls were made.
    @Contract
    void reconcile();

    /// Unsubscribe everything (flushing cursors) — called from node stop, before the partition
    /// manager closes. Waits for a pass already in flight, and no pass runs after it, so nothing is
    /// attached once it returns.
    @Contract
    void stop();

    /// #1271: detach every consumer WITHOUT a final cursor flush — wired to the node's quorum-loss
    /// self-fence. A node that has lost quorum cannot commit a cursor and must stop delivering at once
    /// rather than at the drain's halt: the majority side is free to reassign its partitions, and every
    /// batch this node delivers from then on is a duplicate of work the new assignee will redo.
    @Contract
    void abandonAll();

    List<ConsumerStatus> statuses();
    /// #1333: the durable-topic groups over `topicStream` — synthesized from the topic subscriptions, so
    /// absent from [#statuses], which reads the declarative registry only. Same per-partition shape.
    List<ConsumerStatus> topicGroupStatuses(String topicStream);

    /// #1333: a committed checkpoint landed in KV. When it carries a rewind epoch newer than the one the
    /// consumer for that key runs under, a reconcile pass restarts that consumer at once instead of on
    /// the next tick. Every other checkpoint — the consumer's own — is ignored.
    @Contract
    void onCheckpointPut(ValuePut<?, ?> put);

    int activeSubscriptionCount();
    /// #654: node-wide count of cursor commits (final flush at detach, or periodic checkpoint) that
    /// failed or did not settle within their shutdown bound. Delegates to the underlying
    /// [org.pragmatica.aether.stream.StreamConsumerRuntime#cursorCommitFailureCount].
    long cursorCommitFailureCount();
    /// #1389: node-wide count of times this node was named for partitions it could not consume for lack
    /// of a local slice — the two sites that emit the corresponding WARN, and nothing else:
    ///   - a declaration ENTERING the parked state (the committed record names this node, the pass still
    ///     computes this node, and no bridge is loaded here), counted once per entry, not per tick and
    ///     not per partition — so it matches the WARN lines one for one; and
    ///   - an attach that found the bridge gone between the desired-set read and the attach itself,
    ///     counted once per subscription key dropped.
    ///
    /// The unit is therefore REPORTS, not partitions: one entry naming four parked partitions adds one.
    /// Never reset by a redeploy or a reconcile, only by a node restart. A rising count with no attached
    /// subscriptions is the durable-group liveness gap the ticket was filed for.
    long attachSkippedNoLocalSliceCount();

    /// #752: where a divergence between the subscriptions this manager holds as attached and the consumer runtime's
    /// is reported to the operator. Late-bound: the node wires its cluster sink; the default is log-only.
    @Contract
    void setOperatorWarningSink(OperatorWarningSink sink);

    /// #4271: the node's serving gate. While it reads false no reconcile pass attaches a subscription and no attached one
    /// delivers (every consumer fence reads it). A subscription attached while it was closed would read nothing and then
    /// idle until the next append, so attaching waits for the gate: whoever opens it runs [#reconcile]. Late-bound; open
    /// until the node wires its gate.
    @Contract
    void setServingGate(BooleanSupplier open);

    /// #1271: the node's quorum-loss listener with the consumer abandon composed in FRONT of it — delivery
    /// stops before the drain procedure starts, since the drain ends in a halt that may be seconds away and
    /// every batch delivered meanwhile duplicates work the majority's new assignee will redo.
    static <I> Consumer<I> abandoningOnQuorumLoss(Consumer<I> quorumLossChain, StreamConsumerManager manager) {
        return ((Consumer<I>) _ -> manager.abandonAll()).andThen(quorumLossChain);
    }

    /// Inert manager for `ManageableNode` proxies that have no stream runtime behind them. Reports
    /// no consumers; it never fabricates any.
    static StreamConsumerManager inactive() {
        record inactive() implements StreamConsumerManager {
            @Contract
            @Override
            public void reconcile() {}

            @Contract
            @Override
            public void stop() {}

            @Contract
            @Override
            public void abandonAll() {}

            @Override
            public List<ConsumerStatus> statuses() {
                return List.of();
            }

            @Override
            public List<ConsumerStatus> topicGroupStatuses(String topicStream) {
                return List.of();
            }

            @Contract
            @Override
            public void onCheckpointPut(ValuePut<?, ?> put) {}

            @Override
            public int activeSubscriptionCount() {
                return 0;
            }

            @Override
            public long cursorCommitFailureCount() {
                return 0;
            }

            @Override
            public long attachSkippedNoLocalSliceCount() {
                return 0;
            }

            @Contract
            @Override
            public void setOperatorWarningSink(OperatorWarningSink sink) {}

            @Contract
            @Override
            public void setServingGate(BooleanSupplier open) {}
        }

        return new inactive();
    }

    /// Partition ownership as this node currently sees it. A seam so the assignment decision is
    /// testable without a cluster.
    interface PartitionOwnership {
        /// Declared partition count for the stream, or empty when this node does not know the stream
        /// yet (a transient startup state, not an error).
        Option<Integer> partitionCount(String streamName);
        /// The HRW owner of the partition, or empty during the bootstrap window before placement is
        /// known.
        Option<NodeId> ownerOf(String streamName, int partition);
        /// The live member view. DELIBERATELY the same view stream ownership itself is computed from,
        /// so the ownership half and the placement half of an assignment cannot disagree about which
        /// nodes are alive. Empty means membership has not resolved yet — a transient startup state in
        /// which no assignment is made and no gap is reported.
        List<NodeId> liveMembers();
        /// The live worker-tier nodes (#2600), from the membership view: members that can host the slice and
        /// run its consumer, but are not part of the core-only [#liveMembers] view stream ownership is computed
        /// from. Owners stay on cores; a worker consumes through forwarded reads. Empty when none is live.
        List<NodeId> liveWorkers();
    }

    /// Where a slice is deployed, cluster-wide, as this node currently sees it (#535).
    ///
    /// Mirrored locally from committed state through the node's `DeploymentMap` (the `NodeArtifactKey`
    /// rows under LEGACY, the current `SliceObservedKey` rows under FSM2, spec 1.6.1), so answering needs no consensus round
    /// and no leader — every node computes the same assignment from the same mirrored inputs, and a
    /// departed node drops out of the candidate set without anything having to evict it.
    ///
    /// Returns the full per-node STATE rather than just the usable nodes, because "no node can consume
    /// this" and "no node can consume this YET" are different facts and only the second is normal. A
    /// deployment in progress would otherwise raise the same alarm as a slice that is genuinely
    /// nowhere.
    @FunctionalInterface
    interface SlicePlacement {
        Map<NodeId, SliceState> placement(Artifact artifact);
    }

    /// The rewind epoch committed in KV for each `(stream, partition, group)` (#1333), or none when no
    /// checkpoint is committed. Asked once per reconcile pass with every subscription the pass holds; the
    /// answer is that pass's lookup. A committed epoch STRICTLY newer than the one the consumer runs under
    /// means a projection rebuild rewound the group, and the consumer is restarted so it resumes at the
    /// rewound position under that epoch.
    @FunctionalInterface
    interface CommittedEpochSource {
        Fn1<Option<RewindEpoch>, SubscriptionKey> forPass(List<SubscriptionKey> keys);

        static CommittedEpochSource none() {
            return _ -> _ -> Option.none();
        }
    }

    /// `lastCursorCommitFailure` (#654): detail of this partition's most recent cursor commit
    /// failure while the consumer stays attached; [Option#none] once it commits successfully again,
    /// or if none has failed. Sourced from
    /// [org.pragmatica.aether.stream.StreamConsumerRuntime.SubscriptionSnapshot#lastCursorCommitFailure].
    /// `deadLetterInFlight` / `retryInFlight` (#1266): the holds currently stopping this partition's
    /// delivery loop, so a held partition is distinguishable from a quiet one. `awaitingCursorFetch`: the
    /// consumer has not started at all, because its cursor fetch keeps failing and is being retried.
    /// `rewindEpoch` (#1333): the epoch this consumer resumed under and commits with.
    record PartitionCursor(int partition,
                           long cursor,
                           boolean stalled,
                           Option<String> lastCursorCommitFailure,
                           boolean deadLetterInFlight,
                           boolean retryInFlight,
                           boolean awaitingCursorFetch,
                           RewindEpoch rewindEpoch) {}

    /// Who consumes one partition, and who owns it. Both are computed locally and identically on every
    /// node, so a single call to any node answers "who consumes partition 3, and does it read locally?"
    /// — the answer is `consumerNode`, and reads are forwarded whenever it differs from `ownerNode`.
    /// Either is empty during the bootstrap window, or `consumerNode` when nothing can consume.
    record PartitionAssignment(int partition, Option<NodeId> consumerNode, Option<NodeId> ownerNode) {}

    /// Operator-visible state of one declared consumer on this node. Pure snapshot.
    ///
    /// `eventTypePublishable` is [Option#none] when this node cannot know — the probe needs the slice's
    /// own codec registry, which only a node hosting the slice has. Reporting `false` there would be a
    /// fabricated value, not a degenerate one.
    record ConsumerStatus(String streamName,
                          String configSection,
                          String artifact,
                          String methodName,
                          String consumerGroup,
                          boolean batchMode,
                          String eventType,
                          boolean sliceDeployedLocally,
                          Option<Boolean> eventTypePublishable,
                          List<PartitionCursor> assignedPartitions,
                          List<Integer> unassignedPartitions,
                          List<PartitionAssignment> partitionAssignments,
                          Option<String> diagnostic) {}

    /// #1271: the committed consumer assignment — the ONE authority for which node delivers a
    /// `(group, partition)`. `committed` reads this node's committed-state mirror; `writer` is the
    /// leader-only [ConsumerAssignmentWriter]; `applier` submits its `Put`s through consensus; `leader` is the same
    /// leadership the writer is gated by, and gates the #2600 candidate-gap warning the same way.
    record AssignmentAuthority(ConsumerAssignmentWriter.CommittedAssignments committed,
                               ConsumerAssignmentWriter writer,
                               Fn1<Promise<Unit>, List<KVCommand<AetherKey>>> applier,
                               BooleanSupplier leader) {
        public static AssignmentAuthority assignmentAuthority(ConsumerAssignmentWriter.CommittedAssignments committed,
                                                              ConsumerAssignmentWriter writer,
                                                              Fn1<Promise<Unit>, List<KVCommand<AetherKey>>> applier,
                                                              BooleanSupplier leader) {
            return new AssignmentAuthority(committed, writer, applier, leader);
        }
    }

    static StreamConsumerManager streamConsumerManager(StreamConsumerRegistry registry,
                                                       StreamConsumerRuntime runtime,
                                                       SliceInvoker invoker,
                                                       InvocationHandler invocationHandler,
                                                       SliceCodec nodeCodec,
                                                       PartitionOwnership ownership,
                                                       SlicePlacement placement,
                                                       NodeId self,
                                                       AssignmentAuthority authority) {
        return streamConsumerManager(registry,
                                     runtime,
                                     invoker,
                                     invocationHandler,
                                     nodeCodec,
                                     ownership,
                                     placement,
                                     self,
                                     TopicGroupDeclarationSource.none(),
                                     authority);
    }

    /// #386 registration entry point (option-(a) ruling): durable-topic groups join the reconcile
    /// as synthesized declarations from `topicGroups`. An empty source reproduces the 8-arg
    /// behavior exactly — placement, assignment, and failover logic are untouched by construction.
    static StreamConsumerManager streamConsumerManager(StreamConsumerRegistry registry,
                                                       StreamConsumerRuntime runtime,
                                                       SliceInvoker invoker,
                                                       InvocationHandler invocationHandler,
                                                       SliceCodec nodeCodec,
                                                       PartitionOwnership ownership,
                                                       SlicePlacement placement,
                                                       NodeId self,
                                                       TopicGroupDeclarationSource topicGroups,
                                                       AssignmentAuthority authority) {
        return streamConsumerManager(registry,
                                     runtime,
                                     invoker,
                                     invocationHandler,
                                     nodeCodec,
                                     ownership,
                                     placement,
                                     self,
                                     topicGroups,
                                     authority,
                                     CommittedEpochSource.none());
    }

    /// #1333: with the committed-epoch source, so a pass restarts a consumer whose group was rewound.
    static StreamConsumerManager streamConsumerManager(StreamConsumerRegistry registry,
                                                       StreamConsumerRuntime runtime,
                                                       SliceInvoker invoker,
                                                       InvocationHandler invocationHandler,
                                                       SliceCodec nodeCodec,
                                                       PartitionOwnership ownership,
                                                       SlicePlacement placement,
                                                       NodeId self,
                                                       TopicGroupDeclarationSource topicGroups,
                                                       AssignmentAuthority authority,
                                                       CommittedEpochSource committedEpochs) {
        var manager = new ManagerState(registry,
                                       runtime,
                                       invoker,
                                       invocationHandler,
                                       nodeCodec,
                                       ownership,
                                       placement,
                                       self,
                                       topicGroups,
                                       committedEpochs,
                                       ManagerState.HANDLER_TIMEOUT,
                                       authority);

        registry.setChangeListener(manager::onDeclarationChange);

        return manager;
    }

    final class ManagerState implements StreamConsumerManager {
        private static final Logger log = LoggerFactory.getLogger(StreamConsumerManager.class);

        private static final TypeToken<Unit> UNIT_TYPE_TOKEN = new TypeToken<>() {};

        /// #1238: bound on one handler invocation. The consumer runtime runs ONE serial delivery loop per
        /// (group, partition), so a handler that never resolves would hold that partition forever; a
        /// timed-out invocation is a delivery FAILURE and goes through the group's error strategy (retry,
        /// then dead-letter). 30s is the value the deleted `StreamConsumerAdapter` used (#577); no
        /// configuration surface for it exists. [design intent — unverified: not derived from a measured
        /// handler-latency distribution.]
        static final TimeSpan HANDLER_TIMEOUT = TimeSpan.timeSpan(30).seconds();

        private final StreamConsumerRegistry registry;
        private final StreamConsumerRuntime runtime;
        private final SliceInvoker invoker;
        private final InvocationHandler invocationHandler;
        private final SliceCodec nodeCodec;
        private final PartitionOwnership ownership;
        private final SlicePlacement placement;
        private final NodeId self;
        private final TopicGroupDeclarationSource topicGroups;
        private final CommittedEpochSource committedEpochs;
        private final TimeSpan handlerTimeout;
        private final AssignmentAuthority authority;
        private final Map<SubscriptionKey, ConsumerDeclaration> active = new ConcurrentHashMap<>();
        /// #1271: the committed assignment epoch each active subscription was admitted under.
        private final Map<SubscriptionKey, Epoch> admittedEpochs = new ConcurrentHashMap<>();
        /// #3835: the committed rewind epoch each held key's consumer was last restarted for. An answered epoch restarts
        /// a consumer at most once: a stale FOUND stays the node's answer until a later read lands, and without this a
        /// pass between the restart and that landing abandoned the restarted consumer again for the same epoch. Dropped
        /// with the key ([#forget]) and once the pass's answer for the key is any other epoch or none, so a new rewind to
        /// the same epoch value restarts again. Written only under `passLock`.
        private final Map<SubscriptionKey, RewindEpoch> restartedFor = new ConcurrentHashMap<>();
        /// #752: keys a pass reported as diverged and has not yet reported as repaired. Written only under `passLock`.
        private final Set<SubscriptionKey> diverged = ConcurrentHashMap.newKeySet();
        /// #2600: declarations (by identity) this leader reported as ACTIVE on no live candidate and has not yet
        /// reported as restored. Written only under `passLock`.
        private final Map<String, ConsumerDeclaration> candidateGaps = new ConcurrentHashMap<>();
        /// #2600: identities [#reportCandidateGap] evaluated in the current pass. Written only under `passLock`.
        private final Set<String> gapsEvaluated = new HashSet<>();
        private final Map<String, Diagnosis> diagnoses = new ConcurrentHashMap<>();
        private final AtomicBoolean passRequested = new AtomicBoolean();
        private final AtomicBoolean stopped = new AtomicBoolean();
        private final Object passLock = new Object();
        /// #1389: node-wide, process-lifetime. Exposed via [StreamConsumerManager#attachSkippedNoLocalSliceCount].
        private final AtomicLong attachSkippedNoLocalSlice = new AtomicLong();
        /// #752: late-bound ([#setOperatorWarningSink]); log-only until the node wires its cluster sink.
        private volatile OperatorWarningSink operatorWarnings = OperatorWarningSink.logOnly();
        /// #4271: late-bound ([#setServingGate]); open until the node wires its serving gate.
        private volatile BooleanSupplier servingGate = () -> true;

        ManagerState(StreamConsumerRegistry registry,
                     StreamConsumerRuntime runtime,
                     SliceInvoker invoker,
                     InvocationHandler invocationHandler,
                     SliceCodec nodeCodec,
                     PartitionOwnership ownership,
                     SlicePlacement placement,
                     NodeId self,
                     TopicGroupDeclarationSource topicGroups,
                     CommittedEpochSource committedEpochs,
                     TimeSpan handlerTimeout,
                     AssignmentAuthority authority) {
            this.registry = registry;
            this.runtime = runtime;
            this.invoker = invoker;
            this.invocationHandler = invocationHandler;
            this.nodeCodec = nodeCodec;
            this.ownership = ownership;
            this.placement = placement;
            this.self = self;
            this.topicGroups = topicGroups;
            this.committedEpochs = committedEpochs;
            this.handlerTimeout = handlerTimeout;
            this.authority = authority;
        }

        private void onDeclarationChange(Object key, Option<ConsumerDeclaration> declaration) {
            reconcile();
        }

        /// #1267: the periodic tick and the registration-change listener call this on different
        /// threads. Unserialized, a pass that read the declarations before a registration landed could
        /// finish after the listener's pass attached that registration's partitions, and its
        /// `dropStale` would detach them until the next tick. So one pass runs at a time: a trigger
        /// records itself in `passRequested` BEFORE queuing on `passLock`, and whichever thread next
        /// holds the lock runs one pass on behalf of every trigger recorded so far — later entrants
        /// find the request already consumed and return. The pass reads its snapshot after consuming
        /// the request, so it sees every state change that preceded those triggers. A monitor, not a
        /// flag-only gate, so a pass that throws still releases it and cannot wedge reconciliation.
        ///
        /// A pass that finds the manager stopped attaches nothing; see [#stop].
        @Contract
        @Override
        public void reconcile() {
            passRequested.set(true);
            synchronized (passLock) {
                if (passRequested.getAndSet(false) && !stopped.get()) {
                    runPass();
                }
            }
        }

        /// #1267: ONE declaration snapshot per pass. The desired set, the collision check and the
        /// key->declaration resolution all read it — previously resolution re-collected every
        /// declaration once per desired key, and mixed snapshots within a pass.
        @Contract
        private void runPass() {
            var declarations = allDeclarations();
            var byGroup = declarationsByGroup(declarations);

            gapsEvaluated.clear();
            var collisions = collidingGroups(byGroup);
            var desired = declarations.stream()
                                      .flatMap(declaration -> desiredFor(declaration, collisions).stream())
                                      .collect(Collectors.toCollection(LinkedHashSet::new));

            forgetVanished();
            retireSuperseded();
            desired.forEach(key -> subscribeIfAbsent(key, byGroup));
            closeUnevaluatedGaps();
            reportRepaired(desired);
            dropStale(desired);
            restartRewound(byGroup);
        }

        /// #752, level-triggered: a subscription this manager holds as attached, but the consumer runtime no longer
        /// has, is consuming nothing — and `attach`'s `putIfAbsent` would skip it on every later pass, so it stayed
        /// that way, silently. Every write to `active` happens inside a pass or removes from `active` BEFORE the
        /// runtime, so after a pass the attached set is a subset of the runtime's; a key missing from the runtime
        /// means the runtime lost it behind this manager's back. Reported once per loss, and forgotten so this
        /// same pass re-attaches it when it is still desired here.
        private void forgetVanished() {
            var held = snapshotsByKey().keySet();

            active.keySet().stream().filter(key -> !held.contains(key)).toList().forEach(this::forgetVanished);
        }

        private void forgetVanished(SubscriptionKey key) {
            reportDiverged(key,
                           "Declarative stream consumer {}[{}] group={} was held as attached, but the consumer runtime has no subscription for it: delivery for it had stopped without a detach. Forgotten; re-attached in this pass if it is still assigned here",
                           key.streamName(),
                           key.partition(),
                           key.consumerGroup());
            forget(key);
            diverged.add(key);
        }

        /// #752: the recovery event for a divergence [#forgetVanished] reported, once per divergence. It is over when
        /// the key is attached again, or when the pass no longer wants it here (reassigned, undeclared, or parked, which
        /// has its own report), so nothing is left to attach. A key that is
        /// still desired but did not attach (slice not loaded, attach refused) stays open: the partition is still
        /// consumed by nobody, and a later pass reports the repair.
        private void reportRepaired(Set<SubscriptionKey> desired) {
            diverged.stream().toList().forEach(key -> reportRepaired(key, desired));
        }

        private void reportRepaired(SubscriptionKey key, Set<SubscriptionKey> desired) {
            if (active.containsKey(key)) {
                reportRepaired(key, "attached again, resuming from the group's last committed cursor");
            } else if (!desired.contains(key)) {
                reportRepaired(key,
                               "this pass no longer wants it attached on this node, so nothing is left to attach here");
            }
        }

        private void reportRepaired(SubscriptionKey key, String outcome) {
            diverged.remove(key);
            OperatorWarnings.raise(log,
                                   operatorWarnings,
                                   OperatorWarningCode.STREAM_CONSUMER_STATE_REPAIRED,
                                   subjectOf(key),
                                   "Declarative stream consumer {}[{}] group={} had diverged from the consumer runtime and is repaired: {}",
                                   key.streamName(),
                                   key.partition(),
                                   key.consumerGroup(),
                                   outcome);
        }

        private static String subjectOf(SubscriptionKey key) {
            return key.consumerGroup() + ":" + key.streamName() + "[" + key.partition() + "]";
        }

        /// #752: the attached set and the runtime disagree. Raised as an operator warning (log line plus cluster
        /// event), because it means a partition was not consumed while this node reported it attached.
        private void reportDiverged(SubscriptionKey key, String template, Object... args) {
            OperatorWarnings.raise(log,
                                   operatorWarnings,
                                   OperatorWarningCode.STREAM_CONSUMER_STATE_DIVERGED,
                                   subjectOf(key),
                                   template,
                                   args);
        }

        /// #752: a detach or abandon whose runtime call fails can only have found no subscription
        /// (`CONSUMER_NOT_FOUND`): the runtime had already lost it, so no final cursor flush was made. The key is
        /// forgotten either way, which is the state both sides now agree on. A point report with no recovery event:
        /// when it is raised nothing is left to repair.
        private void reportDetachFound(SubscriptionKey key, Cause cause) {
            OperatorWarnings.raise(log,
                                   operatorWarnings,
                                   OperatorWarningCode.STREAM_CONSUMER_DETACH_FOUND_NOTHING,
                                   subjectOf(key),
                                   "Detach of declarative stream consumer {}[{}] group={} found no subscription in the consumer runtime ({}): delivery for it had already stopped without a detach, and no final cursor flush was made, so the group resumes from its last committed cursor (point event; state already reconciled)",
                                   key.streamName(),
                                   key.partition(),
                                   key.consumerGroup(),
                                   cause.message());
        }

        /// #1333, level-triggered: a subscription whose committed epoch is STRICTLY newer than the one its
        /// consumer runs under was rewound by a projection rebuild. Abandon it — WITHOUT the final flush,
        /// which carries the old epoch and the KV applier refuses (#1271's `abandon` path, reused) — and
        /// re-attach it, so the fresh consumer fetches `(epoch', fromOffset)` and replays from there. The
        /// re-attach goes through admission again: the committed assignment record must still name this
        /// node. A consumer still fetching its cursor is left alone: it has no epoch yet and will pick up
        /// the committed one when the fetch lands.
        private void restartRewound(Map<ConsumerGroupKey, List<ConsumerDeclaration>> byGroup) {
            var snapshots = snapshotsByKey();
            var held = List.copyOf(active.keySet());
            var epochs = committedEpochs.forPass(held);
            var rewound = held.stream()
                              .filter(key -> rewoundBehind(Option.option(snapshots.get(key)),
                                                           epochs.apply(key)))
                              .toList();

            restartedFor.entrySet()
                        .removeIf(entry -> !epochs.apply(entry.getKey())
                                                  .equals(Option.some(entry.getValue())));
            rewound.forEach(key -> restartOnce(key, epochs.apply(key), byGroup));
        }

        /// #3835: the restart is the one abandon-and-reattach of a held key for a committed epoch; the same epoch seen
        /// again, while the key stays rewound behind it, is the stale answer already acted on.
        private void restartOnce(SubscriptionKey key,
                                 Option<RewindEpoch> committed,
                                 Map<ConsumerGroupKey, List<ConsumerDeclaration>> byGroup) {
            committed.filter(epoch -> !epoch.equals(restartedFor.get(key)))
                     .onPresent(epoch -> restartForRewind(key, epoch, byGroup));
        }

        private static boolean rewoundBehind(Option<SubscriptionSnapshot> snapshot,
                                             Option<RewindEpoch> committedEpoch) {
            return snapshot.filter(live -> !live.awaitingCursorFetch())
                           .map(live -> committedEpoch.map(committed -> committed.isStrictlyAfter(live.rewindEpoch()))
                                                      .or(false))
                           .or(false);
        }

        private void restartForRewind(SubscriptionKey key,
                                      RewindEpoch committed,
                                      Map<ConsumerGroupKey, List<ConsumerDeclaration>> byGroup) {
            log.info("Consumer group {} on {}[{}] was rewound (committed epoch is newer than the consumer's); restarting it at the rewound cursor",
                     key.consumerGroup(),
                     key.streamName(),
                     key.partition());
            abandon(key);
            restartedFor.put(key, committed);
            subscribeIfAbsent(key, byGroup);
        }

        private Map<SubscriptionKey, SubscriptionSnapshot> snapshotsByKey() {
            return runtime.subscriptions()
                          .stream()
                          .collect(Collectors.toMap(snapshot -> new SubscriptionKey(snapshot.streamName(),
                                                                                    snapshot.partition(),
                                                                                    snapshot.consumerGroup()),
                                                    snapshot -> snapshot,
                                                    (first, _) -> first));
        }

        /// The put is the trigger, the pass is the decision: [#restartRewound] re-reads the committed
        /// epoch, so a stale or reordered notification cannot restart anything the KV does not justify.
        @Contract
        @Override
        public void onCheckpointPut(ValuePut<?, ?> put) {
            if (put.cause().key() instanceof StreamCursorCheckpointKey key && put.cause().value() instanceof StreamCursorCheckpointValue value && rewindsHeldConsumer(key,
                                                                                                                                                                      value)) {
                reconcile();
            }
        }

        private boolean rewindsHeldConsumer(StreamCursorCheckpointKey key, StreamCursorCheckpointValue value) {
            var subscription = new SubscriptionKey(key.streamName(), key.partitionIndex(), key.consumerGroup());

            return active.containsKey(subscription) && Option.option(snapshotsByKey().get(subscription))
                                                             .map(live -> value.rewindEpoch()
                                                                               .isStrictlyAfter(live.rewindEpoch()))
                                                             .or(false);
        }

        /// Subscriptions this node SHOULD hold for one declaration, plus the loud reporting for the
        /// ways a declaration can end up consuming nothing. A `(stream, group)` claimed by more than
        /// one ARTIFACT BASE (#545) short-circuits here: neither side subscribes, and the diagnosis
        /// names every base involved. Two VERSIONS of the SAME base sharing a group is the intended
        /// blue-green collapse (see `TopicGroupDeclarationSource`) and is never flagged as a collision.
        private List<SubscriptionKey> desiredFor(ConsumerDeclaration declaration,
                                                 Map<ConsumerGroupKey, List<ArtifactBase>> collisions) {
            var colliding = Option.option(collisions.get(ConsumerGroupKey.consumerGroupKey(declaration)));

            if (colliding.isPresent()) {
                return declineColliding(declaration, colliding.unwrap());
            }

            var assignments = assignmentsFor(declaration);
            var bridge = invocationHandler.localSlice(declaration.artifact());

            recordDiagnosis(declaration, diagnose(declaration, assignments, bridge));
            reportCandidateGap(declaration, assignments);
            publishAssignments(declaration, assignments);

            return bridge.isPresent()
                   ? subscriptionKeys(declaration, admittedPartitions(declaration))
                   : unsubscribeAndDropAll(declaration);
        }

        /// #1389: partitions the COMMITTED record names this node for, that THIS PASS still computes for
        /// this node, while no local slice can consume them. Empty whenever the slice is local — then
        /// admission, not parking, is the question.
        ///
        /// BOTH halves are load-bearing. The committed record ALONE is also satisfied by a reassignment
        /// in flight: [#publishAssignments] submits the leader's `Put` through consensus without
        /// awaiting it, so the record still names the departing assignee for at least a round after the
        /// slice left it. Reporting that would raise a fault on every routine descale. What the
        /// intersection keeps is the state nothing repairs — the deployment map still says ACTIVE here,
        /// so [#candidateNodes] keeps computing this node, while the bridge is gone. `NodeDeploymentState`
        /// reaches it through `suspendSlice`, which unregisters the slice on quorum loss WITHOUT a
        /// transition because no write can commit then; the state lasts until the quorum returns and the
        /// reactivation either restores the bridge or, since #1660, commits FAILED. While it lasts no
        /// leader pass will move the partition and this WARN is the only observable.
        private List<Integer> parkedPartitions(ConsumerDeclaration declaration,
                                               List<PartitionAssignment> assignments,
                                               Option<SliceBridge> bridge) {
            return bridge.isPresent()
                   ? List.of()
                   : stillComputedHere(admittedPartitions(declaration), selfAssignedPartitions(assignments));
        }

        /// Partitions THIS PASS computes for this node, owner or not. [#forwardedPartitions] narrows the
        /// same set to those whose owner is elsewhere; this is the whole set.
        private List<Integer> selfAssignedPartitions(List<PartitionAssignment> assignments) {
            return assignments.stream()
                              .filter(assignment -> assignment.consumerNode()
                                                              .map(self::equals)
                                                              .or(false))
                              .map(PartitionAssignment::partition)
                              .toList();
        }

        private static List<Integer> stillComputedHere(List<Integer> admitted, List<Integer> computed) {
            var mine = Set.copyOf(computed);

            return admitted.stream()
                           .filter(mine::contains)
                           .toList();
        }

        /// #1271: on the leader, commit this pass's computed assignment as the per-partition records every
        /// node's admission reads. A follower's writer returns nothing. The apply is fire-and-forget: a
        /// failed or slow commit leaves the old record standing and the next tick re-drives it.
        private void publishAssignments(ConsumerDeclaration declaration, List<PartitionAssignment> assignments) {
            var commands = authority.writer()
                                    .writeAssignmentChanges(declaration.streamName(),
                                                            declaration.consumerGroup(),
                                                            assignments);

            if (!commands.isEmpty()) {
                authority.applier()
                         .apply(commands)
                         .onFailure(cause -> log.warn("Consumer assignment commit for {} group={} failed, next reconcile retries: {}",
                                                      declaration.streamName(),
                                                      declaration.consumerGroup(),
                                                      cause.message()));
            }
        }

        /// #1271: the partitions the COMMITTED records name this node for. This node's own computation
        /// ([#assignmentsFor]) no longer decides what it delivers — two nodes whose views of ownership or
        /// membership disagree would each compute themselves — it only feeds the leader's writer and the
        /// operator diagnosis. An absent record admits nobody.
        private List<Integer> admittedPartitions(ConsumerDeclaration declaration) {
            return ownership.partitionCount(declaration.streamName())
                            .map(count -> IntStream.range(0, count)
                                                   .filter(partition -> committedToSelf(declaration.streamName(),
                                                                                        partition,
                                                                                        declaration.consumerGroup()).isPresent())
                                                   .boxed()
                                                   .toList())
                            .or(List.of());
        }

        private Option<ConsumerAssignmentValue> committedToSelf(String stream, int partition, String group) {
            return authority.committed()
                            .assignmentOf(stream, partition, group)
                            .filter(record -> record.assignee()
                                                    .equals(self));
        }

        private Option<ConsumerAssignmentValue> committedToSelf(SubscriptionKey key) {
            return committedToSelf(key.streamName(), key.partition(), key.consumerGroup());
        }

        /// Is `key` still this node's at exactly `epoch`, as the committed-state mirror shows it now.
        private boolean stillAdmitted(SubscriptionKey key, Epoch epoch) {
            return committedToSelf(key).map(record -> record.epoch()
                                                            .equals(epoch))
                                  .or(false);
        }

        /// #1271: a subscription admitted under an epoch that is no longer the committed one — the
        /// assignment moved away and back (A→B→A) since it attached — is abandoned so this pass re-attaches
        /// it under the current epoch. Its cursor state predates the other node's tenure and must not be
        /// trusted; the re-attach resumes from the committed cursor.
        private void retireSuperseded() {
            admittedEpochs.entrySet()
                          .stream()
                          .filter(entry -> committedToSelf(entry.getKey()).map(record -> !record.epoch()
                                                                                                .equals(entry.getValue()))
                                                          .or(false))
                          .map(Map.Entry::getKey)
                          .toList()
                          .forEach(this::detach);
        }

        private List<SubscriptionKey> declineColliding(ConsumerDeclaration declaration, List<ArtifactBase> bases) {
            recordDiagnosis(declaration, collisionDiagnosis(self, declaration, bases));

            return unsubscribeAndDropAll(declaration);
        }

        /// Declarations sharing one `(stream, group)` across more than one ARTIFACT BASE — the real
        /// #545 defect (`SubscriptionKey`/`ConsumerKey` correctly omit the artifact; this is the
        /// declaration-level check that keeps that key from ever being asked to serve two different
        /// artifacts). Keyed on `base()`, not the full version-carrying `Artifact`: two VERSIONS of one
        /// base legitimately collapse to one group during an upgrade window and must not be flagged.
        private static Map<ConsumerGroupKey, List<ArtifactBase>> collidingGroups(Map<ConsumerGroupKey, List<ConsumerDeclaration>> byGroup) {
            return byGroup.entrySet()
                          .stream()
                          .map(entry -> Map.entry(entry.getKey(),
                                                  distinctBases(entry.getValue())))
                          .filter(entry -> entry.getValue()
                                                .size() > 1)
                          .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        }

        /// The pass snapshot keyed by `(stream, group)`. Each group's list keeps the snapshot's
        /// encounter order, so resolution picks the same first match the full-list scan did.
        private static Map<ConsumerGroupKey, List<ConsumerDeclaration>> declarationsByGroup(List<ConsumerDeclaration> declarations) {
            return declarations.stream()
                               .collect(Collectors.groupingBy(ConsumerGroupKey::consumerGroupKey));
        }

        private static List<ArtifactBase> distinctBases(List<ConsumerDeclaration> declarations) {
            return declarations.stream()
                               .map(declaration -> declaration.artifact()
                                                              .base())
                               .distinct()
                               .sorted(Comparator.comparing(ArtifactBase::asString))
                               .toList();
        }

        /// The full partition→consumer map for a declaration, computed from the two mirrored inputs.
        /// Empty when the stream's config or the member view has not reached this node yet — both are
        /// transient startup states in which no assignment is made and no gap is claimed.
        private List<PartitionAssignment> assignmentsFor(ConsumerDeclaration declaration) {
            var candidates = candidateNodes(declaration);

            return ownership.partitionCount(declaration.streamName())
                            .filter(_ -> !ownership.liveMembers()
                                                   .isEmpty())
                            .map(count -> assignEachPartition(declaration, count, candidates))
                            .or(List.of());
        }

        private List<PartitionAssignment> assignEachPartition(ConsumerDeclaration declaration,
                                                              int count,
                                                              List<NodeId> candidates) {
            return IntStream.range(0, count)
                            .mapToObj(partition -> assignPartition(declaration, partition, candidates))
                            .toList();
        }

        /// The assignee for one partition: the HRW owner when it can run the slice, else the HRW pick
        /// over the nodes that can. Ranking the candidate set with the SAME function stream ownership
        /// uses keeps the choice deterministic and identical on every node.
        private PartitionAssignment assignPartition(ConsumerDeclaration declaration,
                                                    int partition,
                                                    List<NodeId> candidates) {
            var owner = ownership.ownerOf(declaration.streamName(), partition);
            var consumer = owner.filter(candidates::contains)
                                .orElse(() -> ReplicaPlacement.place(declaration.streamName(),
                                                                     partition,
                                                                     candidates,
                                                                     1)
                                                              .map(Placement::owner));

            return new PartitionAssignment(partition, consumer, owner);
        }

        /// Nodes that can actually run this consumer: the artifact is ACTIVE there AND the node is in
        /// the live member view, core or worker (#2600 — workers are outside the core-only ownership view,
        /// so the live set is the union of both tiers). `ACTIVE` and not merely "deployed" — a node still
        /// LOADING cannot invoke, and assigning to it would consume nothing while looking healthy.
        private List<NodeId> candidateNodes(ConsumerDeclaration declaration) {
            var live = Stream.concat(ownership.liveMembers().stream(),
                                     ownership.liveWorkers().stream())
                             .collect(Collectors.toSet());

            return placement.placement(declaration.artifact())
                            .entrySet()
                            .stream()
                            .filter(entry -> entry.getValue() == SliceState.ACTIVE)
                            .map(Map.Entry::getKey)
                            .filter(live::contains)
                            .toList();
        }

        /// True when the slice is deployed SOMEWHERE but has not reached `ACTIVE` on any node yet — a
        /// deployment in flight, not a gap. Distinguishing the two is what keeps a normal deploy from
        /// emitting the same alarm as a slice that is genuinely nowhere.
        ///
        /// Deployed somewhere AND ACTIVE nowhere: a slice ACTIVE on nodes that are not live candidates is a gap
        /// ([#reportCandidateGap]), not a deploy in flight (#2600).
        private boolean deploymentPending(ConsumerDeclaration declaration) {
            var states = placement.placement(declaration.artifact());

            return ! states.isEmpty() && !states.containsValue(SliceState.ACTIVE);
        }

        /// #2600: the slice is ACTIVE on at least one node, yet none of them is a live candidate. Before this check
        /// that state read as "not consumed YET" for a slice that had been ACTIVE for as long as the run lasted.
        private List<String> activeWithoutLiveCandidate(ConsumerDeclaration declaration) {
            return candidateNodes(declaration).isEmpty()
                   ? placement.placement(declaration.artifact())
                              .entrySet()
                              .stream()
                              .filter(entry -> entry.getValue() == SliceState.ACTIVE)
                              .map(entry -> entry.getKey()
                                                 .id())
                              .sorted()
                              .toList()
                   : List.of();
        }

        /// #2600, level-triggered: every pass re-derives the gap from current state, so a gap that the state no longer
        /// shows is closed whatever event ended it. Only the leader raises (one warning per declaration cluster-wide,
        /// as the assignment writer is leader-only); a node that is not the leader closes a gap it had opened. An empty
        /// assignment list is membership or the stream's config not yet resolved: it neither claims a gap nor closes one
        /// on the leader.
        private void reportCandidateGap(ConsumerDeclaration declaration, List<PartitionAssignment> assignments) {
            var identity = declarationIdentity(declaration);

            gapsEvaluated.add(identity);
            if (!authority.leader().getAsBoolean()) {
                closeGap(identity, "leadership moved: this node is no longer the leader that reports it");

                return;
            }

            if (assignments.isEmpty()) {
                return;
            }

            var hosts = activeWithoutLiveCandidate(declaration);

            if (!hosts.isEmpty()) {
                if (candidateGaps.putIfAbsent(identity, declaration) == null) {
                    raiseCandidateGap(declaration, identity, hosts);
                }
            } else if (!hasActivePlacement(declaration)) {
                closeGap(identity,
                         "slice " + declaration.artifact().asString()
                        + " is no longer deployed ACTIVE anywhere, so there is no gap to report");
            } else {
                closeGap(identity,
                         "a live candidate again: slice " + declaration.artifact().asString()
                        + " is ACTIVE on a live member, so its partitions are assigned");
            }
        }

        private boolean hasActivePlacement(ConsumerDeclaration declaration) {
            return placement.placement(declaration.artifact())
                            .containsValue(SliceState.ACTIVE);
        }

        /// #2600: a gap whose declaration this pass never evaluated (removed, or colliding) is no longer being checked.
        private void closeUnevaluatedGaps() {
            candidateGaps.keySet()
                         .stream()
                         .filter(identity -> !gapsEvaluated.contains(identity))
                         .toList()
                         .forEach(identity -> closeGap(identity,
                                                       "the declaration is no longer evaluated (removed or colliding), so there is no gap to report"));
        }

        private void closeGap(String identity, String reason) {
            Option.option(candidateGaps.remove(identity)).onPresent(declaration -> raiseCandidateRestored(declaration,
                                                                                                          identity,
                                                                                                          reason));
        }

        private void raiseCandidateGap(ConsumerDeclaration declaration, String identity, List<String> hosts) {
            OperatorWarnings.raise(log,
                                   operatorWarnings,
                                   OperatorWarningCode.STREAM_CONSUMER_NO_LIVE_CANDIDATE,
                                   identity,
                                   "Declarative stream consumer of stream {} (group {}) is NOT being consumed: slice {} is ACTIVE on {} but none of them is a live core or worker member in this node's membership view, so no partition can be assigned",
                                   declaration.streamName(),
                                   declaration.consumerGroup(),
                                   declaration.artifact().asString(),
                                   hosts);
        }

        private void raiseCandidateRestored(ConsumerDeclaration declaration, String identity, String reason) {
            OperatorWarnings.raise(log,
                                   operatorWarnings,
                                   OperatorWarningCode.STREAM_CONSUMER_CANDIDATE_RESTORED,
                                   identity,
                                   "Declarative stream consumer of stream {} (group {}) is no longer reported as having no live candidate: {}",
                                   declaration.streamName(),
                                   declaration.consumerGroup(),
                                   reason);
        }

        private static List<Integer> unassignedPartitions(List<PartitionAssignment> assignments) {
            return assignments.stream()
                              .filter(assignment -> assignment.consumerNode()
                                                              .isEmpty())
                              .map(PartitionAssignment::partition)
                              .toList();
        }

        /// Partitions this node consumes but does NOT own — its reads are forwarded to the owner.
        ///
        /// Requires the owner to be KNOWN. An unresolved owner is the bootstrap window, not a
        /// forwarding condition: reporting it as forwarded would raise an operator-visible claim about
        /// where reads are going before anything knows where that is.
        private List<Integer> forwardedPartitions(List<PartitionAssignment> assignments) {
            return assignments.stream()
                              .filter(assignment -> assignment.consumerNode()
                                                              .map(self::equals)
                                                              .or(false))
                              .filter(assignment -> assignment.ownerNode()
                                                              .map(owner -> !owner.equals(self))
                                                              .or(false))
                              .map(PartitionAssignment::partition)
                              .toList();
        }

        private List<SubscriptionKey> unsubscribeAndDropAll(ConsumerDeclaration declaration) {
            unsubscribeAllFor(declaration);

            return List.of();
        }

        private Diagnosis diagnose(ConsumerDeclaration declaration,
                                   List<PartitionAssignment> assignments,
                                   Option<SliceBridge> bridge) {
            return Diagnosis.diagnosis(self,
                                       declaration,
                                       assignments,
                                       unassignedPartitions(assignments),
                                       forwardedPartitions(assignments),
                                       parkedPartitions(declaration, assignments, bridge),
                                       bridge.map(loaded -> publishable(declaration, loaded)),
                                       deploymentPending(declaration));
        }

        /// #545: bypasses `Diagnosis.diagnosis`'s message derivation entirely — there is no assignment
        /// computation to report on here, only the named cross-artifact collision.
        private static Diagnosis collisionDiagnosis(NodeId node,
                                                    ConsumerDeclaration declaration,
                                                    List<ArtifactBase> bases) {
            return new Diagnosis(node,
                                 declaration.artifact(),
                                 declaration.methodName().name(),
                                 declaration.streamName(),
                                 false,
                                 Option.none(),
                                 declaration.eventType(),
                                 List.of(),
                                 List.of(),
                                 List.of(),
                                 List.of(),
                                 false,
                                 Option.some(collisionMessage(declaration, bases)));
        }

        private static String collisionMessage(ConsumerDeclaration declaration, List<ArtifactBase> bases) {
            return "consumer group '" + declaration.consumerGroup()
                 + "' on stream " + declaration.streamName()
                 + " is declared by " + bases.size()
                 + " different artifacts (" + bases.stream()
                                                   .map(ArtifactBase::asString)
                                                   .collect(Collectors.joining(", "))
                 + ") — sharing one consumer group across different artifacts is not supported in this"
                 + " release; none of them is consuming until the collision is resolved (rename the"
                 + " group or remove one of the conflicting declarations)";
        }

        private static List<SubscriptionKey> subscriptionKeys(ConsumerDeclaration declaration, List<Integer> mine) {
            return mine.stream()
                       .map(partition -> new SubscriptionKey(declaration.streamName(),
                                                             partition,
                                                             declaration.consumerGroup()))
                       .toList();
        }

        /// Can this event type actually be PUBLISHED to the stream? Answered against the codec the
        /// slice's own stream resources use — its slice codec, which layers the application's
        /// declared types over the node codec (#526). Before slice-scoped codecs this had to consult
        /// the node codec, which knew framework types only and therefore reported every
        /// application-defined event as unpublishable. A bridge carrying no codec of its own falls
        /// back to the node codec, which is then genuinely the codec in play.
        private boolean publishable(ConsumerDeclaration declaration, SliceBridge bridge) {
            return Result.lift(() -> Class.forName(declaration.eventType(),
                                                   false,
                                                   bridge.classLoader()))
                         .map(eventClass -> knownToCodec(bridge, eventClass))
                         .or(false);
        }

        private boolean knownToCodec(SliceBridge bridge, Class<?> eventClass) {
            return Result.lift(() -> bridge.sliceCodec()
                                           .or(nodeCodec)
                                           .lookupByClass(eventClass)).isSuccess();
        }

        private void recordDiagnosis(ConsumerDeclaration declaration, Diagnosis diagnosis) {
            var identity = declarationIdentity(declaration);
            var previous = Option.option(diagnoses.put(identity, diagnosis));

            if (!previous.map(diagnosis::equals).or(false)) {
                countIfParked(previous, diagnosis);
                diagnosis.log();
            }
        }

        /// #1389: ENTRY into the parked state only — a diagnosis that changes while the declaration stays
        /// parked (a partition moves in or out of the parked set) re-logs but does not re-count, so the
        /// counter answers "how many times did this node go blind on a group", not "how many reconcile
        /// passes noticed".
        ///
        /// An entry counted here always produces the parked WARN, never the silent path: [Diagnosis#log]
        /// reports `unassignedPartitions` ahead of the parked set, and the two cannot both be non-empty.
        /// A non-empty parked set means some partition was computed FOR this node, which means this node
        /// is a candidate, which means [#candidateNodes] is non-empty — and with a non-empty candidate
        /// list [#assignPartition] resolves a consumer for EVERY partition, so nothing is unassigned.
        private void countIfParked(Option<Diagnosis> previous, Diagnosis diagnosis) {
            if (!diagnosis.parkedPartitions().isEmpty() && previous.map(Diagnosis::parkedPartitions)
                                                                   .or(List.of())
                                                                   .isEmpty()) {
                attachSkippedNoLocalSlice.incrementAndGet();
            }
        }

        private void subscribeIfAbsent(SubscriptionKey key, Map<ConsumerGroupKey, List<ConsumerDeclaration>> byGroup) {
            declarationFor(key, byGroup).onPresent(declaration -> attach(key, declaration));
        }

        /// The ONE declaration-resolution point (#386 seam): declarative registrations UNION the
        /// synthesized durable-topic declarations. Read ONCE per pass (#1267): the reconcile's desired
        /// set and the key->declaration re-resolution below both use that one snapshot, so a source
        /// declaration can never be computed into a subscription key and then dropped on
        /// re-resolution.
        private List<ConsumerDeclaration> allDeclarations() {
            return Stream.concat(registry.allDeclarations().stream(),
                                 topicGroups.declarations().stream())
                         .toList();
        }

        /// The ONE key->declaration resolution point. Never `findFirst()` across ARTIFACT BASES: a
        /// match spanning more than one base is the #545 collision and is refused outright — logged,
        /// resolved to `none` — rather than picked arbitrarily. A match spanning VERSIONS of a single
        /// base is the intended blue-green collapse and picking either is correct: the group's cursor
        /// belongs to the group, not the version.
        ///
        /// #1267: resolved against the pass's own snapshot — the one `collidingGroups` was computed
        /// from, which already keeps a colliding group's keys out of `desired`. The refusal below is
        /// therefore a fail-closed backstop that no single-snapshot pass reaches; it stays so a future
        /// change to how `desired` is built cannot silently turn a collision into an arbitrary winner.
        private Option<ConsumerDeclaration> declarationFor(SubscriptionKey key,
                                                           Map<ConsumerGroupKey, List<ConsumerDeclaration>> byGroup) {
            var matches = byGroup.getOrDefault(ConsumerGroupKey.consumerGroupKey(key), List.of());
            var bases = distinctBases(matches);

            if (bases.size() > 1) {
                log.error("Declarative stream consumer group '{}' on stream {} is declared by {} different artifacts ({}) — refusing to resolve arbitrarily",
                          key.consumerGroup(),
                          key.streamName(),
                          bases.size(),
                          bases.stream().map(ArtifactBase::asString).collect(Collectors.joining(", ")));

                return Option.none();
            }

            return matches.stream()
                          .findFirst()
                          .map(Option::some)
                          .orElseGet(Option::none);
        }

        /// #1271: admission — attach only while the committed record names this node, and under the
        /// record's epoch. Re-read here rather than trusted from the desired set, which was computed a moment
        /// earlier in the same pass.
        ///
        /// #4271: attaches nothing while the serving gate is closed; the pass that follows the reopening attaches.
        private void attach(SubscriptionKey key, ConsumerDeclaration declaration) {
            if (!servingGate.getAsBoolean()) {
                return;
            }

            committedToSelf(key).onPresent(record -> attachAdmitted(key, declaration, record.epoch()));
        }

        private void attachAdmitted(SubscriptionKey key, ConsumerDeclaration declaration, Epoch epoch) {
            if (active.putIfAbsent(key, declaration) != null) {
                log.debug("Declarative stream consumer {}[{}] group={} already attached",
                          key.streamName(),
                          key.partition(),
                          key.consumerGroup());

                return;
            }

            admittedEpochs.put(key, epoch);
            invocationHandler.localSlice(declaration.artifact())
                             .onPresent(bridge -> doSubscribe(key, declaration, bridge, epoch))
                             .onEmpty(() -> dropUnloaded(key, declaration));
        }

        /// #1389: the slice was here when the desired set was computed and is gone now. Forgotten so the
        /// next pass re-evaluates it — but said out loud, because the committed record still names this
        /// node and nothing else will report the partition as consumed by nobody.
        private void dropUnloaded(SubscriptionKey key, ConsumerDeclaration declaration) {
            forget(key);
            attachSkippedNoLocalSlice.incrementAndGet();
            log.warn("Declarative stream consumer NOT attached: partitions [{}] of stream {} are committed to this node ({}) for consumer group {}, but slice {} is not loaded here — nothing is consuming them until the leader reassigns them or the slice activates here",
                     key.partition(),
                     key.streamName(),
                     self.id(),
                     key.consumerGroup(),
                     declaration.artifact());
        }

        private void forget(SubscriptionKey key) {
            active.remove(key);
            admittedEpochs.remove(key);
            restartedFor.remove(key);
        }

        private void doSubscribe(SubscriptionKey key,
                                 ConsumerDeclaration declaration,
                                 SliceBridge bridge,
                                 Epoch epoch) {
            runtime.subscribe(key.streamName(),
                              key.partition(),
                              consumerConfigFor(key, declaration),
                              callbackFor(key, declaration, bridge),
                              IdlePolicy.KEEP_UNTIL_UNSUBSCRIBED,
                              fenceFor(key, epoch))
                   .onSuccess(_ -> logAttached(key, declaration))
                   .onFailure(cause -> failAttach(key, cause));
        }

        private static void logAttached(SubscriptionKey key, ConsumerDeclaration declaration) {
            log.info("Declarative stream consumer attached: {}[{}] -> {}.{} (group={}, batch={})",
                     key.streamName(),
                     key.partition(),
                     declaration.artifact(),
                     declaration.methodName().name(),
                     declaration.consumerGroup(),
                     declaration.batchMode());
            if (declaration.batchMode()) {
                log.info("Batch consumer {}.{} receives SINGLETON batches in this release — the declared List<T> parameter is delivered one event at a time; true batching is not yet implemented",
                         declaration.artifact(),
                         declaration.methodName().name());
            }
        }

        /// The runtime re-checks [ConsumerFence#admitted] before every delivery pass — a read of this
        /// node's committed-state mirror, no consensus round — so delivery stops at the next pass once the
        /// mirror applies a reassignment, without waiting for the next reconcile tick.
        private ConsumerFence fenceFor(SubscriptionKey key, Epoch epoch) {
            return new ConsumerFence() {
                @Override
                public Epoch epoch() {
                    return epoch;
                }

                @Override
                public boolean admitted() {
                    return stillAdmitted(key, epoch) && servingGate.getAsBoolean();
                }
            };
        }

        private void failAttach(SubscriptionKey key, Cause cause) {
            forget(key);
            log.error("Declarative stream consumer FAILED to attach: {}[{}] group={}: {}",
                      key.streamName(),
                      key.partition(),
                      key.consumerGroup(),
                      cause.message());
        }

        private ConsumerCallback callbackFor(SubscriptionKey key, ConsumerDeclaration declaration, SliceBridge bridge) {
            return (offset, payload, _) -> deliver(key, declaration, bridge, offset, payload);
        }

        /// Durable-topic groups take the spec-cadence config (durable-pubsub-spec §6/§7 — 5
        /// attempts, 500ms checkpoint); declarative consumers keep the defaults they always had.
        private static ConsumerConfig consumerConfigFor(SubscriptionKey key, ConsumerDeclaration declaration) {
            return DurableTopicNames.isTopicStream(key.streamName())
                   ? DurableGroupIdentity.consumerConfig(declaration.consumerGroup())
                   : ConsumerConfig.consumerConfig(declaration.consumerGroup());
        }

        private Promise<Unit> deliver(SubscriptionKey key,
                                      ConsumerDeclaration declaration,
                                      SliceBridge bridge,
                                      long offset,
                                      byte[] payload) {
            return DurableTopicNames.isTopicStream(declaration.streamName())
                   ? deliverTopicEvent(key, declaration, offset, payload)
                   : bridge.decode(payload)
                           .flatMap(event -> invokeConsumer(declaration, event));
        }

        /// Durable-topic events arrive wrapped (durable-pubsub-spec §8): the [TopicEventEnvelope]
        /// is a NODE-codec system type (tag-pinned), decoded here; the PAYLOAD inside it was
        /// encoded by the PUBLISHING slice's codec and is decoded with the SUBSCRIBING slice's
        /// bridge, the same cross-slice type contract every RPC message already rides. The
        /// handler's promise is the ack — nothing else about delivery differs from a declarative
        /// consumer, which is the point of the option-(a) reuse.
        ///
        /// #1295: the delivery carries its [MessageContext] — the envelope's `messageId` (the §8
        /// idempotency key), the topic address, and the partition and offset it was read from. The
        /// subscribing slice's bridge decodes the payload and hands a context-carrying (2-arg) subscriber
        /// `contextualEvent(event, context)`, a 1-arg subscriber the bare event. The invocation is LOCAL by
        /// construction ([SliceInvoker#invokeLocalWithContext] never forwards), which is what lets the
        /// context stay an in-process value.
        private Promise<Unit> deliverTopicEvent(SubscriptionKey key,
                                                ConsumerDeclaration declaration,
                                                long offset,
                                                byte[] rawEvent) {
            return Result.lift(() -> nodeCodec.<TopicEventEnvelope> decode(rawEvent))
                         .async()
                         .flatMap(envelope -> invoker.invokeLocalWithContext(declaration.artifact(),
                                                                             declaration.methodName(),
                                                                             envelope.payload(),
                                                                             contextOf(key, offset, envelope))
                                                     .timeout(handlerTimeout));
        }

        private static MessageContext contextOf(SubscriptionKey key, long offset, TopicEventEnvelope envelope) {
            return MessageContext.messageContext(envelope.messageId(),
                                                 DurableTopicNames.topicAddressOf(key.streamName()),
                                                 key.partition(),
                                                 offset);
        }

        private Promise<Unit> invokeConsumer(ConsumerDeclaration declaration, Object event) {
            return invoker.invokeLocal(declaration.artifact(),
                                       declaration.methodName(),
                                       payloadFor(declaration, event),
                                       UNIT_TYPE_TOKEN)
                          .timeout(handlerTimeout)
                          .mapToUnit();
        }

        /// A batch-declared method takes `List<T>`; it is handed a singleton list. That satisfies the
        /// declared contract (a batch consumer must accept any batch size) without pretending true
        /// batching exists — see the attach-time log line.
        private static Object payloadFor(ConsumerDeclaration declaration, Object event) {
            return declaration.batchMode()
                   ? List.of(event)
                   : event;
        }

        private void dropStale(Set<SubscriptionKey> desired) {
            active.keySet().stream().filter(key -> !desired.contains(key)).toList().forEach(this::detach);
        }

        /// #545: scoped by BOTH stream and group — group alone over-detaches when two unrelated
        /// streams happen to reuse the same consumer group string, since [SubscriptionKey] carries
        /// the stream but this lookup used to ignore it. `attach()`'s `putIfAbsent` check means a
        /// same-pass over-detach of a still-desired declaration self-heals before `reconcile()`
        /// returns — the final membership was never wrong — but it cost a spurious unsubscribe then
        /// resubscribe round trip on a stream that never collided: a needless graceful cursor flush
        /// and fresh resume on every unrelated reconcile tick that happens to share a group name.
        private void unsubscribeAllFor(ConsumerDeclaration declaration) {
            active.keySet()
                  .stream()
                  .filter(key -> key.streamName()
                                    .equals(declaration.streamName()) && key.consumerGroup()
                                                                            .equals(declaration.consumerGroup()))
                  .toList()
                  .forEach(this::detach);
        }

        /// #1271: a node still admitted at the epoch it attached under detaches gracefully — its final flush
        /// is the cursor's last word. A node that has LOST the assignment abandons without the flush: the
        /// store would refuse it, and it could only describe progress on a partition that is no longer
        /// this node's.
        private void detach(SubscriptionKey key) {
            var stillOurs = Option.option(admittedEpochs.get(key)).map(epoch -> stillAdmitted(key, epoch)).or(false);

            forget(key);
            release(key, stillOurs).onSuccess(_ -> logDetached(key, stillOurs))
                   .onFailure(cause -> reportDetachFound(key, cause));
        }

        private Result<Unit> release(SubscriptionKey key, boolean stillOurs) {
            return stillOurs
                   ? runtime.unsubscribe(key.streamName(), key.partition(), key.consumerGroup())
                   : runtime.abandon(key.streamName(), key.partition(), key.consumerGroup());
        }

        private static void logDetached(SubscriptionKey key, boolean flushed) {
            log.info("Declarative stream consumer detached: {}[{}] group={} ({})",
                     key.streamName(),
                     key.partition(),
                     key.consumerGroup(),
                     flushed
                     ? "cursor flushed"
                     : "assignment lost, no final flush");
        }

        /// The detach sweep holds `passLock`, so a pass already in flight finishes first and whatever it
        /// attached is swept. The lock alone is not enough: a caller queued behind it, or a tick that
        /// outlives the stop, would run a pass afterwards and re-attach — so `stopped` is set first and
        /// every later pass sees it.
        @Contract
        @Override
        public void stop() {
            stopped.set(true);
            synchronized (passLock) {
                active.keySet().stream().toList().forEach(this::detach);
                diagnoses.clear();
                candidateGaps.keySet().stream().toList().forEach(identity -> closeGap(identity, "the manager stopped"));
            }

            log.info("Declarative stream consumer manager stopped");
        }

        /// #752 (v1890): under `passLock`, like [#stop]. Without it the abandon could meet a pass between `attach`'s
        /// `putIfAbsent` and the runtime subscribe: the abandon found no subscription and raised a FALSE divergence
        /// warning, and the attach then subscribed behind it, leaving a runtime subscription nothing tracked. Cost: the
        /// quorum-loss stop waits for at most one pass already in flight.
        @Contract
        @Override
        public void abandonAll() {
            synchronized (passLock) {
                var keys = active.keySet().stream().toList();

                keys.forEach(this::abandon);
                log.warn("Quorum lost — abandoned {} declarative stream consumer subscription(s) without a final flush (#1271)",
                         keys.size());
            }
        }

        private void abandon(SubscriptionKey key) {
            forget(key);
            runtime.abandon(key.streamName(),
                            key.partition(),
                            key.consumerGroup())
                   .onFailure(cause -> reportDetachFound(key, cause));
        }

        @Override
        public int activeSubscriptionCount() {
            return active.size();
        }

        @Contract
        @Override
        public void setOperatorWarningSink(OperatorWarningSink sink) {
            this.operatorWarnings = sink;
        }

        @Contract
        @Override
        public void setServingGate(BooleanSupplier open) {
            this.servingGate = open;
        }

        @Override
        public long cursorCommitFailureCount() {
            return runtime.cursorCommitFailureCount();
        }

        @Override
        public long attachSkippedNoLocalSliceCount() {
            return attachSkippedNoLocalSlice.get();
        }

        @Override
        public List<ConsumerStatus> statuses() {
            var cursors = cursorsByKey();

            return registry.allDeclarations()
                           .stream()
                           .map(declaration -> statusOf(declaration, cursors))
                           .toList();
        }

        @Override
        public List<ConsumerStatus> topicGroupStatuses(String topicStream) {
            var cursors = cursorsByKey();

            return topicGroups.declarations()
                              .stream()
                              .filter(declaration -> declaration.streamName()
                                                                .equals(topicStream))
                              .map(declaration -> statusOf(declaration, cursors))
                              .toList();
        }

        private Map<SubscriptionKey, PartitionCursor> cursorsByKey() {
            return runtime.subscriptions()
                          .stream()
                          .collect(Collectors.toMap(snapshot -> new SubscriptionKey(snapshot.streamName(),
                                                                                    snapshot.partition(),
                                                                                    snapshot.consumerGroup()),
                                                    snapshot -> new PartitionCursor(snapshot.partition(),
                                                                                    snapshot.cursor(),
                                                                                    snapshot.stalled(),
                                                                                    snapshot.lastCursorCommitFailure(),
                                                                                    snapshot.deadLetterInFlight(),
                                                                                    snapshot.retryInFlight(),
                                                                                    snapshot.awaitingCursorFetch(),
                                                                                    snapshot.rewindEpoch()),
                                                    (first, _) -> first));
        }

        private ConsumerStatus statusOf(ConsumerDeclaration declaration,
                                        Map<SubscriptionKey, PartitionCursor> cursors) {
            var diagnosis = Option.option(diagnoses.get(declarationIdentity(declaration)));
            var assigned = assignedCursors(declaration, cursors);

            return new ConsumerStatus(declaration.streamName(),
                                      declaration.configSection(),
                                      declaration.artifact().asString(),
                                      declaration.methodName().name(),
                                      declaration.consumerGroup(),
                                      declaration.batchMode(),
                                      declaration.eventType(),
                                      diagnosis.map(Diagnosis::deployedLocally).or(false),
                                      diagnosis.flatMap(Diagnosis::eventTypePublishable),
                                      assigned,
                                      diagnosis.map(Diagnosis::unassignedPartitions).or(List.of()),
                                      diagnosis.map(Diagnosis::assignments).or(List.of()),
                                      diagnosis.flatMap(Diagnosis::message));
        }

        private List<PartitionCursor> assignedCursors(ConsumerDeclaration declaration,
                                                      Map<SubscriptionKey, PartitionCursor> cursors) {
            return active.keySet()
                         .stream()
                         .filter(key -> key.consumerGroup()
                                           .equals(declaration.consumerGroup()))
                         .map(cursors::get)
                         .filter(Objects::nonNull)
                         .sorted(Comparator.comparingInt(PartitionCursor::partition))
                         .toList();
        }

        private static String declarationIdentity(ConsumerDeclaration declaration) {
            return declaration.streamName()
                 + "/" + declaration.artifact()
                                    .asString()
                 + "/" + declaration.methodName()
                                    .name();
        }
    }

    record SubscriptionKey(String streamName, int partition, String consumerGroup) {}

    /// The #545 cross-artifact collision identity — deliberately NOT partition-scoped and NOT
    /// artifact-scoped, unlike `SubscriptionKey`/`ConsumerKey`. Those two answer "which physical
    /// consumer serializes reads for this group"; this one answers "which DIFFERENT artifacts are
    /// fighting over that same group", which the physical key can never see because it is not
    /// supposed to know about the artifact at all.
    record ConsumerGroupKey(String streamName, String consumerGroup) {
        static ConsumerGroupKey consumerGroupKey(ConsumerDeclaration declaration) {
            return new ConsumerGroupKey(declaration.streamName(), declaration.consumerGroup());
        }

        static ConsumerGroupKey consumerGroupKey(SubscriptionKey key) {
            return new ConsumerGroupKey(key.streamName(), key.consumerGroup());
        }
    }

    /// Why a declaration is (or is not) consuming, as this node computes it. Compared by value so the
    /// loud log fires on TRANSITIONS only — a 5-second reconcile tick must not spam a warning forever.
    ///
    /// `eventTypePublishable` is [Option#none] when the slice is not local: the probe needs the slice's
    /// own codec registry, so a node without the slice genuinely cannot know, and saying `false` there
    /// would invent a value.
    record Diagnosis(NodeId node,
                     Artifact artifact,
                     String methodName,
                     String streamName,
                     boolean deployedLocally,
                     Option<Boolean> eventTypePublishable,
                     String eventType,
                     List<PartitionAssignment> assignments,
                     List<Integer> unassignedPartitions,
                     List<Integer> forwardedPartitions,
                     List<Integer> parkedPartitions,
                     boolean deploymentPending,
                     Option<String> message) {
        private static final Logger log = LoggerFactory.getLogger(StreamConsumerManager.class);

        static Diagnosis diagnosis(NodeId node,
                                   ConsumerDeclaration declaration,
                                   List<PartitionAssignment> assignments,
                                   List<Integer> unassigned,
                                   List<Integer> forwarded,
                                   List<Integer> parked,
                                   Option<Boolean> publishable,
                                   boolean deploymentPending) {
            return new Diagnosis(node,
                                 declaration.artifact(),
                                 declaration.methodName().name(),
                                 declaration.streamName(),
                                 publishable.isPresent(),
                                 publishable,
                                 declaration.eventType(),
                                 assignments,
                                 unassigned,
                                 forwarded,
                                 parked,
                                 deploymentPending,
                                 message(node, declaration, unassigned, parked, publishable, deploymentPending));
        }

        /// The FAULT channel: populated only for a condition an operator must act on. Routine
        /// forwarding is deliberately NOT here — it is normal operation under the #535 assignment rule,
        /// and it is already visible structurally in `partitionAssignments`, where `consumerNode`
        /// differs from `ownerNode`. Mixing it in would destroy the property that makes this field
        /// useful: a non-empty `diagnostic` means something is wrong.
        private static Option<String> message(NodeId node,
                                              ConsumerDeclaration declaration,
                                              List<Integer> unassigned,
                                              List<Integer> parked,
                                              Option<Boolean> publishable,
                                              boolean deploymentPending) {
            if (!unassigned.isEmpty()) {
                return Option.some(unassignedText(declaration, unassigned, deploymentPending));
            }

            if (!parked.isEmpty()) {
                return Option.some(parkedText(node, declaration, parked));
            }

            if (publishable.map(known -> !known).or(false)) {
                return Option.some("event type " + declaration.eventType()
                                  + " has no codec in the slice's own codec registry, so it cannot be PUBLISHED to the stream at all"
                                  + " — this consumer will receive nothing until the slice registers a codec for it");
            }

            return Option.none();
        }

        /// A deployment in flight and a slice that is nowhere both produce an EMPTY candidate set, so
        /// the text has to separate them: the first is what every normal deploy looks like for a few
        /// seconds, the second is the one an operator must act on.
        private static String unassignedText(ConsumerDeclaration declaration,
                                             List<Integer> unassigned,
                                             boolean deploymentPending) {
            return deploymentPending
                   ? "partitions " + unassigned
                    + " of stream " + declaration.streamName()
                    + " are not being consumed YET — slice " + declaration.artifact()
                                                                          .asString()
                    + " is deployed but has not reached ACTIVE on any live node"
                   : "partitions " + unassigned
                    + " of stream " + declaration.streamName()
                    + " have a declared consumer in slice " + declaration.artifact()
                                                                         .asString()
                    + ", but that slice is ACTIVE on no live node — those partitions are NOT being"
                    + " consumed by anyone";
        }

        /// #1389: the committed assignee that cannot consume. WARN, not ERROR: the leader repairs it on its
        /// next pass once the deployment map stops saying ACTIVE here (every unload path writes that before
        /// it drops the bridge), so it is transient unless the map is stale — and then it is the only sign.
        /// Named before the forwarding INFO, which would otherwise claim this node is consuming.
        private static String parkedText(NodeId node, ConsumerDeclaration declaration, List<Integer> parked) {
            return "partitions " + parked
                 + " of stream " + declaration.streamName()
                 + " are committed to this node (" + node.id()
                 + ") for consumer group " + declaration.consumerGroup()
                 + ", but slice " + declaration.artifact()
                                               .asString()
                 + " is not loaded here — nothing is consuming them until the leader reassigns them or the slice activates here";
        }

        @Contract
        void log() {
            if (!unassignedPartitions.isEmpty()) {
                logUnassigned();

                return;
            }

            if (!parkedPartitions.isEmpty()) {
                message.onPresent(text -> log.warn("Declarative stream consumer {}.{}: {}", artifact, methodName, text));

                return;
            }

            if (eventTypePublishable.map(known -> !known).or(false)) {
                message.onPresent(text -> log.warn("Declarative stream consumer {}.{}: {}", artifact, methodName, text));

                return;
            }

            if (!forwardedPartitions.isEmpty()) {
                log.info("Declarative stream consumer {}.{}: consuming partitions {} of stream {} whose owner is another node — reads for them are forwarded to the owner",
                         artifact,
                         methodName,
                         forwardedPartitions,
                         streamName);

                return;
            }

            if (message.isPresent()) {
                message.onPresent(text -> log.error("Declarative stream consumer {}.{}: {}", artifact, methodName, text));

                return;
            }

            log.debug("Declarative stream consumer {}.{} on {}: assignments {}",
                      artifact,
                      methodName,
                      streamName,
                      assignments);
        }

        /// ERROR only for a REAL gap. A deployment still activating is the normal path — raising the
        /// same alarm for it would put an ERROR in the log of every successful deploy and teach
        /// operators to ignore the one that matters.
        @Contract
        private void logUnassigned() {
            if (deploymentPending) {
                message.onPresent(text -> log.info("Declarative stream consumer {}.{}: {}", artifact, methodName, text));

                return;
            }

            message.onPresent(text -> log.error("Declarative stream consumer GAP: {}", text));
        }
    }
}
