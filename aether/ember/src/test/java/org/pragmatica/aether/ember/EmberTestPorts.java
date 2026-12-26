// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

import org.pragmatica.aether.ember.ports.BindProbe;
import org.pragmatica.aether.ember.ports.EmberPortAllocator;
import org.pragmatica.aether.ember.ports.PortSetClaim;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.fail;


/// Port blocks for Ember cluster tests (#939, #1189, #1667, #4121, #4122, #4139).
///
/// A block is HELD from the moment it is selected: [#freeBase] claims every port of the candidate through
/// [EmberPortAllocator#tryClaim] (a JVM-wide registry, then byte-range locks in one lock file under `/tmp`, which every JVM
/// of the host that runs these tests shares) and keeps the claim until the test instance that owns the cluster ends
/// ([EmberPortBudgetReset] calls [#releaseClaims] after the instance's own teardown: each test, or the class under `PER_CLASS`)
/// or, for [#hold], until the [Held] closes. A port is therefore never "probed free, then released": a second allocator, in
/// this JVM or another, cannot select it between the selection and the cluster's bind, nor between a stop and the restart of
/// the same cluster on the same ports. The kernel drops the locks when the process dies.
///
/// The bind probe stays, after the claim, for what a lock cannot see: a process that does not use the lock directory, and a
/// port still in TCP TIME_WAIT. [#startedCluster] retries on a bind collision with a fresh block, a bounded number of times,
/// for that residue only; a start failure that is not a bind collision fails at once.
///
/// A block is `slots` consecutive ports from `base` for QUIC, the same slots at `base + mgmtOffset` (management) and
/// `base + appOffset` (app HTTP), all TCP, plus SWIM's UDP port at QUIC port + [#SWIM_PORT_OFFSET].
final class EmberTestPorts {
    private static final Logger log = LoggerFactory.getLogger(EmberTestPorts.class);
    /// SWIM binds UDP at the node's cluster port plus this: the production constant itself (AetherNode binds SWIM at
    /// `port + CoreSwimHealthDetector.SWIM_PORT_OFFSET`), so the probe cannot drift from the bind (#1698's CI flake).
    static final int SWIM_PORT_OFFSET = CoreSwimHealthDetector.SWIM_PORT_OFFSET;
    static final int START_ATTEMPTS = 5;
    /// Longer than TCP TIME_WAIT (60 s) on Linux, so a pool whose every base is dirty becomes free again within it.
    static final long EXHAUSTION_WAIT_MS = 90_000L;

    static final long RESCAN_MS = 2_000L;

    /// The back-off is a budget per TEST, not per call: a test that probes several times (or retries) can wait
    /// EXHAUSTION_WAIT_MS in total, so it fails with "no free port block" at about (time before its last probe) + 90 s,
    /// inside every pool test's own `@Timeout` (the shortest that probes is 120 s), never as a JUnit timeout. Reset before
    /// each test by [EmberPortBudgetReset].
    private static final AtomicLong backoffBudgetMs = new AtomicLong(EXHAUSTION_WAIT_MS);
    /// True only while a test whose class carries [PortBudget] is running.
    private static volatile boolean armed;
    /// The one allocator every selection claims through: the production default lock directory, so every test JVM of the host
    /// meets in it.
    private static final EmberPortAllocator ALLOCATOR = EmberPortAllocator.emberPortAllocator();
    /// Every claim a selection took since the last [#releaseClaims]: the test's blocks, held until the test ends.
    private static final Queue<PortSetClaim> testClaims = new ConcurrentLinkedQueue<>();
    /// The one probed pool every Ember test that scans for a free block draws from. Below the Linux ephemeral floor
    /// (32768): a base inside 32768-60999 can be taken by any concurrent module's outbound connection between probe and
    /// bind. The tests of this module run one after another and share it; a block still held, or in TCP TIME_WAIT from
    /// the test before, is skipped by the probe. A few tests do run two clusters at once (EmberClusterForeignAdmissionTest):
    /// that is safe because the probe binds every port of a candidate, so a candidate that overlaps a live cluster's ports
    /// fails the probe and is skipped, and one that passes shares no port with it. The step (50) gives 157 candidates: the
    /// pool is shared by every run of the host, not by one run, and a claim is held until its test ends, so it is sized for
    /// several runs of this module at once (#4727). Registered as one scan row in TEST_PORT_ALLOCATION.md.
    static final int POOL_FIRST = 10_000;
    static final int POOL_LAST = 17_800;
    static final int POOL_STEP = 50;

    /// `reservedOffsets`: further ports (TCP and UDP) the test uses at `base + offset`, e.g. a dead seed's address.
    record Block(int first,
                 int last,
                 int step,
                 int slots,
                 int mgmtOffset,
                 int appOffset,
                 List<Integer> reservedOffsets) {
        Block(int first, int last, int step, int slots, int mgmtOffset, int appOffset) {
            this(first, last, step, slots, mgmtOffset, appOffset, List.of());
        }
    }

    private EmberTestPorts() {}

    /// The first block in range whose every port is free right now, claimed for the running test.
    static int freeBase(Block block) {
        return freeBase(block, Set.of());
    }

    /// As [#freeBase(Block)], skipping `excluded` bases (#1707 review: a base that lost a bind is not retried, even if
    /// the port that collided has since been released).
    static int freeBase(Block block, Set<Integer> excluded) {
        return selectBudgeted(block, excluded).base();
    }

    static void arm(boolean value) {
        armed = value;
    }

    static void resetBackoffBudget(long ms) {
        backoffBudgetMs.set(ms);
    }

    /// Releases every claim the ended test instance's selections took. Called when the instance that owns the cluster has
    /// ended (its cluster is stopped by then), by [EmberPortBudgetReset]; a repeated release is harmless.
    static void releaseClaims() {
        for (var claim = testClaims.poll(); claim != null; claim = testClaims.poll()) {
            claim.close();
        }
    }

    /// Why a scan passed a candidate over.
    private enum Busy {
        EXCLUDED("excluded after a lost bind"),
        CLAIMED("held by a claim"),
        BOUND("found busy by the bind probe");
        private final String reason;
        Busy(String reason) {
            this.reason = reason;
        }
    }

    /// A claimed block: its base, and the claim that holds its ports.
    private record Selected(int base, PortSetClaim claim) {}

    private static Selected selectBudgeted(Block block, Set<Integer> excluded) {
        if (!armed) {
            return fail("EmberTestPorts probed outside a test whose class carries @PortBudget: the back-off budget would"
                       + " be stale (shared with the test before). Add @PortBudget to the test class.");
        }

        var allowed = backoffBudgetMs.get();
        var startedAt = System.nanoTime();

        try {
            return select(block, excluded, allowed);
        } finally {
            backoffBudgetMs.addAndGet(-Math.min(allowed, (System.nanoTime() - startedAt) / 1_000_000L));
        }
    }

    /// As above, outside the per-test budget. When EVERY candidate is busy (a port still held, or a TCP port in TIME_WAIT: the
    /// probe binds without `SO_REUSEADDR`) the scan backs off and repeats until `waitMs` has passed, which must exceed
    /// TIME_WAIT's 60 s, and only then fails: a pool shared by sequential tests runs dry for a moment, which is not a failure
    /// of the test.
    static int freeBase(Block block, Set<Integer> excluded, long waitMs) {
        return select(block, excluded, waitMs).base();
    }

    private static Selected select(Block block, Set<Integer> excluded, long waitMs) {
        var deadline = System.nanoTime() + waitMs * 1_000_000L;

        while (true) {
            var passedOver = new EnumMap<Busy, List<Integer>>(Busy.class);

            for (int base = block.first(); base <= block.last(); base += block.step()) {
                var claim = excluded.contains(base)
                            ? passOver(passedOver, Busy.EXCLUDED, base)
                            : claimed(block, base, passedOver);

                if (claim.isPresent()) {
                    var held = claim.unwrap();

                    testClaims.add(held);

                    return new Selected(base, held);
                }
            }

            if (System.nanoTime() >= deadline) {
                return fail("no free port block between " + block.first()
                           + " and " + block.last()
                           + " after " + waitMs
                           + " ms of back-off (the per-test budget)" + described(passedOver));
            }

            log.warn("Every port block between {} and {} is busy (held, or TCP TIME_WAIT); rescanning in {} ms",
                     block.first(),
                     block.last(),
                     RESCAN_MS);
            sleep(RESCAN_MS);
        }
    }

    /// The candidate's claim, when no claimant of the lock directory holds a port of it AND the bind probe finds every port
    /// free; a claim whose probe finds a port busy is released at once. A candidate passed over is noted with the reason.
    private static Option<PortSetClaim> claimed(Block block, int base, Map<Busy, List<Integer>> passedOver) {
        return ALLOCATOR.tryClaim(portsOf(block, base)).fold(cause -> fail("port claim refused on base " + base
                                                                          + ": " + cause.message()),
                                                             claim -> claim.fold(() -> passOver(passedOver,
                                                                                                Busy.CLAIMED,
                                                                                                base),
                                                                                 held -> probedFree(block,
                                                                                                    base,
                                                                                                    held,
                                                                                                    passedOver)));
    }

    private static Option<PortSetClaim> probedFree(Block block,
                                                   int base,
                                                   PortSetClaim claim,
                                                   Map<Busy, List<Integer>> passedOver) {
        if (isFree(block, base)) {
            return Option.some(claim);
        }

        claim.close();

        return passOver(passedOver, Busy.BOUND, base);
    }

    private static Option<PortSetClaim> passOver(Map<Busy, List<Integer>> passedOver, Busy why, int base) {
        passedOver.computeIfAbsent(why, _ -> new ArrayList<>()).add(base);

        return Option.none();
    }

    /// The bases of the last scan by reason, for the message of a scan that found none.
    private static String described(Map<Busy, List<Integer>> passedOver) {
        return passedOver.entrySet()
                         .stream()
                         .map(entry -> "; " + entry.getKey().reason + ": " + entry.getValue())
                         .collect(Collectors.joining());
    }

    /// Every port a cluster on `base` binds, sorted: the probe's set in [#isFree].
    private static List<Integer> portsOf(Block block, int base) {
        var ports = new TreeSet<Integer>();

        for (int slot = 0; slot < block.slots(); slot++) {
            var quic = base + slot;

            ports.add(quic);
            ports.add(quic + SWIM_PORT_OFFSET);
            ports.add(base + block.mgmtOffset() + slot);
            ports.add(base + block.appOffset() + slot);
        }

        block.reservedOffsets().forEach(offset -> ports.add(base + offset));

        return List.copyOf(ports);
    }

    /// One port a test occupies on purpose, at `base + offset`.
    record Hold(int offset, boolean udp) {
        static Hold tcp(int offset) {
            return new Hold(offset, false);
        }

        static Hold udp(int offset) {
            return new Hold(offset, true);
        }
    }

    /// The sockets a test holds on purpose, on a block that was claimed when they were bound; closing releases the sockets, then
    /// the block's claim.
    record Held(int base, List<AutoCloseable> sockets, PortSetClaim claim) implements AutoCloseable {
        @Override
        public void close() {
            sockets.forEach(socket -> {
                try {
                    socket.close();
                } catch (Exception e) {
                    log.warn("closing a held test socket failed: {}", e.getMessage());
                }
            });
            claim.close();
        }
    }

    /// Binds `holds` on a claimed block. A test that occupies a port itself can still meet a binder that does not use the lock
    /// directory, so a bind that fails is retried on a fresh block (the failed base is added to `attempted`), a bounded number
    /// of times.
    static Held hold(Block block, Set<Integer> attempted, List<Hold> holds) {
        for (int attempt = 1; attempt <= START_ATTEMPTS; attempt++) {
            var selected = selectBudgeted(block, attempted);
            var base = selected.base();
            var opened = new ArrayList<AutoCloseable>();

            attempted.add(base);
            try {
                for (var hold : holds) {
                    var port = base + hold.offset();
                    // The wildcard address and the JDK's default options, as the tests took these ports before: it
                    // collides with the node's bind on any interface.
                    opened.add(hold.udp()
                               ? new DatagramSocket(port)
                               : new ServerSocket(port));
                }

                return new Held(base, List.copyOf(opened), selected.claim());
            } catch (IOException e) {
                new Held(base, opened, selected.claim()).close();
                log.warn("Test port hold on base {} lost a port between probe and bind (attempt {}/{}): {}",
                         base,
                         attempt,
                         START_ATTEMPTS,
                         e.getMessage());
            }
        }

        return fail("every one of " + START_ATTEMPTS + " port holds lost a port between probe and bind");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted while waiting for a free port block");
        }
    }

    /// A started cluster on a free block. `clusterAt` builds the (unstarted) cluster for a base port.
    static EmberCluster startedCluster(Block block, IntFunction<EmberCluster> clusterAt, TimeSpan startBound) {
        return startedCluster(block, clusterAt, EmberCluster::start, EmberCluster::stop, startBound);
    }

    /// The block's retry path over any cluster type: the production base choice, excluding every attempted base.
    static <C> C startedCluster(Block block,
                                IntFunction<C> clusterAt,
                                Function<C, Promise<Unit>> start,
                                Function<C, Promise<Unit>> stop,
                                TimeSpan startBound) {
        return startedCluster(clusterAt, start, stop, startBound, attempted -> freeBase(block, attempted));
    }

    /// As above, with the base choice given the bases already attempted (a seam for EmberTestPortsTest).
    static EmberCluster startedCluster(IntFunction<EmberCluster> clusterAt,
                                       TimeSpan startBound,
                                       ToIntFunction<Set<Integer>> chooseBase) {
        return startedCluster(clusterAt, EmberCluster::start, EmberCluster::stop, startBound, chooseBase);
    }

    /// The retry loop over any cluster type, so EmberTestPortsTest can inject start and stop outcomes deterministically
    /// (#1707 review round 2: a real cluster cannot be made to fail its stop on demand).
    static <C> C startedCluster(IntFunction<C> clusterAt,
                                Function<C, Promise<Unit>> start,
                                Function<C, Promise<Unit>> stop,
                                TimeSpan startBound,
                                ToIntFunction<Set<Integer>> chooseBase) {
        var lastCollision = "";
        var attempted = new HashSet<Integer>();

        for (int attempt = 1; attempt <= START_ATTEMPTS; attempt++) {
            var base = chooseBase.applyAsInt(Set.copyOf(attempted));

            attempted.add(base);
            var cluster = clusterAt.apply(base);
            var outcome = start.apply(cluster).await(startBound).fold(Cause::message, _ -> "started");

            if ("started".equals(outcome)) {
                return cluster;
            }

            var stopped = stop.apply(cluster).await(startBound).fold(Cause::message, _ -> "stopped");

            if (!"stopped".equals(stopped)) {
                // A cluster that did not stop may still hold sockets; starting another beside it proves nothing.
                return fail("cluster start on base " + base
                           + " failed (" + outcome
                           + ") and its cleanup failed too: " + stopped);
            }

            if (!isBindCollision(outcome)) {
                return fail("cluster start on base " + base + " failed: " + outcome);
            }

            lastCollision = outcome;
            log.warn("Ember test cluster on base {} lost a port between probe and bind (attempt {}/{}); retrying on a "
                    + "fresh block: {}",
                     base,
                     attempt,
                     START_ATTEMPTS,
                     outcome);
        }

        return fail("every one of " + START_ATTEMPTS
                   + " cluster starts lost a port between probe and bind; last: " + lastCollision);
    }

    static boolean isBindCollision(String startFailure) {
        return BindProbe.isBindCollision(startFailure);
    }

    static boolean isFree(Block block, int base) {
        for (int slot = 0; slot < block.slots(); slot++) {
            if (!slotFree(block, base, slot)) {
                return false;
            }
        }

        return block.reservedOffsets()
                    .stream()
                    .allMatch(offset -> tcpFree(base + offset) && udpFree(base + offset));
    }

    /// One node's ports in the block: QUIC (TCP and UDP), SWIM UDP, management and app HTTP.
    static boolean slotFree(Block block, int base, int slot) {
        var quic = base + slot;

        return tcpFree(quic)
               && udpFree(quic)
               && udpFree(quic + SWIM_PORT_OFFSET)
               && tcpFree(base + block.mgmtOffset() + slot)
               && tcpFree(base + block.appOffset() + slot);
    }

    private static boolean tcpFree(int port) {
        return BindProbe.tcpFree(port);
    }

    private static boolean udpFree(int port) {
        return BindProbe.udpFree(port);
    }
}
