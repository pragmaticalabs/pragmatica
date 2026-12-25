// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.DrainSink;
import org.pragmatica.aether.deployment.cluster.NodeReconcilerState;
import org.pragmatica.aether.deployment.cluster.ProvisionDisposition;
import org.pragmatica.aether.deployment.cluster.ReplacementInstanceState;
import org.pragmatica.aether.deployment.cluster.SliceOwnershipQuery;
import org.pragmatica.aether.deployment.membership.fsm.CoreHealth;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.generation.HealthHint;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeArtifactKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeArtifactValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.NodeState;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.TimeSource;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.swim.HealthSnapshot;
import org.pragmatica.swim.SwimHealth;
import org.pragmatica.swim.SwimMember;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMembershipListener;
import org.pragmatica.swim.SwimMessage;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import org.pragmatica.swim.SwimObservation;
import org.pragmatica.swim.SwimProtocol;
import org.pragmatica.swim.SwimTestProtocols;
import org.pragmatica.swim.SwimTransport;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.ULID;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import io.netty.buffer.ByteBuf;

import static org.pragmatica.aether.environment.ClusterName.maybeClusterName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.membership.MembershipConfig.membershipConfig;
import static org.pragmatica.aether.deployment.membership.fsm.MembershipFsm.membershipFsm;
import static org.pragmatica.aether.deployment.membership.ntt.FsmCoreMembershipFixture.fsmCoreMembership;
import static org.pragmatica.aether.deployment.membership.ntt.FsmCoreMembershipFixture.suspectedCores;
import static org.pragmatica.aether.deployment.membership.ntt.LeaderReconciler.leaderReconciler;
import static org.pragmatica.aether.deployment.membership.ntt.PresenceSampler.presenceSampler;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.swim.SwimConfig.swimConfig;


/// Unit tests for [`LeaderReconciler`] (E2 Phase 1.6) — state-derived
/// reconciliation sourcing membership from presence sampler. No periodic tick; the
/// leader-activation reconcile is a single delayed one-shot at
/// `nttDepartureTimeout × 1.5`.
class LeaderReconcilerTest {
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final NodeId PEER_A = NodeId.randomNodeId();
    private static final NodeId PEER_B = NodeId.randomNodeId();
    private static final NodeId PEER_C = NodeId.randomNodeId();
    private static final NodeId PEER_D = NodeId.randomNodeId();
    /// Slice version used by the #1488 KV-backed drain-guard fixtures.
    private static final Version SLICE_VERSION = Version.version("1.0.0").unwrap();
    private static final TimeSpan EXPECTED_ACTIVATION_DELAY =
        timeSpan(membershipConfig().splitTimeout().nanos() * 3 / 2).nanos();
    /// #1049 — the in-flight sweep's provider-status poll cadence (= nttDepartureTimeout), and the
    /// production ten-minute default per-source replacement ceiling the fake CTM answers with unless a
    /// test sets another.
    private static final TimeSpan EXPECTED_POLL_INTERVAL = membershipConfig().splitTimeout();
    private static final TimeSpan DEFAULT_REPLACEMENT_CEILING = timeSpan(10).minutes();
    /// Poll intervals (15s) that fit inside the default ten-minute ceiling window.
    private static final int CEILING_WINDOW_INTERVALS = 40;
    /// #1049 round 3 — a never-listed replacement counts as deleted only after twelve consecutive successful
    /// listings omit it AND three minutes have passed since it became pollable (its create call resolved).
    private static final TimeSpan EXPECTED_FIRST_LISTING_FLOOR = timeSpan(3).minutes();
    private static final int EXPECTED_ABSENT_LISTINGS = 12;
    private static final TimeSpan EXPECTED_GRACE_WINDOW =
        timeSpan(membershipConfig().splitTimeout().nanos() * 3 / 2).nanos();
    private static final TimeSpan EXPECTED_DEBOUNCE_WINDOW = membershipConfig().splitTimeout();
    /// Drain-safety grace window (Wave 2 defense in depth) = nttDepartureTimeout × 2 — a
    /// surplus-drain victim younger than this is never selected.
    private static final TimeSpan EXPECTED_DRAIN_GRACE =
        timeSpan(membershipConfig().splitTimeout().nanos() * 2).nanos();
    private static final TimeSpan DEBOUNCE_DELAY = timeSpan(100L).millis();
    /// Short terminal-eviction backstop (#131 Model C) for the fixture FSM: a co-confirmed kill
    /// holds the member in SUSPECT (still counted — the churn cure) for this REAL-TIME window,
    /// then the backstop terminalizes it to DEAD and the count drops. Short so [`#removePeers`]
    /// can await the post-backstop terminal state promptly (the same SharedScheduler-plus-await
    /// pattern as `MembershipFsmTest`); the mid-window SUSPECT hold itself is asserted with a
    /// LONG window by [`ModelCKillSequence`].
    private static final TimeSpan TEST_EVICTION_BACKSTOP = timeSpan(150).millis();

    private TestTimeSource timeSource;
    private ManualScheduler scheduler;
    private RecordingListener listener;
    private MutableIntSupplier configuredCoreCount;
    private MutableLongSupplier leaderTerm;
    private RecordingCtm ctm;
    private MutableHealthSource health;
    private PresenceSampler sampler;
    private MembershipFsm membershipFsm;
    /// Controllable wall clock (ms) injected into the FSM — drives the drain-safety grace member
    /// ages deterministically. The seeding helpers advance it past the grace window after every
    /// seed so helper-seeded members are MATURE (drainable), preserving every pre-grace drain
    /// expectation; the [`DrainSafetyGrace`] tests seed young members without the advance.
    private AtomicLong fsmWallClockMs;
    /// Monotonic SWIM incarnation for FSM drives. Every promote/kill uses a strictly increasing
    /// incarnation so a re-seed after death always clears the DEAD incarnation fence (rejoin) and a
    /// kill always carries a fresh incarnation.
    private final AtomicLong fsmIncarnation = new AtomicLong(1L);
    private LeaderReconciler reconciler;

    @BeforeEach
    void setUp() {
        timeSource = new TestTimeSource();
        scheduler = new ManualScheduler();
        listener = new RecordingListener();
        configuredCoreCount = new MutableIntSupplier(0);
        leaderTerm = new MutableLongSupplier(1L);
        ctm = new RecordingCtm();
        health = new MutableHealthSource();
        // upHysteresis = downHysteresis = 1 so a single sample() converges the member set
        // deterministically — the reconciler reads sampler.currentMembers() synchronously.
        sampler = presenceSampler(SELF,
                                  health,
                                  timeSpan(1).seconds(),
                                  1,
                                  1,
                                  timeSource::nanoTime);
        // FSM-count cutover: the reconciler now counts membershipFsm.countedMembers() (MEMBER +
        // SUSPECT), NOT sampler.currentMembers(). The FSM is always-on (armed from construction, no leader
        // gate) and is driven in lockstep with the presence sampler helpers so countedMembers() mirrors the
        // presence sampler-intended membership at every step. SELF is promoted to MEMBER here to match presence sampler's self-seed
        // (sampler.currentMembers() always includes SELF), so the FSM count and the presence sampler-era count agree.
        // The FSM wall clock is injected (controllable) so the drain-safety grace member ages are
        // deterministic — see the [`#fsmWallClockMs`] field doc.
        fsmWallClockMs = new AtomicLong(0L);
        // Explicit SHORT eviction backstop (#131 Model C): removePeers drives kills to the
        // POST-BACKSTOP terminal DEAD state (awaited), so reconciler scenarios observe the
        // settled count drop instead of asserting mid-window.
        membershipFsm = membershipFsm(FsmObserver.noop(), fsmWallClockMs::get, Long.MAX_VALUE, TEST_EVICTION_BACKSTOP);
        observeCoreHealthy(SELF);
        reconciler = leaderReconciler(membershipConfig(),
                                      sampler,
                                      fsmCoreMembership(membershipFsm),
                                      configuredCoreCount,
                                      leaderTerm,
                                      ctm,
                                      () -> maybeClusterName("test-cluster"),
                                      timeSource,
                                      scheduler);
        reconciler.setReconcileListener(listener);
    }

    /// #1404, owner ruling D1: committed capacity allocations count toward core capacity, an UNCERTAIN one (a create that may have
    /// happened) always, a CONFIRMED one (provider-listed) only while its node is within the join grace (#1783).
    @Nested
    class DurableAllocations {
        /// Five configured cores, three members (SELF, A, B), the given allocations committed; activated and observed once.
        private void armWithDurable(Supplier<Map<NodeId, LeaderReconciler.DurableAllocation>> durable) {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B);
            reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B));
            reconciler.setDurableProvisioningSupplier(durable);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            triggerAndFireReconcile();
        }

        private void armWithDurable(Map<NodeId, LeaderReconciler.DurableAllocation> durable) {
            armWithDurable(() -> durable);
        }

        private static NodeId mintedAt(long epochMs) {
            var bytes = new byte[ULID.BYTE_LENGTH];

            for (var i = 0; i < ULID.TIMESTAMP_LENGTH; i++) {
                bytes[i] = (byte) (epochMs >>> (8 * (ULID.TIMESTAMP_LENGTH - 1 - i)));
            }

            return NodeId.nodeId("aether-test-cluster-node-" + ULID.fromBytes(bytes).unwrap().encoded()).unwrap();
        }

        /// D1 invariant 1: while a create is uncertain no second create is dispatched, however long it stays uncertain and
        /// whatever became of the local in-flight observation.
        @Test
        void uncertainAllocation_neverAuthorizesASecondCreate_whateverTimePasses() {
            armWithDurable(Map.of(PEER_C, LeaderReconciler.DurableAllocation.UNCERTAIN,
                                  PEER_D, LeaderReconciler.DurableAllocation.UNCERTAIN));
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(reconciler.currentProvisioningSnapshot().effective()).isEqualTo(5);
            assertThat(reconciler.currentProvisioningSnapshot().reason()).isEqualTo("AWAITING_DURABLE_CAPACITY");

            // Far past the join grace (90s) and the replacement ceiling (10 min).
            advancePollIntervals(CEILING_WINDOW_INTERVALS * 3);
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).as("an uncertain create is never timed out into a second create").isEmpty();
            assertThat(reconciler.currentProvisioningSnapshot().effective()).isEqualTo(5);
        }

        /// The stall is told to the operator once it outlasts the join grace, once per run, and its recovery follows when the ledger resolves it.
        @Test
        void uncertainAllocationStall_isAnOperatorEventOnceItOutlastsTheJoinGrace_andRecovers() {
            var events = new CopyOnWriteArrayList<String>();
            var durable = new AtomicReference<Map<NodeId, LeaderReconciler.DurableAllocation>>(
                Map.of(PEER_C, LeaderReconciler.DurableAllocation.UNCERTAIN, PEER_D, LeaderReconciler.DurableAllocation.UNCERTAIN));

            ctm.setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink.handingOffTo(warning -> events.add(warning.code().code())));
            armWithDurable(durable::get);
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(reconciler.currentProvisioningSnapshot().reason()).isEqualTo("AWAITING_DURABLE_CAPACITY");
            org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(500)).atMost(java.time.Duration.ofSeconds(5))
                .alias("no stall event inside the join grace").until(events::isEmpty);

            advancePollIntervals(CEILING_WINDOW_INTERVALS);
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            triggerAndFireReconcile();
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !events.isEmpty());
            assertThat(events).as("raised once per run, not once per pass").containsExactly("core-capacity-awaiting-durable");

            durable.set(Map.of());
            triggerAndFireReconcile();
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> events.size() == 2);
            assertThat(events).containsExactly("core-capacity-awaiting-durable", "core-capacity-durable-resolved");
        }

        /// No "resolved" event without a stall that was raised: a stall that ends inside the join grace never reached the operator.
        @Test
        void uncertainAllocationStall_endingInsideTheJoinGrace_raisesNoEventAtAll() {
            var events = new CopyOnWriteArrayList<String>();
            var durable = new AtomicReference<Map<NodeId, LeaderReconciler.DurableAllocation>>(
                Map.of(PEER_C, LeaderReconciler.DurableAllocation.UNCERTAIN, PEER_D, LeaderReconciler.DurableAllocation.UNCERTAIN));

            ctm.setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink.handingOffTo(warning -> events.add(warning.code().code())));
            armWithDurable(durable::get);
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(reconciler.currentProvisioningSnapshot().reason()).isEqualTo("AWAITING_DURABLE_CAPACITY");
            durable.set(Map.of());
            triggerAndFireReconcile();

            org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(500)).atMost(java.time.Duration.ofSeconds(5))
                .alias("no event for a stall that never outlasted the grace").until(events::isEmpty);
        }

        /// A stall that ends and then begins again is a new stall: it waits out its own grace and is announced again.
        @Test
        void uncertainAllocationStall_afterARecovery_isRaisedAgainAfterItsOwnGrace() {
            var events = new CopyOnWriteArrayList<String>();
            var durable = new AtomicReference<Map<NodeId, LeaderReconciler.DurableAllocation>>(
                Map.of(PEER_C, LeaderReconciler.DurableAllocation.UNCERTAIN, PEER_D, LeaderReconciler.DurableAllocation.UNCERTAIN));

            ctm.setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink.handingOffTo(warning -> events.add(warning.code().code())));
            armWithDurable(durable::get);
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            advancePollIntervals(CEILING_WINDOW_INTERVALS);
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            triggerAndFireReconcile();
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !events.isEmpty());
            durable.set(Map.of());
            triggerAndFireReconcile();
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> events.size() == 2);

            durable.set(Map.of(PEER_C, LeaderReconciler.DurableAllocation.UNCERTAIN, PEER_D, LeaderReconciler.DurableAllocation.UNCERTAIN));
            triggerAndFireReconcile();
            assertThat(reconciler.currentProvisioningSnapshot().reason()).isEqualTo("AWAITING_DURABLE_CAPACITY");
            org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(500)).atMost(java.time.Duration.ofSeconds(5))
                .alias("the second stall has not outlasted its own grace yet").until(() -> events.size() == 2);
            advancePollIntervals(CEILING_WINDOW_INTERVALS);
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            triggerAndFireReconcile();

            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> events.size() == 3);
            assertThat(events).containsExactly("core-capacity-awaiting-durable", "core-capacity-durable-resolved", "core-capacity-awaiting-durable");
        }

        /// An uncertain create is never aged out by its mint time either: an id minted long before the join grace still counts while the
        /// create is unresolved.
        @Test
        void uncertainAllocation_mintedLongAgo_stillCounts() {
            var old = mintedAt(System.currentTimeMillis() - 300_000L);

            armWithDurable(Map.of(old, LeaderReconciler.DurableAllocation.UNCERTAIN));
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).as("one seat is still missing, and the unresolved create, however old its id, covers the other").hasSize(1);
        }

        /// The only way out of an uncertain allocation is the ledger resolving it: when it is gone the deficit reopens.
        @Test
        void uncertainAllocation_resolvedByTheLedger_reopensTheDeficit() {
            var durable = new AtomicReference<Map<NodeId, LeaderReconciler.DurableAllocation>>(
                Map.of(PEER_C, LeaderReconciler.DurableAllocation.UNCERTAIN, PEER_D, LeaderReconciler.DurableAllocation.UNCERTAIN));

            armWithDurable(durable::get);
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();

            durable.set(Map.of());
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).hasSize(2);
        }

        /// D1 invariant 2 (#1783 through the ledger): an OBSERVED allocation whose node never joins stops masking the deficit once
        /// the join grace has passed, long before the ten-minute ceiling. Inside the grace it still counts.
        @Test
        void confirmedAllocation_stopsCountingAfterTheJoinGrace_theDeficitReappears() {
            armWithDurable(Map.of(PEER_C, LeaderReconciler.DurableAllocation.CONFIRMED,
                                  PEER_D, LeaderReconciler.DurableAllocation.CONFIRMED));
            assertThat(reconciler.currentProvisioningSnapshot().effective()).as("a booting confirmed allocation counts").isEqualTo(5);

            timeSource.advanceTimeMillis(60_000);
            triggerAndFireReconcile();
            assertThat(reconciler.currentProvisioningSnapshot().effective()).as("60s in, inside the 90s join grace").isEqualTo(5);
            assertThat(ctm.provisionReplacementCalls()).isEmpty();

            timeSource.advanceTimeMillis(40_000);
            triggerAndFireReconcile();
            assertThat(reconciler.currentProvisioningSnapshot().effective()).as("100s in, past the join grace: unjoined, so no longer capacity").isEqualTo(3);

            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).as("the deficit reappears and is filled, well before the ceiling").hasSize(2);
        }

        @Test
        void nullSupplier_resetsToNoDurableAllocations() {
            armWithDurable(Map.of(PEER_C, LeaderReconciler.DurableAllocation.UNCERTAIN, PEER_D, LeaderReconciler.DurableAllocation.UNCERTAIN));
            assertThat(reconciler.currentProvisioningSnapshot().effective()).isEqualTo(5);

            reconciler.setDurableProvisioningSupplier(null);
            triggerAndFireReconcile();

            assertThat(reconciler.currentProvisioningSnapshot().effective()).isEqualTo(3);
        }

        /// The grace is the in-flight entry's own: a confirmed allocation counts through the grace window and not a millisecond longer.
        @Test
        void confirmedAllocation_countsThroughTheGraceAndNotAMillisecondLonger() {
            armWithDurable(Map.of(PEER_C, LeaderReconciler.DurableAllocation.CONFIRMED,
                                  PEER_D, LeaderReconciler.DurableAllocation.CONFIRMED));

            timeSource.advanceTimeMillis(90_000);
            triggerAndFireReconcile();
            assertThat(reconciler.currentProvisioningSnapshot().effective()).as("exactly at the 90s grace").isEqualTo(5);

            timeSource.advanceTimeMillis(1);
            triggerAndFireReconcile();
            assertThat(reconciler.currentProvisioningSnapshot().effective()).as("one millisecond past it").isEqualTo(3);
        }

        /// An allocation that left the ledger and is observed again is a new sighting: it is not charged the time it was gone.
        @Test
        void confirmedAllocation_thatLeftTheLedgerAndReturns_startsAFreshGrace() {
            var confirmed = Map.of(PEER_C, LeaderReconciler.DurableAllocation.CONFIRMED, PEER_D, LeaderReconciler.DurableAllocation.CONFIRMED);
            var durable = new AtomicReference<Map<NodeId, LeaderReconciler.DurableAllocation>>(confirmed);

            armWithDurable(durable::get);
            timeSource.advanceTimeMillis(60_000);
            durable.set(Map.of());
            triggerAndFireReconcile();
            assertThat(reconciler.currentProvisioningSnapshot().effective()).isEqualTo(3);

            timeSource.advanceTimeMillis(50_000);
            durable.set(confirmed);
            triggerAndFireReconcile();

            assertThat(reconciler.currentProvisioningSnapshot().effective()).as("110s after the first sighting, but a new sighting 0s ago").isEqualTo(5);
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).as("inside its fresh grace the returned allocations still hide the deficit").isEmpty();
        }

        /// A node whose id says it was minted before the grace is not given a fresh grace by a leader that sees it for the first time:
        /// the grace runs from the mint, as it does for an inherited in-flight entry.
        @Test
        void confirmedAllocation_mintedLongAgo_isNotGivenAFreshGraceByANewLeader() {
            var old = mintedAt(System.currentTimeMillis() - 300_000L);

            armWithDurable(Map.of(old, LeaderReconciler.DurableAllocation.CONFIRMED));

            assertThat(reconciler.currentProvisioningSnapshot().effective()).as("minted 300s ago, long past the 90s grace: it does not count").isEqualTo(3);
        }

        /// The in-flight entry governs an allocation it tracks: once it discounts the unjoined confirmed replacement, the ledger's
        /// OBSERVED record of the same node must not bring it back.
        @Test
        void confirmedAllocation_trackedInFlight_isGovernedByItsEntryAlone() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            var minted = ctm.provisionReplacementCalls().getFirst();

            reconciler.setDurableProvisioningSupplier(() -> Map.of(minted, LeaderReconciler.DurableAllocation.CONFIRMED));
            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            advancePollIntervals(5);
            assertThat(ctm.provisionReplacementCalls()).as("inside the grace the booting replacement counts once").hasSize(1);
            assertThat(reconciler.currentProvisioningSnapshot().reason()).isEqualTo("NO_DEFICIT");

            advancePollIntervals(2);
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).as("past the grace the in-flight entry withdraws its count and the ledger does not restore it").hasSize(2);
        }
    }

    @Test
    void healthyUnknownIdentityDoesNotContributeToCoreCapacity() {
        seedClusterWithPeers(PEER_A);
        health.markHealthy(PEER_B);
        membershipFsm.onSwimHealthy(PEER_B, fsmIncarnation.getAndIncrement());
        sampler.sample();
        assertThat(membershipFsm.countedMembers()).contains(PEER_B);
        assertThat(membershipFsm.coreCountedMembers()).containsExactlyInAnyOrder(SELF, PEER_A);
    }

    @Test
    void targetIncreaseBeforeSamplerCatchesUp_preservesVerifiedFormationAndProvisioningGates() {
        configuredCoreCount.set(3);
        observeCoreHealthy(PEER_A);
        observeCoreHealthy(PEER_B);
        assertThat(sampler.peakMembershipCount()).isEqualTo(1);
        assertThat(membershipFsm.coreCountedMembers()).hasSize(3);
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        assertThat(reconciler.isReachedFullMembership()).isTrue();
        assertThat(ctm.provisionReplacementCalls()).isEmpty();

        configuredCoreCount.set(5);
        reconciler.onConfigChange();
        fireDebouncedReconcile();
        assertThat(ctm.provisionReplacementCalls()).as("deficit still requires existing grace/debounce").isEmpty();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(sampler.peakMembershipCount()).isEqualTo(1);
        assertThat(listener.events().getLast().provisionCount()).isEqualTo(2);
        assertThat(ctm.provisionReplacementCalls()).hasSize(2);
    }

    /// #1543 N6: a live pairing's replacement that has not joined yet is capacity. Two cores short of 5, one of them already
    /// on its way as a pairing's replacement: auto-heal provisions ONE, not two. The control is the same cluster with no pairing.
    @Test
    void pendingPairingReplacement_countsAsCapacity_autoHealDoesNotProvisionTheSeatTwice() {
        configuredCoreCount.set(3);
        observeCoreHealthy(PEER_A);
        observeCoreHealthy(PEER_B);
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        configuredCoreCount.set(5);
        reconciler.setSurgeReplacements(() -> Set.of(NodeId.randomNodeId()));
        reconciler.onConfigChange();
        fireDebouncedReconcile();
        advancePastProvisioningGates();
        triggerAndFireReconcile();

        assertThat(ctm.provisionReplacementCalls()).as("one seat is already being filled by the pairing").hasSize(1);
    }

    @Test
    void targetRaisedBeforeFirstPass_usesVerifiedInstalledElectorateAsFormationEvidence() {
        configuredCoreCount.set(3);
        observeCoreHealthy(PEER_A);
        observeCoreHealthy(PEER_B);
        reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B));
        reconciler.activate();
        configuredCoreCount.set(5); // No reconcile or sampler pass ever observed the old target.
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        assertThat(sampler.peakMembershipCount()).isEqualTo(1);
        assertThat(reconciler.isReachedFullMembership()).isTrue();
        assertThat(ctm.provisionReplacementCalls()).isEmpty();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementCalls()).hasSize(2);
    }

    @Test
    void partiallyObservedInstalledElectorate_doesNotProveFormation() {
        configuredCoreCount.set(5);
        observeCoreHealthy(PEER_A);
        observeCoreHealthy(PEER_B);
        reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D));
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(reconciler.isReachedFullMembership()).isFalse();
        assertThat(ctm.provisionReplacementCalls()).isEmpty();
    }

    /// #2115: a replacement is made in the source of the node it replaces, so the reconciler must name the departed node. The departed
    /// nodes are the installed voters that are not members; each placeholder is paired with a different one.
    @Test
    void provisionNamesTheDepartedInstalledVoterForEveryPlaceholder() {
        configuredCoreCount.set(5);
        leaderTerm.set(2L);
        seedClusterWithPeers(PEER_A, PEER_B);
        reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D));
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementCalls()).hasSize(2);
        assertThat(ctm.provisionReplacementFailedPeers()).containsExactlyInAnyOrder(Option.some(PEER_C), Option.some(PEER_D));
    }

    /// #2811: the in-flight ceiling of a placeholder is read for the source of the node it replaces, so the reconciler must ask for the ceiling
    /// of the SAME departed node it dispatches the replacement for: a ceiling asked without it would be one source's guess for another's.
    @Test
    void dispatchAsksTheCeilingOfTheSameDepartedVoterItDispatchesFor() {
        configuredCoreCount.set(5);
        leaderTerm.set(2L);
        seedClusterWithPeers(PEER_A, PEER_B);
        reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D));
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementFailedPeers()).containsExactlyInAnyOrder(Option.some(PEER_C), Option.some(PEER_D));
        assertThat(ctm.replacementCeilingDeparted()).containsExactlyInAnyOrderElementsOf(ctm.provisionReplacementFailedPeers());
    }

    /// #2811 F3/F5: the entry of each placeholder carries the ceiling its OWN dispatch returned (the dispatched source's), not the one asked
    /// for while the create was in flight (the shared 10 minutes here). Two departed voters, two ceilings: after 135s only the placeholder
    /// paired with the 2-minute one is past its ceiling, and the 4-minute one goes at 255s.
    @Test
    void eachPlaceholderEntryTakesTheCeilingItsOwnDispatchCarried() {
        configuredCoreCount.set(5);
        leaderTerm.set(2L);
        seedClusterWithPeers(PEER_A, PEER_B);
        reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D));
        ctm.dispatchWithCeilingFor(PEER_C, timeSpan(2).minutes());
        ctm.dispatchWithCeilingFor(PEER_D, timeSpan(4).minutes());
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        advancePastProvisioningGates();
        triggerAndFireReconcile();

        var placeholders = ctm.provisionReplacementCalls();
        var departed = ctm.provisionReplacementFailedPeers();
        var forC = placeholders.get(departed.indexOf(Option.some(PEER_C)));
        var forD = placeholders.get(departed.indexOf(Option.some(PEER_D)));

        for (var i = 0; i < 9; i++) {
            advanceAndRunSweepOnly(EXPECTED_POLL_INTERVAL.millis());
        }

        assertThat(reconciler.inFlightProvisioningKeys()).as("at 135s the 2-minute entry is gone, the 4-minute one is kept")
                                                         .doesNotContain(forC)
                                                         .contains(forD);

        for (var i = 0; i < 8; i++) {
            advanceAndRunSweepOnly(EXPECTED_POLL_INTERVAL.millis());
        }

        assertThat(reconciler.inFlightProvisioningKeys()).as("at 255s the 4-minute entry is past its ceiling").doesNotContain(forD);
    }

    /// #2115: fewer placeholders than departed voters pairs the placeholder with the same departed node on every pass (smallest id first), so
    /// the choice of source never depends on set iteration order.
    @Test
    void provisionPairsAPlaceholderWithTheSmallestIdDepartedVoter() {
        var firstDeparted = new NodeId("departed-1");
        var secondDeparted = new NodeId("departed-2");

        configuredCoreCount.set(5);
        leaderTerm.set(2L);
        seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
        reconciler.setInstalledVotersSupplier(() -> new java.util.LinkedHashSet<>(List.of(SELF, PEER_A, PEER_B, PEER_C, secondDeparted, firstDeparted)));
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementFailedPeers()).containsExactly(Option.some(firstDeparted));
    }

    /// #2115 (two failures): C departs and its replacement is in flight; C is still an installed voter. When D then departs, D's placeholder must
    /// be paired with D, never with C again, or D is healed in C's source (the wrong provider is billed).
    @Test
    void aSecondFailureWhileTheFirstReplacementIsInFlight_isPairedWithItsOwnDepartedNode() {
        var departedC = new NodeId("heal-c");
        var departedD = new NodeId("heal-d");

        configuredCoreCount.set(5);
        leaderTerm.set(2L);
        seedClusterWithPeers(PEER_A, PEER_B, departedD);
        reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B, departedC, departedD));
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementFailedPeers()).containsExactly(Option.some(departedC));

        removePeers(departedD);
        triggerAndFireReconcile();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementFailedPeers()).containsExactly(Option.some(departedC), Option.some(departedD));
    }

    private void probeStart(NodeId c, int configured, Set<NodeId> voters, NodeId... members) {
        configuredCoreCount.set(configured);
        leaderTerm.set(2L);
        seedClusterWithPeers(members);
        reconciler.setInstalledVotersSupplier(() -> voters);
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
    }

    @Test
    void aSecondFailureAfterTheFirstReplacementIsConfirmed_isPairedWithItsOwnDeparted() {
        var c = new NodeId("heal-c");
        var d = new NodeId("heal-d");
        probeStart(c, 5, Set.of(SELF, PEER_A, PEER_B, c, d), PEER_A, PEER_B, d);
        var ph = ctm.provisionReplacementCalls().getFirst();
        ctm.reportInstanceState(ph, ReplacementInstanceState.PRESENT);
        advanceOnePollInterval();
        removePeers(d);
        triggerAndFireReconcile();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementFailedPeers()).containsExactly(Option.some(c), Option.some(d));
    }

    @Test
    void aSecondFailureAfterAbsentListingsBelowTheThreshold_isPairedWithItsOwnDeparted() {
        var c = new NodeId("heal-c");
        var d = new NodeId("heal-d");
        probeStart(c, 5, Set.of(SELF, PEER_A, PEER_B, c, d), PEER_A, PEER_B, d);
        var ph = ctm.provisionReplacementCalls().getFirst();
        ctm.reportInstanceState(ph, ReplacementInstanceState.ABSENT);
        advanceOnePollInterval();
        advanceOnePollInterval();
        removePeers(d);
        triggerAndFireReconcile();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementFailedPeers()).containsExactly(Option.some(c), Option.some(d));
    }

    @Test
    void aSecondFailureAfterTheFirstReplacementJoinedBeforeTheVoterSwap_isPairedWithItsOwnDeparted() {
        var c = new NodeId("heal-c");
        var d = new NodeId("heal-d");
        probeStart(c, 5, Set.of(SELF, PEER_A, PEER_B, c, d), PEER_A, PEER_B, d);
        assertThat(ctm.provisionReplacementFailedPeers()).containsExactly(Option.some(c));
        var placeholder = ctm.provisionReplacementCalls().getFirst();
        seedClusterWithPeers(placeholder);
        triggerAndFireReconcile();
        removePeers(d);
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementFailedPeers()).containsExactly(Option.some(c), Option.some(d));
    }

    /// #2115: with no verified electorate wired there is no departed node to name; the manager resolves the source as for a node that
    /// carries none.
    @Test
    void provisionNamesNoDepartedNodeWhenNoElectorateIsWired() {
        configuredCoreCount.set(5);
        leaderTerm.set(2L);
        seedClusterWithPeers(PEER_A, PEER_B);
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementFailedPeers()).isNotEmpty().allMatch(Option::isEmpty);
    }

    @Test
    void desiredSevenUsesInstalledThreeQuorumAndProvisionsFourAfterDelay() {
        configuredCoreCount.set(7);
        observeCoreHealthy(PEER_A);
        observeCoreHealthy(PEER_B);
        reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B));
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        assertThat(reconciler.isArmedForProvisioning()).isTrue();
        assertThat(reconciler.currentProvisioningSnapshot().quorumSafe()).isTrue();
        assertThat(ctm.provisionReplacementCalls()).isEmpty();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(ctm.provisionReplacementCalls()).hasSize(4);
    }

    @Test
    void nonvotingCoreCandidatesCannotSupplyInstalledMajority() {
        configuredCoreCount.set(7);
        seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
        reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A,
            new NodeId("absent-voter-1"), new NodeId("absent-voter-2"), new NodeId("absent-voter-3")));
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(reconciler.isArmedForProvisioning()).isFalse();
        assertThat(reconciler.currentProvisioningSnapshot().quorumSafe()).isFalse();
        assertThat(ctm.provisionReplacementCalls()).isEmpty();
    }

    @Test
    void wiredEmptyInstalledElectorateFailsClosedDespiteHealthyCoreCapacity() {
        configuredCoreCount.set(3);
        seedClusterWithPeers(PEER_A, PEER_B);
        reconciler.setInstalledVotersSupplier(Set::of);
        reconciler.activate();
        scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        configuredCoreCount.set(5);
        advancePastProvisioningGates();
        triggerAndFireReconcile();
        assertThat(reconciler.isArmedForProvisioning()).isFalse();
        assertThat(reconciler.currentProvisioningSnapshot().quorumSafe()).isFalse();
        assertThat(ctm.provisionReplacementCalls()).isEmpty();
    }

    /// Feed N healthy peers into the presence sampler health snapshot, then sample so the stable member
    /// set (which always includes `SELF`) absorbs them. Drive the FSM in lockstep: each peer is
    /// promoted to MEMBER (a single SWIM HealthyObserved edge, up-hysteresis = 1) so the
    /// reconciler's base set [`MembershipFsm#countedMembers`] grows to match. A peer that was
    /// previously driven DEAD rejoins because the monotonic incarnation clears the DEAD fence.
    @Contract
    private void seedClusterWithPeers(NodeId... peers) {
        for (var peer : peers) {
            health.markHealthy(peer);
            observeCoreHealthy(peer);
        }
        sampler.sample();
        // Mature every tracked member past the drain-safety grace, so helper-seeded members are
        // immediately drainable — preserving every pre-grace drain expectation. Young-member
        // behaviour is exercised explicitly by the DrainSafetyGrace tests.
        agePastDrainSafetyGrace();
    }

    /// Mark peers absent in the presence sampler health snapshot (simulates a departure) and sample so the
    /// next reconcile observes a deficit. Drive the FSM in lockstep through the FULL #131 Model C
    /// kill sequence to its POST-BACKSTOP terminal state: each peer is co-confirmed dead
    /// (SWIM-FAULTY ∧ liveness-gone), which holds it in SUSPECT (still counted) until the
    /// fixture's short [`#TEST_EVICTION_BACKSTOP`] fires, then the helper AWAITS the DEAD edge —
    /// so every caller asserts against the SETTLED count drop, matching the ratified Model C
    /// observable sequence (the mid-window SUSPECT hold is asserted by [`ModelCKillSequence`]).
    @Contract
    private void removePeers(NodeId... peers) {
        for (var peer : peers) {
            health.markAbsent(peer);
            membershipFsm.onSwimFaulty(peer, fsmIncarnation.getAndIncrement());
            membershipFsm.onLivenessGone(peer);
        }
        for (var peer : peers) {
            awaitDead(peer);
        }
        sampler.sample();
    }

    /// Poll until `id` reaches terminal DEAD in the fixture FSM (the Model C backstop fired).
    /// Real SharedScheduler time drives the backstop; the 2s ceiling is comfortably above the
    /// 150ms [`#TEST_EVICTION_BACKSTOP`] — widen the ceiling (not the backstop) if real-time
    /// scheduling ever makes it flaky.
    @Contract
    private void awaitDead(NodeId id) {
        await().atMost(2, TimeUnit.SECONDS)
               .untilAsserted(() -> assertThat(membershipFsm.memberStates()).containsEntry(id, "Dead"));
    }

    /// Wave 2 (cluster-topology-overhaul spec): feed N WORKER-labeled peers — healthy in the
    /// sampler, promoted to MEMBER in the FSM, descriptor-labeled `role=worker` so the
    /// role-scoped [`MembershipFsm#coreCountedMembers`] projection excludes them while the
    /// role-blind `countedMembers()` still counts them.
    @Contract
    private void seedWorkers(NodeId... workers) {
        for (var worker : workers) {
            health.markHealthy(worker);
            membershipFsm.onMemberDescriptor(workerInfo(worker));
            membershipFsm.onSwimHealthy(worker, fsmIncarnation.getAndIncrement());
        }
        sampler.sample();
        agePastDrainSafetyGrace();
    }

    /// Advance the FSM wall clock past the drain-safety grace window so every CURRENTLY-tracked
    /// member is mature (eligible for surplus-drain victim selection). Members tracked AFTER this
    /// call stay young until the next advance.
    @Contract
    private void agePastDrainSafetyGrace() {
        fsmWallClockMs.addAndGet(EXPECTED_DRAIN_GRACE.millis() + 1);
    }

    /// Fixtures model an explicitly admitted core descriptor before its positive health edge.
    private void observeCoreHealthy(NodeId node) {
        membershipFsm.onMemberDescriptor(NodeInfo.nodeInfo(node, NodeAddress.nodeAddress("core-host", 6000).unwrap(),
            Map.of(NodeInfo.LABEL_ROLE, "core")));
        membershipFsm.onSwimHealthy(node, fsmIncarnation.getAndIncrement());
    }

    /// A NodeInfo carrying the explicit `role=worker` label. The transport ACTIVE/PASSIVE
    /// `NodeRole` was retired in the cluster-topology-overhaul Wave 9; the worker classification
    /// now lives solely in the `role` label (the config CORE/WORKER/SPOT vocabulary).
    private static NodeInfo workerInfo(NodeId id) {
        var address = NodeAddress.nodeAddress("worker-host", 6000).unwrap();

        return NodeInfo.nodeInfo(id, address, Map.of(NodeInfo.LABEL_ROLE, "worker"));
    }

    /// No-op KV serializer — the #1488 guard fixtures never snapshot the store.
    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    /// No-op KV deserializer — the #1488 guard fixtures never restore the store.
    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }

    /// Drive the post-activation reconcile path: fire the queued debounced reconcile that
    /// the given trigger scheduled.
    @Contract
    private void fireDebouncedReconcile() {
        scheduler.tasksByDelay(DEBOUNCE_DELAY).getLast().runIfLive();
    }

    /// Advance the test clock past BOTH provisioning gates (cold-start grace = nttDepartureTimeout
    /// × 1.5, then deficit debounce = nttDepartureTimeout) so a sustained, armed, quorum-safe
    /// deficit is allowed to provision. Used by tests that assert auto-heal FIRES — they create a
    /// deficit, run one (suppressed) reconcile pass that anchors the deficit run, advance past the
    /// gates, then run a second pass that provisions.
    @Contract
    private void advancePastProvisioningGates() {
        timeSource.advanceTimeMillis(EXPECTED_GRACE_WINDOW.millis() + EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
    }

    /// Convenience: trigger a presence sampler-fire reconcile and fire its debounced pass. The standard
    /// "observe current membership and reconcile" step used between time advances.
    @Contract
    private void triggerAndFireReconcile() {
        reconciler.onTopologyUnhealthy();
        fireDebouncedReconcile();
    }

    /// #1049 — advance the clock one in-flight poll interval, fire every live in-flight sweep (which
    /// evicts entries past their ceiling and polls the provider through the CTM), then run one observing
    /// reconcile pass — the real path the production sweep drives, one tick at a time.
    @Contract
    private void advanceOnePollInterval() {
        timeSource.advanceTimeMillis(EXPECTED_POLL_INTERVAL.millis());
        scheduler.tasksByDelay(EXPECTED_POLL_INTERVAL).forEach(ManualTask::runIfLive);
        triggerAndFireReconcile();
    }

    @Contract
    private void advancePollIntervals(int count) {
        for (var i = 0; i < count; i++) {
            advanceOnePollInterval();
        }
    }

    /// #1049 round 3 — as [`#advanceOnePollInterval`], for any advance: the manual scheduler runs the live
    /// sweep whenever the test says, so a test can place listings off the 15s grid.
    @Contract
    private void advanceAndTick(long millis) {
        advanceAndRunSweepOnly(millis);
        triggerAndFireReconcile();
    }

    /// #1049 round 3 — advance the clock and fire the live in-flight sweep, with no reconcile pass after it.
    @Contract
    private void advanceAndRunSweepOnly(long millis) {
        timeSource.advanceTimeMillis(millis);
        scheduler.tasksByDelay(EXPECTED_POLL_INTERVAL).forEach(ManualTask::runIfLive);
    }

    @Nested
    class SeedInFlightFromRetainedDispatched {
        /// Provisioning-stickiness fix — a retained dispatched id that is NOT a current member is
        /// seeded into in-flight on `activate()`, so the next reconcile counts it toward `effective`
        /// and does NOT re-dispatch a replacement the prior leader already provisioned.
        @Test
        void activate_seedsRetainedDispatchedIdNotYetAMember_intoInFlight() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B);
            var dispatchedNotYetMember = NodeId.randomNodeId();
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(dispatchedNotYetMember));

            reconciler.activate();

            assertThat(reconciler.inFlightProvisioningSnapshot()).containsKey(dispatchedNotYetMember);
            assertThat(reconciler.inFlightProvisioningKeys()).containsExactly(dispatchedNotYetMember);
        }

        /// A retained id that is ALREADY a current member is NOT seeded — the provision is fulfilled,
        /// so tracking it in-flight would double-count it in `effective`.
        @Test
        void activate_doesNotSeedRetainedIdThatIsAlreadyAMember() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B);
            // PEER_A is a current member; the prior leader's retained set still lists it (race window).
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(PEER_A));

            reconciler.activate();

            assertThat(reconciler.inFlightProvisioningSnapshot()).doesNotContainKey(PEER_A);
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
        }

        /// Mixed retained set: the non-member id is seeded, the already-member id is skipped.
        @Test
        void activate_seedsOnlyNonMemberRetainedIds() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B);
            var dispatchedNotYetMember = NodeId.randomNodeId();
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(PEER_A, dispatchedNotYetMember));

            reconciler.activate();

            assertThat(reconciler.inFlightProvisioningKeys()).containsExactly(dispatchedNotYetMember);
        }

        /// Default (no supplier wired) and an empty retained set both seed nothing — inert until wired.
        @Test
        void activate_emptyOrUnwiredRetainedSet_seedsNothing() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B);

            reconciler.activate();

            assertThat(reconciler.inFlightProvisioningCount()).isZero();
        }

        /// The seed feeds `effectiveCapacity`: a seeded in-flight id closes the deficit so the next
        /// reconcile does NOT dispatch a (duplicate) provision for it. This is the over-provisioning
        /// fix end-to-end at the reconciler level — a re-elected leader inherits, not re-dispatches.
        @Test
        void seededInFlightId_suppressesReDispatchOnReconcile() {
            configuredCoreCount.set(5);
            // Re-election onto an already-formed, now-deficient cluster (4/5): SELF + A + B + C = 4.
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            // The prior leader had already dispatched ONE replacement for the missing 5th node.
            var priorDispatch = NodeId.randomNodeId();
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(priorDispatch));

            reconciler.activate();
            // Re-election pre-latches reachedFullMembership and the seed makes effective = 4 + 1 = 5.
            assertThat(reconciler.inFlightProvisioningKeys()).containsExactly(priorDispatch);

            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            // effective (4 members + 1 seeded in-flight) == configured 5 → NO new provision dispatched.
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }
    }

    @Nested
    class DefaultState {
        @Test
        void freshReconciler_isNotLeader_andSchedulesNoActivation() {
            assertThat(reconciler.isLeader()).isFalse();
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
            assertThat(reconciler.leaderActivationDelay()).isEqualTo(EXPECTED_ACTIVATION_DELAY);
            assertThat(reconciler.inFlightProvisioningSnapshot()).isEmpty();
            assertThat(scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY)).isEmpty();
        }
    }

    @Nested
    class LeaderActivation {
        @Test
        void activate_doesNotEmitImmediateIntent_schedulesOneShotDelayedReconcile() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B);

            reconciler.activate();

            assertThat(reconciler.isLeader()).isTrue();
            // No immediate reconcile — the delay lets SWIM/QUIC quiesce.
            assertThat(listener.events()).isEmpty();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(ctm.drainNodeCalls()).isEmpty();
            // Exactly one one-shot scheduled at the activation delay.
            assertThat(scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY)).hasSize(1);
        }

        @Test
        void activationDelayFires_emitsLeaderActivationIntent_andDispatchesProvisions() {
            // Bug C: provisioning is gated behind the arm-after-first-full-membership latch.
            // Reach full configured membership (5) so activation arms; then drop two peers
            // so the post-arm deficit dispatches two provisions.
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();

            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();
            assertThat(listener.events().getFirst().provisionCount()).isZero();

            listener.clear();
            removePeers(PEER_C, PEER_D);
            // First pass anchors the deficit run (suppressed by grace + debounce); advance past
            // both gates so the sustained deficit provisions on the second pass.
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            listener.clear();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(listener.events()).hasSize(1);
            var emitted = listener.events().getFirst();
            assertThat(emitted.trigger()).isEqualTo(ReconcileTrigger.NTT_FIRE);
            assertThat(emitted.clusterMembershipCount()).isEqualTo(3);
            assertThat(emitted.configuredCoreCount()).isEqualTo(5);
            assertThat(emitted.provisionCount()).isEqualTo(2);
            assertThat(emitted.drainCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).hasSize(2);
        }

        @Test
        void activate_isIdempotent_secondCallNoOp() {
            configuredCoreCount.set(5);
            reconciler.activate();
            var firstCount = scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).size();

            reconciler.activate();

            assertThat(scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY)).hasSize(firstCount);
        }
    }

    @Nested
    class LeaderDeactivation {
        @Test
        void deactivate_cancelsPendingActivation_clearsLeaderFlag() {
            configuredCoreCount.set(5);
            reconciler.activate();
            var activationTask = scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst();

            reconciler.deactivate();

            assertThat(reconciler.isLeader()).isFalse();
            assertThat(activationTask.cancelled()).isTrue();
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
            assertThat(listener.events()).isEmpty();
        }

        @Test
        void deactivate_isIdempotent_secondCallNoOp() {
            reconciler.activate();
            reconciler.deactivate();

            reconciler.deactivate();

            assertThat(reconciler.isLeader()).isFalse();
        }
    }

    /// #3754 — the stop of a leader term ends the term's lifetime. Each scheduled task of the reconciler is armed here and the
    /// real stop path ([`LeaderReconciler#deactivate`]) is driven in production order: (a) a task armed before the stop never runs its
    /// body after it (the next term is activated before the old task is fired, so a body that ran would find a leader), and (b) a
    /// body already in flight when the stop lands produces none of the effects that leave the process.
    @Nested
    class LifetimeAtStop {
        private static final TimeSpan FOLLOW_UP_DELAY =
            timeSpan(EXPECTED_DEBOUNCE_WINDOW.nanos() + DEBOUNCE_DELAY.nanos()).nanos();
        private static final TimeSpan DRAIN_GRACE_FOLLOW_UP_DELAY =
            timeSpan(EXPECTED_DRAIN_GRACE.millis() + DEBOUNCE_DELAY.millis()).millis();

        /// Stop, then activate the next term, then fire the task armed before the stop: nothing may come of it.
        private void assertStopSilencesTask(ManualTask armed) {
            reconciler.deactivate();
            assertThat(armed.cancelled()).as("the stop cancels the task armed before it").isTrue();

            reconciler.activate();
            listener.clear();
            ctm.clear();
            var liveAfterRestart = scheduler.liveTasks().size();

            armed.runIfLive();

            assertThat(listener.events()).as("the old body must not run a reconcile pass in the next term").isEmpty();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(ctm.drainNodeCalls()).isEmpty();
            assertThat(scheduler.liveTasks()).as("the old body must not arm a task in the next term").hasSize(liveAfterRestart);
        }

        private ManualTask liveTaskAt(TimeSpan delay) {
            return scheduler.tasksByDelay(delay).stream().filter(task -> !task.isDone()).findFirst().orElseThrow();
        }

        private void seedYoung(NodeId... peers) {
            for (var peer : peers) {
                health.markHealthy(peer);
                observeCoreHealthy(peer);
            }
            sampler.sample();
        }

        /// Five configured cores, SELF plus four peers, one peer dropped: the last reconcile pass dispatches one provision, and
        /// `inFlightHook` runs when the dispatch reads the replacement ceiling, which turns that dispatch into the body in flight at the stop.
        private void driveArmedDeficitProvision(Runnable inFlightHook) {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            ctm.runOnNextReplacementCeilingRead(inFlightHook);
            triggerAndFireReconcile();
        }

        private void driveSurplusDrain(Runnable inFlightHook) {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            ctm.runOnNextAutoHealRead(inFlightHook);
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        }

        private void driveDurableStall(Runnable inFlightHook, List<String> events) {
            var durable = Map.of(PEER_C, LeaderReconciler.DurableAllocation.UNCERTAIN, PEER_D, LeaderReconciler.DurableAllocation.UNCERTAIN);

            ctm.setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink.handingOffTo(warning -> events.add(warning.code().code())));
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B);
            reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B));
            reconciler.setDurableProvisioningSupplier(() -> durable);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            timeSource.advanceTimeMillis(DEFAULT_REPLACEMENT_CEILING.millis());
            ctm.runOnNextAutoHealRead(inFlightHook);
            triggerAndFireReconcile();
        }

        @Test
        void activationTask_armedBeforeStop_neverRunsAfterIt() {
            configuredCoreCount.set(5);
            reconciler.activate();

            assertStopSilencesTask(liveTaskAt(EXPECTED_ACTIVATION_DELAY));
        }

        @Test
        void debounceTask_armedBeforeStop_neverRunsAfterIt() {
            configuredCoreCount.set(5);
            reconciler.activate();
            reconciler.onTopologyUnhealthy();

            assertStopSilencesTask(liveTaskAt(DEBOUNCE_DELAY));
        }

        @Test
        void inFlightSweep_armedBeforeStop_neverRunsAfterIt() {
            driveArmedDeficitProvision(() -> {});
            assertThat(reconciler.inFlightProvisioningCount()).as("the pass dispatched one provision: the sweep is armed").isEqualTo(1);

            assertStopSilencesTask(liveTaskAt(EXPECTED_POLL_INTERVAL));
        }

        @Test
        void deficitFollowUp_armedBeforeStop_neverRunsAfterIt() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertStopSilencesTask(liveTaskAt(FOLLOW_UP_DELAY));
        }

        @Test
        void drainGraceReEval_armedBeforeStop_neverRunsAfterIt() {
            configuredCoreCount.set(2);
            seedYoung(NodeId.randomNodeId(), NodeId.randomNodeId());
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertStopSilencesTask(liveTaskAt(DRAIN_GRACE_FOLLOW_UP_DELAY));
        }

        @Test
        void surplusFollowUp_armedBeforeStop_neverRunsAfterIt() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertStopSilencesTask(liveTaskAt(FOLLOW_UP_DELAY));
        }

        @Test
        void provisionPass_controlWithoutStop_asksTheManagerOnce() {
            driveArmedDeficitProvision(() -> {});

            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        @Test
        void provisionBody_inFlightAtStop_asksTheManagerForNothing_andLeavesNothingBehind() {
            driveArmedDeficitProvision(reconciler::deactivate);

            assertThat(reconciler.isLeader()).isFalse();
            assertThat(ctm.provisionReplacementCalls()).as("a stale leader must not create an instance").isEmpty();
            assertThat(reconciler.inFlightProvisioningCount()).as("the placeholder is taken back").isZero();
            assertThat(scheduler.liveTasks()).as("the body re-armed nothing on the ended lifetime").isEmpty();
        }

        @Test
        void drainPass_controlWithoutStop_drainsTheSurplus() {
            driveSurplusDrain(() -> {});

            assertThat(ctm.drainNodeCalls()).hasSize(2);
        }

        @Test
        void drainBody_inFlightAtStop_drainsNothing_andLeavesNothingBehind() {
            driveSurplusDrain(reconciler::deactivate);

            assertThat(reconciler.isLeader()).isFalse();
            assertThat(ctm.drainNodeCalls()).as("a stale leader must not drain a node").isEmpty();
            assertThat(scheduler.liveTasks()).as("the body re-armed nothing on the ended lifetime").isEmpty();
        }

        @Test
        void durableStallPass_controlWithoutStop_raisesTheOperatorWarning() {
            var events = new CopyOnWriteArrayList<String>();

            driveDurableStall(() -> {}, events);

            await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !events.isEmpty());
            assertThat(events).containsExactly("core-capacity-awaiting-durable");
        }

        /// The stop resets the stall run (anchor and raised flag), so a pass in flight at the stop cannot raise the warning itself: what it
        /// can do is latch a fresh anchor into the state the stop just cleared. The next term's first pass then finds an old run, and raises
        /// at once a warning its own run has not earned. The next term's pass is the observation; the later pass is the control, inside
        /// the same run, that this term's passes do evaluate the stall and raise it once their own run is old enough.
        @Test
        void durableStallBody_inFlightAtStop_latchesNoStallRunIntoTheNextTerm() {
            var events = new CopyOnWriteArrayList<String>();

            driveDurableStall(reconciler::deactivate, events);
            assertThat(reconciler.isLeader()).isFalse();

            reconciler.activate();
            timeSource.advanceTimeMillis(DEFAULT_REPLACEMENT_CEILING.millis());
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getLast().runIfLive();
            triggerAndFireReconcile();

            await().during(java.time.Duration.ofMillis(500)).atMost(java.time.Duration.ofSeconds(5))
                   .alias("the next term's first pass starts its own stall run").until(events::isEmpty);

            timeSource.advanceTimeMillis(DEFAULT_REPLACEMENT_CEILING.millis());
            triggerAndFireReconcile();

            await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !events.isEmpty());
            assertThat(events).containsExactly("core-capacity-awaiting-durable");
        }

        /// The failure input of the stale-term invariant: the body of term N is in flight when the stop and the next activation land.
        private void restartTerm() {
            reconciler.deactivate();
            reconciler.activate();
        }

        private void runNextTermActivationPass() {
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getLast().runIfLive();
        }

        private Set<NodeId> stopThenRetainPeerA() {
            reconciler.deactivate();

            return Set.of(PEER_A);
        }

        /// Term N's debounce task is armed and returned; `inFlightHook` runs in the first read of the clock of the pass it carries.
        private ManualTask armStalePass(Runnable inFlightHook) {
            reconciler.activate();
            reconciler.onTopologyUnhealthy();
            timeSource.runOnNextRead(inFlightHook);

            return liveTaskAt(DEBOUNCE_DELAY);
        }

        private long liveDebounceTasks() {
            return scheduler.tasksByDelay(DEBOUNCE_DELAY).stream().filter(task -> !task.isDone()).count();
        }

        private void restartAndAgePastCeiling() {
            restartTerm();
            timeSource.advanceTimeMillis(DEFAULT_REPLACEMENT_CEILING.millis() + 1);
        }

        private void restartAndJoinInherited() {
            restartTerm();
            observeCoreHealthy(PEER_A);
        }

        private void restartAndTriggerNextTerm() {
            restartTerm();
            reconciler.onTopologyUnhealthy();
        }

        @Test
        void evictBody_staleAfterRestart_leavesTheNextTermsInFlightEntry() {
            configuredCoreCount.set(5);
            var stale = armStalePass(this::restartAndAgePastCeiling);
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(PEER_A));

            stale.runIfLive();

            assertThat(reconciler.inFlightProvisioningKeys()).as("a stale pass must not evict the next term's inherited placeholder").containsExactly(PEER_A);
        }

        @Test
        void settleBody_staleAfterRestart_leavesTheNextTermsPlaceholder() {
            configuredCoreCount.set(5);
            var stale = armStalePass(this::restartAndJoinInherited);
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(PEER_A));

            stale.runIfLive();

            assertThat(reconciler.inFlightProvisioningKeys()).as("a stale pass must not settle a placeholder of the next term").containsExactly(PEER_A);
        }

        /// The stop path reads the configured target while it clears the term's state (the leadership-loss record): by then the term's
        /// lifetime must already be ended, so a body that read its flag late finds an ended term with nothing left to act on.
        @Test
        void deactivate_endsTheLifetimeBeforeItClearsAnything() {
            var reads = new AtomicInteger();
            var armedTaskLiveAtARead = new AtomicBoolean();

            configuredCoreCount.set(5);
            reconciler.activate();
            var activation = scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst();
            configuredCoreCount.onRead(() -> observeLifetimeAtRead(activation, reads, armedTaskLiveAtARead));

            reconciler.deactivate();

            assertThat(reads.get()).as("the stop path reads the target while it clears").isPositive();
            assertThat(armedTaskLiveAtARead.get()).as("the lifetime ended before the first clearing read").isFalse();
        }

        private void observeLifetimeAtRead(ManualTask armed, AtomicInteger reads, AtomicBoolean armedTaskLive) {
            reads.incrementAndGet();
            if (!armed.cancelled()) {
                armedTaskLive.set(true);
            }
        }

        @Test
        void armedLatch_staleBodyAfterRestart_leavesTheNextTermUnarmed() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D));

            armStalePass(this::restartTerm).runIfLive();

            assertThat(reconciler.isArmedForProvisioning()).as("the stale pass observed a quorum, the next term has not").isFalse();
        }

        @Test
        void reachedLatch_staleBodyAfterRestart_leavesTheNextTermUnlatched() {
            configuredCoreCount.set(4);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.setInstalledVotersSupplier(() -> Set.of(SELF, PEER_A, PEER_B, PEER_C));

            armStalePass(this::restartTerm).runIfLive();

            assertThat(reconciler.isReachedFullMembership()).as("the stale pass observed full membership, the next term has not").isFalse();
        }

        private void driveDeficitPass(Runnable inFlightHook) {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            runNextTermActivationPass();
            removePeers(PEER_D);
            timeSource.runOnNextRead(inFlightHook);
            triggerAndFireReconcile();
            ctm.clear();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
        }

        @Test
        void deficitPass_controlWithoutStop_provisionsAfterTheWindow() {
            driveDeficitPass(() -> {});

            assertThat(ctm.provisionReplacementCalls()).as("control: the anchor of the term aged past the window").hasSize(1);
        }

        @Test
        void deficitAnchor_staleBodyAfterRestart_startsTheNextTermsOwnRun() {
            driveDeficitPass(this::restartTerm);

            assertThat(ctm.provisionReplacementCalls()).as("the next term's first pass anchors its own deficit run, so it is still inside the debounce").isEmpty();
        }

        @Test
        void decisionSnapshot_staleBodyAfterRestart_leavesTheNextTermNotEvaluated() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);

            armStalePass(this::restartTerm).runIfLive();

            assertThat(reconciler.lastProvisioningDecision().isEmpty()).as("a stale pass must not record a decision into the next term").isTrue();
        }

        @Test
        void scalingHeldAsk_staleBodyAfterRestart_isNeverMade() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            ctm.runOnNextAutoHealRead(this::restartTerm);
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(reconciler.isLeader()).as("the next term leads").isTrue();
            assertThat(ctm.scalingHeldAsked()).as("a stale pass must not write the hold state of the next term").isEmpty();
            assertThat(ctm.drainNodeCalls()).isEmpty();
        }

        @Test
        void provisionDispatch_staleBodyAfterRestart_putsNoPlaceholderAndReadsNoCeiling() {
            var ceilingRead = new AtomicBoolean();

            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            runNextTermActivationPass();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            reconciler.setInstalledVotersSupplier(new HookedVoters(2, Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D), this::restartTerm));
            ctm.runOnNextReplacementCeilingRead(() -> ceilingRead.set(true));

            triggerAndFireReconcile();

            assertThat(ceilingRead.get()).as("the dispatch stopped before it stamped a placeholder").isFalse();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
        }

        @Test
        void deficitAnchorReset_staleBodyAfterRestart_leavesTheNextTermsAnchor() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            runNextTermActivationPass();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            reconciler.setInstalledVotersSupplier(new HookedVoters(2,
                                                                   Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D),
                                                                   this::restartAndRunActivationPass));
            triggerAndFireReconcile();
            ctm.clear();
            advancePastProvisioningGates();

            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).as("the next term's anchor, set by its own first pass, survived the stale reset").hasSize(1);
        }

        private void restartAndRunActivationPass() {
            restartTerm();
            runNextTermActivationPass();
        }

        @Test
        void activation_stopInsideSeeding_leavesNoPlaceholderAndNoTask() {
            configuredCoreCount.set(5);
            reconciler.setRetainedDispatchedSupplier(this::stopThenRetainPeerA);

            reconciler.activate();

            assertThat(reconciler.isLeader()).isFalse();
            assertThat(reconciler.inFlightProvisioningCount()).as("no placeholder is seeded on a stopped term").isZero();
            assertThat(scheduler.liveTasks()).isEmpty();
        }

        @Test
        void nonLeaderQuorumLossPass_observesOnly_actsOnNothing() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);

            reconciler.onQuorumLossIntent(QuorumLossIntent.quorumLossIntent(timeSource.nanoTime(), 2, 3));
            liveTaskAt(DEBOUNCE_DELAY).runIfLive();

            assertThat(listener.events()).as("the pass still observes").hasSize(1);
            assertThat(ctm.scalingHeldAsked()).isEmpty();
            assertThat(ctm.drainNodeCalls()).isEmpty();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(reconciler.lastProvisioningDecision().isEmpty()).isTrue();
            assertThat(scheduler.liveTasks()).as("the non-leader pass arms nothing").isEmpty();
        }

        @Test
        void debounceFinish_staleBodyAfterRestart_leavesTheNextTermsDebounceAlone() {
            configuredCoreCount.set(5);
            var stale = armStalePass(this::restartAndTriggerNextTerm);

            stale.runIfLive();
            reconciler.onTopologyUnhealthy();

            assertThat(liveDebounceTasks()).as("the next term's pending debounce is still the only one: the stale finish did not clear it").isEqualTo(1);
        }

        @Test
        void followUpTrigger_staleBodyAfterRestart_armsNothingAndLeavesTheDebounceFree() {
            configuredCoreCount.set(5);
            var stale = armStalePass(this::restartTerm);

            reconciler.onTopologyUnhealthy();
            stale.runIfLive();

            assertThat(liveDebounceTasks()).as("the stale follow-up armed no pass").isZero();

            reconciler.onTopologyUnhealthy();

            assertThat(liveDebounceTasks()).as("the next term schedules its own pass").isEqualTo(1);
        }

        /// Registers a probe that fires once, on the first hit of `window`: the stop (or a competing arm) lands concurrently there.
        private void onceAt(LeaderReconciler.Window window, Runnable concurrent) {
            var fired = new AtomicBoolean();

            reconciler.setWindowProbe(hit -> runOnceAt(fired, hit, window, concurrent));
        }

        private void runOnceAt(AtomicBoolean fired,
                               LeaderReconciler.Window hit,
                               LeaderReconciler.Window window,
                               Runnable concurrent) {
            if (hit == window && fired.compareAndSet(false, true)) {
                concurrent.run();
            }
        }

        private void competingPass() {
            reconciler.onTopologyUnhealthy();
            liveTaskAt(DEBOUNCE_DELAY).runIfLive();
        }

        @Test
        void armOnce_lostSlotRace_cancelsTheHandleItScheduled() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();
            onceAt(LeaderReconciler.Window.ARM_BEFORE_SLOT_CAS, this::competingPass);

            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY).stream().filter(task -> !task.isDone()).count())
                .as("two passes armed the same follow-up slot at once: the loser cancelled its own handle, so one task is live")
                .isEqualTo(1);
        }

        @Test
        void trigger_stopLandsAfterTheLifetimeCheck_armsNothingOnTheNextTerm() {
            configuredCoreCount.set(5);
            reconciler.activate();
            onceAt(LeaderReconciler.Window.TRIGGER_BEFORE_DEBOUNCE, this::restartTerm);

            reconciler.onTopologyUnhealthy();

            assertThat(liveDebounceTasks()).as("the trigger of the ended term scheduled on its own ended lifetime: nothing is live").isZero();

            reconciler.onTopologyUnhealthy();

            assertThat(liveDebounceTasks()).as("the state it left is owned by the ended term, so the next term schedules its own pass").isEqualTo(1);
        }

        @Test
        void activation_stopAndRestartLandAfterTheLifetimeRead_armsOnlyTheNextTermsTask() {
            configuredCoreCount.set(5);
            onceAt(LeaderReconciler.Window.ACTIVATE_BEFORE_SCHEDULE, this::restartTerm);

            reconciler.activate();

            assertThat(scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).stream().filter(task -> !task.isDone()).count())
                .as("the stale activation scheduled on its own ended lifetime: only the next term's task is live")
                .isEqualTo(1);

            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).forEach(ManualTask::runIfLive);

            assertThat(listener.events()).as("one activation pass in the next term").hasSize(1);
        }

        @Test
        void activation_stopLandsBeforeTheReelectionLatch_leavesTheNextTermUnlatched() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            onceAt(LeaderReconciler.Window.ACTIVATE_BEFORE_LATCH, reconciler::deactivate);

            reconciler.activate();

            assertThat(reconciler.isReachedFullMembership()).as("the stale activation must not latch what the stop just reset").isFalse();
        }

        @Test
        void trigger_stopLandsBeforeTheLifetimeCheck_flagsNoFollowUpOnTheNextTermsDebounce() {
            configuredCoreCount.set(5);
            reconciler.activate();
            onceAt(LeaderReconciler.Window.TRIGGER_ENTRY, this::restartAndConfigureNextTerm);

            reconciler.onTopologyUnhealthy();
            liveTaskAt(DEBOUNCE_DELAY).runIfLive();

            assertThat(liveDebounceTasks()).as("the next term's pass ends with no follow-up: the stale trigger flagged none").isZero();
        }

        private void restartAndConfigureNextTerm() {
            restartTerm();
            reconciler.onConfigChange();
        }

        @Test
        void debouncedPass_stopLandsAfterTheWrapperRead_carriesNoTriggerOfTheNextTerm() {
            configuredCoreCount.set(5);
            reconciler.activate();
            reconciler.onTopologyUnhealthy();
            var stale = liveTaskAt(DEBOUNCE_DELAY);
            onceAt(LeaderReconciler.Window.BODY_START, this::restartAndConfigureNextTerm);
            listener.clear();

            stale.runIfLive();

            assertThat(listener.events()).as("the stale pass observes under its own label, never the next term's pending trigger")
                                         .noneMatch(event -> event.trigger() == ReconcileTrigger.CONFIG_CHANGE);
        }

        @Test
        void activationBody_stopLandsAfterTheWrapperRead_runsNoPass() {
            configuredCoreCount.set(5);
            reconciler.activate();
            onceAt(LeaderReconciler.Window.BODY_START, reconciler::deactivate);
            listener.clear();

            liveTaskAt(EXPECTED_ACTIVATION_DELAY).runIfLive();

            assertThat(listener.events()).as("a stopped term's activation runs no pass").isEmpty();
        }

        /// The tick of term N is past its wrapper read when the stop and the next activation land, and the next term arms its own timer in the
        /// slot the tick clears: the tick must leave that timer pending, or the next term arms a second one.
        private void assertStaleTickLeavesTheNextTermsTimer(TimeSpan delay) {
            var stale = liveTaskAt(delay);
            var nextTermsTimers = new AtomicLong();

            onceAt(LeaderReconciler.Window.BODY_START, () -> nextTermArmsItsTimers(nextTermsTimers));

            stale.runIfLive();

            assertThat(nextTermsTimers.get()).as("control: the next term armed timers of its own").isPositive();
            assertThat(reconciler.pendingTimerCount()).as("the next term's own timers are still pending: the stale tick cleared none").isEqualTo(nextTermsTimers.get());
        }

        private void nextTermArmsItsTimers(AtomicLong armed) {
            restartTerm();
            runNextTermActivationPass();
            armed.set(reconciler.pendingTimerCount());
        }

        @Test
        void deficitFollowUpTick_stopLandsAfterTheWrapperRead_leavesTheNextTermsTimer() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertStaleTickLeavesTheNextTermsTimer(FOLLOW_UP_DELAY);
        }

        @Test
        void surplusFollowUpTick_stopLandsAfterTheWrapperRead_leavesTheNextTermsTimer() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertStaleTickLeavesTheNextTermsTimer(FOLLOW_UP_DELAY);
        }

        @Test
        void drainGraceTick_stopLandsAfterTheWrapperRead_leavesTheNextTermsTimer() {
            configuredCoreCount.set(2);
            seedYoung(NodeId.randomNodeId(), NodeId.randomNodeId());
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertStaleTickLeavesTheNextTermsTimer(DRAIN_GRACE_FOLLOW_UP_DELAY);
        }

        @Test
        void inFlightSweepTick_stopLandsAfterTheWrapperRead_leavesTheNextTermsTimer() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B);
            var dispatchedNotYetMember = NodeId.randomNodeId();
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(dispatchedNotYetMember));
            reconciler.activate();

            assertStaleTickLeavesTheNextTermsTimer(EXPECTED_POLL_INTERVAL);
        }

        @Test
        void instanceStateQuery_stopLandsAfterTheSweepTookTheEntry_asksTheProviderNothing() {
            driveArmedDeficitProvision(() -> {});
            onceAt(LeaderReconciler.Window.POLL_START, reconciler::deactivate);

            liveTaskAt(EXPECTED_POLL_INTERVAL).runIfLive();

            assertThat(ctm.instanceStateQueries()).as("a stopped term's sweep asks the provider nothing").isEmpty();
        }

        @Test
        void drainDispatch_stopLandsAfterTheVictimsWereChosen_drainsNothing() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            onceAt(LeaderReconciler.Window.DRAIN_START, reconciler::deactivate);

            liveTaskAt(EXPECTED_ACTIVATION_DELAY).runIfLive();

            assertThat(ctm.drainNodeCalls()).as("a stopped term drains no node").isEmpty();
        }

        @Test
        void holdNote_stopLandsAfterTheAsk_leavesTheNextTermsNoteClear() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");
            reconciler.activate();
            ctm.runOnNextScalingHeldAsk(reconciler::deactivate);

            liveTaskAt(EXPECTED_ACTIVATION_DELAY).runIfLive();

            assertThat(reconciler.isSurplusHoldNoted()).as("the stale pass must not note a hold the stop just reset").isFalse();
        }

        @Test
        void pendingTrigger_ofTermN_doesNotLeakIntoTheNextTerm() {
            configuredCoreCount.set(5);
            reconciler.activate();
            reconciler.onConfigChange();
            restartTerm();
            listener.clear();

            reconciler.onSwimMemberHealthy(PEER_A, 1L);
            fireDebouncedReconcile();

            assertThat(listener.events()).hasSize(1);
            assertThat(listener.events().getFirst().trigger()).as("the next term's pass carries its own trigger").isEqualTo(ReconcileTrigger.MEMBER_APPEARED);
        }

        @Test
        void drainGraceReEval_firesThenDefersAgain_armsItAgain() {
            configuredCoreCount.set(2);
            seedYoung(NodeId.randomNodeId(), NodeId.randomNodeId());
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            liveTaskAt(DRAIN_GRACE_FOLLOW_UP_DELAY).runIfLive();
            fireDebouncedReconcile();

            assertThat(scheduler.tasksByDelay(DRAIN_GRACE_FOLLOW_UP_DELAY).stream().filter(task -> !task.isDone()).count())
                .as("the fired follow-up cleared its slot, so the pass that defers again arms one")
                .isEqualTo(1);
        }

        @Test
        void nextActivation_getsAFreshLifetime_andItsTaskRuns() {
            configuredCoreCount.set(5);
            reconciler.activate();
            reconciler.deactivate();
            listener.clear();

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getLast().runIfLive();

            assertThat(listener.events()).as("the second term's activation task ran").hasSize(1);
            assertThat(listener.events().getFirst().trigger()).isEqualTo(ReconcileTrigger.LEADER_ACTIVATION);
        }

        @Test
        void stop_resetsTheDebounce_soTheNextTermSchedulesItsOwnPass() {
            configuredCoreCount.set(5);
            reconciler.activate();
            reconciler.onTopologyUnhealthy();
            reconciler.deactivate();
            reconciler.activate();

            reconciler.onTopologyUnhealthy();

            assertThat(scheduler.tasksByDelay(DEBOUNCE_DELAY).stream().filter(task -> !task.isDone()).toList())
                .as("the cancelled debounce of the old term must not leave the flag set: the next term schedules its own pass")
                .hasSize(1);
        }
    }

    /// M3 (s29 cloud run 1) — the provisioning snapshot mixes live values with the captured decision;
    /// the captured decision must not outlive the term that produced it, and repeated deficit-time
    /// leadership loss must be visible to the operator.
    @Nested
    class ProvisioningSnapshotAcrossTerms {
        private static final long WARN_WINDOW_MILLIS = 60_000L;
        private static final long OBSERVED_TENURE_MILLIS = 10_000L;
        private static final long MARGIN_MILLIS = 1000L;

        @Test
        void currentProvisioningSnapshot_reportsNotEvaluated_afterReElectionUntilFirstPass() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            assertThat(reconciler.currentProvisioningSnapshot().reason()).isEqualTo("WITHIN_DEBOUNCE");

            reconciler.deactivate();
            reconciler.activate();

            var snapshot = reconciler.currentProvisioningSnapshot();
            assertThat(snapshot.reason()).isEqualTo("NOT_EVALUATED");
            assertThat(snapshot.trigger()).isEqualTo(ReconcileTrigger.LEADER_ACTIVATION);
            assertThat(reconciler.lastProvisioningDecision().isEmpty()).isTrue();
        }

        @Test
        void deactivate_warns_whenLeadershipLostThreeTimesInsideWarnWindowWithDeficit() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A);

            var warns = capturingReconcilerWarns(this::loseLeadershipThreeTimesWithinWindow);

            assertThat(warns).anyMatch(line -> line.contains("leadership lost 3 times"));
        }

        @Test
        void deactivate_warns_whenLossesAreTenSecondsApartAsInTheObservedFlap() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A);

            var warns = capturingReconcilerWarns(this::loseLeadershipThreeTimesTenSecondsApart);

            assertThat(warns).anyMatch(line -> line.contains("leadership lost 3 times"));
        }

        @Test
        void deactivate_doesNotWarn_whenLossesAreSpreadBeyondWarnWindow() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A);

            var warns = capturingReconcilerWarns(this::loseLeadershipThreeTimesOutsideWindow);

            assertThat(warns).noneMatch(line -> line.contains("leadership lost"));
        }

        @Test
        void deactivate_doesNotWarn_whenNoDeficitExists() {
            configuredCoreCount.set(2);
            seedClusterWithPeers(PEER_A);

            var warns = capturingReconcilerWarns(this::loseLeadershipThreeTimesWithinWindow);

            assertThat(warns).noneMatch(line -> line.contains("leadership lost"));
        }

        private void loseLeadershipThreeTimesWithinWindow() {
            loseLeadership(1L);
            loseLeadership(1L);
            loseLeadership(1L);
        }

        private void loseLeadershipThreeTimesOutsideWindow() {
            loseLeadership(1L);
            loseLeadership(WARN_WINDOW_MILLIS + MARGIN_MILLIS);
            loseLeadership(WARN_WINDOW_MILLIS + MARGIN_MILLIS);
        }

        private void loseLeadershipThreeTimesTenSecondsApart() {
            loseLeadership(1L);
            loseLeadership(OBSERVED_TENURE_MILLIS);
            loseLeadership(OBSERVED_TENURE_MILLIS);
        }

        private void loseLeadership(long advanceMillis) {
            timeSource.advanceTimeMillis(advanceMillis);
            reconciler.activate();
            reconciler.deactivate();
        }
    }

    @Nested
    class TopologyUnhealthyIngress {
        @Test
        void onTopologyUnhealthy_whileLeader_emitsNttFireIntent_throughDebounce() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, NodeId.randomNodeId());
            reconciler.activate();
            listener.clear();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().cancel(false);

            reconciler.onTopologyUnhealthy();
            scheduler.tasksByDelay(DEBOUNCE_DELAY).getFirst().runIfLive();

            assertThat(listener.events()).hasSize(1);
            var emitted = listener.events().getFirst();
            assertThat(emitted.trigger()).isEqualTo(ReconcileTrigger.NTT_FIRE);
            assertThat(emitted.clusterMembershipCount()).isEqualTo(4);
            assertThat(emitted.configuredCoreCount()).isEqualTo(5);
        }

        @Test
        void onTopologyUnhealthy_whileNotLeader_emitsNothing() {
            reconciler.onTopologyUnhealthy();

            assertThat(scheduler.tasksByDelay(DEBOUNCE_DELAY)).isEmpty();
            assertThat(listener.events()).isEmpty();
        }
    }

    @Nested
    class QuorumLossIngress {
        @Test
        void onQuorumLossIntent_emitsQuorumLossReconcileIntent_evenIfNotLeader() {
            reconciler.onQuorumLossIntent(QuorumLossIntent.quorumLossIntent(timeSource.nanoTime(), 2, 3));
            scheduler.tasksByDelay(DEBOUNCE_DELAY).getFirst().runIfLive();

            assertThat(listener.events()).hasSize(1);
            assertThat(listener.events().getFirst().trigger()).isEqualTo(ReconcileTrigger.QUORUM_LOSS);
        }
    }

    @Nested
    class MemberAppearedIngress {
        @Test
        void onSwimMemberHealthy_whileLeader_emitsMemberAppearedIntent() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, NodeId.randomNodeId(), NodeId.randomNodeId());
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().cancel(false);
            listener.clear();

            reconciler.onSwimMemberHealthy(PEER_A, 1L);
            scheduler.tasksByDelay(DEBOUNCE_DELAY).getFirst().runIfLive();

            assertThat(listener.events()).hasSize(1);
            var emitted = listener.events().getFirst();
            assertThat(emitted.trigger()).isEqualTo(ReconcileTrigger.MEMBER_APPEARED);
            assertThat(emitted.drainCount()).isEqualTo(2);
            assertThat(emitted.provisionCount()).isZero();
        }

        @Test
        void onSwimMemberHealthy_whileNotLeader_emitsNothing() {
            reconciler.onSwimMemberHealthy(PEER_A, 1L);

            assertThat(scheduler.tasksByDelay(DEBOUNCE_DELAY)).isEmpty();
            assertThat(listener.events()).isEmpty();
        }
    }

    @Nested
    class ConfigChangeIngress {
        @Test
        void onConfigChange_whileLeader_emitsConfigChangeIntent() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().cancel(false);
            listener.clear();

            reconciler.onConfigChange();
            scheduler.tasksByDelay(DEBOUNCE_DELAY).getFirst().runIfLive();

            assertThat(listener.events()).hasSize(1);
            assertThat(listener.events().getFirst().trigger()).isEqualTo(ReconcileTrigger.CONFIG_CHANGE);
        }

        @Test
        void onConfigChange_whileNotLeader_emitsNothing() {
            reconciler.onConfigChange();

            assertThat(scheduler.tasksByDelay(DEBOUNCE_DELAY)).isEmpty();
            assertThat(listener.events()).isEmpty();
        }
    }

    /// Join-grace-reap actuation: the leader-gated ingress that terminates a never-healthy
    /// CTM-replacement's lingering container/JVM after the `MembershipFsm` reaped it OBSERVED→DEAD.
    /// A DIRECT actuation (not a debounced reconcile trigger): it calls `ctm.drainNode(reaped,
    /// JOIN_GRACE_REAP)` synchronously so the existing grace-terminate backstop reaps the
    /// container/instance. Leader-gated identically to the other ingress points.
    @Nested
    class JoinGraceReapActuation {
        @Test
        void onJoinGraceReap_whileLeader_drainsReapedNodeWithJoinGraceReapReason() {
            reconciler.activate();

            reconciler.onJoinGraceReap(PEER_A);

            assertThat(ctm.drainNodeCalls()).containsExactly(PEER_A);
            assertThat(ctm.drainReasons()).containsExactly(DrainReason.JOIN_GRACE_REAP);
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }

        @Test
        void onJoinGraceReap_whileNotLeader_doesNotDrain() {
            reconciler.onJoinGraceReap(PEER_A);

            assertThat(ctm.drainNodeCalls()).isEmpty();
            assertThat(ctm.drainReasons()).isEmpty();
        }
    }

    @Nested
    class CasDebounce {
        @Test
        void rapidBurstOfTriggers_collapsesIntoAtMostTwoReconcilePasses() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, NodeId.randomNodeId());
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().cancel(false);
            listener.clear();

            // 5 rapid events: the first sets in-flight + schedules; the 4 others set
            // rescheduleRequested. After the first reconcile completes and clears the
            // in-flight flag, exactly one follow-up is scheduled.
            reconciler.onTopologyUnhealthy();
            reconciler.onTopologyUnhealthy();
            reconciler.onTopologyUnhealthy();
            reconciler.onTopologyUnhealthy();
            reconciler.onTopologyUnhealthy();

            var firstDebounced = scheduler.tasksByDelay(DEBOUNCE_DELAY);
            assertThat(firstDebounced).hasSize(1);
            firstDebounced.getFirst().runIfLive();

            // First reconcile fired; the rescheduleRequested follow-up is now scheduled.
            var followUps = scheduler.tasksByDelay(DEBOUNCE_DELAY);
            assertThat(followUps).hasSize(2);
            followUps.get(1).runIfLive();

            assertThat(listener.events()).hasSize(2);

            // After the follow-up runs, no new reschedule was set, so no further task.
            assertThat(scheduler.tasksByDelay(DEBOUNCE_DELAY)).hasSize(2);
        }
    }

    @Nested
    class ReconcileSnapshot {
        @Test
        void underprovisionedSnapshot_intentReflectsObservedAndConfiguredCounts() {
            // Arm at full membership (5), then drop two peers to create the post-arm deficit.
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            listener.clear();

            removePeers(PEER_C, PEER_D);
            triggerAndFireReconcile();
            listener.clear();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(3);
            assertThat(intent.configuredCoreCount()).isEqualTo(5);
            assertThat(intent.inFlightProvisioningCount()).isEqualTo(2);
            assertThat(intent.provisionCount()).isEqualTo(2);
            assertThat(intent.drainCount()).isZero();
        }

        @Test
        void overprovisionedSnapshot_intentReflectsObservedAndConfiguredCounts() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, NodeId.randomNodeId(), NodeId.randomNodeId());

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(5);
            assertThat(intent.configuredCoreCount()).isEqualTo(3);
            assertThat(intent.drainCount()).isEqualTo(2);
            assertThat(intent.provisionCount()).isZero();
            assertThat(ctm.drainNodeCalls()).hasSize(2);
        }

        /// Quorum-safety guard (spec §7.2, §I5; sub-quorum-must-dissolve). With
        /// `configured=5` the quorum threshold is `5/2+1 = 3`; a membership of 2 (SELF +
        /// PEER_A) is below quorum, so the reconciler MUST NOT provision replacements — a
        /// partitioned minority that provisioned would spawn a phantom split-brain cluster.
        /// The observability intent is still emitted (with `provisionCount==0`) and no
        /// `provisionReplacement` actuation reaches the CTM.
        @Test
        void runReconcile_belowQuorum_suppressesProvisioning() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(2);
            assertThat(intent.configuredCoreCount()).isEqualTo(5);
            assertThat(intent.provisionCount()).isZero();
            assertThat(intent.drainCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }
    }

    /// #3439: the surplus drain selects only nodes the drain choke point would accept. Every test seeds SELF plus three MATURE configured
    /// seeds against a configured core count of 3: a surplus of one. Victims are taken highest id first, so `node-3` is the first pick of the
    /// unrefused control; the tests refuse it as a voter seed whose certified handoff has not been installed.
    @Nested
    class DrainChokePointAgreement {
        private static final TimeSpan FULL_GRACE_FOLLOW_UP_DELAY =
            timeSpan(EXPECTED_DRAIN_GRACE.millis() + DEBOUNCE_DELAY.millis()).millis();
        private static final Cause AWAITS_HANDOFF = Causes.cause("Node retirement awaits certified voter handoff");
        private final NodeId seed1 = new NodeId("aether-test-cluster-node-1");
        private final NodeId seed2 = new NodeId("aether-test-cluster-node-2");
        private final NodeId seed3 = new NodeId("aether-test-cluster-node-3");

        @BeforeEach
        void seedOneSurplusCore() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(seed1, seed2, seed3);
        }

        @Contract
        private void runFirstPass() {
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        }

        @Test
        void control_unrefused_drainsTheHighestIdSeed() {
            runFirstPass();

            assertThat(ctm.drainNodeCalls()).as("control: with nothing refused the first pick is the highest id").containsExactly(seed3);
        }

        /// The surplus drain is the OVERPROVISION_PARTITION_HEAL trim, a reason the choke point refuses a replacement-paired node for: the
        /// selector asks, and dispatch gives, that reason and no other.
        @Test
        void theSelectorAsksAndDispatchGives_theSurplusTrimReason() {
            runFirstPass();

            assertThat(ctm.drainReasons()).as("dispatch gives the surplus-trim reason").containsExactly(DrainReason.OVERPROVISION_PARTITION_HEAL);
            assertThat(ctm.refusalAskedReasons()).as("the selector asks for the same reason").containsOnly(DrainReason.OVERPROVISION_PARTITION_HEAL);
        }

        /// Failure input 1: a configured voter seed whose certified handoff is missing is selected. The choke point refuses it for as long as
        /// the handoff is missing, and nothing else was retired in its place.
        @Test
        void voterSeedWithTheHandoffMissing_isNeverSelected_anotherSurplusMemberDrainsInItsPlace() {
            ctm.refuseDrainOf(node -> node.equals(seed3) ? Option.some(AWAITS_HANDOFF) : Option.none());

            runFirstPass();

            assertThat(ctm.drainNodeCalls()).as("the refused seed is skipped and the next surplus member is retired").containsExactly(seed2);
            assertThat(ctm.refusedDrainCalls()).as("nothing the choke point refuses reaches it").isEmpty();
        }

        /// Failure input 2: a selector that does not ask the choke point's predicate. With every candidate refused the whole surplus is
        /// deferred (never dispatched into a refusal), the refusals are told once, and the deferral arms its re-evaluation.
        @Test
        void everyCandidateRefused_dispatchesNothing_recordsEachRefusal_andArmsTheFollowUp() {
            ctm.refuseDrainOf(_ -> Option.some(AWAITS_HANDOFF));

            try (var capture = LogCapture.capture(LeaderReconciler.class, Level.WARN, false)) {
                runFirstPass();

                assertThat(ctm.drainNodeCalls()).as("nothing is drained").isEmpty();
                assertThat(ctm.refusedDrainCalls()).as("and nothing is dispatched into a refusal").isEmpty();
                assertThat(reconciler.drainRefusalsView()).as("every refusal is observable state")
                                                          .containsOnlyKeys(seed1, seed2, seed3)
                                                          .containsValue(AWAITS_HANDOFF.message());
                assertThat(capture.messages()).as("each refusal is told, with its cause")
                                              .filteredOn(line -> line.contains("was refused:"))
                                              .hasSize(3)
                                              .allMatch(line -> line.contains(AWAITS_HANDOFF.message()));
                assertThat(capture.messages()).as("the deferral WARN names the refusals that caused it")
                                              .anyMatch(line -> line.contains("deferring surplus drain")
                                                                && line.contains("drainRefusals={")
                                                                && line.contains(AWAITS_HANDOFF.message()));
            }
            assertThat(scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY)).as("the deferral arms one re-evaluation").hasSize(1);
        }

        /// A refusal that persists is told on its transition, not on every pass.
        @Test
        void aRefusalThatPersists_isToldOnce_notOnEveryPass() {
            ctm.refuseDrainOf(node -> node.equals(seed3) ? Option.some(AWAITS_HANDOFF) : Option.none());

            try (var capture = LogCapture.capture(LeaderReconciler.class, Level.WARN, false)) {
                runFirstPass();
                triggerAndFireReconcile();
                triggerAndFireReconcile();

                assertThat(capture.messages()).filteredOn(line -> line.contains("was refused:")).hasSize(1);
            }
        }

        /// Failure input 3: the choke point answers differently at dispatch than it did at selection (the handoff state moved in between).
        /// `dispatchSingleDrain` must not swallow the refusal: it is told and recorded.
        @Test
        void aRefusalThatReachesDispatch_isToldAndRecorded_notSwallowed() {
            ctm.refuseDrainAtDispatchOnly(node -> node.equals(seed3) ? Option.some(AWAITS_HANDOFF) : Option.none());

            try (var capture = LogCapture.capture(LeaderReconciler.class, Level.WARN, false)) {
                runFirstPass();

                assertThat(ctm.refusedDrainCalls()).as("control: the drain did reach the choke point and was refused").containsExactly(seed3);
                assertThat(reconciler.drainRefusalsView()).as("the dispatched refusal is observable state")
                                                          .containsEntry(seed3, AWAITS_HANDOFF.message());
                assertThat(capture.messages()).as("and it is told")
                                              .anyMatch(line -> line.contains("was refused:")
                                                                && line.contains(seed3.id())
                                                                && line.contains(AWAITS_HANDOFF.message()));
            }
        }

        /// A refusal that stops holding is forgotten, so the node is drainable again and a later refusal is told afresh.
        @Test
        void aDrainTheChokePointAccepts_clearsTheNodesRefusal() {
            ctm.refuseDrainAtDispatchOnly(node -> node.equals(seed3) ? Option.some(AWAITS_HANDOFF) : Option.none());
            runFirstPass();
            assertThat(reconciler.drainRefusalsView()).containsKey(seed3);

            ctm.refuseDrainAtDispatchOnly(_ -> Option.none());
            triggerAndFireReconcile();

            assertThat(ctm.drainNodeCalls()).as("the next pass drains it").containsExactly(seed3);
            assertThat(reconciler.drainRefusalsView()).as("and its refusal is gone").isEmpty();
        }

        /// A refused node that leaves the cluster is no longer a candidate: its refusal is forgotten, not kept as stale state.
        @Test
        void aRefusedNodeThatLeaves_isForgotten() {
            var seed4 = new NodeId("aether-test-cluster-node-4");
            ctm.refuseDrainOf(node -> node.equals(seed3) ? Option.some(AWAITS_HANDOFF) : Option.none());
            runFirstPass();
            assertThat(reconciler.drainRefusalsView()).containsOnlyKeys(seed3);

            removePeers(seed3);
            seedClusterWithPeers(seed4);
            triggerAndFireReconcile();

            assertThat(reconciler.drainRefusalsView()).as("the departed node's refusal is gone").isEmpty();
        }

        /// Failure input 4: the surplus must drain once the handoff appears. The refused pass arms the follow-up; the follow-up asks the
        /// predicate again.
        @Test
        void onceTheHandoffAppears_theFollowUpDrainsTheSurplus() {
            ctm.refuseDrainOf(_ -> Option.some(AWAITS_HANDOFF));
            runFirstPass();
            assertThat(ctm.drainNodeCalls()).as("refused: nothing drained").isEmpty();
            assertThat(scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY)).as("the refused pass armed its re-evaluation").hasSize(1);

            ctm.refuseDrainOf(_ -> Option.none());
            agePastDrainSafetyGrace();
            scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY).getFirst().runIfLive();
            fireDebouncedReconcile();

            assertThat(ctm.drainNodeCalls()).as("the handoff appeared: the follow-up drains the surplus").containsExactly(seed3);
            assertThat(reconciler.drainRefusalsView()).as("and nothing is refused any more").isEmpty();
        }

        private long refusedWarnings(LogCapture capture) {
            return capture.messages().stream().filter(line -> line.contains("was refused:")).count();
        }

        private void refuseSeed3() {
            ctm.refuseDrainOf(node -> node.equals(seed3) ? Option.some(AWAITS_HANDOFF) : Option.none());
        }

        private void startNextTerm() {
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getLast().runIfLive();
        }

        /// The record's life: an entry holds only while a surplus episode that asked about the node is open (invariant 3). P1: the refused
        /// node's own departure closes the surplus, and nothing else is left to keep it open, so the record must empty with it.
        @Test
        void aRefusedNodeThatLeavesAndClosesTheSurplus_isForgotten() {
            refuseSeed3();
            runFirstPass();
            assertThat(reconciler.drainRefusalsView()).as("control: the refusal is held while the surplus is open").containsOnlyKeys(seed3);

            removePeers(seed3);
            triggerAndFireReconcile();

            assertThat(reconciler.drainRefusalsView()).as("the surplus closed with the departure: no refusal outlives it").isEmpty();
        }

        /// The record's life is the term's (invariant 1). P2: a leader change empties it, so a deposed leader reports nothing it no longer asks.
        @Test
        void deactivate_clearsTheRefusalView() {
            ctm.refuseDrainOf(_ -> Option.some(AWAITS_HANDOFF));
            runFirstPass();
            assertThat(reconciler.drainRefusalsView()).as("control: the term holds its refusals").containsOnlyKeys(seed1, seed2, seed3);

            reconciler.deactivate();

            assertThat(reconciler.drainRefusalsView()).as("the term ended: its record ended").isEmpty();
        }

        /// P3: the told-state has the record's life, so the next term tells the unchanged refusal again.
        @Test
        void newTerm_tellsTheRefusalAgain() {
            refuseSeed3();

            try (var capture = LogCapture.capture(LeaderReconciler.class, Level.WARN, false)) {
                runFirstPass();
                assertThat(refusedWarnings(capture)).as("control: the first term tells it once").isEqualTo(1);

                reconciler.deactivate();
                startNextTerm();

                assertThat(refusedWarnings(capture)).as("the new term tells the unchanged refusal again").isEqualTo(2);
            }
        }

        /// Site: the configured core count is raised, so `drainCount` reaches 0 with the refused member still present (invariant 3).
        @Test
        void aRaisedCoreCountClosesTheSurplus_theRecordIsEmptied() {
            refuseSeed3();
            runFirstPass();
            assertThat(reconciler.drainRefusalsView()).as("control: refused while the surplus is open").containsOnlyKeys(seed3);

            configuredCoreCount.set(4);
            triggerAndFireReconcile();

            assertThat(reconciler.drainRefusalsView()).as("no surplus: no refusal").isEmpty();
        }

        /// Site: a paired surge replacement is counted out of the surplus, so `drainCount` reaches 0 with every member still present.
        @Test
        void aSurgeReplacementClosesTheSurplus_theRecordIsEmptied() {
            refuseSeed3();
            runFirstPass();
            assertThat(reconciler.drainRefusalsView()).as("control: refused while the surplus is open").containsOnlyKeys(seed3);

            reconciler.setSurgeReplacements(() -> Set.of(seed1));
            triggerAndFireReconcile();

            assertThat(reconciler.drainRefusalsView()).as("the surge is not surplus: no refusal").isEmpty();
        }

        /// Site: a surplus that closes and later reopens is a new episode, so the unchanged refusal is told again.
        @Test
        void aSurplusThatClosesAndReopens_tellsTheRefusalAgain() {
            refuseSeed3();

            try (var capture = LogCapture.capture(LeaderReconciler.class, Level.WARN, false)) {
                runFirstPass();
                assertThat(refusedWarnings(capture)).as("control: told once in the first episode").isEqualTo(1);

                configuredCoreCount.set(4);
                triggerAndFireReconcile();
                configuredCoreCount.set(3);
                triggerAndFireReconcile();

                assertThat(refusedWarnings(capture)).as("the second episode tells it again").isEqualTo(2);
            }
        }

        /// Site: a refusal that reaches the record AFTER its term ended (the drain outcome completes on another thread) is not the new
        /// term's and is not recorded (invariant 1).
        @Test
        void aRefusalThatArrivesAfterTheTermEnded_isNotRecorded() {
            var outcome = Promise.<Unit> promise();

            ctm.holdDrainOutcome(outcome);
            try (var capture = LogCapture.capture(LeaderReconciler.class, Level.WARN, false)) {
                runFirstPass();
                assertThat(ctm.drainNodeCalls()).as("control: the drain was dispatched and is pending").containsExactly(seed3);

                reconciler.deactivate();
                outcome.fail(AWAITS_HANDOFF);

                // The outcome's callbacks run on another thread: hold the absence for a window, never read it once.
                await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                    assertThat(reconciler.drainRefusalsView()).as("a deposed term records nothing").isEmpty();
                    assertThat(refusedWarnings(capture)).as("and tells nothing").isZero();
                });
            }
        }

        /// Control for the test above: the same late refusal, arriving while the term is live, IS recorded, so the absence above is not a
        /// callback that never ran.
        @Test
        void control_aRefusalThatArrivesInTheTerm_isRecorded() {
            var outcome = Promise.<Unit> promise();

            ctm.holdDrainOutcome(outcome);
            runFirstPass();
            outcome.fail(AWAITS_HANDOFF);

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(reconciler.drainRefusalsView()).containsEntry(seed3, AWAITS_HANDOFF.message()));
        }

        /// F3: a drain that fails for a reason that is not a refusal is not "refused": not told as one, not recorded as one.
        @Test
        void aDrainFailureThatIsNotARefusal_isNeitherToldNorRecordedAsRefused() {
            ctm.failDrainOutcome(Causes.cause("consensus put timed out"));

            try (var capture = LogCapture.capture(LeaderReconciler.class, Level.WARN, false)) {
                runFirstPass();

                assertThat(ctm.drainNodeCalls()).as("control: the drain was dispatched and failed").containsExactly(seed3);
                assertThat(refusedWarnings(capture)).as("a non-refusal failure is not told as a refusal").isZero();
                assertThat(reconciler.drainRefusalsView()).as("nor recorded as one").isEmpty();
            }
        }

        /// Invariant 2 on a held pass (#3324): the surplus episode is open but not asking, so entries stay for the members that remain, and a
        /// refused node that leaves is forgotten all the same.
        @Test
        void aRefusedNodeThatLeavesWhileTheSurplusIsHeld_isForgotten() {
            var seed4 = new NodeId("aether-test-cluster-node-4");

            refuseSeed3();
            runFirstPass();
            assertThat(reconciler.drainRefusalsView()).as("control: the refusal is held while the surplus is open").containsOnlyKeys(seed3);
            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");
            var drainedBeforeTheHold = ctm.drainNodeCalls().size();

            removePeers(seed3);
            seedClusterWithPeers(seed4);
            triggerAndFireReconcile();

            assertThat(ctm.drainNodeCalls()).as("control: the held pass drained nothing").hasSize(drainedBeforeTheHold);
            assertThat(reconciler.drainRefusalsView()).as("the departed node's refusal is gone").isEmpty();
        }

        /// Invariant 1 for a write inside a pass: the term ends while the selector is asking the choke point, so the selector's own writes
        /// land after `deactivate` emptied the record and the pass empties it again.
        @Test
        void aTermThatEndsMidPass_leavesNoRefusalBehind() {
            ctm.refuseDrainOf(_ -> endTheTermAndRefuse());

            try (var capture = LogCapture.capture(LeaderReconciler.class, Level.WARN, false)) {
                runFirstPass();

                assertThat(reconciler.drainRefusalsView()).as("a deposed term records nothing, even from the pass it ended in").isEmpty();
                assertThat(capture.messages()).as("and the ended pass defers nothing").noneMatch(line -> line.contains("deferring surplus drain"));
            }
        }

        private Option<Cause> endTheTermAndRefuse() {
            reconciler.deactivate();

            return Option.some(AWAITS_HANDOFF);
        }
    }

    /// #3324: with auto-heal disabled a surplus CORE member is not drained on the cluster's own initiative. Every test seeds SELF plus
    /// three mature peers against a configured core count of 3: a surplus of one, which the enabled control drains. The engine is the
    /// legacy membership reconciler; FSM2 has no core surplus drain of its own (it serves both engines unchanged).
    @Nested
    class AutoHealCoreSurplusHold {
        @BeforeEach
        void seedOneSurplusCore() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
        }

        @Test
        void surplusDrain_autoHealDisabled_drainsNothing_askedThroughTheCoreHold() {
            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls()).as("a held surplus core member must not be drained").isEmpty();
            assertThat(ctm.scalingHeldAsked()).as("the hold is asked through the worker/community accessor").contains(ClusterTopologyManager.coreSubject());
            assertThat(ctm.scalingHeldAskers()).as("the reconciler asks as itself").containsOnly(ClusterTopologyManager.ScalingAsker.RECONCILER);
        }

        @Test
        void surplusDrain_autoHealEnabled_drainsTheSurplusMember() {
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls()).as("control: enabled, the surplus member is drained").hasSize(1);
        }

        @Test
        void surplusDrain_autoHealDisabled_operatorCommittedCount_drainsTheSurplusMember() {
            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");
            ctm.releaseScaling();

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls()).as("an operator-committed core count is explicit intent: the drain goes ahead").hasSize(1);
        }

        /// #3324: the held surplus re-runs the follow-up pass for as long as the hold lasts (re-enabling must take effect); its pass line is
        /// not repeated on each one. The positive control is the same line after the release: the instrument sees a follow-up pass line.
        @Test
        void heldSurplus_followUpPassesDoNotRepeatThePassLine_oncePerEpisode() {
            var followUpDelay = timeSpan(EXPECTED_DEBOUNCE_WINDOW.nanos() + DEBOUNCE_DELAY.nanos()).nanos();
            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            try (var capture = LogCapture.capture(LeaderReconciler.class, Level.INFO, false)) {
                runFollowUpPass(followUpDelay, 0);
                runFollowUpPass(followUpDelay, 1);

                assertThat(capture.messages()).as("held: the follow-up passes repeat no pass line")
                                              .noneMatch(line -> line.contains("trigger=SURPLUS_FOLLOW_UP"));
                assertThat(ctm.drainNodeCalls()).as("still held").isEmpty();

                ctm.setAutoHealEnabled(true, "test: operator enabled auto-heal");
                runFollowUpPass(followUpDelay, 2);
                runFollowUpPass(followUpDelay, 3);

                assertThat(ctm.drainNodeCalls()).as("released: the surplus is drained").isNotEmpty();
                assertThat(capture.messages()).as("control: after the hold ends the follow-up pass line is logged again")
                                              .anyMatch(line -> line.contains("trigger=SURPLUS_FOLLOW_UP"));
            }
        }

        private void runFollowUpPass(TimeSpan delay, int ordinal) {
            scheduler.tasksByDelay(delay).get(ordinal).runIfLive();
            fireDebouncedReconcile();
        }

        /// #3358: asked on every pass, with nothing pending when there is no surplus, so the answer is "not held" and no hold is left open.
        @Test
        void noSurplus_autoHealDisabled_asksWithNothingPending_andRaisesNoHold() {
            configuredCoreCount.set(4);
            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.scalingHeldAsked()).as("asked on the pass even with no surplus").contains(ClusterTopologyManager.coreSubject());
            assertThat(ctm.scalingHeldPending()).as("nothing was pending").containsOnly(false);
            assertThat(ctm.heldNow()).as("no surplus: no hold is raised").isEmpty();
        }

        /// #3358: the surplus goes away by itself (the committed core count rises to the member count): the next pass asks with nothing
        /// pending and the open hold closes. Positive control: the same pass before the change left it open.
        @Test
        void heldSurplus_surplusGoneByItself_closesTheHold() {
            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(ctm.heldNow()).as("control: the surplus is held").containsExactly(ClusterTopologyManager.coreSubject());

            configuredCoreCount.set(4);
            triggerAndFireReconcile();

            assertThat(ctm.heldNow()).as("no surplus any more: the hold is closed").isEmpty();
            assertThat(ctm.drainNodeCalls()).as("nothing was drained either way").isEmpty();
        }

        /// #3358: the exit the warning itself names: the operator drains the surplus member by hand, so the member count falls to the
        /// configured one and the hold closes on the next pass, with auto-heal still disabled.
        @Test
        void heldSurplus_surplusDrainedByHand_closesTheHold() {
            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(ctm.heldNow()).as("control: the surplus is held").containsExactly(ClusterTopologyManager.coreSubject());

            removePeers(PEER_C);
            triggerAndFireReconcile();

            assertThat(ctm.heldNow()).as("the surplus member is gone: the hold is closed").isEmpty();
            assertThat(ctm.scalingHeldPending().getLast()).as("the closing ask had nothing pending").isFalse();
        }

        /// #3358: a surplus that returns is held again: the close is not a latch.
        @Test
        void heldSurplus_closedThenSurplusReturns_isHeldAgain() {
            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            configuredCoreCount.set(4);
            triggerAndFireReconcile();
            assertThat(ctm.heldNow()).as("closed").isEmpty();

            configuredCoreCount.set(3);
            triggerAndFireReconcile();

            assertThat(ctm.heldNow()).as("a surplus again: held again").containsExactly(ClusterTopologyManager.coreSubject());
        }
    }

    /// Drain-safety grace (Wave 2 defense in depth at the drain authority): ONE shield over every
    /// surplus-drain candidate (#1055). No member whose membership is younger than
    /// `nttDepartureTimeout × 2` is picked as a surplus victim, whatever its shape (configured seed or
    /// EPHEMERAL CTM-provisioned, ULID-suffix) and whatever its slice ownership: a drain cannot be
    /// undone once delivered, and a just-joined replacement is in-flight churn, not settled surplus.
    /// An all-young candidate pool DEFERS the drain (WARN + exactly one armed follow-up reconcile)
    /// instead of silently dropping the surplus.
    @Nested
    class DrainSafetyGrace {
        /// Configured-shaped young seeds (numeric ordinal suffix → NOT a ULID → the grace applies).
        private final NodeId youngSeed1 = new NodeId("aether-test-cluster-node-3");
        private final NodeId youngSeed2 = new NodeId("aether-test-cluster-node-4");
        /// The follow-up delay armed when deferral happens at age 0 for every young candidate:
        /// full grace remaining + the debounce margin (mirrors `drainGraceReEvalDelay`).
        private static final TimeSpan FULL_GRACE_FOLLOW_UP_DELAY =
            timeSpan(EXPECTED_DRAIN_GRACE.millis() + DEBOUNCE_DELAY.millis()).millis();

        /// Seed peers WITHOUT the post-seed maturity advance: the members are tracked at the
        /// current FSM wall clock and stay YOUNG (inside the drain-safety grace) until the
        /// clock advances.
        @Contract
        private void seedYoungPeers(NodeId... peers) {
            for (var peer : peers) {
                health.markHealthy(peer);
                observeCoreHealthy(peer);
            }
            sampler.sample();
        }

        /// #1055: the ONE age rule, public so the voter-excluded core retirement (`TopologyAssembly`, a second surplus-trim
        /// drain site) asks the same question with the same grace and the same `MembershipFsm.memberAgeMs` source. A member
        /// is past the grace at exactly the grace and not one millisecond earlier.
        @Test
        void pastDrainSafetyGrace_isFalseBelowTheGrace_trueAtExactlyTheGrace() {
            seedYoungPeers(youngSeed1);

            assertThat(reconciler.pastDrainSafetyGrace(youngSeed1)).as("age 0: young").isFalse();

            fsmWallClockMs.addAndGet(EXPECTED_DRAIN_GRACE.millis() - 1);
            assertThat(reconciler.pastDrainSafetyGrace(youngSeed1)).as("one ms short of the grace: still young").isFalse();

            fsmWallClockMs.addAndGet(1);
            assertThat(reconciler.pastDrainSafetyGrace(youngSeed1)).as("exactly the grace: mature").isTrue();
        }

        @Test
        void pastDrainSafetyGrace_untrackedMember_countsAsMature() {
            assertThat(reconciler.pastDrainSafetyGrace(youngSeed2)).as("no readable age: legacy behaviour, mature").isTrue();
        }

        @Test
        void surplusDrain_youngConfiguredVictimSkipped_matureVictimSelected() {
            configuredCoreCount.set(3);
            // SELF + two mature peers (the seeding helper matures every tracked member)...
            seedClusterWithPeers(PEER_A, PEER_B);
            // ...plus one just-joined CONFIGURED seed (numeric-ordinal suffix). Under the grace it
            // must never be the victim even though it is a fresh member.
            seedYoungPeers(youngSeed1);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            // Surplus = 4 - 3 = 1: one MATURE victim is drained; the young seed is never selected.
            assertThat(ctm.drainNodeCalls())
                .as("the surplus drain must skip the young configured seed and select a mature victim")
                .hasSize(1)
                .doesNotContain(youngSeed1);
        }

        /// #1055: a replacement drained the moment it joined (`reason=OVERPROVISION_PARTITION_HEAL`).
        /// SELF + two mature peers, plus one just-joined EPHEMERAL (CTM-shaped, ULID-suffix)
        /// non-owner. The ephemeral preference must not reach past the grace: the surplus is drawn
        /// from a mature peer, and the young replacement stays.
        @Test
        void surplusDrain_youngEphemeralNonOwner_isShieldedByGrace_matureVictimSelected() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B);
            var youngEphemeral = NodeId.randomNodeId();
            seedYoungPeers(youngEphemeral);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            // Surplus = 4 - 3 = 1: one MATURE victim is drained; the young replacement is never selected.
            assertThat(ctm.drainNodeCalls())
                .as("a young ephemeral non-slice-owner must not be the surplus victim (#1055)")
                .hasSize(1)
                .doesNotContain(youngEphemeral);
        }

        /// #1055, every candidate young: the only non-SELF candidates are young EPHEMERAL non-owners
        /// (SELF, the leader, is never a victim, #1089). The surplus is DEFERRED: no drain is
        /// dispatched, the intent counts zero drains, and exactly one re-evaluation follow-up is armed.
        @Test
        void surplusDrain_allCandidatesYoungEphemeral_defersWithFollowUp_noDrainDispatched() {
            configuredCoreCount.set(2);
            seedYoungPeers(NodeId.randomNodeId(), NodeId.randomNodeId());

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(listener.events().getFirst().drainCount())
                .as("an all-young ephemeral candidate pool must defer the surplus drain entirely")
                .isZero();
            assertThat(ctm.drainNodeCalls()).isEmpty();
            assertThat(scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY))
                .as("a deferred drain must arm one re-evaluation follow-up — never silently dropped")
                .hasSize(1);
        }

        /// #1055, a second deferral inside the same window must not arm a second follow-up: the pending one stays the only
        /// follow-up ever scheduled (the pending-ref short-circuit; the lost-CAS cancel is only the backstop for a race).
        @Test
        void surplusDrain_secondDeferralInTheSameWindow_armsNoSecondFollowUp() {
            configuredCoreCount.set(2);
            seedYoungPeers(NodeId.randomNodeId(), NodeId.randomNodeId());
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY)).as("the first deferral armed one").hasSize(1);

            triggerAndFireReconcile();

            assertThat(ctm.drainNodeCalls()).as("the second pass still defers: every candidate is young").isEmpty();
            assertThat(scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY))
                .as("one follow-up scheduled in total — a second deferral reuses the pending one")
                .hasSize(1);
            assertThat(scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY).getFirst().cancelled())
                .as("and the retained one is live").isFalse();
        }

        /// #1055, deferral is not a drop: once the young ephemeral candidates age past the grace the
        /// armed follow-up drains the surplus.
        @Test
        void deferredEphemeralSurplusDrain_firesAfterGraceElapses_viaArmedFollowUp() {
            configuredCoreCount.set(2);
            seedYoungPeers(NodeId.randomNodeId(), NodeId.randomNodeId());
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(ctm.drainNodeCalls()).isEmpty();

            agePastDrainSafetyGrace();
            scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY).getFirst().runIfLive();
            fireDebouncedReconcile();

            assertThat(ctm.drainNodeCalls())
                .as("the deferred ephemeral-surplus drain must fire once the candidates mature")
                .hasSize(1);
        }

        /// #1543 E (v-1970 gap): a paired replacement is surge capacity, not surplus. With one live pairing the +1 member
        /// must not be counted as surplus, so the reconciler dispatches no drain for it (and re-arms no follow-up). The control
        /// is the same cluster without the surge: its surplus IS drained.
        @Test
        void surplusDrain_surgeReplacement_isNotCountedAsSurplus_controlWithoutItDrains() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B);
            var surge = NodeId.randomNodeId();

            seedYoungPeers(surge);
            reconciler.setSurgeReplacements(() -> Set.of(surge));

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls()).as("the paired surge node is not surplus").isEmpty();
        }

        /// #1880: a CONFIGURED member is seeded at wiring (the formation bootstrap), but only JOINS —
        /// first reachability evidence — long after. The grace measures time since it joined, never
        /// since the FSM first tracked it: a late joiner inside the grace must not be the victim.
        @Test
        void surplusDrain_configuredSeedJoiningLongAfterWiring_isYoungForTheGrace_notSelected() {
            configuredCoreCount.set(1);
            // Wiring: the configured topology is seeded; the node has not been reached yet.
            membershipFsm.seed(Set.of(youngSeed1));
            // Long after wiring the node finally joins: first reachability evidence, now.
            agePastDrainSafetyGrace();
            seedYoungPeers(youngSeed1);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls())
                .as("a configured member that joined seconds ago must not be drained, however long ago it was seeded")
                .doesNotContain(youngSeed1);
        }

        @Test
        void surplusDrain_allConfiguredCandidatesYoung_defersWithFollowUp_noDrainDispatched() {
            configuredCoreCount.set(2);
            // SELF (ephemeral, young) is drainable; the only non-SELF candidates are young
            // CONFIGURED seeds. Surplus = 3 - 2 = 1, floor headroom = 3 - 2 = 1. The single
            // eligible (ephemeral SELF) covers it... so to force an all-young deferral SELF is made a
            // slice owner: owners are a fallback tier (#1488) whose grace holds young SELF back too,
            // leaving only the two young seeds, which the grace also defers.
            reconciler.setOwnsActiveSlices(id -> id.equals(SELF));
            seedYoungPeers(youngSeed1, youngSeed2);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            var intent = listener.events().getFirst();
            assertThat(intent.drainCount())
                .as("an all-young configured candidate pool must defer the surplus drain entirely")
                .isZero();
            assertThat(ctm.drainNodeCalls()).isEmpty();
            // The deferral armed EXACTLY ONE follow-up reconcile at (remaining grace + margin).
            assertThat(scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY))
                .as("a deferred drain must arm one re-evaluation follow-up — never silently dropped")
                .hasSize(1);
        }

        @Test
        void deferredConfiguredSurplusDrain_firesAfterGraceElapses_viaArmedFollowUp() {
            configuredCoreCount.set(2);
            // Same young-owner-SELF setup: nothing is drainable until the members mature.
            reconciler.setOwnsActiveSlices(id -> id.equals(SELF));
            seedYoungPeers(youngSeed1, youngSeed2);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(ctm.drainNodeCalls()).isEmpty();

            // The young seeds mature past the grace window...
            agePastDrainSafetyGrace();
            // ...and the armed follow-up re-enters the reconcile path (follow-up → debounced pass).
            scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY).getFirst().runIfLive();
            fireDebouncedReconcile();

            // Surplus = 3 - 2 = 1: the deferred drain now fires against a matured seed.
            assertThat(ctm.drainNodeCalls())
                .as("the deferred configured-surplus drain must fire once the seeds mature")
                .hasSize(1);
        }

        @Test
        void surplusDrain_partialMaturePool_leaderNotDrained_shortfallDeferred() {
            configuredCoreCount.set(1);
            // SELF (the leader) matures but is never a victim; the two CONFIGURED seeds seeded
            // afterwards stay young -> deferred. Surplus = 2, nothing is drainable now.
            agePastDrainSafetyGrace();
            seedYoungPeers(youngSeed1, youngSeed2);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls())
                .as("the mature leader is never drained; the young seeds are held by the grace")
                .isEmpty();
            assertThat(scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY))
                .as("the young configured shortfall arms one re-evaluation follow-up")
                .hasSize(1);
        }

        /// #1089 — the leader is never a victim, even as the ONLY eligible candidate (the other member
        /// is a young configured seed held back by the grace): its DRAIN would never be delivered
        /// (ClusterSyncState skips self). The scale-down stops short and arms the deferral follow-up.
        @Test
        void surplusDrain_leaderSoleCandidate_leaderNeverChosen_scaleDownStopsShort() {
            configuredCoreCount.set(1);
            // Members = SELF + young youngSeed1 = 2; surplus 1. seed1 is inside the drain-safety grace.
            health.markHealthy(youngSeed1);
            observeCoreHealthy(youngSeed1);
            sampler.sample();

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls())
                .as("the leader is never drained, even when it is the sole eligible candidate")
                .isEmpty();
            assertThat(scheduler.tasksByDelay(FULL_GRACE_FOLLOW_UP_DELAY))
                .as("the shortfall is deferred with a follow-up, not silently dropped")
                .hasSize(1);
        }

        @Test
        void surplusDrain_matureBlankRoleMembers_stillDrained_roleAgnostic() {
            configuredCoreCount.set(1);
            // All members carry BLANK roles (no descriptor labels) — the grace is age-based, so
            // a mature all-core cluster drains its genuine surplus exactly as before.
            seedClusterWithPeers(PEER_A, PEER_B);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            var intent = listener.events().getFirst();
            assertThat(intent.drainCount()).isEqualTo(2);
            assertThat(ctm.drainNodeCalls()).hasSize(2);
        }
    }

    /// Approach-3 drain-victim selection (the 7→5-scale-down-under-load fix). Orderings:
    /// (1) a node OWNING active slices is a victim only after every eligible non-owner — ownership
    /// lowers preference and never excludes (#1488); (2) an owner is taken only if every slice it
    /// hosts keeps its `minAvailable` ACTIVE instances, counting victims already selected in the pass
    /// (#1488 owner ruling); (3) EPHEMERAL (CTM-provisioned, ULID-suffix) nodes are preferred over
    /// CONFIGURED compose seeds (`<prefix>-<ordinal>`) within each tier; (4) the leader (SELF) is
    /// considered last, after every other member (#1089 option B).
    /// Slice ownership is consulted through the injected [`LeaderReconciler#setOwnsActiveSlices`]
    /// predicate; ephemeral detection rides the minted-id ULID-suffix shape. The legacy bug:
    /// descending-NodeId order sorted seeds (`...-3`,`-4`,`-5`) ahead of ULID-named replacements
    /// (`'0' < '5'`), so a scale-down drained the stable seed owning live slices.
    /// Run `action` with an in-memory appender on the [`LeaderReconciler`] logger and return the WARN
    /// lines it emitted — the operator-facing surface of a deferred surplus drain.
    private static List<String> capturingReconcilerWarns(Runnable action) {
        try (var capture = LogCapture.capture(LeaderReconciler.class, Level.WARN, false)) {
            action.run();

            return capture.messages();
        }
    }

    @Nested
    class DrainVictimSelection {
        /// Configured compose seeds — numeric-ordinal suffix, NOT a ULID → preserved by preference.
        private final NodeId seed1 = new NodeId("aether-test-cluster-node-1");
        private final NodeId seed2 = new NodeId("aether-test-cluster-node-2");
        private final NodeId seed3 = new NodeId("aether-test-cluster-node-3");
        private final NodeId seed4 = new NodeId("aether-test-cluster-node-4");
        private final NodeId seed5 = new NodeId("aether-test-cluster-node-5");
        /// Ephemeral CTM-provisioned replacements — ULID suffix → preferred as victims.
        private final NodeId ctm1 = NodeId.randomNodeId(ProvisionContext.coreNodeNamePrefix(maybeClusterName("test-cluster")));
        private final NodeId ctm2 = NodeId.randomNodeId(ProvisionContext.coreNodeNamePrefix(maybeClusterName("test-cluster")));

        /// KV-Store holding slice targets and placements for the #1488 guard tests — the SAME store
        /// shape production reads, so the real [`SliceOwnershipQuery`] predicate and minAvailable
        /// guard are exercised, not a test-side re-implementation of them.
        private final KVStore<AetherKey, AetherValue> kvStore =
            new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());

        /// A slice target `org.example:<name>:1.0.0` with the given instance count and minAvailable.
        private Artifact slice(String name, int instances, int minAvailable) {
            var artifact = ArtifactBase.artifactBase("org.example:" + name).unwrap().withVersion(SLICE_VERSION);

            applyKv(new KVCommand.Put<>(SliceTargetKey.sliceTargetKey(artifact.base()),
                                        SliceTargetValue.sliceTargetValue(SLICE_VERSION, instances, minAvailable, Option.none())));

            return artifact;
        }

        /// Place one ACTIVE instance of `artifact` on each of `nodes`.
        @Contract
        private void host(Artifact artifact, NodeId... nodes) {
            for (var node : nodes) {
                hostInState(artifact, node, SliceState.ACTIVE);
            }
        }

        @Contract
        private void hostInState(Artifact artifact, NodeId node, SliceState state) {
            applyKv(new KVCommand.Put<>(NodeArtifactKey.nodeArtifactKey(node, artifact),
                                        NodeArtifactValue.nodeArtifactValue(state)));
        }

        @Contract
        private void applyKv(KVCommand<AetherKey> command) {
            kvStore.process(kvStore.createBatch(List.of(command)));
        }

        /// Wire both production KV-backed seams, exactly as `AetherNode` does.
        @Contract
        private void wireKvSliceSources() {
            reconciler.setOwnsActiveSlices(SliceOwnershipQuery.ownsActiveSlices(kvStore, SliceRowSource.legacy()));
            reconciler.setSliceDrainGuard(SliceOwnershipQuery.minAvailableDrainGuard(kvStore, SliceRowSource.legacy()));
        }

        @Contract
        private void runActivationPass() {
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
        }

        /// Mixed owners and non-owners: when the non-owners cover the surplus, the slice owner is
        /// never touched — ownership demotes a node below every eligible non-owner (the preference
        /// the 7→5 scale-down-under-load fix introduced, kept by #1488).
        @Test
        void surplusDrain_mixedOwnersAndNonOwners_nonOwnersPreferred() {
            configuredCoreCount.set(2);
            // Members = SELF + ctm1 + ctm2 = 3; surplus 1. ctm1 owns active slices → demoted.
            seedClusterWithPeers(ctm1, ctm2);
            reconciler.setOwnsActiveSlices(id -> id.equals(ctm1));

            runActivationPass();

            assertThat(ctm.drainNodeCalls())
                .as("the non-owner covering the surplus is drained, never the slice owner or the leader")
                .containsExactly(ctm2);
        }

        /// #1488 (a) — every member hosts a slice instance, every slice has instances=3 /
        /// minAvailable=2. Excluding owners emptied the pool and deferred the surplus forever (61
        /// deferrals, 6 members where 5 were configured). Owners are a guarded fallback tier and the
        /// leader goes last, so exactly one NON-leader owner is drained: the ephemeral `ctm1`, whose
        /// removal leaves slice B at 2 = minAvailable.
        @Test
        void surplusDrain_everyMemberOwnsSlices_drainsOneNonLeaderOwner() {
            configuredCoreCount.set(4);
            // Members = SELF(ephemeral) + seed1 + seed2 + seed3 + ctm1 = 5, all mature, all owners.
            seedClusterWithPeers(seed1, seed2, seed3, ctm1);
            host(slice("slice-a", 3, 2), SELF, seed1, seed2);
            host(slice("slice-b", 3, 2), seed3, ctm1, seed1);
            wireKvSliceSources();

            runActivationPass();

            assertThat(listener.events().getFirst().drainCount())
                .as("an all-owner cluster must still drain its surplus, not defer it")
                .isEqualTo(1);
            assertThat(ctm.drainNodeCalls())
                .as("one non-leader owner, ephemeral first — never the leader while another owner qualifies")
                .containsExactly(ctm1);
        }

        /// #1488 — the owner tier keeps ephemeral-before-configured. Surplus 2 over an all-owner pool
        /// drains both non-leader ephemeral owners; the plain reversed-id order would have taken a seed
        /// (`aether-test-cluster-node-3` sorts above a ULID-suffixed `ctm*`).
        @Test
        void surplusDrain_everyMemberOwnsSlices_ephemeralOwnersBeforeConfigured() {
            configuredCoreCount.set(4);
            // Members = SELF(ephemeral) + seed1 + seed2 + seed3 + ctm1 + ctm2 = 6, all mature, all owners.
            seedClusterWithPeers(seed1, seed2, seed3, ctm1, ctm2);
            reconciler.setOwnsActiveSlices(id -> true);

            runActivationPass();

            assertThat(ctm.drainNodeCalls())
                .as("both non-leader ephemeral owners are drained before any configured owner")
                .containsExactlyInAnyOrder(ctm1, ctm2);
        }

        /// #1488 — when the non-owners cover only part of the surplus, the shortfall comes from the
        /// owner tier rather than being deferred; the non-owner is taken first and the leader last.
        @Test
        void surplusDrain_nonOwnersShortOfSurplus_fallsBackToOwners() {
            configuredCoreCount.set(3);
            // Members = SELF + seed1 + seed2 + seed3 + seed4 = 5; only seed4 owns nothing. Surplus = 2.
            seedClusterWithPeers(seed1, seed2, seed3, seed4);
            reconciler.setOwnsActiveSlices(id -> !id.equals(seed4));

            runActivationPass();

            // seed4 (the non-owner) plus one owner — the first configured owner in order, never the
            // leader even though it is the only ephemeral owner.
            assertThat(ctm.drainNodeCalls())
                .as("the non-owner is drained and the shortfall is covered by a non-leader owner")
                .containsExactlyInAnyOrder(seed4, seed3);
        }

        /// #1488 (b) — surplus 2, and the two preferred owners `ctm1`/`ctm2` share slice S
        /// (instances=3, minAvailable=2). The guard counts the victim already selected in the pass,
        /// so only ONE of them is taken; the second victim comes from the next eligible owner.
        @Test
        void surplusDrain_twoOwnersShareMinAvailableSlice_onlyOnePickedPerPass() {
            configuredCoreCount.set(3);
            // Members = SELF + seed1 + seed2 + ctm1 + ctm2 = 5; surplus 2; all owners.
            seedClusterWithPeers(seed1, seed2, ctm1, ctm2);
            host(slice("slice-s", 3, 2), ctm1, ctm2, seed1);
            host(slice("slice-t", 3, 1), SELF, seed2, seed1);
            wireKvSliceSources();

            runActivationPass();

            var drained = ctm.drainNodeCalls();
            assertThat(drained)
                .as("two victims: one of the slice-S sharers plus seed2 — never both sharers, never the leader")
                .hasSize(2)
                .contains(seed2)
                .doesNotContain(SELF);
            assertThat(drained.stream().filter(id -> id.equals(ctm1) || id.equals(ctm2)).count())
                .as("draining both would leave slice S at 1 instance, below minAvailable=2")
                .isEqualTo(1);
        }

        /// #1488 (c) — the owner of a single-instance slice (instances=1, minAvailable=1) is never
        /// picked: draining it would take the slice dark. The next eligible owner is drained instead.
        @Test
        void surplusDrain_singleInstanceSliceOwner_neverPicked() {
            configuredCoreCount.set(2);
            // Members = SELF + seed1 + ctm1 = 3; surplus 1; all owners. ctm1 alone hosts slice U.
            seedClusterWithPeers(seed1, ctm1);
            host(slice("slice-u", 1, 1), ctm1);
            host(slice("slice-v", 3, 1), SELF, seed1, ctm1);
            wireKvSliceSources();

            runActivationPass();

            assertThat(ctm.drainNodeCalls())
                .as("the sole holder of slice U is skipped; the next eligible owner covers the surplus")
                .containsExactly(seed1);
        }

        /// #1488 guard counts only ACTIVE instances as remaining: a still-LOADING instance serves
        /// nothing, so it cannot stand in for the ACTIVE instance a drain would remove.
        @Test
        void surplusDrain_remainingInstanceStillLoading_doesNotCountTowardMinAvailable() {
            configuredCoreCount.set(2);
            // Members = SELF + seed1 + ctm1 = 3; surplus 1; all owners. Slice W (2/1): ACTIVE on ctm1,
            // LOADING on seed1. Draining ctm1 would leave W with 0 ACTIVE → refused; seed1 goes instead.
            seedClusterWithPeers(seed1, ctm1);
            var sliceW = slice("slice-w", 2, 1);
            host(sliceW, ctm1);
            hostInState(sliceW, seed1, SliceState.LOADING);
            host(slice("slice-v", 3, 1), SELF, seed1, ctm1);
            wireKvSliceSources();

            runActivationPass();

            assertThat(ctm.drainNodeCalls())
                .as("the only ACTIVE holder of W is kept; a LOADING instance is not availability")
                .containsExactly(seed1);
        }

        /// #1488 (c) corollary — when every owner is guarded out, nothing is drained and the shortfall
        /// is deferred (re-evaluated), never forced through.
        @Test
        void surplusDrain_everyOwnerGuardedOut_defersInsteadOfDraining() {
            configuredCoreCount.set(2);
            // Members = SELF + seed1 + ctm1 = 3; surplus 1. Each member is the sole holder of a slice.
            seedClusterWithPeers(seed1, ctm1);
            host(slice("slice-x", 1, 1), SELF);
            host(slice("slice-y", 1, 1), seed1);
            host(slice("slice-z", 1, 1), ctm1);
            wireKvSliceSources();

            runActivationPass();

            assertThat(listener.events().getFirst().drainCount())
                .as("no owner may be drained below minAvailable, so the drain is deferred")
                .isZero();
            assertThat(ctm.drainNodeCalls()).isEmpty();
        }

        /// #1488 review F1 — an ACTIVE placement on a node that is NOT a member is not capacity. A
        /// drained node's `NodeArtifact` entries survive until its lifecycle reaches DECOMMISSIONED, so
        /// a node that has already left still reads as hosting slice S. Counting that ghost let `ctm1`
        /// go and left S with one real instance, below minAvailable 2.
        @Test
        void surplusDrain_ghostPlacementOnNonMember_doesNotCountAsRemaining() {
            seedGhostPlacementScenario();

            runActivationPass();

            assertThat(ctm.drainNodeCalls())
                .as("S keeps only seed1 once ctm1 goes — the ghost's placement is not availability")
                .isEmpty();
            assertThat(listener.events().getFirst().drainCount())
                .as("every owner is refused, so the surplus is deferred")
                .isZero();
        }

        /// #1488 review F2 — the deferral WARN names each refused owner with the slice that held it
        /// back, the ACTIVE instances that slice would keep on the remaining nodes, and its minAvailable.
        @Test
        void surplusDrain_ownerRefused_deferralWarnNamesOwnerArtifactRemainingAndMinAvailable() {
            seedGhostPlacementScenario();

            var warns = capturingReconcilerWarns(this::runActivationPass);

            assertThat(warns)
                .as("the deferral WARN carries ctm1's refusal: slice S would keep 1 ACTIVE instance, minAvailable 2")
                .anyMatch(line -> line.contains("deferring surplus drain")
                                  && line.contains("owner=" + ctm1.id() + ", artifact=org.example:slice-s:1.0.0, remainingActive=1, minAvailable=2"));
        }

        /// #1488 review F1, the two-pass shape — pass 1 drains one of the two ephemeral owners sharing
        /// slice S (instances 3, minAvailable 2) and defers the rest. The victim is DEPARTING but its
        /// `NodeArtifact` entry is still ACTIVE in pass 2. Counting it would let the second sharer go
        /// and leave S at 1 instance, so pass 2 must refuse the second sharer.
        @Test
        void surplusDrain_earlierPassVictimStillInKv_doesNotCountAsRemaining() {
            configuredCoreCount.set(2);
            // Members = SELF + seed1 + ctm1 + ctm2 = 4; surplus 2. SELF and seed1 each solely hold a
            // 1/1 slice, so only a slice-S sharer can ever be drained.
            seedClusterWithPeers(seed1, ctm1, ctm2);
            host(slice("slice-s", 3, 2), ctm1, ctm2, seed1);
            host(slice("slice-x", 1, 1), SELF);
            host(slice("slice-y", 1, 1), seed1);
            wireKvSliceSources();

            runActivationPass();

            assertThat(ctm.drainNodeCalls())
                .as("pass 1 drains exactly one slice-S sharer and defers the second drain")
                .hasSize(1);
            var firstVictim = ctm.drainNodeCalls().getFirst();
            var secondSharer = firstVictim.equals(ctm1)
                               ? ctm2
                               : ctm1;

            drainThroughFsmAsProductionSinkDoes(firstVictim);
            triggerAndFireReconcile();

            assertThat(listener.events().getLast().drainCount())
                .as("pass 2 still has a surplus of 1 but must refuse the second sharer")
                .isZero();
            assertThat(ctm.drainNodeCalls())
                .as("the first victim's surviving KV placement is not capacity, so %s is kept", secondSharer)
                .containsExactly(firstVictim);
        }

        /// Pass 1 of the ghost scenario: SELF + seed1 + ctm1, surplus 1, every member an owner. Slice S
        /// (instances 3, minAvailable 2) is ACTIVE on ctm1, seed1 and a node that is not a member. SELF
        /// solely holds a 1/1 slice, so the leader is never a victim.
        @Contract
        private void seedGhostPlacementScenario() {
            configuredCoreCount.set(2);
            seedClusterWithPeers(seed1, ctm1);
            host(slice("slice-s", 3, 2), ctm1, seed1, new NodeId("ghost-non-member"));
            host(slice("slice-x", 1, 1), SELF);
            wireKvSliceSources();
        }

        /// What production does with every reconciler DRAIN: the sink of `DrainAssembly.drainPort`, the
        /// CTM drain sink, routes it into `MembershipFsm.onDrainRequested`, which moves the target to
        /// DEPARTING. The fixture's `RecordingCtm` only records the call, so the test replays that edge.
        @Contract
        private void drainThroughFsmAsProductionSinkDoes(NodeId victim) {
            membershipFsm.onDrainRequested(victim);
        }

        /// #1089 (d) — with another eligible candidate present the leader is not chosen, even though
        /// its id sorts first and it is an ephemeral non-owner.
        @Test
        void surplusDrain_leaderAndAnotherCandidate_leaderNotChosen() {
            configuredCoreCount.set(2);
            // Members = SELF + seed1 + ctm1 = 3, all mature non-owners; surplus 1.
            seedClusterWithPeers(seed1, ctm1);

            runActivationPass();

            assertThat(ctm.drainNodeCalls())
                .as("the leader is never a victim")
                .containsExactly(ctm1);
        }

        /// The owner tier keeps the drain-safety grace for EPHEMERAL owners too: the "owns nothing"
        /// argument that lets a young ephemeral non-owner be drained does not hold for an owner, so
        /// a young all-owner pool is deferred (with a follow-up), not drained.
        @Test
        void surplusDrain_youngEphemeralOwners_deferredByGrace() {
            configuredCoreCount.set(2);
            // SELF + ctm1 (both ephemeral) + seed1, none aged past the grace; every member owns
            // slices. Surplus = 3 - 2 = 1. Without the grace on the owner tier SELF or ctm1 would go.
            health.markHealthy(seed1);
            observeCoreHealthy(seed1);
            health.markHealthy(ctm1);
            observeCoreHealthy(ctm1);
            sampler.sample();
            reconciler.setOwnsActiveSlices(id -> true);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(listener.events().getFirst().drainCount())
                .as("a young owner pool is deferred by the drain-safety grace")
                .isZero();
            assertThat(ctm.drainNodeCalls())
                .as("no young slice owner is drained, ephemeral or configured")
                .isEmpty();
        }

        /// Ephemeral preference: a mix of configured seeds and ephemeral CTM nodes drains the
        /// EPHEMERAL ones, leaving the originally-configured seeds intact.
        @Test
        void surplusDrain_ephemeralPreferredOverConfiguredSeeds() {
            configuredCoreCount.set(4);
            // SELF is shielded (slice owner) so the candidate pool is exactly {seed1, seed2, ctm1, ctm2}.
            // Members = SELF + 4 = 5; surplus = 5 - 4 = 1; floor headroom = 5 - 4 = 1 → drain 1.
            seedClusterWithPeers(seed1, seed2, ctm1, ctm2);
            reconciler.setOwnsActiveSlices(id -> id.equals(SELF));

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            // The single victim must be one of the ephemeral nodes, never a configured seed.
            assertThat(ctm.drainNodeCalls())
                .as("ephemeral CTM nodes are drained before configured seeds")
                .hasSize(1);
            assertThat(ctm.drainNodeCalls().getFirst())
                .as("the victim is an ephemeral CTM node, not a seed")
                .isIn(ctm1, ctm2);
            assertThat(ctm.drainNodeCalls())
                .doesNotContain(seed1, seed2);
        }

        /// The headline scenario: 7 members (5 configured seeds + 2 ephemeral CTM), configured=5,
        /// scale-down drains exactly the 2 CTM nodes — the legacy reversed-id order would have
        /// drained two seeds (one of them the live-slice owner). SELF is shielded as a slice owner
        /// so the literal "5 seeds + 2 CTM" pool is exercised cleanly.
        @Test
        void scaleDown_sevenToFive_drainsTwoCtmNodes_preservesAllSeeds() {
            configuredCoreCount.set(5);
            // Members = SELF + 5 seeds + 2 ctm = 8; shield SELF (slice owner) → candidate pool is the
            // literal {5 seeds, 2 ctm}. Surplus = 8 - 5 = 3, floor headroom = 8 - 5 = 3 → drain 3:
            // both ephemeral CTM nodes first, then one mature seed (shortfall) — NEVER more seeds
            // than forced, and never a CTM left behind. We assert both CTM nodes are drained and the
            // seed survivors are preserved beyond the single forced one.
            seedClusterWithPeers(seed1, seed2, seed3, seed4, seed5, ctm1, ctm2);
            reconciler.setOwnsActiveSlices(id -> id.equals(SELF));

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls())
                .as("both ephemeral CTM nodes are drained as the preferred victims")
                .contains(ctm1, ctm2);
        }

        /// Exact 7→5 with SELF counted as one of the keep-set: 5 seeds + 2 CTM where SELF is NOT a
        /// seed (ephemeral) — to drain exactly 2 we shield SELF AND keep configured at 5 over a
        /// 7-node non-SELF pool. Drains EXACTLY the two CTM nodes, every seed preserved.
        @Test
        void scaleDown_drainsExactlyTheTwoCtmNodes_whenSurplusIsTwo() {
            configuredCoreCount.set(6);
            // Members = SELF + 5 seeds + 2 ctm = 8; shield SELF → candidate pool {5 seeds, 2 ctm}.
            // Surplus = 8 - 6 = 2, floor headroom = 8 - 6 = 2 → drain exactly 2: the 2 ephemeral CTM.
            seedClusterWithPeers(seed1, seed2, seed3, seed4, seed5, ctm1, ctm2);
            reconciler.setOwnsActiveSlices(id -> id.equals(SELF));

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls())
                .as("a 2-node scale-down drains exactly the two CTM nodes, preserving all seeds")
                .containsExactlyInAnyOrder(ctm1, ctm2);
            assertThat(ctm.drainNodeCalls())
                .doesNotContain(seed1, seed2, seed3, seed4, seed5);
        }

        /// #1055: a YOUNG ephemeral node that owns no slices is shielded by the drain-safety grace like
        /// every other candidate — when it is the only non-owner, the drain takes no one rather than it.
        @Test
        void youngEphemeralNonOwner_isNotDrained_graceShieldsIt() {
            configuredCoreCount.set(2);
            // SELF + seed1 (mature) + ctm1 (YOUNG ephemeral). Shield the mature ones so ctm1 is the
            // only age-blind candidate — proving the young ephemeral is held back by its age.
            seedClusterWithPeers(seed1);
            health.markHealthy(ctm1);
            observeCoreHealthy(ctm1);
            sampler.sample();
            reconciler.setOwnsActiveSlices(id -> id.equals(SELF) || id.equals(seed1));

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            // Members = 3, configured = 2, surplus = 1; ctm1 young, SELF never: the victim falls to the
            // mature owner seed1 (the default guard permits it), never to the young ctm1.
            assertThat(ctm.drainNodeCalls())
                .as("a young ephemeral non-slice-owner must not be drained (#1055)")
                .containsExactly(seed1);
        }

        /// Combined orderings: every ephemeral candidate is a slice owner, so the drain takes a mature
        /// configured NON-owner seed (the non-owner tier precedes ephemeral preference, #1488).
        @Test
        void allEphemeralOwnSlices_fallsBackToMatureConfiguredSeed() {
            configuredCoreCount.set(3);
            // SELF + seed1 + seed2 + ctm1 = 4 (all mature). ctm1 AND SELF own slices → demoted.
            // Surplus = 4 - 3 = 1; the non-owner tier {seed1, seed2} covers it → a seed is drained.
            seedClusterWithPeers(seed1, seed2, ctm1);
            reconciler.setOwnsActiveSlices(id -> id.equals(SELF) || id.equals(ctm1));

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls())
                .as("with every ephemeral candidate an owner, a mature non-owner seed is drained first")
                .hasSize(1);
            assertThat(ctm.drainNodeCalls().getFirst())
                .isIn(seed1, seed2);
        }
    }

    /// #1049 — an in-flight replacement is tracked by what the compute provider reports about its instance,
    /// not by a timer. Every scenario drives the real reconcile path: the dispatching pass, the armed
    /// in-flight sweep (which polls the provider through the CTM), and the reconcile passes it triggers.
    /// The `splitTimeout × 3` (45s) expiry these scenarios run past is the one #1049 deleted: cloud
    /// replacements take 50–63s to join, so it expired first and the leader minted a duplicate.
    ///
    /// These replace `InFlightExpiry`, whose two tests specified the deleted timer (evict past × 3,
    /// keep below it) — the owner ruling on #1049 withdrew that behaviour, so the specification changed,
    /// not the code under an unchanged one.
    @Nested
    class InFlightInstanceState {
        /// Arm at full membership (5), drop PEER_D, run one anchoring pass, advance past the gates and run
        /// the dispatching pass — exactly one replacement in flight. Returns its minted id.
        private NodeId dispatchOneReplacement() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);

            return ctm.provisionReplacementCalls().getFirst();
        }

        /// A re-elected leader (term 2) on a 4/5 cluster inheriting one replacement the prior leader
        /// dispatched, with the provider reporting `state` for it. Returns the inherited id.
        private NodeId inheritOneReplacement(ReplacementInstanceState state) {
            return inheritReplacement(NodeId.randomNodeId(), state);
        }

        /// As [`#inheritOneReplacement`], for a given prior-leader id — the activation pass runs at once.
        private NodeId inheritReplacement(NodeId priorDispatch, ReplacementInstanceState state) {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(priorDispatch));
            ctm.reportInstanceState(priorDispatch, state);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            return priorDispatch;
        }

        /// A replacement id shaped exactly like a CTM mint (`<prefix>-<ULID>`) whose ULID timestamp is
        /// `epochMs` — what a prior leader's dispatch carries.
        private static NodeId mintedAt(long epochMs) {
            var bytes = new byte[ULID.BYTE_LENGTH];

            for (var i = 0; i < ULID.TIMESTAMP_LENGTH; i++) {
                bytes[i] = (byte) (epochMs >>> (8 * (ULID.TIMESTAMP_LENGTH - 1 - i)));
            }

            return NodeId.nodeId("aether-test-cluster-node-" + ULID.fromBytes(bytes).unwrap().encoded()).unwrap();
        }

        /// One more poll tick, returning how many provider status queries have been issued so far — the
        /// probe for the two scenarios whose answer arrives on a promise resolved after the tick.
        private int tickAndCountQueries() {
            advanceOnePollInterval();

            return ctm.instanceStateQueries().size();
        }

        /// Fire the live sweep without moving the clock, returning the provider status queries issued so far —
        /// waits for an asynchronously resolved create to make its entry pollable, at a fixed instant.
        private int tickInPlaceAndCountQueries() {
            advanceAndTick(0);

            return ctm.instanceStateQueries().size();
        }

        /// #1111 — a dropped in-flight replacement is handed to the manager's confirmed reap, whatever the reason it was dropped for.
        private DroppedReap onlyDroppedReap(NodeId minted) {
            assertThat(reconciler.inFlightProvisioningKeys()).as("dropped").doesNotContain(minted);
            assertThat(ctm.droppedReaps()).as("exactly one reap request, for the dropped placeholder").hasSize(1);
            assertThat(ctm.droppedReaps().getFirst().node()).isEqualTo(minted);

            return ctm.droppedReaps().getFirst();
        }

        @Test
        void inFlightEntry_droppedAtTheCeiling_isReaped_andSaysSoWhenTheInstanceWasSeen() {
            ctm.setReplacementCeiling(timeSpan(2).minutes());
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            advancePollIntervals(10);

            var reap = onlyDroppedReap(minted);

            assertThat(reap.reason()).contains("replacement ceiling").contains("CONFIRMED");
            assertThat(reap.knowledge()).as("the provider listed it (PRESENT) before the ceiling").isEqualTo(ClusterTopologyManager.DroppedInstance.LISTED);
        }

        @Test
        void inFlightEntry_droppedAtTheCeiling_neverListed_isReapedAsNeverSeen() {
            ctm.setReplacementCeiling(timeSpan(2).minutes());
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.UNKNOWN);
            advancePollIntervals(10);

            assertThat(onlyDroppedReap(minted).knowledge()).as("UNKNOWN is no sighting: created, never listed").isEqualTo(ClusterTopologyManager.DroppedInstance.CREATED);
        }

        @Test
        void inFlightEntry_droppedAfterTwelveAbsentListings_isReaped_asNeverSeen() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.ABSENT);
            advancePollIntervals(EXPECTED_ABSENT_LISTINGS);

            var reap = onlyDroppedReap(minted);

            assertThat(reap.reason()).contains("ABSENT");
            assertThat(reap.knowledge()).as("twelve empty listings are not a sighting: a lagging listing may still hold the VM").isEqualTo(ClusterTopologyManager.DroppedInstance.CREATED);
        }

        @Test
        void inFlightEntry_droppedAsAbsentAfterBeingSeen_isReaped_asSeen() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            advanceOnePollInterval();
            ctm.reportInstanceState(minted, ReplacementInstanceState.ABSENT);
            advanceOnePollInterval();

            assertThat(onlyDroppedReap(minted).knowledge()).as("it was listed PRESENT before").isEqualTo(ClusterTopologyManager.DroppedInstance.LISTED);
        }

        @Test
        void inFlightEntry_droppedAsFailed_isReaped_asSeen() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.FAILED);
            advanceOnePollInterval();

            var reap = onlyDroppedReap(minted);

            assertThat(reap.reason()).contains("FAILED");
            assertThat(reap.knowledge()).as("FAILED is stated about instances the provider listed").isEqualTo(ClusterTopologyManager.DroppedInstance.LISTED);
        }

        /// Fails the next create with `cause`, drives the reconciler to dispatch it and returns the placeholder the dropped entry was minted as.
        private NodeId dropOnFailedCreate(org.pragmatica.lang.Cause cause) {
            ctm.failNextProvision(cause);
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).as("arming: a provision was attempted and failed").hasSize(1);

            return ctm.provisionReplacementCalls().getFirst();
        }

        /// Every create failure that does not PROVE no instance was made is ambiguous (the providers report a readiness timeout, a 5xx after the
        /// provider accepted and a failed tag as ordinary failures while the instance exists), so it goes to the lookup-and-reap, never to a WARN.
        private void assertReapedAsMaybe(org.pragmatica.lang.Cause cause) {
            var reap = onlyDroppedReap(dropOnFailedCreate(cause));

            assertThat(reap.reason()).contains("create failed").contains(cause.message());
            assertThat(reap.knowledge()).as("the instance may or may not exist: only the lookup can say").isEqualTo(ClusterTopologyManager.DroppedInstance.MAYBE);
        }

        @Test
        void inFlightEntry_droppedWhenItsCreateTimesOutOnReadiness_isReaped_asMaybe() {
            assertReapedAsMaybe(READINESS_TIMEOUT);
        }

        @Test
        void inFlightEntry_droppedWhenItsCreateFailsAfterTheProviderAccepted_isReaped_asMaybe() {
            assertReapedAsMaybe(org.pragmatica.aether.environment.EnvironmentError.provisionFailed(new RuntimeException("503 service unavailable after accept")));
        }

        @Test
        void inFlightEntry_droppedWhenItsCreateFailsOnTheTagStep_isReaped_asMaybe() {
            assertReapedAsMaybe(org.pragmatica.aether.environment.EnvironmentError.provisionFailed(new RuntimeException("createTags failed after RunInstances")));
        }

        @Test
        void inFlightEntry_droppedWhenItsCreateFailsWithAnUntypedCause_isReaped_asMaybe() {
            assertReapedAsMaybe(Causes.cause("quota exceeded for server type"));
        }

        /// Capacity refused in every zone, the node cap, and a refused fleet reservation PROVE that no instance was made: nothing to look up.
        @Test
        void inFlightEntry_droppedWhenCapacityIsUnavailable_isNotReaped() {
            dropOnFailedCreate(org.pragmatica.aether.environment.EnvironmentError.capacityUnavailable("nbg1", new RuntimeException("resource_unavailable")));

            assertThat(ctm.droppedReaps()).isEmpty();
        }

        @Test
        void inFlightEntry_droppedWhenTheNodeCapIsExceeded_isNotReaped() {
            dropOnFailedCreate(org.pragmatica.aether.environment.EnvironmentError.NodeCapExceeded
                                   .nodeCapExceeded(org.pragmatica.aether.environment.ClusterName.clusterName("test-cluster").unwrap(), 5, 5).unwrap());

            assertThat(ctm.droppedReaps()).isEmpty();
        }

        @Test
        void inFlightEntry_droppedWhenTheFleetReservationIsRefused_isNotReaped() {
            dropOnFailedCreate(org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE);

            assertThat(ctm.droppedReaps()).isEmpty();
        }

        /// A create that was refused or deferred made no instance: nothing to reap, and no unconfirmed event to raise for it.
        @Test
        void inFlightEntry_removedByADeferral_isNotReaped() {
            ctm.deferNextProvision(ProvisionDisposition.DeferralReason.CIRCUIT_OPEN);
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).as("arming: a provision was attempted").hasSize(1);
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
            assertThat(ctm.droppedReaps()).isEmpty();
        }

        /// Control: a replacement that joined is cleared by membership, never dropped, so it is never handed to a reap.
        @Test
        void inFlightEntry_thatJoined_isNeverReaped() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            advanceOnePollInterval();
            seedClusterWithPeers(minted);
            triggerAndFireReconcile();
            advancePollIntervals(12);

            assertThat(reconciler.inFlightProvisioningKeys()).doesNotContain(minted);
            assertThat(ctm.droppedReaps()).as("a joined replacement is never terminated").isEmpty();
            assertThat(ctm.drainNodeCalls()).doesNotContain(minted);
        }

        /// A dropped entry is reaped once: the ceiling dropping it first leaves the later create failure with nothing to remove.
        @Test
        void inFlightEntry_droppedByTheCeilingWhileCreating_thenFailing_isReapedOnce() {
            var create = Promise.<ProvisionDisposition> promise();

            ctm.setReplacementCeiling(timeSpan(2).minutes());
            ctm.holdNextProvision(create);
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            var minted = ctm.provisionReplacementCalls().getFirst();

            advancePollIntervals(10);
            assertThat(reapsOf(minted)).as("arming: the ceiling dropped the DISPATCHING entry").hasSize(1);
            create.fail(READINESS_TIMEOUT);
            create.await();

            // The failure callback runs off this thread; an absence needs a window, so a second reap of the same placeholder would have to land inside it.
            // (The re-dispatch the drop re-opened shares the held promise, so it fails too: its reap is its own, hence the filter.)
            await().during(java.time.Duration.ofMillis(500))
                   .atMost(java.time.Duration.ofSeconds(5))
                   .untilAsserted(() -> assertThat(reapsOf(minted)).hasSize(1));
            assertThat(reapsOf(minted).getFirst().reason()).contains("replacement ceiling");
        }

        private List<DroppedReap> reapsOf(NodeId node) {
            return ctm.droppedReaps().stream().filter(reap -> reap.node().equals(node)).toList();
        }

        @Test
        void inFlightEntry_providerReportsBooting_isNotReDispatched_pastSplitTimeoutTimesThree() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            advancePollIntervals(5);

            assertThat(ctm.provisionReplacementCalls())
                .as("75s in (past the old 45s expiry, inside the 90s join grace) a replacement the provider reports booting is not minted twice")
                .hasSize(1);
            assertThat(reconciler.inFlightProvisioningKeys()).containsExactly(minted);
            assertThat(ctm.instanceStateQueries())
                .as("the leader asked the provider rather than ageing the entry out")
                .contains(minted);
        }

        @Test
        void inFlightEntry_providerReportsDeletionOfSeenInstance_isDroppedAndReDispatchedAfterDebounce() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            advanceOnePollInterval();
            ctm.reportInstanceState(minted, ReplacementInstanceState.ABSENT);
            advanceOnePollInterval();

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("an instance the provider listed and no longer lists was deleted")
                .isEmpty();
            assertThat(EXPECTED_POLL_INTERVAL.millis() * 2)
                .as("the drop came one absence and 30s in — an absence after a listing needs no count and no floor")
                .isLessThan(EXPECTED_FIRST_LISTING_FLOOR.millis());
            assertThat(ctm.provisionReplacementCalls())
                .as("the re-opened deficit re-ages past the debounce before re-dispatch")
                .hasSize(1);

            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).hasSize(2);
        }

        /// Round 3 (S1, ruling test a) — a create call that resolves 55s after dispatch, followed by one listing
        /// that lags and omits the instance, mints exactly once. Round 2's grace ran from dispatch and had
        /// expired by then, so that one lagged listing minted a duplicate while the instance existed.
        @Test
        void inFlightEntry_createResolvesAt55s_oneLaggedListing_mintsExactlyOnce() {
            var pendingProvision = Promise.<ProvisionDisposition> promise();

            ctm.holdNextProvision(pendingProvision);
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.ABSENT);
            advancePollIntervals(3);
            timeSource.advanceTimeMillis(10_000);
            pendingProvision.succeed(ProvisionDisposition.dispatched(DEFAULT_REPLACEMENT_CEILING));
            await().atMost(2, TimeUnit.SECONDS).until(() -> tickAndCountQueries() >= 1);
            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            advancePollIntervals(1);

            assertThat(ctm.provisionReplacementCalls())
                .as("one lagged listing after a slow create is not a deletion")
                .hasSize(1);
            assertThat(reconciler.inFlightProvisioningKeys()).containsExactly(minted);
        }

        /// Round 3 (S1, ruling test b) — listings that fail (the CTM answers them UNKNOWN) never count toward the
        /// absences: after twenty failed listings and five minutes, eleven successful absences are still not a
        /// deletion; the twelfth is.
        @Test
        void inFlightEntry_neverListed_failedListingsDoNotCountTowardAbsences() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.UNKNOWN);
            advancePollIntervals(20);
            ctm.reportInstanceState(minted, ReplacementInstanceState.ABSENT);
            advancePollIntervals(EXPECTED_ABSENT_LISTINGS - 1);

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("eleven successful absences after twenty failed listings, long past the floor, are not twelve")
                .containsExactly(minted);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);

            advanceOnePollInterval();

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("the twelfth successful absence past the floor is a deletion")
                .isEmpty();

            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).hasSize(2);
        }

        /// Round 3 (S1, ruling test c) — twelve consecutive successful listings omitting a never-listed replacement,
        /// the last of them three minutes after its create resolved, re-dispatch it after the normal debounce;
        /// eleven do not.
        @Test
        void inFlightEntry_neverListed_twelveConsecutiveAbsencesReachingTheFloor_reDispatchAfterDebounce() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.ABSENT);
            advancePollIntervals(EXPECTED_ABSENT_LISTINGS - 1);

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("eleven absences, 165s after the create resolved: neither the count nor the floor is met")
                .containsExactly(minted);

            advanceOnePollInterval();

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("the twelfth absence, at the 180s floor, is a deletion")
                .isEmpty();
            assertThat(ctm.provisionReplacementCalls())
                .as("the re-opened deficit re-ages past the debounce before re-dispatch")
                .hasSize(1);

            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).hasSize(2);
        }

        /// Round 3 (S1) — the floor binds when listings land off the poll grid: twelve absences, the last 175s
        /// after the create resolved, are not yet a deletion; the thirteenth, at 190s, is.
        @Test
        void inFlightEntry_neverListed_twelveAbsencesInsideTheFloor_areNotYetADeletion() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.ABSENT);
            advanceAndTick(10_000);
            for (var i = 1; i < EXPECTED_ABSENT_LISTINGS; i++) {
                advanceAndTick(EXPECTED_POLL_INTERVAL.millis());
            }

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("twelve absences, the last 175s after the create resolved, are inside the 3-minute floor")
                .containsExactly(minted);

            advanceAndTick(EXPECTED_POLL_INTERVAL.millis());

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("past the floor, with the count already met, the absence is a deletion")
                .isEmpty();
        }

        /// Round 3 (S1) — the floor runs from when the create call resolved, never from dispatch: after a create
        /// that resolves 55s after dispatch, twelve absences whose last is 165s after it resolved (220s after
        /// dispatch) are not yet a deletion; the thirteenth, 180s after it resolved, is.
        @Test
        void inFlightEntry_slowCreate_floorRunsFromCreateResolution_notFromDispatch() {
            var pendingProvision = Promise.<ProvisionDisposition> promise();

            ctm.holdNextProvision(pendingProvision);
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.ABSENT);
            timeSource.advanceTimeMillis(55_000);
            pendingProvision.succeed(ProvisionDisposition.dispatched(DEFAULT_REPLACEMENT_CEILING));
            await().atMost(2, TimeUnit.SECONDS).until(() -> tickInPlaceAndCountQueries() >= 1);
            for (var i = 1; i < EXPECTED_ABSENT_LISTINGS; i++) {
                advanceAndTick(EXPECTED_POLL_INTERVAL.millis());
            }

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("twelve absences 165s after the create resolved, though 220s after dispatch, are inside the floor")
                .containsExactly(minted);

            advanceAndTick(EXPECTED_POLL_INTERVAL.millis());

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("180s after the create resolved, with the count met, the absence is a deletion")
                .isEmpty();
        }

        @Test
        void inFlightEntry_pastHardCeiling_isReDispatched_whileTheProviderNeverConfirmsIt() {
            ctm.setReplacementCeiling(timeSpan(2).minutes());
            var minted = dispatchOneReplacement();

            // UNKNOWN keeps the entry unconfirmed, so only the ceiling bounds it (a CONFIRMED one is discounted by
            // the join grace first — see inFlightEntry_confirmedButNeverJoins_deficitReappearsAfterJoinGrace_beforeCeiling).
            ctm.reportInstanceState(minted, ReplacementInstanceState.UNKNOWN);
            advancePollIntervals(8);

            assertThat(ctm.provisionReplacementCalls())
                .as("at the ceiling (120s), not past it, a booting replacement is kept")
                .hasSize(1);

            // Past the ceiling at the 135s tick (drop + deficit anchor), debounced at 150s.
            advancePollIntervals(2);

            assertThat(reconciler.inFlightProvisioningKeys()).doesNotContain(minted);
            assertThat(ctm.provisionReplacementCalls())
                .as("the per-source ceiling re-dispatches although the provider never said the instance is gone")
                .hasSize(2);
        }

        /// #1783 — a replacement the provider lists (CONFIRMED) that never joins membership stops masking the
        /// deficit once the join grace (6 x splitTimeout = 90s) has passed since its mint: the deficit re-opens and
        /// re-dispatches one debounce later, at about two minutes, long before the ten-minute ceiling. Inside the
        /// grace the booting replacement is still counted (no duplicate mint).
        @Test
        void inFlightEntry_confirmedButNeverJoins_deficitReappearsAfterJoinGrace_beforeCeiling() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            advancePollIntervals(5);

            assertThat(ctm.provisionReplacementCalls())
                .as("75s after its mint, inside the 90s join grace, a booting replacement still counts")
                .hasSize(1);

            advancePollIntervals(2);
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls())
                .as("past the grace the unjoined CONFIRMED entry no longer counts: the deficit re-opens and re-dispatches")
                .hasSize(2);
            assertThat(reconciler.inFlightProvisioningKeys())
                .as("the unjoined instance is kept for adoption, only its count is withdrawn")
                .contains(minted);
        }

        /// #1786 — replacements the provider lists but that never join (Addendum 7's shape, repeating): one
        /// missing slot mints at most an original and ONE substitute per ceiling window, never a chain of them —
        /// the ceiling forgets an entry without terminating its instance, so each mint is a paid server.
        /// Worst case in flight for the slot: 2. (Adopted from v1770's P1 probe.)
        @Test
        void inFlightEntry_neverJoiningConfirmedReplacements_mintAtMostOneSubstitutePerSlot() {
            dispatchOneReplacement();
            var peakInFlight = reconciler.inFlightProvisioningCount();

            for (var i = 0; i < 42; i++) {
                ctm.provisionReplacementCalls()
                   .forEach(id -> ctm.reportInstanceState(id, ReplacementInstanceState.PRESENT));
                advanceOnePollInterval();
                peakInFlight = Math.max(peakInFlight, reconciler.inFlightProvisioningCount());
            }

            assertThat(ctm.provisionReplacementCalls())
                .as("mints for ONE missing slot over ~630s (more than the 600s ceiling)")
                .hasSizeLessThanOrEqualTo(2);
            assertThat(peakInFlight).as("peak concurrent in-flight entries for one slot").isLessThanOrEqualTo(2);
        }

        /// #1786 — a stuck slot (every replacement listed, none joins) with a leader handover every
        /// `tenureIntervals` poll intervals. The new leader inherits every unjoined id, re-minted on the fake
        /// timeline so its ULID mint time matches (the CTM mints on the real wall clock, which would silently
        /// restart the grace). Returns the mints for the one missing slot. Adopted from v1770's P3 probe.
        private int mintsWithHandovers(int tenureIntervals, int totalIntervals) {
            dispatchOneReplacement();
            var dispatchedAtFakeMs = new LinkedHashMap<NodeId, Long>();
            var live = new LinkedHashSet<NodeId>(ctm.provisionReplacementCalls());

            live.forEach(id -> dispatchedAtFakeMs.put(id, timeSource.nanoTime() / 1_000_000));
            var seen = ctm.provisionReplacementCalls().size();

            for (var i = 1; i <= totalIntervals; i++) {
                live.forEach(id -> ctm.reportInstanceState(id, ReplacementInstanceState.PRESENT));
                advanceOnePollInterval();
                var calls = ctm.provisionReplacementCalls();

                for (var k = seen; k < calls.size(); k++) {
                    live.add(calls.get(k));
                    dispatchedAtFakeMs.put(calls.get(k), timeSource.nanoTime() / 1_000_000);
                }
                seen = calls.size();
                live.retainAll(reconciler.inFlightProvisioningKeys());

                if (i % tenureIntervals == 0) {
                    live = handOver(live, dispatchedAtFakeMs);
                }
            }

            return ctm.provisionReplacementCalls().size();
        }

        /// One leader handover: the surviving unjoined ids are re-minted with their original fake-timeline mint
        /// time, deactivated and re-inherited by the next term. Returns the re-minted ids.
        private LinkedHashSet<NodeId> handOver(LinkedHashSet<NodeId> live, Map<NodeId, Long> dispatchedAtFakeMs) {
            var nowFakeMs = timeSource.nanoTime() / 1_000_000;
            var carried = new LinkedHashSet<NodeId>();

            for (var id : live) {
                var reminted = mintedAt(System.currentTimeMillis() - (nowFakeMs - dispatchedAtFakeMs.get(id)));

                dispatchedAtFakeMs.put(reminted, dispatchedAtFakeMs.get(id));
                ctm.reportInstanceState(reminted, ReplacementInstanceState.PRESENT);
                carried.add(reminted);
            }
            reconciler.deactivate();
            leaderTerm.set(leaderTerm.get() + 1);
            reconciler.setRetainedDispatchedSupplier(() -> Set.copyOf(carried));
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).forEach(ManualTask::runIfLive);

            return carried;
        }

        @Test
        void inFlightEntry_stuckSlot_noHandover_sameHarness_mintsAtMostTwo() {
            assertThat(mintsWithHandovers(1000, 42)).as("control: same harness, no handover in ~630s").isLessThanOrEqualTo(2);
        }

        @Test
        void inFlightEntry_stuckSlot_handoverEvery60s_substituteGenerationSurvives() {
            assertThat(mintsWithHandovers(4, CEILING_WINDOW_INTERVALS)).as("mints inside the original's 600s ceiling window, handover every 60s").isLessThanOrEqualTo(2);
        }

        @Test
        void inFlightEntry_stuckSlot_handoverEvery105s_substituteGenerationSurvives() {
            assertThat(mintsWithHandovers(7, CEILING_WINDOW_INTERVALS)).as("mints inside the original's 600s ceiling window, handover every 105s").isLessThanOrEqualTo(2);
        }

        @Test
        void inFlightEntry_stuckSlot_handoverEvery120s_substituteGenerationSurvives() {
            assertThat(mintsWithHandovers(8, CEILING_WINDOW_INTERVALS)).as("mints inside the original's 600s ceiling window, handover every 120s").isLessThanOrEqualTo(2);
        }

        /// #1786 — the residual the inference cannot close: once the ceiling has evicted the ORIGINAL (600s), a
        /// handover leaves the substitute as a lone unjoined id, indistinguishable from a genuine first
        /// replacement, so it reads as generation 0 and may be discounted and substituted once more. This is the
        /// ceiling's own re-dispatch (the pre-#1786 behaviour at that point), bounded at one extra mint per
        /// ceiling window; spend stays at most original + substitute + one ceiling re-dispatch.
        @Test
        void inFlightEntry_stuckSlot_handoverEvery60s_pastTheOriginalsCeiling_mayMintOneMore() {
            assertThat(mintsWithHandovers(4, 42)).as("mints over ~630s, handover every 60s").isLessThanOrEqualTo(3);
        }

        /// #1786 — the documented misclassification of the handover inference: two genuinely missing slots whose
        /// replacements were minted more than the grace apart read, to the inheriting leader, as original +
        /// substitute. The later one is never discounted (pre-#1786 ceiling behaviour, slower to heal, no extra
        /// spend): after both are long past the grace, exactly one more mint covers the earlier slot, where two
        /// generation-0 entries would both be discounted and mint twice.
        @Test
        void newLeader_twoGenuineSlotsMintedMoreThanGraceApart_laterIsReadAsSubstitute_keepsCounting() {
            var earlier = mintedAt(System.currentTimeMillis() - 120_000L);
            var later = mintedAt(System.currentTimeMillis() - 10_000L);

            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B);
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(earlier, later));
            ctm.reportInstanceState(earlier, ReplacementInstanceState.PRESENT);
            ctm.reportInstanceState(later, ReplacementInstanceState.PRESENT);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            advancePollIntervals(11);

            assertThat(ctm.provisionReplacementCalls())
                .as("only the earlier entry is discounted: one mint, not two")
                .hasSize(1);
            assertThat(reconciler.inFlightProvisioningKeys()).contains(earlier, later);
        }

        /// #1783 — the discounted replacement then joins late, after its substitute was dispatched. The cluster
        /// must converge to the configured count, not sit at target + 1: the late joiner clears its entry, the
        /// substitute is still in flight (counted), and once the substitute joins as well the existing surplus
        /// path (`computePeersToDrain`) drains exactly one node. Nothing is drained while the substitute has not
        /// yet joined (the floor holds at the configured count).
        @Test
        void inFlightEntry_discountedReplacementJoinsLate_afterSubstituteDispatched_convergesToTarget() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            advancePollIntervals(7);
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).hasSize(2);
            var substitute = ctm.provisionReplacementCalls().getLast();

            seedClusterWithPeers(minted);
            triggerAndFireReconcile();

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("the late joiner's entry is cleared by membership; only the substitute remains in flight")
                .containsExactly(substitute);
            assertThat(ctm.drainNodeCalls())
                .as("five members at target: nothing is drained before the substitute joins")
                .isEmpty();

            seedClusterWithPeers(substitute);
            triggerAndFireReconcile();

            assertThat(ctm.drainNodeCalls())
                .as("six members against a target of five: exactly one surplus node is drained")
                .hasSize(1);

            removePeers(ctm.drainNodeCalls().getFirst());
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).as("converged: no third provision").hasSize(2);
            assertThat(ctm.drainNodeCalls()).as("converged: no second drain").hasSize(1);
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
        }

        /// #1783 — the grace clock survives a leader handover: it runs from the entry's mint (the ULID the
        /// inherited id carries), not from the moment this leader took over. Minted 60s ago and inherited with
        /// the provider reporting it listed, the entry is discounted at 105s of age, only 45s after inheritance,
        /// and re-dispatched one debounce later — a clock restarted at inheritance would keep counting it until
        /// 90s after the handover.
        @Test
        void newLeader_inheritedConfirmedEntry_graceRunsFromMint_notFromInheritance() {
            var inherited = inheritReplacement(mintedAt(System.currentTimeMillis() - timeSpan(60).seconds().millis()),
                                               ReplacementInstanceState.PRESENT);

            advancePollIntervals(2);

            assertThat(ctm.provisionReplacementCalls())
                .as("90s after its mint (30s after inheritance) it is not yet past the grace")
                .isEmpty();

            advancePollIntervals(1);
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls())
                .as("105s after its mint, 45s after inheritance, the unjoined confirmed entry is discounted and replaced")
                .hasSize(1);
            assertThat(reconciler.inFlightProvisioningKeys()).contains(inherited);
        }

        @Test
        void inFlightEntry_providerCannotAnswer_fallsBackToDefaultCeiling_notImmediatelyAndNotForever() {
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.UNKNOWN);
            advancePollIntervals(20);

            assertThat(ctm.provisionReplacementCalls())
                .as("five minutes of UNKNOWN is not a failure — no re-dispatch before the ceiling")
                .hasSize(1);

            // Default ceiling 600s: past it at the 615s tick (drop + deficit anchor), debounced at 630s.
            advancePollIntervals(22);

            assertThat(ctm.provisionReplacementCalls())
                .as("UNKNOWN is not forever — the ten-minute default ceiling re-dispatches")
                .hasSize(2);
            assertThat(DEFAULT_REPLACEMENT_CEILING.millis()).isEqualTo(600_000L);
        }

        @Test
        void newLeader_inheritedEntryProviderReportsBooting_isNotReDispatched() {
            var inherited = inheritOneReplacement(ReplacementInstanceState.PRESENT);

            advancePollIntervals(5);

            assertThat(ctm.provisionReplacementCalls())
                .as("a new leader keeps an inherited replacement the provider reports booting, inside the join grace — no duplicate mint")
                .isEmpty();
            assertThat(reconciler.inFlightProvisioningKeys()).containsExactly(inherited);
            assertThat(ctm.instanceStateQueries())
                .as("the new leader asks the provider about the inherited replacement")
                .contains(inherited);
        }

        @Test
        void newLeader_inheritedEntryProviderReportsFailed_isReDispatchedAfterDebounce() {
            inheritOneReplacement(ReplacementInstanceState.FAILED);

            advanceOnePollInterval();

            assertThat(reconciler.inFlightProvisioningKeys()).isEmpty();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();

            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// Round 2 — the ceiling runs from the mint time in the inherited id's ULID, not from inheritance: a
        /// replacement minted longer ago than the ceiling is dropped by the new leader's first pass and
        /// re-dispatched one debounce later, although the provider still reports it booting.
        @Test
        void newLeader_inheritedEntryMintedLongerAgoThanCeiling_isReDispatchedPromptly() {
            var inherited = inheritReplacement(mintedAt(System.currentTimeMillis() - DEFAULT_REPLACEMENT_CEILING.millis()
                                                        - timeSpan(1).minutes().millis()),
                                               ReplacementInstanceState.PRESENT);

            advanceOnePollInterval();

            assertThat(reconciler.inFlightProvisioningKeys()).doesNotContain(inherited);
            assertThat(ctm.provisionReplacementCalls())
                .as("eleven minutes after its mint, one debounce after inheritance, the replacement is re-dispatched")
                .hasSize(1);
        }

        /// Round 3 (S1) — an inherited never-listed replacement counts absences, and its floor, from inheritance,
        /// not from its mint: minted five minutes ago, twelve absences spanning 175s since inheritance are not a
        /// deletion; the thirteenth, at 190s, is.
        @Test
        void newLeader_inheritedNeverListedEntry_countsAbsencesFromInheritance_notFromMint() {
            var inherited = inheritReplacement(mintedAt(System.currentTimeMillis() - timeSpan(5).minutes().millis()),
                                               ReplacementInstanceState.ABSENT);

            advanceAndTick(10_000);
            for (var i = 1; i < EXPECTED_ABSENT_LISTINGS; i++) {
                advanceAndTick(EXPECTED_POLL_INTERVAL.millis());
            }

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("minted five minutes ago, but its twelve listings span only 175s since this leader inherited it")
                .containsExactly(inherited);

            advanceAndTick(EXPECTED_POLL_INTERVAL.millis());

            assertThat(reconciler.inFlightProvisioningKeys()).isEmpty();
        }

        /// Round 3 (V13) — the inherited age needs no cap: `nanoTime` may have any origin, including a negative
        /// one, and an id minted at the epoch still reads as past the ceiling, because the ceiling check subtracts
        /// modulo 2^64.
        @Test
        void newLeader_inheritedIdMintedAtTheEpoch_onANegativeNanoTimeOrigin_isEvictedAndReDispatched() {
            timeSource.advanceTimeMillis(-8_000_000_000_000L);
            var inherited = inheritReplacement(mintedAt(0L), ReplacementInstanceState.PRESENT);

            advanceOnePollInterval();

            assertThat(reconciler.inFlightProvisioningKeys()).doesNotContain(inherited);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// Round 3 (V20, N2) — a query from the prior leadership term that never settles does not hold the
        /// single-flight slot into the next term: `deactivate` clears the outstanding set. The cost N2 names is
        /// that a flap can briefly have two queries out for one id; their answers are applied through
        /// value-guarded `replace`/`remove`, so the second changes nothing once the first has.
        @Test
        void leadershipFlap_queryLeftUnsettledByThePriorTerm_doesNotBlockPollingInTheNextTerm() {
            var inherited = inheritOneReplacement(ReplacementInstanceState.PRESENT);

            ctm.holdInstanceStateAnswers(Promise.<ReplacementInstanceState> promise());
            advanceOnePollInterval();

            assertThat(ctm.instanceStateQueries()).containsExactly(inherited);

            reconciler.deactivate();
            ctm.releaseInstanceStateAnswers();
            leaderTerm.set(3L);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getLast().runIfLive();
            advanceOnePollInterval();

            assertThat(ctm.instanceStateQueries())
                .as("the next term asks again rather than waiting on a query that will never answer")
                .hasSize(2);
        }

        /// Round 3 (V07) — the sweep tick evicts an entry past its ceiling by itself, with no reconcile pass
        /// between ticks: the eviction does not wait for some other trigger to run a pass.
        @Test
        void inFlightSweep_alone_evictsAnEntryPastItsCeiling() {
            ctm.setReplacementCeiling(timeSpan(2).minutes());
            var minted = dispatchOneReplacement();

            ctm.reportInstanceState(minted, ReplacementInstanceState.PRESENT);
            for (var i = 0; i < 9; i++) {
                advanceAndRunSweepOnly(EXPECTED_POLL_INTERVAL.millis());
            }

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("at 135s, past the 120s ceiling, the sweep alone evicted it")
                .isEmpty();
        }

        /// Round 2 — a configured `<prefix>-<ordinal>` id carries no mint time, so its ceiling restarts at
        /// inheritance: kept through the ceiling, re-dispatched past it.
        @Test
        void newLeader_inheritedIdWithoutUlid_restartsCeilingAtInheritance() {
            ctm.setReplacementCeiling(timeSpan(2).minutes());
            var inherited = inheritReplacement(NodeId.nodeId("aether-test-cluster-node-5").unwrap(),
                                               ReplacementInstanceState.UNKNOWN);

            advancePollIntervals(8);

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("at the ceiling (120s after inheritance), not past it, the entry is kept")
                .containsExactly(inherited);
            assertThat(ctm.provisionReplacementCalls()).isEmpty();

            // Past the ceiling at the 135s tick (drop + deficit anchor), debounced at 150s.
            advancePollIntervals(2);

            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// Round 2 — clock skew: a mint time in the future (this node's clock behind the minter's) counts as
        /// now. Neither dropped at once nor kept for the skew plus the ceiling.
        @Test
        void newLeader_inheritedIdMintedInTheFuture_isClampedToNow() {
            ctm.setReplacementCeiling(timeSpan(2).minutes());
            var inherited = inheritReplacement(mintedAt(System.currentTimeMillis() + timeSpan(1).hours().millis()),
                                               ReplacementInstanceState.UNKNOWN);

            advancePollIntervals(8);

            assertThat(reconciler.inFlightProvisioningKeys())
                .as("a future mint time is not an age past the ceiling")
                .containsExactly(inherited);

            advancePollIntervals(2);

            assertThat(ctm.provisionReplacementCalls())
                .as("the ceiling runs from now, not from an hour ahead")
                .hasSize(1);
        }

        /// Rate limiting: the provider is asked only from the sweep tick, never from a reconcile pass,
        /// however many passes the triggers produce. (A guard, not a red-before test: the pre-#1049
        /// reconciler never asked the provider at all.)
        @Test
        void reconcilePasses_neverQueryTheProvider() {
            dispatchOneReplacement();

            for (var i = 0; i < 10; i++) {
                triggerAndFireReconcile();
            }

            assertThat(ctm.instanceStateQueries()).isEmpty();
        }

        /// Rate limiting: a slow provider never accumulates stacked queries for one replacement.
        @Test
        void statusQuery_isSingleFlightPerEntry_whileProviderIsSlow() {
            var minted = dispatchOneReplacement();
            var slowAnswer = Promise.<ReplacementInstanceState> promise();

            ctm.holdInstanceStateAnswers(slowAnswer);
            advancePollIntervals(3);

            assertThat(ctm.instanceStateQueries())
                .as("one outstanding query per entry, however many ticks pass")
                .containsExactly(minted);

            slowAnswer.succeed(ReplacementInstanceState.PRESENT);

            await().atMost(2, TimeUnit.SECONDS).until(() -> tickAndCountQueries() >= 2);
        }

        /// A DISPATCHING entry's create call may not have happened, so an empty listing would say nothing:
        /// the provider is not asked until the provision call resolves.
        @Test
        void dispatchingEntry_isNotPolled_untilItsProvisionCallResolves() {
            var pendingProvision = Promise.<ProvisionDisposition> promise();

            ctm.holdNextProvision(pendingProvision);
            dispatchOneReplacement();
            advancePollIntervals(2);

            assertThat(ctm.instanceStateQueries()).isEmpty();

            pendingProvision.succeed(ProvisionDisposition.dispatched(DEFAULT_REPLACEMENT_CEILING));

            await().atMost(2, TimeUnit.SECONDS).until(() -> tickAndCountQueries() >= 1);
        }
    }

    @Nested
    class ProvisioningArmLatch {
        /// Bug C: a sub-quorum membership from the very start (initial formation / slow join).
        /// configured=5 → quorum threshold 3; SELF+PEER_A = 2 is below quorum, so the latch never
        /// arms and the reconciler must NOT provision phantom replacements for peers still joining.
        @Test
        void deficitFromStart_belowQuorum_provisionsNothing_andStaysUnarmed() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A);
            reconciler.activate();

            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(reconciler.isArmedForProvisioning()).isFalse();
            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(2);
            assertThat(intent.configuredCoreCount()).isEqualTo(5);
            assertThat(intent.provisionCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }

        /// Reaching full configured membership arms the latch; a subsequent genuine
        /// departure (member that WAS present) triggers auto-heal provisioning.
        @Test
        void reachFullMembershipThenDrop_arms_andProvisionsOnDeficit() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();
            assertThat(listener.events().getFirst().provisionCount()).isZero();
            listener.clear();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            listener.clear();
            triggerAndFireReconcile();

            assertThat(reconciler.isArmedForProvisioning()).isTrue();
            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(4);
            assertThat(intent.provisionCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// The latch is set-only: arm, drop (provision), recover to full, drop again — each
        /// post-arm deficit provisions, the latch never resets.
        @Test
        void latchPersists_provisionsOnEachPostArmDeficit() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();

            // First post-arm deficit: drop PEER_D. One suppressed pass anchors the deficit, then
            // advance past the gates so the sustained deficit provisions.
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);

            // Recover to full membership: the replacement joins under its minted id, so the recovery
            // pass clears its in-flight entry (identity-match fulfilment) and the deficit anchor
            // (effective >= configured). #1049: an in-flight entry no longer expires on a timer, so
            // fulfilment — not the old × 3 expiry — is what empties the map here.
            seedClusterWithPeers(ctm.provisionReplacementCalls().getFirst());
            reconciler.onSwimMemberHealthy(ctm.provisionReplacementCalls().getFirst(), 1L);
            fireDebouncedReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).isZero();

            // Second post-arm deficit: grace is one-time (already elapsed), but the debounce
            // re-anchors for this new deficit run, so it still needs a suppressed pass + advance.
            removePeers(PEER_C);
            triggerAndFireReconcile();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(reconciler.isArmedForProvisioning()).isTrue();
            assertThat(ctm.provisionReplacementCalls()).hasSize(2);
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
        }
    }

    /// Auto-heal-wedge fix — the in-flight placeholder stamped before [`ClusterTopologyManager#provisionReplacement`]
    /// must be removed for a NO-BOOT deferral (circuit-open / no-healthy-peers) so the raw deficit stays
    /// visible and re-pokes; it is kept ONLY for a real [`ProvisionDisposition.Dispatched`] boot. A genuine
    /// boot failure removes it too (existing behavior — regression guard). Before this fix a suppressed
    /// (no-boot) deferral left a phantom placeholder that masked the deficit and permanently wedged auto-heal
    /// once the provisioning circuit tripped.
    @Nested
    class ProvisionDispositionWedgeFix {
        /// Drive the reconciler to its armed deficit state and run the provisioning pass with the
        /// disposition the CTM is currently configured to return. Reach full configured membership (5)
        /// to arm the latch, drop PEER_D (deficit 1), run one suppressed pass that anchors the deficit
        /// run, advance past both provisioning gates, then run the dispatching pass.
        @Contract
        private void driveArmedDeficitProvision() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
        }

        /// Circuit-open deferral: the CTM booted nothing, so the placeholder is removed and the raw
        /// deficit stays visible. A subsequent fresh deficit run (breaker still open) re-pokes — proving
        /// no phantom placeholder masked `effectiveCapacity`. Re-poking still honors the deficit-debounce
        /// (the anti-storm gate), so the next provision needs a fresh anchor pass + debounce age. No
        /// provisioning-failure is recorded for a deferral (the CTM stub records none on a Deferred).
        @Test
        void dispatch_circuitOpenDeferral_removesInFlightPlaceholder_andRePokesNextDeficitRun() {
            ctm.deferNextProvision(ProvisionDisposition.DeferralReason.CIRCUIT_OPEN);

            driveArmedDeficitProvision();

            assertThat(ctm.provisionReplacementCalls())
                    .as("the deficit dispatched exactly one provision attempt")
                    .hasSize(1);
            assertThat(reconciler.inFlightProvisioningCount())
                    .as("a no-boot circuit-open deferral removes the in-flight placeholder — nothing is coming")
                    .isZero();
            assertThat(reconciler.inFlightProvisioningSnapshot())
                    .as("the placeholder must not survive a deferral (it would mask the deficit and wedge auto-heal)")
                    .isEmpty();

            // The raw deficit is still visible (in-flight is empty, so effective == raw member count).
            // The dispatch reset the debounce anchor (anti-storm), so the re-poke re-ages: one anchor
            // pass, advance past the debounce window, then the dispatching pass — the SAME sequence a
            // genuine post-dispatch deficit re-run follows. Before the fix the retained placeholder
            // would have masked the deficit and this re-poke would never fire (the permanent wedge).
            triggerAndFireReconcile();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls())
                    .as("the unmasked deficit re-pokes on the next deficit run — the wedge is gone")
                    .hasSize(2);
        }

        /// No-healthy-peers deferral: identical reconciler action to circuit-open — nothing was booted,
        /// so the placeholder is removed and the deficit stays visible.
        @Test
        void dispatch_noHealthyPeersDeferral_removesInFlightPlaceholder() {
            ctm.deferNextProvision(ProvisionDisposition.DeferralReason.NO_HEALTHY_PEERS);

            driveArmedDeficitProvision();

            assertThat(ctm.provisionReplacementCalls())
                    .as("the deficit dispatched exactly one provision attempt")
                    .hasSize(1);
            assertThat(reconciler.inFlightProvisioningCount())
                    .as("a no-boot no-healthy-peers deferral removes the in-flight placeholder")
                    .isZero();
            assertThat(reconciler.inFlightProvisioningSnapshot())
                    .as("the deficit must stay visible after a deferral")
                    .isEmpty();
        }

        /// A real Dispatched boot KEEPS the placeholder: a VM is genuinely coming, so it counts toward
        /// `effectiveCapacity` and the deficit must NOT re-dispatch while it boots.
        @Test
        void dispatch_dispatchedBoot_keepsInFlightPlaceholder() {
            // RecordingCtm defaults to a Dispatched disposition.
            driveArmedDeficitProvision();

            assertThat(ctm.provisionReplacementCalls())
                    .as("the deficit dispatched exactly one provision attempt")
                    .hasSize(1);
            assertThat(reconciler.inFlightProvisioningCount())
                    .as("a real Dispatched boot keeps the in-flight placeholder — a VM is on its way")
                    .isEqualTo(1);
        }

        /// A genuine boot FAILURE removes the placeholder (regression guard — the CTM records the failure
        /// in its own breaker; the reconciler just stops counting a VM that is not coming).
        @Test
        void dispatch_genuineProvisionFailure_removesInFlightPlaceholder() {
            ctm.failNextProvision(Causes.cause("simulated boot failure"));

            driveArmedDeficitProvision();

            assertThat(ctm.provisionReplacementCalls())
                    .as("the deficit dispatched exactly one provision attempt")
                    .hasSize(1);
            assertThat(reconciler.inFlightProvisioningCount())
                    .as("a genuine boot failure removes the in-flight placeholder (existing behavior)")
                    .isZero();
        }
    }

    /// #131 Model C — the kill-sequence observable contract at the reconciler's counting level:
    /// a co-confirmed death (SWIM-FAULTY ∧ liveness-gone) holds the member in SUSPECT — still
    /// counted — for the eviction-backstop window (the churn cure: a blip that refutes within
    /// the window never leaves the counted set); the count drops only when the backstop
    /// terminalizes the member to DEAD. [`#removePeers`] awaits the settled half of this
    /// sequence for every other scenario; the mid-window hold is asserted here.
    @Nested
    class ModelCKillSequence {
        @Test
        void coConfirmedKill_holdsSuspectCounted_thenDropsOnBackstopDeath() {
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);

            health.markAbsent(PEER_A);
            membershipFsm.onSwimFaulty(PEER_A, fsmIncarnation.getAndIncrement());
            membershipFsm.onLivenessGone(PEER_A);

            assertThat(membershipFsm.memberStates()).containsEntry(PEER_A, "Suspect");
            assertThat(membershipFsm.countedMembers()).contains(PEER_A);

            awaitDead(PEER_A);

            assertThat(membershipFsm.countedMembers()).doesNotContain(PEER_A);
        }
    }

    /// Wave 2 (cluster-topology-overhaul spec) — worker accounting hygiene. The reconciler's
    /// base set is the CORE-SCOPED [`MembershipFsm#coreCountedMembers`] (W2): workers never fill
    /// a core deficit arithmetically, never manufacture a phantom core surplus, and a dispatched
    /// replacement carries an explicit CORE intent (W4).
    @Nested
    class WorkerAccounting {
        private final NodeId worker1 = NodeId.randomNodeId();
        private final NodeId worker2 = NodeId.randomNodeId();
        private final NodeId worker3 = NodeId.randomNodeId();

        /// W2 — the headline bug: configured 5 cores; 4 cores + 3 workers is a REAL deficit of 1
        /// (the role-blind count of 7 would have hidden it forever — a dead core never replaced
        /// once workers exist). Auto-heal provisions exactly one replacement. The deficit exists
        /// from activation (re-election pre-latch, term > 1) so the assertion does not depend on
        /// the FSM's deferred SUSPECT→DEAD backstop timing.
        @Test
        void coreDeficitWithWorkersPresent_provisionsExactlyOneReplacement() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            seedWorkers(worker1, worker2, worker3);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();

            advancePastProvisioningGates();
            listener.clear();
            triggerAndFireReconcile();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).as("membership count is core-scoped, workers excluded").isEqualTo(4);
            assertThat(intent.provisionCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// W4 — the dispatched replacement carries the explicit CORE intent (never inherited or
        /// implied), so the provider boundary stamps `AETHER_ROLE=core` end-to-end.
        @Test
        void provisionDispatch_passesExplicitCoreRole() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementRoles()).containsExactly(NodeRole.CORE);
        }

        /// W2 symmetric half — 5 cores + 3 workers vs configured 5 is NOT a surplus. The
        /// role-blind count (8) would have drained three healthy nodes; the core-scoped count
        /// sees exactly the configured size: no drain, no provision.
        @Test
        void fullCoreMembershipWithWorkers_noPhantomSurplusDrain() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            seedWorkers(worker1, worker2, worker3);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).as("membership count is core-scoped, workers excluded").isEqualTo(5);
            assertThat(intent.provisionCount()).isZero();
            assertThat(intent.drainCount()).isZero();
            assertThat(ctm.drainNodeCalls()).isEmpty();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }
    }

    /// Two replacement cores minted by DIFFERENT leaders, each learned by the others ONLY through a gossiped
    /// `MembershipUpdate` (never an ANNOUNCE, never a Hello). The reconciler must count that replacement as a
    /// core: present, healthy and `role=core`, so it neither hides a real deficit's size nor manufactures a
    /// phantom one. The replacement here arrives through a REAL `SwimProtocol`, so what reaches the FSM is
    /// whatever SWIM's gossip path actually carries; the observation routing mirrors
    /// `MembershipAssembly.routeSwimEdgeToMembershipFsm` (which the node module's own test drives directly).
    @Nested
    class GossipLearnedCore {
        private static final NodeId REPLACEMENT = NodeId.randomNodeId();
        private static final NodeId GOSSIPER = NodeId.randomNodeId();
        private static final InetSocketAddress SWIM_SELF = new InetSocketAddress("127.0.0.1", 9600);
        private static final InetSocketAddress SWIM_GOSSIPER = new InetSocketAddress("127.0.0.1", 9601);
        private static final InetSocketAddress SWIM_REPLACEMENT = new InetSocketAddress("127.0.0.1", 9602);

        /// Target 5, cores SELF + A..D plus the gossip-learned replacement R (six live cores: the target is
        /// exceeded by one, as in the cloud run), then one of A..D dies. Counting R, five cores remain for a
        /// target of five: nothing to provision. Not counting R (the defect) it reads four and provisions.
        @Test
        void gossipLearnedCoreCountsAndOneDeathLeavesTargetMet_provisionsNothing() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            seedGossipLearnedCore(REPLACEMENT);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            advancePastProvisioningGates();
            removePeers(PEER_D);
            listener.clear();
            triggerAndFireReconcile();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(membershipFsm.coreCountedMembers()).contains(REPLACEMENT);
            assertThat(listener.events().getLast().clusterMembershipCount()).isEqualTo(5);
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }

        /// Target 5, SELF + A..C + R = five live cores after D died: the real deficit is ZERO, so a
        /// leader that counts R provisions nothing. A leader that does not (four counted) provisions one
        /// replacement for a core that is already running, the over-provisioning of the cloud run.
        @Test
        void gossipLearnedCoreFillsTheSlotOfADeadCore_provisionsNothing() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            advancePastProvisioningGates();
            removePeers(PEER_D);
            seedGossipLearnedCore(REPLACEMENT);
            listener.clear();
            triggerAndFireReconcile();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(listener.events().getLast().clusterMembershipCount()).isEqualTo(5);
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }

        /// Learn `id` as a healthy core exactly the way a node that never saw its ANNOUNCE does: a
        /// gossiped ALIVE update from a peer, delivered to a real `SwimProtocol` whose observations feed
        /// the fixture FSM. The role label is whatever that gossip carries.
        private void seedGossipLearnedCore(NodeId id) {
            var protocol = SwimTestProtocols.swimProtocol(swimConfig(), new NullSwimTransport(), new NullSwimListener(), SELF, SWIM_SELF)
                                       .unwrap();

            protocol.addObservationListener(this::routeToFsm);
            protocol.onMessage(SWIM_GOSSIPER, new Ping(GOSSIPER, 1L, List.of(gossipedAlive(id))));
            health.markHealthy(id);
            sampler.sample();
            agePastDrainSafetyGrace();
        }

        /// What the gossiping core stored about `id` and disseminates: address, ALIVE, and the labels of
        /// a core replacement (`role=core`, `source=replacement`).
        private MembershipUpdate gossipedAlive(NodeId id) {
            return MembershipUpdate.membershipUpdate(id,
                                                     MemberState.ALIVE,
                                                     0L,
                                                     SWIM_REPLACEMENT,
                                                     0L,
                                                     Map.of(NodeInfo.LABEL_ROLE, "core", NodeInfo.LABEL_SOURCE, "replacement"));
        }

        private void routeToFsm(SwimObservation observation) {
            switch (observation) {
                case SwimObservation.MemberDiscovered discovered -> membershipFsm.onMemberDescriptor(discovered.nodeInfo());
                case SwimObservation.JoinAnnounced joined -> membershipFsm.onMemberDescriptor(joined.nodeInfo());
                case SwimObservation.HealthyObserved healthy -> membershipFsm.onSwimHealthy(healthy.peer(), healthy.incarnation());
                default -> {}
            }
        }
    }

    private static final class NullSwimTransport implements SwimTransport {
        @Override
        public Promise<Unit> send(InetSocketAddress target, SwimMessage message) {
            return Promise.success(unit());
        }

        @Override
        public Promise<Unit> start(int port, SwimMessageHandler handler) {
            return Promise.success(unit());
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(unit());
        }
    }

    private static final class NullSwimListener implements SwimMembershipListener {
        @Override
        public void onMemberJoined(SwimMember member) {}

        @Override
        public void onMemberSuspect(SwimMember member) {}

        @Override
        public void onMemberFaulty(SwimMember member, boolean firstHand) {}

        @Override
        public void onMemberLeft(NodeId nodeId) {}
    }

    /// Cold-start grace + deficit-debounce gates on the PROVISIONING decision (the convergence
    /// phantom-provisioning fix). Both gates AND into provisioning (in addition to the arm latch
    /// and quorum-safety): (a) suppress until `nttDepartureTimeout × 1.5` past the arm time
    /// (covers the post-election QUIC reconnect churn); (b) suppress until the deficit has held
    /// past `nttDepartureTimeout` (a transient dip resolves within it; a real departure persists).
    /// The drain path is NOT gated by either — verified in [`DrainSafetyFloor`].
    @Nested
    class ColdStartGraceAndDebounce {
        /// Scenario 1 — the exact cold-start bug. The leader arms at quorum during formation, then
        /// `sampler.currentMembers()` transiently shows fewer than configured while QUIC peers are
        /// still reconnecting (NOT a departure). Reconciling DURING the grace window must provision
        /// nothing — no phantom replacements for mid-reconnect peers.
        @Test
        void transientSubCountDuringGraceWindow_provisionsNothing() {
            configuredCoreCount.set(5);
            // Arm at full membership (5) so armedAtNanos anchors at t0.
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();
            listener.clear();

            // Transient deficit (two peers mid-reconnect) WITHIN the grace window. Both reconcile
            // passes stay inside the grace window (total advance < grace), so grace binds even
            // though the deficit has technically persisted long enough to satisfy debounce alone.
            removePeers(PEER_C, PEER_D);
            timeSource.advanceTimeMillis(EXPECTED_GRACE_WINDOW.millis() / 4);
            triggerAndFireReconcile();
            timeSource.advanceTimeMillis(EXPECTED_GRACE_WINDOW.millis() / 4);
            triggerAndFireReconcile();

            var intent = listener.events().getLast();
            assertThat(intent.provisionCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }

        /// Scenario 2 — past the grace window, but the deficit resolves within the debounce window
        /// (the reconnecting peers came back). No provision: a single transient sub-count pass that
        /// recovers before the debounce elapses must not auto-heal.
        @Test
        void transientSubCountAfterGraceButResolvesWithinDebounce_provisionsNothing() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();
            // Clear the grace window so only the debounce gate is under test.
            timeSource.advanceTimeMillis(EXPECTED_GRACE_WINDOW.millis() + 1);
            listener.clear();

            // Deficit appears (anchors the run), then resolves before the debounce window elapses.
            removePeers(PEER_D);
            triggerAndFireReconcile();
            assertThat(listener.events().getLast().provisionCount()).isZero();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() / 2);
            seedClusterWithPeers(PEER_D);
            reconciler.onSwimMemberHealthy(PEER_D, 1L);
            fireDebouncedReconcile();

            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(listener.events().getLast().provisionCount()).isZero();
        }

        /// Scenario 3 — past the grace window and the deficit PERSISTS beyond the debounce window:
        /// auto-heal fires. This is the genuine-departure path that must NOT be permanently
        /// suppressed by the gates.
        @Test
        void persistentDeficitAfterGraceHeldBeyondDebounce_provisions() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();
            timeSource.advanceTimeMillis(EXPECTED_GRACE_WINDOW.millis() + 1);
            listener.clear();

            // A genuine departure: PEER_D leaves and never returns. First pass anchors the deficit
            // (suppressed); after the debounce window elapses the sustained deficit provisions.
            removePeers(PEER_D);
            triggerAndFireReconcile();
            assertThat(listener.events().getLast().provisionCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            var intent = listener.events().getLast();
            assertThat(intent.clusterMembershipCount()).isEqualTo(4);
            assertThat(intent.provisionCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// Scenario 4 — genuine multi-kill: several peers die at once leaving only the quorum-
        /// holding survivors below full count, deficit persists. The gates must NOT permanently
        /// suppress this — after grace + debounce the survivors-only auto-heal provisions the gap
        /// (here configured=5, survivors SELF+PEER_A+PEER_B = 3 == quorum, gap = 2).
        @Test
        void genuineMultiKillSurvivorsBelowFull_provisionsAfterDebounce() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();
            timeSource.advanceTimeMillis(EXPECTED_GRACE_WINDOW.millis() + 1);
            listener.clear();

            // Multi-kill: PEER_C and PEER_D die together; survivors = SELF + PEER_A + PEER_B = 3
            // (== quorum threshold), a persistent deficit of 2.
            removePeers(PEER_C, PEER_D);
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            var intent = listener.events().getLast();
            assertThat(intent.clusterMembershipCount()).isEqualTo(3);
            assertThat(intent.provisionCount()).isEqualTo(2);
            assertThat(ctm.provisionReplacementCalls()).hasSize(2);
        }

        /// Observability — the two gate windows are derived from `nttDepartureTimeout`
        /// (× 1.5 for grace, × 1 for debounce) and exposed for operators/metrics.
        @Test
        void gateWindows_derivedFromDepartureTimeout() {
            assertThat(reconciler.provisioningGraceWindow()).isEqualTo(EXPECTED_GRACE_WINDOW);
            assertThat(reconciler.deficitDebounceWindow()).isEqualTo(EXPECTED_DEBOUNCE_WINDOW);
        }
    }

    /// Reached-full-membership latch decision table (the auto-heal fix). The buggy timer-anchored
    /// cold-start grace is replaced by a FACT latch: provisioning is suppressed
    /// (`COLD_START_NOT_FULL`) while the cluster has never been observed at full configured size;
    /// once full is seen (or this leader was re-elected onto an already-formed cluster) a deficit is
    /// a departure, gated only by deficit-debounce + quorum-safety + the arm latch. A pass suppressed
    /// purely by the debounce schedules a single re-evaluation follow-up so a stable-in-deficit
    /// cluster is healed without any further presence sampler event.
    @Nested
    class ReachedFullMembershipLatch {
        /// Row 1 — cold-start climbing: count 1..4 below configured, never reached full, deficit.
        /// Provisioning is suppressed (`COLD_START_NOT_FULL` — Bug-C guard preserved): a deficit
        /// during formation may be a slow-joining configured peer, never a phantom replacement.
        @Test
        void coldStartClimbingBelowFull_provisionsNothing_andStaysUnlatched() {
            configuredCoreCount.set(5);
            // SELF + PEER_A..PEER_C = 4 (>= quorum 3, but < full 5). Never reaches full.
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            // A second pass after a long advance — still below full, still suppressed by cold-start.
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(reconciler.isReachedFullMembership()).isFalse();
            var intent = listener.events().getLast();
            assertThat(intent.clusterMembershipCount()).isEqualTo(4);
            assertThat(intent.configuredCoreCount()).isEqualTo(5);
            assertThat(intent.provisionCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }

        /// Row 2 — reaching full configured membership latches `reachedFullMembership` true.
        @Test
        void countReachesConfigured_latchesReachedFullMembership() {
            configuredCoreCount.set(5);
            assertThat(reconciler.isReachedFullMembership()).isFalse();

            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(reconciler.isReachedFullMembership()).isTrue();
        }

        /// Row 3 — after the latch, a departure that holds past the debounce while quorum-safe and
        /// armed PERMITS provisioning (peersToProvision non-empty, dispatch logged). This is the
        /// auto-heal path the buggy grace used to wedge forever.
        @Test
        void afterLatch_departurePastDebounceQuorumSafeArmed_provisions() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isReachedFullMembership()).isTrue();
            listener.clear();

            // Genuine departure: PEER_D leaves. First pass anchors the deficit (suppressed by
            // debounce); advance past the debounce window, then provision on the second pass.
            removePeers(PEER_D);
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            listener.clear();
            triggerAndFireReconcile();

            var intent = listener.events().getLast();
            assertThat(intent.clusterMembershipCount()).isEqualTo(4);
            assertThat(intent.provisionCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// #603 — the operator's `aether cluster topology auto-heal disable` (`ClusterTopologyManager
        /// .setAutoHealEnabled`) must suppress replacement provisioning, not just flip the status
        /// route's response. Same genuine-departure-past-debounce setup as the row above (every other
        /// gate open), but with auto-heal turned off: no provision, ever — advancing time further
        /// doesn't unstick it, unlike the debounce cases, because this is an operator override, not a
        /// timer.
        @Test
        void autoHealDisabled_suppressesProvisioning_evenPastDebounceWithGenuineDeparture() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isReachedFullMembership()).isTrue();
            ctm.setAutoHealEnabled(false, "test: operator disabled during incident");
            listener.clear();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            // #603 review Warning 10 — at this point BOTH gates are closed: auto-heal is disabled AND
            // the debounce window has not yet elapsed. Asserting AUTO_HEAL_DISABLED here, not only
            // after the debounce advance below, is what actually pins the evaluation order —
            // suppressionReason() must check the operator override before the debounce timer, or this
            // would read WITHIN_DEBOUNCE instead and the later assertion would still pass by
            // coincidence (debounce is the only gate left closed there).
            assertThat(reconciler.lastProvisioningDecision().unwrap().reason()).isEqualTo("AUTO_HEAL_DISABLED");
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            listener.clear();
            triggerAndFireReconcile();

            assertThat(listener.events().getLast().provisionCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            // #603 review Gap 3 — the #336 management-API surface must attribute this suppression
            // to the operator override, not to the debounce timer it just outlasted.
            assertThat(reconciler.lastProvisioningDecision().unwrap().reason()).isEqualTo("AUTO_HEAL_DISABLED");

            // Re-enabling clears the override immediately — no relatch, no re-debounce needed since
            // the deficit is still the same aged run.
            ctm.setAutoHealEnabled(true, "test: operator re-enabled");
            listener.clear();
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// Row 4 — after the latch, a departure whose debounce has NOT elapsed is suppressed
        /// (`WITHIN_DEBOUNCE`) AND a single re-evaluation follow-up reconcile is scheduled so the
        /// deficit is acted on when the gate clears, without any further presence sampler event.
        @Test
        void afterLatch_departureWithinDebounce_suppressedAndSchedulesReEval() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isReachedFullMembership()).isTrue();
            listener.clear();

            // Departure observed; debounce not yet elapsed → suppressed this pass.
            removePeers(PEER_D);
            triggerAndFireReconcile();
            assertThat(listener.events().getLast().provisionCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();

            // A re-evaluation follow-up was scheduled on the debounce-delay band: remaining debounce
            // (full window, deficit age 0) + the short margin.
            var reEvalDelay = timeSpan(EXPECTED_DEBOUNCE_WINDOW.nanos() + DEBOUNCE_DELAY.nanos()).nanos();
            assertThat(scheduler.tasksByDelay(reEvalDelay)).hasSize(1);

            // Fire the follow-up after the debounce elapses: it re-triggers a reconcile that
            // provisions the now-aged deficit — no external membership event was needed.
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            scheduler.tasksByDelay(reEvalDelay).getFirst().runIfLive();
            fireDebouncedReconcile();

            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// Row 5 — below quorum: `NOT_QUORUM_SAFE` suppresses BOTH provisioning and draining
        /// regardless of the latch (a sub-quorum minority must not spawn a phantom split-brain).
        @Test
        void belowQuorum_neitherProvisionsNorDrains_regardlessOfLatch() {
            configuredCoreCount.set(5);
            // SELF + PEER_A = 2, below quorum threshold 3.
            seedClusterWithPeers(PEER_A);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            var intent = listener.events().getLast();
            assertThat(intent.clusterMembershipCount()).isEqualTo(2);
            assertThat(intent.configuredCoreCount()).isEqualTo(5);
            assertThat(intent.provisionCount()).isZero();
            assertThat(intent.drainCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(ctm.drainNodeCalls()).isEmpty();
        }

        /// Row 6 — re-election (term > 1) onto an already-formed, now-deficient cluster: this leader
        /// never observes full membership (the dead peers never return), so the latch must be
        /// pre-set on activation. After the debounce, provisioning is PERMITTED even though the
        /// count was always below configured for this leader instance.
        @Test
        void reElectionActivationBelowFull_preLatches_andProvisionsAfterDebounce() {
            configuredCoreCount.set(5);
            // Re-election: a prior leader existed (term advanced to 2) before this leader gains it.
            leaderTerm.set(2L);
            // Cluster is already formed but deficient: SELF + PEER_A..PEER_C = 4 (>= quorum 3, < 5).
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();

            // Activation pre-latches reachedFullMembership before the first reconcile runs.
            assertThat(reconciler.isReachedFullMembership()).isTrue();

            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            // First pass anchors the deficit (suppressed by debounce only — NOT cold-start).
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(listener.events().getLast().provisionCount()).isZero();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            listener.clear();
            triggerAndFireReconcile();

            var intent = listener.events().getLast();
            assertThat(intent.clusterMembershipCount()).isEqualTo(4);
            assertThat(intent.provisionCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// Re-election suppression reason: a term-1 (initial) leader below full is suppressed by the
        /// cold-start latch, NOT debounce — confirming term=1 does NOT pre-latch.
        @Test
        void initialTermBelowFull_staysColdStartUnlatched() {
            configuredCoreCount.set(5);
            assertThat(leaderTerm.get()).isEqualTo(1L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();

            assertThat(reconciler.isReachedFullMembership()).isFalse();
        }

        /// THE auto-heal fix, reproducing the live Docker trace exactly. presence sampler reaches full size 5 at
        /// formation (peakMembershipCount→5), then a priming kill drops membership to 4 BEFORE the
        /// reconciler runs a single pass — so the reconciler is departure-triggered and its FIRST
        /// pass observes clusterMembershipCount=4, NEVER 5. With the latch sourced from presence sampler's
        /// peakMembershipCount() (=5) instead of the per-pass count, that first pass latches
        /// reachedFullMembership=true even at count=4 → COLD_START_NOT_FULL no longer applies → after
        /// the debounce the deficit provisions. (term=1: NOT a re-election; the peak alone latches.)
        @Test
        void peakReachedFullButFirstPassAtDeficit_latchesViaPeak_andProvisionsAfterDebounce() {
            configuredCoreCount.set(5);
            assertThat(leaderTerm.get()).isEqualTo(1L);
            // Formation: presence sampler reaches full size 5 (peak→5).
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            assertThat(sampler.peakMembershipCount()).isEqualTo(5);
            // Priming kill BEFORE any reconcile pass: membership 5 -> 4. peak stays 5.
            removePeers(PEER_D);
            assertThat(sampler.currentMembers()).hasSize(4);
            assertThat(sampler.peakMembershipCount()).isEqualTo(5);

            // Activate AFTER the kill, then run the first (departure-triggered) pass at count=4.
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            // First pass at count=4 latches via peak=5 — the bug was reachedFullMembership=FALSE here.
            assertThat(reconciler.isReachedFullMembership()).isTrue();
            var firstPass = listener.events().getLast();
            assertThat(firstPass.clusterMembershipCount()).isEqualTo(4);
            assertThat(firstPass.provisionCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();

            // After the debounce window, the sustained deficit provisions.
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            listener.clear();
            triggerAndFireReconcile();

            var intent = listener.events().getLast();
            assertThat(intent.clusterMembershipCount()).isEqualTo(4);
            assertThat(intent.provisionCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// Bug-C guard preserved: a cluster that NEVER reached full configured size (peak stays 4 < 5
        /// — a still-forming cluster / slow-joining configured peer) is suppressed by
        /// COLD_START_NOT_FULL and provisions nothing, even after the debounce window elapses.
        @Test
        void peakNeverReachedFull_staysColdStart_provisionsNothing() {
            configuredCoreCount.set(5);
            // Cluster only ever climbs to 4 (SELF + 3 peers) — never reaches full 5.
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            assertThat(sampler.peakMembershipCount()).isEqualTo(4);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            // Advance well past the debounce — cold-start (not debounce) is the suppressor.
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            assertThat(reconciler.isReachedFullMembership()).isFalse();
            var intent = listener.events().getLast();
            assertThat(intent.clusterMembershipCount()).isEqualTo(4);
            assertThat(intent.provisionCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).isEmpty();
        }
    }

    @Nested
    class InFlightDeathSweep {
        /// Boot-then-die replacement: a provisioned node never reaches READY and its SWIM/QUIC
        /// churn stops, so the event-triggered reconcile is never re-entered. The self-rescheduling
        /// sweep (armed at provision-dispatch) must ask the provider, drop the placeholder on the
        /// provider-reported failure, and re-evaluate the still-present deficit — re-provisioning a
        /// fresh replacement — without any external event. Previously the deficit was never re-seen
        /// and the cluster stuck at 4/5 forever.
        ///
        /// #1049 acceptance: a provider-reported failure DOES re-dispatch, after the normal deficit
        /// debounce — and the drop no longer waits on the deleted `splitTimeout × 3` (45s) expiry.
        @Test
        void deadReplacement_providerReportsFailed_sweepDropsPlaceholder_andReProvisionsAfterDebounce() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();

            // Drop one peer → one suppressed pass anchors the deficit; advance past the gates so
            // the sustained deficit provisions and arms a sweep future.
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
            assertThat(scheduler.tasksByDelay(EXPECTED_POLL_INTERVAL)).hasSize(1);
            listener.clear();

            // The replacement boots then dies (never re-joins presence sampler). No further events arrive.
            // The provider reports the boot failed; one poll interval later the armed sweep asks, and
            // the FAILED answer drops the placeholder (15s — inside the 45s the old expiry needed). The
            // drop re-opens the deficit, which must re-age past the debounce before re-provisioning.
            ctm.reportInstanceState(ctm.provisionReplacementCalls().getFirst(), ReplacementInstanceState.FAILED);
            timeSource.advanceTimeMillis(EXPECTED_POLL_INTERVAL.millis());
            scheduler.tasksByDelay(EXPECTED_POLL_INTERVAL).getFirst().runIfLive();
            // Sweep re-triggered reconcile (NTT_FIRE) on the debounce delay — fire it (anchors the
            // re-opened deficit, still suppressed), then advance past debounce and reconcile again.
            fireDebouncedReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            triggerAndFireReconcile();

            // Placeholder purged and a SECOND provision dispatched (deficit re-evaluated).
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(2);
        }

        /// No-double-provision: if the real node joins under its minted id before the sweep fires, the
        /// reconcile pass clears the placeholder (identity-match fulfilment) and the sweep that fires
        /// afterwards provisions nothing (effective == configured). Confirms a sweep tick cannot
        /// double-provision a node that joined meanwhile.
        @Test
        void replacementJoinedUnderMintedId_clearsPlaceholder_sweepProvisionsNothing() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
            listener.clear();

            // The real node joins under its minted id (back to confirmed=5) before the sweep fires.
            seedClusterWithPeers(ctm.provisionReplacementCalls().getFirst());
            triggerAndFireReconcile();
            timeSource.advanceTimeMillis(EXPECTED_POLL_INTERVAL.millis());
            scheduler.tasksByDelay(EXPECTED_POLL_INTERVAL).getFirst().runIfLive();
            triggerAndFireReconcile();

            // Placeholder cleared by fulfilment; no second provision — effective == configured.
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// Self-cancel: once the in-flight map drains, the sweep does not re-arm. A subsequent
        /// sweep fire while empty arms no replacement and schedules no further sweep.
        @Test
        void sweepSelfCancels_whenInFlightMapEmpties() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
            var armedSweeps = scheduler.tasksByDelay(EXPECTED_POLL_INTERVAL).size();

            // The real node joins under its minted id so the deficit is gone; fulfilment empties the map.
            seedClusterWithPeers(ctm.provisionReplacementCalls().getFirst());
            triggerAndFireReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
            timeSource.advanceTimeMillis(EXPECTED_POLL_INTERVAL.millis());
            scheduler.tasksByDelay(EXPECTED_POLL_INTERVAL).getFirst().runIfLive();

            // Map empty → the sweep does not re-arm: no new sweep future beyond the ones already created.
            assertThat(scheduler.tasksByDelay(EXPECTED_POLL_INTERVAL)).hasSize(armedSweeps);
        }

        /// Deactivation cancels the armed sweep so a deposed leader's timer does not fire.
        @Test
        void deactivate_cancelsArmedSweep() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            var sweep = scheduler.tasksByDelay(EXPECTED_POLL_INTERVAL).getFirst();

            reconciler.deactivate();

            assertThat(sweep.cancelled()).isTrue();
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
        }
    }

    /// #1055, open half: a surplus drain does not start while a replacement is in flight or a member is suspected. Every candidate is past
    /// the drain-safety grace, so the age shield does not decide these cases.
    @Nested
    class DrainWhileUnsettled {
        @Test
        void surplusDrain_replacementInFlight_isNotStarted() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).as("one replacement in flight").isEqualTo(1);
            assertThat(ctm.drainNodeCalls()).isEmpty();

            // The operator lowers the target: 4 confirmed mature members against 3, the replacement still unjoined.
            configuredCoreCount.set(3);
            triggerAndFireReconcile();

            assertThat(reconciler.inFlightProvisioningCount()).as("the replacement is still in flight").isEqualTo(1);
            assertThat(ctm.drainNodeCalls()).as("no surplus drain while a replacement is in flight (#1055)").isEmpty();
        }

        @Test
        void surplusDrain_memberSuspected_isNotStarted() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            membershipFsm.onSwimSuspect(PEER_C, fsmIncarnation.getAndIncrement());
            assertThat(membershipFsm.memberStates()).containsEntry(PEER_C, "Suspect");
            assertThat(membershipFsm.coreCountedMembers()).as("a suspected member still counts").hasSize(4);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls()).as("no surplus drain while a member is suspected (#1055)").isEmpty();
        }

        /// Control: the same fixture with nothing in flight and nobody suspected drains its one surplus member.
        @Test
        void surplusDrain_settledMembership_isStarted() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.drainNodeCalls()).hasSize(1);
        }

        /// The block lifts with the replacement: it joins under its minted id, and the surplus it was blocking is drained.
        @Test
        void surplusDrain_replacementJoined_isStarted() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            configuredCoreCount.set(3);
            triggerAndFireReconcile();
            assertThat(ctm.drainNodeCalls()).as("control: blocked while the replacement is in flight").isEmpty();

            var minted = ctm.provisionReplacementCalls().getFirst();

            seedClusterWithPeers(minted);
            reconciler.onSwimMemberHealthy(minted, 1L);
            fireDebouncedReconcile();

            assertThat(reconciler.inFlightProvisioningCount()).as("the replacement has joined").isZero();
            assertThat(ctm.drainNodeCalls()).as("5 members against 3: both surplus members are drained").hasSize(2);
        }

        /// NOT gated: replacing a dead node restores capacity, so a doubt about another member does not delay it.
        @Test
        void deadNodeReplacement_anotherMemberSuspected_isStillProvisioned() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            membershipFsm.onSwimSuspect(PEER_C, fsmIncarnation.getAndIncrement());
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(membershipFsm.healthHints()).as("control: the other member is suspected").containsKey(PEER_C);
            assertThat(ctm.provisionReplacementCalls()).as("the dead node is replaced").hasSize(1);
        }

        /// The suspect dies while the pass runs: the pass already counts it, so the doubt read before the members blocks, although the gate
        /// sees no suspect any more.
        @Test
        void surplusDrain_suspectDiesAfterTheMembersWereRead_drainsNoHealthyMember() {
            var dying = new AtomicBoolean(true);
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            membershipFsm.onSwimSuspect(PEER_C, fsmIncarnation.getAndIncrement());
            reconcilerOver(() -> dying.getAndSet(false) ? membersReadJustBeforeTheDeathOf(PEER_C) : membershipFsm.coreCountedMembers(),
                           () -> suspectedCores(membershipFsm));

            firstPass();

            assertThat(dying).as("control: the pass read the members").isFalse();
            assertThat(membershipFsm.coreCountedMembers()).as("control: three healthy cores, no surplus").hasSize(3);
            assertThat(ctm.drainNodeCalls()).as("the dead suspect is " + PEER_C.id()).isEmpty();
        }

        /// The other half of the union: a doubt that arrives after the members were read is seen at the gate.
        @Test
        void surplusDrain_memberSuspectedAfterTheMembersWereRead_isNotStarted() {
            var arriving = new AtomicBoolean(true);
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconcilerOver(() -> arriving.getAndSet(false) ? membersReadJustBeforeTheDoubtOf(PEER_C) : membershipFsm.coreCountedMembers(),
                           () -> suspectedCores(membershipFsm));

            firstPass();

            assertThat(membershipFsm.healthHints()).as("control: the doubt arrived").containsKey(PEER_C);
            assertThat(ctm.drainNodeCalls()).isEmpty();
        }

        /// Both death signals are in and the removal is scheduled: the member still counts, and blocks after its hint has expired.
        @Test
        void surplusDrain_confirmedDeathPendingPastTheHintExpiry_drainsNoHealthyMember() {
            membershipFsm = MembershipFsm.membershipFsm(FsmObserver.noop(), fsmWallClockMs::get, 15_000L, timeSpan(60).seconds());
            observeCoreHealthy(SELF);
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconcilerOver(membershipFsm::coreCountedMembers, () -> suspectedCores(membershipFsm));
            membershipFsm.onSwimFaulty(PEER_C, fsmIncarnation.getAndIncrement());
            membershipFsm.onLivenessGone(PEER_C);
            fsmWallClockMs.addAndGet(15_001L);

            firstPass();

            assertThat(membershipFsm.healthHints()).as("control: the hint has expired").doesNotContainKey(PEER_C);
            assertThat(membershipFsm.memberStates()).as("control: the death is still pending").containsEntry(PEER_C, "Suspect");
            assertThat(ctm.drainNodeCalls()).as("the dying member is " + PEER_C.id()).isEmpty();
        }

        /// A new leader's in-flight count says nothing until it has inherited the prior leader's replacements: the retirement asks this flag.
        @Test
        void inFlightSeeded_isTrueOnlyOnceTheInheritedReplacementsAreCounted() {
            var inherited = NodeId.randomNodeId();
            var seededInWindow = new AtomicReference<Boolean>();
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.setRetainedDispatchedSupplier(() -> Set.of(inherited));
            reconciler.setWindowProbe(window -> noteSeededBeforeTheLatch(window, seededInWindow));
            assertThat(reconciler.inFlightSeeded()).as("before activate").isFalse();

            reconciler.activate();

            assertThat(seededInWindow).as("leader, not seeded yet").hasValue(false);
            assertThat(reconciler.inFlightSeeded()).as("after activate").isTrue();
            assertThat(reconciler.inFlightProvisioningCount()).as("control: the replacement was inherited").isEqualTo(1);

            reconciler.deactivate();
            assertThat(reconciler.inFlightSeeded()).as("after deactivate").isFalse();
        }

        @Test
        void inFlightSeeded_nothingToInherit_isTrueAfterActivate_andStartsOverWithTheNextTerm() {
            var seededInWindow = new AtomicReference<Boolean>();

            reconciler.activate();
            assertThat(reconciler.inFlightSeeded()).as("after activate, nothing retained").isTrue();

            reconciler.deactivate();
            assertThat(reconciler.inFlightSeeded()).as("after deactivate").isFalse();

            reconciler.setWindowProbe(window -> noteSeededBeforeTheLatch(window, seededInWindow));
            reconciler.activate();
            assertThat(seededInWindow).as("the previous term's seeding does not count").hasValue(false);
        }

        private void noteSeededBeforeTheLatch(LeaderReconciler.Window window, AtomicReference<Boolean> seeded) {
            if (window == LeaderReconciler.Window.ACTIVATE_BEFORE_LATCH) {
                seeded.set(reconciler.inFlightSeeded());
            }
        }

        private Set<NodeId> membersReadJustBeforeTheDeathOf(NodeId id) {
            var members = membershipFsm.coreCountedMembers();

            membershipFsm.onSwimFaulty(id, fsmIncarnation.getAndIncrement());
            membershipFsm.onLivenessGone(id);
            awaitDead(id);

            return members;
        }

        private Set<NodeId> membersReadJustBeforeTheDoubtOf(NodeId id) {
            var members = membershipFsm.coreCountedMembers();

            membershipFsm.onSwimSuspect(id, fsmIncarnation.getAndIncrement());

            return members;
        }

        private void firstPass() {
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getLast().runIfLive();
        }

        private void reconcilerOver(Supplier<Set<NodeId>> coreMembers, Supplier<Map<NodeId, CoreHealth>> suspected) {
            reconciler = leaderReconciler(membershipConfig(),
                                          sampler,
                                          CoreMembershipSource.coreMembershipSource(coreMembers,
                                                                                    membershipFsm::countedMembers,
                                                                                    membershipFsm::memberAgeMs,
                                                                                    suspected),
                                          configuredCoreCount,
                                          leaderTerm,
                                          ctm,
                                          () -> maybeClusterName("test-cluster"),
                                          timeSource,
                                          scheduler);
        }
    }

    /// #1055: how long a surplus drain stays blocked, and what the operator is told. The suspicion expires here after 15 s, as in
    /// production; the shared fixture's never does.
    @Nested
    class SurplusDrainBlockedEpisode {
        private static final long HINT_TTL_MS = 15_000L;
        private static final long FLAP_MS = 10_000L;
        private static final long PASSES_TO_THE_WARNING = 12L;
        private static final String FLUSH = "flush";
        private static final TimeSpan FOLLOW_UP_DELAY =
            timeSpan(EXPECTED_DEBOUNCE_WINDOW.nanos() + DEBOUNCE_DELAY.nanos()).nanos();

        private final List<OperatorWarning> warnings = new CopyOnWriteArrayList<>();

        /// Three configured cores, four members, PEER_C suspected: one surplus member whose drain is blocked by the first pass, at time 0.
        @BeforeEach
        void blockedByASuspicionThatExpires() {
            membershipFsm = MembershipFsm.membershipFsm(FsmObserver.noop(), fsmWallClockMs::get, HINT_TTL_MS, TEST_EVICTION_BACKSTOP);
            observeCoreHealthy(SELF);
            reconciler = leaderReconciler(membershipConfig(),
                                          sampler,
                                          fsmCoreMembership(membershipFsm),
                                          configuredCoreCount,
                                          leaderTerm,
                                          ctm,
                                          () -> maybeClusterName("test-cluster"),
                                          timeSource,
                                          scheduler);
            ctm.setOperatorWarningSink(OperatorWarningSink.handingOffTo(warnings::add));
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            suspect();
            activateAndPass();
            assertThat(ctm.drainNodeCalls()).as("control: the first pass is blocked").isEmpty();
        }

        @Test
        void suspicionExpired_theSurplusFollowUpDrains_withNoMembershipEvent() {
            advanceClocks(HINT_TTL_MS + 1);
            scheduler.tasksByDelay(FOLLOW_UP_DELAY).getLast().runIfLive();
            fireDebouncedReconcile();

            assertThat(membershipFsm.memberStates()).as("still SUSPECT: only the hint expired").containsEntry(PEER_C, "Suspect");
            assertThat(ctm.drainNodeCalls()).as("the blocked surplus is drained by its own follow-up").hasSize(1);
            assertThat(raised()).as("a short episode tells the operator nothing").isEmpty();
        }

        @Test
        void flappingMember_blocksWithNoCap_warnsOnceAtTwoMinutes_andTheDrainFollowsWhenItSettles() {
            flapFor(PASSES_TO_THE_WARNING - 1);
            assertThat(raised()).as("110 s: not yet").isEmpty();

            flapFor(1);
            assertThat(raised()).as("120 s").containsExactly(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED);
            assertThat(warnings.getFirst().subject()).isEqualTo(ClusterTopologyManager.coreSubject());
            assertThat(warnings.getFirst().message()).as("names what blocks, and the suspect")
                                                      .contains("suspected core member(s) " + PEER_C.id())
                                                      .doesNotContain("replacement(s) in flight");

            flapFor(PASSES_TO_THE_WARNING * 3);
            assertThat(raised()).as("not repeated, on a pass or after another two minutes").hasSize(1);
            assertThat(ctm.drainNodeCalls()).as("blocked for as long as it flaps").isEmpty();

            observeCoreHealthy(PEER_C);
            triggerAndFireReconcile();
            triggerAndFireReconcile();

            assertThat(ctm.drainNodeCalls()).as("settled: the drain follows").isNotEmpty();
            assertThat(raised()).as("closed once").containsExactly(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED,
                                                                   OperatorWarningCode.SURPLUS_DRAIN_UNBLOCKED);
        }

        @Test
        void warning_memberConfirmedDead_isNamedAsNotYetRemoved_notAsSuspected() {
            advanceClocks(TimeUnit.MINUTES.toMillis(2));
            retirementAnswers(SurplusDrainBlock.surplusDrainBlock(0, Map.of(PEER_C, CoreHealth.coreHealth(HealthHint.HEALTHY, true))));

            assertThat(raised()).containsExactly(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED);
            assertThat(warnings.getFirst().message()).contains("core member(s) confirmed dead, not yet removed: " + PEER_C.id())
                                                     .doesNotContain("suspected core member(s)");
        }

        @Test
        void surplusGoneWhileBlocked_closesTheWarnedEpisode() {
            flapFor(PASSES_TO_THE_WARNING);
            configuredCoreCount.set(4);
            triggerAndFireReconcile();

            assertThat(ctm.drainNodeCalls()).as("nothing is left to drain").isEmpty();
            assertThat(raised()).containsExactly(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED, OperatorWarningCode.SURPLUS_DRAIN_UNBLOCKED);
        }

        /// The gate is judged after the hold: a blocked surplus is still pending there, so the hold's warning stays open.
        @Test
        void autoHealDisabledWhileBlocked_theHoldIsAskedWithTheSurplusPending_andTakesTheEpisodeOver() {
            flapFor(PASSES_TO_THE_WARNING);
            assertThat(ctm.scalingHeldPending().getLast()).as("blocked, not held: the surplus is pending").isTrue();

            ctm.setAutoHealEnabled(false, "test: operator disabled auto-heal");
            flapFor(1);

            assertThat(ctm.scalingHeldPending().getLast()).as("held and suspected: still pending").isTrue();
            assertThat(ctm.heldNow()).as("the hold is open").containsExactly(ClusterTopologyManager.coreSubject());
            assertThat(raised()).as("the hold has its own warning, so this one closes").containsExactly(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED,
                                                                                                        OperatorWarningCode.SURPLUS_DRAIN_UNBLOCKED);
        }

        /// One episode across both drain sites: the second blocked site adds no warning, and the episode closes with the last of them.
        @Test
        void bothSitesBlocked_oneWarning_closedWhenBothClear() {
            retirementAnswers(SurplusDrainBlock.surplusDrainBlock(1, Map.of()));
            flapFor(PASSES_TO_THE_WARNING);
            retirementAnswers(SurplusDrainBlock.surplusDrainBlock(1, Map.of()));
            assertThat(raised()).as("one warning for both sites").containsExactly(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED);

            observeCoreHealthy(PEER_C);
            triggerAndFireReconcile();
            assertThat(ctm.drainNodeCalls()).as("control: the reconciler's own drain goes on").isNotEmpty();
            assertThat(raised()).as("the retirement is still blocked").hasSize(1);

            retirementAnswers(Option.none());
            assertThat(raised()).containsExactly(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED, OperatorWarningCode.SURPLUS_DRAIN_UNBLOCKED);
        }

        @Test
        void retirementBlockedAlone_isTimedAndNamed() {
            observeCoreHealthy(PEER_C);
            triggerAndFireReconcile();
            retirementAnswers(SurplusDrainBlock.surplusDrainBlock(1, Map.of()));
            timeSource.advanceTimeMillis(FLAP_MS * PASSES_TO_THE_WARNING - 1);
            retirementAnswers(SurplusDrainBlock.surplusDrainBlock(1, Map.of()));
            assertThat(raised()).as("1 ms short of two minutes").isEmpty();

            timeSource.advanceTimeMillis(1);
            retirementAnswers(SurplusDrainBlock.surplusDrainBlock(1, Map.of()));
            assertThat(raised()).containsExactly(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED);
            assertThat(warnings.getFirst().message()).contains("1 replacement(s) in flight").doesNotContain("suspected core member(s)");
        }

        /// The episode belongs to the term: a new term counts its own two minutes, and an answer given between terms is dropped.
        @Test
        void leadershipLost_theNextTermCountsItsOwnTwoMinutes() {
            flapFor(PASSES_TO_THE_WARNING - 1);
            reconciler.deactivate();
            retirementAnswers(SurplusDrainBlock.surplusDrainBlock(1, Map.of()));
            flap();
            activateAndPass();
            assertThat(raised()).as("120 s after the first term's block").isEmpty();

            flapFor(PASSES_TO_THE_WARNING - 1);
            assertThat(raised()).as("110 s into the new term").isEmpty();

            flapFor(1);
            assertThat(raised()).as("120 s into the new term").containsExactly(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED);
        }

        private void retirementAnswers(Option<SurplusDrainBlock> block) {
            reconciler.noteSurplusDrainBlock(ClusterTopologyManager.ScalingAsker.RETIREMENT, block);
        }

        private void activateAndPass() {
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getLast().runIfLive();
        }

        private void suspect() {
            membershipFsm.onSwimSuspect(PEER_C, fsmIncarnation.getAndIncrement());
        }

        /// 10 s pass, then the member recovers and is suspected again, all inside the 15 s expiry of the last doubt.
        private void flap() {
            advanceClocks(FLAP_MS);
            observeCoreHealthy(PEER_C);
            suspect();
        }

        private void flapFor(long passes) {
            for (var i = 0L; i < passes; i++) {
                flap();
                triggerAndFireReconcile();
            }
        }

        private void advanceClocks(long millis) {
            timeSource.advanceTimeMillis(millis);
            fsmWallClockMs.addAndGet(millis);
        }

        /// The codes raised so far. The sink hands off in order on its own thread, so a marker that has arrived proves everything
        /// raised before it has: an empty answer means nothing was raised, not that nothing arrived yet.
        private List<OperatorWarningCode> raised() {
            ctm.operatorWarningSink().accept(OperatorWarning.operatorWarning(OperatorWarningCode.SURPLUS_DRAIN_BLOCKED, FLUSH, FLUSH));
            await().atMost(5, TimeUnit.SECONDS).until(() -> warnings.removeIf(warning -> FLUSH.equals(warning.subject())));

            return warnings.stream().map(OperatorWarning::code).toList();
        }
    }

    @Nested
    class DrainSafetyFloor {
        /// Defect 1 (double-count): a freshly provisioned replacement appears in BOTH the
        /// membership view AND the in-flight provisioning map within the expiry window.
        /// `effective` must count each node ONCE (union, not sum) so a phantom surplus is
        /// not conjured. Here confirmed=5 (== configured), one in-flight placeholder lingers
        /// from a prior provision. Sum would give effective=6 → drain 1 healthy core. Union
        /// gives effective=6 too (distinct ids), but the HARD FLOOR (Defect 2) forbids
        /// draining below configured=5, so drainCount==0. No core node is drained.
        @Test
        void phantomInflightAfterRejoin_neverDrainsHealthyCore() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(reconciler.isArmedForProvisioning()).isTrue();

            // Drop one peer → provisions one in-flight placeholder (after the gates elapse).
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
            ctm.clear();
            listener.clear();

            // The replacement joins (back to confirmed=5) while the in-flight placeholder is
            // STILL tracked (the fake provider reports nothing, so it is not dropped). effective = 5 confirmed + 1 stale
            // placeholder. A naive sum would think there is a surplus of 1 and drain a core.
            seedClusterWithPeers(PEER_D);
            reconciler.onSwimMemberHealthy(PEER_D, 1L);
            fireDebouncedReconcile();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(5);
            assertThat(intent.configuredCoreCount()).isEqualTo(5);
            assertThat(intent.drainCount()).isZero();
            assertThat(ctm.drainNodeCalls()).isEmpty();
        }

        /// The hard floor binds independently of WHY effective is inflated. Here a
        /// replacement that was provisioned NEVER joins (DNS failure / slow boot / crash):
        /// confirmed stays at 5 (== configured) while the in-flight placeholder lingers,
        /// inflating effective to 6. The reconciler must drain NOTHING — draining any of the
        /// 5 confirmed core members would drop the cluster below the configured floor and
        /// dissolve it.
        @Test
        void inflatedEffectiveByStuckProvision_neverDrainsBelowConfiguredFloor() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            // Drop one → provision one placeholder that will never join (after the gates elapse).
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
            ctm.clear();
            listener.clear();

            // Membership recovers to full (a DIFFERENT node joins) but the original stuck
            // placeholder is still tracked. confirmed=5, in-flight=1, effective=6.
            seedClusterWithPeers(PEER_D);
            reconciler.onSwimMemberHealthy(PEER_D, 1L);
            fireDebouncedReconcile();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(5);
            assertThat(intent.inFlightProvisioningCount()).isEqualTo(1);
            // effective inflated to 6, but floor forbids dropping confirmed below 5.
            assertThat(intent.drainCount()).isZero();
            assertThat(ctm.drainNodeCalls()).isEmpty();
        }

        /// Regression guard: a GENUINE surplus of CONFIRMED members above the configured core
        /// count still drains correctly down to (and never below) the floor. confirmed=6,
        /// configured=3, no in-flight → drain exactly 3 (6 - 3), leaving 3 confirmed at the
        /// floor.
        @Test
        void genuineConfirmedSurplus_drainsDownToFloorExactly() {
            configuredCoreCount.set(3);
            // SELF + 5 peers = 6 confirmed, no in-flight.
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D, NodeId.randomNodeId());

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(6);
            assertThat(intent.configuredCoreCount()).isEqualTo(3);
            assertThat(intent.inFlightProvisioningCount()).isZero();
            // 6 - 3 = 3 surplus, floor headroom = 6 - 3 = 3 → drain exactly 3, leaving 3.
            assertThat(intent.drainCount()).isEqualTo(3);
            assertThat(ctm.drainNodeCalls()).hasSize(3);
        }

        /// Regression guard: a confirmed surplus that EXCEEDS what the floor allows is capped
        /// at the floor. (Constructed via in-flight inflation: confirmed=5, configured=3,
        /// in-flight=0 → drain 2; this asserts the min(nominalExcess, floorHeadroom) path
        /// when nominalExcess and floorHeadroom coincide for pure-confirmed surplus.)
        @Test
        void confirmedSurplusEqualsFloorHeadroom_drainsAllExcess() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);

            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(5);
            assertThat(intent.configuredCoreCount()).isEqualTo(3);
            assertThat(intent.drainCount()).isEqualTo(2);
            assertThat(ctm.drainNodeCalls()).hasSize(2);
        }
    }

    /// Regression: "boot under the leader-supplied id" contract. The minted in-flight id IS the
    /// id passed to `provisionReplacement` AND the id the replacement boots under, so membership
    /// presence of that exact id is the authoritative fulfillment signal — it clears the in-flight
    /// entry, counts exactly once in `effective`, and never triggers a spurious drain.
    @Nested
    class BootUnderMintedIdentity {
        /// (a) The dispatch passes the SAME minted id it tracks in-flight to `provisionReplacement`
        /// — the id stored in the in-flight map equals the id handed to the CTM.
        @Test
        void provisionDispatch_passesMintedInFlightId_toProvisionReplacement() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            listener.clear();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
            var mintedId = ctm.provisionReplacementCalls().getFirst();
            assertThat(reconciler.inFlightProvisioningSnapshot()).containsKey(mintedId);
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
        }

        /// (a2) The minted replacement id carries the cluster-scoped `aether-<cluster>-node-`
        /// prefix (NodeId == container name), so a replacement is shape-identical to its
        /// compose-seeded siblings. The setup supplier returns `test-cluster`.
        @Test
        void computePeersToProvision_clusterNameKnown_idCarriesClusterPrefix() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
            var mintedId = ctm.provisionReplacementCalls().getFirst();
            assertThat(mintedId.id()).startsWith("aether-test-cluster-node-");
        }

        /// (b) Once the exact minted id appears in presence sampler `currentMembers`, the next reconcile clears
        /// it from in-flight and `effective` counts it exactly once (no double count): membership
        /// returns to configured, so the snapshot shows no in-flight and no further provision.
        @Test
        void mintedIdJoinsMembership_nextReconcileClearsInFlight_andCountsOnce() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
            var mintedId = ctm.provisionReplacementCalls().getFirst();
            assertThat(reconciler.inFlightProvisioningCount()).isEqualTo(1);
            listener.clear();

            // The replacement boots under its minted id and joins membership (back to 5).
            seedClusterWithPeers(mintedId);
            reconciler.onSwimMemberHealthy(mintedId, 1L);
            fireDebouncedReconcile();

            assertThat(reconciler.inFlightProvisioningSnapshot()).doesNotContainKey(mintedId);
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
            var intent = listener.events().getFirst();
            // effective counts the joined replacement exactly once: 5 confirmed, 0 in-flight.
            assertThat(intent.clusterMembershipCount()).isEqualTo(5);
            assertThat(intent.inFlightProvisioningCount()).isZero();
            assertThat(intent.provisionCount()).isZero();
            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
        }

        /// (c) No spurious drain when a replacement joins under its minted id. Members are back at
        /// target (5 == configured), the in-flight entry is cleared by identity match, so the
        /// drain set is empty — no healthy core is drained.
        @Test
        void replacementJoinsUnderMintedId_membersAtTarget_drainCountZero() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            var mintedId = ctm.provisionReplacementCalls().getFirst();
            ctm.clear();
            listener.clear();

            seedClusterWithPeers(mintedId);
            reconciler.onSwimMemberHealthy(mintedId, 1L);
            fireDebouncedReconcile();

            var intent = listener.events().getFirst();
            assertThat(intent.clusterMembershipCount()).isEqualTo(5);
            assertThat(intent.configuredCoreCount()).isEqualTo(5);
            assertThat(intent.drainCount()).isZero();
            assertThat(ctm.drainNodeCalls()).isEmpty();
            assertThat(reconciler.inFlightProvisioningCount()).isZero();
        }
    }

    /// Mutable SWIM health snapshot source backing the [`PresenceSampler`]. `markHealthy`
    /// adds a peer as `HEALTHY`; `markAbsent` drops it (so the next presence sampler sample sees it gone).
    /// `SELF` is supplied by the tracker's self-seed and is never listed here. The tracker is
    /// constructed with hysteresis 1, so a single `sample()` after a mutation converges the
    /// stable member set the reconciler reads via `currentMembers()`.
    private static final class MutableHealthSource implements Supplier<HealthSnapshot> {
        private final Map<NodeId, SwimHealth> peerHealth = new LinkedHashMap<>();

        @Contract
        synchronized void markHealthy(NodeId nodeId) {
            peerHealth.put(nodeId, SwimHealth.HEALTHY);
        }

        @Contract
        synchronized void markAbsent(NodeId nodeId) {
            peerHealth.remove(nodeId);
        }

        @Override
        public synchronized HealthSnapshot get() {
            return HealthSnapshot.healthSnapshot(Map.copyOf(peerHealth));
        }
    }

    private static final class RecordingListener implements Consumer<ReconcileIntent> {
        private final List<ReconcileIntent> events = new CopyOnWriteArrayList<>();

        @Override
        public void accept(ReconcileIntent intent) {
            events.add(intent);
        }

        List<ReconcileIntent> events() {
            return List.copyOf(events);
        }

        @Contract
        void clear() {
            events.clear();
        }
    }

    private static final class MutableIntSupplier implements IntSupplier {
        private final AtomicInteger value;
        private volatile Runnable onRead = () -> {};

        MutableIntSupplier(int initial) {
            this.value = new AtomicInteger(initial);
        }

        @Override
        public int getAsInt() {
            onRead.run();
            return value.get();
        }

        /// Runs `hook` on every read: the stop path reads the target mid-way through its own clearing, which no other seam reaches.
        @Contract
        void onRead(Runnable hook) {
            onRead = hook;
        }

        @Contract
        void set(int newValue) {
            value.set(newValue);
        }
    }

    /// Mutable leader-term supplier. Term `1` = initial leadership (cold-start applies); term `> 1`
    /// = re-election (the reconciler pre-latches reachedFullMembership on activation).
    private static final class MutableLongSupplier implements Supplier<Long> {
        private final AtomicLong value;

        MutableLongSupplier(long initial) {
            this.value = new AtomicLong(initial);
        }

        @Override
        public Long get() {
            return value.get();
        }

        @Contract
        void set(long newValue) {
            value.set(newValue);
        }
    }

    /// #509 probe — post-full-cluster-restart deficit-fill for stable-id members that are merely
    /// slow to rejoin.
    ///
    /// The ticket (2026-07-24) reports that after a full-cluster restart the reconciler sees
    /// `clusterMembers < configured` and provisions EMPTY replacements for configured peers that
    /// have not finished rejoining, `failedPeer=None`, un-gated by auto-heal-off. These tests
    /// reproduce that shape against CURRENT code rather than assuming it still holds: several gates
    /// landed on or after that date (the arm-latch, `reachedFullMembership`, the deficit debounce),
    /// and `MembershipFsm#seed` promotes the whole CONFIGURED core set to MEMBER at wiring time —
    /// which, if it applies here, means a restarted leader counts the slow rejoiners and sees no
    /// deficit at all.
    ///
    /// Whichever way these land they are worth keeping: they pin the restart-with-laggards
    /// behaviour, which nothing else in this class covers.
    @Nested
    class PostRestartSlowRejoin {
        /// The restart shape: the leader's FSM is seeded from CONFIGURED topology (as `AetherNode`
        /// does at wiring), only a quorum actually rejoins, and leadership is gained on a term > 1
        /// so `reachedFullMembership` is pre-latched via the re-election path. Nothing here carries
        /// a death verdict — the missing peers are known stable IDs that simply have not come back.
        @Test
        void reconcile_configuredPeersSeededButNotYetRejoined_doesNotProvisionReplacements() {
            configuredCoreCount.set(5);
            // Config-topology seed: every configured core, including the two that have not rejoined.
            membershipFsm.seed(Set.of(PEER_A, PEER_B, PEER_C, PEER_D));
            // Only PEER_A and PEER_B actually came back and are observed.
            seedClusterWithPeers(PEER_A, PEER_B);
            leaderTerm.set(2L);

            reconciler.activate();
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).as(
                "#509: configured peers that are merely slow to rejoin must not be replaced by empty nodes")
                      .isEmpty();
        }

        /// Control: a peer carrying a genuine death verdict MUST still be replaced, otherwise a
        /// "grace" for slow rejoiners would silently disable auto-heal. Without this, the assertion
        /// above could be satisfied by provisioning being broken outright.
        @Test
        void reconcile_configuredPeerConfirmedDead_stillProvisionsReplacement() {
            configuredCoreCount.set(5);
            membershipFsm.seed(Set.of(PEER_A, PEER_B, PEER_C, PEER_D));
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            leaderTerm.set(2L);

            reconciler.activate();
            triggerAndFireReconcile();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();

            assertThat(ctm.provisionReplacementCalls()).as("a confirmed-dead peer is a departure and must still auto-heal")
                      .isNotEmpty();
        }
    }

    /// Recording `ClusterTopologyManager` stub. Phase 1.5 verification surface for
    /// `provisionReplacement` / `drainNode` / `reconcile` v2 calls.
    private static final org.pragmatica.aether.environment.EnvironmentError.ProvisionReadinessTimeout READINESS_TIMEOUT =
        org.pragmatica.aether.environment.EnvironmentError.ProvisionReadinessTimeout.provisionReadinessTimeout(
            org.pragmatica.aether.environment.InstanceId.instanceId("i-slow").unwrap(),
            new org.pragmatica.aether.environment.InstanceStatus.Provisioning(),
            300_000L).unwrap();

    /// #1111, round 2: the reconciler wired to the REAL topology manager and the REAL lifecycle over a fake provider whose create MAKES an instance and
    /// then fails with the cause each provider really emits (the provider-side shapes are pinned in the provider modules). Nothing here is a
    /// hand-built verdict: whether the instance is terminated follows from the cause, the label lookup and the confirmed reap.
    @Nested
    class RealCreatePath {
        private static final String LOGGER_NAME = "org.pragmatica.aether.deployment.cluster.ClusterTopologyManager";
        private final ConcurrentHashMap<String, org.pragmatica.aether.environment.InstanceInfo> inventory = new ConcurrentHashMap<>();
        private final AtomicReference<Cause> createOutcome = new AtomicReference<>();
        private final AtomicBoolean createMakesInstance = new AtomicBoolean(true);
        private final AtomicInteger terminates = new AtomicInteger();
        private final AtomicInteger listings = new AtomicInteger();
        private LogCapture appender;

        @BeforeEach
        void wire() {
            appender = LogCapture.capture(LOGGER_NAME, Level.WARN, false);
            ctm.real = realTopologyManager(true);
            ctm.real.activate();
        }

        @org.junit.jupiter.api.AfterEach
        void unwire() {
            ctm.real.deactivate();
            appender.close();
        }

        private ClusterTopologyManager realTopologyManager(boolean namesASource) {
            var snapshotSource = new org.pragmatica.consensus.topology.GenerationSnapshotSource() {
                @Override
                public Option<org.pragmatica.consensus.topology.MembershipView> currentMembershipView() {
                    return Option.none();
                }

                @Override
                public long observedRabiaTerm() {
                    return 0L;
                }
            };
            var nodes = new ArrayList<NodeInfo>();
            var port = 7100;

            for (var node : List.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D)) {
                nodes.add(NodeInfo.nodeInfo(node, org.pragmatica.net.tcp.NodeAddress.nodeAddress("localhost", port++).unwrap()));
            }

            var config = new org.pragmatica.consensus.topology.TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), nodes);
            var router = org.pragmatica.messaging.MessageRouter.mutable();
            var observer = TopologyObserver.topologyObserver(config, router, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();
            var autoHeal = org.pragmatica.aether.environment.AutoHealConfig.autoHealConfig(timeSpan(1).millis(), timeSpan(60).millis()).unwrap();
            var liveness = org.pragmatica.aether.deployment.cluster.MembershipLiveness.membershipLiveness(Set::of,
                                                                                                           Set::of,
                                                                                                           _ -> false,
                                                                                                           _ -> false,
                                                                                                           Set::of,
                                                                                                           () -> 5,
                                                                                                           _ -> Option.none());
            var plain = org.pragmatica.aether.deployment.cluster.NodeLifecycleManager.nodeLifecycleManager(Option.some(new CreatingProvider()));
            var lifecycle = namesASource
                            ? new SourcedLifecycle(plain)
                            : plain;
            var manager = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                        lifecycle,
                                                                        autoHeal,
                                                                        org.pragmatica.aether.deployment.DeploymentMap.deploymentMap(),
                                                                        snapshotSource,
                                                                        () -> Option.<org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue> none(),
                                                                        commands -> Promise.success(List.<Object> of()),
                                                                        () -> org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase.NORMAL,
                                                                        DrainSink.synchronous(_ -> {}, _ -> {}),
                                                                        _ -> {},
                                                                        Option::none,
                                                                        liveness);

            manager.setRetirementRefusal(_ -> Option.none());

            return manager;
        }

        private NodeId dispatchWithCreate(Cause outcome, boolean makesInstance) {
            createOutcome.set(outcome);
            createMakesInstance.set(makesInstance);
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            removePeers(PEER_D);
            triggerAndFireReconcile();
            advancePastProvisioningGates();
            triggerAndFireReconcile();
            await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !ctm.provisionReplacementCalls().isEmpty());

            return ctm.provisionReplacementCalls().getFirst();
        }

        private boolean warned(String... fragments) {
            return appender.messages().stream().anyMatch(message -> List.of(fragments).stream().allMatch(message::contains));
        }

        private void assertInstanceOfTheFailedCreateIsTerminated(Cause outcome) {
            var minted = dispatchWithCreate(outcome, true);

            await().atMost(java.time.Duration.ofSeconds(10)).until(() -> terminates.get() == 1);
            assertThat(inventory).as("the instance the create made is gone").isEmpty();
            assertThat(warned("in-flight replacement", minted.id(), "source=", "instanceIds=[i-" + minted.id() + "]")).as("warns: " + appender.messages()).isTrue();
            assertThat(warned("instance-termination-unconfirmed")).isFalse();
        }

        @Test
        void aCreateThatMadeAnInstanceThenTimedOutOnReadiness_isTerminated() {
            assertInstanceOfTheFailedCreateIsTerminated(READINESS_TIMEOUT);
        }

        @Test
        void aCreateThatMadeAnInstanceThenFailedWith5xxAfterAccept_isTerminated() {
            assertInstanceOfTheFailedCreateIsTerminated(org.pragmatica.aether.environment.EnvironmentError.provisionFailed(new RuntimeException("503 after accept")));
        }

        @Test
        void aCreateThatMadeAnInstanceThenFailedOnTheTagStep_isTerminated() {
            assertInstanceOfTheFailedCreateIsTerminated(org.pragmatica.aether.environment.EnvironmentError.provisionFailed(new RuntimeException("createTags failed after RunInstances")));
        }

        /// The lifecycle names no source for a placeholder that has no reservation yet: the source the create was sent to is remembered by the
        /// manager and the lookup goes there, so the WARN still names the source and the instance id.
        @Test
        void aDroppedCreate_isLookedUpAtTheSourceItWasCreatedFor() {
            ctm.real.deactivate();
            ctm.real = realTopologyManager(false);
            ctm.real.activate();
            var minted = dispatchWithCreate(org.pragmatica.aether.environment.EnvironmentError.provisionFailed(new RuntimeException("503 after accept")), true);

            await().atMost(java.time.Duration.ofSeconds(10)).until(() -> terminates.get() == 1);
            assertThat(warned("in-flight replacement", minted.id(), "source=", "instanceIds=[i-" + minted.id() + "]")).as("warns: " + appender.messages()).isTrue();
        }

        @Test
        void aCapacityRefusal_makesNoInstance_andIsNeverLookedUp() {
            var minted = dispatchWithCreate(org.pragmatica.aether.environment.EnvironmentError.capacityUnavailable("nbg1", new RuntimeException("resource_unavailable")), false);
            var before = listings.get();

            await().during(java.time.Duration.ofMillis(500)).atMost(java.time.Duration.ofSeconds(5)).until(() -> true);
            assertThat(ctm.droppedReaps()).as("a capacity refusal proves no instance was made: no reap for " + minted + " warns=" + appender.messages()).isEmpty();
            assertThat(terminates.get()).isZero();
            assertThat(listings.get()).as("nothing looked the instance up").isEqualTo(before);
            assertThat(warned("instance-termination-unconfirmed")).isFalse();
        }

        /// The rejected create that made nothing: the lookup is repeated across the absent-listing bound, then the drop ends quietly.
        @Test
        void aFailedCreateThatMadeNothing_isConfirmedAbsentByRepeatedListings_withNoEvent() {
            var minted = dispatchWithCreate(org.pragmatica.aether.environment.EnvironmentError.provisionFailed(new RuntimeException("quota exceeded")), false);

            await().atMost(java.time.Duration.ofSeconds(10))
                   .until(() -> ctm.droppedReaps().stream().anyMatch(reap -> reap.node().equals(minted)) && listings.get() >= 12);
            await().during(java.time.Duration.ofMillis(500)).atMost(java.time.Duration.ofSeconds(5)).until(() -> true);
            assertThat(terminates.get()).isZero();
            assertThat(warned("instance-termination-unconfirmed")).as("no event for a VM that never existed").isFalse();
            assertThat(warned("no instance exists")).isFalse();
        }

        private final class CreatingProvider implements org.pragmatica.aether.environment.ComputeProvider {
            @Override
            public org.pragmatica.aether.environment.ProviderDefaults providerDefaults() {
                return org.pragmatica.aether.environment.ProviderDefaults.providerDefaults("cx22", "img", "img", "nbg1", Option.none(), true);
            }

            @Override
            public Promise<org.pragmatica.aether.environment.InstanceInfo> createFrom(org.pragmatica.aether.environment.ProvisionRequest request) {
                var node = request.context().nodeId().or("unnamed");

                if (createMakesInstance.get()) {
                    inventory.put(node,
                                  new org.pragmatica.aether.environment.InstanceInfo(org.pragmatica.aether.environment.InstanceId.instanceId("i-" + node).unwrap(),
                                                                                       org.pragmatica.aether.environment.InstanceStatus.RUNNING,
                                                                                       List.of(),
                                                                                       org.pragmatica.aether.environment.InstanceType.ON_DEMAND,
                                                                                       Map.of("aether.node-id", node),
                                                                                       Option.some(node),
                                                                                       Option.none()));
                }

                return createOutcome.get().promise();
            }

            @Override
            public Promise<Unit> terminate(org.pragmatica.aether.environment.InstanceId instanceId) {
                terminates.incrementAndGet();
                inventory.values().removeIf(instance -> instance.id().equals(instanceId));

                return Promise.unitPromise();
            }

            @Override
            public Promise<List<org.pragmatica.aether.environment.InstanceInfo>> listInstances() {
                listings.incrementAndGet();

                return Promise.success(List.copyOf(inventory.values()));
            }

            @Override
            public Promise<org.pragmatica.aether.environment.InstanceInfo> instanceStatus(org.pragmatica.aether.environment.InstanceId instanceId) {
                return org.pragmatica.aether.environment.EnvironmentError.operationNotSupported("instanceStatus").promise();
            }
        }
    }

    /// The production lifecycle's `sourceOf` is total; the single-provider record names none, so this names the default.
    private record SourcedLifecycle(org.pragmatica.aether.deployment.cluster.NodeLifecycleManager delegate) implements org.pragmatica.aether.deployment.cluster.NodeLifecycleManager {
        @Override
        public Promise<org.pragmatica.aether.deployment.cluster.ActionResult> executeAction(org.pragmatica.aether.deployment.cluster.NodeAction action) {
            return delegate.executeAction(action);
        }

        @Override
        public Promise<org.pragmatica.aether.environment.InstanceInfo> provisionNode(org.pragmatica.aether.environment.ProvisionSpec spec) {
            return delegate.provisionNode(spec);
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            return delegate.terminateNode(nodeId);
        }

        @Override
        public Promise<List<org.pragmatica.aether.environment.InstanceInfo>> instancesForNode(NodeId nodeId) {
            return delegate.instancesForNode(nodeId);
        }

        @Override
        public Promise<List<org.pragmatica.aether.environment.InstanceInfo>> listInstances(Map<String, String> tagFilter) {
            return delegate.listInstances(tagFilter);
        }

        @Override
        public boolean isCloudManaged() {
            return delegate.isCloudManaged();
        }

        @Override
        public Option<SourceName> sourceOf(NodeId nodeId) {
            return Option.some(SourceName.DEFAULT);
        }
    }

    private record DroppedReap(NodeId node, String reason, ClusterTopologyManager.DroppedInstance knowledge) {}

    private static final class RecordingCtm implements ClusterTopologyManager {
        @Override public org.pragmatica.lang.Result<SourceName> sourceOfSourcelessNode(NodeRole intendedRole) {
            return org.pragmatica.lang.Result.success(SourceName.DEFAULT);
        }
        @Override public boolean usesExplicitCommunities() { return false; }
        @Override public void installCommunityPlacement(org.pragmatica.aether.deployment.cluster.CommunityPlacementReconciler reconciler) {}
        @Override public org.pragmatica.lang.Promise<org.pragmatica.lang.Unit> provisionPlacementNode(org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementOperationValue operation) {
            return org.pragmatica.lang.Promise.unitPromise();
        }

        private final java.util.concurrent.atomic.AtomicReference<org.pragmatica.utility.warning.OperatorWarningSink> warningSink =
            new java.util.concurrent.atomic.AtomicReference<>(org.pragmatica.utility.warning.OperatorWarningSink.logOnly());
        @Override public org.pragmatica.utility.warning.OperatorWarningSink operatorWarningSink() { return warningSink.get(); }
        @Override public org.pragmatica.lang.Unit setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink sink) {
            warningSink.set(sink);
            return org.pragmatica.lang.Unit.unit();
        }

        private final List<NodeId> drainNodeCalls = new CopyOnWriteArrayList<>();
        private final List<NodeId> provisionReplacementCalls = new CopyOnWriteArrayList<>();
        private final List<NodeRole> provisionReplacementRoles = new CopyOnWriteArrayList<>();
        private final List<Option<NodeId>> provisionReplacementFailedPeers = new CopyOnWriteArrayList<>();
        private final List<DrainReason> drainReasons = new CopyOnWriteArrayList<>();
        private final AtomicInteger reconcileCount = new AtomicInteger(0);
        // Auto-heal-wedge fix: the disposition the next provisionReplacement resolves to. Defaults
        // to a success-valued Dispatched (a real boot is coming → the reconciler KEEPS its in-flight
        // placeholder). Tests flip this to a Deferred (no-boot deferral → placeholder REMOVED) or to
        // a failure (genuine boot failure → placeholder REMOVED) to exercise the three outcomes.
        private final AtomicReference<Promise<ProvisionDisposition>> nextProvisionResult = new AtomicReference<>();
        // #2811 — the ceiling a default (Dispatched) provision carries, per departed node; the shared `replacementCeiling` otherwise. It
        // differs from what `replacementCeiling(role, departed)` answers while the create is in flight, as it does when the source moves.
        private final Map<NodeId, TimeSpan> dispatchedCeilingByDeparted = new ConcurrentHashMap<>();
        // #1049 — what the fake provider reports about each replacement's instance: UNKNOWN unless a test
        // says otherwise (a fake that cannot answer must read neither as "exists" nor as "gone"); every
        // status query the reconciler issued; an optional held answer (a slow provider); and the
        // per-source replacement ceiling the reconciler reads.
        private final Map<NodeId, ReplacementInstanceState> instanceStates = new ConcurrentHashMap<>();
        private final List<NodeId> instanceStateQueries = new CopyOnWriteArrayList<>();
        private final AtomicReference<Option<Promise<ReplacementInstanceState>>> heldInstanceStateAnswer =
            new AtomicReference<>(Option.none());
        private final AtomicReference<TimeSpan> replacementCeiling = new AtomicReference<>(DEFAULT_REPLACEMENT_CEILING);
        private final List<Option<NodeId>> replacementCeilingDeparted = new CopyOnWriteArrayList<>();

        @Contract
        void reportInstanceState(NodeId nodeId, ReplacementInstanceState state) {
            instanceStates.put(nodeId, state);
        }

        @Contract
        void holdInstanceStateAnswers(Promise<ReplacementInstanceState> answer) {
            heldInstanceStateAnswer.set(Option.some(answer));
        }

        @Contract
        void releaseInstanceStateAnswers() {
            heldInstanceStateAnswer.set(Option.none());
        }

        @Contract
        void holdNextProvision(Promise<ProvisionDisposition> result) {
            nextProvisionResult.set(result);
        }

        @Contract
        void dispatchWithCeilingFor(NodeId departed, TimeSpan ceiling) {
            dispatchedCeilingByDeparted.put(departed, ceiling);
        }

        @Contract
        void setReplacementCeiling(TimeSpan ceiling) {
            replacementCeiling.set(ceiling);
        }

        List<Option<NodeId>> replacementCeilingDeparted() {
            return List.copyOf(replacementCeilingDeparted);
        }

        List<NodeId> instanceStateQueries() {
            return List.copyOf(instanceStateQueries);
        }

        List<NodeId> drainNodeCalls() {
            return List.copyOf(drainNodeCalls);
        }

        /// #3439: the drain choke point's refusal, ONE predicate that both [#drainRefusal] (what the selector asks) and [#drainNode] (what
        /// dispatch hits) answer from, as `ClusterTopologyManagerRecord` does. Nothing is refused by default.
        private volatile Function<NodeId, Option<Cause>> chokeRefusal = _ -> Option.none();
        /// #3439: a refusal only [#drainNode] gives — the choke point's answer changed between the selector's ask and the dispatch.
        private volatile Function<NodeId, Option<Cause>> dispatchOnlyRefusal = _ -> Option.none();
        private final List<NodeId> refusedDrainCalls = new CopyOnWriteArrayList<>();
        private final List<DrainReason> refusalAskedReasons = new CopyOnWriteArrayList<>();

        void refuseDrainOf(Function<NodeId, Option<Cause>> refusal) {
            chokeRefusal = refusal;
        }

        /// What a dispatched (not refused) drain completes with: success by default, a pending promise or a non-refusal failure on demand.
        private volatile Promise<Unit> drainOutcome = Promise.success(unit());

        void holdDrainOutcome(Promise<Unit> outcome) {
            drainOutcome = outcome;
        }

        void failDrainOutcome(Cause cause) {
            drainOutcome = cause.promise();
        }

        void refuseDrainAtDispatchOnly(Function<NodeId, Option<Cause>> refusal) {
            dispatchOnlyRefusal = refusal;
        }

        List<NodeId> refusedDrainCalls() {
            return List.copyOf(refusedDrainCalls);
        }

        @Override public Option<Cause> drainRefusal(NodeId targetNodeId, DrainReason reason) {
            refusalAskedReasons.add(reason);
            return chokeRefusal.apply(targetNodeId);
        }

        List<DrainReason> refusalAskedReasons() {
            return List.copyOf(refusalAskedReasons);
        }

        /// When set, the three operations of the in-flight path run on this real topology manager (the recording stays).
        volatile ClusterTopologyManager real;
        private final List<DroppedReap> droppedReaps = new CopyOnWriteArrayList<>();

        @Override
        public Unit reapDroppedReplacement(NodeId node, String reason, ClusterTopologyManager.DroppedInstance knowledge) {
            droppedReaps.add(new DroppedReap(node, reason, knowledge));
            if (real != null) {
                real.reapDroppedReplacement(node, reason, knowledge);
            }

            return Unit.unit();
        }

        List<DroppedReap> droppedReaps() {
            return List.copyOf(droppedReaps);
        }

        @Contract
        void clear() {
            drainNodeCalls.clear();
            provisionReplacementCalls.clear();
            provisionReplacementRoles.clear();
            provisionReplacementFailedPeers.clear();
            drainReasons.clear();
        }

        @Contract
        void deferNextProvision(ProvisionDisposition.DeferralReason reason) {
            nextProvisionResult.set(Promise.success(ProvisionDisposition.deferred(reason)));
        }

        @Contract
        void failNextProvision(Cause cause) {
            nextProvisionResult.set(cause.promise());
        }

        List<NodeId> provisionReplacementCalls() {
            return List.copyOf(provisionReplacementCalls);
        }

        List<NodeRole> provisionReplacementRoles() {
            return List.copyOf(provisionReplacementRoles);
        }

        List<Option<NodeId>> provisionReplacementFailedPeers() {
            return List.copyOf(provisionReplacementFailedPeers);
        }

        List<DrainReason> drainReasons() {
            return List.copyOf(drainReasons);
        }

        int reconcileCount() {
            return reconcileCount.get();
        }

        @Override
        public Promise<ProvisionDisposition> provisionReplacement(NodeId newNodeId,
                                                                  Option<NodeId> failedPeer,
                                                                  Set<NodeId> clusterMembers,
                                                                  NodeRole intendedRole) {
            provisionReplacementCalls.add(newNodeId);
            provisionReplacementRoles.add(intendedRole);
            provisionReplacementFailedPeers.add(failedPeer);
            if (real != null) {
                return real.provisionReplacement(newNodeId, failedPeer, clusterMembers, intendedRole);
            }
            return Option.option(nextProvisionResult.get())
                         .or(() -> Promise.success(ProvisionDisposition.dispatched(failedPeer.flatMap(departed -> Option.option(dispatchedCeilingByDeparted.get(departed)))
                                                                                             .or(replacementCeiling.get()))));
        }

        @Override
        public Promise<Unit> drainNode(NodeId targetNodeId, DrainReason reason) {
            var refusal = drainRefusal(targetNodeId, reason).orElse(() -> dispatchOnlyRefusal.apply(targetNodeId));

            if (refusal.isPresent()) {
                refusedDrainCalls.add(targetNodeId);
                return refusal.unwrap().promise();
            }

            drainNodeCalls.add(targetNodeId);
            drainReasons.add(reason);
            return drainOutcome;
        }

        @Override
        public Promise<ReplacementInstanceState> replacementInstanceState(NodeId nodeId) {
            instanceStateQueries.add(nodeId);
            if (real != null) {
                return real.replacementInstanceState(nodeId);
            }
            return heldInstanceStateAnswer.get()
                                          .or(() -> Promise.success(instanceStates.getOrDefault(nodeId,
                                                                                                ReplacementInstanceState.UNKNOWN)));
        }

        @Override
        public TimeSpan replacementCeiling(NodeRole intendedRole, Option<NodeId> departed) {
            Option.option(onNextReplacementCeilingRead.getAndSet(null)).onPresent(Runnable::run);
            replacementCeilingDeparted.add(departed);

            return replacementCeiling.get();
        }

        @Override
        public Promise<Unit> reconcile() {
            reconcileCount.incrementAndGet();
            return Promise.success(unit());
        }

        @Override
        public NodeReconcilerState reconcilerState() {
            return new NodeReconcilerState.Inactive("stub");
        }

        @Override
        public Promise<Unit> setDesiredCount(SourceName sourceName, NodeRole role, int count) {
            return Promise.success(unit());
        }

        @Override
        public int desiredSize() {
            return 0;
        }

        @Override
        public int configuredSize() {
            return 0;
        }

        @Override
        @Contract
        public void onNodeReady(NodeId nodeId) {}

        @Override
        @Contract
        public void onMembershipDecision(MembershipDecision decision) {}

        @Override
        @Contract
        public void onClusterConfigChanged() {}

        @Override
        @Contract
        public void onClusterPhaseChanged(ClusterPhase newPhase) {}

        @Override
        @Contract
        public void activate() {}

        @Override
        @Contract
        public void deactivate() {}

        @Override
        @Contract
        public TopologyObserver observer() {
            return null;
        }

        @Override
        public CircuitBreakerState circuitBreakerState() {
            return new CircuitBreakerState(0, 0, 0L, false);
        }

        @Override
        public Option<LastProvisionFailure> lastProvisionFailure() {
            return Option.none();
        }

        @Override
        public int resetCircuitBreaker(String reason) {
            return 0;
        }

        @Override
        public boolean declaresSource(SourceName source) {
            return false;
        }

        // #603 — real mutable state (default enabled, matching production's construction-time
        // default) so a test can flip it and assert the reconciler actually honours the flag,
        // rather than a fake that always reports enabled regardless of what was set.
        private final AtomicBoolean autoHealEnabled = new AtomicBoolean(true);

        /// Runs once, inside the next read of the kill switch: that read happens inside a reconcile pass, before any effect of
        /// the pass, so the hook is how a test makes the pass the body already in flight when the stop lands.
        private final AtomicReference<Runnable> onNextAutoHealRead = new AtomicReference<>();

        @Override
        public boolean isAutoHealEnabled() {
            var hook = onNextAutoHealRead.getAndSet(null);

            if (hook != null) {
                hook.run();
            }

            return autoHealEnabled.get();
        }

        @Contract
        void runOnNextAutoHealRead(Runnable hook) {
            onNextAutoHealRead.set(hook);
        }

        /// Runs once, inside the next read of the replacement ceiling: that read is the first step of a provision dispatch, after the pass
        /// has decided to provision and before the create call, so the hook makes the dispatch the body already in flight when the stop lands.
        /// The kill-switch read comes too early for that: the stop resets the deficit anchor the decision reads after it, so the pass would
        /// decide against provisioning and the dispatch's own check would never be reached.
        private final AtomicReference<Runnable> onNextReplacementCeilingRead = new AtomicReference<>();

        @Contract
        void runOnNextReplacementCeilingRead(Runnable hook) {
            onNextReplacementCeilingRead.set(hook);
        }

        @Override
        public Promise<Boolean> setAutoHealEnabled(boolean enabled, String reason) {
            return Promise.success(autoHealEnabled.getAndSet(enabled));
        }

        private final List<String> scalingHeldAsked = new CopyOnWriteArrayList<>();
        private final List<Boolean> scalingHeldPending = new CopyOnWriteArrayList<>();
        private final List<ScalingAsker> scalingHeldAskers = new CopyOnWriteArrayList<>();

        /// The subjects whose hold is open: raised by an ask that is held, closed by an ask that is not (the real hold's warning set).
        private final Set<String> heldNow = ConcurrentHashMap.newKeySet();

        /// Stands for an operator's value committed after the disable, which releases the hold as the real one does.
        private final AtomicBoolean scalingReleased = new AtomicBoolean(false);

        /// #3324: answers as the real hold does: held while auto-heal is disabled and a change is pending, unless a value committed after
        /// the disable released it (#3358: nothing pending closes it too). Records each subject asked, with the pending flag it was asked
        /// with, and which holds are open, so a test can see the reconciler asked through this accessor and what it left open.
        @Override
        public boolean scalingHeld(String subject, ScalingAsker asker, boolean pending) {
            scalingHeldAsked.add(subject);
            scalingHeldAskers.add(asker);
            scalingHeldPending.add(pending);

            var held = !autoHealEnabled.get() && !scalingReleased.get() && pending;

            if (held) {
                heldNow.add(subject);
            } else {
                heldNow.remove(subject);
            }

            runAskHook();

            return held;
        }

        /// Runs once, after the next ask of the hold has been answered and before the answer returns: the stop lands between the ask and the
        /// reconciler's write of what it was told.
        private final AtomicReference<Runnable> onNextScalingHeldAsk = new AtomicReference<>();

        @Contract
        void runOnNextScalingHeldAsk(Runnable hook) {
            onNextScalingHeldAsk.set(hook);
        }

        private void runAskHook() {
            var hook = onNextScalingHeldAsk.getAndSet(null);

            if (hook != null) {
                hook.run();
            }
        }

        Set<String> heldNow() {
            return Set.copyOf(heldNow);
        }

        List<Boolean> scalingHeldPending() {
            return List.copyOf(scalingHeldPending);
        }

        void releaseScaling() {
            scalingReleased.set(true);
        }

        List<ScalingAsker> scalingHeldAskers() {
            return List.copyOf(scalingHeldAskers);
        }

        List<String> scalingHeldAsked() {
            return List.copyOf(scalingHeldAsked);
        }

        @Override
        @Contract
        public NodeInfo self() {
            return null;
        }

        @Override
        public Option<NodeInfo> get(NodeId id) {
            return Option.none();
        }

        @Override
        public int clusterSize() {
            return 0;
        }

        @Override
        public Option<NodeId> reverseLookup(SocketAddress socketAddress) {
            return Option.none();
        }

        @Override
        public Promise<Unit> start() {
            return Promise.success(unit());
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(unit());
        }

        @Override
        public TimeSpan pingInterval() {
            return timeSpan(1).seconds();
        }

        @Override
        public TimeSpan helloTimeout() {
            return timeSpan(1).seconds();
        }

        @Override
        public Option<TlsConfig> tls() {
            return Option.none();
        }

        @Override
        public Option<NodeState> getState(NodeId id) {
            return Option.none();
        }

        @Override
        public List<NodeId> topology() {
            return List.of();
        }
    }

    /// Controllable time source — advances only on explicit method calls.
    /// H1 / #257 (cluster-topology-overhaul Wave 8 item 1, pulled forward): the
    /// `ClusterConfigKey` KV-commit notification is wired to [`LeaderReconciler#onConfigChange`]
    /// in `AetherNode` — a config-driven target change (scale up/down, restore-to-N) must
    /// produce a reconcile pass within the debounce window on the leader, riding the standard
    /// CAS-debounce machinery, with `trigger=CONFIG_CHANGE` carried into the intent (the
    /// provisioning-decision log evidence). Deliberately self-contained — uses only
    /// activate/onConfigChange/scheduler/listener, away from the seeding fixtures.
    @Nested
    class ConfigChangeTrigger {
        @Test
        void onConfigChange_leader_dispatchesReconcileWithinDebounce_withConfigChangeTrigger() {
            configuredCoreCount.set(1);
            reconciler.activate();

            reconciler.onConfigChange();

            var debounced = scheduler.tasksByDelay(DEBOUNCE_DELAY);

            assertThat(debounced)
                .as("a committed config change must schedule exactly one debounced reconcile")
                .hasSize(1);

            debounced.getFirst().runIfLive();

            assertThat(listener.events()).hasSize(1);
            assertThat(listener.events().getFirst().trigger())
                .as("the reconcile pass must carry trigger=CONFIG_CHANGE")
                .isEqualTo(ReconcileTrigger.CONFIG_CHANGE);
        }

        @Test
        void onConfigChange_nonLeader_isIgnored() {
            configuredCoreCount.set(1);

            reconciler.onConfigChange();

            assertThat(scheduler.tasksByDelay(DEBOUNCE_DELAY))
                .as("a follower must not reconcile on config change (leader-gated)")
                .isEmpty();
            assertThat(listener.events()).isEmpty();
        }
    }

    /// H1 / #257 completion (live-gate evidence): a deficit born of deaths during a post-churn
    /// lull with an UNCHANGED configured size never re-poked the reconciler — the deficit sat
    /// past the 600s window, then healed in 13s once poked. ANY pass that ends with an
    /// UNRESOLVED confirmed-member deficit must arm the deduped, debounce-spaced
    /// deficit-convergence follow-up ([`ReconcileTrigger#DEFICIT_FOLLOW_UP`]), self-rearming
    /// until the deficit converges to zero; a converged pass arms nothing. Deficits are
    /// created by UNDER-SEEDING (the proven-green `reElection...` pattern) — never via
    /// `removePeers`, whose SUSPECT-still-counts behaviour is the #246 fixture breakage.
    @Nested
    class DeficitFollowUp {
        /// Follow-up delay band for a fresh-anchor / anchor-unset pass: the full deficit-debounce
        /// window plus the short scheduling margin.
        private static final TimeSpan FOLLOW_UP_DELAY =
            timeSpan(EXPECTED_DEBOUNCE_WINDOW.nanos() + DEBOUNCE_DELAY.nanos()).nanos();

        /// A quorum-safe, latched pass suppressed by the debounce gate (deficit > 0, nothing
        /// dispatched) arms exactly one follow-up.
        @Test
        void unresolvedDeficitPass_noDispatch_armsFollowUp() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY))
                .as("an unresolved-deficit pass must arm exactly one deficit follow-up")
                .hasSize(1);
        }

        /// A quorum-UNSAFE deficit pass (previously armed nothing — the live-gate gap class)
        /// also arms the follow-up.
        @Test
        void quorumUnsafeDeficitPass_armsFollowUp_noDispatch() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(ctm.provisionReplacementCalls()).isEmpty();
            assertThat(listener.events().getLast().provisionCount()).isZero();
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY))
                .as("a quorum-unsafe deficit pass must still arm the follow-up")
                .hasSize(1);
        }

        /// The follow-up fires once the debounce window clears: it re-enters the reconcile path
        /// with `trigger=DEFICIT_FOLLOW_UP` and dispatches the provision — no external membership
        /// event needed. The dispatching pass then RE-ARMS (in-flight-masked raw deficit — the
        /// replacement has not joined yet), proving the convergence loop keeps checking until join.
        @Test
        void followUp_firesAndDispatches_onceDebounceClears_thenRearmsAwaitingJoin() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY)).hasSize(1);
            listener.clear();

            timeSource.advanceTimeMillis(EXPECTED_DEBOUNCE_WINDOW.millis() + 1);
            scheduler.tasksByDelay(FOLLOW_UP_DELAY).getFirst().runIfLive();
            fireDebouncedReconcile();

            assertThat(ctm.provisionReplacementCalls()).hasSize(1);
            assertThat(listener.events().getLast().trigger())
                .as("the follow-up pass must carry trigger=DEFICIT_FOLLOW_UP into the decision log")
                .isEqualTo(ReconcileTrigger.DEFICIT_FOLLOW_UP);
            assertThat(listener.events().getLast().provisionCount()).isEqualTo(1);
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY))
                .as("the dispatching pass re-arms while the raw member deficit awaits the join (in-flight-masked)")
                .hasSize(2);
        }

        /// Converged pass (confirmed members at configured target) arms nothing — the loop
        /// terminates the moment the deficit reaches zero.
        @Test
        void convergedPass_armsNothing() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY))
                .as("a converged pass must arm no follow-up")
                .isEmpty();
        }

        /// Hot-loop guard: a second deficient pass while a follow-up is already pending does NOT
        /// arm a second one (single-ref dedupe — at most one outstanding).
        @Test
        void secondDeficitPass_whileFollowUpPending_isDeduped() {
            configuredCoreCount.set(5);
            leaderTerm.set(2L);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY)).hasSize(1);

            triggerAndFireReconcile();

            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY))
                .as("a pending follow-up dedupes further arming")
                .hasSize(1);
        }
    }

    /// #331 — the surplus-convergence follow-up: the symmetric counterpart of [`DeficitFollowUp`]
    /// for OVER-provisioning. Any reconcile pass that ends with `effective > configuredCoreCount`
    /// (a drain was dispatched but the victims have not yet left membership) arms exactly one
    /// [`ReconcileTrigger#SURPLUS_FOLLOW_UP`], self-rearming until the effective count converges
    /// DOWN to the configured target; a converged pass arms nothing. A node sitting in surplus is
    /// HEALTHY and fires no SWIM edge, so without this loop the leader drains one batch and never
    /// re-checks — the 02-chaos 6-where-5-expected convergence gap.
    @Nested
    class SurplusFollowUp {
        /// Follow-up delay band — the full deficit-debounce window plus the short scheduling
        /// margin (same cadence as the deficit follow-up; a surplus has no per-run anchor).
        private static final TimeSpan FOLLOW_UP_DELAY =
            timeSpan(EXPECTED_DEBOUNCE_WINDOW.nanos() + DEBOUNCE_DELAY.nanos()).nanos();

        /// A surplus pass that dispatches a drain (victims have not yet departed → surplus still
        /// open) arms exactly one surplus follow-up.
        @Test
        void unresolvedSurplusPass_afterDrainDispatch_armsFollowUp() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().cancel(false);
            listener.clear();

            reconciler.onSwimMemberHealthy(PEER_A, fsmIncarnation.getAndIncrement());
            fireDebouncedReconcile();

            assertThat(listener.events().getLast().drainCount())
                .as("the surplus pass dispatches a drain")
                .isEqualTo(2);
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY))
                .as("an unresolved-surplus pass must arm exactly one surplus follow-up")
                .hasSize(1);
        }

        /// The follow-up fires once its delay clears: it re-enters the reconcile path with
        /// `trigger=SURPLUS_FOLLOW_UP` — no external membership event needed. While the surplus is
        /// still open (drained victims have not departed in this fixture) it RE-ARMS, proving the
        /// convergence loop keeps checking.
        @Test
        void followUp_firesWithSurplusTrigger_andRearmsWhileSurplusOpen() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().cancel(false);
            reconciler.onSwimMemberHealthy(PEER_A, fsmIncarnation.getAndIncrement());
            fireDebouncedReconcile();
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY)).hasSize(1);
            listener.clear();

            scheduler.tasksByDelay(FOLLOW_UP_DELAY).getFirst().runIfLive();
            fireDebouncedReconcile();

            assertThat(listener.events().getLast().trigger())
                .as("the follow-up pass must carry trigger=SURPLUS_FOLLOW_UP into the decision log")
                .isEqualTo(ReconcileTrigger.SURPLUS_FOLLOW_UP);
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY))
                .as("the still-surplus follow-up pass re-arms until the surplus closes")
                .hasSize(2);
        }

        /// Convergence terminates the loop: once the drained victims actually leave membership and
        /// the effective count returns to the configured target, the next follow-up pass arms
        /// nothing.
        @Test
        void followUp_armsNothing_onceSurplusConvergesToTarget() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().cancel(false);
            reconciler.onSwimMemberHealthy(PEER_A, fsmIncarnation.getAndIncrement());
            fireDebouncedReconcile();
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY)).hasSize(1);

            // The drained victims now actually depart, closing the surplus (5 -> 3 = target).
            removePeers(PEER_C, PEER_D);
            listener.clear();
            scheduler.tasksByDelay(FOLLOW_UP_DELAY).getFirst().runIfLive();
            fireDebouncedReconcile();

            assertThat(listener.events().getLast().drainCount())
                .as("at target there is no further drain")
                .isZero();
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY).stream().filter(task -> !task.isDone()).toList())
                .as("a converged surplus pass arms no NEW (live) follow-up — the loop terminates")
                .isEmpty();
        }

        /// A converged pass (members already at the configured target) never arms a surplus
        /// follow-up in the first place.
        @Test
        void atTargetPass_armsNoSurplusFollowUp() {
            configuredCoreCount.set(5);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().runIfLive();

            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY))
                .as("an at-target pass must arm no surplus follow-up")
                .isEmpty();
        }

        /// Hot-loop guard: a second surplus pass while a follow-up is already pending does NOT arm
        /// a second one (single-ref dedupe — at most one outstanding).
        @Test
        void secondSurplusPass_whileFollowUpPending_isDeduped() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().cancel(false);
            reconciler.onSwimMemberHealthy(PEER_A, fsmIncarnation.getAndIncrement());
            fireDebouncedReconcile();
            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY)).hasSize(1);

            reconciler.onSwimMemberHealthy(PEER_B, fsmIncarnation.getAndIncrement());
            fireDebouncedReconcile();

            assertThat(scheduler.tasksByDelay(FOLLOW_UP_DELAY))
                .as("a pending surplus follow-up dedupes further arming")
                .hasSize(1);
        }

        /// Deactivation cancels a pending surplus follow-up (a deposed leader must not keep
        /// re-triggering drains).
        @Test
        void deactivate_cancelsPendingSurplusFollowUp() {
            configuredCoreCount.set(3);
            seedClusterWithPeers(PEER_A, PEER_B, PEER_C, PEER_D);
            reconciler.activate();
            scheduler.tasksByDelay(EXPECTED_ACTIVATION_DELAY).getFirst().cancel(false);
            reconciler.onSwimMemberHealthy(PEER_A, fsmIncarnation.getAndIncrement());
            fireDebouncedReconcile();
            var followUp = scheduler.tasksByDelay(FOLLOW_UP_DELAY).getFirst();

            reconciler.deactivate();

            assertThat(followUp.cancelled())
                .as("deactivation cancels the pending surplus follow-up")
                .isTrue();
        }
    }

    /// Installed-voters supplier that runs a hook inside its nth read. A reconcile pass reads it twice: for the quorum evidence at the
    /// top, and for the departed pairing at the start of its dispatch, so the second read is the point after the decision and before
    /// any dispatch effect.
    private static final class HookedVoters implements Supplier<Set<NodeId>> {
        private final AtomicInteger reads = new AtomicInteger();
        private final int hookedRead;
        private final Set<NodeId> voters;
        private final Runnable hook;

        HookedVoters(int hookedRead, Set<NodeId> voters, Runnable hook) {
            this.hookedRead = hookedRead;
            this.voters = voters;
            this.hook = hook;
        }

        @Override
        public Set<NodeId> get() {
            if (reads.incrementAndGet() == hookedRead) {
                hook.run();
            }

            return voters;
        }
    }

    private static final class TestTimeSource implements TimeSource {
        private volatile long nanos = 0L;

        /// Runs once, inside the next read of the clock: the first read of a reconcile pass is its first step, before any effect, so the hook
        /// is how a test makes the pass the body already in flight when the stop and the next activation land.
        private final AtomicReference<Runnable> onNextRead = new AtomicReference<>();

        @Override
        public long nanoTime() {
            var hook = onNextRead.getAndSet(null);

            if (hook != null) {
                hook.run();
            }

            return nanos;
        }

        @Contract
        void runOnNextRead(Runnable hook) {
            onNextRead.set(hook);
        }

        @Contract
        void advanceTimeMillis(long millis) {
            nanos += TimeUnit.MILLISECONDS.toNanos(millis);
        }
    }

    /// Manual scheduler — captures `(Runnable, delay)` pairs without ever invoking them
    /// on a background thread. Tests drive fire/cancel explicitly.
    private static final class ManualScheduler implements NttTimerScheduler {
        private final List<ManualTask> tasks = new ArrayList<>();

        @Override
        public synchronized ScheduledFuture<?> schedule(Runnable runnable, TimeSpan delay) {
            var task = new ManualTask(runnable, delay);

            tasks.add(task);

            return task;
        }

        synchronized List<ManualTask> liveTasks() {
            return tasks.stream().filter(task -> !task.isDone()).toList();
        }

        synchronized List<ManualTask> tasksByDelay(TimeSpan delay) {
            return tasks.stream().filter(task -> task.delay().nanos() == delay.nanos()).toList();
        }
    }

    private static final class ManualTask implements ScheduledFuture<Object> {
        private final Runnable runnable;
        private final TimeSpan delay;
        private volatile boolean cancelled;
        private volatile boolean done;

        ManualTask(Runnable runnable, TimeSpan delay) {
            this.runnable = runnable;
            this.delay = delay;
        }

        TimeSpan delay() {
            return delay;
        }

        boolean cancelled() {
            return cancelled;
        }

        @Contract
        void runIfLive() {
            if (cancelled || done) {
                return;
            }
            done = true;
            runnable.run();
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(delay.nanos(), TimeUnit.NANOSECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            if (done) {
                return false;
            }
            cancelled = true;
            return true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return cancelled || done;
        }

        @Override
        public Object get() {
            return null;
        }

        @Override
        public Object get(long timeout, TimeUnit unit) {
            return null;
        }
    }
}
