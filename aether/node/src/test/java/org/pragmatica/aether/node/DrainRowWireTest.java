// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RuntimeKey;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.aether.worker.metadata.WorkerMetadataIndex;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Cause;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// The drain ledger's key (#3413 P4, C5a): `DrainLedgerKey` is the ONE ledger key of the cluster. It crosses consensus, so it is pinned at its
/// tag and round-trips; it is runtime state (never in a backup), kept off the worker replica, and given no scope by the worker projection.
/// The per-target `DrainCommandKey` is retired: its tag 2962 stays pinned to its old name and is never reused.
class DrainRowWireTest {
    private static final String KEY = "org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey";
    private static final String RETIRED_KEY = "org.pragmatica.aether.slice.kvstore.AetherKey.DrainCommandKey";
    private static final DrainLedgerKey LEDGER = DrainLedgerKey.INSTANCE;

    @Test
    void theKey_hasItsAssignedSystemTag_andIsRegisteredInTheNodeCodec() {
        assertThat(SystemTags.tagFor(KEY)).isEqualTo(2971);

        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));
        assertThat(tagsByName).containsEntry(KEY, 2971);
    }

    @Test
    void theRetiredPerTargetKeyTag_staysPinnedToItsOldName_andNothingLiveWearsIt() {
        assertThat(SystemTags.tagFor(RETIRED_KEY)).as("2962 stays pinned to the retired name, so it is never reused").isEqualTo(2962);
        assertThat(SystemTags.TAGS.entrySet()
                                  .stream()
                                  .filter(entry -> entry.getValue() == 2962)
                                  .map(Map.Entry::getKey))
            .as("the only name at 2962").containsExactly(RETIRED_KEY);

        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));
        assertThat(tagsByName.values()).as("no registered codec carries the retired tag").doesNotContain(2962);
    }

    @Test
    void theKey_roundTripsThroughTheNodeCodec() {
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var first = Unpooled.buffer();

        codec.write(first, new KVCommand.Remove<AetherKey>(LEDGER));
        var encoded = ByteBufUtil.getBytes(first);
        KVCommand.Remove<?> decoded = codec.read(first);
        var second = Unpooled.buffer();

        codec.write(second, decoded);

        assertThat(decoded.key()).isEqualTo(LEDGER);
        assertThat(ByteBufUtil.getBytes(second)).isEqualTo(encoded);
        assertThat(first.readableBytes()).as("bytes left after decoding").isZero();
    }

    @Test
    void theKey_parsesFromItsOwnString_andRefusesAnyOther() {
        assertThat(LEDGER.asString()).as("the string is in every mirror: it is a wire fact").isEqualTo("drain-ledger/current");
        assertThat(DrainLedgerKey.drainLedgerKey(LEDGER.asString()).unwrap()).isSameAs(LEDGER);
        assertThat(DrainLedgerKey.drainLedgerKey("drain-ledger/other").isFailure()).isTrue();
        assertThat(DrainLedgerKey.drainLedgerKey("drain-command/core-3").isFailure()).isTrue();
        assertThat(DrainLedgerKey.drainLedgerKey("drain-ledger/").isFailure()).isTrue();
    }

    @Test
    void theKey_formatError_namesTheOffendingText() {
        assertThat(DrainLedgerKey.drainLedgerKey("drain-command/core-3").fold(Cause::message, _ -> "parsed"))
            .isEqualTo("Invalid drain-ledger key format: drain-command/core-3");
    }

    @Test
    void theKey_rendersItsStoredForm_inToString() {
        assertThat(LEDGER.toString()).isEqualTo("drain-ledger/current");
        assertThat(DrainLedgerKey.drainLedgerKey(LEDGER.toString()).unwrap()).isSameAs(LEDGER);
    }

    @Test
    void theKey_isRuntimeState_notBackedUp() {
        assertThat(LEDGER).isInstanceOf(RuntimeKey.class);
        assertThat(BackupEntryCodec.isBackedUp(LEDGER)).as("a backup never carries the drain ledger").isFalse();
    }

    @Test
    void theReplicaFilter_excludesTheKey() {
        assertThat(ReplicaFilter.replicaFilter().excludes(LEDGER)).isTrue();
    }

    @Test
    void theWorkerProjection_givesTheKeyNoScope_soTheRevisionDoesNotMove() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var before = index.revision();

        index.put(LEDGER, "opaque: the unscoped arm never reads the value");

        assertThat(index.revision()).as("no scope, so no revision bump").isEqualTo(before);
        assertThat(index.snapshot(WorkerMetadataIndex.GLOBAL)).doesNotContainKey(LEDGER);
        assertThat(index.hasScope("node:core-3")).isFalse();
    }
}
