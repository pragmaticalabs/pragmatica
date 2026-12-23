// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.node.fsm;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.TwoCoreCluster;
import org.pragmatica.aether.deployment.TwoCoreCluster.Attempt;
import org.pragmatica.aether.deployment.TwoCoreCluster.Fate;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.invoke.InvocationMessage.InvokeRequest;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceActionConfig;
import org.pragmatica.aether.slice.SliceBridge;
import org.pragmatica.aether.slice.SliceLoadingFailure.Unrecognised;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.SliceStore;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeArtifactKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceNodeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeArtifactValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceNodeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.fsm.ClusterFsmEvent.QuorumEstablished;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4333: the attempts of one consensus write of the node deployment FSM are one submission: the same id and the same commands.
/// An attempt that timed out and commits late must not overwrite what was written after the retry committed.
///
/// The clock advances at every attempt, so a list rebuilt for a retry differs in the transition time of its LOADING value. A
/// FAILED value carries no clock: for it only the id tells a repeated decision from a new one.
class NodeDeploymentStateSubmissionRetryTest {
    private static final NodeId SELF = NodeId.nodeId("self").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:slice-a:1.0.0").unwrap();
    private static final Artifact OTHER = Artifact.artifact("org.example:slice-b:1.0.0").unwrap();
    private static final SliceNodeKey KEY = SliceNodeKey.sliceNodeKey(ARTIFACT, SELF);
    private static final NodeArtifactKey STATE_KEY = NodeArtifactKey.nodeArtifactKey(SELF, ARTIFACT);
    private static final SliceTargetKey EXTRA_KEY = SliceTargetKey.sliceTargetKey(OTHER.base());
    private static final List<SliceTargetValue> TARGETS = List.of(SliceTargetValue.sliceTargetValue(OTHER.version(), 1, 1, Option.none()),
                                                                  SliceTargetValue.sliceTargetValue(OTHER.version(), 2, 1, Option.none()));
    private static final int ATTEMPTS_PER_ROUND = 3;

    private final AtomicLong clock = new AtomicLong(10_000_000L);
    private final HandSeam seam = new HandSeam();

    @Nested
    class StateWrite {
        /// The production load chain: LOADING is attempted twice, then the chain writes LOADED.
        @Test
        void load_firstLoadingAttemptDeliveredAfterLoaded_loadedStands() {
            var cluster = TwoCoreCluster.alternatingCores(SELF);
            var active = active(cluster);
            cluster.script(Fate.STAYS_PENDING, Fate.COMMITS);

            active.processStateTransition(KEY, SliceState.LOAD);
            await().atMost(10, SECONDS).until(() -> storedState(cluster) == SliceState.LOADED);
            assertSameSubmission(cluster.attempts().subList(0, 2));
            assertThat(cluster.attempts().get(1).core()).as("control: the retry went to the other core")
                                                        .isNotEqualTo(cluster.attempts().get(0).core());
            cluster.deliverPending();

            assertThat(storedState(cluster)).as("the late LOADING must not overwrite LOADED").isEqualTo(SliceState.LOADED);
            assertThat(cluster.slotCount()).as("LOADING and LOADED took one slot each").isEqualTo(2);
        }

        @Test
        void load_loadingRetriedAfterItsCommit_takesNoSecondSlot() {
            var cluster = TwoCoreCluster.alternatingCores(SELF);
            var active = active(cluster);
            cluster.script(Fate.COMMITS_UNANSWERED);

            active.processStateTransition(KEY, SliceState.LOAD);
            await().atMost(10, SECONDS).until(() -> storedState(cluster) == SliceState.LOADED);

            assertThat(cluster.attempts()).as("LOADING twice, LOADED once").hasSize(3);
            assertThat(cluster.slotCount()).as("the retried LOADING took no slot").isEqualTo(2);
        }
    }

    @Nested
    class StateWriteWithExtras {
        @Test
        void firstAttemptDeliveredAfterLaterWrites_theLaterWritesStand() {
            var cluster = TwoCoreCluster.alternatingCores(SELF);
            var active = active(cluster);
            cluster.script(Fate.STAYS_PENDING, Fate.COMMITS);

            assertSucceeds(loadingWithExtra(active));
            assertSameSubmission(cluster.attempts());
            assertThat(cluster.stored(EXTRA_KEY)).as("control: the extra command committed with the state").isEqualTo(target(1));
            assertSucceeds(active.updateSliceStateWithExtraCommands(KEY, SliceNodeValue.sliceNodeValue(SliceState.LOADED), List.of(putTarget(2))));
            cluster.deliverPending();

            assertThat(storedState(cluster)).isEqualTo(SliceState.LOADED);
            assertThat(cluster.stored(EXTRA_KEY)).as("the late extra command must not overwrite the later one").isEqualTo(target(2));
        }

        @Test
        void retryAfterTheCommit_succeedsWithoutASecondSlot() {
            assertRetryAfterCommitTakesNoSlot(NodeDeploymentStateSubmissionRetryTest::loadingWithExtra);
        }

        @Test
        void outcomeUnknown_isNotSuccess() {
            assertIsNotSuccess(Fate.OUTCOME_UNKNOWN, NodeDeploymentStateSubmissionRetryTest::loadingWithExtra);
        }

        @Test
        void committedButNotReportedApplied_isNotSuccess() {
            assertIsNotSuccess(Fate.COMMITTED_NOT_APPLIED, NodeDeploymentStateSubmissionRetryTest::loadingWithExtra);
        }

        @Test
        void refused_isTheOutcome_andIsNotSentAgain() {
            assertRefusalEndsTheLoop(NodeDeploymentStateSubmissionRetryTest::loadingWithExtra);
        }
    }

    /// The FAILED write repeats in rounds armed on the lifetime, each round a full retry loop.
    @Nested
    class FailedRounds {
        @Test
        void lateFirstRound_afterTheLeaderWroteAgain_theLeadersWriteStands() {
            var cluster = TwoCoreCluster.alternatingCores(SELF);
            var active = active(cluster);
            cluster.script(Fate.STAYS_PENDING, Fate.STAYS_PENDING, Fate.STAYS_PENDING, Fate.STAYS_PENDING, Fate.COMMITS);

            assertThat(failed(active).await(timeSpan(10).seconds()).isFailure()).as("control: the first round gave up").isTrue();
            await().atMost(10, SECONDS).until(() -> seam.wrappers.size() == 1);
            seam.wrappers.getFirst().run();
            await().atMost(10, SECONDS).until(() -> storedState(cluster) == SliceState.FAILED);

            assertThat(cluster.attempts()).as("one full round and two attempts of the next").hasSize(ATTEMPTS_PER_ROUND + 2);
            assertSameSubmission(cluster.attempts());
            assertSucceeds(cluster.apply(List.of(new KVCommand.Put<>(STATE_KEY, NodeArtifactValue.nodeArtifactValue(SliceState.LOAD)))));
            cluster.deliverPending();

            assertThat(storedState(cluster)).as("the late FAILED must not overwrite the leader's new LOAD").isEqualTo(SliceState.LOAD);
            assertThat(cluster.slotCount()).isEqualTo(2);
        }

        /// A later round would repeat the refused submission (#4334).
        @Test
        void refusedRound_armsNoFurtherRound() {
            var cluster = TwoCoreCluster.oneCore(SELF);
            var active = active(cluster);
            cluster.script(Fate.REFUSED);

            assertRefused(failed(active));
            await().during(300, MILLISECONDS).atMost(10, SECONDS).until(() -> seam.wrappers.isEmpty());

            assertThat(cluster.attempts()).hasSize(1);
        }

        @Test
        void twoFailures_areTwoSubmissions() {
            var cluster = TwoCoreCluster.oneCore(SELF);
            var active = active(cluster);

            assertSucceeds(failed(active));
            assertSucceeds(failed(active));

            assertThat(cluster.attempts()).extracting(Attempt::submissionId).doesNotHaveDuplicates();
            assertThat(cluster.slotCount()).as("a new failure with an equal value is a new decision").isEqualTo(2);
        }
    }

    @Nested
    class BatchApply {
        @Test
        void firstAttemptDeliveredAfterALaterWrite_theLaterWriteStands() {
            var cluster = TwoCoreCluster.alternatingCores(SELF);
            var active = active(cluster);
            cluster.script(Fate.STAYS_PENDING, Fate.COMMITS);

            assertSucceeds(active.applyWithRetry(List.of(putTarget(1))));
            assertSameSubmission(cluster.attempts());
            assertSucceeds(active.applyWithRetry(List.of(putTarget(2))));
            cluster.deliverPending();

            assertThat(cluster.stored(EXTRA_KEY)).as("the late first attempt must not overwrite the later write").isEqualTo(target(2));
            assertThat(cluster.slotCount()).isEqualTo(2);
        }

        @Test
        void retryAfterTheCommit_succeedsWithoutASecondSlot() {
            assertRetryAfterCommitTakesNoSlot(active -> active.applyWithRetry(List.of(putTarget(1))));
        }

        @Test
        void outcomeUnknown_isNotSuccess() {
            assertIsNotSuccess(Fate.OUTCOME_UNKNOWN, active -> active.applyWithRetry(List.of(putTarget(1))));
        }

        @Test
        void committedButNotReportedApplied_isNotSuccess() {
            assertIsNotSuccess(Fate.COMMITTED_NOT_APPLIED, active -> active.applyWithRetry(List.of(putTarget(1))));
        }

        @Test
        void refused_isTheOutcome_andIsNotSentAgain() {
            assertRefusalEndsTheLoop(active -> active.applyWithRetry(List.of(putTarget(1))));
        }
    }

    private interface Write {
        Promise<?> on(NodeDeploymentState.Active active);
    }

    private void assertRetryAfterCommitTakesNoSlot(Write write) {
        var cluster = TwoCoreCluster.alternatingCores(SELF);
        var active = active(cluster);
        cluster.script(Fate.COMMITS_UNANSWERED);

        assertSucceeds(write.on(active));

        assertThat(cluster.attempts()).as("the lost answer was retried once").hasSize(2);
        assertThat(cluster.slotCount()).as("the retry took no slot").isEqualTo(1);
    }

    private void assertIsNotSuccess(Fate fate, Write write) {
        var cluster = TwoCoreCluster.oneCore(SELF);
        var active = active(cluster);
        cluster.script(fate, fate, fate);

        assertThat(write.on(active).await(timeSpan(10).seconds()).isFailure()).as("%s must not end the loop as success", fate).isTrue();
        assertThat(cluster.attempts()).as("every attempt was used").hasSize(ATTEMPTS_PER_ROUND);
        assertSameSubmission(cluster.attempts());
    }

    /// #4334: the same submission is refused every time, so the refusal goes to the caller and nothing is sent again.
    private void assertRefusalEndsTheLoop(Write write) {
        var cluster = TwoCoreCluster.oneCore(SELF);
        var active = active(cluster);
        cluster.script(Fate.REFUSED);

        assertRefused(write.on(active));
        assertThat(cluster.attempts()).as("the refused submission is not sent again").hasSize(1);
        assertThat(cluster.slotCount()).as("nothing was applied").isZero();
    }

    private static void assertRefused(Promise<?> write) {
        write.await(timeSpan(10).seconds())
             .onSuccess(_ -> Assertions.fail("a refused submission must not succeed"))
             .onFailure(cause -> assertThat(cause).isInstanceOf(SubmissionRefusal.class));
    }

    private static void assertSameSubmission(List<Attempt> attempts) {
        assertThat(attempts).hasSizeGreaterThan(1);
        assertThat(attempts).extracting(Attempt::submissionId).as("one id").containsOnly(attempts.getFirst().submissionId());
        assertThat(attempts).extracting(Attempt::commands).as("one command list").containsOnly(attempts.getFirst().commands());
    }

    private static void assertSucceeds(Promise<?> write) {
        write.await(timeSpan(10).seconds())
             .onFailure(cause -> Assertions.fail("the write must succeed: " + cause.message()));
    }

    private static Promise<SliceNodeKey> loadingWithExtra(NodeDeploymentState.Active active) {
        return active.updateSliceStateWithExtraCommands(KEY, SliceNodeValue.sliceNodeValue(SliceState.LOADING), List.of(putTarget(1)));
    }

    private static Promise<SliceNodeKey> failed(NodeDeploymentState.Active active) {
        return active.transitionToFailedWithRetry(active.failedWrite(KEY, Causes.cause("boom"), Unrecognised.RETRY), 0);
    }

    private static KVCommand<AetherKey> putTarget(int instances) {
        return new KVCommand.Put<>(EXTRA_KEY, target(instances));
    }

    /// Built once: a target value carries its creation time.
    private static SliceTargetValue target(int instances) {
        return TARGETS.get(instances - 1);
    }

    private static SliceState storedState(TwoCoreCluster cluster) {
        return cluster.stored(STATE_KEY) instanceof NodeArtifactValue value
               ? value.state()
               : SliceState.UNKNOWN;
    }

    /// The Active state of a node whose consensus writes go to `cluster`; the slice's target is committed, so a LOAD is permitted.
    private NodeDeploymentState.Active active(TwoCoreCluster cluster) {
        var router = MessageRouter.mutable();
        var kvStore = new KVStore<AetherKey, AetherValue>(router, stubSerializer(), stubDeserializer());
        var harness = FsmTestHarness.<NodeDeploymentState, ClusterFsmEvent>harness("submission-retry-" + SELF.id(),
                                                                                   fsm -> dormant(fsm, cluster, kvStore, router));

        cluster.onEachAttempt(() -> clock.addAndGet(1_000L));
        kvStore.process(kvStore.createBatch(List.of(new KVCommand.Put<>(SliceTargetKey.sliceTargetKey(ARTIFACT.base()),
                                                                        SliceTargetValue.sliceTargetValue(ARTIFACT.version(), 1, 1, Option.none())))));
        harness.dispatch(new QuorumEstablished());
        assertThat(cluster.attempts()).as("control: becoming active wrote nothing").isEmpty();

        return Assertions.assertInstanceOf(NodeDeploymentState.Active.class, harness.state());
    }

    private NodeDeploymentState dormant(Fsm<NodeDeploymentState, ClusterFsmEvent> fsm,
                                        TwoCoreCluster cluster,
                                        KVStore<AetherKey, AetherValue> kvStore,
                                        MessageRouter router) {
        return new NodeDeploymentContext(fsm,
                                         SELF,
                                         new NodeAddress("localhost", 9000),
                                         new LoadsAnything(),
                                         SliceActionConfig.sliceActionConfig(),
                                         SliceCodec.sliceCodec(List.of()),
                                         cluster,
                                         kvStore,
                                         new NothingServed(),
                                         router,
                                         Option.none(),
                                         Option.none(),
                                         timeSpan(120_000).millis(),
                                         timeSpan(2_000).millis(),
                                         clock::get,
                                         Option::none,
                                         OwnerLifetime.ownerLifetime(seam)).dormant();
    }

    /// Keeps what the lifetime enqueues; a test runs the next FAILED round by hand.
    private static final class HandSeam implements OwnerLifetime.Seam {
        private final List<Runnable> wrappers = new CopyOnWriteArrayList<>();

        @Override
        public ScheduledFuture<?> enqueue(Runnable wrapper, TimeSpan initialDelay, Option<TimeSpan> period) {
            wrappers.add(wrapper);

            return new NeverDue();
        }
    }

    private static final class NeverDue extends CompletableFuture<Object> implements ScheduledFuture<Object> {
        @Override public long getDelay(TimeUnit unit) {return Long.MAX_VALUE;}

        @Override public int compareTo(java.util.concurrent.Delayed other) {return 0;}
    }

    private static final class LoadsAnything implements SliceStore {
        @Override public List<LoadedSlice> loaded() {return List.of();}

        @Override public Promise<LoadedSlice> loadSlice(Artifact artifact) {return Promise.success(new Loaded(artifact));}

        @Override public Promise<LoadedSlice> activateSlice(Artifact artifact) {return Promise.success(new Loaded(artifact));}

        @Override public Promise<LoadedSlice> deactivateSlice(Artifact artifact) {return Promise.success(new Loaded(artifact));}

        @Override public Promise<Unit> unloadSlice(Artifact artifact) {return Promise.unitPromise();}

        @Override public Option<ConfigurationProvider> sliceComposite(Artifact artifact) {return Option.none();}
    }

    private record Loaded(Artifact artifact) implements SliceStore.LoadedSlice {
        @Override public Slice slice() {
            return new Slice() {
                @Override public List<SliceMethod<?, ?>> methods() {return List.of();}
            };
        }
    }

    private static final class NothingServed implements InvocationHandler {
        @Override public void onInvokeRequest(InvokeRequest request) {}

        @Override public void registerSlice(Artifact artifact, SliceBridge bridge) {}

        @Override public void unregisterSlice(Artifact artifact) {}

        @Override public Option<SliceBridge> localSlice(Artifact artifact) {return Option.none();}

        @Override public Option<SliceBridge> findBridgeByClassLoader(ClassLoader classLoader) {return Option.none();}

        @Override public Option<InvocationMetricsCollector> metricsCollector() {return Option.none();}
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override public <T> T read(ByteBuf byteBuf) {return null;}
        };
    }
}
