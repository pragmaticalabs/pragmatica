// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// #1667 acceptance: a port taken between the probe and the cluster's bind does not fail the test; the start moves
/// to a fresh block. The collision is made deterministic by taking a port of the probed block inside the factory,
/// after the probe and before `start()`.
@PortBudget
class EmberTestPortsTest {
    private static final EmberTestPorts.Block BLOCK = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST, EmberTestPorts.POOL_LAST, EmberTestPorts.POOL_STEP, 3, 40, 80);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();

    private static final Cause BIND_COLLISION = Causes.cause("Transport failure: java.net.BindException: Address already in use");
    private static final Cause STOP_REFUSED = Causes.cause("stop refused");

    private final List<ServerSocket> taken = new ArrayList<>();
    private final List<EmberTestPorts.Held> heldBlocks = new ArrayList<>();
    private EmberCluster cluster;

    @AfterEach
    void tearDown() throws IOException {
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }

        for (var socket : taken) {
            socket.close();
        }
        heldBlocks.forEach(EmberTestPorts.Held::close);
    }

    @Test
    @Timeout(300)
    void startedCluster_portTakenBetweenProbeAndStart_startsOnAFreshBlock() throws IOException {
        var bases = new ArrayList<Integer>();
        var built = new ArrayList<EmberCluster>();

        cluster = EmberTestPorts.startedCluster(BLOCK,
                                                base -> {
                                                    bases.add(base);
                                                    if (bases.size() == 1) {
                                                    taken.add(takeTcp(base + BLOCK.mgmtOffset()));
                                                }
                                                    var attempt = emberCluster(3,
                                                                               base,
                                                                               base + BLOCK.mgmtOffset(),
                                                                               base + BLOCK.appOffset(),
                                                                               "ports");

                                                    built.add(attempt);
                                                    return attempt;
                                                },
                                                START_BOUND);
        assertThat(bases).as("control: the first probed block was taken before the cluster bound it, so a second "
                            + "block was needed")
                  .hasSize(2);
        assertThat(bases.get(1)).isNotEqualTo(bases.get(0));
        // The collided cluster holds no nodes. EmberCluster's own abort already stops and clears a failed start (#913),
        // so the helper's EmberCluster::stop is the backstop: this goes red only when BOTH cleanups are removed.
        assertThat(built.get(0).nodeCount()).as("the collided cluster left no nodes behind").isZero();
        assertThat(cluster.nodeCount()).isEqualTo(3);
    }

    /// #1707 review: the retry's base choice is handed the base that lost its bind, so it is excluded even if its
    /// ports are free again by then. (Probing alone cannot pin this: the failed cluster's ports usually linger, so the
    /// probe skips that base with or without the exclusion.) The first cluster collides with itself: app = management.
    @Test
    @Timeout(300)
    void startedCluster_retry_excludesTheBaseThatLostItsBind() {
        var bases = new ArrayList<Integer>();
        var excludedPerChoice = new ArrayList<Set<Integer>>();

        cluster = EmberTestPorts.startedCluster(base -> {
                                                    bases.add(base);
                                                    var appBase = bases.size() == 1
                                                                  ? base + BLOCK.mgmtOffset()
                                                                  : base + BLOCK.appOffset();

                                                    return emberCluster(3,
                                                                        base,
                                                                        base + BLOCK.mgmtOffset(),
                                                                        appBase,
                                                                        "ports");
                                                },
                                                START_BOUND,
                                                excluded -> {
                                                    excludedPerChoice.add(excluded);

                                                    return EmberTestPorts.freeBase(BLOCK, excluded);
                                                });
        assertThat(bases).as("control: the self-colliding first cluster forced a retry").hasSize(2);
        assertThat(excludedPerChoice).containsExactly(Set.of(),
                                                      Set.of(bases.get(0)));
        assertThat(bases.get(1)).isNotEqualTo(bases.get(0));
    }

    /// #1707 review: a failed start whose cleanup also fails is reported, never retried beside a half-stopped cluster.
    /// Round 2: the start and stop outcomes are injected, so the test cannot depend on how fast a real stop is. The start
    /// fails with a bind collision, which would otherwise be retried; only the failed stop ends the loop.
    @Test
    void startedCluster_cleanupFails_failsWithTheCleanupError() {
        var built = new ArrayList<Integer>();

        assertThatThrownBy(() -> EmberTestPorts.startedCluster(base -> {
                                                                   built.add(base);
                                                                   return base;
                                                               },
                                                               _ -> BIND_COLLISION.<Unit>promise(),
                                                               _ -> STOP_REFUSED.<Unit>promise(),
                                                               START_BOUND,
                                                               attempted -> BLOCK.first() + BLOCK.step() * attempted.size()))
            .hasMessageContaining("its cleanup failed too: " + STOP_REFUSED.message());
        assertThat(built).as("no second cluster was started beside the unstopped one").containsExactly(BLOCK.first());
    }

    /// Control for the test above: the same injected bind collision with a clean stop IS retried, every attempt.
    @Test
    void startedCluster_cleanStopAfterBindCollision_retriesUpToTheBound() {
        var built = new ArrayList<Integer>();

        assertThatThrownBy(() -> EmberTestPorts.startedCluster(base -> {
                                                                   built.add(base);
                                                                   return base;
                                                               },
                                                               _ -> BIND_COLLISION.<Unit>promise(),
                                                               _ -> Promise.success(Unit.unit()),
                                                               START_BOUND,
                                                               attempted -> BLOCK.first() + BLOCK.step() * attempted.size()))
            .hasMessageContaining("every one of " + EmberTestPorts.START_ATTEMPTS);
        assertThat(built).hasSize(EmberTestPorts.START_ATTEMPTS);
    }

    /// #1707 review: the Block overload's own base choice excludes a base that lost its bind. The clusters are stubs
    /// that bind nothing, so the failed base is still free when the retry probes; only the exclusion moves the retry.
    @Test
    void startedCluster_blockOverload_retryExcludesTheFailedBase() {
        var bases = new ArrayList<Integer>();

        var started = EmberTestPorts.startedCluster(BLOCK,
                                                    base -> {
                                                        bases.add(base);
                                                        return base;
                                                    },
                                                    _ -> bases.size() == 1
                                                         ? BIND_COLLISION.<Unit>promise()
                                                         : Promise.success(Unit.unit()),
                                                    _ -> Promise.success(Unit.unit()),
                                                    START_BOUND);

        assertThat(bases).as("control: the first start collided, so a retry happened").hasSize(2);
        assertThat(bases.get(1)).isNotEqualTo(bases.get(0));
        assertThat(started).isEqualTo(bases.get(1));
    }

    /// #1707 review: a base that lost a bind is excluded from the next attempt, even once the colliding port is free.
    @Test
    void freeBase_excludedBase_isNotChosenAgain() {
        var first = EmberTestPorts.freeBase(BLOCK);

        assertThat(EmberTestPorts.freeBase(BLOCK, Set.of(first))).isNotEqualTo(first);
    }

    /// #1698's CI flake ("SWIM failed to start on UDP port 38204"): a block whose SWIM UDP port (QUIC port +
    /// SWIM_PORT_OFFSET) is taken is skipped, even though every TCP port and QUIC UDP port of it is free.
    @Test
    void freeBase_swimUdpPortTaken_skipsThatBlock() {
        var first = EmberTestPorts.freeBase(BLOCK);

        // The probe and its control run while this test's claim holds `first`, so no claimant of the lock file can move a
        // port of it (#4139: a control that re-probed a released block met whatever had claimed it since).
        assertThat(EmberTestPorts.isFree(BLOCK, first)).as("control: claimed and unbound, the block probes free").isTrue();
        try (var swim = takeUdp(first + EmberTestPorts.SWIM_PORT_OFFSET)) {
            assertThat(EmberTestPorts.isFree(BLOCK, first)).as("the SWIM UDP port is part of the block's probe").isFalse();
            // Released, only the bind probe can make the scan skip `first` (the claim would on its own).
            EmberTestPorts.releaseClaims();
            assertThat(EmberTestPorts.freeBase(BLOCK)).isNotEqualTo(first);
        }
    }

    /// #1707 review: a reserved extra port (EmberWorkerDeadSeedTest's dead seed) is part of the block's check.
    @Test
    void freeBase_reservedOffsetTaken_skipsThatBlock() throws IOException {
        var withDeadSeed = new EmberTestPorts.Block(BLOCK.first(),
                                                    BLOCK.last(),
                                                    BLOCK.step(),
                                                    BLOCK.slots(),
                                                    BLOCK.mgmtOffset(),
                                                    BLOCK.appOffset(),
                                                    List.of(30));
        var first = EmberTestPorts.freeBase(withDeadSeed);

        // As in the SWIM test above: probe and control run under this test's claim on `first` (#4139).
        try (var deadSeed = takeTcp(first + 30)) {
            assertThat(EmberTestPorts.isFree(withDeadSeed, first)).as("the reserved port is part of the block's probe").isFalse();
            assertThat(EmberTestPorts.isFree(BLOCK, first)).as("control: without the reservation the block is free").isTrue();
            // Released, only the bind probe can make the scan skip `first`.
            EmberTestPorts.releaseClaims();
            assertThat(EmberTestPorts.freeBase(withDeadSeed)).isNotEqualTo(first);
        }
    }

    @Test
    void isBindCollision_recognisesTheTransportsBindFailure_only() {
        assertThat(EmberTestPorts.isBindCollision("Transport failure: io.netty.channel.unix.Errors$NativeIoException: "
                                                 + "bind(..) failed: Address already in use")).isTrue();
        assertThat(EmberTestPorts.isBindCollision("Transport failure: java.net.BindException: Address already in use")).isTrue();
        assertThat(EmberTestPorts.isBindCollision("Cluster startup failed: quorum not reached")).isFalse();
    }

    /// Every candidate busy is not a failure: the scan backs off and takes the base once a holder lets go (a base in TCP
    /// TIME_WAIT frees itself within a minute).
    @Test
    @Timeout(60)
    void freeBase_everyCandidateBusy_waitsAndReturnsTheBaseOnceItIsReleased() throws Exception {
        var onlyBase = heldSingleBaseBlock();
        var holder = heldBlocks.getLast();
        var releaser = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(3_000);
                holder.close();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        var startedAt = System.nanoTime();
        var base = EmberTestPorts.freeBase(onlyBase);
        var waitedMs = (System.nanoTime() - startedAt) / 1_000_000;

        releaser.join();
        assertThat(base).isEqualTo(onlyBase.first());
        assertThat(waitedMs).as("it waited for the release instead of failing at once").isGreaterThanOrEqualTo(2_000);
    }

    /// Control for the test above: with the holder never letting go the scan does fail, after its bound.
    @Test
    @Timeout(60)
    void freeBase_everyCandidateStaysBusy_failsOnlyAfterTheWaitBound() {
        var onlyBase = heldSingleBaseBlock();

        var startedAt = System.nanoTime();

        assertThatThrownBy(() -> EmberTestPorts.freeBase(onlyBase, Set.of(), 3_000)).hasMessageContaining("no free port block");
        assertThat((System.nanoTime() - startedAt) / 1_000_000).isGreaterThanOrEqualTo(3_000);
    }

    /// #4727: a full pool says which bases were busy and what held each: another claimant of the lock directory, a bound
    /// port that no claim covers, or this test's own exclusion after a lost bind.
    @Test
    @Timeout(60)
    void freeBase_fullPool_namesTheBusyBasesAndWhatHoldsThem() {
        var one = EmberTestPorts.hold(BLOCK, new HashSet<>(), everyPortOfTheBlock());

        heldBlocks.add(one);
        var other = EmberTestPorts.hold(BLOCK, new HashSet<>(), everyPortOfTheBlock());

        heldBlocks.add(other);
        var claimed = one.base() < other.base()
                      ? one
                      : other;
        var bound = one.base() < other.base()
                    ? other
                    : one;
        var pool = new EmberTestPorts.Block(claimed.base(),
                                            bound.base(),
                                            bound.base() - claimed.base(),
                                            BLOCK.slots(),
                                            BLOCK.mgmtOffset(),
                                            BLOCK.appOffset());
        // The sockets stay bound, so only the bind probe can refuse this base.
        bound.claim().close();
        assertThatThrownBy(() -> EmberTestPorts.freeBase(pool,
                                                         Set.of(),
                                                         0)).hasMessageContaining("no free port block between " + claimed.base()
                                                                                 + " and " + bound.base())
                          .hasMessageContaining("held by a claim: [" + claimed.base() + "]")
                          .hasMessageContaining("found busy by the bind probe: [" + bound.base() + "]");
        assertThatThrownBy(() -> EmberTestPorts.freeBase(pool,
                                                         Set.of(claimed.base()),
                                                         0)).hasMessageContaining("excluded after a lost bind: [" + claimed.base()
                                                                                 + "]");
    }

    /// The back-off is one budget per test: once it is spent, a further probe fails at once with the named message
    /// instead of waiting again, so a test never waits past the budget in total.
    @Test
    @Timeout(60)
    void freeBase_backoffIsOneBudgetPerTest_soASecondExhaustedProbeFailsAtOnce() {
        var onlyBase = heldSingleBaseBlock();

        EmberTestPorts.resetBackoffBudget(2_500);
        try {
            var firstStartedAt = System.nanoTime();

            assertThatThrownBy(() -> EmberTestPorts.freeBase(onlyBase)).hasMessageContaining("no free port block")
                                                                      .hasMessageContaining("per-test budget");
            assertThat((System.nanoTime() - firstStartedAt) / 1_000_000).as("the first probe spent the budget")
                                                                         .isGreaterThanOrEqualTo(2_500);
            var secondStartedAt = System.nanoTime();

            assertThatThrownBy(() -> EmberTestPorts.freeBase(onlyBase)).hasMessageContaining("no free port block");
            assertThat((System.nanoTime() - secondStartedAt) / 1_000_000).as("the second probe did not wait again")
                                                                          .isLessThan(1_000);
        } finally {
            EmberTestPorts.resetBackoffBudget(EmberTestPorts.EXHAUSTION_WAIT_MS);
        }
    }

    /// The guard: a probe that runs while the budget is not armed (a test class without @PortBudget) fails loudly.
    @Test
    void freeBase_whenTheBudgetIsNotArmed_failsLoudlyNamingTheAnnotation() {
        EmberTestPorts.arm(false);
        try {
            assertThatThrownBy(() -> EmberTestPorts.freeBase(BLOCK)).hasMessageContaining("@PortBudget");
        } finally {
            EmberTestPorts.arm(true);
        }
        assertThat(EmberTestPorts.freeBase(BLOCK)).as("control: armed, the same probe succeeds").isGreaterThan(0);
    }

    @Test
    void hold_bindsThePortsOnAFreeBlock_andReleasesThemOnClose() {
        var tcp = EmberTestPorts.Hold.tcp(BLOCK.mgmtOffset());
        var udp = EmberTestPorts.Hold.udp(EmberTestPorts.SWIM_PORT_OFFSET);
        int base;

        try (var held = EmberTestPorts.hold(BLOCK, new java.util.HashSet<>(), List.of(tcp, udp))) {
            base = held.base();
            assertThatThrownBy(() -> takeTcp(base + tcp.offset()).close()).as("the TCP port is held").isInstanceOf(AssertionError.class);
            assertThatThrownBy(() -> takeUdp(base + udp.offset()).close()).as("the UDP port is held").isInstanceOf(AssertionError.class);
        }
        taken.add(takeTcp(base + tcp.offset()));
        takeUdp(base + udp.offset()).close();
    }

    /// A one-candidate block whose every port the test holds, so the block is busy for the test's reason and for no other.
    /// A fixed pool base would not do: the tests before this one in the same JVM leave TCP TIME_WAIT on the pool's first
    /// bases for up to a minute, and a base probed free but not held can be taken by another process before the test
    /// uses it (#4121). The sockets stay held until [#tearDown], or until the test closes them.
    private EmberTestPorts.Block heldSingleBaseBlock() {
        var held = EmberTestPorts.hold(BLOCK, new HashSet<>(), everyPortOfTheBlock());

        heldBlocks.add(held);
        return new EmberTestPorts.Block(held.base(), held.base(), BLOCK.step(), BLOCK.slots(), BLOCK.mgmtOffset(), BLOCK.appOffset());
    }

    private static List<EmberTestPorts.Hold> everyPortOfTheBlock() {
        var holds = new ArrayList<EmberTestPorts.Hold>();

        for (int slot = 0; slot < BLOCK.slots(); slot++) {
            holds.add(EmberTestPorts.Hold.tcp(slot));
            holds.add(EmberTestPorts.Hold.udp(slot));
            holds.add(EmberTestPorts.Hold.udp(slot + EmberTestPorts.SWIM_PORT_OFFSET));
            holds.add(EmberTestPorts.Hold.tcp(BLOCK.mgmtOffset() + slot));
            holds.add(EmberTestPorts.Hold.tcp(BLOCK.appOffset() + slot));
        }
        return holds;
    }

    private static DatagramSocket takeUdp(int port) {
        try {
            return new DatagramSocket(port);
        } catch (IOException e) {
            throw new AssertionError("could not take UDP port " + port, e);
        }
    }

    private static ServerSocket takeTcp(int port) {
        try {
            // The wildcard address, as EmberClusterPartialStartFailureTest takes its ports: it collides with the
            // node's bind on any interface.
            return new ServerSocket(port);
        } catch (IOException e) {
            throw new AssertionError("could not take port " + port, e);
        }
    }
}
