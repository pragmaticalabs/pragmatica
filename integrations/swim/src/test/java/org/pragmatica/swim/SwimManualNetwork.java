/*
 *  Copyright (c) 2020-2026 Sergiy Yevtushenko.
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.stream.Collectors;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.swim.SwimClockStepTest.ManualTime;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimSelfIsolationLatchAtomicityTest.SilentListener;
import org.pragmatica.swim.SwimStopLifetimeTest.FakeFuture;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.swim.SwimConfig.swimConfig;

/// Several real [SwimProtocol]s on one in-memory wire and one clock, both driven by the test thread: time passes, timers
/// fire and datagrams arrive only inside [#run] and [#deliver]. A datagram to an address without a node is lost.
public final class SwimManualNetwork {
    public static final long PERIOD_MS = 1_000;
    private static final long STEP_MS = 50;

    private final ManualTime time = new ManualTime();
    private final List<Timer> timers = new CopyOnWriteArrayList<>();
    private final Queue<Datagram> wire = new ConcurrentLinkedQueue<>();
    private final Map<InetSocketAddress, SwimProtocol> nodes = new ConcurrentHashMap<>();
    private final Set<Set<InetSocketAddress>> cuts = ConcurrentHashMap.newKeySet();
    private final Set<Set<InetSocketAddress>> closed = ConcurrentHashMap.newKeySet();
    private final Set<InetSocketAddress> hung = ConcurrentHashMap.newKeySet();
    private final Set<InetSocketAddress> silenced = ConcurrentHashMap.newKeySet();

    private final Map<InetSocketAddress, NodeId> responders = new ConcurrentHashMap<>();

    private final Map<InetSocketAddress, NodeId> names = new ConcurrentHashMap<>();
    private final Queue<Told> told = new ConcurrentLinkedQueue<>();
    private final Set<Claim> claimsHeard = ConcurrentHashMap.newKeySet();
    private final List<Event> history = new CopyOnWriteArrayList<>();
    private long passedMs;

    /// What one node told another about `subject`, whatever message carried it.
    private record Claim(NodeId speaker, NodeId listener, NodeId subject, MemberState state, long incarnation, Option<NodeId> accuser) {}

    private record Told(InetSocketAddress speaker, MembershipUpdate update) {}

    private record View(NodeId observer, NodeId peer) {}

    private record Event(long atMs, NodeId subject, String text) {}

    private record Timer(Runnable wrapper, long dueNanos, Option<TimeSpan> period, FakeFuture future) {}

    private record Datagram(InetSocketAddress from, InetSocketAddress to, SwimMessage message) {}

    public static InetSocketAddress addressOf(int port) {
        return new InetSocketAddress("127.0.0.1", port);
    }

    /// A started node that announced itself at `incarnation` and knows `peers` (id to port) as seeds. Its transport view
    /// calls a peer connected while the link to it is neither cut nor closed. Its first tick comes `phaseMs` after one period, in place of
    /// the random startup offset, so a run repeats exactly.
    public SwimProtocol node(NodeId id, int port, long incarnation, long suspectMs, long phaseMs, Map<NodeId, Integer> peers) {
        var self = addressOf(port);
        var config = swimConfig(timeSpan(PERIOD_MS).millis(),
                                timeSpan(PERIOD_MS * 4 / 5).millis(),
                                3,
                                timeSpan(suspectMs).millis(),
                                8,
                                timeSpan(PERIOD_MS).millis(),
                                "c",
                                0,
                                timeSpan(0).millis());
        var protocol = SwimTestProtocols.swimProtocolOnTimeSource(config,
                                                                  new WireTransport(self),
                                                                  new SilentListener(),
                                                                  id,
                                                                  self,
                                                                  peer -> isConnected(self, addressOf(peers.getOrDefault(peer, 0))),
                                                                  () -> OwnerLifetime.ownerLifetime((wrapper, delay, period) -> enqueue(wrapper,
                                                                                                                       firstDelay(delay, period, phaseMs),
                                                                                                                       period)),
                                                                  time)
                                        .unwrap();

        nodes.put(self, protocol);
        names.put(self, id);
        protocol.announceJoin(NodeInfo.nodeInfo(id,
                                                NodeAddress.nodeAddress("127.0.0.1", port).unwrap(),
                                                Map.of(NodeInfo.LABEL_ROLE, "core")),
                              "c",
                              incarnation,
                              1000L + port,
                              List.of());
        peers.forEach((peer, peerPort) -> protocol.addSeedMember(peer, addressOf(peerPort)));
        protocol.start().unwrap();

        return protocol;
    }

    public void cut(int portA, int portB) {
        cuts.add(Set.of(addressOf(portA), addressOf(portB)));
    }

    /// The transport link between the two is down, while their datagrams still arrive.
    public void closeLink(int portA, int portB) {
        closed.add(Set.of(addressOf(portA), addressOf(portB)));
    }

    public void openLink(int portA, int portB) {
        closed.remove(Set.of(addressOf(portA), addressOf(portB)));
    }

    /// The node at `port` no longer receives anything, while every link to it stays connected.
    public void hang(int port) {
        hung.add(addressOf(port));
    }

    /// Ends [#hang].
    public void resume(int port) {
        hung.remove(addressOf(port));
    }

    /// No protocol runs at `port`: whoever pings it gets an ack of `id` without gossip, until [#hang].
    public void answerPings(NodeId id, int port) {
        responders.put(addressOf(port), id);
        names.put(addressOf(port), id);
    }

    /// Nothing from or to the node at `port` arrives any more, while every link to it stays connected.
    public void silence(int port) {
        silenced.add(addressOf(port));
    }

    public void healAll() {
        cuts.clear();
    }

    /// The transport of `observer` reports its link to `peer` as lost.
    public static void reportLinkLost(SwimProtocol observer, NodeId peer) {
        observer.recordTransportHint(peer,
                                     new TransportObservation.PeerUnreachable(peer,
                                                                              Causes.cause("link lost"),
                                                                              TransportObservation.HintOrigin.LINK_LOST));
    }

    /// `observer` missed the pongs of `peer` over a link that is still connected.
    public static void reportUnresponsive(SwimProtocol observer, NodeId peer) {
        observer.recordTransportHint(peer,
                                     new TransportObservation.PeerUnreachable(peer,
                                                                              Causes.cause("missed pongs"),
                                                                              TransportObservation.HintOrigin.PEER_UNRESPONSIVE));
    }

    /// The transport of `observer` reconnected to `peer`: the retraction and the re-seed production performs then.
    public static void reportReconnected(SwimProtocol observer, NodeId peer, int port) {
        observer.recordTransportHint(peer, new TransportObservation.PeerReachable(peer));
        observer.addSeedMember(peer, addressOf(port));
    }

    /// Lets `millis` pass in small steps; after each step the due timers fire and the wire is emptied.
    public void run(long millis) {
        for (long passed = 0; passed < millis; passed += STEP_MS) {
            time.pass(STEP_MS);
            passedMs += STEP_MS;
            timers.stream()
                  .filter(timer -> timer.dueNanos() <= time.nanoTime())
                  .forEach(this::fire);
            deliver();
        }
    }

    /// Delivers every datagram on the wire, the answers included, without letting time pass.
    public void deliver() {
        for (var next = wire.poll(); next != null; next = wire.poll()) {
            deliver(next);
        }
    }

    public long passedMs() {
        return passedMs;
    }

    /// Since `sinceMs`: each claim about `subject` at its first arrival per pair of nodes, and each change of what a node
    /// holds about it, with the message or timer that caused the change.
    public String historyOf(NodeId subject, long sinceMs) {
        return history.stream()
                      .filter(event -> event.atMs() >= sinceMs && event.subject().equals(subject))
                      .map(event -> "+" + (event.atMs() - sinceMs) + " " + event.text())
                      .collect(Collectors.joining("\n"));
    }

    /// Every update about `subject` the node at `port` has sent, whether or not anybody received it.
    public List<MembershipUpdate> toldBy(int port, NodeId subject) {
        return told.stream()
                   .filter(claim -> claim.speaker().equals(addressOf(port)))
                   .map(Told::update)
                   .filter(update -> update.nodeId().equals(subject))
                   .toList();
    }

    /// What `observer` holds about `peer`: the state name, or `ABSENT`.
    public static String stateOf(SwimProtocol observer, NodeId peer) {
        return Option.option(observer.members().get(peer))
                     .map(SwimMember::state)
                     .map(MemberState::name)
                     .or("ABSENT");
    }

    private void fire(Timer timer) {
        timers.remove(timer);

        if (timer.future().isCancelled()) {
            return;
        }

        timer.period()
             .onPresent(period -> timers.add(new Timer(timer.wrapper(),
                                                       timer.dueNanos() + period.nanos(),
                                                       timer.period(),
                                                       timer.future())));
        noteChanges("its own timer", timer.wrapper());
    }

    private void deliver(Datagram datagram) {
        if (!isLinked(datagram.from(), datagram.to()) || hung.contains(datagram.to()) || isSilenced(datagram)) {
            return;
        }

        Option.option(nodes.get(datagram.to()))
              .onPresent(node -> handOver(node, datagram));
        Option.option(responders.get(datagram.to()))
              .onPresent(id -> answer(id, datagram));
    }

    private void answer(NodeId id, Datagram datagram) {
        if (datagram.message() instanceof SwimMessage.Ping ping) {
            wire.add(new Datagram(datagram.to(), datagram.from(), SwimMessage.Ack.ack(id, ping.sequence(), List.of())));
        }
    }

    private boolean isSilenced(Datagram datagram) {
        return silenced.contains(datagram.from()) || silenced.contains(datagram.to());
    }

    private void handOver(SwimProtocol node, Datagram datagram) {
        var kind = datagram.message()
                           .getClass()
                           .getSimpleName();

        claimsOf(datagram.message()).forEach(update -> noteClaim(datagram, kind, update));
        noteChanges(kind + " from " + names.get(datagram.from()).id(), () -> node.onMessage(datagram.from(), datagram.message()));
    }

    private static List<MembershipUpdate> claimsOf(SwimMessage message) {
        return switch (message) {
            case SwimMessage.Ping ping -> ping.piggyback();
            case SwimMessage.Ack ack -> ack.piggyback();
            default -> List.of();
        };
    }

    private void noteClaim(Datagram datagram, String kind, MembershipUpdate update) {
        var claim = new Claim(names.get(datagram.from()), names.get(datagram.to()), update.nodeId(), update.state(), update.incarnation(), update.accuser());

        if (claimsHeard.add(claim)) {
            history.add(new Event(passedMs,
                                  claim.subject(),
                                  claim.speaker().id() + " tells " + claim.listener().id() + " " + claim.state() + "@" + claim.incarnation() + accusedBy(claim) + " (" + kind + ")"));
        }
    }

    private static String accusedBy(Claim claim) {
        return claim.accuser().map(accuser -> " accused by " + accuser.id()).or("");
    }

    private void noteChanges(String trigger, Runnable step) {
        var before = views();

        step.run();
        views().forEach((view, held) -> noteChange(view, before.getOrDefault(view, "ABSENT"), held, trigger));
    }

    private void noteChange(View view, String before, String held, String trigger) {
        if (!before.equals(held)) {
            history.add(new Event(passedMs, view.peer(), view.observer().id() + " holds " + before + " -> " + held + " on " + trigger));
        }
    }

    private Map<View, String> views() {
        var views = new HashMap<View, String>();

        nodes.forEach((address, node) -> node.members()
                                             .forEach((peer, member) -> views.put(new View(names.get(address), peer),
                                                                                  member.state() + "@" + member.incarnation())));

        return views;
    }

    private boolean isConnected(InetSocketAddress from, InetSocketAddress to) {
        return isLinked(from, to) && !closed.contains(Set.of(from, to));
    }

    private boolean isLinked(InetSocketAddress from, InetSocketAddress to) {
        return from.equals(to) || !cuts.contains(Set.of(from, to));
    }

    /// The probe tick is the protocol's only periodic timer.
    private static TimeSpan firstDelay(TimeSpan delay, Option<TimeSpan> period, long phaseMs) {
        return period.map(length -> timeSpan(length.millis() + phaseMs).millis())
                     .or(delay);
    }

    private ScheduledFuture<?> enqueue(Runnable wrapper, TimeSpan initialDelay, Option<TimeSpan> period) {
        var future = new FakeFuture();

        timers.add(new Timer(wrapper, time.nanoTime() + initialDelay.nanos(), period, future));

        return future;
    }

    private final class WireTransport implements SwimTransport {
        private final InetSocketAddress self;

        private WireTransport(InetSocketAddress self) {
            this.self = self;
        }

        @Override
        public Promise<Unit> send(InetSocketAddress target, SwimMessage message) {
            claimsOf(message).forEach(update -> told.add(new Told(self, update)));
            wire.add(new Datagram(self, target, message));

            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> start(int port, SwimMessageHandler handler) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(Unit.unit());
        }
    }
}
