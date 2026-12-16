// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.pragmatica.aether.node.assembly.PinProbes.headAccepted;
import static org.pragmatica.aether.node.assembly.PinProbes.leaderPingsTo;
import static org.assertj.core.api.Assertions.assertThat;

/// #3980 D1 round 3b, I3': the term a projection carries is the term read BEFORE its ledger read (E2), and the shipping gate ships pins only while the
/// term they carry is the term of the leadership the node holds NOW (E3).
/// Enforcers: `DrainLedgerWriter.projectAll` (reads `rederiving.leadershipTerm()` before `projection()`) and `Rederiving.leadershipTerm`, which is
/// the one term source of both the stamp and the gate (`DrainCommandRegistry.currentTerm`, bound in the writer's constructor).
class ProjectionTermTest {
    /// Blocks the slow thread at each membership read (`projection()` reads the ledger first, then membership).
    static final class Pausing implements Supplier<Option<MembershipFsm>> {
        private final MembershipFsm fsm;
        volatile Thread target;
        final Semaphore arrived = new Semaphore(0);
        final Semaphore release = new Semaphore(0);

        Pausing(MembershipFsm fsm) {
            this.fsm = fsm;
        }

        @Override
        public Option<MembershipFsm> get() {
            if (Thread.currentThread() == target) {
                arrived.release();
                try {
                    release.tryAcquire(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return Option.some(fsm);
        }
    }

    /// E2: a projectAll whose ledger read predates a tenure change carries the OLD term, so a ping in the new tenure does not carry the old head (before
    /// the fix it was stamped with the NEW tenure and shipped the ENDed head A until the verify loop rewrote it).
    @Test
    void projectionWhoseReadPredatesATenureChange_carriesTheOldTerm_andIsNotShippedInTheNewTenure() throws Exception {
        var h = headAccepted();
        var pausing = new Pausing(h.fsm);
        var s = PinProbes.successor(h, h.tokens, pausing, () -> 0L);
        var first = s.writer().beginTenure();

        s.writer().rederiveGone(first, Map::of);
        assertThat(s.registry().drainTargets()).as("instrument: tenure 1 pins the head A").containsExactly(A);
        var slow = new Thread(() -> s.writer().clearPriorLives(C, 1L));

        pausing.target = slow;
        slow.start();
        assertThat(pausing.arrived.tryAcquire(10, TimeUnit.SECONDS)).as("instrument: slow projection read the ledger (head A) and paused").isTrue();
        // Another leader ends A; this node loses and regains leadership; its activation projects the head B in tenure 2.
        assertThat(h.writer().end(A, EndKind.DEPARTED).await(BOUND).isSuccess()).as("instrument: A ended").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: B is the head").isEqualTo(List.of(B));
        s.writer().cancelRederive();
        var second = s.writer().beginTenure();

        s.writer().rederiveGone(second, Map::of);
        assertThat(s.registry().drainTargets()).as("instrument: tenure 2's activation pins B").containsExactly(B);
        pausing.release.release();
        assertThat(pausing.arrived.tryAcquire(10, TimeUnit.SECONDS)).as("instrument: slow wrote its projection and paused in its verify read").isTrue();
        var pings = leaderPingsTo(h, s.registry(), B, false);

        pausing.target = null;
        pausing.release.release(100);
        slow.join(10_000);
        assertThat(s.registry().drainTargets()).as("control: the verify loop ends on the head B").containsExactly(B);
        assertThat(pings).as("instrument: viewless pings").isNotEmpty();
        assertThat(pings).as("a ping in tenure 2 never carries the ended head A the old projection wrote").allMatch(p -> !p.drainNodes().containsKey(A));
        assertThat(pings).as("the old projection carries the old term, so nothing is shipped until the verify loop restamps").allMatch(p -> p.drainNodes().isEmpty());
        assertThat(leaderPingsTo(h, s.registry(), B, false).getFirst().drainNodes().keySet()).as("after the verify loop, tenure 2's head B ships").isEqualTo(Set.of(B));
    }

    /// E3: this node loses and regains leadership before the queued deactivate runs. `isLeader` is true again and tenure 1 is still the current tenure, but
    /// the leadership is not the one tenure 1 began under, so tenure 1's pins are not shipped; the new activation's projection is.
    @Test
    void loseAndRegainBeforeTheQueuedDeactivate_doesNotShipTheOldTenuresPins() {
        var h = headAccepted();
        var leadership = new AtomicLong(1L);
        var s = PinProbes.successor(h, h.tokens, h.membership(), leadership::get);
        var first = s.writer().beginTenure();

        s.writer().rederiveGone(first, Map::of);
        var before = leaderPingsTo(h, s.registry(), A, false);

        assertThat(before).as("instrument: viewless pings").isNotEmpty();
        assertThat(before.getFirst().drainNodes().keySet()).as("positive control: tenure 1's pins ship while its leadership holds").isEqualTo(Set.of(A));
        // lose and regain: the leader manager's leadership generation moves at once; the deactivate/activate pair is still queued.
        leadership.addAndGet(2L);
        var inTheWindow = leaderPingsTo(h, s.registry(), A, false);

        assertThat(inTheWindow).as("instrument: viewless pings in the window").isNotEmpty();
        assertThat(inTheWindow).as("tenure 1's pins are not shipped under the regained leadership").allMatch(p -> p.drainNodes().isEmpty());
        // the queued reactions run: deactivate then activate under the regained leadership.
        s.writer().cancelRederive();
        var second = s.writer().beginTenure();

        s.writer().rederiveGone(second, Map::of);
        var after = leaderPingsTo(h, s.registry(), A, false);

        assertThat(after).as("instrument: viewless pings after the activation").isNotEmpty();
        assertThat(after.getFirst().drainNodes().keySet()).as("the activation's own projection ships").isEqualTo(Set.of(A));
    }
}
