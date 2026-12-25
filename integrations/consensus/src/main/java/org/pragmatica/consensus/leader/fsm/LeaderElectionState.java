/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.consensus.leader.fsm.LeaderElectionContext.EpisodeHandle;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ConsensusReady;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ElectionTick;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.KvSyncGraceTimeout;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderDoubtConfirmed;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderOutOfView;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderSilent;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaseCheckDue;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ObservationDue;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.PeerRemovedFromView;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.PollDue;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.PreVoteRetryDue;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.PreVoteRoundDue;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ProposalSettled;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ViewReassertDue;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.statemachine.FsmState;
import org.pragmatica.statemachine.TransitionRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Sealed state hierarchy for the leader-election FSM. Each state is a record bound to the
/// shared [`LeaderElectionContext`]. Data-free states (Dormant, QuorumLost, Stopped) are
/// instantiated once per FSM and stored on the context (the "per-FSM singleton" pattern).
/// Data-carrying states are instantiated fresh on every entry:
///
/// - `Led(leader)` — `leader` identifies the leadership tenure.
/// - `Electing(tickFuture, proposalTimeoutFuture)` and `ReElecting(...)` — each owns the
///   `ScheduledFuture` references for the eagerly-scheduled election tick and the in-flight
///   proposal-timeout dispatcher. Both futures are cancelled in `onExit` / `onCasLost`, so a
///   stale tick from a prior tenure can never fire after the FSM has moved on.
/// - `QuorumWaiting(pollFuture)` — owns a periodic `ScheduledFuture` that re-queries
///   [`LeaderElectionContext#consensusReadySupplier`] at a 1Hz cadence. The supplier wraps a
///   level signal (e.g. `RabiaEngine::isActive`); the periodic re-check eliminates the
///   dead-time between consensus engine activation and the next external topology event.
///   The future is cancelled in `onExit` / `onCasLost`.
///
/// All states accept [`ClusterFsmEvent`] as their event type; leader-election domain events
/// ([`LeaderElectionEvents`]) also implement `ClusterFsmEvent` so they flow through the same
/// dispatch path.
///
/// View application (#3092, #3426) follows three invariants, pinned cell by cell (state x view event x mode) by
/// `ViewApplicationTableTest`; no state keeps a local rule of its own about a view:
/// - I1: an applied view is stored as it is, an empty one included ([LeaderElectionContext#currentTopology()] never
///   returns a view the transport has replaced).
/// - I2: after every view write, every local leader adoption and every `Passive` entry, the leader the state holds
///   (`Led`'s leader, `Passive`'s observed leader) is in the node's membership and is not the node a removal just
///   named failed, or it is lost. One rule covers every site (C-RV-LE-1, amendment 2): a `Led` use reads the transport
///   view (`leaderInTransportView`, failure detection: a follower whose leader left the view detects its death), while
///   admission and every `Passive` use read the APPLIED voter roster (`leaderInRoster`; the committed authority,
///   `installedVoters`), so a transport view that lags or lacks a roster member neither refuses nor drops the leader an
///   observer holds; local mode has no roster and stays on the stored eligible view for both. The stored view's
///   `isInStoredView` is read by the failure-detection predicate, by `leaderInRoster` in local mode, by the pre-vote
///   suspicion, local mode's election admission and entry, and warn-only logs; I2 is decided at two places only:
///   the admission `observeCommittedLeader` and the post-change site `holdLeaderToView`, which every state's view arms run
///   through `storeView` / `storeRemoval`, a local `Led` runs on entry (a leader adopted while a concurrent view dropped
///   it is caught after the transition), and `Passive` runs on every entry, whatever the predecessor, before its pull.
///   The admission splits by state (#3581):
///   - the VOTING states adopt a cluster commit even when absent from the roster (FIX 1: a consensus decision the node
///     took part in; the next view write checks it); only a local commit passes `admittedToView`.
///   - `Passive` is an observer: a committed leader, pushed or pulled, passes the ONE admission
///     `observeCommittedLeader` (cluster mode: its one eligibility check on the applied roster; local mode: also
///     `admittedToView`, the stored view), and every sequenced `Passive` view write re-runs the
///     pull after `holdLeaderToView`, so `Passive` holds a leader iff it is committed AND in the applied roster (a
///     view-free removal only shrinks the view and re-pulls nothing).
/// - I3: a leaderless electing state makes progress on its own ticks in local mode as in cluster mode: a local tick
///   elects the first node of the view, and a local commit is not gated on a sequence local mode never advances.
sealed interface LeaderElectionState extends FsmState<LeaderElectionState, ClusterFsmEvent> permits LeaderElectionState.Dormant, LeaderElectionState.QuorumWaiting, LeaderElectionState.AwaitingKvSync, LeaderElectionState.Electing, LeaderElectionState.Led, LeaderElectionState.ReElecting, LeaderElectionState.QuorumLost, LeaderElectionState.Stopped, LeaderElectionState.Passive {
    Logger log = LoggerFactory.getLogger(LeaderElectionState.class);

    /// Marker no-op used in `tx.handle(...)` arms where an event is intentionally absorbed
    /// without a transition or side-effect. Distinct from `tx.ignore()` to make the explicit
    /// "handled, but no work to do" cases legible at the call site.
    Runnable NO_ACTION_DORMANT = () -> {};

    LeaderElectionContext ctx();

    /// A12: the ONE `handle` site of the machine. A step of the node's own lifetime that no state owns
    /// (`ViewReassertDue`, A11) is the same in every state and is taken here, so no state can drop it or take it
    /// differently; every other event goes to the state's own [#handleInState]. ENFORCER: no permitted state declares
    /// `handle` (`LeaderStepEventSingleSiteTest`, a reflection check over the permits).
    @Contract
    @Override
    default void handle(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        switch (event) {
            case ViewReassertDue due -> tx.handle(() -> ctx().reassertView(due.view()));
            default -> handleInState(event, tx);
        }
    }

    /// The state's own handling of `event`: what [#handle] hands over for every event it does not take itself.
    @Contract
    void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx);

    /// #3846 round 2: the entry hook the Fsm calls with the lifetime of THIS entry. It builds the entry's
    /// [EpisodeHandle] ([LeaderElectionContext#entryEpisode]) and passes it to [#onEntered]: the handle is received at
    /// entry, by the hook, and is the only way for a state to reach the serial executor or [Fsm#dispatch] from outside
    /// the current dispatch frame.
    @Contract
    @Override
    default void onEntry(OwnerLifetime life) {
        onEntered(ctx().entryEpisode(life));
    }

    /// The entry hook of a state: `episode` is this entry's handle. A state that arms a timer or a completion, or decides
    /// a follow-up, overrides this and does it through `episode`; a state that does neither keeps [#onEntry()].
    @Contract
    default void onEntered(EpisodeHandle episode) {
        onEntry();
    }

    // --- State records ---
    /// Dormant: no election, no observation; a view is still stored (#3092 I1).
    ///
    /// ```tla LeaderAdmission:D_Push
    /// \* Dormant has no LeaderCommitted arm in handleInState (default -> ignore): a push that reaches a worker before PassiveDirectory is
    /// \* dropped, the case #3414's entry pull covers.
    /// D_Push(r) == /\ st = "dormant"
    ///              /\ PushStep(r)
    ///              /\ UNCHANGED <<roster, st, leader, view, vseq, kv, adSeq, lastAd, base, adm, env, hi, removed, suspect, cluster,
    ///                             taken>>
    /// ```
    @Contract
    record Dormant(LeaderElectionContext ctx) implements LeaderElectionState {
        @Override
        public void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
            var episode = ctx.handlerEpisode(tx);

            switch (event) {
                case LeaderElectionEvents.PassiveDirectory directory -> tx.transitionTo(new Passive(ctx,
                                                                                                    directory.members()));
                case ClusterFsmEvent.QuorumEstablished _ -> tx.transitionTo(ctx.quorumWaiting());
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped());
                // ConsensusReady arriving in Dormant is acknowledged but causes no transition —
                // the SSOT for consensus readiness is the consensus engine itself, queried on
                // entry to QuorumWaiting via `ctx.consensusReadySupplier()`.
                case ConsensusReady _ -> tx.handle(NO_ACTION_DORMANT);
                case ClusterFsmEvent.NodeAdded na -> tx.handle(() -> storeView(ctx, episode, na));
                case ClusterFsmEvent.NodeGone ng -> tx.handle(() -> storeView(ctx, episode, ng));
                case PeerRemovedFromView removed -> tx.handle(() -> storeRemoval(ctx, episode, removed));
                default -> tx.ignore();
            }
        }
    }

    /// Data-carrying state. Fresh instance per entry; holds an [`AtomicReference`] for a
    /// periodic `ScheduledFuture` that re-queries [`LeaderElectionContext#consensusReadySupplier`]
    /// at a 1Hz cadence. The supplier wraps a level signal (e.g. `RabiaEngine::isActive`) — the
    /// periodic re-check is the only path by which the FSM observes the false→true transition
    /// when no incidental topology event arrives. The future is cancelled in `onExit` /
    /// `onCasLost` to prevent leaks. The synchronous check on entry is preserved so the fast
    /// path doesn't pay any polling latency.
    @Contract
    record QuorumWaiting(LeaderElectionContext ctx, AtomicReference<ScheduledFuture<?>> pollFuture) implements LeaderElectionState {
        /// Polling interval for the consensus-readiness re-check. The FSM bounds retries via
        /// state transitions (any `QuorumDisappeared` / `Shutdown` cancels the timer; any
        /// `NodeAdded` / `NodeGone` keeps the timer alive on the same record).
        public static final TimeSpan POLL_INTERVAL = TimeSpan.timeSpan(1).seconds();

        public static QuorumWaiting fresh(LeaderElectionContext ctx) {
            return new QuorumWaiting(ctx, new AtomicReference<>());
        }

        @Override
        public void onEntered(EpisodeHandle episode) {
            // R6 always-listen: pull KV for a committed leader on every entry. If a peer has
            // already committed a leader visible in the local KV (e.g. a re-joining node whose
            // snapshot included `LeaderKey`), we must observe it here — without this pull, the
            // FSM would advance to AwaitingKvSync and re-discover it, but the direct path is
            // both shorter and matches the spec's "always-listening KV poll across all states"
            // contract. The hook decides ONE follow-up from its inputs (#3587, `FsmState`): a
            // `LeaderCommitted` for a KV leader to adopt (this state's handler arm always moves to
            // `Led(thatLeader)`, which owns its own timers), else consensus readiness or the poll.
            kvCommitToAdopt(ctx).onPresent(episode::dispatch).onEmpty(() -> advanceOrPoll(episode));
        }

        private void advanceOrPoll(EpisodeHandle episode) {
            // Query the consensus engine's readiness state directly (SSOT). If consensus is
            // already active we synthesize a ConsensusReady event so the existing handler arm
            // below advances the FSM, as the follow-up of this entry (#3587).
            if (ctx.consensusReadySupplier().get()) {
                log.debug("Consensus engine reports ready on entry to QuorumWaiting — advancing");
                episode.dispatch(new ConsensusReady());

                return;
            }
            // Otherwise schedule a periodic re-check. The supplier wraps a level signal that may
            // become true asynchronously after entry; without this poll the FSM would sit
            // leaderless until an incidental topology event nudges it. R6: the same poll ALSO
            // pulls KV for a committed leader, so a peer-committed leader observed during this
            // window short-circuits straight to `Led` (via `adoptLeaderFromKvIfPresent`'s
            // synthetic `LeaderCommitted` → handler arm) without waiting for consensus-readiness
            // to flip.
            log.debug("Consensus engine not ready on entry — scheduling periodic re-check at {}ms",
                      POLL_INTERVAL.millis());
            var future = episode.scheduleAtFixedRate(new PollDue(), POLL_INTERVAL);

            pollFuture.set(future);
        }

        @Override
        public void onExit() {
            cancelFuture(pollFuture);
        }

        @Override
        public void onCasLost() {
            cancelFuture(pollFuture);
        }

        @Override
        public void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
            var episode = ctx.handlerEpisode(tx);

            switch (event) {
                case LeaderElectionEvents.PassiveDirectory directory -> tx.transitionTo(new Passive(ctx,
                                                                                                    directory.members()));
                case ConsensusReady _ -> tx.transitionTo(ctx.awaitingKvSync());
                case PollDue _ -> tx.handle(() -> pollConsensusAndKv(ctx, episode));
                case ClusterFsmEvent.QuorumDisappeared _ -> tx.transitionTo(ctx.dormant());
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped());
                case ClusterFsmEvent.NodeAdded na -> storeView(ctx, episode, na);
                case ClusterFsmEvent.NodeGone ng -> storeView(ctx, episode, ng);
                case PeerRemovedFromView removed -> storeRemoval(ctx, episode, removed);
                case LeaderCommitted lc -> adoptPushedLeader(ctx, lc, "QuorumWaiting", tx);
                default -> tx.ignore();
            }
        }
    }

    /// Brief grace state inserted between [`QuorumWaiting`] and [`Electing`]/[`ReElecting`] to
    /// prevent a cold-boot self-proposal race. When all cluster nodes boot simultaneously with
    /// empty local KV-stores, the prior path ran:
    ///
    ///   `QuorumWaiting --ConsensusReady--> Electing` → eager tick → propose self
    ///
    /// against the parallel cluster path where 4-of-5 peers were busy committing a leader
    /// through Rabia. The self-proposing node won the local race even though consensus had
    /// already named someone else (or was about to). The new gate is:
    ///
    ///   `QuorumWaiting --ConsensusReady--> AwaitingKvSync ` → wait briefly for either
    ///     - `LeaderCommitted` (push-side: KVSync from a peer applies `LeaderKey`, AetherNode's
    ///       `handleLeaderCommit` dispatches `LeaderCommitted` → transition to `Led(thatLeader)`),
    ///     - `KvSyncGraceTimeout` (no peer has committed a leader within the grace window;
    ///       cluster is genuinely fresh — fall through to `Electing`/`ReElecting`).
    ///
    /// The timeout is not a wall-clock licence to elect (#1803). A node that joined a running cluster must
    /// not depose a live leader it has simply not read yet, so at the timeout it first follows any committed
    /// leader it can see (the KV record; on entry also the leader it observed while passive, before it was
    /// admitted as a voter), and while its KV state is still catching up ([`LeaderElectionContext#isKvSyncPending`]) it
    /// waits another grace window, up to [`LeaderElectionContext#kvSyncMaxWait`]. Only a cluster that shows
    /// no leader and no sync in flight — or a sync that never settles — reaches `Electing`.
    ///
    /// On entry the state ALSO consults [`LeaderElectionContext#currentLeaderFromKvSupplier`]
    /// (pull-side) and dispatches a synthetic `LeaderCommitted` if the local KV already records
    /// a leader. This handles the auto-heal path: a single replacement node joining a live
    /// cluster receives the leader via KV-sync before this state's `onEntry` runs, so the
    /// pull-side check fires immediately and the state passes through in a single dispatch tick
    /// without paying any grace latency.
    @Contract
    record AwaitingKvSync(LeaderElectionContext ctx,
                          AtomicReference<ScheduledFuture<?>> graceTimeoutFuture,
                          long enteredAtNanos) implements LeaderElectionState {
        public static AwaitingKvSync fresh(LeaderElectionContext ctx) {
            return new AwaitingKvSync(ctx, new AtomicReference<>(), Time.nanos());
        }

        @Override
        public void onEntered(EpisodeHandle episode) {
            // Pull-side fast path — if KV already has a leader (auto-heal: replacement node
            // joined an existing cluster, KVSync already applied LeaderKey before we got here),
            // follow up with LeaderCommitted. #1803: a leader this node already observed (while
            // passive, before it was admitted as a voter) is a committed leader too; the KV pull
            // skips a leader equal to the one already known, so without it a joiner never left the
            // wait on the strength of it. The hook decides ONE follow-up from its inputs (#3587,
            // `FsmState`): the KV leader to adopt, else the known leader, else the grace timer. The
            // `LeaderCommitted` arm always moves to `Led(leader)`, so a second adoption never runs.
            kvCommitToAdopt(ctx).orElse(() -> ctx.currentLeader()
                                                 .map(LeaderCommitted::new))
                           .onPresent(episode::dispatch)
                           .onEmpty(() -> armGraceTimer(episode));
        }

        private void armGraceTimer(EpisodeHandle episode) {
            log.info("Entering AwaitingKvSync: deferring leader-proposal for {}ms to absorb KV-sync from peers",
                     ctx.kvSyncGraceDelay().millis());
            var future = episode.schedule(new KvSyncGraceTimeout(), ctx.kvSyncGraceDelay());

            graceTimeoutFuture.set(future);
        }

        @Override
        public void onExit() {
            cancelFuture(graceTimeoutFuture);
        }

        @Override
        public void onCasLost() {
            cancelFuture(graceTimeoutFuture);
        }

        @Override
        public void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
            var episode = ctx.handlerEpisode(tx);

            switch (event) {
                case LeaderElectionEvents.PassiveDirectory directory -> tx.transitionTo(new Passive(ctx,
                                                                                                    directory.members()));
                case LeaderCommitted lc -> adoptPushedLeader(ctx, lc, "AwaitingKvSync", tx);
                case KvSyncGraceTimeout _ -> graceTimeoutFallthrough(ctx, episode, tx, this);
                case ClusterFsmEvent.QuorumDisappeared _ -> tx.transitionTo(ctx.quorumLost());
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped());
                case ClusterFsmEvent.NodeAdded na -> storeView(ctx, episode, na);
                case ClusterFsmEvent.NodeGone ng -> storeView(ctx, episode, ng);
                case PeerRemovedFromView removed -> storeRemoval(ctx, episode, removed);
                default -> tx.ignore();
            }
        }
    }

    /// The wait's verdict at a grace timeout (#1803). A committed leader in the KV record is adopted even if its
    /// push notification never reached this node — a joiner never elects against a live leader. With none
    /// visible and KV state still catching up, the wait is stretched by another grace window (bounded by
    /// [`LeaderElectionContext#kvSyncMaxWait`]) so the leader can still arrive through KV sync. Only a
    /// cluster that shows no leader and no sync in flight is genuinely leaderless and lets this node elect.
    ///
    /// ```tla LeaderAdmission:V_Grace
    /// \* The waiting states' KV pull (AwaitingKvSync's entry and grace timeout, QuorumWaiting's entry and poll), cluster
    /// \* mode. With "kvseq" (#3588 F1) the pull dispatches the record with its own sequence, and a record older than the
    /// \* adopted leader is no leader to adopt (kvCommitToAdopt; this method's filter): the grace timeout adopts the
    /// \* record unconditionally w.r.t. the view (FIX 1) or, with none to adopt, elects; AwaitingKvSync's entry, with none
    /// \* to adopt (the record names the held leader, or is older), re-adopts the held leader sequence-less
    /// \* (`.orElse(ctx::currentLeader)`, #1803); QuorumWaiting's entry and poll adopt the record or do nothing. Without it
    /// \* (rc6) the pull is sequence-less: a committed leader in the KV record is adopted and records the observed sequence
    /// \* (recordAdoptedSequence; with "adseq" never below the adopted one), AwaitingKvSync's entry re-adopts the held
    /// \* leader the same way when the record names it or is absent, and with none the grace timeout elects. An
    /// \* election enters Electing or ReElecting, whose entry snapshots the baseline, and drops the context's leader (an
    /// \* abstraction for Electing, above). The re-arm while KV sync is pending changes no modelled variable, so it is
    /// \* left out.
    /// V_Grace == /\ st = "waiting"
    ///            /\ \/ /\ KvTakes
    ///                  /\ st' = "led" /\ leader' = kv[1] /\ lastAd' = kv[1] /\ adSeq' = RecordAd(KvRec[2], obsSeq)
    ///                  /\ taken' = Max(taken, kv[2]) /\ cluster' = TRUE
    ///                  /\ UNCHANGED base
    ///               \/ /\ leader # None /\ (kv[1] = leader \/ ~KvTakes)
    ///                  /\ st' = "led" /\ lastAd' = leader /\ adSeq' = RecordAd(0, obsSeq) /\ cluster' = TRUE
    ///                  /\ UNCHANGED <<leader, base, taken>>
    ///               \/ /\ ~KvTakes
    ///                  /\ st' = "electing" /\ base' = obsSeq /\ leader' = None
    ///                  /\ UNCHANGED <<lastAd, adSeq, cluster, taken>>
    ///            /\ named' = None
    ///            /\ UNCHANGED <<roster, view, vseq, kv, pend, obsSeq, adm, env, hi, removed, suspect>>
    /// ```
    private static void graceTimeoutFallthrough(LeaderElectionContext ctx,
                                                EpisodeHandle episode,
                                                TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx,
                                                AwaitingKvSync waiting) {
        // The pull carries the KV record's own sequence, as every KV pull does (#3588 F1); a record older than the adopted
        // leader is not a visible leader, so the wait goes on to its no-leader verdict rather than to a refused adoption.
        ctx.currentLeaderFromKvSupplier()
           .get()
           .filter(commit -> !isOlderThanAdopted(ctx, commit))
           .onPresent(commit -> adoptVisibleLeader(ctx, commit, tx))
           .onEmpty(() -> electOrKeepWaiting(ctx, episode, tx, waiting));
    }

    private static void adoptVisibleLeader(LeaderElectionContext ctx,
                                           LeaderCommitted commit,
                                           TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        log.info("AwaitingKvSync grace window elapsed with committed leader {} visible — following it, not electing",
                 commit.leader());
        adoptLeaderUnconditionally(ctx, commit, "AwaitingKvSync", tx);
    }

    private static void electOrKeepWaiting(LeaderElectionContext ctx,
                                           EpisodeHandle episode,
                                           TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx,
                                           AwaitingKvSync waiting) {
        if (ctx.isKvSyncPending() && waitedLessThanMax(ctx, waiting)) {
            tx.handle(() -> rearmGrace(ctx, episode, waiting));

            return;
        }

        log.info("AwaitingKvSync grace window elapsed without observing a committed leader — proceeding to election");
        if (ctx.hasEverHadLeader()) {
            tx.transitionTo(ctx.reElecting());
        } else {
            tx.transitionTo(ctx.electing());
        }
    }

    private static boolean waitedLessThanMax(LeaderElectionContext ctx, AwaitingKvSync waiting) {
        return Time.nanos() - waiting.enteredAtNanos() < ctx.kvSyncMaxWait()
                                                            .nanos();
    }

    private static void rearmGrace(LeaderElectionContext ctx, EpisodeHandle episode, AwaitingKvSync waiting) {
        log.info("AwaitingKvSync: KV state still catching up and no committed leader visible yet — waiting another {}ms",
                 ctx.kvSyncGraceDelay().millis());
        waiting.graceTimeoutFuture().set(episode.schedule(new KvSyncGraceTimeout(), ctx.kvSyncGraceDelay()));
    }

    /// Periodic re-check of (a) consensus readiness AND (b) KV-committed leader. R6: pulls
    /// both signals on every tick so a peer-committed leader observed during the QuorumWaiting
    /// window short-circuits to `Led` without waiting for the consensus-readiness flip.
    /// On a true consensus-readiness flag this dispatches `ConsensusReady` into the FSM so the
    /// handler can advance to `AwaitingKvSync`. The body is the `PollDue` step (A10, #3846): it runs only while
    /// the entry that armed the timer is current, and both dispatches are queued in that step's frame with the
    /// entry's origin. The KV pull's `LeaderCommitted` is the first, and when it moves QuorumWaiting to `Led`
    /// the entry has ended, so the second (`ConsensusReady`) is REFUSED by the start check, not consumed by
    /// whatever state owns the FSM when it starts.
    private static void pollConsensusAndKv(LeaderElectionContext ctx, EpisodeHandle episode) {
        adoptLeaderFromKvIfPresent(ctx, episode);
        if (ctx.consensusReadySupplier().get()) {
            log.info("Consensus engine became ready during QuorumWaiting poll — advancing");
            episode.dispatch(new ConsensusReady());
        }
    }

    /// Data-carrying state. Fresh instance per entry; holds the eagerly-scheduled first-tick
    /// `ScheduledFuture` plus an [`AtomicReference`] for subsequent reschedules (proposal retries,
    /// topology changes), a separate slot for the in-flight proposal-timeout dispatcher, AND an
    /// independent peer-observation `ScheduledFuture` that calls [`#adoptElectionCommitFromKv`]
    /// at [`LeaderElectionContext#peerObservationInterval`] cadence. The observation timer is
    /// independent of `proposalInFlight` — it fires regardless of whether a self-proposal is in
    /// flight, so a peer-committed leader that arrives during the proposal window is observed
    /// promptly (preempting the in-flight proposal) instead of waiting for the proposal timeout
    /// (`proposalTimeout`, default 10s) to fire `ProposalSettled.failure`.
    /// All three futures are cancelled in `onExit` / `onCasLost`.
    @Contract
    record Electing(LeaderElectionContext ctx,
                    long entryBaseline,
                    AtomicReference<ScheduledFuture<?>> tickFuture,
                    AtomicReference<ScheduledFuture<?>> proposalTimeoutFuture,
                    AtomicReference<ScheduledFuture<?>> observationFuture) implements LeaderElectionState {
        public static Electing fresh(LeaderElectionContext ctx) {
            // FIX-1 refinement: snapshot the highest COMMITTED viewSequence at the instant this
            // node decides to elect. Adoption WITHIN this election requires a commit that POSTDATES
            // the decision (seq > entryBaseline) — the stale pre-death commit (≤ baseline) is never
            // adopted, so a killed leader's corpse in KV cannot resurrect and wedge re-election.
            return new Electing(ctx,
                                ctx.committedViewSequence(),
                                new AtomicReference<>(),
                                new AtomicReference<>(),
                                new AtomicReference<>());
        }

        /// #3809, #3846 round 2: arms the first tick and the peer observation for THIS entry, through the entry's own
        /// handle, so each tick is fenced to this episode. They are armed here, by the entry hook, not in `fresh`: a record
        /// built for a transition that then loses its CAS arms nothing, and the only identity a tick can carry is the one
        /// the Fsm handed this entry. A handler of this entry mints its own handle from its transition request
        /// ([LeaderElectionContext#handlerEpisode]) for the arm sites of the retry tick, the proposal's timeout and completion.
        @Override
        public void onEntered(EpisodeHandle episode) {
            tickFuture.set(scheduleStaircaseFirstTick(ctx, episode, "Electing", Option.none()));
            observationFuture.set(episode.scheduleAtFixedRate(new ObservationDue(), ctx.peerObservationInterval()));
            ctx.clearProposalInFlight();
            ctx.resetElectionRetryCount();
            ctx.resetStuckElectionCount();
            followUpKvLeader(ctx, episode, entryBaseline);
        }

        @Override
        public void onExit() {
            cancelFuture(tickFuture);
            cancelFuture(proposalTimeoutFuture);
            cancelFuture(observationFuture);
            ctx.clearProposalInFlight();
            ctx.resetElectionRetryCount();
        }

        @Override
        public void onCasLost() {
            cancelFuture(tickFuture);
            cancelFuture(proposalTimeoutFuture);
            cancelFuture(observationFuture);
        }

        @Override
        public void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
            var episode = ctx.handlerEpisode(tx);

            switch (event) {
                case LeaderElectionEvents.PassiveDirectory directory -> tx.transitionTo(new Passive(ctx,
                                                                                                    directory.members()));
                case ElectionTick _ -> tx.handle(() -> adoptOrPropose(ctx, episode, this, entryBaseline));
                case ObservationDue _ -> tx.handle(() -> adoptElectionCommitFromKv(ctx, episode, entryBaseline));
                case ProposalSettled ps -> tx.handle(() -> handleProposalSettled(ctx, episode, this, ps));
                case LeaderCommitted lc -> adoptLeaderIfPostElectionCommit(ctx, lc, entryBaseline, "Electing", tx);
                case ClusterFsmEvent.QuorumDisappeared _ -> tx.transitionTo(ctx.quorumLost());
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped());
                case ClusterFsmEvent.NodeAdded na -> handleTopologyChange(ctx, episode, this, na);
                case ClusterFsmEvent.NodeGone ng -> handleTopologyChange(ctx, episode, this, ng);
                case PeerRemovedFromView removed -> handleRemoval(ctx, episode, this, removed);
                default -> tx.ignore();
            }
        }
    }

    /// The only data-carrying leadership state — fresh instance per entry, `leader` identifies the
    /// tenure. A FOLLOWER tenure (`leader != self`) also owns a periodic lease `ScheduledFuture`
    /// that re-checks the believed leader's leader-ping freshness and an [`AtomicInteger`] counting
    /// CONSECUTIVE silent checks. After [`LeaderElectionDefaults#LEADER_SILENCE_THRESHOLD_INTERVALS`]
    /// silent checks the lease trips a `LeaderSilent` → `ReElecting` — the recovery edge for the
    /// crossed-pointer zero-leader wedge (every node `Led(other)`, nobody believes self, no
    /// `NodeGone` for a SWIM-alive leader). A LEADER tenure (`leader == self`) schedules NO timer:
    /// the leader is the one stamping pings, so it cannot observe itself silent. The future is
    /// cancelled in `onExit` / `onCasLost` so a stale lease tick from a prior tenure cannot fire.
    ///
    /// A follower that loses the leader (`NodeGone(leader)`, or the lease expiring) does not go to
    /// `ReElecting` on that private view when the leader pre-vote is enabled (#1748): it stays in
    /// `Led(leader)` and asks the electorate through [`LeaderPreVote`]; only [`LeaderDoubtConfirmed`] — a majority
    /// affirmatively doubting the leader — takes it to `ReElecting`. Without the pre-vote (local mode, stubs)
    /// the edge is immediate, as before.
    @Contract
    record Led(LeaderElectionContext ctx,
               NodeId leader,
               AtomicReference<ScheduledFuture<?>> leaseFuture,
               AtomicInteger consecutiveSilentChecks) implements LeaderElectionState {
        public static Led fresh(LeaderElectionContext ctx, NodeId leader) {
            return new Led(ctx, leader, new AtomicReference<>(), new AtomicInteger(0));
        }

        @Override
        public void onEntered(EpisodeHandle episode) {
            if (leftTheViewOnLocalEntry(episode)) {
                return;
            }

            ctx.markHasEverHadLeader();
            ctx.setCurrentLeader(Option.some(leader));
            notifyLeaderChange(ctx);
            // Leader-acting lease (follower tenures only). A node leading itself stamps the pings
            // the lease tracks, so it is exempt — scheduling a self-lease would re-elect a healthy
            // leader against its own (necessarily "absent from someone else's view") ping signal.
            if (leader.equals(ctx.self())) {
                return;
            }

            log.debug("Led({}): arming leader-acting lease, warm-up={}ms, check interval={}ms, "
                     + "silence threshold={} intervals",
                      leader,
                      ctx.leaderLeaseWarmup().millis(),
                      ctx.leaderLeaseCheckInterval().millis(),
                      LeaderElectionDefaults.LEADER_SILENCE_THRESHOLD_INTERVALS);
            // Tenure warm-up: delay the FIRST check by `leaderLeaseWarmup` so a freshly-elected
            // leader has time to activate, broadcast its readiness view, and refresh this
            // follower's freshness cache before the lease can observe it. Without the warm-up the
            // lease trips on every new leader before its first freshness signal can arrive — the
            // perpetual re-election churn seen on loaded hosts.
            var future = episode.scheduleAtFixedRate(new LeaseCheckDue(),
                                                     ctx.leaderLeaseWarmup(),
                                                     ctx.leaderLeaseCheckInterval());

            leaseFuture.set(future);
        }

        /// #3092 I2 after a local leader adoption: a local commit names a node of the view it was elected from, but a
        /// view written by an earlier event may have dropped that node between the commit's admission and this
        /// transition. The I2 predicate is read here, BEFORE the leader is published, so such a tenure announces
        /// nothing; the hook does not dispatch (`FsmState`, #3587): the loss is this entry's follow-up
        /// `LeaderOutOfView` ([EpisodeHandle#dispatch]), which this tenure handles before any other event, as
        /// the I2 site's own event ([#holdLeaderToView]).
        /// Cluster mode is exempt: a consensus commit is adopted when absent from the view (FIX 1), and the next view
        /// checks it.
        private boolean leftTheViewOnLocalEntry(EpisodeHandle episode) {
            if (!ctx.isLocalMode() || isInStoredView(ctx, leader)) {
                return false;
            }

            episode.dispatch(new LeaderOutOfView(leader));

            return true;
        }

        @Override
        public void onExit() {
            cancelFuture(leaseFuture);
            ctx.preVote().onPresent(preVote -> preVote.cancel(leader));
        }

        @Override
        public void onCasLost() {
            cancelFuture(leaseFuture);
        }

        /// Whether this follower has lost the leader on its own evidence: the leader is gone from its transport
        /// view, or its leader ping has been silent for the full lease threshold. Read by the pre-vote both to
        /// keep retrying while it holds and to answer other followers' questions about this leader.
        public boolean isLeaderSuspected() {
            return ! isInStoredView(ctx, leader) || consecutiveSilentChecks.get() >= LeaderElectionDefaults.LEADER_SILENCE_THRESHOLD_INTERVALS;
        }

        @Override
        public void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
            var episode = ctx.handlerEpisode(tx);

            switch (event) {
                case LeaderElectionEvents.PassiveDirectory directory -> tx.transitionTo(new Passive(ctx,
                                                                                                    directory.members()));
                case ClusterFsmEvent.NodeGone ng -> storeView(ctx, episode, ng);
                case PeerRemovedFromView removed -> storeRemoval(ctx, episode, removed);
                case ClusterFsmEvent.NodeAdded na -> storeView(ctx, episode, na);
                case LeaderOutOfView out -> handleLeaderOutOfViewInLed(ctx, this, out, tx);
                case LeaderCommitted lc -> handleLeaderCommittedInLed(ctx, leader, lc, tx);
                case LeaderSilent ls -> handleLeaderSilentInLed(ctx, this, ls, tx);
                case LeaseCheckDue _ -> tx.handle(() -> checkLeaderLease(this, episode));
                case LeaderDoubtConfirmed dc -> handleLeaderDoubtConfirmedInLed(ctx, this, dc, tx);
                case PreVoteRoundDue due -> handlePreVoteRoundDue(ctx, due, tx);
                case PreVoteRetryDue due -> handlePreVoteRetryDue(ctx, due, tx);
                case ClusterFsmEvent.QuorumDisappeared _ -> tx.transitionTo(ctx.quorumLost());
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped());
                // External LeaderChange is informational — canonical leader lives in our Led
                // state. Stale ElectionTick / ProposalSettled arrive from prior Electing entries
                // (harmless). All three are explicit no-ops via tx.ignore().
                case ClusterFsmEvent.LeaderChange _, ElectionTick _, ProposalSettled _ -> tx.ignore();
                default -> tx.ignore();
            }
        }
    }

    /// Lease tick body for a follower [`Led`] tenure. Reads the believed leader's ping freshness
    /// via [`LeaderElectionContext#leaderPingFreshFn`]: a fresh ping resets the consecutive-silent
    /// counter to 0; a silent check increments it. Once the counter reaches
    /// [`LeaderElectionDefaults#LEADER_SILENCE_THRESHOLD_INTERVALS`] a `LeaderSilent(leader)` is
    /// dispatched (the `Led` handler then transitions to `ReElecting`). The dispatch is fenced by
    /// the carried `silentLeader` so a tick that races a leadership swap cannot re-elect away from
    /// the NEW leader. Idempotent against state changes: if the FSM has already left this `Led`
    /// record the synthetic `LeaderSilent` is absorbed (stale-leader guard or `tx.ignore()`).
    private static void checkLeaderLease(Led led, EpisodeHandle episode) {
        var ctx = led.ctx();
        var leader = led.leader();

        if (ctx.leaderPingFreshFn().test(leader)) {
            led.consecutiveSilentChecks().set(0);

            return;
        }

        var silent = led.consecutiveSilentChecks().incrementAndGet();

        if (silent < LeaderElectionDefaults.LEADER_SILENCE_THRESHOLD_INTERVALS) {
            log.debug("Led({}): leader ping silent ({}/{} consecutive checks) — lease not yet expired",
                      leader,
                      silent,
                      LeaderElectionDefaults.LEADER_SILENCE_THRESHOLD_INTERVALS);

            return;
        }

        log.warn("Led({}): leader ping silent for {} consecutive lease checks (threshold {}) — "
                + "dispatching LeaderSilent to re-elect (recovery edge for SWIM-alive but "
                + "non-committing leader)",
                 leader,
                 silent,
                 LeaderElectionDefaults.LEADER_SILENCE_THRESHOLD_INTERVALS);
        episode.dispatch(new LeaderSilent(leader));
    }

    /// Handles a `LeaderSilent` in [`Led`]. Fenced by `silentLeader`: a `LeaderSilent` naming a
    /// leader other than the one this tenure tracks is STALE (the leader was swapped between the
    /// lease tick and this dispatch) and is discarded at WARN rather than triggering a spurious
    /// re-election. A matching `LeaderSilent` re-elects via the fenced `ReElecting` entry path
    /// (which snapshots the committed-viewSequence baseline, so a stale pre-silence commit cannot
    /// regress the fresh election).
    private static void handleLeaderSilentInLed(LeaderElectionContext ctx,
                                                Led led,
                                                LeaderSilent event,
                                                TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        var currentLeader = led.leader();

        if (!event.silentLeader().equals(currentLeader)) {
            log.warn("Discarding STALE LeaderSilent({}) in Led({}) — leader already swapped",
                     event.silentLeader(),
                     currentLeader);

            return;
        }

        log.warn("Led({}): leader-acting lease expired — leader lost", currentLeader);
        loseLeader(ctx,
                   led,
                   Option.some(led.leader()),
                   tx);
    }

    /// The one #3092/#3426 I2 site: the leader the current state holds (`Led`'s leader, `Passive`'s observed leader;
    /// every other state holds none) must pass [#heldLeaderKept], otherwise a [LeaderOutOfView] is dispatched and the
    /// state loses it (`Led` through [#loseLeader], with the pre-vote asking first when enabled, #1748; `Passive` drops
    /// it). One rule covers the sites (C-RV-LE-1, amendment 2): a `Led` use reads the transport view, because it is
    /// failure detection (a leader that left the view is a dead or unreachable leader); admission and every `Passive`
    /// use read the applied voter roster, so a view write that lacks a roster member never drops a leader an observer
    /// holds. Local mode has no roster: both read the STORED view after the write, whether or not the event's own view
    /// applied: a stale event (#2971) writes nothing, so the view it checks is the newer one, and a view that
    /// `LeaderManager`'s local paths applied ahead of the dispatch (#3044) is checked here too. Runs after every view
    /// write ([#storeView], [#storeRemoval]), on a local `Led` entry and on every `Passive` entry; no other path holds
    /// the leader to a membership.
    /// `namedFailed` is the node a view-free removal named (#3044): SWIM evidence that it failed, so a held leader it
    /// names is lost even where the view (or the roster, or the storage) KEPT it, the one case a membership cannot
    /// express. A view write names none.
    private static void holdLeaderToView(LeaderElectionContext ctx, EpisodeHandle episode, Option<NodeId> namedFailed) {
        var state = ctx.current();

        heldLeader(state).filter(leader -> !heldLeaderKept(ctx, state, leader) || namedFailed.filter(leader::equals)
                                                                                             .isPresent())
                  .onPresent(leader -> episode.dispatch(new LeaderOutOfView(leader)));
    }

    /// The membership a held leader is kept by (C-RV-LE-1, amendment 2): `Led` reads the transport view
    /// ([#leaderInTransportView], failure detection), every other holder (`Passive`) the applied roster
    /// ([#leaderInRoster]).
    private static boolean heldLeaderKept(LeaderElectionContext ctx, LeaderElectionState state, NodeId leader) {
        return switch (state) {
            case Led _ -> leaderInTransportView(ctx, leader);
            default -> leaderInRoster(ctx, leader);
        };
    }

    /// The `Led` hold's predicate, named for what it is: failure detection (C-RV-LE-1, amendment 2). A follower's leader
    /// that left the transport's stored view is detected as gone, whatever the applied roster still lists; the roster
    /// is the committed authority for who MAY lead, the view is the evidence of who is ALIVE. Read by [#holdLeaderToView]'s
    /// `Led` arm only (the `Led` pre-vote suspicion and local entry read [#isInStoredView] directly, as before).
    private static boolean leaderInTransportView(LeaderElectionContext ctx, NodeId node) {
        return isInStoredView(ctx, node);
    }

    /// The one roster predicate of admitting or keeping a leader as an observer (C-RV-LE-1; #3092 I2): in cluster mode
    /// `node` is in the node's APPLIED voter roster (the committed authority `installVoters` records; before one is
    /// installed, the configured cluster, [LeaderElectionContext#isEligible]); in local mode there is no roster, so it
    /// is in the stored view ([#isInStoredView]). Read by the `Passive` arm of the hold [#heldLeaderKept] and `Passive`'s
    /// entry hold [#dropLeaderOutOfViewOnEntry]; no `Led` use reads it. The admission does not read it: in cluster mode
    /// the admission's roster check is the eligibility gate of [#observeCommittedLeader] (the same predicate), in local
    /// mode [#admittedToView] reads the stored view.
    private static boolean leaderInRoster(LeaderElectionContext ctx, NodeId node) {
        return ctx.isLocalMode()
               ? isInStoredView(ctx, node)
               : ctx.isEligible(node);
    }

    /// `node` is in the stored eligible view (the transport's view, filtered to the eligible nodes). Not a cluster-mode
    /// admission or `Passive` input (C-RV-LE-1): its readers are the failure-detection predicate
    /// [#leaderInTransportView], local mode's [#leaderInRoster] and `Passive` admission ([#admittedToView]), the pre-vote suspicion ([#isLeaderSuspected], liveness,
    /// not membership), local mode's election admission ([#adoptsInElection]) and `Led` entry
    /// ([#leftTheViewOnLocalEntry]), and warn-only log reads.
    private static boolean isInStoredView(LeaderElectionContext ctx, NodeId node) {
        return ctx.currentTopology()
                  .contains(node);
    }

    private static Option<NodeId> heldLeader(LeaderElectionState state) {
        return switch (state) {
            case Led led -> Option.some(led.leader());
            case Passive passive -> passive.ctx().storedLeader();
            default -> Option.none();
        };
    }

    /// I1 then I2 for a sequenced view event, in every state: store the event's view (dropped when stale), then hold
    /// the leader to its membership ([#heldLeaderKept]: `Led` the stored view, `Passive` the applied roster). Returns
    /// `true` iff the event's view was applied.
    ///
    /// ```tla LeaderAdmission:V_View
    /// \* storeView in every non-Passive state: I1 (applyTopology), then the I2 site: Led loses a leader outside its
    /// \* membership (leaderInTransportView: the stored view, failure detection, C-RV-LE-1 amendment 2) (loseLeader -> ReElecting, whose entry snapshots the baseline); no state but Led holds one.
    /// V_View(S, q) == /\ st \in {"dormant", "waiting", "electing", "led"}
    ///                 /\ "view" \in Env
    ///                 /\ Ev
    ///                 /\ SeqOk(q)
    ///                 /\ LET ap == Applies(S, q)
    ///                        v1 == IF ap THEN S ELSE view
    ///                        lose == st = "led" /\ LostInView(v1, leader, None)
    ///                    IN /\ view' = v1
    ///                       /\ vseq' = IF ap THEN q ELSE vseq
    ///                       /\ st' = IF lose THEN "electing" ELSE st
    ///                       /\ leader' = IF lose THEN None ELSE leader
    ///                       /\ base' = IF lose THEN obsSeq ELSE base
    ///                       /\ suspect' = IF ap THEN None ELSE suspect
    ///                 /\ cluster' = FALSE
    ///                 /\ hi' = HiNext(S, q)
    ///                 /\ removed' = RemovedNext(q)
    ///                 /\ named' = None
    ///                 /\ UNCHANGED <<roster, kv, pend, adSeq, lastAd, obsSeq, adm, taken>>
    /// ```
    private static boolean storeView(LeaderElectionContext ctx,
                                     EpisodeHandle episode,
                                     ClusterFsmEvent.TopologyChange event) {
        var applied = ctx.applyTopology(event);

        holdLeaderToView(ctx, episode, Option.none());

        return applied;
    }

    /// I2 for a view-free removal, in every state: remove the node (the storage keeps an absent node, self and the last
    /// node), then hold the leader to its membership ([#heldLeaderKept]) with the removed node named failed, so a held
    /// leader it names is lost whatever the storage kept. Returns `true` iff the node was removed.
    ///
    /// ```tla LeaderAdmission:V_Remove
    /// \* storeRemoval in every non-Passive state: remove the node (the storage keeps the last node), then the I2 site with
    /// \* the node named failed: Led loses a held leader that is absent or named, whatever the storage kept.
    /// V_Remove(n) == /\ st \in {"dormant", "waiting", "electing", "led"}
    ///                /\ "remove" \in Env
    ///                /\ Ev
    ///                /\ LET rm == Removes(n)
    ///                       v1 == IF rm THEN view \ {n} ELSE view
    ///                       lose == st = "led" /\ LostInView(v1, leader, n)
    ///                   IN /\ view' = v1
    ///                      /\ removed' = IF rm THEN removed \cup {n} ELSE removed
    ///                      /\ st' = IF lose THEN "electing" ELSE st
    ///                      /\ leader' = IF lose THEN None ELSE leader
    ///                      /\ base' = IF lose THEN obsSeq ELSE base
    ///                 /\ named' = n
    ///                 /\ cluster' = FALSE
    ///                 /\ UNCHANGED <<roster, vseq, kv, pend, adSeq, lastAd, obsSeq, adm, hi, suspect, taken>>
    /// ```
    private static boolean storeRemoval(LeaderElectionContext ctx, EpisodeHandle episode, PeerRemovedFromView event) {
        var removed = ctx.removeFromView(event.node());

        holdLeaderToView(ctx,
                         episode,
                         Option.some(event.node()));

        return removed;
    }

    /// The I2 site found this tenure's leader outside its membership ([#heldLeaderKept]), or named failed by a removal. Fenced by the carried leader, like
    /// [LeaderSilent]: a check made for an earlier tenure is discarded. No suspect (#2869): a leader absent from the
    /// view is already out of the transport topology (and a removal names it failed).
    private static void handleLeaderOutOfViewInLed(LeaderElectionContext ctx,
                                                   Led led,
                                                   LeaderOutOfView event,
                                                   TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        if (event.leader().equals(led.leader())) {
            loseLeader(ctx, led, Option.none(), tx);
        }
    }

    /// This follower lost its leader on its own evidence. With the pre-vote enabled it asks the electorate
    /// first and stays in `Led` (#1748); the pre-vote does not apply to a leader that is this node itself or
    /// no longer eligible (voted out — nothing for the electorate to vouch for), or when this node is the whole electorate (nobody to ask; the verdict would dispatch re-entrantly from inside this handler), and is absent in local mode.
    /// Without the pre-vote, `suspect` becomes the [`ReElecting`] suspect (#2869): the lease-trip path names the
    /// silent leader, which may still sit in the transport topology; the NodeGone path passes none.
    private static void loseLeader(LeaderElectionContext ctx,
                                   Led led,
                                   Option<NodeId> suspect,
                                   TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        ctx.preVote()
           .filter(_ -> !led.leader()
                            .equals(ctx.self())
                        && ctx.isEligible(led.leader())
                        && ctx.electorate()
                              .size() > 1)
           .onPresent(preVote -> suspectThrough(ctx, led, preVote, tx))
           .onEmpty(() -> tx.transitionTo(ctx.reElecting(suspect)));
    }

    /// The suspicion goes to the pre-vote with this `Led` entry's handle (#3846 A13): the pre-vote's timers and verdict go
    /// through it, so they take effect only while this entry is current. The handle is taken here, inside the dispatch
    /// frame of `tx`.
    private static void suspectThrough(LeaderElectionContext ctx,
                                       Led led,
                                       LeaderPreVote preVote,
                                       TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        var episode = ctx.handlerEpisode(tx);

        tx.handle(() -> preVote.suspect(led.leader(), episode));
    }

    /// The pre-vote's round timer fired (A13, #3846): the step runs only while the `Led` entry that suspected is current.
    private static void handlePreVoteRoundDue(LeaderElectionContext ctx,
                                              PreVoteRoundDue event,
                                              TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        tx.handle(() -> ctx.preVote()
                           .onPresent(preVote -> preVote.onRoundTimeout(event.leader(),
                                                                        event.round())));
    }

    /// The pre-vote's retry timer fired (A13, #3846): the step runs only while the `Led` entry that suspected is current.
    private static void handlePreVoteRetryDue(LeaderElectionContext ctx,
                                              PreVoteRetryDue event,
                                              TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        tx.handle(() -> ctx.preVote()
                           .onPresent(preVote -> preVote.onRetry(event.leader(),
                                                                 event.round())));
    }

    /// A majority of the electorate doubts the leader. Honoured only for the tenure it was asked about and
    /// only while the follower still suspects that leader on its own evidence (the leader may have come back
    /// while the round ran).
    private static void handleLeaderDoubtConfirmedInLed(LeaderElectionContext ctx,
                                                        Led led,
                                                        LeaderDoubtConfirmed event,
                                                        TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        if (!event.leader().equals(led.leader()) || !led.isLeaderSuspected()) {
            log.info("Led({}): discarding leader-doubt verdict for {} — tenure changed or the leader is back",
                     led.leader(),
                     event.leader());

            return;
        }

        log.warn("Led({}): a majority of the electorate doubts the leader — transitioning to ReElecting", led.leader());
        tx.transitionTo(ctx.reElecting(Option.some(led.leader())));
    }

    /// A committed leader while `Led` holds one: an idempotent replay, a fenced stale commit, or a swap.
    ///
    /// ```tla LeaderAdmission:V_PushLed
    /// \* Led: a commit of another leader is a swap iff its sequence advances past the adopted one (FIX 2, so an older
    /// \* one is fenced); adopted when absent from the view (FIX 1), so no view checked it yet. The swap records its
    /// \* sequence through recordAdoptedSequence with "adseq" (#3588 finding A); rc6 set the commit's own sequence. The arm
    /// \* observes the carried sequence first (#3846 S9: max-merge, so PushStep's obsSeq' already covers it) and the idempotent
    /// \* replay return comes after that observation.
    /// V_PushLed(r) == /\ st = "led"
    ///                 /\ PushStep(r)
    ///                 /\ IF r[1] # leader /\ r[2] > adSeq
    ///                    THEN /\ leader' = r[1] /\ lastAd' = r[1] /\ cluster' = TRUE /\ taken' = Max(taken, r[2])
    ///                         /\ adSeq' = IF Fix("adseq") THEN RecordAd(r[2], obsSeq') ELSE r[2]
    ///                    ELSE UNCHANGED <<leader, lastAd, adSeq, cluster, taken>>
    ///                 /\ UNCHANGED <<roster, st, view, vseq, kv, base, adm, env, hi, removed, suspect>>
    /// ```
    private static void handleLeaderCommittedInLed(LeaderElectionContext ctx,
                                                   NodeId currentLeader,
                                                   LeaderCommitted event,
                                                   TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        observeCarriedSequence(ctx, event);
        if (event.leader().equals(currentLeader)) {
            // Idempotent replay — no transition.
            return;
        }
        // FIX 2 (seq fence, crossed-pointer amplifier): a leader SWAP in Led is applied only when
        // the incoming commit's sequence STRICTLY POSTDATES the sequence of the leader currently
        // adopted. Without the fence a LATER-arriving but LOWER-sequence LeaderCommitted (e.g.
        // node-2 commits seq3 but a straggling seq2 commit lands afterwards) would overwrite the
        // newer leader and amplify a crossed-pointer wedge. A non-positive incoming sequence
        // (a sequence-less commit: local mode, the sequence-less push, a held-leader re-adoption) bypasses the fence —
        // those paths carry no sequence and must stay adoptable as before.
        if (!isAdvancingCommit(ctx, event)) {
            log.warn("Discarding STALE LeaderCommitted({}, seq={}) in Led({}) — incoming sequence "
                    + "<= adopted sequence {} (crossed-pointer fence, FIX 2)",
                     event.leader(),
                     event.viewSequence(),
                     currentLeader,
                     ctx.adoptedViewSequence());

            return;
        }
        // FIX 1: a committed leader-SWAP is adopted unconditionally w.r.t. transport — transport
        // presence must not veto a consensus decision. WARN when the new leader is not yet in the
        // transport view for diagnosability; SWIM/FSM death drives correction if it is genuinely gone.
        if (!isInStoredView(ctx, event.leader())) {
            log.warn("Adopting leader-swap LeaderCommitted({}) in Led({}) — new leader NOT YET in "
                    + "transport topology {} (consensus decision overrides observed state, FIX 1)",
                     event.leader(),
                     currentLeader,
                     ctx.currentTopology());
        }
        // Valid leader swap (different committed leader, advancing sequence) — record the adopted
        // sequence (fence reference for the NEXT swap) and transition to a new Led instance. This
        // covers local-mode topology-driven re-election and consensus re-elections that commit
        // directly without passing through ReElecting. The sequence is recorded by the one rule every adoption takes
        // (#3588 finding A): a sequence-less swap keeps the fence where it was instead of resetting it to NO_SEQUENCE.
        recordAdoptedSequence(ctx, event);
        tx.transitionTo(Led.fresh(ctx, event.leader()));
    }

    /// S9 (#3846 L3b2): the view sequence a PUSHED [LeaderCommitted] carries is observed by the arm that handles it, as the
    /// first thing the arm does (a KV pull's record is not observed: model `E_Pull`), so every decision of the arm (the election's `committedViewSequence() > entryBaseline`, the
    /// adoption record) reads the baseline that includes this commit. Max-merge ([LeaderElectionContext#observeViewSequence]),
    /// so a replay or an older sequence changes nothing; a leader that is not eligible is not observed, as the push
    /// boundary has always done. A sequence-less commit ([LeaderCommitted#NO_SEQUENCE]) observes nothing.
    private static void observeCarriedSequence(LeaderElectionContext ctx, LeaderCommitted event) {
        if (ctx.isEligible(event.leader())) {
            ctx.observeViewSequence(event.viewSequence());
        }
    }

    /// The push arm of `QuorumWaiting` / `AwaitingKvSync`: the pushed commit is observed, then adopted. The KV pull of the same
    /// states adopts through [#adoptLeaderUnconditionally] alone and observes nothing (model: `E_Pull` leaves `obsSeq`).
    private static void adoptPushedLeader(LeaderElectionContext ctx,
                                          LeaderCommitted event,
                                          String stateLabel,
                                          TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        observeCarriedSequence(ctx, event);
        adoptLeaderUnconditionally(ctx, event, stateLabel, tx);
    }

    /// The push arm of `Passive`: the pushed commit is observed, then admitted. The passive KV pull admits through
    /// [#observeCommittedLeader] alone and observes nothing (model: `E_Pull` leaves `obsSeq`).
    private static void observePushedLeader(LeaderElectionContext ctx, LeaderCommitted committed) {
        observeCarriedSequence(ctx, committed);
        observeCommittedLeader(ctx, committed);
    }

    /// `QuorumLost` adopts nothing, but a commit still advances the observed baseline (S9): the push boundary observed it
    /// in every state, and `Passive` / the electing states read the baseline after quorum returns.
    private static void rejectStaleCommit(LeaderElectionContext ctx, LeaderCommitted event) {
        observeCarriedSequence(ctx, event);
        log.warn("Rejecting stale LeaderCommitted({}) in QuorumLost", event.leader());
    }

    /// Sequence fence for a leader SWAP in [`Led`] (FIX 2). A commit ADVANCES iff it carries a
    /// sequence strictly greater than the sequence of the currently-adopted leader. A non-positive
    /// incoming sequence ([`LeaderCommitted#NO_SEQUENCE`]) marks a legacy sequence-less commit
    /// (local mode, the sequence-less push, a held-leader re-adoption); those bypass the fence so the prior unfenced behaviour is
    /// preserved on the paths that never carried a sequence.
    private static boolean isAdvancingCommit(LeaderElectionContext ctx, LeaderCommitted event) {
        return event.viewSequence() <= LeaderCommitted.NO_SEQUENCE || event.viewSequence() > ctx.adoptedViewSequence();
    }

    /// Data-carrying state. Same lifecycle as [`Electing`]: holds the eagerly-scheduled first-tick
    /// `ScheduledFuture`, a slot for the in-flight proposal-timeout dispatcher, AND the
    /// independent peer-observation timer (see [`Electing`] for the rationale — symmetric fix
    /// applies here so a re-election proposal in flight cannot blind the FSM to a peer-committed
    /// leader). All three futures are cancelled in `onExit` / `onCasLost`.
    ///
    /// `suspect` (#2869) is the leader this node doubted when it decided to re-elect (lease trip or a
    /// majority-confirmed pre-vote doubt). It lives for this instance only — the next entry starts from
    /// whatever its own trigger names — and only steers candidate selection and the staircase rank:
    /// a commit naming the suspect is still adopted, because rejecting a consensus decision would split views.
    @Contract
    record ReElecting(LeaderElectionContext ctx,
                      long entryBaseline,
                      Option<NodeId> suspect,
                      AtomicReference<ScheduledFuture<?>> tickFuture,
                      AtomicReference<ScheduledFuture<?>> proposalTimeoutFuture,
                      AtomicReference<ScheduledFuture<?>> observationFuture) implements LeaderElectionState {
        public static ReElecting fresh(LeaderElectionContext ctx) {
            return fresh(ctx, Option.none());
        }

        public static ReElecting fresh(LeaderElectionContext ctx, Option<NodeId> suspect) {
            // FIX-1 refinement (see Electing.fresh): snapshot the committed-viewSequence baseline at
            // the decision-to-re-elect. The killed leader's stale commit (seq ≤ baseline) is fenced
            // out of adoption; only a fresh post-death commit (> baseline) is adopted.
            // R6: ReElecting uses the same rank-staircase first-tick delay as Electing. Without
            // this the prior path scheduled the first tick at `proposalRetryDelay` (~500ms) on
            // every node — i.e. classic thundering herd on leader loss, every surviving peer
            // proposing in parallel. Staircase pacing means the lowest-rank survivor proposes
            // first; higher ranks observe its commit via the independent peer-observation timer
            // (or the KV pull on entry) and abandon their pending tick before it fires. Retries
            // after a failed proposal continue to use `proposalRetryDelay` via the existing
            // `rescheduleTick` path — the staircase only governs the FIRST tick after
            // entry to the state, which is exactly when herding would otherwise occur.
            return new ReElecting(ctx,
                                  ctx.committedViewSequence(),
                                  suspect,
                                  new AtomicReference<>(),
                                  new AtomicReference<>(),
                                  new AtomicReference<>());
        }

        /// As [Electing#onEntered]: the timers are armed by the entry hook, through this entry's own handle.
        @Override
        public void onEntered(EpisodeHandle episode) {
            tickFuture.set(scheduleStaircaseFirstTick(ctx, episode, "ReElecting", suspect));
            observationFuture.set(episode.scheduleAtFixedRate(new ObservationDue(), ctx.peerObservationInterval()));
            ctx.clearProposalInFlight();
            ctx.resetStuckElectionCount();
            clearLeaderAndNotify(ctx);
            followUpKvLeader(ctx, episode, entryBaseline);
        }

        @Override
        public void onExit() {
            cancelFuture(tickFuture);
            cancelFuture(proposalTimeoutFuture);
            cancelFuture(observationFuture);
            ctx.clearProposalInFlight();
            ctx.resetElectionRetryCount();
        }

        @Override
        public void onCasLost() {
            cancelFuture(tickFuture);
            cancelFuture(proposalTimeoutFuture);
            cancelFuture(observationFuture);
        }

        @Override
        public void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
            var episode = ctx.handlerEpisode(tx);

            switch (event) {
                case LeaderElectionEvents.PassiveDirectory directory -> tx.transitionTo(new Passive(ctx,
                                                                                                    directory.members()));
                case ElectionTick _ -> tx.handle(() -> adoptOrPropose(ctx, episode, this, entryBaseline));
                case ObservationDue _ -> tx.handle(() -> adoptElectionCommitFromKv(ctx, episode, entryBaseline));
                case ProposalSettled ps -> tx.handle(() -> handleProposalSettled(ctx, episode, this, ps));
                case LeaderCommitted lc -> adoptLeaderIfPostElectionCommit(ctx, lc, entryBaseline, "ReElecting", tx);
                case ClusterFsmEvent.QuorumDisappeared _ -> tx.transitionTo(ctx.quorumLost());
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped());
                case ClusterFsmEvent.NodeAdded na -> handleTopologyChange(ctx, episode, this, na);
                case ClusterFsmEvent.NodeGone ng -> handleTopologyChange(ctx, episode, this, ng);
                case PeerRemovedFromView removed -> handleRemoval(ctx, episode, this, removed);
                default -> tx.ignore();
            }
        }
    }

    @Contract
    record QuorumLost(LeaderElectionContext ctx) implements LeaderElectionState {
        @Override
        public void onEntry() {
            clearLeaderAndNotify(ctx);
            ctx.clearProposalInFlight();
            log.warn("Entering QuorumLost — leader invalidated, waiting for quorum to re-establish");
        }

        @Override
        public void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
            var episode = ctx.handlerEpisode(tx);

            switch (event) {
                case LeaderElectionEvents.PassiveDirectory directory -> tx.transitionTo(new Passive(ctx,
                                                                                                    directory.members()));
                // QuorumEstablished after a transient quorum loss re-enters the AwaitingKvSync
                // gate. We skip the intermediate QuorumWaiting consensus-readiness re-check
                // because consensus was already active before the quorum dropped, and remains
                // active here (QuorumLost is a topology-only state). The KvSync grace window
                // still absorbs leader-commit propagation across the surviving peers, mirroring
                // the cold-boot fix.
                case ClusterFsmEvent.QuorumEstablished _ -> tx.transitionTo(ctx.awaitingKvSync());
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped());
                // ConsensusReady arriving in QuorumLost is acknowledged but causes no
                // transition — consensus-readiness will be re-queried via
                // `ctx.consensusReadySupplier()` on next entry to QuorumWaiting (after
                // QuorumEstablished re-establishes quorum).
                case ConsensusReady _ -> tx.handle(NO_ACTION_DORMANT);
                case ClusterFsmEvent.NodeAdded na -> storeView(ctx, episode, na);
                case ClusterFsmEvent.NodeGone ng -> storeView(ctx, episode, ng);
                case PeerRemovedFromView removed -> storeRemoval(ctx, episode, removed);
                case LeaderCommitted lc -> rejectStaleCommit(ctx, lc);
                default -> tx.ignore();
            }
        }
    }

    @Contract
    record Stopped(LeaderElectionContext ctx) implements LeaderElectionState {
        @Override
        public void onEntry() {
            clearLeaderAndNotify(ctx);
            ctx.clearProposalInFlight();
            log.info("Entering Stopped");
        }

        @Override
        public void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
            var episode = ctx.handlerEpisode(tx);
            // Terminal: no transition. A view is still stored (#3092 I1, the same in local and cluster mode).
            switch (event) {
                case ClusterFsmEvent.NodeAdded na -> tx.handle(() -> storeView(ctx, episode, na));
                case ClusterFsmEvent.NodeGone ng -> tx.handle(() -> storeView(ctx, episode, ng));
                case PeerRemovedFromView removed -> tx.handle(() -> storeRemoval(ctx, episode, removed));
                default -> tx.ignore();
            }
        }
    }

    /// A worker observes committed leadership without entering any core election or quorum state.
    @Contract
    record Passive(LeaderElectionContext ctx, java.util.List<NodeId> members) implements LeaderElectionState {
        /// Installs the applied roster and pulls the committed leader through the one admission (#3414).
        ///
        /// ```tla LeaderAdmission:P_Enter
        /// \* PassiveDirectory: Dormant -> Passive, and with "demote" every voting state -> Passive (the arms in
        /// \* QuorumWaiting, AwaitingKvSync, Electing, Led and ReElecting); the entry installs the directory's members as
        /// \* the applied roster R (installVoters) before anything reads a membership. The context's leader, adopted
        /// \* sequence and last adopted leader carry over (Led.onExit does not clear them). With the fix "entryhold"
        /// \* (#3581, dropLeaderOutOfViewOnEntry) the entry holds the inherited leader to R first; then it pulls the
        /// \* committed LeaderKey through the one admission over R (#3414), and a refused pull keeps what the hold left.
        /// Enter(R) == /\ roster' = R
        ///             /\ st' = "passive"
        ///             /\ IF Fix("entrypull") /\ kv # NoRec /\ AdmitsIn(R, kv, "pull", view)
        ///                THEN AdoptP(kv) /\ suspect' = IF kv[2] > adSeq THEN None ELSE suspect
        ///                ELSE /\ leader' = IF Fix("entryhold") /\ LostIn(R, view, leader, None) THEN None ELSE leader
        ///                     /\ UNCHANGED <<adSeq, lastAd, suspect, taken>>
        ///             /\ named' = None
        ///             /\ cluster' = FALSE
        ///             /\ UNCHANGED <<view, vseq, kv, pend, obsSeq, base, adm, hi, removed>>
        /// P_Enter(R) == /\ \/ st = "dormant"
        ///                  \/ st \in {"waiting", "electing", "led"} /\ "demote" \in Env
        ///               /\ Enter(R)
        ///               /\ UNCHANGED env
        /// ```
        @Override
        public void onEntry() {
            ctx.installVoters(members);
            // #3581 I2 at every entry, whatever the predecessor: the stored leader handed over (a voting state's, which
            // FIX 1 may hold out of the roster; or one the entered members make ineligible) is held to the applied
            // roster this entry just installed and its loss announced, BEFORE the pull, so no later clear undoes the
            // pull. The hook does not
            // dispatch (`FsmState`, #3587) and needs no follow-up: the drop is a direct write of this entry, exactly
            // `Passive`'s `LeaderOutOfView` arm, and it must precede the pull below, which a follow-up (delivered after
            // this hook) would not.
            dropLeaderOutOfViewOnEntry(ctx);
            // #3414: Passive can be entered after the committed leader's notification passed (Dormant drops it), so the
            // entry reads the committed leader key, as the other entry states do.
            observeCommittedLeaderFromKv(ctx);
        }

        /// The worker's arms: a committed leader through the one admission, sequenced views re-pull, a removal does not.
        ///
        /// ```tla LeaderAdmission:P_Remove
        /// \* Passive's view-free removal arm of handleInState: storeRemoval (the held leader is lost if absent or named failed), and with the
        /// \* fix "removalnopull" no re-pull (5f412d7cdb); without it the pull ran after the removal.
        /// P_Remove(n) == /\ st = "passive"
        ///                /\ "remove" \in Env
        ///                /\ Ev
        ///                /\ LET rm == Removes(n)
        ///                       v1 == IF rm THEN view \ {n} ELSE view
        ///                   IN /\ view' = v1
        ///                      /\ removed' = IF rm THEN removed \cup {n} ELSE removed
        ///                      /\ IF ~Fix("removalnopull") /\ kv # NoRec /\ Admits(kv, "pull", v1)
        ///                         THEN /\ AdoptP(kv)
        ///                              /\ suspect' = IF kv[2] > adSeq THEN None ELSE IF leader = n THEN n ELSE suspect
        ///                         ELSE /\ leader' = IF Lost(v1, leader, n) THEN None ELSE leader
        ///                              /\ UNCHANGED <<adSeq, lastAd, taken>>
        ///                              /\ suspect' = IF leader = n THEN n ELSE suspect
        ///                /\ named' = n
        ///                /\ UNCHANGED <<roster, st, vseq, kv, pend, obsSeq, base, adm, hi, cluster>>
        /// ```
        ///
        /// ```tla LeaderAdmission:P_Reenter
        /// \* PassiveDirectory reaching a Passive worker (the arm above): a new Passive is entered, whose entry installs the
        /// \* directory's members as the applied roster, holds the leader to it and pulls through it, as P_Enter does.
        /// P_Reenter(R) == /\ st = "passive"
        ///                 /\ "roster" \in Env
        ///                 /\ Ev
        ///                 /\ Enter(R)
        /// ```
        ///
        /// ```tla LeaderAdmission:P_Readmit
        /// \* VoterReadmitted arm of handleInState (LeaderManager.applyVoterConfiguration: the voter configuration holds this node again):
        /// \* Passive -> QuorumWaiting. The context's leader, adopted sequence and last adopted leader carry over; the
        /// \* passive pull may have adopted a sequence above the observed one, so the waiting state's next adoption is
        /// \* where #3588 finding A lived.
        /// P_Readmit == /\ st = "passive"
        ///              /\ "readmit" \in Env
        ///              /\ st' = "waiting"
        ///              /\ named' = None
        ///              /\ UNCHANGED <<roster, leader, view, vseq, kv, pend, adSeq, lastAd, obsSeq, base, adm, env, hi, removed,
        ///                             suspect, cluster, taken>>
        /// ```
        @Override
        public void handleInState(ClusterFsmEvent event, TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
            var episode = ctx.handlerEpisode(tx);

            switch (event) {
                case LeaderElectionEvents.PassiveDirectory directory -> tx.transitionTo(new Passive(ctx,
                                                                                                    directory.members()));
                case LeaderElectionEvents.VoterReadmitted _ -> tx.transitionTo(ctx.quorumWaiting());
                case LeaderCommitted committed -> tx.handle(() -> observePushedLeader(ctx, committed));
                case LeaderOutOfView out -> tx.handle(() -> dropObservedLeader(ctx, out));
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped());
                // #3092 I1: a readmitted worker elects from the view the transport last applied, not a replaced one.
                case ClusterFsmEvent.NodeAdded na -> tx.handle(() -> storePassiveView(ctx, episode, na));
                case ClusterFsmEvent.NodeGone ng -> tx.handle(() -> storePassiveView(ctx, episode, ng));
                // No re-pull after a view-free removal: it admits nothing the roster refused before it, and a re-pull
                // would re-admit the held leader it named failed, which the roster still holds (I2's second half,
                // [#holdLeaderToView]).
                case PeerRemovedFromView removed -> tx.handle(() -> storeRemoval(ctx, episode, removed));
                default -> tx.ignore();
            }
        }
    }

    /// `Passive`'s sequenced view write (#3581): I1 then I2 as in every state ([#storeView]), then the pull re-runs, so
    /// the committed leader is admitted again on the view write that follows a removal that named it failed.
    ///
    /// ```tla LeaderAdmission:P_View
    /// \* Passive's sequenced view write (#3581): storeView (I1, then the I2 site drops a held leader outside the applied roster;
    /// \* dispatch is synchronous, so the drop lands first), then with the fix "repull" the pull through the one admission.
    /// \* The arm re-pulls on every NodeAdded / NodeGone, applied or stale.
    /// P_View(S, q) == /\ st = "passive"
    ///                 /\ "view" \in Env
    ///                 /\ Ev
    ///                 /\ SeqOk(q)
    ///                 /\ LET ap == Applies(S, q)
    ///                        v1 == IF ap THEN S ELSE view
    ///                    IN /\ view' = v1
    ///                       /\ vseq' = IF ap THEN q ELSE vseq
    ///                       /\ IF Fix("repull") /\ kv # NoRec /\ Admits(kv, "pull", v1)
    ///                          THEN /\ AdoptP(kv)
    ///                               /\ suspect' = IF ap \/ kv[2] > adSeq THEN None ELSE suspect
    ///                          ELSE /\ leader' = IF Lost(v1, leader, None) THEN None ELSE leader
    ///                               /\ UNCHANGED <<adSeq, lastAd, taken>>
    ///                               /\ suspect' = IF ap THEN None ELSE suspect
    ///                 /\ hi' = HiNext(S, q)
    ///                 /\ removed' = RemovedNext(q)
    ///                 /\ named' = None
    ///                 /\ UNCHANGED <<roster, st, kv, pend, obsSeq, base, adm, cluster>>
    /// ```
    private static void storePassiveView(LeaderElectionContext ctx,
                                         EpisodeHandle episode,
                                         ClusterFsmEvent.TopologyChange event) {
        storeView(ctx, episode, event);
        observeCommittedLeaderFromKv(ctx);
    }

    /// Passive's one admission (#3581), for the commit `LeaderManager` pushes and the record the entry pulls alike: the
    /// leader is in the applied roster and not this node, the sequence is a real commit not older than the adopted one
    /// (an equal one only for the leader adopted at it, [#isOlderThanAdopted]), and, in local mode only, the leader is in
    /// the stored view ([#admittedToView]). ENFORCER of the cluster-mode roster membership (C-RV-LE-1, amendment 3): the
    /// `!ctx.isEligible(...)` conjunct below, the ONE check, reading the applied roster; the push and the pull (which
    /// reads the record unfiltered, [LeaderElectionContext#committedLeaderFromKv]) both pass it and nothing else decides
    /// it (`LeaderManager`'s push gates are the transport boundary every state shares).
    ///
    /// ```tla LeaderAdmission:P_Check
    /// \* Without "serial" (the code before #3605, #3587): the gate reads the applied roster, then the
    /// \* writes follow; a PassiveDirectory entry on another thread (Fsm.dispatch ran on the caller thread) may install
    /// \* another roster in between.
    /// P_Check(r) == /\ ~Fix("serial")
    ///               /\ st = "passive"
    ///               /\ adm = NoRec
    ///               /\ PushStep(r)
    ///               /\ adm' = IF Admits(r, "push", view) THEN r ELSE NoRec
    ///               /\ UNCHANGED <<roster, st, leader, view, vseq, kv, adSeq, lastAd, base, env, hi, removed, suspect, cluster,
    ///                              taken>>
    /// ```
    ///
    /// ```tla LeaderAdmission:P_Write
    /// \* The admitted push's writes, with no re-read of the view.
    /// P_Write == /\ adm # NoRec
    ///            /\ AdoptP(adm)
    ///            /\ suspect' = IF adm[2] > adSeq THEN None ELSE suspect
    ///            /\ adm' = NoRec
    ///            /\ named' = None
    ///            /\ UNCHANGED <<roster, st, view, vseq, kv, pend, obsSeq, base, env, hi, removed, cluster>>
    /// ```
    private static void observeCommittedLeader(LeaderElectionContext ctx, LeaderCommitted committed) {
        if (!ctx.isEligible(committed.leader()) || committed.leader().equals(ctx.self()) || committed.viewSequence() <= LeaderCommitted.NO_SEQUENCE || isOlderThanAdopted(ctx,
                                                                                                                                                                          committed)) {
            return;
        }

        if (!admittedToView(ctx, committed, "Passive")) {
            return;
        }

        ctx.setAdoptedViewSequence(committed.viewSequence());
        ctx.setCurrentLeader(Option.some(committed.leader()));
        notifyLeaderChange(ctx);
    }

    /// `Passive.onEntry`'s I2 check (#3587): the predicate of [#holdLeaderToView] with no named node, applied without an
    /// event: the stored leader absent from the applied roster (the one this entry just installed) is dropped and its
    /// loss announced ([#dropObservedLeader]).
    private static void dropLeaderOutOfViewOnEntry(LeaderElectionContext ctx) {
        ctx.storedLeader().filter(leader -> !leaderInRoster(ctx, leader)).onPresent(_ -> clearLeaderAndNotify(ctx));
    }

    /// `Passive` side of the I2 site: the observed leader the site found outside its membership is dropped
    /// (F-a4), unless a newer commit replaced it meanwhile.
    private static void dropObservedLeader(LeaderElectionContext ctx, LeaderOutOfView event) {
        ctx.storedLeader().filter(event.leader()::equals).onPresent(_ -> clearLeaderAndNotify(ctx));
    }

    /// Passive's pull of the committed `LeaderKey` (#3414), the counterpart of [#adoptLeaderFromKvIfPresent] for a
    /// state that observes leadership instead of transitioning on it. It adopts exactly the committed record, the
    /// leader AND its own `viewSequence` (#3581), through [#observeCommittedLeader], the one admission the push takes:
    /// the pull is the push of the record the KV-Store holds. Run on every entry and after every sequenced view write,
    /// it adopts and announces nothing new on a repeat, never resurrects a leader the I2 site dropped while the view
    /// still lacks it, and admits the committed leader on the view write that brings it into view.
    private static void observeCommittedLeaderFromKv(LeaderElectionContext ctx) {
        ctx.committedLeaderFromKv().onPresent(committed -> observeCommittedLeader(ctx, committed));
    }

    // --- Shared action helpers ---
    /// Adopt a COMMITTED leader unconditionally (FIX 1, B5-facet-2 600s wedge). A committed
    /// `LeaderKey` is a consensus-validated DECISION; the transport-fed `ctx.currentTopology()`
    /// is OBSERVED state and must NOT veto it. Used by states that have NOT decided to elect
    /// (`QuorumWaiting`, `AwaitingKvSync`, and the `Led` leader-swap) — there, a committed leader
    /// is plain truth and is adopted as-is (this preserves the stuck-joiner fix: a joiner adopts
    /// in `AwaitingKvSync` before ever reaching `Electing`). A transport-absent adoption logs WARN.
    /// Unconditional w.r.t. transport, not w.r.t. sequence: a commit older than the adopted leader is skipped
    /// ([#skippedAsOlderThanAdopted], #3588 finding A).
    ///
    /// ```tla LeaderAdmission:V_PushWaiting
    /// \* QuorumWaiting / AwaitingKvSync: a committed leader is adopted unconditionally w.r.t. the view (FIX 1), present
    /// \* in it or not; with "adseq" a push older than the adopted leader is skipped (skippedAsOlderThanAdopted: after a
    /// \* readmission, a queued push older than the leader the passive pull adopted, #3588 finding A), and
    /// \* recordAdoptedSequence records the sequence.
    /// V_PushWaiting(r) == /\ st = "waiting"
    ///                     /\ PushStep(r)
    ///                     /\ IF VotingSkips(r)
    ///                        THEN UNCHANGED <<st, leader, lastAd, adSeq, cluster, taken>>
    ///                        ELSE /\ st' = "led"
    ///                             /\ leader' = r[1]
    ///                             /\ lastAd' = r[1]
    ///                             /\ adSeq' = RecordAd(r[2], obsSeq')
    ///                             /\ cluster' = TRUE
    ///                             /\ taken' = Max(taken, r[2])
    ///                     /\ UNCHANGED <<roster, view, vseq, kv, base, adm, env, hi, removed, suspect>>
    /// ```
    private static void adoptLeaderUnconditionally(LeaderElectionContext ctx,
                                                   LeaderCommitted event,
                                                   String stateLabel,
                                                   TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        if (skippedAsOlderThanAdopted(ctx, event, stateLabel)) {
            return;
        }

        if (!isInStoredView(ctx, event.leader())) {
            log.warn("Adopting committed LeaderCommitted({}) NOT YET in transport topology {} — "
                    + "consensus decision overrides observed transport state (FIX 1); SWIM/FSM "
                    + "death will drive re-election if the leader is genuinely gone",
                     event.leader(),
                     ctx.currentTopology());
        }

        recordAdoptedSequence(ctx, event);
        tx.transitionTo(Led.fresh(ctx, event.leader()));
    }

    /// Adoption WITHIN an election (`Electing` / `ReElecting`), gated by SEQUENCE (FIX-1
    /// refinement). A node that decided to elect must NOT adopt the commit it was already electing
    /// AWAY from — the killed leader's stale `LeaderKey` (still at its old `viewSequence` N, ≤ the
    /// `entryBaseline` snapshotted on entry) would otherwise resurrect the corpse and wedge
    /// re-election. Only a commit that POSTDATES the decision to elect
    /// (`committedViewSequence() > entryBaseline` — a fresh N+1 from this node's own proposal or a
    /// peer's) is adopted; everyone electing off the same baseline adopts the same winner, so there
    /// is no ping-pong. A stale adoption is skipped at INFO with both sequences. NOTE: gating is on
    /// the OBSERVED committed sequence, not transport/membership — the dead leader stays a
    /// legitimate proposal candidate concern of the live topology view (selection), never of
    /// adoption here.
    ///
    /// ```tla LeaderAdmission:V_PushElecting
    /// \* Electing / ReElecting in cluster mode: adopted (FIX 1, no view test) iff adoptsInElection holds (#3846 C1): the
    /// \* observed committed sequence postdates the entry baseline and, with "adseq", the commit is not older than the
    /// \* adopted leader (isOlderThanAdopted); a pre-election or older commit is skipped. recordAdoptedSequence records the
    /// \* sequence. The one predicate is also the filter of the KV pull (electionCommitToAdopt, E_Pull). The arm observes the
    /// \* carried sequence BEFORE adoptsInElection decides (#3846 S9: PushStep's obsSeq' in the same step); the pull observes nothing.
    /// V_PushElecting(r) == /\ st = "electing"
    ///                      /\ PushStep(r)
    ///                      /\ IF obsSeq' > base /\ ~VotingSkips(r)
    ///                         THEN /\ st' = "led" /\ leader' = r[1] /\ lastAd' = r[1] /\ adSeq' = RecordAd(r[2], obsSeq')
    ///                              /\ cluster' = TRUE /\ taken' = Max(taken, r[2])
    ///                         ELSE UNCHANGED <<st, leader, lastAd, adSeq, cluster, taken>>
    ///                      /\ UNCHANGED <<roster, view, vseq, kv, base, adm, env, hi, removed, suspect>>
    /// ```
    private static void adoptLeaderIfPostElectionCommit(LeaderElectionContext ctx,
                                                        LeaderCommitted event,
                                                        long entryBaseline,
                                                        String stateLabel,
                                                        TransitionRequest<LeaderElectionState, ClusterFsmEvent> tx) {
        observeCarriedSequence(ctx, event);
        if (!adoptsInElection(ctx, event, entryBaseline)) {
            logElectionSkip(ctx, event, entryBaseline, stateLabel);

            return;
        }

        logElectionAdoption(ctx, event, entryBaseline, stateLabel);
        recordAdoptedSequence(ctx, event);
        tx.transitionTo(Led.fresh(ctx, event.leader()));
    }

    /// The one admission predicate of an election (#3846 C1), pure: what `Electing` / `ReElecting` adopts, decided
    /// here and nowhere else. The step ([#adoptLeaderIfPostElectionCommit]) and the KV pull
    /// ([#electionCommitToAdopt]) both decide by it, so a pull never dispatches what the step would refuse.
    /// Cluster mode: the observed committed sequence postdates the entry baseline and the commit is not older than the
    /// adopted leader ([#isOlderThanAdopted]). Local mode (#3092 I3): local mode never advances the committed sequence,
    /// so the sequence gate would skip every local commit and leave an electing node leaderless; a local commit is
    /// adopted iff its leader is in the applied eligible view (I2's admission half, [#isInStoredView]; the post-change
    /// half is [#holdLeaderToView]): without it a KV-pull commit of the evicted leader's stale `LeaderKey` would be
    /// admitted, dropped on `Led` entry and re-pulled by `ReElecting`'s entry, recursing on the dispatching thread.
    private static boolean adoptsInElection(LeaderElectionContext ctx, LeaderCommitted event, long entryBaseline) {
        return ctx.isLocalMode()
               ? isInStoredView(ctx, event.leader())
               : ctx.committedViewSequence() > entryBaseline && !isOlderThanAdopted(ctx, event);
    }

    /// The skip log of [#adoptLeaderIfPostElectionCommit]: names which half of [#adoptsInElection] refused.
    private static void logElectionSkip(LeaderElectionContext ctx,
                                        LeaderCommitted event,
                                        long entryBaseline,
                                        String stateLabel) {
        if (ctx.isLocalMode()) {
            logAbsentFromView(ctx, event, stateLabel);

            return;
        }

        if (ctx.committedViewSequence() <= entryBaseline) {
            log.info("{}: skipping STALE LeaderCommitted({}) — committed viewSequence {} <= election "
                    + "entryBaseline {} (pre-election commit; awaiting a fresh post-election commit)",
                     stateLabel,
                     event.leader(),
                     ctx.committedViewSequence(),
                     entryBaseline);

            return;
        }

        logOlderThanAdopted(ctx, event, stateLabel);
    }

    private static void logElectionAdoption(LeaderElectionContext ctx,
                                            LeaderCommitted event,
                                            long entryBaseline,
                                            String stateLabel) {
        if (ctx.isLocalMode()) {
            log.info("{}: adopting local-mode LeaderCommitted({}) — no commit sequence exists in local mode",
                     stateLabel,
                     event.leader());

            return;
        }

        log.info("{}: adopting post-election LeaderCommitted({}) — committed viewSequence {} > " + "entryBaseline {}",
                 stateLabel,
                 event.leader(),
                 ctx.committedViewSequence(),
                 entryBaseline);
    }

    /// I2's admission half in LOCAL mode, the one view test a local `Passive` observation passes after the eligibility
    /// gate of [#observeCommittedLeader] ([#adoptsInElection] is an electing node's local half): a local leader outside
    /// the stored view is skipped, so a later re-read of the same commit cannot re-admit what the post-change site
    /// [#holdLeaderToView] dropped. Cluster mode has no check here: the roster (C-RV-LE-1, amendment 3) is decided by the
    /// ONE check of [#observeCommittedLeader], which refuses first, so a cluster-mode copy of it would be unreachable.
    private static boolean admittedToView(LeaderElectionContext ctx, LeaderCommitted event, String stateLabel) {
        if (!ctx.isLocalMode() || isInStoredView(ctx, event.leader())) {
            return true;
        }

        logAbsentFromView(ctx, event, stateLabel);

        return false;
    }

    /// The local-mode skip log (C-RV-LE-1; cluster mode skips silently at the roster check of [#observeCommittedLeader]
    /// and the sequence logs of [#logElectionSkip]): names the stored view that refused.
    private static void logAbsentFromView(LeaderElectionContext ctx, LeaderCommitted event, String stateLabel) {
        log.info("{}: skipping LeaderCommitted({}) — absent from the applied view {}",
                 stateLabel,
                 event.leader(),
                 ctx.currentTopology());
    }

    /// The one staleness rule of every sequenced adoption (#3588 finding A; `Passive`'s rule since #3581): a commit that
    /// carries a real sequence is older than the adopted leader iff its sequence is below
    /// [LeaderElectionContext#adoptedViewSequence], or equal to it for a leader other than the one adopted at it. A
    /// sequence-less commit ([`LeaderCommitted#NO_SEQUENCE`]: local mode, the sequence-less push, a held-leader
    /// re-adoption; a KV pull carries the record's own sequence since #3588 F1) is never older: it has no sequence to
    /// compare. The adopted sequence can be ahead of `committedViewSequence` (a passive pull
    /// adopts the record's own sequence before the push that observes it runs), so this rule, not the observed baseline,
    /// is what keeps a queued older push from displacing the newer leader.
    private static boolean isOlderThanAdopted(LeaderElectionContext ctx, LeaderCommitted event) {
        return event.viewSequence() > LeaderCommitted.NO_SEQUENCE
               && (event.viewSequence() < ctx.adoptedViewSequence() || (event.viewSequence() == ctx.adoptedViewSequence() && ctx.lastAdoptedLeader()
                                                                                                                                .filter(event.leader()::equals)
                                                                                                                                .isEmpty()));
    }

    /// [#isOlderThanAdopted] at a voting state's adoption ([#adoptLeaderUnconditionally],
    /// [#adoptLeaderIfPostElectionCommit]): an older commit is skipped and logged. Returns `true` iff it was skipped.
    private static boolean skippedAsOlderThanAdopted(LeaderElectionContext ctx,
                                                     LeaderCommitted event,
                                                     String stateLabel) {
        if (!isOlderThanAdopted(ctx, event)) {
            return false;
        }

        logOlderThanAdopted(ctx, event, stateLabel);

        return true;
    }

    private static void logOlderThanAdopted(LeaderElectionContext ctx, LeaderCommitted event, String stateLabel) {
        log.info("{}: skipping STALE LeaderCommitted({}, seq={}) — older than the adopted sequence {} of leader {}",
                 stateLabel,
                 event.leader(),
                 event.viewSequence(),
                 ctx.adoptedViewSequence(),
                 ctx.lastAdoptedLeader());
    }

    /// Records the sequence at which a leader is being adopted into [`Led`], the fence reference
    /// for the next swap (FIX 2). Uses the largest of the sequence already adopted, the commit's own `viewSequence` and
    /// the node's observed committed baseline: a sequence-less commit (local mode, a held-leader re-adoption,
    /// [`LeaderCommitted#NO_SEQUENCE`]) still records the true committed sequence the node has seen rather than the
    /// sentinel, and the adopted sequence never moves down within the node's life (#3588 finding A: a readmitted voter
    /// re-adopting the leader it pulled while passive kept the pulled sequence, which can be ahead of the baseline).
    private static void recordAdoptedSequence(LeaderElectionContext ctx, LeaderCommitted event) {
        ctx.setAdoptedViewSequence(Math.max(ctx.adoptedViewSequence(),
                                            Math.max(event.viewSequence(), ctx.committedViewSequence())));
    }

    /// Pull-side complement to the push-based `KVStoreNotification.ValuePut<LeaderKey>` listener.
    /// Reads the cluster's KV-Store via the injected supplier and, if a leader is recorded AND in
    /// the current topology, dispatches a synthetic `LeaderCommitted` to self. The standard
    /// `LeaderCommitted` handler in `Electing` / `ReElecting` then transitions to `Led(leader)`.
    /// This closes the gap where the notification path doesn't fire (e.g. the rejoining node's
    /// snapshot-restored state didn't include `LeaderKey`, or the listener wired after a Decision
    /// for the current leader was already applied). KV is the cluster's source of truth — pulling
    /// it once per state-entry and once per election tick guarantees the FSM cannot stay in
    /// `Electing` while consensus has already named a leader visible to this node's local KV.
    /// This form is the waiting states' poll ([#pollConsensusAndKv]); the electing states pull through
    /// [#electionCommitToAdopt] ([#adoptElectionCommitFromKv], [#adoptOrPropose], [#followUpKvLeader]).
    private static void adoptLeaderFromKvIfPresent(LeaderElectionContext ctx, EpisodeHandle episode) {
        kvCommitToAdopt(ctx).onPresent(episode::dispatch);
    }

    /// The hook form of [#adoptLeaderFromKvIfPresent] (#3587, `FsmState`): the KV leader to adopt is this entry's
    /// follow-up, delivered after the transition completes.
    private static void followUpKvLeader(LeaderElectionContext ctx, EpisodeHandle episode, long entryBaseline) {
        electionCommitToAdopt(ctx, entryBaseline).onPresent(episode::dispatch);
    }

    /// The `ObservationDue` step's pull of an electing node (#3846 C2, A10): [#adoptLeaderFromKvIfPresent] through
    /// [#electionCommitToAdopt], so it dispatches only a commit the election admits.
    private static void adoptElectionCommitFromKv(LeaderElectionContext ctx,
                                                  EpisodeHandle episode,
                                                  long entryBaseline) {
        electionCommitToAdopt(ctx, entryBaseline).onPresent(episode::dispatch);
    }

    /// The tick arm of `Electing` / `ReElecting` (#3846 C3): the election's KV pull decides between ADOPT and PROPOSE.
    /// A commit the election admits is dispatched and no proposal follows; with none, the tick proposes. The stale
    /// pre-election record of the killed leader is not admitted, so it proposes: the pull is never wider than the arm's
    /// admission, and no commit the step would refuse can suppress the proposal (the wedge of #1797 F1 and of r5 (a)).
    private static void adoptOrPropose(LeaderElectionContext ctx,
                                       EpisodeHandle episode,
                                       LeaderElectionState owner,
                                       long entryBaseline) {
        electionCommitToAdopt(ctx, entryBaseline).onPresent(episode::dispatch)
                             .onEmpty(() -> trySubmitProposal(ctx, episode, owner));
    }

    /// The waiting states' KV pull: the committed record the KV-Store holds, with its own sequence (#3588 F1), unless it
    /// names the leader already held or is older than the adopted leader ([#isOlderThanAdopted]). A record the adoption
    /// would refuse is never a follow-up, so an entry hook that finds one falls through to its own no-leader branch. The
    /// waiting arms ([#adoptLeaderUnconditionally]) refuse exactly what this filters, so the pull is not wider than the arm.
    /// The electing states pull through [#electionCommitToAdopt], the same record filtered by the election's admission.
    ///
    /// ```tla LeaderAdmission:E_Pull
    /// \* The electing states' KV pull (Electing / ReElecting: the entry follow-up, followUpKvLeader; the tick, adoptOrPropose;
    /// \* and the peer-observation timer, adoptElectionCommitFromKv), cluster mode, through electionCommitToAdopt (#3846 C2):
    /// \* the pulled commit (KvRec: with "kvseq" the record with its own sequence, #3588 F1; without it sequence-less),
    /// \* unless it names the held leader or is older than the adopted one (KvTakes), and only if adoptsInElection admits it
    /// \* (the observed committed sequence postdates the entry baseline and the commit is not skipped as older), goes through
    /// \* the LeaderCommitted arm, adoptLeaderIfPostElectionCommit, which decides by the same predicate, so the arm adopts it.
    /// \* A pull the election refuses dispatches nothing, and the tick proposes. The waiting states' use of kvCommitToAdopt
    /// \* (no election filter) is V_Grace; a local-mode pull is not modelled (package-info, Abstractions).
    /// E_Pull == /\ st = "electing"
    ///           /\ ~Local
    ///           /\ KvTakes
    ///           /\ kv[1] # leader
    ///           /\ obsSeq > base
    ///           /\ ~VotingSkips(KvRec)
    ///           /\ st' = "led"
    ///           /\ leader' = kv[1]
    ///           /\ lastAd' = kv[1]
    ///           /\ adSeq' = RecordAd(KvRec[2], obsSeq)
    ///           /\ taken' = Max(taken, kv[2])
    ///           /\ cluster' = TRUE
    ///           /\ named' = None
    ///           /\ UNCHANGED <<roster, view, vseq, kv, pend, obsSeq, base, adm, env, hi, removed, suspect>>
    /// ```
    private static Option<LeaderCommitted> kvCommitToAdopt(LeaderElectionContext ctx) {
        return kvCommitCandidate(ctx).onPresent(commit -> logKvAdoption(ctx, commit.leader()));
    }

    /// The pull of the three electing sites (#3846 C2): [#kvCommitToAdopt]'s record filtered by [#adoptsInElection], the
    /// admission predicate of the arm that handles it. Filtering the candidate before the adoption log keeps a record
    /// the election refuses out of the "Adopting leader from KV-Store" log.
    private static Option<LeaderCommitted> electionCommitToAdopt(LeaderElectionContext ctx, long entryBaseline) {
        return kvCommitCandidate(ctx).filter(commit -> adoptsInElection(ctx, commit, entryBaseline))
                                .onPresent(commit -> logKvAdoption(ctx,
                                                                   commit.leader()));
    }

    private static Option<LeaderCommitted> kvCommitCandidate(LeaderElectionContext ctx) {
        return ctx.currentLeaderFromKvSupplier()
                  .get()
                  .filter(commit -> ctx.currentLeader()
                                       .filter(commit.leader()::equals)
                                       .isEmpty())
                  .filter(commit -> !isOlderThanAdopted(ctx, commit));
    }

    private static void logKvAdoption(LeaderElectionContext ctx, NodeId leader) {
        // FIX 1: do NOT gate the KV-pull adoption on transport topology presence. The prior
        // `if (!currentTopology().contains(leader)) return;` silently skipped FOREVER on every
        // 500ms tick when the committed leader was absent from the transport view — the second
        // root of the 600s wedge (one joiner self-healed only by luck, the other never did).
        // The KV leader is a consensus-validated decision; adopt it. A transport-absent leader
        // is logged WARN here; the `adoptLeaderUnconditionally` handler emits the adoption WARN.
        if (!isInStoredView(ctx, leader)) {
            log.warn("KV-pull: committed leader {} NOT in transport topology {} — adopting anyway "
                    + "(consensus decision overrides observed state, FIX 1)",
                     leader,
                     ctx.currentTopology());
        } else {
            log.info("Adopting leader from KV-Store: {} (push-notification path missed)", leader);
        }
    }

    private static void notifyLeaderChange(LeaderElectionContext ctx) {
        var leaderOpt = ctx.currentLeader();

        if (!ctx.markNotified(leaderOpt)) {
            return;  // Already notified this exact leader — skip duplicate.
        }

        var isSelf = leaderOpt.filter(ctx.self()::equals).isPresent();
        var change = LeaderNotification.leaderChange(leaderOpt, isSelf, ctx.replaying());

        routeLeaderChange(ctx, change);
    }

    /// D1-react (KVStore dispatcher design §3.5.1 row 107, R5.8): the FSM step and `markNotified` stay in absorb; only the
    /// route moves, onto the LeaderManager react executor, with the leader and the replay bit captured here (each
    /// `LeaderChange` carries its own leader and `replayed`, R3). Every route takes the one executor, so FIFO keeps the order absorb gave them. A change that makes this
    /// node the leader re-activates leader-pinned managers: a side effect, behind the engine-alive gate. Any other change
    /// (another leader, or none) deactivates them: an undo, never gated (U1), so an engine stop cannot drop the
    /// deactivation and leave a manager active.
    private static void routeLeaderChange(LeaderElectionContext ctx, LeaderNotification.LeaderChange change) {
        if (change.localNodeIsLeader()) {
            ctx.reactExecutor().react("LeaderChange(self)",
                                      () -> ctx.router()
                                               .route(change));
        } else {
            ctx.reactExecutor().undo("LeaderChange(other)",
                                     () -> ctx.router()
                                              .route(change));
        }
    }

    private static void clearLeaderAndNotify(LeaderElectionContext ctx) {
        ctx.setCurrentLeader(Option.none());
        notifyLeaderChange(ctx);
    }

    private static void handleTopologyChange(LeaderElectionContext ctx,
                                             EpisodeHandle episode,
                                             LeaderElectionState owner,
                                             ClusterFsmEvent.TopologyChange event) {
        if (storeView(ctx, episode, event)) {
            rescheduleTick(ctx, episode, owner);
        }
    }

    /// #3044: a view-free removal reschedules the election tick only when the storage removed the node, as a dropped
    /// stale topology event does not (#3040).
    private static void handleRemoval(LeaderElectionContext ctx,
                                      EpisodeHandle episode,
                                      LeaderElectionState owner,
                                      PeerRemovedFromView event) {
        if (storeRemoval(ctx, episode, event)) {
            rescheduleTick(ctx, episode, owner);
        }
    }

    /// Reschedules the election tick on `owner`, the Electing/ReElecting record of the handler's own episode,
    /// replacing any prior pending tick on that record's holder. If the episode is no longer current, the
    /// schedule is a no-op (a stale `ProposalSettled.failure` arriving after the FSM has moved on must NOT
    /// spawn a new orphan timer).
    private static void rescheduleTick(LeaderElectionContext ctx, EpisodeHandle episode, LeaderElectionState owner) {
        switch (owner) {
            case Electing e when episode.isCurrent() -> scheduleElectionTickInto(ctx, episode, e.tickFuture());
            case ReElecting r when episode.isCurrent() -> scheduleElectionTickInto(ctx, episode, r.tickFuture());
            // GUARD 6 (election-trigger swallow): a reschedule requested by a handler whose episode is no longer
            // current (or for a non-electing owner) is dropped. Benign when the FSM legitimately moved on (e.g. a
            // leader committed), but WARN-worthy because if it happens during an active election it leaves no
            // pending tick.
            default -> log.warn("triggerElection swallowed by GUARD[non-electing-state]: " + "rescheduleCurrentTick from {} — no tick scheduled",
                                owner.getClass().getSimpleName());
        }
    }

    /// Schedules the FIRST election tick on entry to [`Electing`] / [`ReElecting`] using the
    /// rank-staircase formula `baseElectionDelay + rank * perRankDelay`. Lowest-rank node
    /// (`rank=0`) proposes first; higher ranks delay one `perRankDelay` per position so they
    /// can observe the lowest-rank proposal commit before their own tick fires. Defeats the
    /// thundering-herd election storm structurally: in a 5-node cold boot only `node-1`
    /// (rank 0) ever submits a proposal — peers 2..5 see `LeaderKey=node-1` in KV (push
    /// notification or 500ms peer-observation pull) and short-circuit. If `node-1` is dead,
    /// `node-2` (rank 1) proposes one `perRankDelay` later (default 1s); and so on. Subsequent
    /// retries after a failed proposal use [`#scheduleElectionTickInto`] (with `proposalRetryDelay`
    /// + jitter) — the staircase ONLY governs the first tick on each entry, which is exactly
    /// the window where parallel proposals would otherwise collide. A [`ReElecting`] suspect is left out
    /// of the ranking (#2869), so the lowest non-suspect node proposes at the base delay.
    private static ScheduledFuture<?> scheduleStaircaseFirstTick(LeaderElectionContext ctx,
                                                                 EpisodeHandle episode,
                                                                 String stateLabel,
                                                                 Option<NodeId> suspect) {
        var rank = ctx.rankOfSelf(suspect);
        var delayMs = ctx.baseElectionDelay().millis() + rank * ctx.perRankDelay().millis();

        log.info("Entering {}: rank={}, first-tick delay={}ms (rank-staircase: base={}ms + rank*{}ms), "
                + "peer-observation interval={}ms",
                 stateLabel,
                 rank,
                 delayMs,
                 ctx.baseElectionDelay().millis(),
                 ctx.perRankDelay().millis(),
                 ctx.peerObservationInterval().millis());

        return episode.schedule(new ElectionTick(),
                                TimeSpan.timeSpan(delayMs).millis());
    }

    /// Schedules a fresh election tick and stores its `ScheduledFuture` into the supplied holder,
    /// cancelling any prior future the holder owned. Called from [`#rescheduleTick`]
    /// during retries (after a failed proposal). The first tick on each entry to
    /// [`Electing`] / [`ReElecting`] uses the rank-staircase delay via
    /// [`#scheduleStaircaseFirstTick`].
    private static void scheduleElectionTickInto(LeaderElectionContext ctx,
                                                 EpisodeHandle episode,
                                                 AtomicReference<ScheduledFuture<?>> holder) {
        var retry = ctx.incrementElectionRetryCount();
        var jitterMs = (long)(ctx.proposalRetryDelay().millis() * (1.0 + ctx.jitterSource().getAsDouble()));

        log.debug("Scheduling election tick #{} in {}ms", retry, jitterMs);
        var future = episode.schedule(new ElectionTick(),
                                      TimeSpan.timeSpan(jitterMs).millis());

        Option.option(holder.getAndSet(future)).onPresent(prior -> prior.cancel(false));
    }

    private static void trySubmitProposal(LeaderElectionContext ctx, EpisodeHandle episode, LeaderElectionState owner) {
        ctx.proposalHandler()
           .onPresent(handler -> submitProposalWith(ctx, episode, owner, handler))
           .onEmpty(() -> electLocallyOnTick(ctx, episode, owner));
    }

    /// #3092 I3: in local mode (no proposal handler) a tick elects the way every local path does, by committing the
    /// first node of the applied eligible view ([LeaderElectionContext#localLeaderCandidate()]), so a leaderless
    /// electing state makes progress on its own ticks. A tick whose KV pull dispatched a commit never reaches here ([#adoptOrPropose]).
    ///
    /// ```tla LeaderAdmission:L_Tick
    /// \* I3, local mode: a leaderless electing state's tick commits the first node of the stored view and
    /// \* adoptsInElection admits it (in view, no sequence gate; the mutant "seqgatelocal" puts it behind the cluster gate local mode never
    /// \* passes); Led's local entry (leftTheViewOnLocalEntry) keeps it (the view is read in the same step); the
    /// \* sequence-less commit records its sequence through recordAdoptedSequence. The conjunct st = "electing" is enforced
    /// \* by the start check of the entry's origin (#3846): the tick is a step bound to the entry that armed it, and the
    /// \* Fsm refuses the step unless that origin is still the Fsm's current entry; a stale tick is a no-op. The tick arm proposes only when its KV pull
    /// \* dispatched nothing (adoptOrPropose), so the FSM has not moved within the arm and no in-arm guard re-checks the entry.
    /// L_Tick == /\ Local
    ///           /\ st = "electing"
    ///           /\ view # {}
    ///           /\ ~Mut("seqgatelocal") \/ obsSeq > base
    ///           /\ st' = "led"
    ///           /\ leader' = MinOf(view)
    ///           /\ lastAd' = MinOf(view)
    ///           /\ adSeq' = RecordAd(0, obsSeq)
    ///           /\ cluster' = FALSE
    ///           /\ named' = None
    ///           /\ UNCHANGED <<roster, view, vseq, kv, pend, obsSeq, base, adm, env, hi, removed, suspect, taken>>
    /// ```
    private static void electLocallyOnTick(LeaderElectionContext ctx,
                                           EpisodeHandle episode,
                                           LeaderElectionState owner) {
        ctx.localLeaderCandidate()
           .onPresent(leader -> episode.dispatch(new LeaderCommitted(leader)))
           .onEmpty(() -> rescheduleOnEmptyLocalView(ctx, episode, owner));
    }

    /// GUARD 1 (election-trigger swallow): local mode with an empty eligible view has no node to elect — reschedule.
    private static void rescheduleOnEmptyLocalView(LeaderElectionContext ctx,
                                                   EpisodeHandle episode,
                                                   LeaderElectionState owner) {
        log.warn("triggerElection swallowed by GUARD[local-empty-view]: local mode with an empty eligible view — "
                + "rescheduling tick");
        rescheduleTick(ctx, episode, owner);
    }

    private static void submitProposalWith(LeaderElectionContext ctx,
                                           EpisodeHandle episode,
                                           LeaderElectionState owner,
                                           LeaderProposalHandler handler) {
        // Each silent early-return path below MUST reschedule the tick, otherwise the FSM
        // gets permanently stuck in Electing/ReElecting: the prior tick fired, no proposal
        // was sent, no `ProposalSettled` will arrive (no proposal in flight), no topology
        // event will trigger `rescheduleTick`. Concrete production stall observed
        // when a single rejoining node sees ghost SWIM peers (cross-cluster gossip) at
        // tick time — `submitProposalWith` exits, FSM never re-fires. Each guard WARNs naming
        // the swallowing condition so a stuck election is diagnosable from logs alone.
        if (ctx.currentTopology().isEmpty()) {
            // GUARD 2 (election-trigger swallow).
            log.warn("triggerElection swallowed by GUARD[empty-topology]: no peers in transport "
                    + "view — skipping proposal, rescheduling tick");
            rescheduleTick(ctx, episode, owner);

            return;
        }

        var pool = excludeSuspect(ctx.candidatePool().stream().sorted().toList(),
                                  suspectOf(owner));

        if (pool.isEmpty()) {
            // GUARD 3 (election-trigger swallow).
            log.warn("triggerElection swallowed by GUARD[empty-candidate-pool]: no eligible "
                    + "candidates — skipping proposal, rescheduling tick");
            rescheduleTick(ctx, episode, owner);

            return;
        }

        var candidate = pool.getFirst();
        // All nodes propose in parallel during initial election. Rabia phase resolution
        // is leaderless and handles concurrent proposals natively — only one commits per
        // phase. `candidate` is `pool.getFirst()` after sorting, but a ReElecting suspect (#2869)
        // is local to the node that observed the silence, so proposers can now differ. One leader
        // per view is guaranteed by Rabia's total log order plus the LeaderValue fence, which
        // refuses a second write at the same viewSequence (KVStore.java:714, doc :656-658).
        // Removing the prior single-proposer
        // gate (lex-first only) ensures the cluster does not stall on `node-1` whenever its
        // Rabia engine is the slowest to reach `Idle`/`InPhase` after a cold restart —
        // any peer whose Rabia activates first can drive the proposal forward.
        if (!ctx.tryStartProposal()) {
            // GUARD 4 (election-trigger swallow): proposal already in flight — DO NOT reschedule.
            // The proposal-timeout future (set in `sendProposal`) will fire
            // `ProposalSettled.failure`, which triggers `rescheduleTick` via
            // `handleProposalSettled`. Rescheduling here would burst-tick during a normal
            // in-flight proposal.
            log.warn("triggerElection swallowed by GUARD[proposal-in-flight]: a proposal is "
                    + "already in flight — skipping (timeout will reschedule)");

            return;
        }

        sendProposal(ctx, episode, owner, handler, candidate);
    }

    /// #2869: drops the [`ReElecting`] suspect from the sorted pool so a silent ex-leader still present in
    /// the transport topology is not proposed again. Falls back to the unfiltered pool when the suspect is
    /// the only candidate, so the empty-pool guard and the 1-2 node behaviour stay as they were.
    private static List<NodeId> excludeSuspect(List<NodeId> sortedPool, Option<NodeId> suspect) {
        var filtered = suspect.map(node -> withoutNode(sortedPool, node)).or(sortedPool);

        return filtered.isEmpty()
               ? sortedPool
               : filtered;
    }

    private static List<NodeId> withoutNode(List<NodeId> pool, NodeId node) {
        return pool.stream()
                   .filter(candidate -> !candidate.equals(node))
                   .toList();
    }

    private static Option<NodeId> suspectOf(LeaderElectionState owner) {
        return switch (owner) {
            case ReElecting r -> r.suspect();
            default -> Option.none();
        };
    }

    private static void sendProposal(LeaderElectionContext ctx,
                                     EpisodeHandle episode,
                                     LeaderElectionState owner,
                                     LeaderProposalHandler handler,
                                     NodeId candidate) {
        var epoch = ctx.nextProposalEpoch();
        var viewSeq = ctx.nextViewSequence();

        log.info("Submitting leader proposal: candidate={}, viewSequence={}, epoch={}", candidate, viewSeq, epoch);
        var timeoutFuture = episode.schedule(new ProposalSettled(candidate, false, "timeout@epoch=" + epoch),
                                             ctx.proposalTimeout());

        storeProposalTimeoutFuture(owner, timeoutFuture);
        episode.onResult(handler.propose(candidate, viewSeq), result -> proposalSettled(candidate, epoch, result));
    }

    private static ProposalSettled proposalSettled(NodeId candidate, long epoch, Result<?> result) {
        return result.fold(cause -> new ProposalSettled(candidate, false, cause.message() + "@epoch=" + epoch),
                           _ -> new ProposalSettled(candidate, true, "submitted@epoch=" + epoch));
    }

    /// Stores the proposal-timeout future onto the owning Electing/ReElecting record so that
    /// `onExit` / `onCasLost` can cancel it. Replaces any prior timeout future the owner held
    /// (cancels the old one), so a fresh proposal after a retry doesn't leak the prior timer.
    private static void storeProposalTimeoutFuture(LeaderElectionState owner, ScheduledFuture<?> future) {
        var holderOpt = Option.option(switch (owner) {
            case Electing e -> e.proposalTimeoutFuture();
            case ReElecting r -> r.proposalTimeoutFuture();
            default -> null;
        });

        holderOpt.onEmpty(() -> cancelImmediatelyForNonElecting(future))
                 .onPresent(holder -> swapAndCancelPrior(holder, future));
    }

    private static void cancelImmediatelyForNonElecting(ScheduledFuture<?> future) {
        log.debug("storeProposalTimeoutFuture: owner is not electing — cancelling timeout immediately");
        future.cancel(false);
    }

    private static void swapAndCancelPrior(AtomicReference<ScheduledFuture<?>> holder, ScheduledFuture<?> future) {
        Option.option(holder.getAndSet(future)).onPresent(prior -> prior.cancel(false));
    }

    private static void handleProposalSettled(LeaderElectionContext ctx,
                                              EpisodeHandle episode,
                                              LeaderElectionState owner,
                                              ProposalSettled event) {
        if (!ctx.proposalInFlight()) {
            // GUARD 5 (election-trigger swallow): a ProposalSettled arrived after the in-flight
            // flag was already cleared (a prior settle / state exit handled it). The settle is
            // dropped — no retry is scheduled off it. Benign in the normal duplicate-settle case,
            // but WARN-worthy because a dropped FAILURE settle here is exactly the shape of a
            // stuck election (no retry tick follows).
            log.warn("triggerElection swallowed by GUARD[settle-not-in-flight]: late "
                    + "ProposalSettled({}, success={}) — inFlight already cleared, no retry off it",
                     event.detail(),
                     event.success());

            return;
        }

        if (event.success()) {
            // #1797: "submitted" is NOT "committed". The guard stays held until the commit moves the FSM
            // out of Electing/ReElecting (their `onExit` clears it) or the proposal timeout settles as a
            // failure (below) — clearing here let a tick or topology reschedule in the submit-to-commit
            // gap propose a second time, advancing the committed viewSequence twice for one round.
            log.debug("Proposal submitted ({}) — guard held until LeaderCommitted or timeout", event.detail());

            return;
        }

        ctx.clearProposalInFlight();
        log.debug("Proposal failed ({}) — retry scheduled", event.detail());
        ctx.incrementStuckElectionCount();
        rescheduleTick(ctx, episode, owner);
    }

    private static void cancelFuture(AtomicReference<ScheduledFuture<?>> holder) {
        Option.option(holder.getAndSet(null)).onPresent(future -> future.cancel(false));
    }
}
