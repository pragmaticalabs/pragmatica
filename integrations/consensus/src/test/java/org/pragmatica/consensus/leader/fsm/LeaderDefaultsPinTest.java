/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.leader.fsm.PinNode.ALL;
import static org.pragmatica.consensus.leader.fsm.PinNode.OUTSIDER;
import static org.pragmatica.consensus.leader.fsm.PinNode.SELF;
import static org.assertj.core.api.Assertions.assertThat;

/// #3855 edit round: the defaults the production wiring falls back to (`LeaderManager`'s short factories, which the
/// local-election mode of `RabiaNode` uses, and `LeaderElectionFsm`'s own builder) and the places that read them. The tests
/// elsewhere inject their own values, so a default that drifted would pass every one of them; each value is pinned here, and
/// the builder is asked what it handed the context (the wiring keeps the context private: read through its field).
class LeaderDefaultsPinTest {
    /// A node without a consensus engine is never "ready" and has no committed leader, its term is 0, and a leader ping is
    /// always fresh (no lease signal wired means no lease trip).
    @Test
    void supplierDefaults_areTheLeaseNeutralLocalOnes() {
        assertThat(LeaderElectionDefaults.DEFAULT_CONSENSUS_READY_SUPPLIER.get()).as("consensus is not ready by default").isFalse();
        assertThat(LeaderElectionDefaults.DEFAULT_CURRENT_LEADER_FROM_KV_SUPPLIER.get()).as("no committed leader by default").isEqualTo(Option.none());
        assertThat(LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER.get()).as("the term is 0 by default").isZero();
        assertThat(LeaderElectionDefaults.DEFAULT_LEADER_PING_FRESH_FN.test(OUTSIDER)).as("a ping is fresh by default: no lease trip").isTrue();
    }

    @Test
    void timingDefaults_areTheDocumentedOnes() {
        assertThat(LeaderElectionDefaults.DEFAULT_MIN_PROPOSAL_TIMEOUT).as("floor of the proposal timeout")
                  .isEqualTo(TimeSpan.timeSpan(10).seconds());
        assertThat(LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD).as("stuck-election threshold").isEqualTo(10);
        assertThat(LeaderElectionDefaults.DEFAULT_LEADER_LEASE_WARMUP).as("lease warm-up of a fresh tenure")
                  .isEqualTo(TimeSpan.timeSpan(15).seconds());
    }

    /// The proposal timeout is three retry delays but never below the floor: the maximum of the two.
    @Test
    void proposalTimeout_isTheLargerOfThreeRetryDelaysAndTheFloor() {
        assertThat(LeaderElectionContext.proposalTimeoutFor(TimeSpan.timeSpan(50).millis())).as("a short retry delay: the floor")
                  .isEqualTo(LeaderElectionDefaults.DEFAULT_MIN_PROPOSAL_TIMEOUT);
        assertThat(LeaderElectionContext.proposalTimeoutFor(TimeSpan.timeSpan(60).seconds())).as("a long retry delay: three of them")
                  .isEqualTo(TimeSpan.timeSpan(180).seconds());
    }

    /// The builder hands the context the default stuck threshold, jitter source, ping predicate and lease warm-up.
    @Test
    void builder_handsTheContextTheDefaults() throws ReflectiveOperationException {
        var wiring = LeaderElectionFsm.leaderElectionFsm(SELF,
                                                         Option.none(),
                                                         ALL,
                                                         MessageRouter.mutable(),
                                                         PinNode.LONG,
                                                         PinNode.LONG,
                                                         PinNode.LONG);
        var field = LeaderWiring.class.getDeclaredField("ctx");

        field.setAccessible(true);
        var ctx = (LeaderElectionContext) field.get(wiring);

        assertThat(ctx.stuckElectionThreshold()).as("stuck threshold").isEqualTo(LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD);
        assertThat(ctx.jitterSource()).as("jitter source").isSameAs(LeaderElectionDefaults.DEFAULT_JITTER_SOURCE);
        assertThat(ctx.leaderPingFreshFn()).as("ping predicate").isSameAs(LeaderElectionDefaults.DEFAULT_LEADER_PING_FRESH_FN);
        assertThat(ctx.leaderLeaseWarmup()).as("lease warm-up").isEqualTo(LeaderElectionDefaults.DEFAULT_LEADER_LEASE_WARMUP);
    }
}
