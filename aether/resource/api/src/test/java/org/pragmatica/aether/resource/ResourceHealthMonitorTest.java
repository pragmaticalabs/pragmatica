// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.resource.db.ConnectionHealth;
import org.pragmatica.aether.resource.HealthFixtures.SharedStoreFactory;
import org.pragmatica.aether.resource.HealthFixtures.StoreFactory;
import org.pragmatica.aether.resource.ResourceHealthListener.Change;
import org.pragmatica.aether.resource.ResourceHealthStatus.State;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.resource.HealthFixtures.TIMEOUT;
import static org.pragmatica.aether.resource.HealthFixtures.dead;
import static org.pragmatica.aether.resource.HealthFixtures.provide;
import static org.pragmatica.aether.resource.HealthFixtures.providerOf;
import static org.pragmatica.aether.resource.ResourceHealthListener.Change.RECOVERED;
import static org.pragmatica.aether.resource.ResourceHealthListener.Change.RELEASED;
import static org.pragmatica.aether.resource.ResourceHealthListener.Change.UNHEALTHY;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #3943: the monitor over a real provider. A promise runs its actions on the thread that resolves it, so with a check that
/// answers at once a tick is over when it returns.
class ResourceHealthMonitorTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private final StoreFactory factory = new StoreFactory();
    private final SpiResourceProvider provider = providerOf(factory);
    private final List<Change> changes = new ArrayList<>();
    private final List<ResourceHealthStatus> reported = new ArrayList<>();
    private final TestClock clock = new TestClock();
    private final ResourceHealthMonitor monitor = monitorOf(provider, this::record);

    private static final class TestClock extends Clock {
        private volatile Instant now = START;

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private Unit record(Change change, ResourceHealthStatus status) {
        changes.add(change);
        reported.add(status);

        return Unit.unit();
    }

    private ResourceHealthMonitor monitorOf(SpiResourceProvider source, ResourceHealthListener listener) {
        return ResourceHealthMonitor.resourceHealthMonitor(source::provisionedResources, listener, clock);
    }

    /// Each tick comes one second after the previous one.
    private void ticks(ResourceHealthMonitor target, int count) {
        for (int i = 0; i < count; i++) {
            clock.now = clock.now.plusSeconds(1);
            target.tick();
        }
    }

    private static ResourceHealthStatus only(ResourceHealthMonitor target) {
        assertThat(target.snapshot()).hasSize(1);

        return target.snapshot()
                     .getFirst();
    }

    private void open(String slice) {
        assertThat(provide(provider, slice, "store").isSuccess()).isTrue();
    }

    private void release(String slice) {
        assertThat(provider.releaseAll(slice).await(TIMEOUT).isSuccess()).isTrue();
    }

    /// A probe ends by its own limit before the shared check gives up on it, so the cause an operator reads is the probe's, and
    /// a check that does not end is over before the next one is due.
    @Test
    void limits_probeEndsFirst_thenTheSharedCheck_thenTheIntervalIsOver() {
        assertThat(ConnectionHealth.LIMIT.duration()).isLessThan(SharedCheck.LIMIT.duration());
        assertThat(SharedCheck.LIMIT.duration()).isLessThan(ResourceHealthMonitor.CHECK_INTERVAL.duration());
    }

    @Test
    void tick_reportsUnhealthyOnce_onThirdFailureInRow() {
        open("a");
        factory.answer = () -> dead("gone");
        ticks(monitor, 2);
        assertThat(changes).isEmpty();
        assertThat(only(monitor).state()).isEqualTo(State.PENDING);
        ticks(monitor, 2);
        assertThat(changes).containsExactly(UNHEALTHY);
        var status = only(monitor);

        assertThat(status.state()).isEqualTo(State.UNHEALTHY);
        assertThat(status.since()).isEqualTo(START.plusSeconds(3));
        assertThat(status.cause().map(Cause::message).or("none")).isEqualTo("gone");
        assertThat(status.section()).isEqualTo("store");
        assertThat(status.required()).isFalse();
        assertThat(reported.getFirst().holders()).extracting(ResourceHolder::slice).containsExactly("a");
    }

    @Test
    void tick_startsCountAgain_afterOneSuccess() {
        open("a");
        factory.answer = () -> dead("gone");
        ticks(monitor, 2);
        factory.answer = HealthFixtures::healthy;
        ticks(monitor, 1);
        factory.answer = () -> dead("gone");
        ticks(monitor, 2);
        assertThat(changes).isEmpty();
        assertThat(only(monitor).state()).isEqualTo(State.HEALTHY);
        ticks(monitor, 1);
        assertThat(changes).containsExactly(UNHEALTHY);
    }

    @Test
    void tick_reportsRecovery_onFirstSuccess() {
        open("a");
        factory.answer = () -> dead("gone");
        ticks(monitor, 3);
        factory.answer = HealthFixtures::healthy;
        ticks(monitor, 2);
        assertThat(changes).containsExactly(UNHEALTHY, RECOVERED);
        assertThat(only(monitor).state()).isEqualTo(State.HEALTHY);
        assertThat(only(monitor).since()).isEqualTo(START.plusSeconds(4));
        assertThat(only(monitor).cause().isEmpty()).isTrue();
    }

    @Test
    void tick_reportsNothing_whenFirstCheckIsHealthy() {
        open("a");
        ticks(monitor, 1);
        assertThat(changes).isEmpty();
        assertThat(only(monitor).state()).isEqualTo(State.HEALTHY);
    }

    @Test
    void tick_startsNoSecondCheck_whileOneRuns() {
        var running = Promise.<ResourceHealth> promise();

        open("a");
        factory.answer = () -> running;
        ticks(monitor, 5);
        assertThat(factory.checks).hasValue(1);
        running.succeed(ResourceHealth.Healthy.healthy());
        ticks(monitor, 1);
        assertThat(factory.checks).hasValue(2);
    }

    /// The wait joins the running check and is behind the monitor in its queue, so the monitor has settled when it ends.
    @Test
    void tick_countsCheckThatNeverEnds_asFailureAndAsksAgain() {
        open("a");
        factory.answer = Promise::promise;
        ticks(monitor, 1);
        var ended = provider.provisionedResources()
                            .getFirst()
                            .check()
                            .apply()
                            .map(health -> health);

        assertThat(ended.await(timeSpan(12).seconds()).isSuccess()).isTrue();
        factory.answer = () -> dead("gone");
        ticks(monitor, 2);
        assertThat(factory.checks).hasValue(3);
        assertThat(changes).containsExactly(UNHEALTHY);
    }

    @Test
    void tick_checksSharedPoolOnce_forTwoSlices() {
        var shared = new SharedStoreFactory();
        var source = providerOf(shared);
        var target = monitorOf(source, this::record);

        assertThat(provide(source, "a", "store", "warn").isSuccess()).isTrue();
        assertThat(provide(source, "b", "store", "required").isSuccess()).isTrue();
        // The load of a slice that requires the resource asks once itself.
        shared.checks.set(0);
        shared.answer = () -> dead("gone");
        ticks(target, 3);
        assertThat(shared.checks).hasValue(3);
        assertThat(changes).containsExactly(UNHEALTHY);
        assertThat(only(target).required()).isTrue();
        assertThat(only(target).holders()).extracting(ResourceHolder::slice).containsExactlyInAnyOrder("a", "b");
        assertThat(source.releaseAll("b").await(TIMEOUT).isSuccess()).isTrue();
        assertThat(only(target).required()).isFalse();
        assertThat(only(target).state()).isEqualTo(State.UNHEALTHY);
    }

    @Test
    void tick_reportsReleased_whenUnhealthyResourceIsReleased() {
        open("a");
        factory.answer = () -> dead("gone");
        ticks(monitor, 3);
        release("a");
        assertThat(monitor.snapshot()).isEmpty();
        ticks(monitor, 2);
        assertThat(changes).containsExactly(UNHEALTHY, RELEASED);
        assertThat(reported.getLast().id()).isEqualTo(reported.getFirst().id());
        assertThat(reported.getLast().section()).isEqualTo("store");
    }

    @Test
    void tick_reportsNothing_whenHealthyResourceIsReleased() {
        open("a");
        ticks(monitor, 1);
        release("a");
        ticks(monitor, 1);
        assertThat(changes).isEmpty();
    }

    @Test
    void tick_startsFresh_whenResourceIsProvisionedAgain() {
        open("a");
        factory.answer = () -> dead("gone");
        ticks(monitor, 3);
        release("a");
        open("a");
        assertThat(monitor.snapshot()).isEmpty();
        ticks(monitor, 1);
        assertThat(changes).containsExactly(UNHEALTHY, RELEASED);
        assertThat(only(monitor).state()).isEqualTo(State.PENDING);
    }

    @Test
    void tick_reportsReleasedAfterUnhealthy_whenReleasedDuringDecidingCheck() {
        var running = Promise.<ResourceHealth> promise();

        open("a");
        factory.answer = () -> dead("gone");
        ticks(monitor, 2);
        factory.answer = () -> running;
        ticks(monitor, 1);
        release("a");
        ticks(monitor, 1);
        assertThat(changes).isEmpty();
        running.succeed(ResourceHealth.Unhealthy.unhealthy(Causes.cause("gone")));
        assertThat(changes).containsExactly(UNHEALTHY);
        ticks(monitor, 1);
        assertThat(changes).containsExactly(UNHEALTHY, RELEASED);
        assertThat(monitor.snapshot()).isEmpty();
    }

    /// The running check still answers for the released resource; its answer must not follow the RELEASED report.
    @Test
    void tick_reportsReleasedOnce_whenUnhealthyResourceIsReleasedDuringCheck() {
        var running = Promise.<ResourceHealth> promise();

        open("a");
        factory.answer = () -> dead("gone");
        ticks(monitor, 3);
        factory.answer = () -> running;
        ticks(monitor, 1);
        release("a");
        ticks(monitor, 1);
        assertThat(changes).containsExactly(UNHEALTHY);
        running.succeed(ResourceHealth.Unhealthy.unhealthy(Causes.cause("gone")));
        ticks(monitor, 2);
        assertThat(changes).containsExactly(UNHEALTHY, RELEASED);
    }

    @Test
    void tick_countsThrowingCheck_asFailure() {
        open("a");
        factory.answer = ResourceHealthMonitorTest::brokenCheck;
        ticks(monitor, 3);
        assertThat(factory.checks).hasValue(3);
        assertThat(changes).containsExactly(UNHEALTHY);
    }

    @Test
    void tick_saysNotChecked_whenTypeHasNoCheck() {
        open("a");
        factory.answer = HealthFixtures::notChecked;
        ticks(monitor, 4);
        assertThat(changes).isEmpty();
        assertThat(only(monitor).state()).isEqualTo(State.NOT_CHECKED);
    }

    @Test
    void tick_keepsChecking_whenListenerThrows() {
        var calls = new AtomicInteger();
        var target = monitorOf(provider, (_, _) -> failingListener(calls));

        open("a");
        factory.answer = () -> dead("gone");
        ticks(target, 3);
        factory.answer = HealthFixtures::healthy;
        ticks(target, 1);
        assertThat(calls).hasValue(2);
        assertThat(only(target).state()).isEqualTo(State.HEALTHY);
    }

    @Test
    void tick_checksResource_ofOverlayProvider() {
        var overlayFactory = new StoreFactory();
        var overlay = providerOf(overlayFactory);

        provider.includeOverlay(overlay);
        assertThat(provide(overlay, "a", "store").isSuccess()).isTrue();
        overlayFactory.answer = () -> dead("gone");
        ticks(monitor, 3);
        assertThat(overlayFactory.checks).hasValue(3);
        assertThat(changes).containsExactly(UNHEALTHY);
    }

    private static Promise<ResourceHealth> brokenCheck() {
        throw new IllegalStateException("broken check");
    }

    private static Unit failingListener(AtomicInteger calls) {
        calls.incrementAndGet();

        throw new IllegalStateException("broken listener");
    }
}
