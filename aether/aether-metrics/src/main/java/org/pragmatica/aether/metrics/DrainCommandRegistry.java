// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;


/// Membership v2 (B5a) — leader-local mirror of the committed drain ledger's head: the nodes the leader commands to DRAIN.
///
/// Owned by the leader. The pinned targets are read by the ping dispatch path (`ClusterSyncContext.broadcastPing`) as ONE [DrainPins] value
/// (node -> boot token, and the leadership term it was projected in) and stamped as the GLOBAL `ClusterSyncPing.drainNodes` map on the single
/// uniform broadcast ping; each receiver acts only on an entry that names itself with its own boot token.
///
/// **One writer of pins (#3980 D1, INV-P').** The only operation that changes pins is [#projectExactly], which the drain ledger writer's
/// projection calls: the registry holds exactly the pin the ledger head names, and no other. The type offers no other pin mutator, so a
/// later caller cannot bypass the invariant; the one write path is what enforces it, and `DrainRegistrySingleWriterScanTest` pins the caller set.
///
/// **Drain identity (#2315).** An entry is a [DrainPin]: the drain's [DrainId], the boot token of the target process and the incarnation
/// of the ledger entry's life; the token is the ledger entry's `processToken` carried by the [Head], never a reading of the projecting node's
/// own boot-token memory (#3980 D1 round 3b, I1': one token source). A node holds at most one entry per [Requester]
/// (the operator's drain and the topology manager's drain of the same process are two entries with two ids); a projection keeps a
/// pin of the same life and token (its id stays) and replaces one of another life or token.
///
/// **One published value (#3980 D1 round 3, I2).** The pins are an immutable value ([Published]) replaced by ONE atomic swap in [#projectExactly]; there
/// is no mutable collection behind any reader, so a reader holds the pins of one head or of the next, never a mix of two. Thread-safe: every write holds
/// the registry's monitor; the reads (the periodic ping tick via [`#isDrainRequested`] / [`#pins`]) take no lock and take the value once. Lock order: the caller's monitors (the topology manager's, the
/// membership FSM's per-member guard) come first, then this one, then the bound [DrainSubject]'s reads (a per-member monitor of the
/// FSM, a leaf). Nothing here calls out except those reads.
public final class DrainCommandRegistry {
    /// Who asked for a drain. One entry per node and requester: an entry of one requester never joins another's.
    public enum Requester {
        OPERATOR,
        MANAGER
    }

    private record Slot(NodeId node, Requester requester) {
        static Slot slot(NodeId node, Requester requester) {
            return new Slot(node, requester);
        }

        static List<Slot> slotsOf(NodeId node) {
            return List.of(slot(node, Requester.OPERATOR), slot(node, Requester.MANAGER));
        }
    }

    /// The registry's one published value: the pin of the head (at most one slot) and the leadership term it was projected in.
    private record Published(long term, Map<Slot, DrainPin> pins) {
        static final Published EMPTY = new Published(DrainPins.NO_TERM, Map.of());

        DrainPins view() {
            return DrainPins.drainPins(term,
                                       pins.entrySet()
                                           .stream()
                                           .collect(Collectors.toUnmodifiableMap(entry -> entry.getKey()
                                                                                               .node(),
                                                                                 entry -> entry.getValue()
                                                                                               .process(),
                                                                                 (first, _) -> first)));
        }
    }

    private final AtomicReference<Published> published = new AtomicReference<>(Published.EMPTY);
    private final AtomicLong sequence = new AtomicLong();
    private final Map<NodeId, Long> commandedAt = new ConcurrentHashMap<>();
    /// The nodes whose time in [#commandedAt] is already the one of their acknowledgement.
    private final Set<NodeId> acknowledged = ConcurrentHashMap.newKeySet();
    private final LongSupplier nanoClock;
    /// The latest tenure the command times are of; read and written under this object's monitor.
    private long timedTenure = DrainPins.NO_TERM;

    private final AtomicReference<LongSupplier> leadershipTerm = new AtomicReference<>(() -> DrainPins.NO_TERM);

    private final AtomicReference<DrainSubject> subject = new AtomicReference<>(DrainSubject.unknown());

    private DrainCommandRegistry(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    /// Default registry. Empty until the drain ledger writer projects a head.
    public static DrainCommandRegistry drainCommandRegistry() {
        return drainCommandRegistry(System::nanoTime);
    }

    /// `nanoClock` is monotonic (nanoseconds) and times the commands: a wall-clock step could release a machine whose drain still runs.
    public static DrainCommandRegistry drainCommandRegistry(LongSupplier nanoClock) {
        return new DrainCommandRegistry(nanoClock);
    }

    /// Bind the identity facts the registry reads (the incarnation high-water mark). Before it is bound they read `0`, which nothing takes as evidence.
    @Contract
    public void bindSubject(DrainSubject facts) {
        subject.set(facts);
    }

    /// Bind the source of this node's CURRENT leadership term (the drain ledger writer's tenure): the term a ping compares a published value's own term with.
    /// Unbound it reads [DrainPins#NO_TERM], which is never current, so nothing is shipped.
    @Contract
    public void bindTerm(LongSupplier term) {
        leadershipTerm.set(term);
    }

    /// This node's current leadership term; [DrainPins#NO_TERM] outside one.
    public long currentTerm() {
        return leadershipTerm.get()
                             .getAsLong();
    }

    /// The one pin a ledger head projects: the head's target, the requester its origin names, the head's own life and the boot token of the process the
    /// entry is bound to (the entry's `processToken`; ACCEPT refuses token 0, so a ledger head's is never 0).
    public record Head(NodeId node, Requester requester, long incarnation, long processToken) {
        public static Head head(NodeId node, Requester requester, long incarnation, long processToken) {
            return new Head(node, requester, incarnation, processToken);
        }
    }

    /// Makes the registry hold EXACTLY the pins `head` names (#3980 D1, INV-P): the head's pin when there is one, and no other pin of any node, requester
    /// or slot. The pin is of the ENTRY's life `incarnation`, never the node's current one (G44 F4, G41.1: registry and ledger read the same (node, life)).
    /// The head's own live pin is kept (its id stays) when it is of that life AND of that process token, and one of another life or token, or a missing one,
    /// is replaced by a pin of the head: a pin never keeps a token the entry does not carry (I1'). The next value is computed whole and published by ONE swap (I2), so a reader never sees the old head and the new together.
    /// `term` is the leadership term this node projected in (the writer's tenure; [DrainPins#NO_TERM] outside one): the value records it, and a
    /// ping ships the pins only while it is the current term (I3).
    /// The result is a function of the arguments alone, so of two interleaved calls the last write wins whatever order they computed in. The one caller is
    /// the drain ledger writer's projection.
    /// A tenure starts with no pin and no command time (am9): another leader may have commanded a new drain of the same life and process since, so what
    /// an earlier tenure held says nothing about the drain that runs.
    @Contract
    public synchronized void projectExactly(Option<Head> head, long term) {
        var last = published.get();
        var held = term > last.term()
                   ? Map.<Slot, DrainPin> of()
                   : last.pins();

        startTenure(term);
        published.set(new Published(term,
                                    head.map(pinned -> pinOfHead(held, pinned)).or(Map.<Slot, DrainPin> of())));
    }

    /// The life of `node` a drain requested now is for: the incarnation the pin of that drain would record, read from the same [DrainSubject], so the
    /// ledger entry and the registry pin of one drain carry the same life (G41.1). 0 is unknown.
    public long incarnationOf(NodeId node) {
        return subject.get()
                      .incarnation()
                      .applyAsLong(node);
    }

    /// The pin of `node`'s current entry, if any; the operator's when both requesters hold one.
    public Option<DrainPin> pinOf(NodeId node) {
        return Option.option(node).flatMap(this::firstPin);
    }

    /// Whether `node` is currently a DRAIN target. Read by the ping dispatch path.
    public boolean isDrainRequested(NodeId node) {
        return pinOf(node).isPresent();
    }

    /// The pins as ONE immutable value: the node -> boot token map and the term it was projected in. One read of the registry, so the map never mixes two heads.
    public DrainPins pins() {
        return published.get()
                        .view();
    }

    /// Immutable snapshot of the current DRAIN target set (the nodes of [#pins]).
    public Set<NodeId> drainTargets() {
        return pins().tokens()
                   .keySet();
    }

    private Option<DrainPin> firstPin(NodeId node) {
        var held = published.get().pins();

        return Option.from(Slot.slotsOf(node)
                               .stream()
                               .flatMap(slot -> Option.option(held.get(slot)).stream())
                               .findFirst());
    }

    private Map<Slot, DrainPin> pinOfHead(Map<Slot, DrainPin> held, Head head) {
        var slot = Slot.slot(head.node(), head.requester());

        return Map.of(slot,
                      Option.option(held.get(slot))
                            .filter(pin -> pin.incarnation() == head.incarnation() && pin.process() == head.processToken())
                            .or(() -> newPin(head)));
    }

    /// Whether this process last began to command a drain of `node` less than `bound` ago, counted from the node's acknowledgement once there is one. The time is kept after the pin is dropped,
    /// which happens as soon as membership holds the node Dead, while its drain may still be running (#4761).
    public boolean commandedWithin(NodeId node, TimeSpan bound) {
        return Option.option(commandedAt.get(node))
                     .filter(since -> nanoClock.getAsLong() - since < bound.nanos())
                     .isPresent();
    }

    /// Counts the time of a commanded drain from now on, once: the node has acknowledged the command (#4457). The queue counts its wait from that same
    /// acknowledgement, so a deletion counted from the command alone could come before the queue's wait has ended. A repeated acknowledgement moves nothing.
    @Contract
    public synchronized void commandAcknowledged(NodeId node) {
        if (commandedAt.containsKey(node) && acknowledged.add(node)) {
            commandedAt.put(node, nanoClock.getAsLong());
        }
    }

    /// Takes now as the time of a command this process did not see. A time already held in this tenure stands, so a repeated call moves nothing. It may
    /// come before the tenure's first projection, so it starts the tenure's times itself. A leader whose tenure has not begun yet holds only times of
    /// earlier ones: now replaces them.
    @Contract
    public void commandedUnseen(NodeId node) {
        timeUnseen(node, currentTerm());
    }

    @Contract
    private synchronized void timeUnseen(NodeId node, long term) {
        startTenure(term);
        if (term == DrainPins.NO_TERM) {
            commandedAt.put(node, nanoClock.getAsLong());
        } else {
            commandedAt.putIfAbsent(node, nanoClock.getAsLong());
        }
    }

    /// Drops the times of an earlier tenure, once. Terms increase, so a late call of an ended tenure drops nothing.
    @Contract
    private void startTenure(long term) {
        if (term > timedTenure) {
            timedTenure = term;
            commandedAt.clear();
            acknowledged.clear();
        }
    }

    /// Drops the remembered time. An order still pinned stands, so its time stays.
    @Contract
    public synchronized void forgetOrder(NodeId node) {
        if (!isDrainRequested(node)) {
            commandedAt.remove(node);
            acknowledged.remove(node);
        }
    }

    private DrainPin newPin(Head head) {
        commandedAt.put(head.node(), nanoClock.getAsLong());
        acknowledged.remove(head.node());

        return DrainPin.drainPin(DrainId.drainId(head.node(), sequence.incrementAndGet()),
                                 head.processToken(),
                                 head.incarnation());
    }
}
