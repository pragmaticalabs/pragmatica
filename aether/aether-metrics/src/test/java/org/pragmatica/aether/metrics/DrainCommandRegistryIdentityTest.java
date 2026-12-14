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

        created.bindSubject(DrainSubject.drainSubject(_ -> process.get(), _ -> incarnation.get()));
        return created;
    }

    private void project(NodeId node) {
        registry.projectExactly(Option.some(Head.head(node, Requester.OPERATOR, incarnation.get())), 1L);
    }

    /// The pin records the boot token the registry read when the drain was set. Nothing compares it (#3858 F1: the production token
    /// moves only from unknown to known), so this is the one place that pins it as identity data.
    @Test
    void pin_recordsTheBootTokenAndIncarnationItWasSetAt() {
        process.set(7);
        incarnation.set(3);
        project(NODE);

        var pin = registry.pinOf(NODE).unwrap();

        assertThat(pin.process()).isEqualTo(7L);
        assertThat(pin.incarnation()).isEqualTo(3L);
    }

    /// The boot window: before a subject is bound every pin carries process `0`, which nothing takes as evidence of another life.
    /// Kills `DrainSubject.unknown()` answering `1` for the process. The pin's incarnation is the head's, never the subject's.
    @Test
    void unboundRegistry_pinsProcessZero_andTheHeadsIncarnation() {
        var unbound = DrainCommandRegistry.drainCommandRegistry();

        unbound.projectExactly(Option.some(Head.head(NODE, Requester.OPERATOR, 4L)), 1L);

        var pin = unbound.pinOf(NODE).unwrap();
        assertThat(pin.process()).as("an unknown process is 0, never evidence").isZero();
        assertThat(pin.incarnation()).as("the pin is of the head's life, not the subject's").isEqualTo(4L);
    }

    @Test
    void nullNode_isIgnored() {
        assertThat(registry.pinOf(null).isPresent()).isFalse();
        assertThat(registry.isDrainRequested(null)).isFalse();
    }
}
