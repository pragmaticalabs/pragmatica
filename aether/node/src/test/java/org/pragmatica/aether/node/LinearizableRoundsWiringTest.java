// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.regex.Pattern;

import org.pragmatica.aether.resource.entity.EntityLinearizableBarrier;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.CoalescedRounds;
import org.pragmatica.aether.stream.LinearizableBarrier;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// #4333: at most one linearizable round of an arc is in flight per node. The bound holds per [CoalescedRounds]
/// instance, so owner activation, stream reads and entity reads must all use the node's one instance. The first two
/// tests pin that on the assembly source; the others show what sharing the instance does.
@Timeout(60)
class LinearizableRoundsWiringTest {
    private static final TimeSpan LONG = timeSpan(30).seconds();
    private static final String ARC = "orders";

    private final BlockingQueue<Promise<List<Object>>> submitted = new LinkedBlockingQueue<>();
    private final CoalescedRounds rounds = CoalescedRounds.coalescedRounds(this::submit, LONG);
    private final LinearizableBarrier activation = LinearizableBarrier.noOpRound(rounds);
    private final LinearizableBarrier streamReads = LinearizableBarrier.noOpRound(rounds);
    private final EntityLinearizableBarrier entityReads = EntityLinearizableBarrier.noOpRound(rounds);

    @Test
    void assembly_createsOneInstanceOfTheRounds_perNode() {
        assertThat(AssemblySource.stripped()).as("a second instance gives one arc two rounds in flight")
                                             .containsOnlyOnce("CoalescedRounds.coalescedRounds(");
    }

    @Test
    void assembly_buildsEveryBarrier_overTheNodesRounds() {
        var source = AssemblySource.stripped();

        assertThat(occurrences(source, "Barrier.noOpRound(")).as("owner activation, stream reads, entity reads")
                                                             .isEqualTo(3);
        assertThat(occurrences(source, "Barrier.noOpRound(linearizableRounds)")).as("barriers over the node's one instance")
                                                                                .isEqualTo(3);
    }

    @Test
    void barriersOfOneArc_shareTheRoundAfterTheOneInFlight() throws InterruptedException {
        var activating = activation.awaitRound(ARC, 0);
        var inFlight = nextSubmitted();
        var streamRead = streamReads.awaitRound(ARC, 0);
        var entityRead = entityReads.awaitRound(ARC, 0);

        assertThat(submitted).as("rounds submitted beside the one in flight").isEmpty();
        inFlight.succeed(List.of());
        succeeds(activating);
        var shared = nextSubmitted();

        assertThat(List.of(streamRead, entityRead)).as("the reads need the later round").noneMatch(Promise::isResolved);
        shared.succeed(List.of());
        succeeds(streamRead);
        succeeds(entityRead);
        assertThat(submitted).as("one round served both reads").isEmpty();
    }

    @Test
    void barriersOfDifferentArcs_doNotShareARound() {
        activation.awaitRound(ARC, 0);
        streamReads.awaitRound(ARC, 1);
        entityReads.awaitRound("accounts", 0);

        assertThat(submitted).as("one round in flight per arc").hasSize(3);
    }

    private Promise<List<Object>> submit(List<KVCommand<AetherKey>> commands) {
        var round = Promise.<List<Object>> promise();

        submitted.add(round);

        return round;
    }

    private Promise<List<Object>> nextSubmitted() throws InterruptedException {
        var round = submitted.poll(30, SECONDS);

        assertThat(round).as("a round must be submitted").isNotNull();

        return round;
    }

    private static void succeeds(Promise<Unit> round) {
        round.await(LONG)
             .onFailure(cause -> fail("the round must succeed: " + cause.message()));
    }

    private static int occurrences(String source, String text) {
        return source.split(Pattern.quote(text), -1).length - 1;
    }
}
