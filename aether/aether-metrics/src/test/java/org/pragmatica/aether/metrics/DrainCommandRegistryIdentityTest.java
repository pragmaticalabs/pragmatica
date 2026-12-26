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
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #2315: a pin records the identity (boot token, incarnation) the registry read when the projection made it. Every case drives the
/// registry boundary through [DrainCommandRegistry#projectExactly], the one writer of pins (#3980 D1).
class DrainCommandRegistryIdentityTest {
    private static final NodeId NODE = NodeId.nodeId("drained").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("other").unwrap();

    private static final TimeSpan BOUND = timeSpan(40).seconds();

    private final AtomicLong nanos = new AtomicLong();
    private final AtomicLong process = new AtomicLong(0);
    private final AtomicLong incarnation = new AtomicLong(0);
    private final DrainCommandRegistry registry = boundRegistry();

    private DrainCommandRegistry boundRegistry() {
        var created = DrainCommandRegistry.drainCommandRegistry(nanos::get);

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
    void theCommandTime_outlivesThePin_andAReusedIdStartsWithoutIt() {
        project(NODE);
        nanos.addAndGet(BOUND.nanos() - 1);
        registry.forgetOrder(NODE);
        assertThat(registry.commandedWithin(NODE, BOUND)).as("an order still pinned stands").isTrue();

        registry.projectExactly(Option.none(), 1L);
        assertThat(registry.commandedWithin(NODE, BOUND)).as("kept after the pin is dropped").isTrue();
        nanos.incrementAndGet();
        assertThat(registry.commandedWithin(NODE, BOUND)).as("unchanged: the bound ends counted from the command").isFalse();
        nanos.decrementAndGet();

        registry.forgetOrder(NODE);
        assertThat(registry.commandedWithin(NODE, BOUND)).isFalse();

        incarnation.set(1);
        project(NODE);
        assertThat(registry.commandedWithin(NODE, BOUND)).isTrue();
    }

    /// am9: this node leads, commands the drain, loses the lead; the drain ends and is ordered again under another leader; this node leads again
    /// and commands it. Its first command is long past, the drain that runs is not.
    @Test
    void aDrainCommandedAgainInALaterTenure_runsFromThatCommand_notFromTheOneOfTheEarlierTenure() {
        project(NODE);
        var earlier = registry.pinOf(NODE).unwrap();

        nanos.addAndGet(BOUND.nanos());
        projectIn(2L);

        assertThat(registry.commandedWithin(NODE, BOUND)).as("counted from the command of this tenure").isTrue();
        assertThat(registry.pinOf(NODE).unwrap().id()).as("a new command is a new pin").isNotEqualTo(earlier.id());
        nanos.addAndGet(BOUND.nanos() - 1);
        projectIn(2L);
        nanos.incrementAndGet();
        assertThat(registry.commandedWithin(NODE, BOUND)).as("a repeated projection of one tenure moves nothing").isFalse();
    }

    /// The time of a drain that is over in the new tenure goes too: first sight then takes a new one.
    @Test
    void aNewTenure_startsWithoutTheTimesOfTheEarlierOne() {
        project(NODE);
        nanos.addAndGet(BOUND.nanos());
        registry.projectExactly(Option.none(), 2L);
        registry.bindTerm(() -> 2L);
        registry.commandedUnseen(NODE);

        assertThat(registry.commandedWithin(NODE, BOUND)).isTrue();
    }

    /// The first projection of a tenure starts its times, so a later first sight of another node does not start them again and take this command's time away.
    @Test
    void aFirstSightOfAnotherNode_keepsTheTimeOfADrainCommandedInTheSameTenure() {
        registry.bindTerm(() -> 2L);
        projectIn(2L);
        registry.commandedUnseen(OTHER);

        assertThat(registry.commandedWithin(NODE, BOUND)).isTrue();
    }

    /// First sight may come before the first projection of its tenure, which must not take the time away again.
    @Test
    void aFirstSightBeforeTheFirstProjectionOfItsTenure_stands() {
        project(NODE);
        nanos.addAndGet(BOUND.nanos());
        registry.bindTerm(() -> 2L);
        registry.commandedUnseen(NODE);
        registry.projectExactly(Option.none(), 2L);

        assertThat(registry.commandedWithin(NODE, BOUND)).isTrue();
    }

    /// The replacement's tick asks for leadership alone, so a leader that is back may take first sight before its tenure begins.
    @Test
    void aFirstSightBeforeTheTenureBegins_isNotTheTimeOfAnEarlierTenure() {
        project(NODE);
        registry.projectExactly(Option.none(), 1L);
        nanos.addAndGet(BOUND.nanos());
        registry.bindTerm(() -> DrainPins.NO_TERM);
        registry.commandedUnseen(NODE);

        assertThat(registry.commandedWithin(NODE, BOUND)).isTrue();
    }

    private void projectIn(long term) {
        registry.projectExactly(Option.some(Head.head(NODE, Requester.OPERATOR, incarnation.get(), process.get())), term);
    }

    @Test
    void nullNode_isIgnored() {
        assertThat(registry.pinOf(null).isPresent()).isFalse();
        assertThat(registry.isDrainRequested(null)).isFalse();
    }
}
