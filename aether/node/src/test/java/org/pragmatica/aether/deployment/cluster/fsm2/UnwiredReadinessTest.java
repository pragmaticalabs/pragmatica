// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.SlFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/// #3870 round 2. The invariant (CTO ruling r2): an UNWIRED view is not an EMPTY view. `placement-audience-empty` is raised iff the
/// audience, read from WIRED views, is empty; it is never raised while a view it reads is unwired; no sample-timing condition.
///
/// The readiness view reaches the FSM as `Option<Set<NodeId>>` (`Seams.ready`), `none` while it has observed nothing. The encoding of the
/// two states is in `readyUnwired` and `readyWired` only.
///
/// Which production order a case reproduces (`SeamPoller.deliverIfChanged`: a sample reaches the FSM only when it differs from the last
/// delivered one; a Dormant FSM drops it; the Rebuild snapshot is `SeamPoller.sample()` and does not update that record):
/// - no sample after a Rebuild: the seams did not change between the poller's last delivery and the Rebuild;
/// - a sample after a Rebuild with the readiness view still unwired: some other view changed first.
class UnwiredReadinessTest {
    private static final String OPEN = "placement-audience-empty";
    private static final NodeId W1 = node("worker-1");
    private static final NodeId W2 = node("worker-2");
    private static final NodeId W3 = node("worker-3");
    private static final Set<NodeId> CORES = Set.of(CORE_1, CORE_2, CORE_3);

    /// What the view is while it has observed nothing.
    private static MbWorld readyUnwired(MbWorld world) {
        return world.seams(seams -> seams.withReady(Option.none()));
    }

    /// A view that exists and holds `ready`.
    private static MbWorld readyWired(MbWorld world, Set<NodeId> ready) {
        return world.seams(seams -> seams.withReady(Option.some(ready)));
    }

    private static MbWorld coreOnly() {
        return MbWorld.worldWithFloor(3, CORE_1, CORE_2, CORE_3)
                      .target(ORDERS, 1, "CORE_ONLY");
    }

    private static MbWorld workersOnlyActiveCommunity() {
        var w = MbWorld.worldWithFloor(3, CORE_1, CORE_2, CORE_3)
                       .target(ORDERS, 1, "WORKERS_ONLY")
                       .community("east-w-0", 3, CommunityState.ACTIVE)
                       .seams(seams -> seams.withLocalAlive(Option.some(Set.of(W1, W2, W3))));

        w.directive(W1, worker("east-w-0")).directive(W2, worker("east-w-0")).directive(W3, worker("east-w-0"));
        w.h.seedQuietly(new GovernorAnnouncementKey("east-w-0"), roster(W1, false, W1, W2, W3));

        return w;
    }

    // -- failure input 2: a genuinely empty audience after a Rebuild, no sample follows (ProbeV3872aSilenceTest, both methods) --------------

    /// Red when: the empty audience read from a WIRED view is not told by 60 s of ticks after a Rebuild that no seam sample follows.
    @Test
    void genuineEmptyAudience_noSampleAfterRebuild_isToldByTheTicks() {
        var w = readyWired(coreOnly(), Set.of()).activate();

        w.h.advance(60_000L);
        assertThat(w.h.warns(OPEN)).as("60 s of passes after a Rebuild with no seam change").hasSize(1);
    }

    /// Red when: explicit Reconcile passes after such a Rebuild do not tell it.
    @Test
    void genuineEmptyAudience_noSampleAfterRebuild_explicitPasses() {
        var w = readyWired(coreOnly(), Set.of()).activate();

        w.h.deliver(new ClusterInput.Reconcile());
        w.h.deliver(new ClusterInput.Reconcile());
        w.h.advanceBySeconds(30);
        assertThat(w.h.warns(OPEN)).as("explicit passes after a Rebuild with no seam change").hasSize(1);
    }

    // -- failure input 3: a leader change or an Activate/Deactivate flap with unchanged seams over a genuinely empty audience -------------------

    /// Red when: a leader change away and back leaves a genuinely empty audience untold. The view empties while the FSM is Dormant (the poller
    /// delivers that sample, the Dormant FSM drops it: ClusterFsm.java:82, and the poller never re-delivers it), so the new Rebuild snapshot
    /// is the only reading and no sample follows.
    @Test
    void leaderChange_viewEmptiesWhileDormant_isToldByTheTicks() {
        var w = coreOnly().activate();

        becomeEmptyWhileDormant(w);
        w.activate();
        w.h.advance(60_000L);
        assertThat(w.h.warns(OPEN)).as("the Rebuild after a leader change is a reading of the audience").hasSize(1);
    }

    private static void becomeEmptyWhileDormant(MbWorld w) {
        w.h.deliver(new ClusterInput.Deactivate());
        readyWired(w, Set.of());
        w.h.deliver(new ClusterInput.SeamsRefreshed(w.h.seams));
    }

    /// Red when: an Activate/Deactivate flap with unchanged seams over a genuinely empty audience leaves it untold.
    @Test
    void activateDeactivateFlap_unchangedSeams_genuineEmptyAudience_isToldByTheTicks() {
        var w = readyWired(coreOnly(), Set.of()).activate();

        w.h.deliver(new ClusterInput.Deactivate());
        w.activate();
        w.h.advance(60_000L);
        assertThat(w.h.warns(OPEN)).as("a flap with unchanged seams").hasSize(1);
    }

    // -- readers: each one that reads an unwired readiness view as empty ----------------------------------------------------------------

    /// Reader `Placement.cores` (Placement.java:335), CORE_ONLY. Red when: a sample that arrives while the readiness view is still unwired
    /// (another view changed first) tells an empty audience: an unwired view is not an empty one.
    @Test
    void readerCores_sampleWhileReadyUnwired_raisesNothing() {
        var w = readyUnwired(coreOnly()).activate();

        w.refreshSeams(seams -> seams.withCoreView(Option.some(CORES)));
        w.h.advance(60_000L);
        assertThat(w.h.warns(OPEN)).as("the audience is read from an unwired view").isEmpty();
    }

    /// Reader `Placement.mainWorkers` (Placement.java:348), WORKERS_ONLY over an ACTIVE community. Red when: the same sample tells an empty
    /// worker audience while the view is unwired.
    @Test
    void readerMainWorkers_sampleWhileReadyUnwired_raisesNothing() {
        var w = readyUnwired(workersOnlyActiveCommunity()).activate();

        w.refreshSeams(seams -> seams.withCoreView(Option.some(CORES)));
        w.h.advance(60_000L);
        assertThat(w.h.warns(OPEN)).as("the worker audience is read from an unwired view").isEmpty();
    }

    /// Reader `Lifecycle.onSeams` comparison (`!before.ready().equals(seams.ready())`). Red when: the view going from `none` (unwired) to
    /// `some(empty)` (wired, empty) is not a change that requests a pass, so a genuinely empty audience waits for a tick instead of being told
    /// on the pass its own sample requests. Sample 1 changes only `coreView`: the audience reads an unwired view and stays silent. Sample 2
    /// changes only `ready`, from `none` to `some(empty)`: with the comparison dropped from `onSeams` no other input differs, so no pass runs.
    @Test
    void readerOnSeams_unwiredBecomesWiredEmpty_isToldOnThePassThatSampleRequests() {
        var w = readyUnwired(coreOnly()).activate();

        w.refreshSeams(seams -> seams.withCoreView(Option.some(CORES)));
        assertThat(w.h.warns(OPEN)).as("sample 1: the view is unwired").isEmpty();
        w.refreshSeams(seams -> seams.withReady(Option.some(Set.of())));
        assertThat(w.h.warns(OPEN)).as("sample 2: the view exists and is empty, told without waiting for a tick").hasSize(1);
    }

    /// Red when: `Placement.cores` lists a counted core while the view is unwired (`none`), so the target places on a view that has observed
    /// nothing (#3870 mutant p4: `none` lists everyone). The silent-wait tests above pass either way, because a placing audience raises nothing.
    @Test
    void readerCores_readyUnwired_placesNothing_untilTheViewExists() {
        var w = readyUnwired(coreOnly()).activate();

        w.h.advance(60_000L);
        assertThat(hosts(w.h, ORDERS)).as("an unwired view lists nobody").isEmpty();
        w.refreshSeams(seams -> seams.withReady(Option.some(CORES)));
        w.h.advance(60_000L);
        assertThat(hosts(w.h, ORDERS)).as("the view exists and lists the cores").hasSize(1);
    }

    /// Red when: `Placement.mainWorkers` lists a worker while the view is unwired (#3870 mutant p7: the workers' filter ignores `ready`).
    @Test
    void readerMainWorkers_readyUnwired_placesNothing_untilTheViewExists() {
        var w = readyUnwired(workersOnlyActiveCommunity()).activate();

        w.h.advance(60_000L);
        assertThat(hosts(w.h, ORDERS)).as("an unwired view lists nobody").isEmpty();
        w.refreshSeams(seams -> seams.withReady(Option.some(Set.of(W1, W2, W3))));
        w.h.advance(60_000L);
        assertThat(hosts(w.h, ORDERS)).as("the view exists and lists the workers").hasSize(1);
    }

    /// Red when: `Seams.UNWIRED` carries an empty readiness view instead of `none` (#3870 mutant s2): every FSM that has not been handed
    /// a view would read an empty audience.
    @Test
    void unwiredSeams_readyIsNone() {
        assertThat(Seams.UNWIRED.ready()).isEqualTo(Option.none());
    }
}
