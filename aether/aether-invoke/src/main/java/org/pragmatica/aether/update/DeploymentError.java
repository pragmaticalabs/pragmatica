// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.time.Instant;
import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherValue.DurableResource;
import org.pragmatica.aether.update.Deployment.SliceVersions;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// Failure causes raised by the deployment domain, each projecting itself onto the HTTP status its
/// semantics demand (#569).
///
/// These variants were typed but status-less, and `ProblemResponses.resolveStatus` tests
/// `cause instanceof HttpStatusAware` and silently defaults everything else to 500 — so deploying a
/// blueprint that does not exist answered `500 Internal Server Error`, indistinguishable on the wire
/// from a genuine node fault. The information needed to answer correctly already existed in this
/// hierarchy and was simply discarded at the HTTP boundary. Same defect class as
/// [org.pragmatica.aether.api.routes.SchemaRouteError] (#542) and
/// `SchemaError.DatasourceOwnershipConflict`.
///
/// **`httpStatus()` is deliberately left abstract** rather than defaulted to 500. Every variant here
/// has a genuine semantic code, and a default would let the next variant added silently inherit the
/// very 500 this change exists to eliminate — making the omission a compile error is the point.
public sealed interface DeploymentError extends Cause, HttpStatusAware {
    /// 404 — the addressed deployment id does not exist.
    record DeploymentNotFound(String deploymentId) implements DeploymentError {
        public static DeploymentNotFound deploymentNotFound(String deploymentId) {
            return new DeploymentNotFound(deploymentId);
        }

        @Override
        public String message() {
            return "Deployment not found: " + deploymentId;
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.NOT_FOUND;
        }
    }

    /// 409 — the request is well-formed and the blueprint exists; the conflict is with current
    /// cluster state (a deployment for it is already running), which is CONFLICT, not BAD_REQUEST.
    record DeploymentAlreadyExists(String blueprintId, String deploymentId, DeploymentState state) implements DeploymentError {
        public static DeploymentAlreadyExists deploymentAlreadyExists(String blueprintId,
                                                                      String deploymentId,
                                                                      DeploymentState state) {
            return new DeploymentAlreadyExists(blueprintId, deploymentId, state);
        }

        @Override
        public String message() {
            return "Deployment already in progress for blueprint: " + blueprintId
                 + " (deployment " + deploymentId
                 + " in state " + state
                 + ")";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — another command changed the deployment after this one was decided, so it was refused and nothing of it was written. The
    /// message names what the record holds now. Sending the same command again would act on a state its sender has not seen.
    record DeploymentChanged(String deploymentId, String state, String routing) implements DeploymentError {
        public static DeploymentChanged deploymentChanged(String deploymentId, String state, String routing) {
            return new DeploymentChanged(deploymentId, state, routing);
        }

        @Override
        public String message() {
            return "Deployment " + deploymentId
                 + " was changed by another command and is now in state " + state
                 + " with routing " + routing
                 + "; this command wrote nothing. Check the deployment before sending another command.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — the deployment is in a state the command does not apply to; for an ended deployment no command does. Nothing was written.
    record InvalidTransition(String deploymentId, DeploymentState from, DeploymentState to) implements DeploymentError {
        public static InvalidTransition invalidTransition(String deploymentId,
                                                          DeploymentState from,
                                                          DeploymentState to) {
            return new InvalidTransition(deploymentId, from, to);
        }

        @Override
        public String message() {
            return "Deployment " + deploymentId
                 + " is in state " + from
                 + " and cannot move to " + to
                 + "; this command wrote nothing";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — a slice target or its blueprint kept changing under the write until its rebuilds ran out. Nothing was written. A command sent
    /// again is decided on the deployment as it is then, possibly after another command moved it, so the message asks for a look first
    /// and carries no hint that a client repeats on its own.
    record TargetContended(String write, int submissions) implements DeploymentError {
        public static TargetContended targetContended(String write, int submissions) {
            return new TargetContended(write, submissions);
        }

        @Override
        public String message() {
            return "Deployment write " + write
                 + " was refused " + submissions
                 + " times by concurrent changes to a slice target or its blueprint; nothing was written. Check the deployment before sending another command.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — the blueprint's slices, or the old or new version of any of them, changed after the start was decided. Nothing was written.
    /// `slices` holds every slice of the blueprint with its versions as found, because any one of them can be the one that changed.
    record StartBasisChanged(String blueprintId, Map<ArtifactBase, SliceVersions> slices) implements DeploymentError {
        public static StartBasisChanged startBasisChanged(String blueprintId, Map<ArtifactBase, SliceVersions> slices) {
            return new StartBasisChanged(blueprintId, slices);
        }

        @Override
        public String message() {
            return "Blueprint " + blueprintId
                 + " changed while its deployment was starting (its slices are now " + describedSlices()
                 + "); no deployment was started. Check the blueprint before starting another deployment.";
        }

        private String describedSlices() {
            return slices.entrySet()
                         .stream()
                         .map(slice -> describedSlice(slice.getKey(),
                                                      slice.getValue()))
                         .collect(Collectors.joining(", "));
        }

        private static String describedSlice(ArtifactBase base, SliceVersions versions) {
            return base.asString()
                 + " " + versions.oldVersion()
                                 .withQualifier()
                 + " -> " + versions.newVersion()
                                    .withQualifier();
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — the blueprint declares slices that other blueprints own (#4395): it would deploy them a second time, and a rollout of the
    /// owner would then unload the version this blueprint's slices are compiled against. Answered by the publish, before anything is stored,
    /// and by the start of a rollout. `owners` maps each such slice to the blueprint that owns it.
    record SliceOwnershipConflict(BlueprintId rejected, Map<ArtifactBase, BlueprintId> owners) implements DeploymentError {
        public SliceOwnershipConflict {
            owners = Map.copyOf(owners);
        }

        public static SliceOwnershipConflict sliceOwnershipConflict(BlueprintId rejected,
                                                                    Map<ArtifactBase, BlueprintId> owners) {
            return new SliceOwnershipConflict(rejected, owners);
        }

        @Override
        public String message() {
            return "Blueprint '" + rejected.asString()
                 + "' rejected: it declares slices other blueprints own: " + owned()
                 + ". Deploy these slices from one blueprint, or take them from their owner: publish another version without the slice,"
                 + " then delete the version named by its target.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }

        private String owned() {
            return owners.entrySet()
                         .stream()
                         .map(entry -> entry.getKey()
                                            .asString() + " (owned by " + entry.getValue()
                                                                               .asString() + ")")
                         .sorted()
                         .collect(Collectors.joining(", "));
        }
    }

    /// 409 — a delete or a publish of the blueprint would change what an active rollout, or its rollback, runs. `refused` says which of the two
    /// was not done: `deleted` or `published`. Nothing was written; ending the rollout lifts the refusal.
    record BlueprintInRollout(BlueprintId blueprint,
                              String refused,
                              String deploymentId,
                              String rolledOut,
                              String state) implements DeploymentError {
        public static BlueprintInRollout blueprintInRollout(BlueprintId blueprint,
                                                            String refused,
                                                            String deploymentId,
                                                            String rolledOut,
                                                            String state) {
            return new BlueprintInRollout(blueprint, refused, deploymentId, rolledOut, state);
        }

        @Override
        public String message() {
            return "Blueprint '" + blueprint.asString()
                 + "' was not " + refused
                 + ": deployment " + deploymentId
                 + " is rolling out blueprint " + rolledOut
                 + " (state " + state
                 + "). Complete this deployment or roll it back, then retry.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — an apply of a version of the blueprint is open: `applying`, since `openedAt`. Its success or its rollback would write
    /// over what the rollout runs. Nothing was started. The apply ends by itself.
    record BlueprintApplyOpen(BlueprintId blueprint, BlueprintId applying, long openedAt) implements DeploymentError {
        public static BlueprintApplyOpen blueprintApplyOpen(BlueprintId blueprint,
                                                            BlueprintId applying,
                                                            long openedAt) {
            return new BlueprintApplyOpen(blueprint, applying, openedAt);
        }

        @Override
        public String message() {
            return "No rollout of blueprint '" + blueprint.asString()
                 + "' was started: the apply of blueprint " + applying.asString()
                 + " is open (opened at " + Instant.ofEpochMilli(openedAt)
                 + "). Start the rollout again once this apply has ended.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — the rollout changes a slice that uses a durable resource, before or after the change; two versions of a slice must not share one.
    /// `promoted` is the deployment that was not promoted, none when no rollout was started. Nothing was written.
    record DurableResourceInRollout(BlueprintId blueprint,
                                    Option<String> promoted,
                                    ArtifactBase slice,
                                    DurableResource resource) implements DeploymentError {
        public static DurableResourceInRollout durableResourceInRollout(BlueprintId blueprint,
                                                                        Option<String> promoted,
                                                                        ArtifactBase slice,
                                                                        DurableResource resource) {
            return new DurableResourceInRollout(blueprint, promoted, slice, resource);
        }

        @Override
        public String message() {
            return refusedRollout(blueprint, promoted)
                 + "the rollout changes slice " + slice.asString()
                 + ", which uses the durable " + resource.kind()
                 + " [" + resource.section()
                 + "], and two versions of a slice must not share a durable resource. " + promoted.fold(() -> "Deploy the blueprint with a plain publish.",
                                                                                                        _ -> endRollout());
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — the committed record of `declaredBy` does not say which durable resources the slice uses, so the rollout may change one that uses
    /// some. `promoted` is as in [DurableResourceInRollout]. Nothing was written.
    record DurableUseUnknown(BlueprintId blueprint,
                             Option<String> promoted,
                             ArtifactBase slice,
                             BlueprintId declaredBy) implements DeploymentError {
        public static DurableUseUnknown durableUseUnknown(BlueprintId blueprint,
                                                          Option<String> promoted,
                                                          ArtifactBase slice,
                                                          BlueprintId declaredBy) {
            return new DurableUseUnknown(blueprint, promoted, slice, declaredBy);
        }

        @Override
        public String message() {
            return refusedRollout(blueprint, promoted)
                 + "the stored blueprint '" + declaredBy.asString()
                 + "' does not say which durable resources slice " + slice.asString()
                 + " uses. " + promoted.fold(this::publishAgain, _ -> endRollout());
        }

        private String publishAgain() {
            return "Publish blueprint '" + declaredBy.asString()
                 + "' again and retry, or deploy blueprint '" + blueprint.asString()
                 + "' with a plain publish.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    private static String endRollout() {
        return "Complete this deployment or roll it back.";
    }

    private static String refusedRollout(BlueprintId blueprint, Option<String> promoted) {
        return promoted.fold(() -> "No rollout of blueprint '" + blueprint.asString() + "' was started: ",
                             id -> "Deployment " + id
                                  + " of blueprint '" + blueprint.asString()
                                  + "' was not promoted: ");
    }

    /// 409 — a register-only publish over the open apply of the same version, opened at `openedAt`: it would take away the record that the
    /// running deployment succeeds or is rolled back by. Nothing was stored; the apply ends by itself, and its end lifts the refusal.
    record BlueprintRegistrationInApply(BlueprintId blueprint, long openedAt) implements DeploymentError {
        public static BlueprintRegistrationInApply blueprintRegistrationInApply(BlueprintId blueprint, long openedAt) {
            return new BlueprintRegistrationInApply(blueprint, openedAt);
        }

        @Override
        public String message() {
            return "Blueprint '" + blueprint.asString()
                 + "' was not registered: its apply is open (opened at " + Instant.ofEpochMilli(openedAt)
                 + "). Register the blueprint again once this apply has ended.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — a register-only publish, with other content, of a version that owns a slice target: a registration runs nothing, and this version
    /// runs. Nothing was stored.
    record BlueprintRegistrationWhileRunning(BlueprintId blueprint) implements DeploymentError {
        public static BlueprintRegistrationWhileRunning blueprintRegistrationWhileRunning(BlueprintId blueprint) {
            return new BlueprintRegistrationWhileRunning(blueprint);
        }

        @Override
        public String message() {
            return "Blueprint '" + blueprint.asString()
                 + "' was not registered: this version is deployed, and a registration cannot change its content. Publish it to deploy the new content.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 404 — the blueprint named in the request is not registered on this cluster. This is THE
    /// variant behind #569: it was the observed 500 on `POST /api/deploy`.
    record BlueprintNotFound(String blueprintId) implements DeploymentError {
        public static BlueprintNotFound blueprintNotFound(String blueprintId) {
            return new BlueprintNotFound(blueprintId);
        }

        @Override
        public String message() {
            return "Blueprint not found: " + blueprintId;
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.NOT_FOUND;
        }
    }

    /// 409 — an upgrade was requested for an artifact that has nothing currently deployed. The
    /// request is well-formed; it conflicts with cluster state, and the message already tells the
    /// operator which endpoint to use instead.
    record NoCurrentVersion(String artifactBase) implements DeploymentError {
        public static NoCurrentVersion noCurrentVersion(String artifactBase) {
            return new NoCurrentVersion(artifactBase);
        }

        @Override
        public String message() {
            return "No current version for " + artifactBase + " (initial deployment — use blueprint deploy instead)";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 409 — the requested version is already the active one. State conflict, not malformed input.
    record SameVersionDeployment(String version) implements DeploymentError {
        public static SameVersionDeployment sameVersionDeployment(String version) {
            return new SameVersionDeployment(version);
        }

        @Override
        public String message() {
            return "Cannot deploy version " + version
                 + " — already active. Use /api/v1/blueprints/deploy for redeployment.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// 500 — the request was fine and the committed record of the deployment is not: a field of it cannot be parsed. The cause names the
    /// field. The deployment exists, so this is not a 404, and nothing the caller sends differently would help. When a rollback still
    /// ends the deployment, the message says so.
    record DeploymentUnreadable(String deploymentId, boolean endsByRollback, Cause cause) implements DeploymentError {
        public static DeploymentUnreadable deploymentUnreadable(String deploymentId,
                                                                boolean endsByRollback,
                                                                Cause cause) {
            return new DeploymentUnreadable(deploymentId, endsByRollback, cause);
        }

        @Override
        public String message() {
            return "Deployment " + deploymentId + " cannot be read: " + cause.message() + wayOut();
        }

        @Override
        public String clientMessage() {
            return "Deployment " + deploymentId + " cannot be read: " + cause.clientMessage() + wayOut();
        }

        private String wayOut() {
            return endsByRollback
                   ? "; end it with: rollback " + deploymentId
                   : "";
        }

        @Override
        public Option<Cause> source() {
            return Option.some(cause);
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
    }

    /// 500 — the request was fine and the cluster failed to apply it. This and [DeploymentUnreadable] are the only server-side variants;
    /// keeping them at 500 is what makes the other variants' codes meaningful.
    record ConsensusFailure(Cause cause) implements DeploymentError {
        public static ConsensusFailure consensusFailure(Cause cause) {
            return new ConsensusFailure(cause);
        }

        @Override
        public String message() {
            return "Consensus apply failed: " + cause.message();
        }

        @Override
        public String clientMessage() {
            return "Consensus apply failed: " + cause.clientMessage();
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
    }

    /// Fixed-message deployment failures. Each constant carries its own status rather than sharing
    /// one for the enum: they differ genuinely — a misrouted request, a state conflict and malformed
    /// input are three different answers.
    enum General implements DeploymentError {
        /// 503 — the client did nothing wrong; this node simply does not hold the STRATEGIES task
        /// group. The operation may succeed against the assigned node or after reassignment, which is
        /// SERVICE_UNAVAILABLE ("try again / try elsewhere"), not a client error.
        NOT_ASSIGNED("Operation requires the node currently assigned the STRATEGIES task group",
                     HttpStatus.SERVICE_UNAVAILABLE),
        /// 409 — the deployment exists but is not in a state where the operation applies.
        NOT_ACTIVE("Deployment is not in an active state", HttpStatus.CONFLICT),
        /// 400 — the submitted strategy config does not match the declared strategy: malformed input.
        INVALID_STRATEGY_CONFIG("Strategy config does not match deployment strategy", HttpStatus.BAD_REQUEST);
        private final String msg;
        private final HttpStatus status;
        General(String msg, HttpStatus status) {
            this.msg = msg;
            this.status = status;
        }
        @Override
        public String message() {
            return msg;
        }
        @Override
        public HttpStatus httpStatus() {
            return status;
        }
    }
}
