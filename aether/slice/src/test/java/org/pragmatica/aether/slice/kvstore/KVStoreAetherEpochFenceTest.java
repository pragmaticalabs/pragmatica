// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey.DhtPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DhtPartitionOwnershipValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// End-to-end exercise of the generalized epoch fence (#345 piece 1a) through the Rabia applier with
/// the REAL epoch-bearing `AetherValue` variants — `GovernorAnnouncementValue` (`communityEpoch`) and
/// `DhtPartitionOwnershipValue` (`ownerEpoch`). Confirms a deposed governor/owner's strictly-older
/// epoch is rejected, equal-or-newer is accepted (governor reannounce/dissolve and stale-owner
/// takeover legitimately rewrite at the same epoch), and a non-epoch-bearing value is unaffected.
class KVStoreAetherEpochFenceTest {
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();
    private static final NodeId GOV_A = NodeId.nodeId("gov-a").unwrap();
    private static final NodeId GOV_B = NodeId.nodeId("gov-b").unwrap();
    private static final NodeId OWNER_A = NodeId.nodeId("owner-a").unwrap();
    private static final NodeId OWNER_B = NodeId.nodeId("owner-b").unwrap();
    private static final GovernorAnnouncementKey GOV_KEY = GovernorAnnouncementKey.forCommunity("prod:us-east-1");
    private static final DhtPartitionOwnershipKey OWN_KEY = DhtPartitionOwnershipKey.dhtPartitionOwnershipKey("core");
    private static final StreamPartitionOwnershipKey STREAM_KEY = StreamPartitionOwnershipKey.streamPartitionOwnershipKey("orders", 3);

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }

    private static GovernorAnnouncementValue governor(NodeId id, Epoch epoch) {
        return new GovernorAnnouncementValue(id, 1, List.of(id), "10.0.0.1:7201", 1000L, epoch.rabiaTerm(),
                                             epoch, Epoch.ZERO, HlcTimestamp.ZERO, false);
    }

    private static DhtPartitionOwnershipValue ownership(NodeId id, Epoch epoch, long ownershipTerm) {
        return DhtPartitionOwnershipValue.dhtPartitionOwnershipValue(id, "core", epoch, ownershipTerm, HlcTimestamp.ZERO);
    }

    private static StreamPartitionOwnershipValue streamOwnership(NodeId id, Epoch epoch, long ownershipTerm) {
        return StreamPartitionOwnershipValue.streamPartitionOwnershipValue(id, epoch, ownershipTerm, HlcTimestamp.ZERO);
    }

    private KVStore<AetherKey, AetherValue> store;

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void apply(AetherKey key, AetherValue value) {
        if (value instanceof GovernorAnnouncementValue) {
            var leader = new org.pragmatica.cluster.state.kvstore.LeaderValue(GOV_A, 1);
            store.process(store.createBatch((List) List.of(new Put<>(org.pragmatica.cluster.state.kvstore.LeaderKey.INSTANCE, leader))));
            store.process(store.createBatch(List.of(new org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction<>(key, java.util.UUID.randomUUID().toString(), leader, java.util.List.of(), java.util.List.of(new org.pragmatica.cluster.state.kvstore.KVCommand.Mutation<>(key, store.get(key), org.pragmatica.lang.Option.some(value)))))));
            return;
        }
        store.process(store.createBatch(List.of(new Put<>(key, value))));
    }

    private AetherValue stored(AetherKey key) {
        return store.get(key).or((AetherValue) null);
    }

    @Nested
    class GovernorAnnouncementFence {
        @Test
        void firstAnnouncement_applied() {
            apply(GOV_KEY, governor(GOV_A, Epoch.epoch(0L, 1, 0)));

            assertThat(stored(GOV_KEY)).isEqualTo(governor(GOV_A, Epoch.epoch(0L, 1, 0)));
        }

        @Test
        void newerEpochHandover_applied() {
            apply(GOV_KEY, governor(GOV_A, Epoch.epoch(0L, 1, 0)));
            apply(GOV_KEY, governor(GOV_B, Epoch.epoch(0L, 2, 0)));

            assertThat(stored(GOV_KEY))
                .as("a real governor handover bumps communityEpoch and must commit")
                .isEqualTo(governor(GOV_B, Epoch.epoch(0L, 2, 0)));
        }

        @Test
        void sameEpochReannounce_applied() {
            var first = governor(GOV_A, Epoch.epoch(0L, 3, 0));
            apply(GOV_KEY, first);

            // withMembers keeps communityEpoch unchanged — a legitimate periodic reannouncement.
            var reannounced = first.withMembers(List.of(GOV_A, GOV_B), "10.0.0.9:7201", Epoch.ZERO);
            apply(GOV_KEY, reannounced);

            assertThat(stored(GOV_KEY))
                .as("periodic reannouncement at the same epoch must NOT be fenced")
                .isEqualTo(reannounced);
        }

        @Test
        void sameEpochDissolve_applied() {
            var first = governor(GOV_A, Epoch.epoch(0L, 3, 0));
            apply(GOV_KEY, first);

            // withDissolved keeps communityEpoch unchanged — a legitimate dissolution write.
            var dissolved = first.withDissolved();
            apply(GOV_KEY, dissolved);

            assertThat(stored(GOV_KEY))
                .as("dissolution at the same epoch must NOT be fenced")
                .isEqualTo(dissolved);
        }

        /// `GovernorAnnouncementValue` is [org.pragmatica.cluster.state.kvstore.OwnerFenced]: at an EQUAL
        /// epoch only the committed governor may re-write (`KVStore.incomingEpochIsStale` →
        /// `differentOwner`). The reannounce and dissolve tests above re-write as the SAME governor, so
        /// this is the one that reaches the different-owner arm through the real value type and the
        /// real leader-transaction write channel.
        @Test
        void sameEpochDifferentGovernor_rejected() {
            var incumbent = governor(GOV_A, Epoch.epoch(0L, 3, 0));
            apply(GOV_KEY, incumbent);
            apply(GOV_KEY, governor(GOV_B, Epoch.epoch(0L, 3, 0)));

            assertThat(stored(GOV_KEY))
                .as("an equal-epoch announcement from a DIFFERENT governor must not take over the community")
                .isEqualTo(incumbent);
        }

        @Test
        void staleGovernorOlderEpoch_rejected() {
            apply(GOV_KEY, governor(GOV_B, Epoch.epoch(0L, 5, 0)));
            apply(GOV_KEY, governor(GOV_A, Epoch.epoch(0L, 2, 0)));

            assertThat(stored(GOV_KEY))
                .as("a deposed governor's older-epoch announcement must be rejected on every replica")
                .isEqualTo(governor(GOV_B, Epoch.epoch(0L, 5, 0)));
        }
    }

    @Nested
    class DhtPartitionOwnershipFence {
        @Test
        void firstOwnership_applied() {
            apply(OWN_KEY, ownership(OWNER_A, Epoch.epoch(0L, 1, 0), 1L));

            assertThat(stored(OWN_KEY)).isEqualTo(ownership(OWNER_A, Epoch.epoch(0L, 1, 0), 1L));
        }

        @Test
        void newerEpochTransfer_applied() {
            apply(OWN_KEY, ownership(OWNER_A, Epoch.epoch(0L, 1, 0), 1L));
            apply(OWN_KEY, ownership(OWNER_B, Epoch.epoch(0L, 2, 0), 1L));

            assertThat(stored(OWN_KEY)).isEqualTo(ownership(OWNER_B, Epoch.epoch(0L, 2, 0), 1L));
        }

        @Test
        void sameEpochStaleOwnerRewrite_applied() {
            // Applier tolerance: a same-epoch write that bumps only ownershipTerm is NOT strictly older,
            // so the fence accepts it. (The #345 DHT-parity writer now advances the ownerEpoch's local
            // counter on every takeover, so it no longer mints same-epoch takeovers — but the applier
            // must still accept a same-epoch higher-ownershipTerm value to stay strictly-older-only.)
            apply(OWN_KEY, ownership(OWNER_A, Epoch.epoch(0L, 4, 0), 1L));
            apply(OWN_KEY, ownership(OWNER_B, Epoch.epoch(0L, 4, 0), 2L));

            assertThat(stored(OWN_KEY))
                .as("a stale-owner takeover at the same epoch (ownershipTerm+1) must NOT be fenced")
                .isEqualTo(ownership(OWNER_B, Epoch.epoch(0L, 4, 0), 2L));
        }

        @Test
        void staleOwnerOlderEpoch_rejected() {
            apply(OWN_KEY, ownership(OWNER_B, Epoch.epoch(0L, 5, 0), 3L));
            apply(OWN_KEY, ownership(OWNER_A, Epoch.epoch(0L, 2, 0), 99L));

            assertThat(stored(OWN_KEY))
                .as("a deposed owner's older-epoch ownership write must be rejected — even with a higher ownershipTerm")
                .isEqualTo(ownership(OWNER_B, Epoch.epoch(0L, 5, 0), 3L));
        }
    }

    /// #345 item 1d-i: the SAME generalized applier fence (1a) protects `StreamPartitionOwnershipValue`
    /// for free, because it fences ANY `EpochBearing` value. No fence code is added for streams — this
    /// proves the new value is already fenced by virtue of implementing `EpochBearing`.
    @Nested
    class StreamPartitionOwnershipFence {
        @Test
        void firstOwnership_applied() {
            apply(STREAM_KEY, streamOwnership(OWNER_A, Epoch.epoch(0L, 1, 0), 1L));

            assertThat(stored(STREAM_KEY)).isEqualTo(streamOwnership(OWNER_A, Epoch.epoch(0L, 1, 0), 1L));
        }

        @Test
        void newerEpochTransfer_applied() {
            apply(STREAM_KEY, streamOwnership(OWNER_A, Epoch.epoch(0L, 1, 0), 1L));
            apply(STREAM_KEY, streamOwnership(OWNER_B, Epoch.epoch(0L, 2, 0), 2L));

            assertThat(stored(STREAM_KEY))
                .as("a reshuffle owner change bumps ownerEpoch and must commit")
                .isEqualTo(streamOwnership(OWNER_B, Epoch.epoch(0L, 2, 0), 2L));
        }

        @Test
        void sameEpochOwnershipTermBump_applied() {
            apply(STREAM_KEY, streamOwnership(OWNER_A, Epoch.epoch(0L, 4, 0), 1L));
            apply(STREAM_KEY, streamOwnership(OWNER_B, Epoch.epoch(0L, 4, 0), 2L));

            assertThat(stored(STREAM_KEY))
                .as("a takeover at the same epoch (ownershipTerm+1) must NOT be fenced")
                .isEqualTo(streamOwnership(OWNER_B, Epoch.epoch(0L, 4, 0), 2L));
        }

        @Test
        void staleOwnerOlderEpoch_rejected() {
            apply(STREAM_KEY, streamOwnership(OWNER_B, Epoch.epoch(0L, 5, 0), 3L));
            apply(STREAM_KEY, streamOwnership(OWNER_A, Epoch.epoch(0L, 2, 0), 99L));

            assertThat(stored(STREAM_KEY))
                .as("a deposed stream-partition owner's older-epoch write must be rejected by the applier — even with a higher ownershipTerm")
                .isEqualTo(streamOwnership(OWNER_B, Epoch.epoch(0L, 5, 0), 3L));
        }
    }

    @Nested
    class NonEpochBearingUnaffected {
        @Test
        void sliceTargetValue_overwritesFreely_fenceInert() {
            var ab = ArtifactBase.artifactBase("com.example:svc").unwrap();
            var ver = Version.version("1.0.0").unwrap();
            var key = AetherKey.SliceTargetKey.sliceTargetKey(ab);

            apply(key, new SliceTargetValue(ver, 2, 1, TARGET_OWNER, "CORE_ONLY", 1000L));
            apply(key, new SliceTargetValue(ver, 5, 3, TARGET_OWNER, "CORE_ONLY", 2000L));

            var result = (SliceTargetValue) stored(key);
            assertThat(result.targetInstances())
                .as("a non-EpochBearing AetherValue is not fenced — last write wins")
                .isEqualTo(5);
        }
    }

    /// #1529 acceptance 2: a cold restart restores the backup through consensus, and the new run mints
    /// its epochs from a restarted Rabia term. Every epoch-bearing write of the new run must be accepted
    /// over the restored, numerically higher epochs, or no owner of the new run can ever take over.
    @Nested
    class AcrossAColdRestart {
        @Test
        void newRunOwnership_isAccepted_overTheRestoredHigherEpoch() {
            apply(OWN_KEY, ownership(OWNER_A, Epoch.epoch(1L, 7, 5), 3L));
            apply(OWN_KEY, ownership(OWNER_B, Epoch.epoch(2L, 1, 0), 1L));

            assertThat(stored(OWN_KEY)).as("the new run's owner replaces the restored owner")
                                       .isEqualTo(ownership(OWNER_B, Epoch.epoch(2L, 1, 0), 1L));
        }

        @Test
        void newRunStreamOwnership_isAccepted_overTheRestoredHigherEpoch() {
            apply(STREAM_KEY, streamOwnership(OWNER_A, Epoch.epoch(1L, 7, 5), 3L));
            apply(STREAM_KEY, streamOwnership(OWNER_B, Epoch.epoch(2L, 1, 0), 1L));

            assertThat(stored(STREAM_KEY)).as("the new run's stream owner replaces the restored owner")
                                          .isEqualTo(streamOwnership(OWNER_B, Epoch.epoch(2L, 1, 0), 1L));
        }

        /// The previous run's owner, restored or delayed, never displaces an owner of the current run.
        @Test
        void previousRunOwnership_isRejected_whateverItsTerm() {
            apply(OWN_KEY, ownership(OWNER_B, Epoch.epoch(2L, 1, 0), 1L));
            apply(OWN_KEY, ownership(OWNER_A, Epoch.epoch(1L, 9, 9), 5L));

            assertThat(stored(OWN_KEY)).isEqualTo(ownership(OWNER_B, Epoch.epoch(2L, 1, 0), 1L));
        }
    }
}
