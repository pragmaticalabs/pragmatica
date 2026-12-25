// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.api.OperationalEvent;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.DrainGate;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.deployment.cluster.FenceFailure.ActivationChanged;
import org.pragmatica.aether.deployment.cluster.FenceFailure.AttemptCancelled;
import org.pragmatica.aether.deployment.cluster.FenceFailure.CalledUnderOwnerMonitor;
import org.pragmatica.aether.deployment.cluster.FenceFailure.LeadershipNotWitnessed;
import org.pragmatica.aether.deployment.cluster.FenceFailure.NotLeader;
import org.pragmatica.aether.deployment.cluster.FenceFailure.WitnessExpired;
import org.pragmatica.aether.deployment.cluster.FencePort;
import org.pragmatica.aether.deployment.cluster.SliceOwnershipQuery;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.node.NodeReplacementWiring;
import org.pragmatica.aether.node.NodeReplacementWiring.DrainOutcome;
import org.pragmatica.aether.node.assembly.RouteJudgingPort;
import org.pragmatica.aether.node.assembly.ScriptedFencedDrain;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeArtifactKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeArtifactValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3754 lane (b2), half 2: the operator and replacement drains driven through the real routes, over the real `FencedDrainSink` and a
/// witness port the test scripts (design r6, rows TB2, TB8 and TB8r). The port holds every witness until the test accepts it or
/// refuses it with a cause, so "in flight" is a state the test can stand in.
///
/// TB2: the #1720 floor holds with the first witness in flight. TB8: every row of §3.4's cause-to-status table, through the route,
/// with the default row (a failed submit); nothing is reported initiated, and the audit says "not queued". TB8r: a refused
/// replacement drain is `DrainOutcome.pending(cause)` and never `admitted`.
class NodeLifecycleRoutesFencedDrainTest {
    private static final Version V1 = Version.version("1.0.0").unwrap();
    private static final String SLICE_A = "org.example:a:1.0.0";
    private static final String AUDIT_LOGGER = "org.pragmatica.aether.audit";
    private static final String AUDIT_MARK = "NODE_LIFECYCLE_TRANSITION";
    private static final int INTENDED_SIZE = 5;
    private static final long APPLY_TIMEOUT_MILLIS = 30_000L;
    private static final TimeSpan SETTLE = timeSpan(5).seconds();
    /// Upper bound for observable-condition waits: met conditions return at once, so it only bounds a genuine failure.
    private static final Duration OBSERVED = Duration.ofSeconds(30);

    private final List<String> routedEvents = new CopyOnWriteArrayList<>();
    private final List<Object> routedObjects = new CopyOnWriteArrayList<>();
    private final List<OperatorWarning> warnings = new CopyOnWriteArrayList<>();
    private final OperatorWarningSink warningSink = OperatorWarningSink.handingOffTo(warnings::add);
    private final AtomicInteger flushes = new AtomicInteger();
    private final Set<NodeId> notReady = ConcurrentHashMap.newKeySet();
    private final Set<NodeId> registry = ConcurrentHashMap.newKeySet();
    private final ScriptedPort scripted = new ScriptedPort();

    private KVStore<AetherKey, AetherValue> kvStore;
    private MembershipFsm fsm;
    private ScriptedFencedDrain.Assembled assembled;
    private NodeLifecycleRoutes routes;
    private LogCapture capture;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.DelegateRouter.delegate();

        router.quiesce();
        kvStore = new KVStore<>(router, noopSerializer(), null);
        fsm = fsmAllCore(presentMembers());
        assembled = ScriptedFencedDrain.assemble(scripted, registry::add, () -> Set.copyOf(registry), new AtomicReference<>(fsm));
        routes = routesOver(assembled.port());
        capture = LogCapture.capture(AUDIT_LOGGER, Level.INFO, false);
    }

    @AfterEach
    void tearDown() {
        capture.close();
    }

    /// §3.4's cause-to-status table: one row per cause, the default row last.
    private static Stream<Arguments> table() {
        return Stream.of(Arguments.of("NotLeader", NotLeader.notLeader(), HttpStatus.SERVICE_UNAVAILABLE),
                         Arguments.of("LeadershipNotWitnessed(LEADER)",
                                      LeadershipNotWitnessed.leadershipNotWitnessed(RefusalKind.LEADER),
                                      HttpStatus.SERVICE_UNAVAILABLE),
                         Arguments.of("LeadershipNotWitnessed(WITNESS)",
                                      LeadershipNotWitnessed.leadershipNotWitnessed(RefusalKind.WITNESS),
                                      HttpStatus.SERVICE_UNAVAILABLE),
                         Arguments.of("ActivationChanged", ActivationChanged.activationChanged(), HttpStatus.SERVICE_UNAVAILABLE),
                         Arguments.of("WitnessExpired", WitnessExpired.witnessExpired(), HttpStatus.GATEWAY_TIMEOUT),
                         Arguments.of("ApplyTimeout",
                                      new ConsensusError.ApplyTimeout(APPLY_TIMEOUT_MILLIS),
                                      HttpStatus.GATEWAY_TIMEOUT),
                         Arguments.of("AttemptCancelled", AttemptCancelled.attemptCancelled(), HttpStatus.CONFLICT),
                         Arguments.of("CalledUnderOwnerMonitor",
                                      CalledUnderOwnerMonitor.calledUnderOwnerMonitor(node(1)),
                                      HttpStatus.INTERNAL_SERVER_ERROR),
                         Arguments.of("any other cause (default row)",
                                      Causes.cause("submit failed"),
                                      HttpStatus.SERVICE_UNAVAILABLE));
    }

    // ---- TB2: the #1720 floor with the first witness in flight ----
    //
    // #3413 P11a B7: the floor is the ledger's admission (B5), not the route's, so what judged here moved: "the in-flight first drain counts
    // as pending for the floor" is DrainLedgerTransitionsFloorTest#floor_twoAcceptsOfTheLastTwoInstancesOfAFloorOneSlice_theSecondIsRefusedInLedgerOrder
    // (the second in ledger order is refused; control floor_countsAStartedHeadAsOpen), the refusal on the floor and on the budget after pending
    // named the target is #floor_bindsACore_andTheBudgetIsJudgedFirst and DrainLedgerTransitionsTest#accept_ofACoreTarget_whoseBudgetDoesNotHold_
    // isRefused_andWhenItHoldsIsAccepted, and the route's shutdown refusal on the floor is NodeLifecycleRoutesSliceFloorTest#shutdown_wouldLeaveSliceBelowItsFloor_isRefused409.

    /// The control: at the floor with nothing in flight, the drain is admitted and submits its witness.
    @Test
    void floor_atTheFloorWithNothingInFlight_aDrainIsAdmitted() {
        host(slice("a", 3, 2), node(1), node(2), node(3));
        var admitted = routes.drainNodeForTest(node(2).id());

        assertThat(scripted.submitted()).isEqualTo(1);
        assertThat(admitted.isResolved()).isFalse();
    }

    // ---- TB8: every status-table row, through the routes ----

    @ParameterizedTest(name = "drain route, witness refused with {0} -> {2}")
    @MethodSource("table")
    void drainRoute_witnessRefused_answersTheTableStatus_andAuditsNotQueued(String label, Cause cause, HttpStatus expected) {
        var drain = routes.drainNodeForTest(node(1).id());

        assertNothingReportedWhileInFlight(drain);
        scripted.refuse(0, cause);

        assertRefusal(drain, cause, expected);
        assertAuditedNotQueued("DRAINING", cause);
        assertNothingQueued();
    }

    @ParameterizedTest(name = "shutdown route, witness refused with {0} -> {2}")
    @MethodSource("table")
    void shutdownRoute_witnessRefused_answersTheTableStatus_andAuditsNotQueued(String label, Cause cause, HttpStatus expected) {
        var shutdown = routes.shutdownNodeForTest(node(1).id());

        assertNothingReportedWhileInFlight(shutdown);
        scripted.refuse(0, cause);

        assertRefusal(shutdown, cause, expected);
        assertAuditedNotQueued("STOPPED", cause);
        assertNothingQueued();
    }

    /// The default row reached by a submit that fails at once (before any witness is held), not only by a refused witness.
    @Test
    void drainRoute_submitFailsAtOnce_isTheDefaultRow_503_andAuditsNotQueued() {
        var cause = Causes.cause("submit failed");

        scripted.failSubmitWith(cause);
        var drain = routes.drainNodeForTest(node(1).id());

        assertRefusal(drain, cause, HttpStatus.SERVICE_UNAVAILABLE);
        assertAuditedNotQueued("DRAINING", cause);
        assertNothingQueued();
    }

    /// The control for the refusals above: an accepted witness is reported initiated only after the commit, audited once, and the
    /// route event is raised once.
    @Test
    void drainRoute_witnessAccepted_isInitiatedOnlyAfterTheCommit() {
        var drain = routes.drainNodeForTest(node(1).id());

        assertNothingReportedWhileInFlight(drain);
        scripted.accept(0);

        var result = drain.await(SETTLE);

        assertThat(result.isSuccess()).isTrue();
        await().alias("one audit line and one routed event").atMost(OBSERVED).untilAsserted(() -> {
            assertThat(audit()).hasSize(1);
            assertThat(routedEvents).hasSize(1);
        });
        assertThat(audit().getFirst()).startsWith(AUDIT_MARK + " nodeId=node-1 targetState=DRAINING success=true");
        assertThat(registry).containsExactly(node(1));
        assertThat(fsm.memberStates().get(node(1))).isEqualTo("Departing");
    }

    // ---- TB8r: the replacement drain ----

    @ParameterizedTest(name = "replacement drain, witness refused with {0}")
    @MethodSource("table")
    void replacementDrain_witnessRefused_isPendingWithTheCause_andReadmittedOnTheNextTick(String label, Cause cause, HttpStatus status) {
        var outcome = NodeReplacementWiring.drainOutcomeOf(routes.admitReplacementDrain(node(1)));

        assertThat(outcome.isResolved()).isFalse();
        assertThat(scripted.submitted()).isEqualTo(1);
        scripted.refuse(0, cause);

        var answered = outcome.await(SETTLE).unwrap();

        assertThat(answered.accepted()).as("no drainRequested follows a refused witness").isFalse();
        // R-B2-1: an opened replacement drain runs admitOperatorDrain, so its refusal reaches drainOutcomeOf wrapped by drainRefusal
        // as an HttpError; a joined one is wrapped the same way (see replacementDrain_joinedWitnessRefused_...).
        assertThat(answered).isEqualTo(DrainOutcome.pending(HttpError.httpError(status, cause).message()));
        assertThat(registry).isEmpty();
        assertThat(fsm.memberStates().get(node(1))).isNotEqualTo("Departing");
        assertAuditedNotQueued("DRAINING", cause);

        awaitNoneInFlight(node(1));
        var nextTick = NodeReplacementWiring.drainOutcomeOf(routes.admitReplacementDrain(node(1)));

        assertThat(scripted.submitted()).as("the next tick runs the admission again").isEqualTo(2);
        scripted.accept(1);
        assertThat(nextTick.await(SETTLE).unwrap()).isEqualTo(DrainOutcome.admitted());
        assertThat(registry).containsExactly(node(1));
        assertAudited(notQueued("DRAINING", cause), initiated("DRAINING"));
    }

    /// Another caller (the operator route) has the witness in flight; the replacement waits for that witness instead of submitting its
    /// own, and its refusal is the replacement's refusal.
    @Test
    void replacementDrain_anotherCallersWitnessInFlight_thenRefused_isPendingWithTheCause() {
        var cause = new ConsensusError.ApplyTimeout(APPLY_TIMEOUT_MILLIS);
        var operator = routes.drainNodeForTest(node(1).id());
        var outcome = NodeReplacementWiring.drainOutcomeOf(routes.admitReplacementDrain(node(1)));

        assertThat(scripted.submitted()).as("the replacement waits, it submits no witness").isEqualTo(1);
        assertThat(outcome.isResolved()).isFalse();
        scripted.refuse(0, cause);

        var answered = outcome.await(SETTLE).unwrap();

        assertThat(answered).isEqualTo(DrainOutcome.pending(HttpError.httpError(HttpStatus.GATEWAY_TIMEOUT, cause).message()));
        assertThat(answered.accepted()).isFalse();
        assertThat(failureOf(operator)).isInstanceOf(HttpError.class);
        assertThat(registry).isEmpty();
        assertAuditedNotQueued("DRAINING", cause);
    }

    /// Another caller's witness is accepted, but its gate answers `false` and writes nothing: the target is not registered, so the
    /// replacement that waited for it gets `AttemptCancelled` as a pending refusal and is not told "admitted".
    @Test
    void replacementDrain_anotherCallersWitnessAccepted_gateAnswersFalse_isPendingNotAdmitted() {
        var other = assembled.sink().request(node(1), gateThatWritesNothing());
        var outcome = NodeReplacementWiring.drainOutcomeOf(routes.admitReplacementDrain(node(1)));

        assertThat(scripted.submitted()).isEqualTo(1);
        scripted.accept(0);

        var answered = outcome.await(SETTLE).unwrap();

        assertThat(answered).isEqualTo(DrainOutcome.pending(HttpError.httpError(HttpStatus.CONFLICT, AttemptCancelled.attemptCancelled()).message()));
        assertThat(answered.accepted()).isFalse();
        assertThat(failureOf(other)).isInstanceOf(AttemptCancelled.class);
        assertThat(registry).isEmpty();
        assertThat(fsm.memberStates().get(node(1))).isNotEqualTo("Departing");
    }

    /// `pending()` named the target and `inFlight` is empty (the witness ended between the reads): with the target neither registered
    /// nor reported draining, the full admission runs and submits a witness.
    @Test
    void replacementDrain_inFlightEmptyAfterPendingNamedTheTarget_runsTheFullAdmission() {
        var flipping = routesOver(portNamingTheTargetOnce(Set.of(node(1)), Set.of()));
        var outcome = NodeReplacementWiring.drainOutcomeOf(flipping.admitReplacementDrain(node(1)));

        assertThat(scripted.submitted()).as("the admission ran to its request").isEqualTo(1);
        scripted.accept(0);
        assertThat(outcome.await(SETTLE).unwrap()).isEqualTo(DrainOutcome.admitted());
        assertThat(registry).containsExactly(node(1));
        assertAudited(initiated("DRAINING"));
    }

    // ---- #3780 edit round ----

    /// A5: a replacement that joined another caller's witness is refused with the same `HttpError` an opened one gets (R-B2-1): the
    /// table's status and the cause's text, not the raw cause. Red mutant: the joined promise handed out as it is.
    @Test
    void replacementDrain_joinedWitnessRefused_answersTheSameHttpErrorAsAnOpenedOne() {
        var cause = new ConsensusError.ApplyTimeout(APPLY_TIMEOUT_MILLIS);

        var operator = routes.drainNodeForTest(node(1).id());
        var joined = routes.admitReplacementDrain(node(1));

        assertThat(scripted.submitted()).as("the replacement joined, it opened no witness").isEqualTo(1);
        scripted.refuse(0, cause);

        var refusal = failureOf(joined);

        assertThat(refusal).as("an explicit HttpError, never the raw cause").isInstanceOf(HttpError.class);
        assertThat(((HttpStatusAware) refusal).httpStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        assertThat(refusal.message()).isEqualTo(HttpError.httpError(HttpStatus.GATEWAY_TIMEOUT, cause).message());
        assertThat(failureOf(operator)).isInstanceOf(HttpError.class);
        // #4247: the operator's refusal audits "not queued" in an event callback that runs after its derived promise settles, so only
        // observing the line orders it before the row ends (otherwise it lands in a later row's capture).
        assertAuditedNotQueued("DRAINING", cause);
    }

    /// A2 (P2): another caller's witness is accepted and its gate writes: the replacement that joined it is admitted. Red mutant: the
    /// accepted continuation reads the registry before the gates ran (the joined row answers `AttemptCancelled`).
    @Test
    void replacementDrain_joinsAnotherCallersAcceptedWitness_whoseGateWrote_isAdmitted() {
        var operator = routes.drainNodeForTest(node(1).id());
        var outcome = NodeReplacementWiring.drainOutcomeOf(routes.admitReplacementDrain(node(1)));

        assertThat(scripted.submitted()).isEqualTo(1);
        assertThat(outcome.isResolved()).isFalse();
        scripted.accept(0);

        assertThat(outcome.await(SETTLE).unwrap()).as("expected: admitted, the witness's gate registered the target").isEqualTo(DrainOutcome.admitted());
        assertThat(operator.await(SETTLE).isSuccess()).isTrue();
        assertThat(registry).containsExactly(node(1));
        assertAudited(initiated("DRAINING"));
    }

    /// Lane (b), replacement-admission-skips-ready: a replacement drain of a node that is not READY is refused for readiness, and no
    /// witness is submitted. Red mutant: `admitReplacement` passes `requireReady = false`.
    @Test
    void replacementDrain_ofANodeThatIsNotReady_isRefusedForReadiness_andSubmitsNoWitness() {
        notReady.add(node(1));

        var answered = NodeReplacementWiring.drainOutcomeOf(routes.admitReplacementDrain(node(1))).await(SETTLE).unwrap();

        assertThat(answered.accepted()).isFalse();
        assertThat(answered.refusedFor()).contains("must be READY");
        assertThat(scripted.submitted()).as("a replacement of a node that is not READY submits no witness").isZero();
    }

    /// Lane (b), success-audit-state-swapped: the emitted `NodeLifecycleChanged` carries the target state of the operation: DRAINING for
    /// a drain, STOPPED for a shutdown. Red mutant: the two states swapped at `auditAndEmitLifecycleTransition`.
    @Test
    void drainRoute_witnessAccepted_emitsNodeLifecycleChangedWithTheDrainingState() {
        var drain = routes.drainNodeForTest(node(1).id());

        scripted.accept(0);

        assertThat(drain.await(SETTLE).isSuccess()).isTrue();
        assertThat(emittedTransition()).isEqualTo("DRAINING");
    }

    @Test
    void shutdownRoute_witnessAccepted_emitsNodeLifecycleChangedWithTheStoppedState() {
        var shutdown = routes.shutdownNodeForTest(node(1).id());

        scripted.accept(0);

        assertThat(shutdown.await(SETTLE).isSuccess()).isTrue();
        assertThat(emittedTransition()).isEqualTo("STOPPED");
    }

    private String emittedTransition() {
        await().alias("a routed object").atMost(OBSERVED).until(() -> !routedObjects.isEmpty());

        return ((OperationalEvent.NodeLifecycleChanged) routedObjects.getFirst()).transition();
    }

    /// The reconciler drains a replaced node on its own: the event names that part of the node, never `anonymous`.
    @Test
    void replacementDrain_isRecordedUnderTheReconcilersSystemOrigin() {
        var drain = routes.admitReplacementDrain(node(1));
        scripted.accept(0);
        assertThat(drain.await(SETTLE).isSuccess()).isTrue();
        await().alias("a routed object").atMost(OBSERVED).until(() -> !routedObjects.isEmpty());

        var event = (OperationalEvent.NodeLifecycleChanged) routedObjects.getFirst();

        assertThat(event.requestedBy()).isEqualTo("system:node-replacement");
        assertThat(event.requestId()).isNotBlank();
    }

    // ---- A3: the floor's warnings belong to an accepted request ----

    /// Every warning raised so far has been handed off: a marker sent through the same FIFO sink has arrived behind them.
    /// The list is read no earlier than 100 ms after the marker left: the marker can overtake a warning raised from a commit
    /// continuation (#4247), and a row asserting that nothing was raised would pass before the warning arrived.
    private List<OperatorWarningCode> warningCodesAfterFlush() {
        var marker = OperatorWarning.operatorWarning(OperatorWarningCode.DEPLOY_WARNING, "flush-" + flushes.incrementAndGet(), "flush");

        warningSink.accept(marker);
        await().alias("the flush marker warning")
               .atMost(OBSERVED)
               .pollDelay(Duration.ofMillis(100))
               .pollInterval(Duration.ofMillis(100))
               .until(() -> warnings.contains(marker));

        return warnings.stream().map(OperatorWarning::code).toList();
    }

    /// #4247: an accepted request's floor warning is raised by the commit's continuation, an event callback unordered against the
    /// promise the row awaits, so a flush marker sent after that await can overtake it. Waits for `code` itself, then flushes so a
    /// duplicate raised before it is counted too.
    private List<OperatorWarningCode> warningCodesOnceRaised(OperatorWarningCode code) {
        await().alias("the awaited warning code").atMost(OBSERVED).until(() -> warnings.stream().anyMatch(warning -> warning.code() == code));

        return warningCodesAfterFlush();
    }

    /// A3, forced breach: the operator's warning for a drain forced past the floor is raised with the response of an accepted request.
    /// A refused request raises none (the node is still drained by nobody), and the retry that the commit accepts raises exactly one.
    /// Red mutant: the warning raised in the admission, before the commit answers.
    @Test
    void drainRoute_forcedPastTheFloor_witnessRefused_raisesNoBreachWarning_andTheAcceptedRetryRaisesOne() {
        host(slice("a", 2, 2), node(1), node(2));
        var refused = routes.drainNodeForTest(node(1).id(), true);

        scripted.refuse(0, NotLeader.notLeader());
        assertRefusal(refused, NotLeader.notLeader(), HttpStatus.SERVICE_UNAVAILABLE);
        assertAuditedNotQueued("DRAINING", NotLeader.notLeader());
        assertThat(warningCodesAfterFlush()).as("a refused drain raises no breach warning").doesNotContain(OperatorWarningCode.SLICE_FLOOR_BREACHED_BY_FORCE);

        awaitNoneInFlight(node(1));
        var retried = routes.drainNodeForTest(node(1).id(), true);

        scripted.accept(1);
        assertThat(retried.await(SETTLE).isSuccess()).isTrue();
        assertThat(warningCodesOnceRaised(OperatorWarningCode.SLICE_FLOOR_BREACHED_BY_FORCE)).as("the accepted retry raises the breach warning once")
                                            .containsOnlyOnce(OperatorWarningCode.SLICE_FLOOR_BREACHED_BY_FORCE);
        assertAudited(notQueued("DRAINING", NotLeader.notLeader()), initiated("DRAINING"));
    }

    /// A3, recovery: the "admitted that the floor had refused" warning follows the same rule. The floor refused the target, then
    /// cleared; the first admission's commit is refused and raises no recovery; the retry's accepted commit raises it, once.
    /// Red mutant: the recovery raised in the admission.
    @Test
    void drainRoute_floorRecovery_witnessRefused_raisesNoRecoveryWarning_andTheAcceptedRetryRaisesOne() {
        var a = slice("a", 2, 2);

        host(a, node(1), node(2));
        var judging = routesOver(judged());
        assertFloorRefusal(judging.drainNodeForTest(node(1).id()));
        // The floor's "not queued" line carries the ledger's raw cause, not the refusal the route answers: matched by its prefix.
        assertAudited(notQueued("DRAINING"));
        host(a, node(3));
        var refused = judging.drainNodeForTest(node(1).id());

        scripted.refuse(0, NotLeader.notLeader());
        assertRefusal(refused, NotLeader.notLeader(), HttpStatus.SERVICE_UNAVAILABLE);
        assertAudited(notQueued("DRAINING"), notQueued("DRAINING", NotLeader.notLeader()));
        assertThat(warningCodesAfterFlush()).as("a refused drain raises no recovery warning").doesNotContain(OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED);

        awaitNoneInFlight(node(1));
        var retried = judging.drainNodeForTest(node(1).id());

        scripted.accept(1);
        assertThat(retried.await(SETTLE).isSuccess()).isTrue();
        assertThat(warningCodesOnceRaised(OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED)).as("the accepted retry raises the recovery once")
                                            .containsOnlyOnce(OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED);
        assertAudited(notQueued("DRAINING"), notQueued("DRAINING", NotLeader.notLeader()), initiated("DRAINING"));
    }

    /// A3: the principal who forced the drain is read in the admission, where the request's security context is bound: the warning
    /// is raised later, by the commit's continuation, outside that context. Red mutant: the principal read when the warning is raised.
    @Test
    void drainRoute_forcedPastTheFloor_warningNamesThePrincipalBoundAtAdmission_whenTheWitnessIsAcceptedLater() {
        host(slice("a", 2, 2), node(1), node(2));
        var context = SecurityContext.securityContext("ops-alice").unwrap();
        var drain = new AtomicReference<Promise<NodeLifecycleRoutes.TransitionResult>>();

        ScopedValue.where(SecurityContextHolder.scopedValue(), context)
                   .run(() -> drain.set(routes.drainNodeForTest(node(1).id(), true)));
        scripted.accept(0);

        assertThat(drain.get().await(SETTLE).isSuccess()).isTrue();
        warningCodesOnceRaised(OperatorWarningCode.SLICE_FLOOR_BREACHED_BY_FORCE);
        assertThat(warnings).filteredOn(warning -> warning.code() == OperatorWarningCode.SLICE_FLOOR_BREACHED_BY_FORCE)
                            .singleElement()
                            .satisfies(warning -> assertThat(warning.message()).contains("ops-alice").doesNotContain("by unknown"));
        assertAudited(initiated("DRAINING"));
    }

    /// A3, the control for both: while the commit is in flight nothing is raised either; the warnings come with the response.
    @Test
    void drainRoute_forcedPastTheFloor_whileTheWitnessIsInFlight_raisesNoBreachWarning_yet() {
        host(slice("a", 2, 2), node(1), node(2));
        var drain = routes.drainNodeForTest(node(1).id(), true);

        assertThat(drain.isResolved()).isFalse();
        assertThat(warningCodesAfterFlush()).doesNotContain(OperatorWarningCode.SLICE_FLOOR_BREACHED_BY_FORCE);
        scripted.accept(0);
        assertThat(drain.await(SETTLE).isSuccess()).isTrue();
        assertThat(warningCodesOnceRaised(OperatorWarningCode.SLICE_FLOOR_BREACHED_BY_FORCE)).containsOnlyOnce(OperatorWarningCode.SLICE_FLOOR_BREACHED_BY_FORCE);
        assertAudited(initiated("DRAINING"));
    }

    // ---- assertions ----

    private void assertNothingReportedWhileInFlight(Promise<NodeLifecycleRoutes.TransitionResult> promise) {
        assertThat(scripted.submitted()).isEqualTo(1);
        assertThat(promise.isResolved()).as("nothing is reported before the commit answers").isFalse();
        assertThat(audit()).as("nothing is audited before the commit answers").isEmpty();
        assertThat(routedEvents).as("no lifecycle event before the commit answers").isEmpty();
    }

    private void assertRefusal(Promise<NodeLifecycleRoutes.TransitionResult> promise, Cause cause, HttpStatus expected) {
        var refusal = failureOf(promise);

        assertThat(refusal).as("an explicit HttpError, never the raw cause").isInstanceOf(HttpError.class);
        assertThat(((HttpStatusAware) refusal).httpStatus()).isEqualTo(expected);
        assertThat(refusal.message()).contains(cause.message());
    }

    private void assertAuditedNotQueued(String targetState, Cause cause) {
        await().alias("the not-queued audit line").atMost(OBSERVED).untilAsserted(() -> assertThat(audit()).containsExactly(notQueued(targetState, cause)));
    }

    /// #4247: waits until this row's capture holds exactly the audit lines the row caused, in order, each named by its prefix. An
    /// audit line is written by an event callback (`onSuccess`/`onFailure`) that runs on its own virtual thread, unordered against the
    /// derived promise a row awaits: only observing the line itself orders it before the row ends and the capture closes.
    private void assertAudited(String... prefixes) {
        await().alias("the audited lines").atMost(OBSERVED)
               .untilAsserted(() -> assertThat(audit()).zipSatisfy(List.of(prefixes), (line, prefix) -> assertThat(line).startsWith(prefix)));
    }

    private static String notQueued(String targetState, Cause cause) {
        return notQueued(targetState) + cause.message();
    }

    private static String notQueued(String targetState) {
        return AUDIT_MARK + " nodeId=node-1 targetState=" + targetState + " success=false message=drain not queued: ";
    }

    private static String initiated(String targetState) {
        return AUDIT_MARK + " nodeId=node-1 targetState=" + targetState + " success=true";
    }

    private void assertNothingQueued() {
        assertThat(routedEvents).as("a refused drain raises no lifecycle event").isEmpty();
        assertThat(registry).as("a refused drain writes no registry entry").isEmpty();
        assertThat(fsm.memberStates().get(node(1))).as("a refused drain makes no FSM call").isNotEqualTo("Departing");
        awaitNoneInFlight(node(1));
        assertThat(assembled.port().pending()).as("the refused request leaves nothing pending").isEmpty();
    }

    private void assertFloorRefusal(Promise<NodeLifecycleRoutes.TransitionResult> promise) {
        var refusal = failureOf(promise);

        assertThat(refusal).isInstanceOf(NodeLifecycleRoutes.SliceFloorBreached.class);
        assertThat(((HttpStatusAware) refusal).httpStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refusal.message()).contains(SLICE_A);
    }

    private void awaitNoneInFlight(NodeId target) {
        await().alias("no drain in flight for the target").atMost(OBSERVED).until(() -> assembled.port().inFlight(target).isEmpty());
    }

    private static Cause failureOf(Promise<?> promise) {
        var holder = new AtomicReference<Cause>();

        promise.await(SETTLE).onFailure(holder::set);
        assertThat(holder.get()).as("expected a refusal").isNotNull();

        return holder.get();
    }

    private List<String> audit() {
        return capture.messages().stream().filter(message -> message.startsWith(AUDIT_MARK)).toList();
    }

    // ---- fixtures ----

    private static DrainGate gateThatWritesNothing() {
        return new DrainGate() {
            @Override
            public AcceptId attempt() {
                return AcceptId.acceptId(new UUID(0L, 0L));
            }

            @Override
            public boolean runIfOwned(Runnable write) {
                return false;
            }

            @Override
            public boolean ownerMonitorHeld() {
                return false;
            }
        };
    }

    /// The assembled port, with `pending()` answering `first` on its first read and `later` on every read after: the witness that
    /// ends between the two reads the replacement makes.
    private NodeLifecycleRoutes.DrainPort portNamingTheTargetOnce(Set<NodeId> first, Set<NodeId> later) {
        var reads = new AtomicInteger();
        Supplier<Set<NodeId>> pending = () -> reads.getAndIncrement() == 0
                                              ? first
                                              : later;

        return NodeLifecycleRoutes.DrainPort.registry(assembled.port()::request, pending, assembled.port()::inFlight);
    }

    /// The scripted witness port behind the ledger's judgment (budget, role and floor), as the writer fronts the commit: a refusal on the floor
    /// never reaches the witness, an admitted request submits one.
    private NodeLifecycleRoutes.DrainPort judged() {
        return RouteJudgingPort.before(assembled.port(), NodeLifecycleRoutesFencedDrainTest::presentMembers, () -> fsm, kvStore);
    }

    private NodeLifecycleRoutes routesOver(NodeLifecycleRoutes.DrainPort port) {
        return NodeLifecycleRoutes.withDrainPort(this::nodeProxy,
                                                 port,
                                                 NodeLifecycleRoutes.SliceFloor.sliceFloor(SliceOwnershipQuery.minAvailableDrainViolations(kvStore,
                                                                                                                                         SliceRowSource.legacy()),
                                                                                           warningSink));
    }

    /// A witness port that holds every witness until the test accepts it (the effect runs) or refuses it with a cause.
    private static final class ScriptedPort implements FencePort {
        private record Witness(Runnable accept, Consumer<Cause> refuse) {}

        private final List<Witness> witnesses = new CopyOnWriteArrayList<>();
        private volatile Option<Cause> submitFailure = Option.none();

        @Override
        public <T> Promise<T> fenced(List<KVCommand.ReadWitness<AetherKey>> guards, Supplier<Promise<T>> effect) {
            return submitFailure.fold(() -> hold(effect), cause -> cause.<T> promise());
        }

        private <T> Promise<T> hold(Supplier<Promise<T>> effect) {
            var outcome = Promise.<T> promise();

            witnesses.add(new Witness(() -> effect.get().onResult(outcome::resolve), outcome::fail));

            return outcome;
        }

        int submitted() {
            return witnesses.size();
        }

        void accept(int index) {
            witnesses.get(index).accept().run();
        }

        void refuse(int index, Cause cause) {
            witnesses.get(index).refuse().accept(cause);
        }

        void failSubmitWith(Cause cause) {
            submitFailure = Option.some(cause);
        }
    }

    private static NodeId node(int index) {
        return new NodeId("node-" + index);
    }

    private static Set<NodeId> presentMembers() {
        return IntStream.rangeClosed(1, INTENDED_SIZE)
                        .mapToObj(NodeLifecycleRoutesFencedDrainTest::node)
                        .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    private static org.pragmatica.serialization.Serializer noopSerializer() {
        return new org.pragmatica.serialization.Serializer() {
            @Override
            public <T> void write(io.netty.buffer.ByteBuf byteBuf, T object) {}
        };
    }

    private Artifact slice(String name, int instances, int minAvailable) {
        var artifact = ArtifactBase.artifactBase("org.example:" + name).unwrap().withVersion(V1);

        apply(new KVCommand.Put<>(SliceTargetKey.sliceTargetKey(artifact.base()),
                                  SliceTargetValue.sliceTargetValue(V1, instances, minAvailable, Option.none())));

        return artifact;
    }

    private void host(Artifact artifact, NodeId... nodes) {
        for (var node : nodes) {
            apply(new KVCommand.Put<>(NodeArtifactKey.nodeArtifactKey(node, artifact),
                                      NodeArtifactValue.nodeArtifactValue(SliceState.ACTIVE)));
        }
    }

    private void apply(KVCommand<AetherKey> command) {
        kvStore.process(kvStore.createBatch(List.of(command)));
    }

    /// Every present member reports READY, so the readiness gate passes and a refusal is the witness's or the guards'.
    private ClusterSyncCollector metricsCollector() {
        var states = presentMembers().stream()
                                     .collect(Collectors.toMap(peer -> peer,
                                                               peer -> notReady.contains(peer)
                                                                       ? NodeReportedState.SYNCING
                                                                       : NodeReportedState.READY));

        return (ClusterSyncCollector) Proxy.newProxyInstance(ClusterSyncCollector.class.getClassLoader(),
                                                             new Class[]{ClusterSyncCollector.class},
                                                             (_, method, _) -> switch (method.getName()) {
                                                                 case "reportedStates" -> Map.copyOf(states);
                                                                 case "hasAuthoritativeReadiness" -> Boolean.TRUE;
                                                                 default -> throw new UnsupportedOperationException("Not implemented: " + method.getName());
                                                             });
    }

    private ManageableNode nodeProxy() {
        return (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                       new Class[]{ManageableNode.class},
                                                       (_, method, args) -> switch (method.getName()) {
                                                           case "metricsCollector" -> metricsCollector();
                                                           case "coreNodeIds" -> presentMembers();
                                                           case "membershipFsm" -> fsm;
                                                           case "kvStore" -> kvStore;
                                                           case "leader" -> Option.none();
                                                           case "self" -> new NodeId("handler-self");
                                                           case "route" -> recordRoute(args);
                                                           default -> throw new UnsupportedOperationException("Not implemented in test proxy: " + method.getName());
                                                       });
    }

    private Object recordRoute(Object[] args) {
        routedEvents.add(String.valueOf(args[0]));
        routedObjects.add(args[0]);

        return null;
    }

    private static MembershipFsm fsmAllCore(Set<NodeId> ids) {
        var fsm = MembershipFsm.membershipFsm();

        ids.forEach(id -> promoteCore(fsm, id));

        return fsm;
    }

    private static void promoteCore(MembershipFsm fsm, NodeId id) {
        fsm.onSwimHealthy(id, 1L);
        fsm.onMemberDescriptor(NodeInfo.nodeInfo(id,
                                                 NodeAddress.nodeAddress("host-x", 6000).unwrap(),
                                                 Map.of(NodeInfo.LABEL_ROLE, "core")));
    }
}
