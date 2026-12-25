// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.generation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.deployment.generation.BootstrapModuleTest.RecordingClusterNode;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DhtPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DhtPartitionOwnershipValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;


/// #4585: a failed core-partition ownership write is retried on a timer. A quiet cluster, a single node above all, delivers no
/// further membership or KV event that would re-drive it, and the node is not ready until the record is committed.
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BootstrapRetryTimerTest {
    private static final NodeId SELF = new NodeId("node-self");
    private static final long INCARNATION = 1L;
    private static final long RABIA_TERM = 1L;

    private final RecordingClusterNode cluster = new RecordingClusterNode();
    private final AtomicLong incarnation = new AtomicLong(INCARNATION);

    /// Real scheduler, no event after the failure: only the module's own timer can commit the record.
    @Test
    void singleNode_firstRewriteAfterTheIncarnationCommitFails_noFurtherEvent_recordIsStillCommitted() throws InterruptedException {
        var module = productionModule();

        incarnation.set(Epoch.NO_INCARNATION);
        module.onLeaderGained();
        assertThat(committedCoreIncarnation()).as("the provisional record is committed first").isEqualTo(Option.some(Epoch.NO_INCARNATION));

        incarnation.set(INCARNATION);
        cluster.failCoreWrites(1, new ConsensusError.ApplyTimeout(1L));
        module.onIncarnationCommitted();
        assertThat(committedCoreIncarnation()).as("the rewrite failed").isEqualTo(Option.some(Epoch.NO_INCARNATION));

        assertThat(rewrittenWithin(10_000L)).as("the core record is rewritten under the committed incarnation without any further event")
                                            .isTrue();
    }

    private boolean rewrittenWithin(long millis) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);

        while (System.nanoTime() < deadline) {
            if (committedCoreIncarnation().equals(Option.some(INCARNATION))) {
                return true;
            }
            Thread.sleep(20L);
        }

        return false;
    }

    private BootstrapModule productionModule() {
        return BootstrapModule.bootstrapModule(() -> true,
                                               this::generationEpoch,
                                               () -> Option.<Long>none(),
                                               HlcClock.hlcClock(new NodeId("test-self")),
                                               () -> Set.of(SELF),
                                               this::committedKv,
                                               () -> SELF,
                                               () -> new BootstrapModule.ClusterConfigBaseline(1, 1, 0),
                                               cluster);
    }

    private Epoch generationEpoch() {
        return Epoch.epoch(incarnation.get(), RABIA_TERM, 0L);
    }

    private Option<Long> committedCoreIncarnation() {
        return Option.option(committedKv().get(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID)))
                     .map(value -> ((DhtPartitionOwnershipValue) value).ownerEpoch().incarnation());
    }

    private Map<AetherKey, AetherValue> committedKv() {
        var kv = new HashMap<AetherKey, AetherValue>();

        cluster.committed.stream()
                         .flatMap(List::stream)
                         .forEach(command -> putInto(kv, command));

        return Map.copyOf(kv);
    }

    private static void putInto(Map<AetherKey, AetherValue> kv, KVCommand<AetherKey> command) {
        if (command instanceof KVCommand.Put<?, ?> put) {
            kv.put((AetherKey) put.key(), (AetherValue) put.value());
        }
    }
}
