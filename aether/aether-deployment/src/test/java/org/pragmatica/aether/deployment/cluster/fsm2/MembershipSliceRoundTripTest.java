// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.CommunityId;
import org.pragmatica.aether.slice.kvstore.DrainCause;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodePlacement;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.aether.slice.kvstore.RingId;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue.nodeRecordValue;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.AtRisk.atRisk;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneNeverJoined.noneNeverJoined;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneUnplannedFailure.noneUnplannedFailure;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.SafeHalt.safeHalt;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Lane L5a item 1 (brief w1l5a1b P3/P4): the boundary pair `MembershipSlice.toRecord` / `toValue` loses nothing. A wire value
/// projected to the membership record and written back over itself is the same value, for every phase and every option field
/// present and absent; a field the step does not own is carried, never defaulted.
class MembershipSliceRoundTripTest {
    private static final long NOW = 1_760_000_123_000L;
    private static final long ENTERED = 1_760_000_000_000L;
    private static final NodeId REPLACEMENT = NodeId.nodeId("core-9").unwrap();

    @Test
    void toValue_overItsOwnProjection_isTheIdentityForEveryPhaseAndOption() {
        var checked = 0;

        for (var phase : NodePhase.values()) {
            if (phase == NodePhase.UNKNOWN) {
                continue;
            }
            for (var value : variants(phase)) {
                var record = MembershipSlice.toRecord(value)
                                            .unwrap();

                assertThat(MembershipSlice.toValue(record, some(value), NOW)).as("round trip of %s", value)
                                                                             .isEqualTo(value);
                checked++;
            }
        }

        assertThat(checked).isEqualTo(8 * variants(NodePhase.ACTIVE).size());
    }

    @Test
    void toRecord_projectsTheFieldTable() {
        var departed = base(NodePhase.DEPARTED).withOutcome(some(noneUnplannedFailure()))
                                               .withDrain(some(DrainSpec.drainSpec(new RingId.Global(), 7, 99, DrainCause.COMMANDED)))
                                               .build();
        var record = MembershipSlice.toRecord(departed)
                                    .unwrap();

        assertThat(record.phase()).isEqualTo(org.pragmatica.aether.deployment.membership.committed.NodePhase.DEPARTED);
        assertThat(record.ep()).isEqualTo(5L);
        assertThat(record.term()).isZero();
        assertThat(record.boot()).isEqualTo(41L);
        assertThat(record.ring()).isEqualTo(MembershipSlice.GLOBAL_RING);
        assertThat(record.drainSeq()).isEqualTo(7L);
        assertThat(record.drainOutcome()).isEqualTo(DrainOutcome.NONE_UNPLANNED_FAILURE);
        assertThat(record.atRiskLives()).isEqualTo(Set.of(41L));
        assertThat(MembershipSlice.toRecord(base(NodePhase.ACTIVE).build())
                                  .unwrap()
                                  .atRiskLives()).isEmpty();
    }

    @Test
    void toRecord_refusesTheUnprojectableValues() {
        assertThat(MembershipSlice.toRecord(base(NodePhase.UNKNOWN).build())
                                  .isFailure()).isTrue();
        assertThat(MembershipSlice.toRecord(base(NodePhase.ACTIVE).withCommunity(some(CommunityId.communityId("c1")))
                                                                  .build())
                                  .isFailure()).isTrue();
        assertThat(MembershipSlice.toRecord(base(NodePhase.ADMITTED).withBoot(none())
                                                                    .build())
                                  .isFailure()).isTrue();
        assertThat(MembershipSlice.toRecord(base(NodePhase.FREED).withBoot(none())
                                                                 .build())
                                  .unwrap()
                                  .boot()).isZero();
    }

    @Test
    void toValue_ofAFreshRecord_isACoreRecordStampedNow() {
        var admitted = NodeRecord.admitted(41L, MembershipSlice.GLOBAL_RING, 3L);

        assertThat(MembershipSlice.toValue(admitted, none(), NOW)).isEqualTo(nodeRecordValue(1L,
                                                                                            NodePhase.ADMITTED,
                                                                                            NodeRecordRole.CORE,
                                                                                            none(),
                                                                                            none(),
                                                                                            none(),
                                                                                            some(BootToken.bootToken(41L)),
                                                                                            none(),
                                                                                            none(),
                                                                                            none(),
                                                                                            NOW,
                                                                                            0,
                                                                                            none()));
    }

    @Test
    void toValue_onAPhaseChange_stampsNowAndCarriesTheRest() {
        var prior = full(NodePhase.ADMITTED).withOutcome(none())
                                            .build();
        var active = MembershipSlice.toRecord(prior)
                                    .unwrap()
                                    .activated(3L);
        var written = MembershipSlice.toValue(active, some(prior), NOW);

        assertThat(written.phase()).isEqualTo(NodePhase.ACTIVE);
        assertThat(written.recordEpoch()).isEqualTo(prior.recordEpoch() + 1);
        assertThat(written.phaseEnteredAtMs()).isEqualTo(NOW);
        assertThat(written).isEqualTo(nodeRecordValue(prior.recordEpoch() + 1,
                                                      NodePhase.ACTIVE,
                                                      prior.role(),
                                                      prior.communityId(),
                                                      prior.storageId(),
                                                      prior.placement(),
                                                      prior.bootToken(),
                                                      prior.drain(),
                                                      prior.drainOutcome(),
                                                      prior.replacedBy(),
                                                      NOW,
                                                      prior.reapAttempts(),
                                                      prior.freedAtMs()));
    }

    /// The all-none value, every option field present alone, every drain outcome, and every option present together.
    private static List<NodeRecordValue> variants(NodePhase phase) {
        var variants = new ArrayList<NodeRecordValue>();
        var live = phase.holdsLife();

        variants.add(base(phase).build());
        variants.add(base(phase).withStorage(some(storage()))
                                .build());
        variants.add(base(phase).withPlacement(some(placement()))
                                .build());
        variants.add(base(phase).withDrain(some(drain()))
                                .build());
        variants.add(base(phase).withReplacedBy(some(REPLACEMENT))
                                .build());
        variants.add(base(phase).withFreedAt(some(NOW))
                                .build());
        variants.add(base(phase).withOutcome(some(noneNeverJoined()))
                                .build());
        variants.add(base(phase).withOutcome(some(noneUnplannedFailure()))
                                .build());
        variants.add(base(phase).withOutcome(some(safeHalt()))
                                .build());
        variants.add(base(phase).withOutcome(some(atRisk("replica lost")))
                                .build());
        variants.add(base(phase).withRole(NodeRecordRole.WORKER)
                                .build());
        variants.add(live
                     ? base(phase).withBoot(some(BootToken.bootToken(0L)))
                                  .build()
                     : base(phase).withBoot(none())
                                  .build());
        variants.add(full(phase).build());

        return variants;
    }

    private static Builder base(NodePhase phase) {
        return new Builder(5L,
                           phase,
                           NodeRecordRole.CORE,
                           none(),
                           none(),
                           none(),
                           some(BootToken.bootToken(41L)),
                           none(),
                           none(),
                           none(),
                           ENTERED,
                           0,
                           none());
    }

    private static Builder full(NodePhase phase) {
        return new Builder(5L,
                           phase,
                           NodeRecordRole.CORE,
                           none(),
                           some(storage()),
                           some(placement()),
                           some(BootToken.bootToken(41L)),
                           some(drain()),
                           some(atRisk("replica lost")),
                           some(REPLACEMENT),
                           ENTERED,
                           2,
                           some(NOW));
    }

    private static StorageId storage() {
        return StorageId.storageId("123e4567-e89b-12d3-a456-426614174000")
                        .unwrap();
    }

    private static NodePlacement placement() {
        return NodePlacement.nodePlacement("hetzner", some("fsn1"), "i-1");
    }

    private static DrainSpec drain() {
        return DrainSpec.drainSpec(new RingId.Global(), 3, 1_760_000_500_000L, DrainCause.COMMANDED);
    }

    private record Builder(long epoch,
                           NodePhase phase,
                           NodeRecordRole role,
                           Option<CommunityId> community,
                           Option<StorageId> storage,
                           Option<NodePlacement> placement,
                           Option<BootToken> boot,
                           Option<DrainSpec> drain,
                           Option<org.pragmatica.aether.slice.kvstore.DrainOutcome> outcome,
                           Option<NodeId> replacedBy,
                           long enteredAt,
                           int reaps,
                           Option<Long> freedAt) {
        Builder withRole(NodeRecordRole value) {
            return new Builder(epoch, phase, value, community, storage, placement, boot, drain, outcome, replacedBy, enteredAt, reaps, freedAt);
        }

        Builder withCommunity(Option<CommunityId> value) {
            return new Builder(epoch, phase, role, value, storage, placement, boot, drain, outcome, replacedBy, enteredAt, reaps, freedAt);
        }

        Builder withStorage(Option<StorageId> value) {
            return new Builder(epoch, phase, role, community, value, placement, boot, drain, outcome, replacedBy, enteredAt, reaps, freedAt);
        }

        Builder withPlacement(Option<NodePlacement> value) {
            return new Builder(epoch, phase, role, community, storage, value, boot, drain, outcome, replacedBy, enteredAt, reaps, freedAt);
        }

        Builder withBoot(Option<BootToken> value) {
            return new Builder(epoch, phase, role, community, storage, placement, value, drain, outcome, replacedBy, enteredAt, reaps, freedAt);
        }

        Builder withDrain(Option<DrainSpec> value) {
            return new Builder(epoch, phase, role, community, storage, placement, boot, value, outcome, replacedBy, enteredAt, reaps, freedAt);
        }

        Builder withOutcome(Option<org.pragmatica.aether.slice.kvstore.DrainOutcome> value) {
            return new Builder(epoch, phase, role, community, storage, placement, boot, drain, value, replacedBy, enteredAt, reaps, freedAt);
        }

        Builder withReplacedBy(Option<NodeId> value) {
            return new Builder(epoch, phase, role, community, storage, placement, boot, drain, outcome, value, enteredAt, reaps, freedAt);
        }

        Builder withFreedAt(Option<Long> value) {
            return new Builder(epoch, phase, role, community, storage, placement, boot, drain, outcome, replacedBy, enteredAt, reaps, value);
        }

        NodeRecordValue build() {
            return nodeRecordValue(epoch, phase, role, community, storage, placement, boot, drain, outcome, replacedBy, enteredAt, reaps, freedAt);
        }
    }
}
