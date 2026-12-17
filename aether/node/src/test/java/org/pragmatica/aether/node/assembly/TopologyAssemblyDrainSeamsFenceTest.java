// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.DrainAttestRefusal;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.net.tcp.NodeAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3413 P14c: the E5 fence reached THROUGH THE NODE'S OWN SEAM WIRING. The manager is given its three seams by [TopologyAssembly#wireDrainSeams], the one
/// method the production assembly calls, over the real [LedgerIssuerHarness] ledger, writer and boot tokens, not by hand-set doubles. The window under test
/// is the one the writer's compare-and-set leaves open: the attest's submit has READ the entry (E1) and is about to commit when ACCEPT's token fence
/// supersedes E1 with an entry of the SAME attempt and another process token (DrainLedgerTransitions `againstExisting`, KNOWN_DIFFERENT against an unstarted
/// entry). The commit loses, the writer re-runs over the fresh read, and the statement made about E1 must not end the superseding entry.
class TopologyAssemblyDrainSeamsFenceTest {
    private static final long OLD_TOKEN = 7L;
    private static final long NEW_TOKEN = 9L;
    private static final String OPERATOR = "alice";
    private static final NodeId SELF = nodeId("node-self").unwrap();
    /// Seven counted voters: a majority stays after one queued target and one more accepted (the same room DrainLedgerWriterTest gives ACCEPT).
    private static final Set<NodeId> SEVEN = Set.of(A,
                                                    nodeId("core-3").unwrap(),
                                                    nodeId("core-4").unwrap(),
                                                    nodeId("core-5").unwrap(),
                                                    nodeId("core-6").unwrap(),
                                                    nodeId("core-7").unwrap(),
                                                    nodeId("core-8").unwrap());
    private static final Budget ROOMY = Budget.budget(SEVEN, SEVEN);

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();
    private final AcceptId attempt = LedgerIssuerHarness.freshAttempt();
    /// The members the liveness counts: none unless a test shows the target live.
    private final AtomicReference<Set<NodeId>> counted = new AtomicReference<>(Set.of());
    private ClusterTopologyManager manager;

    @BeforeEach
    void setUp() {
        manager = managerWiredAsTheNodeWiresIt();
        manager.setRetirementRefusal(_ -> Option.none());
        manager.activate();
        assertThat(h.commit(Option.none(),
                            DrainLedger.drainLedger(List.of(OpenDrain.openDrain(A, attempt, OLD_TOKEN, Origin.OPERATOR, false, Option.none(), 0L)),
                                                    List.of()))).as("E1 is seeded").isTrue();
        h.tokens.admit(A, NEW_TOKEN);
    }

    @AfterEach
    void tearDown() {
        manager.deactivate();
    }

    /// Control: with nothing replacing E1, the wired seams read E1, submit through the node's writer, and the ledger ends it as attested.
    @Test
    void attestThroughTheWiredSeams_endsTheEntry() {
        var outcome = manager.attestDrain(A, OPERATOR).await(BOUND);

        assertThat(outcome.isSuccess()).as("control: %s", outcome).isTrue();
        assertThat(h.ledger().fold(List::<OpenDrain> of, DrainLedger::queue)).as("E1 left the open queue").isEmpty();
        assertThat(h.ledger().fold(List::<DrainEnd> of, DrainLedger::ends)).as("the ledger ended it as attested")
                                                                 .anySatisfy(end -> assertThat(end.cause()).isEqualTo(EndCause.ATTESTED));
    }

    /// The failure input through production order (check, ACCEPT's supersede, apply): the attest read E1 (token OLD) and is about to commit; ACCEPT of the
    /// same AcceptId with the target's recorded token NEW supersedes E1 first. The attest is refused as `Changed`, the superseding entry stays open and
    /// nothing is recorded as attested.
    @Test
    void sameAttemptNewTokenBetweenTheReadAndTheApply_isRefusedChanged_andTheSupersedingEntryStaysOpen() {
        var superseded = new AtomicBoolean();

        h.beforeNextLedgerCommit(() -> superseded.set(acceptsTheSameAttemptUnderTheNewToken().isSuccess()));

        var outcome = manager.attestDrain(A, OPERATOR).await(BOUND);

        assertThat(superseded).as("the ACCEPT superseded E1 before the attest's apply").isTrue();
        assertThat(causeOf(outcome)).as("the statement was about E1: %s", outcome).isInstanceOf(DrainAttestRefusal.Changed.class);
        assertThat(h.ledger().fold(List::<OpenDrain> of, DrainLedger::queue)).as("the superseding entry stays open")
                                                                              .singleElement()
                                                                              .satisfies(entry -> {
                                                                                  assertThat(entry.target()).isEqualTo(A);
                                                                                  assertThat(entry.acceptId()).isEqualTo(attempt);
                                                                                  assertThat(entry.processToken()).isEqualTo(NEW_TOKEN);
                                                                              });
        assertThat(h.ledger().fold(List::<DrainEnd> of, DrainLedger::ends)).as("nothing was ended as attested")
                                                                 .noneSatisfy(end -> assertThat(end.cause()).isEqualTo(EndCause.ATTESTED));
    }

    /// The liveness's token source is the node's real boot tokens: the target is shown live (counted) under the process the leader recorded (NEW), which
    /// KNOWS it differs from the entry's (OLD), so the entry's process is not shown live and the attest is not refused. A constant-0 source reads
    /// UNKNOWN, keeps the node live and refuses.
    @Test
    void aTargetShownLiveUnderAnotherRecordedProcess_attestEndsTheEntry() {
        counted.set(Set.of(A));

        assertThat(h.tokens.tokenOf(A)).as("the real source holds a non-zero token the entry does not carry").isEqualTo(NEW_TOKEN);

        var outcome = manager.attestDrain(A, OPERATOR).await(BOUND);

        assertThat(outcome.isSuccess()).as("another recorded process is KNOWN_DIFFERENT, not live: %s", outcome).isTrue();
        assertThat(h.ledger().fold(List::<OpenDrain> of, DrainLedger::queue)).as("E1 left the open queue").isEmpty();
    }

    /// The other direction, on the same source: the entry carries the token the leader recorded, so the node shown live IS the entry's process and the
    /// statement is refused, the entry stays open.
    @Test
    void aTargetShownLiveUnderTheEntrysOwnRecordedProcess_attestIsRefusedProcessLive() {
        counted.set(Set.of(A));
        assertThat(h.commit(h.ledger(),
                            DrainLedger.drainLedger(List.of(OpenDrain.openDrain(A, attempt, NEW_TOKEN, Origin.OPERATOR, false, Option.none(), 0L)),
                                                    List.of()))).as("E1 is re-seeded under the recorded token").isTrue();

        var outcome = manager.attestDrain(A, OPERATOR).await(BOUND);

        assertThat(causeOf(outcome)).as("the entry's own process is shown live: %s", outcome).isInstanceOf(DrainAttestRefusal.ProcessLive.class);
        assertThat(h.ledger().fold(List::<OpenDrain> of, DrainLedger::queue)).as("the entry stays open").extracting(OpenDrain::target).containsExactly(A);
    }

    private Result<Unit> acceptsTheSameAttemptUnderTheNewToken() {
        return h.writer()
                .accept(A,
                        Origin.OPERATOR,
                        attempt,
                        h.writer().lifeOf(A),
                        TargetRole.CORE,
                        () -> ROOMY,
                        Floor::none)
                .await(BOUND);
    }

    private static Cause causeOf(Result<Unit> outcome) {
        var held = new AtomicReference<Cause>();

        outcome.onFailure(held::set);

        return held.get();
    }

    /// The manager of the production assembly's shape (the same constructor the drain tests use), whose three E5 seams are set by the method the node's
    /// assembly calls. No process is shown live unless a test counts the target, so the operator's statement is judged on the entry alone.
    private ClusterTopologyManager managerWiredAsTheNodeWiresIt() {
        var self = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var peer = NodeInfo.nodeInfo(nodeId("node-a").unwrap(), NodeAddress.nodeAddress("localhost", 5001).unwrap());
        var config = new TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self, peer));
        var snapshots = new DrainEntryOwnershipTest.EmptySnapshotSource();
        var observer = TopologyObserver.topologyObserver(config, DrainEntryOwnershipTest.quietRouter(), snapshots, TopologyObserver.NEVER_DECOMMISSIONED, DrainEntryOwnershipTest.quietRouter()).unwrap();
        var liveness = MembershipLiveness.membershipLiveness(counted::get, Set::of, _ -> false, _ -> false, Set::of, () -> 5, _ -> Option.none());
        var drains = h.topologyDrains();
        var built = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                  new DrainEntryOwnershipTest.SwitchableLifecycle(new AtomicBoolean(false)),
                                                                  AutoHealConfig.DEFAULT,
                                                                  DeploymentMap.deploymentMap(),
                                                                  snapshots,
                                                                  DrainEntryOwnershipTest::clusterConfig,
                                                                  _ -> Promise.success(List.of()),
                                                                  () -> ClusterPhase.NORMAL,
                                                                  drains.sink(_ -> {}),
                                                                  drains::clear,
                                                                  Option::none,
                                                                  liveness);

        TopologyAssembly.wireDrainSeams(built, h.writer(), liveness);

        return built;
    }
}
