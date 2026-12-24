/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;


/// The defaults of the leader election (#3846 S6): the constants that left [`LeaderElectionContext`], so the context
/// declares no public static field. Read by `LeaderManager` and `RabiaNode` for the factory arguments they do not set
/// themselves, and by the election states. `LEADER_SILENCE_THRESHOLD_INTERVALS` has in-package readers only, so it is
/// package-private.
public final class LeaderElectionDefaults {
    private LeaderElectionDefaults() {}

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
    /// No factory takes it, so production cannot override it: tests reach it only through the
    /// [`LeaderElectionContext`] constructors. The value is intentionally conservative so a
    /// misconfiguration cannot introduce a deadlock-shaped bug.
    public static final TimeSpan DEFAULT_KV_SYNC_GRACE_DELAY = TimeSpan.timeSpan(3).seconds();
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
    static final int LEADER_SILENCE_THRESHOLD_INTERVALS = 4;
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
}
