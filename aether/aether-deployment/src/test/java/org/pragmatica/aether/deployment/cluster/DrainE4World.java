// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.apache.logging.log4j.Level;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// The harness of the E4 reds (#3413 P13a): a real `ClusterTopologyManagerRecord`, its ledger read, ledger submit and process-liveness seams driven
/// by doubles, and a lifecycle double that records every by-id read (`instanceStatus`) and every termination. A "tick" is one await of
/// `e4Recheck()`; the knobs of the table's inputs (the ledger value, the committed source and its kind, the liveness inputs L1-L3 and the
/// recorded token, the answer of the read) are fields the scenario sets before it ticks.
///
/// Not a test class: the classes that use it are `DrainE4DeriveTest`, `DrainE4AnswerTest` and `DrainE4CallersTest`.
final class DrainE4World {
    static final NodeId SELF = nodeId("node-self").unwrap();
    static final NodeId A = nodeId("node-a").unwrap();
    static final NodeId B = nodeId("node-b").unwrap();
    static final long T0 = 7L;
    static final long T1 = 9L;
    static final String KIND = "gcp";
    static final String ID = "i-1";
    private static final Duration SETTLE = Duration.ofSeconds(10);
    static final SourceName OTHER_SOURCE = SourceName.sourceName("other").unwrap();

    private final List<Input> submits = new CopyOnWriteArrayList<>();
    /// The tenure (`drainTenure()`) in force at each submit, parallel to [#submits]: a key's epoch is the tenure it was made in.
    private final List<Long> submitEpochs = new CopyOnWriteArrayList<>();
    private final AtomicBoolean autoHealEnabled = new AtomicBoolean(true);
    private final List<String> reads = new CopyOnWriteArrayList<>();
    private final AtomicInteger terminations = new AtomicInteger();
    private final AtomicInteger sightingWrites = new AtomicInteger();
    private final AtomicReference<Option<DrainLedger>> ledger = new AtomicReference<>(Option.none());
    private final AtomicReference<Function<String, Promise<InstanceInfo>>> answer = new AtomicReference<>(DrainE4World::notFound);
    private final AtomicReference<Option<SourceName>> committedSource = new AtomicReference<>(Option.some(SourceName.DEFAULT));
    private final AtomicReference<SourceName> operatorSource = new AtomicReference<>(SourceName.DEFAULT);
    private final AtomicReference<Result<String>> sourceKind = new AtomicReference<>(Result.success(KIND));
    private final AtomicReference<List<InstanceInfo>> listing = new AtomicReference<>(List.of());
    private final AtomicReference<Set<NodeId>> swimAlive = new AtomicReference<>(Set.of());
    private final AtomicReference<Set<NodeId>> transportUp = new AtomicReference<>(Set.of());
    private final AtomicReference<Set<NodeId>> counted = new AtomicReference<>(Set.of());
    private final Map<NodeId, Long> recordedToken = new ConcurrentHashMap<>();
    private final AtomicReference<Runnable> onLivenessAsked = new AtomicReference<>(() -> {});
    /// P14c: when set, a submit is APPLIED to the ledger as the writer does (the transition function's refusal fails the submit, an unchanged step
    /// fails it as NotHeld, a changed one replaces the ledger), after [#beforeApply] ran: the window between the manager's last check and the apply.
    private final AtomicBoolean applying = new AtomicBoolean(false);
    private final AtomicReference<Runnable> beforeApply = new AtomicReference<>(() -> {});
    private final AtomicLong livenessAsks = new AtomicLong();
    /// Every read the held answer handed out, in issue order: the test completes them, the double never does.
    private final List<HeldRead> held = new CopyOnWriteArrayList<>();
    /// Reads handed out by the held answer and not yet completed by the test, and the highest that count reached.
    private final AtomicInteger outstanding = new AtomicInteger();
    private final AtomicInteger maxOutstanding = new AtomicInteger();
    /// G31 F1: the manager's own re-check timer (and the adoption tick one millisecond after every activation) runs the E4 step on its own thread, so a
    /// test that counts reads or holds one read is not the only ticker. The world keeps that timer QUIET by default: the ledger the timer's step reads
    /// is empty, so only the test's own ticks ([#tick], [#heldTick], the reap's hook) read. [#timerLive] opens it for the test of the production
    /// timer path.
    private final AtomicBoolean timerQuiet = new AtomicBoolean(true);
    /// #4414: the provider listings asked for.
    private final AtomicInteger listings = new AtomicInteger();
    /// #4414: set by [#holdFirstListing]; the first listing answers when the test says so.
    private final AtomicReference<Option<Promise<List<InstanceInfo>>>> heldListing = new AtomicReference<>(Option.none());
    /// #4414: set by [#holdReapHook], taken by the first reap hook that reads the ledger.
    private final AtomicReference<Option<HookGate>> hookGate = new AtomicReference<>(Option.none());
    /// #4414: set by [#holdTerminalHandler], taken by the next run of a reap's terminal handler.
    private final AtomicReference<Option<HookGate>> handlerGate = new AtomicReference<>(Option.none());
    /// #4414: set by [#holdTermination]: the node's termination answers when the test says so.
    private final AtomicReference<Option<Promise<Unit>>> heldTermination = new AtomicReference<>(Option.none());
    /// #4414: the confirmed-reap retirements, wherever they ran.
    private final AtomicInteger retirements = new AtomicInteger();
    /// #4414: the runs of a reap's terminal handlers, as far as [#watchReapConfirmation] and [#watchReapFailure] see them.
    private final List<String> handlersRun = new CopyOnWriteArrayList<>();
    private final ClusterTopologyManagerRecord ctm;

    private DrainE4World(boolean wireSubmit, boolean wireLiveness, boolean wireReader) {
        this(wireSubmit, wireLiveness, wireReader, ClusterTopologyManagerRecord.DEFAULT_E4_READ_TIMEOUT);
    }

    private DrainE4World(boolean wireSubmit, boolean wireLiveness, boolean wireReader, TimeSpan readTimeout) {
        ctm = newCtm(readTimeout);
        if (wireReader) {
            ctm.setDrainLedgerReader(this::ledgerSeenBy);
        }
        if (wireSubmit) {
            ctm.setDrainLedgerSubmit(this::record);
        }
        // Production always wires the retirement check (the reap of a departed node is REFUSED, and parked, without one); this world retires nothing.
        ctm.setRetirementRefusal(_ -> Option.none());
        if (wireLiveness) {
            ctm.setProcessLiveness(MembershipLiveness.membershipLiveness(counted::get,
                                                                         Set::of,
                                                                         this::swimAsked,
                                                                         node -> transportUp.get()
                                                                                            .contains(node),
                                                                         Set::of,
                                                                         () -> 5,
                                                                         _ -> Option.none())
                                                     .withTokenOf(node -> recordedToken.getOrDefault(node, 0L)));
        }
    }

    static DrainE4World drainE4World() {
        return new DrainE4World(true, true, true);
    }

    /// Everything wired, with the bound on one E4 by-id read supplied: for a test that waits the bound out.
    static DrainE4World drainE4WorldWithReadTimeout(TimeSpan readTimeout) {
        return new DrainE4World(true, true, true, readTimeout);
    }

    /// The ledger reader seam left at its unset default (it answers an empty ledger, which says nothing about a drain). Everything else is wired.
    static DrainE4World drainE4WorldWithoutLedgerReader() {
        return new DrainE4World(true, true, false);
    }

    /// The ledger submit seam left at its unset default (G3): a submit fails with the "no drain ledger writer" cause. Everything else is wired.
    static DrainE4World drainE4WorldWithoutSubmit() {
        return new DrainE4World(false, true, true);
    }

    /// The process-liveness seam left unset: E4-5 has no liveness to ask, which refuses (a grant is only ever delayed). Everything else is wired.
    static DrainE4World drainE4WorldWithoutLiveness() {
        return new DrainE4World(true, false, true);
    }

    /// The production re-check timer reads the ledger like any caller: the one test of that path (`DrainE4G31Test`, F1) opens it.
    void timerLive() {
        timerQuiet.set(false);
    }

    private Option<DrainLedger> ledgerSeenBy() {
        if (onStack("e4AfterReap")) {
            hookGate.getAndSet(Option.none())
                    .onPresent(HookGate::hold);
        }

        return timerQuiet.get() && onRecheckTimer()
               ? Option.none()
               : ledger.get();
    }

    /// The caller is the manager's re-check tick (timer or adoption): its frame is on the stack. A test thread, the reap chain and the reads'
    /// completions never carry it.
    private static boolean onRecheckTimer() {
        return StackWalker.getInstance()
                          .walk(frames -> frames.anyMatch(frame -> frame.getMethodName().equals("recheckUnconfirmed")));
    }

    ClusterTopologyManagerRecord ctm() {
        return ctm;
    }

    // ---- the table's inputs ----

    /// The ledger holds A as the started head with the given process token and reported pair.
    void startedHead(long token, String kind, String id) {
        ledger.set(Option.some(DrainLedger.drainLedger(List.of(entry(token, true, Option.some(reported(kind, id)))), List.of())));
    }

    /// The ledger holds A as the open head, unstarted, carrying a reported pair (row 10 arm (b)).
    void unstartedHeadWithPair() {
        ledger.set(Option.some(DrainLedger.drainLedger(List.of(entry(T0, false, Option.some(reported(KIND, ID)))), List.of())));
    }

    /// The ledger holds A as the started head with no reported pair (row 10 arm (a)).
    void startedHeadWithoutPair() {
        ledger.set(Option.some(DrainLedger.drainLedger(List.of(entry(T0, true, Option.none())), List.of())));
    }

    /// The ledger holds `other` as the started head (a token, a reported pair) and A behind it, open and unstarted: a started entry exists, but not A's.
    void otherStartedHeadAheadOfA(NodeId other) {
        var ahead = OpenDrain.openDrain(other, AcceptId.acceptId(new UUID(1L, 3L)), T0, Origin.OPERATOR, true, Option.some(reported(KIND, ID)), 0L);

        ledger.set(Option.some(DrainLedger.drainLedger(List.of(ahead, entry(T0, false, Option.none())), List.of())));
    }

    /// The ledger holds A as the started head with the given pair and an unstarted entry of B, with no pair, behind it (the head is the FIRST entry).
    void startedHeadWithAnUnstartedEntryBehind(long token, String kind, String id) {
        var behind = OpenDrain.openDrain(B, AcceptId.acceptId(new UUID(1L, 4L)), T0, Origin.OPERATOR, false, Option.none(), 0L);

        ledger.set(Option.some(DrainLedger.drainLedger(List.of(entry(token, true, Option.some(reported(kind, id))), behind), List.of())));
    }

    /// The provider source the lifecycle double names for every node (`sourceOf`): the operator's clear reads by id at this source.
    void operatorSource(SourceName source) {
        operatorSource.set(source);
    }

    /// The ledger as another entry of the same pair: E1 ended, the entry of A is a new one with token `token` (row 11, row 23 arm (c)).
    void replaceEntry(long token) {
        startedHead(token, KIND, ID);
    }

    /// E1 ended and E2 opened for A (P14c): the ledger holds A as an unstarted entry of ANOTHER attempt (a new AcceptId) with process token `token`,
    /// behind whatever else the ledger held.
    void reopenAsAnotherAttempt(long token) {
        ledger.updateAndGet(held -> Option.some(DrainLedger.drainLedger(Stream.concat(held.fold(List::<OpenDrain> of, DrainLedger::queue)
                                                                                         .stream()
                                                                                         .filter(open -> !open.target().equals(A)),
                                                                                      Stream.of(anotherAttempt(token)))
                                                                              .toList(),
                                                                        List.of())));
    }

    /// E1 ended with no E2: the ledger no longer holds an entry of A.
    void endEntryOfA() {
        ledger.updateAndGet(held -> Option.some(DrainLedger.drainLedger(held.fold(List::<OpenDrain> of, DrainLedger::queue)
                                                                            .stream()
                                                                            .filter(open -> !open.target().equals(A))
                                                                            .toList(),
                                                                       List.of())));
    }

    /// From now on a submit is applied to the ledger the way the writer does (see [#applying]).
    void applyingSubmits() {
        applying.set(true);
    }

    /// Runs once, at the next applied submit, before the apply: the interleaving point of P14c.
    void beforeApply(Runnable action) {
        beforeApply.set(action);
    }

    void answerWith(Function<String, Promise<InstanceInfo>> function) {
        answer.set(function);
    }

    void answerFound(InstanceStatus status, boolean poweredOff) {
        answer.set(_ -> Promise.success(info(status, poweredOff)));
    }

    void answerNotFound() {
        answer.set(DrainE4World::notFound);
    }

    /// Every read is held open: it completes only when the test completes it with [#completeHeld], or when E4's own timeout wins first.
    void answerHeld() {
        answer.set(this::hold);
    }

    void answerFailed() {
        answer.set(_ -> EnvironmentError.operationNotSupported("instanceStatus: provider error").promise());
    }

    void committedSource(Option<SourceName> source) {
        committedSource.set(source);
    }

    void sourceKind(Result<String> kind) {
        sourceKind.set(kind);
    }

    void listing(List<InstanceInfo> instances) {
        listing.set(instances);
    }

    /// L1-L3 false for A: SWIM does not show it, the link is down, it is not counted.
    void notShownLive() {
        swimAlive.set(Set.of());
        transportUp.set(Set.of());
        counted.set(Set.of());
    }

    /// A is shown live (SWIM HEALTHY) with the leader's recorded token `recorded` (0: a restarted leader that recorded none).
    void shownLive(long recorded) {
        swimAlive.set(Set.of(A));
        recordedToken.put(A, recorded);
    }

    void recordedToken(long token) {
        recordedToken.put(A, token);
    }

    /// Runs `action` the first time E4-5 asks whether A is live (row 23 arm (d): the re-activation between E4-5 and E4-6).
    void onLivenessAsked(Runnable action) {
        onLivenessAsked.set(action);
    }

    /// Auto-heal off: a reap through `recheckMarked` or `reapRetired` would be refused or reach `terminateNode`; E4's read must do neither (row 12).
    void disableAutoHeal() {
        autoHealEnabled.set(false);
    }

    // ---- the drive ----

    void activate() {
        ctm.activate();
    }

    void reactivate() {
        ctm.deactivate();
        ctm.activate();
    }

    /// One tick, awaited: caller (iv) `e4Recheck()`; its read, answer and any submit are over when it returns.
    void tick() {
        ctm.e4Recheck()
           .await();
    }

    /// One tick of the re-check that does NOT wait for its read: with a held read the tick's promise stays open until the read or its timeout
    /// completes it. Returns once the tick has either finished (a skip) or issued its read, so the issue (marker put, read recorded) is in place.
    void heldTick() {
        var before = reads.size();
        var step = ctm.e4Recheck();

        await().pollDelay(Duration.ZERO)
               .pollInterval(Duration.ofMillis(1))
               .atMost(SETTLE)
               .until(() -> step.isResolved() || reads.size() > before);
    }

    /// Completes the `index`-th held read (issue order) with a found instance; a second completion of the same read is a no-op.
    void completeHeld(int index, InstanceStatus status, boolean poweredOff) {
        var read = held.get(index);

        if (read.done()
                .compareAndSet(false, true)) {
            outstanding.decrementAndGet();
            read.promise()
                .succeed(info(status, poweredOff));
        }
    }

    void completeAllHeld(InstanceStatus status, boolean poweredOff) {
        for (var i = 0; i < held.size(); i++) {
            completeHeld(i, status, poweredOff);
        }
    }

    void ticks(int count) {
        for (var i = 0; i < count; i++) {
            tick();
        }
    }

    /// Caller (iii): the departed node's reap chain, the production trigger. Awaiting the chain's read is the test's job ([#awaitReapRead]).
    void nodeRemoved(NodeId node) {
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
    }

    /// The reap chain's E4 read is over: it was issued (a read is recorded) and its step completed (the marker is removed), so a tick that follows
    /// is not skipped by a marker the reap's read still holds.
    void awaitReapRead() {
        await().atMost(SETTLE)
               .until(() -> !reads.isEmpty() && ctm.e4Issues()
                                                   .isEmpty());
    }

    // ---- #4414: the reap's E4 read and its terminal handlers ----

    /// The reap's listing stays open until the test answers it, so the chain is pending when the E4 hook is attached, as it is with a real
    /// provider. A later listing (a retry's) never answers.
    Promise<List<InstanceInfo>> holdFirstListing() {
        var first = Promise.<List<InstanceInfo>>promise();

        heldListing.set(Option.some(first));

        return first;
    }

    /// The reap's terminate stays open until the test answers it, so the chain is pending when the E4 hook is attached, as it is with a real
    /// provider. The reap lists the instance running before the terminate and gone after it, and confirms inside its chain; the terminal
    /// handler then changes nothing (#4363).
    Promise<Unit> holdTermination() {
        var termination = Promise.<Unit>promise();

        listing.set(List.of(info(InstanceStatus.RUNNING, false)));
        heldTermination.set(Option.some(termination));

        return termination;
    }

    int retirements() {
        return retirements.get();
    }

    /// The reap hook stops at its ledger read, before it issues anything, until the test releases it.
    HookGate holdReapHook() {
        var gate = HookGate.hookGate();

        hookGate.set(Option.some(gate));

        return gate;
    }

    /// The next watched run of a terminal handler stops at its first effect until the test releases it.
    HookGate holdTerminalHandler() {
        var gate = HookGate.hookGate();

        handlerGate.set(Option.some(gate));

        return gate;
    }

    /// Counts every confirmed-reap retirement, and watches the handler of a confirmed reap (`reapAnswered`) at it; a retirement made inside the
    /// confirmation chain is counted but neither listed as a handler run nor held.
    void watchReapConfirmation() {
        ctm.setTerminationRetirements(_ -> retired(), TerminationRetirement.NONE);
    }

    /// Watches the handler of a failed reap (`attemptFailed`) at its warning, which it logs before it schedules the retry. The test closes the
    /// capture.
    LogCapture watchReapFailure() {
        return LogCapture.capture(ClusterTopologyManager.class.getName(), Level.WARN, false, _ -> onTerminalHandler("attemptFailed"));
    }

    List<String> handlersRun() {
        return handlersRun;
    }

    private Promise<Unit> retired() {
        retirements.incrementAndGet();
        onTerminalHandler("reapAnswered");

        return Promise.unitPromise();
    }

    private void onTerminalHandler(String handler) {
        if (onStack(handler)) {
            handlersRun.add(handler);
            handlerGate.getAndSet(Option.none())
                       .onPresent(HookGate::hold);
        }
    }

    // ---- the outputs ----

    /// The ledger the manager's reader answers (E5 applies the recorded input to it).
    Option<DrainLedger> ledger() {
        return ledger.get();
    }

    List<Input> submits() {
        return List.copyOf(submits);
    }

    /// `source/id` of every by-id read, in order.
    List<String> reads() {
        return List.copyOf(reads);
    }

    List<Long> submitEpochs() {
        return List.copyOf(submitEpochs);
    }

    int heldReads() {
        return held.size();
    }

    /// The most held reads ever handed out and not yet completed by the test at one moment: more than one is two reads in flight for one head.
    int maxOutstanding() {
        return maxOutstanding.get();
    }

    int terminations() {
        return terminations.get();
    }

    long livenessAsks() {
        return livenessAsks.get();
    }

    /// The submitted inputs that are `Terminated` (E4's one input), and nothing else.
    List<Input.Terminated> terminatedSubmits() {
        return submits.stream()
                      .filter(Input.Terminated.class::isInstance)
                      .map(Input.Terminated.class::cast)
                      .toList();
    }

    static String read(String source, String id) {
        return source + "/" + id;
    }

    static ReportedInstance reported(String kind, String id) {
        return ReportedInstance.reportedInstance(kind, id)
                               .unwrap();
    }

    // ---- doubles ----

    /// The E5 input naming the entry of A the world builds (its AcceptId) with process token `token`.
    static Input.Attested attestedEntryOfA(long token) {
        return Input.Attested.attested(A, AcceptId.acceptId(new UUID(1L, 2L)), token);
    }

    private OpenDrain entry(long token, boolean started, Option<ReportedInstance> reported) {
        return OpenDrain.openDrain(A, AcceptId.acceptId(new UUID(1L, 2L)), token, Origin.OPERATOR, started, reported, 0L);
    }

    private Promise<Unit> record(Input input) {
        submits.add(input);
        submitEpochs.add(ctm.drainTenure());

        return applying.get()
               ? applied(input)
               : Promise.success(Unit.unit());
    }

    private Promise<Unit> applied(Input input) {
        beforeApply.getAndSet(() -> {})
                   .run();

        return DrainLedger.apply(ledger.get(), input)
                          .fold(refusal -> refusal.<Unit> promise(), this::commit);
    }

    /// The writer's answer to a transition: a changed ledger commits, an unchanged step is not an answer (`DrainLedgerWriter#decidedWithoutCommit`, default arm).
    private Promise<Unit> commit(Transition transition) {
        return switch (transition) {
            case Transition.Next next -> installed(next);
            case Transition.Unchanged _ -> Causes.cause("The ledger does not hold the input: unchanged").<Unit> promise();
        };
    }

    private Promise<Unit> installed(Transition.Next next) {
        ledger.set(Option.some(next.next()));

        return Promise.success(Unit.unit());
    }

    private OpenDrain anotherAttempt(long token) {
        return OpenDrain.openDrain(A, AcceptId.acceptId(new UUID(1L, 9L)), token, Origin.OPERATOR, false, Option.none(), 0L);
    }

    private Promise<InstanceInfo> hold(String id) {
        maxOutstanding.accumulateAndGet(outstanding.incrementAndGet(), Math::max);

        var read = HeldRead.heldRead();

        held.add(read);

        return read.promise();
    }

    private boolean swimAsked(NodeId node) {
        livenessAsks.incrementAndGet();
        onLivenessAsked.getAndSet(() -> {})
                       .run();

        return swimAlive.get()
                        .contains(node);
    }

    private static Promise<InstanceInfo> notFound(String id) {
        return EnvironmentError.instanceNotFound(new InstanceId(id))
                               .promise();
    }

    static InstanceInfo info(InstanceStatus status, boolean poweredOff) {
        return new InstanceInfo(new InstanceId(ID), status, List.of(), InstanceType.ON_DEMAND, Map.of(), Option.none(), Option.none(), poweredOff);
    }

    /// A manager built through the factory production calls, with this world's collaborators. It is never activated: it pins what a shipped node is built with.
    ClusterTopologyManager shippedCtm() {
        var snapshotSource = silentSnapshotSource();

        return ClusterTopologyManager.clusterTopologyManager(observer(snapshotSource),
                                                             new RecordingLifecycle(),
                                                             autoHeal(),
                                                             DeploymentMap.deploymentMap(),
                                                             snapshotSource,
                                                             Option::none,
                                                             _ -> Promise.success(List.of()),
                                                             () -> ClusterPhase.NORMAL,
                                                             DrainSink.synchronous(_ -> {},
                                                                                   _ -> {}),
                                                             _ -> {},
                                                             Option::none,
                                                             Option::none,
                                                             MembershipLiveness.UNWIRED,
                                                             IncarnationGate.incarnationGate(System::nanoTime,
                                                                                             (_, _) -> {},
                                                                                             OperatorWarningSink::logOnly));
    }

    private static GenerationSnapshotSource silentSnapshotSource() {
        return new GenerationSnapshotSource() {
            @Override
            public Option<MembershipView> currentMembershipView() {
                return Option.none();
            }

            @Override
            public long observedRabiaTerm() {
                return 0L;
            }
        };
    }

    private static TopologyObserver observer(GenerationSnapshotSource snapshotSource) {
        var info = NodeInfo.nodeInfo(SELF,
                                     NodeAddress.nodeAddress("localhost", 5000)
                                                .unwrap());
        var config = new TopologyConfig(SELF, 1, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(info));
        var router = MessageRouter.mutable();

        return TopologyObserver.topologyObserver(config, router, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, router)
                               .unwrap();
    }

    private static AutoHealConfig autoHeal() {
        return AutoHealConfig.autoHealConfig(timeSpan(1).millis(), timeSpan(150).millis())
                             .unwrap();
    }

    private ClusterTopologyManagerRecord newCtm(TimeSpan readTimeout) {
        var snapshotSource = silentSnapshotSource();

        return ClusterTopologyManagerRecord.clusterTopologyManagerRecord(observer(snapshotSource),
                                                                         new RecordingLifecycle(),
                                                                         autoHeal(),
                                                                         DeploymentMap.deploymentMap(),
                                                                         snapshotSource,
                                                                         Option::none,
                                                                         _ -> Promise.success(List.of()),
                                                                         () -> ClusterPhase.NORMAL,
                                                                         Time::millis,
                                                                         DrainSink.synchronous(_ -> {},
                                                                                               _ -> {}),
                                                                         _ -> {},
                                                                         Option::none,
                                                                         () -> Option.some(new AutoHealStateValue(autoHealEnabled.get(), "test", 0L, 0L, Map.of())),
                                                                         MembershipLiveness.UNWIRED,
                                                                         ActivationTenure.activationTenure(),
                                                                         readTimeout);
    }

    /// `passed` is set when the held step goes on, by the release or by the wait running out: false proves the step is still held.
    record HookGate(Promise<Unit> entered, Promise<Unit> release, AtomicBoolean passed) {
        static HookGate hookGate() {
            return new HookGate(Promise.promise(), Promise.promise(), new AtomicBoolean());
        }

        private void hold() {
            entered.succeed(Unit.unit());
            release.await(timeSpan(SETTLE.toSeconds()).seconds());
            passed.set(true);
        }
    }

    private record HeldRead(Promise<InstanceInfo> promise, AtomicBoolean done) {
        static HeldRead heldRead() {
            return new HeldRead(Promise.promise(), new AtomicBoolean());
        }
    }

    private static boolean onStack(String method) {
        return StackWalker.getInstance()
                          .walk(frames -> frames.anyMatch(frame -> frame.getMethodName().equals(method)));
    }

    /// Never provisions. Records every by-id read and every termination; `instancesForNode` answers the scripted listing (the reap's own listings).
    private final class RecordingLifecycle implements NodeLifecycleManager {
        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return EnvironmentError.operationNotSupported("executeAction")
                                   .promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return EnvironmentError.operationNotSupported("provisionNode")
                                   .promise();
        }

        @Override
        public Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
            return ticket.issue(() -> terminateNode(ticket.node(), source));
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            terminations.incrementAndGet();

            return heldTermination.get()
                                  .fold(Promise::unitPromise, held -> held.withSuccess(_ -> listing.set(List.of())));
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId) {
            var listingNumber = listings.incrementAndGet();

            return heldListing.get()
                              .fold(() -> Promise.success(listing.get()),
                                    held -> listingNumber == 1
                                            ? held
                                            : Promise.promise());
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source) {
            reads.add(read(source.value(), instanceId.value()));

            return answer.get()
                         .apply(instanceId.value());
        }

        @Override
        public Option<SourceName> committedSourceOf(NodeId nodeId) {
            return committedSource.get();
        }

        @Override
        public Result<String> providerKindOf(SourceName source) {
            return sourceKind.get();
        }

        @Override
        public Option<SourceName> sourceOf(NodeId nodeId) {
            return Option.some(operatorSource.get());
        }

        @Override
        public boolean isCloudManaged() {
            return false;
        }
    }
}
