// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.worker.health;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.aether.worker.governor.GovernorAuthority;
import org.pragmatica.aether.worker.governor.GovernorAuthorityMessage;
import org.pragmatica.cluster.metrics.MetricObservation;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import static org.assertj.core.api.Assertions.assertThat;

class GovernorRecoveryTest {
    @Test void asymmetricCoreUplinkLoss_replacesLiveIncumbentOnlyAfterExpiryAndDirectProof() {
        var core = new NodeId("core");
        var old = new NodeId("old");
        var next = new NodeId("next");
        var directory = CommunityMemberDirectory.communityMemberDirectory();
        directory.put(old, ActivationDirectiveValue.worker("c", ""));
        directory.put(next, ActivationDirectiveValue.worker("c", ""));
        var authority = new AtomicReference<>(GovernorAnnouncementValue.governorAnnouncementValue(old, List.of(old, next), "old:9"));
        var clock = new AtomicLong(1);
        var grace = TimeSpan.timeSpan(1).seconds();
        var reports = CommunityHealthIndex.communityHealthIndex(core, _ -> Option.some(authority.get()), directory::assignment, clock::get, grace, 100);
        var candidates = GovernorCandidateHealth.governorCandidateHealth(directory::assignment, clock::get, grace, 2);
        var probes = new ArrayList<NodeId>();
        var granted = new ArrayList<NodeId>();
        var grants = new GovernorAuthority() {
            public Promise<GovernorAuthorityMessage.Response> handle(GovernorAuthorityMessage.Request request) { return Promise.success(new GovernorAuthorityMessage.Response(core, "c", 1, Option.some(authority.get()))); }
            public Promise<Option<GovernorAnnouncementValue>> reconcile(String community, NodeId candidate, long expectedTerm, String address) {
                assertThat(expectedTerm).isEqualTo(authority.get().communityTerm());
                granted.add(candidate);
                return Promise.success(Option.some(authority.get()));
            }
        };
        var leader = new java.util.concurrent.atomic.AtomicBoolean(false);
        var recovery = GovernorRecovery.governorRecovery(directory, reports, candidates, _ -> Option.some(authority.get()), grants,
            leader::get, _ -> Option.some("host:9"), probes::add, clock::get, grace, TimeSpan.timeSpan(100).millis());
        recovery.poll();
        clock.addAndGet(grace.nanos() * 10);
        recovery.poll();
        assertThat(probes).isEmpty();
        assertThat(granted).isEmpty();
        // Becoming leader after a long follower tenure starts a fresh bounded no-history grace.
        leader.set(true);
        assertThat(candidates.request(old, "c")).isTrue();
        assertThat(candidates.recordPong(old, "READY", new MetricObservation(1, 1, System.currentTimeMillis(), Map.of()))).isTrue();
        recovery.poll();
        assertThat(probes).isEmpty();
        clock.addAndGet(grace.nanos() - 1);
        recovery.poll();
        assertThat(probes).isEmpty();
        clock.incrementAndGet();
        assertThat(candidates.request(old, "c")).isTrue();
        assertThat(candidates.recordPong(old, "READY", new MetricObservation(1, 2, System.currentTimeMillis(), Map.of()))).isTrue();
        assertThat(candidates.isEligible(old)).isTrue();
        recovery.poll();
        assertThat(probes).containsExactly(next);
        assertThat(granted).isEmpty();
        assertThat(candidates.recordPong(next, "READY", new MetricObservation(1, 1, System.currentTimeMillis(), Map.of()))).isTrue();
        recovery.poll();
        assertThat(granted).containsExactly(next);
        assertThat(directory.members("c")).containsExactlyInAnyOrder(old, next);
    }

    private static final NodeId CORE = new NodeId("core");
    private static final NodeId OLD = new NodeId("old");
    private static final NodeId NEXT = new NodeId("next");
    private static final TimeSpan WINDOW = TimeSpan.timeSpan(20).seconds();
    private static final TimeSpan TICK = TimeSpan.timeSpan(1).seconds();

    /// One community whose committed governor is OLD, with the report path, the candidate proofs and the clock in the
    /// test's hands. `second(...)` is one ping interval in production order: challenge, report, recovery poll.
    private static final class Rig {
        private final AtomicLong clock = new AtomicLong(1);
        private final AtomicBoolean leader = new AtomicBoolean(true);
        private final CommunityMemberDirectory directory = CommunityMemberDirectory.communityMemberDirectory();
        private final GovernorAnnouncementValue authority = GovernorAnnouncementValue.governorAnnouncementValue(OLD, List.of(OLD, NEXT), "old:9");
        private final CommunityHealthIndex reports = CommunityHealthIndex.communityHealthIndex(CORE, _ -> Option.some(authority), directory::assignment, clock::get, WINDOW, 100);
        private final GovernorCandidateHealth candidates = GovernorCandidateHealth.governorCandidateHealth(directory::assignment, clock::get, WINDOW, 2);
        private final List<NodeId> probes = new ArrayList<>();
        private final List<NodeId> granted = new ArrayList<>();
        private final GovernorRecovery recovery;

        private Rig() {
            directory.put(OLD, ActivationDirectiveValue.worker("c", ""));
            directory.put(NEXT, ActivationDirectiveValue.worker("c", ""));
            var grants = new GovernorAuthority() {
                public Promise<GovernorAuthorityMessage.Response> handle(GovernorAuthorityMessage.Request request) { return Promise.success(new GovernorAuthorityMessage.Response(CORE, "c", 1, Option.none())); }
                public Promise<Option<GovernorAnnouncementValue>> reconcile(String community, NodeId candidate, long expectedTerm, String address) {
                    granted.add(candidate);
                    return Promise.success(Option.some(authority));
                }
            };
            recovery = GovernorRecovery.governorRecovery(directory, reports, candidates, _ -> Option.some(authority), grants,
                leader::get, _ -> Option.some("host:9"), probes::add, clock::get, WINDOW, TICK);
        }

        private void second(boolean incumbentReady) {
            clock.addAndGet(TICK.nanos());
            var request = reports.request("c").unwrap();
            var self = new CommunityHealthMessage.MemberHealth(OLD, 1, true, incumbentReady, TimeSpan.timeSpan(0).nanos());
            assertThat(reports.accept(OLD, new CommunityHealthMessage.Report(OLD, "c", request.governorTerm(), request.incarnation(), request.sequence(), List.of(self)))).isTrue();
            recovery.poll();
        }
    }

    /// #4408: the request path keeps every rostered incumbent, so recovery is the only way out for a governor that is
    /// alive and answers each challenge but stays not READY. Its reports prove the path, not the governor.
    @Test void incumbentAliveAndReportingButNotReady_isReplacedAfterTheWindow() {
        var rig = new Rig();
        rig.second(true);
        for (int second = 1; second < 20; second++) {
            rig.second(false);
        }
        assertThat(rig.reports.isReachable(OLD)).isTrue();
        assertThat(rig.probes).as("19 s after the last READY report").isEmpty();

        rig.second(false);
        assertThat(rig.probes).as("the window ends 20 s after the last READY report").containsExactly(NEXT);
        assertThat(rig.candidates.recordPong(NEXT, "READY", new MetricObservation(1, 1, System.currentTimeMillis(), Map.of()))).isTrue();
        rig.second(false);
        assertThat(rig.granted).containsExactly(NEXT);
    }

    /// A governor that is not READY for less than the window keeps its place, however often that happens.
    @Test void incumbentReadyAgainInsideTheWindow_startsTheWindowAnew() {
        var rig = new Rig();
        for (int second = 1; second <= 100; second++) {
            rig.second(second % 19 == 0);
        }
        assertThat(rig.probes).isEmpty();
        assertThat(rig.granted).isEmpty();
    }

    /// A leader's window counts only its own tenure: what it saw missing before losing the leadership is forgotten.
    @Test void leadershipLostAndRegained_startsTheWindowAnew() {
        var rig = new Rig();
        rig.recovery.poll();
        rig.clock.addAndGet(WINDOW.nanos() - 1);
        rig.recovery.poll();
        rig.leader.set(false);
        rig.recovery.poll();
        rig.leader.set(true);
        rig.recovery.poll();
        rig.clock.addAndGet(WINDOW.nanos() - 1);
        rig.recovery.poll();
        assertThat(rig.probes).isEmpty();
        rig.clock.incrementAndGet();
        rig.recovery.poll();
        assertThat(rig.probes).containsExactly(NEXT);
    }
}
