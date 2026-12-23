// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionSpec;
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
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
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
    private static final Duration PATIENCE = Duration.ofSeconds(15);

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
    /// One-shot: the next call of the kind is answered by the test.
    private final AtomicReference<Option<Promise<List<InstanceInfo>>>> heldListing = new AtomicReference<>(Option.none());
    private final AtomicReference<Option<Promise<List<InstanceInfo>>>> heldRead = new AtomicReference<>(Option.none());
    private final AtomicReference<Option<Promise<Unit>>> heldTerminate = new AtomicReference<>(Option.none());

    private final Map<NodeId, UnconfirmedTerminationValue> marks = new ConcurrentHashMap<>();
    private final AtomicBoolean storeRefuses = new AtomicBoolean(false);
    private final AtomicReference<DeleteNotice> notice = new AtomicReference<>(DeleteNotice.BEFORE_THE_ANSWER);
    private final AtomicReference<Runnable> onNextMarksRead = new AtomicReference<>(() -> {});

    private final Set<NodeId> live = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean autoHealEnabled = new AtomicBoolean(true);
    private final AtomicReference<Option<String>> refusal = new AtomicReference<>(Option.none());
    private final List<OperatorWarning> events = new CopyOnWriteArrayList<>();
    private LogCapture log;
    private ClusterTopologyManager ctm;

    @BeforeEach
    void setUp() {
        log = LogCapture.capture(LOGGER_NAME, Level.WARN, false);
        ctm = newCtm();
        ctm.setRetirementRefusal(_ -> refusal.get());
        ctm.setOperatorWarningSink(OperatorWarningSink.handingOffTo(events::add));
        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> Option.some(new LeaderValue(SELF, 1)),
                                                                              _ -> Option.none(),
                                                                              this::apply));
        ctm.setUnconfirmedMarks(this::readMarks);
        show("i-1");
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

    private long eventsOf(OperatorWarningCode code) {
        return events.stream().filter(event -> event.code() == code && event.subject().equals(LOST.id())).count();
    }

    private boolean warned(String fragment) {
        return log.messages().stream().anyMatch(message -> message.contains(fragment) && message.contains(LOST.id()));
    }

    private static void awaitUntil(java.util.concurrent.Callable<Boolean> condition) {
        await().atMost(PATIENCE).until(condition);
    }

    /// Three retry intervals of a failed reap: long enough for a second, wrong act of a chain to show.
    private static void settle() {
        await().pollDelay(Duration.ofMillis(PROVISIONING_WINDOW_MILLIS / 2)).atMost(PATIENCE).until(() -> true);
    }

    private Map<NodeId, UnconfirmedTerminationValue> readMarks() {
        onNextMarksRead.getAndSet(() -> {}).run();

        return Map.copyOf(marks);
    }

    /// The committed store of the marks: a transaction applies only if every value it expects is the committed one, as the real applier does.
    @SuppressWarnings("unchecked")
    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        var transaction = (KVCommand.LeaderTransaction<AetherKey, AetherValue>) commands.getFirst();
        var accepted = !storeRefuses.get() && transaction.mutations().stream().allMatch(this::expectationHolds);

        if (accepted) {
            transaction.mutations().forEach(this::applyMutation);
        }

        return Promise.success(List.of(new KVCommand.TransactionResult(transaction.transactionId(), accepted)));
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

    private ClusterTopologyManager newCtm() {
        var snapshotSource = new StubSnapshotSource();
        var self = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(SELF, 3, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self));
        var router = MessageRouter.mutable();
        var observer = TopologyObserver.topologyObserver(config, router, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), timeSpan(PROVISIONING_WINDOW_MILLIS).millis()).unwrap();
        var liveness = MembershipLiveness.membershipLiveness(Set::of,
                                                             Set::of,
                                                             live::contains,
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
                   ? EnvironmentError.operationNotSupported("transient listing failure").promise()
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
            showNothing();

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
            return EnvironmentError.operationNotSupported("provisionNode").promise();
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
