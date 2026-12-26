// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.UnconfirmedClearRefusal;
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
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CapacityLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CapacityReservationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.UnconfirmedTerminationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityLedgerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P8e: the operator's UNFORCED clear of an unconfirmed-termination mark, on the provider answer the mapped providers now give for a missing instance.
/// The clear reads the node's labelled listing and then the attested instance by id. A by-id read the provider answers with `InstanceNotFound` (Hetzner,
/// GCP, Azure: P8b; AWS: P8c) is an answer, "not found", so with the labelled listing readable and empty and the node not demonstrably live the clear
/// proceeds; any other failure of the by-id read still refuses it as `ProviderUnreachable`, and a demonstrably live node is still refused as `NodeLive`.
/// The real [NodeLifecycleManager] sits between the CTM and a stub [ComputeProvider]; aether-deployment has no provider module to run a mapped provider
/// itself, so the stub answers the cause those providers emit (HetznerComputeProviderTest `instanceStatus_notFound404_mapsToInstanceNotFound`,
/// AwsComputeProviderTest `instanceStatus_emptyDescribeResponse_mapsToInstanceNotFound`).
class ClusterTopologyManagerClearUnconfirmedProviderTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId RETIRED = nodeId("core-old").unwrap();

    private static final NodeInfo INFO_SELF = NodeInfo.nodeInfo(SELF,
                                                                NodeAddress.nodeAddress("localhost", 5000).unwrap());

    private static final String ATTESTED = "i-gone";

    private static final String SENTINEL = "/srv/secret/SENTINEL-4109";

    private static final UnconfirmedTerminationValue MARK = new UnconfirmedTerminationValue("test mark", false, false);

    private static final UnconfirmedTerminationKey MARK_KEY = new UnconfirmedTerminationKey(RETIRED);
    private static final CapacityReservationKey RESERVATION_KEY = new CapacityReservationKey(RETIRED);
    private static final String RECORDED = "i-1";
    private static final String BINDING = "binding";

    private KVStore<AetherKey, AetherValue> kvStore;
    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier;
    private final List<OperatorWarning> events = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                               new LeaderValue(SELF, 1)))));
        var leader = new LeaderValue(SELF, 1);
        // a plain put of a leader-authorized value is refused: the mark is seeded the way a leader commits it, a transaction creating it
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.LeaderTransaction<>(MARK_KEY,
                                                                                             UUID.randomUUID().toString(),
                                                                                             leader,
                                                                                             List.of(),
                                                                                             List.of(new KVCommand.Mutation<>(MARK_KEY,
                                                                                                                              Option.none(),
                                                                                                                              Option.some(MARK)))))));
        commandApplier = commands -> Promise.success(kvStore.<Object> process(kvStore.createBatch(commands)));
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("fixture: the mark is seeded").isTrue();
    }

    /// The case P8b-c enable: the attested id is gone at the provider, the labelled listing is readable and empty, and nothing shows the node alive.
    @Test
    void clearUnconfirmed_whenTheAttestedIdAnswersInstanceNotFound_andTheListingIsEmpty_proceedsWithoutForce() {
        var ctm = newCtm(notFoundProvider(), MembershipLiveness.UNWIRED);
        var outcome = ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false).await();

        assertThat(outcome.isSuccess()).as("an unforced clear on a not-found answer proceeds").isTrue();
        assertThat(kvStore.get(MARK_KEY).isEmpty()).as("the mark is deleted").isTrue();
    }

    /// Control: a by-id read that fails for any other reason is not an answer; the unforced clear is refused and the mark survives.
    @Test
    void clearUnconfirmed_whenTheByIdReadFailsOtherwise_isRefusedAsProviderUnreachable() {
        var ctm = newCtm(failingProvider(), MembershipLiveness.UNWIRED);
        var outcome = ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false).await();

        outcome.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("an unreadable by-id answer must not clear"))
               .onFailure(cause -> {
                              assertThat(cause).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.ProviderUnreachable.class);
                              assertThat(cause.message()).contains(ATTESTED);
                          });
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark survives the refusal").isTrue();
    }

    /// Control: the node-scoped refusal is stronger than the provider read; a demonstrably live node is never cleared, whatever the provider answers.
    @Test
    void clearUnconfirmed_whenTheNodeIsDemonstrablyLive_isRefusedAsNodeLive_evenOnNotFound() {
        var ctm = newCtm(notFoundProvider(), liveNode());
        var outcome = ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false).await();

        outcome.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("a live node must not be cleared"))
               .onFailure(cause -> assertThat(cause).isEqualTo(new ClusterTopologyManager.UnconfirmedClearRefusal.NodeLive(RETIRED)));
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark survives the refusal").isTrue();
    }

    /// #4109: a forced clear records what the provider reads showed, and the listing's failure is in it as client text only.
    @Test
    void clearUnconfirmed_forcedWhenTheListingFails_theClearedEventCarriesClientTextOnly() {
        var provider = new StubProvider(notFound(), Option.some(failureNamingAPath()));

        assertThat(forcedClearEvent(provider)).doesNotContain(SENTINEL)
                                              .contains("provider unreachable: Instance listing failed; by id " + ATTESTED + ": not found");
    }

    /// #4109: the same for the forced clear's by-id read.
    @Test
    void clearUnconfirmed_forcedWhenTheByIdReadFails_theClearedEventCarriesClientTextOnly() {
        var provider = new StubProvider(failureNamingAPath(), Option.none());

        assertThat(forcedClearEvent(provider)).doesNotContain(SENTINEL)
                                              .contains("by id " + ATTESTED + ": unreachable: Instance listing failed");
    }

    /// #2146 (C-2146-ID): the operator does not know the id, but the reservation does. The labels list nothing and the recorded machine runs: the clear is
    /// refused exactly as if the operator had named it. Red when: `unknown` leaves the recorded id unread, or its answer is ignored.
    @Test
    void clearUnconfirmed_unknown_whileTheRecordedInstanceRuns_isRefusedAsStillListed() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var provider = new ByIdProvider(Map.of(RECORDED, Promise.success(instance(RECORDED, InstanceStatus.RUNNING))));
        var ctm = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED);

        assertRefused(ctm.clearUnconfirmed(RETIRED, "alice", "unknown", false),
                      new UnconfirmedClearRefusal.InstanceStillListed(RETIRED, RECORDED, "RUNNING"));
    }

    @Test
    void clearUnconfirmed_unknown_whenTheReadOfTheRecordedInstanceFails_isRefusedAsProviderUnreachable() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var provider = new ByIdProvider(Map.of(RECORDED, failureNamingAPath().promise()));
        var outcome = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED).clearUnconfirmed(RETIRED, "alice", "unknown", false).await();

        outcome.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("an unreadable recorded instance must not clear"))
               .onFailure(cause -> {
                              assertThat(cause).isInstanceOf(UnconfirmedClearRefusal.ProviderUnreachable.class);
                              assertThat(cause.message()).contains(RECORDED);
                          });
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark survives the refusal").isTrue();
    }

    @Test
    void clearUnconfirmed_unknown_whenTheRecordedInstanceIsGone_proceeds_andTheEventNamesIt() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var ctm = newCtm(capacityOver(new ByIdProvider(Map.of())), MembershipLiveness.UNWIRED);

        assertThat(ctm.clearUnconfirmed(RETIRED, "alice", "unknown", false).await().isSuccess()).isTrue();
        assertThat(kvStore.get(MARK_KEY).isEmpty()).as("the mark is deleted").isTrue();
        assertThat(clearedEvent()).contains("by id " + RECORDED + ": not found");
    }

    /// Force overrides the recorded instance as it overrides an attested one: the clear proceeds, the event says what runs, and the slot is kept.
    @Test
    void clearUnconfirmed_unknownForced_whileTheRecordedInstanceRuns_proceeds_saysSo_andKeepsTheReservation() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var provider = new ByIdProvider(Map.of(RECORDED, Promise.success(instance(RECORDED, InstanceStatus.RUNNING))));
        var ctm = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED);

        assertThat(ctm.clearUnconfirmed(RETIRED, "alice", "unknown", true).await().isSuccess()).isTrue();
        assertThat(clearedEvent()).contains("by id " + RECORDED + ": RUNNING");
        assertThat(kvStore.get(RESERVATION_KEY).isPresent()).as("the slot is kept").isTrue();
    }

    /// The operator names another machine, which is gone. The one the reservation holds still runs, so the clear is refused and names that one.
    @Test
    void clearUnconfirmed_anotherIdThatIsGone_whileTheRecordedInstanceRuns_isRefusedNamingTheRecordedOne() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var provider = new ByIdProvider(Map.of(RECORDED, Promise.success(instance(RECORDED, InstanceStatus.RUNNING))));
        var ctm = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED);

        assertRefused(ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false),
                      new UnconfirmedClearRefusal.InstanceStillListed(RETIRED, RECORDED, "RUNNING"));
    }

    /// The recorded machine being gone does not excuse the one the operator names: it is still read, and still refuses.
    @Test
    void clearUnconfirmed_anotherIdThatRuns_whenTheRecordedInstanceIsGone_isRefusedNamingTheAttestedOne() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var provider = new ByIdProvider(Map.of(ATTESTED, Promise.success(instance(ATTESTED, InstanceStatus.RUNNING)),
                                               RECORDED, Promise.success(instance(RECORDED, InstanceStatus.TERMINATED))));
        var ctm = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED);

        assertRefused(ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false),
                      new UnconfirmedClearRefusal.InstanceStillListed(RETIRED, ATTESTED, "RUNNING"));
    }

    /// The source is bound to another account now, whose "not found" says nothing about the recorded machine: the account of the reservation is asked.
    /// Red when: the recorded instance is read without the reservation's binding.
    @Test
    void clearUnconfirmed_unknown_readsTheRecordedInstanceInTheAccountOfItsReservation() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var reserved = new ByIdProvider(Map.of(RECORDED, Promise.success(instance(RECORDED, InstanceStatus.RUNNING))));
        var ctm = newCtm(capacityOver(reserved, new ByIdProvider(Map.of())), MembershipLiveness.UNWIRED);

        assertRefused(ctm.clearUnconfirmed(RETIRED, "alice", "unknown", false),
                      new UnconfirmedClearRefusal.InstanceStillListed(RETIRED, RECORDED, "RUNNING"));
    }

    /// The tenure is replaced while the recorded instance is read: the clear answers that, and the attested instance is never asked about.
    @Test
    void clearUnconfirmed_whenTheTenureIsReplacedBetweenTheTwoReads_asksNothingMore_andKeepsTheMark() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var recordedAnswer = Promise.<InstanceInfo> promise();
        var provider = new ByIdProvider(Map.of(RECORDED, recordedAnswer));
        var ctm = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED);
        var outcome = ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false);

        await().atMost(Duration.ofSeconds(10))
               .until(() -> provider.reads().equals(List.of(RECORDED)));
        ctm.deactivate();
        recordedAnswer.succeed(instance(RECORDED, InstanceStatus.TERMINATED));

        outcome.await()
               .onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("a replaced tenure must not report a clear"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(UnconfirmedClearRefusal.TenureReplaced.class));
        assertThat(provider.reads()).containsExactly(RECORDED);
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark is left to the new tenure").isTrue();
    }

    /// Without an OBSERVED reservation that holds an id nothing is recorded to ask about: no by-id read is made, so a provider that fails every one of them
    /// cannot refuse the clear.
    @Test
    void clearUnconfirmed_unknown_withNoRecordedInstanceToAskAbout_makesNoByIdRead() {
        for (var reservation : List.of(observed(BINDING, Option.none()),
                                       reservation(BINDING, CapacityReservationPhase.DISPATCHED, Option.some(RECORDED)),
                                       reservation(BINDING, CapacityReservationPhase.UNKNOWN, Option.some(RECORDED)),
                                       reservation(BINDING, CapacityReservationPhase.RELEASED, Option.some(RECORDED)))) {
            setUp();
            reserve(reservation);
            assertClearsWithNoByIdRead(false, reservation.toString());
        }

        setUp();
        assertClearsWithNoByIdRead(false, "no reservation");
    }

    /// A node the operator started has no provider of ours: its reservation is never a reason to ask one, whatever it holds.
    @Test
    void clearUnconfirmed_forcedOnAnExternalReservation_makesNoByIdRead() {
        reserve(observed("", Option.some(RECORDED)));
        assertClearsWithNoByIdRead(true, "external");
    }

    /// The recorded machine is not known to be gone: whatever the operator names, a read of it that fails refuses the clear and names it.
    @Test
    void clearUnconfirmed_anotherId_whenTheReadOfTheRecordedInstanceFails_isRefusedNamingTheRecordedOne() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var provider = new ByIdProvider(Map.of(RECORDED, failureNamingAPath().promise()));

        assertUnreachable(newCtm(capacityOver(provider), MembershipLiveness.UNWIRED).clearUnconfirmed(RETIRED, "alice", ATTESTED, false), RECORDED);
        assertThat(provider.reads()).containsExactly(RECORDED);
    }

    /// Only TERMINATED (or not found) is gone. Red when: a status other than RUNNING counts as gone and the attested id is read too.
    @Test
    void clearUnconfirmed_anotherIdThatIsGone_whileTheRecordedInstanceIsInAnyStateShortOfTerminated_isRefusedNamingTheRecordedOne() {
        for (var status : List.of(InstanceStatus.PROVISIONING, InstanceStatus.STOPPING, InstanceStatus.UNKNOWN)) {
            setUp();
            reserve(observed(BINDING, Option.some(RECORDED)));

            var provider = new ByIdProvider(Map.of(RECORDED, Promise.success(instance(RECORDED, status))));
            var ctm = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED);

            assertRefused(ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false),
                          new UnconfirmedClearRefusal.InstanceStillListed(RETIRED,
                                                                          RECORDED,
                                                                          status.getClass().getSimpleName().toUpperCase(Locale.ROOT)));
            assertThat(provider.reads()).containsExactly(RECORDED);
        }
    }

    /// Nothing is recorded when the clear begins; the inventory records a running machine while the provider is asked about the attested id.
    /// Red when: the clear decides on what was recorded before that read.
    @Test
    void clearUnconfirmed_whileAnInstanceIsRecordedDuringTheReadOfTheAttestedOne_andRuns_isRefusedNamingIt() {
        var dispatched = reservation(BINDING, CapacityReservationPhase.DISPATCHED, Option.none());
        reserve(dispatched);

        var attestedAnswer = Promise.<InstanceInfo> promise();
        var provider = new ByIdProvider(Map.of(ATTESTED, attestedAnswer,
                                               RECORDED, Promise.success(instance(RECORDED, InstanceStatus.RUNNING))));
        var outcome = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED).clearUnconfirmed(RETIRED, "alice", ATTESTED, false);

        await().atMost(Duration.ofSeconds(10))
               .until(() -> provider.reads().equals(List.of(ATTESTED)));
        changeReservation(Option.some(dispatched), observed(BINDING, Option.some(RECORDED)));
        attestedAnswer.fail(notFound());

        assertRefused(outcome, new UnconfirmedClearRefusal.InstanceStillListed(RETIRED, RECORDED, "RUNNING"));
    }

    /// The first read of the recorded machine says not found, the release's read says it runs: the later answer decides.
    @Test
    void clearUnconfirmed_unknown_whenTheRecordedInstanceIsShownRunningAfterANotFound_isRefusedNamingIt() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        assertRefused(newCtm(capacityOver(new LateProvider(new AtomicInteger())), MembershipLiveness.UNWIRED).clearUnconfirmed(RETIRED, "alice", "unknown", false),
                      new UnconfirmedClearRefusal.InstanceStillListed(RETIRED, RECORDED, "RUNNING"));
    }

    @Test
    void clearUnconfirmed_whenTheListingAndTheReadOfTheRecordedInstanceBothFail_theRefusalNamesTheRecordedOne() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var provider = new StubProvider(failureNamingAPath(), Option.some(failureNamingAPath()));

        assertUnreachable(newCtm(capacityOver(provider), MembershipLiveness.UNWIRED).clearUnconfirmed(RETIRED, "alice", "unknown", false), RECORDED);
    }

    @Test
    void clearUnconfirmed_anotherId_whenBothInstancesAreGone_theEventNamesBoth() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var ctm = newCtm(capacityOver(new ByIdProvider(Map.of())), MembershipLiveness.UNWIRED);

        assertThat(ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, false).await().isSuccess()).isTrue();
        assertThat(clearedEvent()).contains("by id " + RECORDED + ": not found; by id " + ATTESTED + ": not found");
    }

    /// The automatic re-check (C-2146-ID): an empty label listing is no proof while the machine recorded for the node runs, for a node seen before too.
    /// Red when: the reap confirms the node gone on the listing alone.
    @Test
    void reapRetired_ofASeenNode_whileTheRecordedInstanceRuns_isNotConfirmed_andKeepsTheMarkAndTheSlot() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var provider = new ByIdProvider(Map.of(RECORDED, Promise.success(instance(RECORDED, InstanceStatus.RUNNING))));
        var ctm = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED);

        onlyTheTestReaps(ctm);
        ctm.reapRetired(RETIRED, SourceName.DEFAULT, true).await()
           .onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("a node whose recorded machine runs must not be confirmed gone"))
           .onFailure(cause -> assertThat(cause.message()).contains(RECORDED));
        assertThat(provider.reads()).as("the recorded machine was asked about").containsExactly(RECORDED);
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark is kept").isTrue();
        assertThat(kvStore.get(RESERVATION_KEY).isPresent()).as("the slot is kept").isTrue();
    }

    /// Control: the recorded machine is gone too, so the empty listing confirms the node and the slot is returned.
    @Test
    void reapRetired_ofASeenNode_whoseRecordedInstanceIsGone_isConfirmed_andReturnsTheSlot() {
        reserve(observed(BINDING, Option.some(RECORDED)));
        seedLedger();

        var ctm = newCtm(capacityOver(new ByIdProvider(Map.of())), MembershipLiveness.UNWIRED);

        onlyTheTestReaps(ctm);
        assertThat(ctm.reapRetired(RETIRED, SourceName.DEFAULT, true).await().isSuccess()).isTrue();
        assertThat(kvStore.get(RESERVATION_KEY).isEmpty()).as("the slot is returned").isTrue();
    }

    /// The operator's force stands: the next automatic re-check does not undo the clear, and the slot of the machine that runs is still kept.
    /// Red when: the reap asks an operator-attested node for its recorded instance again.
    @Test
    void reapRetired_afterAForcedClear_whileTheRecordedInstanceRuns_isConfirmed_andKeepsTheSlot() {
        reserve(observed(BINDING, Option.some(RECORDED)));

        var provider = new ByIdProvider(Map.of(RECORDED, Promise.success(instance(RECORDED, InstanceStatus.RUNNING))));
        var ctm = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED);

        assertThat(ctm.clearUnconfirmed(RETIRED, "alice", "unknown", true).await().isSuccess()).as("fixture: the forced clear").isTrue();
        onlyTheTestReaps(ctm);
        assertThat(ctm.reapRetired(RETIRED, SourceName.DEFAULT, true).await().isSuccess()).as("the operator answered for it").isTrue();
        assertThat(kvStore.get(RESERVATION_KEY).isPresent()).as("the slot is kept").isTrue();
    }

    /// A reap needs the retirement check wired, and the manager's own periodic re-check of the seeded mark would then run beside the test's reap: its reads and
    /// its write to the mark would mix with the ones asserted. A mark the store no longer shows is not re-checked, so only the test reaps.
    private static void onlyTheTestReaps(ClusterTopologyManager ctm) {
        ctm.setUnconfirmedMarks(Map::of);
        ctm.setRetirementRefusal(_ -> Option.none());
    }

    private void assertUnreachable(Promise<Unit> clear, String instance) {
        clear.await()
             .onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("an unreadable instance must not clear"))
             .onFailure(cause -> {
                            assertThat(cause).isInstanceOf(UnconfirmedClearRefusal.ProviderUnreachable.class);
                            assertThat(cause.message()).contains(instance);
                        });
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark survives the refusal").isTrue();
    }

    private void assertClearsWithNoByIdRead(boolean force, String description) {
        var provider = new ByIdProvider(Map.of(RECORDED, failureNamingAPath().promise()));
        var outcome = newCtm(capacityOver(provider), MembershipLiveness.UNWIRED).clearUnconfirmed(RETIRED, "alice", "unknown", force).await();

        assertThat(outcome.isSuccess()).as("%s: %s", description, outcome).isTrue();
        assertThat(provider.reads()).as(description).isEmpty();
    }

    private void assertRefused(Promise<Unit> clear, UnconfirmedClearRefusal expected) {
        clear.await()
             .onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("the clear must be refused: " + expected.message()))
             .onFailure(cause -> assertThat(cause).isEqualTo(expected));
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark survives the refusal").isTrue();
        assertThat(kvStore.get(RESERVATION_KEY).isPresent()).as("the slot is kept").isTrue();
    }

    private void reserve(CapacityReservationValue reservation) {
        changeReservation(Option.none(), reservation);
    }

    private void changeReservation(Option<CapacityReservationValue> before, CapacityReservationValue after) {
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.LeaderTransaction<>(RESERVATION_KEY,
                                                                                             UUID.randomUUID().toString(),
                                                                                             new LeaderValue(SELF, 1),
                                                                                             List.of(),
                                                                                             List.of(new KVCommand.Mutation<>(RESERVATION_KEY,
                                                                                                                              before.map(AetherValue.class::cast),
                                                                                                                              Option.some(after)))))));
        assertThat(kvStore.get(RESERVATION_KEY).unwrap()).as("fixture: the reservation is committed").isEqualTo(after);
    }

    /// The counter a release takes the slot from: without it nothing is released.
    private void seedLedger() {
        var ledger = new CapacityLedgerValue(1, 1, true);

        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.LeaderTransaction<>(CapacityLedgerKey.INSTANCE,
                                                                                             UUID.randomUUID().toString(),
                                                                                             new LeaderValue(SELF, 1),
                                                                                             List.of(),
                                                                                             List.of(new KVCommand.Mutation<>(CapacityLedgerKey.INSTANCE,
                                                                                                                              Option.none(),
                                                                                                                              Option.some(ledger)))))));
        assertThat(kvStore.get(CapacityLedgerKey.INSTANCE).isPresent()).as("fixture: the ledger is seeded").isTrue();
    }

    private static CapacityReservationValue observed(String binding, Option<String> instanceId) {
        return reservation(binding, CapacityReservationPhase.OBSERVED, instanceId);
    }

    private static CapacityReservationValue reservation(String binding, CapacityReservationPhase phase, Option<String> instanceId) {
        return new CapacityReservationValue(SourceName.DEFAULT.value(), binding, "core", phase, instanceId);
    }

    /// The production capacity boundary over one account, served by `provider`.
    private NodeLifecycleManager capacityOver(ComputeProvider provider) {
        return capacityOver(provider, provider);
    }

    private NodeLifecycleManager capacityOver(ComputeProvider reserved, ComputeProvider current) {
        return CapacityControlledLifecycle.capacityControlledLifecycle(new AccountLifecycle(reserved, current),
                                                                       SELF,
                                                                       kvStore,
                                                                       commandApplier,
                                                                       () -> true,
                                                                       () -> 5);
    }

    private static InstanceInfo instance(String id, InstanceStatus status) {
        return new InstanceInfo(new InstanceId(id), status, List.of(), InstanceType.ON_DEMAND, Map.of(), Option.none(), Option.none());
    }

    private String clearedEvent() {
        await().atMost(Duration.ofSeconds(10))
               .until(() -> cleared().isPresent());

        return cleared().unwrap().message();
    }

    private String forcedClearEvent(ComputeProvider provider) {
        var ctm = newCtm(provider, MembershipLiveness.UNWIRED);

        assertThat(ctm.clearUnconfirmed(RETIRED, "alice", ATTESTED, true).await().isSuccess()).as("a forced clear proceeds").isTrue();

        return clearedEvent();
    }

    private Option<OperatorWarning> cleared() {
        return Option.from(events.stream()
                                 .filter(event -> event.code() == OperatorWarningCode.INSTANCE_TERMINATION_CLEARED)
                                 .findFirst());
    }

    private static EnvironmentError failureNamingAPath() {
        return EnvironmentError.listInstancesFailed(new IllegalStateException(SENTINEL));
    }

    private static EnvironmentError notFound() {
        return EnvironmentError.instanceNotFound(InstanceId.instanceId(ATTESTED).unwrap());
    }

    private static ComputeProvider notFoundProvider() {
        return new StubProvider(notFound(), Option.none());
    }

    private static ComputeProvider failingProvider() {
        return new StubProvider(EnvironmentError.provisionFailed(new IllegalStateException("by-id read failed")), Option.none());
    }

    /// SWIM reports the retired node healthy: [MembershipLiveness#demonstrablyLive] is true for it.
    private static MembershipLiveness liveNode() {
        return MembershipLiveness.membershipLiveness(Set::of,
                                                     Set::of,
                                                     _ -> true,
                                                     _ -> false,
                                                     Set::of,
                                                     () -> 0,
                                                     _ -> Option.none());
    }

    private ClusterTopologyManager newCtm(ComputeProvider provider, MembershipLiveness liveness) {
        return newCtm(NodeLifecycleManager.nodeLifecycleManager(Option.some(provider)), liveness);
    }

    private ClusterTopologyManager newCtm(NodeLifecycleManager lifecycle, MembershipLiveness liveness) {
        var config = new TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(INFO_SELF));
        var snapshotSource = new StubSnapshotSource();
        var observerRouter = quietRouter();
        var observer = TopologyObserver.topologyObserver(config, observerRouter, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, observerRouter).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(),
                                                     AutoHealConfig.DEFAULT_PROVISIONING_TIMEOUT)
                                     .unwrap();
        var manager = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                    TicketedLifecycle.ticketed(lifecycle),
                                                                    autoHeal,
                                                                    DeploymentMap.deploymentMap(),
                                                                    snapshotSource,
                                                                    Option::none,
                                                                    commandApplier,
                                                                    () -> ClusterPhase.NORMAL,
                                                                    DrainSink.synchronous(_ -> {},
                                                                                          _ -> {}),
                                                                    _ -> {},
                                                                    Option::none,
                                                                    Option::none,
                                                                    liveness,
                                                                    IncarnationGate.incarnationGate(System::nanoTime, (_, _) -> {}, OperatorWarningSink::logOnly));

        manager.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> Option.some(new LeaderValue(SELF,
                                                                                                                    1)),
                                                                                  kvStore::get,
                                                                                  commandApplier));
        manager.setUnconfirmedMarks(() -> Map.of(RETIRED, MARK));
        manager.setOperatorWarningSink(OperatorWarningSink.handingOffTo(events::add));
        manager.activate();

        return manager;
    }

    private static MessageRouter.MutableRouter quietRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class,
                        _ -> {});

        return router;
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

    /// A provider whose listing is empty unless `listingFailure` is set, and whose by-id read always answers `byIdFailure`.
    private record StubProvider(EnvironmentError byIdFailure, Option<EnvironmentError> listingFailure) implements ComputeProvider {
        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.operationNotSupported("createFrom").promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            return EnvironmentError.operationNotSupported("terminate").promise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            return listingFailure.fold(() -> Promise.success(List.of()), EnvironmentError::promise);
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return byIdFailure.promise();
        }
    }

    /// The provider side of the capacity boundary: a read bound to [#BINDING] asks `reserved`, the account the reservation was made in, and an unbound one
    /// asks `current`, the account the source is bound to now.
    private record AccountLifecycle(ComputeProvider reserved, ComputeProvider current) implements NodeLifecycleManager {
        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return EnvironmentError.operationNotSupported("executeAction").promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return EnvironmentError.operationNotSupported("provisionNode").promise();
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            return EnvironmentError.operationNotSupported("terminateNode").promise();
        }

        @Override
        public boolean isCloudManaged() {
            return true;
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId, SourceName source) {
            return current.listInstances();
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId, SourceName source, String expectedBinding) {
            return account(expectedBinding).listInstances();
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source) {
            return current.instanceStatus(instanceId);
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source, String expectedBinding) {
            return account(expectedBinding).instanceStatus(instanceId);
        }

        @Override
        public Result<String> sourceBinding(SourceName source) {
            return Result.success(BINDING);
        }

        private ComputeProvider account(String binding) {
            return binding.equals(BINDING)
                   ? reserved
                   : current;
        }
    }

    /// A provider that lists nothing, answers a by-id read from `answers` (an id not in it is not found) and keeps the ids it was asked about, in order.
    private record ByIdProvider(Map<String, Promise<InstanceInfo>> answers, List<String> reads) implements ComputeProvider {
        ByIdProvider(Map<String, Promise<InstanceInfo>> answers) {
            this(answers, new CopyOnWriteArrayList<>());
        }

        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.operationNotSupported("createFrom").promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            return EnvironmentError.operationNotSupported("terminate").promise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            return Promise.success(List.of());
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            reads.add(instanceId.value());

            return Option.option(answers.get(instanceId.value()))
                         .or(() -> EnvironmentError.instanceNotFound(instanceId).promise());
        }
    }

    /// A provider that lists nothing and answers not found to the first by-id read, and a running instance to every later one.
    private record LateProvider(AtomicInteger reads) implements ComputeProvider {
        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.operationNotSupported("createFrom").promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            return EnvironmentError.operationNotSupported("terminate").promise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            return Promise.success(List.of());
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return reads.getAndIncrement() == 0
                   ? EnvironmentError.instanceNotFound(instanceId).promise()
                   : Promise.success(instance(instanceId.value(), InstanceStatus.RUNNING));
        }
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @NullReturn
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }
}
