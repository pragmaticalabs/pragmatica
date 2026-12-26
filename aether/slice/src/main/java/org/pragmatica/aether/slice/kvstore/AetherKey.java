// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.AssignmentGuarded;
import org.pragmatica.cluster.state.kvstore.FencedWriteOnly;
import org.pragmatica.cluster.state.kvstore.HolderGuarded;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorizedKey;
import org.pragmatica.cluster.state.kvstore.PresenceGuarded;
import org.pragmatica.cluster.state.kvstore.RestoreAuthorityKey;
import org.pragmatica.cluster.state.kvstore.RetiredWithUnit;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.cluster.state.kvstore.ValueTypedKey;
import org.pragmatica.cluster.state.kvstore.WriteOnceKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.GlobalRing;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.config.toml.PrintedKey;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;
import org.pragmatica.serialization.CodecFor;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


@Codec
@CodecFor(MethodName.class)
@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02", "JBCT-NAM-01"})
public sealed interface AetherKey extends StructuredKey, ValueTypedKey permits AetherKey.ClusterStateKey, AetherKey.RuntimeKey {
    /// The one type [AetherKeyWriteRule] declares for this key type: the store refuses a put of any other (#4546). A key
    /// type whose rule names more than one overrides this with a type that covers exactly those.
    @Override
    default Class<?> valueType() {
        return AetherKeyWriteRule.declaredValueType(this);
    }

    String asString();

    /// State that belongs to the CLUSTER rather than to the nodes currently running it — operator
    /// intent, desired configuration, and durable facts about storage that survives a restart. It is
    /// what a whole-cluster cold restart restores from a KV backup, after consensus starts from zero.
    ///
    /// Every key declares itself either this or [RuntimeKey]: `AetherKey` permits nothing else, so a
    /// new key that does neither does not compile. That is the point — classification used to be a
    /// hand-maintained list that a new key could silently miss.
    sealed interface ClusterStateKey extends AetherKey {
        /// Whether this particular entry goes into a backup. True for every cluster-state key except
        /// where the key type mixes cluster-wide and node-scoped rows (see [ConfigKey#isBackedUp]), and
        /// except the artifact keys, which are type-wide exceptions (see [ArtifactContentKey#isBackedUp] and
        /// [ArtifactVersionsKey#isBackedUp]).
        default boolean isBackedUp() {
            return true;
        }
    }

    /// State the running cluster rebuilds for itself — observations, leases, ownership, per-node
    /// registrations, in-flight coordination. It is excluded from backups: restored into a fresh
    /// cluster it would name nodes that no longer exist, or fence against epochs that restarted.
    sealed interface RuntimeKey extends AetherKey {}

    record SliceTargetKey(ArtifactBase artifactBase) implements ClusterStateKey {
        private static final String PREFIX = "slice-target/";

        @Override
        public String asString() {
            return PREFIX + artifactBase.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static SliceTargetKey sliceTargetKey(ArtifactBase artifactBase) {
            return new SliceTargetKey(artifactBase);
        }

        public static Result<SliceTargetKey> sliceTargetKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return SLICE_TARGET_KEY_FORMAT_ERROR.apply(key).result();
            }

            var artifactBasePart = key.substring(PREFIX.length());

            return ArtifactBase.artifactBase(artifactBasePart).map(SliceTargetKey::new);
        }
    }

    /// The versions of one artifact in the built-in artifact store (#1778): a grow-only set whose entries carry
    /// the archived flag, kept in consensus so concurrent publishes are folded by the applier instead of racing
    /// as a read-modify-write on the DHT. The artifact bytes and per-version metadata stay in the DHT. Not backed up
    /// (#420): after a restart the operator re-uploads, and the listing and archived flags are gone.
    record ArtifactVersionsKey(ArtifactBase artifactBase) implements ClusterStateKey {
        private static final String PREFIX = "artifact-versions/";

        @Override
        public String asString() {
            return PREFIX + artifactBase.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ArtifactVersionsKey artifactVersionsKey(ArtifactBase artifactBase) {
            return new ArtifactVersionsKey(artifactBase);
        }

        public static Result<ArtifactVersionsKey> artifactVersionsKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ARTIFACT_VERSIONS_KEY_FORMAT_ERROR.apply(key).result();
            }

            return ArtifactBase.artifactBase(key.substring(PREFIX.length())).map(ArtifactVersionsKey::new);
        }

        /// Not backed up (#420, RR-4): the artifact store is rebuilt by re-upload after a restart, so a backup does
        /// not carry the binding. Moves together with [ArtifactContentKey#isBackedUp] (one commit, D-11).
        @Override
        public boolean isBackedUp() {
            return false;
        }
    }

    /// The content bound to one file of one coordinate in the built-in artifact store (#1778): the FIRST digest
    /// proposed for the file is the one the Rabia applier keeps, so two uploaders racing to publish different bytes
    /// to the same new coordinate are decided by the consensus log, and only the winner may write the file's
    /// metadata. Never rewritten or removed.
    record ArtifactContentKey(ArtifactBase artifactBase, String version, String file) implements ClusterStateKey {
        private static final String PREFIX = "artifact-content/";

        @Override
        public String asString() {
            return PREFIX + artifactBase.asString() + "/" + version + "/" + file;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ArtifactContentKey artifactContentKey(ArtifactBase artifactBase, String version, String file) {
            return new ArtifactContentKey(artifactBase, version, file);
        }

        public static Result<ArtifactContentKey> artifactContentKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ARTIFACT_CONTENT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var parts = key.substring(PREFIX.length()).split("/", 3);

            return parts.length != 3
                   ? ARTIFACT_CONTENT_KEY_FORMAT_ERROR.apply(key).result()
                   : ArtifactBase.artifactBase(parts[0]).map(base -> new ArtifactContentKey(base, parts[1], parts[2]));
        }

        /// Not backed up (#420, RR-4): the artifact store is rebuilt by re-upload after a restart, so a backup does
        /// not carry the binding. Moves together with [ArtifactVersionsKey#isBackedUp] (one commit, D-11).
        @Override
        public boolean isBackedUp() {
            return false;
        }
    }

    /// The active garbage-collection sweep of the global ring (DHT Wave 1 D3), whose value is [AetherValue.GlobalGcSweepValue]. Cluster state and
    /// backed up (the default): a sweep stamp lost to a restore would let a post-restore sweep run with no memory of the one in flight. A
    /// [LeaderAuthorizedKey] (single authority, OD-13(a)): a bare `Put` is dropped, so only a leader transaction writes it, and a restore applies it
    /// through one.
    record GlobalGcSweepKey() implements ClusterStateKey, LeaderAuthorizedKey {
        private static final String KEY = "global-gc-sweep";

        @SuppressWarnings("JBCT-VO-02")
        public static final GlobalGcSweepKey SINGLETON = new GlobalGcSweepKey();

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return asString();
        }

        @SuppressWarnings("JBCT-VO-02")
        public static GlobalGcSweepKey globalGcSweepKey() {
            return SINGLETON;
        }

        public static Result<GlobalGcSweepKey> globalGcSweepKey(String key) {
            if (!KEY.equals(key)) {
                return GLOBAL_GC_SWEEP_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(SINGLETON);
        }
    }

    /// The delete log of one partition of the global ring (DHT Wave 1 D3), whose value is [AetherValue.GlobalDeleteLogValue]. Cluster state and
    /// backed up (the default): D-I5's lossy-restore exemption presumes the log survives a restore. A [LeaderAuthorizedKey] (single authority,
    /// OD-13(a)), written by a leader transaction only, restore included. The factory refuses a partition outside
    /// `0..GlobalRing.PARTITION_COUNT - 1` (C-D3-DLK-1): a log the sweep never visits would leak the blocks of every delete recorded in it.
    record GlobalDeleteLogKey(int partition) implements ClusterStateKey, LeaderAuthorizedKey {
        private static final String PREFIX = "global-delete-log/";

        @Override
        public String asString() {
            return PREFIX + partition;
        }

        @Override
        public String toString() {
            return asString();
        }

        /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
        public GlobalDeleteLogKey {
            partition = checkedPartition(partition).fold(AetherKey::refuse, value -> value);
        }

        public static Result<GlobalDeleteLogKey> globalDeleteLogKey(int partition) {
            return checkedPartition(partition).map(GlobalDeleteLogKey::new);
        }

        private static Result<Integer> checkedPartition(int partition) {
            return Verify.ensure(partition,
                                 Verify.Is::between,
                                 0,
                                 GlobalRing.PARTITION_COUNT - 1,
                                 _ -> GLOBAL_DELETE_LOG_KEY_FORMAT_ERROR.apply(PREFIX + partition));
        }

        public static Result<GlobalDeleteLogKey> globalDeleteLogKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return GLOBAL_DELETE_LOG_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Number.parseInt(key.substring(PREFIX.length()))
                         .mapError(_ -> GLOBAL_DELETE_LOG_KEY_FORMAT_ERROR.apply(key))
                         .flatMap(partition -> globalDeleteLogKey(partition));
        }
    }

    /// The encryption marker of one storage namespace (DHT Wave 1 D3), whose value is [AetherValue.EncryptionMarkerValue]. Cluster state and
    /// backed up (the default): the marker must survive a cold restart. Write-once (O-1219-ENC-A, [WriteOnceKey]): the first opener decides
    /// the namespace's mode and the applier refuses any other value and any removal; its one write path is a fenced write
    /// ([FencedWriteOnly], C-D6MODE-1 Q3), and a backup restore's leader transaction or a snapshot install still reinstates it.
    record EncryptionMarkerKey(String namespace) implements ClusterStateKey, WriteOnceKey, FencedWriteOnly {
        private static final String PREFIX = "encryption-marker/";

        @Override
        public String asString() {
            return PREFIX + namespace;
        }

        @Override
        public String toString() {
            return asString();
        }

        /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
        public EncryptionMarkerKey {
            namespace = checkedNamespace(namespace).fold(AetherKey::refuse, value -> value);
        }

        public static Result<EncryptionMarkerKey> forNamespace(String namespace) {
            return checkedNamespace(namespace).map(EncryptionMarkerKey::new);
        }

        private static Result<String> checkedNamespace(String namespace) {
            return Verify.ensure(namespace, Verify.Is::notBlank, ENCRYPTION_MARKER_KEY_FORMAT_ERROR);
        }

        public static Result<EncryptionMarkerKey> encryptionMarkerKey(String key) {
            return key.startsWith(PREFIX)
                   ? forNamespace(key.substring(PREFIX.length())).mapError(_ -> ENCRYPTION_MARKER_KEY_FORMAT_ERROR.apply(key))
                   : ENCRYPTION_MARKER_KEY_FORMAT_ERROR.apply(key).result();
        }
    }

    /// The attestation that a remote backup push holding the encryption marker of one storage namespace completed (O-1219-ENC-B),
    /// whose value is [AetherValue.EncryptionMarkerCoveredValue]. "Covered" means a push to a remote, of a capture holding
    /// `EncryptionMarkerKey(namespace) = true`, completed; it does NOT mean that backup is restorable. Cluster state and backed up
    /// (the default). A plain key, not write-once: a repeated Put of the same unit value is accepted (C-ENC-B-CENSUS Q2), and only
    /// the restore paths remove it.
    record EncryptionMarkerCoveredKey(String namespace) implements ClusterStateKey {
        private static final String PREFIX = "encryption-marker-covered/";

        @Override
        public String asString() {
            return PREFIX + namespace;
        }

        @Override
        public String toString() {
            return asString();
        }

        /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
        public EncryptionMarkerCoveredKey {
            namespace = checkedNamespace(namespace).fold(AetherKey::refuse, value -> value);
        }

        public static Result<EncryptionMarkerCoveredKey> forNamespace(String namespace) {
            return checkedNamespace(namespace).map(EncryptionMarkerCoveredKey::new);
        }

        private static Result<String> checkedNamespace(String namespace) {
            return Verify.ensure(namespace, Verify.Is::notBlank, ENCRYPTION_MARKER_COVERED_KEY_FORMAT_ERROR);
        }

        public static Result<EncryptionMarkerCoveredKey> encryptionMarkerCoveredKey(String key) {
            return key.startsWith(PREFIX)
                   ? forNamespace(key.substring(PREFIX.length())).mapError(_ -> ENCRYPTION_MARKER_COVERED_KEY_FORMAT_ERROR.apply(key))
                   : ENCRYPTION_MARKER_COVERED_KEY_FORMAT_ERROR.apply(key).result();
        }
    }

    /// The pointer to the block manifest of ONE bound file of one coordinate (DHT Wave 1 D3, U2; ruling C-D3-PTR-1), whose value is
    /// [AetherValue.ArtifactPointerValue]: one pointer per file, named exactly as the [ArtifactContentKey] it points from. Cluster state and backed up
    /// (the default), unlike the binding: a restored pointer is what keeps its manifest and blocks alive through the post-restore sweep.
    record ArtifactPointerKey(ArtifactBase artifactBase, String version, String file) implements ClusterStateKey {
        private static final String PREFIX = "artifact-pointer/";

        @Override
        public String asString() {
            return PREFIX + artifactBase.asString() + "/" + version + "/" + file;
        }

        @Override
        public String toString() {
            return asString();
        }

        /// A pointer key, or a refusal of a version or file the canonical string could not carry: every constructible key round-trips through
        /// [#asString()] and the parser, because one key that did not would make `BackupEntryCodec.encode` refuse the whole backup. A version
        /// holding `/` is cut short by the parser, a blank version or file names nothing. A file may hold `/` and `:`, a version may hold `:`.
        public static Result<ArtifactPointerKey> artifactPointerKey(ArtifactBase artifactBase,
                                                                    String version,
                                                                    String file) {
            return checkedFile(artifactBase, version, file).map(checked -> new ArtifactPointerKey(artifactBase,
                                                                                                  version,
                                                                                                  checked));
        }

        /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`). All three
        /// checks run on every construction; the file is only the value the check hands back.
        public ArtifactPointerKey {
            file = checkedFile(artifactBase, version, file).fold(AetherKey::refuse, value -> value);
        }

        private static Result<String> checkedFile(ArtifactBase artifactBase, String version, String file) {
            var cause = ARTIFACT_POINTER_KEY_FORMAT_ERROR.apply(PREFIX + artifactBase.asString()
                                                               + "/" + version
                                                               + "/" + file);

            return Result.all(Verify.ensure(version, Verify.Is::notBlank, cause),
                              Verify.ensure(version, Verify.Is::notContains, "/", cause),
                              Verify.ensure(file, Verify.Is::notBlank, cause))
                         .map((_, _, checked) -> checked);
        }

        public static Result<ArtifactPointerKey> artifactPointerKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ARTIFACT_POINTER_KEY_FORMAT_ERROR.apply(key).result();
            }

            var parts = key.substring(PREFIX.length()).split("/", 3);

            return parts.length != 3
                   ? ARTIFACT_POINTER_KEY_FORMAT_ERROR.apply(key).result()
                   : ArtifactBase.artifactBase(parts[0]).flatMap(base -> artifactPointerKey(base, parts[1], parts[2]));
        }
    }

    record AppBlueprintKey(BlueprintId blueprintId) implements ClusterStateKey {
        private static final String PREFIX = "app-blueprint/";

        @Override
        public String asString() {
            return PREFIX + blueprintId.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static Result<AppBlueprintKey> appBlueprintKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return APP_BLUEPRINT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var blueprintIdPart = key.substring(PREFIX.length());

            return BlueprintId.blueprintId(blueprintIdPart).map(AppBlueprintKey::new);
        }

        public static AppBlueprintKey appBlueprintKey(BlueprintId blueprintId) {
            return new AppBlueprintKey(blueprintId);
        }
    }

    /// Durable terminal outcome of a blueprint's deployment attempt. One record per blueprint id —
    /// a later {@link org.pragmatica.cluster.state.kvstore.KVCommand.Put} at the same key overwrites
    /// the previous outcome, so the store holds exactly the latest outcome per blueprint id, never a
    /// history. Unlike {@link AppBlueprintKey}, this key is never removed on rollback: it is the
    /// record of what happened to the rollback, not part of the blueprint's active configuration.
    record DeploymentOutcomeKey(BlueprintId blueprintId) implements ClusterStateKey {
        private static final String PREFIX = "deployment-outcome/";

        @Override
        public String asString() {
            return PREFIX + blueprintId.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static Result<DeploymentOutcomeKey> deploymentOutcomeKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return DEPLOYMENT_OUTCOME_KEY_FORMAT_ERROR.apply(key).result();
            }

            var blueprintIdPart = key.substring(PREFIX.length());

            return BlueprintId.blueprintId(blueprintIdPart).map(DeploymentOutcomeKey::new);
        }

        public static DeploymentOutcomeKey deploymentOutcomeKey(BlueprintId blueprintId) {
            return new DeploymentOutcomeKey(blueprintId);
        }
    }

    record SliceNodeKey(Artifact artifact, NodeId nodeId) implements RuntimeKey {
        public boolean isForNode(NodeId nodeId) {
            return this.nodeId.equals(nodeId);
        }

        @Override
        public String asString() {
            return "slices/" + nodeId.id() + "/" + artifact.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static SliceNodeKey sliceNodeKey(Artifact artifact, NodeId nodeId) {
            return new SliceNodeKey(artifact, nodeId);
        }

        public static Result<SliceNodeKey> sliceNodeKey(String key) {
            var parts = key.split("/");

            if (parts.length != 3) {
                return SLICE_KEY_FORMAT_ERROR.apply(key).result();
            }

            if (!"slices".equals(parts[0])) {
                return SLICE_KEY_FORMAT_ERROR.apply(key).result();
            }

            if (parts[1].isEmpty()) {
                return SLICE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Result.all(Artifact.artifact(parts[2]),
                              NodeId.nodeId(parts[1]))
                         .map(SliceNodeKey::new);
        }
    }

    record EndpointKey(Artifact artifact, MethodName methodName, int instanceNumber) implements RuntimeKey {
        private static final String PREFIX = "endpoints/";

        @Override
        public String asString() {
            return PREFIX + artifact.asString() + "/" + methodName.name() + ":" + instanceNumber;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static Result<EndpointKey> endpointKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ENDPOINT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.indexOf('/');

            if (slashIndex == -1) {
                return ENDPOINT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var artifactPart = content.substring(0, slashIndex);
            var endpointPart = content.substring(slashIndex + 1);
            var colonIndex = endpointPart.lastIndexOf(':');

            if (colonIndex == -1) {
                return ENDPOINT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var methodNamePart = endpointPart.substring(0, colonIndex);
            var instancePart = endpointPart.substring(colonIndex + 1);

            return Result.all(Artifact.artifact(artifactPart),
                              MethodName.methodName(methodNamePart),
                              Number.parseInt(instancePart))
                         .map(EndpointKey::new);
        }
    }

    record VersionRoutingKey(ArtifactBase artifactBase) implements ClusterStateKey {
        private static final String PREFIX = "version-routing/";

        @Override
        public String asString() {
            return PREFIX + artifactBase.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static VersionRoutingKey versionRoutingKey(ArtifactBase artifactBase) {
            return new VersionRoutingKey(artifactBase);
        }

        public static Result<VersionRoutingKey> versionRoutingKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return VERSION_ROUTING_KEY_FORMAT_ERROR.apply(key).result();
            }

            var artifactBasePart = key.substring(PREFIX.length());

            return ArtifactBase.artifactBase(artifactBasePart).map(VersionRoutingKey::new);
        }
    }

    /// Cluster state: an operator-started rollout. `DeploymentManagerImpl` resumes non-terminal rows from
    /// KV, and the paired [VersionRoutingKey] weights are backed up too — restoring the weights without
    /// the rollout that owns them would leave a traffic split nothing completes or rolls back.
    record DeploymentKey(String deploymentId) implements ClusterStateKey {
        private static final String PREFIX = "deployment/";

        @Override
        public String asString() {
            return PREFIX + deploymentId;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static DeploymentKey deploymentKey(String deploymentId) {
            return new DeploymentKey(deploymentId);
        }

        public static Result<DeploymentKey> parseDeploymentKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return DEPLOYMENT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var id = key.substring(PREFIX.length());

            if (id.isEmpty()) {
                return DEPLOYMENT_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new DeploymentKey(id));
        }
    }

    record PreviousVersionKey(ArtifactBase artifactBase) implements ClusterStateKey {
        private static final String PREFIX = "previous-version/";

        @Override
        public String asString() {
            return PREFIX + artifactBase.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static PreviousVersionKey previousVersionKey(ArtifactBase artifactBase) {
            return new PreviousVersionKey(artifactBase);
        }

        public static Result<PreviousVersionKey> previousVersionKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return PREVIOUS_VERSION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var artifactBasePart = key.substring(PREFIX.length());

            return ArtifactBase.artifactBase(artifactBasePart).map(PreviousVersionKey::new);
        }
    }

    record HttpNodeRouteKey(String httpMethod, String pathPrefix, NodeId nodeId) implements RuntimeKey {
        private static final String PREFIX = "http-node-routes/";

        @Override
        public String asString() {
            return PREFIX + httpMethod + ":" + pathPrefix + ":" + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public String routeIdentity() {
            return httpMethod + ":" + pathPrefix;
        }

        public static HttpNodeRouteKey httpNodeRouteKey(String httpMethod, String pathPrefix, NodeId nodeId) {
            return new HttpNodeRouteKey(httpMethod.toUpperCase(Locale.ROOT), normalizePrefix(pathPrefix), nodeId);
        }

        public static Result<HttpNodeRouteKey> httpNodeRouteKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return HTTP_NODE_ROUTE_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var firstColon = content.indexOf(':');
            var lastColon = content.lastIndexOf(':');

            if (firstColon == -1 || lastColon == -1 || firstColon == lastColon) {
                return HTTP_NODE_ROUTE_KEY_FORMAT_ERROR.apply(key).result();
            }

            var httpMethod = content.substring(0, firstColon);
            var pathPrefix = content.substring(firstColon + 1, lastColon);
            var nodeIdPart = content.substring(lastColon + 1);

            if (httpMethod.isEmpty() || pathPrefix.isEmpty() || nodeIdPart.isEmpty()) {
                return HTTP_NODE_ROUTE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return NodeId.nodeId(nodeIdPart).map(nodeId -> new HttpNodeRouteKey(httpMethod, pathPrefix, nodeId));
        }

        private static String normalizePrefix(String path) {
            return Verify.Is.present(path)
                   ? org.pragmatica.aether.http.handler.RouteIdentity.normalizePrefix(path)
                   : "/";
        }
    }

    record LogLevelKey(String loggerName) implements ClusterStateKey {
        private static final String PREFIX = "log-level/";

        @Override
        public String asString() {
            return PREFIX + loggerName;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static LogLevelKey forLogger(String loggerName) {
            return new LogLevelKey(loggerName);
        }

        public static Result<LogLevelKey> logLevelKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return LOG_LEVEL_KEY_FORMAT_ERROR.apply(key).result();
            }

            var loggerName = key.substring(PREFIX.length());

            if (loggerName.isEmpty()) {
                return LOG_LEVEL_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new LogLevelKey(loggerName));
        }
    }

    record ObservabilityConfigKey(String artifactBase, String methodName) implements ClusterStateKey {
        private static final String PREFIX = "obs-config/";

        @Override
        public String asString() {
            return PREFIX + artifactBase + "/" + methodName;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ObservabilityConfigKey observabilityConfigKey(String artifactBase, String methodName) {
            return new ObservabilityConfigKey(artifactBase, methodName);
        }

        public static Result<ObservabilityConfigKey> observabilityConfigKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return OBSERVABILITY_CONFIG_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.indexOf('/');

            if (slashIndex == -1 || slashIndex == 0 || slashIndex == content.length() - 1) {
                return OBSERVABILITY_CONFIG_KEY_FORMAT_ERROR.apply(key).result();
            }

            var artifactBase = content.substring(0, slashIndex);
            var methodName = content.substring(slashIndex + 1);

            return success(new ObservabilityConfigKey(artifactBase, methodName));
        }
    }

    record AlertThresholdKey(String metricName) implements ClusterStateKey {
        private static final String PREFIX = "alert-threshold/";

        @Override
        public String asString() {
            return PREFIX + metricName;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static Result<AlertThresholdKey> alertThresholdKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ALERT_THRESHOLD_KEY_FORMAT_ERROR.apply(key).result();
            }

            var metricName = key.substring(PREFIX.length());

            if (metricName.isEmpty()) {
                return ALERT_THRESHOLD_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new AlertThresholdKey(metricName));
        }
    }

    /// Per-subscription registry key, namespaced AND node-scoped:
    /// `topic-sub/{namespace}/{topic}/{version}/{artifact}/{method}/{node}`.
    ///
    /// Carries a full [ResourceAddress] (namespace + topic + version) so pub/sub mirrors the stream
    /// addressing model. Runtime routing still matches on the bare topic name ([ResourceAddress#topic])
    /// — see [TopicSubscriptionRegistry] — so existing un-namespaced topics keep working; the
    /// namespace/version travel as addressing metadata in the key's wire form. `asString`/parse are
    /// symmetric so the `topic-sub` serializer arm round-trips automatically.
    ///
    /// The trailing [NodeId] is the #1448 fix. Without it, N instances of one slice collapse into a
    /// single KV row, and the `Remove` any ONE instance emits on unload deletes the row every OTHER
    /// instance's durable-group declaration and ephemeral route are synthesised from — so descaling
    /// one instance un-declares the group cluster-wide, silently. One row per (subscription, node)
    /// makes an unload remove exactly the unloading node's own record. Readers that want the group
    /// rather than the instances deduplicate — see [TopicGroupDeclarationSource].
    ///
    /// The node component is LAST so the `topic-sub/{namespace}/{topic}/{version}` addressing prefix
    /// stays intact for prefix matching. Parsing splits it off at the final `/`, which requires a node
    /// id to contain no `/` — the same constraint [StorageStatusKey] already relies on.
    record TopicSubscriptionKey(ResourceAddress address, Artifact artifact, MethodName methodName, NodeId nodeId) implements RuntimeKey {
        private static final String PREFIX = "topic-sub/";

        @Override
        public String asString() {
            return PREFIX + address.namespace()
                                   .value()
                 + "/" + address.name()
                                .value()
                 + "/" + address.version()
                                .asString()
                 + "/" + artifact.asString()
                 + "/" + methodName.name()
                 + "/" + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        /// Bare topic name — the runtime routing identity, kept for back-compat with publishers that
        /// route on the un-namespaced name.
        public String topicName() {
            return address.name()
                          .value();
        }

        public static TopicSubscriptionKey topicSubscriptionKey(ResourceAddress address,
                                                                Artifact artifact,
                                                                MethodName methodName,
                                                                NodeId nodeId) {
            return new TopicSubscriptionKey(address, artifact, methodName, nodeId);
        }

        public static Result<TopicSubscriptionKey> topicSubscriptionKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return TOPIC_SUBSCRIPTION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var firstSlash = content.indexOf('/');

            if (firstSlash <= 0) {
                return TOPIC_SUBSCRIPTION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var namespace = content.substring(0, firstSlash);
            var rest = content.substring(firstSlash + 1);
            var secondSlash = rest.indexOf('/');

            if (secondSlash <= 0) {
                return TOPIC_SUBSCRIPTION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var topic = rest.substring(0, secondSlash);
            var rest2 = rest.substring(secondSlash + 1);
            var thirdSlash = rest2.indexOf('/');

            if (thirdSlash <= 0) {
                return TOPIC_SUBSCRIPTION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var version = rest2.substring(0, thirdSlash);
            var rest3 = rest2.substring(thirdSlash + 1);
            var nodeSlash = rest3.lastIndexOf('/');

            if (nodeSlash <= 0) {
                return TOPIC_SUBSCRIPTION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var rest4 = rest3.substring(0, nodeSlash);
            var nodePart = rest3.substring(nodeSlash + 1);
            var lastSlash = rest4.lastIndexOf('/');

            if (lastSlash <= 0) {
                return TOPIC_SUBSCRIPTION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var artifactPart = rest4.substring(0, lastSlash);
            var methodPart = rest4.substring(lastSlash + 1);

            if (methodPart.isEmpty() || nodePart.isEmpty()) {
                return TOPIC_SUBSCRIPTION_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Result.all(ResourceAddress.resourceAddress(namespace, topic, version),
                              Artifact.artifact(artifactPart),
                              MethodName.methodName(methodPart),
                              NodeId.nodeId(nodePart))
                         .map(TopicSubscriptionKey::new);
        }
    }

    /// Per-publisher registry key, namespaced AND node-scoped: `topic-pub/{namespace}/{topic}/{version}/{artifact}/{node}` (#1337).
    ///
    /// The publisher-side twin of [TopicSubscriptionKey]. The node component keeps one row per publishing slice INSTANCE, so an unload
    /// removes only its own row; it is last so the `topic-pub/{namespace}/{topic}/{version}` prefix stays intact.
    record TopicPublisherKey(ResourceAddress address, Artifact artifact, NodeId nodeId) implements RuntimeKey {
        private static final String PREFIX = "topic-pub/";

        @Override
        public String asString() {
            return PREFIX + address.namespace()
                                   .value()
                 + "/" + address.name()
                                .value()
                 + "/" + address.version()
                                .asString()
                 + "/" + artifact.asString()
                 + "/" + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static TopicPublisherKey topicPublisherKey(ResourceAddress address, Artifact artifact, NodeId nodeId) {
            return new TopicPublisherKey(address, artifact, nodeId);
        }
    }

    /// Runtime: republished by slice activation, and its value names the registering node
    /// (`ScheduledTaskValue.registeredBy`). The operator's pause is NOT here — it is cluster state and
    /// lives in [ScheduledTaskPauseKey], so a cold restart keeps it.
    record ScheduledTaskKey(String configSection, Artifact artifact, MethodName methodName) implements RuntimeKey {
        private static final String PREFIX = "scheduled-task/";

        @Override
        public String asString() {
            return PREFIX + configSection + "/" + artifact.asString() + "/" + methodName.name();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ScheduledTaskKey scheduledTaskKey(String configSection,
                                                        Artifact artifact,
                                                        MethodName methodName) {
            return new ScheduledTaskKey(configSection, artifact, methodName);
        }

        public static Result<ScheduledTaskKey> scheduledTaskKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return SCHEDULED_TASK_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var firstSlash = content.indexOf('/');

            if (firstSlash == -1) {
                return SCHEDULED_TASK_KEY_FORMAT_ERROR.apply(key).result();
            }

            var configSection = content.substring(0, firstSlash);
            var rest = content.substring(firstSlash + 1);
            var lastSlash = rest.lastIndexOf('/');

            if (lastSlash == -1) {
                return SCHEDULED_TASK_KEY_FORMAT_ERROR.apply(key).result();
            }

            var artifactPart = rest.substring(0, lastSlash);
            var methodPart = rest.substring(lastSlash + 1);

            if (configSection.isEmpty() || methodPart.isEmpty()) {
                return SCHEDULED_TASK_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Result.all(Artifact.artifact(artifactPart),
                              MethodName.methodName(methodPart))
                         .map((artifact, method) -> new ScheduledTaskKey(configSection, artifact, method));
        }
    }

    /// Cluster state: the operator's intent that a scheduled task NOT fire. Present = paused; resume
    /// removes it. Kept apart from [ScheduledTaskKey], which slice activation rewrites and which names a
    /// node, so the pause survives both a republish and a whole-cluster cold restart. The identity is
    /// the task's `(configSection, artifact, method)`, rendered exactly like [ScheduledTaskKey]'s under
    /// its own prefix.
    record ScheduledTaskPauseKey(String configSection, Artifact artifact, MethodName methodName) implements ClusterStateKey {
        private static final String PREFIX = "scheduled-task-pause/";

        @Override
        public String asString() {
            return PREFIX + configSection + "/" + artifact.asString() + "/" + methodName.name();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ScheduledTaskPauseKey scheduledTaskPauseKey(String configSection,
                                                                  Artifact artifact,
                                                                  MethodName methodName) {
            return new ScheduledTaskPauseKey(configSection, artifact, methodName);
        }

        public static ScheduledTaskPauseKey scheduledTaskPauseKey(ScheduledTaskKey task) {
            return new ScheduledTaskPauseKey(task.configSection(), task.artifact(), task.methodName());
        }

        /// The task this pause applies to.
        public ScheduledTaskKey task() {
            return ScheduledTaskKey.scheduledTaskKey(configSection, artifact, methodName);
        }

        public static Result<ScheduledTaskPauseKey> scheduledTaskPauseKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return SCHEDULED_TASK_PAUSE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return ScheduledTaskKey.scheduledTaskKey(ScheduledTaskKey.PREFIX + key.substring(PREFIX.length()))
                                   .mapError(_ -> SCHEDULED_TASK_PAUSE_KEY_FORMAT_ERROR.apply(key))
                                   .map(ScheduledTaskPauseKey::scheduledTaskPauseKey);
        }
    }

    /// `node` is `Option.none()` for SINGLE-mode tasks (one leader-owned counter, cluster-wide)
    /// and for any ALL-mode row written before #841 — both share the pre-#841 wire shape
    /// byte-for-byte, since [#scheduledTaskStateKey(String,Artifact,MethodName)] never changes.
    /// ALL-mode tasks (#841) are scoped to the executing node via
    /// [#scheduledTaskStateKey(String,Artifact,MethodName,NodeId)] so concurrent executions of the
    /// same task on different nodes never share-and-clobber one counter row. The node segment is a
    /// literal `node/<id>/` marker right after [#PREFIX] — the same disambiguation `ConfigKey`
    /// uses for its own node scope — rather than a trailing segment, because
    /// [#scheduledTaskStateKey(String)] already finds the artifact/method boundary by last-slash
    /// search and a trailing node segment would collide with that search. Consequence: a
    /// pre-upgrade global row (`node` absent) can never parse into the node-scoped shape, so the
    /// new per-node aggregation scan — which filters on `node().isPresent()` — can never misread
    /// it as a node's row.
    record ScheduledTaskStateKey(String configSection, Artifact artifact, MethodName methodName, Option<NodeId> node) implements RuntimeKey, HolderGuarded {
        private static final String PREFIX = "scheduled-task-state/";
        private static final String NODE_PREFIX = PREFIX + "node/";

        @Override
        public String asString() {
            var suffix = configSection + "/" + artifact.asString() + "/" + methodName.name();

            return node.fold(() -> PREFIX + suffix,
                             nodeId -> NODE_PREFIX + nodeId.id() + "/" + suffix);
        }

        @Override
        public String toString() {
            return asString();
        }

        /// The unscoped (SINGLE-mode) row is written by the fire that holds the task's claim, so a write bound to a claim
        /// is admitted only while that claim is the committed one (#1155). A per-node (ALL-mode) row has no claim.
        @Override
        public Option<Object> holderKey() {
            return node.isPresent()
                   ? Option.none()
                   : Option.some(ScheduledTaskClaimKey.scheduledTaskClaimKey(configSection, artifact, methodName));
        }

        public static ScheduledTaskStateKey scheduledTaskStateKey(String configSection,
                                                                  Artifact artifact,
                                                                  MethodName methodName) {
            return new ScheduledTaskStateKey(configSection, artifact, methodName, Option.none());
        }

        public static ScheduledTaskStateKey scheduledTaskStateKey(String configSection,
                                                                  Artifact artifact,
                                                                  MethodName methodName,
                                                                  NodeId node) {
            return new ScheduledTaskStateKey(configSection, artifact, methodName, Option.some(node));
        }

        public static Result<ScheduledTaskStateKey> scheduledTaskStateKey(String key) {
            if (key.startsWith(NODE_PREFIX)) {
                var rest = key.substring(NODE_PREFIX.length());
                var slashIndex = rest.indexOf('/');

                if (slashIndex == -1) {
                    return SCHEDULED_TASK_STATE_KEY_FORMAT_ERROR.apply(key).result();
                }

                var nodeIdPart = rest.substring(0, slashIndex);
                var tail = rest.substring(slashIndex + 1);

                return NodeId.nodeId(nodeIdPart).flatMap(nodeId -> parseSectionArtifactMethod(tail,
                                                                                              key,
                                                                                              Option.some(nodeId)));
            }

            if (!key.startsWith(PREFIX)) {
                return SCHEDULED_TASK_STATE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return parseSectionArtifactMethod(key.substring(PREFIX.length()),
                                              key,
                                              Option.none());
        }

        private static Result<ScheduledTaskStateKey> parseSectionArtifactMethod(String content,
                                                                                String originalKey,
                                                                                Option<NodeId> node) {
            var firstSlash = content.indexOf('/');

            if (firstSlash == -1) {
                return SCHEDULED_TASK_STATE_KEY_FORMAT_ERROR.apply(originalKey).result();
            }

            var configSection = content.substring(0, firstSlash);
            var rest = content.substring(firstSlash + 1);
            var lastSlash = rest.lastIndexOf('/');

            if (lastSlash == -1) {
                return SCHEDULED_TASK_STATE_KEY_FORMAT_ERROR.apply(originalKey).result();
            }

            var artifactPart = rest.substring(0, lastSlash);
            var methodPart = rest.substring(lastSlash + 1);

            if (configSection.isEmpty() || methodPart.isEmpty()) {
                return SCHEDULED_TASK_STATE_KEY_FORMAT_ERROR.apply(originalKey).result();
            }

            return Result.all(Artifact.artifact(artifactPart),
                              MethodName.methodName(methodPart))
                         .map((artifact, method) -> new ScheduledTaskStateKey(configSection, artifact, method, node));
        }
    }

    /// Runtime: the durable in-flight claim of one SINGLE-mode scheduled task (#1155). The leader writes it before a
    /// fire and gives it up when the fire settles, so a leader elected mid-fire finds the previous leader's run and does
    /// not start a second one; its value is [org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskClaimValue].
    /// One row per SINGLE-mode task, never per fire, and it goes with the task. The identity is the task's
    /// `(configSection, artifact, method)`, rendered like [ScheduledTaskKey]'s under its own prefix. There is no
    /// ALL-mode claim: an ALL-mode fire is per node and never contends across nodes.
    record ScheduledTaskClaimKey(String configSection, Artifact artifact, MethodName methodName) implements RuntimeKey {
        private static final String PREFIX = "scheduled-task-claim/";

        @Override
        public String asString() {
            return PREFIX + configSection + "/" + artifact.asString() + "/" + methodName.name();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ScheduledTaskClaimKey scheduledTaskClaimKey(String configSection,
                                                                  Artifact artifact,
                                                                  MethodName methodName) {
            return new ScheduledTaskClaimKey(configSection, artifact, methodName);
        }

        public static ScheduledTaskClaimKey scheduledTaskClaimKey(ScheduledTaskKey task) {
            return new ScheduledTaskClaimKey(task.configSection(), task.artifact(), task.methodName());
        }

        /// The task this claim guards.
        public ScheduledTaskKey task() {
            return ScheduledTaskKey.scheduledTaskKey(configSection, artifact, methodName);
        }

        public static Result<ScheduledTaskClaimKey> scheduledTaskClaimKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return SCHEDULED_TASK_CLAIM_KEY_FORMAT_ERROR.apply(key).result();
            }

            return ScheduledTaskKey.scheduledTaskKey(ScheduledTaskKey.PREFIX + key.substring(PREFIX.length()))
                                   .mapError(_ -> SCHEDULED_TASK_CLAIM_KEY_FORMAT_ERROR.apply(key))
                                   .map(ScheduledTaskClaimKey::scheduledTaskClaimKey);
        }
    }

    /// #3413: the key of the ONE drain ledger of the cluster (the per-target `DrainCommandKey`, tag 2962, is retired). Runtime state: the
    /// ledger names nodes of the running cluster, so it is neither backed up nor replicated to workers. A [LeaderAuthorizedKey]: while no
    /// ledger exists, a bare `Put` of a value that does not carry the value marker is dropped, so only a leader transaction creates it.
    record DrainLedgerKey() implements RuntimeKey, LeaderAuthorizedKey {
        public static final DrainLedgerKey INSTANCE = new DrainLedgerKey();
        private static final String KEY = "drain-ledger/current";

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return KEY;
        }

        public static Result<DrainLedgerKey> drainLedgerKey(String key) {
            return KEY.equals(key)
                   ? success(INSTANCE)
                   : DRAIN_LEDGER_KEY_FORMAT_ERROR.apply(key).result();
        }
    }

    /// #4226 I-EPOCH: the key of the ONE admission epoch high-water of the cluster. Runtime state, as every key that holds an incarnation pair: a
    /// cold restore drops it together with every record and persisted pair, so restarted epochs collide with no surviving fact; read only by the
    /// cluster FSM and not replicated to workers. A [LeaderAuthorizedKey]: only the admission's leader transaction writes it.
    record AdmissionEpochKey() implements RuntimeKey, LeaderAuthorizedKey {
        public static final AdmissionEpochKey INSTANCE = new AdmissionEpochKey();
        private static final String KEY = "admission-epoch/high-water";

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return KEY;
        }

        public static Result<AdmissionEpochKey> admissionEpochKey(String key) {
            return KEY.equals(key)
                   ? success(INSTANCE)
                   : ADMISSION_EPOCH_KEY_FORMAT_ERROR.apply(key).result();
        }
    }

    /// #2981: the key of the ONE committed fact "a remote backup is configured" of the cluster, whose value is [AetherValue.BackupRemoteValue].
    /// Runtime state: a cold start writes it again from the configuration, so it is not backed up and a write of it does not make a backup due.
    /// Replicated to workers. A
    /// [LeaderAuthorizedKey]: only a leader transaction writes it. A [ValueTypedKey]: it holds nothing but its own value type.
    record BackupRemoteKey() implements RuntimeKey, LeaderAuthorizedKey, ValueTypedKey {
        public static final BackupRemoteKey INSTANCE = new BackupRemoteKey();
        private static final String KEY = "backup-remote/current";

        @Override
        public Class<?> valueType() {
            return AetherValue.BackupRemoteValue.class;
        }

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return KEY;
        }

        public static Result<BackupRemoteKey> backupRemoteKey(String key) {
            return KEY.equals(key)
                   ? success(INSTANCE)
                   : BACKUP_REMOTE_KEY_FORMAT_ERROR.apply(key).result();
        }
    }

    record ConfigKey(String key, Option<NodeId> nodeScope) implements ClusterStateKey {
        private static final String CLUSTER_PREFIX = "config/";
        /// A node-scoped override lives under its own top-level prefix, never under [#CLUSTER_PREFIX]:
        /// the two prefixes differ at their first segment, so no cluster-wide key — whatever it
        /// contains, `node/...` included — can render to or parse as a node-scoped one.
        private static final String NODE_PREFIX = "config-node/";

        @Override
        public String asString() {
            return nodeScope.fold(() -> CLUSTER_PREFIX + key,
                                  nodeId -> NODE_PREFIX + nodeId.id() + "/" + key);
        }

        /// The printed form ([PrintedKey]), for logs and messages. [#asString] is the stored one.
        @Override
        public String toString() {
            return PrintedKey.printedKey(asString());
        }

        public boolean isClusterWide() {
            return nodeScope.isEmpty();
        }

        /// Only cluster-wide entries are cluster state. A node-scoped override names a node of the
        /// cluster that wrote it, and means nothing to the cluster a backup is restored into.
        @Override
        public boolean isBackedUp() {
            return isClusterWide();
        }

        public static ConfigKey forKey(String key) {
            return new ConfigKey(key, none());
        }

        public static ConfigKey forKey(String key, NodeId nodeId) {
            return new ConfigKey(key, some(nodeId));
        }

        public static Result<ConfigKey> configKey(String raw) {
            if (raw.startsWith(NODE_PREFIX)) {
                var content = raw.substring(NODE_PREFIX.length());
                var slashIndex = content.indexOf('/');

                if (slashIndex == -1 || slashIndex == 0 || slashIndex == content.length() - 1) {
                    return CONFIG_KEY_FORMAT_ERROR.apply(PrintedKey.printedKey(raw)).result();
                }

                var nodeIdPart = content.substring(0, slashIndex);
                var keyPart = content.substring(slashIndex + 1);

                return NodeId.nodeId(nodeIdPart).map(nodeId -> new ConfigKey(keyPart, some(nodeId)));
            }

            if (raw.startsWith(CLUSTER_PREFIX)) {
                var keyPart = raw.substring(CLUSTER_PREFIX.length());

                if (keyPart.isEmpty()) {
                    return CONFIG_KEY_FORMAT_ERROR.apply(PrintedKey.printedKey(raw)).result();
                }

                return success(new ConfigKey(keyPart, none()));
            }

            return CONFIG_KEY_FORMAT_ERROR.apply(PrintedKey.printedKey(raw)).result();
        }
    }

    record ActivationDirectiveKey(NodeId nodeId) implements RuntimeKey {
        private static final String PREFIX = "activation/";

        @Override
        public String asString() {
            return PREFIX + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ActivationDirectiveKey activationDirectiveKey(NodeId nodeId) {
            return new ActivationDirectiveKey(nodeId);
        }

        public static Result<ActivationDirectiveKey> activationDirectiveKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ACTIVATION_DIRECTIVE_KEY_FORMAT_ERROR.apply(key).result();
            }

            var nodeIdPart = key.substring(PREFIX.length());

            if (nodeIdPart.isEmpty()) {
                return ACTIVATION_DIRECTIVE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return NodeId.nodeId(nodeIdPart).map(ActivationDirectiveKey::new);
        }
    }

    record SchemaVersionKey(String datasourceName) implements ClusterStateKey {
        private static final String PREFIX = "schema-version/";

        @Override
        public String asString() {
            return PREFIX + datasourceName;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static SchemaVersionKey schemaVersionKey(String datasourceName) {
            return new SchemaVersionKey(datasourceName);
        }

        public static Result<SchemaVersionKey> schemaVersionKey(String key, boolean isKey) {
            if (!key.startsWith(PREFIX)) {
                return SCHEMA_VERSION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var name = key.substring(PREFIX.length());

            if (name.isEmpty()) {
                return SCHEMA_VERSION_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new SchemaVersionKey(name));
        }
    }

    record SchemaMigrationLockKey(String datasourceName) implements RuntimeKey {
        private static final String PREFIX = "schema-lock/";

        @Override
        public String asString() {
            return PREFIX + datasourceName;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static SchemaMigrationLockKey schemaMigrationLockKey(String datasourceName) {
            return new SchemaMigrationLockKey(datasourceName);
        }

        public static Result<SchemaMigrationLockKey> schemaMigrationLockKey(String key, boolean isKey) {
            if (!key.startsWith(PREFIX)) {
                return SCHEMA_MIGRATION_LOCK_KEY_FORMAT_ERROR.apply(key).result();
            }

            var name = key.substring(PREFIX.length());

            if (name.isEmpty()) {
                return SCHEMA_MIGRATION_LOCK_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new SchemaMigrationLockKey(name));
        }
    }

    /// Runtime: gossip keys are regenerated after a restore rather than carried in a backup.
    record GossipKeyRotationKey() implements RuntimeKey {
        private static final String KEY = "gossip-key-rotation";

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static GossipKeyRotationKey gossipKeyRotationKey() {
            return new GossipKeyRotationKey();
        }

        public static Result<GossipKeyRotationKey> gossipKeyRotationKey(String key) {
            if (!KEY.equals(key)) {
                return GOSSIP_KEY_ROTATION_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new GossipKeyRotationKey());
        }
    }

    record GovernorAnnouncementKey(String communityId) implements RuntimeKey {
        private static final String PREFIX = "governor-announcement/";

        @Override
        public String asString() {
            return PREFIX + communityId;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static GovernorAnnouncementKey forCommunity(String communityId) {
            return new GovernorAnnouncementKey(communityId);
        }

        public static Result<GovernorAnnouncementKey> governorAnnouncementKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return GOVERNOR_ANNOUNCEMENT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var communityId = key.substring(PREFIX.length());

            if (communityId.isEmpty()) {
                return GOVERNOR_ANNOUNCEMENT_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new GovernorAnnouncementKey(communityId));
        }
    }

    /// Desired-state community identity (worker-membership-spec §2, D1): a leader-minted, stable,
    /// committed KV fact keyed on the immutable `communityId`. Mirrors [GovernorAnnouncementKey]
    /// (the governor-owned *observed* statement for the same community) at the key level.
    record CapacityLedgerKey() implements RuntimeKey {
        public static final CapacityLedgerKey INSTANCE = new CapacityLedgerKey();

        @Override
        public String asString() {
            return "capacity-ledger/current";
        }
    }

    record CapacityReservationKey(NodeId nodeId) implements RuntimeKey {
        @Override
        public String asString() {
            return "capacity-reservation/" + nodeId.id();
        }
    }

    /// #2062: the admission marker of a node's EXTERNAL capacity reservation (see `AetherValue.CapacityAdmissionValue`). Runtime state.
    record CapacityAdmissionKey(NodeId nodeId) implements RuntimeKey {
        @Override
        public String asString() {
            return "capacity-admission/" + nodeId.id();
        }
    }

    /// #1543: the pairing of a node being replaced (`original`) with the fresh-id node replacing it. Runtime
    /// state: an in-flight replacement names nodes a restored cluster no longer has.
    record NodeReplacementKey(NodeId original) implements RuntimeKey {
        @Override
        public String asString() {
            return "node-replacement/" + original.id();
        }
    }

    /// #2062: a retired node whose instance the CTM could not confirm terminated at the provider. Runtime state: it names nodes a restored cluster
    /// no longer has. Written by the active topology manager when it marks the node and removed when the termination is confirmed, so a new leader
    /// inherits every open "unconfirmed" and can close it.
    record UnconfirmedTerminationKey(NodeId nodeId) implements RuntimeKey {
        @Override
        public String asString() {
            return "unconfirmed-termination/" + nodeId.id();
        }
    }

    /// #2834: one open warning of a leader-local family of the cluster FSM (D.6), by its opener code and subject. Written by the leader in
    /// the drain that raised the opener and removed in the drain that raised its recovery, so a new leader inherits the exact open set and
    /// closes what no longer holds. Runtime state: its subjects name nodes and artifacts a restored cluster no longer has.
    record FsmWarningKey(String code, String subject) implements RuntimeKey {
        @Override
        public String asString() {
            return "fsm-warning/" + code + "/" + subject;
        }

        public static FsmWarningKey fsmWarningKey(String code, String subject) {
            return new FsmWarningKey(code, subject);
        }
    }

    /// #1543 part F: the one rolling-upgrade run of the cluster. Runtime state: a run names nodes a restored cluster no longer has.
    record UpgradeRunKey() implements RuntimeKey {
        public static final UpgradeRunKey INSTANCE = new UpgradeRunKey();

        @Override
        public String asString() {
            return "upgrade-run/current";
        }
    }

    /// rc6 §4.2: one admitted workflow, by its id (`wf-…`). Runtime state: a workflow names nodes and operations a restored
    /// cluster no longer has.
    record WorkflowRunKey(String id) implements RuntimeKey {
        @Override
        public String asString() {
            return "workflow-run/" + id;
        }
    }

    /// rc6 §4.3: the claim of one conflict key (node incarnation, slice artifact, community, source binding, provider operation)
    /// by the one admitted workflow holding it. Created with the run in the admission transaction, deleted in the transaction that
    /// commits the run's terminal state. Runtime state, like the run it belongs to.
    record WorkflowClaimKey(String conflictKey) implements RuntimeKey {
        @Override
        public String asString() {
            return "workflow-claim/" + conflictKey;
        }
    }

    record CommunityPlacementAvailabilityKey(String communityId, String source, Option<String> zone) implements RuntimeKey {
        @Override
        public String asString() {
            return "community-placement-availability/" + communityId + "/" + source + "/" + zone.or("");
        }
    }

    record CommunityPlacementOperationKey(String communityId) implements RuntimeKey {
        @Override
        public String asString() {
            return "community-placement-operation/" + communityId;
        }
    }

    record NodePlacementKey(NodeId nodeId) implements RuntimeKey {
        @Override
        public String asString() {
            return "node-placement/" + nodeId.id();
        }
    }

    record CommunityKey(String communityId) implements ClusterStateKey {
        private static final String PREFIX = "community/";

        @Override
        public String asString() {
            return PREFIX + communityId;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static CommunityKey communityKey(String communityId) {
            return new CommunityKey(communityId);
        }

        public static Result<CommunityKey> parseCommunityKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return COMMUNITY_KEY_FORMAT_ERROR.apply(key).result();
            }

            var communityId = key.substring(PREFIX.length());

            if (communityId.isEmpty()) {
                return COMMUNITY_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new CommunityKey(communityId));
        }
    }

    record NodeArtifactKey(NodeId nodeId, Artifact artifact) implements RuntimeKey {
        private static final String PREFIX = "node-artifact/";

        public boolean isForNode(NodeId nodeId) {
            return this.nodeId.equals(nodeId);
        }

        @Override
        public String asString() {
            return PREFIX + nodeId.id() + "/" + artifact.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static NodeArtifactKey nodeArtifactKey(NodeId nodeId, Artifact artifact) {
            return new NodeArtifactKey(nodeId, artifact);
        }

        public static Result<NodeArtifactKey> nodeArtifactKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return NODE_ARTIFACT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.indexOf('/');

            if (slashIndex == -1 || slashIndex == 0 || slashIndex == content.length() - 1) {
                return NODE_ARTIFACT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var nodeIdPart = content.substring(0, slashIndex);
            var artifactPart = content.substring(slashIndex + 1);

            return Result.all(NodeId.nodeId(nodeIdPart),
                              Artifact.artifact(artifactPart))
                         .map((nid, art) -> new NodeArtifactKey(nid, art));
        }
    }

    record NodeRoutesKey(NodeId nodeId, Artifact artifact) implements RuntimeKey {
        private static final String PREFIX = "node-routes/";

        public boolean isForNode(NodeId nodeId) {
            return this.nodeId.equals(nodeId);
        }

        @Override
        public String asString() {
            return PREFIX + nodeId.id() + "/" + artifact.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static NodeRoutesKey nodeRoutesKey(NodeId nodeId, Artifact artifact) {
            return new NodeRoutesKey(nodeId, artifact);
        }

        public static Result<NodeRoutesKey> nodeRoutesKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return NODE_ROUTES_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.indexOf('/');

            if (slashIndex == -1 || slashIndex == 0 || slashIndex == content.length() - 1) {
                return NODE_ROUTES_KEY_FORMAT_ERROR.apply(key).result();
            }

            var nodeIdPart = content.substring(0, slashIndex);
            var artifactPart = content.substring(slashIndex + 1);

            return Result.all(NodeId.nodeId(nodeIdPart),
                              Artifact.artifact(artifactPart))
                         .map((nid, art) -> new NodeRoutesKey(nid, art));
        }
    }

    /// The leader's goal for one (node, artifact) pair of the deployment state machine rewrite (spec R-1.6.1). The
    /// leader is its only writer, inside a `LeaderTransaction`; the node's observation lives under
    /// [SliceObservedKey], so each key has one writer for a node's lifetime.
    record SliceDesiredKey(NodeId nodeId, Artifact artifact) implements RuntimeKey {
        private static final String PREFIX = "slice-desired/";

        @Override
        public String asString() {
            return PREFIX + nodeId.id() + "/" + artifact.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static SliceDesiredKey sliceDesiredKey(NodeId nodeId, Artifact artifact) {
            return new SliceDesiredKey(nodeId, artifact);
        }

        public static Result<SliceDesiredKey> sliceDesiredKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return SLICE_DESIRED_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.indexOf('/');

            if (slashIndex == -1 || slashIndex == 0 || slashIndex == content.length() - 1) {
                return SLICE_DESIRED_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Result.all(NodeId.nodeId(content.substring(0, slashIndex)),
                              Artifact.artifact(content.substring(slashIndex + 1)))
                         .map(SliceDesiredKey::new);
        }
    }

    /// What one node observed for one (node, artifact) pair (spec R-1.6.2). While the owning node lives it is the
    /// only writer; the leader only Removes, and only after a recorded departure.
    record SliceObservedKey(NodeId nodeId, Artifact artifact) implements RuntimeKey, HolderGuarded {
        private static final String PREFIX = "slice-observed/";

        @Override
        public String asString() {
            return PREFIX + nodeId.id() + "/" + artifact.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        /// Membership Wave 1 (lane L2): a write bound to a holder is admitted only while that holder owns the node's record. INERT until
        /// L10: [AetherValue.SliceObservedValue] is not a `HolderBound`, so no write is gated.
        @Override
        public Option<Object> holderKey() {
            return Option.some(NodeRecordKey.nodeRecordKey(nodeId));
        }

        public static SliceObservedKey sliceObservedKey(NodeId nodeId, Artifact artifact) {
            return new SliceObservedKey(nodeId, artifact);
        }

        public static Result<SliceObservedKey> sliceObservedKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return SLICE_OBSERVED_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.indexOf('/');

            if (slashIndex == -1 || slashIndex == 0 || slashIndex == content.length() - 1) {
                return SLICE_OBSERVED_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Result.all(NodeId.nodeId(content.substring(0, slashIndex)),
                              Artifact.artifact(content.substring(slashIndex + 1)))
                         .map(SliceObservedKey::new);
        }
    }

    /// The open apply of one application (a blueprint without its version) and what a rollback restores (spec R-4.1.1). One key per application,
    /// so two publishes of any of its versions write the same row (#4534). Written by the blueprint publish batch, never by the deployment
    /// state machine.
    record DeploymentApplyKey(ArtifactBase application) implements RuntimeKey {
        private static final String PREFIX = "deployment-apply/";

        @Override
        public String asString() {
            return PREFIX + application.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static DeploymentApplyKey deploymentApplyKey(ArtifactBase application) {
            return new DeploymentApplyKey(application);
        }

        /// The key of the application `blueprintId` is a version of.
        public static DeploymentApplyKey deploymentApplyKey(BlueprintId blueprintId) {
            return deploymentApplyKey(blueprintId.base());
        }

        public static Result<DeploymentApplyKey> deploymentApplyKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return DEPLOYMENT_APPLY_KEY_FORMAT_ERROR.apply(key).result();
            }

            return ArtifactBase.artifactBase(key.substring(PREFIX.length())).map(DeploymentApplyKey::new);
        }
    }

    /// The durable failure judgment of one artifact: permanent failure, retry count and the nodes that did not answer
    /// (spec R-4.2.1).
    record ArtifactJudgmentKey(Artifact artifact) implements RuntimeKey {
        private static final String PREFIX = "artifact-judgment/";

        @Override
        public String asString() {
            return PREFIX + artifact.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ArtifactJudgmentKey artifactJudgmentKey(Artifact artifact) {
            return new ArtifactJudgmentKey(artifact);
        }

        public static Result<ArtifactJudgmentKey> artifactJudgmentKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ARTIFACT_JUDGMENT_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Artifact.artifact(key.substring(PREFIX.length())).map(ArtifactJudgmentKey::new);
        }
    }

    /// The declared state of one HTTP route of one artifact (#3389): the leader writes it from the blueprint's declared
    /// routes, so a request for a route no node has published yet can be told "declared, loading" from "never declared".
    /// A [RuntimeKey]: the table is derived from the blueprint, which a backup restores, so a restored cluster re-declares it
    /// instead of replaying a stale state.
    ///
    /// Key text: `declared-route/<artifact>/<METHOD>/<pathTemplate>`. The artifact and the method hold no `/`, so the path
    /// template is exactly the rest of the text and may carry any character, `/` and `{id}` included: parsing is the
    /// factory over the three split parts, so the text round-trips exactly or the factory refuses the input.
    record DeclaredRouteKey(Artifact artifact, String httpMethod, String pathTemplate) implements RuntimeKey {
        private static final String PREFIX = "declared-route/";
        private static final Pattern HTTP_METHOD = Pattern.compile("[A-Za-z]+");

        @Override
        public String asString() {
            return PREFIX + artifact.asString() + "/" + httpMethod + "/" + pathTemplate;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static Result<DeclaredRouteKey> declaredRouteKey(Artifact artifact,
                                                                String httpMethod,
                                                                String pathTemplate) {
            return Result.all(checkedMethod(httpMethod), checkedTemplate(pathTemplate)).map((method, path) -> new DeclaredRouteKey(artifact,
                                                                                                                                   method,
                                                                                                                                   path));
        }

        /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
        public DeclaredRouteKey {
            httpMethod = checkedMethod(httpMethod).fold(AetherKey::refuse, value -> value);
            pathTemplate = checkedTemplate(pathTemplate).fold(AetherKey::refuse, value -> value);
        }

        private static Result<String> checkedMethod(String httpMethod) {
            return Verify.ensure(httpMethod, HTTP_METHOD.asMatchPredicate(), DECLARED_ROUTE_KEY_FORMAT_ERROR);
        }

        private static Result<String> checkedTemplate(String pathTemplate) {
            return Verify.ensure(pathTemplate, Verify.Is::notBlank, DECLARED_ROUTE_KEY_FORMAT_ERROR);
        }

        public static Result<DeclaredRouteKey> declaredRouteKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return DECLARED_ROUTE_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var artifactEnd = content.indexOf('/');
            var methodEnd = artifactEnd == -1
                            ? -1
                            : content.indexOf('/', artifactEnd + 1);

            if (artifactEnd < 1 || methodEnd == -1) {
                return DECLARED_ROUTE_KEY_FORMAT_ERROR.apply(key).result();
            }

            var method = content.substring(artifactEnd + 1, methodEnd);
            var path = content.substring(methodEnd + 1);

            return Artifact.artifact(content.substring(0, artifactEnd)).flatMap(artifact -> declaredRouteKey(artifact,
                                                                                                             method,
                                                                                                             path));
        }
    }

    /// The fenced departure record of one node id: DEPARTED or ADMITTED, with the epoch and process it names
    /// (spec R-4.3.0).
    record NodeDepartureKey(NodeId nodeId) implements RuntimeKey {
        private static final String PREFIX = "node-departure/";

        @Override
        public String asString() {
            return PREFIX + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static NodeDepartureKey nodeDepartureKey(NodeId nodeId) {
            return new NodeDepartureKey(nodeId);
        }

        public static Result<NodeDepartureKey> nodeDepartureKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return NODE_DEPARTURE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return NodeId.nodeId(key.substring(PREFIX.length())).map(NodeDepartureKey::new);
        }
    }

    /// The directive receipt of one node id (#3828): the committed fact that the cluster FSM issued an activation directive to that node id, kept
    /// after the directive itself is gone. A [RuntimeKey], read only by the cluster FSM and not replicated to workers. The applier admits a put of
    /// it only beside a present put of the directive of the same node (its [RetiredWithUnit#issueMate], the issue), and its removal only together
    /// with its unit mates, the departure record and the directive of the same node ([RetiredWithUnit]; the retirement's owner is `RetirementUnit`).
    record DirectiveReceiptKey(NodeId nodeId) implements RuntimeKey, RetiredWithUnit {
        private static final String PREFIX = "directive-receipt/";

        @Override
        public List<AetherKey> unitMates() {
            return List.of(new NodeDepartureKey(nodeId), new ActivationDirectiveKey(nodeId));
        }

        @Override
        public Option<AetherKey> issueMate() {
            return Option.some(new ActivationDirectiveKey(nodeId));
        }

        @Override
        public String asString() {
            return PREFIX + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static DirectiveReceiptKey directiveReceiptKey(NodeId nodeId) {
            return new DirectiveReceiptKey(nodeId);
        }

        public static Result<DirectiveReceiptKey> directiveReceiptKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return DIRECTIVE_RECEIPT_KEY_FORMAT_ERROR.apply(key).result();
            }

            return NodeId.nodeId(key.substring(PREFIX.length())).map(DirectiveReceiptKey::new);
        }
    }

    /// The lifecycle record of one node id (O3, owner ruling c37a7c11e2): its identity facet (the admitted process) and its capacity facet (the
    /// reservation) under one key, never deleted. A [RuntimeKey], classified as [CapacityReservationKey] is, which this record replaces at the O3-4 flip;
    /// the identity LEDGER on each core's disk, not the KV, is what survives the loss of every holder.
    record NodeIdentityKey(NodeId nodeId) implements RuntimeKey {
        private static final String PREFIX = "node-identity/";

        @Override
        public String asString() {
            return PREFIX + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static NodeIdentityKey nodeIdentityKey(NodeId nodeId) {
            return new NodeIdentityKey(nodeId);
        }

        public static Result<NodeIdentityKey> nodeIdentityKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return NODE_IDENTITY_KEY_FORMAT_ERROR.apply(key).result();
            }

            return NodeId.nodeId(key.substring(PREFIX.length())).map(NodeIdentityKey::new);
        }
    }

    Fn1<Cause, String> SLICE_DESIRED_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid slice-desired key format: %s");

    Fn1<Cause, String> SLICE_OBSERVED_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid slice-observed key format: %s");

    Fn1<Cause, String> DEPLOYMENT_APPLY_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid deployment-apply key format: %s");

    Fn1<Cause, String> ARTIFACT_JUDGMENT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid artifact-judgment key format: %s");

    Fn1<Cause, String> DECLARED_ROUTE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid declared-route key format: %s");

    Fn1<Cause, String> NODE_DEPARTURE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid node-departure key format: %s");

    Fn1<Cause, String> DIRECTIVE_RECEIPT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid directive-receipt key format: %s");

    Fn1<Cause, String> NODE_IDENTITY_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid node-identity key format: %s");

    Fn1<Cause, String> NODE_ARTIFACT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid node-artifact key format: %s");

    Fn1<Cause, String> NODE_ROUTES_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid node-routes key format: %s");

    Fn1<Cause, String> GOVERNOR_ANNOUNCEMENT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid governor-announcement key format: %s");

    Fn1<Cause, String> COMMUNITY_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid community key format: %s");

    Fn1<Cause, String> GOSSIP_KEY_ROTATION_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid gossip-key-rotation key format: %s");

    Fn1<Cause, String> SCHEDULED_TASK_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid scheduled-task key format: %s");

    Fn1<Cause, String> SCHEDULED_TASK_PAUSE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid scheduled-task-pause key format: %s");

    Fn1<Cause, String> SCHEDULED_TASK_STATE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid scheduled-task-state key format: %s");

    Fn1<Cause, String> SCHEDULED_TASK_CLAIM_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid scheduled-task-claim key format: %s");

    Fn1<Cause, String> TOPIC_SUBSCRIPTION_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid topic-sub key format: %s");

    Fn1<Cause, String> SLICE_TARGET_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid slice-target key format: %s");

    Fn1<Cause, String> ARTIFACT_CONTENT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid artifact-content key format: %s");

    Fn1<Cause, String> ARTIFACT_POINTER_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid artifact-pointer key format: %s");

    Fn1<Cause, String> GLOBAL_GC_SWEEP_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid global-gc-sweep key format: %s");

    Fn1<Cause, String> GLOBAL_DELETE_LOG_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid global-delete-log key format: %s");

    Fn1<Cause, String> ENCRYPTION_MARKER_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid encryption-marker key format: %s");

    Fn1<Cause, String> ENCRYPTION_MARKER_COVERED_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid encryption-marker-covered key format: %s");

    Fn1<Cause, String> ARTIFACT_VERSIONS_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid artifact-versions key format: %s");

    Fn1<Cause, String> APP_BLUEPRINT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid app-blueprint key format: %s");

    Fn1<Cause, String> DEPLOYMENT_OUTCOME_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid deployment-outcome key format: %s");

    Fn1<Cause, String> SLICE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid slice key format: %s");
    Fn1<Cause, String> ENDPOINT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid endpoint key format: %s");

    Fn1<Cause, String> VERSION_ROUTING_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid version-routing key format: %s");

    Fn1<Cause, String> DEPLOYMENT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid deployment key format: %s");

    Fn1<Cause, String> PREVIOUS_VERSION_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid previous-version key format: %s");

    Fn1<Cause, String> HTTP_NODE_ROUTE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid http-node-routes key format: %s");

    Fn1<Cause, String> ALERT_THRESHOLD_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid alert-threshold key format: %s");

    Fn1<Cause, String> LOG_LEVEL_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid log-level key format: %s");

    Fn1<Cause, String> OBSERVABILITY_CONFIG_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid obs-config key format: %s");

    Fn1<Cause, String> CONFIG_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid config key format: %s");
    Fn1<Cause, String> DRAIN_LEDGER_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid drain-ledger key format: %s");

    Fn1<Cause, String> ADMISSION_EPOCH_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid admission-epoch key format: %s");

    Fn1<Cause, String> BACKUP_REMOTE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid backup-remote key format: %s");

    Fn1<Cause, String> ACTIVATION_DIRECTIVE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid activation key format: %s");

    Fn1<Cause, String> SCHEMA_VERSION_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid schema-version key format: %s");

    Fn1<Cause, String> SCHEMA_MIGRATION_LOCK_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid schema-lock key format: %s");

    Fn1<Cause, String> CLUSTER_CONFIG_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid cluster-config key format: %s");

    Fn1<Cause, String> ENTITY_KEYSPACE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid entity-keyspace key format: %s");

    Fn1<Cause, String> ENTITY_CHECKPOINT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid entity-checkpoint key format: %s");

    Fn1<Cause, String> STORAGE_STATUS_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid storage-status key format: %s");

    Fn1<Cause, String> CONSUMER_ASSIGNMENT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid consumer-assign key format: %s");

    Fn1<Cause, String> STREAM_CURSOR_CHECKPOINT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid stream-cursor key format: %s");

    Fn1<Cause, String> STREAM_REGISTRATION_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid stream-reg key format: %s");

    /// The committed assignee of one consumer group's partition (#1271) — the authority a
    /// [StreamCursorCheckpointKey] write is guarded by. Replaces the never-used per-stream
    /// `StreamPartitionAssignmentKey`, which had no epoch and no reader.
    record ConsumerAssignmentKey(String streamName, int partitionIndex, String consumerGroup) implements RuntimeKey {
        private static final String PREFIX = "consumer-assign/";

        @Override
        public String asString() {
            return PREFIX + streamName + "/" + partitionIndex + "/" + consumerGroup;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ConsumerAssignmentKey consumerAssignmentKey(String streamName,
                                                                  int partitionIndex,
                                                                  String consumerGroup) {
            return new ConsumerAssignmentKey(streamName, partitionIndex, consumerGroup);
        }

        public static Result<ConsumerAssignmentKey> consumerAssignmentKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return CONSUMER_ASSIGNMENT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var parts = key.substring(PREFIX.length()).split("/");

            if (parts.length != 3) {
                return CONSUMER_ASSIGNMENT_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Number.parseInt(parts[1]).map(partition -> new ConsumerAssignmentKey(parts[0], partition, parts[2]));
        }
    }

    /// Consensus-visible consumer cursor (#488), GUARDED by the group-partition's committed
    /// [ConsumerAssignmentKey] (#1271): the applier admits a checkpoint only from the committed assignee.
    record StreamCursorCheckpointKey(String streamName, int partitionIndex, String consumerGroup) implements RuntimeKey, AssignmentGuarded {
        private static final String PREFIX = "stream-cursor/";

        @Override
        public Object guardKey() {
            return ConsumerAssignmentKey.consumerAssignmentKey(streamName, partitionIndex, consumerGroup);
        }

        @Override
        public String asString() {
            return PREFIX + streamName + "/" + partitionIndex + "/" + consumerGroup;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static StreamCursorCheckpointKey streamCursorCheckpointKey(String streamName,
                                                                          int partitionIndex,
                                                                          String consumerGroup) {
            return new StreamCursorCheckpointKey(streamName, partitionIndex, consumerGroup);
        }

        public static Result<StreamCursorCheckpointKey> streamCursorCheckpointKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return STREAM_CURSOR_CHECKPOINT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var parts = content.split("/");

            if (parts.length != 3) {
                return STREAM_CURSOR_CHECKPOINT_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Number.parseInt(parts[1]).map(partition -> new StreamCursorCheckpointKey(parts[0],
                                                                                            partition,
                                                                                            parts[2]));
        }
    }

    record StreamRegistrationKey(String streamName, String configSection, Artifact artifact, MethodName methodName) implements RuntimeKey {
        private static final String PREFIX = "stream-reg/";

        @Override
        public String asString() {
            return PREFIX + streamName + "/" + configSection + "/" + artifact.asString() + "/" + methodName.name();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static StreamRegistrationKey streamRegistrationKey(String streamName,
                                                                  String configSection,
                                                                  Artifact artifact,
                                                                  MethodName methodName) {
            return new StreamRegistrationKey(streamName, configSection, artifact, methodName);
        }

        public static Result<StreamRegistrationKey> streamRegistrationKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return STREAM_REGISTRATION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var firstSlash = content.indexOf('/');

            if (firstSlash == -1) {
                return STREAM_REGISTRATION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var streamName = content.substring(0, firstSlash);
            var rest = content.substring(firstSlash + 1);
            var secondSlash = rest.indexOf('/');

            if (secondSlash == -1) {
                return STREAM_REGISTRATION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var configSection = rest.substring(0, secondSlash);
            var rest2 = rest.substring(secondSlash + 1);
            var lastSlash = rest2.lastIndexOf('/');

            if (lastSlash == -1) {
                return STREAM_REGISTRATION_KEY_FORMAT_ERROR.apply(key).result();
            }

            var artifactPart = rest2.substring(0, lastSlash);
            var methodPart = rest2.substring(lastSlash + 1);

            if (streamName.isEmpty() || configSection.isEmpty() || methodPart.isEmpty()) {
                return STREAM_REGISTRATION_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Result.all(Artifact.artifact(artifactPart),
                              MethodName.methodName(methodPart))
                         .map((artifact, method) -> new StreamRegistrationKey(streamName,
                                                                              configSection,
                                                                              artifact,
                                                                              method));
        }
    }

    /// PER-NODE declaration that a durable-entity keyspace is live ON `node` (#345 I1, narrow C). It
    /// exists for two reasons: the per-`(keyspace, partition)` ownership records that fence entity writes
    /// are minted by a LEADER-ONLY reconcile pass, and the leader has no other way to learn that a
    /// keyspace exists — `DurableEntityConfig` is per-slice and node-local; and the leader must mint
    /// owners ONLY over the nodes that actually host the keyspace's declaring slice, which it can only
    /// know from the set of committed per-node records. A keyspace-wide record (the original shape of this
    /// key) could not carry the hosting set: with `instances` below the cluster size the leader minted
    /// owners over ALL nodes, and every partition owned by a non-hosting node refused every write.
    ///
    /// Each hosting node writes ITS OWN `(keyspace, node)` record, so the put stays idempotent with no
    /// read-modify-write race, and the node's level-triggered reconcile can make "my committed records"
    /// equal "my locally-provisioned keyspaces" in both directions — asserting on provision, pruning on
    /// unload or on a restart that no longer hosts the slice.
    ///
    /// `keyspace` is the RAW name from `resources.toml`; the `entity:` ownership-arc prefix is applied by
    /// `EntityPartitionArc`, not stored here, so this key stays a statement about the DECLARATION and the
    /// arc naming has exactly one owner. `keyspace` never contains `/` — ENFORCED at the one entry point
    /// every keyspace passes through, `DurableEntityConfig.durableEntityConfig` (a `/` is refused at bind
    /// time with `InvalidKeyspace`) — and [#fromIdentity] relies on that to split the identity at the
    /// FIRST separator.
    ///
    /// The REGISTRATION is deliberately not a stream record, even though the keyspace's LOG has been a
    /// real stream (`entity:<keyspace>`, created by `StreamEntityLogSubstrate.ensureLog`) since #345 I3:
    /// a keyspace must be declared and owned before — and independently of — its log's replica
    /// lifecycle, and deriving the hosting set from stream records would couple the declaration to
    /// whichever nodes happen to hold log replicas rather than to where the SLICE is provisioned.
    record EntityKeyspaceRegistrationKey(String keyspace, NodeId node) implements RuntimeKey {
        private static final String PREFIX = "entity-keyspace/";
        private static final String SEPARATOR = "/";

        @Override
        public String asString() {
            return PREFIX + keyspace + SEPARATOR + node.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static EntityKeyspaceRegistrationKey entityKeyspaceRegistrationKey(String keyspace, NodeId node) {
            return new EntityKeyspaceRegistrationKey(keyspace, node);
        }

        /// Rebuild from the snapshot IDENTITY (the part after the section prefix):
        /// `<keyspace>/<nodeId>`. The split is at the FIRST `/` — legal because a keyspace never
        /// contains one (see the type comment) while nothing constrains the node-id tail.
        public static Result<EntityKeyspaceRegistrationKey> fromIdentity(String identity) {
            var separator = identity.indexOf(SEPARATOR);

            if (separator <= 0 || separator == identity.length() - 1) {
                return ENTITY_KEYSPACE_KEY_FORMAT_ERROR.apply(PREFIX + identity).result();
            }

            return NodeId.nodeId(identity.substring(separator + 1)).map(node -> new EntityKeyspaceRegistrationKey(identity.substring(0,
                                                                                                                                     separator),
                                                                                                                  node));
        }
    }

    record StorageStatusKey(NodeId nodeId, String instanceName) implements RuntimeKey {
        private static final String PREFIX = "storage-status/";

        public boolean isForNode(NodeId nodeId) {
            return this.nodeId.equals(nodeId);
        }

        @Override
        public String asString() {
            return PREFIX + nodeId.id() + "/" + instanceName;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static StorageStatusKey storageStatusKey(NodeId nodeId, String instanceName) {
            return new StorageStatusKey(nodeId, instanceName);
        }

        public static Result<StorageStatusKey> storageStatusKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return STORAGE_STATUS_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.indexOf('/');

            if (slashIndex == -1 || slashIndex == 0 || slashIndex == content.length() - 1) {
                return STORAGE_STATUS_KEY_FORMAT_ERROR.apply(key).result();
            }

            var nodeIdPart = content.substring(0, slashIndex);
            var instanceNamePart = content.substring(slashIndex + 1);

            return NodeId.nodeId(nodeIdPart).map(nid -> new StorageStatusKey(nid, instanceNamePart));
        }
    }

    record ClusterConfigKey(long configVersion) implements ClusterStateKey {
        private static final String PREFIX = "cluster-config/";

        @Override
        public String asString() {
            return PREFIX + configVersion;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static final ClusterConfigKey CURRENT = new ClusterConfigKey(0);
        public static final ClusterConfigKey TEMPLATE = new ClusterConfigKey(-1);

        public static ClusterConfigKey clusterConfigKey(long configVersion) {
            return new ClusterConfigKey(configVersion);
        }

        public static Result<ClusterConfigKey> clusterConfigKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return CLUSTER_CONFIG_KEY_FORMAT_ERROR.apply(key).result();
            }

            var versionPart = key.substring(PREFIX.length());

            if (versionPart.isEmpty()) {
                return CLUSTER_CONFIG_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Number.parseLong(versionPart).map(ClusterConfigKey::new);
        }
    }

    record StreamConfigKey(String streamName) implements ClusterStateKey {
        private static final String PREFIX = "stream-config/";

        @Override
        public String asString() {
            return PREFIX + streamName;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static StreamConfigKey streamConfigKey(String streamName) {
            return new StreamConfigKey(streamName);
        }

        public static Result<StreamConfigKey> streamConfigKey(String key, boolean isKey) {
            if (!key.startsWith(PREFIX)) {
                return STREAM_CONFIG_KEY_FORMAT_ERROR.apply(key).result();
            }

            var name = key.substring(PREFIX.length());

            if (name.isEmpty()) {
                return STREAM_CONFIG_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new StreamConfigKey(name));
        }
    }

    Fn1<Cause, String> STREAM_CONFIG_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid stream-config key format: %s");

    Fn1<Cause, String> CONSUMER_GROUP_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid consumer-group key format: %s");

    Fn1<Cause, String> API_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid api-key key format: %s");
    Fn1<Cause, String> API_KEY_AUDIT_FORMAT_ERROR = Causes.forOneValue("Invalid api-key-audit key format: %s");

    record ApiKeyKey(String keyId) implements ClusterStateKey {
        private static final String PREFIX = "api-key/";

        @Override
        public String asString() {
            return PREFIX + keyId;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ApiKeyKey apiKeyKey(String keyId) {
            return new ApiKeyKey(keyId);
        }

        public static Result<ApiKeyKey> parseApiKeyKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return API_KEY_FORMAT_ERROR.apply(key).result();
            }

            var id = key.substring(PREFIX.length());

            if (id.isEmpty()) {
                return API_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new ApiKeyKey(id));
        }
    }

    record ApiKeyAuditKey(String entryId) implements ClusterStateKey {
        private static final String PREFIX = "api-key-audit/";

        @Override
        public String asString() {
            return PREFIX + entryId;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ApiKeyAuditKey apiKeyAuditKey(String entryId) {
            return new ApiKeyAuditKey(entryId);
        }

        public static Result<ApiKeyAuditKey> parseApiKeyAuditKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return API_KEY_AUDIT_FORMAT_ERROR.apply(key).result();
            }

            var id = key.substring(PREFIX.length());

            if (id.isEmpty()) {
                return API_KEY_AUDIT_FORMAT_ERROR.apply(key).result();
            }

            return success(new ApiKeyAuditKey(id));
        }
    }

    record DhtPartitionOwnershipKey(String partitionId) implements RuntimeKey {
        private static final String PREFIX = "dht-partition-ownership/";

        @Override
        public String asString() {
            return PREFIX + partitionId;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static DhtPartitionOwnershipKey dhtPartitionOwnershipKey(String partitionId) {
            return new DhtPartitionOwnershipKey(partitionId);
        }

        public static Result<DhtPartitionOwnershipKey> parseDhtPartitionOwnershipKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return DHT_PARTITION_OWNERSHIP_KEY_FORMAT_ERROR.apply(key).result();
            }

            var partitionPart = key.substring(PREFIX.length());

            if (partitionPart.isEmpty()) {
                return DHT_PARTITION_OWNERSHIP_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new DhtPartitionOwnershipKey(partitionPart));
        }
    }

    /// Per-`(stream, partition)` ownership key (#345 item 1d-i) — the stream-side mirror of
    /// [DhtPartitionOwnershipKey]. The partition is the trailing path segment, so the stream name may
    /// itself contain `/` (`lastIndexOf('/')` splits it off); the partition is an `int`.
    record StreamPartitionOwnershipKey(String stream, int partition) implements RuntimeKey {
        private static final String PREFIX = "stream-partition-ownership/";

        @Override
        public String asString() {
            return PREFIX + stream + "/" + partition;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static StreamPartitionOwnershipKey streamPartitionOwnershipKey(String stream, int partition) {
            return new StreamPartitionOwnershipKey(stream, partition);
        }

        public static Result<StreamPartitionOwnershipKey> parseStreamPartitionOwnershipKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return STREAM_PARTITION_OWNERSHIP_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.lastIndexOf('/');

            if (slashIndex <= 0 || slashIndex == content.length() - 1) {
                return STREAM_PARTITION_OWNERSHIP_KEY_FORMAT_ERROR.apply(key).result();
            }

            var stream = content.substring(0, slashIndex);

            return Number.parseInt(content.substring(slashIndex + 1)).map(partition -> new StreamPartitionOwnershipKey(stream,
                                                                                                                       partition));
        }
    }

    /// The node lease renewal row of one node (#2981 §2.1): the node Puts [AetherValue.NodeLeaseValue] here every
    /// renewal period, and the ordered delivery of that Put is what extends its lease. One row per node.
    record NodeLeaseKey(NodeId nodeId) implements RuntimeKey, HolderGuarded {
        private static final String PREFIX = "node-lease/";

        @Override
        public String asString() {
            return PREFIX + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        /// Membership Wave 1 (lane L2): a write bound to a holder is admitted only while that holder owns the node's record. INERT until
        /// L10: [AetherValue.NodeLeaseValue] is not a `HolderBound`, so no write is gated.
        @Override
        public Option<Object> holderKey() {
            return Option.some(NodeRecordKey.nodeRecordKey(nodeId));
        }

        public static NodeLeaseKey nodeLeaseKey(NodeId nodeId) {
            return new NodeLeaseKey(nodeId);
        }

        public static Result<NodeLeaseKey> nodeLeaseKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return NODE_LEASE_KEY_FORMAT_ERROR.apply(key).result();
            }

            var nodeIdPart = key.substring(PREFIX.length());

            if (nodeIdPart.isEmpty()) {
                return NODE_LEASE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return NodeId.nodeId(nodeIdPart).map(NodeLeaseKey::new);
        }
    }

    /// Membership Wave 1 (lane L2): the node record of one node, whose value is [AetherValue.NodeRecordValue]. Runtime state: it names a node
    /// of the running cluster, so a backup never carries it (ruling C-L2-1; the high-water mark survives, the record does not). A
    /// [LeaderAuthorizedKey]: a bare `Put` is dropped, so only a leader transaction writes a node record. One row per node, replicated to workers
    /// (O(cores)).
    record NodeRecordKey(NodeId nodeId) implements RuntimeKey, LeaderAuthorizedKey {
        private static final String PREFIX = "node-record/";

        @Override
        public String asString() {
            return PREFIX + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static NodeRecordKey nodeRecordKey(NodeId nodeId) {
            return new NodeRecordKey(nodeId);
        }

        public static Result<NodeRecordKey> nodeRecordKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return NODE_RECORD_KEY_FORMAT_ERROR.apply(key).result();
            }

            var nodeIdPart = key.substring(PREFIX.length());

            if (nodeIdPart.isEmpty()) {
                return NODE_RECORD_KEY_FORMAT_ERROR.apply(key).result();
            }

            return NodeId.nodeId(nodeIdPart).map(NodeRecordKey::new);
        }
    }

    /// Membership Wave 1 (lane L5b1, A-6): the committed per-ring state of one ring, whose value is [AetherValue.RingStateValue]: the
    /// ring's `ringEpoch`, its last assigned `drainSeq` and its push-lease fence, which a new leader reads at activation instead of holding
    /// them in memory. Runtime state, so a backup never carries it: like [NodeRecordKey] (ruling C-L2-1) it describes running lives, the
    /// fence names a process life and the counters fence drains of the running cluster. A [LeaderAuthorizedKey]: a bare `Put` is dropped,
    /// so only a leader transaction writes it (its one writer is `MembershipSlice`, in the same KV batch as the node record write that
    /// changes it). Core KV holds only the GLOBAL row (C-L5B-5); `MembershipSlice` writes it (lane L5b2), unarmed until lane L7.
    record RingStateKey(RingId ringId) implements RuntimeKey, LeaderAuthorizedKey {
        private static final String PREFIX = "ring-state/";
        private static final String GLOBAL_RING = "global";
        private static final String COMMUNITY_RING = "community/";

        @Override
        public String asString() {
            return PREFIX + ringText(ringId);
        }

        @Override
        public String toString() {
            return asString();
        }

        public static RingStateKey ringStateKey(RingId ringId) {
            return new RingStateKey(ringId);
        }

        public static Result<RingStateKey> ringStateKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return RING_STATE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return parseRingId(key,
                               key.substring(PREFIX.length())).map(RingStateKey::new);
        }

        private static String ringText(RingId ringId) {
            return switch (ringId) {
                case RingId.Global _ -> GLOBAL_RING;
                case RingId.Community community -> COMMUNITY_RING + community.communityId().value();
            };
        }

        private static Result<RingId> parseRingId(String key, String ringPart) {
            if (GLOBAL_RING.equals(ringPart)) {
                return success(RingId.Global.global());
            }

            if (!ringPart.startsWith(COMMUNITY_RING)) {
                return RING_STATE_KEY_FORMAT_ERROR.apply(key).result();
            }

            var communityPart = ringPart.substring(COMMUNITY_RING.length());

            if (communityPart.isEmpty()) {
                return RING_STATE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(RingId.Community.community(CommunityId.communityId(communityPart)));
        }
    }

    /// Membership Wave 1 (lane L2): the one cluster-wide quorum heartbeat row. Runtime state, never backed up, and core-only: the worker
    /// replica does not carry it. No value type yet (lane L9 adds it).
    record QuorumHeartbeatKey() implements RuntimeKey {
        public static final QuorumHeartbeatKey INSTANCE = new QuorumHeartbeatKey();
        private static final String KEY = "quorum-heartbeat/current";

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return KEY;
        }

        public static Result<QuorumHeartbeatKey> quorumHeartbeatKey(String key) {
            return KEY.equals(key)
                   ? success(INSTANCE)
                   : QUORUM_HEARTBEAT_KEY_FORMAT_ERROR.apply(key).result();
        }
    }

    record SpokesmanKey(NodeId coreNodeId) implements RuntimeKey {
        private static final String PREFIX = "spokesman/";

        @Override
        public String asString() {
            return PREFIX + coreNodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static SpokesmanKey spokesmanKey(NodeId coreNodeId) {
            return new SpokesmanKey(coreNodeId);
        }

        public static Result<SpokesmanKey> spokesmanKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return SPOKESMAN_KEY_FORMAT_ERROR.apply(key).result();
            }

            var nodeIdPart = key.substring(PREFIX.length());

            if (nodeIdPart.isEmpty()) {
                return SPOKESMAN_KEY_FORMAT_ERROR.apply(key).result();
            }

            return NodeId.nodeId(nodeIdPart).map(SpokesmanKey::new);
        }
    }

    Fn1<Cause, String> DHT_PARTITION_OWNERSHIP_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid dht-partition-ownership key format: %s");

    Fn1<Cause, String> STREAM_PARTITION_OWNERSHIP_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid stream-partition-ownership key format: %s");

    /// Cluster state (#1596, spec #1569 §7.5.3): the recovery record of one stream partition -- the durable flag a
    /// divergence, an incomplete history or a provenance mismatch raises, and that only operator resolution (AD14)
    /// clears. Backed up, so a flagged partition stays flagged across a whole-cluster cold restart. The partition
    /// is the trailing path segment, as in [StreamPartitionOwnershipKey].
    record StreamPartitionRecoveryKey(String stream, int partition) implements ClusterStateKey {
        private static final String PREFIX = "stream-partition-recovery/";

        @Override
        public String asString() {
            return PREFIX + stream + "/" + partition;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static StreamPartitionRecoveryKey streamPartitionRecoveryKey(String stream, int partition) {
            return new StreamPartitionRecoveryKey(stream, partition);
        }

        public static Result<StreamPartitionRecoveryKey> streamPartitionRecoveryKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return STREAM_PARTITION_RECOVERY_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.lastIndexOf('/');

            if (slashIndex <= 0 || slashIndex == content.length() - 1) {
                return STREAM_PARTITION_RECOVERY_KEY_FORMAT_ERROR.apply(key).result();
            }

            var stream = content.substring(0, slashIndex);

            return Number.parseInt(content.substring(slashIndex + 1))
                         .mapError(_ -> STREAM_PARTITION_RECOVERY_KEY_FORMAT_ERROR.apply(key))
                         .map(partition -> new StreamPartitionRecoveryKey(stream, partition));
        }
    }

    Fn1<Cause, String> STREAM_PARTITION_RECOVERY_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid stream-partition-recovery key format: %s");

    Fn1<Cause, String> SPOKESMAN_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid spokesman key format: %s");
    Fn1<Cause, String> NODE_LEASE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid node-lease key format: %s");
    Fn1<Cause, String> NODE_RECORD_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid node-record key format: %s");
    Fn1<Cause, String> RING_STATE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid ring-state key format: %s");

    Fn1<Cause, String> QUORUM_HEARTBEAT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid quorum-heartbeat key format: %s");

    Fn1<Cause, String> PROVISIONING_SLOT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid provisioning-slot key format: %s");

    record ProvisioningSlotKey(String slotId) implements RuntimeKey {
        private static final String PREFIX = "provisioning-slot/";

        @Override
        public String asString() {
            return PREFIX + slotId;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ProvisioningSlotKey provisioningSlotKey(String slotId) {
            return new ProvisioningSlotKey(slotId);
        }

        public static Result<ProvisioningSlotKey> provisioningSlotKey(String key, boolean isKey) {
            if (!key.startsWith(PREFIX)) {
                return PROVISIONING_SLOT_KEY_FORMAT_ERROR.apply(key).result();
            }

            var id = key.substring(PREFIX.length());

            if (id.isEmpty()) {
                return PROVISIONING_SLOT_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new ProvisioningSlotKey(id));
        }
    }

    /// Durable singleton key for the operator's cluster-wide auto-heal enable/disable flag (#685).
    /// The disable is a cluster fact stored in consensus KV, not a leader's in-memory state: a read
    /// reflects the log applied LOCALLY, so the flag becomes visible on a node when that node applies
    /// the committed Put — bounded by consensus latency, not zero; a node behind on apply answers the
    /// previous value until then. Absence of this key means auto-heal is enabled (the pre-#685 default).
    record AutoHealStateKey() implements ClusterStateKey {
        private static final String KEY = "auto-heal-state";

        @SuppressWarnings("JBCT-VO-02")
        public static final AutoHealStateKey SINGLETON = new AutoHealStateKey();

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return asString();
        }

        @SuppressWarnings("JBCT-VO-02")
        public static AutoHealStateKey autoHealStateKey() {
            return SINGLETON;
        }

        public static Result<AutoHealStateKey> autoHealStateKey(String key) {
            if (!KEY.equals(key)) {
                return AUTO_HEAL_STATE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(SINGLETON);
        }
    }

    Fn1<Cause, String> AUTO_HEAL_STATE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid auto-heal-state key format: %s");

    Fn1<Cause, String> NODE_ID_HIGH_WATER_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid node-id-high-water key format: %s");

    /// Cluster state (#1715): the highest ordinal `n` ever reserved for one (source, role), from which `cluster apply` mints
    /// `<source>-<role>-<n>` ids. Cluster state and backed up, so a restore keeps the high-water instead of handing the same ids out again.
    /// An id is never derived from the live roster: a departed node's id would be handed back (#1467, #1543).
    record NodeIdHighWaterKey(String source, String role) implements ClusterStateKey {
        private static final String PREFIX = "node-id-high-water/";

        @Override
        public String asString() {
            return PREFIX + source + "/" + role;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static NodeIdHighWaterKey nodeIdHighWaterKey(String source, String role) {
            return new NodeIdHighWaterKey(source, role);
        }

        public static Result<NodeIdHighWaterKey> nodeIdHighWaterKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return NODE_ID_HIGH_WATER_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var slashIndex = content.lastIndexOf('/');

            if (slashIndex <= 0 || slashIndex == content.length() - 1) {
                return NODE_ID_HIGH_WATER_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(new NodeIdHighWaterKey(content.substring(0, slashIndex), content.substring(slashIndex + 1)));
        }
    }

    /// Cluster state (#1529 part 1): the cluster's lineage and incarnation — the single authority every
    /// other component reads it from. The leader mints it at genesis if absent (incarnation 1, a fresh
    /// lineage); a restore keeps the restored lineage and commits an incarnation above every one the
    /// backup has recorded for it ([ClusterIncarnation#restoring]). Backed up, which is what makes the
    /// restore possible.
    record ClusterIncarnationKey() implements ClusterStateKey {
        private static final String KEY = "cluster-incarnation";

        @SuppressWarnings("JBCT-VO-02")
        public static final ClusterIncarnationKey SINGLETON = new ClusterIncarnationKey();

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return asString();
        }

        @SuppressWarnings("JBCT-VO-02")
        public static ClusterIncarnationKey clusterIncarnationKey() {
            return SINGLETON;
        }

        public static Result<ClusterIncarnationKey> clusterIncarnationKey(String key) {
            if (!KEY.equals(key)) {
                return CLUSTER_INCARNATION_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(SINGLETON);
        }
    }

    Fn1<Cause, String> CLUSTER_INCARNATION_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid cluster-incarnation key format: %s");

    /// Cluster state (deployment rewrite phase 3, design 8.2): which deployment engine the cluster runs. Minted in the same
    /// transaction as the lineage ([ClusterIncarnationKey]), once per lineage, and read by every node's `EngineMarkerGuard`, which
    /// refuses a node whose configured engine disagrees. **Durable, not a [RuntimeKey]:** a [RuntimeKey] is excluded from backups, so no
    /// backup could carry the marker and every restore would turn an FSM2 cluster into LEGACY (P3-Q29).
    record DeploymentEngineKey() implements ClusterStateKey {
        private static final String KEY = "deployment-engine";

        @SuppressWarnings("JBCT-VO-02")
        public static final DeploymentEngineKey SINGLETON = new DeploymentEngineKey();

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return asString();
        }

        @SuppressWarnings("JBCT-VO-02")
        public static DeploymentEngineKey deploymentEngineKey() {
            return SINGLETON;
        }

        public static Result<DeploymentEngineKey> deploymentEngineKey(String key) {
            if (!KEY.equals(key)) {
                return DEPLOYMENT_ENGINE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(SINGLETON);
        }
    }

    Fn1<Cause, String> DEPLOYMENT_ENGINE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid deployment-engine key format: %s");

    /// Runtime (#1777, CTO ruling R1b): the cluster's latest DHT replication change and how far it has settled. The
    /// leader commits it; every node derives its DHT quorums from it. Runtime, so never backed up: the DHT store is in
    /// memory, so after a cold restart there is nothing written under older factors to protect.
    record DhtReplicationChangeKey() implements RuntimeKey {
        private static final String KEY = "dht-replication-change";

        @SuppressWarnings("JBCT-VO-02")
        public static final DhtReplicationChangeKey SINGLETON = new DhtReplicationChangeKey();

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return asString();
        }

        @SuppressWarnings("JBCT-VO-02")
        public static DhtReplicationChangeKey dhtReplicationChangeKey() {
            return SINGLETON;
        }

        public static Result<DhtReplicationChangeKey> dhtReplicationChangeKey(String key) {
            if (!KEY.equals(key)) {
                return DHT_REPLICATION_CHANGE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(SINGLETON);
        }
    }

    Fn1<Cause, String> DHT_REPLICATION_CHANGE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid dht-replication-change key format: %s");

    /// Runtime (#1777, CTO ruling R1b): one member's report on the latest DHT replication change — what it applied and
    /// what it caught up for. Written by the member itself (a worker through its forwarding cluster node), read by the
    /// leader, removed by the leader once its membership view holds the member `Dead`. Never projected to workers.
    record DhtReplicationReportKey(NodeId nodeId) implements RuntimeKey {
        private static final String PREFIX = "dht-replication-report/";

        @Override
        public String asString() {
            return PREFIX + nodeId.id();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static DhtReplicationReportKey dhtReplicationReportKey(NodeId nodeId) {
            return new DhtReplicationReportKey(nodeId);
        }

        public static Result<DhtReplicationReportKey> dhtReplicationReportKey(String key) {
            if (!key.startsWith(PREFIX) || key.length() == PREFIX.length()) {
                return DHT_REPLICATION_REPORT_KEY_FORMAT_ERROR.apply(key).result();
            }

            return NodeId.nodeId(key.substring(PREFIX.length())).map(DhtReplicationReportKey::new);
        }
    }

    Fn1<Cause, String> DHT_REPLICATION_REPORT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid dht-replication-report key format: %s");

    /// Runtime (#1533): the committed outcome of this incarnation's restore decision. Every node's submit
    /// path refuses writes to backed-up keys until it holds a terminal outcome, so no seeder can race a
    /// restore. Runtime, so never backed up: after a cold restart it is absent and the decision is taken
    /// again; within an incarnation it survives leader changes, which makes the restore exactly-once.
    record BackupRestoreKey() implements RuntimeKey, RestoreAuthorityKey {
        private static final String KEY = "backup-restore";

        @SuppressWarnings("JBCT-VO-02")
        public static final BackupRestoreKey SINGLETON = new BackupRestoreKey();

        @Override
        public String asString() {
            return KEY;
        }

        @Override
        public String toString() {
            return asString();
        }

        @SuppressWarnings("JBCT-VO-02")
        public static BackupRestoreKey backupRestoreKey() {
            return SINGLETON;
        }

        public static Result<BackupRestoreKey> backupRestoreKey(String key) {
            if (!KEY.equals(key)) {
                return BACKUP_RESTORE_KEY_FORMAT_ERROR.apply(key).result();
            }

            return success(SINGLETON);
        }
    }

    Fn1<Cause, String> BACKUP_RESTORE_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid backup-restore key format: %s");

    /// GUARDED by the committed [StreamConfigKey] of its stream (#3041): the applier admits a write here only while the
    /// stream is committed and the write names that very life (its token equals the config's incarnation). A stream
    /// that was deleted, or deleted and recreated, therefore refuses every write minted under its earlier life, which
    /// is what lets the records of a dead life be reclaimed without reopening the race an epoch tombstone closes.
    record ConsumerGroupKey(String groupId, String streamName, int partition) implements RuntimeKey, AssignmentGuarded {
        private static final String PREFIX = "consumer-group/";

        @Override
        public Class<?> valueType() {
            return ConsumerGroupEntry.class;
        }

        @Override
        public Object guardKey() {
            return StreamConfigKey.streamConfigKey(streamName);
        }

        @Override
        public String asString() {
            return PREFIX + groupId + "/" + streamName + "/" + partition;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static ConsumerGroupKey consumerGroupKey(String groupId, String streamName, int partition) {
            return new ConsumerGroupKey(groupId, streamName, partition);
        }

        public static Result<ConsumerGroupKey> consumerGroupKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return CONSUMER_GROUP_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var parts = content.split("/");

            if (parts.length != 3) {
                return CONSUMER_GROUP_KEY_FORMAT_ERROR.apply(key).result();
            }

            return Number.parseInt(parts[2]).map(partition -> new ConsumerGroupKey(parts[0], parts[1], partition));
        }
    }

    // Stream-namespaces rebuild: stream-registry key. The earlier rc1 transitional
    // `ClusterEventLogKey` (node-local cluster-event-log KV view) has since been removed —
    // cluster events now flow through the replicated `system:cluster-events` partition stream,
    // not a KV key. This record is the per-stream registry entry that replaced it.
    Fn1<Cause, String> STREAM_REGISTRY_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid stream-registry key format: %s");

    /// Per-stream registry entry persisted under `stream-registry/{namespace}/{stream}/{version}`.
    ///
    /// Carries the consensus-mediated reference count (§8.5) plus the metadata fields described
    /// in spec §7.1. Folds `stream-meta:{addr}` and `stream-refs:{addr}` from the spec into a
    /// single key/value pair so each refcount mutation is a single consensus command instead of
    /// two — the spec separation is conceptual; the implementation collapses them for atomic
    /// piggyback on the SliceNodeValue update.
    record StreamRegistryKey(ResourceAddress address) implements RuntimeKey {
        private static final String PREFIX = "stream-registry/";

        @Override
        public String asString() {
            return PREFIX + address.namespace()
                                   .value()
                 + "/" + address.name()
                                .value()
                 + "/" + address.version()
                                .asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static StreamRegistryKey streamRegistryKey(ResourceAddress address) {
            return new StreamRegistryKey(address);
        }

        public static Result<StreamRegistryKey> streamRegistryKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return STREAM_REGISTRY_KEY_FORMAT_ERROR.apply(key).result();
            }

            var content = key.substring(PREFIX.length());
            var firstSlash = content.indexOf('/');

            if (firstSlash <= 0) {
                return STREAM_REGISTRY_KEY_FORMAT_ERROR.apply(key).result();
            }

            var namespace = content.substring(0, firstSlash);
            var rest = content.substring(firstSlash + 1);
            var secondSlash = rest.indexOf('/');

            if (secondSlash <= 0 || secondSlash == rest.length() - 1) {
                return STREAM_REGISTRY_KEY_FORMAT_ERROR.apply(key).result();
            }

            var stream = rest.substring(0, secondSlash);
            var version = rest.substring(secondSlash + 1);

            return ResourceAddress.resourceAddress(namespace, stream, version).map(StreamRegistryKey::new);
        }
    }

    /// #1978 / #2160 (I-36, owner ruling Q19 (a)): one reference to a stream-registry entry, held by one holder. The reference count is
    /// the NUMBER of these keys, never a count one node read and another overwrote: acquire puts the holder's own key, release removes
    /// only that key, and a crashed holder's key is removed by the departure sweep. `attempt` tells apart two acquires by one holder (a
    /// delayed release of an earlier attempt cannot remove a later one); the slice path uses attempt 0, there being one instance of an
    /// artifact per node. Runtime state: it names nodes a restored cluster no longer has.
    record StreamRegistryHolderKey(ResourceAddress address, NodeId node, Artifact artifact, long attempt) implements RuntimeKey {
        @Override
        public String asString() {
            return "stream-registry-holder/" + address.namespace()
                                                      .value()
                 + "/" + address.name()
                                .value()
                 + "/" + address.version()
                                .asString()
                 + "/" + node.id()
                 + "/" + artifact.asString()
                 + "/" + attempt;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static StreamRegistryHolderKey streamRegistryHolderKey(ResourceAddress address,
                                                                      NodeId node,
                                                                      Artifact artifact,
                                                                      long attempt) {
            return new StreamRegistryHolderKey(address, node, artifact, attempt);
        }
    }

    // Stage 2 (stream-namespaces) additive graft: per-blueprint alias->ResourceAddress bindings.
    // Persistent/replicated deploy-time state (NOT ephemeral) — written by BlueprintService at
    // deploy and read by the per-slice runtime FSM to resolve refcount targets (spec §8.5).
    Fn1<Cause, String> BLUEPRINT_STREAM_BINDINGS_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid blueprint-stream-bindings key format: %s");

    /// Per-blueprint alias→ResourceAddress map persisted at deploy time so per-slice runtime FSM
    /// transitions (ACTIVE entry / DEACTIVATING / UNLOADING exit) can resolve the slice manifest's
    /// `stream.publisher.<i>.config` / `stream.access.<i>.config` aliases into fully-qualified
    /// `ResourceAddress` values without re-running blueprint validation.
    ///
    /// Spec reference: event-stream-namespaces §8.5 (consensus-mediated refcount accounting requires
    /// the resolved address per slice declaration).
    record BlueprintStreamBindingsKey(BlueprintId blueprintId) implements ClusterStateKey {
        private static final String PREFIX = "blueprint-stream-bindings/";

        @Override
        public String asString() {
            return PREFIX + blueprintId.asString();
        }

        @Override
        public String toString() {
            return asString();
        }

        public static BlueprintStreamBindingsKey blueprintStreamBindingsKey(BlueprintId blueprintId) {
            return new BlueprintStreamBindingsKey(blueprintId);
        }

        public static Result<BlueprintStreamBindingsKey> blueprintStreamBindingsKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return BLUEPRINT_STREAM_BINDINGS_KEY_FORMAT_ERROR.apply(key).result();
            }

            var idPart = key.substring(PREFIX.length());

            return BlueprintId.blueprintId(idPart).map(BlueprintStreamBindingsKey::new);
        }
    }

    /// Locates the newest fold checkpoint of one entity `(keyspace, partition)` (#345 I3).
    ///
    /// ## Why the pointer lives in consensus KV and the snapshot itself does not
    /// The checkpoint's BYTES go into stream storage, whose tier chain ends in a DHT tier, so the block
    /// is retrievable from any node by its content id. What is NOT cluster-visible is the NAME: stream
    /// storage's `MetadataStore` is in-memory and snapshotted to that node's own disk, and `SegmentIndex`
    /// is rebuilt at boot from that same local snapshot. A checkpoint recorded as a storage ref would
    /// therefore be findable only on the node that wrote it — useless in the one case a checkpoint
    /// exists for, which is a DIFFERENT node taking the partition over.
    ///
    /// So the small pointer goes where consensus makes it visible to everyone, and the large payload
    /// stays out of consensus. Splitting them this way keeps the consensus write to a few dozen bytes per
    /// checkpoint rather than the whole folded state.
    ///
    /// `keyspace` is the RAW name from `resources.toml`, matching [EntityKeyspaceRegistrationKey]; the
    /// `entity:` arc prefix belongs to `EntityPartitionArc` and is not stored here.
    ///
    /// Cluster state, backed up (owner ruling on #1541): losing the pointer makes the fold refuse a log
    /// that retention has already trimmed below it. A restored pointer is validated on restore (#1533)
    /// — applied only if its block exists and the local log covers its offset.
    record EntityCheckpointKey(String keyspace, int partition) implements ClusterStateKey {
        private static final String PREFIX = "entity-checkpoint/";
        private static final String SEP = "/";

        @Override
        public String asString() {
            return PREFIX + keyspace + SEP + partition;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static EntityCheckpointKey entityCheckpointKey(String keyspace, int partition) {
            return new EntityCheckpointKey(keyspace, partition);
        }

        /// Rebuild from the full [#asString] form — the inverse a backup needs, since it records keys
        /// by their canonical string.
        public static Result<EntityCheckpointKey> entityCheckpointKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ENTITY_CHECKPOINT_KEY_FORMAT_ERROR.apply(key).result();
            }

            return fromIdentity(key.substring(PREFIX.length()));
        }

        /// Rebuild from the snapshot IDENTITY (the part after the section prefix), which is
        /// `<keyspace>/<partition>`.
        ///
        /// Split on the LAST separator, not the first: a keyspace name is author-supplied and this key
        /// stores it raw, so splitting on the first separator would mis-parse any keyspace containing
        /// one. The partition is always the final component.
        public static Result<EntityCheckpointKey> fromIdentity(String identity) {
            var lastSep = identity.lastIndexOf(SEP);

            if (lastSep <= 0 || lastSep == identity.length() - 1) {
                return ENTITY_CHECKPOINT_KEY_FORMAT_ERROR.apply(PREFIX + identity).result();
            }

            var keyspace = identity.substring(0, lastSep);

            return Number.parseInt(identity.substring(lastSep + 1))
                         .mapError(_ -> ENTITY_CHECKPOINT_KEY_FORMAT_ERROR.apply(PREFIX + identity))
                         .map(partition -> new EntityCheckpointKey(keyspace, partition));
        }
    }

    /// The offer of a parent arc's seed to a child arc of one entity keyspace `(keyspace, parent)` (#3303 A3a).
    ///
    /// `keyspace` is the RAW name from `resources.toml`, as in [EntityCheckpointKey]. Cluster state, backed up (design r8.2 l.476).
    /// Wire-tagged in A3a; the value is A3b's.
    record EntitySeedOfferKey(String keyspace, int parent) implements ClusterStateKey {
        private static final String PREFIX = "entity-seed-offer/";
        private static final String SEP = "/";

        private static final Fn1<Cause, String> ENTITY_SEED_OFFER_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid entity-seed-offer key format: %s");

        @Override
        public String asString() {
            return PREFIX + keyspace + SEP + parent;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static EntitySeedOfferKey entitySeedOfferKey(String keyspace, int parent) {
            return new EntitySeedOfferKey(keyspace, parent);
        }

        /// Rebuild from the full [#asString] form, the inverse a backup needs.
        public static Result<EntitySeedOfferKey> entitySeedOfferKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ENTITY_SEED_OFFER_KEY_FORMAT_ERROR.apply(key).result();
            }

            return fromIdentity(key.substring(PREFIX.length()));
        }

        /// Rebuild from the snapshot IDENTITY `<keyspace>/<parent>`, splitting on the LAST separator: the keyspace is
        /// author-supplied and stored raw, so the id is always the final component.
        public static Result<EntitySeedOfferKey> fromIdentity(String identity) {
            var lastSep = identity.lastIndexOf(SEP);

            if (lastSep <= 0 || lastSep == identity.length() - 1) {
                return ENTITY_SEED_OFFER_KEY_FORMAT_ERROR.apply(PREFIX + identity).result();
            }

            var keyspace = identity.substring(0, lastSep);

            return Number.parseInt(identity.substring(lastSep + 1))
                         .mapError(_ -> ENTITY_SEED_OFFER_KEY_FORMAT_ERROR.apply(PREFIX + identity))
                         .map(parent -> new EntitySeedOfferKey(keyspace, parent));
        }
    }

    /// The operator waiver of the loss of one child arc of an entity keyspace `(keyspace, child)` (#3303 A3a).
    ///
    /// `keyspace` is the RAW name from `resources.toml`, as in [EntityCheckpointKey]. Cluster state, backed up (design r8.2 l.476).
    /// Wire-tagged in A3a; the value is A3b's.
    record EntityArcWaiverKey(String keyspace, int child) implements ClusterStateKey {
        private static final String PREFIX = "entity-arc-waiver/";
        private static final String SEP = "/";

        private static final Fn1<Cause, String> ENTITY_ARC_WAIVER_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid entity-arc-waiver key format: %s");

        @Override
        public String asString() {
            return PREFIX + keyspace + SEP + child;
        }

        @Override
        public String toString() {
            return asString();
        }

        public static EntityArcWaiverKey entityArcWaiverKey(String keyspace, int child) {
            return new EntityArcWaiverKey(keyspace, child);
        }

        /// Rebuild from the full [#asString] form, the inverse a backup needs.
        public static Result<EntityArcWaiverKey> entityArcWaiverKey(String key) {
            if (!key.startsWith(PREFIX)) {
                return ENTITY_ARC_WAIVER_KEY_FORMAT_ERROR.apply(key).result();
            }

            return fromIdentity(key.substring(PREFIX.length()));
        }

        /// Rebuild from the snapshot IDENTITY `<keyspace>/<child>`, splitting on the LAST separator: the keyspace is
        /// author-supplied and stored raw, so the id is always the final component.
        public static Result<EntityArcWaiverKey> fromIdentity(String identity) {
            var lastSep = identity.lastIndexOf(SEP);

            if (lastSep <= 0 || lastSep == identity.length() - 1) {
                return ENTITY_ARC_WAIVER_KEY_FORMAT_ERROR.apply(PREFIX + identity).result();
            }

            var keyspace = identity.substring(0, lastSep);

            return Number.parseInt(identity.substring(lastSep + 1))
                         .mapError(_ -> ENTITY_ARC_WAIVER_KEY_FORMAT_ERROR.apply(PREFIX + identity))
                         .map(child -> new EntityArcWaiverKey(keyspace, child));
        }
    }

    /// The stream control-plane keys of the streams redesign (spec 3.2; ruling C-STR-1 Q5): one namespace so the stream keys cannot be confused with
    /// the legacy ones of the same name above ([ConsumerGroupKey], [EntityCheckpointKey]). A plain interface, not a permitted subtype: the records
    /// below implement [ClusterStateKey] or [RuntimeKey] themselves, the same shape as [AetherValue.Streams] (the codec processor reaches a nested
    /// record through the sealed root it implements, not through the plain interface that holds it).
    ///
    /// Every key text starts `streams/`, which no live key text does, so no parser can accept another key's text. Each parser accepts exactly the
    /// image of its `asString` (one rendering per key): the uid is [StreamUid#text], a number has no sign and no leading zero, and a free-text
    /// component is percent-escaped for `%` and `/` only. A key that carries a partition or an attempt is built by a factory that refuses a negative
    /// one, because its text could not be read back.
    interface Streams {
        String ROOT = "streams/";
        Pattern ESCAPED = Pattern.compile("(?:[^%]|%25|%2F)*");
        Pattern CANONICAL_NUMBER = Pattern.compile("0|[1-9][0-9]*");
        Cause PARTITION_NEGATIVE = Causes.cause("A stream partition is not negative");
        Cause ATTEMPT_NEGATIVE = Causes.cause("A stream holder attempt is not negative");

        Fn1<Cause, String> STREAM_NAME_INDEX_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid streams name-index key format: %s");

        Fn1<Cause, String> STREAM_DEF_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid streams def key format: %s");

        Fn1<Cause, String> PARTITION_META_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid streams partition-meta key format: %s");

        Fn1<Cause, String> LANDING_MARK_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid streams landing-mark key format: %s");

        Fn1<Cause, String> DECLARED_LOSS_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid streams declared-loss key format: %s");

        Fn1<Cause, String> CURSOR_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid streams cursor key format: %s");

        Fn1<Cause, String> CONSUMER_GROUP_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid streams group key format: %s");

        Fn1<Cause, String> ENTITY_CHECKPOINT_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid streams entity-checkpoint key format: %s");

        Fn1<Cause, String> STREAM_HOLDER_KEY_FORMAT_ERROR = Causes.forOneValue("Invalid streams holder key format: %s");

        /// Resolves a stream address of any kind to the active stream uid, whose value is [AetherValue.Streams.StreamNameIndexValue]. The address
        /// stands in the key unescaped: no address contains a `/`. Cluster state, backed up. A [LeaderAuthorizedKey]: a bare `Put` is dropped,
        /// whatever its value, so only a leader transaction writes it.
        record StreamNameIndexKey(StreamAddress address) implements ClusterStateKey, LeaderAuthorizedKey {
            private static final String PREFIX = ROOT + "name-index/";

            @Override
            public String asString() {
                return PREFIX + address.asString();
            }

            @Override
            public String toString() {
                return asString();
            }

            public static StreamNameIndexKey streamNameIndexKey(StreamAddress address) {
                return new StreamNameIndexKey(address);
            }

            public static Result<StreamNameIndexKey> streamNameIndexKey(String key) {
                var error = STREAM_NAME_INDEX_KEY_FORMAT_ERROR.apply(key);

                return Streams.body(key, PREFIX, STREAM_NAME_INDEX_KEY_FORMAT_ERROR)
                              .flatMap(text -> Streams.address(text, error))
                              .map(StreamNameIndexKey::new)
                              .flatMap(parsed -> Streams.canonical(parsed, key, error));
            }
        }

        /// The definition of one stream (spec 3.2), whose value is [AetherValue.Streams.StreamDefValue]. Cluster state, backed up. A
        /// [LeaderAuthorizedKey].
        record StreamDefKey(StreamUid uid) implements ClusterStateKey, LeaderAuthorizedKey {
            private static final String PREFIX = ROOT + "def/";

            @Override
            public String asString() {
                return PREFIX + uid.text();
            }

            @Override
            public String toString() {
                return asString();
            }

            public static StreamDefKey streamDefKey(StreamUid uid) {
                return new StreamDefKey(uid);
            }

            public static Result<StreamDefKey> streamDefKey(String key) {
                return Streams.body(key, PREFIX, STREAM_DEF_KEY_FORMAT_ERROR)
                              .flatMap(text -> Streams.uid(text,
                                                           STREAM_DEF_KEY_FORMAT_ERROR.apply(key)))
                              .map(StreamDefKey::new);
            }
        }

        /// The committed placement of one partition of a stream (spec 3.2), whose value is [AetherValue.Streams.PartitionMetaValue]. Cluster state,
        /// backed up. A [LeaderAuthorizedKey]. A [ValueTypedKey]: it holds nothing but its own value type.
        record PartitionMetaKey(StreamUid uid, int partition) implements ClusterStateKey, LeaderAuthorizedKey, ValueTypedKey {
            private static final String PREFIX = ROOT + "partition-meta/";

            @Override
            public Class<?> valueType() {
                return AetherValue.Streams.PartitionMetaValue.class;
            }

            @Override
            public String asString() {
                return PREFIX + uid.text() + "/" + partition;
            }

            @Override
            public String toString() {
                return asString();
            }

            /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
            public PartitionMetaKey {
                partition = Streams.nonNegativePartition(partition).fold(AetherKey::refuse, value -> value);
            }

            public static Result<PartitionMetaKey> partitionMetaKey(StreamUid uid, int partition) {
                return Streams.nonNegativePartition(partition).map(checked -> new Streams.PartitionMetaKey(uid, checked));
            }

            public static Result<PartitionMetaKey> partitionMetaKey(String key) {
                var error = PARTITION_META_KEY_FORMAT_ERROR.apply(key);

                return Streams.body(key, PREFIX, PARTITION_META_KEY_FORMAT_ERROR)
                              .flatMap(text -> Streams.segments(text, 2, error))
                              .flatMap(parts -> fromParts(parts, error));
            }

            private static Result<PartitionMetaKey> fromParts(String[] parts, Cause error) {
                return Result.all(Streams.uid(parts[0], error),
                                  Streams.number(parts[1], error))
                             .map(PartitionMetaKey::new);
            }
        }

        /// #2981: how far the committed metadata of one partition has landed in the remote backup, whose value is
        /// [AetherValue.Streams.LandingMarkValue]. Runtime state: it describes the backup, so it is not part of one and a write of it does not make
        /// a backup due. Replicated to workers as [PartitionMetaKey] is. A [LeaderAuthorizedKey], and [PresenceGuarded] on the
        /// [PartitionMetaKey] of the same partition: a mark is written only for a partition whose metadata is committed and stays
        /// so. A [ValueTypedKey]: it holds nothing but its own value type.
        record LandingMarkKey(StreamUid uid, int partition) implements RuntimeKey, LeaderAuthorizedKey, PresenceGuarded, ValueTypedKey {
            private static final String PREFIX = ROOT + "landing-mark/";

            @Override
            public StructuredKey requiredKey() {
                return new Streams.PartitionMetaKey(uid, partition);
            }

            @Override
            public Class<?> valueType() {
                return AetherValue.Streams.LandingMarkValue.class;
            }

            @Override
            public String asString() {
                return PREFIX + uid.text() + "/" + partition;
            }

            @Override
            public String toString() {
                return asString();
            }

            /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
            public LandingMarkKey {
                partition = Streams.nonNegativePartition(partition).fold(AetherKey::refuse, value -> value);
            }

            public static Result<LandingMarkKey> landingMarkKey(StreamUid uid, int partition) {
                return Streams.nonNegativePartition(partition).map(checked -> new Streams.LandingMarkKey(uid, checked));
            }

            public static Result<LandingMarkKey> landingMarkKey(String key) {
                var error = LANDING_MARK_KEY_FORMAT_ERROR.apply(key);

                return Streams.body(key, PREFIX, LANDING_MARK_KEY_FORMAT_ERROR)
                              .flatMap(text -> Streams.segments(text, 2, error))
                              .flatMap(parts -> fromParts(parts, error));
            }

            private static Result<LandingMarkKey> fromParts(String[] parts, Cause error) {
                return Result.all(Streams.uid(parts[0], error),
                                  Streams.number(parts[1], error))
                             .map(LandingMarkKey::new);
            }
        }

        /// The record of one declaration that every copy of a partition is lost, whose value is [AetherValue.Streams.DeclaredLossValue]. One key per
        /// declaration: `epoch` is the epoch of the start that follows the declared loss (the store refuses that start until its check is built),
        /// so a later declaration has a key of its own. Cluster state, backed up. A [LeaderAuthorizedKey] and a [ValueTypedKey]. The value refuses
        /// to be replaced; after its stream is deleted, a later transaction of the catalog writer removes the record.
        record DeclaredLossKey(StreamUid uid, int partition, OwnerEpoch epoch) implements ClusterStateKey, LeaderAuthorizedKey, ValueTypedKey {
            private static final String PREFIX = ROOT + "declared-loss/";

            @Override
            public Class<?> valueType() {
                return AetherValue.Streams.DeclaredLossValue.class;
            }

            @Override
            public String asString() {
                return PREFIX + uid.text() + "/" + partition + "/" + epoch.term() + "/" + epoch.seq();
            }

            @Override
            public String toString() {
                return asString();
            }

            /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
            public DeclaredLossKey {
                partition = Streams.nonNegativePartition(partition).fold(AetherKey::refuse, value -> value);
            }

            public static Result<DeclaredLossKey> declaredLossKey(StreamUid uid, int partition, OwnerEpoch epoch) {
                return Streams.nonNegativePartition(partition).map(checked -> new Streams.DeclaredLossKey(uid,
                                                                                                          checked,
                                                                                                          epoch));
            }

            public static Result<DeclaredLossKey> declaredLossKey(String key) {
                var error = DECLARED_LOSS_KEY_FORMAT_ERROR.apply(key);

                return Streams.body(key, PREFIX, DECLARED_LOSS_KEY_FORMAT_ERROR)
                              .flatMap(text -> Streams.segments(text, 4, error))
                              .flatMap(parts -> fromParts(parts, error));
            }

            private static Result<DeclaredLossKey> fromParts(String[] parts, Cause error) {
                return Result.all(Streams.uid(parts[0], error),
                                  Streams.number(parts[1], error),
                                  Streams.epoch(parts[2], parts[3], error))
                             .map(DeclaredLossKey::new);
            }
        }

        /// The cursor of one consumer group on one partition (spec 3.2), whose value is [AetherValue.Streams.CursorValue]. Cluster state, backed up.
        /// An [AssignmentGuarded] key (A-STR-1 Q6): the applier admits a put only while the committed [AetherValue.Streams.ConsumerGroupValue] under
        /// [Streams.ConsumerGroupKey] of THIS uid and group carries the same `generation` as the value's `groupGeneration`.
        record CursorKey(StreamUid uid, ConsumerGroupId group, int partition) implements ClusterStateKey, AssignmentGuarded {
            private static final String PREFIX = ROOT + "cursor/";

            @Override
            public Object guardKey() {
                return Streams.ConsumerGroupKey.consumerGroupKey(uid, group);
            }

            @Override
            public String asString() {
                return PREFIX + uid.text() + "/" + Streams.groupText(group) + "/" + partition;
            }

            @Override
            public String toString() {
                return asString();
            }

            /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
            public CursorKey {
                partition = Streams.nonNegativePartition(partition).fold(AetherKey::refuse, value -> value);
            }

            public static Result<CursorKey> cursorKey(StreamUid uid, ConsumerGroupId group, int partition) {
                return Streams.nonNegativePartition(partition).map(checked -> new Streams.CursorKey(uid, group, checked));
            }

            public static Result<CursorKey> cursorKey(String key) {
                var error = CURSOR_KEY_FORMAT_ERROR.apply(key);

                return Streams.body(key, PREFIX, CURSOR_KEY_FORMAT_ERROR)
                              .flatMap(text -> Streams.segments(text, 4, error))
                              .flatMap(parts -> fromParts(parts, error));
            }

            private static Result<CursorKey> fromParts(String[] parts, Cause error) {
                return Result.all(Streams.uid(parts[0], error),
                                  Streams.group(parts[1], parts[2], error),
                                  Streams.number(parts[3], error))
                             .map(CursorKey::new);
            }
        }

        /// The committed state of one consumer group (spec 3.2), whose value is [AetherValue.Streams.ConsumerGroupValue]. Cluster state, backed up.
        /// A [LeaderAuthorizedKey]; its value's `generation` is the authority every [CursorKey] of the group is checked against.
        record ConsumerGroupKey(StreamUid uid, ConsumerGroupId group) implements ClusterStateKey, LeaderAuthorizedKey {
            private static final String PREFIX = ROOT + "group/";

            @Override
            public String asString() {
                return PREFIX + uid.text() + "/" + Streams.groupText(group);
            }

            @Override
            public String toString() {
                return asString();
            }

            public static Streams.ConsumerGroupKey consumerGroupKey(StreamUid uid, ConsumerGroupId group) {
                return new Streams.ConsumerGroupKey(uid, group);
            }

            public static Result<Streams.ConsumerGroupKey> consumerGroupKey(String key) {
                var error = CONSUMER_GROUP_KEY_FORMAT_ERROR.apply(key);

                return Streams.body(key, PREFIX, CONSUMER_GROUP_KEY_FORMAT_ERROR)
                              .flatMap(text -> Streams.segments(text, 3, error))
                              .flatMap(parts -> fromParts(parts, error));
            }

            private static Result<Streams.ConsumerGroupKey> fromParts(String[] parts, Cause error) {
                return Result.all(Streams.uid(parts[0], error),
                                  Streams.group(parts[1], parts[2], error))
                             .map(Streams.ConsumerGroupKey::new);
            }
        }

        /// The durable fold checkpoint of one entity partition (spec 3.2), whose value is [AetherValue.Streams.EntityCheckpointValue]. Cluster
        /// state, backed up. No key marker: the value is `ScopedMonotonic`, so the fence is the value's.
        record EntityCheckpointKey(StreamUid uid, int partition) implements ClusterStateKey {
            private static final String PREFIX = ROOT + "entity-checkpoint/";

            @Override
            public String asString() {
                return PREFIX + uid.text() + "/" + partition;
            }

            @Override
            public String toString() {
                return asString();
            }

            /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
            public EntityCheckpointKey {
                partition = Streams.nonNegativePartition(partition).fold(AetherKey::refuse, value -> value);
            }

            public static Result<Streams.EntityCheckpointKey> entityCheckpointKey(StreamUid uid, int partition) {
                return Streams.nonNegativePartition(partition).map(checked -> new Streams.EntityCheckpointKey(uid,
                                                                                                              checked));
            }

            public static Result<Streams.EntityCheckpointKey> entityCheckpointKey(String key) {
                var error = ENTITY_CHECKPOINT_KEY_FORMAT_ERROR.apply(key);

                return Streams.body(key, PREFIX, ENTITY_CHECKPOINT_KEY_FORMAT_ERROR)
                              .flatMap(text -> Streams.segments(text, 2, error))
                              .flatMap(parts -> fromParts(parts, error));
            }

            private static Result<Streams.EntityCheckpointKey> fromParts(String[] parts, Cause error) {
                return Result.all(Streams.uid(parts[0], error),
                                  Streams.number(parts[1], error))
                             .map(Streams.EntityCheckpointKey::new);
            }
        }

        /// One reference-counting holder of a stream (spec 3.2), whose value is [AetherValue.Streams.StreamHolderValue]. Runtime state: it names a
        /// node of the running cluster, so a backup never carries it. [FencedWriteOnly]: its puts are submitted as `KVCommand.FencedWrite`.
        /// [HolderGuarded] on the holder's [NodeRecordKey] (A-STR-1 Q14): a put bound to a superseded boot token is refused at apply (the value is
        /// [org.pragmatica.cluster.state.kvstore.HolderBound]).
        record StreamHolderKey(StreamUid uid, NodeId node, Artifact artifact, long attempt) implements RuntimeKey, FencedWriteOnly, HolderGuarded {
            private static final String PREFIX = ROOT + "holder/";

            @Override
            public Option<Object> holderKey() {
                return some(NodeRecordKey.nodeRecordKey(node));
            }

            @Override
            public String asString() {
                return PREFIX + uid.text()
                     + "/" + Streams.escape(node.id())
                     + "/" + Streams.escape(artifact.asString())
                     + "/" + attempt;
            }

            @Override
            public String toString() {
                return asString();
            }

            /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (#4254, see `AetherKey.refuse`).
            public StreamHolderKey {
                attempt = Streams.nonNegativeAttempt(attempt).fold(AetherKey::refuse, value -> value);
            }

            public static Result<StreamHolderKey> streamHolderKey(StreamUid uid,
                                                                  NodeId node,
                                                                  Artifact artifact,
                                                                  long attempt) {
                return Streams.nonNegativeAttempt(attempt).map(checked -> new Streams.StreamHolderKey(uid,
                                                                                                      node,
                                                                                                      artifact,
                                                                                                      checked));
            }

            public static Result<StreamHolderKey> streamHolderKey(String key) {
                var error = STREAM_HOLDER_KEY_FORMAT_ERROR.apply(key);

                return Streams.body(key, PREFIX, STREAM_HOLDER_KEY_FORMAT_ERROR)
                              .flatMap(text -> Streams.segments(text, 4, error))
                              .flatMap(parts -> fromParts(parts, error));
            }

            private static Result<StreamHolderKey> fromParts(String[] parts, Cause error) {
                return Result.all(Streams.uid(parts[0], error),
                                  Streams.node(parts[1], error),
                                  Streams.artifactPart(parts[2], error),
                                  Streams.longNumber(parts[3], error))
                             .map(StreamHolderKey::new);
            }
        }

        private static Result<String> body(String key, String prefix, Fn1<Cause, String> format) {
            return key.startsWith(prefix)
                   ? success(key.substring(prefix.length()))
                   : format.apply(key)
                           .result();
        }

        private static Result<String[]> segments(String text, int count, Cause error) {
            var parts = text.split("/", -1);

            return parts.length == count
                   ? success(parts)
                   : error.result();
        }

        private static Result<StreamUid> uid(String text, Cause error) {
            return StreamUid.streamUid(text).mapError(_ -> error);
        }

        private static Result<Integer> number(String text, Cause error) {
            return Verify.ensure(text, Verify.Is::matches, CANONICAL_NUMBER, error).flatMap(digits -> Number.parseInt(digits).mapError(_ -> error));
        }

        private static Result<Long> longNumber(String text, Cause error) {
            return Verify.ensure(text, Verify.Is::matches, CANONICAL_NUMBER, error).flatMap(digits -> Number.parseLong(digits).mapError(_ -> error));
        }

        private static Result<OwnerEpoch> epoch(String term, String seq, Cause error) {
            return Result.all(longNumber(term, error),
                              longNumber(seq, error))
                         .flatMap(OwnerEpoch::ownerEpoch)
                         .mapError(_ -> error);
        }

        private static Result<StreamAddress> address(String text, Cause error) {
            return StreamAddress.streamAddress(text).mapError(_ -> error);
        }

        private static Result<NodeId> node(String escaped, Cause error) {
            return unescape(escaped, error).flatMap(NodeId::nodeId)
                           .mapError(_ -> error);
        }

        private static Result<Artifact> artifactPart(String escaped, Cause error) {
            return unescape(escaped, error).flatMap(text -> artifact(text, error));
        }

        private static Result<Artifact> artifact(String text, Cause error) {
            return Artifact.artifact(text)
                           .mapError(_ -> error)
                           .flatMap(parsed -> Verify.ensure(parsed,
                                                            found -> found.asString()
                                                                          .equals(text),
                                                            error));
        }

        private static <K extends AetherKey> Result<K> canonical(K parsed, String key, Cause error) {
            return Verify.ensure(parsed,
                                 found -> found.asString()
                                               .equals(key),
                                 error);
        }

        /// `<namespace>/<name>` with each component escaped. No blueprint version: the text is the same for every version of the declaring blueprint.
        private static String groupText(ConsumerGroupId group) {
            return escape(group.namespace()) + "/" + escape(group.name());
        }

        private static Result<ConsumerGroupId> group(String namespace, String name, Cause error) {
            return Result.all(unescape(namespace, error), unescape(name, error)).map(ConsumerGroupId::consumerGroupId);
        }

        private static String escape(String text) {
            return text.replace("%", "%25")
                       .replace("/", "%2F");
        }

        private static Result<String> unescape(String text, Cause error) {
            return Verify.ensure(text, Verify.Is::matches, ESCAPED, error).map(escaped -> escaped.replace("%2F", "/")
                                                                                                 .replace("%25", "%"));
        }

        private static Result<Integer> nonNegativePartition(int partition) {
            return Verify.ensure(partition, Verify.Is::nonNegative, PARTITION_NEGATIVE);
        }

        private static Result<Long> nonNegativeAttempt(long attempt) {
            return Verify.ensure(attempt, Verify.Is::nonNegative, ATTEMPT_NEGATIVE);
        }
    }

    /// The refusal a key's compact constructor throws when a field fails the check its Result factory reports as `cause` (#4254). A record nested in
    /// an interface is public, so its canonical constructor cannot be hidden, and the generated codec decodes through it (as for `OwnerEpoch`): the
    /// constructor is the one enforcer, and the factory stays the typed path.
    @SuppressWarnings("JBCT-EX-01")
    private static <T> T refuse(Cause cause) {
        throw new IllegalArgumentException(cause.message());
    }
}
