// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.health.fsm;

import java.net.InetSocketAddress;

import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.LeaderChanged;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.PeerConnected;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.PeerFaulty;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.PeerJoined;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.PeerLeft;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.PeerSuspect;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.ProtocolReady;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.ReportHint;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.StartFailed;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.StartRequested;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents.StopRequested;
import org.pragmatica.aether.slice.generation.HealthHint;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.statemachine.FsmState;
import org.pragmatica.statemachine.TransitionRequest;
import org.pragmatica.swim.GossipEncryptor;
import org.pragmatica.swim.SwimMember;
import org.pragmatica.swim.SwimProtocol;
import org.pragmatica.swim.SwimTransport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public sealed interface SwimHealthState extends FsmState<SwimHealthState, SwimHealthEvents> {
    int SWIM_PORT_OFFSET = 100;
    Logger LOG = LoggerFactory.getLogger(SwimHealthState.class);
    SwimHealthContext ctx();

    /// `closed` latches ANY `stop()` that reaches an already-open `Stopped`. The case that matters is a
    /// stop BEFORE the first start: the one stop of a node's life arrived early, nothing will send
    /// another, and a later `StartRequested` would bind SWIM with nobody left to stop it. A closed
    /// `Stopped` refuses `StartRequested`. A stop of a Running or Starting detector lands in the open
    /// `Stopped`, so one stop followed by a start still restarts; a SECOND stop (stop, stop, start)
    /// closes it, and nothing in production issues one: `AetherNode.stop()` calls it once.
    record Stopped(SwimHealthContext ctx, boolean closed) implements SwimHealthState {
        @Override
        @Contract
        public void handle(SwimHealthEvents event, TransitionRequest<SwimHealthState, SwimHealthEvents> tx) {
            switch (event) {
                case StartRequested _ -> startOrRefuse(tx);
                case StopRequested stop -> closeIfOpen(stop, tx);
                case PeerJoined pj -> tx.handle(() -> handleStoppedPeerJoined(pj.member()));
                case PeerSuspect ps -> tx.handle(() -> ctx.reportHint(ps.member().nodeId(),
                                                                      HealthHint.SUSPECTED));
                case PeerFaulty pf -> tx.handle(() -> ctx.routeFaulty(pf.member().nodeId(),
                                                                      Option.none()));
                case PeerLeft pl -> tx.handle(() -> ctx.routeFaulty(pl.peer(), Option.none()));
                case PeerConnected pc -> tx.handle(() -> ctx.reportHint(pc.peer(), HealthHint.HEALTHY));
                case ReportHint rh -> tx.handle(() -> ctx.reportHint(rh.peer(), rh.hint()));
                case ProtocolReady ready -> tx.handle(() -> stopOrphanedProtocol(ready));
                case LeaderChanged _, StartFailed _ -> tx.ignore();
            }
        }

        private void startOrRefuse(TransitionRequest<SwimHealthState, SwimHealthEvents> tx) {
            if (closed) {
                tx.handle(Stopped::logStartRefused);

                return;
            }

            tx.transitionTo(ctx.starting());
        }

        private void closeIfOpen(StopRequested stop, TransitionRequest<SwimHealthState, SwimHealthEvents> tx) {
            if (closed) {
                tx.handle(stop::nothingToStop);

                return;
            }

            tx.transitionTo(ctx.closed(), stop::nothingToStop);
        }

        private static void logStartRefused() {
            LOG.warn("SWIM start refused: stop() already reached this detector before its start, so the stop is terminal");
        }
    }

    /// A ProtocolReady reaching Stopped means stop() won the race against an in-flight start(): the
    /// protocol and its bound transport exist, but no state owns them. Close both, or the SWIM port
    /// stays bound for the life of the process (#1308). The node never stops a starting detector (its
    /// `ComponentLifecycle` leaves that to the start, #4329), so nobody waits for this teardown: its failure is logged here.
    private static void stopOrphanedProtocol(ProtocolReady ready) {
        protocolAndTransportStopped(ready.swim(), ready.transport()).onFailure(cause -> LOG.warn("SWIM protocol started after stop() was torn down, and its teardown failed: {}",
                                                                                                 cause.message()));
    }

    /// Both stops run, whatever the first returned; the outcome is a failure when either failed.
    private static Promise<Unit> protocolAndTransportStopped(SwimProtocol swim, SwimTransport transport) {
        var protocolStopped = swim.stop()
                                  .onFailure(cause -> LOG.warn("SWIM protocol stop failed: {}",
                                                               cause.message()))
                                  .mapToUnit();

        return transport.stop()
                        .flatMap(() -> protocolStopped.async());
    }

    private static void handleStoppedPeerJoined(SwimMember member) {
        // Bare gossip join while the detector is Stopped/Starting carries no reachability
        // proof. Emit NO HEALTHY hint — let it arrive via `PeerConnected`/probe-ack once the
        // protocol is Running. Emitting HEALTHY here resurrects unreachable bare-gossip joins.
        LOG.info("SWIM member joined (detector stopped/starting): {} — no HEALTHY hint until connection",
                 member.nodeId());
    }

    record Starting(SwimHealthContext ctx) implements SwimHealthState {
        @Override
        @Contract
        public void handle(SwimHealthEvents event, TransitionRequest<SwimHealthState, SwimHealthEvents> tx) {
            switch (event) {
                case ProtocolReady ready -> tx.transitionTo(new Running(ctx,
                                                                        ready.swim(),
                                                                        ready.transport(),
                                                                        ready.encryptor(),
                                                                        Option.none()));
                case StartFailed _ -> tx.transitionTo(ctx.stopped());
                case StopRequested stop -> tx.transitionTo(ctx.stopped(), stop::nothingToStop);
                case PeerJoined pj -> tx.handle(() -> handleStoppedPeerJoined(pj.member()));
                case PeerSuspect ps -> tx.handle(() -> ctx.reportHint(ps.member().nodeId(),
                                                                      HealthHint.SUSPECTED));
                case PeerFaulty pf -> tx.handle(() -> ctx.routeFaulty(pf.member().nodeId(),
                                                                      Option.none()));
                case PeerLeft pl -> tx.handle(() -> ctx.routeFaulty(pl.peer(), Option.none()));
                case PeerConnected pc -> tx.handle(() -> ctx.reportHint(pc.peer(), HealthHint.HEALTHY));
                case ReportHint rh -> tx.handle(() -> ctx.reportHint(rh.peer(), rh.hint()));
                case StartRequested _, LeaderChanged _ -> tx.ignore();
            }
        }
    }

    record Running(SwimHealthContext ctx,
                   SwimProtocol swim,
                   SwimTransport transport,
                   GossipEncryptor encryptor,
                   Option<NodeId> currentLeader) implements SwimHealthState {
        @Override
        @Contract
        public void handle(SwimHealthEvents event, TransitionRequest<SwimHealthState, SwimHealthEvents> tx) {
            switch (event) {
                case StopRequested stop -> tx.transitionTo(ctx.stopped(), () -> stopProtocolAndTransport(stop));
                case LeaderChanged lc -> handleLeaderChanged(lc, tx);
                case PeerJoined pj -> tx.handle(() -> handlePeerJoined(pj.member()));
                case PeerSuspect ps -> tx.handle(() -> ctx.reportHint(ps.member().nodeId(),
                                                                      HealthHint.SUSPECTED));
                case PeerFaulty pf -> handlePeerFaulty(pf.member(), pf.firstHand(), tx);
                case PeerLeft pl -> tx.handle(() -> handlePeerLeft(pl.peer()));
                case PeerConnected pc -> tx.handle(() -> handlePeerConnected(pc));
                case ReportHint rh -> tx.handle(() -> ctx.reportHint(rh.peer(), rh.hint()));
                case StartRequested _, ProtocolReady _, StartFailed _ -> tx.ignore();
            }
        }

        private void handleLeaderChanged(LeaderChanged event, TransitionRequest<SwimHealthState, SwimHealthEvents> tx) {
            if (event.leader().equals(currentLeader)) {
                tx.ignore();

                return;
            }

            tx.transitionTo(new Running(ctx, swim, transport, encryptor, event.leader()));
        }

        private void handlePeerJoined(SwimMember member) {
            // A bare SWIM join (gossip-driven) is NOT proof of reachability. Do NOT assert
            // HEALTHY and do NOT reset the faulty window here — doing so would resurrect a
            // dead, unreachable node (and erase accumulated FAULTY evidence) off a stale
            // Announce. HEALTHY arrives only via `PeerConnected` (real QUIC connection) or a
            // probe-ack. A STOPPED or FAULTY peer rejoining by gossip must NOT be auto-healed.
            LOG.info("SWIM member joined (gossip): {} — awaiting connection/probe-ack before HEALTHY", member.nodeId());
        }

        private void handlePeerFaulty(SwimMember member,
                                      boolean firstHand,
                                      TransitionRequest<SwimHealthState, SwimHealthEvents> tx) {
            tx.handle(() -> routeFaultyPeer(member, firstHand));
        }

        /// Route a SWIM FAULTY verdict into the membership death path (leader hint + observation
        /// buffer; the per-observation `DepartedObserved` is the terminal-death driver). P1
        /// death-path co-confirmation lives UPSTREAM in `SwimProtocol`: an uncorroborated
        /// SECOND-HAND (gossip) FAULTY is downgraded to SUSPECT there and never raises a
        /// `PeerFaulty`. Hence every verdict arriving here is FIRST-HAND (own probe timeout) or a
        /// LOCALLY-CORROBORATED second-hand verdict (transport-observed peer-down) — both genuine
        /// local death evidence, so the death path proceeds. `firstHand` is logged for forensics.
        private void routeFaultyPeer(SwimMember member, boolean firstHand) {
            LOG.warn("SWIM member faulty: {} (currentLeader={}, firstHand={})",
                     member.nodeId(),
                     currentLeader,
                     firstHand);
            ctx.routeFaulty(member.nodeId(), currentLeader);
        }

        private void handlePeerLeft(NodeId leftNodeId) {
            LOG.warn("SWIM member left: {} (currentLeader={})", leftNodeId, currentLeader);
            ctx.routeFaulty(leftNodeId, currentLeader);
        }

        private void handlePeerConnected(PeerConnected event) {
            // A completed QUIC channel is NOT membership-liveness proof. SWIM membership goes
            // ALIVE exclusively via a probe-ack — transport may report death, never life. For a
            // KNOWN SWIM member we only emit a HEALTHY hint to clear any stale leader-side
            // suspicion; the member's SWIM state is left to SWIM's own probe.
            // A GENUINELY-UNKNOWN peer is re-added so it can be probed.
            var peer = event.peer();

            if (swim.members().containsKey(peer)) {
                clearStaleHintForKnownMember(peer);

                return;
            }

            event.info()
                 .onPresent(info -> addSeedAndLog(peer,
                                                  addressOf(info)))
                 .onEmpty(() -> readdUnknownFromTopology(peer));
        }

        private void clearStaleHintForKnownMember(NodeId peer) {
            // A completed QUIC channel is NOT membership-liveness proof. SWIM membership goes
            // ALIVE exclusively via a probe-ack. For a KNOWN member we only emit a HEALTHY hint
            // to clear any stale SUSPECTED/FAULTY entry the leader's SwimHintsRegistry still holds
            // for this peer — leader-side hint hygiene, NOT membership promotion. The member's
            // SWIM state is left to SWIM's own probe. Without this hint, a transient SWIM-SUSPECT
            // during kill turbulence would keep the generation projector DEGRADED until the hint's
            // TTL expires, even after the peer demonstrably recovered.
            ctx.reportHint(peer, HealthHint.HEALTHY);
            LOG.debug("PeerConnected for known SWIM member {} — HEALTHY hint clears stale leader-side suspicion (membership left to SWIM probe)",
                      peer.id());
        }

        private void readdUnknownFromTopology(NodeId peer) {
            ctx.resolveSwimAddress(peer, SWIM_PORT_OFFSET).onPresent(addr -> addSeedAndLog(peer, addr));
        }

        private void addSeedAndLog(NodeId peer, InetSocketAddress address) {
            swim.addSeedMember(peer, address);
            LOG.info("Re-added SWIM member {} at {} after disconnect recovery", peer.id(), address);
        }

        private static InetSocketAddress addressOf(NodeInfo info) {
            return SwimHealthContext.toSwimAddress(info, SWIM_PORT_OFFSET);
        }

        private void stopProtocolAndTransport(StopRequested stop) {
            protocolAndTransportStopped(swim, transport).onResult(stop.stopped()::resolve);
        }
    }
}
