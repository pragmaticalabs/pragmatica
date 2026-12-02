// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P11a B7: the role rule the operator route used to apply itself and the ledger's ACCEPT now carries (G30 F4), pinned where it lives:
/// a voter is a CORE whatever its label says; otherwise the committed activation role, then the descriptor's role, names a WORKER when it is
/// `worker` or `spot`; anything else is a CORE. Each WORKER row has its CORE control in the same test. The budget this roster hands the writer
/// carries the installed voters as read, so no installed voter is an empty electorate (the ledger refuses it, `DrainLedgerTransitionsTest`).
class DrainRosterRoleTest {
    private static final NodeId VOTER = NodeId.nodeId("core-1").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("node-9").unwrap();

    private final MembershipFsm fsm = MembershipFsm.membershipFsm();
    private final KVStore<AetherKey, AetherValue> store = emptyStore();
    private Set<NodeId> voters = Set.of(VOTER);

    @BeforeEach
    void setUp() {
        voters = Set.of(VOTER);
    }

    private static KVStore<AetherKey, AetherValue> emptyStore() {
        var router = MessageRouter.DelegateRouter.delegate();

        router.quiesce();

        return new KVStore<>(router,
                             new Serializer() {
                                 @Override
                                 public <T> void write(ByteBuf byteBuf, T object) {}
                             },
                             null);
    }

    private DrainRoster roster() {
        return DrainRoster.drainRoster(() -> voters, () -> Option.some(fsm), store, Option::none);
    }

    private void labelled(NodeId node, String role) {
        fsm.onSwimHealthy(node, 1L);
        fsm.onMemberDescriptor(NodeInfo.nodeInfo(node,
                                                 NodeAddress.nodeAddress("host-x", 6000).unwrap(),
                                                 Map.of(NodeInfo.LABEL_ROLE, role)));
    }

    private void directed(NodeId node, String role) {
        store.process(store.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(ActivationDirectiveKey.activationDirectiveKey(node),
                                                                                          new ActivationDirectiveValue(role,
                                                                                                                       "",
                                                                                                                       "")))));
    }

    @Test
    void roleOf_aSpotDescriptor_isAWorker_andACoreDescriptorIsACore() {
        labelled(OTHER, "spot");
        assertThat(roster().roleOf(OTHER)).isEqualTo(TargetRole.WORKER);
        var core = NodeId.nodeId("node-8").unwrap();

        labelled(core, "core");
        assertThat(roster().roleOf(core)).isEqualTo(TargetRole.CORE);
    }

    @Test
    void roleOf_aWorkerDescriptor_isAWorker_andNoDescriptorIsACore() {
        labelled(OTHER, "worker");
        assertThat(roster().roleOf(OTHER)).isEqualTo(TargetRole.WORKER);
        assertThat(roster().roleOf(NodeId.nodeId("node-7").unwrap())).isEqualTo(TargetRole.CORE);
    }

    /// The label rule is case-insensitive (`DrainRoster#isWorkerLabel`): an operator-typed `Worker` or `SPOT` is the same role as `worker`/`spot`.
    /// Red when: the label is compared as written.
    @Test
    void roleOf_aLabelInAnyCase_isAWorker_andACoreInAnyCaseIsACore() {
        var spot = NodeId.nodeId("node-6").unwrap();
        var core = NodeId.nodeId("node-5").unwrap();

        labelled(OTHER, "Worker");
        labelled(spot, "SPOT");
        labelled(core, "CORE");
        assertThat(roster().roleOf(OTHER)).isEqualTo(TargetRole.WORKER);
        assertThat(roster().roleOf(spot)).isEqualTo(TargetRole.WORKER);
        assertThat(roster().roleOf(core)).as("control: a non-worker label in any case stays a CORE")
                  .isEqualTo(TargetRole.CORE);
    }

    @Test
    void roleOf_anInstalledVoter_isACore_whateverItsLabelSays() {
        labelled(VOTER, "spot");
        assertThat(roster().roleOf(VOTER)).isEqualTo(TargetRole.CORE);
        voters = Set.of();
        assertThat(roster().roleOf(VOTER)).as("the same node, no longer a voter").isEqualTo(TargetRole.WORKER);
    }

    @Test
    void roleOf_theCommittedActivationRole_winsOverTheDescriptor() {
        labelled(OTHER, "core");
        directed(OTHER, "worker");
        assertThat(roster().roleOf(OTHER)).isEqualTo(TargetRole.WORKER);
    }

    /// The slice floor's capacity is every COUNTED member, workers included (`DrainRoster#counted`), where the disruption budget counts only the
    /// core. Red when: the floor's capacity is read through the core-only set.
    @Test
    void floorFor_judgesAgainstEveryCountedMember_workersIncluded() {
        var worker = OTHER;
        var core = NodeId.nodeId("node-8").unwrap();

        labelled(worker, "worker");
        labelled(core, "core");
        assertThat(fsm.coreCountedMembers()).as("instrument: the worker is not a core member").doesNotContain(worker);
        assertThat(fsm.countedMembers()).as("instrument: the worker is a counted member").contains(worker, core);
        var floor = DrainRoster.drainRoster(() -> voters,
                                            () -> Option.some(fsm),
                                            store,
                                            () -> Option.some((SliceRowSource)(_, _) -> {}))
                               .floorFor(worker);

        assertThat(floor.counted()).as("the floor's capacity is the counted members").contains(worker, core);
    }

    /// The disruption budget counts only the CORE members (`DrainRoster#budget`), where the floor's capacity counts every counted member (the test above).
    /// Red when: the budget is read through the counted set (workers included), which hides a worker's presence as core capacity (#3413 G44 survivor).
    @Test
    void budget_countsOnlyTheCoreMembers_workersExcluded() {
        var worker = OTHER;
        var core = NodeId.nodeId("node-8").unwrap();

        labelled(worker, "worker");
        labelled(core, "core");
        assertThat(fsm.countedMembers()).as("instrument: the worker is a counted member").contains(worker, core);
        assertThat(fsm.coreCountedMembers()).as("instrument: the worker is not a core member").doesNotContain(worker);
        assertThat(roster().budget().counted()).as("the budget's capacity is the core members only")
                  .contains(core)
                  .doesNotContain(worker);
    }

    @Test
    void budget_carriesTheInstalledVotersAsRead_soNoVotersIsAnEmptyElectorate() {
        assertThat(roster().budget().voters()).containsExactly(VOTER);
        voters = Set.of();
        assertThat(roster().budget().voters()).isEmpty();
    }
}
