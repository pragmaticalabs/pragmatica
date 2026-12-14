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
import java.util.stream.Collectors;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;


/// Membership v2 (B5a) — leader-local mirror of the committed drain ledger's head: the nodes the leader commands to DRAIN.
///
/// Owned by the leader. The set of pinned targets is snapshotted by the ping dispatch path
/// (`ClusterSyncContext.broadcastPing`) and stamped as the GLOBAL `ClusterSyncPing.drainNodes` set
/// on the single uniform broadcast ping; each receiver self-checks `drainNodes.contains(self)`.
///
/// **One writer of pins (#3980 D1, INV-P').** The only operation that changes pins is [#projectExactly], which the drain ledger writer's
/// projection calls: the registry holds exactly the pin the ledger head names, and no other. The type offers no other pin mutator, so a
/// later caller cannot bypass the invariant; the one write path is what enforces it, and `DrainRegistrySingleWriterScanTest` pins the caller set.
///
/// **Drain identity (#2315).** An entry is a [DrainPin]: the drain's [DrainId], the boot token of the target process and the incarnation
/// of the ledger entry's life, read from the bound [DrainSubject] when the pin is made. A node holds at most one entry per [Requester]
/// (the operator's drain and the topology manager's drain of the same process are two entries with two ids); a projection keeps a
/// pin of the same life (its id and boot token stay) and replaces one of another life.
///
/// Thread-safe: every write holds the registry's monitor; the reads (the periodic ping tick via [`#isDrainRequested`] /
/// [`#drainTargets`]) take no lock and read a `ConcurrentHashMap`. Lock order: the caller's monitors (the topology manager's, the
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

    private final Map<Slot, DrainPin> pins = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicReference<DrainSubject> subject = new AtomicReference<>(DrainSubject.unknown());

    private DrainCommandRegistry() {}

    /// Default registry. Empty until the drain ledger writer projects a head.
    public static DrainCommandRegistry drainCommandRegistry() {
        return new DrainCommandRegistry();
    }

    /// Bind the identity facts the pins read. Before it is bound every pin carries process `0` (the boot window), which nothing takes as
    /// evidence.
    @Contract
    public void bindSubject(DrainSubject facts) {
        subject.set(facts);
    }

    /// The one pin a ledger head projects: the head's target, the requester its origin names, and the head's own life.
    public record Head(NodeId node, Requester requester, long incarnation) {
        public static Head head(NodeId node, Requester requester, long incarnation) {
            return new Head(node, requester, incarnation);
        }
    }

    /// Makes the registry hold EXACTLY the pins `head` names (#3980 D1, INV-P): the head's pin when there is one, and no other pin of any node, requester
    /// or slot. The pin is of the ENTRY's life `incarnation`, never the node's current one (G44 F4, G41.1: registry and ledger read the same (node, life)).
    /// The head's own live pin is kept (its id and boot token stay) when it is of that life, and one of another life, or a missing one, is replaced by a
    /// pin of it. The head's pin is made before any other is dropped, so the lock-free readers never see the head's target absent in between.
    /// The result is a function of the argument alone, so of two interleaved calls the last write wins whatever order they computed in. The one caller is
    /// the drain ledger writer's projection.
    @Contract
    public synchronized void projectExactly(Option<Head> head) {
        head.onPresent(this::pinHead);
        pins.keySet().removeIf(slot -> head.filter(pinned -> pinned.node()
                                                                   .equals(slot.node()))
                                           .isEmpty());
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

    /// Immutable snapshot of the current DRAIN target set.
    public Set<NodeId> drainTargets() {
        return pins.keySet()
                   .stream()
                   .map(Slot::node)
                   .collect(Collectors.toUnmodifiableSet());
    }

    private Option<DrainPin> firstPin(NodeId node) {
        return Option.from(Slot.slotsOf(node)
                               .stream()
                               .flatMap(slot -> Option.option(pins.get(slot)).stream())
                               .findFirst());
    }

    private void pinHead(Head head) {
        var kept = Slot.slot(head.node(), head.requester());

        pinDrainAt(kept, head.incarnation());
        Slot.slotsOf(head.node()).stream().filter(slot -> !slot.equals(kept)).forEach(pins::remove);
    }

    private DrainPin pinDrainAt(Slot slot, long incarnation) {
        return pins.compute(slot,
                            (key, held) -> heldAt(Option.option(held), key.node(), incarnation));
    }

    private DrainPin heldAt(Option<DrainPin> held, NodeId node, long incarnation) {
        return held.filter(pin -> pin.incarnation() == incarnation)
                   .or(() -> newPin(node, incarnation));
    }

    private DrainPin newPin(NodeId node, long incarnation) {
        return DrainPin.drainPin(DrainId.drainId(node, sequence.incrementAndGet()),
                                 subject.get().process().applyAsLong(node),
                                 incarnation);
    }
}
