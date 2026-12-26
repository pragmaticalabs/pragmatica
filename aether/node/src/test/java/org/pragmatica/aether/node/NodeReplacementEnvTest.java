// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.api.routes.NodeLifecycleRoutes;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.node.assembly.DrainLedgerWriter;
import org.pragmatica.aether.node.assembly.TopologyAssembly;
import org.pragmatica.aether.deployment.cluster.NodeReplacementIndex;
import org.pragmatica.aether.deployment.cluster.NodeReplacementPlanner;
import org.pragmatica.aether.deployment.cluster.ProvisionDisposition;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityLedgerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// #1543 E1 (v-2008 round 2): the reconciler's environment, the drain outcome mapping and the owner-gated announcer against a fake
/// node that records every command the leader submits. Pins what Ember cannot: it never has a second leader, never refuses a drain
/// for a reason other than the floor, never lets a provider hang, and has one event feed that cannot show a duplicate.
@Timeout(120)
class NodeReplacementEnvTest {
    private static final NodeId SELF = new NodeId("self-1");
    private static final NodeId OLD = new NodeId("core-old");
    private static final NodeId NEW = new NodeId("core-new");

    private final List<KVCommand<AetherKey>> commands = new ArrayList<>();
    private final Map<AetherKey, AetherValue> stored = new HashMap<>();
    private final Map<NodeId, String> states = new HashMap<>();
    private final NodeReplacementIndex index = NodeReplacementIndex.nodeReplacementIndex();
    private static final org.pragmatica.aether.environment.SourceName DOCK = org.pragmatica.aether.environment.SourceName.sourceNameOrDefault("dock");
    private final ClusterTopologyManager ctm = mock(ClusterTopologyManager.class);
    private final AtomicBoolean oldDraining = new AtomicBoolean(false);
    private final AtomicBoolean oldDrainCommanded = new AtomicBoolean(false);
    private final AtomicBoolean oldDrainSettled = new AtomicBoolean(true);
    private volatile long now = 1_000L;
    private volatile Option<VoterConfiguration> installed = Option.none();
    private volatile NodeReplacementWiring.DrainOutcome drainAnswer = NodeReplacementWiring.DrainOutcome.admitted();
    private NodeReplacementWiring.Wiring wiring;

    NodeReplacementEnvTest() {
        states.put(OLD, "Member");
        commitSourceConfig();
        when(ctm.provisionReplacement(any(), any(), any(), any(), any())).thenReturn(Promise.success(ProvisionDisposition.dispatched(org.pragmatica.aether.config.cluster.SourceProfile.DEFAULT_REPLACEMENT_CEILING)));
        when(ctm.sourceOfSourcelessNode(any())).thenReturn(org.pragmatica.lang.Result.success(DOCK));
        when(ctm.nodeIsCloudBacked(any(), any())).thenReturn(Result.success(false));
        when(ctm.drainNode(any(), any())).thenAnswer(call -> Promise.unitPromise());
        when(ctm.reapRetired(any(), any(), anyBoolean())).thenAnswer(call -> Promise.unitPromise());
        when(ctm.instanceListed(any(), any())).thenAnswer(call -> Promise.success(true));
        wiring = NodeReplacementWiring.wire(inputs(NodeReplacementPlanner.Timings.parse("60000,60000,60000,60000,0,60000,60000")));
    }

    private void commitSourceConfig() {
        stored.put(AetherKey.ClusterConfigKey.CURRENT,
                   new AetherValue.ClusterConfigValue(Option.none(), "test", "1.0.0", List.of(), 3, 3, "", 1L, 0L));
    }

    @SuppressWarnings("unchecked")
    private NodeReplacementWiring.Inputs inputs(NodeReplacementPlanner.Timings timings) {
        var fsm = mock(MembershipFsm.class);

        when(fsm.memberStates()).thenAnswer(call -> Map.copyOf(states));
        when(fsm.memberDescriptor(any())).thenReturn(Option.some(new MemberDescriptor(Option.none(), "core", "hetzner")));
        var store = mock(KVStore.class);

        when(store.getTyped(any(), any())).thenAnswer(call -> LeaderKey.INSTANCE.equals(call.getArgument(0))
                                                              ? Option.some(new LeaderValue(SELF, 1))
                                                              : Option.option(stored.get(call.getArgument(0))));
        when(store.get(any())).thenAnswer(call -> Option.option(stored.get(call.getArgument(0))));

        return new NodeReplacementWiring.Inputs(SELF,
                                                () -> true,
                                                store,
                                                submitted -> {
                                                    commands.addAll(submitted);

                                                    return Promise.success(submitted.stream()
                                                                                    .map(command -> (Object) new KVCommand.TransactionResult(((KVCommand.LeaderTransaction<?, ?>) command).transactionId(),
                                                                                                                                             true))
                                                                                    .toList());
                                                },
                                                index,
                                                () -> fsm,
                                                () -> installed,
                                                Option::none,
                                                Set::of,
                                                Set::of,
                                                node -> "",
                                                ctm,
                                                node -> Promise.success(drainAnswer),
                                                node -> oldDraining.get(),
                                                orderedDrains(),
                                                Option::none,
                                                node -> false,
                                                Set::of,
                                                () -> Integer.MAX_VALUE,
                                                OperatorWarningSink.logOnly(),
                                                () -> now,
                                                timings);
    }

    /// The production gate over a registry of this leader's own, which mirrors the commanded set at each question.
    private ClusterTopologyManager.OrderedDrains orderedDrains() {
        var registry = DrainCommandRegistry.drainCommandRegistry(() -> now * 1_000_000L);

        registry.bindTerm(() -> 1L);
        var gate = TopologyAssembly.RegistryOrderedDrains.registryOrderedDrains(registry, _ -> oldDrainSettled.get(), Set::of, _ -> false);

        return new ClusterTopologyManager.OrderedDrains() {
            @Override
            public boolean mayStillRun(NodeId node) {
                registry.projectExactly(oldDrainCommanded.get()
                                        ? Option.some(DrainCommandRegistry.Head.head(OLD, DrainCommandRegistry.Requester.OPERATOR, 0L, 0L))
                                        : Option.none(),
                                        1L);

                return gate.mayStillRun(node);
            }

            @Override
            public void forget(NodeId node) {
                gate.forget(node);
            }

            @Override
            public void leftUnfinished(NodeId node) {
                gate.leftUnfinished(node);
            }
        };
    }

    @SuppressWarnings("unchecked")
    private NodeReplacementValue committedRecord() {
        assertThat(commands).as("exactly one command").hasSize(1);
        var transaction = (KVCommand.LeaderTransaction<AetherKey, AetherValue>) commands.getFirst();

        return (NodeReplacementValue) transaction.mutations()
                                                 .stream()
                                                 .filter(mutation -> mutation.key().equals(new AetherKey.NodeReplacementKey(OLD)))
                                                 .findFirst()
                                                 .orElseThrow()
                                                 .replacement()
                                                 .unwrap();
    }

    private void record(NodeReplacementPhase phase, long deadline) {
        index.put(new AetherKey.NodeReplacementKey(OLD), new NodeReplacementValue(NEW, "core", phase, deadline, "dock", "", NodeReplacementValue.MODE_CTM, 0, "", 0L));
    }

    // ---- #4715: the old machine outlives its drain --------------------------------------------------------------------

    /// A node whose drain was accepted reads Departing, so it is not alive, while the drain still runs.
    private void acceptedDrainStillRunning(String role) {
        oldDrainSettled.set(false);
        index.put(new AetherKey.NodeReplacementKey(OLD), new NodeReplacementValue(NEW, role, NodeReplacementPhase.DRAINING_OLD, 999_999L, "dock", "", NodeReplacementValue.MODE_CTM, 0, "", 0L));
        wiring.reconciler().reconcile().await();
        states.put(OLD, "Departing");
        oldDraining.set(true);
        oldDrainCommanded.set(true);
        passes(3);
    }

    private void passes(int count) {
        IntStream.range(0, count).forEach(_ -> wiring.reconciler().reconcile().await());
    }

    private void verifyNotDeleted() {
        verify(ctm, never()).reapRetired(eq(OLD), any(), anyBoolean());
    }

    private void verifyDeleted() {
        verify(ctm, atLeastOnce()).reapRetired(eq(OLD), any(), anyBoolean());
    }

    @Test
    void aDrainingOldNode_isNotDeleted_beforeTheDrainBound() {
        acceptedDrainStillRunning("core");
        now += NodeReplacementWiring.DRAIN_BOUND_MS - 1;
        passes(2);

        verifyNotDeleted();

        now += 1;
        passes(2);

        verifyDeleted();
    }

    @Test
    void aDrainingOldWorker_followsTheSameRule() {
        acceptedDrainStillRunning("worker");
        now += NodeReplacementWiring.DRAIN_BOUND_MS - 1;
        passes(2);

        verifyNotDeleted();

        now += 1;
        passes(2);

        verifyDeleted();
    }

    @Test
    void anOldNodeThatReportedTheEndOfItsDrain_isDeletedAtOnce_alsoWhenTheReportIsGoneAfterwards() {
        acceptedDrainStillRunning("core");
        verifyNotDeleted();

        oldDrainSettled.set(true);
        passes(1);
        oldDrainSettled.set(false);
        passes(2);

        verifyDeleted();
    }

    /// The bound is a leader's own memory: a new leader has not seen the acceptance, so it waits the whole bound again.
    @Test
    void aNewLeader_waitsTheWholeDrainBoundAgain() {
        acceptedDrainStillRunning("core");
        now += NodeReplacementWiring.DRAIN_BOUND_MS - 1;
        passes(1);

        wiring = NodeReplacementWiring.wire(inputs(NodeReplacementPlanner.Timings.parse("60000,60000,60000,60000,0,60000,60000")));
        passes(2);
        now += NodeReplacementWiring.DRAIN_BOUND_MS - 1;
        passes(2);

        verifyNotDeleted();

        now += 1;
        passes(2);

        verifyDeleted();
    }

    /// The member is declared Dead at the departure timeout, which is shorter than the drain.
    @Test
    void aCommandedNodeDeclaredDead_isNotDeleted_beforeTheDrainBound() {
        acceptedDrainStillRunning("core");
        states.put(OLD, "Dead");
        now += NodeReplacementWiring.DRAIN_BOUND_MS - 1;
        passes(3);

        verifyNotDeleted();
    }

    @Test
    void aCrashedNodeThatWasNeverDrained_isDeletedAtOnce() {
        oldDrainSettled.set(false);
        record(NodeReplacementPhase.DRAINING_OLD, 999_999L);
        states.put(OLD, "Dead");
        passes(3);

        assertThat(committedAt(0).phase()).isEqualTo(NodeReplacementPhase.RETIRING_OLD);
        assertThat(committedAt(0).reason()).isEmpty();
        verifyDeleted();
    }

    /// The command is gone from a new leader's view once the member is Dead: the committed record tells it.
    @Test
    void aNewLeader_waitsForANodeThatTheRecordSaysLeftWithItsDrainUnfinished() {
        oldDrainSettled.set(false);
        record(NodeReplacementPhase.DRAINING_OLD, 999_999L);
        oldDrainCommanded.set(true);
        states.put(OLD, "Dead");
        passes(1);
        var left = committedRecord();

        assertThat(left.phase()).isEqualTo(NodeReplacementPhase.RETIRING_OLD);
        assertThat(left.reason()).isEqualTo(NodeReplacementPlanner.DRAIN_UNFINISHED);

        index.put(new AetherKey.NodeReplacementKey(OLD), left);
        oldDrainCommanded.set(false);
        wiring = NodeReplacementWiring.wire(inputs(NodeReplacementPlanner.Timings.parse("60000,60000,60000,60000,0,60000,60000")));
        passes(2);
        now += NodeReplacementWiring.DRAIN_BOUND_MS - 1;
        passes(2);

        verifyNotDeleted();

        now += 1;
        passes(2);

        verifyDeleted();
    }

    /// The record is past its deadline when the new leader reads it: the first sight comes before the deadline is judged (am9).
    @Test
    void aNewLeader_pastTheRetiringDeadline_holdsTheDeadOldNodeForTheBound_thenDeletesIt_neverKeepsBoth() {
        oldDrainSettled.set(false);
        states.put(OLD, "Dead");
        states.put(NEW, "Member");
        index.put(new AetherKey.NodeReplacementKey(OLD), new NodeReplacementValue(NEW, "core", NodeReplacementPhase.RETIRING_OLD, now - 1, "dock", "", NodeReplacementValue.MODE_CTM, 0, NodeReplacementPlanner.DRAIN_UNFINISHED, 0L));
        var phases = new ArrayList<>(appliedPasses(2));

        now += NodeReplacementWiring.DRAIN_BOUND_MS - 1;
        phases.addAll(appliedPasses(2));

        verifyNotDeleted();

        now += 1;
        phases.addAll(appliedPasses(2));

        verifyDeleted();
        assertThat(phases).doesNotContain(NodeReplacementPhase.FAILED_KEPT_BOTH).endsWith(NodeReplacementPhase.DONE);
    }

    /// Passes whose commits reach the index, as the store's notification does. Answers the phases committed.
    private List<NodeReplacementPhase> appliedPasses(int count) {
        return IntStream.range(0, count).boxed().flatMap(_ -> appliedPass().stream()).toList();
    }

    private List<NodeReplacementPhase> appliedPass() {
        commands.clear();
        passes(1);
        var committed = IntStream.range(0, commands.size()).mapToObj(this::committedAt).toList();

        committed.forEach(value -> index.put(new AetherKey.NodeReplacementKey(OLD), value));

        return committed.stream().map(NodeReplacementValue::phase).toList();
    }

    // ---- a rolled back replacement whose boot token this leader does not know ----------------------------------------

    /// am9: the token is this leader's own memory. A replacement it saw as a member may host work, so it is not deleted without a drain.
    @Test
    void aReplacementSeenAsAMember_whoseBootTokenIsUnknown_isNotDeletedAtOnce() {
        states.put(NEW, "Member");
        rollBackWithoutABootToken();

        verify(ctm, never()).reapRetired(eq(NEW), any(), anyBoolean());

        states.put(NEW, "Dead");
        passes(2);

        verify(ctm, never()).reapRetired(eq(NEW), any(), anyBoolean());
    }

    @Test
    void aReplacementThatNeverBecameAMember_isDeletedAtOnce() {
        states.put(NEW, "Observed");
        rollBackWithoutABootToken();

        verify(ctm, atLeastOnce()).reapRetired(eq(NEW), any(), anyBoolean());
    }

    /// The roster seats the old node and has not settled. A replacement this leader saw as a member may have a drain to wait for, so the decision is
    /// committed and nothing is asked of the replacement yet.
    @Test
    void aReplacementSeenAsAMember_lostOnAnUnsettledRoster_commitsTheRollbackFirst() {
        installed = Option.some(VoterConfiguration.voterConfiguration(0L, List.of(OLD)).unwrap());
        record(NodeReplacementPhase.JOINING, 999_999L);
        states.put(NEW, "Member");
        wiring.reconciler().reconcile().await();
        states.put(NEW, "Departing");
        wiring.reconciler().reconcile().await();

        assertThat(committedRecord().phase()).isEqualTo(NodeReplacementPhase.REVERTING);
        verify(ctm, never()).drainNode(eq(NEW), any());
    }

    @Test
    void aReplacementThatNeverBecameAMember_isDeletedAtOnce_onAnUnsettledRosterToo() {
        installed = Option.some(VoterConfiguration.voterConfiguration(0L, List.of(OLD)).unwrap());
        states.put(NEW, "Observed");
        rollBackWithoutABootToken();

        verify(ctm, atLeastOnce()).reapRetired(eq(NEW), any(), anyBoolean());
    }

    private void rollBackWithoutABootToken() {
        when(ctm.drainNode(eq(NEW), any())).thenAnswer(_ -> new DrainLedgerWriter.Failure.NoBootToken(NEW, "no boot token").<Unit> promise());
        record(NodeReplacementPhase.JOINING, now - 1);
        passes(2);
    }

    // ---- N1: a drain under way is not a drain nobody asked for --------------------------------------------------------

    /// The old node is reported DRAINING (by the leader's commanded set or by the node itself, which a NEW leader still sees): the
    /// drain state is IN_PROGRESS, so a replacement that dies now keeps both nodes. Without it the new leader reads
    /// NOT_REQUESTED and would swap the seat back under a node that is already draining.
    @Test
    void aDrainReportedUnderWay_isInProgress_soALostReplacementKeepsBoth_notReverts() {
        record(NodeReplacementPhase.DRAINING_OLD, 999_999L);
        states.put(NEW, "Dead");
        oldDraining.set(true);
        wiring.reconciler().reconcile().await();

        assertThat(committedRecord().phase()).isEqualTo(NodeReplacementPhase.FAILED_KEPT_BOTH);
    }

    /// Was `withoutAReportedDrain_aLostReplacementIsReverted_notKept`, ruled out by C-RV-2: in DRAINING_OLD the original's
    /// seat is already removed (no installed roster seats it here), so a replacement lost before any drain is surfaced as
    /// FAILED_KEPT_BOTH in the one committed record, never REVERTING or ROLLED_BACK, and nothing swaps the original back.
    @Test
    void withoutAReportedDrain_aLostReplacementIsSurfacedKeptBoth_neverReverted() {
        record(NodeReplacementPhase.DRAINING_OLD, 999_999L);
        states.put(NEW, "Dead");
        wiring.reconciler().reconcile().await();

        var committed = committedRecord();

        assertThat(committed.phase()).isEqualTo(NodeReplacementPhase.FAILED_KEPT_BOTH);
        assertThat(committed.reason()).contains("replacement died before the old node was drained");
    }

    /// Only the slice floor is a block an operator can act on; every other refusal is retried quietly and remembered.
    @Test
    void drainOutcomeOf_blocksOnlyOnTheSliceFloor() {
        var floor = new NodeLifecycleRoutes.SliceFloorBreached("core-old", "drain", List.of());

        assertThat(NodeReplacementWiring.drainOutcomeOf(Promise.<Unit> unitPromise()).await().unwrap()).isEqualTo(NodeReplacementWiring.DrainOutcome.admitted());
        var blocked = NodeReplacementWiring.drainOutcomeOf(floor.<Unit> promise()).await().unwrap();

        assertThat(blocked.blockedBy()).isEqualTo(floor.message());
        assertThat(blocked.refusedFor()).isEmpty();
        var other = NodeReplacementWiring.drainOutcomeOf(Causes.cause("Cannot drain node core-old from SYNCING (must be READY)").<Unit> promise()).await().unwrap();

        assertThat(other.blockedBy()).as("not a block").isEmpty();
        assertThat(other.refusedFor()).isEqualTo("Cannot drain node core-old from SYNCING (must be READY)");
    }

    /// S1: a drain refused for a non-floor reason leaves the replacement kept-both with the refusal in its reason.
    @Test
    void keptBoth_afterARefusedDrain_carriesTheRefusalInTheCommittedReason() {
        drainAnswer = NodeReplacementWiring.DrainOutcome.pending("Cannot drain node core-old from SYNCING (must be READY)");
        states.put(NEW, "Member");
        record(NodeReplacementPhase.DRAINING_OLD, 1_500L);
        wiring.reconciler().reconcile().await();

        assertThat(commands).as("the drain was asked for and refused: nothing is committed yet").isEmpty();

        now = 2_000L;
        wiring.reconciler().reconcile().await();
        var reason = committedRecord();

        assertThat(reason.phase()).isEqualTo(NodeReplacementPhase.FAILED_KEPT_BOTH);
        assertThat(reason.reason()).contains("drain refused: Cannot drain node core-old from SYNCING (must be READY)");
    }

    // ---- B4: the cross-leader skip ------------------------------------------------------------------------------------

    /// A second leader that finds the record still PROVISIONING also finds the first leader's reservation for the same id: it must
    /// not provision the id again.
    @Test
    void aSecondLeader_doesNotProvisionAnIdThatAlreadyHoldsALiveReservation() {
        stored.put(new AetherKey.CapacityReservationKey(NEW), new CapacityReservationValue("hetzner", "", "core", CapacityReservationPhase.DISPATCHED));
        record(NodeReplacementPhase.PROVISIONING, 999_999L);
        wiring.reconciler().reconcile().await();

        verify(ctm, never()).provisionReplacement(any(), any(), any(), any(), any());
        assertThat(committedRecord().phase()).as("it takes the dispatched reservation as the provision having happened").isEqualTo(NodeReplacementPhase.JOINING);
    }

    @Test
    void aRefusedReservation_failsTheProvisioning_andNoReservationProvisionsNormally() {
        stored.put(new AetherKey.CapacityReservationKey(NEW), new CapacityReservationValue("hetzner", "", "core", CapacityReservationPhase.RELEASED));
        record(NodeReplacementPhase.PROVISIONING, 999_999L);
        wiring.reconciler().reconcile().await();

        verify(ctm, never()).provisionReplacement(any(), any(), any(), any(), any());
        assertThat(committedRecord().phase()).as("a refused reservation is a refused provision").isEqualTo(NodeReplacementPhase.ROLLED_BACK);

        commands.clear();
        stored.clear();
        commitSourceConfig();
        index.remove(new AetherKey.NodeReplacementKey(OLD));
        record(NodeReplacementPhase.PROVISIONING, 999_999L);
        wiring.reconciler().reconcile().await();

        verify(ctm).provisionReplacement(any(), any(), any(), any(), any());
    }

    // ---- #2098: a startup ordering is not a refusal ---------------------------------------------------------------------

    /// The replacement starts before the bootstrap source configuration is committed: the fleet inventory cannot be initialized yet, which
    /// is a wait, not a refusal. The provision is deferred (nothing is dispatched, nothing is rolled back), and DONE once the configuration
    /// is committed. Red at rc4: the CTM refusal ("Committed source configuration required for fleet inventory") became ROLLED_BACK.
    @Test
    void provisioningBeforeTheSourceConfigIsCommitted_isDeferred_thenDispatchedOnceItIs() {
        stored.remove(AetherKey.ClusterConfigKey.CURRENT);
        record(NodeReplacementPhase.PROVISIONING, 999_999L);
        wiring.reconciler().reconcile().await();

        verify(ctm, never()).provisionReplacement(any(), any(), any(), any(), any());
        assertThat(commands).as("deferred: no phase committed, in particular no roll back").isEmpty();

        commitSourceConfig();
        wiring.reconciler().reconcile().await();

        verify(ctm).provisionReplacement(any(), any(), any(), any(), any());
        assertThat(committedRecord().phase()).isEqualTo(NodeReplacementPhase.JOINING);
    }

    /// Bounded by the provisioning deadline: a configuration that never appears ends the replacement, and its cause names the missing
    /// committed configuration instead of a bare deadline.
    @Test
    void aSourceConfigThatNeverAppears_endsAtTheDeadline_namingTheMissingConfig() {
        stored.remove(AetherKey.ClusterConfigKey.CURRENT);
        record(NodeReplacementPhase.PROVISIONING, 500L);
        now = 2_000L;
        wiring.reconciler().reconcile().await();

        var committed = committedRecord();

        assertThat(committed.phase()).isEqualTo(NodeReplacementPhase.ROLLED_BACK);
        assertThat(committed.reason()).contains("provisioning deadline").contains("committed source configuration is missing");
    }

    /// Control: a counting ledger needs no configuration, and a deadline with a committed configuration keeps its bare cause.
    @Test
    void theBlocker_isAbsentWhenTheLedgerCountsOrTheConfigIsCommitted() {
        assertThat(NodeReplacementWiring.inventoryBlocker(storeOver(Map.of())).isPresent()).isTrue();
        assertThat(NodeReplacementWiring.inventoryBlocker(storeOver(Map.of(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true)))).isPresent()).isFalse();
        assertThat(NodeReplacementWiring.inventoryBlocker(storeOver(Map.of(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, false)))).isPresent()).isTrue();
        assertThat(NodeReplacementWiring.inventoryBlocker(storeOver(Map.of(AetherKey.ClusterConfigKey.CURRENT, stored.get(AetherKey.ClusterConfigKey.CURRENT)))).isPresent()).isFalse();
    }

    /// F5: the CTM's other transient, an inventory initialization still in progress, defers like the missing configuration: nothing is rolled
    /// back, and the next tick dispatches.
    @Test
    void provisioningDuringInventoryInitialization_isDeferred_thenDispatched() {
        when(ctm.provisionReplacement(any(), any(), any(), any(), any()))
            .thenReturn(new org.pragmatica.aether.deployment.cluster.FleetInventoryInitializing().<ProvisionDisposition> promise())
            .thenReturn(Promise.success(ProvisionDisposition.dispatched(org.pragmatica.aether.config.cluster.SourceProfile.DEFAULT_REPLACEMENT_CEILING)));
        record(NodeReplacementPhase.PROVISIONING, 999_999L);
        wiring.reconciler().reconcile().await();

        assertThat(commands).as("deferred: no phase committed, in particular no roll back").isEmpty();

        wiring.reconciler().reconcile().await();

        assertThat(committedRecord().phase()).isEqualTo(NodeReplacementPhase.JOINING);
    }

    /// F5: an initialization that never finishes ends at the provisioning deadline, and the cause is named.
    @Test
    void anInventoryInitializationThatNeverFinishes_endsAtTheDeadline_namingIt() {
        when(ctm.provisionReplacement(any(), any(), any(), any(), any()))
            .thenReturn(new org.pragmatica.aether.deployment.cluster.FleetInventoryInitializing().<ProvisionDisposition> promise());
        record(NodeReplacementPhase.PROVISIONING, 500L);
        now = 100L;
        wiring.reconciler().reconcile().await();
        now = 2_000L;
        wiring.reconciler().reconcile().await();

        var committed = committedRecord();

        assertThat(committed.phase()).isEqualTo(NodeReplacementPhase.ROLLED_BACK);
        assertThat(committed.reason()).contains("provisioning deadline").contains("Fleet inventory initialization in progress");
    }

    /// F5: the remembered wait is forgotten once the provision is dispatched, so a later provisioning deadline of that replacement does not
    /// cite an initialization that long since finished.
    @Test
    void theRememberedInventoryWait_isForgottenOnceTheProvisionIsDispatched() {
        when(ctm.provisionReplacement(any(), any(), any(), any(), any()))
            .thenReturn(new org.pragmatica.aether.deployment.cluster.FleetInventoryInitializing().<ProvisionDisposition> promise())
            .thenReturn(Promise.success(ProvisionDisposition.dispatched(org.pragmatica.aether.config.cluster.SourceProfile.DEFAULT_REPLACEMENT_CEILING)));
        record(NodeReplacementPhase.PROVISIONING, 999_999L);
        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();
        assertThat(committedRecord().phase()).isEqualTo(NodeReplacementPhase.JOINING);

        commands.clear();
        index.remove(new AetherKey.NodeReplacementKey(OLD));
        record(NodeReplacementPhase.PROVISIONING, 500L);
        now = 2_000L;
        wiring.reconciler().reconcile().await();

        assertThat(committedRecord().reason()).isEqualTo("provisioning deadline");
    }

    /// Control: any other provisioning cause still fails the provision.
    @Test
    void anyOtherProvisioningCause_stillFailsTheProvision() {
        when(ctm.provisionReplacement(any(), any(), any(), any(), any())).thenReturn(Causes.cause("quota").<ProvisionDisposition> promise());
        record(NodeReplacementPhase.PROVISIONING, 999_999L);
        wiring.reconciler().reconcile().await();

        assertThat(committedRecord().phase()).isEqualTo(NodeReplacementPhase.ROLLED_BACK);
    }

    @SuppressWarnings("unchecked")
    private static KVStore<AetherKey, AetherValue> storeOver(Map<AetherKey, AetherValue> content) {
        var store = mock(KVStore.class);

        when(store.getTyped(any(), any())).thenAnswer(call -> Option.option(content.get(call.getArgument(0))));

        return store;
    }

    // ---- #1543: DONE only after the provider's instance is confirmed gone ----------------------------------------------

    /// The old node has left the cluster (Dead) and its hand-off is settled, so the cluster is already correct; the replacement is still
    /// not DONE while the termination of its instance is not confirmed, and it IS DONE the tick after the confirmation arrives.
    @Test
    void retiring_isNotDone_untilTheTerminationIsConfirmed() {
        states.put(OLD, "Dead");
        when(ctm.reapRetired(any(), any(), anyBoolean())).thenAnswer(call -> org.pragmatica.lang.utils.Causes.cause("instance of core-old: still listed at the provider after terminate").<org.pragmatica.lang.Unit> promise());
        record(NodeReplacementPhase.RETIRING_OLD, 999_999L);
        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(commands).as("a refused termination commits nothing: no DONE").isEmpty();

        when(ctm.reapRetired(any(), any(), anyBoolean())).thenAnswer(call -> Promise.unitPromise());
        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(committedRecord().phase()).isEqualTo(NodeReplacementPhase.DONE);
    }

    /// At the deadline with the instance still not confirmed gone the record is FAILED_KEPT_BOTH, and its reason (which the operator
    /// event carries) names the instance and the last cause.
    @Test
    void retiringOverdue_withAnUnconfirmedTermination_isKeptBoth_namingTheInstanceAndTheCause() {
        states.put(OLD, "Dead");
        when(ctm.reapRetired(any(), any(), anyBoolean())).thenAnswer(call -> org.pragmatica.lang.utils.Causes.cause("instance of core-old: still listed at the provider after terminate: [i-1 Running]").<org.pragmatica.lang.Unit> promise());
        record(NodeReplacementPhase.RETIRING_OLD, 5_000L);
        wiring.reconciler().reconcile().await();
        now = 6_000L;
        wiring.reconciler().reconcile().await();

        var committed = committedRecord();

        assertThat(committed.phase()).isEqualTo(NodeReplacementPhase.FAILED_KEPT_BOTH);
        assertThat(committed.reason()).contains("not confirmed terminated").contains("instance of core-old").contains("i-1 Running");
    }

    /// A rollback is ROLLED_BACK only once the replacement's instance is confirmed gone; if the termination keeps failing past the
    /// retiring budget the pair is kept, with the cause.
    @Test
    void aRollbackThatCannotTerminateTheReplacement_isKeptBoth_afterTheRetiringBudget() {
        when(ctm.reapRetired(any(), any(), anyBoolean())).thenAnswer(call -> org.pragmatica.lang.utils.Causes.cause("instance of core-new: quota").<org.pragmatica.lang.Unit> promise());
        record(NodeReplacementPhase.PROVISIONING, 500L);
        wiring.reconciler().reconcile().await();

        assertThat(commands).as("within the budget the termination is retried, nothing is rolled back").isEmpty();

        now = 62_000L;
        wiring.reconciler().reconcile().await();

        var committed = committedRecord();

        assertThat(committed.phase()).isEqualTo(NodeReplacementPhase.FAILED_KEPT_BOTH);
        assertThat(committed.reason()).contains("could not be rolled back").contains("instance of core-new: quota");
    }

    /// An old node the provider listed while it was up (before the drain) that then self-halts is confirmed gone by an empty listing:
    /// the reap is asked with seenBefore=true. A node never listed is asked with seenBefore=false, which the CTM refuses to call gone.
    @Test
    void anOldNodeListedBeforeTheDrain_isReapedAsSeen_andANeverListedOneIsNot() {
        record(NodeReplacementPhase.DRAINING_OLD, 999_999L);
        wiring.reconciler().reconcile().await();

        verify(ctm, atLeastOnce()).instanceListed(eq(OLD), eq(DOCK));

        states.put(OLD, "Dead");
        commands.clear();
        index.remove(new AetherKey.NodeReplacementKey(OLD));
        record(NodeReplacementPhase.RETIRING_OLD, 999_999L);
        wiring.reconciler().reconcile().await();

        verify(ctm).reapRetired(eq(OLD), eq(DOCK), eq(true));

        var fresh = NodeReplacementWiring.wire(inputs(NodeReplacementPlanner.Timings.parse("60000,60000,60000,60000,0,60000,60000")));

        commands.clear();
        fresh.reconciler().reconcile().await();

        verify(ctm).reapRetired(eq(OLD), eq(DOCK), eq(false));
    }

    @SuppressWarnings("unchecked")
    private NodeReplacementValue committedAt(int index) {
        var transaction = (KVCommand.LeaderTransaction<AetherKey, AetherValue>) commands.get(index);

        return (NodeReplacementValue) transaction.mutations().getFirst().replacement().unwrap();
    }

    /// #1543 F2: a record created with no source (a node of a cluster bootstrapped from static PEERS) is resolved ONCE, the answer
    /// committed into the record FIRST, and the provision then runs from the committed source -- never from "default".
    @Test
    void aBlankSourceRecord_hasItsSourceCommittedFirst_thenIsProvisionedFromIt() {
        index.put(new AetherKey.NodeReplacementKey(OLD), new NodeReplacementValue(NEW, "core", NodeReplacementPhase.PROVISIONING, 999_999L));
        wiring.reconciler().reconcile().await();

        assertThat(commands).as("the source commit, then the provision's own").hasSize(2);
        assertThat(committedAt(0).source()).isEqualTo("dock");
        assertThat(committedAt(0).phase()).as("the source commit changes nothing else").isEqualTo(NodeReplacementPhase.PROVISIONING);
        verify(ctm).provisionReplacement(any(), any(), any(), any(), eq(DOCK));
        verify(ctm).sourceOfSourcelessNode(any());
    }

    /// Several sources declare the role (or none): a replacement that has not begun ends, with the typed cause in its reason, and nothing is
    /// provisioned or reaped at any provider.
    @Test
    void anUnresolvableSource_atProvisioning_rollsBackWithTheCause_andTouchesNoProvider() {
        when(ctm.sourceOfSourcelessNode(any())).thenReturn(Causes.cause("role core is declared by sources [a, b]").<org.pragmatica.aether.environment.SourceName> result());
        index.put(new AetherKey.NodeReplacementKey(OLD), new NodeReplacementValue(NEW, "core", NodeReplacementPhase.PROVISIONING, 999_999L));
        wiring.reconciler().reconcile().await();

        assertThat(committedRecord().phase()).isEqualTo(NodeReplacementPhase.ROLLED_BACK);
        assertThat(committedRecord().reason()).startsWith("provisioning refused: ").contains("[a, b]").doesNotContain("default");
        verify(ctm, never()).provisionReplacement(any(), any(), any(), any(), any());
        verify(ctm, never()).reapRetired(any(), any(), anyBoolean());
    }

    /// Defence in depth: a blank source that reaches an effect is refused, never read as the source "default".
    @Test
    void aBlankSourceReachingAnEffect_isRefused_neverReadAsDefault() {
        var blank = new NodeReplacementValue(NEW, "core", NodeReplacementPhase.PROVISIONING, 1L);

        assertThat(NodeReplacementWiring.committedSource(blank).isFailure()).isTrue();
        assertThat(NodeReplacementWiring.provisionFor(ctm, blank, Set.of()).await().isFailure()).isTrue();
        verify(ctm, never()).provisionReplacement(any(), any(), any(), any(), any());
    }

    /// A replacement that was up (the membership read it alive) and was then lost before any drain is listed while it is up, so its rollback
    /// is confirmed by an empty listing instead of waiting for an instance that already vanished: the reap is asked with seenBefore=true.
    @Test
    void aReplacementObservedWhileUp_isReapedAsSeen_whenItIsLaterRolledBack() {
        states.put(NEW, "Member");
        record(NodeReplacementPhase.CANARY, 999_999L);
        wiring.reconciler().reconcile().await();

        verify(ctm).instanceListed(eq(NEW), eq(DOCK));

        states.remove(NEW);
        commands.clear();
        index.remove(new AetherKey.NodeReplacementKey(OLD));
        record(NodeReplacementPhase.PROVISIONING, 500L);
        wiring.reconciler().reconcile().await();

        verify(ctm).reapRetired(eq(NEW), any(), eq(true));
    }

    /// A provider listing through the capacity lifecycle also records what it sees; while the replacement is still being provisioned that
    /// raced the provisioning's own fleet-inventory initialisation and made it refuse (bigboy class run: 8 tests rolled back with
    /// "provisioning refused"). Nothing is listed for observation in PROVISIONING; it starts with the next phase.
    @Test
    void noInstanceIsListedForObservation_whileTheReplacementIsStillBeingProvisioned() {
        states.put(OLD, "Member");
        // Deferred, so the record stays PROVISIONING: an answered provision is followed by the JOINING plan in the same run.
        when(ctm.provisionReplacement(any(), any(), any(), any(), any()))
            .thenReturn(new org.pragmatica.aether.deployment.cluster.FleetInventoryInitializing().<ProvisionDisposition> promise());
        record(NodeReplacementPhase.PROVISIONING, 999_999L);
        wiring.reconciler().reconcile().await();

        verify(ctm, never()).instanceListed(any(), any());

        index.remove(new AetherKey.NodeReplacementKey(OLD));
        record(NodeReplacementPhase.JOINING, 999_999L);
        wiring.reconciler().reconcile().await();

        verify(ctm, atLeastOnce()).instanceListed(eq(OLD), any());
    }

    // ---- B3: the owner gate -------------------------------------------------------------------------------------------

    /// Every node applies every committed record; only the owner of the cluster-events partition raises the events, and it raises
    /// EXACTLY one per transition. Two nodes see the same walk: the owner's events are the whole feed, with nothing doubled.
    @Test
    void ofTwoNodesApplyingTheSameWalk_exactlyTheOwnersEventsAreRaised_once() {
        var raised = new CopyOnWriteArrayList<OperatorWarning>();
        var sink = OperatorWarningSink.handingOffTo(raised::add);
        var owner = NodeReplacementIndex.nodeReplacementIndex();
        var follower = NodeReplacementIndex.nodeReplacementIndex();

        owner.onTransition(NodeReplacementWiring.announcer(() -> true, sink));
        follower.onTransition(NodeReplacementWiring.announcer(() -> false, sink));
        var key = new AetherKey.NodeReplacementKey(OLD);
        var started = new NodeReplacementValue(NEW, "core", NodeReplacementPhase.PROVISIONING, 0L, "dock", "", NodeReplacementValue.MODE_CTM, 0, "", 0L);
        var walk = List.of(started,
                           started.advanced(NodeReplacementPhase.JOINING, 1L, ""),
                           started.advanced(NodeReplacementPhase.JOINING, 1L, "").advanced(NodeReplacementPhase.SWAPPING, 1L, ""),
                           started.advanced(NodeReplacementPhase.DONE, 1L, ""));

        for (var value : walk) {
            owner.put(key, value);
            follower.put(key, value);
        }

        awaitCount(raised, 2);
        assertThat(raised).extracting(warning -> warning.code())
                          .as("STARTED once and COMPLETED once, from the owner alone; nothing doubled, nothing from the follower")
                          .containsExactly(OperatorWarningCode.NODE_REPLACEMENT_STARTED, OperatorWarningCode.NODE_REPLACEMENT_COMPLETED);
        sleepBriefly();
        assertThat(raised).as("and nothing arrives late").hasSize(2);
    }

    @Test
    void aNodeThatDoesNotOwnTheEvents_raisesNone() {
        var raised = new CopyOnWriteArrayList<OperatorWarning>();
        var follower = NodeReplacementIndex.nodeReplacementIndex();

        follower.onTransition(NodeReplacementWiring.announcer(() -> false, OperatorWarningSink.handingOffTo(raised::add)));
        follower.put(new AetherKey.NodeReplacementKey(OLD), new NodeReplacementValue(NEW, "core", NodeReplacementPhase.PROVISIONING, 0L, "dock", "", NodeReplacementValue.MODE_CTM, 0, "", 0L));
        sleepBriefly();

        assertThat(raised).isEmpty();
    }

    private static void awaitCount(List<?> list, int count) {
        for (int attempt = 0; attempt < 100 && list.size() < count; attempt++) {
            sleepBriefly();
        }
    }

    private static void sleepBriefly() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
