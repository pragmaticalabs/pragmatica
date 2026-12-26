// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

import org.pragmatica.lang.utils.Time;
import org.pragmatica.aether.invoke.ScheduledTaskRegistry.ScheduledTask;
import org.pragmatica.aether.slice.ExecutionMode;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskStateValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.consensus.topology.ClusterStateNotification;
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
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.messaging.MessageReceiver;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmState;
import org.pragmatica.statemachine.TransitionRequest;
import org.pragmatica.utility.react.ReactExecutor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


@Contract
public interface ScheduledTaskManager {
    @MessageReceiver
    void onLeaderChange(LeaderChange leaderChange);

    @MessageReceiver
    void onQuorumStateChange(ClusterStateNotification notification);

    /// #273 item 1: ALL-mode eligibility is hosting AND not draining. This node's own drain cancels its
    /// ALL-mode timers — a draining node must not keep firing — and nothing re-registers them, because
    /// `DrainProcedure` is single-shot and irreversible (`INACTIVE -> DRAINING -> EXITED`): the node
    /// halts, it never returns to service. SINGLE-mode is leader-owned and untouched.
    ///
    /// Not a `@MessageReceiver`: the producer is `DrainProcedure.initiate`, which invokes its
    /// `drainInitiatedEmitter` once inside the CAS to DRAINING. `AetherNode` composes this call into
    /// that emitter, so every drain trigger (QUORUM_LOSS, CORE_ABSENCE, COMMANDED) funnels through it.
    /// An earlier revision keyed this on `MembershipDecision.NodeDraining`, which no producer emits —
    /// the per-node lifecycle-projection layer was removed in the membership-v2 finale. Default no-op
    /// so the route-test stubs that implement this interface stay compilable.
    default void onDrainInitiated() {}

    /// A node left the cluster for good (the committed membership decision, never a transient suspicion): the LEADER closes
    /// the open UNKNOWN of every per-node (ALL-mode) row that node was firing, because nothing will ever write those rows
    /// again (#1723). Default no-op so the route-test stubs that implement this interface stay compilable.
    default void onNodeRemoved(MembershipDecision.NodeRemoved event) {}

    default void onNodeDecommissioned(MembershipDecision.NodeDecommissioned event) {}

    int activeTimerCount();

    /// D1-react (KVStore dispatcher design §3.5.1 rows 25/28): the executor a registry-driven timer arm runs on. A node
    /// installs its gated executor once, at assembly; until then (and in a host that installs none) the arm runs inline,
    /// as before D1-react. Default no-op so the route-test stubs that implement this interface stay compilable.
    default Unit installReactExecutor(ReactExecutor executor) {
        return Unit.unit();
    }

    /// Why `task` is NOT firing on this node right now, or empty when it is eligible and its timer is armed (#1469).
    /// `activeTimerCount()` is one scalar and reads 0 for every cause below; this tells them apart. Default empty so the
    /// route-test stubs that implement this interface stay compilable; the real manager answers from its state machine.
    default Option<Ineligibility> ineligibilityOf(ScheduledTask task) {
        return Option.none();
    }

    /// The scheduler state machine's current state on this node (#1469). Default [SchedulerPhase#LEADING] only for the
    /// route-test stubs; the real manager reports its own.
    default SchedulerPhase schedulerPhase() {
        return SchedulerPhase.LEADING;
    }

    /// The state the scheduler state machine is in. `DORMANT` is the initial state and the one entered when quorum
    /// disappears: nothing fires there, and every other surface of the manager reads zero.
    enum SchedulerPhase {
        DORMANT,
        FOLLOWING,
        LEADING,
        STOPPED
    }

    /// The reason a registered task is not firing on this node (#1469), in the order they are checked: the scheduler's own
    /// state first, then the task, then this node's relation to it.
    enum Ineligibility {
        /// The scheduler is Dormant: no quorum has been reported, or it was lost. Nothing fires.
        SCHEDULER_DORMANT,
        /// The scheduler was stopped (node shutdown).
        SCHEDULER_STOPPED,
        /// The operator paused the task.
        PAUSED,
        /// The task's execution mode could not be read; it runs nowhere (#964).
        UNKNOWN_MODE,
        /// A SINGLE-mode task, and this node is not the leader.
        NOT_LEADER,
        /// An ALL-mode task, and this node does not host the slice.
        NOT_HOSTING,
        /// An ALL-mode task, and this node is draining.
        DRAINING,
        /// Everything above holds in the task's favour and still no timer is armed: arming failed or has not happened.
        TIMER_ARM_FAILED
    }

    void stop();
    /// Atomic try-claim against the SAME in-flight guard `TaskOps` uses for automatic fires
    /// (fixed-rate ticks and cron), so a manual trigger and an automatic fire can never run
    /// concurrently for the same task (#273 review, item 1). Returns `false` when the key is
    /// already claimed — by an automatic fire in progress, or by a manual trigger that claimed
    /// first. A caller that claims MUST call [#release] exactly once, after its invocation
    /// settles, regardless of outcome.
    boolean tryClaim(ScheduledTaskKey key);
    /// Releases a claim taken via [#tryClaim].
    void release(ScheduledTaskKey key);

    /// A manual run's hold on a task (`/trigger`, `/inject`): the in-process claim and, for a SINGLE-mode task, the
    /// cluster claim a scheduled fire takes, so a manual run cannot overlap a fire on the leader or on another node
    /// (#1155). The holder MUST call [ManualClaim#release] exactly once, after its invocation settles.
    interface ManualClaim {
        Promise<Unit> release();

        /// Records how the run started at `firedAt` ended, behind the outcomes this node queued for the task before it, so an
        /// earlier fire never replaces it (#3857). For a SINGLE-mode task the write is bound to this claim, so call it BEFORE
        /// [#release]. Resolves with the recorded outcome once its write has landed, and fails when that write was lost. Only a
        /// manager with a state writer records; the default hold fails.
        default Promise<ScheduledTaskStateValue> recordOutcome(Result<Unit> outcome, long firedAt) {
            return OUTCOME_NOT_RECORDED.promise();
        }
    }

    Cause OUTCOME_NOT_RECORDED = Causes.cause("This manager has no task state to record a manual run in");

    /// Claims `task` for a manual run: a hold when no fire or other manual run holds it, none when one does. The default
    /// takes the in-process claim only, which is all a manager without a cluster claim store has.
    default Promise<Option<ManualClaim>> claimForManualRun(ScheduledTask task) {
        var key = ScheduledTaskKey.scheduledTaskKey(task.configSection(), task.artifact(), task.methodName());

        return Promise.success(tryClaim(key)
                               ? Option.some(inProcessHold(key))
                               : Option.none());
    }

    private ManualClaim inProcessHold(ScheduledTaskKey key) {
        return () -> {
            release(key);

            return Promise.success(Unit.unit());
        };
    }

    /// How long a fire against a REMOTE callee is awaited for its completion before its outcome is recorded as UNKNOWN
    /// (#1930). The in-flight claim of a task is held for this long, so a SINGLE-mode task whose callee runs for longer than
    /// the invocation timeout is still not started a second time on the next tick; it is the longest a lost response can keep a task from
    /// firing. A callee hosted on the firing node is awaited without a bound. Not configurable per task.
    ///
    /// Why 10 minutes (a marked guess, CTO-accepted): scheduled tasks are periodic maintenance, so a bound well above the longest
    /// plausible run keeps a healthy long task from ever reading as unknown, while still ending a lost response. The trade-off is
    /// deliberate: a lost response (a message the transport dropped, with no node departure to end the wait) means up to this long
    /// of skipped SINGLE-mode fires (each tick a recorded skipped overlap, reported to the operator once per in-flight fire),
    /// in exchange for this guarantee, and no stronger one: a SINGLE-mode fire is not started while THIS leader still has the previous
    /// fire in flight, up to the bound; past the bound the next fire runs; a SINGLE-mode fire is also claimed in cluster state
    /// ([ScheduledTaskClaims], #1155), so a leader elected mid-fire does not start a second run while the claim stands, and
    /// takes the task over only once the claim is stale (older than the bound plus a margin), after which the old run's outcome
    /// is not recorded and the old run itself, not cancellable, has still executed; the `/trigger` and `/inject` routes take the same claim
    /// ([ManualClaim]).
    TimeSpan DEFAULT_COMPLETION_BOUND = TimeSpan.timeSpan(10).minutes();

    /// The bound the manager awaits a remote fire for (see [#DEFAULT_COMPLETION_BOUND]); the trigger route holds the same
    /// claim for the same length.
    default TimeSpan completionBound() {
        return DEFAULT_COMPLETION_BOUND;
    }

    static ScheduledTaskManager scheduledTaskManager(ScheduledTaskRegistry registry,
                                                     SliceInvoker invoker,
                                                     NodeId self,
                                                     Function<KVCommand<AetherKey>, Promise<Unit>> stateWriter,
                                                     Function<ScheduledTaskStateKey, Option<ScheduledTaskStateValue>> stateReader,
                                                     LeaderManager leaderManager) {
        return scheduledTaskManager(registry,
                                    invoker,
                                    self,
                                    stateWriter,
                                    stateReader,
                                    leaderManager,
                                    DEFAULT_COMPLETION_BOUND,
                                    ScheduledFireObserver.NONE);
    }

    static ScheduledTaskManager scheduledTaskManager(ScheduledTaskRegistry registry,
                                                     SliceInvoker invoker,
                                                     NodeId self,
                                                     Function<KVCommand<AetherKey>, Promise<Unit>> stateWriter,
                                                     Function<ScheduledTaskStateKey, Option<ScheduledTaskStateValue>> stateReader,
                                                     LeaderManager leaderManager,
                                                     TimeSpan completionBound) {
        return scheduledTaskManager(registry,
                                    invoker,
                                    self,
                                    stateWriter,
                                    stateReader,
                                    leaderManager,
                                    completionBound,
                                    ScheduledFireObserver.NONE);
    }

    static ScheduledTaskManager scheduledTaskManager(ScheduledTaskRegistry registry,
                                                     SliceInvoker invoker,
                                                     NodeId self,
                                                     Function<KVCommand<AetherKey>, Promise<Unit>> stateWriter,
                                                     Function<ScheduledTaskStateKey, Option<ScheduledTaskStateValue>> stateReader,
                                                     LeaderManager leaderManager,
                                                     TimeSpan completionBound,
                                                     ScheduledFireObserver observer) {
        return scheduledTaskManager(registry,
                                    invoker,
                                    self,
                                    stateWriter,
                                    stateReader,
                                    leaderManager,
                                    completionBound,
                                    observer,
                                    ScheduledClaimStore.inMemory());
    }

    /// `claimStore` is where the SINGLE-mode in-flight claims live (#1155): the node's committed cluster state, shared by
    /// every scheduler, so a leader elected mid-fire sees the previous leader's run. The overloads without it keep the claims
    /// in a map private to this scheduler, which holds on one node only (the pre-#1155 guarantee).
    static ScheduledTaskManager scheduledTaskManager(ScheduledTaskRegistry registry,
                                                     SliceInvoker invoker,
                                                     NodeId self,
                                                     Function<KVCommand<AetherKey>, Promise<Unit>> stateWriter,
                                                     Function<ScheduledTaskStateKey, Option<ScheduledTaskStateValue>> stateReader,
                                                     LeaderManager leaderManager,
                                                     TimeSpan completionBound,
                                                     ScheduledFireObserver observer,
                                                     ScheduledClaimStore claimStore) {
        var ctxHolder = new AtomicReference<Context>();
        Function<Fsm<SchedulerState, ClusterFsmEvent>, SchedulerState> initialStateFactory = f -> buildContextAndInitialState(ctxHolder,
                                                                                                                              f,
                                                                                                                              registry,
                                                                                                                              invoker,
                                                                                                                              self,
                                                                                                                              stateWriter,
                                                                                                                              stateReader,
                                                                                                                              leaderManager,
                                                                                                                              completionBound,
                                                                                                                              observer,
                                                                                                                              claimStore);
        var fsm = Fsm.fsm("scheduled-task", self.id(), initialStateFactory);
        var ctx = ctxHolder.get();

        ctx.dormant.onEntry();
        registry.setChangeListener(new RegistryListener(ctx, fsm)::onChange);

        return new ScheduledTaskManagerAdapter(ctx, fsm);
    }

    private static SchedulerState buildContextAndInitialState(AtomicReference<Context> ctxHolder,
                                                              Fsm<SchedulerState, ClusterFsmEvent> fsm,
                                                              ScheduledTaskRegistry registry,
                                                              SliceInvoker invoker,
                                                              NodeId self,
                                                              Function<KVCommand<AetherKey>, Promise<Unit>> stateWriter,
                                                              Function<ScheduledTaskStateKey, Option<ScheduledTaskStateValue>> stateReader,
                                                              LeaderManager leaderManager,
                                                              TimeSpan completionBound,
                                                              ScheduledFireObserver observer,
                                                              ScheduledClaimStore claimStore) {
        var ctx = new Context(fsm,
                              registry,
                              invoker,
                              self,
                              stateWriter,
                              stateReader,
                              leaderManager,
                              completionBound,
                              observer,
                              claimStore);

        ctxHolder.set(ctx);

        return ctx.dormant;
    }

    final class Context {
        final Fsm<SchedulerState, ClusterFsmEvent> fsm;
        final ScheduledTaskRegistry registry;
        final SliceInvoker invoker;
        final NodeId self;
        final LeaderManager leaderManager;
        final TimeSpan completionBound;
        final ScheduledFireObserver observer;
        /// The durable half of the SINGLE-mode in-flight guard: one fire per task across leader changes (#1155).
        final ScheduledTaskClaims claims;
        /// The committed state a late resolution is written to (#3857).
        final ScheduledClaimStore claimStore;
        /// The outcome-row writes, each built on the committed row after the previous one settled (#3857).
        final ScheduledStateWrites stateWrites;

        static final String FIRE_LEADERSHIP_LOST = "leadership-lost";

        /// The fire each claimed key is running (#1930), so a skipped tick can say how long it has been in flight.
        final Map<ScheduledTaskKey, FireInFlight> fires = new ConcurrentHashMap<>();
        /// The timer of each key, as the handle of the registration made through the lifetime of the state that armed it
        /// (#1191). A handle is armed only while it is not cancelled: leaving a state ends its lifetime, which cancels
        /// every timer that state armed, so an entry the lifetime cancelled is still in this map but no longer counts
        /// ([TaskOps#isArmed]).
        final Map<ScheduledTaskKey, OwnerLifetime.Handle> activeTimers = new ConcurrentHashMap<>();

        /// D1-react (§3.5.1 rows 25/28, U2): a registry-driven arm is a reaction on this executor; the cancel stays in
        /// absorb. Every per-key cancel (`cancelTimer`, `cancelAllModeTimers`) bumps its key's generation inside the key's
        /// `compute`; the arm runs inside the same `compute` only if the generation did not move since absorb, with
        /// eligibility re-read at run time. Whichever runs first, the later one sees the other: a changed, paused or
        /// removed task never has its superseded arm land after the cancel. That is this generation's whole job; ending a
        /// state is NOT one of its causes (#1191): every arm goes through the lifetime of the state it read, so a state
        /// exit refuses the arm itself. A cancel never invalidates a key it does not cancel (v-2653: a SINGLE arm survives
        /// a drain, which stops only ALL-mode fires).
        final AtomicReference<ReactExecutor> react = new AtomicReference<>(ReactExecutor.inline("ScheduledTaskRegistry"));

        final Map<ScheduledTaskKey, Long> timerGenerations = new ConcurrentHashMap<>();
        final Set<ScheduledTaskKey> inFlight = ConcurrentHashMap.newKeySet();
        final AtomicLong quorumSequence = new AtomicLong(0);
        /// #273: set once by [ScheduledTaskManager#onDrainInitiated], never cleared — the drain is
        /// irreversible. Gates ALL-mode only.
        final AtomicBoolean draining = new AtomicBoolean(false);
        final Dormant dormant;
        final Following following;
        final Leading leading;
        final Stopped stopped;

        Context(Fsm<SchedulerState, ClusterFsmEvent> fsm,
                ScheduledTaskRegistry registry,
                SliceInvoker invoker,
                NodeId self,
                Function<KVCommand<AetherKey>, Promise<Unit>> stateWriter,
                Function<ScheduledTaskStateKey, Option<ScheduledTaskStateValue>> stateReader,
                LeaderManager leaderManager,
                TimeSpan completionBound,
                ScheduledFireObserver observer,
                ScheduledClaimStore claimStore) {
            this.fsm = fsm;
            this.registry = registry;
            this.invoker = invoker;
            this.self = self;
            this.leaderManager = leaderManager;
            this.completionBound = completionBound;
            this.observer = observer;
            this.claimStore = claimStore;
            this.claims = new ScheduledTaskClaims(claimStore, self, leaderManager, completionBound, Time::millis);
            this.stateWrites = new ScheduledStateWrites(stateWriter, stateReader, claims, observer);
            this.dormant = new Dormant(this);
            this.following = new Following(this);
            this.leading = new Leading(this);
            this.stopped = new Stopped(this);
        }

        /// One fire in flight: when it started, whether the operator was told a tick was skipped for it, and how it ended.
        ///
        /// `state` is OPEN (no tick skipped yet), HELD (the operator was told) or CLOSED (resolved or given up). A skipped
        /// tick and the fire's resolution race, so each DECISION and its observer call are one step under this fire's lock:
        /// a hold is announced only while OPEN, a release only if the fire was HELD, and CLOSED is final. That gives exactly
        /// one release per hold, never a hold after the close (a hold nothing would ever resolve is a false alarm), and a
        /// hold always announced before its release.
        static final class FireInFlight {
            private static final int OPEN = 0;
            private static final int HELD = 1;
            private static final int CLOSED = 2;

            final long startedAt = Time.millis();
            private final AtomicInteger state = new AtomicInteger(OPEN);
            volatile String outcome = "completed";

            boolean isHeld() {
                return state.get() == HELD;
            }

            synchronized Unit hold(Runnable announce) {
                if (state.compareAndSet(OPEN, HELD)) {
                    announce.run();
                }

                return Unit.unit();
            }

            synchronized Unit close(Runnable announceIfHeld) {
                if (state.getAndSet(CLOSED) == HELD) {
                    announceIfHeld.run();
                }

                return Unit.unit();
            }
        }

        /// Takes the in-flight claim of `key` for a new fire, or reports that the previous fire still holds it.
        boolean claim(ScheduledTaskKey key) {
            if (!inFlight.add(key)) {
                return false;
            }

            fires.put(key, new FireInFlight());

            return true;
        }

        /// Gives the claim up. When a tick was skipped for this fire and the operator was told, the fire's resolution is
        /// reported too.
        void release(ScheduledTaskKey key) {
            Option.option(fires.remove(key)).onPresent(fire -> fire.close(() -> observer.onFireReleased(key,
                                                                                                        fire.startedAt,
                                                                                                        Time.millis() - fire.startedAt,
                                                                                                        fire.outcome)));
            inFlight.remove(key);
        }

        /// This node stops running tasks (it lost leadership, or its scheduler stops): the fires it announced as held are told
        /// to the observer as released with `leadership-lost`, and the records dropped, so an operator is never left with a hold
        /// nothing will ever resolve (#1930). A fire nobody was told about is not reported. `singleOnly` limits it to
        /// SINGLE-mode tasks, which are the leader's; ALL-mode fires run on without leadership.
        void announceFiresLost(boolean singleOnly) {
            var single = registry.allTasks()
                                 .stream()
                                 .filter(task -> task.executionMode() == ExecutionMode.SINGLE)
                                 .map(task -> ScheduledTaskKey.scheduledTaskKey(task.configSection(),
                                                                                task.artifact(),
                                                                                task.methodName()))
                                 .collect(java.util.stream.Collectors.toSet());

            fires.entrySet()
                 .stream()
                 .filter(entry -> entry.getValue()
                                       .isHeld())
                 .filter(entry -> !singleOnly || single.contains(entry.getKey()))
                 .toList()
                 .stream()
                 .filter(entry -> fires.remove(entry.getKey(),
                                               entry.getValue()))
                 .forEach(entry -> entry.getValue()
                                        .close(() -> observer.onFireReleased(entry.getKey(),
                                                                             entry.getValue().startedAt,
                                                                             Time.millis() - entry.getValue().startedAt,
                                                                             FIRE_LEADERSHIP_LOST)));
        }

        /// How the fire ended, for the observer to report when the claim is released.
        void noteOutcome(ScheduledTaskKey key, String outcome) {
            Option.option(fires.get(key)).onPresent(fire -> fire.outcome = outcome);
        }

        /// A tick found the claim taken: the first one for a fire tells the observer, the others only the state.
        void tickSkipped(ScheduledTaskKey key) {
            Option.option(fires.get(key)).onPresent(fire -> fire.hold(() -> observer.onFireHeld(key,
                                                                                                fire.startedAt,
                                                                                                Time.millis() - fire.startedAt)));
        }
    }

    sealed interface SchedulerState extends FsmState<SchedulerState, ClusterFsmEvent> permits Dormant, Following, Leading, Stopped {}

    record Dormant(Context ctx) implements SchedulerState {
        private static final Logger log = LoggerFactory.getLogger(Dormant.class);

        /// #1469: Dormant fires nothing, and `activeTimers` reads 0 exactly as it does for a cluster with nothing
        /// scheduled, so entering it is said out loud. The initial state's `onEntry` is not run by the state machine
        /// (`Fsm.fsm` with a state factory), so the factory calls this for the boot case.
        @Override
        public void onEntry() {
            log.warn("Node {} scheduler is Dormant — no scheduled task fires until the cluster reports quorum", ctx.self);
        }

        @Override
        public void handle(ClusterFsmEvent event, TransitionRequest<SchedulerState, ClusterFsmEvent> tx) {
            switch (event) {
                case ClusterFsmEvent.QuorumEstablished _ -> tx.transitionTo(ctx.leaderManager.isLeader()
                                                                            ? ctx.leading
                                                                            : ctx.following);
                case ClusterFsmEvent.LeaderChange _ -> tx.ignore();
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped);
                default -> tx.ignore();
            }
        }
    }

    record Following(Context ctx) implements SchedulerState {
        private static final Logger log = LoggerFactory.getLogger(Following.class);

        /// The timers are armed through `life`, the lifetime of this entry (#1191): leaving Following ends it, so there is no
        /// exit hook to cancel them and a hook that runs after the exit arms nothing.
        @Override
        public void onEntry(OwnerLifetime life) {
            log.info("Node {} entering Following — running ALL-mode scheduled tasks", ctx.self);
            TaskOps.startEligibleTasks(ctx, false, life);
        }

        @Override
        public void handle(ClusterFsmEvent event, TransitionRequest<SchedulerState, ClusterFsmEvent> tx) {
            switch (event) {
                case ClusterFsmEvent.LeaderChange lc -> {
                    if (lc.localIsLeader()) {
                        tx.transitionTo(ctx.leading);
                    }
                }
                case ClusterFsmEvent.QuorumDisappeared _ -> tx.transitionTo(ctx.dormant);
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped);
                default -> tx.ignore();
            }
        }
    }

    record Leading(Context ctx) implements SchedulerState {
        private static final Logger log = LoggerFactory.getLogger(Leading.class);

        /// The timers are armed through `life`, the lifetime of this entry (#1191): leaving Leading ends it, so a hook that
        /// runs after the exit arms nothing. `onExit` keeps the one job the lifetime does not do: telling the observer which
        /// SINGLE-mode fires this node no longer runs.
        @Override
        public void onEntry(OwnerLifetime life) {
            log.info("Node {} entering Leading — running ALL + SINGLE mode scheduled tasks", ctx.self);
            TaskOps.startEligibleTasks(ctx, true, life);
        }

        @Override
        public void onExit() {
            ctx.announceFiresLost(true);
        }

        @Override
        public void handle(ClusterFsmEvent event, TransitionRequest<SchedulerState, ClusterFsmEvent> tx) {
            switch (event) {
                case ClusterFsmEvent.LeaderChange lc -> {
                    if (!lc.localIsLeader()) {
                        tx.transitionTo(ctx.following);
                    }
                }
                case ClusterFsmEvent.QuorumDisappeared _ -> tx.transitionTo(ctx.dormant);
                case ClusterFsmEvent.Shutdown _ -> tx.transitionTo(ctx.stopped);
                default -> tx.ignore();
            }
        }
    }

    record Stopped(Context ctx) implements SchedulerState {
        private static final Logger log = LoggerFactory.getLogger(Stopped.class);

        @Override
        public void onEntry() {
            log.info("Node {} entering Stopped — all scheduled tasks cancelled", ctx.self);
            ctx.stateWrites.stop();
            ctx.announceFiresLost(false);
        }

        @Override
        public void handle(ClusterFsmEvent event, TransitionRequest<SchedulerState, ClusterFsmEvent> tx) {
            tx.ignore();
        }
    }

    final class RegistryListener {
        private final Context ctx;
        private final Fsm<SchedulerState, ClusterFsmEvent> fsm;

        RegistryListener(Context ctx, Fsm<SchedulerState, ClusterFsmEvent> fsm) {
            this.ctx = ctx;
            this.fsm = fsm;
        }

        void onChange(ScheduledTaskKey key, Option<ScheduledTask> taskOption) {
            taskOption.onPresent(task -> handleTaskAdded(key, task)).onEmpty(() -> handleTaskRemoved(key));
        }

        /// Absorb: the cancel and the generations captured. Reaction (behind the engine-alive gate): the arm, under U2.
        private void handleTaskAdded(ScheduledTaskKey key, ScheduledTask task) {
            var keyGeneration = TaskOps.cancelTimer(ctx, key);

            ctx.react.get().react("ScheduledTask arm", () -> armIfCurrent(key, task, keyGeneration));
        }

        private void armIfCurrent(ScheduledTaskKey key, ScheduledTask task, long keyGeneration) {
            ctx.timerGenerations.compute(key, (_, current) -> armUnderGuard(key, task, keyGeneration, current));
        }

        /// The state and the lifetime of its entry are read ONCE, as one value (#1191): a state read here and a lifetime read
        /// separately could belong to two different entries, and the timer would be armed for a state that is gone. Armed
        /// through that entry's lifetime, an arm that loses the race to the state's exit is refused.
        private Long armUnderGuard(ScheduledTaskKey key, ScheduledTask task, long keyGeneration, Long current) {
            var entered = fsm.entered();

            if (current != null && current == keyGeneration && shouldRunIn(entered.state(), task)) {
                TaskOps.startTimer(ctx, key, task, entered.lifetime());
            }

            return current;
        }

        private void handleTaskRemoved(ScheduledTaskKey key) {
            TaskOps.cancelTimer(ctx, key);
            TaskOps.clearOpenConditions(ctx, key, fsm.current() instanceof Leading);
        }

        private boolean shouldRunIn(SchedulerState state, ScheduledTask task) {
            if (! (state instanceof Following || state instanceof Leading)) {
                return false;
            }

            return TaskOps.eligible(ctx, task, state instanceof Leading);
        }
    }

    final class TaskOps {
        private static final Logger log = LoggerFactory.getLogger(TaskOps.class);

        private TaskOps() {}

        /// Where a task runs (#272 R12, #273 item 1). ALL-mode = every node that HOSTS the slice and is
        /// not draining — a non-hosting node has no bridge to fire through and used to write a failure
        /// state every interval; a draining node must stop firing. SINGLE-mode = the leader, hosting or
        /// not: the fire is a `Unit` fire-and-forget the invoker can encode without a local bridge.
        /// An execution mode this node cannot read runs nowhere (#964, fail closed).
        static boolean eligible(Context ctx, ScheduledTask task, boolean leader) {
            if (task.paused()) {
                return false;
            }

            return switch (task.executionMode()) {
                case ALL -> hostingAndNotDraining(ctx, task);
                case SINGLE -> leader;
                case UNKNOWN -> false;
            };
        }

        /// #1469: the first reason `task` is not firing on this node in `state`, or empty when it is eligible AND its timer
        /// is armed. The checks mirror [#eligible] term for term, so a task reported eligible here is one `eligible` lets
        /// through; the scheduler's own state comes first because nothing else matters while it is Dormant or Stopped.
        static Option<Ineligibility> ineligibility(Context ctx, ScheduledTask task, SchedulerState state) {
            return switch (state) {
                case Dormant _ -> Option.some(Ineligibility.SCHEDULER_DORMANT);
                case Stopped _ -> Option.some(Ineligibility.SCHEDULER_STOPPED);
                case Following _ -> taskIneligibility(ctx, task, false);
                case Leading _ -> taskIneligibility(ctx, task, true);
            };
        }

        private static Option<Ineligibility> taskIneligibility(Context ctx, ScheduledTask task, boolean leader) {
            if (task.paused()) {
                return Option.some(Ineligibility.PAUSED);
            }

            return switch (task.executionMode()) {
                case UNKNOWN -> Option.some(Ineligibility.UNKNOWN_MODE);
                case SINGLE -> leader
                               ? timerArmed(ctx, task)
                               : Option.some(Ineligibility.NOT_LEADER);
                case ALL -> allModeIneligibility(ctx, task);
            };
        }

        private static Option<Ineligibility> allModeIneligibility(Context ctx, ScheduledTask task) {
            if (ctx.draining.get()) {
                return Option.some(Ineligibility.DRAINING);
            }

            return ctx.invoker.hasLocalSlice(task.artifact())
                   ? timerArmed(ctx, task)
                   : Option.some(Ineligibility.NOT_HOSTING);
        }

        private static Option<Ineligibility> timerArmed(Context ctx, ScheduledTask task) {
            var key = ScheduledTaskKey.scheduledTaskKey(task.configSection(), task.artifact(), task.methodName());

            return isArmed(ctx, key)
                   ? Option.none()
                   : Option.some(Ineligibility.TIMER_ARM_FAILED);
        }

        /// The key has a timer its state has not ended: a handle the state's lifetime cancelled does not count (#1191).
        static boolean isArmed(Context ctx, ScheduledTaskKey key) {
            return Option.option(ctx.activeTimers.get(key))
                         .filter(handle -> !handle.isCancelled())
                         .isPresent();
        }

        static boolean hostingAndNotDraining(Context ctx, ScheduledTask task) {
            return ! ctx.draining.get() && ctx.invoker.hasLocalSlice(task.artifact());
        }

        /// Fire-time re-check for ALL-mode: hosting can end (the slice unloaded while other replicas keep
        /// the cluster-scoped task key alive) and draining can begin between timer registration and a
        /// tick. A tick that is no longer eligible is skipped without any state write.
        private static boolean shouldFire(Context ctx, ScheduledTask task) {
            return task.executionMode() != ExecutionMode.ALL || hostingAndNotDraining(ctx, task);
        }

        static void startEligibleTasks(Context ctx, boolean leader, OwnerLifetime life) {
            ctx.registry.allTasks()
                        .stream()
                        .filter(task -> eligible(ctx, task, leader))
                        .forEach(task -> {
                                     var key = ScheduledTaskKey.scheduledTaskKey(task.configSection(),
                                                                                 task.artifact(),
                                                                                 task.methodName());

                                     if (!isArmed(ctx, key)) {
                                         startTimer(ctx, key, task, life);
                                     }
                                 });
        }

        /// Arms the key's timer through `life`, the lifetime of the state the caller is acting for (#1191). A lifetime that has
        /// ended refuses the arm and the map is left as it was.
        static void startTimer(Context ctx, ScheduledTaskKey key, ScheduledTask task, OwnerLifetime life) {
            if (task.isInterval()) {
                startIntervalTimer(ctx, key, task, life);
            } else if (task.isCron()) {
                startCronTimer(ctx, key, task, life);
            }
        }

        private static void startIntervalTimer(Context ctx,
                                               ScheduledTaskKey key,
                                               ScheduledTask task,
                                               OwnerLifetime life) {
            IntervalParser.parse(task.interval())
                          .onSuccess(interval -> scheduleAtFixedRate(ctx, key, task, interval, life))
                          .onFailure(cause -> log.warn("Failed to parse interval '{}' for task {}: {}",
                                                       task.interval(),
                                                       key,
                                                       cause.message()));
        }

        private static void scheduleAtFixedRate(Context ctx,
                                                ScheduledTaskKey key,
                                                ScheduledTask task,
                                                TimeSpan interval,
                                                OwnerLifetime life) {
            var handle = life.scheduleAtFixedRate(_ -> fireFixedRate(ctx, key, task, interval), interval);

            replaceTimer(ctx, key, handle);
            log.info("Started scheduled task {} with interval {}", key, task.interval());
        }

        /// Fixed-rate ticks are wall-clock driven ([OwnerLifetime#scheduleAtFixedRate] does not wait
        /// for the prior invocation to settle), so a slow invocation can still be running when the next
        /// tick fires. `ctx.inFlight` is an atomic try-claim guard: a tick that finds the key already
        /// claimed skips this fire (recording the skip in state) instead of running concurrently with
        /// the in-progress invocation.
        private static void fireFixedRate(Context ctx, ScheduledTaskKey key, ScheduledTask task, TimeSpan interval) {
            if (!shouldFire(ctx, task)) {
                return;
            }

            if (!ctx.claim(key)) {
                ctx.tickSkipped(key);
                recordSkippedOverlap(ctx, task);

                return;
            }

            LongSupplier nextFireAt = () -> Time.millis() + interval.millis();

            fire(ctx, task, nextFireAt).onResultRun(() -> ctx.release(key));
        }

        /// ALL-mode runs independently on every node (`Following` + `Leading`), so a shared,
        /// no-node key would have every node clobber the same counter row (#841). Scoping the key
        /// by `ctx.self()` gives each node its own row. SINGLE-mode runs on exactly one node at a
        /// time (the leader) — leadership can change hands, but only one node ever writes at a
        /// given moment, so the pre-#841 global (no-node) key is kept unchanged.
        private static ScheduledTaskStateKey stateKeyFor(Context ctx, ScheduledTask task) {
            return task.executionMode() == ExecutionMode.ALL
                   ? ScheduledTaskStateKey.scheduledTaskStateKey(task.configSection(),
                                                                 task.artifact(),
                                                                 task.methodName(),
                                                                 ctx.self)
                   : ScheduledTaskStateKey.scheduledTaskStateKey(task.configSection(),
                                                                 task.artifact(),
                                                                 task.methodName());
        }

        static void recordSkippedOverlap(Context ctx, ScheduledTask task) {
            var key = stateKeyFor(ctx, task);
            var skippedAt = Time.millis();

            ctx.stateWrites.submit(key,
                                   Option.none(),
                                   prior -> Option.some(ScheduledTaskStateValue.skippedOverlapState(prior, skippedAt)));
            // Per tick, so debug: the operator is told once per in-flight fire (ScheduledFireObserver), not once per tick.
            log.debug("Scheduled task {}.{} skipped fire: previous execution still in flight",
                      task.configSection(),
                      task.methodName().name());
        }

        private static void startCronTimer(Context ctx, ScheduledTaskKey key, ScheduledTask task, OwnerLifetime life) {
            CronExpression.parse(task.cron())
                          .onSuccess(cron -> scheduleNextCronFire(ctx, key, task, cron, life))
                          .onFailure(cause -> log.warn("Failed to parse cron '{}' for task {}: {}",
                                                       task.cron(),
                                                       key,
                                                       cause.message()));
        }

        private static void scheduleNextCronFire(Context ctx,
                                                 ScheduledTaskKey key,
                                                 ScheduledTask task,
                                                 CronExpression cron,
                                                 OwnerLifetime life) {
            cron.delayUntilNext(Time.instant())
                .onSuccess(delay -> registerCronFire(ctx, key, task, cron, life, delay))
                .onFailure(cause -> log.warn("Failed to compute next cron fire for task {}: {}",
                                             key,
                                             cause.message()));
        }

        private static void registerCronFire(Context ctx,
                                             ScheduledTaskKey key,
                                             ScheduledTask task,
                                             CronExpression cron,
                                             OwnerLifetime life,
                                             TimeSpan delay) {
            var handle = life.schedule(next -> executeCronTask(ctx, key, task, cron, next), delay);

            replaceTimer(ctx, key, handle);
            log.info("Scheduled cron task {} next fire in {}ms", key, delay.millis());
        }

        /// Cron re-schedules only AFTER the invocation settles (via [Promise#onResultRun]) — one-shot
        /// timers cannot overlap THEMSELVES by construction, so cron never raced its own next fire.
        /// It CAN still overlap a manual trigger on the same key (`ScheduledTaskRoutes#triggerTask`),
        /// so this claims/releases `ctx.inFlight` too — the same guard `fireFixedRate` uses — purely so
        /// that guard is accurate for cron tasks: a claim taken here is visible to [#tryClaim], and a
        /// claim taken by a manual trigger is visible here. A skip re-arms immediately (cron has no
        /// other trigger to resume it) and is recorded the same way an overlapping fixed-rate tick is.
        ///
        /// Every re-arm goes through `life`, the lifetime this fire was scheduled on and the body received (#1191), never the
        /// scheduler's current one: a fire that settles after its state ended re-arms nothing, and cannot reach the lifetime
        /// of a later state. The `isArmed` check stays for its own job: a key cancelled while its fire was in flight (task
        /// removed or changed) is not re-armed.
        /// Package-private (not `private`) so `ScheduledTaskManagerTest` can drive it directly with a
        /// real `Context` and `CronExpression` — cron's minute-granularity `delayUntilNext` makes
        /// waiting on a real timer tick impractically slow for a unit test.
        static void executeCronTask(Context ctx,
                                    ScheduledTaskKey key,
                                    ScheduledTask task,
                                    CronExpression cron,
                                    OwnerLifetime life) {
            if (!shouldFire(ctx, task)) {
                scheduleNextCronFire(ctx, key, task, cron, life);

                return;
            }

            if (!ctx.claim(key)) {
                ctx.tickSkipped(key);
                recordSkippedOverlap(ctx, task);
                scheduleNextCronFire(ctx, key, task, cron, life);

                return;
            }

            LongSupplier nextFireAt = () -> nextCronFireAt(cron);

            fire(ctx, task, nextFireAt).onResultRun(() -> {
                ctx.release(key);
                if (isArmed(ctx, key)) {
                    scheduleNextCronFire(ctx, key, task, cron, life);
                }
            });
        }

        /// Computed lazily, AFTER invoke settles: computing this eagerly (before invoke) would report
        /// the WRONG next match whenever the invocation runs longer than the interval between cron
        /// matches. `0` on parse failure mirrors the pre-existing warn-only defense-in-depth fallback in
        /// [#startCronTimer] — activation-time validation (`NodeDeploymentState`) is the real gate.
        ///
        /// **Clock source is NODE-LOCAL (#273 item 3, documented rather than changed).** `Time.instant()`
        /// is this JVM's wall clock, read as UTC by [CronExpression]; there is no cluster clock and the
        /// HLC is not consulted. So an ALL-mode cron fires on each node at that node's own reading of
        /// the boundary — skew between nodes is skew between their fires — and a SINGLE-mode cron uses
        /// the leader's clock, so a leader change moves the reference clock along with the timer. A
        /// clock that steps across a minute boundary on one node can fire that boundary twice or skip
        /// it once on that node; nothing here detects it.
        private static long nextCronFireAt(CronExpression cron) {
            var now = Time.instant();

            return cron.delayUntilNext(now)
                       .map(delay -> now.toEpochMilli() + delay.millis())
                       .or(0L);
        }

        /// A fire of a task this node has already claimed in process (`ctx.inFlight`): the durable claim is taken before the
        /// run (#1155). When another holder's claim stands, the tick is a skipped overlap, recorded like the in-process one;
        /// otherwise the task runs, and the claim is given up when it settles.
        static Promise<Unit> fire(Context ctx, ScheduledTask task, LongSupplier nextFireAtSupplier) {
            return ctx.claims.acquire(task)
                             .flatMap(claim -> claim.map(ticket -> executeTask(ctx, task, ticket, nextFireAtSupplier))
                                                    .or(() -> skippedForClaim(ctx, task)));
        }

        private static Promise<Unit> skippedForClaim(Context ctx, ScheduledTask task) {
            recordSkippedOverlap(ctx, task);

            return Promise.success(Unit.unit());
        }

        private static Promise<Unit> executeTask(Context ctx,
                                                 ScheduledTask task,
                                                 ScheduledTaskClaims.Ticket ticket,
                                                 LongSupplier nextFireAtSupplier) {
            var firedAt = Time.millis();
            var key = ScheduledTaskKey.scheduledTaskKey(task.configSection(), task.artifact(), task.methodName());
            var invocation = ctx.invoker.invokeAwaitingCompletion(task.artifact(),
                                                                  task.methodName(),
                                                                  Unit.unit(),
                                                                  ctx.completionBound)
                                        .onSuccess(_ -> ctx.noteOutcome(key, "executed"))
                                        .onFailure(cause -> ctx.noteOutcome(key,
                                                                            cause instanceof SliceInvokerError.CompletionUnknown
                                                                            ? "unknown"
                                                                            : "failed"));

            return settleThroughClaim(ctx, task, ticket, invocation, nextFireAtSupplier, firedAt);
        }

        /// The fire's outcome is recorded only if its claim release lands: a release the applier refused means another leader
        /// overrode the claim while this run was going, and that leader's run is the recorded one. The returned promise settles
        /// as the invocation did, after the release, so the in-process claim is not given up before the durable one, and after
        /// the outcome is queued, so the outcomes of one task are queued in the order its fires ran.
        private static Promise<Unit> settleThroughClaim(Context ctx,
                                                        ScheduledTask task,
                                                        ScheduledTaskClaims.Ticket ticket,
                                                        Promise<Unit> invocation,
                                                        LongSupplier nextFireAtSupplier,
                                                        long firedAt) {
            var settled = Promise.<Unit> promise();

            invocation.onResult(result -> ticket.release()
                                                .map(landed -> recordWhenLanded(ctx,
                                                                                task,
                                                                                result,
                                                                                landed,
                                                                                ticket.claims(),
                                                                                nextFireAtSupplier,
                                                                                firedAt))
                                                .onResultRun(() -> settled.resolve(result)));

            return settled;
        }

        private static Unit recordWhenLanded(Context ctx,
                                             ScheduledTask task,
                                             Result<Unit> result,
                                             boolean landed,
                                             Option<ScheduledTaskClaims.OwnRun> claims,
                                             LongSupplier nextFireAtSupplier,
                                             long firedAt) {
            if (landed) {
                result.onSuccess(_ -> writeSuccessState(ctx,
                                                        task,
                                                        claims,
                                                        nextFireAtSupplier.getAsLong(),
                                                        firedAt))
                      .onFailure(cause -> recordFailedFire(ctx,
                                                           task,
                                                           cause,
                                                           claims,
                                                           nextFireAtSupplier.getAsLong(),
                                                           firedAt));
            }

            return Unit.unit();
        }

        /// A fire that ended without a success. A timeout of a REMOTE fire ([SliceInvokerError.CompletionUnknown]) says
        /// nothing about the callee: the outcome is UNKNOWN, recorded as such and counted neither as an execution nor as a
        /// failure. Every other failure (a failure response, a departed node, a request that could not be sent) is one.
        private static void recordFailedFire(Context ctx,
                                             ScheduledTask task,
                                             Cause cause,
                                             Option<ScheduledTaskClaims.OwnRun> claims,
                                             long nextFireAt,
                                             long firedAt) {
            if (cause instanceof SliceInvokerError.CompletionUnknown unknown) {
                var written = new AtomicReference<ScheduledTaskStateValue>();

                writeUnknownOutcomeState(ctx, task, claims, cause.message(), nextFireAt, firedAt, written);
                unknown.lateOutcome()
                       .onSuccess(_ -> resolveLate(ctx, task, written, ScheduledTaskStateValue::lateSuccessState))
                       .onFailure(late -> resolveLate(ctx,
                                                      task,
                                                      written,
                                                      (base, fired) -> lateFailure(task, base, fired, late)));
            } else {
                handleTaskFailure(ctx, task, claims, cause.message(), nextFireAt, firedAt);
            }
        }

        /// The outcome of a manual run, queued like a fire's: success, failure, or UNKNOWN with its late answer to follow. The
        /// failure message is the one meant for clients.
        static Promise<ScheduledTaskStateValue> recordManualOutcome(Context ctx,
                                                                    ScheduledTask task,
                                                                    Option<ScheduledTaskClaims.OwnRun> claims,
                                                                    Result<Unit> outcome,
                                                                    long firedAt) {
            var written = new AtomicReference<ScheduledTaskStateValue>();
            var recorded = ctx.stateWrites.submitAnswered(stateKeyFor(ctx, task),
                                                          claims,
                                                          prior -> Option.some(manualRow(prior, outcome, firedAt)).onPresent(written::set));

            outcome.onFailure(cause -> resolveManualLate(ctx, task, cause, written));

            return recorded.map(_ -> written.get());
        }

        private static ScheduledTaskStateValue manualRow(Option<ScheduledTaskStateValue> prior,
                                                         Result<Unit> outcome,
                                                         long firedAt) {
            return outcome.fold(cause -> manualFailureRow(prior, cause, firedAt),
                                _ -> ScheduledTaskStateValue.successState(prior, 0, firedAt));
        }

        /// A timeout of a REMOTE run says nothing about the callee: UNKNOWN, neither an execution nor a failure (#1723).
        private static ScheduledTaskStateValue manualFailureRow(Option<ScheduledTaskStateValue> prior,
                                                                Cause cause,
                                                                long firedAt) {
            return cause instanceof SliceInvokerError.CompletionUnknown
                   ? ScheduledTaskStateValue.unknownOutcomeState(prior, 0, firedAt)
                   : ScheduledTaskStateValue.failureState(prior, 0, firedAt, cause.clientMessage());
        }

        @Contract
        private static void resolveManualLate(Context ctx,
                                              ScheduledTask task,
                                              Cause cause,
                                              AtomicReference<ScheduledTaskStateValue> written) {
            if (cause instanceof SliceInvokerError.CompletionUnknown unknown) {
                unknown.lateOutcome()
                       .onSuccess(_ -> resolveLate(ctx, task, written, ScheduledTaskStateValue::lateSuccessState))
                       .onFailure(late -> resolveLate(ctx,
                                                      task,
                                                      written,
                                                      (base, run) -> ScheduledTaskStateValue.lateFailureState(base,
                                                                                                              run,
                                                                                                              late.clientMessage())));
            }
        }

        private static ScheduledTaskStateValue lateFailure(ScheduledTask task,
                                                           ScheduledTaskStateValue base,
                                                           ScheduledTaskStateValue written,
                                                           Cause late) {
            log.warn("Scheduled task {}.{} failed (late response): {}",
                     task.configSection(),
                     task.methodName().name(),
                     late.message());

            return ScheduledTaskStateValue.lateFailureState(base, written, late.message());
        }

        private static void handleTaskFailure(Context ctx,
                                              ScheduledTask task,
                                              Option<ScheduledTaskClaims.OwnRun> claims,
                                              String message,
                                              long nextFireAt,
                                              long firedAt) {
            log.warn("Scheduled task {}.{} failed: {}",
                     task.configSection(),
                     task.methodName().name(),
                     message);
            writeFailureState(ctx, task, claims, message, nextFireAt, firedAt);
        }

        /// The state writes of a fire's own outcome (success, failure, unknown) are bound to the claim the fire took (`claims`):
        /// the applier refuses one made after another leader's acquisition is committed, so a superseded fire cannot overwrite
        /// the row of the fire that replaced it (#1155). The late resolution of an UNKNOWN outcome ([#resolveLate]) is not
        /// bound, on purpose: it normally arrives after the claim has moved on. It is a compare-and-set on the committed row
        /// instead ([ScheduledClaimStore#resolveLate]). Accepted limit: if another write of the same task is in flight at that
        /// moment, it can put the outcome back to UNKNOWN and drop the late answer's counters; the warning then stays open
        /// until the next run of the task completes. The task's schedule is not affected.
        private static void writeSuccessState(Context ctx,
                                              ScheduledTask task,
                                              Option<ScheduledTaskClaims.OwnRun> claims,
                                              long nextFireAt,
                                              long firedAt) {
            ctx.stateWrites.submit(stateKeyFor(ctx, task), claims, prior -> successRow(task, prior, nextFireAt, firedAt));
        }

        private static Option<ScheduledTaskStateValue> successRow(ScheduledTask task,
                                                                  Option<ScheduledTaskStateValue> prior,
                                                                  long nextFireAt,
                                                                  long firedAt) {
            logOutcomeTransitionOut(task, prior);

            return Option.some(ScheduledTaskStateValue.successState(prior, nextFireAt, firedAt));
        }

        private static void writeFailureState(Context ctx,
                                              ScheduledTask task,
                                              Option<ScheduledTaskClaims.OwnRun> claims,
                                              String message,
                                              long nextFireAt,
                                              long firedAt) {
            ctx.stateWrites.submit(stateKeyFor(ctx, task),
                                   claims,
                                   prior -> failureRow(task, prior, message, nextFireAt, firedAt));
        }

        private static Option<ScheduledTaskStateValue> failureRow(ScheduledTask task,
                                                                  Option<ScheduledTaskStateValue> prior,
                                                                  String message,
                                                                  long nextFireAt,
                                                                  long firedAt) {
            logOutcomeTransitionOut(task, prior);

            return Option.some(ScheduledTaskStateValue.failureState(prior, nextFireAt, firedAt, message));
        }

        /// The outcome is UNKNOWN (#1723). Logged ONCE per transition into the unknown state, not per fire: a task that
        /// keeps timing out is counted in `completionTimeouts`, and the log line says so; the line for leaving the state is
        /// [#logOutcomeTransitionOut]. `written` receives the row this fire was recorded in, for its late answer.
        private static void writeUnknownOutcomeState(Context ctx,
                                                     ScheduledTask task,
                                                     Option<ScheduledTaskClaims.OwnRun> claims,
                                                     String message,
                                                     long nextFireAt,
                                                     long firedAt,
                                                     AtomicReference<ScheduledTaskStateValue> written) {
            ctx.stateWrites.submit(stateKeyFor(ctx, task),
                                   claims,
                                   prior -> unknownRow(task, prior, message, nextFireAt, firedAt).onPresent(written::set));
        }

        private static Option<ScheduledTaskStateValue> unknownRow(ScheduledTask task,
                                                                  Option<ScheduledTaskStateValue> prior,
                                                                  String message,
                                                                  long nextFireAt,
                                                                  long firedAt) {
            if (!prior.map(ScheduledTaskStateValue::outcomeUnknown).or(false)) {
                log.warn("Scheduled task {}.{} outcome UNKNOWN: {} (not counted as an execution or a failure; further unknown"
                        + " outcomes are counted in the task state, not logged, until a fire completes)",
                         task.configSection(),
                         task.methodName().name(),
                         message);
            }

            return Option.some(ScheduledTaskStateValue.unknownOutcomeState(prior, nextFireAt, firedAt));
        }

        /// A late answer for the fire recorded in `written`, applied to the COMMITTED row by compare-and-set
        /// ([ScheduledClaimStore#resolveLate]) after the writes queued before it have settled, that fire's own among them: a
        /// newer fire's outcome and counters stand. A row that is gone has nothing to resolve. One that cannot be recorded is
        /// a lost write ([ScheduledStateWrites]): the old fire's counters stay incomplete and, if it is still the newest fire,
        /// its outcome stays UNKNOWN.
        private static void resolveLate(Context ctx,
                                        ScheduledTask task,
                                        AtomicReference<ScheduledTaskStateValue> written,
                                        BinaryOperator<ScheduledTaskStateValue> resolution) {
            var key = stateKeyFor(ctx, task);

            ctx.stateWrites.submitLate(key, () -> attemptLate(ctx, task, key, written.get(), resolution));
        }

        private static Promise<Unit> attemptLate(Context ctx,
                                                 ScheduledTask task,
                                                 ScheduledTaskStateKey key,
                                                 ScheduledTaskStateValue fired,
                                                 BinaryOperator<ScheduledTaskStateValue> resolution) {
            return ctx.claimStore.resolveLate(key,
                                              fired,
                                              base -> resolution.apply(base, fired))
                                 .onSuccess(applied -> applied.onPresent(row -> logLateRecorded(task, row)))
                                 .mapToUnit();
        }

        private static void logLateRecorded(ScheduledTask task, ScheduledClaimStore.LateResolved applied) {
            if (applied.base().outcomeUnknown() && !applied.resolved().outcomeUnknown()) {
                log.info("Scheduled task {}.{} outcome known again: the unknown fire was answered late",
                         task.configSection(),
                         task.methodName().name());
            }
        }

        /// The task is gone: an open UNKNOWN condition ends with it, so a task registered again under the same key starts
        /// with a fresh condition instead of inheriting an UNKNOWN (#1723). The counters, the sequence and the history
        /// stay; only the unknown outcome is cleared, and that committed change is what tells the operator
        /// (`task-removed`). This node's own ALL-mode row is cleared by this node; the unscoped SINGLE-mode row, shared by
        /// every node, only by the leader.
        static void clearOpenConditions(Context ctx, ScheduledTaskKey key, boolean leader) {
            clearOpenCondition(ctx,
                               ScheduledTaskStateKey.scheduledTaskStateKey(key.configSection(),
                                                                           key.artifact(),
                                                                           key.methodName(),
                                                                           ctx.self));
            if (leader) {
                clearOpenCondition(ctx,
                                   ScheduledTaskStateKey.scheduledTaskStateKey(key.configSection(),
                                                                               key.artifact(),
                                                                               key.methodName()));
                // The SINGLE-mode claim row is the leader's, and goes with the task (#1155).
                ctx.claims.forget(key);
            }
        }

        /// The leader closes the open UNKNOWN of the per-node rows `departed` was firing (`node-departed`).
        static void closeDepartedNodeRows(Context ctx, NodeId departed, boolean leader) {
            if (!leader) {
                return;
            }

            ctx.registry.allTasks()
                        .stream()
                        .filter(task -> task.executionMode() == ExecutionMode.ALL)
                        .map(task -> ScheduledTaskStateKey.scheduledTaskStateKey(task.configSection(),
                                                                                 task.artifact(),
                                                                                 task.methodName(),
                                                                                 departed))
                        .forEach(stateKey -> closeUnknown(ctx, stateKey, ScheduledTaskStateValue::nodeDepartedState));
        }

        private static void clearOpenCondition(Context ctx, ScheduledTaskStateKey stateKey) {
            closeUnknown(ctx, stateKey, ScheduledTaskStateValue::conditionClearedState);
        }

        /// Queued behind the writes of that row, so an UNKNOWN still in flight or waiting is closed too. A row whose outcome is
        /// not unknown by then is left alone.
        private static void closeUnknown(Context ctx,
                                         ScheduledTaskStateKey stateKey,
                                         UnaryOperator<ScheduledTaskStateValue> closed) {
            ctx.stateWrites.submit(stateKey,
                                   Option.none(),
                                   prior -> prior.map(row -> row.outcomeUnknown()
                                                             ? closed.apply(row)
                                                             : row));
        }

        /// A fire that completed (success or failure) after the task had been UNKNOWN: the outcome is known again.
        private static void logOutcomeTransitionOut(ScheduledTask task, Option<ScheduledTaskStateValue> prior) {
            if (prior.map(state -> ScheduledTaskStateValue.OUTCOME_UNKNOWN.equals(state.lastOutcome())).or(false)) {
                log.info("Scheduled task {}.{} outcome known again: a fire completed",
                         task.configSection(),
                         task.methodName().name());
            }
        }

        /// #273: drop this node's ALL-mode timers (SINGLE-mode timers, leader-owned, stay). The count is
        /// logged rather than returned: it is the node's only operator-visible evidence that the drain
        /// reached the scheduler, and `ScheduledTaskDrainWiringBootTest` reads this line to pin that the
        /// real `DrainProcedure.initiate` gets here.
        static void cancelAllModeTimers(Context ctx) {
            // Materialised, not `peek`-counted: `count()` is permitted to skip a pipeline whose size it
            // can derive, which would cancel nothing while still reporting a plausible number.
            var keys = ctx.registry.allTasks()
                                   .stream()
                                   .filter(task -> task.executionMode() == ExecutionMode.ALL)
                                   .map(task -> ScheduledTaskKey.scheduledTaskKey(task.configSection(),
                                                                                  task.artifact(),
                                                                                  task.methodName()))
                                   .toList();

            keys.forEach(key -> cancelTimer(ctx, key));
            log.info("Drain initiated on {} — cancelled {} ALL-mode scheduled timer(s); ALL-mode fires stop here",
                     ctx.self.id(),
                     keys.size());
        }

        /// Cancels the key's timer and bumps its generation in one `compute` (U2); returns the new generation.
        static long cancelTimer(Context ctx, ScheduledTaskKey key) {
            return ctx.timerGenerations.compute(key, (_, generation) -> cancelUnderGuard(ctx, key, generation));
        }

        private static Long cancelUnderGuard(Context ctx, ScheduledTaskKey key, Long generation) {
            Option.option(ctx.activeTimers.remove(key)).onPresent(handle -> cancelHandle(key, handle));

            return generation == null
                   ? 1L
                   : generation + 1;
        }

        private static void cancelHandle(ScheduledTaskKey key, OwnerLifetime.Handle handle) {
            handle.cancel();
            log.debug("Cancelled scheduled task timer: {}", key);
        }

        /// Stores the key's new timer and cancels the one it replaces. A handle that is already cancelled was refused by an
        /// ended lifetime (#1191): the map is left as it was, so a late arm for a state that is gone can neither show as an
        /// armed timer nor cancel the timer a later state armed for the same key. The check and the store are one `compute`.
        static void replaceTimer(Context ctx, ScheduledTaskKey key, OwnerLifetime.Handle handle) {
            ctx.activeTimers.compute(key, (_, prior) -> supersede(key, prior, handle));
        }

        private static OwnerLifetime.Handle supersede(ScheduledTaskKey key,
                                                      OwnerLifetime.Handle prior,
                                                      OwnerLifetime.Handle handle) {
            if (handle.isCancelled()) {
                log.debug("Refused scheduled task timer for key {} (its state's lifetime has ended)", key);

                return prior;
            }

            if (prior != null && prior != handle) {
                prior.cancel();
                log.debug("Replaced scheduled task timer for key {} (prior timer cancelled)", key);
            }

            return handle;
        }
    }

    record ScheduledTaskManagerAdapter(Context ctx, Fsm<SchedulerState, ClusterFsmEvent> fsm) implements ScheduledTaskManager {
        private static final Logger log = LoggerFactory.getLogger(ScheduledTaskManagerAdapter.class);

        @Override
        public void onLeaderChange(LeaderChange leaderChange) {
            fsm.dispatch(new ClusterFsmEvent.LeaderChange(leaderChange.leaderId(), leaderChange.localNodeIsLeader()));
        }

        @Override
        public void onQuorumStateChange(ClusterStateNotification notification) {
            if (!notification.advanceSequence(ctx.quorumSequence)) {
                log.info("Node {} scheduler ignoring stale ClusterStateNotification: {}", ctx.self, notification);

                return;
            }

            logQuorumNotification(notification);
            if (notification.state() == ClusterStateNotification.State.ACTIVE) {
                fsm.dispatch(new ClusterFsmEvent.QuorumEstablished());
            } else {
                fsm.dispatch(new ClusterFsmEvent.QuorumDisappeared());
            }
        }

        /// #1469: a notification that is not ACTIVE leaves (or keeps) the scheduler Dormant, where nothing fires.
        private void logQuorumNotification(ClusterStateNotification notification) {
            if (notification.state() == ClusterStateNotification.State.ACTIVE) {
                log.info("Node {} scheduler received ClusterStateNotification: {}", ctx.self, notification);
            } else {
                log.warn("Node {} scheduler received ClusterStateNotification: {} — no quorum, no scheduled task fires",
                         ctx.self,
                         notification);
            }
        }

        @Override
        public Option<Ineligibility> ineligibilityOf(ScheduledTask task) {
            return TaskOps.ineligibility(ctx, task, fsm.current());
        }

        @Override
        public SchedulerPhase schedulerPhase() {
            return switch (fsm.current()) {
                case Dormant _ -> SchedulerPhase.DORMANT;
                case Following _ -> SchedulerPhase.FOLLOWING;
                case Leading _ -> SchedulerPhase.LEADING;
                case Stopped _ -> SchedulerPhase.STOPPED;
            };
        }

        @Override
        public void onNodeRemoved(MembershipDecision.NodeRemoved event) {
            TaskOps.closeDepartedNodeRows(ctx, event.nodeId(), fsm.current() instanceof Leading);
        }

        @Override
        public void onNodeDecommissioned(MembershipDecision.NodeDecommissioned event) {
            TaskOps.closeDepartedNodeRows(ctx, event.nodeId(), fsm.current() instanceof Leading);
        }

        @Override
        public void onDrainInitiated() {
            if (ctx.draining.compareAndSet(false, true)) {
                TaskOps.cancelAllModeTimers(ctx);
            }
        }

        @Override
        public Unit installReactExecutor(ReactExecutor executor) {
            ctx.react.set(executor);

            return Unit.unit();
        }

        @Override
        public int activeTimerCount() {
            return (int) ctx.activeTimers.values()
                                         .stream()
                                         .filter(handle -> !handle.isCancelled())
                                         .count();
        }

        @Override
        public TimeSpan completionBound() {
            return ctx.completionBound;
        }

        @Override
        public boolean tryClaim(ScheduledTaskKey key) {
            return ctx.claim(key);
        }

        @Override
        public void release(ScheduledTaskKey key) {
            ctx.release(key);
        }

        @Override
        public Promise<Option<ManualClaim>> claimForManualRun(ScheduledTask task) {
            var key = ScheduledTaskKey.scheduledTaskKey(task.configSection(), task.artifact(), task.methodName());

            return ctx.claim(key)
                   ? ctx.claims.acquire(task)
                               .map(ticket -> heldBy(task, key, ticket))
                   : Promise.success(Option.none());
        }

        private Option<ManualClaim> heldBy(ScheduledTask task,
                                           ScheduledTaskKey key,
                                           Option<ScheduledTaskClaims.Ticket> ticket) {
            return ticket.map(held -> manualHold(task, key, held))
                         .onEmpty(() -> ctx.release(key));
        }

        private ManualClaim manualHold(ScheduledTask task, ScheduledTaskKey key, ScheduledTaskClaims.Ticket ticket) {
            return new ManualClaim() {
                @Override
                public Promise<Unit> release() {
                    return ticket.release()
                                 .onResultRun(() -> ctx.release(key))
                                 .mapToUnit();
                }

                @Override
                public Promise<ScheduledTaskStateValue> recordOutcome(Result<Unit> outcome, long firedAt) {
                    return TaskOps.recordManualOutcome(ctx, task, ticket.claims(), outcome, firedAt);
                }
            };
        }

        @Override
        public void stop() {
            fsm.dispatch(new ClusterFsmEvent.Shutdown());
        }
    }

    interface IntervalParser {
        Cause EMPTY_INTERVAL = () -> "Interval string is empty";

        Functions.Fn1<Cause, String> INVALID_INTERVAL = Causes.forOneValue("Invalid interval format: %s (expected e.g. '30s', '5m', '1h', '2d', '2w')");

        static Result<TimeSpan> parse(String interval) {
            return Verify.ensure(interval, Verify.Is::present, EMPTY_INTERVAL).flatMap(IntervalParser::parseInterval);
        }

        private static Result<TimeSpan> parseInterval(String interval) {
            var trimmed = interval.trim();

            if (trimmed.length() < 2) {
                return INVALID_INTERVAL.apply(interval).result();
            }

            var suffix = trimmed.charAt(trimmed.length() - 1);
            var numberPart = trimmed.substring(0, trimmed.length() - 1);

            return parseNumber(numberPart, interval).flatMap(value -> applyUnit(value, suffix, interval));
        }

        private static Result<Long> parseNumber(String numberPart, String original) {
            return Result.lift(() -> Long.parseLong(numberPart)).mapError(_ -> INVALID_INTERVAL.apply(original));
        }

        private static Result<TimeSpan> applyUnit(long value, char suffix, String original) {
            return switch (suffix) {
                case 's' -> Result.success(TimeSpan.timeSpan(value).seconds());
                case 'm' -> Result.success(TimeSpan.timeSpan(value).minutes());
                case 'h' -> Result.success(TimeSpan.timeSpan(value).hours());
                case 'd' -> Result.success(TimeSpan.timeSpan(value).days());
                case 'w' -> Result.success(TimeSpan.timeSpan(value * 7).days());
                default -> INVALID_INTERVAL.apply(original).result();
            };
        }
    }
}
