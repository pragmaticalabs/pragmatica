// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.List;
import java.util.stream.Collectors;

import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.utils.Causes;


public sealed interface ClusterConfigError extends Cause, HttpStatusAware, TypedRefusal {
    /// Default HTTP status for config errors is 400 (Bad Request) — most variants are
    /// input validation failures. Variants with state-conflict, not-found, server-side,
    /// or timeout semantics override.
    @Override
    default HttpStatus httpStatus() {
        return HttpStatus.BAD_REQUEST;
    }

    /// #686: the variant's simple name, so every config refusal is typed on the wire and a new variant cannot be added
    /// untyped. The names are a client contract (`management-api.md`); `ClusterConfigRoutesApplyTest` pins them.
    @Override
    default String code() {
        return getClass().getSimpleName();
    }

    record InvalidDeploymentType(String value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid deployment type: '" + value
                 + "'. Must be one of: hetzner, aws, gcp, azure, kubernetes, on-premises, embedded";
        }
    }

    record InvalidClusterName(String value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid cluster name: '" + value
                 + "'. Must be non-empty, match [a-z]([a-z0-9-]{0,61}[a-z0-9])?, 1-63 chars";
        }
    }

    record InvalidCoreCount(int value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid core count: " + value + ". Must be an odd number >= 3";
        }
    }

    record InvalidCoreMin(int min, int count) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid core min: " + min + ". Must be an odd number >= 3 and <= core.count (" + count + ")";
        }
    }

    record InvalidCoreMax(int max, int count) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid core max: " + max + ". Must be an odd number >= core.count (" + count + ")";
        }
    }

    record InvalidVersion(String value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid version: '" + value + "'. Must be valid semver X.Y.Z";
        }
    }

    record MissingInstanceType(String role) implements ClusterConfigError {
        @Override
        public String message() {
            return "Missing instance type for role: '" + role + "'. deployment.instances must have a 'core' entry";
        }
    }

    record InvalidRuntimeType(String value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid runtime type: '" + value + "'. Must be 'container' or 'jvm'";
        }
    }

    enum MissingContainerImage implements ClusterConfigError {
        INSTANCE;
        @Override
        public String message() {
            return "Missing container image. deployment.runtime.image is required when runtime.type = 'container'";
        }
    }

    record InvalidPort(String name, int value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid port '" + name + "': " + value + ". Must be in range 1-65535";
        }
    }

    record UnmappedZone(String zone) implements ClusterConfigError {
        @Override
        public String message() {
            return "Unmapped zone: '" + zone
                 + "'. All zones in cluster.distribution.zones must have a mapping in deployment.zones";
        }
    }

    record InvalidDistributionStrategy(String value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid distribution strategy: '" + value + "'. Must be 'balanced' or 'manual'";
        }
    }

    record InvalidRetryInterval(String value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid retry interval: '" + value + "'. Must be a parseable duration >= 5s";
        }
    }

    record InvalidSecretReference(String value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid secret reference: '" + value + "'. Must start with '${secrets:' or be a literal";
        }
    }

    /// `detail` is the log text, `clientDetail` the client-safe text of the same sentence (#2108): a detail framed around
    /// another cause is built with [#framing], which derives `clientDetail` from that cause's `clientMessage()`, never its
    /// `message()`. The one-argument form is for text that repeats no value of the configuration; a refusal that does repeat one
    /// is built with [#quoting] or the two-argument form, so `clientDetail` names the key and the expectation, never the value.
    record ParseFailed(String detail, String clientDetail) implements ClusterConfigError {
        public ParseFailed(String detail) {
            this(detail, detail);
        }

        /// The refusal whose detail is `frame` applied to the cause's text: its `message()` for the log, its
        /// `clientMessage()` for the client.
        public static ParseFailed framing(Cause cause, Fn1<String, String> frame) {
            return new ParseFailed(frame.apply(cause.message()),
                                   frame.apply(clientText(cause)));
        }

        /// The refusal of the value `raw`: `expectation` names the key and what is accepted there, and only the log text adds the value.
        public static ParseFailed quoting(String expectation, String raw) {
            return new ParseFailed(expectation + " (was '" + raw + "')", expectation);
        }

        /// The refusal of a value that is not a duration. The duration parser's text repeats the value, so the client text states
        /// the expectation itself.
        public static ParseFailed duration(String key, Cause cause, String raw) {
            return new ParseFailed(key + ": " + cause.message() + " (was '" + raw + "')",
                                   key + " must be a duration, e.g. \"10m\"");
        }

        /// The refusal of a text the server holds: the log gets the client text too, because the parser's own message quotes the line
        /// or the value and either may hold a secret. The line number or the key stays.
        public static ParseFailed withoutQuote(Cause cause) {
            return new ParseFailed(clientText(cause));
        }

        /// The client text of `cause` without the prefix this type adds itself, so a refusal framed twice carries it once.
        private static String clientText(Cause cause) {
            return switch (cause) {
                case ParseFailed refused -> refused.clientDetail();
                case Causes.CompositeCause several -> several.stream().map(ParseFailed::clientText).collect(Collectors.joining("; "));
                default -> cause.clientMessage();
            };
        }

        @Override
        public String message() {
            return "Failed to parse cluster config: " + detail;
        }

        @Override
        public String clientMessage() {
            return "Failed to parse cluster config: " + clientDetail;
        }
    }

    /// #2059: a cloud source lacks `[cloud.credentials]` keys its provider's integration factory requires.
    /// Caught at compose time so the CLI names the key, instead of the node refusing to boot (#2058).
    record CredentialsIncomplete(String sourceName, String provider, List<String> missing) implements ClusterConfigError {
        @Override
        public String message() {
            return "Source '" + sourceName
                 + "' (provider " + provider
                 + ") is missing required cloud credential(s): " + String.join(", ", missing)
                 + ". Set them under [source." + sourceName
                 + ".node_config.cloud.credentials] (region/zone/location come from the source's own"
                 + " region/zone).";
        }
    }

    /// #2066: a cloud source's own region/zone and the `node_config` `[cloud.credentials]` location name different
    /// places. The source's location used to overwrite the explicit one silently; now the operator picks one.
    record CredentialLocationConflict(String sourceName,
                                      String provider,
                                      String key,
                                      String nodeConfigValue,
                                      String sourceValue) implements ClusterConfigError {
        @Override
        public String message() {
            return "Source '" + sourceName
                 + "' (provider " + provider
                 + ") names two locations: [source." + sourceName
                 + ".node_config.cloud.credentials] " + key
                 + " = '" + nodeConfigValue
                 + "' but the source's own region/zone is '" + sourceValue
                 + "'. Remove one, or make them equal.";
        }
    }

    record ValidationFailed(List<ClusterConfigError> errors) implements ClusterConfigError {
        @Override
        public String message() {
            return render(Cause::message);
        }

        @Override
        public String clientMessage() {
            return render(Cause::clientMessage);
        }

        private String render(Fn1<String, Cause> text) {
            var sb = new StringBuilder("Cluster config validation failed:\n");

            errors.forEach(e -> sb.append("- ")
                                  .append(text.apply(e))
                                  .append('\n'));

            return sb.toString();
        }
    }

    record VersionConflict(long expected, long actual) implements ClusterConfigError {
        @Override
        public String message() {
            return "Config version conflict: expected " + expected + ", actual " + actual;
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #686 S1: the auto-heal setting as the route check saw it, and as it stands after a refused write.
    enum AutoHealSetting {
        /// The key is absent: auto-heal counts as enabled.
        ABSENT,
        ENABLED,
        DISABLED
    }

    /// #686 S1: a routed apply was refused at the write because the auto-heal value it was decided on moved (a flip, or the
    /// first write of the key) after the route check read it. The route the client claimed may now be the wrong one: re-plan.
    record AutoHealChanged(AutoHealSetting observed, AutoHealSetting now) implements ClusterConfigError {
        @Override
        public String message() {
            return "Auto-heal changed while the apply was being committed: the route check saw " + observed
                 + " and it is now " + now
                 + ". Nothing was committed. Re-run `aether cluster apply` so it re-plans against the current state.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #289: a config push carrying `expectedVersion=0` (the "I expect a fresh cluster" sentinel) was
    /// rejected because a populated config already exists. Without this fence an `expectedVersion=0`
    /// push skips the CAS check and blind-overwrites mutable cluster config — e.g. a re-run of
    /// `aether cluster bootstrap` against a live cluster, or two concurrent bootstraps. The caller must
    /// read the current `configVersion` and resubmit with it (proper optimistic concurrency).
    record UnfencedOverwrite(long actual) implements ClusterConfigError {
        @Override
        public String message() {
            return "Refusing to overwrite existing cluster config (version " + actual
                 + ") with an unfenced push (expectedVersion=0). Read the current configVersion and "
                 + "resubmit with it, or destroy the cluster first.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    record ClusterAlreadyExists(String name, String matched) implements ClusterConfigError {
        @Override
        public String message() {
            return "Cluster '" + name
                 + "' already exists: " + matched
                 + ". To continue an interrupted bootstrap re-run with --resume; to re-create the cluster run"
                 + " 'aether cluster destroy --cluster " + name
                 + "' first.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    record ClusterNotFound(String name) implements ClusterConfigError {
        @Override
        public String message() {
            return "Cluster '" + name + "' not found in registry.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.NOT_FOUND;
        }
    }

    record BootstrapFailed(String phase, int nodesProvisioned, int nodesTotal, String detail) implements ClusterConfigError {
        @Override
        public String message() {
            return "Bootstrap failed at " + phase
                 + " (" + nodesProvisioned
                 + "/" + nodesTotal
                 + " nodes provisioned): " + detail;
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
    }

    record QuorumSafetyViolation(int requested, int minimum) implements ClusterConfigError {
        @Override
        public String message() {
            return "Quorum safety violation: requested " + requested + " nodes, minimum is " + minimum;
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// A scale request named a role but not a source, and several sources declare that role.
    ///
    /// Refusing is the point: "scale cores to 5" across two core-bearing sources does not say which
    /// one absorbs the change, and the former cluster-wide core count answered it by silently
    /// rewriting one number.
    record AmbiguousScaleSource(String role, List<String> sources) implements ClusterConfigError {
        @Override
        public String message() {
            return "Role '" + role
                 + "' is declared by " + sources.size()
                 + " sources (" + String.join(", ", sources)
                 + "). Re-run naming one with --source.";
        }
    }

    /// A scale request named a (source, role) the topology does not declare.
    ///
    /// Adding the pair instead would turn a mistyped source name into a real provisioning target.
    ///
    /// The component is `sourceName`, not `source`: [Cause] already declares `source()` returning
    /// `Option<Cause>`, so a record component named `source` fails to compile.
    record UnknownScaleTarget(String sourceName, String role, List<String> known) implements ClusterConfigError {
        @Override
        public String message() {
            return "Cluster topology declares no '" + role
                 + "' nodes in source '" + sourceName
                 + "'. Declared targets: " + (known.isEmpty()
                                              ? "(none)"
                                              : String.join(", ", known))
                 + ". Change the topology with 'aether cluster apply', not with a scale.";
        }
    }

    /// #335: `POST /api/cluster/scale` against a cluster with no stored config (e.g. after a
    /// `docker compose down -v` volume wipe leaves a fresh, unconfigured cluster) cannot bootstrap
    /// one from the scale request alone. Same class as the #290 formation-bootstrap work, but that
    /// path derives the cluster name, semver version, distribution strategy, zones, and deployment
    /// settings a `ClusterConfigValue` requires from a full TOML document — a `ScaleRequest` carries
    /// only source/role/count/expectedVersion, none of that. Guessing the rest would fabricate a
    /// cluster identity nobody declared, so this names the actual recovery instead of 500ing or
    /// inventing defaults.
    record NoConfigToScale(String scaleSource, String role, int count) implements ClusterConfigError {
        @Override
        public String message() {
            var sourceFlag = scaleSource.isBlank()
                             ? ""
                             : "--source " + scaleSource + " ";

            return "No cluster configuration stored. A scale request cannot create one — it carries "
                 + "only source/role/count, not the cluster name, version, or deployment settings a "
                 + "config requires. Run 'aether cluster bootstrap <aether-cluster.toml>' first, then "
                 + "retry 'aether cluster scale " + sourceFlag
                 + "--role " + role
                 + " --count " + count
                 + "'.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #1543 F2: an upgrade target must be a SemVer 2.0 version with an optional pre-release (`1.0.0`, `1.0.0-rc5`); anything else
    /// is refused before any read or write. Our own release versions carry a pre-release part, so a strict `X.Y.Z` rule refused them.
    record InvalidUpgradeVersion(String version) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid upgrade version '" + version
                 + "': expected SemVer MAJOR.MINOR.PATCH with an optional pre-release, e.g. 1.0.0 or 1.0.0-rc5 (no build metadata: the version becomes an image tag)";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.BAD_REQUEST;
        }
    }

    /// #837: `POST /api/cluster/upgrade` against a cluster with no stored config (same
    /// post-volume-wipe state #335/#835 fixed for scale) used to route through
    /// `ClusterConfigRoutes.lookupClusterConfig()`, which folded absence into the bare,
    /// statusless `ConfigNotFoundError` — a 500 that read like server failure. An
    /// `UpgradeRequest` carries only a target version: none of the cluster name, distribution
    /// strategy, zones, or deployment settings a `ClusterConfigValue` requires, so there is no
    /// more an honest bootstrap-on-upgrade here than there was a bootstrap-on-scale. Same fix
    /// shape as `NoConfigToScale`: name the actual recovery instead of guessing or 500ing.
    record NoConfigToUpgrade(String targetVersion) implements ClusterConfigError {
        @Override
        public String message() {
            return "No cluster configuration stored. An upgrade request cannot create one — it "
                 + "carries only a target version, not the cluster name, topology, or deployment "
                 + "settings a config requires. Run 'aether cluster bootstrap <aether-cluster.toml>' "
                 + "first, then retry 'aether cluster upgrade --version " + targetVersion
                 + "'.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #1543 part C: an upgrade rewrites the committed `[cluster] version`, which replacements render into
    /// their image tag / jar URL — unless a role's runtime profile pins `image` (container), or `jar_url` or
    /// `jar_sha256` (JVM), in which case the new version would be recorded and silently ignored. Refused, naming the
    /// profiles to edit.
    record UpgradeVersionPinned(String targetVersion, List<String> profiles) implements ClusterConfigError {
        @Override
        public String message() {
            return "Refusing to upgrade to " + targetVersion
                 + ": runtime profile(s) " + profiles
                 + " pin image/jar_url literally or set jar_sha256, so replacements would keep booting the pinned artifact "
                 + "or refuse the new one. To follow upgrades, use {version} in the pin "
                 + "(image = \"registry/aether-node:{version}\") and leave jar_sha256 unset: it names one build. "
                 + "The profile must be declared that way in the config the cluster was bootstrapped with: 'aether cluster apply' "
                 + "does not currently change runtime-profile content";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #1543 F2 (ruling 7f2f9d772): a DOCKER source replaces a node with a container of the image its runtime profile pins at the
    /// committed version. A docker role whose profile pins no image, or one without `{version}`, would be replaced by the provider's one
    /// configured image, so a rolling upgrade would replace every node with the SAME image. Refused at the upgrade start, before any
    /// node is touched, naming the sources and the fix; never rolled back node by node.
    record UpgradeDockerImageUnversioned(String targetVersion, List<String> sources) implements ClusterConfigError {
        @Override
        public String message() {
            return "Refusing to upgrade to " + targetVersion
                 + ": docker source(s) " + sources
                 + " have a role whose runtime profile pins no image carrying {version}, so replacements would boot the same image and the "
                 + "upgrade would change nothing. Declare the image with the placeholder in the config the cluster was bootstrapped with "
                 + "(runtime = \"app\" on the role, [runtime.app] type = \"docker\", image = \"registry/aether-node:{version}\"). "
                 + "'aether cluster apply' does not currently change runtime-profile content";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #1543 part C: a changed `[cluster] version` on `apply` used to be answered 501 "escalate rather than retry"
    /// (the generic unsupported-action refusal) while the CLI merely logged it. The version is the one replacements
    /// provision, so it has exactly one writer — the upgrade route, which rewrites the committed TOML and refuses a
    /// pinned image/jar_url. Apply refuses with a pointer to it.
    record VersionChangeViaApply(String from, String to) implements ClusterConfigError {
        @Override
        public String message() {
            return "cluster.version change " + from
                 + " -> " + to
                 + " is not applied through 'aether cluster apply'. Use 'aether cluster upgrade --version " + to
                 + "' (it commits the version replacements are provisioned from), or keep version = \"" + from
                 + "\" in the file you apply.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #1966: a role pointing at a different runtime profile answered the generic 501 "escalate rather than retry"
    /// although the refusal is deliberate (#1543 F): rolling a role onto another runtime by apply would stop a node and
    /// start another under the same id, and a node id never returns. Nodes move onto new software by replacement.
    record RuntimeChangeViaApply(String sourceName, String role, String from, String to) implements ClusterConfigError {
        @Override
        public String message() {
            return "Changing the runtime of " + sourceName
                 + "." + role
                 + " (" + from
                 + " -> " + to
                 + ") is not applied through 'aether cluster apply': it would stop a node and start another in its place under the same id. "
                 + "Nodes are moved onto new software by replacement under a fresh id: 'aether cluster upgrade --version X.Y.Z --wait' "
                 + "replaces every node one at a time. Keep runtime = \"" + from
                 + "\" on that role in the file you apply.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #1966: the content of a runtime profile changed. Replacements are provisioned from the COMMITTED config and apply
    /// does not rewrite it for profile content, so an accepted edit would be silently dropped; it is refused by name instead.
    record RuntimeProfileChangeViaApply(String profile, String fields) implements ClusterConfigError {
        @Override
        public String message() {
            return "Runtime profile '" + profile
                 + "' changed (" + fields
                 + ") but 'aether cluster apply' does not change runtime-profile content: replacements are provisioned from the committed config, "
                 + "so the edit would not take effect. To move nodes onto a new version use 'aether cluster upgrade --version X.Y.Z' "
                 + "(declare the image with {version}); otherwise keep the profile as committed in the file you apply.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    record ImmutableFieldChange(String field) implements ClusterConfigError {
        @Override
        public String message() {
            return "Field '" + field + "' is immutable after bootstrap. Destroy and re-bootstrap to change.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    record UpgradeInProgress(String upgradeId) implements ClusterConfigError {
        @Override
        public String message() {
            return "Upgrade already in progress: " + upgradeId + ". Wait for completion or rollback.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    record SecretResolutionFailed(String placeholder) implements ClusterConfigError {
        @Override
        public String message() {
            return "Failed to resolve secret: " + placeholder;
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
    }

    record CloudCredentialsMissing(String provider, String envVar) implements ClusterConfigError {
        @Override
        public String message() {
            return provider + " credentials missing. Set environment variable: " + envVar;
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
    }

    record ProvisionTimeout(String instanceId, long timeoutSeconds) implements ClusterConfigError {
        @Override
        public String message() {
            return "Instance " + instanceId + " did not become reachable within " + timeoutSeconds + " seconds.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.GATEWAY_TIMEOUT;
        }
    }

    record QuorumTimeout(int healthyNodes, int requiredNodes, long timeoutSeconds) implements ClusterConfigError {
        @Override
        public String message() {
            return "Quorum not established: " + healthyNodes
                 + "/" + requiredNodes
                 + " healthy nodes after " + timeoutSeconds
                 + " seconds.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.GATEWAY_TIMEOUT;
        }
    }

    record MissingNodeInventory(String deploymentType) implements ClusterConfigError {
        @Override
        public String message() {
            return deploymentType + " deployment requires deployment.nodes.core list";
        }
    }

    record NodeCountMismatch(int nodeCount, int coreCount) implements ClusterConfigError {
        @Override
        public String message() {
            return "deployment.nodes.core has " + nodeCount + " entries but cluster.core.count is " + coreCount;
        }
    }

    record MissingSshConfig(String deploymentType) implements ClusterConfigError {
        @Override
        public String message() {
            return deploymentType + " deployment requires deployment.ssh section";
        }
    }

    enum MissingSshKeyPath implements ClusterConfigError {
        INSTANCE;
        @Override
        public String message() {
            return "deployment.ssh.key_path must be specified";
        }
    }

    record InvalidImageName(String value) implements ClusterConfigError {
        @Override
        public String message() {
            return "Invalid container image name: '" + value
                 + "'. Must match [a-zA-Z0-9][a-zA-Z0-9._/-]*:[a-zA-Z0-9._-]+";
        }
    }

    /// #578: `ClusterConfigApplier` only actuates [DiffAction.ScaleUp]/[DiffAction.ScaleDown] — the
    /// other 8 `DiffAction` variants (source/role add-remove, runtime change, field changes) fell
    /// through a catch-all `default` that logged and returned success, so a config push naming one of
    /// them silently no-op'd while the response claimed the apply worked. 501 (not 400) because the
    /// request itself is well-formed and the diff plan is valid — the server just doesn't implement
    /// this action kind on the `POST /api/cluster/config` path.
    ///
    /// The message deliberately does NOT tell the operator to destroy and re-bootstrap: unlike
    /// `ImmutableFieldChange`, these actions are not unsupportable in principle. Nothing actuates them in
    /// this release (#3925 removed the client-side rollout; a server-side rollout is planned, #686), so this
    /// cause only guarantees the one thing this layer can promise: the operation did not silently happen. It
    /// carries the [DiffAction] itself, not a pre-rendered symbol/description pair, so a caller can
    /// inspect which action kind failed rather than string-match the message.
    record UnsupportedApplyAction(DiffAction action) implements ClusterConfigError {
        @Override
        public String message() {
            return "Config action not supported for live apply on POST /api/v1/cluster/config in this release: " + action.symbol()
                 + " " + action.description()
                 + ". No verified recovery is available through this endpoint yet — escalate rather than retry.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.NOT_IMPLEMENTED;
        }
    }

    /// #578 review: `ClusterConfigApplier.NoTopologyManager` is `ManagementServer`'s fallback wiring for a
    /// node whose `clusterTopologyManager()` returns `Option.none()` — today that never happens
    /// (`AetherNode` always returns `Option.some(...)`), so this path is currently dead, not live.
    /// It still shipped as a silent-success stub — the identical shape of defect #578 fixes on the
    /// live path — so a future conditional `clusterTopologyManager()` would reintroduce #578 through
    /// this fallback with no test catching it. 503 (not 501): this is about THIS node's readiness,
    /// not about the action kind being unimplemented — retrying the identical request against a node
    /// that has a topology manager wired is the honest recovery.
    enum ClusterTopologyManagerUnavailable implements ClusterConfigError {
        INSTANCE;
        @Override
        public String message() {
            return "This node has no cluster topology manager wired — it cannot apply cluster config "
                 + "changes. Retry against a node where cluster topology management is active.";
        }
        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }
    }

    /// #686: the route the client claimed for an apply is not the route the committed auto-heal value names for one of the
    /// plan's pool-changing actions. The client's view of who fills the pool is stale: it must re-plan, not retry.
    record RouteMismatch(ApplyRoute claimed, ApplyRoute required, DiffAction action) implements ClusterConfigError {
        @Override
        public String message() {
            return "Apply route mismatch: the request claims " + claimed
                 + " but " + action.symbol()
                 + " " + action.description()
                 + " resolves to " + required
                 + " under the committed auto-heal setting. Re-run `aether cluster apply` so it re-plans against the current state.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #686 M4: a source-level field change reprovisions every node of the source with a count above zero. In a pool the
    /// leader owns, that surge is retired by the leader, so the change is admitted only for a core-only source with
    /// auto-heal off.
    record SourceReplaceRefused(String sourceName, String field) implements ClusterConfigError {
        @Override
        public String message() {
            return field
                 + " on " + sourceName
                 + " replaces every node of the source. That is possible only for a core-only source"
                 + " with auto-heal off: disable auto-heal, or move the roles to a new source and remove the old one.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #686 M5: removing a worker or spot entry whose committed count is above zero would strand its live nodes, because
    /// the worker reconciler walks only the entries that remain. The operator scales the entry to zero first.
    record LivePoolRemovalRefused(String sourceName, String role, int count) implements ClusterConfigError {
        @Override
        public String message() {
            return "Removing " + sourceName
                 + "." + role
                 + " with committed count " + count
                 + " would strand its nodes. Set " + sourceName
                 + "." + role
                 + " count to 0, apply, wait until `aether cluster status` shows 0 live, then remove the entry.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #686 M9: with auto-heal on, nothing fills core nodes on a newly declared core role, so the commit would land and no
    /// node would follow.
    record CoreFillRefused(String sourceName, int count) implements ClusterConfigError {
        @Override
        public String message() {
            return "Adding " + count
                 + " core nodes on " + sourceName
                 + " with auto-heal on: core nodes on a new source are created"
                 + " by apply only with auto-heal off: disable auto-heal, apply, re-enable.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    /// #686 N2: with auto-heal on and several sources declaring the core role, the leader's core heal cannot pick the
    /// source of a new core node, so a core scale-up would commit and never fill.
    record MultiSourceCoreScaleRefused(String sourceName, List<String> coreSources) implements ClusterConfigError {
        @Override
        public String message() {
            return "Scaling core on " + sourceName
                 + " with auto-heal on while several sources declare the core role " + coreSources
                 + ": with several core sources, apply creates the cores itself only with auto-heal off: disable auto-heal, apply, re-enable.";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.CONFLICT;
        }
    }

    record unused() implements ClusterConfigError {
        @Override
        public String message() {
            return "";
        }
    }
}
