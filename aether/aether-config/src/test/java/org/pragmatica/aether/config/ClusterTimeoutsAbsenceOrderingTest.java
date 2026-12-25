// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// The #590 ordering invariant, pinned both as a predicate and through the validator that reports it.
///
/// `core_absence` is when a worker stops serving because it has lost the core; `community_absence` is
/// when the core stops counting that worker and re-places its slices. If the second fired first, the
/// core would hand a community's work to other nodes while the original ones were still running it —
/// two live writers on one slice set, the exact failure the mechanism exists to prevent. The gap
/// between them is the hand-off margin.
class ClusterTimeoutsAbsenceOrderingTest {

    @Test
    void absenceWindowsOrdered_defaults_fenceStrictlyBeforeTheCoreReplaces() {
        var defaults = ClusterTimeouts.clusterTimeouts();

        assertTrue(defaults.absenceWindowsOrdered(),
                   "core_absence (%s) must be strictly less than community_absence (%s)".formatted(defaults.coreAbsence(),
                                                                                                    defaults.communityAbsence()));
    }

    /// Both windows are multiples of the ping cadence — a threshold below the interval at which the
    /// evidence arrives would fence on a single missed ping.
    @Test
    void clusterTimeouts_defaults_bothWindowsExceedThePingInterval() {
        var defaults = ClusterTimeouts.clusterTimeouts();

        assertTrue(defaults.coreAbsence().nanos() > defaults.pingInterval().nanos());
        assertTrue(defaults.communityAbsence().nanos() > defaults.pingInterval().nanos());
    }

    /// #1996: the longest a request frame may wait in a peer's offline buffer is a cluster timeout, 30s by default, and an
    /// operator's value reaches the transport through the loader rather than being silently ignored.
    @Test
    void offlineBufferCap_defaultsToThirtySeconds_andIsReadFromToml() {
        assertThat(ClusterTimeouts.clusterTimeouts().offlineBufferCap()).isEqualTo(timeSpan(30).seconds());

        ConfigLoader.loadFromString("""
                                    [cluster]
                                    environment = "docker"

                                    [timeouts.cluster]
                                    offline_buffer_cap = "7s"
                                    """)
                    .onFailure(cause -> Assertions.fail(cause.message()))
                    .onSuccess(config -> assertThat(config.timeouts().cluster().offlineBufferCap()).isEqualTo(timeSpan(7).seconds()));
    }

    /// The floor is wired, not merely declared: a cap under it comes back as a validation failure naming the key, and the
    /// floor itself and the default pass (so a validator rejecting everything would not satisfy the first test).
    @Test
    void validate_offlineBufferCapBelowTheFloor_failsNamingTheKey() {
        ConfigValidator.validate(configWith(withCap(timeSpan(4).seconds())))
                       .onSuccessRun(Assertions::fail)
                       .onFailure(cause -> assertThat(cause.message()).contains("timeouts.cluster.offline_buffer_cap"));
        ConfigValidator.validate(configWith(withCap(timeSpan(0).seconds())))
                       .onSuccessRun(Assertions::fail);
    }

    @Test
    void validate_offlineBufferCapAtTheFloor_succeeds() {
        ConfigValidator.validate(configWith(withCap(timeSpan(5).seconds()))).onFailureRun(Assertions::fail);
        ConfigValidator.validate(AetherConfig.aetherConfig(Environment.DOCKER)).onFailureRun(Assertions::fail);
    }

    private static ClusterTimeouts withCap(TimeSpan cap) {
        var defaults = ClusterTimeouts.clusterTimeouts();

        return new ClusterTimeouts(defaults.hello(),
                                   defaults.reconciliationInterval(),
                                   defaults.pingInterval(),
                                   defaults.channelProtection(),
                                   defaults.coreAbsence(),
                                   defaults.communityAbsence(),
                                   cap);
    }

    @Test
    void absenceWindowsOrdered_inverted_isFalse() {
        assertFalse(windows(timeSpan(30).seconds(), timeSpan(20).seconds()).absenceWindowsOrdered());
    }

    /// Equal windows are unordered too. "Strictly less" is the requirement: with equal deadlines the
    /// two sides race, and which one wins is a scheduling accident.
    @Test
    void absenceWindowsOrdered_equalWindows_isFalse() {
        assertFalse(windows(timeSpan(20).seconds(), timeSpan(20).seconds()).absenceWindowsOrdered());
    }

    /// The predicate being right is worth nothing if nobody consults it. This is the wiring proof:
    /// an inverted pair must come back as a validation FAILURE naming both keys, not merely as a
    /// `false` some caller could ignore.
    @Test
    void validate_invertedAbsenceWindows_failsNamingBothKeys() {
        ConfigValidator.validate(configWith(windows(timeSpan(30).seconds(), timeSpan(20).seconds())))
                       .onSuccessRun(Assertions::fail)
                       .onFailure(cause -> assertThat(cause.message()).contains("timeouts.cluster.core_absence")
                                                                      .contains("timeouts.cluster.community_absence"));
    }

    /// #3374: the bound the fence keeps and the leader waits for: core absence 10 s, one ping, one detector tick, drain grace 5 s.
    @Test
    void workerStopBound_defaults_is17Seconds() {
        assertThat(ClusterTimeouts.clusterTimeouts().workerStopBound()).isEqualTo(timeSpan(17).seconds());
    }

    /// #3374: ordered windows are not enough. With a core absence of 14 s the worker may run for 21 s, longer than the 20 s after which
    /// the core re-places its slices; 12 s leaves 19 s and is accepted.
    @Test
    void validate_coreAbsenceBelowButStopBoundAboveCommunityAbsence_fails() {
        ConfigValidator.validate(configWith(windows(timeSpan(14).seconds(), timeSpan(20).seconds())))
                       .onSuccessRun(Assertions::fail)
                       .onFailure(cause -> assertThat(cause.message()).contains("worker stop bound"));
        ConfigValidator.validate(configWith(windows(timeSpan(12).seconds(), timeSpan(20).seconds())))
                       .onFailureRun(Assertions::fail);
    }

    /// A stop bound equal to the community absence is refused: the two deadlines would race.
    @Test
    void validate_stopBoundEqualToCommunityAbsence_fails() {
        ConfigValidator.validate(configWith(windows(timeSpan(13).seconds(), timeSpan(20).seconds())))
                       .onSuccessRun(Assertions::fail);
    }

    /// #3374: a core accepts the connection of a node it removed again 30 s after the removal. A worker that has not fenced itself by then
    /// (`core_absence` + 2 x `ping_interval`) hears a core again and is never stopped. 30 s exactly is refused: the two would race. The
    /// community absence of 60 s keeps the stop bound rule out of the way.
    @Test
    void validate_fenceAtTheReadmissionOfARemovedNode_failsNamingKeysValuesAndLimit() {
        ConfigValidator.validate(configWith(windows(timeSpan(28).seconds(), timeSpan(1).seconds(), timeSpan(60).seconds())))
                       .onSuccessRun(Assertions::fail)
                       .onFailure(cause -> assertThat(cause.message()).contains("timeouts.cluster.core_absence (28s)")
                                                                      .contains("timeouts.cluster.ping_interval (1s)")
                                                                      .contains("less than 30s")
                                                                      .doesNotContain("worker stop bound"));
    }

    @Test
    void validate_fenceJustBeforeTheReadmissionOfARemovedNode_succeeds() {
        ConfigValidator.validate(configWith(windows(timeSpan(27_999).millis(), timeSpan(1).seconds(), timeSpan(60).seconds())))
                       .onFailure(cause -> Assertions.fail(cause.message()));
    }

    /// Both pings count: 10 s + 2 x 10 s reaches the limit, 10 s + 2 x 9.999 s does not.
    @Test
    void validate_pingIntervalCountsTwiceTowardsTheReadmissionLimit() {
        ConfigValidator.validate(configWith(windows(timeSpan(10).seconds(), timeSpan(10).seconds(), timeSpan(60).seconds())))
                       .onSuccessRun(Assertions::fail)
                       .onFailure(cause -> assertThat(cause.message()).contains("timeouts.cluster.ping_interval (10s)"));
        ConfigValidator.validate(configWith(windows(timeSpan(10).seconds(), timeSpan(9_999).millis(), timeSpan(60).seconds())))
                       .onFailure(cause -> Assertions.fail(cause.message()));
    }

    @Test
    void validate_equalAbsenceWindows_fails() {
        ConfigValidator.validate(configWith(windows(timeSpan(20).seconds(), timeSpan(20).seconds())))
                       .onSuccessRun(Assertions::fail);
    }

    /// The other side of the wiring proof: a correctly ordered pair must not be reported. Without
    /// this, a validator that rejected everything would pass the test above.
    @Test
    void validate_defaultAbsenceWindows_succeeds() {
        ConfigValidator.validate(AetherConfig.aetherConfig(Environment.DOCKER))
                       .onFailureRun(Assertions::fail);
    }

    private static ClusterTimeouts windows(TimeSpan coreAbsence, TimeSpan communityAbsence) {
        return windows(coreAbsence, ClusterTimeouts.clusterTimeouts().pingInterval(), communityAbsence);
    }

    private static ClusterTimeouts windows(TimeSpan coreAbsence, TimeSpan pingInterval, TimeSpan communityAbsence) {
        var defaults = ClusterTimeouts.clusterTimeouts();

        return new ClusterTimeouts(defaults.hello(),
                                   defaults.reconciliationInterval(),
                                   pingInterval,
                                   defaults.channelProtection(),
                                   coreAbsence,
                                   communityAbsence,
                                   defaults.offlineBufferCap());
    }

    private static AetherConfig configWith(ClusterTimeouts cluster) {
        var base = AetherConfig.aetherConfig(Environment.DOCKER);
        var t = base.timeouts();
        var timeouts = new TimeoutsConfig(t.invocation(),
                                          t.forwarding(),
                                          t.deployment(),
                                          cluster,
                                          t.election(),
                                          t.swim(),
                                          t.observability(),
                                          t.dht(),
                                          t.scaling(),
                                          t.storageMaintenance());

        return new AetherConfig(base.cluster(),
                                base.node(),
                                base.tls(),
                                base.docker(),
                                base.kubernetes(),
                                base.slice(),
                                base.appHttp(),
                                base.backup(),
                                base.dhtReplication(),
                                timeouts,
                                base.storage(),
                                base.cloud(),
                                base.endpoints(),
                                base.streaming(),
                                base.membership(),
                                base.storageEncryption(),
                                base.alerts());
    }
}
