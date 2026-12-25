// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.lang.reflect.InvocationTargetException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.swim.SwimMember;
import org.pragmatica.swim.SwimObservation;
import org.pragmatica.swim.SwimProtocol;

import static org.pragmatica.aether.ember.ServingGateRig.elapsedMs;
import static org.pragmatica.lang.Option.option;


/// Test-only measurement of the heal after an all-core outage, in ms after the heal. Per voter: when its quorum report last became HELD, when it
/// dropped its last Dead verdict, and the time between the two, which is what the suspicion hold has to outlast. Per pair: every change of the
/// observer's view of the peer (the life it holds Dead, the SWIM state, incarnation and quorum label), sampled at the poll interval, and every
/// SWIM health edge as it is delivered, so a late clear shows the step that was late.
final class ClearingTimeline {
    private final List<AetherNode> cores;
    private final long healed;
    private final Map<NodeId, SwimProtocol> protocols;
    private final Queue<String> events = new ConcurrentLinkedQueue<>();
    private final Map<String, String> lastSeen = new HashMap<>();
    private final Map<NodeId, Long> quorumAt = new HashMap<>();
    private final Map<NodeId, Long> clearedAt = new HashMap<>();

    private ClearingTimeline(List<AetherNode> cores, long healed) {
        this.cores = cores;
        this.healed = healed;
        this.protocols = cores.stream()
                              .collect(Collectors.toMap(AetherNode::self, ClearingTimeline::protocolOf));
    }

    static ClearingTimeline clearingTimeline(List<AetherNode> cores, long healed) {
        var timeline = new ClearingTimeline(cores, healed);

        cores.forEach(timeline::listen);

        return timeline;
    }

    Set<NodeId> sampled(Set<NodeId> departed) {
        sample();

        return departed;
    }

    @Contract
    void sample() {
        cores.forEach(this::sampleCore);
    }

    String voters() {
        return cores.stream()
                    .map(AetherNode::self)
                    .map(this::voter)
                    .collect(Collectors.joining("; "));
    }

    String history() {
        return String.join("\n", events);
    }

    private String voter(NodeId id) {
        var quorum = quorumAt.getOrDefault(id, -1L);
        var cleared = clearedAt.getOrDefault(id, -1L);

        return id.id() + " quorum=" + quorum + " cleared=" + cleared + " after-quorum=" + (cleared - quorum);
    }

    @Contract
    private void listen(AetherNode core) {
        protocols.get(core.self())
                 .addObservationListener(observation -> observed(core.self(), observation));
    }

    @Contract
    private void observed(NodeId observer, SwimObservation observation) {
        event(elapsedMs(healed), observer.id() + " edge " + observation);
    }

    @Contract
    private void sampleCore(AetherNode core) {
        var at = elapsedMs(healed);
        var self = core.self();
        var protocol = protocols.get(self);
        var lives = core.membershipFsm().deadLives();
        var lost = StreamTripwireSupport.component(core, "quorumLossDetector", QuorumLossDetector.class).reportsQuorumLoss();

        if (changed(at, self.id() + " self", "report=" + (lost ? "LOST" : "not-lost") + " inc=" + protocol.selfIncarnation()) && !lost) {
            quorumAt.putIfAbsent(self, at);
        }
        if (lost) {
            quorumAt.remove(self);
        }
        cores.stream()
             .map(AetherNode::self)
             .filter(id -> !id.equals(self))
             .forEach(id -> changed(at, self.id() + "->" + id.id(), view(lives, protocol, id)));
        if (!lives.isEmpty()) {
            clearedAt.remove(self);
        } else {
            clearedAt.putIfAbsent(self, at);
        }
    }

    private boolean changed(long at, String key, String value) {
        if (value.equals(lastSeen.put(key, value))) {
            return false;
        }
        event(at, key + " " + value);

        return true;
    }

    @Contract
    private void event(long at, String what) {
        events.add(at + " " + what);
    }

    private static String view(Map<NodeId, Long> lives, SwimProtocol protocol, NodeId peer) {
        return option(lives.get(peer)).map(life -> "DEAD@" + life)
                                      .or("clear") + " swim=" + option(protocol.members().get(peer)).map(ClearingTimeline::describe)
                                                                                                   .or("absent");
    }

    private static String describe(SwimMember member) {
        return member.state() + "@" + member.incarnation() + " quorum=" + option(member.labels().get("quorum")).or("-");
    }

    /// The running protocol, which [CoreSwimHealthDetector] keeps private.
    @SuppressWarnings({"JBCT-EX-01", "unchecked"})
    private static SwimProtocol protocolOf(AetherNode core) {
        var detector = StreamTripwireSupport.component(core, "swimHealthDetector", CoreSwimHealthDetector.class);

        try {
            var accessor = CoreSwimHealthDetector.class.getDeclaredMethod("protocol");

            accessor.setAccessible(true);

            return ((Option<SwimProtocol>) accessor.invoke(detector)).unwrap();
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            throw new AssertionError("CoreSwimHealthDetector has no readable protocol (" + e + ")", e);
        }
    }
}
