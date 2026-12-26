// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.metrics.DrainCommandRegistry.Head;
import org.pragmatica.aether.metrics.DrainCommandRegistry.Requester;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// #2315: a pin records the identity (boot token, incarnation) the registry read when the projection made it. Every case drives the
/// registry boundary through [DrainCommandRegistry#projectExactly], the one writer of pins (#3980 D1).
class DrainCommandRegistryIdentityTest {
    private static final NodeId NODE = NodeId.nodeId("drained").unwrap();

    private final AtomicLong process = new AtomicLong(0);
    private final AtomicLong incarnation = new AtomicLong(0);
    private final DrainCommandRegistry registry = boundRegistry();

    private DrainCommandRegistry boundRegistry() {
        var created = DrainCommandRegistry.drainCommandRegistry();

        created.bindSubject(DrainSubject.drainSubject(_ -> incarnation.get()));
        return created;
    }

    private void project(NodeId node) {
        registry.projectExactly(Option.some(Head.head(node, Requester.OPERATOR, incarnation.get(), process.get())), 1L);
    }

    /// The pin records the boot token its head (the ledger entry's `processToken`) carries, and the incarnation of the head's life.
    @Test
    void pin_recordsTheBootTokenAndIncarnationItWasSetAt() {
        process.set(7);
        incarnation.set(3);
        project(NODE);

        var pin = registry.pinOf(NODE).unwrap();

        assertThat(pin.process()).isEqualTo(7L);
        assertThat(pin.incarnation()).isEqualTo(3L);
    }

    /// The pin's incarnation is the head's, never the subject's: an unbound registry (subject reads 0) still pins the head's life, and the head's token
    /// is the pin's token whatever the subject is.
    @Test
    void unboundRegistry_pinsTheHeadsIncarnationAndToken() {
        var unbound = DrainCommandRegistry.drainCommandRegistry();

        unbound.projectExactly(Option.some(Head.head(NODE, Requester.OPERATOR, 4L, 6L)), 1L);

        var pin = unbound.pinOf(NODE).unwrap();
        assertThat(pin.process()).as("the head's processToken").isEqualTo(6L);
        assertThat(pin.incarnation()).as("the pin is of the head's life, not the subject's").isEqualTo(4L);
    }

    /// #4761: the time of an order outlives its pin, is dropped on request only once no order stands, and a later order of the same id
    /// starts its own.
    @Test
    void orderedAt_outlivesThePin_andAReusedIdStartsWithoutIt() {
        project(NODE);
        registry.forgetOrder(NODE);
        assertThat(registry.orderedAt(NODE).isPresent()).as("an order still pinned stands").isTrue();

        var stamped = registry.orderedAt(NODE);

        registry.projectExactly(Option.none(), 1L);
        assertThat(registry.orderedAt(NODE)).as("kept, unchanged, after the pin is dropped").isEqualTo(stamped);
        assertThat(registry.orderedAt(NODE).isPresent()).isTrue();

        registry.forgetOrder(NODE);
        assertThat(registry.orderedAt(NODE).isPresent()).isFalse();

        incarnation.set(1);
        project(NODE);
        assertThat(registry.orderedAt(NODE).isPresent()).isTrue();
    }

    @Test
    void nullNode_isIgnored() {
        assertThat(registry.pinOf(null).isPresent()).isFalse();
        assertThat(registry.isDrainRequested(null)).isFalse();
    }
}
