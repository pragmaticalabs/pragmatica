// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.aether.node.health.WorkerPeerScope;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.FsmObserver;
import static org.assertj.core.api.Assertions.assertThat;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.SliceCodec;


class WorkerPeerScopeTest {
    private static final NodeId SELF = new NodeId("worker-self");
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId GOVERNOR = new NodeId("governor");
    private static final String GRACE_PASSED = "join grace passed";
    private static final String REAPED = "reaped as dead";

    private static final TimeSpan JOIN_GRACE = TimeSpan.timeSpan(100).millis();

    private final MembershipFsm fsm = MembershipFsm.membershipFsm(FsmObserver.noop(), System::currentTimeMillis,
        Long.MAX_VALUE, TimeSpan.timeSpan(1).minutes(), TimeSpan.timeSpan(1).minutes(), JOIN_GRACE);
    /// The transport's own view: a peer enters or leaves it before the transport reports the event, as in `PeerState`.
    private final Set<NodeId> transportPeers = ConcurrentHashMap.newKeySet();
    private Supplier<Set<NodeId>> transportView = () -> Set.copyOf(transportPeers);
    /// What the join grace of the governor did, in order. A second GRACE_PASSED proves the first one left the peer alive and armed the timer again.
    private final BlockingQueue<String> graceLog = new LinkedBlockingQueue<>();

    @AfterEach
    void closeMembership() {
        fsm.close();
    }

    /// #4760: the transport reports a connection once. A governor that connected before the directory named it was reaped alive.
    @Test
    void installDirectory_peerConnectedBeforeItCameIntoScope_survivesTheJoinGrace() throws InterruptedException {
        var scope = scopeOfCore();

        connect(GOVERNOR);
        scope.installDirectory(directoryWithGovernor());

        assertThat(nextGraceEvent()).isEqualTo(GRACE_PASSED);
        assertThat(nextGraceEvent()).as("a connected peer is not dead").isEqualTo(GRACE_PASSED);
        assertThat(fsm.memberStates()).containsEntry(GOVERNOR, "Observed");
    }

    @Test
    void installDirectory_peerGoneBeforeItCameIntoScope_isReapedByTheJoinGrace() throws InterruptedException {
        var scope = scopeOfCore();

        connect(GOVERNOR);
        disconnect(GOVERNOR);
        scope.installDirectory(directoryWithGovernor());

        assertReaped();
    }

    @Test
    void installDirectory_peerDisconnectsAfterItCameIntoScope_isReapedByTheJoinGrace() throws InterruptedException {
        var scope = scopeOfCore();

        connect(GOVERNOR);
        scope.installDirectory(directoryWithGovernor());
        disconnect(GOVERNOR);

        assertReaped();
    }

    /// The disconnect lands between the read of the transport's view and its use: the scope holds a view that says connected while the
    /// transport reports the peer gone. The disconnect must win, or the ghost would never be reaped.
    @Test
    void installDirectory_peerDisconnectsWhileItsConnectionIsRead_isReapedByTheJoinGrace() throws InterruptedException {
        var disconnecting = Thread.ofPlatform().unstarted(() -> disconnect(GOVERNOR));

        transportView = () -> connectedThenGone(disconnecting);

        var scope = scopeOfCore();

        connect(GOVERNOR);
        scope.installDirectory(directoryWithGovernor());
        disconnecting.join(10_000);

        assertThat(disconnecting.isAlive()).isFalse();
        assertReaped();
    }

    /// Health needs no take-over: SWIM records nothing for a peer outside its scope, so it reports the peer healthy again
    /// at its first answer inside (`SwimMembershipScopeTest`).
    @Test
    void healthObservedOutsideTheScope_isDropped_andTheNextOneInsideCounts() {
        var scope = scopeOfCore();

        fsm.onSwimHealthy(GOVERNOR, 1);
        scope.installDirectory(directoryWithGovernor());
        assertThat(fsm.countedMembers()).isEmpty();

        fsm.onSwimHealthy(GOVERNOR, 1);
        assertThat(fsm.countedMembers()).containsExactly(GOVERNOR);
    }

    private WorkerPeerScope scopeOfCore() {
        fsm.setJoinGraceReapEligibility(this::recordGrace);
        fsm.onJoinGraceReap(_ -> graceLog.add(REAPED));

        return WorkerPeerScope.workerPeerScope(SELF, () -> Set.of(CORE), fsm, idleSwim(), transportView);
    }

    private boolean recordGrace(NodeId peer) {
        if (GOVERNOR.equals(peer)) {
            graceLog.add(GRACE_PASSED);
        }

        return GOVERNOR.equals(peer);
    }

    /// The grace may pass once more before the disconnect is applied; a peer still not reaped after five windows is a ghost for ever.
    private void assertReaped() throws InterruptedException {
        var events = new ArrayList<String>();

        while (events.size() < 5 && !events.contains(REAPED)) {
            events.add(nextGraceEvent());
        }

        assertThat(events).as("a peer that is gone is dead").contains(REAPED);
    }

    private String nextGraceEvent() throws InterruptedException {
        return graceLog.poll(10, TimeUnit.SECONDS);
    }

    private void connect(NodeId peer) {
        transportPeers.add(peer);
        fsm.onPeerConnected(peer);
    }

    private void disconnect(NodeId peer) {
        transportPeers.remove(peer);
        fsm.onLivenessGone(peer);
    }

    /// Returns the view read before the disconnect, once the disconnect has been applied or waits for the reader's section.
    private Set<NodeId> connectedThenGone(Thread disconnecting) {
        var view = Set.copyOf(transportPeers);

        disconnecting.start();

        while (disconnecting.isAlive() && disconnecting.getState() != Thread.State.BLOCKED) {
            Thread.onSpinWait();
        }

        return view;
    }

    private static List<NodeInfo> directoryWithGovernor() {
        return List.of(info(CORE, "core"), info(GOVERNOR, "worker"));
    }

    private static CoreSwimHealthDetector idleSwim() {
        var codec = SliceCodec.sliceCodec(List.of());
        var topology = new TopologyConfig(SELF, 1, TimeSpan.timeSpan(1).seconds(),
            TimeSpan.timeSpan(10).seconds(), List.of(info(SELF, "worker"), info(CORE, "core")));

        return CoreSwimHealthDetector.coreSwimHealthDetector(MessageRouter.mutable(), topology, codec, codec);
    }

    @Test
    void verifiedDirectoryReplacesBootstrapCoreHintsWithoutDeclaringPeersAlive() {
        var self = new NodeId("worker-self");
        var oldCore = new NodeId("old-core");
        var newCore = new NodeId("new-core");
        var peer = new NodeId("community-peer");
        var membership = MembershipFsm.membershipFsm(FsmObserver.noop(), System::currentTimeMillis,
            Long.MAX_VALUE, TimeSpan.timeSpan(40).millis());
        var codec = SliceCodec.sliceCodec(List.of());
        var topology = new TopologyConfig(self, 1, TimeSpan.timeSpan(1).seconds(),
            TimeSpan.timeSpan(10).seconds(), List.of(info(self, "worker"), info(oldCore, "core")));
        var swim = CoreSwimHealthDetector.coreSwimHealthDetector(MessageRouter.mutable(), topology, codec, codec);
        var scope = WorkerPeerScope.workerPeerScope(self, () -> Set.of(oldCore), membership, swim, Set::of);
        membership.onMemberDescriptor(info(oldCore, "core"));
        assertThat(scope.routingCoreIds()).containsExactly(oldCore);
        var directory = List.of(info(newCore, "core"), info(peer, "worker"));
        scope.installDirectory(directory);
        assertThat(scope.routingCoreIds()).containsExactly(newCore);
        assertThat(scope.contains(oldCore)).isFalse();
        assertThat(scope.contains(self)).isTrue();
        assertThat(scope.contains(peer)).isTrue();
        assertThat(membership.memberStates()).containsOnlyKeys(newCore, peer);
        assertThat(membership.countedMembers()).isEmpty();
        membership.setTrackingEligibility(_ -> false);
    }

    private static NodeInfo info(NodeId node, String role) {
        return NodeInfo.nodeInfo(node, NodeAddress.nodeAddress("localhost", 6000).unwrap(), Map.of(NodeInfo.LABEL_ROLE, role));
    }
}
