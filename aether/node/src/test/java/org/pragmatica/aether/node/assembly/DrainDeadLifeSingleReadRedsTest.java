// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.NodeId.nodeId;
import static org.assertj.core.api.Assertions.assertThat;

/// #3413 G45 lane A, M3: the terminal life of a Dead member comes from ONE Dead state object, never from two snapshots. `DrainRoster#deadLifeOf`
/// reads the member's state, then its incarnation, as two separate full-map snapshots of the membership state machine; a rejoin between them returns
/// the LIVE life of the rejoined member, and the reconciler would commit a Gone of a life that has not ended (the new life's entry ends, and every
/// ACCEPT of it is `TargetGone` for good: `deadLives` never drops).
///
/// A deterministic interleaving is impossible here: `MembershipFsm` is a final class with no hook between the two reads, and the roster's only seam is
/// the supplier of the machine, called once per read. So the red drives two real threads over the real machine and roster: a rejoiner cycles the
/// member through death and rejoin (life n dies, life n+1 rejoins, ...), recording each life BEFORE its death is delivered; a reader asks the roster
/// for the dead life in a loop. A returned life that was never recorded as dying is the live life of a rejoin between the two reads. There is no false
/// positive: a Dead state of life n exists only after n was recorded, and the record only grows. A miss is possible (the reader checks after the
/// rejoiner recorded), so a pass of the red is not proof of the fix alone; it is the evidence that no interleaving was caught in the window. The
/// control holds the instrument's other half (a true dead life is accepted).
class DrainDeadLifeSingleReadRedsTest {
    private static final NodeId TARGET = nodeId("node-d").unwrap();
    private static final long TOKEN = 7L;
    private static final Duration WINDOW = Duration.ofSeconds(8);
    private static final long PARK_NANOS = 20_000L;

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();

    /// M3 red: under a rejoin cycle the roster returns a life no death was ever recorded for. The failure names the life and how many reads were made.
    @Test
    void m3_aRejoinBetweenTheStateReadAndTheLifeRead_neverYieldsTheLiveLife() {
        h.admitted(TARGET, TOKEN);
        var roster = h.roster();
        var died = ConcurrentHashMap.<Long>newKeySet();
        var stop = new AtomicBoolean(false);
        var reads = new AtomicLong();
        var violation = new AtomicReference<String>("");
        var rejoiner = Thread.ofPlatform().name("m3-rejoiner").start(() -> cycle(died, stop));
        var deadline = System.nanoTime() + WINDOW.toNanos();

        while (violation.get().isEmpty() && System.nanoTime() < deadline) {
            roster.deadLifeOf(TARGET).onPresent(life -> check(life, died, violation));
            reads.incrementAndGet();
        }
        stop.set(true);
        join(rejoiner);

        assertThat(violation.get()).as("G45 M3: DrainRoster#deadLifeOf returned a life no death was recorded for, after " + reads.get()
                                       + " reads while the member cycled through " + died.size()
                                       + " deaths; the state and the life are read in two snapshots")
                  .isEmpty();
    }

    /// Control: the same reader and the same record with NO rejoin: the member is Dead at life 1, and every read answers exactly that life. The
    /// instrument accepts a true dead life, so a red above is the interleaving and not the check.
    @Test
    void m3_control_noRejoin_everyReadIsTheDeadLife() {
        h.admitted(TARGET, TOKEN);
        h.fsm.onSwimDeparted(TARGET, 1L);
        var roster = h.roster();
        var died = ConcurrentHashMap.<Long>newKeySet();
        var violation = new AtomicReference<String>("");

        died.add(1L);
        for (var i = 0; i < 200_000; i++) {
            roster.deadLifeOf(TARGET).onPresent(life -> check(life, died, violation));
        }

        assertThat(violation.get()).as("control: a read of the one dead life 1").isEmpty();
        assertThat(roster.deadLifeOf(TARGET).or(-1L)).as("control: the dead life").isEqualTo(1L);
    }

    /// G45.2 L red (kills the mutant that reads `MembershipFsm#deadLives` from two snapshots, m4): the activation feeds every Dead member's life, and
    /// each must come from the member's ONE Dead state object. A read that takes the Dead members from one snapshot and their lives from a second
    /// returns, under a rejoin between the two, the LIVE life of a member that is no longer Dead. Same instrument as M3 (two real threads over the real
    /// machine, a life recorded before its death is delivered), read through the roster's `deadLives` the feed uses; a miss is possible, so a pass is
    /// the evidence that no interleaving was caught in the window.
    @Test
    void l_aRejoinDuringTheReadOfTheDeadLives_neverYieldsTheLiveLife() {
        h.admitted(TARGET, TOKEN);
        var roster = h.roster();
        var died = ConcurrentHashMap.<Long>newKeySet();
        var stop = new AtomicBoolean(false);
        var reads = new AtomicLong();
        var violation = new AtomicReference<String>("");
        var rejoiner = Thread.ofPlatform().name("l-rejoiner").start(() -> cycle(died, stop));
        var deadline = System.nanoTime() + WINDOW.toNanos();

        while (violation.get().isEmpty() && System.nanoTime() < deadline) {
            roster.deadLives().values().forEach(life -> check(life, died, violation));
            reads.incrementAndGet();
        }
        stop.set(true);
        join(rejoiner);

        assertThat(violation.get()).as("G45.2 L: DrainRoster#deadLives returned a life no death was recorded for, after " + reads.get()
                                       + " reads while the member cycled through " + died.size()
                                       + " deaths; the dead members and their lives were read from two snapshots")
                  .isEmpty();
    }

    /// Control L: the same reader and record with NO rejoin: the member is Dead at life 1 and every read answers exactly that life, so a red above is
    /// the interleaving and not the check.
    @Test
    void l_control_noRejoin_theDeadLivesAreTheOneDeadLife() {
        h.admitted(TARGET, TOKEN);
        h.fsm.onSwimDeparted(TARGET, 1L);
        var roster = h.roster();
        var died = ConcurrentHashMap.<Long>newKeySet();
        var violation = new AtomicReference<String>("");

        died.add(1L);
        for (var i = 0; i < 200_000; i++) {
            roster.deadLives().values().forEach(life -> check(life, died, violation));
        }

        assertThat(violation.get()).as("control L: a read of the one dead life 1").isEmpty();
        assertThat(roster.deadLives()).as("control L: the dead lives").containsExactly(Map.entry(TARGET, 1L));
    }

    private void cycle(Set<Long> died, AtomicBoolean stop) {
        var life = 1L;

        while (!stop.get()) {
            died.add(life);
            h.fsm.onSwimDeparted(TARGET, life);
            LockSupport.parkNanos(PARK_NANOS);
            life++;
            h.fsm.onSwimHealthy(TARGET, life);
            LockSupport.parkNanos(PARK_NANOS);
        }
    }

    private static void check(long life, Set<Long> died, AtomicReference<String> violation) {
        if (!died.contains(life)) {
            violation.compareAndSet("", "life " + life + " is not a life that died (recorded deaths: " + died.size() + ")");
        }
    }

    private static void join(Thread thread) {
        try {
            thread.join(Duration.ofSeconds(5));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
