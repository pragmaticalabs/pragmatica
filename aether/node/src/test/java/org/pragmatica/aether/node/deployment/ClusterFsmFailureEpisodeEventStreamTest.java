// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.api.ClusterEventAggregator;
import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm2.AbsenceBounds;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterEffect;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterFsm;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.Seams;
import org.pragmatica.aether.deployment.cluster.fsm2.Settings;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.wiring.ClusterFsmInterpreter;
import org.pragmatica.aether.deployment.wiring.FsmTimers;
import org.pragmatica.aether.deployment.wiring.KvSnapshotter;
import org.pragmatica.aether.deployment.wiring.Submitter;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.stream.FrameworkStreamPublishers;
import org.pragmatica.aether.slice.stream.SystemStreams;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.swim.SwimConfig;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// #3886 round 2, R4 (CTO ruling 2, invariant E): how a persistent failure of the cluster FSM reads in the operator's EVENT STREAM.
///
/// The chain is the production one, from the real pieces: the real `ClusterFsm` under the real `ClusterFsmInterpreter` (the recovery lives in its
/// `FsmRuntime`), whose sink is the real `EffectTranslator`, which raises into a hand-off `OperatorWarningSink` bound to the real
/// `ClusterEventAggregator` (`AetherNode`'s binding), which publishes the `ClusterEvent`s counted here. The poison is a sink that throws on the
/// reconcile pass's metric, so every TICK's pass fails after its commit and the recovery's own `Rebuild` succeeds: a persistent failure that the
/// recovery does not cure, as `ClusterFsmFailedStepLatchTest` builds it at the effect list.
///
/// Time is one manual clock: the FSM's timers and wall clock, and the aggregator's HLC (its 60 s throttle window and the warning order), move
/// together, and a step reads the time the test jumped to.
///
/// The TRIPWIRE asserts what the event stream carries TODAY; the real assertion sits beside it, `@Disabled`, over the same scenario.
class ClusterFsmFailureEpisodeEventStreamTest {
    private static final NodeId SELF = NodeId.nodeId("leader-1").unwrap();
    private static final NodeId CORE_2 = NodeId.nodeId("core-2").unwrap();
    private static final NodeId CORE_3 = NodeId.nodeId("core-3").unwrap();
    private static final long START_WALL = 1_760_000_000_000L;
    private static final long START_MONO = 5_000_000_000L;
    private static final long TICK_MS = 30_000L;
    private static final String PASSES = "aether_deployment_fsm_reconcile_passes_total";
    private static final String FAILED = OperatorWarningCode.DEPLOYMENT_FSM_STEP_FAILED.code();
    private static final String RECOVERED = OperatorWarningCode.DEPLOYMENT_FSM_STEP_RECOVERED.code();

    /// A timer service the test drives: nothing runs until `jump`, which moves time FIRST and then runs what fell due, in due order, so every step
    /// that follows reads the instant the test jumped to.
    private static final class JumpClock implements FsmTimers.TimerService {
        private record Entry(Runnable body, long dueMs, AtomicBoolean cancelled) {}

        private final List<Entry> entries = Collections.synchronizedList(new ArrayList<>());
        volatile long nowMs;

        @Override
        public Runnable schedule(Runnable body, long delayMs) {
            var entry = new Entry(body, nowMs + delayMs, new AtomicBoolean());

            entries.add(entry);

            return () -> entry.cancelled().set(true);
        }

        void jump(long ms) {
            var target = nowMs + ms;

            nowMs = target;
            List.copyOf(entries)
                .stream()
                .filter(entry -> !entry.cancelled().get() && entry.dueMs() <= target)
                .sorted(Comparator.comparingLong(Entry::dueMs))
                .forEach(this::run);
        }

        private void run(Entry entry) {
            entries.remove(entry);
            entry.body().run();
        }
    }

    /// The FAILED and RECOVERED events the operator saw, and the counts after each phase of the scenario.
    private record Episode(long failedAfterPoison, long recoveredAfterPoison, long failedAfterGoodStep, long recoveredAfterGoodStep) {}

    private static final class Rig implements AutoCloseable {
        final JumpClock clock = new JumpClock();
        final List<ClusterEvent> events = Collections.synchronizedList(new ArrayList<>());
        private final AtomicInteger raised = new AtomicInteger();
        private final AtomicInteger delivered = new AtomicInteger();
        private final AtomicInteger barriers = new AtomicInteger();
        private final AtomicInteger barrierSteps = new AtomicInteger();
        private volatile String poisonedMetric = "";
        private final ClusterEventAggregator aggregator;
        private final ClusterFsmInterpreter interpreter;

        Rig() {
            var hlc = HlcClock.hlcClock(SELF, () -> START_WALL + clock.nowMs, Long.MAX_VALUE);

            aggregator = ClusterEventAggregator.clusterEventAggregator(() -> FrameworkStreamPublishers.<ClusterEvent>testPublisher(SystemStreams.CLUSTER_EVENTS,
                                                                                                                                  events::add)
                                                                                                        .unwrap(),
                                                                       () -> null,
                                                                       SELF,
                                                                       hlc);
            var handOff = OperatorWarningSink.handingOffTo(() -> false, this::toAggregator);
            var translator = EffectTranslator.effectTranslator(new EffectTranslator.Targets(SELF,
                                                                                            _ -> {},
                                                                                            () -> handOff,
                                                                                            new SimpleMeterRegistry(),
                                                                                            _ -> {}));
            var store = store();
            var settings = Settings.settings(SELF, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds());
            var fsm = ClusterFsm.clusterFsm(settings, () -> START_WALL + clock.nowMs, () -> START_MONO + clock.nowMs * 1_000_000L);
            var submitter = Submitter.submitter(() -> null, Submitter.CommittedReader.committedReader(store));
            var leader = new LeaderValue(SELF, 7L);

            commitLeader(store, leader);
            interpreter = ClusterFsmInterpreter.clusterFsmInterpreter(new ClusterFsmInterpreter.Parts(fsm,
                                                                                                      submitter,
                                                                                                      KvSnapshotter.kvSnapshotter(store),
                                                                                                      this::seams,
                                                                                                      Map::of,
                                                                                                      () -> ClusterInput.DeadSet.NONE,
                                                                                                      clock,
                                                                                                      effect -> sink(translator, effect),
                                                                                                      this::stepped));
            interpreter.deliver(new ClusterInput.LeaderObserved(leader));
            interpreter.start();
        }

        private void toAggregator(OperatorWarningSink.HandedOff handedOff) {
            aggregator.onHandedOffWarning(handedOff);
            delivered.incrementAndGet();
        }

        private void sink(EffectTranslator translator, ClusterEffect effect) {
            if (effect instanceof ClusterEffect.Metric metric && metric.name().equals(poisonedMetric)) {
                throw new IllegalStateException("injected: a poison step, the sink throws on " + poisonedMetric + " (#3886)");
            }

            if (effect instanceof ClusterEffect.Warn) {
                raised.incrementAndGet();
            }

            translator.clusterSink().accept(effect);
        }

        private Seams seams() {
            return Seams.UNWIRED.withCountedCores(Set.of(SELF, CORE_2, CORE_3)).withReady(Set.of(SELF, CORE_2, CORE_3));
        }

        private void stepped(String fsm, String input, long nanos) {
            if (input.equals("ProcessKnown")) {
                barrierSteps.incrementAndGet();
            }
        }

        void poison() {
            poisonedMetric = PASSES;
        }

        void unpoison() {
            poisonedMetric = "";
        }

        void activate() {
            interpreter.activate();
            settle();
        }

        /// The consumer has handled everything queued before this call, and every warning it raised has crossed the hand-off into the aggregator.
        void settle() {
            var mark = barriers.incrementAndGet();
            var before = barrierSteps.get();

            interpreter.deliver(new ClusterInput.ProcessKnown(NodeId.nodeId("barrier-" + mark).unwrap(), 0L));
            await().atMost(Duration.ofSeconds(10)).until(() -> barrierSteps.get() > before);
            await().atMost(Duration.ofSeconds(10)).until(() -> delivered.get() == raised.get());
        }

        void jumpAndSettle(long ms) {
            clock.jump(ms);
            settle();
        }

        long count(String code) {
            synchronized (events) {
                return events.stream()
                             .filter(ClusterEvent.OperatorWarning.class::isInstance)
                             .map(ClusterEvent.OperatorWarning.class::cast)
                             .filter(event -> code.equals(event.details().get("code")))
                             .count();
            }
        }

        @Override
        public void close() {
            interpreter.close();
        }
    }

    private static AbsenceBounds bounds() {
        var swim = SwimConfig.DEFAULT;

        return AbsenceBounds.derive(swim.suspectTimeout(),
                                    SwimSettings.swimSettings().suspectTimeout(),
                                    swim.lhmMaxScore(),
                                    SwimConfig.MAX_CLUSTER_SIZE_WINDOW_MULTIPLIER,
                                    TimeSpan.timeSpan(30).seconds(),
                                    ClusterTimeouts.clusterTimeouts().communityAbsence(),
                                    TimeSpan.timeSpan(5).seconds()
                                            .plus(swim.period())
                                            .plus(MembershipConfig.membershipConfig().splitTimeout()))
                            .unwrap();
    }

    private static KVStore<AetherKey, AetherValue> store() {
        return new KVStore<>(MessageRouter.mutable(), new Serializer() {
            @Override
            public <T> void write(ByteBuf buffer, T value) {}
        }, new Deserializer() {
            @Override
            public <T> T read(ByteBuf buffer) {
                return null;
            }
        });
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void commitLeader(KVStore<AetherKey, AetherValue> store, LeaderValue leader) {
        var raw = (KVStore) store;

        raw.process(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, leader))));
    }

    /// The scenario of ruling 2: the pass throws from the POST_ACTIVATION step on, for five recovery periods (a recovery period is the TICK), and then the
    /// poison is gone and one pass runs. Counts are read off the event stream after the periods and after the good step.
    private static Episode aPoisonInputOverFivePeriodsThenAGoodStep() {
        try (var rig = new Rig()) {
            rig.activate();
            rig.poison();
            rig.jumpAndSettle(2_000);
            for (var period = 1; period <= 5; period++) {
                rig.jumpAndSettle(period == 1 ? TICK_MS - 2_000 : TICK_MS);
            }

            var failed = rig.count(FAILED);
            var recovered = rig.count(RECOVERED);

            rig.unpoison();
            rig.jumpAndSettle(TICK_MS);

            return new Episode(failed, recovered, rig.count(FAILED), rig.count(RECOVERED));
        }
    }

    @Test
    void aPoisonInputOverFivePeriods_tripwire_theStreamCarriesAFailedAndARecoveredPerRecovery() {
        var episode = aPoisonInputOverFivePeriodsThenAGoodStep();

        assertThat(episode).as("TRIPWIRE #3886 R4: today's event stream. When one episode opens one FAILED and only a good step closes it this fails: "
                               + "delete this test and enable aPoisonInputOverFivePeriods_isOneEpisode")
                           .isEqualTo(new Episode(5, 4, 5, 5));
    }

    @Disabled("#3886 R4 (CTO ruling 2, invariant E): enable when FAILED opens an episode once and RECOVERED closes it only on a later successful step; delete the tripwire")
    @Test
    void aPoisonInputOverFivePeriods_isOneEpisode() {
        var episode = aPoisonInputOverFivePeriodsThenAGoodStep();

        assertThat(episode.failedAfterPoison()).as("a persistent failure opens ONE episode: exactly one FAILED over five periods").isEqualTo(1);
        assertThat(episode.recoveredAfterPoison()).as("a recovery that ran is not a recovered episode: no RECOVERED while the poison is on").isZero();
        assertThat(episode.failedAfterGoodStep()).as("the good step opens no new episode").isEqualTo(1);
        assertThat(episode.recoveredAfterGoodStep()).as("one good step closes the episode: exactly one RECOVERED").isEqualTo(1);
    }
}
