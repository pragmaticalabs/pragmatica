// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.WorkerConfig;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.ReplicaIncarnationSource;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.cluster.node.ForwardingClusterNode;
import org.pragmatica.cluster.node.SwitchableClusterNode;
import org.pragmatica.cluster.node.forward.ForwardApplyRequest;
import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.replica.ReplicaApplier;
import org.pragmatica.cluster.state.kvstore.CommitRing;
import org.pragmatica.cluster.state.kvstore.IncarnationMismatch;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334: a worker's write reaches the engine of a core only when it was decided under the core's own cluster incarnation. The worker side is the
/// production switch over a real store, the core side the production handler over another real store; only the wire and the engine are doubles.
class WorkerForwardIncarnationTest {
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId WORKER = new NodeId("worker");
    private static final IncarnationTag OLD = IncarnationTag.incarnationTag(1L, "old-id", "old-lineage");
    private static final IncarnationTag NEW = IncarnationTag.incarnationTag(1L, "new-id", "new-lineage");
    private static final List<KVCommand<AetherKey>> COMMANDS = List.of(new KVCommand.Put<>(ConfigKey.forKey("tag"),
                                                                                         ConfigValue.configValue("tag", "v")));

    private final KVStore<AetherKey, AetherValue> workerStore = store();
    private final KVStore<AetherKey, AetherValue> coreStore = store();
    private final List<ForwardApplyRequest<KVCommand<AetherKey>>> sent = new CopyOnWriteArrayList<>();
    private final List<CorrelationId> submittedAtTheCore = new CopyOnWriteArrayList<>();
    private final ClusterNetwork workerNetwork = mock(ClusterNetwork.class);
    private final ClusterNetwork coreNetwork = mock(ClusterNetwork.class);
    private final RabiaNode<KVCommand<AetherKey>> core = engine(CORE, coreNetwork);
    private boolean coreReachable = true;
    private long slot;
    private ForwardingClusterNode<KVCommand<AetherKey>> worker;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void connect() {
        when(core.<Object> apply(any(CorrelationId.class), anyList())).thenAnswer(call -> {
            submittedAtTheCore.add(call.getArgument(0));

            return Promise.success(List.of("applied"));
        });
        when(workerNetwork.send(any(), any(), any())).thenAnswer(call -> {
            sent.add(call.getArgument(1));
            deliver(call.getArgument(1));

            return Promise.success(new WriteOutcome.Sent(call.getArgument(0)));
        });
        when(coreNetwork.send(any(), any())).thenAnswer(call -> {
            worker.onForwardApplyResponse((ForwardApplyResponse<?>) call.getArgument(1));

            return Promise.success(new WriteOutcome.Sent(call.getArgument(0)));
        });
        var config = mock(AetherNodeConfig.class);

        when(config.workerConfig()).thenReturn(Option.some(mock(WorkerConfig.class)));
        worker = WorkerHierarchyAssembly.workerSwitch(new WorkerHierarchyAssembly.WorkerSwitchInputs(config,
                                                                                                     engine(WORKER, workerNetwork),
                                                                                                     mock(SwitchableClusterNode.class),
                                                                                                     Set.of(CORE),
                                                                                                     workerStore));
    }

    /// The tag table of the core, one test per row. Red when: the row's answer is turned around.
    @Nested
    class TagTable {
        @Test
        void noTag_atACoreWithoutOne_isAdmitted() {
            assertAdmitted(decidedUnder(IncarnationTag.NONE));
        }

        @Test
        void sameTag_isAdmitted() {
            adopt(coreStore, NEW);

            assertAdmitted(decidedUnder(NEW));
        }

        @Test
        void tag_atACoreWithoutOne_isRefused() {
            assertRefused(decidedUnder(OLD), OLD, IncarnationTag.NONE);
        }

        @Test
        void noTag_atACoreWithOne_isRefused() {
            adopt(coreStore, NEW);

            assertRefused(decidedUnder(IncarnationTag.NONE), IncarnationTag.NONE, NEW);
        }

        @Test
        void anotherTag_isRefused() {
            adopt(coreStore, NEW);

            assertRefused(decidedUnder(OLD), OLD, NEW);
        }

        private Result<List<Object>> decidedUnder(IncarnationTag tag) {
            if (!tag.isNone()) {
                adopt(workerStore, tag);
            }

            return submit(worker.submissionIds().next());
        }
    }

    /// Invariant: a retry keeps the tag of the decision. Red when: the tag is read at the send.
    @Test
    void retryAfterTheWorkerAdoptedTheNewCluster_stillCarriesTheOldTag_andIsRefused() {
        adopt(workerStore, OLD);
        adopt(coreStore, NEW);
        coreReachable = false;
        var submission = worker.submissionIds().next();
        worker.apply(submission, COMMANDS);

        adopt(workerStore, NEW);
        coreReachable = true;

        assertRefused(submit(submission), OLD, NEW);
        assertThat(sent).extracting(ForwardApplyRequest::incarnation).containsExactly(OLD, OLD);
    }

    /// Invariant: the tag is that of the content decided from. Red when: it is read from the position in the feed.
    @Test
    void submissionAfterTheFeedPositionWasDiscarded_carriesTheTagOfTheContent() {
        adopt(workerStore, OLD);
        adopt(coreStore, OLD);
        var applier = ReplicaApplier.replicaApplier(workerStore, 1_024L);

        assertThat(applier.discardPosition().tag()).isEqualTo(IncarnationTag.NONE);

        assertAdmitted(submit(worker.submissionIds().next()));
        assertThat(sent.getFirst().incarnation()).isEqualTo(OLD);
    }

    /// Invariant: the refusal ends the submission, not the caller: once the worker holds the core's content, a new submission passes. Red when:
    /// the core answers as if a newer write had won, or the new submission keeps the old tag.
    @Test
    void refusedSubmission_isNotSentAgain_andANewOneAfterTheMirrorIsInstalledPasses() {
        adopt(workerStore, OLD);
        adopt(coreStore, NEW);

        assertRefused(submit(worker.submissionIds().next()), OLD, NEW);
        assertThat(sent).hasSize(1);
        adopt(workerStore, NEW);

        assertAdmitted(submit(worker.submissionIds().next()));
        assertThat(sent).extracting(ForwardApplyRequest::incarnation).containsExactly(OLD, NEW);
    }

    /// Invariant: before the first incarnation a worker writes without a mirror. Red when: a worker waits for a mirror before it submits.
    @Test
    void workerWithoutAMirror_atACoreWithoutAnIncarnation_isAdmitted() {
        assertThat(workerStore.incarnationTag()).isEqualTo(IncarnationTag.NONE);

        assertAdmitted(worker.<Object> apply(COMMANDS).await(timeSpan(10).seconds()));
        assertThat(sent.getFirst().incarnation()).isEqualTo(IncarnationTag.NONE);
    }

    private Result<List<Object>> submit(CorrelationId submission) {
        return worker.<Object> apply(submission, COMMANDS).await(timeSpan(10).seconds());
    }

    private void assertAdmitted(Result<List<Object>> answer) {
        assertThat(answer).isEqualTo(Result.success(List.of("applied")));
        assertThat(submittedAtTheCore).containsExactly(sent.getLast().submissionId());
    }

    private void assertRefused(Result<List<Object>> answer, IncarnationTag submissionTag, IncarnationTag coreTag) {
        assertThat(answer).isEqualTo(IncarnationMismatch.incarnationMismatch(submissionTag, coreTag, coreStore.committedRevision()).result());
        assertThat(submittedAtTheCore).as("nothing reached the engine").isEmpty();
    }

    private void deliver(ForwardApplyRequest<KVCommand<AetherKey>> request) {
        if (coreReachable) {
            DhtAssembly.handleForwardApplyRequest(request, core, coreStore);
        }
    }

    /// As a restore commits it: the old incarnation is removed and the new one put in one batch.
    private void adopt(KVStore<AetherKey, AetherValue> store, IncarnationTag tag) {
        List<KVCommand<AetherKey>> restore = List.of(new KVCommand.Remove<>(ClusterIncarnationKey.SINGLETON),
                                                     new KVCommand.Put<>(ClusterIncarnationKey.SINGLETON,
                                                                         ClusterIncarnationValue.genesis(tag.lineageId(), tag.incarnationId())));

        slot++;
        store.processCommitted(store.createBatch(restore), slot);
        store.onPhaseCompleted(slot);
        assertThat(store.incarnationTag()).as("control: the store holds the incarnation").isEqualTo(tag);
    }

    @SuppressWarnings("unchecked")
    private static RabiaNode<KVCommand<AetherKey>> engine(NodeId self, ClusterNetwork network) {
        var node = (RabiaNode<KVCommand<AetherKey>>) mock(RabiaNode.class);

        when(node.self()).thenReturn(self);
        when(node.network()).thenReturn(network);
        when(node.submissionIds()).thenReturn(SubmissionIds.submissionIds());

        return node;
    }

    private static KVStore<AetherKey, AetherValue> store() {
        return new KVStore<>(MessageRouter.mutable(),
                             mock(Serializer.class),
                             mock(Deserializer.class),
                             ReplicaFilter.replicaFilter(),
                             ReplicaIncarnationSource.replicaIncarnationSource(),
                             CommitRing.DEFAULT_BUDGET_BYTES);
    }
}
