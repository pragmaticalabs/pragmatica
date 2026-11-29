/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ViewReassertDue;
import org.pragmatica.consensus.topology.TransportView;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.utility.react.ReactExecutor;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.TransitionRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Shared context for the leader-election FSM. Holds:
/// - Configuration that never changes during the FSM's lifetime (self, expectedCluster, router,
///   delays, proposalHandler).
/// - Mutable bookkeeping that is NOT guard-visible (retry counters, viewSequence, proposal epoch).
/// - Atomic `currentTopology` shared across states — every state reads the latest topology via
///   this reference; `NodeAdded`/`NodeGone` mutate it directly (not as state transitions).
/// - State instances for the per-FSM "singletons" (`dormant`, `quorumLost`, `stopped`) so CAS
///   comparisons against them are stable. Data-carrying states (`electing`, `reElecting`,
///   `quorumWaiting`) are constructed fresh on every entry; each owns its own
///   `ScheduledFuture`(s) cancelled on `onExit` / `onCasLost`.
///
/// Thread safety: atomic fields are thread-safe on their own. The context is referenced by all
/// state instances for a given FSM; states mutate atomic fields directly inside their handlers.
public final class LeaderElectionContext {
    private static final Logger log = LoggerFactory.getLogger(LeaderElectionContext.class);
    public static final TimeSpan DEFAULT_PROPOSAL_RETRY_DELAY = TimeSpan.timeSpan(500).millis();
    public static final TimeSpan DEFAULT_BASE_ELECTION_DELAY = TimeSpan.timeSpan(2).seconds();
    public static final TimeSpan DEFAULT_PER_RANK_DELAY = TimeSpan.timeSpan(1).seconds();
    /// Floor for leader-proposal completion. Must be >= RabiaNode.DEFAULT_PROPOSAL_TIMEOUT (8s)
    /// so the election layer doesn't conclude "lost election" while Rabia is still resolving.
    public static final TimeSpan DEFAULT_MIN_PROPOSAL_TIMEOUT = TimeSpan.timeSpan(10).seconds();
    public static final int DEFAULT_STUCK_ELECTION_THRESHOLD = 10;
    /// Bound on how long a view-free removal keeps a node out of the view while the transport still lists it (#3047).
    /// A chosen value, not a measurement: the transport is re-read at most this long after any removal, so a node SWIM
    /// wrongly removed is back within this bound. Only the removal that arms the re-read stands for the whole period; a
    /// removal inside an armed window shares that re-read and stands for less, down to ~0.
    public static final TimeSpan DEFAULT_REASSERT_PERIOD = TimeSpan.timeSpan(5).seconds();
    /// Grace window after [`LeaderElectionState.QuorumWaiting`] before the FSM gives up on
    /// observing a peer-committed leader and falls through to [`LeaderElectionState.Electing`] /
    /// [`LeaderElectionState.ReElecting`]. Sized to absorb the typical KV-sync propagation
    /// latency across a cold-booted cluster:
    ///
    ///   - QUIC reconnect window: ~1-2s under good conditions
    ///   - Rabia engine activation + decision propagation: ~500ms-1s
    ///   - KV-store snapshot apply + ValuePut notification dispatch: ~100-300ms
    ///
    /// 3s is the smallest value that consistently absorbs all three above on integration test
    /// hardware while still bounding the worst-case "genuinely fresh cluster, all nodes proposing
    /// in parallel" path so it doesn't sit idle waiting for an event that will never arrive.
    /// Production callers can override via the full-arity factory; the default is intentionally
    /// conservative so a misconfiguration doesn't introduce a deadlock-shaped bug.
    public static final TimeSpan DEFAULT_KV_SYNC_GRACE_DELAY = TimeSpan.timeSpan(3).seconds();
    /// How many grace windows a pending sync may stretch the `AwaitingKvSync` wait to (#1803).
    static final long KV_SYNC_MAX_WAIT_GRACES = 10L;
    /// Cadence for the independent peer-observation timer scheduled in
    /// [`LeaderElectionState.Electing`] / [`LeaderElectionState.ReElecting`]. Names a real
    /// architectural smell: `Electing.handle` previously conflated "drive my own proposal" with
    /// "observe peers" — once `proposalInFlight=true` the FSM rescheduled neither
    /// `ElectionTick` (the only carrier of `adoptOrPropose`) nor any other pull-side
    /// check until the in-flight `proposalTimeout` fired. During that window the FSM was blind
    /// to peer-committed leaders if the push notification was buffered (Rabia decisions held
    /// during the Syncing window) or the listener was wired late. Result: a node that fell
    /// through to `Electing` and submitted a self-proposal could sit ~`proposalTimeout`
    /// (10s default) without observing a leader its peers had already committed.
    ///
    /// Decoupling peer-observation from proposal lifecycle: the new periodic timer calls
    /// `adoptElectionCommitFromKv` regardless of `proposalInFlight`. If KV records a leader
    /// in topology, the helper synthesises a `LeaderCommitted`, the existing handler
    /// transitions to `Led(thatLeader)`, and the in-flight proposal is preempted — its timeout
    /// is cancelled in `Electing.onExit` / `ReElecting.onExit`.
    ///
    /// 500ms is the smallest cadence that doesn't measurably load the KV-store accessor while
    /// keeping the worst-case observation latency well under any meaningful operator timeout.
    public static final TimeSpan DEFAULT_PEER_OBSERVATION_INTERVAL = TimeSpan.timeSpan(500).millis();
    /// Cadence at which [`LeaderElectionState.Led`] re-checks whether the believed leader's
    /// leader-stamped `ClusterSync` ping is still fresh (the leader-acting lease). One check per
    /// interval; [`#LEADER_SILENCE_THRESHOLD_INTERVALS`] consecutive silent checks trip a
    /// `LeaderSilent` → `ReElecting`. 1s matches the typical leader ping cadence, so a check
    /// roughly aligns with one expected ping arrival.
    public static final TimeSpan DEFAULT_LEADER_LEASE_CHECK_INTERVAL = TimeSpan.timeSpan(1).seconds();
    /// Tenure warm-up: initial delay before the FIRST lease check fires in
    /// [`LeaderElectionState.Led`]. A freshly-elected leader must activate consensus, collect its
    /// first pongs, broadcast its readiness view, and have each follower's
    /// `FollowerReadinessCache` refresh before the lease can possibly observe a fresh leader-ping.
    /// On a loaded host that whole pipeline can consume the entire lease budget
    /// (`interval × threshold` ≈ 4s), so WITHOUT a warm-up the lease trips on EVERY new leader
    /// before its first freshness signal arrives — perpetual re-election churn (observed on
    /// Hetzner 02-chaos: 6-16 trips/node in 10 min, leader='' between tenures). The warm-up must
    /// exceed the worst-case activation→first-broadcast→follower-cache-refresh pipeline on loaded
    /// hosts; 15s is comfortably above it. The zero-leader wedge the lease guards against is
    /// PERMANENT, so the extra +15s recovery latency is immaterial.
    public static final TimeSpan DEFAULT_LEADER_LEASE_WARMUP = TimeSpan.timeSpan(15).seconds();
    /// Number of CONSECUTIVE silent lease checks (no fresh ping from the believed leader) a
    /// follower tolerates in [`LeaderElectionState.Led`] before declaring the leader silent and
    /// re-electing. Tradeoff: too LOW and ordinary ping loss / GC pause / scheduling jitter on a
    /// healthy leader triggers a spurious re-election (and the brief leaderless window + epoch bump
    /// that comes with it); too HIGH and the cluster tolerates a genuinely wedged-but-SWIM-alive
    /// leader for longer before self-healing. 4 (≈4s at the default 1s cadence) sits above
    /// transient single-ping loss while keeping the worst-case zero-leader wedge bounded to a few
    /// seconds. The believed leader's freshness predicate itself smooths sub-interval jitter (the
    /// production wiring's `FollowerReadinessCache` already applies a 3-ping TTL), so this counter
    /// only escalates on SUSTAINED silence.
    public static final int LEADER_SILENCE_THRESHOLD_INTERVALS = 4;
    /// Default leader-ping-freshness predicate — reports EVERY believed leader as fresh, so the
    /// lease in [`LeaderElectionState.Led`] never trips. Lease-neutral: callers that do not wire a
    /// real freshness signal (test stubs, local-election mode, legacy overloads) keep the prior
    /// "stay in Led until NodeGone" behaviour unchanged. Production wiring (Aether's `AetherNode`)
    /// injects a predicate backed by the follower's observed leader-ping freshness
    /// (`ClusterSyncCollector`), so a believed leader that stops stamping pings trips the lease.
    public static final Predicate<NodeId> DEFAULT_LEADER_PING_FRESH_FN = _ -> true;

    /// Default jitter source — uniform random in [0.0, 0.5). Captured once per FSM so tests can
    /// inject a deterministic alternative via the full-arity constructor.
    public static final DoubleSupplier DEFAULT_JITTER_SOURCE = () -> ThreadLocalRandom.current().nextDouble(0.5);

    /// Default rabia term supplier — returns 0 when not injected. Real consumers (Aether) inject
    /// the cluster-side leader-term counter so [`LeaderManager#currentLeaderEpoch`] returns the
    /// canonical epoch source.
    public static final Supplier<Long> DEFAULT_RABIA_TERM_SUPPLIER = () -> 0L;
    /// Default consensus-ready supplier — returns `false` when not injected. Production wiring
    /// (Aether's `RabiaNode`) supplies the actual consensus-engine readiness accessor
    /// (e.g. `RabiaEngine::isActive`); the FSM consults this supplier on entry to `QuorumWaiting`
    /// to decide whether consensus is already ready, eliminating the need to buffer a
    /// `ConsensusReady` event between FSM states.
    public static final Supplier<Boolean> DEFAULT_CONSENSUS_READY_SUPPLIER = () -> false;
    /// Default current-leader-from-KV supplier — returns `Option.none()` when not injected.
    /// Production wiring reads `LeaderKey` from the cluster KV-Store
    /// (`LeaderKey` read as the committed record, leader AND `viewSequence`, `LeaderCommitted`). The FSM consults this on
    /// entry to `Electing` / `ReElecting` to short-circuit to `Led(thatLeader)` when consensus
    /// has already committed a leader that this node missed via the notification path (e.g.
    /// a snapshot-restored state didn't re-fire `KVStoreNotification.ValuePut<LeaderKey>` for
    /// the current leader, OR a Decision arrived before the KV-store listener was wired).
    /// KV is the cluster's source of truth — pulling complements the push-notification path.
    public static final Supplier<Option<LeaderCommitted>> DEFAULT_CURRENT_LEADER_FROM_KV_SUPPLIER = Option::none;

    private final NodeId self;
    private final Option<LeaderProposalHandler> proposalHandler;
    private final List<NodeId> expectedCluster;

    private final AtomicReference<Option<List<NodeId>>> installedVoters = new AtomicReference<>(Option.none());

    public org.pragmatica.lang.Unit installVoters(List<NodeId> voters) {
        installedVoters.set(Option.some(voters.stream().sorted().toList()));

        return org.pragmatica.lang.Unit.unit();
    }

    /// The voters a pre-vote is counted over: the installed voter set, else the configured cluster, else the
    /// transport view — always including this node.
    public List<NodeId> electorate() {
        var base = installedVoters.get().or(expectedCluster.isEmpty()
                                            ? currentTopology()
                                            : expectedCluster);

        return base.contains(self)
               ? base
               : Stream.concat(base.stream(),
                               Stream.of(self))
                       .sorted()
                       .toList();
    }

    /// Before voters install, eligibility follows the configured cluster (#1535): a node outside it is not
    /// electable in that window. With no configured cluster there is nothing to compare against, so every
    /// node stays eligible until the voter set arrives.
    public boolean isEligible(NodeId node) {
        return installedVoters.get()
                              .map(voters -> voters.contains(node))
                              .or(expectedCluster.isEmpty() || expectedCluster.contains(node));
    }

    private final MessageRouter router;

    /// D1-react (§3.5.1 row 107): where the `LeaderChange` route runs. Inline until a node installs its gated executor.
    private final AtomicReference<ReactExecutor> reactExecutor = new AtomicReference<>(ReactExecutor.inline("LeaderManager"));

    /// The replay source of a node that installed none.
    private static final BooleanSupplier NEVER_REPLAYING = () -> false;

    /// R3 (v-2653 F3): the node store's replay bit, read where a `LeaderChange` is raised. Never replaying until a node
    /// installs its store's source.
    private final AtomicReference<BooleanSupplier> replaySource = new AtomicReference<>(NEVER_REPLAYING);
    private final TimeSpan proposalRetryDelay;
    private final TimeSpan baseElectionDelay;
    private final TimeSpan perRankDelay;
    private final TimeSpan proposalTimeout;
    private final TimeSpan kvSyncGraceDelay;
    private final TimeSpan peerObservationInterval;
    private final TimeSpan leaderLeaseCheckInterval;
    private final TimeSpan leaderLeaseWarmup;
    private final int stuckElectionThreshold;
    private final DoubleSupplier jitterSource;
    private final Supplier<Long> rabiaTermSupplier;
    private final Supplier<Boolean> consensusReadySupplier;
    private final Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier;
    private final Predicate<NodeId> leaderPingFreshFn;
    // Per-FSM "singletons" — one instance per state class, shared for the lifetime of this FSM.
    // Built in the constructor via the constructor-driven initial-state factory, so the fields
    // are `final` and CAS comparisons against them return the same reference.
    private final LeaderElectionState.Dormant dormant;
    // Electing / ReElecting / QuorumWaiting are data-carrying (each carries one or more
    // `ScheduledFuture`s — election tick / proposal timeout / consensus-ready poll). They MUST
    // be fresh per entry so `onExit` / `onCasLost` cancel a tenure-specific future, not a
    // shared one.
    private final LeaderElectionState.QuorumLost quorumLost;
    private final LeaderElectionState.Stopped stopped;
    // Per-FSM Fsm reference — bound at construction time via the constructor-driven initial-state
    // factory. Replaces the global static FSM_REF.
    private final Fsm<LeaderElectionState, ClusterFsmEvent> fsm;
    /// The node's one serial executor (#3587): every leader-election event of this node enters the FSM through it.
    private final SerialExecutor serial = SerialExecutor.serialExecutor();
    /// Dispatches refused by [#dispatchConfined] because the caller was not on the serial drainer (#3605 round-4
    /// ruling). Counted because the refusal is otherwise easy to miss where it matters most: an unwrapped timer or
    /// promise callback throws on a scheduler thread, where the scheduler (SharedScheduler logs the throw at WARN and
    /// keeps the recurrence, `VirtualThreadScheduler` `runGuarded`) and Promise (which contains and logs callback
    /// throws) report it without the rule context; the ERROR line and the count carry the rule.
    private final AtomicLong confinementBreaches = new AtomicLong(0);
    /// #3846 round 2: whether the one [Inbound] was handed out ([#claimInbound]).
    private final AtomicBoolean inboundClaimed = new AtomicBoolean(false);
    /// #3846 round 2: refusals of the run-time fence that no episode check counts: a missing (`null`) identity or entry
    /// lifetime ([#handleOver]), an [Inbound] that was never granted.
    private final AtomicLong refusedNullIdentities = new AtomicLong(0);
    private final AtomicLong refusedInbound = new AtomicLong(0);
    /// #3846 INV-E: dispatches refused by [#dispatchIfLive] because their episode is no longer current.
    private final AtomicLong refusedDispatches = new AtomicLong(0);
    /// The handle of the node's own lifetime, for the sources no state owns (the view re-assertion).
    private final EpisodeHandle nodeLifetime = new EpisodeHandle(NODE_LIFETIME, Option.none());
    private final AtomicReference<Option<NodeId>> currentLeader = new AtomicReference<>(Option.none());
    private final AtomicReference<Option<NodeId>> lastAdoptedLeader = new AtomicReference<>(Option.none());

    private final AtomicReference<Option<NodeId>> lastNotifiedLeader = new AtomicReference<>(Option.none());

    private final AtomicReference<SequencedTopology> currentTopology = new AtomicReference<>(SequencedTopology.INITIAL);

    private final AtomicBoolean hasEverHadLeader = new AtomicBoolean(false);
    /// Whether this node's KV state still trails the cluster's committed frontier (#1803). Consulted by
    /// [`LeaderElectionState.AwaitingKvSync`] so a joiner whose state is still being delivered waits for
    /// that delivery instead of electing on the grace's wall clock. Installed by the consensus wiring
    /// ([`#installKvSyncPending`]); the default reports no pending sync, which keeps the plain grace.
    private final AtomicReference<Supplier<Boolean>> kvSyncPending = new AtomicReference<>(() -> false);

    /// The transport's current sequenced view (#3047), read by the re-assertion a removal arms. Absent until
    /// [`#installTransportView`]: a host without a sequencing transport (local election, stubs) never re-asserts.
    private final AtomicReference<Option<Supplier<Option<TransportView>>>> transportView = new AtomicReference<>(Option.none());

    private final AtomicBoolean reassertionArmed = new AtomicBoolean(false);
    private final AtomicReference<TimeSpan> reassertPeriod = new AtomicReference<>(DEFAULT_REASSERT_PERIOD);
    /// Leader pre-vote (#1748). Absent until [`#enablePreVote`]: without it a follower that loses the leader
    /// re-elects immediately, which is what local-election mode and the stubs that never wire a network need.
    private final AtomicReference<Option<LeaderPreVote>> preVote = new AtomicReference<>(Option.none());
    private final AtomicBoolean proposalInFlight = new AtomicBoolean(false);
    private final AtomicInteger electionRetryCount = new AtomicInteger(0);
    private final AtomicInteger stuckElectionCount = new AtomicInteger(0);
    /// Highest leader-election `viewSequence` this node has observed COMMITTED (via the
    /// `LeaderKey` commit notification — push path or snapshot-replay re-fire). Baseline for
    /// [#nextViewSequence()]; advanced only by [#observeViewSequence(long)] (max-merge).
    private final AtomicLong viewSequence = new AtomicLong(0);
    /// Sequence at which the CURRENTLY-ADOPTED leader (the live `Led` tenure) was committed. The
    /// `Led` swap fence (FIX 2) rejects a later-arriving LeaderCommitted whose sequence does not
    /// STRICTLY EXCEED this — the crossed-pointer amplifier where a straggling lower-sequence
    /// commit overwrites a newer leader. SEPARATE from [viewSequence] (the observation baseline,
    /// max-merged) because the baseline is seeded BEFORE the commit is dispatched, so it cannot be
    /// the fence reference. Updated only when a leader is actually adopted into `Led`.
    private final AtomicLong adoptedViewSequence = new AtomicLong(0);
    private final AtomicLong proposalEpoch = new AtomicLong(0);
    private final AtomicLong quorumSequence = new AtomicLong(0);

    LeaderElectionContext(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                          NodeId self,
                          Option<LeaderProposalHandler> proposalHandler,
                          List<NodeId> expectedCluster,
                          MessageRouter router,
                          TimeSpan proposalRetryDelay,
                          TimeSpan baseElectionDelay,
                          TimeSpan perRankDelay,
                          TimeSpan proposalTimeout,
                          int stuckElectionThreshold) {
        this(fsm,
             self,
             proposalHandler,
             expectedCluster,
             router,
             proposalRetryDelay,
             baseElectionDelay,
             perRankDelay,
             proposalTimeout,
             stuckElectionThreshold,
             DEFAULT_JITTER_SOURCE,
             DEFAULT_RABIA_TERM_SUPPLIER,
             DEFAULT_CONSENSUS_READY_SUPPLIER,
             DEFAULT_CURRENT_LEADER_FROM_KV_SUPPLIER);
    }

    /// Full-arity constructor that accepts an injectable [`DoubleSupplier`] jitter source — for
    /// tests that need deterministic scheduling. Production code uses the default constructor.
    LeaderElectionContext(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                          NodeId self,
                          Option<LeaderProposalHandler> proposalHandler,
                          List<NodeId> expectedCluster,
                          MessageRouter router,
                          TimeSpan proposalRetryDelay,
                          TimeSpan baseElectionDelay,
                          TimeSpan perRankDelay,
                          TimeSpan proposalTimeout,
                          int stuckElectionThreshold,
                          DoubleSupplier jitterSource) {
        this(fsm,
             self,
             proposalHandler,
             expectedCluster,
             router,
             proposalRetryDelay,
             baseElectionDelay,
             perRankDelay,
             proposalTimeout,
             stuckElectionThreshold,
             jitterSource,
             DEFAULT_RABIA_TERM_SUPPLIER,
             DEFAULT_CONSENSUS_READY_SUPPLIER,
             DEFAULT_CURRENT_LEADER_FROM_KV_SUPPLIER);
    }

    /// Full-arity constructor with jitter source and rabia-term supplier — uses the default
    /// `() -> false` consensus-ready supplier (FSM never auto-advances from `QuorumWaiting`
    /// without an explicit injected accessor).
    LeaderElectionContext(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                          NodeId self,
                          Option<LeaderProposalHandler> proposalHandler,
                          List<NodeId> expectedCluster,
                          MessageRouter router,
                          TimeSpan proposalRetryDelay,
                          TimeSpan baseElectionDelay,
                          TimeSpan perRankDelay,
                          TimeSpan proposalTimeout,
                          int stuckElectionThreshold,
                          DoubleSupplier jitterSource,
                          Supplier<Long> rabiaTermSupplier) {
        this(fsm,
             self,
             proposalHandler,
             expectedCluster,
             router,
             proposalRetryDelay,
             baseElectionDelay,
             perRankDelay,
             proposalTimeout,
             stuckElectionThreshold,
             jitterSource,
             rabiaTermSupplier,
             DEFAULT_CONSENSUS_READY_SUPPLIER,
             DEFAULT_CURRENT_LEADER_FROM_KV_SUPPLIER);
    }

    /// Constructor with rabia-term + consensus-readiness suppliers; defaults the KV-leader
    /// supplier to `Option.none()`. Existing callers (and tests) that don't need the
    /// pull-from-KV path stay on this overload.
    LeaderElectionContext(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                          NodeId self,
                          Option<LeaderProposalHandler> proposalHandler,
                          List<NodeId> expectedCluster,
                          MessageRouter router,
                          TimeSpan proposalRetryDelay,
                          TimeSpan baseElectionDelay,
                          TimeSpan perRankDelay,
                          TimeSpan proposalTimeout,
                          int stuckElectionThreshold,
                          DoubleSupplier jitterSource,
                          Supplier<Long> rabiaTermSupplier,
                          Supplier<Boolean> consensusReadySupplier) {
        this(fsm,
             self,
             proposalHandler,
             expectedCluster,
             router,
             proposalRetryDelay,
             baseElectionDelay,
             perRankDelay,
             proposalTimeout,
             stuckElectionThreshold,
             jitterSource,
             rabiaTermSupplier,
             consensusReadySupplier,
             DEFAULT_CURRENT_LEADER_FROM_KV_SUPPLIER);
    }

    /// Full-arity constructor with all injectable suppliers — production wiring (Aether's
    /// `RabiaNode`) calls this overload to plumb the rabia-term counter, the consensus-engine
    /// readiness accessor (e.g. `RabiaEngine::isActive`), AND the KV-store leader accessor
    /// (`LeaderKey` read as the committed record, leader AND `viewSequence`, `LeaderCommitted`). The KV-store accessor is the
    /// pull-side complement to the push-based `KVStoreNotification.ValuePut<LeaderKey>` path:
    /// `Electing` / `ReElecting` consult it on entry to short-circuit to `Led(leader)` when
    /// consensus has already committed a leader that this node missed via the notification path
    /// (e.g. snapshot-restored state didn't re-fire the notification, or a Decision arrived
    /// before the listener was wired). KV is the cluster's source of truth.
    LeaderElectionContext(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                          NodeId self,
                          Option<LeaderProposalHandler> proposalHandler,
                          List<NodeId> expectedCluster,
                          MessageRouter router,
                          TimeSpan proposalRetryDelay,
                          TimeSpan baseElectionDelay,
                          TimeSpan perRankDelay,
                          TimeSpan proposalTimeout,
                          int stuckElectionThreshold,
                          DoubleSupplier jitterSource,
                          Supplier<Long> rabiaTermSupplier,
                          Supplier<Boolean> consensusReadySupplier,
                          Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier) {
        this(fsm,
             self,
             proposalHandler,
             expectedCluster,
             router,
             proposalRetryDelay,
             baseElectionDelay,
             perRankDelay,
             proposalTimeout,
             stuckElectionThreshold,
             jitterSource,
             rabiaTermSupplier,
             consensusReadySupplier,
             currentLeaderFromKvSupplier,
             DEFAULT_KV_SYNC_GRACE_DELAY);
    }

    /// Constructor adding the KvSync grace delay — the cold-boot self-proposal gate.
    /// Existing callers stay on the prior overload (which forwards
    /// [`#DEFAULT_KV_SYNC_GRACE_DELAY`]); tests that need to drive the fall-through path
    /// deterministically use this constructor with a short delay (e.g. 50ms). The peer
    /// observation interval defaults to [`#DEFAULT_PEER_OBSERVATION_INTERVAL`]; tests that
    /// drive the observation path deterministically should call the next overload directly.
    LeaderElectionContext(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                          NodeId self,
                          Option<LeaderProposalHandler> proposalHandler,
                          List<NodeId> expectedCluster,
                          MessageRouter router,
                          TimeSpan proposalRetryDelay,
                          TimeSpan baseElectionDelay,
                          TimeSpan perRankDelay,
                          TimeSpan proposalTimeout,
                          int stuckElectionThreshold,
                          DoubleSupplier jitterSource,
                          Supplier<Long> rabiaTermSupplier,
                          Supplier<Boolean> consensusReadySupplier,
                          Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                          TimeSpan kvSyncGraceDelay) {
        this(fsm,
             self,
             proposalHandler,
             expectedCluster,
             router,
             proposalRetryDelay,
             baseElectionDelay,
             perRankDelay,
             proposalTimeout,
             stuckElectionThreshold,
             jitterSource,
             rabiaTermSupplier,
             consensusReadySupplier,
             currentLeaderFromKvSupplier,
             kvSyncGraceDelay,
             DEFAULT_PEER_OBSERVATION_INTERVAL);
    }

    /// Full-arity constructor adding the peer-observation interval — the independent
    /// observation cadence used by [`LeaderElectionState.Electing`] /
    /// [`LeaderElectionState.ReElecting`] to pull-check the KV-store leader without coupling
    /// to the proposal lifecycle. Forwards [`#DEFAULT_LEADER_LEASE_CHECK_INTERVAL`] and the
    /// lease-neutral [`#DEFAULT_LEADER_PING_FRESH_FN`] to the lease-aware overload below — callers
    /// that don't wire a leader-ping freshness signal keep the prior "stay in Led until NodeGone"
    /// behaviour. Tests that drive the observation path deterministically use this constructor with
    /// a short interval (e.g. 50ms).
    LeaderElectionContext(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                          NodeId self,
                          Option<LeaderProposalHandler> proposalHandler,
                          List<NodeId> expectedCluster,
                          MessageRouter router,
                          TimeSpan proposalRetryDelay,
                          TimeSpan baseElectionDelay,
                          TimeSpan perRankDelay,
                          TimeSpan proposalTimeout,
                          int stuckElectionThreshold,
                          DoubleSupplier jitterSource,
                          Supplier<Long> rabiaTermSupplier,
                          Supplier<Boolean> consensusReadySupplier,
                          Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                          TimeSpan kvSyncGraceDelay,
                          TimeSpan peerObservationInterval) {
        this(fsm,
             self,
             proposalHandler,
             expectedCluster,
             router,
             proposalRetryDelay,
             baseElectionDelay,
             perRankDelay,
             proposalTimeout,
             stuckElectionThreshold,
             jitterSource,
             rabiaTermSupplier,
             consensusReadySupplier,
             currentLeaderFromKvSupplier,
             kvSyncGraceDelay,
             peerObservationInterval,
             DEFAULT_LEADER_LEASE_CHECK_INTERVAL,
             DEFAULT_LEADER_PING_FRESH_FN);
    }

    /// Full-arity constructor adding the leader-acting lease parameters — the lease-check cadence
    /// and the leader-ping freshness predicate consulted by [`LeaderElectionState.Led`]. A node in
    /// `Led(X)` where `X != self` re-checks `leaderPingFreshFn.test(X)` once per
    /// `leaderLeaseCheckInterval`; [`#LEADER_SILENCE_THRESHOLD_INTERVALS`] consecutive silent
    /// checks dispatch a `LeaderSilent` → `ReElecting`. Production wiring (Aether's `AetherNode`)
    /// backs the predicate with the follower's observed leader-ping freshness
    /// (`ClusterSyncCollector`). Tests that drive the lease deterministically use this constructor
    /// with a short interval and a controllable predicate.
    LeaderElectionContext(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                          NodeId self,
                          Option<LeaderProposalHandler> proposalHandler,
                          List<NodeId> expectedCluster,
                          MessageRouter router,
                          TimeSpan proposalRetryDelay,
                          TimeSpan baseElectionDelay,
                          TimeSpan perRankDelay,
                          TimeSpan proposalTimeout,
                          int stuckElectionThreshold,
                          DoubleSupplier jitterSource,
                          Supplier<Long> rabiaTermSupplier,
                          Supplier<Boolean> consensusReadySupplier,
                          Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                          TimeSpan kvSyncGraceDelay,
                          TimeSpan peerObservationInterval,
                          TimeSpan leaderLeaseCheckInterval,
                          Predicate<NodeId> leaderPingFreshFn) {
        this(fsm,
             self,
             proposalHandler,
             expectedCluster,
             router,
             proposalRetryDelay,
             baseElectionDelay,
             perRankDelay,
             proposalTimeout,
             stuckElectionThreshold,
             jitterSource,
             rabiaTermSupplier,
             consensusReadySupplier,
             currentLeaderFromKvSupplier,
             kvSyncGraceDelay,
             peerObservationInterval,
             leaderLeaseCheckInterval,
             leaderPingFreshFn,
             DEFAULT_LEADER_LEASE_WARMUP);
    }

    /// Full-arity constructor adding the lease tenure warm-up — the initial delay before the FIRST
    /// lease check fires after entering [`LeaderElectionState.Led`]. Defaults to
    /// [`#DEFAULT_LEADER_LEASE_WARMUP`]; tests that drive the lease deterministically inject a
    /// short warm-up (e.g. 30ms) so the lease can trip quickly without waiting the production 15s.
    LeaderElectionContext(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                          NodeId self,
                          Option<LeaderProposalHandler> proposalHandler,
                          List<NodeId> expectedCluster,
                          MessageRouter router,
                          TimeSpan proposalRetryDelay,
                          TimeSpan baseElectionDelay,
                          TimeSpan perRankDelay,
                          TimeSpan proposalTimeout,
                          int stuckElectionThreshold,
                          DoubleSupplier jitterSource,
                          Supplier<Long> rabiaTermSupplier,
                          Supplier<Boolean> consensusReadySupplier,
                          Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                          TimeSpan kvSyncGraceDelay,
                          TimeSpan peerObservationInterval,
                          TimeSpan leaderLeaseCheckInterval,
                          Predicate<NodeId> leaderPingFreshFn,
                          TimeSpan leaderLeaseWarmup) {
        this.fsm = fsm;
        this.self = self;
        this.proposalHandler = proposalHandler;
        this.expectedCluster = List.copyOf(expectedCluster);
        this.router = router;
        this.proposalRetryDelay = proposalRetryDelay;
        this.baseElectionDelay = baseElectionDelay;
        this.perRankDelay = perRankDelay;
        this.proposalTimeout = proposalTimeout;
        this.kvSyncGraceDelay = kvSyncGraceDelay;
        this.peerObservationInterval = peerObservationInterval;
        this.leaderLeaseCheckInterval = leaderLeaseCheckInterval;
        this.leaderLeaseWarmup = leaderLeaseWarmup;
        this.stuckElectionThreshold = stuckElectionThreshold;
        this.jitterSource = jitterSource;
        this.rabiaTermSupplier = rabiaTermSupplier;
        this.consensusReadySupplier = consensusReadySupplier;
        this.currentLeaderFromKvSupplier = currentLeaderFromKvSupplier;
        this.leaderPingFreshFn = leaderPingFreshFn;
        this.dormant = new LeaderElectionState.Dormant(this);
        this.quorumLost = new LeaderElectionState.QuorumLost(this);
        this.stopped = new LeaderElectionState.Stopped(this);
    }

    /// Returns the jitter source used by [`LeaderElectionState#scheduleElectionTick`]. Emits a
    /// `double` in the range [0.0, 0.5) scaled over the retry delay.
    public DoubleSupplier jitterSource() {
        return jitterSource;
    }

    /// Live read of the cluster-side rabia term. Source for
    /// [`LeaderManager#currentLeaderEpoch`]; the rabia term is the canonical leader-tenure
    /// identifier exposed to consumers (e.g. Aether's generation and ownership epoch suppliers).
    public Supplier<Long> rabiaTermSupplier() {
        return rabiaTermSupplier;
    }

    static TimeSpan proposalTimeoutFor(TimeSpan proposalRetryDelay) {
        return TimeSpan.timeSpan(Math.max(proposalRetryDelay.millis() * 3L, DEFAULT_MIN_PROPOSAL_TIMEOUT.millis())).millis();
    }

    // --- Configuration accessors ---
    public NodeId self() {
        return self;
    }

    public Option<LeaderProposalHandler> proposalHandler() {
        return proposalHandler;
    }

    /// Local-election mode (#3092 I3): no consensus proposal handler is wired, so no commit ever carries a sequence and
    /// [#committedViewSequence()] never advances. The same condition `LeaderManager` reads to pick its local paths.
    public boolean isLocalMode() {
        return proposalHandler.isEmpty();
    }

    /// The leader a local-mode election picks: the first node of the applied eligible view, none for an empty one.
    /// The one local election rule, read by `LeaderManager`'s local view paths and by an election tick in local mode.
    public Option<NodeId> localLeaderCandidate() {
        var topology = currentTopology();

        return topology.isEmpty()
               ? Option.none()
               : Option.some(topology.getFirst());
    }

    public List<NodeId> expectedCluster() {
        return installedVoters.get()
                              .or(expectedCluster);
    }

    public MessageRouter router() {
        return router;
    }

    public ReactExecutor reactExecutor() {
        return reactExecutor.get();
    }

    public Unit installReactExecutor(ReactExecutor executor) {
        reactExecutor.set(executor);

        return Unit.unit();
    }

    /// True while the raising thread delivers a replay burst of the node store.
    public boolean replaying() {
        return replaySource.get()
                           .getAsBoolean();
    }

    public Unit installReplaySource(BooleanSupplier replaying) {
        replaySource.set(replaying);

        return Unit.unit();
    }

    public TimeSpan proposalRetryDelay() {
        return proposalRetryDelay;
    }

    public TimeSpan baseElectionDelay() {
        return baseElectionDelay;
    }

    public TimeSpan perRankDelay() {
        return perRankDelay;
    }

    public TimeSpan proposalTimeout() {
        return proposalTimeout;
    }

    /// Grace window used by [`LeaderElectionState.AwaitingKvSync`]. Defaults to
    /// [`#DEFAULT_KV_SYNC_GRACE_DELAY`]; tests inject shorter values to drive the timeout
    /// fall-through deterministically.
    public TimeSpan kvSyncGraceDelay() {
        return kvSyncGraceDelay;
    }

    /// Longest an [`LeaderElectionState.AwaitingKvSync`] wait may be stretched while sync is still pending
    /// ([`#isKvSyncPending`]): ten grace windows. A sync signal that never settles can delay an election by
    /// this much, never forbid it.
    public TimeSpan kvSyncMaxWait() {
        return TimeSpan.timeSpan(kvSyncGraceDelay.millis() * KV_SYNC_MAX_WAIT_GRACES).millis();
    }

    /// Wires the transport's sequenced view (#3047), re-read `period` after a view-free removal. Production:
    /// `ClusterNetwork#sequencedView`. Replaces the no-re-assertion default.
    @Contract
    public void installTransportView(Supplier<Option<TransportView>> view, TimeSpan period) {
        transportView.set(Option.some(view));
        reassertPeriod.set(period);
    }

    /// Wires the signal that this node's KV state is still catching up with the committed frontier
    /// (production: the consensus engine's pending-catch-up flag). Replaces the no-sync-pending default.
    @Contract
    public void installKvSyncPending(Supplier<Boolean> pending) {
        kvSyncPending.set(pending);
    }

    /// `true` while the node's KV state still trails the committed frontier, so a committed leader may
    /// yet arrive through KV sync.
    /// Turns the leader pre-vote on (#1748). Called by the consensus wiring, the only place a network exists
    /// to ask over; idempotent.
    @Contract
    public void enablePreVote() {
        enablePreVote(LeaderPreVote.DEFAULT_TIMEOUT);
    }

    /// As [`#enablePreVote()`] with an explicit round timeout — tests drive short rounds.
    @Contract
    public void enablePreVote(TimeSpan roundTimeout) {
        if (preVote.get().isEmpty()) {
            preVote.set(Option.some(LeaderPreVote.leaderPreVote(this, roundTimeout)));
        }
    }

    /// The pre-vote coordinator, present once [`#enablePreVote`] ran.
    public Option<LeaderPreVote> preVote() {
        return preVote.get();
    }

    public boolean isKvSyncPending() {
        return kvSyncPending.get()
                            .get();
    }

    /// Observation cadence for the independent peer-observation timer scheduled in
    /// [`LeaderElectionState.Electing`] / [`LeaderElectionState.ReElecting`]. Defaults to
    /// [`#DEFAULT_PEER_OBSERVATION_INTERVAL`]; tests inject shorter values to drive the
    /// observation path deterministically.
    public TimeSpan peerObservationInterval() {
        return peerObservationInterval;
    }

    /// Cadence for the leader-acting lease re-check in [`LeaderElectionState.Led`]. Defaults to
    /// [`#DEFAULT_LEADER_LEASE_CHECK_INTERVAL`]; tests inject shorter values to drive the lease
    /// expiry deterministically.
    public TimeSpan leaderLeaseCheckInterval() {
        return leaderLeaseCheckInterval;
    }

    /// Tenure warm-up: initial delay before the FIRST lease check in [`LeaderElectionState.Led`].
    /// Defaults to [`#DEFAULT_LEADER_LEASE_WARMUP`]; tests inject a short warm-up to drive the
    /// lease deterministically without waiting the production 15s.
    public TimeSpan leaderLeaseWarmup() {
        return leaderLeaseWarmup;
    }

    /// Predicate consulted by [`LeaderElectionState.Led`]'s lease timer: given the believed
    /// leader, returns `true` while its leader-stamped `ClusterSync` ping is still fresh. A node
    /// in `Led(X)` (X != self) that sees this return `false` for
    /// [`#LEADER_SILENCE_THRESHOLD_INTERVALS`] consecutive checks dispatches a `LeaderSilent`.
    /// Defaults to the lease-neutral [`#DEFAULT_LEADER_PING_FRESH_FN`].
    public Predicate<NodeId> leaderPingFreshFn() {
        return leaderPingFreshFn;
    }

    public int stuckElectionThreshold() {
        return stuckElectionThreshold;
    }

    // --- Mutable state accessors ---
    public Option<NodeId> currentLeader() {
        return currentLeader.get()
                            .filter(this::isEligible);
    }

    /// The leader as stored, unfiltered by eligibility: the leader the #3092 I2 site holds to the view (#3581). An
    /// installed voter set can make the stored leader ineligible, which hides it from [#currentLeader()] while the last
    /// notification still names it, so the site reads the stored one and its loss is announced.
    public Option<NodeId> storedLeader() {
        return currentLeader.get();
    }

    @Contract
    public void setCurrentLeader(Option<NodeId> leader) {
        currentLeader.set(leader);
        leader.onPresent(node -> lastAdoptedLeader.set(Option.some(node)));
    }

    /// Retained across quorum loss solely to validate an equal-sequence committed replay.
    public Option<NodeId> lastAdoptedLeader() {
        return lastAdoptedLeader.get();
    }

    /// Dedup helper: returns `true` iff `leader` differs from the last notified leader and
    /// atomically records the new value. Callers that receive `true` are the ones that should
    /// emit the `LeaderChange` message; others skip to avoid duplicate notifications.
    public boolean markNotified(Option<NodeId> leader) {
        var previous = lastNotifiedLeader.getAndSet(leader);

        return ! previous.equals(leader);
    }

    public List<NodeId> currentTopology() {
        return currentTopology.get()
                              .topology()
                              .stream()
                              .filter(this::isEligible)
                              .toList();
    }

    /// Applies the event's view unless it is dropped. A sequenced event whose sequence is not above the last applied
    /// one is stale (#2971): the newer view already reflects every change the older one observed. An unsequenced
    /// event ([ClusterFsmEvent.TopologyChange#NO_SEQUENCE]) is always dropped (#3044): only the transport's sequenced
    /// observations replace the view, and the one unsequenced write is the view-free [#removeFromView(NodeId)]. The
    /// check and the write are one atomic step (`getAndUpdate`), so a delayed older transport event cannot overwrite
    /// a newer view however its handler interleaves. Returns `false` iff the event was dropped.
    public boolean applyTopology(ClusterFsmEvent.TopologyChange event) {
        var applied = applyTopology(event.topology(), event.sequence());

        if (!applied && event.sequence() == ClusterFsmEvent.TopologyChange.NO_SEQUENCE) {
            log.debug("Dropped unsequenced wholesale view write {}: only sequenced transport views replace the view",
                      event);
        }

        return applied;
    }

    /// Removes exactly `node` from the stored view, view-free (#3044): the one write that carries no sequenced view.
    /// It is applied iff the node is present, is not this node, and is not the last node left (a view-free removal
    /// never empties the view: only a sequenced transport view may, #3092 I1; removing self would skew
    /// [#rankOfSelf(Option)]). It never adds a node and never moves the
    /// sequence, so only a newer transport view undoes it. The check and the write are one atomic step with every
    /// other view write. Returns `true` iff the node was removed.
    public boolean removeFromView(NodeId node) {
        var removed = advanceView(new ViewCandidate.Remove(node));

        if (removed) {
            armReassertion();
        }

        return removed;
    }

    /// #3047: a removal is the only event that can leave the view short of the transport's (SWIM removes a node whose
    /// transport link stays up, and the transport emits nothing when it next agrees), so it arms ONE re-assertion
    /// `reassertPeriod` later; removals inside that window share it. The delay is deliberate: re-reading at once would
    /// undo the removal before it took effect. A host without a transport view arms nothing.
    private void armReassertion() {
        transportView.get().onPresent(this::scheduleReassertion);
    }

    private void scheduleReassertion(Supplier<Option<TransportView>> view) {
        if (reassertionArmed.compareAndSet(false, true)) {
            nodeLifetime.schedule(new ViewReassertDue(view), reassertPeriod.get());
        }
    }

    /// A11: the body of the view re-assertion, the step `ViewReassertDue` makes ([LeaderElectionState#handle], the one
    /// site that dispatches it). Disarms BEFORE it reads the transport, so a removal that lands after the read arms the
    /// next re-assertion. `view` is read now, on the drainer, so the step sees the transport's CURRENT view, not the view
    /// at arm time. The view goes through the FSM as a sequenced transport observation: the sequence fence admits it iff
    /// it is newer than the stored view, and it never adds a node the transport does not list.
    @Contract
    void reassertView(Supplier<Option<TransportView>> view) {
        reassertionArmed.set(false);
        view.get().onPresent(this::dispatchTransportView);
    }

    private void dispatchTransportView(TransportView view) {
        nodeLifetime.dispatch(new ClusterFsmEvent.NodeAdded(self, view.topology(), view.sequence()));
    }

    private boolean applyTopology(List<NodeId> topology, long sequence) {
        return advanceView(ViewCandidate.Replace.replace(topology, sequence));
    }

    /// The single write path of the stored view: `advance` is pure, so `getAndUpdate` may retry it under contention,
    /// and `applies` is evaluated against the exact value the winning update read.
    private boolean advanceView(ViewCandidate candidate) {
        var previous = currentTopology.getAndUpdate(current -> current.advance(candidate, self));

        return previous.applies(candidate, self);
    }

    /// What a write asks of the stored view: replace it wholesale with a transport observation, or remove one node.
    private sealed interface ViewCandidate {
        record Replace(List<NodeId> topology, long sequence) implements ViewCandidate {
            static Replace replace(List<NodeId> topology, long sequence) {
                var sorted = new ArrayList<>(topology);

                Collections.sort(sorted);

                return new Replace(List.copyOf(sorted), sequence);
            }

            /// An unsequenced replace is always dropped (#3044); a sequenced one is dropped when stale (#2971).
            boolean isDroppedAgainst(SequencedTopology current) {
                return sequence == ClusterFsmEvent.TopologyChange.NO_SEQUENCE || sequence <= current.sequence();
            }
        }

        record Remove(NodeId node) implements ViewCandidate {}
    }

    /// The stored view and the sequence of the last sequenced event that wrote it. A removal keeps the sequence.
    /// #3092 I1: an applied replace stores its view as it is, an empty one included, so no reader sees a view the
    /// transport has replaced (an evicted leader kept under an empty view was re-adopted by every local reader).
    private record SequencedTopology(List<NodeId> topology, long sequence) {
        static final SequencedTopology INITIAL = new SequencedTopology(List.of(),
                                                                       ClusterFsmEvent.TopologyChange.NO_SEQUENCE);

        SequencedTopology advance(ViewCandidate candidate, NodeId self) {
            return switch (candidate) {
                case ViewCandidate.Replace replace -> replacedBy(replace);
                case ViewCandidate.Remove remove -> without(remove.node(), self);
            };
        }

        /// Replace: `true` unless the candidate is dropped. Remove: `true` iff the node was removed.
        boolean applies(ViewCandidate candidate, NodeId self) {
            return switch (candidate) {
                case ViewCandidate.Replace replace -> !replace.isDroppedAgainst(this);
                case ViewCandidate.Remove remove -> admitsRemovalOf(remove.node(), self);
            };
        }

        private SequencedTopology replacedBy(ViewCandidate.Replace candidate) {
            return candidate.isDroppedAgainst(this)
                   ? this
                   : new SequencedTopology(candidate.topology(),
                                           Math.max(sequence, candidate.sequence()));
        }

        private SequencedTopology without(NodeId node, NodeId self) {
            return admitsRemovalOf(node, self)
                   ? new SequencedTopology(topology.stream().filter(member -> !member.equals(node)).toList(),
                                           sequence)
                   : this;
        }

        private boolean admitsRemovalOf(NodeId node, NodeId self) {
            return ! node.equals(self)
                   && topology.size() > 1
                   && topology.contains(node);
        }
    }

    /// Live accessor for the consensus-engine readiness state — the SSOT consulted by
    /// [`LeaderElectionState.QuorumWaiting#onEntry`]. When `true`, the FSM self-dispatches a
    /// [`LeaderElectionEvents.ConsensusReady`] to immediately advance to `Electing`/`ReElecting`.
    public Supplier<Boolean> consensusReadySupplier() {
        return consensusReadySupplier;
    }

    /// Live accessor for the cluster's current leader as recorded in the KV-Store: the committed
    /// record (`LeaderKey` → `LeaderValue`), leader AND its own `viewSequence` (#3581), read
    /// together so a pull never pairs a leader with a sequence observed elsewhere. Consulted by
    /// `Electing.onEntry` / `ReElecting.onEntry` to short-circuit to `Led(leader)` whenever
    /// consensus has already committed a leader. Pull-side complement to the push-based
    /// `KVStoreNotification.ValuePut<LeaderKey>` listener — the FSM never gets stuck waiting
    /// for a notification that already fired (or never will).
    public Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier() {
        return () -> currentLeaderFromKvSupplier.get()
                                                .filter(committed -> isEligible(committed.leader()));
    }

    public boolean hasEverHadLeader() {
        return hasEverHadLeader.get();
    }

    @Contract
    public void markHasEverHadLeader() {
        hasEverHadLeader.set(true);
    }

    public boolean tryStartProposal() {
        return proposalInFlight.compareAndSet(false, true);
    }

    @Contract
    public void clearProposalInFlight() {
        proposalInFlight.set(false);
    }

    public boolean proposalInFlight() {
        return proposalInFlight.get();
    }

    public int incrementElectionRetryCount() {
        return electionRetryCount.incrementAndGet();
    }

    @Contract
    public void resetElectionRetryCount() {
        electionRetryCount.set(0);
    }

    public int incrementStuckElectionCount() {
        return stuckElectionCount.incrementAndGet();
    }

    @Contract
    public void resetStuckElectionCount() {
        stuckElectionCount.set(0);
    }

    public int stuckElectionCount() {
        return stuckElectionCount.get();
    }

    /// The viewSequence to carry on the NEXT leader proposal: one above the highest COMMITTED
    /// sequence this node has observed. Deliberately NOT a per-attempt counter (H4 fence,
    /// cluster-topology-overhaul §Wave 8.2):
    ///   - peers proposing off the same observed commit produce IDENTICAL `LeaderValue` commands
    ///     (same BatchId → consensus dedup, the property the cold-boot parallel proposal relies on);
    ///   - a minority-flapped node's election RETRIES cannot inflate the sequence past what the
    ///     majority committed — after the partition heals, its stale write carries a sequence at
    ///     or below the committed one and the KV applier rejects it.
    /// Does not mutate state; the baseline advances only when a commit is observed
    /// ([#observeViewSequence(long)]).
    public long nextViewSequence() {
        return viewSequence.get() + 1;
    }

    /// Record a leader `viewSequence` observed COMMITTED (from the `LeaderKey`
    /// `ValuePut` notification or its snapshot-replay re-fire). Max-merge keeps the baseline
    /// monotone, so an out-of-order or duplicate observation can never regress it.
    @Contract
    public void observeViewSequence(long committed) {
        viewSequence.accumulateAndGet(committed, Math::max);
    }

    /// The highest COMMITTED leader `viewSequence` this node has observed (the baseline
    /// [#nextViewSequence] sits one above). Snapshotted on entry to `Electing` / `ReElecting` as
    /// the adoption fence: WITHIN an election, only a commit whose sequence POSTDATES the decision
    /// to elect (`committedViewSequence() > entryBaseline`) is adopted, so the stale pre-death
    /// commit (≤ baseline) cannot resurrect the corpse and wedge re-election (FIX-1 refinement).
    public long committedViewSequence() {
        return viewSequence.get();
    }

    /// Sequence at which the live `Led` leader was adopted — the fence reference for the `Led` swap
    /// guard (FIX 2). Returns 0 before any leader is adopted.
    public long adoptedViewSequence() {
        return adoptedViewSequence.get();
    }

    /// Records the sequence of a leader just adopted into `Led`. Called from the `Led` swap path so
    /// a subsequent later-arriving lower-sequence commit is fenced out.
    @Contract
    public void setAdoptedViewSequence(long sequence) {
        adoptedViewSequence.set(sequence);
    }

    public long nextProposalEpoch() {
        return proposalEpoch.incrementAndGet();
    }

    public AtomicLong quorumSequence() {
        return quorumSequence;
    }

    // --- Per-FSM state instances ---
    public LeaderElectionState.Dormant dormant() {
        return dormant;
    }

    /// Fresh data-carrying instance per call. Each instance owns its own consensus-readiness
    /// poll `ScheduledFuture` and cancels it on `onExit`/`onCasLost`.
    public LeaderElectionState.QuorumWaiting quorumWaiting() {
        return LeaderElectionState.QuorumWaiting.fresh(this);
    }

    /// Fresh data-carrying instance per call. Each instance owns its own KvSync grace
    /// `ScheduledFuture` and cancels it on `onExit`/`onCasLost`.
    public LeaderElectionState.AwaitingKvSync awaitingKvSync() {
        return LeaderElectionState.AwaitingKvSync.fresh(this);
    }

    /// Fresh data-carrying instance per call. Each instance owns its own pending-tick /
    /// proposal-timeout `ScheduledFuture`s and cancels them on `onExit`/`onCasLost`.
    public LeaderElectionState.Electing electing() {
        return LeaderElectionState.Electing.fresh(this);
    }

    /// Fresh data-carrying instance per call. See [`#electing`].
    public LeaderElectionState.ReElecting reElecting() {
        return reElecting(Option.none());
    }

    /// Fresh data-carrying instance carrying the leader this node doubted (#2869). See [`#electing`].
    public LeaderElectionState.ReElecting reElecting(Option<NodeId> suspect) {
        return LeaderElectionState.ReElecting.fresh(this, suspect);
    }

    public LeaderElectionState.QuorumLost quorumLost() {
        return quorumLost;
    }

    public LeaderElectionState.Stopped stopped() {
        return stopped;
    }

    /// The current state, read only (#3846, INV-E): public because reading changes nothing in the node's order. The FSM
    /// itself is not exposed, because `Fsm#dispatch` reached from an async callback would enter the order without an
    /// episode: a state moves the FSM only through the [EpisodeHandle] its own entry or request yielded
    /// ([EpisodeHandle#dispatch]), which admits the event only while that episode is current.
    public LeaderElectionState current() {
        return fsm.current();
    }

    /// Test seam (#3605): the tasks queued in the node's serial executor and not yet started ([SerialExecutor#pendingForTest]).
    int pendingSerialTasksForTest() {
        return serial.pendingForTest();
    }

    /// Test seam (#3605 round 4): how many dispatches [#dispatchConfined] refused because the caller was off the drainer.
    long confinementBreachesForTest() {
        return confinementBreaches.get();
    }

    /// #3846, INV-E (admission): the identity of ONE episode of a source: a timer, a promise completion, a handler's own
    /// dispatch, any callback that enters the election FSM later than the code that started it. A task or an event enters
    /// the node's serial order only through a value its episode's source handed down ([EpisodeHandle]), and it is admitted
    /// only while that episode is current. `isLive()` is read INSIDE the serial task, after every task queued ahead of the
    /// completion (the exit of the episode, a re-entry) ran, so reading it and acting on it are one task. A state's episode
    /// is one ENTRY into it (the [OwnerLifetime] that [Fsm] hands the entry hook, and the one a [TransitionRequest]
    /// carries, which end when a successor's CAS wins), never the state record: an entry is new on every entry, a record
    /// may be entered again.
    ///
    /// GUARANTEE: an identity is built only from an entry, a pre-vote suspicion or the node's lifetime, never from a
    /// caller's own predicate. MECHANISM: the interface is sealed, so a lambda is not a target for it and a new
    /// implementation must be named in `permits`; every permitted type has a private constructor.
    public sealed interface EpisodeIdentity permits NodeLifetime, Never, Entry, LeaderPreVote.Suspicion {
        boolean isLive();
    }

    /// The episode of a source that lives as long as the node: it ends with [Inbound#stop], when the executor closes and
    /// rejects every later task (`SerialExecutor#execute`). Only the view re-assertion, which no state owns, has it.
    private static final class NodeLifetime implements EpisodeIdentity {
        private NodeLifetime() {}

        @Override
        public boolean isLive() {
            return true;
        }
    }

    /// The identity that is never live: what a missing identity becomes ([#handleOver]), so a missing identity never
    /// reads as live.
    private static final class Never implements EpisodeIdentity {
        private Never() {}

        @Override
        public boolean isLive() {
            return false;
        }
    }

    private static final EpisodeIdentity NODE_LIFETIME = new NodeLifetime();
    private static final EpisodeIdentity NEVER = new Never();
    /// The one lifetime a missing identity is bound to ([#handleOver]): built and ended at class load, so every step
    /// bound to it is refused at the [Fsm] start check (`!ENDED.isEnded()` is false) and `isCurrent()` is false.
    private static final OwnerLifetime ENDED = endedLifetime();

    private static OwnerLifetime endedLifetime() {
        var lifetime = OwnerLifetime.ownerLifetime();

        lifetime.end();

        return lifetime;
    }

    /// The identity of one ENTRY: the lifetime the Fsm handed that entry's hook. It is live only while that very lifetime
    /// is the Fsm's current entry and has not ended ([#isCurrentEntry]): the check compares the entry's identity, never a
    /// state object, so a record that is entered again is a different episode.
    private final class Entry implements EpisodeIdentity {
        private final OwnerLifetime lifetime;

        private Entry(OwnerLifetime lifetime) {
            this.lifetime = lifetime;
        }

        @Override
        public boolean isLive() {
            return ! lifetime.isEnded() && isCurrentEntry(lifetime);
        }
    }

    private boolean isCurrentEntry(OwnerLifetime lifetime) {
        return Option.option(fsm.entered())
                     .map(Fsm.Entered::lifetime)
                     .filter(current -> current == lifetime)
                     .isPresent();
    }

    /// #3846 round 2, INV-E: the ONE way for FSM code to reach the serial executor, [Fsm#dispatch] from
    /// outside the current dispatch frame, and the only value a state sends an event through. GUARANTEE: a call through
    /// the handle takes effect only if its episode is still the current one when it runs; otherwise it is a no-op that the
    /// debug log and the refusal counters show. MECHANISM: the handle is the
    /// RECEIVER, never an argument, so a `null` cannot stand in for it; its constructor is private to this class, so code
    /// of `leader.fsm` cannot build one; a state receives its own at entry ([LeaderElectionState#onEntered]) and keeps no
    /// path to the executor or the Fsm besides it. Every event goes to the Fsm bound to the handle's origin
    /// ([Fsm#dispatch(Option, Object)]): the Fsm's start check refuses a step whose entry is no longer current. The
    /// run-time check of [#serialized(Runnable)] is [#runIfLive] ([EpisodeIdentity#isLive]).
    public final class EpisodeHandle {
        private final EpisodeIdentity identity;
        private final Option<OwnerLifetime> origin;

        private EpisodeHandle(EpisodeIdentity identity, Option<OwnerLifetime> origin) {
            this.identity = identity;
            this.origin = origin;
        }

        /// `task` as a callback (a timer's, a listener's) that runs in the node's one total order, and only while this
        /// episode is still current. For a body that is not one event: its only callers are the pre-vote timers, which
        /// become step events with A13 (#3846 L3b); a body that is one event goes through [#schedule],
        /// [#scheduleAtFixedRate(ClusterFsmEvent, TimeSpan)] or [#onResult] instead.
        public Runnable serialized(Runnable task) {
            return () -> serial.execute(() -> runIfLive(identity, task));
        }

        /// `event` after `delay`, as a step bound to this handle's origin, in the node's one total order: the [Fsm]
        /// start check refuses it if the origin is no longer current when it runs.
        /// @return the timer's future, for the owner to cancel on exit
        public ScheduledFuture<?> schedule(ClusterFsmEvent event, TimeSpan delay) {
            return SharedScheduler.schedule(() -> enqueue(event), delay);
        }

        /// `event` every `period`, as a step bound to this handle's origin, in the node's one total order: each firing is
        /// one [#schedule]-shaped step, refused by the [Fsm] start check once the origin is no longer current.
        /// @return the timer's future, for the owner to cancel on exit
        public ScheduledFuture<?> scheduleAtFixedRate(ClusterFsmEvent event, TimeSpan period) {
            return SharedScheduler.scheduleAtFixedRate(() -> enqueue(event), period);
        }

        /// As [#scheduleAtFixedRate(ClusterFsmEvent, TimeSpan)], with the first firing after `initialDelay`.
        /// @return the timer's future, for the owner to cancel on exit
        public ScheduledFuture<?> scheduleAtFixedRate(ClusterFsmEvent event, TimeSpan initialDelay, TimeSpan period) {
            return SharedScheduler.scheduleAtFixedRate(() -> enqueue(event), initialDelay, period);
        }

        /// The event `toEvent` makes of `promise`'s result, as a step bound to this handle's origin, in the node's one
        /// total order. The event is made on the completing thread; the step runs on the drainer.
        @Contract
        public <T> void onResult(Promise<T> promise, Fn1<ClusterFsmEvent, Result<T>> toEvent) {
            promise.onResult(result -> enqueue(toEvent.apply(result)));
        }

        private void enqueue(ClusterFsmEvent event) {
            serial.execute(() -> fsm.dispatch(origin, event));
        }

        /// #3846 INV-E: `event` into the FSM, in the node's one order, only while this episode is current ([#dispatchIfLive]).
        /// The receiver is the episode, never an argument: a state dispatches through the handle its own entry or request
        /// yielded, so an event of a left episode is refused and counted ([#refusedDispatchesForTest]) instead of reaching
        /// the state that replaced it. A call from a thread that is not the drainer throws, as [#dispatchConfined] does.
        @Contract
        public void dispatch(ClusterFsmEvent event) {
            dispatchIfLive(identity, origin, event);
        }

        /// Whether this handle's episode is current now: the check for an effect OUTSIDE the order (a proposal to the
        /// consensus engine), which admission does not cover. Read it on the drainer, in the task that acts on it.
        boolean isCurrent() {
            return identity.isLive();
        }
    }

    /// The handle of the entry whose lifetime the Fsm handed the entry hook; its origin is that lifetime. A missing
    /// (`null`) lifetime is refused by [#handleOver]: the handle it yields is never live.
    EpisodeHandle entryEpisode(OwnerLifetime lifetime) {
        return handleOver(Option.option(lifetime).map(this::entryHandle));
    }

    /// #3846 INV-E: the handle of the entry that `tx` was built for, for a handler to send its events through; its origin
    /// is that entry's lifetime. A missing (`null`) request is refused by [#handleOver]. A request used outside its
    /// dispatch frame throws at `tx.lifetime()` ([TransitionRequest#lifetime]) and yields nothing. The handle is dead once
    /// its own transition leaves the entry, so a handler that keeps running after its transition dispatches nothing.
    EpisodeHandle handlerEpisode(TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        return handleOver(Option.option(tx).map(request -> entryHandle(request.lifetime())));
    }

    /// The handle of the pre-vote's suspicion episode: `suspicion` is that source's own identity, which only
    /// [LeaderPreVote] builds. Its steps are free (no origin): the identity check at dispatch is its fence until the
    /// pre-vote timers become steps (A13, #3846 L3). A missing (`null`) suspicion is refused by [#handleOver] (C4): a
    /// named check, not a `NullPointerException` that the executor happens to absorb.
    EpisodeHandle suspicionEpisode(LeaderPreVote.Suspicion suspicion) {
        return handleOver(Option.option(suspicion).map(identity -> new EpisodeHandle(identity, Option.none())));
    }

    private EpisodeHandle entryHandle(OwnerLifetime lifetime) {
        return new EpisodeHandle(new Entry(lifetime), Option.some(lifetime));
    }

    /// A missing identity yields the handle that is never live and whose origin is the one ENDED lifetime.
    private EpisodeHandle handleOver(Option<EpisodeHandle> built) {
        return built.onEmpty(this::refuseNullIdentity)
                    .or(this::neverHandle);
    }

    private EpisodeHandle neverHandle() {
        return new EpisodeHandle(NEVER, Option.some(ENDED));
    }

    @Contract
    private void refuseNullIdentity() {
        refusedNullIdentities.incrementAndGet();
        log.error("Refused a missing episode identity: the handle built over it is never live");
    }

    private void runIfLive(EpisodeIdentity episode, Runnable task) {
        if (episode.isLive()) {
            task.run();
        } else {
            log.debug("Dropping a completion of an exited episode: the FSM is in {}",
                      fsm.current().getClass().getSimpleName());
        }
    }

    @Contract
    private void dispatchIfLive(EpisodeIdentity episode, Option<OwnerLifetime> origin, ClusterFsmEvent event) {
        if (!serial.isConfined()) {
            throw confinementBreach(event);
        }

        if (episode.isLive()) {
            dispatchConfined(origin, event);
        } else {
            refusedDispatches.incrementAndGet();
            log.debug("Refused a dispatch {} of an exited episode: the FSM is in {}",
                      event.getClass().getSimpleName(),
                      fsm.current().getClass().getSimpleName());
        }
    }

    /// #3846 round 2: the node's inbound boundary (`LeaderManager`): the entry of work that no episode started into the
    /// node's one total order. A RECEIVER, like [EpisodeHandle]: it is handed out once ([#claimInbound]), to the code that
    /// builds the context, and the context keeps no accessor for it, so FSM code cannot reach `serially`, `submit` or
    /// `stop`. Its constructor is private; an instance that was not granted refuses every call and counts it.
    public final class Inbound {
        private final boolean granted;

        private Inbound(boolean granted) {
            this.granted = granted;
        }

        /// #3587: run `task` in the node's one total order ([SerialExecutor#execute]). Every `LeaderManager` entry point
        /// that reads or writes election state takes this path.
        @Contract
        public void serially(Runnable task) {
            admitted("serially", () -> serial.execute(task));
        }

        /// #3587: deliver `event` to the FSM in the node's one total order. Inside a task (a handler following up, a
        /// callback already serialized) it is dispatched at once, as part of that task; from any other thread it is
        /// queued.
        ///
        /// Every leader event, a pushed commit and every view write alike, is delivered through here, so Passive's
        /// admission check and its write are one task, atomic against every view write. Without it ("serial" dropped from
        /// `Fixed`) the model splits the admission into `P_Check` and `P_Write` (`LeaderElectionState`), and the configs
        /// `interleave`, `interleavelearns` and `interleavemono` fail; the Fixed twin `interleavefixed` passes with the
        /// same constants.
        ///
        /// ```tla LeaderAdmission:P_Push
        /// \* Passive's one admission for a pushed commit (#3581), one atomic step with the fix "serial" (#3587, #3605).
        /// \* (#3846 round 2: entered through the Inbound receiver, which the context hands out once; the step itself is
        /// \* unchanged.)
        /// P_Push(r) == /\ Fix("serial")
        ///              /\ st = "passive"
        ///              /\ PushStep(r)
        ///              /\ IF Admits(r, "push", view)
        ///                 THEN AdoptP(r) /\ suspect' = IF r[2] > adSeq THEN None ELSE suspect
        ///                 ELSE UNCHANGED <<leader, adSeq, lastAd, suspect, taken>>
        ///              /\ UNCHANGED <<st, view, vseq, kv, base, adm, env, hi, removed, cluster>>
        /// ```
        @Contract
        public void submit(ClusterFsmEvent event) {
            admitted("submit", () -> submitInOrder(event));
        }

        /// #3587: stop in order. GUARANTEE: no event reaches the FSM after the `Shutdown` task: every event submitted
        /// before the stop is handled first, then `Shutdown`, then the executor rejects every later task
        /// ([SerialExecutor#close]). It does NOT guarantee that `Shutdown` ran when this returns: called while another
        /// thread drains, it queues the `Shutdown` task and returns before that task (and every event queued ahead of it)
        /// has run ([SerialExecutor#execute] never waits). A caller that stops a collaborator right after this call may
        /// still see election steps from the events queued ahead of `Shutdown`.
        @Contract
        public void stop() {
            admitted("stop", () -> serial.execute(LeaderElectionContext.this::shutdownInOrder));
        }

        private void admitted(String operation, Runnable action) {
            if (granted) {
                action.run();
            } else {
                refuseInbound(operation);
            }
        }
    }

    /// The one [Inbound] of this context: the first claim is granted, every later one is not. The builder of the context
    /// claims it before any FSM code runs, so FSM code can only ever hold a refused one.
    Inbound claimInbound() {
        return new Inbound(inboundClaimed.compareAndSet(false, true));
    }

    @Contract
    private void refuseInbound(String operation) {
        refusedInbound.incrementAndGet();
        log.error("Refused inbound {}: this receiver was not granted by the first claimInbound()", operation);
    }

    private void submitInOrder(ClusterFsmEvent event) {
        if (serial.isConfined()) {
            dispatchConfined(Option.none(), event);
        } else {
            serial.execute(() -> dispatchConfined(Option.none(), event));
        }
    }

    /// Test seam (#3846 round 2): the missing identities and lifetimes [#handleOver] refused.
    long refusedNullIdentitiesForTest() {
        return refusedNullIdentities.get();
    }

    /// Test seam (#3846 round 2): the calls of an [Inbound] that was not granted.
    long refusedInboundForTest() {
        return refusedInbound.get();
    }

    /// Test seam (#3846 A11): whether a view re-assertion is armed and has not run ([#reassertView] disarms it).
    boolean reassertionArmedForTest() {
        return reassertionArmed.get();
    }

    /// Test seam (#3846 INV-E): the dispatches [#dispatchIfLive] refused because their episode was no longer current.
    long refusedDispatchesForTest() {
        return refusedDispatches.get();
    }

    /// #3605 round-4 ruling: the ONE FSM dispatch of leader code. It is private (#3846): [Inbound#submit], the stop and
    /// [EpisodeHandle#dispatch] (through [#dispatchIfLive]) are its only callers, so no code of the package reaches it
    /// without an episode or the inbound grant. GUARANTEE: no leader-code dispatch runs off the node's serial drainer; one that
    /// would is refused before it reaches the FSM. MECHANISM: the caller must be the drainer
    /// ([SerialExecutor#isConfined]); otherwise this logs the breach, counts it ([#confinementBreachesForTest]) and
    /// throws [IllegalStateException] naming the rule and the calling thread (its id, and its name when it has one:
    /// a virtual thread's name is empty). Confinement is enforced here, not counted in the source: an off-drainer
    /// callback that dispatches without [EpisodeHandle#serialized(Runnable)] fails the first time it fires instead of racing the drainer. A
    /// refusal on a scheduler thread is logged by the scheduler and by Promise at WARN/ERROR without the rule context,
    /// so this ERROR line and the count are what carry the rule.
    @Contract
    private void dispatchConfined(Option<OwnerLifetime> origin, ClusterFsmEvent event) {
        if (!serial.isConfined()) {
            throw confinementBreach(event);
        }

        fsm.dispatch(origin, event);
    }

    private IllegalStateException confinementBreach(ClusterFsmEvent event) {
        var message = "#3605 confinement rule: a leader FSM dispatch runs only on the node's serial drainer (a handler, "
                    + "an episode-handle callback, or an inbound serially/submit task); refused " + event.getClass()
                                                                                                         .getSimpleName()
                    + " dispatched from thread " + callingThread();

        confinementBreaches.incrementAndGet();
        log.error(message);

        return new IllegalStateException(message);
    }

    /// The caller named usefully: `#id`, plus `'name'` when the name is non-empty (a virtual thread's is empty).
    private static String callingThread() {
        var thread = Thread.currentThread();
        var name = thread.getName();

        return name.isEmpty()
               ? "#" + thread.threadId()
               : "#" + thread.threadId() + " '" + name + "'";
    }

    /// The executor closes on every exit, a `Shutdown` dispatch that throws (a hook or a listener) included: otherwise
    /// the executor would stay open and keep running events after the stop.
    private void shutdownInOrder() {
        try {
            dispatchConfined(Option.none(), new ClusterFsmEvent.Shutdown());
        } finally {
            serial.close();
        }
    }

    // --- Derived helpers ---
    /// Candidate pool for leader election.
    public List<NodeId> candidatePool() {
        if (expectedCluster().isEmpty() || stuckElectionCount.get() >= stuckElectionThreshold) {
            return currentTopology();
        }

        if (!hasEverHadLeader.get()) {
            return expectedCluster();
        }

        var topology = currentTopology();
        var filtered = expectedCluster().stream().filter(topology::contains).toList();

        return filtered.isEmpty()
               ? topology
               : filtered;
    }

    /// Rank of this node in the sorted pool with `excluded` left out (#2869: the re-election suspect does not
    /// hold a staircase slot, so the next-lowest node proposes at the base delay).
    public int rankOfSelf(Option<NodeId> excluded) {
        var pool = expectedCluster().isEmpty()
                   ? currentTopology()
                   : expectedCluster();
        var sorted = pool.stream().filter(node -> excluded.filter(node::equals)
                                                          .isEmpty()).sorted().toList();
        var rank = sorted.indexOf(self);

        return rank >= 0
               ? rank
               : sorted.size();
    }

    public boolean isLeader() {
        return currentLeader().filter(self::equals)
                            .isPresent();
    }
}
