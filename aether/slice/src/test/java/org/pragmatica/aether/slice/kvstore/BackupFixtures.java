// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.ArtifactCodecsSlice;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.RetentionMode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.SliceCodecsSlice;
import org.pragmatica.aether.slice.SliceCodecsSliceApi;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.blueprint.BlueprintCodecsSlice;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.blueprint.SecurityOverridePolicy;
import org.pragmatica.aether.slice.blueprint.SecurityOverrides;
import org.pragmatica.aether.slice.delegation.DelegationCodecsSlice;
import org.pragmatica.aether.slice.generation.GenerationCodecsSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey.AlertThresholdKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyAuditKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AutoHealStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeIdHighWaterKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BlueprintStreamBindingsKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentEngineKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionRecoveryKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.PartitionRecoveryReason;
import org.pragmatica.aether.slice.kvstore.AetherValue.PartitionRecoveryReasonKind;
import org.pragmatica.aether.slice.kvstore.AetherValue.PartitionRecoveryState;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionRecoveryValue;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CommunityKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityArcWaiverKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntitySeedOfferKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.LogLevelKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ObservabilityConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.PreviousVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskPauseKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AlertThresholdValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyAuditValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeIdHighWaterValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue.NamedAddress;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngineValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityArcWaiverValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityArcWaiverValue.WaiverCase;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityFoldCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntitySeedOfferValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntitySeedOfferValue.OfferEntry;
import org.pragmatica.aether.slice.kvstore.AetherValue.LogLevelValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ObservabilityConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.PreviousVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskPauseValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamCodecsSlice;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.aether.slice.resource.ResourceCodecsSliceApi;
import org.pragmatica.aether.slice.stream.StreamCodecsSliceApi;
import org.pragmatica.cluster.state.kvstore.KvstoreCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SliceCodec.TypeCodec;

/// Shared fixtures for the backup codec and the backup classification guard.
///
/// [#FIXTURES] holds at least one (key, value) pair for EVERY backed-up key type — the round-trip test
/// fails naming any [ClusterStateKey] type that has none, so a new cluster-state key cannot join the
/// backup without being exercised through it. Several values deliberately carry the characters the old
/// pipe grammar broke on (`|`, `=`, quotes, newlines, backslashes, non-ASCII) so a regression to any
/// text-level encoding would show.
final class BackupFixtures {
    static final String AWKWARD = "a|b=c \"quoted\" 'single'\nsecond line\r\\back\\slash ünïcødé 日本 🚀";

    static final List<Fixture> FIXTURES = Stream.concat(fixtures().stream(), streamFixtures().stream())
                                                .toList();

    private BackupFixtures() {}

    record Fixture(ClusterStateKey key, AetherValue value) {}

    /// The codec registries a node assembles for the KV value types and the KV commands carrying them,
    /// minus everything unrelated.
    static SliceCodec codec() {
        var codecs = new ArrayList<TypeCodec<?>>();

        codecs.addAll(ArtifactCodecsSlice.CODECS);
        codecs.addAll(SliceCodecsSlice.CODECS);
        codecs.addAll(SliceCodecsSliceApi.CODECS);
        codecs.addAll(StreamCodecsSlice.CODECS);
        codecs.addAll(StreamCodecsSliceApi.CODECS);
        codecs.addAll(ResourceCodecsSliceApi.CODECS);
        codecs.addAll(DelegationCodecsSlice.CODECS);
        codecs.addAll(GenerationCodecsSlice.CODECS);
        codecs.addAll(BlueprintCodecsSlice.CODECS);
        codecs.addAll(KvstoreCodecsSlice.CODECS);
        codecs.addAll(KvstoreCodecs.CODECS);

        return SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), codecs);
    }

    static ExpandedBlueprint blueprint() {
        var id = BlueprintId.blueprintId("org.example:orders-app:1.2.3").unwrap();
        var slice = ResolvedSlice.resolvedSlice(artifact("org.example:orders-slice:1.2.3"),
                                                3,
                                                2,
                                                false,
                                                Set.of(artifact("org.example:inventory-slice:2.0.0")),
                                                Option.some(7),
                                                Option.some(0.8),
                                                Option.some(0.2))
                                 .unwrap();
        var dependency = ResolvedSlice.resolvedSlice(artifact("org.example:inventory-slice:2.0.0"), 1, true)
                                      .unwrap();
        var overrides = SecurityOverrides.securityOverrides(List.of(SecurityOverrides.Entry.entry("POST /orders/**",
                                                                                                  "AUTHENTICATED")),
                                                            SecurityOverridePolicy.FULL);

        return ExpandedBlueprint.expandedBlueprint(id,
                                                   List.of(dependency, slice),
                                                   Option.some("[database.orders]\nurl = \"jdbc:x|y=z\"\n# ünïcødé\n"),
                                                   overrides);
    }

    private static List<Fixture> fixtures() {
        var owner = BlueprintId.blueprintId("org.example:orders-app:1.2.3").unwrap();
        var base = ArtifactBase.artifactBase("org.example:orders-slice").unwrap();
        var v1 = Version.version("1.2.3").unwrap();
        var v2 = Version.version("1.3.0").unwrap();
        var topic = ResourceAddress.resourceAddress("io.acme.inventory:stock-updates:2.0.0").unwrap();

        return List.of(new Fixture(SliceTargetKey.sliceTargetKey(base),
                                   SliceTargetValue.sliceTargetValue(v1, 3, Option.some(owner))),
                       new Fixture(AppBlueprintKey.appBlueprintKey(owner), AppBlueprintValue.appBlueprintValue(blueprint(), true, 1L)),
                       new Fixture(DeploymentOutcomeKey.deploymentOutcomeKey(owner),
                                   DeploymentOutcomeValue.failed(List.of("org.example:orders-slice:1.2.3", AWKWARD), AWKWARD, 1_700_000_000_000L)),
                       new Fixture(VersionRoutingKey.versionRoutingKey(base), VersionRoutingValue.versionRoutingValue(v1, v2)),
                       new Fixture(DeploymentKey.deploymentKey("deploy-42"),
                                   DeploymentValue.deploymentValue("deploy-42",
                                                                   owner.asString(),
                                                                   "1.2.3",
                                                                   "1.3.0",
                                                                   "CANARY",
                                                                   "ROUTING",
                                                                   "1:4",
                                                                   List.of(10, 50, 100),
                                                                   List.of(5, 10, 0),
                                                                   "errorRate=0.01;latencyP99=250",
                                                                   "KEEP_OLD",
                                                                   "org.example:orders-slice,org.example:inventory-slice",
                                                                   2,
                                                                   1_700_000_000_000L,
                                                                   1_700_000_100_000L)),
                       new Fixture(PreviousVersionKey.previousVersionKey(base), PreviousVersionValue.previousVersionValue(base, v1, v2)),
                       new Fixture(LogLevelKey.forLogger("org.example.Orders$Inner"), LogLevelValue.logLevelValue("org.example.Orders$Inner", "DEBUG")),
                       new Fixture(ObservabilityConfigKey.observabilityConfigKey("org.example:orders-slice", "placeOrder"),
                                   ObservabilityConfigValue.observabilityConfigValue("org.example:orders-slice", "placeOrder", true, false, true, false, 3)),
                       new Fixture(AlertThresholdKey.alertThresholdKey("alert-threshold/cpu.usage").unwrap(),
                                   AlertThresholdValue.alertThresholdValue("cpu.usage", 0.75, 0.95)),
                       new Fixture(ConfigKey.forKey("orders.banner"), ConfigValue.configValue("orders.banner", AWKWARD)),
                       new Fixture(ConfigKey.forKey("key with spaces | = \"quotes\" ünïcødé\nand a newline\\"),
                                   ConfigValue.configValue("key with spaces | = \"quotes\" ünïcødé\nand a newline\\", "")),
                       new Fixture(SchemaVersionKey.schemaVersionKey("database.orders"),
                                   SchemaVersionValue.schemaVersionValue("database.orders", 3, "V003__add_index.sql", SchemaStatus.FAILED, owner.asString(), owner, 2)),
                       new Fixture(CommunityKey.communityKey("eu-west/workers"), CommunityValue.communityValue("eu-west", "worker", 12)),
                       new Fixture(ClusterConfigKey.CURRENT,
                                   ClusterConfigValue.clusterConfigValue("[cluster]\nname = \"prod|eu\"\n# ünïcødé = yes\n",
                                                                         "prod",
                                                                         "1.0.0-rc4",
                                                                         List.of(new TopologyEntry("eu", "core", 5),
                                                                                 new TopologyEntry("us", "worker", 4)),
                                                                         3,
                                                                         9,
                                                                         "hetzner",
                                                                         7)),
                       new Fixture(StreamConfigKey.streamConfigKey("orders.events"),
                                   StreamConfigValue.streamConfigValue(new StreamConfig("orders.events",
                                                                                        8,
                                                                                        RetentionPolicy.retentionPolicy(1_000, 1_048_576, 604_800_000, RetentionMode.ANY),
                                                                                        "earliest",
                                                                                        65_536,
                                                                                        ConsistencyMode.STRONG,
                                                                                        3,
                                                                                        2,
                                                                                        StreamCompression.ZSTD,
                                                                                        Option.some("kms-key-1"),
                                                                                        42L,
                                                                                        Option.none()),
                                                                       1_700_000_000_000L)),
                       new Fixture(ApiKeyKey.apiKeyKey("key-1"), ApiKeyValue.apiKeyValue("key-1", "sha256:abc=", 60_000)),
                       new Fixture(ApiKeyAuditKey.apiKeyAuditKey("audit-1"), ApiKeyAuditValue.apiKeyAuditValue("key-1", "REVOKED", AWKWARD)),
                       new Fixture(AutoHealStateKey.autoHealStateKey(), AutoHealStateValue.autoHealStateValue(false, AWKWARD, 1_700_000_000_000L)),
                       new Fixture(NodeIdHighWaterKey.nodeIdHighWaterKey("hetzner-eu", "core"), new NodeIdHighWaterValue(7)),
                       new Fixture(BlueprintStreamBindingsKey.blueprintStreamBindingsKey(owner),
                                   BlueprintStreamBindingsValue.blueprintStreamBindingsValue(List.of(NamedAddress.namedAddress("stock", topic)))),
                       new Fixture(EntityCheckpointKey.entityCheckpointKey("orders/by-customer", 5),
                                   EntityFoldCheckpointValue.entityFoldCheckpointValue(4_242L, "00ff10ab")),
                       new Fixture(EntitySeedOfferKey.entitySeedOfferKey("orders/by-customer", 5),
                                   EntitySeedOfferValue.entitySeedOfferValue(3L,
                                                                             4L,
                                                                             9L,
                                                                             "00ff10ab",
                                                                             List.of(OfferEntry.offerEntry(6, 120L, 2L), OfferEntry.offerEntry(7, 0L, 0L)))),
                       new Fixture(EntityArcWaiverKey.entityArcWaiverKey("orders/by-customer", 6),
                                   EntityArcWaiverValue.entityArcWaiverValue(4L, WaiverCase.BLOCK_LOST, List.of("00ff10ab", "ab10ff00"))),
                       new Fixture(ClusterIncarnationKey.clusterIncarnationKey(),
                                   ClusterIncarnationValue.clusterIncarnationValue("01K4ZT9Q6W3X8Y2B7C5D1E0F9G", 3, "01K4ZTA0000000000000000000")),
                       new Fixture(DeploymentEngineKey.deploymentEngineKey(),
                                   new DeploymentEngineValue(DeploymentEngine.FSM2, NodeId.nodeId("node-1").unwrap(), 1_700_000_000_000L)),
                       new Fixture(ScheduledTaskPauseKey.scheduledTaskPauseKey("orders.cleanup",
                                                                               artifact("org.example:orders-slice:1.2.3"),
                                                                               MethodName.methodName("purgeExpired")
                                                                                         .unwrap()),
                                   ScheduledTaskPauseValue.scheduledTaskPauseValue(1_700_000_000_000L)),
                       new Fixture(StreamPartitionRecoveryKey.streamPartitionRecoveryKey("orders/eu", 3),
                                   StreamPartitionRecoveryValue.streamPartitionRecoveryValue(PartitionRecoveryState.FLAGGED,
                                                                                             Set.of(PartitionRecoveryReason.partitionRecoveryReason(PartitionRecoveryReasonKind.MARKED_DIVERGED,
                                                                                                                                                    Option.some("node-1"),
                                                                                                                                                    AWKWARD),
                                                                                                    PartitionRecoveryReason.partitionRecoveryReason(PartitionRecoveryReasonKind.DIVERGED,
                                                                                                                                                    Option.none(),
                                                                                                                                                    "first differing offset 11")))),
                       new Fixture(AetherKey.GlobalGcSweepKey.globalGcSweepKey(),
                                   AetherValue.GlobalGcSweepValue.globalGcSweepValue(GcStamp.gcStamp(2, 7))),
                       new Fixture(AetherKey.GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap(),
                                   AetherValue.GlobalDeleteLogValue.globalDeleteLogValue(7,
                                                                                         List.of(DeleteLogEntry.DeleteEvent.deleteEvent(1, 1, blockId(1), GcStamp.gcStamp(1, 3)),
                                                                                                 DeleteLogEntry.DeleteEvent.deleteEvent(1, 2, blockId(2), GcStamp.gcStamp(1, 4))))),
                       new Fixture(AetherKey.EncryptionMarkerKey.forNamespace("orders-ns").unwrap(),
                                   AetherValue.EncryptionMarkerValue.encryptionMarkerValue(true)),
                       new Fixture(AetherKey.EncryptionMarkerCoveredKey.forNamespace("orders-ns").unwrap(),
                                   AetherValue.EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue()),
                       new Fixture(AetherKey.ArtifactPointerKey.artifactPointerKey(ArtifactBase.artifactBase("org.example:orders-slice").unwrap(),
                                                                                   "1.0.0",
                                                                                   "slice.jar").unwrap(),
                                   AetherValue.ArtifactPointerValue.artifactPointerValue(blockId(9), Option.some(1_700_000_000_000L))));
    }

    /// One (key, value) pair per backed-up key of `AetherKey.Streams` (streams Wave 1, lane K). The group id carries `/` and `%` so the key text's
    /// escaping is exercised through the backup grammar, and a present blueprint version.
    private static List<Fixture> streamFixtures() {
        var uid = StreamUid.streamUid(0x0123_4567_89ab_cdefL, 0x8765_4321_0fed_cba9L);
        var group = ConsumerGroupId.consumerGroupId("orders/eu", "100%-fold");
        var node = NodeId.nodeId("core-3").unwrap();
        var epoch = OwnerEpoch.ownerEpoch(1, 2).unwrap();
        var storage = StorageId.storageId("00000000-0000-0000-0000-000000000001").unwrap();
        var address = StreamAddress.streamAddress("orders:events:1.0.0").unwrap();
        var retention = AetherValue.Streams.RetentionPolicy.retentionPolicy(Option.some(5L),
                                                                            Option.none(),
                                                                            Option.some(7L),
                                                                            true,
                                                                            AetherValue.Streams.RetentionCombinator.ALL);

        var settings = AetherValue.Streams.StreamSettings.streamSettings(65_536L,
                                                                         ConsistencyMode.STRONG,
                                                                         StreamCompression.LZ4,
                                                                         Option.some("orders-key"),
                                                                         Option.some(StreamDeclaration.streamDeclaration(Option.none(),
                                                                                                                         Option.none(),
                                                                                                                         Option.none(),
                                                                                                                         Option.some(1_024L))));

        return List.of(new Fixture(AetherKey.Streams.StreamNameIndexKey.streamNameIndexKey(address),
                                   AetherValue.Streams.StreamNameIndexValue.streamNameIndexValue(uid)),
                       new Fixture(AetherKey.Streams.StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress("topic:orders:events:1.0.0.dlq").unwrap()),
                                   AetherValue.Streams.StreamNameIndexValue.streamNameIndexValue(uid)),
                       new Fixture(AetherKey.Streams.StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress("entity:orders:eu west.dlq").unwrap()),
                                   AetherValue.Streams.StreamNameIndexValue.streamNameIndexValue(uid)),
                       new Fixture(AetherKey.Streams.StreamDefKey.streamDefKey(uid),
                                   AetherValue.Streams.StreamDefValue.streamDefValue(address,
                                                                                     4,
                                                                                     3,
                                                                                     2,
                                                                                     "streams",
                                                                                     retention,
                                                                                     AetherValue.Streams.StreamLifecycleState.ACTIVE,
                                                                                     17L,
                                                                                     1_700_000_000_007L,
                                                                                     settings)),
                       new Fixture(AetherKey.Streams.PartitionMetaKey.partitionMetaKey(uid, 2).unwrap(),
                                   AetherValue.Streams.PartitionMetaValue.partitionMetaValue(storage,
                                                                                             storage,
                                                                                             epoch,
                                                                                             Set.of(storage),
                                                                                             Set.of(storage),
                                                                                             List.of(AetherValue.Streams.PartitionEpochStart.partitionEpochStart(epoch, 9L)),
                                                                                             Option.none(),
                                                                                             1,
                                                                                             7L)),
                       new Fixture(AetherKey.Streams.DeclaredLossKey.declaredLossKey(uid, 2, epoch).unwrap(),
                                   AetherValue.Streams.DeclaredLossValue.declaredLossValue(9L, Set.of(storage))),
                       new Fixture(AetherKey.Streams.CursorKey.cursorKey(uid, group, 2).unwrap(),
                                   AetherValue.Streams.CursorValue.cursorValue(10L, epoch, 3L, 1_000L, 4L)),
                       new Fixture(AetherKey.Streams.ConsumerGroupKey.consumerGroupKey(uid, group),
                                   AetherValue.Streams.ConsumerGroupValue.consumerGroupValue(4L,
                                                                                             Map.of(0, AetherValue.Streams.GroupAssignment.groupAssignment(node)),
                                                                                             AetherValue.Streams.GroupKind.DECLARATIVE)),
                       new Fixture(AetherKey.Streams.EntityCheckpointKey.entityCheckpointKey(uid, 1).unwrap(),
                                   AetherValue.Streams.EntityCheckpointValue.entityCheckpointValue(12L,
                                                                                                   epoch,
                                                                                                   AetherValue.Streams.CheckpointBlockId.checkpointBlockId("ab".repeat(32)).unwrap(),
                                                                                                   99L)));
    }

    /// A 32-byte block id (SHA-256 width) filled with `fill`.
    private static byte[] blockId(int fill) {
        var id = new byte[32];

        Arrays.fill(id, (byte) fill);

        return id;
    }

    private static Artifact artifact(String coordinates) {
        return Artifact.artifact(coordinates)
                       .unwrap();
    }
}
