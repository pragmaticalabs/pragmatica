// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.BlueprintService;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.SliceManifest;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaMigrationLockValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.FsmWarningValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementOperationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.PlacementOperationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionEpochValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaMigrationLockKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.FsmWarningKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AdmissionEpochKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CommunityKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CommunityPlacementOperationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodePlacementKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicPublisherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodePlacementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaReach;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicPublisherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicTier;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.aether.slice.repository.Location;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.node;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.publish;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;


/// #4049: what a new leader rebuilds from the store decides the same as what the old leader held in memory. Each state is built twice by
/// the same inputs; one harness keeps the model that lived through them, the other loses it and rebuilds from the committed rows.
///
/// The comparison walks every field of [ClusterModel] by reflection, so a field added later is compared unless [#HARMLESS] names it with
/// the reason it may differ. The commands are compared whole: kind, key, expected value and new value of every mutation, and every guard.
class RebuildEquivalenceTest {
    private static final List<NodeId> CORES = List.of(CORE_1, CORE_2, CORE_3);
    private static final Artifact ORDERS_V3 = artifact("org.example:orders:3.0.0");
    private static final Artifact ORDERS_OLD = artifact("org.example:orders:0.9.0");
    private static final BlueprintId OTHER = blueprintId("org.example:other:1.0.0");
    private static final BlueprintId OTHER_NEXT = blueprintId("org.example:other:2.0.0");
    private static final Artifact BILLING_NEXT = artifact("org.example:billing:7.0.0");
    private static final Artifact BILLING_FAILING = artifact("org.example:billing:8.0.0");
    private static final long ONE_HOUR_MS = 3_600_000L;
    private static final String BILLING_NEXT_DSL = """
            id = "org.example:app:1.0.0"

            [[slices]]
            artifact = "org.example:billing:7.0.0"
            instances = 3
            """;
    private static final String ONE_SLICE_DSL = """
            id = "org.example:app:%s"

            [[slices]]
            artifact = "%s"
            instances = 3
            """;
    /// The slice jars that [#recordedBy] publishes.
    @TempDir
    static Path jars;
    /// Only OTHER declares it.
    private static final Artifact UNSHARED = artifact("org.example:unshared:1.0.0");
    private static final List<Artifact> SLICES = List.of(ORDERS_OLD, ORDERS, ORDERS_V2, ORDERS_V3, BILLING);
    private static final NodeId WORKER = NodeId.nodeId("worker-1").unwrap();

    private static final ResourceAddress TOPIC = ResourceAddress.resourceAddress("org.example", "orders", "1.0.0").unwrap();

    private static final MethodName ON_ORDER = MethodName.methodName("onOrder").unwrap();
    private static final long SUCCESSOR_VIEW = 2L;
    private static final Generation NEW_GENERATION = new Generation(SUCCESSOR_VIEW, 0L);
    private static final int SETTLED = 12;
    private static final int LONG_ENOUGH = 40;
    /// An operator's community id: `<source>-w-<number>` is reserved for derived communities.
    private static final String PLACED_COMMUNITY = "pool-a";

    /// A whole config, because the parser refuses a fragment and a refused text reads as no policy.
    private static final String COMMUNITY_TOML = """
        config_version = "1.0.0"
        [cluster]
        name = "test"
        version = "1.0.0"
        [source.fixture-cores]
        type = "forge"
        [source.fixture-cores.core]
        count = 3
        [source.source-1]
        type = "forge"
        [source.source-1.worker]
        count = 0
        [community_policy]
        max_size = 7
        [community.%s]
        target_size = 1
        [community.%s.placement.l0]
        source = "source-1"
        minimum = 0
        weight = 1
        """.formatted(PLACED_COMMUNITY, PLACED_COMMUNITY);

    /// The fields that may differ, each with its reason.
    private static final Map<String, String> HARMLESS = Map.ofEntries(Map.entry("incarnationStart",
                                                                                "the clock of this incarnation: it starts at the rebuild"),
                                                                      Map.entry("tickCount",
                                                                                "counts the ticks of this incarnation"),
                                                                      Map.entry("txSeq",
                                                                                "numbers the submissions of one incarnation; a correlation id names the incarnation too"),
                                                                      Map.entry("genCounter",
                                                                                "a generation orders by the leader's view first (AetherValue.Generation), and the successor's view is higher"),
                                                                      Map.entry("submitted",
                                                                                "the submissions in flight belong to the old leader; the settled rows are compared"),
                                                                      Map.entry("sampledAfterRebuild",
                                                                                "false until the first seam sample after the rebuild (R-2.11)"),
                                                                      Map.entry("fresh",
                                                                                "the warning evidence of this incarnation, empty at the rebuild (#3274, rule O)"),
                                                                      Map.entry("orphanTargets",
                                                                                "the two-tick clock of an orphan target starts again at the rebuild"),
                                                                      Map.entry("orphanTargetScanTick",
                                                                                "the tick of the last orphan scan, in this incarnation's count"),
                                                                      Map.entry("ownerByBase",
                                                                                "the last blueprint indexed, so the snapshot order decides; read only for a base whose committed target names no owner (Blueprints.java:308) or an owner that no longer declares it (:330)"),
                                                                      Map.entry("applyClocks",
                                                                                "a leader change restarts the apply deadline clock by design (Deadlines.java:23, L-21); read only at Deadlines.java:123"),
                                                                      Map.entry("admittedAt",
                                                                                "read only at Divergence.java:86, inside a max with incarnationStart, which is later for the successor: a full T starts again"),
                                                                      Map.entry("livenessSince",
                                                                                "the liveness window of a listed core starts again at the rebuild (R-2.11 (b)); read only at Liveness.java:84, which it can only delay"),
                                                                      Map.entry("joined",
                                                                                "joins seen after the rebuild only, by design (R-2.11, D-4 (ii)); read at Departures.java:28, DepartureFlow.java:366 and Liveness.java:119, each only for a node with a DEPARTED record"),
                                                                      Map.entry("inherited",
                                                                                "the DEPARTED records found at the rebuild (H-1); read only at Joins.java:498: evidence re-admits a worker the old leader itself recorded, by design"),
                                                                      Map.entry("announcementSeenAt",
                                                                                "when this leader heard each community, empty at the rebuild by design (R-2.14c, R-2.15); read only at Absence.java:193: no worker is judged absent before its governor is heard"),
                                                                      Map.entry("unjudgeableWarned",
                                                                                "W1: the worker class is reported unjudgeable at each takeover; pinned by w1_takeoverWithWorkers_raisesTheUnjudgeableWarningUntilTheGovernorIsHeard"),
                                                                      Map.entry("activationWrites",
                                                                                "numbers the activation windows of one incarnation; read only at Communities.java:87 and compared at :108 with a draft of the same incarnation"),
                                                                      Map.entry("schemaDispatchedAt",
                                                                                "the successor dispatches a pending migration again and stamps it (#2773); read only at Schemas.java:206, the start of the quiet time"),
                                                                      Map.entry("drainReplacements",
                                                                                "leader memory; decides only the count held for the old version of a rollout (Drains.heldOld): a takeover before the replacement is ACTIVE holds one more old instance for each waiting original, never one fewer; pinned by GapDrainTest.rollout_leaderChangesBeforeTheReplacementIsActive_oneMoreOldInstanceIsKept_untilTheRolloutEnds"),
                                                                      Map.entry("drainStarted",
                                                                                "when this leader started the loop of a draining node; read only at Drains.overdue: a takeover counts the drain's deadline again, so a held drain ends later, never earlier"));

    /// The fields of which only a part may differ: what is compared of them.
    private static final Map<String, UnaryOperator<Object>> COMPARED_PART = Map.of("leader",
                                                                                   RebuildEquivalenceTest::leaderNode,
                                                                                   "membership",
                                                                                   RebuildEquivalenceTest::underOneLeader,
                                                                                   "seenAt",
                                                                                   RebuildEquivalenceTest::pairsOnly,
                                                                                   "timers",
                                                                                   RebuildEquivalenceTest::withoutExtraPasses,
                                                                                   "openText",
                                                                                   RebuildEquivalenceTest::withoutUnjudgeable,
                                                                                   "closeText",
                                                                                   RebuildEquivalenceTest::withoutUnjudgeable,
                                                                                   "warningRows",
                                                                                   RebuildEquivalenceTest::withoutUnjudgeable);

    /// The old leader's write commits on one side and is lost on the other, so the rows differ until the successor has written it again: only
    /// the rows both settle in are compared. For [State#DELETE_PENDING] the models are compared too.
    private static final Set<State> WRITE_LOST = Set.of(State.GOALS_IN_FLIGHT,
                                                        State.TARGETS_IN_FLIGHT,
                                                        State.DEPARTURE_IN_FLIGHT,
                                                        State.CLEANUP_LOST);

    /// F2: two open deploys of one app and no committed target. The successor does not end where the old leader does, so these are pinned by
    /// [#f2_takeoverBeforeTheFirstTargetOfTwoDeploys_runsTheLowerBlueprintId] and left out of the general comparison.
    private static final Set<State> TWO_OPEN_DEPLOYS = Set.of(State.NEWER_LAST_IN_FLIGHT, State.OLDER_LAST_IN_FLIGHT);

    /// The fields that stay empty in every state here, so the comparison says nothing about them.
    private static final Set<String> NEVER_FILLED = Set.of(
    // Work queued inside a step or waiting for a commit, empty once a state is drained.
    "inPass",
                                                           "reconcileQueued",
                                                           "flushQueued",
                                                           "auditDue",
                                                           "joinWarningsDue",
                                                           "warningsDirty",
                                                           "artifactIntents",
                                                           "goalIntents",
                                                           "outbox",
                                                           "parked",
                                                           "parkedOps",
    // Warning episodes this leader opened, and what it keeps to close them: no state raises these warnings.
                                                           "applyDeadlineWarned",
                                                           "emptyAudienceWarned",
                                                           "growthBlocked",
                                                           "invalidPlacementWarned",
                                                           "noPolicyWarned",
                                                           "retryExhaustedWarned",
                                                           "schemaStalledWarned",
                                                           "schemaUnknownWarned",
                                                           "suppressedWarned",
                                                           "unmatchedWarned",
                                                           "unplacedWarned",
                                                           "closeText",
                                                           "withheldBlocked",
    // Clocks, counters and observations of this leader for conditions no state reaches.
                                                           "absentSince",
                                                           "activationDeadline",
                                                           "assignmentRefusals",
                                                           "exclusionEndReasons",
                                                           "imbalancedTicks",
                                                           "livenessVetoed",
                                                           "orphanTargets",
                                                           "pendingJoins",
                                                           "redriveAt",
                                                           "reissues",
                                                           "retryAt",
                                                           "unnotifiedAttempts",
    // Derived from committed rows (`Indexer`), and a gap of this test: no state ends with such a pair.
                                                           "failedPairs",
                                                           "stray",
    // Filled only by a rebuild, and [#HARMLESS] says why it may differ.
                                                           "inherited",
    // Failure departures (#4434): no state delivers a suspicion report, and a rebuild starts with an empty tally and a free slot by design.
                                                           "suspicions",
                                                           "unplannedInFlight",
    // Written by a test hook only.
                                                           "unforeseenJoins",
    // Declared and copied, but no code writes it.
                                                           "blockingSchemasByOwner");

    // -- the states ------------------------------------------------------------------------------------------------
    private enum State {
        PUBLISHED(RebuildEquivalenceTest::published),
        LOADING_ON_ONE_NODE(RebuildEquivalenceTest::loadingOnOneNode),
        RUNNING(RebuildEquivalenceTest::running),
        FAILED_ONCE(RebuildEquivalenceTest::failedOnce),
        ROLLED_BACK(RebuildEquivalenceTest::rolledBack),
        UNRESPONSIVE(RebuildEquivalenceTest::unresponsive),
        SCALED(RebuildEquivalenceTest::scaled),
        REGISTERED(RebuildEquivalenceTest::registered),
        OLDER_REGISTERED(RebuildEquivalenceTest::olderRegistered),
        UPGRADED(RebuildEquivalenceTest::upgraded),
        DOWNGRADED(RebuildEquivalenceTest::downgraded),
        ROLLOUT_STARTED(RebuildEquivalenceTest::rolloutStarted),
        ROLLOUT_HALF_WAY(RebuildEquivalenceTest::rolloutHalfWay),
        DRAINING(RebuildEquivalenceTest::draining),
        DRAINED(RebuildEquivalenceTest::drained),
        NODE_GONE(RebuildEquivalenceTest::nodeGone),
        DELETE_PENDING(RebuildEquivalenceTest::deletePending),
        DELETED_STILL_UNLOADING(RebuildEquivalenceTest::deletedStillUnloading),
        DELETED(RebuildEquivalenceTest::deleted),
        SCHEMA_PENDING(RebuildEquivalenceTest::schemaPending),
        SCHEMA_FAILED(RebuildEquivalenceTest::schemaFailed),
        NODE_ROWS(RebuildEquivalenceTest::nodeRows),
        WORKERS(RebuildEquivalenceTest::workers),
        WORKER_GONE(RebuildEquivalenceTest::workerGone),
        OTHER_ROWS(RebuildEquivalenceTest::otherRows),
        DECLARED_ROUTES(RebuildEquivalenceTest::declaredRoutes),
        GOALS_IN_FLIGHT(RebuildEquivalenceTest::goalsInFlight),
        TARGETS_IN_FLIGHT(RebuildEquivalenceTest::targetsInFlight),
        NEWER_LAST_IN_FLIGHT(RebuildEquivalenceTest::newerLastInFlight),
        OLDER_LAST_IN_FLIGHT(RebuildEquivalenceTest::olderLastInFlight),
        DEPARTURE_IN_FLIGHT(RebuildEquivalenceTest::departureInFlight),
        CLEANUP_LOST(RebuildEquivalenceTest::cleanupLost);
        private final Consumer<FsmHarness> build;
        State(Consumer<FsmHarness> build) {
            this.build = build;
        }
        FsmHarness lived() {
            var world = MbWorld.world(CORE_1, CORE_2, CORE_3);

            world.admit(CORE_1, 11L);
            world.admit(CORE_2, 12L);
            world.admit(CORE_3, 13L);
            world.activate();
            build.accept(world.h);

            return world.h;
        }
    }

    /// The order in which the snapshot lists the committed rows: a rebuilt model must not depend on it.
    private enum Order {
        SORTED,
        REVERSED;
        ClusterInput.Snapshot of(ClusterInput.Snapshot sorted) {
            return ClusterInput.Snapshot.snapshot(this == SORTED
                                                  ? sorted.entries()
                                                  : sorted.entries().reversed(),
                                                  sorted.seams(),
                                                  sorted.admissions(),
                                                  sorted.leader(),
                                                  sorted.dead());
        }
    }

    // -- the later actions -----------------------------------------------------------------------------------------
    private enum Action {
        RECONCILE(RebuildEquivalenceTest::reconcile),
        TICK(RebuildEquivalenceTest::tick),
        DRAIN(RebuildEquivalenceTest::drainHost),
        DEPART(RebuildEquivalenceTest::depart),
        REJOIN_SAME_PROCESS(RebuildEquivalenceTest::rejoinSameProcess),
        REJOIN_NEW_PROCESS(RebuildEquivalenceTest::rejoinNewProcess),
        DELETE(RebuildEquivalenceTest::delete),
        DELETE_OTHER_VERSION(RebuildEquivalenceTest::deleteOtherVersions),
        PUBLISH_NEW(RebuildEquivalenceTest::publishNew),
        ROLLOUT_COMPLETE(RebuildEquivalenceTest::completeRollout),
        ROLLOUT_ROLLBACK(RebuildEquivalenceTest::rollBackRollout),
        SCHEMA_DONE(RebuildEquivalenceTest::completeSchema),
        WORKER_LEAVE(RebuildEquivalenceTest::workerLeaves),
        WORKER_JOIN(RebuildEquivalenceTest::workerJoins);
        private final Consumer<FsmHarness> run;
        Action(Consumer<FsmHarness> run) {
            this.run = run;
        }
    }

    // -- the general test ------------------------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(Order.class)
    void rebuiltModel_equalsTheModelThatLivedThroughIt(Order order) {
        assertThat(modelDifferences(order, general(order))).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("orderedActions")
    void laterAction_givesTheSameCommandsAndEndsInTheSameRows(Order order, Action action) {
        assertThat(actionDifferences(order, action, general(order))).isEmpty();
    }

    private static Stream<Arguments> orderedActions() {
        return Stream.of(Order.values()).flatMap(order -> Stream.of(Action.values()).map(action -> Arguments.of(order,
                                                                                                                action)));
    }

    /// A stale entry would hide a field that a later change makes decide something.
    @Test
    void everyHarmlessField_exists() {
        assertThat(fieldsOf(State.RUNNING.lived().model()).keySet()).containsAll(HARMLESS.keySet())
                  .containsAll(COMPARED_PART.keySet());
    }

    /// The fields no state fills: they are empty in both models, so the comparison says nothing about them.
    @Test
    void fieldsNoStateFills_areTheListedOnes() {
        assertThat(neverFilled()).containsExactlyInAnyOrderElementsOf(NEVER_FILLED);
    }

    private static Set<String> neverFilled() {
        var empty = fieldsOf(new ClusterModel());
        var never = new TreeSet<>(empty.keySet());

        for (var state : State.values()) {
            var filled = fieldsOf(state.lived().model());

            never.removeIf(field -> !empty.get(field)
                                          .equals(filled.get(field)));
        }

        return never;
    }

    // -- the bugs this comparison found, and W1 --------------------------------------------------------------------------------------------
    /// G1, fixed: with two versions stored `ownerByBase` depends on the order of the snapshot, so the committed target names the owner.
    @ParameterizedTest
    @EnumSource(Order.class)
    void g1_ownerOfABaseWithTwoVersions_isRebuiltAsItWas(Order order) {
        assertThat(modelDifferences(order, twoVersions(order))).isEmpty();
    }

    /// G1: the owner decides which targets a blueprint delete removes.
    @ParameterizedTest
    @MethodSource("orderedActions")
    void g1_laterActionWithTwoVersions_givesTheSameCommands(Order order, Action action) {
        assertThat(actionDifferences(order, action, twoVersions(order))).isEmpty();
    }

    /// D1 (`Drains`, the eligible count): a new leader has heard only itself, so its ready view is narrow until the next sample. It must not
    /// unload an original the old leader keeps.
    @Test
    void d1_drainUnderTheNarrowReadyViewOfANewLeader_unloadsWhatTheOldLeaderWould() {
        var lived = State.RUNNING.lived();
        var rebuilt = State.RUNNING.lived();
        var host = hostOfOrders(lived);

        lived.clearLog();
        drainHost(lived);
        rebuilt.seams = rebuilt.seams.withDraining(Set.of(host)).withReady(Set.of(FsmHarness.SELF));
        changeLeader(rebuilt, Order.SORTED);
        assertThat(unloads(rebuilt)).isEqualTo(unloads(lived));
    }

    /// W1: a new leader has not heard the governor yet, so it reports the worker class as unjudgeable, and closes the report once it has.
    /// This pins today's behaviour; whether a takeover should raise it at all is a ticket.
    @Test
    void w1_takeoverWithWorkers_raisesTheUnjudgeableWarningUntilTheGovernorIsHeard() {
        var lived = State.WORKERS.lived();
        var rebuilt = changeLeader(State.WORKERS.lived(), Order.SORTED);

        assertThat(unjudgeableIsOpen(lived)).isFalse();
        assertThat(unjudgeableIsOpen(rebuilt)).isTrue();
        workerIsListed(rebuilt);
        tick(rebuilt);
        assertThat(unjudgeableIsOpen(rebuilt)).isFalse();
    }

    private static boolean unjudgeableIsOpen(FsmHarness h) {
        return h.store.get(new FsmWarningKey(Warnings.UNJUDGEABLE, "worker"))
                      .filter(row -> row instanceof FsmWarningValue warning && warning.open())
                      .isPresent();
    }

    /// F2: the re-drive of a new leader walks the open applies by blueprint id; the later publish wins all the same (C-4049-REDRIVE).
    @Test
    void f2_takeoverBeforeTheFirstTargetOfTwoDeploys_runsTheLaterPublish() {
        var lived = State.NEWER_LAST_IN_FLIGHT.lived();
        var rebuilt = changeLeader(State.NEWER_LAST_IN_FLIGHT.lived(), Order.SORTED);

        settleInFlight(lived);
        var livedTargets = targetsWhilePlaying(lived);
        var rebuiltTargets = targetsWhilePlaying(rebuilt);

        assertThat(livedTargets.getLast()).as("old leader: %s", livedTargets).startsWith(ORDERS_V2.version() + "x");
        assertThat(rebuiltTargets.getLast()).as("new leader: %s", rebuiltTargets).startsWith(ORDERS_V2.version() + "x");
    }

    /// The committed target of `orders` after each round, one entry a change.
    private static List<String> targetsWhilePlaying(FsmHarness h) {
        var seen = new ArrayList<String>();

        for (var round = 0; round < LONG_ENOUGH; round++) {
            play(h, 1);
            var target = h.store.get(new SliceTargetKey(ORDERS.base())).map(value -> said(value)).or("none");

            if (seen.isEmpty() || !seen.getLast().equals(target)) {
                seen.add(target);
            }
        }

        return seen;
    }

    private static List<AetherKey> unloads(FsmHarness h) {
        return h.submits()
                .stream()
                .flatMap(submit -> submit.transaction()
                                         .mutations()
                                         .stream())
                .filter(mutation -> mutation.replacement()
                                            .filter(value -> value instanceof SliceDesiredValue desired && desired.goal() == SliceGoal.UNLOADED)
                                            .isPresent())
                .map(mutation -> mutation.key())
                .toList();
    }

    /// The states whose `ownerByBase` is rebuilt differently: those where the last version put is not the last one the snapshot lists.
    private static List<State> twoVersions(Order order) {
        return order == Order.SORTED
               ? List.of(State.OLDER_REGISTERED, State.DOWNGRADED)
               : List.of(State.REGISTERED, State.UPGRADED, State.ROLLOUT_STARTED, State.ROLLOUT_HALF_WAY);
    }

    private static List<State> general(Order order) {
        var known = twoVersions(order);

        return Stream.of(State.values())
                     .filter(state -> !known.contains(state) && !TWO_OPEN_DEPLOYS.contains(state))
                     .toList();
    }

    // -- the comparison --------------------------------------------------------------------------------------------
    /// By field: the states in which it differs, and the first difference.
    private static Map<String, String> modelDifferences(Order order, List<State> states) {
        var found = new TreeMap<String, String>();
        var where = new TreeMap<String, List<State>>();

        for (var state : states) {
            if (WRITE_LOST.contains(state)) {
                continue;
            }

            var untouched = state.lived();
            var firstNew = untouched.model().genCounter;
            var lived = reconciled(untouched);
            var rebuilt = changeLeader(state.lived(), order);
            var before = fieldsOf(lived.model());
            var after = fieldsOf(rebuilt.model());

            for (var field : before.keySet()) {
                var left = comparedPart(field, before.get(field), firstNew);
                var right = comparedPart(field, after.get(field), firstNew);

                if (!HARMLESS.containsKey(field) && !Objects.equals(left, right)) {
                    found.putIfAbsent(field, difference(left, right));
                    where.computeIfAbsent(field, _ -> new ArrayList<>()).add(state);
                }
            }
        }

        found.replaceAll((field, first) -> where.get(field) + " " + first);

        return found;
    }

    /// By state: the submissions of the takeover (a pending migration is dispatched again by design, #2773), the commands of the action, and
    /// the rows the cluster settles in.
    private static Map<String, String> actionDifferences(Order order, Action action, List<State> states) {
        var found = new TreeMap<String, String>();

        for (var state : states) {
            var untouched = state.lived();
            var firstNew = untouched.model().genCounter;
            var lived = reconciled(untouched);
            var rebuilt = changeLeader(state.lived(), order);

            if (comparesCommands(state)) {
                compare(found, state + " takeover", commands(lived, firstNew), commands(rebuilt, firstNew));
            }

            settleInFlight(lived);
            lived.clearLog();
            rebuilt.clearLog();
            action.run.accept(lived);
            action.run.accept(rebuilt);
            if (comparesCommands(state)) {
                compare(found,
                        state + " " + action,
                        commandsAndDispatches(lived, firstNew),
                        commandsAndDispatches(rebuilt, firstNew));
            }

            play(lived, LONG_ENOUGH);
            play(rebuilt, LONG_ENOUGH);
            compare(found, state + " " + action + " settled", rows(lived), rows(rebuilt));
        }

        return found;
    }

    private static boolean comparesCommands(State state) {
        return state != State.DELETE_PENDING && !WRITE_LOST.contains(state);
    }

    private static void compare(Map<String, String> found, String name, Object lived, Object rebuilt) {
        if (!lived.equals(rebuilt)) {
            found.put(name, difference(lived, rebuilt));
        }
    }

    private static String difference(Object lived, Object rebuilt) {
        return lived instanceof Collection<?> left && rebuilt instanceof Collection<?> right
               ? "lived only " + brief(without(left, right)) + " rebuilt only " + brief(without(right, left))
               : lived instanceof Map<?, ?> before && rebuilt instanceof Map<?, ?> after
                 ? "lived only " + brief(without(before.entrySet(), after.entrySet()))
                  + " rebuilt only " + brief(without(after.entrySet(), before.entrySet()))
                 : "lived " + brief(lived) + " rebuilt " + brief(rebuilt);
    }

    private static List<?> without(Collection<?> all, Collection<?> removed) {
        return all.stream()
                  .filter(element -> !removed.contains(element))
                  .toList();
    }

    private static String brief(Object value) {
        var text = String.valueOf(value);

        return text.length() > 260
               ? text.substring(0, 260) + "..."
               : text;
    }

    /// Every field of the model by name; the scan meter counts work and is no state.
    private static Map<String, Object> fieldsOf(ClusterModel model) {
        var fields = new TreeMap<String, Object>();

        for (var field : ClusterModel.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && field.getType() != ScanMeter.class) {
                fields.put(field.getName(), plain(read(field, model)));
            }
        }

        return fields;
    }

    private static Object read(Field field, ClusterModel model) {
        field.setAccessible(true);

        return Result.lift(() -> field.get(model)).unwrap();
    }

    /// The persistent collections compare by identity; as plain collections they compare by content.
    private static Object plain(Object value) {
        return switch (value) {
            case PMap<?, ?> map -> plainMap(map);
            case PSet<?> set -> new HashSet<>(set.toList());
            default -> value;
        };
    }

    private static Map<Object, Object> plainMap(PMap<?, ?> map) {
        var all = new HashMap<Object, Object>();

        for (var entry : map.entries()) {
            all.put(entry.getKey(), plain(entry.getValue()));
        }

        return all;
    }

    private static Object comparedPart(String field, Object value, long firstNew) {
        return field.equals("desired")
               ? maskedGoals(value, firstNew)
               : COMPARED_PART.getOrDefault(field,
                                            UnaryOperator.identity())
                              .apply(value);
    }

    /// The successor holds the leadership under a higher view; the node is the same.
    private static Object leaderNode(Object leader) {
        return ((Option<?>) leader).map(LeaderValue.class::cast)
                                   .map(LeaderValue::leader);
    }

    private static Object underOneLeader(Object membership) {
        return ((MembershipSlice) membership).withLeader(Option.some(new LeaderValue(FsmHarness.SELF, SUCCESSOR_VIEW)));
    }

    /// When a row was first seen is this incarnation's clock; which rows are watched is not.
    private static Object pairsOnly(Object seenAt) {
        return ((Map<?, ?>) seenAt).keySet();
    }

    /// Both kinds only request one more reconcile pass (Lifecycle.java:250), and `Rebuild` queues one itself.
    private static Object withoutExtraPasses(Object timers) {
        return ((Set<?>) timers).stream()
                                .map(TimerId.class::cast)
                                .filter(timer -> timer.kind() != TimerId.Kind.POST_ACTIVATION && timer.kind() != TimerId.Kind.RECONCILE)
                                .collect(Collectors.toSet());
    }

    /// W1 has its own test.
    private static Object withoutUnjudgeable(Object byWarning) {
        return ((Map<?, ?>) byWarning).entrySet()
                                      .stream()
                                      .filter(entry -> !isUnjudgeable(entry.getKey()))
                                      .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static boolean isUnjudgeable(Object key) {
        return key instanceof FsmWarningKey warning && warning.code()
                                                              .equals(Warnings.UNJUDGEABLE);
    }

    private static Set<List<Object>> commands(FsmHarness h, long firstNew) {
        var commands = new HashSet<List<Object>>();

        for (var submit : h.submits()) {
            submit.transaction()
                  .mutations()
                  .stream()
                  .filter(mutation -> !isUnjudgeable(mutation.key()))
                  .forEach(mutation -> commands.add(List.of(submit.kind(),
                                                            mutation.key(),
                                                            mutation.expected().map(value -> masked(value, firstNew)),
                                                            mutation.replacement().map(value -> masked(value, firstNew)))));
            submit.transaction().guards().forEach(guard -> commands.add(List.of(submit.kind(), guard)));
        }

        return commands;
    }

    private static Set<List<Object>> commandsAndDispatches(FsmHarness h, long firstNew) {
        var commands = commands(h, firstNew);

        h.effects(ClusterEffect.DispatchMigration.class).forEach(dispatch -> commands.add(List.of(dispatch)));

        return commands;
    }

    /// A generation issued after the leaders parted differs by the leader that issued it; one committed before is compared as it is.
    private static Object masked(Object value, long firstNew) {
        return value instanceof SliceDesiredValue desired && issuedAfter(desired.generation(), firstNew)
               ? new SliceDesiredValue(desired.goal(), NEW_GENERATION, desired.issuedAt())
               : value;
    }

    private static Object maskedGoals(Object desired, long firstNew) {
        return ((Map<?, ?>) desired).entrySet()
                                    .stream()
                                    .collect(Collectors.toMap(Map.Entry::getKey,
                                                              entry -> masked(entry.getValue(),
                                                                              firstNew)));
    }

    private static boolean issuedAfter(Generation generation, long firstNew) {
        return generation.viewSequence() == SUCCESSOR_VIEW || generation.counter() >= firstNew;
    }

    /// The writes the old leader has in flight commit.
    private static void settleInFlight(FsmHarness h) {
        for (var submit : List.copyOf(h.held.values())) {
            h.settleHeld(submit,
                         h.applyHeld(submit.correlationId()));
        }
    }

    /// What the committed rows say, without the times and generations at which it was said.
    private static Set<String> rows(FsmHarness h) {
        var rows = new TreeSet<String>();

        h.snapshot().entries().forEach(entry -> rows.add(entry.key() + "=" + said(entry.value())));

        return rows;
    }

    private static String said(AetherValue value) {
        return switch (value) {
            case SliceDesiredValue desired -> desired.goal().name();
            case SliceObservedValue observed -> observed.state().name();
            case SliceTargetValue target -> target.currentVersion() + "x" + target.targetInstances() + target.owningBlueprint();
            case DeploymentOutcomeValue outcome -> outcome.status().name();
            default -> value.getClass().getSimpleName();
        };
    }

    // -- the world -------------------------------------------------------------------------------------------------
    /// The old leader's own pass, the counterpart of the pass every `Rebuild` queues.
    private static FsmHarness reconciled(FsmHarness h) {
        h.clearLog();

        return h.deliver(new ClusterInput.Reconcile());
    }

    /// A node with no memory takes over: the committed rows, the seams and the admissions are all it has. A write in flight is lost.
    private static FsmHarness changeLeader(FsmHarness h, Order order) {
        h.mailbox.clear();
        h.timers.clear();
        h.held.clear();
        h.state = h.fsm.step(ClusterState.initial(), new ClusterInput.Activate()).state();
        commitSuccessor(h);
        h.clearLog();

        return h.deliver(new ClusterInput.Rebuild(order.of(h.snapshot())));
    }

    private static void commitSuccessor(FsmHarness h) {
        h.notifying = false;
        h.commitLeader(FsmHarness.SELF, SUCCESSOR_VIEW);
        h.notifying = true;
    }

    // -- how the states are reached --------------------------------------------------------------------------------
    private static void published(FsmHarness h) {
        deploy(h, "1.0.0", ORDERS);
    }

    private static void loadingOnOneNode(FsmHarness h) {
        published(h);
        nodes(h).getFirst().follows(ORDERS).follows(BILLING);
        h.drain();
    }

    private static void running(FsmHarness h) {
        published(h);
        play(h, SETTLED);
    }

    private static void failedOnce(FsmHarness h) {
        published(h);
        nodes(h).getFirst().fails(ORDERS, false);
        h.drain();
    }

    private static void rolledBack(FsmHarness h) {
        published(h);
        nodes(h).getFirst().fails(ORDERS, true);
        h.drain();
        play(h, SETTLED);
    }

    /// No node answers, until the leader gives up on the silent instances.
    private static void unresponsive(FsmHarness h) {
        published(h);
        for (var round = 0; round < LONG_ENOUGH && h.model().unresponsiveByNode.isEmpty(); round++) {
            tick(h);
        }

        assertThat(h.model().unresponsiveByNode.isEmpty()).as("control: a node is excluded as unresponsive").isFalse();
    }

    private static void scaled(FsmHarness h) {
        running(h);
        retarget(h, ORDERS.version(), 3);
    }

    private static void registered(FsmHarness h) {
        running(h);
        register(h, "2.0.0", ORDERS_V2);
    }

    private static void olderRegistered(FsmHarness h) {
        running(h);
        register(h, "0.9.0", ORDERS_OLD);
    }

    private static void upgraded(FsmHarness h) {
        running(h);
        deploy(h, "2.0.0", ORDERS_V2);
        play(h, SETTLED);
    }

    private static void downgraded(FsmHarness h) {
        running(h);
        deploy(h, "0.9.0", ORDERS_OLD);
        play(h, SETTLED);
    }

    private static void rolloutStarted(FsmHarness h) {
        registered(h);
        h.seed(new VersionRoutingKey(ORDERS.base()),
               new VersionRoutingValue(ORDERS.version(), ORDERS_V2.version(), 0, 100, h.wallMs));
        retarget(h, ORDERS_V2.version(), 2);
    }

    private static void rolloutHalfWay(FsmHarness h) {
        rolloutStarted(h);
        play(h, SETTLED);
    }

    private static void draining(FsmHarness h) {
        running(h);
        drainHost(h);
    }

    private static void drained(FsmHarness h) {
        draining(h);
        play(h, SETTLED);
    }

    private static void nodeGone(FsmHarness h) {
        running(h);
        depart(h);
    }

    private static void deletePending(FsmHarness h) {
        running(h);
        holding(h, SubmitKind.BLUEPRINT_REMOVAL, RebuildEquivalenceTest::delete);
    }

    private static void deletedStillUnloading(FsmHarness h) {
        running(h);
        delete(h);
    }

    private static void deleted(FsmHarness h) {
        deletedStillUnloading(h);
        play(h, SETTLED);
    }

    private static void schemaPending(FsmHarness h) {
        schema(h, SchemaStatus.PENDING);
        published(h);
        play(h, 1);
    }

    private static void schemaFailed(FsmHarness h) {
        schema(h, SchemaStatus.FAILED);
        published(h);
        play(h, 1);
    }

    /// The rows a node writes besides its slices.
    private static void nodeRows(FsmHarness h) {
        running(h);
        var host = hostOfOrders(h);

        h.seed(TopicSubscriptionKey.topicSubscriptionKey(TOPIC, ORDERS, ON_ORDER, host),
               TopicSubscriptionValue.topicSubscriptionValue(host, TopicTier.ANY));
        h.seed(TopicPublisherKey.topicPublisherKey(TOPIC, ORDERS, host),
               TopicPublisherValue.topicPublisherValue(host, TopicTier.EPHEMERAL));
        h.seed(new NodeRoutesKey(host, ORDERS), new NodeRoutesValue(List.of(), Epoch.ZERO));
        h.seed(new NodePlacementKey(host), new NodePlacementValue("default", Option.none(), "instance-1"));
        h.drain();
    }

    private static void workers(FsmHarness h) {
        running(h);
        h.seams = h.seams.withCoreView(Option.some(Set.copyOf(CORES)));
        h.seed(new CommunityKey(MbWorld.C), community("default", 1, CommunityState.ACTIVE));
        h.seed(new ActivationDirectiveKey(WORKER), worker(MbWorld.C));
        workerJoins(h);
        play(h, 1);
    }

    private static void workerGone(FsmHarness h) {
        workers(h);
        workerLeaves(h);
        play(h, 1);
    }

    /// Committed rows no other state holds: a schema lock, the cluster config, a placement operation, the admission high-water and a receipt.
    private static void otherRows(FsmHarness h) {
        running(h);
        h.seed(new SchemaMigrationLockKey("ds"),
               new SchemaMigrationLockValue("ds", CORE_1, h.wallMs, h.wallMs + 60_000L, 1L));
        h.seed(ClusterConfigKey.CURRENT,
               new ClusterConfigValue(Option.some(COMMUNITY_TOML), "test", "1.0.0", List.of(), 3, 3, "forge", 1L, 0L));
        h.seed(AdmissionEpochKey.INSTANCE, new AdmissionEpochValue(7L));
        h.seed(new DirectiveReceiptKey(CORE_1), new DirectiveReceiptValue(ActivationDirectiveValue.CORE));
        h.seed(new CommunityPlacementOperationKey(PLACED_COMMUNITY), placementOperation(h));
        h.drain();
    }

    private static CommunityPlacementOperationValue placementOperation(FsmHarness h) {
        return new CommunityPlacementOperationValue("op-1",
                                                    PLACED_COMMUNITY,
                                                    WORKER,
                                                    "source-1",
                                                    Option.none(),
                                                    "binding-1",
                                                    Option.none(),
                                                    "",
                                                    PlacementOperationPhase.AWAITING_READY,
                                                    new LeaderValue(CORE_1, 1L),
                                                    h.wallMs,
                                                    h.wallMs,
                                                    "");
    }

    /// The blueprint declares the routes, so their rows stand: the sweep retires a row whose owner does not declare it.
    private static void declaredRoutes(FsmHarness h) {
        var plain = blueprintOf("1.0.0", false, ORDERS);

        publish(h,
                publishedNow(h,
                             AppBlueprintValue.appBlueprintValue(plain.blueprint(),
                                                                 false,
                                                                 plain.attemptId(),
                                                                 Map.of(ORDERS,
                                                                        List.of(RouteFixtures.LIST,
                                                                                RouteFixtures.GET_ONE)),
                                                                 plain.publishedAt())));
        play(h, SETTLED);
        RouteFixtures.publishRoutes(h, hostOfOrders(h));
        play(h, 1);
    }

    private static void goalsInFlight(FsmHarness h) {
        holding(h, SubmitKind.GOALS, RebuildEquivalenceTest::published);
    }

    private static void targetsInFlight(FsmHarness h) {
        holding(h, SubmitKind.TARGETS, RebuildEquivalenceTest::published);
    }

    /// Two deployed versions and no committed target.
    private static void newerLastInFlight(FsmHarness h) {
        holding(h, SubmitKind.TARGETS, held -> deployBoth(held, "1.0.0", ORDERS, "2.0.0", ORDERS_V2));
    }

    private static void olderLastInFlight(FsmHarness h) {
        holding(h, SubmitKind.TARGETS, held -> deployBoth(held, "2.0.0", ORDERS_V2, "1.0.0", ORDERS));
    }

    private static void deployBoth(FsmHarness h,
                                   String first,
                                   Artifact firstOrders,
                                   String second,
                                   Artifact secondOrders) {
        deploy(h, first, firstOrders);
        deploy(h, second, secondOrders);
    }

    private static void departureInFlight(FsmHarness h) {
        running(h);
        var gone = hostOfOrders(h);

        holding(h, SubmitKind.DEPARTURE, RebuildEquivalenceTest::depart);
        h.dead = ClusterInput.DeadSet.deadSet(Set.of(gone), Set.of());
    }

    /// The worker's DEPARTED record stands, because the cleanup that retires it did not commit.
    private static void cleanupLost(FsmHarness h) {
        workers(h);
        holding(h, SubmitKind.CLEANUP, RebuildEquivalenceTest::workerLeaves);
    }

    private static void holding(FsmHarness h, SubmitKind kind, Consumer<FsmHarness> step) {
        h.holdKinds = Set.of(kind);
        step.accept(h);
        h.holdKinds = Set.of();
        assertThat(h.held).as("control: %s is in flight", kind).isNotEmpty();
    }

    private static BlueprintId app(String version) {
        return blueprintId("org.example:app:" + version);
    }

    private static AppBlueprintValue blueprintOf(String version, boolean registerOnly, Artifact orders) {
        return blueprint("org.example:app:" + version,
                         registerOnly,
                         "attempt-" + version,
                         slice(orders, 2, 1, Set.of(BILLING)),
                         slice(BILLING, 1, 1, Set.of()));
    }

    private static void deploy(FsmHarness h, String version, Artifact orders) {
        publish(h, publishedNow(h, blueprintOf(version, false, orders)));
    }

    private static void register(FsmHarness h, String version, Artifact orders) {
        h.seed(new AppBlueprintKey(app(version)), blueprintOf(version, true, orders));
        h.drain();
    }

    private static void delete(FsmHarness h) {
        h.seedRemove(new AppBlueprintKey(app("1.0.0")));
        h.drain();
    }

    private static void deleteOtherVersions(FsmHarness h) {
        h.seedRemove(new AppBlueprintKey(app("2.0.0")));
        h.seedRemove(new AppBlueprintKey(app("0.9.0")));
        h.drain();
    }

    private static void publishNew(FsmHarness h) {
        deploy(h, "3.0.0", ORDERS_V3);
    }

    /// Stamped with the harness clock: the value's own `with` methods read the system clock, which differs between two runs.
    private static void retarget(FsmHarness h, Version version, int instances) {
        var key = new SliceTargetKey(ORDERS.base());

        h.store.get(key)
               .map(SliceTargetValue.class::cast)
               .onPresent(target -> h.seed(key,
                                           targetOf(target, version, instances, h.wallMs)));
        h.drain();
    }

    private static SliceTargetValue targetOf(SliceTargetValue target, Version version, int instances, long updatedAt) {
        return new SliceTargetValue(version,
                                    instances,
                                    target.minInstances(),
                                    target.owningBlueprint(),
                                    target.placement(),
                                    updatedAt,
                                    target.maxInstances(),
                                    target.scaleUpThreshold(),
                                    target.scaleDownThreshold());
    }

    private static void completeRollout(FsmHarness h) {
        h.seedRemove(new VersionRoutingKey(ORDERS.base()));
        h.drain();
    }

    private static void rollBackRollout(FsmHarness h) {
        retarget(h, ORDERS.version(), 2);
        completeRollout(h);
    }

    private static void schema(FsmHarness h, SchemaStatus status) {
        h.seed(new SchemaVersionKey("ds"),
               new SchemaVersionValue("ds", 1, "m1", status, "g:a:1", app("1.0.0"), 2, h.wallMs, SchemaReach.MIGRATED));
        h.drain();
    }

    private static void completeSchema(FsmHarness h) {
        schema(h, SchemaStatus.COMPLETED);
    }

    private static NodeId hostOfOrders(FsmHarness h) {
        return CORES.stream()
                    .filter(core -> SLICES.stream()
                                          .filter(artifact -> artifact.base()
                                                                      .equals(ORDERS.base()))
                                          .anyMatch(artifact -> h.store.get(new SliceObservedKey(core, artifact))
                                                                       .isPresent()))
                    .findFirst()
                    .orElse(CORE_1);
    }

    private static void drainHost(FsmHarness h) {
        h.seams = h.seams.withDraining(Set.of(hostOfOrders(h)));
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
    }

    private static void depart(FsmHarness h) {
        var gone = hostOfOrders(h);
        var left = new HashSet<>(CORES);

        left.remove(gone);
        h.seams = h.seams.withCountedCores(left).withReady(left);
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
        h.deliver(new ClusterInput.NodeRemoved(gone));
    }

    private static void rejoinSameProcess(FsmHarness h) {
        rejoin(h, UnaryOperator.identity());
    }

    private static void rejoinNewProcess(FsmHarness h) {
        rejoin(h, admission -> admission(admission.token() + 100L));
    }

    /// The core that is not counted comes back; where all are counted, a counted one announces itself again.
    private static void rejoin(FsmHarness h, UnaryOperator<Admission> process) {
        var back = CORES.stream().filter(core -> !h.seams.countedCores()
                                                         .contains(core)).findFirst().orElse(CORE_2);

        h.admissions.computeIfPresent(back, (_, admission) -> process.apply(admission));
        h.seams = h.seams.withCountedCores(Set.copyOf(CORES)).withReady(Set.copyOf(CORES));
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
        h.deliver(new ClusterInput.NodeJoined(back, h.admissions.get(back)));
    }

    private static void workerJoins(FsmHarness h) {
        h.admissions.put(WORKER, admission(21L));
        h.deliver(new ClusterInput.WorkerJoin(WORKER, h.admissions.get(WORKER)));
        workerIsListed(h);
    }

    private static void workerIsListed(FsmHarness h) {
        h.seed(new GovernorAnnouncementKey(MbWorld.C), roster(MbWorld.GOV, false, WORKER));
        h.drain();
        h.seams = h.seams.withLocalAlive(Option.some(Set.of(WORKER)));
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
    }

    private static void workerLeaves(FsmHarness h) {
        h.seams = h.seams.withLocalAlive(Option.some(Set.of()));
        h.deliver(new ClusterInput.SeamsRefreshed(h.seams));
        h.deliver(new ClusterInput.WorkerLeave(WORKER));
        h.seed(new GovernorAnnouncementKey(MbWorld.C), roster(MbWorld.GOV, false));
        h.drain();
    }

    private static void reconcile(FsmHarness h) {
        h.deliver(new ClusterInput.Reconcile());
    }

    private static void tick(FsmHarness h) {
        h.advance(h.settings.timing().tick());
    }

    private static List<NodeSim> nodes(FsmHarness h) {
        return CORES.stream()
                    .filter(h.seams.countedCores()::contains)
                    .map(core -> node(h,
                                      core,
                                      h.admissions.get(core).token()))
                    .toList();
    }

    /// The counted nodes follow their goals and drop the row of an instance they unloaded, one tick a round.
    private static void play(FsmHarness h, int rounds) {
        play(h, rounds, SLICES);
    }

    private static void play(FsmHarness h, int rounds, List<Artifact> followed) {
        for (var round = 0; round < rounds; round++) {
            nodes(h).forEach(node -> followed.forEach(node::follows));
            h.drain();
            dropUnloadedRows(h);
            tick(h);
        }
    }

    private static void dropUnloadedRows(FsmHarness h) {
        for (var core : CORES) {
            for (var artifact : SLICES) {
                var key = new SliceObservedKey(core, artifact);

                h.store.get(key)
                       .filter(row -> row instanceof SliceObservedValue observed && observed.state() == SliceObservedState.UNLOADED)
                       .onPresent(_ -> h.seedRemove(key));
            }
        }

        h.drain();
    }

    // -- C-4049-REDRIVE: an overtaken version does not come back ------------------------------------------------------
    @Test
    void redrive_newerVersionAlreadyDeployed_keepsIt() {
        var h = world();

        publishNext(h, "1.0.0", "a1", Option.none(), ORDERS);
        publishNext(h, "2.0.0", "a2", Option.none(), ORDERS_V2);
        playWhileOrdersV1DoesNotStart(h);
        assertThat(outcomeOf(h, "2.0.0").status()).as("control: 2.0.0 is closed")
                  .isEqualTo(DeploymentOutcomeStatus.SUCCEEDED);
        assertThat(h.store.get(new DeploymentApplyKey(app("1.0.0"))).isPresent()).as("control: 1.0.0 is open").isTrue();
        changeLeader(h, Order.SORTED);
        assertThat(targetsWhilePlaying(h)).as("the target never moves").hasSize(1);
        assertThat(versionOf(h, ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
    }

    @Test
    void redrive_olderVersionPublishedAgain_runsIt() {
        var h = undeclared(held -> {
            publishNext(held, "1.0.0", "a1", Option.none(), ORDERS);
            publishNext(held, "2.0.0", "a2", Option.none(), ORDERS_V2);
            publishNext(held, "1.0.0", "a3", Option.none(), ORDERS);
        });

        assertThat(versionOf(h, ORDERS)).isEqualTo(Option.some(ORDERS.version()));
    }

    /// The apply of 1.0.0 cannot close without its ORDERS: BILLING is its target until the deadline, and its rollback then removes only BILLING.
    @Test
    void redrive_oneBaseOfTwoOvertaken_drivesTheOtherOnce() {
        var h = undeclared(SETTLED,
                           held -> {
                               publishNext(held, "1.0.0", "a1", Option.none(), ORDERS, BILLING);
                               publishNext(held, "2.0.0", "a2", Option.none(), ORDERS_V2);
                           });

        assertThat(versionOf(h, ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(versionOf(h, BILLING)).isEqualTo(Option.some(BILLING.version()));
        h.clearLog();
        play(h, SETTLED);
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: the deadline of 1.0.0 did not pass")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        assertThat(h.submits()
                    .stream()
                    .flatMap(submit -> submit.transaction()
                                             .mutations()
                                             .stream())
                    .filter(mutation -> mutation.key() instanceof SliceTargetKey)
                    .toList()).as("no target is written again")
                  .isEmpty();
        passDeadline(h, SLICES);
        assertOvertakenApplyEnded(h);
        assertThat(versionOf(h, BILLING)).as("the rollback of 1.0.0 removes the target it set").isEqualTo(Option.none());
    }

    @Test
    void redrive_newerVersionDeleted_runsTheOlder() {
        var h = undeclared(held -> {
            publishNext(held, "1.0.0", "a1", Option.none(), ORDERS);
            publishNext(held, "2.0.0", "a2", Option.none(), ORDERS_V2);
            held.seedRemove(new DeploymentApplyKey(app("2.0.0")));
            held.seedRemove(new AppBlueprintKey(app("2.0.0")));
        });

        assertThat(versionOf(h, ORDERS)).isEqualTo(Option.some(ORDERS.version()));
    }

    @Test
    void redrive_newerVersionOnlyRegistered_runsTheOlder() {
        var h = undeclared(held -> {
            publishNext(held, "1.0.0", "a1", Option.none(), ORDERS);
            held.seed(new AppBlueprintKey(app("2.0.0")), publishedNow(held, blueprintOf("2.0.0", true, ORDERS_V2)));
        });

        assertThat(versionOf(h, ORDERS)).isEqualTo(Option.some(ORDERS.version()));
    }

    @Test
    void redrive_equalTimes_runsTheHigherId() {
        var h = undeclared(held -> {
            publishNext(held, "2.0.0", "a2", Option.none(), ORDERS_V2);
            held.wallMs--;
            publishNext(held, "1.0.0", "a1", Option.none(), ORDERS);
        });

        assertThat(versionOf(h, ORDERS)).isEqualTo(Option.some(ORDERS_V2.version()));
    }

    /// 0.9.0 runs, 1.0.0 does not start and nothing is published after it: 0.9.0 comes back, although 1.0.0 is the later publish.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_notOvertaken_restoresThePrevious(boolean takeover) {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD, BILLING);

        play(h, SETTLED);
        publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS, BILLING);
        playWhileOrdersV1DoesNotStart(h);
        assertThat(versionOf(h, ORDERS)).as("control: 1.0.0 is the target").isEqualTo(Option.some(ORDERS.version()));
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        passDeadline(h,
                     SLICES.stream().filter(slice -> !slice.equals(ORDERS)).toList());
        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertThat(outcomeOf(h, "1.0.0").cause()).isEqualTo("apply-deadline-exceeded");
        assertThat(versionOf(h, ORDERS)).as("0.9.0 has its slice back").isEqualTo(Option.some(ORDERS_OLD.version()));
        assertThat(versionOf(h, BILLING)).as("the slice both versions declare stays")
                  .isEqualTo(Option.some(BILLING.version()));
    }

    /// 0.9.0 runs, 1.0.0 is overtaken by 2.0.0 and ends at its deadline: its rollback does not put 0.9.0 over 2.0.0.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_overtakenVersion_keepsTheNewer(boolean takeover) {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD);

        play(h, SETTLED);
        overtake(h, old, takeover, ORDERS, BILLING);
        assertOvertakenApplyEnded(h);
        assertThat(versionOf(h, BILLING)).as("the slice only 1.0.0 had goes with it").isEqualTo(Option.none());
        assertThat(h.store.get(new AppBlueprintKey(app("0.9.0")))).as("a restore is not a publish")
                  .isEqualTo(Option.some((AetherValue) old));
    }

    /// The restored 0.9.0 does not declare the base 2.0.0 took over: the removal of what 1.0.0 added leaves 2.0.0's target.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_restoredVersionLacksTheOvertakenBase_keepsTheNewer(boolean takeover) {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), BILLING);

        play(h, SETTLED);
        overtake(h, old, takeover, ORDERS, BILLING);
        assertOvertakenApplyEnded(h);
        assertThat(versionOf(h, BILLING)).as("0.9.0 has its slice back").isEqualTo(Option.some(BILLING.version()));
    }

    /// 0.9.0 was deleted while 1.0.0 was open: the restore brings its row back, not its target. `BlueprintService.delete` removes the outcome in
    /// the batch that removes the blueprint.
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void rollback_restoredVersionWasDeleted_keepsTheNewer(boolean takeover, boolean outcomeDeleted) {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD);

        play(h, SETTLED);
        h.seedRemove(new AppBlueprintKey(app("0.9.0")));
        if (outcomeDeleted) {
            h.seedRemove(new DeploymentOutcomeKey(app("0.9.0")));
        }

        overtake(h, old, takeover, ORDERS);
        assertOvertakenApplyEnded(h);
        assertTarget(h, ORDERS_V2, 1, Option.some(app("2.0.0")));
    }

    /// 0.9.0 is deleted with its outcome after 1.0.0 replaced it, and 2.0.0 overtakes 1.0.0.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_previousDeletedAfterTheOverwrite_keepsTheNewer(boolean takeover) {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD);

        play(h, SETTLED);
        var first = publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS);

        play(h, 2, othersThanOrdersV1());
        h.seedRemove(new AppBlueprintKey(app("0.9.0")));
        h.seedRemove(new DeploymentOutcomeKey(app("0.9.0")));
        h.drain();
        assertThat(versionOf(h, ORDERS)).as("control: the delete leaves 1.0.0's target")
                  .isEqualTo(Option.some(ORDERS.version()));
        publishNext(h, "2.0.0", "a2", Option.some(first), ORDERS_V2);
        playWhileOrdersV1DoesNotStart(h);
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 is open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        passDeadline(h, SLICES);
        assertOvertakenApplyEnded(h);
        assertTarget(h, ORDERS_V2, 1, Option.some(app("2.0.0")));
    }

    /// The rollback commits and the leader is lost before it writes anything else: the targets of the restored version, with the count the
    /// slice runs at, are in the rollback.
    @Test
    void rollback_leaderLostRightAfterIt_restoresThePreviousTargets() {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD, BILLING);

        play(h, SETTLED);
        h.seed(new SliceTargetKey(ORDERS.base()), targetOf(h, ORDERS).withInstances(2));
        play(h, SETTLED);
        publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS, BILLING);
        playWhileOrdersV1DoesNotStart(h);
        assertTarget(h, ORDERS, 2, Option.some(app("1.0.0")));
        rollBackAndLoseTheLeader(h);
        assertTarget(h, ORDERS_OLD, 2, Option.some(app("0.9.0")));
        assertTarget(h, BILLING, 1, Option.some(app("0.9.0")));
    }

    /// The same, where 1.0.0 was published again under its own id: the first content comes back.
    @Test
    void rollback_sameIdLeaderLostRightAfterIt_restoresTheFirstTargets() {
        var h = world();
        var old = publishNext(h, "1.0.0", "a0", Option.none(), ORDERS_OLD);

        play(h, SETTLED);
        publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS);
        playWhileOrdersV1DoesNotStart(h);
        assertTarget(h, ORDERS, 1, Option.some(app("1.0.0")));
        rollBackAndLoseTheLeader(h);
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("1.0.0")));
    }

    /// 2.0.0 overtook 1.0.0 and is deleted while the rollback that left its slice alone is in flight: that rollback is refused, and the next one
    /// puts the target of 0.9.0.
    @Test
    void rollback_overtakerDeletedBeforeItCommits_restoresThePreviousTargets() {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD);

        play(h, SETTLED);
        var first = publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS);

        publishNext(h, "2.0.0", "a2", Option.some(first), ORDERS_V2);
        playWhileOrdersV1DoesNotStart(h);
        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        for (var waited = 0L; waited <= 2 * h.settings.timing().applyDeadline() && h.held.isEmpty(); waited += h.settings.timing()
                                                                                                                         .tick()) {
            play(h, 1, othersThanOrdersV1());
        }

        assertThat(h.held).as("control: the rollback is in flight").hasSize(1);
        var rollback = h.held.keySet().iterator().next();

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        h.seedRemove(new AppBlueprintKey(app("2.0.0")));
        h.seedRemove(new DeploymentOutcomeKey(app("2.0.0")));
        h.drain();
        assertThat(versionOf(h, ORDERS)).as("control: 2.0.0's target went with it").isEqualTo(Option.none());
        h.applyHeld(rollback);
        h.drain();
        rollBackAndLoseTheLeader(h);
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
    }

    /// A scale moves the target while the first rollback is in flight and again while the second is: each is refused and decided again at once from
    /// the mark of the failure, and the third commits with the last count.
    @Test
    void rollback_targetMovesTwiceMeanwhile_theThirdCommits() {
        var h = failedWithItsRollbackHeld();

        settleRefused(h, scaleWhileHeld(h, 2));
        settleRefused(h, scaleWhileHeld(h, 3));
        h.holdKinds = Set.of(SubmitKind.TARGETS);
        var third = heldRollback(h);

        h.settleHeld(third,
                     h.applyHeld(third.correlationId()));
        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertThat(outcomeOf(h, "1.0.0").cause()).isEqualTo(Outcomes.MARKED_CAUSE);
        assertThat(outcomeOf(h, "1.0.0").failingSlices()).isEqualTo(List.of(ORDERS.asString()));
        assertTarget(h, ORDERS_OLD, 3, Option.some(app("0.9.0")));
    }

    /// BILLING, which 0.9.0 declares and 1.0.0 does not, was free when the rollback was drafted. Another blueprint takes it before the rollback
    /// commits: the rollback expected no target, so it is refused; the next one leaves the slice to its new owner and says so. `slowClock`: the
    /// other blueprint is published with a time before 0.9.0, so by publish order it overtakes nothing.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_anotherBlueprintTookTheFreeSlice_leavesItAndReports(boolean slowClock) {
        var h = rolledBackAfterTheFreeSliceWasTaken(slowClock);

        assertTarget(h, BILLING, 1, Option.some(OTHER));
        assertThat(h.warns("rollback-slice-taken")).hasSize(1)
                  .allSatisfy(warn -> assertThat(warn.subject()).isEqualTo(BILLING.base().asString()))
                  .allSatisfy(warn -> assertThat(warn.message()).contains(OTHER.asString()));
        play(h, LONG_ENOUGH);
        assertTarget(h, BILLING, 1, Option.some(OTHER));
    }

    /// The same, for the rest of the restored version: it runs, and the leader knows it.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_anotherBlueprintTookTheFreeSlice_restoresTheOthers(boolean slowClock) {
        var h = rolledBackAfterTheFreeSliceWasTaken(slowClock);

        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
        assertThat(h.model().blueprints.containsKey(app("0.9.0"))).as("the leader knows the restored version").isTrue();
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        play(h, LONG_ENOUGH);
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
    }

    /// The other blueprint is deleted while the rollback that left it the slice is in flight: that rollback is refused, and the next one puts the
    /// target.
    @Test
    void rollback_theOtherBlueprintIsDeletedMeanwhile_createsTheTarget() {
        var h = refusedAfterTheFreeSliceWasTaken(true);
        var rollback = heldRollback(h);

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        h.seedRemove(new AppBlueprintKey(OTHER));
        h.seedRemove(new DeploymentOutcomeKey(OTHER));
        h.drain();
        assertThat(versionOf(h, BILLING)).as("control: BILLING is free again").isEqualTo(Option.none());
        settleRefused(h, refusedHeld(h, rollback));
        changeLeader(h, Order.SORTED);
        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertTarget(h, BILLING, 1, Option.some(app("0.9.0")));
    }

    /// 1.0.0 is published again while the rollback of its failed attempt is in flight: the refused rollback does not turn on the new attempt.
    @Test
    void rollback_publishedAgainMeanwhile_leavesTheNewAttempt() {
        var h = failedWithItsRollbackHeld();
        var rollback = heldRollback(h);
        var failed = (AppBlueprintValue) h.store.get(new AppBlueprintKey(app("1.0.0"))).unwrap();

        publishNext(h, "1.0.0", "a2", Option.some(failed), ORDERS_V3);
        h.drain();
        assertThat(h.applyHeld(rollback.correlationId())).as("control: the blueprint moved")
                  .isInstanceOf(Settlement.Refused.class);
        settleRefused(h, rollback);
        assertThat(h.held.values()).as("no rollback of the new attempt").isEmpty();
        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        assertThat(outcomeOf(h, "1.0.0").attemptId()).isEqualTo("a2");
        assertTarget(h, ORDERS_V3, 1, Option.some(app("1.0.0")));
    }

    /// #4395: 0.9.0 is published again while the rollback of 1.0.0 to its old value is in flight: the row keeps the newer publish.
    @Test
    void rollback_restoredVersionPublishedAgainMeanwhile_keepsTheNewerPublish() {
        var h = rolledBackBesideANewerPublish();

        assertThat(h.store.get(new AppBlueprintKey(app("0.9.0"))).map(value -> ((AppBlueprintValue) value).attemptId())).as("the attempt of the row of 0.9.0")
                  .isEqualTo(Option.some("a9"));
        assertThat(h.store.get(new AppBlueprintKey(app("1.0.0"))).isPresent()).as("1.0.0 is published").isFalse();
        assertThat(h.store.get(new DeploymentApplyKey(app("1.0.0"))).isPresent()).as("the apply of 1.0.0 is open")
                  .isFalse();
        assertTarget(h, ORDERS_V3, 1, Option.some(app("0.9.0")));
        assertThat(versionOf(h, BILLING)).as("a slice only the older publish of 0.9.0 declared")
                  .isEqualTo(Option.none());
    }

    /// #4534: a row of 0.9.0 that no rollback of its attempt put there is a newer publish, and the rollback does not write it, also while
    /// the outcome record still says that an earlier attempt was rolled back.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_restoredVersionPublishedAgain_isNotWrittenByTheRollback(boolean earlierVerdictStands) {
        var h = refusedAfterTheRestoredVersionWasPublishedAgain(earlierVerdictStands ? RebuildEquivalenceTest::keepAnEarlierRollbackVerdict : _ -> {});

        assertThat(heldRollback(h).transaction()
                                  .mutations()
                                  .stream()
                                  .map(mutation -> mutation.key())
                                  .toList()).as("the keys the rollback writes")
                  .doesNotContain(new AppBlueprintKey(app("0.9.0")));
    }

    private static void keepAnEarlierRollbackVerdict(FsmHarness h) {
        var version = outcomeOf(h, "0.9.0").outcomeVersion() + 1;

        h.seed(new DeploymentOutcomeKey(app("0.9.0")),
               DeploymentOutcomeValue.rolledBack(List.of(), "earlier attempt", h.wallMs, version, "a0"));
    }

    /// #4395: the slice of the newer publish never starts; its apply ends at the deadline, also under a new leader.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_restoredVersionPublishedAgainMeanwhile_theNewerApplyIsDecided(boolean takeover) {
        var h = rolledBackBesideANewerPublish();

        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        passDeadline(h, List.of(ORDERS_OLD, BILLING));
        passDeadline(h, List.of(ORDERS_OLD, BILLING));
        assertThat(h.store.get(new DeploymentApplyKey(app("0.9.0"))).isPresent()).as("the apply a9 is open").isFalse();
        assertThat(outcomeOf(h, "0.9.0").attemptId()).isEqualTo("a9");
    }

    /// #4395: the newer publish is deleted while the rollback that left it in place is in flight: that rollback is refused, and the next one puts
    /// the old value back.
    @Test
    void rollback_theNewerPublishIsDeletedMeanwhile_restoresTheOldValue() {
        var h = refusedAfterTheRestoredVersionWasPublishedAgain();
        var rollback = heldRollback(h);

        h.seedRemove(new AppBlueprintKey(app("0.9.0")));
        h.seedRemove(new DeploymentOutcomeKey(app("0.9.0")));
        h.drain();
        h.holdKinds = Set.of();
        settleRefused(h, refusedHeld(h, rollback));
        play(h, SETTLED, othersThanOrdersV1());
        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertThat(h.store.get(new AppBlueprintKey(app("0.9.0"))).map(value -> ((AppBlueprintValue) value).attemptId())).isEqualTo(Option.some("a0"));
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
    }

    /// #4395: the second publish of 0.9.0 was itself rolled back before 1.0.0 is: its row is the old publish under another attempt, so the
    /// rollback of 1.0.0 still puts the targets of 0.9.0 back.
    @Test
    void rollback_restoredVersionRepublishedAndRolledBack_restoresItsTargets() {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD);

        play(h, SETTLED);
        publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS);
        playWhileOrdersV1DoesNotStart(h);
        h.seed(new AppBlueprintKey(app("0.9.0")),
               AppBlueprintValue.appBlueprintValue(old.blueprint(),
                                                   old.registerOnly(),
                                                   "a9",
                                                   old.declaredRoutes(),
                                                   old.publishedAt()));
        h.drain();
        passDeadline(h, othersThanOrdersV1());
        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
    }

    /// #4534: 0.9.0 is published again under the same version (content B) and overtaken by 1.0.0 while that rollout is open, so 1.0.0 records
    /// content A, the last one that completed. B is rolled back to content A first; the rollback of 1.0.0 then deploys A and not B.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_recordedPreviousWasRolledBackItself_deploysWhatTheVersionHolds(boolean takeover) {
        var h = world();
        var walked = everyApplyWalked(h);
        var first = withListRoute(h, "a0", ORDERS_OLD);

        publish(h, first, recordedBy(h.store, "0.9.0", ORDERS_OLD));
        play(h, SETTLED);
        var second = withListRoute(h, "b0", ORDERS_OLD, BILLING);

        publish(h, second, recordedBy(h.store, "0.9.0", ORDERS_OLD));
        play(h, 3, List.of(ORDERS_OLD));
        publishFound(h, "1.0.0", "a1", ORDERS);
        for (var waited = 0L; waited <= 2 * h.settings.timing().applyDeadline() && outcomeOf(h, "0.9.0").status() != DeploymentOutcomeStatus.ROLLED_BACK; waited += h.settings.timing()
                                                                                                                                                                              .tick()) {
            play(h, 1, List.of(ORDERS_OLD));
        }

        assertThat(contentOf(h, "0.9.0")).as("control: the rollback of B put A back").isEqualTo(first.blueprint());
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 is still open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        passDeadline(h, List.of(ORDERS_OLD, BILLING));
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 is rolled back")
                  .isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertThat(contentOf(h, "0.9.0")).as("the stored content of 0.9.0").isEqualTo(first.blueprint());
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
        assertThat(versionOf(h, BILLING)).as("a slice only the failed content B declared").isEqualTo(Option.none());
        assertThat(declaredRouteArtifacts(h)).as("the slices whose routes are declared").isEqualTo(Set.of(ORDERS_OLD));
        assertThat(walked).as("applies that name a version that never completed").isEmpty();
    }

    /// #4534: the first publish of the application (0.9.0) is open when 1.0.0 is published, so 1.0.0 records none. 0.9.0 fails and is removed. The rollback of 1.0.0 then
    /// removes 1.0.0 like a first publish and does not deploy 0.9.0 again.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_recordedPreviousWasRemovedByItsRollback_deploysNothing(boolean takeover) {
        var h = world();
        var walked = everyApplyWalked(h);
        publishFound(h, "0.9.0", "a0", ORDERS_OLD, BILLING);

        play(h, 3, List.of());
        publishFound(h, "1.0.0", "a1", ORDERS);
        awaitRolledBack(h, "0.9.0", List.of());
        assertPublished(h, "0.9.0", false);
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 is still open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        awaitRolledBack(h, "1.0.0", List.of());
        play(h, LONG_ENOUGH, List.of());
        assertPublished(h, "0.9.0", false);
        assertPublished(h, "1.0.0", false);
        assertThat(versionOf(h, ORDERS)).as("the target of the failed 0.9.0").isEqualTo(Option.none());
        assertThat(walked).as("applies that name a version that never completed").isEmpty();
    }

    /// #4534: 0.9.0 runs, 1.0.0 is open when 2.0.0 is published, so 2.0.0 records 0.9.0. 1.0.0 fails and 0.9.0 comes back. The rollback of 2.0.0 then restores 0.9.0.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_recordedPreviousWasRolledBackToAnOlderVersion_restoresTheOlderVersion(boolean takeover) {
        var h = world();
        var walked = everyApplyWalked(h);
        publishFound(h, "0.9.0", "a0", ORDERS_OLD);

        play(h, SETTLED);
        publishFound(h, "1.0.0", "a1", ORDERS);

        play(h, 3, List.of(ORDERS_OLD));
        publishFound(h, "2.0.0", "a2", ORDERS_V2);
        awaitRolledBack(h, "1.0.0", List.of(ORDERS_OLD));
        assertThat(outcomeOf(h, "2.0.0").status()).as("control: 2.0.0 is still open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        awaitRolledBack(h, "2.0.0", List.of(ORDERS_OLD));
        play(h, LONG_ENOUGH, List.of(ORDERS_OLD));
        assertPublished(h, "0.9.0", true);
        assertPublished(h, "1.0.0", false);
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
        assertThat(walked).as("applies that name a version that never completed").isEmpty();
    }

    /// #4534: application 1.0.0 runs slice 7.0.0 and 2.0.0 brings slice 8.0.0, so no application version equals a slice version. 2.0.0 fails: 1.0.0 stays.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_sliceVersionsUnlikeTheApplicationVersions_keepsTheVersionThatRan(boolean takeover) {
        var h = world();
        var walked = everyApplyWalked(h);
        publishFound(h, "1.0.0", "a1", BILLING_NEXT);

        play(h, SETTLED, List.of(BILLING_NEXT));
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 has completed")
                  .isEqualTo(DeploymentOutcomeStatus.SUCCEEDED);
        publishFound(h, "2.0.0", "a2", BILLING_FAILING);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        awaitRolledBack(h, "2.0.0", List.of(BILLING_NEXT));
        play(h, LONG_ENOUGH, List.of(BILLING_NEXT));
        assertPublished(h, "1.0.0", true);
        assertPublished(h, "2.0.0", false);
        assertTarget(h, BILLING_NEXT, 1, Option.some(app("1.0.0")));
        assertThat(walked).as("applies that name a version that never completed").isEmpty();
    }

    /// #4534: 0.9.0 runs and three more versions are published while the one before is open: each records 0.9.0. Two rollbacks in a row take 1.0.0 and 2.0.0 back, and the rollback of 3.0.0
    /// restores 0.9.0, also when a new leader takes over between the first two.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_chainOfFour_restoresTheOnlyVersionThatDidNotFail(boolean takeover) {
        var h = world();
        var walked = everyApplyWalked(h);
        publishFound(h, "0.9.0", "a0", ORDERS_OLD);

        play(h, SETTLED);
        publishFound(h, "1.0.0", "a1", ORDERS);

        play(h, 3, List.of(ORDERS_OLD));
        publishFound(h, "2.0.0", "a2", ORDERS_V2);

        play(h, 3, List.of(ORDERS_OLD));
        publishFound(h, "3.0.0", "a3", ORDERS_V3);
        awaitRolledBack(h, "1.0.0", List.of(ORDERS_OLD));
        assertThat(outcomeOf(h, "2.0.0").status()).as("control: 2.0.0 is still open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        awaitRolledBack(h, "2.0.0", List.of(ORDERS_OLD));
        awaitRolledBack(h, "3.0.0", List.of(ORDERS_OLD));
        play(h, LONG_ENOUGH, List.of(ORDERS_OLD));
        assertPublished(h, "0.9.0", true);
        assertPublished(h, "1.0.0", false);
        assertPublished(h, "2.0.0", false);
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
        assertThat(walked).as("applies that name a version that never completed").isEmpty();
    }

    /// #4534: 1.0.0 is published while the rollback that removes 0.9.0 is in flight: 0.9.0 is still open, so 1.0.0 records
    /// none, and the rollback of 1.0.0 does not deploy 0.9.0.
    @Test
    void rollback_anApplyOpenedWhileTheRollbackWasInFlight_doesNotRestoreTheRemovedVersion() {
        var walked = new ArrayList<String>();
        var h = openedWhileItsPredecessorWasRemoved(walked);

        awaitRolledBack(h, "1.0.0", List.of());
        play(h, LONG_ENOUGH, List.of());
        assertAll(() -> assertPublished(h, "0.9.0", false),
                  () -> assertThat(walked).as("applies that name a version that never completed").isEmpty());
    }

    /// #4534: 0.9.0 fails, and the same version is published again by a node that has not seen the rollback of the first attempt yet. The second
    /// attempt fails too: the content of the first one does not come back.
    @Test
    void rollback_sameVersionPublishedWhileItsRollbackRemovesIt_doesNotRestoreTheFailedContent() {
        var h = world();
        var walked = everyApplyWalked(h);

        publishFound(h, "0.9.0", "a1", ORDERS_OLD, BILLING);
        var rollback = deadlineRollbackHeld(h);
        var previous = recordedBy(h.store, "0.9.0", ORDERS);

        commitHeld(h, rollback);
        assertPublished(h, "0.9.0", false);
        publishNext(h, "0.9.0", "a2", previous, ORDERS);
        h.onCommitted.run();
        awaitRolledBack(h, "0.9.0", List.of());
        play(h, LONG_ENOUGH, List.of());
        assertThat(outcomeOf(h, "0.9.0").describesAttempt("a2")).as("control: a2 is the attempt rolled back").isTrue();
        assertAll(() -> assertPublished(h, "0.9.0", false),
                  () -> assertThat(versionOf(h, BILLING)).as("the target of a slice only the failed a1 declared").isEqualTo(Option.none()),
                  () -> assertThat(walked).as("applies that name a version that never completed").isEmpty());
    }

    /// #4534: the same over content that ran: the rollback of the first attempt puts it back, and so does the rollback of the second.
    @Test
    void rollback_sameVersionPublishedWhileItsRollbackRestoresTheGoodRecord_restoresTheGoodContent() {
        var h = world();
        var walked = everyApplyWalked(h);
        var good = publishFound(h, "0.9.0", "a0", ORDERS_OLD);

        play(h, SETTLED);
        publishFound(h, "0.9.0", "a1", ORDERS_OLD, BILLING);
        var rollback = deadlineRollbackHeld(h);
        var previous = recordedBy(h.store, "0.9.0", ORDERS);

        commitHeld(h, rollback);
        assertThat(contentOf(h, "0.9.0")).as("control: the good content is back").isEqualTo(good.blueprint());
        publishNext(h, "0.9.0", "a2", previous, ORDERS);
        h.onCommitted.run();
        awaitRolledBack(h, "0.9.0", List.of(ORDERS_OLD));
        play(h, LONG_ENOUGH, List.of(ORDERS_OLD));
        assertThat(outcomeOf(h, "0.9.0").describesAttempt("a2")).as("control: a2 is the attempt rolled back").isTrue();
        assertAll(() -> assertThat(contentOf(h, "0.9.0").equals(good.blueprint())).as("0.9.0 holds the good content").isTrue(),
                  () -> assertThat(versionOf(h, BILLING)).as("the target of a slice only the failed a1 declared").isEqualTo(Option.none()),
                  () -> assertThat(walked).as("applies that name a version that never completed").isEmpty());
    }

    /// #4534: the failed 0.9.0 was removed by its rollback, and the operator deletes it as well, which clears its outcome. The rollback of 1.0.0
    /// does not deploy it.
    @Test
    void rollback_removedPredecessorDeletedByTheOperator_isNotRestored() {
        var walked = new ArrayList<String>();
        var h = openedWhileItsPredecessorWasRemoved(walked);

        settleHeldTargets(h);
        h.seedRemove(new AppBlueprintKey(app("0.9.0")));
        h.seedRemove(new DeploymentOutcomeKey(app("0.9.0")));
        h.drain();
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 is still open").isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        awaitRolledBack(h, "1.0.0", List.of());
        play(h, LONG_ENOUGH, List.of());
        assertAll(() -> assertPublished(h, "0.9.0", false),
                  () -> assertThat(versionOf(h, BILLING)).as("the target of a slice only the failed 0.9.0 declared").isEqualTo(Option.none()),
                  () -> assertThat(walked).as("applies that name a version that never completed").isEmpty());
    }

    /// #4534: 2.0.0 is published by a node whose store still shows 1.0.0 open, after 1.0.0 was rolled back and removed. It records 0.9.0, the last
    /// version that completed, and its rollback restores it.
    @Test
    void rollback_publishedFromALaggingStore_restoresTheLastVersionThatCompleted() {
        var h = world();
        var walked = everyApplyWalked(h);

        publishFound(h, "0.9.0", "a0", ORDERS_OLD);
        play(h, SETTLED);
        publishFound(h, "1.0.0", "a1", ORDERS);
        play(h, 3, List.of(ORDERS_OLD));
        assertThat(versionOf(h, ORDERS)).as("control: 1.0.0 is the target").isEqualTo(Option.some(ORDERS.version()));
        var lagging = recordedBy(h.store, "2.0.0", ORDERS_V2);

        awaitRolledBack(h, "1.0.0", List.of(ORDERS_OLD));
        publishNext(h, "2.0.0", "a2", lagging, ORDERS_V2);
        h.onCommitted.run();
        awaitRolledBack(h, "2.0.0", List.of(ORDERS_OLD));
        play(h, LONG_ENOUGH, List.of(ORDERS_OLD));
        assertAll(() -> assertPublished(h, "0.9.0", true),
                  () -> assertPublished(h, "1.0.0", false),
                  () -> assertPublished(h, "2.0.0", false),
                  () -> assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0"))),
                  () -> assertThat(walked).as("applies that name a version that never completed").isEmpty());
    }

    /// #4534: a version that was only registered is recorded itself, although its apply never closes. The rollback brings the registration back
    /// and writes no target.
    @Test
    void rollback_overARegistration_bringsItBackAndWritesNoTarget() {
        var h = world();
        var registered = publishedNow(h, blueprint("org.example:app:1.0.0", true, "r0", slice(ORDERS, 1, 1, Set.of())));

        publish(h, registered, Option.none());
        play(h, 3, List.of());
        publishFound(h, "1.0.0", "a1", ORDERS);
        awaitRolledBack(h, "1.0.0", List.of());
        play(h, LONG_ENOUGH, List.of());
        assertAll(() -> assertThat(stored(h, "1.0.0").registerOnly()).as("1.0.0 is registered again").isTrue(),
                  () -> assertThat(targetsWrittenByRollbacks(h)).as("targets a rollback wrote").isEmpty());
    }

    private static List<AetherKey> targetsWrittenByRollbacks(FsmHarness h) {
        return h.effects(ClusterEffect.Submit.class)
                .stream()
                .filter(submit -> submit.kind() == SubmitKind.ROLLBACK)
                .flatMap(submit -> submit.transaction().mutations().stream())
                .filter(mutation -> mutation.key() instanceof SliceTargetKey && mutation.replacement().isPresent())
                .map(KVCommand.Mutation::key)
                .toList();
    }

    /// #4534: 1.0.0 is open over 0.9.0, which is deleted and published again: that publish finds 1.0.0 open and records what 1.0.0
    /// recorded, the 0.9.0 that ran. It fails first, then 1.0.0: both go back to the 0.9.0 that ran.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_deletedPredecessorPublishedAgainFails_theSuccessorDoesNotRestoreItself(boolean takeover) {
        var walked = new ArrayList<String>();
        var h = publishedAgainAfterItsDelete(walked);

        failBilling(h);
        awaitRolledBack(h, "0.9.0", List.of(ORDERS_OLD));
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 is still open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        awaitRolledBack(h, "1.0.0", List.of(ORDERS_OLD));
        assertBackAtTheVersionThatRan(h, walked);
    }

    /// #4534: the same after 0.9.0 was removed by its own rollback, with 1.0.0 opened while that rollback was in flight.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_removedPredecessorPublishedAgainFails_theSuccessorDoesNotRestoreItself(boolean takeover) {
        var walked = new ArrayList<String>();
        var h = openedWhileItsPredecessorWasRemoved(walked);

        settleHeldTargets(h);
        play(h, 3, List.of());
        publishFound(h, "0.9.0", "a2", ORDERS_OLD, BILLING);
        play(h, 3, List.of());
        failBilling(h);
        awaitRolledBack(h, "0.9.0", List.of());
        assertSuccessorEndsLikeAFirstPublish(h, walked, takeover, List.of());
    }

    /// #4534: the other order: 1.0.0 fails first and leaves the newer publish of 0.9.0 alone. That one fails too and goes back to the 0.9.0 that ran.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_successorOfAVersionPublishedAgainFailsFirst_thatVersionDoesNotRestoreItself(boolean takeover) {
        var walked = new ArrayList<String>();
        var h = publishedAgainAfterItsDelete(walked);

        awaitRolledBack(h, "1.0.0", List.of(ORDERS_OLD));
        assertThat(outcomeOf(h, "0.9.0").status()).as("control: 0.9.0 is still open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        awaitRolledBack(h, "0.9.0", List.of(ORDERS_OLD));
        assertBackAtTheVersionThatRan(h, walked);
    }

    private static void assertBackAtTheVersionThatRan(FsmHarness h, List<String> walked) {
        play(h, LONG_ENOUGH, List.of(ORDERS_OLD));
        assertAll(() -> assertThat(walked).as("applies that name a version that never completed").isEmpty(),
                  () -> assertPublished(h, "0.9.0", true),
                  () -> assertPublished(h, "1.0.0", false),
                  () -> assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0"))),
                  () -> assertThat(versionOf(h, BILLING)).as("a slice only the failed 0.9.0 declared").isEqualTo(Option.none()));
    }

    /// #4534: 0.9.0 runs, 1.0.0 is published over it, then 0.9.0 again with other content. 1.0.0 fails, then the second 0.9.0: its apply names the
    /// record it overwrote, the 0.9.0 that ran, and that one is restored.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollback_chainBackToTheFirstVersion_restoresTheRecordThatRan(boolean takeover) {
        var h = world();
        var walked = everyApplyWalked(h);
        var good = publishFound(h, "0.9.0", "a0", ORDERS_OLD);

        play(h, SETTLED);
        publishFound(h, "1.0.0", "a1", ORDERS);
        play(h, 3, List.of(ORDERS_OLD));
        publishFound(h, "0.9.0", "a2", ORDERS_OLD, BILLING);
        awaitRolledBack(h, "1.0.0", List.of(ORDERS_OLD));
        assertThat(outcomeOf(h, "0.9.0").status()).as("control: the second 0.9.0 is still open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        awaitRolledBack(h, "0.9.0", List.of(ORDERS_OLD));
        play(h, LONG_ENOUGH, List.of(ORDERS_OLD));
        assertThat(walked).as("applies that name a version that never completed").isEmpty();
        assertThat(contentOf(h, "0.9.0")).as("the stored content of 0.9.0").isEqualTo(good.blueprint());
        assertPublished(h, "1.0.0", false);
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
        assertThat(versionOf(h, BILLING)).as("a slice only the failed content declared").isEqualTo(Option.none());
    }

    private static void assertSuccessorEndsLikeAFirstPublish(FsmHarness h, List<String> walked, boolean takeover, List<Artifact> starting) {
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 is still open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        awaitRolledBack(h, "1.0.0", starting);
        play(h, LONG_ENOUGH, starting);
        assertAll(() -> assertThat(walked).as("applies that name a version that never completed").isEmpty(),
                  () -> assertPublished(h, "0.9.0", false),
                  () -> assertPublished(h, "1.0.0", false),
                  () -> assertThat(versionOf(h, ORDERS)).as("the target of 1.0.0").isEqualTo(Option.none()),
                  () -> assertThat(outcomeOf(h, "1.0.0").cause()).isEqualTo("apply-deadline-exceeded"));
    }

    /// 0.9.0 ran and was deleted while 1.0.0 was open over it. It is published again, with one more slice, and both are open.
    private static FsmHarness publishedAgainAfterItsDelete(List<String> walked) {
        var h = world();

        walkEveryApply(h, walked);
        publishFound(h, "0.9.0", "a0", ORDERS_OLD);

        play(h, SETTLED);
        publishFound(h, "1.0.0", "a1", ORDERS);
        play(h, 3, List.of(ORDERS_OLD));
        h.seedRemove(new AppBlueprintKey(app("0.9.0")));
        h.seedRemove(new DeploymentOutcomeKey(app("0.9.0")));
        h.drain();
        publishFound(h, "0.9.0", "a2", ORDERS_OLD, BILLING);
        play(h, 3, List.of(ORDERS_OLD));

        return h;
    }

    private static AppBlueprintValue stored(FsmHarness h, String version) {
        return (AppBlueprintValue) h.store.get(new AppBlueprintKey(app(version))).unwrap();
    }

    private static void failBilling(FsmHarness h) {
        var core = CORES.stream().filter(node -> h.store.get(new SliceDesiredKey(node, BILLING)).isPresent()).findFirst();

        assertThat(core).as("control: a node has a goal for billing").isPresent();
        core.ifPresent(node -> node(h, node, h.admissions.get(node).token()).fails(BILLING, true));
        h.drain();
    }

    /// #4534: walks every apply row after every publish and every committed transaction from now on. An apply names only a version that had
    /// completed, a registration, or none. A restored record carries the attempt it was restored under, so the attempt is not compared.
    private static List<String> everyApplyWalked(FsmHarness h) {
        var found = new ArrayList<String>();

        walkEveryApply(h, found);

        return found;
    }

    private static void walkEveryApply(FsmHarness h, List<String> found) {
        var completed = new HashSet<AppBlueprintValue>();

        h.onCommitted = () -> walkApplies(h, completed, found);
    }

    private static void walkApplies(FsmHarness h, Set<AppBlueprintValue> completed, List<String> found) {
        var entries = h.snapshot().entries();

        entries.forEach(put -> noteCompleted(h, put, completed));
        entries.forEach(put -> walkApply(put, completed, found));
    }

    private static void noteCompleted(FsmHarness h, ClusterInput.KvPut put, Set<AppBlueprintValue> completed) {
        if (put.key() instanceof DeploymentOutcomeKey(var id) && put.value() instanceof DeploymentOutcomeValue outcome && outcome.status() == DeploymentOutcomeStatus.SUCCEEDED) {
            h.store.get(new AppBlueprintKey(id))
                   .map(AppBlueprintValue.class::cast)
                   .filter(value -> outcome.describesAttempt(value.attemptId()))
                   .onPresent(value -> completed.add(withoutAttempt(value)));
        }
    }

    private static void walkApply(ClusterInput.KvPut put, Set<AppBlueprintValue> completed, List<String> found) {
        if (put.key() instanceof DeploymentApplyKey(var id) && put.value() instanceof AetherValue.DeploymentApplyValue apply) {
            apply.previous()
                 .filter(named -> !named.registerOnly() && !completed.contains(withoutAttempt(named)))
                 .onPresent(named -> found.add(id.asString() + " " + apply.attemptId() + " names " + named.blueprint().id().asString() + " " + named.attemptId()));
        }
    }

    private static AppBlueprintValue withoutAttempt(AppBlueprintValue value) {
        return AppBlueprintValue.appBlueprintValue(value.blueprint(), value.registerOnly(), "", value.declaredRoutes(), value.publishedAt());
    }

    private static void commitHeld(FsmHarness h, ClusterEffect.Submit rollback) {
        h.holdKinds = Set.of();
        assertThat(h.applyHeld(rollback.correlationId())).as("control: the rollback commits").isInstanceOf(Settlement.Accepted.class);
        h.settleHeld(rollback, new Settlement.Accepted());
    }

    private static void settleHeldTargets(FsmHarness h) {
        List.copyOf(h.held.values()).forEach(submit -> h.settleHeld(submit, h.applyHeld(submit.correlationId())));
    }

    /// 1.0.0 opened while the rollback that removes 0.9.0 was in flight.
    private static FsmHarness openedWhileItsPredecessorWasRemoved(List<String> walked) {
        var h = world();

        walkEveryApply(h, walked);
        publishFound(h, "0.9.0", "a0", ORDERS_OLD, BILLING);
        var rollback = deadlineRollbackHeld(h);

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        publishFound(h, "1.0.0", "a1", ORDERS);
        commitHeld(h, rollback);

        return h;
    }

    private static ClusterEffect.Submit deadlineRollbackHeld(FsmHarness h) {
        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        for (var waited = 0L; waited <= 2 * h.settings.timing().applyDeadline() && h.held.isEmpty(); waited += h.settings.timing().tick()) {
            play(h, 1, List.of());
        }

        return heldRollback(h);
    }

    private static void awaitRolledBack(FsmHarness h, String version, List<Artifact> starting) {
        for (var waited = 0L; waited <= 2 * h.settings.timing().applyDeadline() && outcomeOf(h, version).status() != DeploymentOutcomeStatus.ROLLED_BACK; waited += h.settings.timing().tick()) {
            play(h, 1, starting);
        }

        assertThat(outcomeOf(h, version).status()).as("control: " + version + " is rolled back")
                  .isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
    }

    private static void assertPublished(FsmHarness h, String version, boolean expected) {
        assertThat(h.store.get(new AppBlueprintKey(app(version))).isPresent()).as(version + " is published").isEqualTo(expected);
    }

    /// Version 0.9.0 with `artifacts`, the first of which declares one route.
    private static AppBlueprintValue withListRoute(FsmHarness h, String attempt, Artifact... artifacts) {
        var slices = Stream.of(artifacts).map(artifact -> slice(artifact, 1, 1, Set.of())).toArray(ResolvedSlice[]::new);
        var value = blueprint("org.example:app:0.9.0", false, attempt, slices);

        return publishedNow(h,
                            AppBlueprintValue.appBlueprintValue(value.blueprint(),
                                                                false,
                                                                attempt,
                                                                Map.of(artifacts[0], List.of(RouteFixtures.LIST)),
                                                                1L));
    }

    private static ExpandedBlueprint contentOf(FsmHarness h, String version) {
        return ((AppBlueprintValue) h.store.get(new AppBlueprintKey(app(version))).unwrap()).blueprint();
    }

    private static Set<Artifact> declaredRouteArtifacts(FsmHarness h) {
        return h.snapshot()
                .entries()
                .stream()
                .map(ClusterInput.KvPut::key)
                .filter(DeclaredRouteKey.class::isInstance)
                .map(key -> ((DeclaredRouteKey) key).artifact())
                .collect(Collectors.toSet());
    }

    /// The leader is lost after its rollback was refused and before it decides again: the new leader rolls back for the mark of the failure, long
    /// before the apply deadline.
    @Test
    void rollback_leaderLostAfterTheRefusal_theNextOneRollsBack() {
        var h = failedWithItsRollbackHeld();

        scaleWhileHeld(h, 2);
        h.holdKinds = Set.of();
        changeLeader(h, Order.SORTED);
        play(h, 2, othersThanOrdersV1());
        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertThat(outcomeOf(h, "1.0.0").cause()).isEqualTo(Outcomes.MARKED_CAUSE);
        assertTarget(h, ORDERS_OLD, 2, Option.some(app("0.9.0")));
    }

    /// C-4395-OWNER am6: a target without an owner that runs the failed version gets the version back and no owner; the operator is told.
    @Test
    void rollback_ownerlessTargetRunsTheFailedVersion_setsTheVersionBackAndWarns() {
        var h = failingOverOwnerless(ORDERS.version());

        assertTarget(h, ORDERS_OLD, 1, Option.none());
        assertThat(h.warns("rollback-ownerless-target")).anyMatch(warn -> warn.message()
                                                                              .contains("org.example:orders back from version 1.0.0 to 0.9.0"));
    }

    /// C-4395-OWNER am6: a target without an owner that runs a version the rolled-back blueprint does not declare stays as it is.
    @Test
    void rollback_ownerlessTargetRunsAnotherVersion_leavesIt() {
        var h = failingOverOwnerless(ORDERS_V3.version());

        assertTarget(h, ORDERS_V3, 1, Option.none());
        assertThat(h.warns("rollback-ownerless-target")).isEmpty();
    }

    /// A target without an owner that was removed is an absent target like any other: the restored version declares the slice, so it owns the new one.
    @Test
    void rollback_ownerlessTargetRemoved_isCreatedOwnedByTheRestoredVersion() {
        var h = overOwnerless(ORDERS.version());

        h.seedRemove(new SliceTargetKey(ORDERS.base()));
        passDeadline(h, othersThanOrdersV1());
        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertTarget(h, ORDERS_OLD, 1, Option.some(app("0.9.0")));
        assertThat(h.warns("rollback-ownerless-target")).isEmpty();
    }

    /// C-4395-OWNER am8: OTHER declares BILLING and its target has no owner. 1.0.0 declares BILLING too and fails: the target stays. `held`: no put
    /// of 1.0.0 commits before its deadline. The leader changes, because only a new leader indexes a refused blueprint and ends its apply.
    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void failedApply_ownerlessTargetAnotherBlueprintDeclares_keepsTheTarget(boolean withPrevious, boolean held) {
        var h = otherRunsOnAnOwnerlessTarget();
        var previous = withPrevious
                       ? Option.some(publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD))
                       : Option.<AppBlueprintValue>none();

        play(h, SETTLED);
        h.holdKinds = held
                      ? Set.of(SubmitKind.TARGETS)
                      : Set.of();
        publishNext(h, "1.0.0", "a1", previous, ORDERS, BILLING);
        changeLeader(h, Order.SORTED);
        passDeadline(h, othersThanOrdersV1());
        h.holdKinds = Set.of();
        play(h, LONG_ENOUGH, othersThanOrdersV1());
        assertThat(h.store.get(new DeploymentApplyKey(app("1.0.0"))).isPresent()).as("control: the apply of 1.0.0 has ended")
                  .isFalse();
        assertThat(h.store.get(new AppBlueprintKey(OTHER)).isPresent()).as("control: OTHER is published").isTrue();
        assertThat(versionOf(h, BILLING)).as("the target OTHER declares").isEqualTo(Option.some(BILLING.version()));
    }

    /// C-4395-OWNER am8: the refusal names the slice and the blueprint that declares it.
    @Test
    void publish_ownerlessTargetAnotherBlueprintDeclares_isRefused() {
        var h = otherRunsOnAnOwnerlessTarget();
        var published = publishNext(h, "1.0.0", "a1", Option.none(), ORDERS, BILLING);

        play(h, 1, othersThanOrdersV1());
        assertTarget(h, BILLING, 1, Option.none());
        assertThat(h.warns("blueprint-rejected")).singleElement()
                  .satisfies(warn -> assertThat(warn.message()).contains(BILLING.base().asString(),
                                                                         OTHER.asString()));
        assertThat(Blueprints.conflictingOwner(h.model(), published))
                  .isEqualTo(Option.some(Blueprints.SliceHeld.sliceHeld(BILLING.base(), OTHER)));
    }

    @Test
    void publish_ownerlessTargetNobodyElseDeclares_takesIt() {
        var h = otherIsGoneFromAnOwnerlessTarget();

        publishNext(h, "1.0.0", "a1", Option.none(), ORDERS, BILLING);
        play(h, 1, othersThanOrdersV1());
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertTarget(h, BILLING, 1, Option.some(app("1.0.0")));
    }

    @Test
    void publish_ownerlessTargetOnlyARegistrationDeclares_takesIt() {
        var h = otherIsGoneFromAnOwnerlessTarget();

        publish(h, publishedNow(h, blueprint(OTHER_NEXT.asString(), true, "o2", slice(BILLING, 1, 1, Set.of()))));
        publishNext(h, "1.0.0", "a1", Option.none(), ORDERS, BILLING);
        play(h, 1, othersThanOrdersV1());
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertTarget(h, BILLING, 1, Option.some(app("1.0.0")));
    }

    @Test
    void publish_nextVersionOfTheApplicationThatDeclaresTheOwnerlessTarget_takesIt() {
        var h = otherRunsOnAnOwnerlessTarget();

        publishOtherNext(h);
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertTarget(h, BILLING_NEXT, 1, Option.some(OTHER_NEXT));
    }

    /// A new leader indexes the refused 1.0.0 like any other blueprint. OTHER declared BILLING first, so 1.0.0 holds nothing against it.
    @Test
    void publish_nextVersionAfterALeaderChange_isNotRefusedForTheRefusedBlueprint() {
        var h = otherRunsOnAnOwnerlessTarget();

        publishNext(h, "1.0.0", "a1", Option.none(), ORDERS, BILLING);
        changeLeader(h, Order.SORTED);
        h.clearLog();
        publishOtherNext(h);
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertTarget(h, BILLING_NEXT, 1, Option.some(OTHER_NEXT));
    }

    /// C-4395-OWNER am9: the place of OTHER is that of its first version, so its next version is held by nobody, also when a new leader judges it.
    @Test
    void publish_nextVersionOfTheFirstDeclarerJudgedByANewLeader_takesTheOwnerlessTarget() {
        var h = otherRunsOnAnOwnerlessTarget();

        publishNext(h, "1.0.0", "a1", Option.none(), ORDERS, BILLING);
        holding(h, SubmitKind.TARGETS, held -> publishOther(held, OTHER_NEXT, "o2", Option.none(), BILLING_NEXT));
        assertTarget(h, BILLING, 1, Option.none());
        changeLeader(h, Order.SORTED);
        play(h, 1, othersThanOrdersV1());
        assertTarget(h, BILLING_NEXT, 1, Option.some(OTHER_NEXT));
    }

    /// C-4395-OWNER am9: the same version published again replaces its record; what it replaced is in its open apply, and that keeps the place.
    @Test
    void publish_firstDeclarerPublishesItsVersionAgainJudgedByANewLeader_takesTheOwnerlessTarget() {
        var h = otherRunsOnAnOwnerlessTarget();
        var first = h.store.get(new AppBlueprintKey(OTHER)).map(AppBlueprintValue.class::cast);

        publishNext(h, "1.0.0", "a1", Option.none(), ORDERS, BILLING);
        holding(h, SubmitKind.TARGETS, held -> publishOther(held, OTHER, "o2", first, BILLING_NEXT));
        assertTarget(h, BILLING, 1, Option.none());
        changeLeader(h, Order.SORTED);
        play(h, 1, othersThanOrdersV1());
        assertTarget(h, BILLING_NEXT, 1, Option.some(OTHER));
    }

    /// C-4395-OWNER am9: 1.0.0 was refused for OTHER, and so is the version after it.
    @Test
    void publish_nextVersionOfTheSecondDeclarer_isRefusedByName() {
        var h = otherRunsOnAnOwnerlessTarget();

        publishNext(h, "1.0.0", "a1", Option.none(), BILLING);
        changeLeader(h, Order.SORTED);
        h.clearLog();
        publishNext(h, "1.1.0", "a2", Option.none(), BILLING_NEXT);
        play(h, 1, othersThanOrdersV1());
        assertRefusedForOther(h);
        assertTarget(h, BILLING, 1, Option.none());
    }

    /// C-4395-OWNER am9: the last version of OTHER does not declare BILLING, so OTHER holds it no longer, although its first version is still stored.
    @Test
    void publish_nextVersionOfTheSecondDeclarerAfterTheFirstDroppedTheSlice_takesTheOwnerlessTarget() {
        var h = otherRunsOnAnOwnerlessTarget();

        publishNext(h, "1.0.0", "a1", Option.none(), BILLING);
        publishOther(h, OTHER_NEXT, "o2", Option.none(), ORDERS_V2);
        assertThat(h.store.get(new AppBlueprintKey(OTHER)).isPresent()).as("control: the first version of OTHER is stored").isTrue();
        assertTarget(h, BILLING, 1, Option.none());
        h.clearLog();
        publishNext(h, "1.1.0", "a2", Option.none(), BILLING_NEXT);
        play(h, 1, othersThanOrdersV1());
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertTarget(h, BILLING_NEXT, 1, Option.some(app("1.1.0")));
    }

    /// C-4395-OWNER am9: 0.9.0 declared BILLING and 1.0.0 dropped it, so 2.0.0 declares it newly and does not get the place of 0.9.0 back.
    @Test
    void publish_applicationDeclaresTheOwnerlessTargetAgainAfterDroppingIt_isRefused() {
        var h = world();

        publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD, BILLING);
        play(h, SETTLED);
        publishNext(h, "1.0.0", "a1", Option.none(), ORDERS_V2);
        play(h, SETTLED);
        disown(h, BILLING);
        publishOther(h, OTHER, "o1", Option.none(), BILLING);
        assertTarget(h, BILLING, 1, Option.some(OTHER));
        disown(h, BILLING);
        h.clearLog();
        publishNext(h, "2.0.0", "a2", Option.none(), ORDERS_V3, BILLING_NEXT);
        play(h, 1, othersThanOrdersV1());
        assertRefusedForOther(h);
        assertTarget(h, BILLING, 1, Option.none());
    }

    /// C-4395-OWNER am9: OTHER dropped BILLING after 1.0.0 was published, so 1.0.0 stays refused when a new leader judges it again.
    @Test
    void redrive_refusedBlueprintAfterTheFirstDeclarerDroppedTheSlice_staysRefused() {
        var h = otherRunsOnAnOwnerlessTarget();

        publishNext(h, "1.0.0", "a1", Option.none(), ORDERS, BILLING);
        publishOther(h, OTHER_NEXT, "o2", Option.none(), UNSHARED);
        changeLeader(h, Order.SORTED);
        assertThat(h.store.get(new DeploymentApplyKey(app("1.0.0"))).isPresent()).as("control: the apply of 1.0.0 is open").isTrue();
        assertThat(versionOf(h, ORDERS)).as("control: nobody holds ORDERS, the other slice of 1.0.0").isEqualTo(Option.none());
        play(h, SETTLED, List.of(ORDERS, BILLING, UNSHARED));
        assertTarget(h, BILLING, 1, Option.none());
    }

    /// C-4395-OWNER am9: 1.0.0 declares BILLING newly while OTHER holds it. The clock of its node is behind the clock that stamped OTHER.
    @Test
    void publish_newlyDeclaringApplicationWithASlowClock_isRefusedByName() {
        var h = otherRunsOnAnOwnerlessTarget();
        var newcomer = blueprint("org.example:app:1.0.0", false, "a1", slice(BILLING_NEXT, 1, 1, Set.of()));

        publish(h, AppBlueprintValue.appBlueprintValue(newcomer.blueprint(), false, newcomer.attemptId(), newcomer.declaredRoutes(), 1L));
        play(h, 1, othersThanOrdersV1());
        assertRefusedForOther(h);
        assertTarget(h, BILLING, 1, Option.none());
    }

    /// C-4395-OWNER am10: the clock that stamped OTHER is an hour ahead of the node that publishes 1.0.0. The new leader judges by the stored
    /// times alone, so they must say what the live judgement said.
    @Test
    void publish_refusedByAnOwnerStampedAheadOfTheClock_staysRefusedByANewLeader(@TempDir Path dir) throws IOException {
        var h = otherRunsOnAnOwnerlessTarget(world(), System.currentTimeMillis() + ONE_HOUR_MS);

        publishThroughTheService(h, sliceJar(dir, BILLING_NEXT));
        play(h, 1, othersThanOrdersV1());
        assertRefusedForOther(h);
        changeLeader(h, Order.SORTED);
        assertThat(h.store.get(new DeploymentApplyKey(app("1.0.0"))).isPresent()).as("control: the apply of 1.0.0 is open").isTrue();
        play(h, SETTLED, List.of(BILLING, BILLING_NEXT));
        assertTarget(h, BILLING, 1, Option.none());
    }

    private static void publishThroughTheService(FsmHarness h, Path jar) {
        Repository repository = artifact -> Result.lift(Causes::fromThrowable, () -> jar.toUri().toURL())
                                                  .flatMap(url -> Location.location(artifact, url))
                                                  .async();

        BlueprintService.blueprintService(new PublishingNode(batch -> commit(h, batch)), h.store, repository, true)
                        .publish(BILLING_NEXT_DSL)
                        .await()
                        .onFailure(cause -> assertThat(cause.message()).isNull());
        h.drain();
    }

    private static Path sliceJar(Path dir, Artifact slice) throws IOException {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();

        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue(SliceManifest.SLICE_ARTIFACT_ATTR, slice.asString());
        attributes.putValue(SliceManifest.SLICE_CLASS_ATTR, "org.example.billing.BillingSlice");
        attributes.putValue(SliceManifest.ENVELOPE_VERSION_ATTR, "1000");

        var jar = dir.resolve(slice.artifactId().id() + "-" + slice.version().withQualifier() + ".jar");

        try (var out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new ZipEntry("org/example/billing/"));
            out.closeEntry();
        }

        return jar;
    }

    /// Commits what the service publishes into the store of the harness.
    private static void commit(FsmHarness h, List<KVCommand<AetherKey>> batch) {
        batch.stream()
             .filter(KVCommand.Put.class::isInstance)
             .map(command -> (KVCommand.Put<AetherKey, ?>) command)
             .forEach(put -> h.seed(put.key(), (AetherValue) put.value()));
    }

    /// Hands every batch the service publishes to `publishes`.
    private record PublishingNode(Consumer<List<KVCommand<AetherKey>>> publishes) implements ClusterNode<KVCommand<AetherKey>> {
        @Override
        public NodeId self() {
            return CORE_1;
        }

        @Override
        public TopologyManager topologyManager() {
            return null;
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> batch) {
            publishes.accept(batch);

            return Promise.success(List.of());
        }
    }

    private static void assertRefusedForOther(FsmHarness h) {
        assertThat(h.warns("blueprint-rejected")).singleElement()
                  .satisfies(warn -> assertThat(warn.message()).contains(BILLING.base().asString(),
                                                                         OTHER.asString()));
    }

    /// 1.0.0 over 0.9.0 failed for good and its rollback has not committed.
    private static FsmHarness failedWithItsRollbackHeld() {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD);

        play(h, SETTLED);
        publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS);
        playWhileOrdersV1DoesNotStart(h);
        failOrdersHoldingTheRollback(h);

        return h;
    }

    private static void failOrdersHoldingTheRollback(FsmHarness h) {
        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        CORES.stream()
             .filter(core -> h.store.get(new SliceDesiredKey(core, ORDERS))
                                    .isPresent())
             .limit(1)
             .forEach(core -> node(h,
                                   core,
                                   h.admissions.get(core).token()).fails(ORDERS, true));
        h.drain();
        assertThat(h.model().judgments.get(ORDERS).isPresent()).as("control: the judgment of the failure is committed")
                  .isTrue();
    }

    private static FsmHarness rolledBackAfterTheFreeSliceWasTaken(boolean slowClock) {
        var h = refusedAfterTheFreeSliceWasTaken(slowClock);
        var next = heldRollback(h);

        h.holdKinds = Set.of();
        assertThat(h.applyHeld(next.correlationId())).as("control: the next rollback commits")
                  .isInstanceOf(Settlement.Accepted.class);
        h.settleHeld(next, new Settlement.Accepted());

        return h;
    }

    /// The first rollback is refused, the next one is in flight.
    private static FsmHarness refusedAfterTheFreeSliceWasTaken(boolean slowClock) {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD, BILLING);

        play(h, SETTLED);
        publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS);
        h.seedRemove(new AppBlueprintKey(app("0.9.0")));
        h.seedRemove(new DeploymentOutcomeKey(app("0.9.0")));
        h.drain();
        playWhileOrdersV1DoesNotStart(h);
        assertThat(versionOf(h, BILLING)).as("control: BILLING is free").isEqualTo(Option.none());
        failOrdersHoldingTheRollback(h);
        var rollback = heldRollback(h);
        var other = blueprint(OTHER.asString(), false, "o1", slice(BILLING, 1, 1, Set.of()));

        publish(h,
                slowClock
                ? AppBlueprintValue.appBlueprintValue(other.blueprint(),
                                                      false,
                                                      other.attemptId(),
                                                      other.declaredRoutes(),
                                                      1L)
                : publishedNow(h, other));
        assertTarget(h, BILLING, 1, Option.some(OTHER));
        assertThat(h.applyHeld(rollback.correlationId())).as("control: the rollback expected no target of BILLING")
                  .isInstanceOf(Settlement.Refused.class);
        settleRefused(h, rollback);

        return h;
    }

    /// 1.0.0 is rolled back, and 0.9.0 was published again (a9, with a slice that never starts) before its rollback committed.
    private static FsmHarness rolledBackBesideANewerPublish() {
        var h = refusedAfterTheRestoredVersionWasPublishedAgain();
        var next = heldRollback(h);

        h.holdKinds = Set.of();
        assertThat(h.applyHeld(next.correlationId())).as("control: the next rollback commits")
                  .isInstanceOf(Settlement.Accepted.class);
        h.settleHeld(next, new Settlement.Accepted());
        play(h, SETTLED, List.of(ORDERS_OLD, BILLING));
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 is rolled back")
                  .isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);

        return h;
    }

    /// The first rollback of 1.0.0 is refused because 0.9.0 was published again without BILLING; the next one is in flight.
    private static FsmHarness refusedAfterTheRestoredVersionWasPublishedAgain() {
        return refusedAfterTheRestoredVersionWasPublishedAgain(_ -> {});
    }

    private static FsmHarness refusedAfterTheRestoredVersionWasPublishedAgain(Consumer<FsmHarness> beforeTheRefusal) {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD, BILLING);

        play(h, SETTLED);
        publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS);
        playWhileOrdersV1DoesNotStart(h);
        failOrdersHoldingTheRollback(h);
        var rollback = heldRollback(h);

        publishNext(h, "0.9.0", "a9", Option.some(old), ORDERS_V3);
        h.seedRemove(new SliceTargetKey(BILLING.base()));
        beforeTheRefusal.accept(h);
        h.drain();
        settleRefused(h, refusedHeld(h, rollback));

        return h;
    }

    private static ClusterEffect.Submit heldRollback(FsmHarness h) {
        assertThat(h.held.values()).as("control: one rollback is in flight").hasSize(1);

        return h.held.values()
                     .iterator()
                     .next();
    }

    /// The target moves to `instances` while the rollback is in flight, so the applier refuses the rollback; its leader has not heard of it.
    private static ClusterEffect.Submit scaleWhileHeld(FsmHarness h, int instances) {
        var rollback = heldRollback(h);

        h.seed(new SliceTargetKey(ORDERS.base()), targetOf(h, ORDERS).withInstances(instances));
        h.drain();
        assertThat(h.applyHeld(rollback.correlationId())).as("control: the target moved")
                  .isInstanceOf(Settlement.Refused.class);

        return rollback;
    }

    private static ClusterEffect.Submit refusedHeld(FsmHarness h, ClusterEffect.Submit rollback) {
        assertThat(h.applyHeld(rollback.correlationId())).as("control: the rollback is refused")
                  .isInstanceOf(Settlement.Refused.class);

        return rollback;
    }

    private static void settleRefused(FsmHarness h, ClusterEffect.Submit rollback) {
        h.settleHeld(rollback, h.refused(rollback));
    }

    private static FsmHarness failingOverOwnerless(Version running) {
        var h = overOwnerless(running);

        rollBackHoldingTargets(h);
        play(h, LONG_ENOUGH, othersThanOrdersV1());

        return h;
    }

    /// 1.0.0 is open over 0.9.0 and its target has lost its owner; it runs `running`.
    private static FsmHarness overOwnerless(Version running) {
        var h = world();
        var old = publishNext(h, "0.9.0", "a0", Option.none(), ORDERS_OLD);

        play(h, SETTLED);
        publishNext(h, "1.0.0", "a1", Option.some(old), ORDERS);
        playWhileOrdersV1DoesNotStart(h);
        var target = targetOf(h, ORDERS);

        h.seed(new SliceTargetKey(ORDERS.base()),
               new SliceTargetValue(running,
                                    target.targetInstances(),
                                    target.minInstances(),
                                    Option.none(),
                                    target.placement(),
                                    target.updatedAt(),
                                    target.maxInstances(),
                                    target.scaleUpThreshold(),
                                    target.scaleDownThreshold()));

        return h;
    }

    /// OTHER runs BILLING and its apply has ended; the target has lost its owner.
    private static FsmHarness otherRunsOnAnOwnerlessTarget() {
        var h = world();

        return otherRunsOnAnOwnerlessTarget(h, ++h.wallMs);
    }

    private static FsmHarness otherRunsOnAnOwnerlessTarget(FsmHarness h, long publishedAt) {
        var other = blueprint(OTHER.asString(), false, "o1", slice(BILLING, 1, 1, Set.of()));

        publish(h, AppBlueprintValue.appBlueprintValue(other.blueprint(), false, other.attemptId(), other.declaredRoutes(), publishedAt));
        play(h, SETTLED);
        assertThat(h.store.get(new DeploymentApplyKey(OTHER)).isPresent()).as("control: the apply of OTHER has ended").isFalse();
        disown(h, BILLING);
        assertTarget(h, BILLING, 1, Option.none());

        return h;
    }

    private static FsmHarness otherIsGoneFromAnOwnerlessTarget() {
        var h = otherRunsOnAnOwnerlessTarget();

        h.seedRemove(new AppBlueprintKey(OTHER));
        h.drain();
        assertTarget(h, BILLING, 1, Option.none());

        return h;
    }

    private static void publishOtherNext(FsmHarness h) {
        publishOther(h, OTHER_NEXT, "o2", Option.none(), BILLING_NEXT);
    }

    private static void publishOther(FsmHarness h,
                                     BlueprintId id,
                                     String attempt,
                                     Option<AppBlueprintValue> previous,
                                     Artifact artifact) {
        publish(h, publishedNow(h, blueprint(id.asString(), false, attempt, slice(artifact, 1, 1, Set.of()))), previous);
        play(h, 1, othersThanOrdersV1());
    }

    private static void disown(FsmHarness h, Artifact artifact) {
        var target = targetOf(h, artifact);

        h.seed(new SliceTargetKey(artifact.base()),
               new SliceTargetValue(target.currentVersion(),
                                    target.targetInstances(),
                                    target.minInstances(),
                                    Option.none(),
                                    target.placement(),
                                    target.updatedAt(),
                                    target.maxInstances(),
                                    target.scaleUpThreshold(),
                                    target.scaleDownThreshold()));
        h.drain();
    }

    /// The deadline of 1.0.0 passes and no target batch commits after the rollback; then a new leader takes over.
    private static void rollBackAndLoseTheLeader(FsmHarness h) {
        rollBackHoldingTargets(h);
        changeLeader(h, Order.SORTED);
        play(h, LONG_ENOUGH, othersThanOrdersV1());
    }

    /// The deadline of 1.0.0 passes and no target batch commits meanwhile, the re-drive of its open apply included.
    private static void rollBackHoldingTargets(FsmHarness h) {
        h.holdKinds = Set.of(SubmitKind.TARGETS);
        for (var waited = 0L; waited <= 2 * h.settings.timing().applyDeadline() && outcomeOf(h, "1.0.0").status() != DeploymentOutcomeStatus.ROLLED_BACK; waited += h.settings.timing()
                                                                                                                                                                              .tick()) {
            play(h, 1, othersThanOrdersV1());
        }

        h.holdKinds = Set.of();
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: rolled back")
                  .isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
    }

    private static List<Artifact> othersThanOrdersV1() {
        return SLICES.stream()
                     .filter(slice -> !slice.equals(ORDERS))
                     .toList();
    }

    private static void assertTarget(FsmHarness h, Artifact artifact, int instances, Option<BlueprintId> owner) {
        assertThat(versionOf(h, artifact)).as("the version of %s",
                                              artifact.base())
                  .isEqualTo(Option.some(artifact.version()));
        assertThat(targetOf(h, artifact).targetInstances()).as("the count of %s", artifact.base()).isEqualTo(instances);
        assertThat(targetOf(h, artifact).owningBlueprint()).as("the owner of %s", artifact.base()).isEqualTo(owner);
    }

    private static SliceTargetValue targetOf(FsmHarness h, Artifact artifact) {
        return (SliceTargetValue) h.store.get(new SliceTargetKey(artifact.base()))
                                         .unwrap();
    }

    private static FsmHarness world() {
        var world = MbWorld.world(CORE_1, CORE_2, CORE_3);

        world.admit(CORE_1, 11L);
        world.admit(CORE_2, 12L);
        world.admit(CORE_3, 13L);
        world.activate();

        return world.h;
    }

    /// The publishes commit, the leader is lost before any of their targets does, and the new leader runs for a while.
    private static FsmHarness undeclared(Consumer<FsmHarness> publishes) {
        return undeclared(LONG_ENOUGH, publishes);
    }

    private static FsmHarness undeclared(int rounds, Consumer<FsmHarness> publishes) {
        var h = world();

        holding(h, SubmitKind.TARGETS, publishes);
        changeLeader(h, Order.SORTED);
        play(h, rounds);

        return h;
    }

    /// The nodes report nothing for the slice of 1.0.0: one ACTIVE instance of it would close the apply that the scenario needs open.
    private static void playWhileOrdersV1DoesNotStart(FsmHarness h) {
        play(h,
             SETTLED,
             SLICES.stream().filter(slice -> !slice.equals(ORDERS)).toList());
    }

    /// 1.0.0 over `old`, then 2.0.0 over 1.0.0; 2.0.0 is deployed and the deadline of 1.0.0 passes.
    private static void overtake(FsmHarness h, AppBlueprintValue old, boolean takeover, Artifact... slices) {
        var first = publishNext(h, "1.0.0", "a1", Option.some(old), slices);

        publishNext(h, "2.0.0", "a2", Option.some(first), ORDERS_V2);
        playWhileOrdersV1DoesNotStart(h);
        assertThat(outcomeOf(h, "1.0.0").status()).as("control: 1.0.0 is open")
                  .isEqualTo(DeploymentOutcomeStatus.IN_PROGRESS);
        assertThat(outcomeOf(h, "2.0.0").status()).as("control: 2.0.0 is deployed")
                  .isEqualTo(DeploymentOutcomeStatus.SUCCEEDED);
        if (takeover) {
            changeLeader(h, Order.SORTED);
        }

        passDeadline(h, SLICES);
    }

    private static void passDeadline(FsmHarness h, List<Artifact> starting) {
        for (var waited = 0L; waited <= h.settings.timing().applyDeadline(); waited += h.settings.timing().tick()) {
            play(h, 1, starting);
        }

        play(h, LONG_ENOUGH, starting);
    }

    private static void assertOvertakenApplyEnded(FsmHarness h) {
        assertThat(versionOf(h, ORDERS)).as("2.0.0 still runs").isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(h.store.get(new DeploymentApplyKey(app("1.0.0"))).isPresent()).as("the apply of 1.0.0 is open")
                  .isFalse();
        assertThat(outcomeOf(h, "1.0.0").status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertThat(outcomeOf(h, "1.0.0").cause()).isEqualTo("apply-deadline-exceeded: overtaken by org.example:app:2.0.0");
    }

    private static AppBlueprintValue publishNext(FsmHarness h,
                                                 String version,
                                                 String attempt,
                                                 Option<AppBlueprintValue> previous,
                                                 Artifact... artifacts) {
        var slices = Stream.of(artifacts)
                           .map(artifact -> slice(artifact,
                                                  1,
                                                  1,
                                                  Set.of()))
                           .toArray(ResolvedSlice[]::new);
        var value = publishedNow(h, blueprint("org.example:app:" + version, false, attempt, slices));

        publish(h, value, previous);

        return value;
    }

    /// A publish that records the predecessor the publish path finds in the store.
    private static AppBlueprintValue publishFound(FsmHarness h, String version, String attempt, Artifact... artifacts) {
        var value = publishNext(h, version, attempt, recordedBy(h.store, version, artifacts[0]), artifacts);

        h.onCommitted.run();

        return value;
    }

    /// What `BlueprintService` records as the previous version when it publishes `version` with `slice` over `store`. Its batch is not committed.
    private static Option<AppBlueprintValue> recordedBy(KVStore<AetherKey, AetherValue> store, String version, Artifact slice) {
        var published = new ArrayList<KVCommand<AetherKey>>();

        BlueprintService.blueprintService(new PublishingNode(published::addAll), store, repositoryOf(slice), true)
                        .publish(ONE_SLICE_DSL.formatted(version, slice.asString()))
                        .await();

        return published.stream()
                        .filter(KVCommand.Put.class::isInstance)
                        .map(command -> ((KVCommand.Put<?, ?>) command).value())
                        .filter(AetherValue.DeploymentApplyValue.class::isInstance)
                        .map(AetherValue.DeploymentApplyValue.class::cast)
                        .findFirst()
                        .orElseThrow()
                        .previous();
    }

    private static Repository repositoryOf(Artifact slice) {
        return artifact -> Result.lift(Causes::fromThrowable, () -> sliceJar(jars, slice).toUri().toURL())
                                 .flatMap(url -> Location.location(artifact, url))
                                 .async();
    }

    /// Every publish is a millisecond after the one before it.
    private static AppBlueprintValue publishedNow(FsmHarness h, AppBlueprintValue value) {
        return AppBlueprintValue.appBlueprintValue(value.blueprint(),
                                                   value.registerOnly(),
                                                   value.attemptId(),
                                                   value.declaredRoutes(),
                                                   ++h.wallMs);
    }

    private static DeploymentOutcomeValue outcomeOf(FsmHarness h, String version) {
        return (DeploymentOutcomeValue) h.store.get(new DeploymentOutcomeKey(app(version)))
                                               .unwrap();
    }

    private static Option<Version> versionOf(FsmHarness h, Artifact artifact) {
        return h.store.get(new SliceTargetKey(artifact.base()))
                      .map(value -> ((SliceTargetValue) value).currentVersion());
    }
}
