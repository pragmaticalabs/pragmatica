// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.aether.update.UnreadableDeploymentRecordTest.StoredField;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.aether.update.DeploymentError.SliceOwnershipConflict;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.update.DeploymentManagerImplStatusTest.commit;
import static org.pragmatica.aether.update.DeploymentManagerImplStatusTest.committingNode;
import static org.pragmatica.aether.update.DeploymentManagerImplStatusTest.stubDeserializer;
import static org.pragmatica.aether.update.DeploymentManagerImplStatusTest.stubSerializer;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.seedLeaderAndOwner;
import static org.pragmatica.aether.update.UnreadableDeploymentRecordTest.corrupt;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4328: a deployment record changes only by a transaction that the applier refuses unless the committed leader is the writing node and
/// the committed record is the one the command was built from.
///
/// Every race is forced the way consensus orders it: the late command is built from the record it read, the other command commits, and
/// only then does the late command reach the applier ([#beforeNextCommit]). Only consensus is faked; every command set is applied to the
/// store the manager reads, and all assertions are over committed values.
class DeploymentRecordFenceTest {
    private static final Version OLD = Version.version("1.0.0").unwrap();
    private static final Version NEW = Version.version("2.0.0").unwrap();
    private static final Artifact SLICE = Artifact.artifact("org.test:first-slice:2.0.0").unwrap();
    private static final ArtifactBase BASE = SLICE.base();
    private static final Version NEXT = Version.version("3.0.0").unwrap();
    private static final Artifact SECOND_SLICE = Artifact.artifact("org.test:second-slice:2.0.0").unwrap();
    private static final Artifact THIRD_SLICE = Artifact.artifact("org.test:third-slice:2.0.0").unwrap();
    private static final String BLUEPRINT = "org.test:my-app:1.0.0";
    private static final String BLUEPRINT_NEXT = "org.test:my-app:1.1.0";
    private static final String PREVIOUS_BLUEPRINT = "org.test:my-app:0.9.0";
    private static final String OTHER_BLUEPRINT = "org.test:other-app:1.0.0";
    private static final NodeId SUCCESSOR = NodeId.nodeId("node-2").unwrap();

    private final List<List<KVCommand<AetherKey>>> commandSets = new ArrayList<>();

    private Runnable beforeNextCommit = () -> {};

    private int answersToLose;
    private KVStore<AetherKey, AetherValue> kvStore;
    private DeploymentManager manager;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        // The running slices belong to the previous version of the blueprint, which declares them at the versions that run.
        publish(PREVIOUS_BLUEPRINT,
                BASE.withVersion(OLD),
                SECOND_SLICE.base().withVersion(OLD));
        publish(SLICE);
        commitTarget(BASE, OLD, PREVIOUS_BLUEPRINT);
        seedLeaderAndOwner(kvStore);
        manager = DeploymentManager.deploymentManager(racingNode(), kvStore);
        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));
    }

    @Nested
    class LateCommand {
        @Test
        void promote_rollbackCommitsFirst_staysRolledBack() {
            var id = succeeded(start()).deploymentId();

            beforeNextCommit(() -> succeeded(manager.rollback(id)));
            var late = manager.promote(id);

            assertEnded(id, DeploymentState.ROLLED_BACK, OLD);
            assertRefusedNaming(late, id, DeploymentState.ROLLED_BACK);
        }

        @Test
        void promote_completeCommitsFirst_staysCompleted() {
            var id = succeeded(start()).deploymentId();

            beforeNextCommit(() -> succeeded(manager.complete(id)));
            var late = manager.promote(id);

            assertEnded(id, DeploymentState.COMPLETED, NEW);
            assertRefusedNaming(late, id, DeploymentState.COMPLETED);
        }

        @Test
        void rollback_completeCommitsFirst_staysCompleted() {
            var id = succeeded(start()).deploymentId();

            beforeNextCommit(() -> succeeded(manager.complete(id)));
            var late = manager.rollback(id);

            assertEnded(id, DeploymentState.COMPLETED, NEW);
            assertRefusedNaming(late, id, DeploymentState.COMPLETED);
        }

        @Test
        void promote_otherPromoteCommitsFirst_refusedOnce_andTheNextOneIsBuiltFromTheCommittedRecord() {
            var id = succeeded(start()).deploymentId();

            beforeNextCommit(() -> succeeded(manager.promote(id)));
            var late = manager.promote(id);

            assertRefusedNaming(late, id, DeploymentState.PROMOTING);
            assertThat(succeeded(manager.complete(id)).state()).isEqualTo(DeploymentState.COMPLETED);
        }

        /// The target moves under the first submission, which allows a rebuild; the record changes under the rebuild. Each rebuild still
        /// expects the record the command was built from.
        @Test
        void rollback_targetMovesThenCompleteCommits_staysCompleted() {
            var id = succeeded(start()).deploymentId();

            beforeNextCommit(() -> {
                resizeTarget(4);
                beforeNextCommit(() -> succeeded(manager.complete(id)));
            });
            var late = manager.rollback(id);

            assertEnded(id, DeploymentState.COMPLETED, NEW);
            assertRefusedNaming(late, id, DeploymentState.COMPLETED);
        }

        @Test
        void rollback_onlyTheTargetMoves_isRebuiltAndCommits() {
            var id = succeeded(start()).deploymentId();

            beforeNextCommit(() -> resizeTarget(4));
            succeeded(manager.rollback(id));
            assertEnded(id, DeploymentState.ROLLED_BACK, OLD);
        }

        /// The winner is another manager over the same committed state, so only the refusal can tell this one that its view is stale.
        @Test
        void promote_anotherManagerCompletesFirst_refused_andTheViewFollowsTheCommittedRecord() {
            var id = succeeded(start()).deploymentId();
            var other = DeploymentManager.deploymentManager(committingNode(kvStore), kvStore);

            other.activate().await().onFailure(cause -> Assertions.fail(cause.message()));
            beforeNextCommit(() -> succeeded(other.complete(id)));
            var late = manager.promote(id);

            assertEnded(id, DeploymentState.COMPLETED, NEW);
            assertRefusedNaming(late, id, DeploymentState.COMPLETED);
            assertThat(manager.list()).as("an ended deployment is not listed").isEmpty();
        }

        /// The last allowed submission is refused by the record, so the answer is that refusal and not the invitation to send again.
        @Test
        void rollback_lastSubmissionLosesToComplete_namesTheStateFound() {
            var id = succeeded(start()).deploymentId();

            resizeUnderSubmissions(SliceTargetFence.MAX_REBUILDS, () -> succeeded(manager.complete(id)));
            var late = manager.rollback(id);

            assertEnded(id, DeploymentState.COMPLETED, NEW);
            assertRefusedNaming(late, id, DeploymentState.COMPLETED);
        }

        private void resizeUnderSubmissions(int remaining, Runnable last) {
            beforeNextCommit(() -> {
                if (remaining == 0) {
                    last.run();
                } else {
                    resizeTarget(10 + remaining);
                    resizeUnderSubmissions(remaining - 1, last);
                }
            });
        }

        private void assertRefusedNaming(Result<Deployment> late, String id, DeploymentState state) {
            assertThat(causeOf(late)).isInstanceOfSatisfying(DeploymentError.DeploymentChanged.class,
                                                             cause -> assertThat(cause.state()).isEqualTo(state.name()));
            assertThat(messageOf(late)).contains(id, state.name()).doesNotContain("retry the request");
            assertThat(manager.status(id).unwrap().state()).as("the view equals the committed record").isEqualTo(state);
        }
    }

    /// A command that arrives after the deployment ended is a conflict with its state, on the node that ended it and, once leadership moved,
    /// on a node that restored without it.
    @Nested
    class CommandAfterTheEnd {
        @Test
        void everyCommand_afterRollback_refusedNamingTheState() {
            var id = succeeded(start()).deploymentId();

            succeeded(manager.rollback(id));
            assertEveryCommandRefused(id, DeploymentState.ROLLED_BACK);
        }

        @Test
        void everyCommand_afterComplete_refusedNamingTheState() {
            var id = succeeded(start()).deploymentId();

            succeeded(manager.complete(id));
            assertEveryCommandRefused(id, DeploymentState.COMPLETED);
        }

        @Test
        void everyCommand_afterRollbackAndReassignment_refusedNamingTheState() {
            var id = succeeded(start()).deploymentId();

            succeeded(manager.rollback(id));
            manager.deactivate().await();
            manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));
            assertThat(manager.list()).as("the ended deployment is not restored").isEmpty();
            assertEveryCommandRefused(id, DeploymentState.ROLLED_BACK);
        }

        private void assertEveryCommandRefused(String id, DeploymentState state) {
            var record = committedRecord(id);

            commandSets.clear();
            List.of(manager.promote(id),
                    manager.rollback(id),
                    manager.complete(id))
                .forEach(refused -> assertRefusedInState(refused, id, state));
            assertThat(commandSets).as("nothing is submitted").isEmpty();
            assertThat(committedRecord(id)).isEqualTo(record);
        }

        private void assertRefusedInState(Result<Deployment> refused, String id, DeploymentState state) {
            assertThat(causeOf(refused)).isInstanceOfSatisfying(DeploymentError.InvalidTransition.class,
                                                                cause -> assertThat(cause.httpStatus()).isEqualTo(HttpStatus.CONFLICT));
            assertThat(messageOf(refused)).contains(id, state.name()).doesNotContain("retry the request");
        }
    }

    @Nested
    class DeposedNode {
        @Test
        void promote_successorCommittedAndApplied_refused() {
            assertRefusedAfterDeposition(id -> manager.promote(id));
        }

        @Test
        void complete_successorCommittedAndApplied_refused() {
            assertRefusedAfterDeposition(id -> manager.complete(id));
        }

        @Test
        void rollback_successorCommittedAndApplied_refused() {
            assertRefusedAfterDeposition(id -> manager.rollback(id));
        }

        @Test
        void start_successorCommittedAndApplied_refused() {
            commitLeader(SUCCESSOR);
            assertThat(causeOf(start())).isEqualTo(DeploymentError.General.NOT_ASSIGNED);
            assertThat(activeRecords()).isEmpty();
            assertThat(committedTarget().currentVersion()).isEqualTo(OLD);
        }

        /// The successor commits while the deposed node's command is on its way: the applier refuses it, and the rebuild does not
        /// adopt the successor's leadership.
        @Test
        void promote_successorCommitsFirst_refused() {
            var id = succeeded(start()).deploymentId();
            var before = committedRecord(id);

            beforeNextCommit(() -> commitLeader(SUCCESSOR));
            assertThat(causeOf(manager.promote(id))).isEqualTo(DeploymentError.General.NOT_ASSIGNED);
            assertThat(committedRecord(id)).isEqualTo(before);
        }

        /// The answer is lost while the successor commits. The command may still have been written, so the answer is the unknown outcome and
        /// not the "not assigned" that promises nothing was.
        @Test
        void promote_answerLostWhileTheSuccessorCommits_isAnUnknownOutcome() {
            assertUnknownAfterDeposition(id -> manager.promote(id));
        }

        @Test
        void complete_answerLostWhileTheSuccessorCommits_isAnUnknownOutcome() {
            assertUnknownAfterDeposition(id -> manager.complete(id));
        }

        @Test
        void rollback_answerLostWhileTheSuccessorCommits_isAnUnknownOutcome() {
            assertUnknownAfterDeposition(id -> manager.rollback(id));
        }

        @Test
        void start_answerLostWhileTheSuccessorCommits_isAnUnknownOutcome() {
            loseTheNextAnswerToTheSuccessor();
            assertThat(causeOf(start())).isInstanceOf(DeploymentError.ConsensusFailure.class);
        }

        private void assertUnknownAfterDeposition(java.util.function.Function<String, Result<Deployment>> command) {
            var id = succeeded(start()).deploymentId();

            loseTheNextAnswerToTheSuccessor();
            assertThat(causeOf(command.apply(id))).isInstanceOf(DeploymentError.ConsensusFailure.class);
        }

        private void loseTheNextAnswerToTheSuccessor() {
            beforeNextCommit(() -> commitLeader(SUCCESSOR));
            answersToLose = 1;
        }

        private void assertRefusedAfterDeposition(java.util.function.Function<String, Result<Deployment>> command) {
            var id = succeeded(start()).deploymentId();
            var before = committedRecord(id);
            var routing = kvStore.get(VersionRoutingKey.versionRoutingKey(BASE));

            commitLeader(SUCCESSOR);
            assertThat(causeOf(command.apply(id))).isEqualTo(DeploymentError.General.NOT_ASSIGNED);
            assertThat(committedRecord(id)).isEqualTo(before);
            assertThat(kvStore.get(VersionRoutingKey.versionRoutingKey(BASE))).isEqualTo(routing);
            assertThat(committedTarget().currentVersion()).isEqualTo(NEW);
        }
    }

    @Nested
    class InterleavedStarts {
        @Test
        void start_otherStartOfTheBlueprintCommitsFirst_leavesOneActiveDeployment() {
            beforeNextCommit(() -> succeeded(start()));
            var loser = start();

            assertThat(activeRecords()).hasSize(1);
            assertThat(loser.isFailure()).as("the losing start is refused").isTrue();
            assertThat(messageOf(loser)).contains(activeRecords().getFirst().deploymentId())
                      .doesNotContain("retry the request");
        }

        /// The republish leaves the two starts without a common slice, so neither the routing nor a target makes them exclude each other.
        @Test
        void start_republishWithOtherSlicesAndItsStartCommitFirst_leavesOneActiveDeployment() {
            commitTarget(SECOND_SLICE.base(), OLD, PREVIOUS_BLUEPRINT);
            beforeNextCommit(() -> {
                publish(SECOND_SLICE);
                succeeded(start());
            });
            var loser = start();

            assertThat(activeRecords()).hasSize(1);
            assertThat(causeOf(loser)).isInstanceOf(DeploymentError.DeploymentAlreadyExists.class);
        }

        @Test
        void start_republishWithOtherSlicesCommitsFirst_refused() {
            commitTarget(SECOND_SLICE.base(), OLD, PREVIOUS_BLUEPRINT);
            beforeNextCommit(() -> publish(SECOND_SLICE));
            var late = start();

            assertThat(causeOf(late)).isInstanceOf(DeploymentError.StartBasisChanged.class);
            assertThat(messageOf(late)).doesNotContain("retry the request");
            assertThat(activeRecords()).isEmpty();
            assertThat(committedTarget().currentVersion()).isEqualTo(OLD);
        }

        @Test
        void start_republishNamingAnotherVersionCommitsFirst_refused() {
            beforeNextCommit(() -> publish(BASE.withVersion(NEXT)));
            assertThat(causeOf(start())).isInstanceOf(DeploymentError.StartBasisChanged.class);
            assertThat(activeRecords()).isEmpty();
            assertThat(committedTarget().currentVersion()).isEqualTo(OLD);
        }

        /// A start that survived this would record 1.0.0 as the version to roll back to, while 3.0.0 is what runs.
        @Test
        void start_otherDeploymentRunsToCompletionFirst_refused() {
            beforeNextCommit(() -> {
                publish(BASE.withVersion(NEXT));
                succeeded(manager.complete(succeeded(start(NEXT)).deploymentId()));
            });
            assertThat(causeOf(start())).isInstanceOf(DeploymentError.StartBasisChanged.class);
            assertThat(activeRecords()).isEmpty();
            assertThat(committedTarget().currentVersion()).isEqualTo(NEXT);
        }

        /// The only slice left to change gets its target, at the blueprint's version, while the start is on its way. Nothing is left to roll
        /// out, and the version named is the one that runs.
        @Test
        void start_lastChangedSliceReachesItsVersionFirst_refusedAsTheRunningVersion() {
            commitTarget(BASE, NEW);
            publish(SLICE, SECOND_SLICE);
            beforeNextCommit(() -> commitTarget(SECOND_SLICE.base(), NEW));
            assertThat(causeOf(start())).isInstanceOf(DeploymentError.SameVersionDeployment.class);
            assertThat(activeRecords()).isEmpty();
        }

        @Test
        void start_anotherSliceMovesFirst_refusedNamingThatSliceAndItsVersion() {
            commitTarget(SECOND_SLICE.base(), OLD);
            publish(SLICE, SECOND_SLICE);
            beforeNextCommit(() -> commitTarget(SECOND_SLICE.base(), NEXT));
            var late = start();

            assertThat(causeOf(late)).isInstanceOf(DeploymentError.StartBasisChanged.class);
            assertThat(messageOf(late)).contains(SECOND_SLICE.base().asString(),
                                                 NEXT.withQualifier());
        }
    }

    /// Two starts of different blueprint coordinates overlap when they share a slice or are versions of one blueprint. In each race the
    /// late start has passed its first check before the other one commits.
    @Nested
    class OverlappingStarts {
        /// The shared slice already runs the version both blueprints name, so the first start leaves the late one's basis as it was. The other
        /// blueprint takes the shared slice before it starts, so the late start is refused for its owner: the write is built before the overlap
        /// is checked. The overlap itself is what refuses another version of the same blueprint.
        @Test
        void start_otherBlueprintSharingAnUnchangedSliceCommitsFirst_refusedNamingIt() {
            shareAnUnchangedSliceWith(OTHER_BLUEPRINT);
            commitTarget(SECOND_SLICE.base(), OLD, OTHER_BLUEPRINT);
            beforeNextCommit(() -> {
                commitTarget(THIRD_SLICE.base(), NEW, OTHER_BLUEPRINT);
                succeeded(start(OTHER_BLUEPRINT, NEW));
            });
            var refusal = causeOf(start());

            assertThat(activeRecords()).extracting(DeploymentValue::blueprintId).containsExactly(OTHER_BLUEPRINT);
            assertThat(refusal).isEqualTo(SliceOwnershipConflict.sliceOwnershipConflict(BlueprintId.blueprintId(BLUEPRINT).unwrap(),
                                                                                        Map.of(THIRD_SLICE.base(),
                                                                                               BlueprintId.blueprintId(OTHER_BLUEPRINT).unwrap())));
            assertThat(committedTarget().currentVersion()).isEqualTo(OLD);
        }

        @Test
        void start_otherVersionSharingAnUnchangedSliceCommitsFirst_refusedNamingIt() {
            shareAnUnchangedSliceWith(BLUEPRINT_NEXT);
            assertLateStartRefusedFor(BLUEPRINT_NEXT,
                                      () -> {});
        }

        @Test
        void start_otherVersionWithOtherSlicesCommitsFirst_rebuildIsRefusedNamingIt() {
            commitTarget(SECOND_SLICE.base(), OLD, PREVIOUS_BLUEPRINT);
            publish(BLUEPRINT_NEXT, SECOND_SLICE);
            assertLateStartRefusedFor(BLUEPRINT_NEXT, () -> resizeTarget(5));
        }

        /// The one overlap that is allowed: nothing the late start wrote or witnessed has changed, so it is not rebuilt and not checked
        /// again. `DisjointRolloutsTest` (aether/node) shows that the two rollouts do each other no harm.
        @Test
        void start_otherVersionWithOtherSlicesCommitsFirst_bothCommit() {
            commitTarget(SECOND_SLICE.base(), OLD, PREVIOUS_BLUEPRINT);
            publish(BLUEPRINT_NEXT, SECOND_SLICE);
            beforeNextCommit(() -> succeeded(start(BLUEPRINT_NEXT, NEW)));
            start();
            assertThat(activeRecords()).extracting(DeploymentValue::blueprintId)
                      .as("the exception in unified-deploy-spec.md 11.1 and management-api.md describes both committing; one active deployment here makes it stale")
                      .containsExactlyInAnyOrder(BLUEPRINT, BLUEPRINT_NEXT);
        }

        @Test
        void start_whileAnotherVersionWithOtherSlicesIsActive_refusedNamingIt() {
            commitTarget(SECOND_SLICE.base(), OLD, PREVIOUS_BLUEPRINT);
            publish(BLUEPRINT_NEXT, SECOND_SLICE);
            var holder = succeeded(start(BLUEPRINT_NEXT, NEW));

            assertRefusedFor(start(), BLUEPRINT_NEXT);
            assertThat(commandSets).as("refused before anything is submitted").hasSize(1);
            succeeded(manager.complete(holder.deploymentId()));
            succeeded(start());
        }

        /// The version overlap is checked before the blueprint is looked up: the answer names the active deployment, not a missing blueprint,
        /// and does not wait for one to appear.
        @Test
        void start_unpublishedVersionWhileAnotherIsActive_refusedNamingTheActiveOne() {
            succeeded(start());
            assertRefusedFor(start(BLUEPRINT_NEXT, NEXT), BLUEPRINT);
        }

        private void shareAnUnchangedSliceWith(String otherBlueprint) {
            commitTarget(SECOND_SLICE.base(), OLD, PREVIOUS_BLUEPRINT);
            commitTarget(THIRD_SLICE.base(), NEW);
            publish(SLICE, THIRD_SLICE);
            publish(otherBlueprint, SECOND_SLICE, THIRD_SLICE);
        }

        private void assertLateStartRefusedFor(String otherBlueprint, Runnable afterTheOtherStart) {
            beforeNextCommit(() -> {
                succeeded(start(otherBlueprint, NEW));
                afterTheOtherStart.run();
            });
            assertRefusedFor(start(), otherBlueprint);
            assertThat(committedTarget().currentVersion()).isEqualTo(OLD);
        }

        private void assertRefusedFor(Result<Deployment> refused, String holdingBlueprint) {
            assertThat(activeRecords()).extracting(DeploymentValue::blueprintId).containsExactly(holdingBlueprint);
            assertThat(causeOf(refused)).isEqualTo(DeploymentError.DeploymentAlreadyExists.deploymentAlreadyExists(holdingBlueprint,
                                                                                                                   activeRecords().getFirst()
                                                                                                                                .deploymentId(),
                                                                                                                   DeploymentState.valueOf(activeRecords().getFirst()
                                                                                                                                                        .state())));
        }
    }

    /// A record that cannot be read back is ended by a rollback under the same fence as any other record, and holds its slices against a
    /// start on every submission, not only on the first check.
    @Nested
    class UnreadableRecord {
        @Test
        void rollback_successorCommittedAndApplied_refused() {
            var id = startUnreadable();

            commitLeader(SUCCESSOR);
            var before = kvStore.snapshot();

            assertThat(causeOf(manager.rollback(id))).isEqualTo(DeploymentError.General.NOT_ASSIGNED);
            assertThat(kvStore.snapshot()).isEqualTo(before);
        }

        @Test
        void rollback_otherRollbackCommitsFirst_refusedNamingTheStateFound() {
            var id = startUnreadable();

            beforeNextCommit(() -> succeeded(manager.rollback(id)));
            var late = causeOf(manager.rollback(id));

            assertThat(late).isEqualTo(DeploymentError.DeploymentChanged.deploymentChanged(id,
                                                                                           DeploymentState.ROLLED_BACK.name(),
                                                                                           committedRecord(id).routing()));
            assertEnded(id, DeploymentState.ROLLED_BACK, OLD);
        }

        @Test
        void start_unreadableRolloutOfASharedSliceCommitsFirst_refusedNamingIt() {
            commitTarget(SECOND_SLICE.base(), OLD, OTHER_BLUEPRINT);
            commitTarget(THIRD_SLICE.base(), NEW);
            publish(SLICE, THIRD_SLICE);
            publish(OTHER_BLUEPRINT, SECOND_SLICE, THIRD_SLICE);
            beforeNextCommit(this::startUnreadablyAsTheOwnerForTheMoment);
            var refusal = causeOf(start());

            assertThat(refusal).isInstanceOf(DeploymentError.DeploymentUnreadable.class);
            assertThat(activeRecords()).extracting(DeploymentValue::blueprintId).containsExactly(OTHER_BLUEPRINT);
            assertThat(refusal.message()).contains(activeRecords().getFirst().deploymentId());
            assertThat(committedTarget().currentVersion()).isEqualTo(OLD);
        }

        /// A slice has one owner, so the other blueprint holds the shared slice only while its rollout is started.
        private void startUnreadablyAsTheOwnerForTheMoment() {
            commitTarget(THIRD_SLICE.base(), NEW, OTHER_BLUEPRINT);
            makeUnreadable(succeeded(start(OTHER_BLUEPRINT, NEW)).deploymentId());
            commitTarget(THIRD_SLICE.base(), NEW);
        }

        private String startUnreadable() {
            var id = succeeded(start()).deploymentId();

            makeUnreadable(id);

            return id;
        }

        private void makeUnreadable(String id) {
            commit(kvStore,
                   List.of(new KVCommand.Put<AetherKey, AetherValue>(DeploymentKey.deploymentKey(id),
                                                                     corrupt(committedRecord(id), StoredField.ROUTING))));
        }
    }

    /// A start whose apply is reported failed may still commit afterwards. From then on it is the blueprint's active deployment, so the
    /// manager that started it must operate it like any other.
    @Nested
    class StartCommittedAfterItsFailure {
        @Test
        void promote_isBuiltFromTheCommittedRecord() {
            var id = startCommittingLate();

            assertThat(succeeded(manager.promote(id)).state()).isEqualTo(DeploymentState.PROMOTING);
            assertThat(committedRecord(id).state()).isEqualTo(DeploymentState.PROMOTING.name());
        }

        @Test
        void rollback_endsIt() {
            var id = startCommittingLate();

            succeeded(manager.rollback(id));
            assertEnded(id, DeploymentState.ROLLED_BACK, OLD);
        }

        @Test
        void complete_endsIt() {
            var id = startCommittingLate();

            succeeded(manager.complete(id));
            assertEnded(id, DeploymentState.COMPLETED, NEW);
        }

        @Test
        void list_showsIt() {
            var id = startCommittingLate();

            assertThat(manager.list()).extracting(Deployment::deploymentId).containsExactly(id);
        }

        @Test
        void activeRouting_followsIt() {
            startCommittingLate();
            assertThat(manager.activeRouting(BASE).map(DeploymentManager.ActiveRouting::newVersion).or(OLD)).isEqualTo(NEW);
        }

        @Test
        void start_ofTheSameBlueprint_isRefusedNamingIt_andTheNamedDeploymentCanBeRolledBack() {
            var id = startCommittingLate();

            assertThat(messageOf(start())).contains(id);
            succeeded(manager.rollback(id));
            succeeded(start());
        }

        @Test
        void neverCommitted_isUnknown_andTheBlueprintCanBeStarted() {
            var id = startReportedFailed();

            assertThat(causeOf(manager.promote(id))).isInstanceOf(DeploymentError.DeploymentNotFound.class);
            assertThat(manager.list()).isEmpty();
            succeeded(start());
        }

        @Test
        void committedWhilePassive_isNotListedUntilActivation() {
            var id = startReportedFailed();

            manager.deactivate().await();
            commit(kvStore, commandSets.getLast());
            assertThat(manager.list()).isEmpty();
            manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));
            assertThat(manager.list()).extracting(Deployment::deploymentId).containsExactly(id);
        }

        @Test
        void committedAfterTheNextActivation_isOperable() {
            var id = startReportedFailed();

            manager.deactivate().await();
            manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));
            commit(kvStore, commandSets.getLast());
            succeeded(manager.rollback(id));
            assertEnded(id, DeploymentState.ROLLED_BACK, OLD);
        }

        private String startCommittingLate() {
            var id = startReportedFailed();

            commit(kvStore, commandSets.getLast());
            assertThat(committedRecord(id).state()).as("the start committed after its failure")
                      .isEqualTo(DeploymentState.DEPLOYED.name());

            return id;
        }

        private String startReportedFailed() {
            answersToLose = 1;
            assertThat(causeOf(start())).isInstanceOf(DeploymentError.ConsensusFailure.class);
            assertThat(activeRecords()).as("nothing is committed yet").isEmpty();

            return submittedDeploymentId();
        }

        private String submittedDeploymentId() {
            return commandSets.getLast()
                              .stream()
                              .filter(KVCommand.LeaderTransaction.class::isInstance)
                              .map(command -> (KVCommand.LeaderTransaction<?, ?>) command)
                              .flatMap(transaction -> transaction.mutations()
                                                                 .stream()
                                                                 .map(mutation -> (Object) mutation.key()))
                              .filter(DeploymentKey.class::isInstance)
                              .map(key -> ((DeploymentKey) key).deploymentId())
                              .findFirst()
                              .orElseThrow();
        }
    }

    private void assertEnded(String id, DeploymentState state, Version target) {
        assertThat(committedRecord(id).state()).isEqualTo(state.name());
        assertThat(kvStore.get(VersionRoutingKey.versionRoutingKey(BASE)).isEmpty()).as("no routing entry").isTrue();
        assertThat(committedTarget().currentVersion()).isEqualTo(target);
    }

    private Result<Deployment> start() {
        return start(NEW);
    }

    private Result<Deployment> start(Version version) {
        return start(BLUEPRINT, version);
    }

    private Result<Deployment> start(String blueprintId, Version version) {
        return manager.start(blueprintId,
                             version,
                             DeploymentStrategy.BLUE_GREEN,
                             new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()),
                             HealthThresholds.DEFAULT,
                             CleanupPolicy.GRACE_PERIOD,
                             3);
    }

    private void publish(Artifact... slices) {
        publish(BLUEPRINT, slices);
    }

    private void publish(String blueprintId, Artifact... slices) {
        var resolved = List.of(slices)
                           .stream()
                           .map(slice -> ResolvedSlice.resolvedSlice(slice, 3, false).unwrap())
                           .toList();
        var blueprint = ExpandedBlueprint.expandedBlueprint(BlueprintId.blueprintId(blueprintId).unwrap(),
                                                            resolved);

        commit(kvStore,
               List.of(new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(blueprint.id()),
                                                                 RolloutFixture.recordUsingNothingDurable(blueprint, 1L))));
    }

    private void commitTarget(ArtifactBase base, Version version) {
        commitTarget(base, version, BLUEPRINT);
    }

    /// A rollout changes only a target that names a version of its blueprint.
    private void commitTarget(ArtifactBase base, Version version, String owner) {
        putTarget(base,
                  SliceTargetValue.sliceTargetValue(version,
                                                    3,
                                                    BlueprintId.blueprintId(owner).unwrap()));
    }

    private void resizeTarget(int instances) {
        putTarget(BASE, committedTarget().withInstances(instances));
    }

    private void putTarget(ArtifactBase base, SliceTargetValue target) {
        commit(kvStore,
               List.of(new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(base), target)));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader(NodeId leader) {
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                               new LeaderValue(leader, 2)))));
    }

    private DeploymentValue committedRecord(String id) {
        return (DeploymentValue) kvStore.get(DeploymentKey.deploymentKey(id))
                                        .unwrap();
    }

    private SliceTargetValue committedTarget() {
        return (SliceTargetValue) kvStore.get(SliceTargetKey.sliceTargetKey(BASE))
                                         .unwrap();
    }

    private List<DeploymentValue> activeRecords() {
        var active = new ArrayList<DeploymentValue>();

        kvStore.forEach(DeploymentKey.class, DeploymentValue.class, (_, value) -> active.add(value));
        active.removeIf(value -> DeploymentState.valueOf(value.state()).isTerminal());

        return active;
    }

    private static Deployment succeeded(Result<Deployment> result) {
        return result.fold(cause -> Assertions.<Deployment> fail(cause.message()), deployment -> deployment);
    }

    private static String messageOf(Result<Deployment> result) {
        return causeOf(result).message();
    }

    private static Cause causeOf(Result<Deployment> result) {
        return result.fold(cause -> cause,
                           deployment -> Assertions.<Cause> fail("Unexpected success: " + deployment));
    }

    /// Runs `other` once, between the next command set being built and being applied.
    private void beforeNextCommit(Runnable other) {
        beforeNextCommit = () -> {
            beforeNextCommit = () -> {};
            other.run();
        };
    }

    @SuppressWarnings("unchecked")
    private RabiaNode<KVCommand<AetherKey>> racingNode() {
        var committing = committingNode(kvStore);

        return (RabiaNode<KVCommand<AetherKey>>) Proxy.newProxyInstance(RabiaNode.class.getClassLoader(),
                                                                        new Class[]{RabiaNode.class},
                                                                        (_, method, args) -> raced(committing,
                                                                                                   method,
                                                                                                   args));
    }

    @SuppressWarnings("unchecked")
    private Object raced(RabiaNode<KVCommand<AetherKey>> committing, Method method, Object[] args) throws Throwable {
        if ("apply".equals(method.getName())) {
            beforeNextCommit.run();
            commandSets.add(List.copyOf((List<KVCommand<AetherKey>>) args[0]));
            if (answersToLose > 0) {
                answersToLose--;

                return new CoreError.Timeout("the command set is still in flight").promise();
            }
        }

        try {
            return method.invoke(committing, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
