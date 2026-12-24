// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.update.CleanupPolicy;
import org.pragmatica.aether.update.Deployment;
import org.pragmatica.aether.update.Deployment.SliceVersions;
import org.pragmatica.aether.update.DeploymentError;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.DeploymentState;
import org.pragmatica.aether.update.DeploymentStrategy;
import org.pragmatica.aether.update.HealthThresholds;
import org.pragmatica.aether.update.StrategyConfig;
import org.pragmatica.aether.update.VersionRouting;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.http.QueryParams;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpHeaders;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// #569 — `POST /api/v1/deploy` answered `500 Internal Server Error` for client errors. Both halves of
/// the funnel were status-blind: the domain causes ([DeploymentError]) were typed but status-less,
/// and the route's own request-validation failures were bare `Causes.cause(...)` constants.
/// `ProblemResponses.resolveStatus` tests `cause instanceof HttpStatusAware` and silently defaults
/// everything else to 500, so "your blueprint is not registered" and "the cluster broke" were
/// indistinguishable on the wire. [DeploymentError] now declares `httpStatus()` (abstract, per-variant
/// overrides) and [DeployRouteError] replaces the bare constants.
///
/// The proof has to be taken at the ROUTE level, not at the cause level: asserting that
/// `DeploymentError.BlueprintNotFound.httpStatus() == NOT_FOUND` proves only that the record was typed
/// correctly. What actually breaks in production is a hop between the raising site and the response
/// funnel that RE-WRAPS the cause — a composite, an `HttpError` re-wrap or a `mapError` — because any
/// of those erase the mixin and silently restore the 500. So every test here drives the real `Route`
/// handler obtained from `DeployRoutes.routes()` and then feeds the emerging cause through the exact
/// `ProblemResponses.writeProblem` call `ManagementRouter.writeError` makes.
///
/// That methodology earned its keep immediately: see [StrategyRejection] below, where the route-level
/// drive shows the 400 does NOT reach the wire because `Result.all` in `buildParsedRequest` wraps the
/// cause in a `CompositeCause`. A cause-level assertion would have passed and shipped the defect.
///
/// Note on the "unwrapped" assertions: `BlueprintPublishConflictStatusTest` can use `isSameAs` because
/// its fixture SUPPLIES the cause instance to a stubbed service. `DeploymentNotFound` is minted inside
/// `DeployRoutes` (it names the deployment id), so `isEqualTo` against a freshly built expected record
/// is the faithful stand-in and is in fact stricter: records compare by value, so a wrapper, a
/// re-typed cause or a drifted message all fail, and the message content is pinned at the same time.
class DeployRouteStatusTest {
    private static final String COORDS = "org.example:orders-app:1.0.0";
    private static final String DEPLOYMENT_ID = "deploy-7f3a";
    private static final String START_INSTANCE = "/api/v1/deploy";
    private static final String STATUS_INSTANCE = "/api/v1/deploy/" + DEPLOYMENT_ID;
    private static final String REQUEST_ID = "req-1";

    private static final Cause BLUEPRINT_NOT_FOUND = DeploymentError.BlueprintNotFound.blueprintNotFound(COORDS);

    private static final Cause CONSENSUS_FAILURE = DeploymentError.ConsensusFailure.consensusFailure(Causes.cause(
        "quorum not reached"));

    private static final int NOT_STARTED = -1;

    private static final Cause NOT_CALLED = Causes.cause("DeploymentManager.start must not be reached by this request");

    /// A well-formed body: `instances`/`thresholds`/`cleanupPolicy`/`canary`/`blueGreen`/`rolling` are
    /// absent JSON fields, which the wire deserializer materializes as `null`. ROLLING is the strategy
    /// with no required sub-config, so parsing succeeds and the failure can only come from the manager.
    private static final DeployRoutes.DeployRequest ROLLING_REQUEST = new DeployRoutes.DeployRequest(COORDS,
                                                                                                     "rolling",
                                                                                                     null,
                                                                                                     null,
                                                                                                     null,
                                                                                                     null,
                                                                                                     null,
                                                                                                     null);

    private static final DeployRoutes.DeployRequest NO_BLUEPRINT_REQUEST = new DeployRoutes.DeployRequest(null,
                                                                                                          "rolling",
                                                                                                          null,
                                                                                                          null,
                                                                                                          null,
                                                                                                          null,
                                                                                                          null,
                                                                                                          null);

    private static final DeployRoutes.DeployRequest UNKNOWN_STRATEGY_REQUEST = new DeployRoutes.DeployRequest(COORDS,
                                                                                                              "sideways",
                                                                                                              null,
                                                                                                              null,
                                                                                                              null,
                                                                                                              null,
                                                                                                              null,
                                                                                                              null);

    private static final DeployRoutes.DeployRequest NO_STRATEGY_REQUEST = new DeployRoutes.DeployRequest(COORDS,
                                                                                                         null,
                                                                                                         null,
                                                                                                         null,
                                                                                                         null,
                                                                                                         null,
                                                                                                         null,
                                                                                                         null);

    private static final DeployRoutes.DeployRequest BAD_CANARY_STAGE_REQUEST = new DeployRoutes.DeployRequest(COORDS,
                                                                                                              "canary",
                                                                                                              null,
                                                                                                              null,
                                                                                                              null,
                                                                                                              Map.of("stages",
                                                                                                                     List.of(Map.of("trafficPercent",
                                                                                                                                    500,
                                                                                                                                    "observationMinutes",
                                                                                                                                    10))),
                                                                                                              null,
                                                                                                              null);

    /// THE variant behind #569: `POST /api/v1/deploy` naming a blueprint the cluster does not hold. The
    /// caller addressed a resource that does not exist, which is 404, not "the cluster broke".
    @Nested
    class BlueprintMissing {
        @Test
        void startRoute_respondsNotFound_whenBlueprintIsNotRegistered() {
            assertThat(statusOf(startCauseFrom(BLUEPRINT_NOT_FOUND, ROLLING_REQUEST), START_INSTANCE)).as(
                "an unregistered blueprint is a missing resource, not a server fault")
                      .isEqualTo(HttpStatus.NOT_FOUND);
        }

        @Test
        void startRoute_propagatesCauseUnwrapped_whenBlueprintIsNotRegistered() {
            assertThat(startCauseFrom(BLUEPRINT_NOT_FOUND, ROLLING_REQUEST)).as(
                "any wrapping on the way out erases the HttpStatusAware mixin and restores the 500")
                      .isEqualTo(DeploymentError.BlueprintNotFound.blueprintNotFound(COORDS));
        }

        @Test
        void problemBody_namesBlueprintCoordinates_whenBlueprintIsNotRegistered() {
            assertThat(bodyOf(startCauseFrom(BLUEPRINT_NOT_FOUND, ROLLING_REQUEST), START_INSTANCE)).contains(COORDS)
                      .contains("Blueprint not found")
                      .contains("404");
        }
    }

    /// A rollout of a blueprint that may not own a slice it declares: another blueprint owns the slice, or its committed target names no owner.
    /// Both are a state of the cluster, so 409, and the body says which slice.
    @Nested
    class SliceOwnershipRefusal {
        private static final BlueprintId REJECTED = BlueprintId.blueprintId(COORDS).unwrap();
        private static final BlueprintId OWNER = BlueprintId.blueprintId("org.example:billing-app:1.0.0").unwrap();
        private static final ArtifactBase SLICE = ArtifactBase.artifactBase("org.example:payments").unwrap();
        private static final Cause OWNED_BY_ANOTHER = DeploymentError.SliceOwnershipConflict.sliceOwnershipConflict(REJECTED,
                                                                                                                  Map.of(SLICE,
                                                                                                                         OWNER));
        private static final Cause OWNER_UNKNOWN = DeploymentError.SliceOwnerUnknown.sliceOwnerUnknown(REJECTED, SLICE);

        @Test
        void startRoute_respondsConflictNamingTheSliceAndItsOwner_whenAnotherBlueprintOwnsTheSlice() {
            var cause = startCauseFrom(OWNED_BY_ANOTHER, ROLLING_REQUEST);

            assertThat(statusOf(cause, START_INSTANCE)).isEqualTo(HttpStatus.CONFLICT);
            assertThat(bodyOf(cause, START_INSTANCE)).contains(COORDS)
                      .contains(SLICE.asString())
                      .contains(OWNER.asString())
                      .contains("409");
        }

        @Test
        void startRoute_respondsConflictNamingTheSlice_whenItsTargetNamesNoOwner() {
            var cause = startCauseFrom(OWNER_UNKNOWN, ROLLING_REQUEST);

            assertThat(statusOf(cause, START_INSTANCE)).isEqualTo(HttpStatus.CONFLICT);
            assertThat(bodyOf(cause, START_INSTANCE)).contains(COORDS)
                      .contains(SLICE.asString())
                      .contains("409");
        }
    }

    /// `GET /api/v1/deploy/{id}` for an id the manager does not know. The cause is minted per request via
    /// `DeploymentNotFound.deploymentNotFound(id)` — it used to be an id-less shared constant, so the
    /// operator could not tell WHICH deployment the 404 referred to.
    @Nested
    class DeploymentMissing {
        @Test
        void statusRoute_respondsNotFoundAndNamesDeploymentId_whenDeploymentIsUnknown() {
            var cause = statusCauseFrom(DEPLOYMENT_ID);

            assertThat(statusOf(cause, STATUS_INSTANCE)).as("an unknown deployment id is a missing resource")
                      .isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(bodyOf(cause, STATUS_INSTANCE)).as("the 404 must say WHICH deployment was not found")
                      .contains(DEPLOYMENT_ID)
                      .contains("Deployment not found")
                      .contains("404");
        }
    }

    /// A committed record that cannot be read is neither a missing deployment nor the caller's error, and the answer names the field.
    @Nested
    class DeploymentRecordUnreadable {
        @Test
        void statusRoute_respondsServerErrorAndNamesTheField_whenTheRecordCannotBeRead() {
            var cause = statusCauseFrom(new StubDeploymentManager(NOT_CALLED, DeployRouteStatusTest::unreadable),
                                        DEPLOYMENT_ID);

            assertThat(statusOf(cause, STATUS_INSTANCE)).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(bodyOf(cause, STATUS_INSTANCE)).contains(DEPLOYMENT_ID)
                      .contains("cannot be read")
                      .contains("the stored state");
        }

        /// Over the real manager: the rollout refuses a new one on its slice, so the list has to show which one it is.
        @Test
        void listRoute_showsTheRolloutByIdAsUnreadable_whenItsRecordCannotBeRead() {
            var listed = listResponseFrom(managerOver(rolloutWithFallingStages())).deployments();

            assertThat(listed).hasSize(1);
            assertThat(listed.getFirst().deploymentId()).isEqualTo(DEPLOYMENT_ID);
            assertThat(listed.getFirst().state()).isEqualTo("UNREADABLE");
        }
    }

    /// The other half of the status contract: a deployment the manager reports, terminal or not, is
    /// answered with its response (the route yields a success `Result`, which `asJson` writes as 200),
    /// not with `DeploymentNotFound`. A terminal deployment is the case the manager used to lose after a
    /// STRATEGIES reassignment.
    @Nested
    class DeploymentPresent {
        @Test
        void statusRoute_answersWithTheTerminalDeployment_whenManagerReportsIt() {
            var response = statusResponseFrom(rolledBackDeployment());

            assertThat(response.deploymentId()).isEqualTo(DEPLOYMENT_ID);
            assertThat(response.state()).isEqualTo("ROLLED_BACK");
        }
    }

    /// A body missing a required field is the caller's error. `parseBlueprint` runs before
    /// `buildParsedRequest`, so its cause reaches the funnel through a plain `flatMap` and survives.
    @Nested
    class MalformedRequest {
        @Test
        void startRoute_respondsBadRequest_whenBlueprintFieldIsMissing() {
            var cause = startCauseFrom(NOT_CALLED, NO_BLUEPRINT_REQUEST);

            assertThat(cause).as("any wrapping on the way out erases the HttpStatusAware mixin")
                      .isEqualTo(DeployRouteError.MISSING_BLUEPRINT);
            assertThat(statusOf(cause, START_INSTANCE)).as("a missing required field is a malformed request")
                      .isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    /// An unrecognized `strategy` is equally the caller's error and [DeployRouteError#INVALID_STRATEGY]
    /// declares 400. Delivering it required a production change beyond typing the cause: `parseStrategy`
    /// was one of four results handed to `Result.all(...)` in `buildParsedRequest`, and `Result.all`
    /// replaces the emerging cause with `Causes.composite(...)` whenever ANY input failed — even a single
    /// one. `CompositeCause` extends `Cause` only, so the mixin was erased and `resolveStatus` fell back
    /// to 500 despite the cause being typed correctly.
    ///
    /// That is exactly the re-wrapping hop the class doc warns about, and it is why these tests drive the
    /// route rather than the cause: a cause-level assertion passed throughout while the wire answered 500.
    /// `buildParsedRequest` is now a sequential first-failure-wins chain, which preserves the cause
    /// identity. `MISSING_STRATEGY` and `Version` parse failures travelled that same erased path and are
    /// exercised below rather than left to mechanism.
    @Nested
    class StrategyRejection {
        @Test
        void startRoute_respondsBadRequest_whenStrategyIsUnrecognized() {
            assertThat(statusOf(startCauseFrom(NOT_CALLED, UNKNOWN_STRATEGY_REQUEST), START_INSTANCE)).as(
                "an unrecognized strategy is the caller's error, not a cluster fault")
                      .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        /// The regression that matters: the cause must arrive UNWRAPPED. `Result.all` reaching this path
        /// again would restore the 500 while every cause-level assertion kept passing.
        @Test
        void startRoute_propagatesCauseUnwrapped_whenStrategyIsUnrecognized() {
            var cause = startCauseFrom(NOT_CALLED, UNKNOWN_STRATEGY_REQUEST);

            assertThat(cause).as("an accumulating combinator here erases the HttpStatusAware mixin")
                      .isEqualTo(DeployRouteError.INVALID_STRATEGY)
                      .isNotInstanceOf(Causes.CompositeCause.class);
        }

        @Test
        void problemBody_namesTheAcceptedStrategies_soTheCallerCanCorrectTheRequest() {
            assertThat(bodyOf(startCauseFrom(NOT_CALLED, UNKNOWN_STRATEGY_REQUEST), START_INSTANCE)).contains("canary")
                      .contains("blue_green")
                      .contains("rolling")
                      .contains("400");
        }

        /// The sibling cause that travelled the same erased path. Asserted rather than left to
        /// "mechanism": both reached the funnel through the one `Result.all` call, so both regress
        /// together if it returns.
        @Test
        void startRoute_respondsBadRequestUnwrapped_whenStrategyFieldIsMissing() {
            var cause = startCauseFrom(NOT_CALLED, NO_STRATEGY_REQUEST);

            assertThat(cause).isEqualTo(DeployRouteError.MISSING_STRATEGY)
                      .isNotInstanceOf(Causes.CompositeCause.class);
            assertThat(statusOf(cause, START_INSTANCE)).isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    /// A canary stage carrying an out-of-range `trafficPercent` reached the funnel through a SECOND
    /// accumulating combinator — `Result.allOf` in `parseCanaryConfig`, which composites exactly like
    /// `Result.all`. Fixing only the first site would have left this one answering 500, which is why
    /// the erasure was chased to every accumulating call on the request path rather than just the one
    /// the original report happened to hit.
    @Nested
    class CanaryStageRejection {
        @Test
        void startRoute_respondsBadRequest_whenTrafficPercentIsOutOfRange() {
            assertThat(statusOf(startCauseFrom(NOT_CALLED, BAD_CANARY_STAGE_REQUEST), START_INSTANCE)).as(
                "an out-of-range stage value is the caller's error, not a cluster fault")
                      .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        void startRoute_propagatesCauseUnwrapped_whenTrafficPercentIsOutOfRange() {
            assertThat(startCauseFrom(NOT_CALLED, BAD_CANARY_STAGE_REQUEST)).as("Result.allOf composites identically to Result.all")
                      .isNotInstanceOf(Causes.CompositeCause.class);
        }

        @Test
        void problemBody_explainsTheAcceptedRange_whenTrafficPercentIsOutOfRange() {
            assertThat(bodyOf(startCauseFrom(NOT_CALLED, BAD_CANARY_STAGE_REQUEST), START_INSTANCE)).contains("between 1 and 100")
                      .contains("400");
        }

        /// #4411: repeated and falling stages cannot be walked, so they never reach the manager.
        @Test
        void startRoute_respondsBadRequest_whenStagesDoNotRise() {
            assertThat(statusOf(startCauseFrom(NOT_CALLED, canaryRequest(5, 5)), START_INSTANCE)).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(statusOf(startCauseFrom(NOT_CALLED, canaryRequest(50, 5)), START_INSTANCE)).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(bodyOf(startCauseFrom(NOT_CALLED, canaryRequest(50, 5)), START_INSTANCE)).contains("higher traffic percent");
        }

        private static DeployRoutes.DeployRequest canaryRequest(int firstPercent, int secondPercent) {
            return new DeployRoutes.DeployRequest(COORDS,
                                                  "canary",
                                                  null,
                                                  null,
                                                  null,
                                                  Map.of("stages",
                                                         List.of(Map.of("trafficPercent", firstPercent),
                                                                 Map.of("trafficPercent", secondPercent))),
                                                  null,
                                                  null);
        }
    }

    /// #1495: a rollout writes `instances` onto every slice target of the blueprint, so the route applies
    /// the blueprint floor. Absent means 3 (was 1); fewer than 3 is the caller's error and never reaches
    /// the manager.
    @Nested
    class InstanceFloor {
        @Test
        void startRoute_instancesTwo_refusedBadRequestBeforeManager() {
            var manager = new StubDeploymentManager(NOT_CALLED);
            var cause = startCauseFrom(manager, rollingRequestWithInstances(2));

            assertThat(cause).isEqualTo(DeployRouteError.INSTANCES_BELOW_MINIMUM);
            assertThat(statusOf(cause, START_INSTANCE)).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(manager.startedWith().get()).as("a refused request must not reach the manager")
                      .isEqualTo(NOT_STARTED);
        }

        @Test
        void startRoute_instancesOmitted_startsWithThree() {
            var manager = new StubDeploymentManager(CONSENSUS_FAILURE);

            startCauseFrom(manager, ROLLING_REQUEST);

            assertThat(manager.startedWith().get()).isEqualTo(3);
        }

        @Test
        void startRoute_instancesThree_reachesManager() {
            var manager = new StubDeploymentManager(CONSENSUS_FAILURE);

            startCauseFrom(manager, rollingRequestWithInstances(3));

            assertThat(manager.startedWith().get()).isEqualTo(3);
        }

        private static DeployRoutes.DeployRequest rollingRequestWithInstances(int instances) {
            return new DeployRoutes.DeployRequest(COORDS, "rolling", instances, null, null, null, null, null);
        }
    }

    /// Load-bearing negative control. Without it, the 404s above could equally be explained by the
    /// change having blanket-downgraded every failure into a 4xx. A genuine cluster fault must still
    /// answer 500 — that is what makes the other codes informative.
    @Nested
    class GenuineServerFault {
        @Test
        void startRoute_respondsServerError_whenConsensusFails() {
            assertThat(statusOf(startCauseFrom(CONSENSUS_FAILURE, ROLLING_REQUEST), START_INSTANCE)).as(
                "a consensus failure IS a server fault and must not be downgraded to a client error")
                      .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        }

        @Test
        void problemStatus_fallsBackToServerError_forCauseWithoutStatusMixin() {
            var recorder = new RecordingResponseWriter();

            ProblemResponses.writeProblem(recorder, Causes.cause("plain failure"), START_INSTANCE, REQUEST_ID);

            assertThat(recorder.status()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    /// #4328: a command refused because another one changed the deployment is a conflict whose body names the state found. The CLI sends a
    /// 409 again by itself when the body holds "retry the request", which must not happen to a deployment command.
    @Nested
    class CommandRefused {
        private static final List<ManagementRoute> COMMANDS = List.of(ManagementRoute.DEPLOY_PROMOTE,
                                                                      ManagementRoute.DEPLOY_ROLLBACK,
                                                                      ManagementRoute.DEPLOY_COMPLETE);

        @Test
        void commandRoutes_respondConflictNamingTheState_whenTheDeploymentChanged() {
            assertConflictNaming(DeploymentError.DeploymentChanged.deploymentChanged(DEPLOYMENT_ID, "ROLLED_BACK", "0:1"), "ROLLED_BACK");
        }

        @Test
        void commandRoutes_respondConflictNamingTheState_whenTheDeploymentHasEnded() {
            assertConflictNaming(DeploymentError.InvalidTransition.invalidTransition(DEPLOYMENT_ID,
                                                                                     DeploymentState.COMPLETED,
                                                                                     DeploymentState.PROMOTING),
                                 "COMPLETED");
        }

        @Test
        void commandRoutes_respondConflictWithoutRetryHint_whenTheTargetIsContended() {
            assertConflictNaming(DeploymentError.TargetContended.targetContended("deployment-promote " + DEPLOYMENT_ID, 6), "nothing was written");
        }

        private static void assertConflictNaming(Cause refusal, String found) {
            COMMANDS.forEach(route -> assertConflictNaming(route, refusal, found));
        }

        private static void assertConflictNaming(ManagementRoute route, Cause refusal, String found) {
            var cause = commandCauseFrom(route, refusal);

            assertThat(statusOf(cause, STATUS_INSTANCE)).as(route.name()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(bodyOf(cause, STATUS_INSTANCE)).as(route.name())
                      .contains(DEPLOYMENT_ID, found)
                      .doesNotContain("retry the request");
        }
    }

    /// #4328: a refused start or command answers 503 only when this node is not the leader, which is decided before anything is written. An
    /// apply that failed may still commit, so it keeps the 500 of an unknown outcome. A start refused by the committed state is a 409.
    @Nested
    class RefusedByLeadershipOrState {
        @Test
        void startAndCommandRoutes_respondServiceUnavailable_whenThisNodeIsNotTheLeader() {
            assertEveryRouteResponds(DeploymentError.General.NOT_ASSIGNED, HttpStatus.SERVICE_UNAVAILABLE);
        }

        @Test
        void startAndCommandRoutes_respondServerError_whenTheOutcomeIsUnknown() {
            assertEveryRouteResponds(CONSENSUS_FAILURE, HttpStatus.INTERNAL_SERVER_ERROR);
        }

        @Test
        void startRoute_respondsConflictNamingTheDeployment_whenOneIsAlreadyActive() {
            assertStartConflictNaming(DeploymentError.DeploymentAlreadyExists.deploymentAlreadyExists(COORDS,
                                                                                                      DEPLOYMENT_ID,
                                                                                                      DeploymentState.DEPLOYED),
                                      DEPLOYMENT_ID);
        }

        @Test
        void startRoute_respondsConflictNamingTheVersion_whenTheBasisChanged() {
            assertStartConflictNaming(DeploymentError.StartBasisChanged.startBasisChanged(COORDS,
                                                                                          Map.of(ArtifactBase.artifactBase("org.example:orders").unwrap(),
                                                                                                 SliceVersions.sliceVersions(Version.version("3.0.0").unwrap(),
                                                                                                                             Version.version("2.0.0").unwrap()))),
                                      "org.example:orders 3.0.0 -> 2.0.0");
        }

        private static void assertEveryRouteResponds(Cause refusal, HttpStatus expected) {
            assertThat(statusOf(startCauseFrom(refusal, ROLLING_REQUEST), START_INSTANCE)).as("start").isEqualTo(expected);
            CommandRefused.COMMANDS.forEach(route -> assertThat(statusOf(commandCauseFrom(route, refusal), STATUS_INSTANCE)).as(route.name())
                                                               .isEqualTo(expected));
        }

        private static void assertStartConflictNaming(Cause refusal, String found) {
            var cause = startCauseFrom(refusal, ROLLING_REQUEST);

            assertThat(statusOf(cause, START_INSTANCE)).isEqualTo(HttpStatus.CONFLICT);
            assertThat(bodyOf(cause, START_INSTANCE)).contains(COORDS, found)
                      .doesNotContain("retry the request");
        }
    }

    // --- helpers ---
    /// Runs the emerging cause through the exact funnel call `ManagementRouter.writeError` makes.
    private static HttpStatus statusOf(Cause cause, String instance) {
        return writeProblem(cause, instance).status();
    }

    private static String bodyOf(Cause cause, String instance) {
        return writeProblem(cause, instance).body();
    }

    private static RecordingResponseWriter writeProblem(Cause cause, String instance) {
        var recorder = new RecordingResponseWriter();

        ProblemResponses.writeProblem(recorder, cause, instance, REQUEST_ID);

        return recorder;
    }

    private static Cause startCauseFrom(Cause managerFailure, DeployRoutes.DeployRequest request) {
        return startCauseFrom(new StubDeploymentManager(managerFailure), request);
    }

    private static Cause startCauseFrom(DeploymentManager manager, DeployRoutes.DeployRequest request) {
        return causeFrom(ManagementRoute.DEPLOY_START,
                         manager,
                         new StubRequestContext(List.of(), Option.some(request), START_INSTANCE));
    }

    private static Result<Deployment> unreadable(String deploymentId) {
        return DeploymentError.DeploymentUnreadable.deploymentUnreadable(deploymentId,
                                                                         false,
                                                                         Causes.cause("the stored state is not valid"))
                                                   .result();
    }

    private static Cause commandCauseFrom(ManagementRoute route, Cause managerFailure) {
        return causeFrom(route,
                         new StubDeploymentManager(managerFailure),
                         new StubRequestContext(List.of(DEPLOYMENT_ID), Option.none(), STATUS_INSTANCE));
    }

    private static Cause statusCauseFrom(String deploymentId) {
        return statusCauseFrom(new StubDeploymentManager(NOT_CALLED), deploymentId);
    }

    private static Cause statusCauseFrom(DeploymentManager manager, String deploymentId) {
        return causeFrom(ManagementRoute.DEPLOY_STATUS,
                         manager,
                         new StubRequestContext(List.of(deploymentId), Option.none(), STATUS_INSTANCE));
    }

    private static Deployment rolledBackDeployment() {
        var now = System.currentTimeMillis();

        return new Deployment(DEPLOYMENT_ID,
                              COORDS,
                              Version.version("1.0.0").unwrap(),
                              Version.version("2.0.0").unwrap(),
                              DeploymentState.ROLLED_BACK,
                              DeploymentStrategy.BLUE_GREEN,
                              new StrategyConfig.RollingConfig(false),
                              VersionRouting.ALL_OLD,
                              HealthThresholds.DEFAULT,
                              CleanupPolicy.GRACE_PERIOD,
                              List.of(),
                              Map.of(),
                              3,
                              now,
                              now);
    }

    private static DeployRoutes.DeploymentResponse statusResponseFrom(Deployment known) {
        var holder = new AtomicReference<Object>();

        deployRoute(ManagementRoute.DEPLOY_STATUS,
                    new StubDeploymentManager(NOT_CALLED,
                                              _ -> Result.success(known))).handler()
                   .handle(new StubRequestContext(List.of(DEPLOYMENT_ID),
                                                  Option.none(),
                                                  STATUS_INSTANCE))
                   .await()
                   .onFailure(cause -> Assertions.fail(cause.message()))
                   .onSuccess(holder::set);

        return (DeployRoutes.DeploymentResponse) holder.get();
    }

    private static DeployRoutes.DeploymentListResponse listResponseFrom(DeploymentManager manager) {
        var holder = new AtomicReference<Object>();

        deployRoute(ManagementRoute.DEPLOY_LIST, manager).handler()
                   .handle(new StubRequestContext(List.of(),
                                                  Option.none(),
                                                  START_INSTANCE))
                   .await()
                   .onFailure(cause -> Assertions.fail(cause.message()))
                   .onSuccess(holder::set);

        return (DeployRoutes.DeploymentListResponse) holder.get();
    }

    /// An active manager that restored `stored`. The list writes nothing, so the cluster node must stay untouched.
    @SuppressWarnings("unchecked")
    private static DeploymentManager managerOver(DeploymentValue stored) {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        var node = (ClusterNode<KVCommand<AetherKey>>) Proxy.newProxyInstance(ClusterNode.class.getClassLoader(),
                                                                              new Class[]{ClusterNode.class},
                                                                              (_, method, _) -> unsupported(method.getName()));
        var manager = DeploymentManager.deploymentManager(node, store, timeSpan(15).minutes());

        store.process(store.createBatch(List.<KVCommand<AetherKey>>of(new KVCommand.Put<AetherKey, AetherValue>(DeploymentKey.deploymentKey(stored.deploymentId()),
                                                                                                                stored))));
        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return manager;
    }

    private static DeploymentValue rolloutWithFallingStages() {
        return DeploymentValue.deploymentValue(DEPLOYMENT_ID,
                                               COORDS,
                                               "1.0.0",
                                               "2.0.0",
                                               DeploymentStrategy.CANARY.name(),
                                               DeploymentState.ROUTING.name(),
                                               "10:90",
                                               List.of(40, 10),
                                               List.of(5, 5),
                                               "0.01:500:false",
                                               CleanupPolicy.GRACE_PERIOD.name(),
                                               "org.example:orders",
                                               3,
                                               1_000L,
                                               2_000L);
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return unsupported("read");
            }
        };
    }

    /// Drives the REAL route handler and returns the cause the routing layer would hand to
    /// `ManagementRouter.writeError`.
    private static Cause causeFrom(ManagementRoute route, DeploymentManager manager, RequestContext context) {
        var holder = new AtomicReference<Cause>();

        deployRoute(route, manager).handler()
                                   .handle(context)
                                   .await()
                                   .onSuccess(value -> Assertions.fail("Route " + route.name()
                                                                       + " must fail, got: " + value))
                                   .onFailure(holder::set);

        return holder.get();
    }

    private static Route<?> deployRoute(ManagementRoute route, DeploymentManager manager) {
        return DeployRoutes.deployRoutes(() -> nodeOver(manager))
                           .routes()
                           .filter(candidate -> candidate.name()
                                                         .equals(route.name()))
                           .findFirst()
                           .orElseThrow();
    }

    /// `DeployRoutes` resolves its collaborator through `nodeSupplier.get().deploymentManager()`;
    /// everything else on the node must stay untouched.
    private static ManageableNode nodeOver(DeploymentManager manager) {
        return (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                       new Class[]{ManageableNode.class},
                                                       (_, method, _) -> "deploymentManager".equals(method.getName())
                                                                         ? manager
                                                                         : unsupported(method.getName()));
    }

    private static <T> T unsupported(String methodName) {
        throw new UnsupportedOperationException("Not touched by the deploy route handlers: " + methodName);
    }

    /// Fails every operation the tests exercise with the supplied cause, and answers `status` with
    /// `known` (not found unless an answer is supplied), recording the instance count `start` was
    /// handed.
    private record StubDeploymentManager(Cause failure,
                                         AtomicInteger startedWith,
                                         Fn1<Result<Deployment>, String> known) implements DeploymentManager {
        StubDeploymentManager(Cause failure) {
            this(failure,
                 new AtomicInteger(NOT_STARTED),
                 id -> DeploymentError.DeploymentNotFound.deploymentNotFound(id).result());
        }

        StubDeploymentManager(Cause failure, Fn1<Result<Deployment>, String> known) {
            this(failure, new AtomicInteger(NOT_STARTED), known);
        }

        @Override
        public Promise<Unit> activate() {
            return unsupported("activate");
        }

        @Override
        public Promise<Unit> deactivate() {
            return unsupported("deactivate");
        }

        @Override
        public boolean isActive() {
            return unsupported("isActive");
        }

        @Override
        public Result<Deployment> start(String blueprintId,
                                        Version newVersion,
                                        DeploymentStrategy strategy,
                                        StrategyConfig config,
                                        HealthThresholds thresholds,
                                        CleanupPolicy cleanupPolicy,
                                        int instances) {
            startedWith.set(instances);
            return failure.result();
        }

        @Override
        public Result<Deployment> promote(String deploymentId) {
            return failure.result();
        }

        @Override
        public Result<Deployment> rollback(String deploymentId) {
            return failure.result();
        }

        @Override
        public Result<Deployment> complete(String deploymentId) {
            return failure.result();
        }

        @Override
        public Result<Deployment> status(String deploymentId) {
            return known.apply(deploymentId);
        }

        @Override
        public List<Deployment> list() {
            return List.of();
        }

        @Override
        public List<Deployment> listUnreadable() {
            return List.of();
        }

        @Override
        public Option<ActiveRouting> activeRouting(ArtifactBase artifactBase) {
            return Option.none();
        }
    }

    /// `DEPLOY_START` reads its payload through `fromJson`; `DEPLOY_STATUS` reads the id through
    /// `matchPath`, which is a DEFAULT method over `pathParams()`. A `Proxy` intercepts default methods
    /// too, so this is a real implementation rather than a proxy, letting the genuine routing logic
    /// run. Everything the handlers must not touch throws.
    private record StubRequestContext(List<String> pathParams,
                                      Option<DeployRoutes.DeployRequest> requestBody,
                                      String path) implements RequestContext {
        @Override
        public QueryParams queryParams() {
            return QueryParams.queryParams(Map.of());
        }

        @Override
        public Route<?> route() {
            return unsupported("route");
        }

        @Override
        public <T> Result<T> fromJson(TypeToken<T> literal) {
            return requestBody.toResult(NO_BODY)
                              .map(StubRequestContext::asRequested);
        }

        @SuppressWarnings("unchecked")
        private static <T> T asRequested(DeployRoutes.DeployRequest request) {
            return (T) request;
        }

        @Override
        public HttpHeaders responseHeaders() {
            return unsupported("responseHeaders");
        }

        @Override
        public String requestId() {
            return REQUEST_ID;
        }

        @Override
        public HttpMethod method() {
            return unsupported("method");
        }

        @Override
        public Headers headers() {
            return unsupported("headers");
        }

        @Override
        public byte[] body() {
            return unsupported("body");
        }

        private static final Cause NO_BODY = Causes.cause("This request carries no body");
    }

    private static final class RecordingResponseWriter implements ResponseWriter {
        private final AtomicReference<HttpStatus> status = new AtomicReference<>();
        private final AtomicReference<byte[]> body = new AtomicReference<>(new byte[0]);

        @Override
        public void write(HttpStatus status, byte[] body, ContentType contentType) {
            this.status.set(status);
            this.body.set(body);
        }

        @Override
        public ResponseWriter header(String name, String value) {
            return this;
        }

        HttpStatus status() {
            return status.get();
        }

        String body() {
            return new String(body.get(), StandardCharsets.UTF_8);
        }
    }
}
