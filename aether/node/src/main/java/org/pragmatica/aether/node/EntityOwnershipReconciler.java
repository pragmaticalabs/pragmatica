// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.dht.EntityPartitionArc;
import org.pragmatica.aether.resource.entity.EntityKeyspaceRegistrar;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityKeyspaceRegistrationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityKeyspaceRegistrationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.stream.replication.OwnershipChangeLog;
import org.pragmatica.aether.stream.replication.PartitionKey;
import org.pragmatica.aether.stream.replication.ReplicaPlacement;
import org.pragmatica.aether.stream.replication.ReplicaPlacement.Placement;
import org.pragmatica.aether.stream.replication.StreamPartitionOwnershipWriter;
import org.pragmatica.aether.stream.replication.StreamPartitionOwnershipWriter.HrwOwner;
import org.pragmatica.aether.stream.replication.StreamPartitionOwnershipWriter.IsrInputs;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// #345 I1 narrow C — the durable-entity ownership reconcile: one level-triggered tick with two
/// idempotent halves, plus the [EntityKeyspaceRegistrar] seam slices declare through. Extracted from
/// the `AetherNode` wiring so the decision logic is unit-testable off a seeded [KVStore] (the
/// `ClusterTopologyRoutes.assembleOwnershipResponse` precedent) — an interface's static helpers can
/// only be public or private, and neither is a testing seam.
///
/// **Half 1, every node:** make this node's committed per-node registrations equal its
/// locally-declared keyspaces — in BOTH directions. A registration is what tells the LEADER a keyspace
/// exists AND that this node hosts it, and the leader may not host the slice, so the declaration has
/// to be cluster-visible. Asserting rather than writing once is the `SystemStreamRegistrar` lesson: a
/// single fire-and-forget apply that failed in a transient unquorate window would strand the keyspace
/// unowned forever. Pruning committed-but-undeclared records is what makes a retraction durable and
/// what heals the state retract can never see — a node that died and restarted without the slice; a
/// stale record on a LIVE node would otherwise keep it a placement candidate for a keyspace it can no
/// longer serve.
///
/// **The prune gate (#702).** The two directions of half 1 carry asymmetric evidence. A `Put`
/// re-asserts what this node's declared set CONTAINS — self-correcting, and deliberately kept firing
/// through unquorate windows so a registration can never strand. A `Remove` asserts an ABSENCE, and an
/// empty declared set on a node that is not a live cluster participant is not evidence of absence: a
/// constructed-but-never-started node (the #644 family) holds an empty declared set beside whatever
/// committed self-registrations its KV replica carries, and without a gate every one of them reads as
/// stale and becomes a mass-removal issued into consensus. The removal half is therefore gated on the
/// live consensus-active sample (`clusterNode::isActive`, the same accessor the activation heal and
/// leader election read): a node that never started — or dropped out of quorum, where its local view
/// is suspect anyway — collects NO removals, and the gate DEFERS the prune rather than cancelling it,
/// so the restart-without-the-slice heal fires on the first tick after the node is genuinely active.
/// Residual, accepted: on a restarted ACTIVE node the window between activation and slice redeploy
/// still prunes-then-reasserts (the level-triggered heal; during that window the node genuinely
/// cannot serve the keyspace). The puts and the minting half are NOT behind this gate — the put half
/// must keep asserting, and the minting half has its own leader gate.
///
/// **Half 2, leader only:** mint the ownership records. Every COMMITTED registration (not just this
/// node's, so any leader can drive any keyspace) expands to its `entity:<keyspace>` arcs, and the
/// entity-specific [StreamPartitionOwnershipWriter] decides each one over the keyspace's hosting set
/// (see [#arcOwner]). The writer self-gates on leadership before reading any committed state and
/// returns [Option#none] for an unchanged owner, so a follower and a steady-state leader both emit
/// nothing and the batch is skipped.
///
/// **The settle gate (#1734).** Registrations arrive one per node as each node provisions the slice, and an
/// autoscaler adds and removes hosts, so the hosting set is neither monotone nor known to be complete when a tick
/// reads it. Minting whatever is committed at tick time turned every late registration into an owner change (a fence
/// bump with no readiness handoff), and a change every few seconds keeps the new owner's not-yet-held window open.
/// Each keyspace therefore carries a fingerprint (partition count plus hosts that are also live members), and the
/// writer is steered by it. Both thresholds are TIME on an injected monotonic clock, never a count of passes: an
/// event kick ([#requestReconcile]) is a pass that takes no time, and counting it let three back-to-back kicks settle
/// a set that had been quiet for milliseconds.
/// - **settled** (the fingerprint unchanged for [#SETTLE_TICKS] tick intervals of time): owners are HRW over the
///   set, as before;
/// - **not settled, arc has a live committed owner**: that owner is kept, whatever HRW now prefers;
/// - **not settled, committed owner left the hosting set or the members**: HRW immediately — failover is never gated,
///   and a kick is how it is reached early;
/// - **not settled, arc has no record**: nothing is minted, until [#FIRST_MINT_CEILING_TICKS] tick intervals of time
///   have gone by without the set settling. The arc is then minted over the current set and the
///   `entity-ownership-unsettled-mint` operator warning names the keyspace, the number of set changes seen and the
///   ceiling. Existing owners are still never moved while unsettled.
///
/// Guarantee: owners converge to HRW(hosts ∩ members) once the hosting set has been quiet for [#SETTLE_TICKS] tick
/// intervals (10 s at the 5 s tick); while it is not quiet, no owner changes except failover of an owner that left,
/// and a first mint is delayed by at most [#FIRST_MINT_CEILING_TICKS] tick intervals (30 s). The quiet period is
/// observed at pass granularity, so on a loaded scheduler it can stretch by up to one tick interval. No claim under a
/// perpetually oscillating set, other than that arcs without a record are minted once at the ceiling and then stay put.
/// It does not bound write refusal and is not a readiness handoff: a moved arc's new owner can still be named before
/// its ring is held. Operator recovery: none needed; the warning is informational, and the set settling clears the
/// state.
///
/// **Exclusive authority.** Entity arcs are REAL streams since #345 I3 (`StreamEntityLogSubstrate`
/// creates `entity:<keyspace>` through `createStream`), so the stream-side replica reconcile also
/// walks them — for replica placement, which is correct and wanted. Its OWNERSHIP driver, however,
/// places over the whole member view and would fight this reconcile over the identical records,
/// re-placing entity arcs onto non-hosting nodes after every catalog or membership edge until the next
/// tick corrected them. [#withoutEntityArcs] is the boundary: the stream ownership driver filters
/// entity arcs out, making this class the ONLY writer of `entity:*` ownership.
public final class EntityOwnershipReconciler implements EntityKeyspaceRegistrar {
    private static final Logger LOG = LoggerFactory.getLogger(EntityOwnershipReconciler.class);
    /// Tick intervals (of time, not passes) the hosting-set fingerprint must stay unchanged before owners may be
    /// (re)placed. A marked guess (#1734): one interval already spans the observed 0.1-0.9 s registration gap, the second
    /// absorbs autoscaler jitter.
    public static final int SETTLE_TICKS = 2;
    /// Tick intervals after which an arc with no record is minted over an unsettled set anyway (30 s at the 5 s tick). A
    /// marked guess (#1734): the gate must delay a first mint, never starve it.
    public static final int FIRST_MINT_CEILING_TICKS = 6;

    private final Map<String, Integer> entityKeyspaces = new ConcurrentHashMap<>();
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final NodeId self;
    private final Supplier<List<NodeId>> membersSupplier;
    private final BooleanSupplier consensusActive;
    private final StreamPartitionOwnershipWriter writer;
    private final Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier;
    /// Where an event-triggered pass runs (see [#requestReconcile]) — injected so a test can run it inline.
    private final Executor reconcileExecutor;
    /// The registration view the writer's [HrwOwner] reads, refreshed ONCE per tick — the writer asks
    /// per arc, and answering each ask with a fresh full scan would make a tick O(arcs × records).
    private volatile Map<String, HostedKeyspace> committedKeyspaces = Map.of();
    private final long settleNanos;
    private final long ceilingNanos;
    private final LongSupplier nanoClock;
    private final OperatorWarningSink warningSink;
    /// Per-keyspace settle state, advanced once per pass in [#tick] and read by the writer's per-arc asks inside the
    /// same pass; the monitor on `tick` confines it to one thread at a time.
    private Map<String, Settling> settling = Map.of();
    /// Keyspaces whose ceiling mint was already announced in the current unsettled run.
    private final Set<String> ceilingAnnounced = new HashSet<>();

    private EntityOwnershipReconciler(KVStore<AetherKey, AetherValue> kvStore,
                                      NodeId self,
                                      Supplier<List<NodeId>> membersSupplier,
                                      BooleanSupplier consensusActive,
                                      BiFunction<HrwOwner, ArcHosting, StreamPartitionOwnershipWriter> writerFactory,
                                      Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                      Executor reconcileExecutor,
                                      long settleNanos,
                                      long ceilingNanos,
                                      LongSupplier nanoClock,
                                      OperatorWarningSink warningSink) {
        this.kvStore = kvStore;
        this.self = self;
        this.membersSupplier = membersSupplier;
        this.consensusActive = consensusActive;
        this.writer = writerFactory.apply(this::snapshotArcOwner, this::liveHostsOf);
        this.applier = applier;
        this.reconcileExecutor = reconcileExecutor;
        this.settleNanos = settleNanos;
        this.ceilingNanos = ceilingNanos;
        this.nanoClock = nanoClock;
        this.warningSink = warningSink;
    }

    /// `writerFactory` receives the hosting-set [HrwOwner] this reconciler computes and returns the
    /// writer to drive with it — the node passes the real `StreamPartitionOwnershipWriter` factory
    /// (keeping its leader/term/clock suppliers in the wiring), tests pass a recording or throwing one.
    /// `consensusActive` is the removal half's prune gate (see the type comment's "The prune gate").
    static EntityOwnershipReconciler entityOwnershipReconciler(KVStore<AetherKey, AetherValue> kvStore,
                                                               NodeId self,
                                                               Supplier<List<NodeId>> membersSupplier,
                                                               BooleanSupplier consensusActive,
                                                               Function<HrwOwner, StreamPartitionOwnershipWriter> writerFactory,
                                                               Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                               Executor reconcileExecutor) {
        return entityOwnershipReconciler(kvStore,
                                         self,
                                         membersSupplier,
                                         consensusActive,
                                         writerFactory,
                                         applier,
                                         reconcileExecutor,
                                         SETTLE_TICKS,
                                         FIRST_MINT_CEILING_TICKS,
                                         TimeSpan.timeSpan(5).seconds(),
                                         System::nanoTime,
                                         OperatorWarningSink.logOnly());
    }

    /// As above, with the settle gate explicit: the thresholds are `settleTicks` and `firstMintCeilingTicks` multiples of
    /// `tickInterval`, measured on `nanoClock` (monotonic). `settleTicks` of 0 is the pre-#1734 behaviour (every set is
    /// settled), which the tests use as the arming control.
    public static EntityOwnershipReconciler entityOwnershipReconciler(KVStore<AetherKey, AetherValue> kvStore,
                                                                      NodeId self,
                                                                      Supplier<List<NodeId>> membersSupplier,
                                                                      BooleanSupplier consensusActive,
                                                                      Function<HrwOwner, StreamPartitionOwnershipWriter> writerFactory,
                                                                      Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                                      Executor reconcileExecutor,
                                                                      int settleTicks,
                                                                      int firstMintCeilingTicks,
                                                                      TimeSpan tickInterval,
                                                                      LongSupplier nanoClock,
                                                                      OperatorWarningSink warningSink) {
        return entityOwnershipReconciler(kvStore,
                                         self,
                                         membersSupplier,
                                         consensusActive,
                                         (hrwOwner, _) -> writerFactory.apply(hrwOwner),
                                         applier,
                                         reconcileExecutor,
                                         settleTicks,
                                         firstMintCeilingTicks,
                                         tickInterval,
                                         nanoClock,
                                         warningSink);
    }

    /// As above, and `writerFactory` also receives the [ArcHosting] view, which a writer that must not hand an arc to a
    /// node that no longer hosts it narrows its owner-eligible members with (#2981; see [#hostingOnly]).
    public static EntityOwnershipReconciler entityOwnershipReconciler(KVStore<AetherKey, AetherValue> kvStore,
                                                                      NodeId self,
                                                                      Supplier<List<NodeId>> membersSupplier,
                                                                      BooleanSupplier consensusActive,
                                                                      BiFunction<HrwOwner, ArcHosting, StreamPartitionOwnershipWriter> writerFactory,
                                                                      Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                                      Executor reconcileExecutor,
                                                                      int settleTicks,
                                                                      int firstMintCeilingTicks,
                                                                      TimeSpan tickInterval,
                                                                      LongSupplier nanoClock,
                                                                      OperatorWarningSink warningSink) {
        return new EntityOwnershipReconciler(kvStore,
                                             self,
                                             membersSupplier,
                                             consensusActive,
                                             writerFactory,
                                             applier,
                                             reconcileExecutor,
                                             settleTicks * tickInterval.nanos(),
                                             firstMintCeilingTicks * tickInterval.nanos(),
                                             nanoClock,
                                             warningSink);
    }

    /// One keyspace's committed registration view: the hosting set, the arc span, and whether the
    /// hosts' declared partition counts disagreed (a rolling-redeploy window — surfaced as data so the
    /// tick can WARN and a test can assert the surfacing, instead of a log line nobody can see).
    /// `partitionCount` is the MAX across hosts: extra arcs are harmless no-ops, while minting fewer
    /// than a host fences against would strand that host's writes forever.
    public record HostedKeyspace(int partitionCount, Set<NodeId> hosts, boolean countsDisagree) {
        static HostedKeyspace hostedKeyspace(int partitionCount, NodeId host) {
            return new HostedKeyspace(partitionCount, Set.of(host), false);
        }

        HostedKeyspace merged(HostedKeyspace other) {
            var union = new HashSet<>(hosts);

            union.addAll(other.hosts());

            return new HostedKeyspace(Math.max(partitionCount, other.partitionCount()),
                                      Set.copyOf(union),
                                      countsDisagree || other.countsDisagree() || partitionCount != other.partitionCount());
        }
    }

    /// Record a locally-provisioned entity keyspace. Synchronous and IO-free, per the
    /// [EntityKeyspaceRegistrar] contract: provisioning must return a resolved promise, and a slice load
    /// that blocked on a consensus round would fail whenever the cluster was briefly unquorate.
    /// [#tick] does the committing, and keeps doing it until it sticks.
    @Override
    public Unit declare(String keyspace, int partitionCount) {
        entityKeyspaces.put(keyspace, partitionCount);

        return Unit.unit();
    }

    /// Forget a locally-unloaded entity keyspace — the retract mirror of [#declare], same contract.
    /// A [#tick] sees "committed for this node but not declared" and prunes the record, which
    /// is also how a node that restarted WITHOUT the slice sheds its stale registration.
    ///
    /// The prune is requested NOW ([#requestReconcile]) rather than left to the periodic tick: from the
    /// moment the slice unloads, this node is still the committed owner of arcs it cannot serve until the
    /// registration is pruned AND the leader re-mints. Waiting a full interval for the first half is what
    /// made that window seconds long; the second half is shortened by [#onRegistrationRemoved].
    @Override
    public Unit retract(String keyspace) {
        entityKeyspaces.remove(keyspace);
        requestReconcile();

        return Unit.unit();
    }

    /// Run one reconcile pass off the caller's thread, now. Event-triggered, as the level-triggered
    /// periodic [#tick] cannot be the only way a hosting-set change reaches the leader: the interval is
    /// the length of the handoff window it would otherwise leave open. The periodic tick stays as the
    /// backstop — a kick whose apply failed is healed by the next interval, never lost.
    @Contract
    void requestReconcile() {
        reconcileExecutor.execute(this::tick);
    }

    /// Route target for committed-registration REMOVALS: a hosting-set shrink must reach the leader's mint
    /// now, since until the leader re-mints the retracted node is still the committed owner. Any other
    /// removal is ignored. Runs on every node; the writer's leader gate leaves followers a no-op.
    @Contract
    public void onRegistrationRemoved(ValueRemove<?, ?> removal) {
        if (removal.cause().key() instanceof EntityKeyspaceRegistrationKey) {
            requestReconcile();
        }
    }

    /// One reconcile pass — both halves, in order, so a tick that registers a keyspace can mint its
    /// arcs on the next pass over committed state.
    ///
    /// `synchronized` because passes now have three triggers (the periodic tick, [#retract], a committed
    /// removal) on different threads, and two concurrent passes would each compute the same delta and commit
    /// it twice. The body never blocks — every apply is fire-and-forget — so serialising costs nothing.
    @Contract
    public synchronized void tick() {
        // ScheduledExecutorService CANCELS a periodic task whose run throws, silently and permanently.
        // This tick is the only thing that ever mints entity ownership records, so a single throw would
        // leave every entity write refused forever with a cause that says "transient" — undiagnosable
        // from the outside, because the symptom is indistinguishable from a slow reconcile. Catching here
        // keeps the driver alive and names the failure. This is an adapter-boundary lift, not business
        // logic swallowing an error.
        try {
            var registrationChanges = registrationDelta(kvStore, entityKeyspaces, self, consensusActive.getAsBoolean());

            if (!registrationChanges.isEmpty()) {
                LOG.info("Entity keyspace: committing {} registration change(s)", registrationChanges.size());
            }

            applyBatch(registrationChanges, "registration change(s)");
            var scanned = scanRegistrations(kvStore);

            committedKeyspaces = scanned;
            settling = advanceSettling(scanned, membersSupplier.get(), nanoClock.getAsLong());
            var arcs = entityArcs(scanned);
            var proposals = writer.proposeOwnershipChanges(arcs);

            if (!proposals.isEmpty()) {
                LOG.info("Entity ownership: minting {} record(s) across {} declared arc(s)",
                         proposals.size(),
                         arcs.size());
            }

            applyOwnershipBatch(proposals);
        } catch (RuntimeException e) {
            LOG.warn("Entity ownership reconcile tick failed: {} — retried next tick", e.toString(), e);
        }
    }

    /// The [HrwOwner] seam bound into the writer at construction: answers each per-arc ask from the
    /// snapshot the current tick published, plus a fresh member read, steered by the settle gate (see the type
    /// comment's "The settle gate"). The writer asks only on a leader, so the ceiling announcement below is
    /// leader-only too.
    private Option<NodeId> snapshotArcOwner(String arcName, int partition) {
        var members = membersSupplier.get();
        var hrw = arcOwner(committedKeyspaces, members, arcName, partition);

        return EntityPartitionArc.keyspaceOf(arcName)
                                 .flatMap(keyspace -> Option.option(settling.get(keyspace)).map(state -> gated(keyspace,
                                                                                                               state,
                                                                                                               hrw,
                                                                                                               members,
                                                                                                               arcName,
                                                                                                               partition)))
                                 .or(hrw);
    }

    private Option<NodeId> gated(String keyspace,
                                 Settling state,
                                 Option<NodeId> hrw,
                                 List<NodeId> members,
                                 String arcName,
                                 int partition) {
        if (state.settled()) {
            return hrw;
        }

        return committedOwner(arcName, partition).fold(() -> firstMint(keyspace, state, hrw),
                                                       owner -> keptOrFailedOver(keyspace, owner, hrw, members));
    }

    /// Unsettled and the arc has an owner: keep it while it is still a registered, live host — the writer sees an
    /// unchanged owner and emits nothing. A departed owner is failover, which the gate never delays.
    private Option<NodeId> keptOrFailedOver(String keyspace, NodeId owner, Option<NodeId> hrw, List<NodeId> members) {
        var hosted = Option.option(committedKeyspaces.get(keyspace))
                           .map(keyspaceHosts -> keyspaceHosts.hosts()
                                                              .contains(owner))
                           .or(false);

        return hosted && members.contains(owner)
               ? Option.some(owner)
               : hrw;
    }

    private Option<NodeId> firstMint(String keyspace, Settling state, Option<NodeId> hrw) {
        if (!state.ceilingReached()) {
            return Option.none();
        }

        announceCeiling(keyspace, state);

        return hrw;
    }

    @Contract
    private void announceCeiling(String keyspace, Settling state) {
        if (ceilingAnnounced.add(keyspace)) {
            OperatorWarnings.raise(LOG,
                                   warningSink,
                                   OperatorWarningCode.ENTITY_OWNERSHIP_UNSETTLED_MINT,
                                   keyspace,
                                   "Entity keyspace '{}' minted its first ownership records over a hosting set that had not settled:"
                                  + " {} change(s) seen in {} ms, ceiling {} ms — owners may move again once the set settles",
                                   keyspace,
                                   state.churn(),
                                   TimeUnit.NANOSECONDS.toMillis(state.unsettledNanos()),
                                   TimeUnit.NANOSECONDS.toMillis(ceilingNanos));
        }
    }

    private Option<NodeId> committedOwner(String arcName, int partition) {
        return kvStore.getTyped(StreamPartitionOwnershipKey.streamPartitionOwnershipKey(arcName, partition),
                                StreamPartitionOwnershipValue.class)
                      .map(StreamPartitionOwnershipValue::owner);
    }

    /// One keyspace's settle state at one pass: the fingerprint last seen and when it last changed, when the current
    /// unsettled run began, and the verdicts those give at the pass's clock reading. Times are monotonic nanos.
    record Settling(Fingerprint fingerprint,
                    long stableSince,
                    long unsettledSince,
                    int churn,
                    boolean settled,
                    boolean ceilingReached,
                    long unsettledNanos) {
        static Settling first(Fingerprint fingerprint, long now, long settleNanos, long ceilingNanos) {
            return verdict(fingerprint, now, now, 0, now, settleNanos, ceilingNanos);
        }

        /// The change of fingerprint restarts the quiet period; the first change after a settle starts a new unsettled run.
        Settling observe(Fingerprint now, long clock, long settleNanos, long ceilingNanos) {
            var changed = !now.equals(fingerprint);

            return verdict(now,
                           changed
                           ? clock
                           : stableSince,
                           changed && settled
                           ? clock
                           : unsettledSince,
                           changed
                           ? churn + 1
                           : churn,
                           clock,
                           settleNanos,
                           ceilingNanos);
        }

        private static Settling verdict(Fingerprint fingerprint,
                                        long stableSince,
                                        long unsettledSince,
                                        int churn,
                                        long clock,
                                        long settleNanos,
                                        long ceilingNanos) {
            var settled = clock - stableSince >= settleNanos;
            var unsettledNanos = clock - unsettledSince;

            return settled
                   ? new Settling(fingerprint, stableSince, clock, 0, true, false, 0L)
                   : new Settling(fingerprint,
                                  stableSince,
                                  unsettledSince,
                                  churn,
                                  false,
                                  unsettledNanos >= ceilingNanos,
                                  unsettledNanos);
        }
    }

    /// What decides whether the hosting set changed: the arc span and the registered hosts that are live members.
    record Fingerprint(int partitionCount, Set<NodeId> liveHosts) {
        static Fingerprint fingerprint(HostedKeyspace hosted, List<NodeId> members) {
            return new Fingerprint(hosted.partitionCount(),
                                   hosted.hosts()
                                         .stream()
                                         .filter(members::contains)
                                         .collect(java.util.stream.Collectors.toUnmodifiableSet()));
        }
    }

    /// Advance every scanned keyspace's settle state by one pass; keyspaces no longer registered are dropped, and a
    /// settled keyspace re-arms its ceiling announcement.
    @Contract
    private Map<String, Settling> advanceSettling(Map<String, HostedKeyspace> scanned,
                                                  List<NodeId> members,
                                                  long clock) {
        var next = new HashMap<String, Settling>();

        scanned.forEach((keyspace, hosted) -> next.put(keyspace,
                                                       advanced(settling.get(keyspace),
                                                                Fingerprint.fingerprint(hosted, members),
                                                                clock)));
        ceilingAnnounced.removeIf(keyspace -> !next.containsKey(keyspace) || next.get(keyspace)
                                                                                 .settled());

        return Map.copyOf(next);
    }

    private Settling advanced(Settling previous, Fingerprint now, long clock) {
        return Option.option(previous)
                     .map(state -> state.observe(now, clock, settleNanos, ceilingNanos))
                     .or(() -> Settling.first(now, clock, settleNanos, ceilingNanos));
    }

    /// The live members of an entity arc narrowed to the keyspace's committed hosts (#2981): what an ownership writer reads
    /// as "may OWN this arc" (ISR membership and the fenced set keep the unnarrowed live view). An owner that is a live member but no longer hosts the slice must not count as live, or the
    /// arc is stranded on a node that cannot serve it (a planned move is allowed only to a live ISR member, so HRW's choice
    /// outside the ISR waits behind it). When no committed host is live there is no host to fail over to and the reconciler
    /// leaves the record as it stands (see [#arcOwner]); the view then stays the unnarrowed members, so that case does not
    /// turn into a committed failover refusal. A name that is not an entity arc, or a keyspace with no committed
    /// registration yet (the first tick, before the scan), is likewise left unnarrowed.
    @FunctionalInterface
    public interface ArcHosting {
        List<NodeId> liveHosts(String arcName, List<NodeId> live);
    }

    private List<NodeId> liveHostsOf(String arcName, List<NodeId> live) {
        return liveHosting(committedKeyspaces, arcName, live);
    }

    static List<NodeId> liveHosting(Map<String, HostedKeyspace> committed, String arcName, List<NodeId> live) {
        var hosting = EntityPartitionArc.keyspaceOf(arcName)
                                        .flatMap(keyspace -> Option.option(committed.get(keyspace)))
                                        .map(hosted -> live.stream()
                                                           .filter(hosted.hosts()::contains)
                                                           .toList())
                                        .filter(hosts -> !hosts.isEmpty());

        return hosting.or(live);
    }

    /// `base` with each arc's owner-eligible members narrowed by `hosting`: the entity writer's view (#2981). The initial ISR
    /// and the ISR's live view are untouched; only the ownership read per arc changes, so stream writers sharing `base` are
    /// unaffected.
    public static IsrInputs hostingOnly(IsrInputs base, ArcHosting hosting) {
        return new IsrInputs() {
            @Override
            public List<NodeId> liveMembers() {
                return base.liveMembers();
            }

            @Override
            public List<NodeId> liveMembers(String stream, int partition) {
                return base.liveMembers(stream, partition);
            }

            @Override
            public List<NodeId> hostingMembers(String stream, int partition) {
                return hosting.liveHosts(stream, base.liveMembers(stream, partition));
            }

            @Override
            public List<NodeId> initialIsr(String stream, int partition, NodeId owner) {
                return base.initialIsr(stream, partition, owner);
            }
        };
    }

    /// The HRW owner of `(entity:<keyspace>, partition)` over the keyspace's HOSTING set — the nodes
    /// with a committed registration — intersected with the live member view. HRW over the subset keeps
    /// the placement deterministic and minimal-movement, exactly as over the full view; only the
    /// candidates differ. [Option#none] when the name is not an entity arc, when the keyspace has no
    /// committed registration, or when no registered host is currently a live member: the committed
    /// owner record is then left as it stands rather than re-placed onto a node that cannot serve —
    /// writes stay refused with the transient cause until a host returns, which is the honest state.
    static Option<NodeId> arcOwner(Map<String, HostedKeyspace> committed,
                                   List<NodeId> members,
                                   String arcName,
                                   int partition) {
        return EntityPartitionArc.keyspaceOf(arcName)
                                 .flatMap(keyspace -> Option.option(committed.get(keyspace)))
                                 .flatMap(hosted -> placeWithin(hosted.hosts(),
                                                                members,
                                                                arcName,
                                                                partition));
    }

    private static Option<NodeId> placeWithin(Set<NodeId> hosts, List<NodeId> members, String arcName, int partition) {
        var candidates = members.stream().filter(hosts::contains).toList();

        return ReplicaPlacement.place(arcName, partition, candidates, 1).map(Placement::owner);
    }

    /// The stream ownership driver's exclusion boundary (see the type comment's "Exclusive authority"):
    /// everything in `reconciled` EXCEPT entity arcs. Replica placement for entity logs is untouched —
    /// only the ownership write has exactly one authority.
    public static List<PartitionKey> withoutEntityArcs(List<PartitionKey> reconciled) {
        return reconciled.stream()
                         .filter(partition -> EntityPartitionArc.keyspaceOf(partition.streamName()).isEmpty())
                         .toList();
    }

    /// Every committed registration record collapsed into a per-keyspace [HostedKeyspace] — ONE scan
    /// per tick. PUBLIC because it is the single authority on the merge semantics: the operator surface
    /// (`EntityCheckpointRoutes.assembleKeyspaces`) projects THIS, so the view can never drift from what
    /// the leader acts on (review catch: a route-local re-implementation had no equivalence test).
    /// Original per-tick rationale: ONE scan
    /// per tick, feeding both the arc expansion and the writer's per-arc owner asks. A keyspace whose
    /// hosts disagree on the partition count is WARNED here, once per tick, from the same flag the
    /// record carries for tests.
    public static Map<String, HostedKeyspace> scanRegistrations(KVStore<AetherKey, AetherValue> kvStore) {
        var scanned = new HashMap<String, HostedKeyspace>();

        kvStore.forEach(EntityKeyspaceRegistrationKey.class,
                        EntityKeyspaceRegistrationValue.class,
                        (key, value) -> mergeRegistration(scanned, key, value));
        scanned.forEach(EntityOwnershipReconciler::warnOnCountDisagreement);

        return Map.copyOf(scanned);
    }

    @Contract
    private static void mergeRegistration(Map<String, HostedKeyspace> scanned,
                                          EntityKeyspaceRegistrationKey key,
                                          EntityKeyspaceRegistrationValue value) {
        scanned.merge(key.keyspace(),
                      HostedKeyspace.hostedKeyspace(value.partitionCount(), key.node()),
                      HostedKeyspace::merged);
    }

    @Contract
    private static void warnOnCountDisagreement(String keyspace, HostedKeyspace hosted) {
        if (hosted.countsDisagree()) {
            LOG.warn("Entity keyspace '{}' declared with differing partition counts across its hosts"
                    + " — arcs span the max ({}) until the hosts' configs re-converge",
                     keyspace,
                     hosted.partitionCount());
        }
    }

    /// The scanned keyspaces expanded to their ownership arcs, named through
    /// [EntityPartitionArc#arcName] so the writer registers the IDENTICAL `entity:<keyspace>` coordinate
    /// the write fence and the read pipeline resolve — and so an entity keyspace can never collide with
    /// a stream of the same bare name.
    static List<PartitionKey> entityArcs(Map<String, HostedKeyspace> scanned) {
        return scanned.entrySet()
                      .stream()
                      .flatMap(entry -> IntStream.range(0,
                                                        entry.getValue().partitionCount())
                                                 .mapToObj(partition -> new PartitionKey(EntityPartitionArc.arcName(entry.getKey()),
                                                                                         partition)))
                      .toList();
    }

    /// The delta between `self`'s declared keyspaces and its committed per-node records: a `Put` for
    /// each declared keyspace whose record is missing or carries a different partition count, and —
    /// only when `mayPruneStale` holds — a `Remove` for each committed self-record whose keyspace is no
    /// longer declared. `mayPruneStale` is the tick's consensus-active sample (see the type comment's
    /// "The prune gate": an absence read off a non-participating node's empty declared set is not
    /// evidence, and #702 is what an ungated removal half does with it). The puts are DELIBERATELY not
    /// behind the gate. A converged node yields an empty delta, so a steady-state cluster does no
    /// consensus work per tick.
    static List<KVCommand<AetherKey>> registrationDelta(KVStore<AetherKey, AetherValue> kvStore,
                                                        Map<String, Integer> entityKeyspaces,
                                                        NodeId self,
                                                        boolean mayPruneStale) {
        var puts = entityKeyspaces.entrySet()
                                  .stream()
                                  .filter(entry -> !isRegistrationCommitted(kvStore,
                                                                            entry.getKey(),
                                                                            self,
                                                                            entry.getValue()))
                                  .<KVCommand<AetherKey>> map(entry -> registrationPut(entry.getKey(),
                                                                                       self,
                                                                                       entry.getValue()))
                                  .toList();

        if (!mayPruneStale) {
            return puts;
        }

        return Stream.concat(puts.stream(),
                             staleSelfRemovals(kvStore, entityKeyspaces, self).stream())
                     .toList();
    }

    private static List<KVCommand<AetherKey>> staleSelfRemovals(KVStore<AetherKey, AetherValue> kvStore,
                                                                Map<String, Integer> entityKeyspaces,
                                                                NodeId self) {
        var removes = new ArrayList<KVCommand<AetherKey>>();

        kvStore.forEach(EntityKeyspaceRegistrationKey.class,
                        EntityKeyspaceRegistrationValue.class,
                        (key, _) -> collectStaleSelfRegistration(removes, entityKeyspaces, self, key));

        return List.copyOf(removes);
    }

    /// Only THIS node's records are ever pruned: another host's record is its own statement, and judging
    /// it from here would re-open the very gap the per-node shape closed.
    @Contract
    private static void collectStaleSelfRegistration(List<KVCommand<AetherKey>> removes,
                                                     Map<String, Integer> entityKeyspaces,
                                                     NodeId self,
                                                     EntityKeyspaceRegistrationKey key) {
        if (key.node().equals(self) && !entityKeyspaces.containsKey(key.keyspace())) {
            removes.add(new KVCommand.Remove<>(key));
        }
    }

    private static boolean isRegistrationCommitted(KVStore<AetherKey, AetherValue> kvStore,
                                                   String keyspace,
                                                   NodeId self,
                                                   int partitionCount) {
        return kvStore.getTyped(EntityKeyspaceRegistrationKey.entityKeyspaceRegistrationKey(keyspace, self),
                                EntityKeyspaceRegistrationValue.class)
                      .map(value -> value.partitionCount() == partitionCount)
                      .or(false);
    }

    private static KVCommand<AetherKey> registrationPut(String keyspace, NodeId self, int partitionCount) {
        return new KVCommand.Put<AetherKey, AetherValue>(EntityKeyspaceRegistrationKey.entityKeyspaceRegistrationKey(keyspace,
                                                                                                                     self),
                                                         EntityKeyspaceRegistrationValue.entityKeyspaceRegistrationValue(partitionCount));
    }

    /// Apply a non-empty batch as ONE consensus write. An empty batch (a follower, or a converged
    /// pass) applies nothing and logs nothing — an empty command batch would be rejected by consensus.
    ///
    /// Deliberately fire-and-forget (the `@Contract` exemption is FOR this): the tick is level-triggered,
    /// so a failed apply needs no per-call recovery — the identical delta is recomputed and re-applied
    /// next tick — and blocking a scheduler thread on a consensus round would stall every other periodic
    /// task. The failure is not silent: it is logged with the batch it lost.
    @Contract
    private void applyOwnershipBatch(List<OwnershipChangeLog.Proposal> proposals) {
        if (proposals.isEmpty()) {
            return;
        }

        var commands = proposals.stream().map(OwnershipChangeLog.Proposal::command).toList();

        OwnershipChangeLog.logged(applier.apply(commands),
                                  proposals)
                          .onFailure(cause -> batchFailed("ownership record(s)",
                                                          commands.size(),
                                                          cause));
    }

    private void applyBatch(List<KVCommand<AetherKey>> commands, String what) {
        if (commands.isEmpty()) {
            return;
        }

        applier.apply(commands).onFailure(cause -> batchFailed(what, commands.size(), cause));
    }

    @Contract
    private void batchFailed(String what, int count, Cause cause) {
        LOG.warn("Entity {} batch of {} failed: {} — retried next tick", what, count, cause.message());
    }
}
