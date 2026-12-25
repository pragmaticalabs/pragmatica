// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.UnconfirmedTerminationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testing.ControlledTime;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4363: what the answer of a reap does when the unconfirmed-termination mark it was asked under has changed meanwhile. Public behaviour only:
/// the provider calls, the operator events and the committed marks. An operator's forced clear does not stop a reap that is under way: the
/// reap lists again, deletes an instance that is still listed exactly once, and says nothing when none is.
class ClusterTopologyManagerMarkAnswersTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId LOST = nodeId("aether-prod-node-01J00000000000000000000001").unwrap();
    private static final String LOGGER_NAME = "org.pragmatica.aether.deployment.cluster.ClusterTopologyManager";
    /// A failed reap is retried every sixth of it (300 ms); a refused reap and a drain's grace take the whole of it; a mark is re-checked every
    /// five of it (9 s), which is longer than a test needs.
    private static final long PROVISIONING_WINDOW_MILLIS = 1800;
    private static final TimeSpan PATIENCE = timeSpan(15).seconds();
    private static final String DRAIN = "test-drain";
    private static final long DRAIN_LIMIT_SECONDS = 5;
    /// For a test that needs the re-check: it comes every 3 s, and a failed reap is retried every 100 ms.
    private static final long SHORT_WINDOW_MILLIS = 600;
    /// For a test that needs the whole bound of a refused reap: its retries take 3.6 s.
    private static final long REFUSAL_WINDOW_MILLIS = 60;
    private static final String OPERATOR_ONLY = "the cluster will not re-check";
    private static final Cause ANSWER_LOST = EnvironmentError.operationNotSupported("the answer of the store was lost");

    /// The committed delete of a mark reaches the manager as a notification, before or after the answer to the operator who asked for it.
    enum DeleteNotice {
        BEFORE_THE_ANSWER,
        AFTER_THE_ANSWER
    }

    private final AtomicReference<List<InstanceInfo>> shown = new AtomicReference<>(List.of());
    private final List<String> terminated = new CopyOnWriteArrayList<>();
    /// The listings a reap makes, counted apart from the pure reads of a clear and of a second look.
    private final AtomicInteger listings = new AtomicInteger();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicBoolean listingsFail = new AtomicBoolean(false);
    private final AtomicReference<Cause> listingFailure = new AtomicReference<>(EnvironmentError.operationNotSupported("transient listing failure"));
    /// One-shot: the next call of the kind is answered by the test.
    private final AtomicReference<Option<Promise<List<InstanceInfo>>>> heldListing = new AtomicReference<>(Option.none());
    private final AtomicReference<Option<Promise<List<InstanceInfo>>>> heldRead = new AtomicReference<>(Option.none());
    private final AtomicReference<Option<Promise<Unit>>> heldTerminate = new AtomicReference<>(Option.none());
    /// A terminate is accepted and the instance stays listed, so every reap fails for good.
    private final AtomicBoolean terminatesDeleteNothing = new AtomicBoolean(false);

    private final Map<NodeId, UnconfirmedTerminationValue> marks = new ConcurrentHashMap<>();
    private final AtomicBoolean storeRefuses = new AtomicBoolean(false);
    /// One-shot: the next delete of a mark is refused, its answer is given by the test, or both.
    private final AtomicBoolean nextDeleteRefused = new AtomicBoolean(false);
    private final AtomicReference<Option<Promise<Unit>>> heldDeleteAnswer = new AtomicReference<>(Option.none());
    /// One-shot: the next write of a mark reaches the store, and is answered, when the test says so.
    private final AtomicReference<Option<Promise<Unit>>> heldMarkWrite = new AtomicReference<>(Option.none());
    private final AtomicReference<DeleteNotice> notice = new AtomicReference<>(DeleteNotice.BEFORE_THE_ANSWER);
    private final AtomicReference<Runnable> onNextMarksRead = new AtomicReference<>(() -> {});

    private final Set<NodeId> live = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean provisionsAccepted = new AtomicBoolean(false);
    private final AtomicInteger provisions = new AtomicInteger();
    private final AtomicReference<Runnable> onNextLifeRead = new AtomicReference<>(() -> {});
    private final AtomicBoolean autoHealEnabled = new AtomicBoolean(true);
    private final AtomicReference<Option<String>> refusal = new AtomicReference<>(Option.none());
    private final List<OperatorWarning> events = new CopyOnWriteArrayList<>();
    private final Semaphore drained = new Semaphore(0);
    private final OperatorWarningSink sink = OperatorWarningSink.handingOffTo(this::deliver);
    private LogCapture log;
    private ClusterTopologyManager ctm;

    /// Timers, retries and awaits run on this clock; it moves only inside a call of the test.
    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    @BeforeEach
    void setUp() {
        log = LogCapture.capture(LOGGER_NAME, Level.WARN, false);
        manageWithin(PROVISIONING_WINDOW_MILLIS);
        show("i-1");
    }

    /// Replaces the manager, not activated yet, by one with this provisioning window.
    private void manageWithin(long windowMillis) {
        ctm = newCtm(windowMillis);
        ctm.setRetirementRefusal(_ -> refusal.get());
        ctm.setOperatorWarningSink(sink);
        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> Option.some(new LeaderValue(SELF, 1)),
                                                                              _ -> Option.none(),
                                                                              this::apply));
        ctm.setUnconfirmedMarks(this::readMarks);
    }

    @AfterEach
    void tearDown() {
        ctm.deactivate();
        log.close();
    }

    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_listingInFlight_listed_terminatedOnce(DeleteNotice order) {
        var listing = adoptedMarkWithItsRecheckListing();

        clear(order);
        listing.succeed(List.of(instance("i-1")));

        assertTerminatedOnceInSilence();
    }

    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_listingInFlight_gone_noTerminateNoWarning(DeleteNotice order) {
        var listing = adoptedMarkWithItsRecheckListing();

        clear(order);
        showNothing();
        listing.succeed(List.of(instance("i-1")));

        assertListedAgainInSilence(1);
    }

    /// An empty listing asked for before the clear and answered after it ends the chain: nothing is left to ask about.
    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_listingInFlight_empty_endsSilently_notAskedAgain(DeleteNotice order) {
        var listing = adoptedMarkWithItsRecheckListing();

        clear(order);
        listingsFail.set(true);
        listing.succeed(List.of());
        settle();

        assertThat(listings.get()).as("listings").isEqualTo(1);
        assertThat(terminated).as("instances terminated").isEmpty();
        assertOnlyTheClearWasAnnounced();
    }

    /// A named limit: a listing that fails after the clear says nothing about the instance, so it is asked for again, and a provider that stays down
    /// gets the node warned about and marked once more.
    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_listingInFlight_failed_askedAgain_warnedAndMarkedAgain(DeleteNotice order) {
        var listing = adoptedMarkWithItsRecheckListing();

        clear(order);
        listingsFail.set(true);
        listing.fail(ANSWER_LOST);

        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED) == 1);
        settle();

        assertWarnedAndMarked(1);
    }

    /// What "cleared" leaves behind, and the control of the two rows below: an empty listing is taken as the end of the instance, not as a doubt.
    @Test
    void cleared_emptyListingIsTakenAsTheEnd() {
        clearedMarkOfANodeNeverSeen();

        assertThat(ctm.reapRetired(LOST, SourceName.DEFAULT, false).await().isSuccess()).as("gone, by the operator's word").isTrue();
    }

    @Test
    void cleared_thenJoinedAgain_emptyListingIsADoubtAgain() {
        clearedMarkOfANodeNeverSeen();

        ctm.onMembershipDecision(MembershipDecision.nodeJoined(LOST, List.of(SELF, LOST)));
        settle();

        assertThat(ctm.reapRetired(LOST, SourceName.DEFAULT, false).await().isFailure()).as("the clear was about an earlier life").isTrue();
    }

    @Test
    void cleared_thenDispatchedAgainUnderTheSameId_emptyListingIsADoubtAgain() {
        clearedMarkOfANodeNeverSeen();
        provisionsAccepted.set(true);

        ctm.provisionReplacement(LOST, Option.none(), Set.of(SELF), NodeRole.WORKER, SourceName.DEFAULT)
           .await()
           .onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));
        awaitUntil(() -> provisions.get() == 1);
        settle();

        assertThat(ctm.reapRetired(LOST, SourceName.DEFAULT, false).await().isFailure()).as("the clear was about an earlier instance").isTrue();
    }

    /// The mark says a listing succeeded and showed nothing, so no evidence of an instance is left and only the clear speaks for it.
    private void clearedMarkOfANodeNeverSeen() {
        showNothing();
        marks.put(LOST, new UnconfirmedTerminationValue("left by an earlier leader", false, true));
        ctm.activate();
        clear(DeleteNotice.BEFORE_THE_ANSWER);
        settle();
    }

    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_retryPending_listed_terminatedOnce(DeleteNotice order) {
        adoptedMarkWithAFailedReap();

        clear(order);
        listingsFail.set(false);

        assertTerminatedOnceInSilence();
    }

    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_retryPending_gone_noTerminateNoWarning(DeleteNotice order) {
        adoptedMarkWithAFailedReap();

        clear(order);
        showNothing();
        var before = listings.get();
        listingsFail.set(false);

        assertListedAgainInSilence(before);
    }

    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_refusedReapPending_listed_terminatedOnce(DeleteNotice order) {
        adoptedMarkWithARefusedReap();

        clear(order);
        refusal.set(Option.none());

        assertTerminatedOnceInSilence();
    }

    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_refusedReapPending_gone_noTerminateNoWarning(DeleteNotice order) {
        adoptedMarkWithARefusedReap();

        clear(order);
        showNothing();
        var before = listings.get();
        refusal.set(Option.none());

        assertListedAgainInSilence(before);
    }

    /// The instance stays listed and the node shows no life, so only the join itself can stop the reap the clear left under way.
    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_thenRejoin_noTerminate(DeleteNotice order) {
        adoptedMarkWithAFailedReap();

        clear(order);
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(LOST, List.of(SELF, LOST)));
        var before = listings.get();
        listingsFail.set(false);

        settle();
        assertThat(terminated).as("instances terminated").isEmpty();
        assertThat(listings.get()).as("listings after the join").isEqualTo(before);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).isZero();
    }

    /// The second look at a confirmed node finds a new instance and starts a new attempt; the warning raised before it is still open. The store
    /// refuses every write, so nothing but the manager's own memory can close it.
    @Test
    void secondLook_newInstanceUnderAnOpenWarning_confirmedOnce() {
        storeRefuses.set(true);
        ctm.activate();
        confirmFirstReap();
        live.add(LOST);
        ctm.drainNode(LOST, DrainReason.JOIN_GRACE_REAP);
        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED) == 1);

        live.remove(LOST);
        show("i-2");
        lost();

        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED) > 0);
        settle();
        assertThat(terminated).as("instances terminated").containsExactly("i-1", "i-2");
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED)).as("CONFIRMED events: %s", events).isEqualTo(1);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).as("UNCONFIRMED events: %s", events).isEqualTo(1);
    }

    /// The node is removed after the new tenure began and before that tenure read the committed marks: the read of the marks is where it lands.
    @Test
    void nodeRemoved_betweenTheStartOfATenureAndItsAdoptionOfTheMarks_terminatedOnce() {
        ctm.activate();
        listingsFail.set(true);
        lost();
        awaitUntil(() -> warned("retries left"));
        ctm.deactivate();
        listingsFail.set(false);
        var before = listings.get();
        var listing = holdNext(heldListing);
        onNextMarksRead.set(this::lost);

        ctm.activate();
        assertThat(listings.get()).as("the reap was asked while the tenure was starting").isEqualTo(before + 1);
        listing.succeed(List.of(instance("i-1")));

        awaitUntil(() -> !terminated.isEmpty());
        settle();
        assertThat(terminated).as("instances terminated").containsExactly("i-1");
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).isZero();
    }

    /// The clear ends the attempt of the directed reap while its terminate is in flight. The instance is gone all the same, so the held warning ends.
    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void forcedClear_directedTerminateInFlight_heldReapReleasedOnce(DeleteNotice order) {
        autoHealEnabled.set(false);
        adoptMark();
        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_REAP_HELD) == 1);
        var terminate = holdNext(heldTerminate);
        ctm.drainNode(LOST, DrainReason.REPLACED);
        awaitUntil(() -> !terminated.isEmpty());

        clear(order);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_REAP_RELEASED)).as("released before the instance is gone").isZero();
        showNothing();
        terminate.succeed(Unit.unit());

        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_REAP_RELEASED) > 0);
        settle();
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_REAP_RELEASED)).as("RELEASED events: %s", events).isEqualTo(1);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_REAP_HELD)).as("HELD events: %s", events).isEqualTo(1);
        assertThat(terminated).as("instances terminated").containsExactly("i-1");
        assertOnlyTheClearWasAnnounced();
    }

    /// The first reap's listing is answered after a second reap confirmed the node, and shows an instance that confirmation did not cover.
    @Test
    void listingAnsweredAfterAConfirmation_showsANewInstance_theNewInstanceIsTerminated() {
        ctm.activate();
        var listing = holdNext(heldListing);
        lost();
        awaitUntil(() -> listings.get() == 1);
        confirmFirstReap();

        show("i-2");
        listing.succeed(List.of(instance("i-2")));

        assertTerminated("i-1", "i-2");
    }

    /// The same for a second look: its read is answered after another reap deleted what that reap saw, and shows a third instance.
    @Test
    void secondLookAnsweredAfterAConfirmation_showsANewInstance_theNewInstanceIsTerminated() {
        ctm.activate();
        confirmFirstReap();
        show("i-2");
        var before = reads.get();
        var read = holdNext(heldRead);
        ctm.drainNode(LOST, DrainReason.JOIN_GRACE_REAP);
        awaitUntil(() -> reads.get() == before + 1);
        lost();
        assertTerminated("i-1", "i-2");

        show("i-3");
        read.succeed(List.of(instance("i-3")));

        assertTerminated("i-1", "i-2", "i-3");
    }

    /// The second look renews the attempt while the clear's delete is in flight. The delete committed, so the failure that follows is a new warning.
    @ParameterizedTest
    @EnumSource(DeleteNotice.class)
    void clearInFlight_reapRenewed_deleteCommitted_warnsAgainOnce(DeleteNotice order) {
        openWarning();
        notice.set(order);
        var clear = clearWithItsDeleteInFlight();
        assertThat(marks).as("committed marks after the delete").isEmpty();
        var givenUp = startFailingReap("i-2");

        clear.answer().succeed(Unit.unit());
        assertThat(clear.outcome().await().isSuccess()).as("the clear succeeded").isTrue();
        if (order == DeleteNotice.AFTER_THE_ANSWER) {
            deliverDelete(LOST);
        }

        awaitReapGivenUp(givenUp);
        assertWarnedAndMarked(2);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CLEARED)).as("CLEARED events: %s", events).isEqualTo(1);
    }

    /// The same with the delete refused: the first warning is still open and its mark still stands, so nothing is said again.
    @Test
    void clearInFlight_reapRenewed_deleteRefused_staysMarkedNoSecondWarning() {
        openWarning();
        nextDeleteRefused.set(true);
        var clear = clearWithItsDeleteInFlight();
        var givenUp = startFailingReap("i-2");

        clear.answer().succeed(Unit.unit());
        assertClearFailed(clear.outcome());

        awaitReapGivenUp(givenUp);
        assertWarnedAndMarked(1);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CLEARED)).as("CLEARED events: %s", events).isZero();
    }

    /// The delete that is answered late took the earlier mark; the warning raised since has its own.
    @Test
    void clearInFlight_confirmedAndRaisedAgain_oldDeleteCommitted_staysMarked() {
        openWarning();
        var clear = clearWithItsDeleteInFlight();
        confirmReap("i-2");
        warnWhileTheNodeShowsLife(2);

        clear.answer().succeed(Unit.unit());
        assertThat(clear.outcome().await().isSuccess()).as("the clear succeeded").isTrue();

        awaitReapGivenUp(startFailingReap("i-3"));
        assertWarnedAndMarked(2);
    }

    /// The confirmation closed the warning and removed its mark, so a refused delete has nothing to set back: the next failure is announced.
    @Test
    void clearInFlight_confirmedMeanwhile_deleteRefused_isNotMarkedAgain() {
        openWarning();
        nextDeleteRefused.set(true);
        var clear = clearWithItsDeleteInFlight();
        confirmReap("i-2");
        assertThat(marks).as("committed marks after the confirmation").isEmpty();

        clear.answer().succeed(Unit.unit());
        assertClearFailed(clear.outcome());

        warnWhileTheNodeShowsLife(2);
    }

    /// The mark of the earlier incarnation went with the join.
    @Test
    void clearInFlight_rejoinedMeanwhile_deleteRefused_isNotMarkedAgain() {
        openWarning();
        nextDeleteRefused.set(true);
        var clear = clearWithItsDeleteInFlight();
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(LOST, List.of(SELF, LOST)));
        assertThat(marks).as("committed marks after the join").isEmpty();

        clear.answer().succeed(Unit.unit());
        assertClearFailed(clear.outcome());

        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(2);
    }

    /// The operator was not told that the clear succeeded, so the warning stays open and the retry of the clear closes it.
    @Test
    void clearInFlight_answerLost_staysMarkedAndTheRetryCloses() {
        openWarning();
        var clear = clearWithItsDeleteInFlight();
        var givenUp = startFailingReap("i-2");

        clear.answer().fail(ANSWER_LOST);
        assertClearFailed(clear.outcome());

        awaitReapGivenUp(givenUp);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).as("UNCONFIRMED events: %s", events).isEqualTo(1);
        assertThat(forcedClear().await().isSuccess()).as("the retry of the clear succeeded").isTrue();
        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CLEARED) > 0);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CLEARED)).as("CLEARED events: %s", events).isEqualTo(1);
    }

    /// The delivered delete of an adopted mark is the proof the lost answer would have been.
    @Test
    void clearInFlight_deleteDelivered_answerLost_isNotMarkedAgain() {
        terminatesDeleteNothing.set(true);
        adoptMark();
        awaitUntil(() -> !terminated.isEmpty());
        var clear = clearWithItsDeleteInFlight();

        clear.answer().fail(ANSWER_LOST);
        assertClearFailed(clear.outcome());

        awaitReapGivenUp(startFailingReap("i-1"));
        assertWarnedAndMarked(1);
    }

    /// The store no longer holds the mark and the operator's answer is lost, so only the confirmation can close the warning.
    @Test
    void clearInFlight_confirmedAfterTheCommit_answerLost_theWarningIsClosed() {
        openWarning();
        var clear = clearWithItsDeleteInFlight();
        assertThat(marks).as("committed marks after the delete").isEmpty();
        confirmReap("i-2");

        clear.answer().fail(ANSWER_LOST);
        assertClearFailed(clear.outcome());

        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED)).as("CONFIRMED events: %s", events).isEqualTo(1);
    }

    /// A reap that fails for good while the delete is in flight is announced: the first warning is on its way out.
    @Test
    void clearInFlight_reapFailsForGood_warnsAgain() {
        openWarning();
        var clear = clearWithItsDeleteInFlight();

        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(2);

        clear.answer().succeed(Unit.unit());
        assertThat(clear.outcome().await().isSuccess()).as("the clear succeeded").isTrue();
        assertWarnedAndMarked(2);
    }

    /// #4109: the failure of a reap that is given up is stored in the mark and raised; a throwable's text reaches neither.
    @Test
    void reapGivenUp_whenTheListingFailureNamesAPath_theWarningCarriesClientTextOnly() {
        var sentinel = "/srv/secret/SENTINEL-4109";

        listingFailure.set(EnvironmentError.listInstancesFailed(new IllegalStateException(sentinel)));
        listingsFail.set(true);
        ctm.activate();
        lost();
        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED) == 1);

        assertThat(delivered()).filteredOn(event -> event.code() == OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)
                          .singleElement()
                          .extracting(OperatorWarning::message)
                          .asString()
                          .doesNotContain(sentinel)
                          .contains("instance of " + LOST.id() + ": Instance listing failed");
        assertThat(warned(sentinel)).as("the node log keeps the full message").isTrue();
    }

    /// The same for a reap that was under way when the clear was asked, so both carry one attempt: the mark of the new warning is not the clear's to drop.
    @Test
    void clearInFlight_reapUnderWayFailsForGood_theNewWarningStays() {
        openWarning();
        var givenUp = startFailingReap("i-2");
        var clear = clearWithItsDeleteInFlight();

        awaitReapGivenUp(givenUp);
        assertWarnedAndMarked(2);
        clear.answer().succeed(Unit.unit());
        assertThat(clear.outcome().await().isSuccess()).as("the clear succeeded").isTrue();

        awaitReapGivenUp(startFailingReap("i-3"));
        assertWarnedAndMarked(2);
    }

    /// A clear that stops before its delete leaves the warning as it was.
    @Test
    void clearRefusedByTheProvider_staysMarkedNoSecondWarning() {
        openWarning();
        show("i-2");

        assertClearFailed(ctm.clearUnconfirmed(LOST, "alice", "unknown", false));

        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(1);
    }

    /// Two clears of one mark in flight. The delete of the first committed, so the refusal of the second does not set the mark back, although it is
    /// answered first.
    @Test
    void twoClears_refusalAnsweredBeforeTheCommit_nextFailureIsAnnounced() {
        openWarning();
        var secondRead = holdNext(heldRead);
        var second = forcedClear();
        var first = clearWithItsDeleteInFlight();

        secondRead.succeed(shown.get());
        assertClearFailed(second);
        first.answer().succeed(Unit.unit());
        assertClearSucceeded(first.outcome());
        assertThat(marks).as("committed marks after the clears").isEmpty();

        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(2);
    }

    /// The same, answered in the order the store decided.
    @Test
    void twoClears_refusalAnsweredAfterTheCommit_nextFailureIsAnnounced() {
        openWarning();
        var secondRead = holdNext(heldRead);
        var second = forcedClear();
        var first = clearWithItsDeleteInFlight();

        first.answer().succeed(Unit.unit());
        assertClearSucceeded(first.outcome());
        secondRead.succeed(shown.get());
        assertClearFailed(second);
        assertThat(marks).as("committed marks after the clears").isEmpty();

        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(2);
    }

    /// Between the two answers the store holds no mark, so a reap that fails for good there is announced.
    @Test
    void twoClears_reapFailsBetweenTheRefusalAndTheCommit_warnsAgain() {
        openWarning();
        var secondRead = holdNext(heldRead);
        var second = forcedClear();
        var first = clearWithItsDeleteInFlight();

        secondRead.succeed(shown.get());
        assertClearFailed(second);
        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(2);

        first.answer().succeed(Unit.unit());
        assertClearSucceeded(first.outcome());
        awaitReapGivenUp(startFailingReap("i-3"));
        assertWarnedAndMarked(2);
    }

    /// The first delete is refused and the second commits: the mark is gone whichever is answered first.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void twoClears_firstRefusedSecondCommitted_nextFailureIsAnnounced(boolean refusalFirst) {
        openWarning();
        nextDeleteRefused.set(true);
        var refused = clearWithItsDeleteInFlight();
        var committed = clearWithItsDeleteInFlight();
        assertThat(marks).as("committed marks after the second delete").isEmpty();

        if (refusalFirst) {
            answerRefusal(refused);
            answerCommit(committed);
        } else {
            answerCommit(committed);
            answerRefusal(refused);
        }

        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(2);
    }

    /// The same with the attempt renewed by the second look while both deletes are in flight.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void twoClears_reapRenewed_firstRefusedSecondCommitted_warnsAgainOnce(boolean refusalFirst) {
        openWarning();
        nextDeleteRefused.set(true);
        var refused = clearWithItsDeleteInFlight();
        var committed = clearWithItsDeleteInFlight();
        var givenUp = startFailingReap("i-2");

        if (refusalFirst) {
            answerRefusal(refused);
            answerCommit(committed);
        } else {
            answerCommit(committed);
            answerRefusal(refused);
        }

        awaitReapGivenUp(givenUp);
        assertWarnedAndMarked(2);
    }

    /// No delete committed, so the mark and its warning stand once the last refusal is in.
    @Test
    void twoClears_bothRefused_staysMarkedNoSecondWarning() {
        openWarning();
        nextDeleteRefused.set(true);
        var first = clearWithItsDeleteInFlight();
        nextDeleteRefused.set(true);
        var second = clearWithItsDeleteInFlight();

        answerRefusal(first);
        answerRefusal(second);

        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(1);
    }

    /// The second clear finds no mark left to delete, so both succeed, and the late answer of the first changes nothing.
    @Test
    void twoClears_bothCommitted_nextFailureIsAnnounced() {
        openWarning();
        var first = clearWithItsDeleteInFlight();

        assertClearSucceeded(forcedClear());
        answerCommit(first);

        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(2);
    }

    /// A warning is raised between the two clears. The commit of the first delete took the earlier mark; the second is refused, so the later mark stands.
    @Test
    void raisedBetweenTwoClears_firstCommittedSecondRefused_staysMarkedNoThirdWarning() {
        openWarning();
        var first = clearWithItsDeleteInFlight();
        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(2);
        nextDeleteRefused.set(true);
        var second = clearWithItsDeleteInFlight();

        answerCommit(first);
        answerRefusal(second);

        awaitReapGivenUp(startFailingReap("i-3"));
        assertWarnedAndMarked(2);
    }

    /// The other way round: the refusal of the first delete is about the earlier mark, and the second delete took the later one.
    @Test
    void raisedBetweenTwoClears_firstRefusedSecondCommitted_nextFailureIsAnnounced() {
        openWarning();
        nextDeleteRefused.set(true);
        var first = clearWithItsDeleteInFlight();
        awaitReapGivenUp(startFailingReap("i-2"));
        assertWarnedAndMarked(2);
        var second = clearWithItsDeleteInFlight();
        assertThat(marks).as("committed marks after the second delete").isEmpty();

        answerRefusal(first);
        answerCommit(second);

        awaitReapGivenUp(startFailingReap("i-3"));
        assertWarnedAndMarked(3);
    }

    private static void answerCommit(ClearInFlight clear) {
        clear.answer().succeed(Unit.unit());
        assertClearSucceeded(clear.outcome());
    }

    private static void answerRefusal(ClearInFlight clear) {
        clear.answer().succeed(Unit.unit());
        assertClearFailed(clear.outcome());
    }

    private static void assertClearSucceeded(Promise<Unit> outcome) {
        assertThat(outcome.await().isSuccess()).as("the clear succeeded").isTrue();
    }

    /// The clear as its operator sees it, and the answer of the store to its delete.
    private record ClearInFlight(Promise<Unit> outcome, Promise<Unit> answer) {}

    /// The listing was asked about the incarnation before the rejoin. A decommission resets the incarnation count, so only the attempt tells the two apart: the
    /// old empty listing is no evidence about the warning raised since, which met failed listings only.
    @Test
    void chainG6_listingAskedBeforeARejoinAndADecommission_doesNotMarkAbsent() {
        manageWithin(SHORT_WINDOW_MILLIS);
        ctm.activate();
        var listing = holdNext(heldListing);
        lost();
        awaitUntil(() -> listings.get() == 1);
        listingsFail.set(true);
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(LOST, List.of(SELF, LOST)));
        ctm.onMembershipDecision(MembershipDecision.nodeDecommissioned(LOST, List.of(SELF)));
        awaitUntil(() -> warned("retries left"));

        listing.succeed(List.of());

        awaitUntil(() -> marks.containsKey(LOST));
        assertWarnedAndMarked(1);
        assertThat(marks.get(LOST).absent()).as("the mark says a listing showed no instance").isFalse();
        assertThat(warned(OPERATOR_ONLY)).as("the warning says the cluster will not re-check").isFalse();
    }

    /// Two reaps of one node share the attempt, and the raise of one keeps it: what the other then sees is evidence for the open warning, so once the instance
    /// is gone the re-check closes the warning instead of asking for a hand.
    @Test
    void chainG6_overlappingReaps_seenAfterTheOthersRaise_theRecheckCloses() {
        manageWithin(SHORT_WINDOW_MILLIS);
        ctm.activate();
        var listing = holdNext(heldListing);
        lost();
        awaitUntil(() -> listings.get() == 1);
        listingsFail.set(true);
        lost();
        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED) == 1);

        listing.succeed(List.of(instance("i-1")));
        // Twice the settling time is longer than the retries of the first reap, whose listings after the terminate all fail.
        settle();
        settle();
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED)).as("CONFIRMED events before a listing succeeds").isZero();
        showNothing();
        listingsFail.set(false);

        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED) > 0 || warned(OPERATOR_ONLY));
        settle();
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED)).as("CONFIRMED events: %s", events).isEqualTo(1);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).as("UNCONFIRMED events: %s", events).isEqualTo(1);
        assertThat(marks).as("committed marks").isEmpty();
    }

    /// The first reap's terminate is answered after a second reap confirmed the node and a newer warning was raised: its confirmation is about the older attempt.
    @Test
    void chainG6_oldConfirmation_doesNotCloseANewerWarning() {
        ctm.activate();
        var terminate = holdNext(heldTerminate);
        lost();
        awaitUntil(() -> heldTerminate.get().isEmpty());
        lost();
        assertTerminated("i-1", "i-1");
        warnWhileTheNodeShowsLife(1);
        var before = listings.get();

        terminate.succeed(Unit.unit());

        awaitUntil(() -> listings.get() > before);
        settle();
        assertWarnedAndMarked(1);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED)).as("CONFIRMED events: %s", events).isZero();
    }

    /// The caller's listing is answered after the drain's own reap confirmed the node, and shows only the instance that reap deleted.
    @Test
    void reapRetired_confirmedByTheDrainsReapMeanwhile_answersGone() {
        ctm.activate();
        var listing = holdNext(heldListing);
        var answer = ctm.reapRetired(LOST, SourceName.DEFAULT, false);
        awaitUntil(() -> listings.get() == 1);
        ctm.drainNode(LOST, DrainReason.REPLACED);
        assertTerminated("i-1");

        listing.succeed(List.of(instance("i-1")));

        assertThat(answer.await().isSuccess()).as("the caller hears that the instance is gone").isTrue();
        assertTerminated("i-1");
    }

    /// The write of the raise commits only after the operator cleared the warning, so the store holds a mark no open warning belongs to. The clear attested that
    /// the instance is gone: the re-check that finds the mark removes it and warns nobody.
    @Test
    void chainG6_raiseCommittedAfterItsClear_theRecheckDoesNotWarn() {
        manageWithin(SHORT_WINDOW_MILLIS);
        ctm.activate();
        showNothing();
        listingsFail.set(true);
        var write = holdNext(heldMarkWrite);
        lost();
        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED) == 1);
        clear(DeleteNotice.BEFORE_THE_ANSWER);
        write.succeed(Unit.unit());
        awaitUntil(() -> marks.containsKey(LOST));
        listingsFail.set(false);
        var before = listings.get();

        awaitUntil(() -> listings.get() > before);
        settle();
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).as("UNCONFIRMED events: %s", events).isEqualTo(1);
        assertThat(marks).as("committed marks").isEmpty();
    }

    /// The refusal of the incarnation before the rejoin has a chain of its own, which ends with its attempt. The refusal after the rejoin starts another, with
    /// the full bound, and warns once when that is spent.
    @Test
    void refusedReap_rejoinedAndRefusedAgain_startsItsOwnChainAndWarns() {
        manageWithin(REFUSAL_WINDOW_MILLIS);
        refusal.set(Option.some("still an installed voter"));
        ctm.activate();
        lost();
        awaitAtOnce(() -> logged("REFUSED — still an installed voter; retrying every") == 1);
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(LOST, List.of(SELF, LOST)));
        var before = logged("still REFUSED");
        lost();
        awaitAtOnce(() -> logged("REFUSED — still an installed voter; retrying every") == 2);

        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED) > 0);
        settle();
        assertThat(logged("still REFUSED") - before).as("refused retries after the rejoin").isEqualTo(ClusterTopologyManagerRecord.REFUSED_REAP_RETRIES);
        assertWarnedAndMarked(1);
        assertThat(terminated).as("instances terminated").isEmpty();
    }

    /// The node rejoins while a tick of its refused reap waits for the retirement verdict. The rejoin ended that reap, so nothing of it is parked for the new
    /// incarnation: SWIM FAULTY alone, without a `NodeRemoved`, terminates nothing.
    @Test
    void refusedReap_rejoinedWhileATickReadsTheVerdict_swimFaultyTerminatesNothing() {
        manageWithin(SHORT_WINDOW_MILLIS);
        var heldVerdict = new AtomicReference<Option<Promise<Unit>>>(Option.none());
        ctm.setRetirementRefusal(_ -> verdictAfter(heldVerdict));
        refusal.set(Option.some("still an installed voter"));
        ctm.activate();
        lost();
        awaitUntil(() -> logged("still REFUSED") == 1);
        var verdict = holdNext(heldVerdict);
        awaitUntil(() -> heldVerdict.get().isEmpty());
        show("i-2");
        live.add(LOST);
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(LOST, List.of(SELF, LOST)));
        verdict.succeed(Unit.unit());
        settle();

        refusal.set(Option.none());
        live.remove(LOST);
        ctm.onSwimFaulty(LOST);
        settle();
        assertThat(terminated).as("instances terminated; log: %s", log.messages()).isEmpty();
    }

    @Test
    void refusedReap_control_rejoinedBetweenTicks_swimFaultyTerminatesNothing() {
        manageWithin(SHORT_WINDOW_MILLIS);
        var heldVerdict = new AtomicReference<Option<Promise<Unit>>>(Option.none());
        ctm.setRetirementRefusal(_ -> verdictAfter(heldVerdict));
        refusal.set(Option.some("still an installed voter"));
        ctm.activate();
        lost();
        awaitAtOnce(() -> logged("still REFUSED") == 1);
        show("i-2");
        live.add(LOST);
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(LOST, List.of(SELF, LOST)));
        settle();

        refusal.set(Option.none());
        live.remove(LOST);
        ctm.onSwimFaulty(LOST);
        settle();
        assertThat(terminated).as("instances terminated; log: %s", log.messages()).isEmpty();
    }

    /// As above, but the verdict that waited lets the reap go on: it was asked about the instance that is gone, so the rejoined one is not terminated.
    @Test
    void refusedReap_rejoinedWhileATickReadsTheVerdict_noLongerRefused_terminatesNothing() {
        manageWithin(SHORT_WINDOW_MILLIS);
        var heldVerdict = new AtomicReference<Option<Promise<Unit>>>(Option.none());
        ctm.setRetirementRefusal(_ -> verdictAfter(heldVerdict));
        refusal.set(Option.some("still an installed voter"));
        ctm.activate();
        lost();
        awaitUntil(() -> logged("still REFUSED") == 1);
        var verdict = holdNext(heldVerdict);
        awaitUntil(() -> heldVerdict.get().isEmpty());
        rejoinedAs("i-2");
        refusal.set(Option.none());
        verdict.succeed(Unit.unit());

        settle();
        assertThat(terminated).as("instances terminated; log: %s", log.messages()).isEmpty();
    }

    /// The first verdict of a departed node's reap, answered after the node rejoined.
    @Test
    void departedReap_rejoinedWhileItsFirstVerdictIsRead_terminatesNothing() {
        var heldVerdict = new AtomicReference<Option<Promise<Unit>>>(Option.none());
        ctm.setRetirementRefusal(_ -> verdictAfter(heldVerdict));
        ctm.activate();
        var verdict = holdNext(heldVerdict);
        Thread.startVirtualThread(this::lost);
        awaitUntil(() -> heldVerdict.get().isEmpty());
        rejoinedAs("i-2");
        verdict.succeed(Unit.unit());

        settle();
        assertThat(terminated).as("instances terminated; log: %s", log.messages()).isEmpty();
    }

    /// The reap is deferred by evidence of life, the node rejoins, and the evidence is gone at the next re-check. No `NodeRemoved` came for the new incarnation.
    @Test
    void deferredReap_rejoinedBeforeTheRecheck_terminatesNothing() {
        ctm.activate();
        live.add(LOST);
        lost();
        awaitAtOnce(() -> logged("DEFERRED") == 1);
        rejoinedAs("i-2");
        live.remove(LOST);

        settle();
        settle();
        assertThat(terminated).as("instances terminated; log: %s", log.messages()).isEmpty();
    }

    /// The reap is deferred by evidence of life, the node rejoins and stays live until the re-checks would run out. Nothing is parked for the new incarnation.
    @Test
    void deferredReap_rejoinedAndLivePastTheRechecks_swimFaultyTerminatesNothing() {
        manageWithin(SHORT_WINDOW_MILLIS);
        ctm.activate();
        live.add(LOST);
        lost();
        awaitAtOnce(() -> logged("DEFERRED") == 1);
        rejoinedAs("i-2");
        time.advance(timeSpan(2 * SHORT_WINDOW_MILLIS).millis());

        live.remove(LOST);
        ctm.onSwimFaulty(LOST);
        settle();
        assertThat(terminated).as("instances terminated; log: %s", log.messages()).isEmpty();
    }

    /// The node of a dropped replacement joins while its instance is looked up: the lookup was about a node that never joined.
    @Test
    void droppedReplacement_joinedWhileItsInstanceIsLookedUp_terminatesNothing() {
        ctm.activate();
        var listing = holdNext(heldListing);
        ctm.reapDroppedReplacement(LOST, "test", ClusterTopologyManager.DroppedInstance.LISTED);
        awaitUntil(() -> heldListing.get().isEmpty());
        rejoinedAs("i-2");
        live.remove(LOST);
        listing.succeed(List.of(instance("i-2")));

        settle();
        assertThat(terminated).as("instances terminated; log: %s", log.messages()).isEmpty();
    }

    /// The node rejoins after a tick of its refused reap compared the attempt and before it reads the evidence of life. The tick sees life and stops, and
    /// parks nothing for the new incarnation.
    @Test
    void refusedReap_rejoinedWhileATickReadsTheLife_swimFaultyTerminatesNothing() {
        manageWithin(SHORT_WINDOW_MILLIS);
        refusal.set(Option.some("still an installed voter"));
        ctm.activate();
        lost();
        awaitUntil(() -> logged("still REFUSED") == 1);
        var rejoined = new AtomicBoolean(false);
        onNextLifeRead.set(() -> {
            rejoinedAs("i-2");
            rejoined.set(true);
        });
        awaitUntil(rejoined::get);
        settle();

        refusal.set(Option.none());
        live.remove(LOST);
        ctm.onSwimFaulty(LOST);
        settle();
        assertThat(terminated).as("instances terminated; log: %s", log.messages()).isEmpty();
    }

    private boolean showsLife(NodeId node) {
        onNextLifeRead.getAndSet(() -> {}).run();

        return live.contains(node);
    }

    private void rejoinedAs(String instanceId) {
        show(instanceId);
        live.add(LOST);
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(LOST, List.of(SELF, LOST)));
    }

    private Option<String> verdictAfter(AtomicReference<Option<Promise<Unit>>> held) {
        held.getAndSet(Option.none()).onPresent(Promise::await);

        return refusal.get();
    }

    /// A warning this tenure raised, with its mark committed, on a node whose first reap was confirmed: the next reap takes the second look, which
    /// starts a new attempt when it finds a new instance.
    private void openWarning() {
        ctm.activate();
        confirmFirstReap();
        warnWhileTheNodeShowsLife(1);
    }

    private void warnWhileTheNodeShowsLife(int warnings) {
        live.add(LOST);
        ctm.drainNode(LOST, DrainReason.JOIN_GRACE_REAP);
        awaitUntil(() -> eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED) == warnings && marks.containsKey(LOST));
        live.remove(LOST);
    }

    /// Returns once the store has decided on the delete; its answer waits for the test.
    private ClearInFlight clearWithItsDeleteInFlight() {
        var answer = holdNext(heldDeleteAnswer);
        var outcome = forcedClear();

        awaitUntil(() -> heldDeleteAnswer.get().isEmpty());

        return new ClearInFlight(outcome, answer);
    }

    private Promise<Unit> forcedClear() {
        return ctm.clearUnconfirmed(LOST, "alice", "unknown", true);
    }

    private static void assertClearFailed(Promise<Unit> outcome) {
        assertThat(outcome.await().isFailure()).as("the clear failed").isTrue();
    }

    private void confirmReap(String instanceId) {
        show(instanceId);
        lost();
        awaitUntil(() -> terminated.contains(instanceId));
        settle();
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED)).as("CONFIRMED events: %s", events).isEqualTo(1);
    }

    /// Returns the number of reaps given up before this one, once this one has asked for its first terminate.
    private long startFailingReap(String instanceId) {
        var givenUp = reapsGivenUp();
        var before = terminated.size();

        terminatesDeleteNothing.set(true);
        show(instanceId);
        lost();
        awaitUntil(() -> terminated.size() > before && terminated.getLast().equals(instanceId));

        return givenUp;
    }

    /// The last retry is one interval after its announcement, so it has been answered once the settling time is over.
    private void awaitReapGivenUp(long givenUpBefore) {
        awaitUntil(() -> reapsGivenUp() > givenUpBefore);
        settle();
    }

    private long reapsGivenUp() {
        return log.messages().stream().filter(message -> message.contains("; 1 retries left") && message.contains(LOST.id())).count();
    }

    private void assertWarnedAndMarked(int warnings) {
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).as("UNCONFIRMED events: %s", events).isEqualTo(warnings);
        assertThat(marks).as("committed marks").containsOnlyKeys(LOST);
    }

    /// Settles after the terminate, so its confirming listing has been answered too.
    private void confirmFirstReap() {
        lost();
        assertTerminated("i-1");
    }

    private void assertTerminated(String... instances) {
        awaitUntil(() -> terminated.size() >= instances.length);
        settle();
        assertThat(terminated).as("instances terminated").containsExactly(instances);
    }

    private Promise<List<InstanceInfo>> adoptedMarkWithItsRecheckListing() {
        var listing = holdNext(heldListing);

        adoptMark();
        awaitUntil(() -> listings.get() == 1);

        return listing;
    }

    /// Every listing fails until the test lets them succeed, so the reap has a retry pending whenever the clear lands.
    private void adoptedMarkWithAFailedReap() {
        listingsFail.set(true);
        adoptMark();
        awaitUntil(() -> listings.get() == 1);
        lost();
        awaitUntil(() -> warned("retries left"));
    }

    private void adoptedMarkWithARefusedReap() {
        refusal.set(Option.some("still an installed voter"));
        adoptMark();
        lost();
        awaitUntil(() -> warned("REFUSED"));
    }

    /// A mark an earlier leader committed: its instance was seen and its termination was never confirmed.
    private void adoptMark() {
        marks.put(LOST, new UnconfirmedTerminationValue("left by an earlier leader", true, false));
        ctm.activate();
    }

    private void clear(DeleteNotice order) {
        notice.set(order);

        ctm.clearUnconfirmed(LOST, "alice", "unknown", true)
           .await()
           .onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));
        assertThat(marks).as("committed marks after the clear").isEmpty();

        if (order == DeleteNotice.AFTER_THE_ANSWER) {
            deliverDelete(LOST);
        }
    }

    private void assertTerminatedOnceInSilence() {
        awaitUntil(() -> !terminated.isEmpty());
        settle();
        assertThat(terminated).as("instances terminated").containsExactly("i-1");
        assertOnlyTheClearWasAnnounced();
    }

    private void assertListedAgainInSilence(int listingsBefore) {
        awaitUntil(() -> listings.get() > listingsBefore);
        settle();
        assertThat(terminated).as("instances terminated").isEmpty();
        assertOnlyTheClearWasAnnounced();
    }

    private void assertOnlyTheClearWasAnnounced() {
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CLEARED)).as("CLEARED events: %s", events).isEqualTo(1);
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)).as("UNCONFIRMED events: %s", events).isZero();
        assertThat(eventsOf(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED)).as("CONFIRMED events: %s", events).isZero();
        assertThat(marks).as("committed marks").isEmpty();
    }

    private void lost() {
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(LOST, List.of(SELF)));
    }

    private void show(String instanceId) {
        shown.set(List.of(instance(instanceId)));
    }

    private void showNothing() {
        shown.set(List.of());
    }

    private static <T> Promise<T> holdNext(AtomicReference<Option<Promise<T>>> slot) {
        var held = Promise.<T> promise();

        slot.set(Option.some(held));

        return held;
    }

    private void deliver(OperatorWarning warning) {
        if (warning.subject().equals(DRAIN)) {
            drained.release();
        } else {
            events.add(warning);
        }
    }

    /// The events handed to the sink so far. The sink delivers on its own thread, in order, which the controlled clock does not wait for:
    /// a marker goes in behind them and is awaited in real time.
    private List<OperatorWarning> delivered() {
        sink.accept(OperatorWarning.operatorWarning(OperatorWarningCode.INSTANCE_TERMINATION_CLEARED, DRAIN, DRAIN));

        try {
            assertThat(drained.tryAcquire(DRAIN_LIMIT_SECONDS, TimeUnit.SECONDS)).as("the event hand-off drained").isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError("interrupted while the event hand-off drained", e);
        }

        return events;
    }

    private long eventsOf(OperatorWarningCode code) {
        return delivered().stream().filter(event -> event.code() == code && event.subject().equals(LOST.id())).count();
    }

    private boolean warned(String fragment) {
        return logged(fragment) > 0;
    }

    private long logged(String fragment) {
        return log.messages().stream().filter(message -> message.contains(fragment) && message.contains(LOST.id())).count();
    }

    /// As [#awaitUntil]. Time stops at the timer after which the condition first holds, so the test acts before any
    /// further retry.
    private void awaitAtOnce(BooleanSupplier condition) {
        time.until(condition, PATIENCE);
    }

    private void awaitUntil(BooleanSupplier condition) {
        time.until(condition, PATIENCE);
    }

    /// Three retry intervals of a failed reap: long enough for a second, wrong act of a chain to show.
    private void settle() {
        time.advance(timeSpan(PROVISIONING_WINDOW_MILLIS / 2).millis());
    }

    private Map<NodeId, UnconfirmedTerminationValue> readMarks() {
        onNextMarksRead.getAndSet(() -> {}).run();

        return Map.copyOf(marks);
    }

    /// The committed store of the marks: a transaction applies only if every value it expects is the committed one, as the real applier does.
    @SuppressWarnings("unchecked")
    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        var transaction = (KVCommand.LeaderTransaction<AetherKey, AetherValue>) commands.getFirst();
        var delete = transaction.mutations().getFirst().replacement().isEmpty();

        return delete
               ? decided(transaction, true)
               : heldMarkWrite.getAndSet(Option.none()).fold(() -> decided(transaction, false),
                                                             write -> write.flatMap(_ -> decided(transaction, false)));
    }

    private Promise<List<Object>> decided(KVCommand.LeaderTransaction<AetherKey, AetherValue> transaction, boolean delete) {
        var refused = storeRefuses.get() || (delete && nextDeleteRefused.getAndSet(false));
        var accepted = !refused && transaction.mutations().stream().allMatch(this::expectationHolds);

        if (accepted) {
            transaction.mutations().forEach(this::applyMutation);
        }

        var answer = List.<Object> of(new KVCommand.TransactionResult(transaction.transactionId(), accepted));

        return delete
               ? heldDeleteAnswer.getAndSet(Option.none()).or(Promise::unitPromise).map(_ -> answer)
               : Promise.success(answer);
    }

    private boolean expectationHolds(KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        return mutation.key() instanceof UnconfirmedTerminationKey key
               && mutation.expected().equals(Option.option(marks.get(key.nodeId())));
    }

    private void applyMutation(KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        var node = ((UnconfirmedTerminationKey) mutation.key()).nodeId();

        mutation.replacement()
                .onPresent(mark -> marks.put(node, (UnconfirmedTerminationValue) mark))
                .onEmpty(() -> removeCommitted(node));
    }

    private void removeCommitted(NodeId node) {
        marks.remove(node);

        if (notice.get() == DeleteNotice.BEFORE_THE_ANSWER) {
            deliverDelete(node);
        }
    }

    private void deliverDelete(NodeId node) {
        ctm.onUnconfirmedMarkRemove(new ValueRemove<>(new KVCommand.Remove<>(new UnconfirmedTerminationKey(node)), Option.none()));
    }

    private static InstanceInfo instance(String instanceId) {
        return new InstanceInfo(InstanceId.instanceId(instanceId).unwrap(),
                                InstanceStatus.RUNNING,
                                List.of(),
                                InstanceType.ON_DEMAND,
                                Map.of("aether.node-id", LOST.id(), "aether-role", "worker"),
                                Option.some(LOST.id()),
                                Option.none());
    }

    private ClusterTopologyManager newCtm(long windowMillis) {
        var snapshotSource = new StubSnapshotSource();
        var self = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(SELF, 3, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self));
        var router = MessageRouter.mutable();
        var observer = TopologyObserver.topologyObserver(config, router, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), timeSpan(windowMillis).millis()).unwrap();
        var liveness = MembershipLiveness.membershipLiveness(Set::of,
                                                             Set::of,
                                                             this::showsLife,
                                                             _ -> false,
                                                             Set::of,
                                                             () -> 3,
                                                             _ -> Option.some("worker"));

        return ClusterTopologyManager.clusterTopologyManager(observer,
                                                             new ListedLifecycle(),
                                                             autoHeal,
                                                             DeploymentMap.deploymentMap(),
                                                             snapshotSource,
                                                             () -> Option.<ClusterConfigValue> none(),
                                                             _ -> Promise.success(List.<Object> of()),
                                                             () -> AetherValue.ClusterPhase.NORMAL,
                                                             DrainSink.synchronous(_ -> {}, _ -> {}),
                                                             _ -> {},
                                                             this::autoHealState,
                                                             liveness);
    }

    private Option<AutoHealStateValue> autoHealState() {
        return Option.some(new AutoHealStateValue(autoHealEnabled.get(), "test", 0L, 0L, Map.of()));
    }

    /// Lists what the test shows. A terminate records the instances shown at that moment and removes them, unless the test holds its answer.
    private final class ListedLifecycle implements NodeLifecycleManager {
        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source) {
            listings.incrementAndGet();

            return listingsFail.get()
                   ? listingFailure.get().promise()
                   : heldListing.getAndSet(Option.none()).or(() -> Promise.success(shown.get()));
        }

        @Override
        public Promise<List<InstanceInfo>> readInstancesForNode(NodeId node, SourceName source) {
            reads.incrementAndGet();

            return heldRead.getAndSet(Option.none()).or(() -> Promise.success(shown.get()));
        }

        @Override
        public Promise<Unit> terminateNode(NodeId node, SourceName source) {
            shown.get().forEach(instance -> terminated.add(instance.id().value()));

            return heldTerminate.getAndSet(Option.none()).or(this::deleted);
        }

        private Promise<Unit> deleted() {
            if (!terminatesDeleteNothing.get()) {
                showNothing();
            }

            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> terminateNode(NodeId node) {
            return terminateNode(node, SourceName.DEFAULT);
        }

        @Override
        public Option<SourceName> sourceOf(NodeId node) {
            return Option.some(SourceName.DEFAULT);
        }

        @Override
        public boolean holdsReservation(NodeId node) {
            return false;
        }

        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return EnvironmentError.operationNotSupported("executeAction").promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            if (!provisionsAccepted.get()) {
                return EnvironmentError.operationNotSupported("provisionNode").promise();
            }

            provisions.incrementAndGet();

            return Promise.success(instance("i-2"));
        }

        @Override
        public boolean isCloudManaged() {
            return true;
        }
    }

    private static final class StubSnapshotSource implements GenerationSnapshotSource {
        @Override
        public Option<MembershipView> currentMembershipView() {
            return Option.none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }
}
