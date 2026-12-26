/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.swim;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.Ack;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import org.pragmatica.swim.SwimTransport.SwimMessageHandler;
import org.pragmatica.testing.ControlledTime;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.swim.SwimConfig.swimConfig;

/// P1 (death-path co-confirmation for gossiped FAULTY) and P2 (isolation-era verdict expiry on
/// rejoin) — the SWIM-protocol halves of the "SWIM verdict → irreversible FSM death" fix.
///
/// Root (S06 partition-heal collapse): a rejoining isolated minority gossiped its isolation-era
/// FAULTY verdicts into the majority; `SwimProtocol` second-hand FAULTY drove the cluster death
/// path (FaultyObserved + DepartedObserved) terminalizing live peers in ~1ms.
class SwimDeathPathCoConfirmationTest {
    private static final NodeId SELF_ID = new NodeId("node-self");
    private static final NodeId NODE_A = new NodeId("node-a");
    private static final NodeId NODE_B = new NodeId("node-b");
    private static final NodeId NODE_C = new NodeId("node-c");
    private static final InetSocketAddress SELF_ADDR = new InetSocketAddress("127.0.0.1", 9000);
    private static final InetSocketAddress ADDR_A = new InetSocketAddress("127.0.0.1", 9001);
    private static final InetSocketAddress ADDR_B = new InetSocketAddress("127.0.0.1", 9002);
    private static final InetSocketAddress ADDR_C = new InetSocketAddress("127.0.0.1", 9003);

    @Nested
    class SecondHandFaultyProvenance {
        private RecordingTransport transport;
        private RecordingListener listener;
        private RecordingObservationSink observations;
        private final java.util.Set<NodeId> liveTransport = new java.util.concurrent.CopyOnWriteArraySet<>();
        private SwimProtocol protocol;

        @BeforeEach
        void setUp() {
            transport = new RecordingTransport();
            listener = new RecordingListener();
            observations = new RecordingObservationSink();
            liveTransport.clear();
            // NORMAL phase (isBooting=false) so cold-boot suppression never masks the FAULTY edge.
            // transportConnected reflects this node's LIVE QUIC links (the P1 contradiction predicate).
            protocol = SwimTestProtocols.swimProtocol(swimConfig(), transport, listener, SELF_ID, SELF_ADDR,
                                                 () -> false, liveTransport::contains)
                                   .unwrap();
            protocol.addObservationListener(observations);
        }

        @Test
        void gossipedFaulty_contradictedByLiveTransport_staysSuspect_noDeathPath() {
            // Establish NODE_A as a known, ever-HEALTHY member, and assert a LIVE local QUIC link to it.
            seenHealthy(NODE_A, ADDR_A);
            liveTransport.add(NODE_A); // gossip will say dead, but my own link is up — the S06 poison case

            var faulty = MembershipUpdate.membershipUpdate(NODE_A, MemberState.FAULTY, 1, ADDR_A);
            protocol.onMessage(ADDR_B, new Ping(NODE_B, 2L, List.of(faulty)));

            assertThat(protocol.members().get(NODE_A).state())
                .as("Live-transport-contradicted second-hand FAULTY must downgrade to SUSPECT (counted, refutable)")
                .isEqualTo(MemberState.SUSPECT);
            assertThat(observations.byType(SwimObservation.FaultyObserved.class))
                .as("No death-driving FaultyObserved for a contradicted second-hand verdict")
                .isEmpty();
            assertThat(observations.byType(SwimObservation.DepartedObserved.class))
                .as("No death-driving DepartedObserved for a contradicted second-hand verdict")
                .isEmpty();
            assertThat(observations.byType(SwimObservation.SuspectObserved.class))
                .as("Verdict surfaces as SUSPECT (refutable suspicion)")
                .isNotEmpty();
            assertThat(listener.faultyCalls)
                .as("onMemberFaulty (the membership death path) must NOT be invoked")
                .isEmpty();
        }

        @Test
        void gossipedFaulty_contradictedByLiveTransport_triggersReProbe() {
            seenHealthy(NODE_A, ADDR_A);
            liveTransport.add(NODE_A);
            transport.sentMessages.clear();

            var faulty = MembershipUpdate.membershipUpdate(NODE_A, MemberState.FAULTY, 1, ADDR_A);
            protocol.onMessage(ADDR_B, new Ping(NODE_B, 2L, List.of(faulty)));

            assertThat(transport.sentMessages.stream()
                                             .anyMatch(sent -> sent.target().equals(ADDR_A)
                                                               && sent.message() instanceof Ping))
                .as("A contradicted second-hand FAULTY must trigger an immediate local re-probe of the peer")
                .isTrue();
        }

        @Test
        void gossipedFaulty_noLiveTransport_drivesDeathPath() {
            // Known ever-HEALTHY member, but NO live local link now (docker-killed victim, or hint
            // not yet landed): absent evidence is NOT a contradiction → accept the gossiped FAULTY.
            seenHealthy(NODE_A, ADDR_A);
            // liveTransport does NOT contain NODE_A.

            var faulty = MembershipUpdate.membershipUpdate(NODE_A, MemberState.FAULTY, 1, ADDR_A);
            protocol.onMessage(ADDR_B, new Ping(NODE_B, 2L, List.of(faulty)));

            assertThat(protocol.members().get(NODE_A).state())
                .as("Gossiped FAULTY with NO live local link drives the death path: member is FAULTY")
                .isEqualTo(MemberState.FAULTY);
            assertThat(observations.byType(SwimObservation.FaultyObserved.class))
                .as("Accept-on-absent: FaultyObserved emitted (auto-heal regression case)")
                .hasSize(1);
            assertThat(observations.byType(SwimObservation.DepartedObserved.class))
                .as("Accept-on-absent: the death-driving DepartedObserved emitted")
                .hasSize(1);
            assertThat(listener.faultyCalls)
                .as("onMemberFaulty invoked, flagged second-hand")
                .containsExactly(new FaultyCall(NODE_A, false));
        }

        @Test
        void newMemberGossipedFaulty_noLiveTransport_drivesDeathPath() {
            // First sighting of NODE_C is a FAULTY gossip (applyNewFaultyMember path), NO live link
            // (unknown peer) → accepted, canonical SWIM dissemination preserved. joinGrace=0 so the
            // never-HEALTHY new member's FAULTY edge is not grace-suppressed to UnknownObserved.
            var graceTransport = new RecordingTransport();
            var graceListener = new RecordingListener();
            var graceObservations = new RecordingObservationSink();
            var config = swimConfig().withJoinGrace(timeSpan(0).millis());
            var graceProtocol = SwimTestProtocols.swimProtocol(config, graceTransport, graceListener, SELF_ID, SELF_ADDR,
                                                          () -> false, liveTransport::contains)
                                            .unwrap();
            graceProtocol.addObservationListener(graceObservations);

            var faulty = MembershipUpdate.membershipUpdate(NODE_C, MemberState.FAULTY, 1, ADDR_C);
            graceProtocol.onMessage(ADDR_B, new Ping(NODE_B, 1L, List.of(faulty)));

            assertThat(graceProtocol.members().get(NODE_C).state())
                .as("Unknown peer first-seen as FAULTY gossip with no live link is accepted (FAULTY)")
                .isEqualTo(MemberState.FAULTY);
            assertThat(graceObservations.byType(SwimObservation.FaultyObserved.class)).hasSize(1);
            assertThat(graceListener.faultyCalls).containsExactly(new FaultyCall(NODE_C, false));
        }

        @Test
        void newMemberGossipedFaulty_contradictedByLiveTransport_staysSuspect_noDeathPath() {
            // First sighting of NODE_C is a FAULTY gossip but this node holds a live link to it.
            liveTransport.add(NODE_C);
            var faulty = MembershipUpdate.membershipUpdate(NODE_C, MemberState.FAULTY, 1, ADDR_C);
            protocol.onMessage(ADDR_B, new Ping(NODE_B, 1L, List.of(faulty)));

            assertThat(protocol.members().get(NODE_C).state())
                .as("New member first-seen as contradicted FAULTY gossip must be held SUSPECT")
                .isEqualTo(MemberState.SUSPECT);
            assertThat(observations.byType(SwimObservation.FaultyObserved.class)).isEmpty();
            assertThat(observations.byType(SwimObservation.DepartedObserved.class)).isEmpty();
            assertThat(listener.faultyCalls).isEmpty();
        }

        @Test
        void firstHandFaulty_drivesDeathPath_unchanged() {
            // Tight config so the local suspect-window expiry runs inside the test budget.
            var tightTransport = new RecordingTransport();
            var tightListener = new RecordingListener();
            var tightObservations = new RecordingObservationSink();
            var config = swimConfig(timeSpan(40).millis(),
                                    timeSpan(20).millis(),
                                    3,
                                    timeSpan(60).millis(),
                                    8,
                                    timeSpan(40).millis()).withJoinGrace(timeSpan(0).millis());
            var tightProtocol = SwimTestProtocols.swimProtocol(config, tightTransport, tightListener, SELF_ID, SELF_ADDR, () -> false)
                                            .unwrap();
            tightProtocol.addObservationListener(tightObservations);

            // NODE_A ever-HEALTHY, then SUSPECT — THIS node's own suspect-window expiry → first-hand FAULTY.
            tightProtocol.onMessage(ADDR_B, new Ping(NODE_B, 1L, List.of(MembershipUpdate.membershipUpdate(NODE_A, MemberState.ALIVE, 0, ADDR_A))));
            tightProtocol.onMessage(ADDR_B, new Ping(NODE_B, 2L, List.of(SwimTestProtocols.accusedBy(NODE_B, MembershipUpdate.membershipUpdate(NODE_A, MemberState.SUSPECT, 1, ADDR_A)))));

            tightProtocol.start();
            try {
                await().atMost(Duration.ofSeconds(10))
                       .until(() -> !tightObservations.byType(SwimObservation.FaultyObserved.class).isEmpty());
            } finally {
                tightProtocol.stop();
            }

            assertThat(tightObservations.byType(SwimObservation.FaultyObserved.class))
                .as("First-hand FAULTY (own suspect-window expiry) emits FaultyObserved — unchanged")
                .isNotEmpty();
            assertThat(tightListener.faultyCalls)
                .as("First-hand FAULTY invokes onMemberFaulty flagged firstHand=true")
                .contains(new FaultyCall(NODE_A, true));
        }

        private void seenHealthy(NodeId nodeId, InetSocketAddress addr) {
            var alive = MembershipUpdate.membershipUpdate(nodeId, MemberState.ALIVE, 0, addr);
            protocol.onMessage(ADDR_B, new Ping(NODE_B, 1L, List.of(alive)));
        }
    }

    /// #1061 — origin-aware transport death hints. A QUIC eviction's `LINK_LOST` hint describes the
    /// link that was lost. Once the transport has reconnected, it must neither floor the suspect
    /// window to 3s nor act as the #336 kill-gate corroboration for a lone first-hand FAULTY. A
    /// `PEER_UNRESPONSIVE` hint (ClusterSync missed pongs: connected but silent) keeps both with the
    /// link CONNECTED. `PeerReachable` never moves a peer toward ALIVE. Every test drives the real
    /// entry point (`recordTransportHint`) and, where timing matters, the real tick loop; no hint
    /// state is injected.
    @Nested
    class OriginAwareTransportHints {
        @RegisterExtension
        final ControlledTime time = ControlledTime.controlledTime();

        private static final long SUSPECT_TIMEOUT_MS = 8_000L;
        private static final long FLOOR_MS = 3_000L;
        private static final String SWIM_LOGGER = "org.pragmatica.swim.SwimProtocol";

        private final Set<NodeId> liveTransport = new CopyOnWriteArraySet<>();
        // Suspect window (8s) clearly above the 3s floor so the two are distinguishable in time even
        // on a loaded reactor (round 3, NIT 3: at 5s the floored verdict had a 2s margin);
        // fast ticks so expiry lands within ~40ms of the window; joinGrace 0.
        private final SwimConfig config = swimConfig(timeSpan(40).millis(),
                                                     timeSpan(20).millis(),
                                                     3,
                                                     timeSpan(SUSPECT_TIMEOUT_MS).millis(),
                                                     8,
                                                     timeSpan(40).millis()).withJoinGrace(timeSpan(0).millis());
        private RecordingTransport transport;
        private RecordingListener listener;
        private RecordingObservationSink observations;
        private SwimProtocol protocol;

        @BeforeEach
        void setUp() {
            transport = new RecordingTransport();
            listener = new RecordingListener();
            observations = new RecordingObservationSink();
            liveTransport.clear();
            // NORMAL phase; transportConnected mirrors this node's live QUIC links, as production wires it.
            protocol = SwimTestProtocols.swimProtocol(config, transport, listener, SELF_ID, SELF_ADDR,
                                                 () -> false, liveTransport::contains)
                                   .unwrap();
            protocol.addObservationListener(observations);
        }

        /// The hint and this node's own probe are ONE observer (#4798): the hint shortens nothing for it, and once the
        /// link is back the lone accusation is no verdict at all.
        @Test
        void linkLostHint_thenLinkReconnected_loneAccuserKeepsItSuspect() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            // Eviction: link down, QUIC onPeerLeft -> LINK_LOST hint initiates SUSPECT.
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            assertThat(stateOf(NODE_A)).isEqualTo(MemberState.SUSPECT);
            assertThat(windowOf(NODE_A))
                .as("The LINK_LOST hint alone does not shorten the window")
                .isEqualTo(SUSPECT_TIMEOUT_MS);

            // Re-dial completes: the link is CONNECTED again and QUIC onPeerReconnected -> PeerReachable.
            liveTransport.add(NODE_A);
            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));
            assertThat(windowOf(NODE_A))
                .as("After the reconnect the suspicion runs on the default window, not the 3s floor")
                .isEqualTo(SUSPECT_TIMEOUT_MS);

            assertHeldSuspectPastTheFullWindow();
        }

        @Test
        void linkLostHint_linkConnectedBeforeReachableEvent_floorWithheld() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            accusedByTwoOthers();
            assertThat(windowOf(NODE_A)).isEqualTo(FLOOR_MS);

            // Out-of-order delivery: the new link is already CONNECTED but PeerReachable has not been
            // delivered, so the hint is still recorded. It must be judged against the live link.
            liveTransport.add(NODE_A);
            assertThat(windowOf(NODE_A))
                .as("A recorded LINK_LOST hint does not floor the window while the link is CONNECTED")
                .isEqualTo(SUSPECT_TIMEOUT_MS);

            assertDeclaredDeadOnlyAfterTheFullWindow();
        }

        @Test
        void linkLostHint_linkConnectedBeforeReachableEvent_loneAccuserKeepsItSuspect() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            liveTransport.add(NODE_A);

            assertHeldSuspectPastTheFullWindow();
        }

        @Test
        void linkLostHint_linkStillDown_floorsVerdictOfTwoAccusers() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            var hintedAt = Time.millis();
            accusedByTwoOthers();
            assertThat(windowOf(NODE_A)).isEqualTo(FLOOR_MS);

            protocol.start();
            try {
                time.until(() -> !forPeer(SwimObservation.DepartedObserved.class, NODE_A).isEmpty(), timeSpan(SUSPECT_TIMEOUT_MS).millis());
            } finally {
                protocol.stop();
            }

            assertThat(Time.millis() - hintedAt)
                .as("A link that is still down keeps the 3s floor — real transport-confirmed death is not slowed")
                .isLessThan(SUSPECT_TIMEOUT_MS);
            assertThat(forPeer(SwimObservation.DepartedObserved.class, NODE_A))
                .as("One death verdict")
                .hasSize(1);
        }

        /// The last two nodes, or a node that is cut off itself, have no second accuser: the verdict of one still comes,
        /// but not before the full window (#4798).
        @Test
        void linkLostHint_linkStillDown_loneAccuserDeclaresAfterTheFullWindow() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            assertThat(windowOf(NODE_A)).isEqualTo(SUSPECT_TIMEOUT_MS);

            assertDeclaredDeadOnlyAfterTheFullWindow();
        }

        @Test
        void peerUnresponsiveHint_linkConnected_floorsThroughReachable() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            // Hung peer: the QUIC link stays CONNECTED throughout, but the peer misses pongs.
            liveTransport.add(NODE_A);
            protocol.recordTransportHint(NODE_A, peerUnresponsive(NODE_A));
            var hintedAt = Time.millis();
            accusedByTwoOthers();
            assertThat(stateOf(NODE_A)).isEqualTo(MemberState.SUSPECT);
            // A reachable event (catch-up or reconnect) says nothing about a connected-but-silent peer.
            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));
            assertThat(windowOf(NODE_A))
                .as("A PEER_UNRESPONSIVE hint floors the window with the link CONNECTED and survives PeerReachable")
                .isEqualTo(FLOOR_MS);

            protocol.start();
            try {
                time.until(() -> !forPeer(SwimObservation.DepartedObserved.class, NODE_A).isEmpty(), timeSpan(SUSPECT_TIMEOUT_MS).millis());
            } finally {
                protocol.stop();
            }

            assertThat(Time.millis() - hintedAt).isLessThan(SUSPECT_TIMEOUT_MS);
            assertThat(forPeer(SwimObservation.DepartedObserved.class, NODE_A))
                .as("One death verdict with the link CONNECTED")
                .hasSize(1);
        }

        @Test
        void bothOriginsRecorded_thenLinkReconnected_retractsOnlyLinkLost() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            // A hung peer is reported by missed pongs AND its stalled link is evicted: both origins land.
            protocol.recordTransportHint(NODE_A, peerUnresponsive(NODE_A));
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            accusedByTwoOthers();
            assertThat(windowOf(NODE_A)).isEqualTo(FLOOR_MS);

            // The re-dial succeeds: that disproves the link loss, not the missed pongs.
            liveTransport.add(NODE_A);
            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));

            assertThat(windowOf(NODE_A))
                .as("A later LINK_LOST hint must not overwrite a PEER_UNRESPONSIVE one, and its retraction must keep it")
                .isEqualTo(FLOOR_MS);
        }

        @Test
        void linkLostHint_retractedWhileConnected_staysRetractedWhenLinkDropsBeforeNextLoss() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            accusedByTwoOthers();
            assertThat(windowOf(NODE_A)).isEqualTo(FLOOR_MS);

            liveTransport.add(NODE_A);
            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));
            // The live-link gate alone would re-apply the floor the moment the link drops; the
            // retraction removed the hint itself, so only a NEW link-loss report floors again.
            liveTransport.remove(NODE_A);
            assertThat(windowOf(NODE_A))
                .as("PeerReachable while connected retracts the LINK_LOST hint, not merely masks it")
                .isEqualTo(SUSPECT_TIMEOUT_MS);

            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            assertThat(windowOf(NODE_A))
                .as("The retraction is not a latch: the next link loss floors the window again")
                .isEqualTo(FLOOR_MS);
        }

        @Test
        void lateReachable_whileLinkDown_keepsLinkLostFloor() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            // Eviction #2 of the replacement link is delivered, then the delayed PeerReachable of
            // reconnect #1 arrives while the link is DOWN (#1061 R-d, review S2).
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            var hintedAt = Time.millis();
            accusedByTwoOthers();
            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));
            assertThat(windowOf(NODE_A))
                .as("A late PeerReachable must not erase a current link-loss hint")
                .isEqualTo(FLOOR_MS);

            protocol.start();
            try {
                time.until(() -> !forPeer(SwimObservation.DepartedObserved.class, NODE_A).isEmpty(), timeSpan(SUSPECT_TIMEOUT_MS).millis());
            } finally {
                protocol.stop();
            }

            assertThat(Time.millis() - hintedAt).isLessThan(SUSPECT_TIMEOUT_MS);
            assertThat(forPeer(SwimObservation.DepartedObserved.class, NODE_A))
                .as("One death verdict")
                .hasSize(1);
        }

        @Test
        void peerUnresponsiveHint_thenPeerResponsive_retractsFloor() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            liveTransport.add(NODE_A);
            protocol.recordTransportHint(NODE_A, peerUnresponsive(NODE_A));
            accusedByTwoOthers();
            assertThat(windowOf(NODE_A)).isEqualTo(FLOOR_MS);

            // A ClusterSync pong arrives: contrary evidence of the same kind (#1061 R-b).
            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerResponsive(NODE_A));
            assertThat(stateOf(NODE_A))
                .as("The retraction never reports life")
                .isEqualTo(MemberState.SUSPECT);
            assertThat(windowOf(NODE_A))
                .as("After the pong the suspicion runs on the default window")
                .isEqualTo(SUSPECT_TIMEOUT_MS);

            assertDeclaredDeadOnlyAfterTheFullWindow();
        }

        @Test
        void peerUnresponsiveHint_thenPeerResponsive_loneAccuserKeepsItSuspect() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            liveTransport.add(NODE_A);
            protocol.recordTransportHint(NODE_A, peerUnresponsive(NODE_A));
            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerResponsive(NODE_A));

            assertHeldSuspectPastTheFullWindow();
        }

        @Test
        void peerResponsive_whileLinkDown_keepsLinkLostHint() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            protocol.recordTransportHint(NODE_A, peerUnresponsive(NODE_A));
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            accusedByTwoOthers();

            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerResponsive(NODE_A));

            assertThat(windowOf(NODE_A))
                .as("A pong retracts only PEER_UNRESPONSIVE; the down link's LINK_LOST hint still floors")
                .isEqualTo(FLOOR_MS);
        }

        @Test
        void peerReachable_neverPromotesToAlive_onlyProbeAckDoes() {
            seenHealthy(protocol, NODE_A, ADDR_A);
            protocol.recordTransportHint(NODE_A, linkLost(NODE_A));
            var suspectedAt = protocol.suspectTimestampForTest(NODE_A).or(-1L);
            var healthyEdgesBefore = forPeer(SwimObservation.HealthyObserved.class, NODE_A).size();

            liveTransport.add(NODE_A);
            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));
            protocol.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));

            assertThat(stateOf(NODE_A))
                .as("PeerReachable retracts link evidence; it never moves the peer toward ALIVE")
                .isEqualTo(MemberState.SUSPECT);
            assertThat(protocol.suspectTimestampForTest(NODE_A).or(-2L))
                .as("The suspicion clock is untouched by PeerReachable")
                .isEqualTo(suspectedAt);
            assertThat(forPeer(SwimObservation.HealthyObserved.class, NODE_A))
                .as("No HEALTHY edge from a transport event")
                .hasSize(healthyEdgesBefore);

            protocol.start();
            try {
                time.until(() -> isAliveAfterAckingLatestProbe(NODE_A, ADDR_A), timeSpan(4).seconds());
            } finally {
                protocol.stop();
            }

            assertThat(forPeer(SwimObservation.HealthyObserved.class, NODE_A))
                .as("A verified probe-ack is what returns the peer to ALIVE")
                .hasSize(healthyEdgesBefore + 1);
        }

        @Test
        void suspicionJournal_logsEnforcedWindow_atStartAndOnRetraction() {
            try (var capture = LogCapture.capture(SWIM_LOGGER, Level.INFO, true)) {
                seenHealthy(protocol, NODE_A, ADDR_A);
                // A second ALIVE member widens the enforced window past the base timeout (cluster-size
                // term), so a retraction line printing the base timeout cannot pass by coincidence.
                seenHealthy(protocol, NODE_B, ADDR_B);
                protocol.recordTransportHint(NODE_A, linkLost(NODE_A));

                var enforcedAtStart = windowOf(NODE_A);

                assertThat(enforcedAtStart)
                    .as("Fixture check: the enforced window differs from the base timeout")
                    .isGreaterThan(SUSPECT_TIMEOUT_MS);
                assertThat(capture.messages())
                    .as("The suspicion-start line names no accuser for a hint and prints the window the expiry check enforces")
                    .anyMatch(line -> line.contains("suspect node-a accused by nobody yet; effective window " + enforcedAtStart + "ms"));

                accusedByTwoOthers();
                assertThat(windowOf(NODE_A))
                    .as("Fixture check: the retraction below ends a floored window")
                    .isEqualTo(FLOOR_MS);

                liveTransport.add(NODE_A);
                protocol.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));
                var enforced = windowOf(NODE_A);

                assertThat(enforced)
                    .as("Fixture check: the enforced window differs from the base timeout")
                    .isGreaterThan(SUSPECT_TIMEOUT_MS);
                assertThat(capture.messages())
                    .as("The retraction line prints the window now enforced")
                    .anyMatch(line -> line.contains("LINK_LOST death hint retracted")
                                      && line.contains("effective suspect window now " + enforced + "ms"));

                // PEER_UNRESPONSIVE only: a PeerReachable has no LINK_LOST hint to retract and logs nothing.
                protocol.recordTransportHint(NODE_A, peerUnresponsive(NODE_A));
                protocol.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));
                assertThat(capture.messages().stream().filter(line -> line.contains("LINK_LOST death hint retracted")))
                    .as("No LINK_LOST retraction is journaled when no LINK_LOST hint was recorded")
                    .hasSize(1);

                protocol.recordTransportHint(NODE_A, new TransportObservation.PeerResponsive(NODE_A));
                assertThat(capture.messages())
                    .as("The pong retraction line prints the window now enforced")
                    .anyMatch(line -> line.contains("PEER_UNRESPONSIVE death hint retracted")
                                      && line.contains("effective suspect window now " + enforced + "ms"));
            }
        }

        /// #1574: the kill-gate hold is reported to the event log through the wired sink, naming the
        /// held peer. Before this it existed only as a log line on the one node that held it.
        @Test
        void killGateHold_raisesSwimKillGateOperatorWarning_namingThePeer() {
            var warnings = new CopyOnWriteArrayList<OperatorWarning>();
            var shortWindow = swimConfig(timeSpan(40).millis(),
                                         timeSpan(20).millis(),
                                         3,
                                         timeSpan(500).millis(),
                                         8,
                                         timeSpan(40).millis()).withJoinGrace(timeSpan(0).millis());
            var held = SwimTestProtocols.swimProtocol(shortWindow, transport, listener, SELF_ID, SELF_ADDR, () -> false, liveTransport::contains)
                                   .unwrap();

            held.setOperatorWarningSink(OperatorWarningSink.handingOffTo(warnings::add));
            seenHealthy(held, NODE_A, ADDR_A);
            held.start();
            try {
                time.until(() -> warnings.stream().anyMatch(warning -> warning.subject().equals(NODE_A.id())), timeSpan(10).seconds());
            } finally {
                held.stop();
            }

            var warning = warnings.stream()
                                  .filter(candidate -> candidate.subject().equals(NODE_A.id()))
                                  .findFirst()
                                  .orElseThrow();

            assertThat(warning.code()).isEqualTo(OperatorWarningCode.SWIM_KILL_GATE_HELD);
            assertThat(warning.message()).startsWith("SWIM co-confirmation kill-gate (#336): peer node-a stays SUSPECT past its window");
            assertThat(held.members().get(NODE_A).state()).isEqualTo(MemberState.SUSPECT);
        }

        /// Nothing answers here, so this node's own probe fails as well.
        private void accusedByTwoOthers() {
            accusedBy(protocol, NODE_B, ADDR_B);
            accusedBy(protocol, NODE_C, ADDR_C);
        }

        private void assertHeldSuspectPastTheFullWindow() {
            try (var capture = LogCapture.capture(SWIM_LOGGER, Level.WARN, true)) {
                protocol.start();
                try {
                    time.never(() -> isReportedHeld(capture), timeSpan(3_800).millis());
                    time.until(() -> isReportedHeld(capture), timeSpan(15).seconds());
                    time.never(() -> stateOf(NODE_A) != MemberState.SUSPECT, timeSpan(2 * SUSPECT_TIMEOUT_MS).millis());
                } finally {
                    protocol.stop();
                }
            }

            assertThat(listener.faultyCalls).as("One accuser is no verdict").isEmpty();
            assertThat(protocol.piggybackFaultyCountForTest()).as("Nothing final is gossiped").isZero();
            assertThat(forPeer(SwimObservation.FaultyObserved.class, NODE_A)).isEmpty();
            assertThat(forPeer(SwimObservation.DepartedObserved.class, NODE_A)).isEmpty();
        }

        private boolean isReportedHeld(LogCapture capture) {
            return capture.messages().stream().anyMatch(line -> line.contains("peer node-a stays SUSPECT past its window"));
        }

        private void assertDeclaredDeadOnlyAfterTheFullWindow() {
            var suspectedAt = Time.millis();

            protocol.start();
            try {
                time.until(() -> !forPeer(SwimObservation.DepartedObserved.class, NODE_A).isEmpty(), timeSpan(15).seconds());
            } finally {
                protocol.stop();
            }

            assertThat(Time.millis() - suspectedAt)
                .as("The full window, then the verdict")
                .isBetween(SUSPECT_TIMEOUT_MS, SUSPECT_TIMEOUT_MS + 1_000L);
        }

        private boolean isAliveAfterAckingLatestProbe(NodeId peer, InetSocketAddress addr) {
            transport.sentMessages.stream()
                                  .filter(sent -> sent.target().equals(addr) && sent.message() instanceof Ping)
                                  .map(sent -> ((Ping) sent.message()).sequence())
                                  .reduce((first, second) -> second)
                                  .ifPresent(seq -> protocol.onMessage(addr, new Ack(peer, seq, List.of())));
            return stateOf(peer) == MemberState.ALIVE;
        }

        private void seenHealthy(SwimProtocol target, NodeId nodeId, InetSocketAddress addr) {
            target.onMessage(ADDR_B, new Ping(NODE_B, 1L, List.of(MembershipUpdate.membershipUpdate(nodeId, MemberState.ALIVE, 0, addr))));
        }

        private TransportObservation.PeerUnreachable linkLost(NodeId peer) {
            return new TransportObservation.PeerUnreachable(peer,
                                                            Causes.cause("QUIC link evicted"),
                                                            TransportObservation.HintOrigin.LINK_LOST);
        }

        private TransportObservation.PeerUnreachable peerUnresponsive(NodeId peer) {
            return new TransportObservation.PeerUnreachable(peer,
                                                            Causes.cause("cluster-sync missed pongs"),
                                                            TransportObservation.HintOrigin.PEER_UNRESPONSIVE);
        }

        private MemberState stateOf(NodeId peer) {
            return protocol.members().get(peer).state();
        }

        private long windowOf(NodeId peer) {
            return protocol.effectiveSuspicionWindowForTest(peer).or(-1L);
        }

        private <T extends SwimObservation> List<T> forPeer(Class<T> type, NodeId peer) {
            return observations.byType(type)
                               .stream()
                               .filter(observation -> observation.peer().equals(peer))
                               .toList();
        }
    }

    @Nested
    class IsolationEraVerdictExpiry {
        @Test
        void allPeersFaulty_thenReconnect_expiresIsolationEraFaultyBacklog() {
            var transport = new RecordingTransport();
            var listener = new RecordingListener();
            // Tight config so the suspect window expires inside the test budget.
            var config = swimConfig(timeSpan(40).millis(),
                                    timeSpan(20).millis(),
                                    3,
                                    timeSpan(60).millis(),
                                    8,
                                    timeSpan(40).millis()).withJoinGrace(timeSpan(0).millis());
            var protocol = SwimTestProtocols.swimProtocol(config, transport, listener, SELF_ID, SELF_ADDR, () -> false)
                                       .unwrap();

            // Two peers, both ever-HEALTHY (so their FAULTY is not cold-boot-suppressed).
            protocol.onMessage(ADDR_B, new Ping(NODE_B, 1L,
                                                List.of(MembershipUpdate.membershipUpdate(NODE_A, MemberState.ALIVE, 0, ADDR_A),
                                                        MembershipUpdate.membershipUpdate(NODE_B, MemberState.ALIVE, 0, ADDR_B))));

            // This node is cut off: its transport loses every link. Without that its lone accusations would decide nothing.
            SwimManualNetwork.reportLinkLost(protocol, NODE_A);
            SwimManualNetwork.reportLinkLost(protocol, NODE_B);
            protocol.start();
            try {
                // Isolation: every peer's own probe cycle times out → first-hand FAULTY for ALL peers.
                // First-hand FAULTY (transitionToFaulty) buffers the verdict for dissemination.
                await().atMost(Duration.ofSeconds(10))
                       .until(() -> protocol.members().values().stream()
                                            .allMatch(m -> m.state() == MemberState.FAULTY));

                // selfIsolated and the piggyback backlog are written by transitionToFaulty AFTER the
                // member state, so await each asserted value itself.
                await().atMost(Duration.ofSeconds(10))
                       .until(() -> protocol.selfIsolatedForTest() && protocol.piggybackFaultyCountForTest() > 0);

                assertThat(protocol.selfIsolatedForTest())
                    .as("All-peers-FAULTY latches the self-isolation signature")
                    .isTrue();
                assertThat(protocol.piggybackFaultyCountForTest())
                    .as("Isolation-era FAULTY verdicts accumulate in the dissemination backlog")
                    .isGreaterThan(0);

                // Rejoin evidence: NODE_A returns and re-announces ALIVE at a strictly-higher
                // incarnation (supersedes the FAULTY tombstone) — a peer is reachable again, so
                // this node is no longer isolated. Routes through recordHealthyAndEmit.
                protocol.onMessage(ADDR_A, new Ping(NODE_A, 99L,
                                                    List.of(MembershipUpdate.membershipUpdate(NODE_A, MemberState.ALIVE, 5, ADDR_A))));

                assertThat(protocol.selfIsolatedForTest())
                    .as("Reconnection evidence clears the isolation latch")
                    .isFalse();
                assertThat(protocol.piggybackFaultyCountForTest())
                    .as("On rejoin the isolation-era FAULTY backlog is expired — not gossiped into the cluster")
                    .isZero();
            } finally {
                protocol.stop();
            }
        }

        @Test
        void singlePeerFaulty_notIsolation_backlogNotExpiredOnReconnect() {
            // NODE_B is kept alive by the transport itself (#1152): every probe to it is acked before
            // `send` returns, so its liveness never depends on how promptly a poll thread is scheduled.
            var transport = new AnsweringTransport(NODE_B, ADDR_B);
            var listener = new RecordingListener();
            // Tight suspect window for the ONE peer we drive FAULTY; the other is kept alive by acks.
            var config = swimConfig(timeSpan(40).millis(),
                                    timeSpan(20).millis(),
                                    3,
                                    timeSpan(60).millis(),
                                    8,
                                    timeSpan(40).millis()).withJoinGrace(timeSpan(0).millis());
            var protocol = SwimTestProtocols.swimProtocol(config, transport, listener, SELF_ID, SELF_ADDR, () -> false)
                                       .unwrap();

            // Two known, ever-HEALTHY peers.
            protocol.onMessage(ADDR_B, new Ping(NODE_B, 1L,
                                                List.of(MembershipUpdate.membershipUpdate(NODE_A, MemberState.ALIVE, 0, ADDR_A),
                                                        MembershipUpdate.membershipUpdate(NODE_B, MemberState.ALIVE, 0, ADDR_B))));

            // Wire the protocol as the transport's handler (what `CoreSwimHealthDetector` does; the
            // protocol's own `start` does not) so the transport can hand NODE_B's acks back.
            transport.start(SELF_ADDR.getPort(), protocol);
            SwimManualNetwork.reportLinkLost(protocol, NODE_A);
            protocol.start();
            try {
                // NODE_A is never acked and goes FAULTY; NODE_B's probes are answered by the transport.
                await().atMost(Duration.ofSeconds(10))
                       .until(() -> protocol.members().get(NODE_A).state() == MemberState.FAULTY);
                // The piggyback entry is added after the FAULTY state is stored, and the first ack to
                // NODE_B is a precondition of the scenario, not implied by NODE_A's FAULTY: await both.
                await().atMost(Duration.ofSeconds(10))
                       .until(() -> protocol.piggybackFaultyCountForTest() > 0 && transport.acksDelivered.get() > 0);

                assertThat(transport.acksDelivered.get())
                    .as("control: the transport answered at least one probe to NODE_B")
                    .isPositive();
                assertThat(protocol.members().get(NODE_B).state())
                    .as("NODE_B stays alive — not all peers faulty, so this is NOT isolation")
                    .isNotEqualTo(MemberState.FAULTY);
                assertThat(protocol.selfIsolatedForTest())
                    .as("A single-peer FAULTY (other peer alive) must NOT latch self-isolation")
                    .isFalse();
                assertThat(protocol.piggybackFaultyCountForTest())
                    .as("The first-hand FAULTY for NODE_A is buffered for normal dissemination")
                    .isGreaterThan(0);

                // Reconnection evidence from NODE_B AFTER the verdict was buffered: the next probe to
                // NODE_B is acked as it is sent (verified alive-evidence). Isolation was never latched,
                // so the FAULTY dissemination must be retained (non-isolation dissemination unchanged).
                var acksSoFar = transport.acksDelivered.get();
                await().atMost(Duration.ofSeconds(10))
                       .until(() -> transport.acksDelivered.get() > acksSoFar);

                assertThat(protocol.piggybackFaultyCountForTest())
                    .as("Normal (non-isolation) FAULTY dissemination must NOT be expired")
                    .isGreaterThan(0);
            } finally {
                protocol.stop();
            }
        }

        @Test
        void expireFaultyUpdates_dropsOnlyFaulty_retainsAliveAndSuspect() {
            var buffer = PiggybackBuffer.piggybackBuffer(8);
            buffer.addUpdate(MembershipUpdate.membershipUpdate(NODE_A, MemberState.FAULTY, 1, ADDR_A));
            buffer.addUpdate(MembershipUpdate.membershipUpdate(NODE_B, MemberState.ALIVE, 2, ADDR_B));
            buffer.addUpdate(MembershipUpdate.membershipUpdate(NODE_C, MemberState.SUSPECT, 1, ADDR_C));

            var dropped = buffer.expireFaultyUpdates();

            assertThat(dropped).as("Exactly one FAULTY entry dropped").isEqualTo(1);
            assertThat(buffer.faultyCount()).as("No FAULTY entries remain").isZero();
            assertThat(buffer.size()).as("ALIVE and SUSPECT entries retained").isEqualTo(2);
        }

    }

    // -- Test infrastructure --

    /// The own probe of `accuser` failed, and it says so: another accuser of NODE_A beside this node (#4798).
    private static void accusedBy(SwimProtocol target, NodeId accuser, InetSocketAddress from) {
        target.onMessage(from, new Ping(accuser, 7L, List.of(SwimTestProtocols.accusedBy(accuser, MembershipUpdate.membershipUpdate(NODE_A, MemberState.SUSPECT, 0, ADDR_A)))));
    }

    record SentMessage(InetSocketAddress target, SwimMessage message) {}

    record FaultyCall(NodeId nodeId, boolean firstHand) {}

    static class RecordingTransport implements SwimTransport {
        final CopyOnWriteArrayList<SentMessage> sentMessages = new CopyOnWriteArrayList<>();
        final AtomicReference<SwimMessageHandler> handler = new AtomicReference<>();

        @Override public Promise<Unit> send(InetSocketAddress target, SwimMessage message) {
            sentMessages.add(new SentMessage(target, message));
            return Promise.success(Unit.unit());
        }

        @Override public Promise<Unit> start(int port, SwimMessageHandler handler) {
            this.handler.set(handler);
            return Promise.success(Unit.unit());
        }

        @Override public Promise<Unit> stop() {
            handler.set(null);
            return Promise.success(Unit.unit());
        }
    }

    /// A `RecordingTransport` that answers every Ping sent to `peer` with a matching Ack before
    /// `send` returns, on the sending thread. `SwimProtocol.probeTarget` registers the pending probe
    /// before it sends, so the ack is accepted as verified alive-evidence before the probe timeout
    /// is even scheduled — the peer's liveness carries no timing constant at all (#1152: a keepAlive
    /// driven from Awaitility's 100ms poll lost to the 20ms probe + 60ms suspect budget under load,
    /// the peer went FAULTY and self-isolation latched).
    static final class AnsweringTransport extends RecordingTransport {
        final AtomicLong acksDelivered = new AtomicLong();
        private final NodeId peer;
        private final InetSocketAddress peerAddress;

        AnsweringTransport(NodeId peer, InetSocketAddress peerAddress) {
            this.peer = peer;
            this.peerAddress = peerAddress;
        }

        @Override public Promise<Unit> send(InetSocketAddress target, SwimMessage message) {
            var sent = super.send(target, message);

            if (target.equals(peerAddress) && message instanceof Ping ping) {
                Option.option(handler.get())
                      .onPresent(swim -> swim.onMessage(peerAddress, new Ack(peer, ping.sequence(), List.of())))
                      .onPresent(_ -> acksDelivered.incrementAndGet());
            }

            return sent;
        }
    }

    static class RecordingListener implements SwimMembershipListener {
        final CopyOnWriteArrayList<FaultyCall> faultyCalls = new CopyOnWriteArrayList<>();

        @Override public void onMemberJoined(SwimMember member) {}
        @Override public void onMemberSuspect(SwimMember member) {}
        @Override public void onMemberFaulty(SwimMember member, boolean firstHand) {
            faultyCalls.add(new FaultyCall(member.nodeId(), firstHand));
        }
        @Override public void onMemberLeft(NodeId nodeId) {}
    }

    static class RecordingObservationSink implements Consumer<SwimObservation> {
        final CopyOnWriteArrayList<SwimObservation> all = new CopyOnWriteArrayList<>();

        @Override public void accept(SwimObservation observation) {
            all.add(observation);
        }

        <T extends SwimObservation> List<T> byType(Class<T> type) {
            return all.stream()
                      .filter(type::isInstance)
                      .map(type::cast)
                      .toList();
        }
    }
}
