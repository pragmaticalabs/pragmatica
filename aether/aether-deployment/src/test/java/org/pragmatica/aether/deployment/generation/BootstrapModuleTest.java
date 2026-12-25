// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.generation;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.LateResolution;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DhtPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DhtPartitionOwnershipValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.NodeState;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.utility.ULID;

import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Unit tests for [`BootstrapModule`] covering leader-gain DHT bootstrap, the cluster-config
/// seed grace window, the bootstrap-committed callback, and the leader-loss reset.
class BootstrapModuleTest {
    /// RFC-0017 C1 — desired topology replaced the core-only scalar.
    private static java.util.List<org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry> coreTopology(int count) {
        return java.util.List.of(new org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry("primary", "core", count));
    }

    private static final NodeId SELF = new NodeId("node-self");
    private static final long FIXTURE_RABIA_TERM = 1L;
    /// #2654: a committed incarnation (genesis); at `Epoch.NO_INCARNATION` the module mints no ownership epoch.
    private static final long FIXTURE_INCARNATION = 1L;

    @Nested
    class CorePartitionBootstrap {
        @Test
        void onLeaderGained_appliesCorePartitionPut() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.module.onLeaderGained();

            var puts = collectPuts(fixture.cluster.batches);
            assertThat(puts).anyMatch(p -> p.key() instanceof DhtPartitionOwnershipKey
                                            && BootstrapModule.CORE_PARTITION_ID.equals(((DhtPartitionOwnershipKey) p.key()).partitionId()));
        }
    }

    /// #345 DHT parity: the committed `ownerEpoch` couples its local counter to the per-partition
    /// `ownershipTerm`, so the epoch advances on EVERY core-owner change — including a same-term
    /// stale-owner takeover with no leader re-election. This is the gap-closing property that fences a
    /// deposed-but-alive core owner. Mirrors the stream writer's
    /// `decide_ownerChanged_sameTermReshuffle_stillAdvancesEpoch`.
    @Nested
    class CorePartitionOwnershipEpoch {
        @Test
        void onLeaderGained_initialPut_mintsEpochTermOne() {
            // No committed core partition: the initial Put mints ownerEpoch (rabiaTerm, 1) — the local
            // counter is the initial ownershipTerm 1, NOT the old (rabiaTerm, 0).
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.module.onLeaderGained();

            var ownership = coreOwnershipPut(fixture.cluster.batches);
            assertThat(ownership.ownerNodeId()).isEqualTo(SELF);
            assertThat(ownership.ownerEpoch())
                .as("the initial core-partition ownerEpoch couples rabiaTerm with the initial ownershipTerm 1")
                .isEqualTo(Epoch.epoch(FIXTURE_INCARNATION, FIXTURE_RABIA_TERM, 1L));
            assertThat(ownership.ownershipTerm()).isEqualTo(1L);
        }

        @Test
        void onLeaderGained_sameTermStaleOwnerTakeover_advancesEpochWithoutTermChange() {
            // A committed core partition owned by a DEPOSED node (not self, not a current core member)
            // at ownerEpoch (rabiaTerm, 1). Self takes over WITHOUT any leader re-election (rabiaTerm
            // unchanged). The new ownerEpoch must advance to (rabiaTerm, 2) via the bumped ownershipTerm
            // local counter, strictly dominating the deposed owner's epoch — closing the same-term gap.
            var deposed = new NodeId("node-deposed");
            var existing = DhtPartitionOwnershipValue.dhtPartitionOwnershipValue(deposed,
                                                                                 BootstrapModule.CORE_COMMUNITY_ID,
                                                                                 Epoch.epoch(FIXTURE_INCARNATION, FIXTURE_RABIA_TERM, 1L),
                                                                                 1L,
                                                                                 HlcTimestamp.ZERO);
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.kv.put(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID), existing);

            fixture.module.onLeaderGained();

            var ownership = coreOwnershipPut(fixture.cluster.batches);
            assertThat(ownership.ownerNodeId())
                .as("self takes over from the deposed owner")
                .isEqualTo(SELF);
            assertThat(ownership.ownerEpoch())
                .as("same-term stale-owner takeover advances the epoch via the ownershipTerm local counter")
                .isEqualTo(Epoch.epoch(FIXTURE_INCARNATION, FIXTURE_RABIA_TERM, 2L));
            assertThat(ownership.ownerEpoch().isStrictlyAfter(existing.ownerEpoch()))
                .as("(rabiaTerm, 2) strictly dominates the deposed owner's (rabiaTerm, 1) at the SAME term — fence holds")
                .isTrue();
            assertThat(ownership.ownershipTerm()).isEqualTo(2L);
        }
    }

    @Nested
    class ClusterConfigSeed {
        @Test
        void initialCoreSizeBelowQuorum_noClusterConfigSeed() {
            // initialCoreSize < 3 → spec §8: skip seed entirely.
            var fixture = newFixture(/* initialCoreSize */ 2);
            fixture.module.onLeaderGained();

            var clusterConfigPuts = collectPuts(fixture.cluster.batches).stream()
                                                                          .filter(p -> p.key() instanceof ClusterConfigKey)
                                                                          .toList();
            assertThat(clusterConfigPuts).isEmpty();
        }

        @Test
        void initialCoreSizeAtQuorum_seedEmitted() {
            // initialCoreSize == 3 (>= quorum) and no existing ClusterConfig — seed is emitted.
            // The membership-count grace window was intentionally removed (commit 62ae7b19f,
            // "drop seed grace period"); the seed no longer waits for presence-derived members
            // to materialize. Spec §8: at-or-above quorum, seed on first leader gain.
            var fixture = newFixture(/* initialCoreSize */ 3);
            fixture.module.onLeaderGained();

            var clusterConfigPuts = collectPuts(fixture.cluster.batches).stream()
                                                                          .filter(p -> p.key() instanceof ClusterConfigKey)
                                                                          .toList();
            assertThat(clusterConfigPuts).hasSize(1);
            var seeded = (ClusterConfigValue) clusterConfigPuts.getFirst().value();
            assertThat(seeded.coreCount()).isEqualTo(3);
            // #1812: the seed carries NO source configuration, typed, never a blank TOML a reader could parse.
            assertThat(seeded.tomlContent().isEmpty()).as("the bootstrap seed has no source TOML").isTrue();
        }

        /// #1019 — pins `SEED_CORE_MIN`, which nothing else reaches. It is the floor applied to the
        /// `coreMin` written into the seeded `ClusterConfigValue`
        /// (`Math.max(SEED_CORE_MIN, baseline.coreMin())`), and that value is what a later scale-down
        /// is checked against.
        ///
        /// The existing coreMin assertion uses a baseline of 5, where `max(3, 5)` and `max(5, 5)` are
        /// both 5 — so raising the constant leaves it green. A baseline BELOW the floor is the only
        /// shape that can discriminate: a mutation probe found this unpinned and this test is the fix.
        @Test
        void seedCoreMin_isFlooredAtTheSeedMinimum_whenBaselineIsLower() {
            var baseline = new BootstrapModule.ClusterConfigBaseline(/* coreCount */ 3, /* coreMin */ 1, /* coreMax */ 0);
            var fixture = newFixture(baseline);
            fixture.module.onLeaderGained();

            var clusterConfigPuts = collectPuts(fixture.cluster.batches).stream()
                                                                          .filter(p -> p.key() instanceof ClusterConfigKey)
                                                                          .toList();
            assertThat(clusterConfigPuts).hasSize(1);
            var seeded = (ClusterConfigValue) clusterConfigPuts.getFirst().value();
            assertThat(seeded.coreMin())
                    .as("a baseline coreMin below the seed floor is raised to it, and the floor is the "
                       + "STRUCTURAL 3 rather than the authoring minimum of 5")
                    .isEqualTo(3);
        }

        @Test
        void seedClusterName_matchesEnvClusterName() {
            // The seed now sources clusterName from AETHER_CLUSTER_NAME so KV and the
            // node-side env gate agree. Empty remains the last-resort fallback (env unset
            // in CI yields ""), so we assert against the env-derived expected value.
            var fixture = newFixture(/* initialCoreSize */ 3);
            fixture.module.onLeaderGained();

            var clusterConfigPuts = collectPuts(fixture.cluster.batches).stream()
                                                                          .filter(p -> p.key() instanceof ClusterConfigKey)
                                                                          .toList();
            assertThat(clusterConfigPuts).hasSize(1);
            var seeded = (ClusterConfigValue) clusterConfigPuts.getFirst().value();
            var envName = System.getenv("AETHER_CLUSTER_NAME");
            var expected = envName != null && !envName.isBlank() ? envName : "";
            assertThat(seeded.clusterName()).isEqualTo(expected);
        }

        @Test
        void onLeaderGained_emptyKv_seedsClusterConfigFromStaticConfig() {
            // Non-bootstrap leader-gain path: ClusterConfigKey.CURRENT is absent and the seed
            // must be sourced from the node's static ClusterConfig baseline (coreCount / coreMin
            // / coreMax) — not from the live committed-topology member count.
            var baseline = new BootstrapModule.ClusterConfigBaseline(/* coreCount */ 5, /* coreMin */ 5, /* coreMax */ 9);
            var fixture = newFixture(baseline);
            fixture.module.onLeaderGained();

            var clusterConfigPuts = collectPuts(fixture.cluster.batches).stream()
                                                                          .filter(p -> p.key() instanceof ClusterConfigKey)
                                                                          .toList();
            assertThat(clusterConfigPuts).hasSize(1);
            var seeded = (ClusterConfigValue) clusterConfigPuts.getFirst().value();
            assertThat(seeded.coreCount()).isEqualTo(5);
            assertThat(seeded.coreMin()).isEqualTo(5);
            assertThat(seeded.coreMax()).isEqualTo(9);
        }

        @Test
        void onLeaderGained_existingClusterConfig_notOverwritten() {
            // Idempotency / single-writer safety: when ClusterConfigKey.CURRENT already exists,
            // leader-gain must NOT re-seed or overwrite it, regardless of the static baseline.
            var existingConfig = ClusterConfigValue.bootstrapSeed("existing-cluster",
                                                                        "1.0.0",
                                                                        coreTopology(7),
                                                                        7,
                                                                        11,
                                                                        "applied",
                                                                        42L);
            var baseline = new BootstrapModule.ClusterConfigBaseline(/* coreCount */ 5, /* coreMin */ 5, /* coreMax */ 9);
            var fixture = newFixture(baseline);
            fixture.kv.put(ClusterConfigKey.CURRENT, existingConfig);

            fixture.module.onLeaderGained();

            var clusterConfigPuts = collectPuts(fixture.cluster.batches).stream()
                                                                          .filter(p -> p.key() instanceof ClusterConfigKey)
                                                                          .toList();
            assertThat(clusterConfigPuts).isEmpty();
        }
    }


    /// The batch's commit must have landed on the module (`bootstrapComplete`) by the time the promise the cluster handed back
    /// resolves: the next membership event reads that flag, and a module that has not yet seen its own commit plans and
    /// submits the core-partition write again. The cluster here resolves LATER, on another thread, and the probe observes
    /// from a dependent registered on that promise after the module's own (an `onSuccess` handler ran concurrently with it).
    @Nested
    class CommitIsSeenBeforeTheBatchResolves {
        private static final int TRIALS = 40;

        @Test
        void onLeaderGained_membershipEventRightAfterTheCommit_doesNotSubmitTheCorePartitionAgain() {
            var resubmitted = 0;

            for (var trial = 0; trial < TRIALS; trial++) {
                var fixture = newFixture(/* initialCoreSize */ 1, true);

                fixture.module.onLeaderGained();
                fixture.cluster.lastApplied().map(_ -> resubmitOnMembershipEvent(fixture)).await();
                if (corePartitionPuts(fixture.cluster.batches) > 1) {
                    resubmitted++;
                }
            }

            assertThat(resubmitted).as("fixtures (of %d) whose module planned the core partition again after its own commit", TRIALS)
                                   .isZero();
        }

        private static Unit resubmitOnMembershipEvent(Fixture fixture) {
            fixture.module.onMembershipDecision(MembershipDecision.nodeJoined(SELF, List.of(SELF)));

            return Unit.unit();
        }

        private static long corePartitionPuts(List<List<KVCommand<AetherKey>>> batches) {
            return collectPuts(batches).stream()
                                       .filter(p -> p.key() instanceof DhtPartitionOwnershipKey)
                                       .count();
        }
    }

    /// #2654 as amended for the core DHT site (know 0cced4f7d6): before the life's cluster incarnation commits (the mirror
    /// reads `Epoch.NO_INCARNATION`, e.g. while a #1533 restore is blocked) the core partition is still owned, through a
    /// PROVISIONAL record minted at incarnation 0 that does not complete the bootstrap. The incarnation commit re-drives the
    /// module, which rewrites it at ownershipTerm + 1 under the committed incarnation. A record committed under an
    /// incarnation is never taken over at incarnation 0.
    @Nested
    class MintBeforeIncarnationCommit {
        @Test
        void onLeaderGained_incarnationNone_mintsAProvisionalCoreRecord() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.incarnation.set(Epoch.NO_INCARNATION);

            fixture.module.onLeaderGained();

            var provisional = coreOwnershipPut(fixture.cluster.batches);
            assertThat(provisional.ownerNodeId()).isEqualTo(SELF);
            assertThat(provisional.ownerEpoch())
                .as("the core partition is owned while the incarnation is uncommitted, at incarnation 0")
                .isEqualTo(Epoch.epoch(Epoch.NO_INCARNATION, FIXTURE_RABIA_TERM, 1L));
            assertThat(provisional.ownershipTerm()).isEqualTo(1L);
        }

        @Test
        void incarnationCommit_rewritesTheProvisionalRecord_atTheNextTerm_underTheCommittedIncarnation() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.incarnation.set(Epoch.NO_INCARNATION);
            fixture.module.onLeaderGained();
            var provisional = coreOwnershipPut(fixture.cluster.batches);
            fixture.kv.put(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID), provisional);
            // More passes than the attempt budget while still uncommitted: the held provisional record is not rewritten
            // (and spends no attempt), so the budget is left for the commit's rewrite.
            for (var pass = 0; pass < BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS; pass++) {
                fixture.module.retryIfNeeded();
            }
            assertThat(corePartitionPutCount(fixture.cluster.batches)).as("no rewrite before the commit").isEqualTo(1L);

            fixture.incarnation.set(FIXTURE_INCARNATION);
            fixture.module.retryIfNeeded();

            var rewritten = lastCoreOwnershipPut(fixture.cluster.batches);
            assertThat(rewritten.ownerNodeId()).as("the live provisional owner keeps the partition").isEqualTo(SELF);
            assertThat(rewritten.ownershipTerm()).isEqualTo(2L);
            assertThat(rewritten.ownerEpoch())
                .as("the provisional bootstrap was not complete: the commit's re-drive supersedes it under the committed incarnation")
                .isEqualTo(Epoch.epoch(FIXTURE_INCARNATION, FIXTURE_RABIA_TERM, 2L));
            assertThat(rewritten.ownerEpoch().isStrictlyAfter(provisional.ownerEpoch())).isTrue();
        }

        @Test
        void incarnationNone_neverTakesOverARecordCommittedUnderAnIncarnation() {
            var deposed = new NodeId("node-deposed");
            var committed = DhtPartitionOwnershipValue.dhtPartitionOwnershipValue(deposed,
                                                                                  BootstrapModule.CORE_COMMUNITY_ID,
                                                                                  Epoch.epoch(FIXTURE_INCARNATION, FIXTURE_RABIA_TERM, 1L),
                                                                                  1L,
                                                                                  HlcTimestamp.ZERO);
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.kv.put(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID), committed);
            fixture.incarnation.set(Epoch.NO_INCARNATION);

            fixture.module.onLeaderGained();

            assertThat(collectPuts(fixture.cluster.batches))
                .as("a takeover at incarnation 0 would rank below the committed record: it waits for the commit")
                .noneMatch(p -> p.key() instanceof DhtPartitionOwnershipKey);
        }

        /// H2 (v2691): the provisional mints reached their cap before the KV snapshot showed one of them. The incarnation commit must
        /// still rewrite the record: the cap applies to provisional mints only. Red if the cap also holds back a write under the
        /// committed incarnation and the commit does not clear the count: the record stays at incarnation 0.
        @Test
        void incarnationCommit_afterTheProvisionalMintsReachedTheirCap_stillRewritesTheRecord() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.incarnation.set(Epoch.NO_INCARNATION);
            fixture.module.onLeaderGained();
            for (var pass = 0; pass < BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS; pass++) {
                fixture.module.retryIfNeeded();
            }
            var provisional = lastCoreOwnershipPut(fixture.cluster.batches);
            fixture.kv.put(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID), provisional);
            assertThat(corePartitionPutCount(fixture.cluster.batches)).as("the provisional mints reached their cap")
                                                                      .isEqualTo(BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS);
            assertThat(provisional.ownerEpoch().incarnation()).isEqualTo(Epoch.NO_INCARNATION);

            fixture.incarnation.set(FIXTURE_INCARNATION);
            fixture.module.onIncarnationCommitted();

            assertThat(corePartitionPutCount(fixture.cluster.batches)).as("the commit rewrites the provisional record")
                                                                      .isEqualTo(BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS + 1L);
            var rewritten = lastCoreOwnershipPut(fixture.cluster.batches);
            assertThat(rewritten.ownerNodeId()).isEqualTo(SELF);
            assertThat(rewritten.ownershipTerm()).isEqualTo(2L);
            assertThat(rewritten.ownerEpoch()).isEqualTo(Epoch.epoch(FIXTURE_INCARNATION, FIXTURE_RABIA_TERM, 2L));
        }

        /// Failed writes do not count as provisional mints: after three of them and one mint, the cap still leaves room for the rest.
        @Test
        void incarnationNone_threeFailuresThenAMint_countAsOneProvisionalMint() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            var failures = 3;
            fixture.incarnation.set(Epoch.NO_INCARNATION);
            fixture.cluster.failCoreWrites(failures);
            fixture.module.onLeaderGained();
            for (var pass = 0; pass < failures; pass++) {
                fixture.module.retryIfNeeded();
            }
            assertThat(corePartitionPutCount(fixture.cluster.batches)).as("three failed writes, then the first mint").isEqualTo(failures + 1L);

            for (var pass = 0; pass < 2 * BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS; pass++) {
                fixture.module.retryIfNeeded();
            }

            assertThat(corePartitionPutCount(fixture.cluster.batches)).as("three failed writes and as many mints as the cap allows")
                                                                      .isEqualTo(failures + (long) BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS);
        }

        /// N4 (v2691): a provisional mint through the retry path (the leader-change write failed) does not complete the
        /// bootstrap either, so the commit still rewrites it. Red if the retry path's write completes the bootstrap.
        @Test
        void retryPath_provisionalMint_leavesTheBootstrapOpen_andTheCommitRewritesIt() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.incarnation.set(Epoch.NO_INCARNATION);
            fixture.cluster.failCoreWrites(1);
            fixture.module.onLeaderGained();
            fixture.module.retryIfNeeded();
            var provisional = lastCoreOwnershipPut(fixture.cluster.batches);
            assertThat(corePartitionPutCount(fixture.cluster.batches)).as("the failed leader-change write, then the retry's provisional mint")
                                                                      .isEqualTo(2L);
            assertThat(provisional.ownerEpoch().incarnation()).isEqualTo(Epoch.NO_INCARNATION);
            fixture.kv.put(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID), provisional);

            fixture.incarnation.set(FIXTURE_INCARNATION);
            fixture.module.onIncarnationCommitted();

            var rewritten = lastCoreOwnershipPut(fixture.cluster.batches);
            assertThat(rewritten.ownershipTerm()).isEqualTo(2L);
            assertThat(rewritten.ownerEpoch()).isEqualTo(Epoch.epoch(FIXTURE_INCARNATION, FIXTURE_RABIA_TERM, 2L));
        }

        /// The budget bounds provisional mints while the incarnation stays uncommitted: a mint that commits but is not yet
        /// seen in the KV snapshot is planned again on the next pass, and only the commit re-opens the budget. Red if a
        /// provisional mint resets the budget (b3): every pass then writes again, without bound.
        @Test
        void incarnationNone_provisionalMintsStayWithinTheAttemptBudget() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.incarnation.set(Epoch.NO_INCARNATION);
            fixture.module.onLeaderGained();
            for (var pass = 0; pass < 2 * BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS; pass++) {
                fixture.module.retryIfNeeded();
            }

            assertThat(corePartitionPutCount(fixture.cluster.batches)).as("provisional mints while the incarnation is uncommitted")
                                                                      .isEqualTo(BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS);
        }

        private static long corePartitionPutCount(List<List<KVCommand<AetherKey>>> batches) {
            return collectPuts(batches).stream()
                                       .filter(p -> p.key() instanceof DhtPartitionOwnershipKey)
                                       .count();
        }

        private static DhtPartitionOwnershipValue lastCoreOwnershipPut(List<List<KVCommand<AetherKey>>> batches) {
            return collectPuts(batches).stream()
                                       .filter(p -> p.key() instanceof DhtPartitionOwnershipKey)
                                       .map(p -> (DhtPartitionOwnershipValue) p.value())
                                       .reduce((first, second) -> second)
                                       .orElseThrow(() -> new AssertionError("expected a core DhtPartitionOwnership Put"));
        }
    }

    /// #4334: a refused core-ownership write applied nothing, and no event follows a refusal. The module reads the store again and
    /// decides again, within a bound, and a refused provisional mint holds no place under the cap.
    @Nested
    class RefusedCoreWriteIsDecidedAgain {
        private static final int RESUBMISSIONS = 3;
        private static final NodeId OTHER = new NodeId("node-other");

        @Test
        void onLeaderGained_refusedOnceByARecordOfADeadOwner_rewritesThatRecordAtItsNextTerm() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.cluster.refuseCoreWrites(1, () -> putCoreRecord(fixture, OTHER, 4L));

            fixture.module.onLeaderGained();

            assertRewrittenAtTermFive(fixture, 2);
        }

        @Test
        void retryIfNeeded_refusedOnceByARecordOfADeadOwner_rewritesThatRecordAtItsNextTerm() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.cluster.failCoreWrites(1);
            fixture.module.onLeaderGained();
            fixture.cluster.refuseCoreWrites(1, () -> putCoreRecord(fixture, OTHER, 4L));

            fixture.module.retryIfNeeded();

            assertRewrittenAtTermFive(fixture, 3);
        }

        /// The newer write is right as it stands: the old command is never sent again over it.
        @Test
        void onLeaderGained_refusedOnceByARecordOfALiveOwner_writesNothingMore() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.coreMembers.set(Set.of(SELF, OTHER));
            fixture.cluster.refuseCoreWrites(1, () -> putCoreRecord(fixture, OTHER, 4L));

            fixture.module.onLeaderGained();

            assertThat(coreWrites(fixture)).isEqualTo(1L);
        }

        @Test
        void onLeaderGained_refusedAfterLeadershipWasLost_writesNothingMore() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.cluster.refuseCoreWrites(1, () -> fixture.isLeader.set(false));

            fixture.module.onLeaderGained();

            assertThat(coreWrites(fixture)).isEqualTo(1L);
        }

        @Test
        void onLeaderGained_refusedEveryTime_endsAtTheBound() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.cluster.refuseCoreWrites(20, () -> {});

            fixture.module.onLeaderGained();

            assertThat(coreWrites(fixture)).as("the first write and its bounded repeats").isEqualTo(1L + RESUBMISSIONS);
        }

        /// Under an uncommitted incarnation the provisional mints are capped (#4585): a refused one holds no place under that cap.
        @Test
        void retryIfNeeded_afterRefusals_stillHasEveryProvisionalMint() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.incarnation.set(Epoch.NO_INCARNATION);
            var refusals = 1 + RESUBMISSIONS;
            fixture.cluster.refuseCoreWrites(refusals, () -> {});
            fixture.module.onLeaderGained();

            for (var pass = 0; pass < 2 * BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS; pass++) {
                fixture.module.retryIfNeeded();
            }

            assertThat(coreWrites(fixture)).as("the refused writes, then every mint of the cap")
                                           .isEqualTo((long) refusals + BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS);
        }

        private static void putCoreRecord(Fixture fixture, NodeId owner, long term) {
            fixture.kv.put(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID),
                           DhtPartitionOwnershipValue.dhtPartitionOwnershipValue(owner,
                                                                                 BootstrapModule.CORE_COMMUNITY_ID,
                                                                                 Epoch.epoch(FIXTURE_INCARNATION, FIXTURE_RABIA_TERM, term),
                                                                                 term,
                                                                                 HlcTimestamp.ZERO));
        }

        private static void assertRewrittenAtTermFive(Fixture fixture, long expectedWrites) {
            assertThat(coreWrites(fixture)).isEqualTo(expectedWrites);
            var rewritten = (DhtPartitionOwnershipValue) collectPuts(fixture.cluster.batches).getLast().value();
            assertThat(rewritten.ownerNodeId()).isEqualTo(SELF);
            assertThat(rewritten.ownershipTerm()).as("decided from the record that refused the first write").isEqualTo(5L);
        }

        private static long coreWrites(Fixture fixture) {
            return fixture.cluster.batches.stream()
                                          .filter(BootstrapModuleTest::carriesCoreWrite)
                                          .count();
        }
    }

    @Nested
    class LeaderLossResetsBootstrapState {
        @Test
        void onLeaderLost_resetsBootstrapComplete_subsequentLeaderGainAppliesAgain() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.module.onLeaderGained();
            var batchesAfterFirstGain = fixture.cluster.batches.size();
            assertThat(batchesAfterFirstGain).isGreaterThan(0);

            fixture.module.onLeaderLost();
            // After loss + regain, the module must apply again (bootstrapComplete reset).
            fixture.module.onLeaderGained();
            assertThat(fixture.cluster.batches.size()).isGreaterThan(batchesAfterFirstGain);
        }
    }

    /// RC1 Step 2: the snapshot-then-tail subscriber entry point. Every variant must be
    /// accepted by the canonical `MembershipDecision` channel without throwing.
    @Nested
    class MembershipDecisionTail {
        @Test
        void onMembershipDecision_postLeaderGained_acceptsAllSevenVariants() {
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.module.onLeaderGained();
            // All seven variants must be accepted by the tail subscriber.
            fixture.module.onMembershipDecision(MembershipDecision.nodeJoined(SELF, List.of(SELF)));
            fixture.module.onMembershipDecision(MembershipDecision.nodeRemoved(SELF, List.of(SELF)));
            fixture.module.onMembershipDecision(MembershipDecision.nodeDecommissioned(SELF, List.of(SELF)));
            fixture.module.onMembershipDecision(MembershipDecision.nodeJoining(SELF, List.of(SELF)));
            fixture.module.onMembershipDecision(MembershipDecision.nodeDraining(SELF, List.of(SELF)));
            fixture.module.onMembershipDecision(MembershipDecision.nodeFailedDrain(SELF, List.of(SELF)));
            fixture.module.onMembershipDecision(MembershipDecision.nodeShuttingDown(SELF, List.of(SELF)));
            // No exception thrown — single canonical channel coverage is the assertion.
        }

        /// #1655: the recorded owner is still counted at leader gain, so the gain writes nothing; its later removal is
        /// seen only through the membership decision, which must rewrite the record to a counted node.
        @Test
        void onMembershipDecision_recordedOwnerRemovedAfterLeaderGain_rewritesTheCoreRecordToSelf() {
            var owner = new NodeId("node-owner");
            var existing = DhtPartitionOwnershipValue.dhtPartitionOwnershipValue(owner,
                                                                                 BootstrapModule.CORE_COMMUNITY_ID,
                                                                                 Epoch.epoch(FIXTURE_INCARNATION, FIXTURE_RABIA_TERM, 1L),
                                                                                 1L,
                                                                                 HlcTimestamp.ZERO);
            var fixture = newFixture(/* initialCoreSize */ 1);
            fixture.coreMembers.set(Set.of(SELF, owner));
            fixture.kv.put(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID), existing);

            fixture.module.onLeaderGained();

            assertThat(collectPuts(fixture.cluster.batches)).as("a counted owner keeps the record at leader gain")
                                                            .noneMatch(p -> p.key() instanceof DhtPartitionOwnershipKey);

            fixture.coreMembers.set(Set.of(SELF));
            fixture.module.onMembershipDecision(MembershipDecision.nodeRemoved(owner, List.of(SELF)));

            var ownership = coreOwnershipPut(fixture.cluster.batches);
            assertThat(ownership.ownerNodeId()).isEqualTo(SELF);
            assertThat(ownership.ownershipTerm()).isEqualTo(2L);
        }
    }

    // ---- Fixture wiring ----

    private static Fixture newFixture(int initialCoreSize) {
        return newFixture(new BootstrapModule.ClusterConfigBaseline(initialCoreSize, initialCoreSize, 0));
    }

    private static Fixture newFixture(BootstrapModule.ClusterConfigBaseline baseline) {
        return newFixture(baseline, false);
    }

    private static Fixture newFixture(int initialCoreSize, boolean lateCommits) {
        return newFixture(new BootstrapModule.ClusterConfigBaseline(initialCoreSize, initialCoreSize, 0), lateCommits);
    }

    private static Fixture newFixture(BootstrapModule.ClusterConfigBaseline baseline, boolean lateCommits) {
        var hlcClock = HlcClock.hlcClock(new NodeId("test-self"));
        Map<AetherKey, AetherValue> kv = new HashMap<>();
        var isLeader = new AtomicBoolean(true);
        var cluster = new RecordingClusterNode(lateCommits);
        var incarnation = new AtomicLong(FIXTURE_INCARNATION);
        var coreMembers = new AtomicReference<>(Set.<NodeId>of());
        var module = BootstrapModule.bootstrapModule(isLeader::get,
                                                      () -> Epoch.epoch(incarnation.get(), FIXTURE_RABIA_TERM, 0L),
                                                      () -> Option.<Long>none(),
                                                      hlcClock,
                                                      coreMembers::get,
                                                      () -> Map.copyOf(kv),
                                                      () -> SELF,
                                                      () -> baseline,
                                                      cluster);
        return new Fixture(module, cluster, kv, incarnation, coreMembers, isLeader);
    }

    @SuppressWarnings({"unchecked"})
    private static List<KVCommand.Put<AetherKey, AetherValue>> collectPuts(List<List<KVCommand<AetherKey>>> batches) {
        var result = new ArrayList<KVCommand.Put<AetherKey, AetherValue>>();
        for (var batch : batches) {
            for (var cmd : batch) {
                if (cmd instanceof KVCommand.Put<?, ?> put) {
                    result.add((KVCommand.Put<AetherKey, AetherValue>) put);
                }
            }
        }
        return result;
    }

    /// Extract the single core-partition ownership value the module committed. Fails the test if no
    /// `DhtPartitionOwnershipKey("core")` Put was emitted.
    private static DhtPartitionOwnershipValue coreOwnershipPut(List<List<KVCommand<AetherKey>>> batches) {
        return collectPuts(batches).stream()
                                   .filter(p -> p.key() instanceof DhtPartitionOwnershipKey k
                                                && BootstrapModule.CORE_PARTITION_ID.equals(k.partitionId()))
                                   .map(p -> (DhtPartitionOwnershipValue) p.value())
                                   .findFirst()
                                   .orElseThrow(() -> new AssertionError("expected a core DhtPartitionOwnership Put"));
    }

    private static final class Fixture {
        final BootstrapModule module;
        final RecordingClusterNode cluster;
        final Map<AetherKey, AetherValue> kv;
        final AtomicLong incarnation;
        final AtomicReference<Set<NodeId>> coreMembers;
        final AtomicBoolean isLeader;

        Fixture(BootstrapModule module,
                RecordingClusterNode cluster,
                Map<AetherKey, AetherValue> kv,
                AtomicLong incarnation,
                AtomicReference<Set<NodeId>> coreMembers,
                AtomicBoolean isLeader) {
            this.module = module;
            this.cluster = cluster;
            this.kv = kv;
            this.incarnation = incarnation;
            this.coreMembers = coreMembers;
            this.isLeader = isLeader;
        }
    }

    static final class RecordingClusterNode implements ClusterNode<KVCommand<AetherKey>> {
        final List<List<KVCommand<AetherKey>>> batches = new CopyOnWriteArrayList<>();
        /// The batches whose `apply` succeeded.
        final List<List<KVCommand<AetherKey>>> committed = new CopyOnWriteArrayList<>();
        private final boolean lateCommits;
        private Cause coreWriteFailure = Causes.cause("injected core write failure");
        private Promise<?> applied = Promise.success(Unit.unit());
        private int coreWriteFailures;
        private int coreWriteRefusals;
        private Runnable newerWrite = () -> {};
        private Option<Promise<List<Object>>> heldCoreWrite = Option.none();

        RecordingClusterNode() {
            this(false);
        }

        RecordingClusterNode(boolean lateCommits) {
            this.lateCommits = lateCommits;
        }

        /// The next `count` batches that carry a core-partition ownership write fail; the config seed, submitted apart from
        /// it, is not affected.
        void failCoreWrites(int count) {
            coreWriteFailures = count;
        }

        /// The next `count` core-partition ownership writes are refused as older than the store; `whatRefused` runs before each refusal is
        /// answered, as the newer write is applied before the submitter hears of it.
        void refuseCoreWrites(int count, Runnable whatRefused) {
            coreWriteRefusals = count;
            newerWrite = whatRefused;
        }

        void failCoreWrites(int count, Cause cause) {
            coreWriteFailure = cause;
            coreWriteFailures = count;
        }

        /// The next batch that carries a core-partition ownership write stays unanswered until the test resolves the returned promise.
        Promise<List<Object>> holdCoreWrite() {
            var answer = Promise.<List<Object>> promise();

            heldCoreWrite = Option.some(answer);

            return answer;
        }

        /// How many batches that carry a core-partition ownership write were submitted, whatever their answer.
        long coreWrites() {
            return batches.stream()
                          .filter(BootstrapModuleTest::carriesCoreWrite)
                          .count();
        }

        /// The promise the most recent batch's `apply` handed back.
        Promise<Unit> lastApplied() {
            return applied.mapToUnit();
        }

        @Override public NodeId self() {return SELF;}

        @Override public TopologyManager topologyManager() {
            return emptyTopologyManager();
        }

        @Override public Promise<Unit> start() {return Promise.success(Unit.unit());}

        @Override public Promise<Unit> stop() {return Promise.success(Unit.unit());}

        @SuppressWarnings({"unchecked", "rawtypes"})
        @Override public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            batches.add(List.copyOf(commands));
            if (coreWriteFailures > 0 && carriesCoreWrite(commands)) {
                coreWriteFailures--;
                applied = coreWriteFailure.promise();
                return (Promise) applied;
            }
            if (heldCoreWrite.isPresent() && carriesCoreWrite(commands)) {
                applied = heldCoreWrite.unwrap();
                heldCoreWrite = Option.none();
                return (Promise) applied;
            }
            if (coreWriteRefusals > 0 && carriesCoreWrite(commands)) {
                coreWriteRefusals--;
                newerWrite.run();
                applied = StaleSubmission.staleSubmission(commands.getFirst().key(), ULID.ulid(), batches.size()).promise();
                return (Promise) applied;
            }
            committed.add(List.copyOf(commands));
            applied = lateCommits ? LateResolution.later(List.of()) : Promise.success(List.of());
            return (Promise) applied;
        }
    }

    private static boolean carriesCoreWrite(List<KVCommand<AetherKey>> commands) {
        return commands.stream()
                       .anyMatch(cmd -> cmd instanceof KVCommand.Put<?, ?> put && put.key() instanceof DhtPartitionOwnershipKey);
    }

    /// Minimal SWIM/NTT-free topology stub. Membership-v2 finale: the bootstrap now sources
    /// core members from the per-node `MembershipFsm` counted-members supplier (empty here);
    /// these tests exercise DHT/config/callback paths only and need an empty topology.
    private static TopologyManager emptyTopologyManager() {
        return new TopologyManager() {
            @Override public NodeInfo self() {return NodeInfo.nodeInfo(SELF, new NodeAddress("localhost", 9000));}

            @Override public Option<NodeInfo> get(NodeId id) {return Option.none();}

            @Override public int clusterSize() {return 0;}

            @Override public Option<NodeId> reverseLookup(SocketAddress socketAddress) {return Option.none();}

            @Override public Promise<Unit> start() {return Promise.unitPromise();}

            @Override public Promise<Unit> stop() {return Promise.unitPromise();}

            @Override public TimeSpan pingInterval() {return timeSpan(5).seconds();}

            @Override public TimeSpan helloTimeout() {return timeSpan(5).seconds();}

            @Override public Option<NodeState> getState(NodeId id) {return Option.none();}

            @Override public List<NodeId> topology() {return List.of();}
        };
    }
}
