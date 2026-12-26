// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.DroppedInstance;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #1111: an in-flight replacement the leader drops (ceiling, FAILED, twelve absent listings, failed create) is reaped through the same confirmed
/// reap as a retirement, driven through the REAL `NodeLifecycleManager` down to a `ComputeProvider` fake. The properties pinned: the instance is
/// terminated with a WARN naming the source, the node and the instance id; a termination that never confirms ends in the unconfirmed-termination
/// event; a node that shows life is never terminated.
class ClusterTopologyManagerDroppedReplacementTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId DROPPED = nodeId("aether-prod-node-01J00000000000000000DROP01").unwrap();
    private static final String NODE_ID_TAG = "aether.node-id";
    private static final String LOGGER_NAME = "org.pragmatica.aether.deployment.cluster.ClusterTopologyManager";

    private final AtomicReference<Promise<List<InstanceInfo>>> listing = new AtomicReference<>(Promise.success(List.of()));
    private final AtomicInteger terminates = new AtomicInteger();
    private final AtomicInteger listings = new AtomicInteger();
    /// The listing calls (1-based) that fail, whatever `listing` holds.
    private final Set<Integer> failingListings = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /// The listing calls (1-based) from which `listing` is switched to the given answer, decided by the fake provider itself on that very call.
    private final Map<Integer, Promise<List<InstanceInfo>>> listingSwitchesAt = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicBoolean terminateRemoves = new AtomicBoolean(true);
    private final AtomicReference<Set<NodeId>> swimAlive = new AtomicReference<>(Set.of());
    private final AtomicReference<Set<NodeId>> trackedMembers = new AtomicReference<>(Set.of());
    private final AtomicReference<Set<NodeId>> inFlightProvisioning = new AtomicReference<>(Set.of());
    /// The instance the node's reservation records, as the capacity boundary answers it.
    private final AtomicReference<Option<NodeLifecycleManager.RecordedInstance>> recorded = new AtomicReference<>(Option.none());
    private LogCapture appender;
    private ClusterTopologyManager ctm;

    @BeforeEach
    void setUp() {
        attachAppender();
        ctm = ctmOver(new SourcedLifecycle(NodeLifecycleManager.nodeLifecycleManager(Option.some(new FakeProvider())), recorded::get));
        ctm.setRetirementRefusal(_ -> Option.none());
        ctm.activate();
    }

    @AfterEach
    void tearDown() {
        ctm.deactivate();
        appender.close();
    }

    private void attachAppender() {
        appender = LogCapture.capture(LOGGER_NAME, Level.WARN, false);
    }

    /// A small provisioning timeout makes every retry interval of the confirmed reap a few milliseconds.
    private ClusterTopologyManager ctmOver(NodeLifecycleManager lifecycleManager) {
        return ctmOver(lifecycleManager, 60);
    }

    /// The provisioning window sets the interval between absence checks (a sixth of it): a long one parks the check between two listings.
    private ClusterTopologyManager ctmOver(NodeLifecycleManager lifecycleManager, long provisioningWindowMillis) {
        var snapshotSource = new StubSnapshotSource();
        var self = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(SELF, 3, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self));
        var router = MessageRouter.mutable();
        var observer = TopologyObserver.topologyObserver(config, router, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), timeSpan(provisioningWindowMillis).millis()).unwrap();
        var liveness = MembershipLiveness.membershipLiveness(Set::of,
                                                             trackedMembers::get,
                                                             node -> swimAlive.get().contains(node),
                                                             _ -> false,
                                                             inFlightProvisioning::get,
                                                             () -> 3,
                                                             _ -> Option.none());

        return ClusterTopologyManager.clusterTopologyManager(observer,
                                                            lifecycleManager,
                                                            autoHeal,
                                                            DeploymentMap.deploymentMap(),
                                                            snapshotSource,
                                                            () -> Option.<ClusterConfigValue> none(),
                                                            commands -> Promise.success(List.<Object> of()),
                                                            () -> AetherValue.ClusterPhase.NORMAL,
                                                            DrainSink.synchronous(_ -> {}, _ -> {}),
                                                            _ -> {},
                                                            Option::none,
                                                            liveness);
    }

    private void providerLists(InstanceInfo... instances) {
        listing.set(Promise.success(List.of(instances)));
    }

    private static InstanceInfo instance(String instanceId, InstanceStatus status) {
        return new InstanceInfo(InstanceId.instanceId(instanceId).unwrap(),
                                status,
                                List.of(),
                                InstanceType.ON_DEMAND,
                                Map.of(NODE_ID_TAG, DROPPED.id()),
                                Option.some(DROPPED.id()),
                                Option.none());
    }

    private boolean warned(String... fragments) {
        return appender.messages()
                       .stream()
                       .anyMatch(message -> List.of(fragments).stream().allMatch(message::contains));
    }

    private static void settle() {
        await().pollDelay(Duration.ofMillis(400)).atMost(Duration.ofSeconds(5)).until(() -> true);
    }

    @Test
    void droppedReplacement_isTerminated_andTheWarnNamesSourceNodeAndInstanceId() {
        providerLists(instance("i-orphan-7", InstanceStatus.RUNNING));

        ctm.reapDroppedReplacement(DROPPED, "still unjoined after its ceiling", DroppedInstance.LISTED);

        await().atMost(Duration.ofSeconds(5)).until(() -> terminates.get() == 1);
        assertThat(warned("in-flight replacement", DROPPED.id(), "i-orphan-7", "source=", "still unjoined after its ceiling")).as("warns: " + appender.messages()).isTrue();
    }

    /// #4284 P1c: the ceiling drops a replacement from inside the in-flight map's own predicate, so its reap starts while the id still reads as in
    /// flight. That is the purpose of the ceiling: being in flight is not evidence of life and must not stop this reap.
    @Test
    void droppedReplacement_stillInFlight_isTerminated() {
        inFlightProvisioning.set(Set.of(DROPPED));

        assertCeilingDropTerminatesOnce("i-inflight-1");
    }

    /// #4284 P1c: a replacement the membership tracks, with no counted, SWIM or transport signal, is not live: its reap terminates.
    @Test
    void droppedReplacement_trackedWithoutASignal_isTerminated() {
        trackedMembers.set(Set.of(DROPPED));

        assertCeilingDropTerminatesOnce("i-tracked-1");
    }

    private void assertCeilingDropTerminatesOnce(String instanceId) {
        providerLists(instance(instanceId, InstanceStatus.RUNNING));

        ctm.reapDroppedReplacement(DROPPED, "still unjoined after its ceiling", DroppedInstance.LISTED);

        await().atMost(Duration.ofSeconds(5)).until(() -> terminates.get() >= 1);
        settle();
        assertThat(terminates.get()).as("terminated once").isEqualTo(1);
    }

    @Test
    void droppedReplacement_whoseTerminationNeverConfirms_endsInTheUnconfirmedEvent() {
        providerLists(instance("i-stuck-1", InstanceStatus.RUNNING));
        terminateRemoves.set(false);

        ctm.reapDroppedReplacement(DROPPED, "the provider reports FAILED", DroppedInstance.LISTED);

        await().atMost(Duration.ofSeconds(10))
               .until(() -> warned("instance-termination-unconfirmed", DROPPED.id()));
        assertThat(terminates.get()).as("the bounded retries each terminated").isGreaterThan(1);
    }

    @Test
    void droppedReplacement_theProviderListedBefore_andNowListsNothing_isConfirmedGone_withoutAnEvent() {
        ctm.reapDroppedReplacement(DROPPED, "the provider reports ABSENT", DroppedInstance.LISTED);

        settle();
        assertThat(terminates.get()).isZero();
        assertThat(warned("instance-termination-unconfirmed")).isFalse();
    }

    /// The conservative reading #2062 fixed for retirements: an empty listing proves nothing for an instance the provider never listed.
    @Test
    void droppedReplacement_neverListed_andListingNothing_isNotConfirmed_andRaisesTheEvent() {
        ctm.reapDroppedReplacement(DROPPED, "twelve absent listings", DroppedInstance.CREATED);

        await().atMost(Duration.ofSeconds(10))
               .until(() -> warned("instance-termination-unconfirmed", DROPPED.id()));
        assertThat(terminates.get()).isZero();
    }

    /// The production lifecycle always names a source; a lifecycle that cannot (a test double) still gets the instance terminated, by node id.
    @Test
    void droppedReplacement_withNoKnownSource_isStillTerminatedByNodeId() {
        ctm.deactivate();
        ctm = ctmOver(TicketedLifecycle.ticketed(NodeLifecycleManager.nodeLifecycleManager(Option.some(new FakeProvider()))));
        ctm.setRetirementRefusal(_ -> Option.none());
        ctm.activate();
        providerLists(instance("i-nosource-2", InstanceStatus.RUNNING));

        ctm.reapDroppedReplacement(DROPPED, "the provider reports FAILED", DroppedInstance.LISTED);

        await().atMost(Duration.ofSeconds(5)).until(() -> terminates.get() == 1);
        assertThat(warned("in-flight replacement", DROPPED.id(), "no compute source is known")).isTrue();
    }

    /// The listing that names the instance id fails: the WARN says so, with the source, the node and the listing's cause.
    @Test
    void droppedReplacement_whenTheAnnouncingListingFails_warnsWithSourceNodeAndCause() {
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        ctm.reapDroppedReplacement(DROPPED, "still unjoined after its ceiling", DroppedInstance.CREATED);

        await().atMost(Duration.ofSeconds(5))
               .until(() -> warned("in-flight replacement", DROPPED.id(), "source=", "lookup of its instance failed", "provider API down", "not known"));
    }

    /// A failed create may have made no instance (#1111): only consecutive successful empty listings confirm that, and then quietly. The WARN
    /// must not claim that no instance exists before they have.
    @Test
    void droppedFailedCreate_confirmedAbsentByRepeatedEmptyListings_endsQuietly() {
        ctm.reapDroppedReplacement(DROPPED, "its create failed: 503", DroppedInstance.MAYBE);

        await().atMost(Duration.ofSeconds(5)).until(() -> listings.get() >= ClusterTopologyManagerRecord.ABSENT_LISTINGS_TO_CONFIRM);
        settle();
        assertThat(listings.get()).as("the bound is the whole confirmation: it stops asking").isEqualTo(ClusterTopologyManagerRecord.ABSENT_LISTINGS_TO_CONFIRM);
        assertThat(terminates.get()).isZero();
        assertThat(warned("instance-termination-unconfirmed")).as("no mark and no event for a VM that never existed").isFalse();
        assertThat(warned("no instance exists")).isFalse();
    }

    /// C-2146-ID for a dropped replacement: the reservation still records an instance after the last empty listing, so the listings confirm nothing.
    /// Red when: the empty label listings alone end the check quietly while the recorded instance may run.
    @Test
    void droppedFailedCreate_whoseReservationStillRecordsAnInstance_isNotConfirmedAbsent_andEndsInTheUnconfirmedEvent() {
        sources().put(DROPPED, SourceName.DEFAULT);
        recorded.set(Option.some(NodeLifecycleManager.RecordedInstance.recordedInstance("i-recorded-1", "binding")));

        ctm.reapDroppedReplacement(DROPPED, "its create failed: readiness timeout", DroppedInstance.MAYBE);

        await().atMost(Duration.ofSeconds(10)).until(() -> warned("instance-termination-unconfirmed"));
        assertThat(warned("in-flight replacement", DROPPED.id(), "i-recorded-1", "not confirmed absent")).as("the WARN names the recorded instance").isTrue();
        assertThat(sources()).as("the source is kept for the reap").containsKey(DROPPED);
    }

    /// A listing that fails is not an answer: it is neither "absent" nor the end of the check. The failure bound counts CONSECUTIVE failures.
    private void assertQuietAfter(java.util.Collection<Integer> failures, int expectedListings) {
        failingListings.addAll(failures);

        ctm.reapDroppedReplacement(DROPPED, "its create failed: 503", DroppedInstance.MAYBE);

        await().atMost(Duration.ofSeconds(10)).until(() -> listings.get() >= expectedListings);
        settle();
        assertThat(listings.get()).as("12 empty answers plus the failures, then it stops asking").isEqualTo(expectedListings);
        assertThat(terminates.get()).isZero();
        assertThat(warned("instance-termination-unconfirmed")).as("a transient listing failure is not an alarm for an instance that never existed").isFalse();
    }

    @Test
    void droppedFailedCreate_oneListingFailureInTheMiddleOfTheCount_endsQuietly() {
        assertQuietAfter(List.of(4), ClusterTopologyManagerRecord.ABSENT_LISTINGS_TO_CONFIRM + 1);
    }

    @Test
    void droppedFailedCreate_oneListingFailureAtTheFirstLookup_endsQuietly() {
        assertQuietAfter(List.of(1), ClusterTopologyManagerRecord.ABSENT_LISTINGS_TO_CONFIRM + 1);
    }

    /// Twelve failures that are NOT consecutive never reach the failure bound: each answer resets it.
    @Test
    void droppedFailedCreate_scatteredListingFailures_neverReachTheFailureBound() {
        assertQuietAfter(List.of(1, 3, 5, 7, 9, 11, 13, 15, 17, 19, 21, 23), ClusterTopologyManagerRecord.ABSENT_LISTINGS_TO_CONFIRM + 12);
    }

    /// Control: a lookup that keeps failing is past its bound, and only then is the result unconfirmed.
    @Test
    void droppedFailedCreate_consecutiveListingFailuresPastTheBound_endInTheUnconfirmedEvent() {
        for (var call = 1; call <= ClusterTopologyManagerRecord.LOOKUP_FAILURES_TO_GIVE_UP; call++) {
            failingListings.add(call);
        }

        ctm.reapDroppedReplacement(DROPPED, "its create failed: 503", DroppedInstance.MAYBE);

        await().atMost(Duration.ofSeconds(10)).until(() -> warned("instance-termination-unconfirmed", DROPPED.id()));
        assertThat(warned("12 of 12 consecutive failures") || warned("whether it exists is not known")).isTrue();
    }

    /// The failure retry belongs to a create that may never have made an instance. A drop whose instance a create RETURNED goes straight to the
    /// confirmed reap on the first failed lookup: one lookup, then that chain's own attempts (the first plus 12 retries), not twelve more lookups first.
    @Test
    void droppedCreatedInstance_whoseLookupFails_goesStraightToTheConfirmedReap() {
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        ctm.reapDroppedReplacement(DROPPED, "still unjoined after its ceiling", DroppedInstance.CREATED);

        await().atMost(Duration.ofSeconds(10)).until(() -> warned("instance-termination-unconfirmed", DROPPED.id()));
        settle();
        assertThat(listings.get()).as("one lookup, then the confirmed reap's own attempts (16 measured); twelve more lookups first would be 28 or more")
                                  .isLessThan(ClusterTopologyManagerRecord.LOOKUP_FAILURES_TO_GIVE_UP + 12);
    }

    @Test
    void droppedFailedCreate_whoseInstanceIsFound_isTerminated_andNamedInTheWarn() {
        providerLists(instance("i-boot-crash-4", InstanceStatus.RUNNING));

        ctm.reapDroppedReplacement(DROPPED, "its create failed: 503 after accept", DroppedInstance.MAYBE);

        await().atMost(Duration.ofSeconds(5)).until(() -> terminates.get() == 1);
        assertThat(warned("in-flight replacement", DROPPED.id(), "i-boot-crash-4", "source=")).isTrue();
        assertThat(warned("instance-termination-unconfirmed")).isFalse();
    }

    /// Listings lag creation: an instance that appears after a few empty listings is found and terminated, not confirmed absent.
    @Test
    void droppedFailedCreate_whoseInstanceAppearsLate_isTerminated() {
        listingSwitchesAt.put(3, Promise.success(List.of(instance("i-late-9", InstanceStatus.RUNNING))));

        ctm.reapDroppedReplacement(DROPPED, "its create failed: timeout", DroppedInstance.MAYBE);

        await().atMost(Duration.ofSeconds(5)).until(() -> terminates.get() == 1);
        assertThat(warned("i-late-9")).isTrue();
    }

    /// A lookup that cannot be answered is never read as "absent": the confirmed reap retries it and ends in the unconfirmed event.
    @Test
    void droppedFailedCreate_whoseLookupKeepsFailing_endsInTheUnconfirmedEvent() {
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        ctm.reapDroppedReplacement(DROPPED, "its create failed: timeout", DroppedInstance.MAYBE);

        await().atMost(Duration.ofSeconds(10)).until(() -> warned("instance-termination-unconfirmed", DROPPED.id()));
        assertThat(warned("no instance exists")).isFalse();
    }

    /// Control: a node that joined while the absence was being confirmed is a new incarnation; the check stops and terminates nothing.
    /// The next absence check is a second away (a six second window): the join lands between two listings, deterministically.
    private void parkBetweenTwoListings() {
        ctm.deactivate();
        ctm = ctmOver(new SourcedLifecycle(NodeLifecycleManager.nodeLifecycleManager(Option.some(new FakeProvider())), recorded::get), 6_000);
        ctm.setRetirementRefusal(_ -> Option.none());
        ctm.activate();
        ctm.reapDroppedReplacement(DROPPED, "its create failed: timeout", DroppedInstance.MAYBE);
        await().atMost(Duration.ofSeconds(5)).until(() -> listings.get() == 1);
    }

    @Test
    void droppedFailedCreate_whoseNodeJoins_stopsConfirmingAbsence() {
        parkBetweenTwoListings();
        ctm.onMembershipDecision(org.pragmatica.consensus.topology.MembershipDecision.nodeJoined(DROPPED, List.of(SELF, DROPPED)));

        await().pollDelay(Duration.ofMillis(1600)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(listings.get()).as("the check that fired after the join asked nothing").isEqualTo(1);
        assertThat(terminates.get()).isZero();
    }

    @Test
    void droppedReplacement_atAnInactiveManager_saysNothingIsTerminatedHere() {
        providerLists(instance("i-orphan-2", InstanceStatus.RUNNING));
        ctm.deactivate();

        ctm.reapDroppedReplacement(DROPPED, "still unjoined after its ceiling", DroppedInstance.LISTED);

        assertThat(warned("not the active topology manager", DROPPED.id())).isTrue();
        assertThat(terminates.get()).isZero();
    }

    private Map<NodeId, SourceName> sources() {
        return ((ClusterTopologyManagerRecord) ctm).replacementSources();
    }

    /// The source a replacement was created for is kept only while the replacement can still be dropped: forgotten when its absence is confirmed,
    /// when it joins and when its reap confirms.
    @Test
    void replacementSource_isForgotten_whenAbsenceIsConfirmed() {
        sources().put(DROPPED, SourceName.DEFAULT);

        ctm.reapDroppedReplacement(DROPPED, "its create failed: 503", DroppedInstance.MAYBE);

        await().atMost(Duration.ofSeconds(5)).until(() -> listings.get() >= ClusterTopologyManagerRecord.ABSENT_LISTINGS_TO_CONFIRM);
        await().atMost(Duration.ofSeconds(5)).until(() -> sources().isEmpty());
    }

    @Test
    void replacementSource_isForgotten_whenTheReplacementJoins() {
        sources().put(DROPPED, SourceName.DEFAULT);

        ctm.onMembershipDecision(org.pragmatica.consensus.topology.MembershipDecision.nodeJoined(DROPPED, List.of(SELF, DROPPED)));

        assertThat(sources()).isEmpty();
    }

    @Test
    void replacementSource_isForgotten_whenTheReapConfirms() {
        sources().put(DROPPED, SourceName.DEFAULT);
        providerLists(instance("i-confirm-3", InstanceStatus.RUNNING));

        ctm.reapDroppedReplacement(DROPPED, "still unjoined after its ceiling", DroppedInstance.LISTED);

        await().atMost(Duration.ofSeconds(5)).until(() -> terminates.get() == 1);
        await().atMost(Duration.ofSeconds(5)).until(() -> sources().isEmpty());
    }

    /// A chain does not outlive its activation: deactivated, the absence check asks the provider nothing more.
    @Test
    void droppedFailedCreate_absenceCheckStops_whenTheManagerDeactivates() {
        parkBetweenTwoListings();
        ctm.deactivate();

        await().pollDelay(Duration.ofMillis(1600)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(listings.get()).as("the check that fired after the deactivation asked nothing").isEqualTo(1);
    }

    /// Control: a replacement that joined (SWIM shows it alive) is never terminated, however many retries pass.
    @Test
    void droppedReplacement_thatShowsLife_isNeverTerminated() {
        providerLists(instance("i-joined-1", InstanceStatus.RUNNING));
        swimAlive.set(Set.of(DROPPED));

        ctm.reapDroppedReplacement(DROPPED, "still unjoined after its ceiling", DroppedInstance.LISTED);

        await().atMost(Duration.ofSeconds(5)).until(() -> warned("DEFERRED", DROPPED.id()));
        settle();
        assertThat(terminates.get()).isZero();
    }

    /// The production lifecycle's `sourceOf` is total (a source is always named); the single-provider record names none, so this names the default.
    private record SourcedLifecycle(NodeLifecycleManager delegate, Supplier<Option<RecordedInstance>> recorded) implements NodeLifecycleManager {
        @Override
        public Option<RecordedInstance> recordedInstance(NodeId nodeId) {
            return recorded.get();
        }

        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return delegate.executeAction(action);
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return delegate.provisionNode(spec);
        }

        @Override
        public Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
            return ticket.issue(() -> terminateNode(ticket.node(), source));
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            return delegate.terminateNode(nodeId);
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId) {
            return delegate.instancesForNode(nodeId);
        }

        @Override
        public boolean isCloudManaged() {
            return delegate.isCloudManaged();
        }

        @Override
        public Option<SourceName> sourceOf(NodeId nodeId) {
            return Option.some(SourceName.DEFAULT);
        }
    }

    private final class FakeProvider implements ComputeProvider {
        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.operationNotSupported("createFrom").promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            terminates.incrementAndGet();
            if (terminateRemoves.get()) {
                listing.set(Promise.success(List.of()));
            }

            return Promise.unitPromise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            var call = listings.incrementAndGet();

            if (failingListings.contains(call)) {
                return EnvironmentError.operationNotSupported("transient listing failure " + call).promise();
            }

            Option.option(listingSwitchesAt.get(call)).onPresent(listing::set);

            return listing.get();
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return EnvironmentError.operationNotSupported("instanceStatus").promise();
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
